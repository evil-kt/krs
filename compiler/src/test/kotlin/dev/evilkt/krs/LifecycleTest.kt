package dev.evilkt.krs

import java.io.File
import java.nio.file.Path
import kotlin.test.*

class LifecycleTest {
    private val imports = "import krs.concurrent.*\n"
    private val resources = imports + "import rs.lifetime.*\n"
    private val probe = RustContract(1, "rs.lifetime", """
        struct Token(i32, std::thread::ThreadId);
        impl Drop for Token { fn drop(&mut self) { println!("drop{}", self.0); } }
        fn acquire(n: i32) -> Token { Token(n, std::thread::current().id()) }
        fn remote(t: &Token) -> bool { t.1 != std::thread::current().id() }
        fn take(t: Token) -> i32 { t.0 }
    """.trimIndent(), listOf(RustType("Token", RustKind.OWNED, send = true, sync = true)), listOf(
        RustFunction("acquire", "acquire", null, listOf(RustParameter("Int", Pass.COPY)), RustResult("Token", Pass.MOVE)),
        RustFunction("remote", "remote", null, listOf(RustParameter("Token", Pass.READ)), RustResult("Boolean", Pass.COPY)),
        RustFunction("take", "take", null, listOf(RustParameter("Token", Pass.MOVE)), RustResult("Int", Pass.COPY))))
    private val shelf = RustContract.load(Path.of("examples/native/reader.json"))
    private val standalone = KrsCompiler("missing-rustc")

    private fun request(code: String, contract: RustContract?) =
        CompileRequest(listOf(SourceFile("Life.kt", code.trimIndent())), contract = contract)

    private fun run(code: String, output: String, contract: RustContract? = null): String {
        val req = request(code, contract)
        val checked = standalone.compile(req)
        assertTrue(checked.successful, checked.diagnostics.joinToString { it.format() })
        var source = ""
        workspace { root ->
            val app = root.resolve("app")
            val result = KrsCompiler().compile(req.copy(output = Output.EXECUTABLE, destination = app.toPath()))
            assertTrue(result.successful, result.diagnostics.joinToString { it.format() } + "\n" +
                result.diagnostics.firstOrNull { it.severity == Severity.ERROR }?.rendered)
            source = result.rust!!.text
            assertEquals(output.split(" "), root.execute(app.path))
            val generated = source.substringAfter(contract?.source.orEmpty())
            if (contract?.types?.none { it.kind == RustKind.RC } != false) assertFalse("Rc<" in generated)
            for (bad in listOf("unsafe {", "Rc::new", "Rc::clone", "Arc<", "Mutex<", "RefCell", "mem::forget", "Box::leak"))
                assertFalse(bad in generated, bad)
        }
        return source
    }

    private fun reject(code: String, reason: String, contract: RustContract? = null): Diagnostic {
        val req = request(code, contract)
        val result = standalone.compile(req)
        val error = assertNotNull(result.diagnostics.firstOrNull { it.severity == Severity.ERROR }, code)
        assertEquals(reason, error.code, error.format())
        assertEquals(Stage.OWNERSHIP, error.stage)
        assertNotNull(error.location)
        val verified = standalone.compile(req.copy(output = Output.VERIFY))
        assertEquals(result.diagnostics, verified.diagnostics)
        assertNull(verified.rust)
        return error
    }

    @Test fun example() {
        val rust = run(File("examples/lifetimes/Main.kt").readText(), "1 negative 3 42 2 true 2 false 42")
        assertContains(rust, ".await")
        assertContains(rust, "std::pin::pin!")
        assertContains(rust, "std::thread::scope")
    }

    @Test fun cleanupOnReturnCatchAndRethrow() {
        run("""
            fun checked(x: Int): Int {
                try {
                    try {
                        require(x > 0)
                        return x
                    } finally { println(10) }
                } catch (e: IllegalArgumentException) {
                    throw IllegalStateException("again")
                } finally { println(20) }
            }
            fun result(n: Int): Int = try { checked(n) } catch (e: IllegalStateException) { 7 }
            fun main() {
                println(result(42))
                println(result(0))
            }
        """, "10 20 42 10 20 7")
    }

    @Test fun cleanupCanReplaceReturnOrException() {
        run("""
            fun answer(n: Int): Int {
                try {
                    if (n == 0) throw IllegalArgumentException("bad")
                    return n
                } finally {
                    if (n == 0) return 42
                    if (n == 1) throw IllegalStateException("override")
                }
            }
            fun main() {
                println(answer(0))
                try { println(answer(1)) } catch (e: Exception) { println(e.message) }
            }
        """, "42 override")
    }

    @Test fun failedConstructorDropsOnlyCompletedArguments() {
        run(resources + """
            class Bundle(val a: Token, val b: Token, val c: Token)
            fun abort(): Token { throw IllegalStateException("stop") }
            fun main() {
                try {
                    val b = Bundle(acquire(1), acquire(2), abort())
                    println(99)
                } catch (e: Exception) { println(e.message) }
                finally { println(3) }
                val ok = Bundle(acquire(4), acquire(5), acquire(6))
                println(take(ok.b))
            }
        """, "drop2 drop1 stop 3 drop5 5 drop4 drop6", probe)
    }

    @Test fun exceptionalEdgesCarryLossesAndLiveLoans() {
        val prefix = resources + "fun fail() { throw IllegalStateException(\"stop\") }\n"
        reject(prefix + """
            fun main() {
                val a = acquire(1)
                try { take(a); fail() } catch (e: Exception) { println(remote(a)) }
            }
        """, "KRS-MOVED", probe)
        reject(prefix + """
            fun main() {
                val a = acquire(1)
                try { take(a); return } finally { println(remote(a)) }
            }
        """, "KRS-MOVED", probe)
        run(prefix + """
            fun main() {
                val a = acquire(1)
                try { fail(); take(a) } catch (e: Exception) { println(remote(a)) }
            }
        """, "false drop1", probe)
        reject("""
            import rs.reader.*
            fun main() {
                val s = library()
                val b = s.at(1)
                try { s.append(); error("bad") } catch (e: Exception) { println(b.pages()) }
            }
        """, "KRS-BORROW", shelf)
    }

    @Test fun rejectRegionInException() {
        reject("""
            class Node { var next: Node? = null }
            class Escape(val root: Node): Exception()
            fun main() { val n = Node(); n.next = n; throw Escape(n) }
        """, "KRS-EXCEPTION-PAYLOAD")
    }

    @Test fun cancellationUnwindsNestedFuturesAndDropsOnce() {
        run(resources + """
            suspend fun child(t: Token) {
                try {
                    val local = acquire(2)
                    yieldNow()
                    println(99)
                } finally { println(3) }
            }
            suspend fun outer(t: Token) {
                try { child(t) } finally { println(4) }
            }
            fun main() {
                val a = acquire(1)
                val ok = runTask(cancelAfter = 1) { outer(a) }
                println(ok)
                val b = acquire(5)
                val never = runTask(cancelAfter = 0) { println(remote(b)) }
                println(never)
            }
        """, "drop2 3 drop1 4 false drop5 false", probe)
    }

    @Test fun migratedStateResumesOnDifferentThreads() {
        run(resources + """
            suspend fun child(t: Token) {
                println(remote(t))
                yieldNow()
                println(remote(t))
                yieldNow()
                println(remote(t))
            }
            fun main() {
                val a = acquire(1)
                val done = runMigrating { child(a) }
                println(done)
            }
        """, "false true false drop1 true", probe)
    }

    @Test fun loansMustEndBeforeSuspensionIncludingCancellationPath() {
        val start = imports + "import rs.reader.*\nsuspend fun pause() { yieldNow() }\n"
        val failure = reject(start + """
            suspend fun main() {
                val s = library()
                val b = s.at(1)
                try { pause() } finally { println(b.pages()) }
            }
        """, "KRS-SUSPEND-BORROW", shelf)
        assertTrue(failure.related.size >= 2)
        run(start + """
            suspend fun main() {
                val s = library()
                val b = s.at(1)
                println(b.pages())
                pause()
                s.append()
                println(s.at(0).pages())
            }
        """, "40 11", shelf)
        reject(imports + "suspend fun main() { try { yieldNow() } finally { yieldNow() } }", "KRS-CANCEL")
    }

    @Test fun workersJoinAndRequireSendOrSync() {
        val code = resources + """
            fun main() {
                val a = acquire(1)
                scopedWorker { println(remote(a)) }
                println(remote(a))
                moveToWorker { println(remote(a)) }
                println(2)
            }
        """
        run(code, "true false true drop1 2", probe)
        val sendOnly = probe.copy(types = listOf(RustType("Token", RustKind.OWNED, send = true)))
        reject(code, "KRS-SYNC", sendOnly)
        val local = probe.copy(types = listOf(RustType("Token", RustKind.OWNED)))
        reject(resources + "fun main() { val a = acquire(1); moveToWorker { println(remote(a)) } }", "KRS-SEND", local)
        reject(resources + "fun main() { runMigrating { val a = acquire(1); yieldNow(); println(remote(a)) } }", "KRS-SEND", local)
        reject(code.replace("println(2)", "println(remote(a))"), "KRS-MOVED", probe)
        reject(imports + "fun main() { val again = { println(1) }; scopedWorker { again() } }", "KRS-THREAD-CALLBACK")
    }

    @Test fun workerFailureReturnsAfterCleanup() {
        run(resources + """
            fun main() {
                val a = acquire(1)
                try {
                    moveToWorker {
                        println(remote(a))
                        throw IllegalStateException("worker")
                    }
                } catch (e: IllegalStateException) { println(e.message) }
                finally { println(2) }
            }
        """, "true drop1 worker 2", probe)
    }

    @Test fun rethrowKeepsOriginalTagAndNestedCleanupOrder() {
        run("""
            fun fail() {
                try { throw IllegalArgumentException("cause") }
                catch (e: Exception) { throw e }
                finally { println(1) }
            }
            fun main() {
                try { fail() }
                catch (e: IllegalStateException) { println(0) }
                catch (e: IllegalArgumentException) { println(e.message) }
                finally { println(2) }
            }
        """, "1 cause 2")
    }

    @Test fun transitivePauseOwnsInputsButSynchronousSuspendFunctionsCanBorrow() {
        val source = imports + """
            class Book(var pages: Int)
            suspend fun read(book: Book) = book.pages
            suspend fun waitForTurn() { yieldNow() }
            suspend fun count(book: Book): Int { waitForTurn(); return book.pages }
            suspend fun main() {
                val book = Book(42)
                println(read(book))
                println(count(book))
            }
        """
        run(source, "42 42")
        reject(source.replace("println(count(book))", "println(count(book)); println(book.pages)"), "KRS-MOVED")
        reject(imports + """
            class Book(var n: Int)
            suspend fun main() {
                val b = Book(1)
                val f = { println(b.n) }
                yieldNow()
                f()
            }
        """, "KRS-SUSPEND-BORROW")
    }

    @Test fun cancellationCanBeObservedAndCleanupCannotRetainAMovedValue() {
        run(imports + """
            import kotlin.coroutines.cancellation.CancellationException
            fun main() {
                val completed = runMigrating(1) {
                    try { yieldNow() }
                    catch (e: CancellationException) { println(1); throw e }
                    finally { println(2) }
                }
                println(completed)
            }
        """, "1 2 false")
        reject(resources + """
            suspend fun main() {
                val a = acquire(1)
                try { take(a); yieldNow() } finally { println(remote(a)) }
            }
        """, "KRS-MOVED", probe)
    }

    @Test fun forgedThreadEvidenceIsCheckedByRust() {
        val bad = probe.copy(source = probe.source.replace("struct Token(i32, std::thread::ThreadId);",
            "struct Token(i32, std::thread::ThreadId, std::cell::Cell<i32>);")
            .replace("Token(n, std::thread::current().id())", "Token(n, std::thread::current().id(), std::cell::Cell::new(n))"))
        val result = KrsCompiler().compile(request(resources + "fun main() {}", bad).copy(output = Output.VERIFY))
        assertTrue(result.diagnostics.any { it.stage == Stage.RUSTC && it.code == "E0277" })
        assertTrue(result.artifacts.isEmpty())
    }

    @Test fun nothingHasOnlyAnExceptionalSuccessor() {
        run("""
            fun stop(): Nothing = throw IllegalStateException("bad")
            fun choose(ok: Boolean): Int = try { if (ok) 42 else stop() }
                catch (e: Exception) { 0 } finally { println(1) }
            fun main() { println(choose(true)); println(choose(false)) }
        """, "1 42 1 0")
    }

    @Test fun explicitSharedHandlesAreLocalAndCallbackReentryIsRejected() {
        val handles = RustContract.load(Path.of("examples/shared/counter.json"))
        val start = imports + "import rs.counter.*\n"
        run(start + """
            fun main() {
                val a = share(40)
                runTask { yieldNow(); increment(a, 2); println(pages(a)) }
            }
        """, "42", handles)
        reject(start + "fun main() { val a = share(1); moveToWorker { println(pages(a)) } }", "KRS-SEND", handles)
        reject(start + "fun main() { val a = share(1); scopedWorker { println(pages(a)) } }", "KRS-SYNC", handles)
    }

    @Test fun loanInAnEarlierArgumentSurvivesWhileTheNextOneSuspends() {
        reject(resources + """
            fun combine(t: Token, n: Int) = remote(t)
            suspend fun amount(): Int { yieldNow(); return 1 }
            suspend fun main() {
                val t = acquire(7)
                println(combine(t, amount()))
            }
        """, "KRS-SUSPEND-BORROW", probe)
    }
}
