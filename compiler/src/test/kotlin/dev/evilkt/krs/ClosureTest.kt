package dev.evilkt.krs

import java.io.File
import java.nio.file.Path
import kotlin.test.*

class ClosureTest {
    private val shelf = RustContract.load(Path.of("experiments/interop/shelf.json"))
    private val checker = KrsCompiler("/unavailable/no-rustc")
    private val book = "class Book(var pages: Int)\n"

    private fun request(source: String, contract: RustContract?) =
        CompileRequest(listOf(SourceFile("Main.kt", source.trimIndent())), contract = contract)

    private fun run(source: String, expected: String, contract: RustContract? = null): String {
        val input = request(source, contract)
        val checked = checker.compile(input)
        assertTrue(checked.successful, checked.diagnostics.joinToString { it.format() })
        assertNull(checked.rust)
        var code = ""
        workspace { dir ->
            val exe = dir.resolve("demo")
            val result = KrsCompiler().compile(input.copy(output = Output.EXECUTABLE, destination = exe.toPath()))
            assertTrue(result.successful, result.diagnostics.joinToString { it.format() })
            code = assertNotNull(result.rust).text
            if (contract == null) {
                for (bad in listOf("Rc<", "Rc::", "Arc<", "Arc::", "Cell<", "Cell::", ".clone(", "Mutex", "unsafe {"))
                    assertFalse(bad in code, "$bad in $code")
            }
            assertEquals(expected.split(' '), dir.execute(exe.absolutePath))
        }
        return code
    }

    private fun reject(source: String, code: String, contract: RustContract? = null): Diagnostic {
        val input = request(source, contract)
        val result = checker.compile(input)
        val failure = assertNotNull(result.diagnostics.firstOrNull { it.severity == Severity.ERROR }, source)
        assertEquals(code, failure.code, failure.format())
        assertEquals(Stage.OWNERSHIP, failure.stage)
        assertNotNull(failure.location)
        assertNull(result.rust)
        assertEquals(result.diagnostics, checker.compile(input.copy(output = Output.VERIFY)).diagnostics)
        return failure
    }

    @Test fun localReturnedAndPairedClosures() {
        val code = run(File("examples/closures/Main.kt").readText(), "42 43 45 7 42")
        assertContains(code, "impl FnMut(i32) -> i32")
        assertContains(code, "impl Fn() -> i32")
        assertFalse("Box<" in code)
    }

    @Test fun explicitSharingAndRejectedImplicitSharing() {
        val source = File("examples/shared/Main.kt").readText()
        val counter = RustContract.load(Path.of("examples/shared/counter.json"))
        val code = run(source, "40 42 44", counter)
        assertContains(code, "clone_shared")
        reject(source.replace("cloneShared(reader)", "reader"), "KRS-MOVED", counter)
        reject(File("experiments/inference/Books.kt").readText(), "KRS-MOVED")
        reject(book + """
            fun controls(): Pair<() -> Unit, () -> Int> {
                val b = Book(40)
                return Pair({ b.pages++ }, { b.pages })
            }
            fun main() {}
        """, "KRS-MOVED")
    }

    @Test fun localBorrowEndsAfterTheLastCall() {
        val start = book + "fun main() { val b = Book(40); val read = { b.pages }; "
        run(start + "println(read()); b.pages += 2; println(b.pages) }", "40 42")
        val error = reject(start + "b.pages += 2; println(read()) }", "KRS-BORROW")
        assertTrue(error.related.isNotEmpty())
        run("""
            class PairBox(var left: Int, var right: Int)
            fun main() {
                val p = PairBox(40, 0)
                val read = { p.left }
                p.right = 2
                println(read() + p.right)
            }
        """, "42")
    }

    @Test fun mutationAndSynchronousForwarding() {
        val code = run("""
            fun once(cb: () -> Unit) { cb() }
            fun twice(cb: () -> Unit) { once(cb); once(cb) }
            fun apply(x: Int, cb: (Int) -> Int) = cb(x)
            fun main() {
                var n = 40
                val edit = { n++ ; Unit }
                twice(edit)
                once(edit)
                println(n)
                println(apply(21) { it + it })
            }
        """, "43 42")
        assertContains(code, "FnMut")
    }

    @Test fun fnOnceConsumesItsEnvironment() {
        val start = book + """
            fun make(): () -> Book {
                val b = Book(42)
                return { b }
            }
            fun runOnce(f: () -> Book) = f()
        """
        val code = run(start + "\nfun main() { val f = make(); println(runOnce(f).pages) }", "42")
        assertContains(code, "impl FnOnce")
        reject(start + "\nfun main() { val f = make(); f(); f() }", "KRS-MOVED")
        reject(start + """
            fun twice(f: () -> Book) { runOnce(f); runOnce(f) }
            fun main() { twice(make()) }
        """, "KRS-FNONCE")
    }

    @Test fun boundReferenceKeepsOneReceiver() {
        val code = run("""
            import kotlin.reflect.KMutableProperty0
            class Book(var pages: Int, val id: Int)
            fun make(): Book { println(7); return Book(40, 1) }
            fun increment(p: KMutableProperty0<Int>) { p.set(p.get() + 1) }
            fun saved() = make()::pages
            fun main() {
                val p = saved()
                increment(p)
                increment(p)
                println(p())
                val book = Book(3, 4)
                val ref = book::pages
                ref.set(6)
                println(book.id)
                println(ref.get())
                println(book.pages)
                val id = book::id
                println(id.get())
            }
        """, "7 42 4 6 6 4")
        assertFalse("Box<" in code)
        reject(book + "fun main() { val b = Book(3); val p = b::pages; b.pages++; println(p.get()) }",
            "KRS-BORROW")
    }

    @Test fun customPropertyAccessors() {
        run("""
            class Meter(var raw: Int) {
                var count: Int
                    get() { println(1); return raw }
                    set(v) { println(2); raw = v }
            }
            fun main() {
                val m = Meter(40)
                val p = m::count
                p.set(p.get() + 2)
                println(p.get())
                println(m.raw)
            }
        """, "1 2 1 42 42")
    }

    @Test fun objectStoresCallbackWithoutBackEdge() {
        run(book + """
            class Host(var callback: (() -> Unit)? = null)
            fun install(h: Host, f: () -> Unit) { h.callback = f }
            fun main() {
                val h = Host()
                val b = Book(40)
                install(h) { b.pages++; println(b.pages) }
                h.callback!!()
                h.callback!!()
            }
        """, "41 42")
    }

    @Test fun rejectDirectAndTransitiveBackEdges() {
        val host = """
            class Host(var count: Int, var callback: (() -> Unit)? = null)
            fun put(h: Host, f: () -> Unit) { h.callback = f }
            fun relay(h: Host, f: () -> Unit) { put(h, f) }
        """
        val start = host + "\nfun main() { val h = Host(1); "
        reject(start + "h.callback = { h.count++ } }", "KRS-CYCLE")
        reject(start + "val f = { println(h.count) }; relay(h, f) }", "KRS-CYCLE")
    }

    @Test fun rejectBorrowedEscapeAndReentrantAccess() {
        reject("""
            import rs.shelf.*
            fun read(): () -> Unit {
                val b = fresh()
                val s = title(b)
                return { checkTitle(s) }
            }
            fun main() {}
        """, "KRS-LIFETIME", shelf)
        reject(book + """
            fun invoke(b: Book, f: () -> Unit) { b.pages++; f() }
            fun main() { val b = Book(40); invoke(b) { println(b.pages) } }
        """, "KRS-BORROW")
    }

    @Test fun returnedWrapperMovesItsNamedInnerClosure() {
        run(book + """
            fun make(b: Book): () -> Int {
                val read = { b.pages }
                return { read() }
            }
            fun wrap(f: () -> Int): () -> Int = { f() }
            fun main() {
                val cb = wrap(make(Book(42)))
                println(cb())
                println(cb())
            }
        """, "42 42")
        reject(book + """
            fun wrap(f: () -> Int): () -> Int = { f() }
            fun main() { val b = Book(1); val f = wrap { b.pages }; println(b.pages); f() }
        """, "KRS-MOVED")
    }

    @Test fun movedCallbackKeepsItsBorrowToLastUse() {
        val source = book + "fun main() { val b = Book(40); val f = { b.pages }; val g = f; "
        run(source + "println(g()); b.pages += 2; println(b.pages) }", "40 42")
        reject(source + "b.pages += 2; println(g()) }", "KRS-BORROW")
        reject(source + "println(f()) }", "KRS-MOVED")
        reject("""
            fun pair(): Pair<() -> Int, () -> Unit> {
                var n = 0
                return Pair({ n }, { n++ })
            }
            fun main() {}
        """, "KRS-MOVED")
    }

    @Test fun loopForwardsAReusableCallback() {
        val helpers = book + """
            fun call(f: () -> Unit) { f() }
            fun loop(f: () -> Unit) {
                var n = 0
                while (n < 2) { call(f); n++ }
            }
            fun consume(b: Book) { val owned = b; println(owned.pages) }
        """
        run(helpers + "\nfun main() { val b = Book(40); loop { b.pages++ }; println(b.pages) }", "42")
        reject(helpers + "\nfun main() { val b = Book(40); loop { consume(b) } }", "KRS-FNONCE")
    }

    @Test fun repeatedWrapperNeedsAReusableInput() {
        val helpers = book + """
            fun twice(f: () -> Unit) {
                val wrapper = { f() }
                wrapper()
                wrapper()
            }
            fun consume(b: Book) { val owned = b; println(owned.pages) }
        """
        run(helpers + "\nfun main() { val b = Book(40); twice { b.pages++ }; println(b.pages) }", "42")
        reject(helpers + "\nfun main() { val b = Book(40); twice { consume(b) } }", "KRS-FNONCE")
    }

    @Test fun readOnlyBoundViewAndDestructuring() {
        run("""
            import kotlin.reflect.KProperty0
            class Book(var n: Int)
            fun pair(): Pair<() -> Int, () -> Int> {
                val a = Book(41)
                val b = Book(42)
                return { a.n } to { b.n }
            }
            fun main() {
                val book = Book(7)
                val view: KProperty0<Int> = book::n
                println(view.get())
                book.n++
                val (f, g) = pair()
                println(f())
                println(g())
            }
        """, "7 41 42")
    }

    @Test fun ownedSiblingFieldsCanEscapeSeparately() {
        val program = book + """
            class Shelf(val left: Book, val right: Book)
            fun pair(): Pair<() -> Unit, () -> Int> {
                val s = Shelf(Book(1), Book(42))
                return Pair({ s.left.pages++ }, { s.right.pages })
            }
            fun main() {
                val pair = pair()
                pair.first()
                println(pair.second())
            }
        """
        run(program, "42")
        reject(program.replace("s.right.pages", "s.left.pages"), "KRS-MOVED")
    }

    @Test fun returnedSnapshotDoesNotKeepTheInputBorrowed() {
        val code = run(book + """
            fun snapshot(b: Book): () -> Int {
                val value = b.pages
                return { value }
            }
            fun main() {
                val b = Book(42)
                val f = snapshot(b)
                b.pages++
                println(f())
                println(b.pages)
            }
        """, "42 43")
        assertContains(code, "use<>")
    }

    @Test fun boundGetterWorksAsAFunction() {
        run(book + """
            fun call(f: () -> Int) = f()
            fun main() {
                val b = Book(42)
                println(call(b::pages))
                val p = b::pages
                println(call(p))
                p.set(43)
                println(b.pages)
            }
        """, "42 42 43")
    }

    @Test fun aSavedPropertyPreventsReentrantMutation() {
        val helpers = """
            import kotlin.reflect.KMutableProperty0
            class Book(var pages: Int)
            fun update(target: KMutableProperty0<Int>, compute: () -> Int) {
                target.set(compute())
            }
        """
        reject(helpers + """
            fun main() {
                val b = Book(40)
                val p = b::pages
                update(p) { p.set(41); 42 }
            }
        """, "KRS-BORROW")
        reject(helpers + """
            fun main() {
                val b = Book(40)
                val p = b::pages
                update(p) { b.pages++ ; 42 }
            }
        """, "KRS-BORROW")
    }

    @Test fun explicitReadViewDoesNotBecomeAnOwnedProperty() {
        run(book + """
            private fun view(b: Book): Book { println(9); return b }
            fun main() {
                val b = Book(41)
                val p: kotlin.reflect.KProperty0<Int> = view(b)::pages
                println(p.get())
                println(p.get())
                b.pages++
                println(b.pages)
            }
        """, "9 41 41 42")
        reject(book + """
            fun pick(flag: Boolean): () -> Int {
                if (flag) return { 1 }
                return { 2 }
            }
            fun main() {}
        """, "KRS-CALLBACK")
    }
}
