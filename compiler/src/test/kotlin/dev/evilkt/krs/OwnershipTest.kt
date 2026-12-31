package dev.evilkt.krs

import dev.evilkt.krs.backend.RustEmitter
import dev.evilkt.krs.backend.validateRust
import dev.evilkt.krs.frontend.analyze
import dev.evilkt.krs.interop.Bindings
import dev.evilkt.krs.ownership.inferOwnership
import java.io.File
import java.nio.file.Path
import kotlin.test.*

class OwnershipTest {
    private val checker = KrsCompiler("/unavailable/krs-no-rustc")
    private val shelf = RustContract.load(Path.of("experiments/interop/shelf.json"))
    private val box = """
        class Box(var n: Int)
        fun bump(b: Box) { b.n += 1 }
        fun read(b: Box) = b.n
        fun consume(b: Box) { val last = b; println(last.n) }
    """.trimIndent() + "\n"

    private fun request(text: String, contract: RustContract? = null) =
        CompileRequest(listOf(SourceFile("Test.kt", text)), contract = contract)

    private fun reject(text: String, code: String, contract: RustContract? = null): Diagnostic {
        val req = request(text, contract)
        val result = checker.compile(req)
        val error = result.diagnostics.firstOrNull { it.severity == Severity.ERROR }
        assertNotNull(error, text)
        assertEquals(code, error.code, error.format())
        assertEquals(Stage.OWNERSHIP, error.stage)
        assertNotNull(error.location)
        assertNull(result.rust)
        val verify = checker.compile(req.copy(output = Output.VERIFY))
        assertEquals(result.diagnostics, verify.diagnostics)
        assertNull(verify.rust)
        return error
    }

    private fun run(text: String, expected: String, contract: RustContract? = null): String {
        val req = request(text, contract)
        val checked = checker.compile(req)
        assertTrue(checked.successful, checked.diagnostics.toString())
        assertNull(checked.rust)
        var code = ""
        workspace { dir ->
            val exe = dir.resolve("program")
            val compiled = KrsCompiler().compile(req.copy(output = Output.EXECUTABLE, destination = exe.toPath()))
            assertTrue(compiled.successful, compiled.diagnostics.joinToString { it.format() })
            assertEquals(expected.split(' '), dir.execute(exe.absolutePath))
            code = assertNotNull(compiled.rust).text
            if (contract == null) {
                for (token in listOf("Rc<", "Rc::", "Arc<", "Arc::", "Cell", ".clone(", "Mutex", "unsafe {"))
                    assertFalse(token in code, "$token in $code")
            }
        }
        return code
    }

    @Test fun noRustcForCheckAndNoHiddenSharing() {
        val code = run(File("examples/ownership/Main.kt").readText(), "42")
        assertContains(code, ": &KrsObject")
        assertContains(code, ": &mut KrsObject")
        assertContains(code, ": KrsObject")
        val moved = reject(box + "fun main() { val a = Box(1); val b = a; println(a.n) }", "KRS-MOVED")
        assertTrue(moved.related.isNotEmpty())
        reject(box + """
            data class Holder(val box: Box)
            fun main() { val h = Holder(Box(1)); val second = h.copy() }
        """.trimIndent(), "KRS-COPY")
        reject("import rs.shelf.*\nfun main() { val x = share(fresh()); val y = x; checkShared(x, 40) }",
            "KRS-MOVED", shelf)
    }

    @Test fun branchMoveAndReinitialization() {
        reject(box + """
            fun maybe(flag: Boolean) {
                val a = Box(1)
                if (flag) consume(a)
                println(a.n)
            }
            fun main() { maybe(false) }
        """.trimIndent(), "KRS-MOVED")
        run(box + """
            fun choose(flag: Boolean) {
                var a = Box(1)
                if (flag) { consume(a); a = Box(42) } else { a = Box(7) }
                println(a.n)
                if (flag) { consume(a); return }
                println(a.n)
            }
            fun main() { choose(true); choose(false) }
        """.trimIndent(), "1 42 42 7 7")
    }

    @Test fun backEdgesIncludeContinueButExcludeBreak() {
        reject(box + """
            fun main() {
                val a = Box(0)
                var i = 0
                while (i < 2) { consume(a); i++; continue }
            }
        """.trimIndent(), "KRS-MOVED")
        run(box + """
            fun main() {
                var a = Box(40)
                var i = 0
                while (i < 2) { consume(a); i++; a = Box(i + 40) }
                while (i > 0) { consume(a); break }
                do { i--; continue } while (i > 0)
                println(i)
            }
        """.trimIndent(), "40 41 42 0")
    }

    @Test fun separateFieldsAndPartialMoves() {
        val prefix = box + """
            class PairBox(var left: Box, var right: Box)
            fun both(x: Box, y: Box) { bump(x); bump(y) }
            fun pair() = PairBox(Box(1), Box(2))
        """.trimIndent() + "\n"
        run(prefix + """
            fun main() {
                val p = pair()
                both(p.left, p.right)
                val original = p.left
                println(p.right.n)
                p.left = Box(8)
                println(p.left.n)
                println(original.n)
            }
        """.trimIndent(), "3 8 2")
        reject(prefix + "fun main() { val p = pair(); both(p.left, p.left) }", "KRS-BORROW")
        reject(prefix + "fun main() { val p = pair(); val x = p.left; val q = p }", "KRS-MOVED")
        reject(prefix + "fun main() { val p = pair(); val x = p.left; bump(p.left) }", "KRS-MOVED")
    }

    @Test fun dynamicIndicesCannotEstablishDisjointness() {
        reject(box + """
            fun both(a: Box, b: Box) { bump(a); bump(b) }
            fun edit(i: Int, j: Int) { val rows = arrayOf(Box(1), Box(2)); both(rows[i], rows[j]) }
            fun main() { edit(0, 1) }
        """.trimIndent(), "KRS-BORROW")
        reject(box + "fun main() { val xs = arrayOf(Box(1)); val x = xs[0] }", "KRS-INDEX-MOVE")
        val code = run(box + """
            fun edit(a: Box, b: Box) { a.n += 1; b.n += 2 }
            fun main() {
                val xs = arrayOf(Box(10), Box(20))
                edit(xs[1], xs[0])
                println(xs[0].n)
                println(xs[1].n)
            }
        """.trimIndent(), "12 21")
        assertContains(code, "split_at_mut")
    }

    @Test fun reborrowsSuspendTheirParentAndEndAtLastUse() {
        val prefix = "import rs.shelf.*\nfun main() { val b = fresh(); val r = advance(b, 1); "
        run(prefix + "val x = advance(r, 1); checkRead(x, 42); checkRead(r, 42); println(42) }", "42", shelf)
        reject(prefix + "val x = advance(r, 1); checkRead(r, 42); checkRead(x, 42) }", "KRS-BORROW", shelf)
        run(prefix + "val moved = r; checkRead(moved, 41); println(41) }", "41", shelf)
        reject(prefix + "val moved = r; checkRead(r, 41) }", "KRS-MOVED", shelf)
    }

    @Test fun optionalBorrowAndMovedPayload() {
        val source = box + "class Holder(var item: Box?)\nfun main() { val h = Holder(Box(40)); "
        run(source + "bump(h.item!!); bump(h.item!!); println(h.item!!.n) }", "42")
        reject(source + "val old = h.item!!; println(h.item == null) }", "KRS-MOVED")
    }

    @Test fun conflictWithReplacementAndRebinding() {
        val call = "import rs.shelf.*\nfun main() { var b = fresh(); val t = title(b); "
        reject(call + "b = fresh(); checkTitle(t) }", "KRS-BORROW", shelf)
        reject(call + "finish(b); checkTitle(t) }", "KRS-BORROW", shelf)
        run(call + "checkTitle(t); b = fresh(); println(title(b)) }", "海风来信", shelf)
        reject(box + """
            fun replace(rows: Array<Box>): Int { rows[0] = Box(7); return 2 }
            fun main() { val rows = arrayOf(Box(40)); rows[0].n += replace(rows) }
        """.trimIndent(), "KRS-BORROW")
    }

    @Test fun summariesPropagateThroughRecursionAndForwardCalls() {
        val source = box + """
            fun first(b: Box, n: Int) { second(b, n) }
            fun second(b: Box, n: Int) {
                if (n > 0) { first(b, n - 1); return }
                bump(b)
            }
            fun into(b: Box) = store(b)
            class Holder(val b: Box)
            fun store(b: Box) = Holder(b)
        """.trimIndent() + "\n"
        run(source + "fun main() { val b = Box(41); first(b, 2); println(read(b)); println(into(b).b.n) }", "42 42")
        reject(source + "fun main() { val b = Box(41); into(b); println(b.n) }", "KRS-MOVED")
    }

    @Test fun exactReturnsAndLastUse() {
        val source = box + "private fun increment(b: Box): Box { bump(b); return b }\n"
        val rust = run(source + """
            fun main() {
                val b = Box(40)
                val r = increment(b)
                println(read(r))
                bump(b)
                println(b.n)
            }
        """.trimIndent(), "41 42")
        assertContains(rust, "-> &'a mut KrsObject")
        reject(source + "fun main() { val b = Box(1); val r = increment(b); bump(b); println(r.n) }", "KRS-BORROW")
    }

    @Test fun lastUseCanBeOnAnotherBranch() {
        val prefix = "import rs.shelf.*\nfun main() { test(false) }\n"
        run(prefix + """
            fun test(flag: Boolean) {
                val b = fresh()
                val text = title(b)
                if (flag) { checkTitle(text); return }
                advance(b, 2)
                println(42)
            }
        """.trimIndent(), "42", shelf)
        reject(prefix + """
            fun test(flag: Boolean) {
                val b = fresh()
                val text = title(b)
                if (flag) advance(b, 2)
                checkTitle(text)
            }
        """.trimIndent(), "KRS-BORROW", shelf)
    }

    @Test fun kotlinWrappersPreserveNativeViewOrigins() {
        val helpers = """
            import rs.shelf.*
            fun label(book: Book) = forward(book)
            fun forward(book: Book): String { val t = title(book); return t }
            fun modify(book: Book) = advance(book, 2)
            fun inspect(book: Book) { checkRead(book, 42) }
        """.trimIndent() + "\n"
        run(helpers + """
            fun main() {
                val book = fresh()
                checkTitle(label(book))
                val r = modify(book)
                inspect(r)
                inspect(book)
                println(42)
            }
        """.trimIndent(), "42", shelf)
        reject(helpers + "fun main() { val b = fresh(); val t = label(b); modify(b); checkTitle(t) }",
            "KRS-BORROW", shelf)
        reject(helpers + "fun leak(): String { val b = fresh(); return title(b) }\nfun main() {}",
            "KRS-LIFETIME", shelf)
        reject(helpers + """
            fun choose(a: Book, b: Book, flag: Boolean): String {
                if (flag) return title(a)
                return title(b)
            }
            fun main() {}
        """.trimIndent(), "KRS-LIFETIME", shelf)
    }

    @Test fun stringParametersPropagateStaticRequirementsOnlyToRetainingCallers() {
        val helpers = """
            import rs.shelf.*
            fun show(s: String) { println(s) }
            fun keep(s: String) { store(s) }
            fun store(s: String) { retain(s) }
        """.trimIndent() + "\n"
        val code = run(helpers + """
            fun main() {
                val b = fresh()
                show(title(b))
                advance(b, 1)
                keep("permanent")
            }
        """.trimIndent(), "海风来信", shelf)
        assertContains(code, "_show(v0: &str)")
        assertContains(code, "_keep(v0: &'static str)")
        reject(helpers + "fun main() { val b = fresh(); keep(title(b)) }", "KRS-LIFETIME", shelf)
    }

    @Test fun rustCannotMutateAFixedScalarBinding() {
        val api = RustContract(1, "rs.ints", "fn increment(n: &mut i32) { *n += 1; }",
            emptyList(), listOf(RustFunction("increment", "increment", null,
                listOf(RustParameter("Int", Pass.MUT)), RustResult("Unit", Pass.COPY))))
        val prefix = "import rs.ints.*\nfun main() { "
        reject(prefix + "val n = 41; increment(n) }", "KRS-BORROW", api)
        run(prefix + "var n = 41; increment(n); println(n) }", "42", api)
    }

    /** Independent oracle for negative inputs. Only the test passes an unchecked plan to the emitter. */
    @Test fun compareNativeRejectionsWithRustc() = workspace { dir ->
        val samples = listOf(
            Triple("finish(b); checkRead(b, 40)", "KRS-MOVED", "E0382"),
            Triple("val t = title(b); advance(b, 2); checkTitle(t)", "KRS-BORROW", "E0502"),
            Triple("println(\"📚\"); updateBoth(b, b)", "KRS-BORROW", "E0499"),
            Triple("val r = advance(b, 2); checkRead(b, 42); checkRead(r, 42)", "KRS-BORROW", "E0502"),
            Triple("val t = title(b); retain(t)", "KRS-LIFETIME", "E0597"),
        )
        for ((body, own, native) in samples) {
            val text = "import rs.shelf.*\nfun main() { val b = fresh(); $body }"
            val error = reject(text, own, shelf)
            val ir = assertNotNull(analyze(request(text).sources, Bindings(shelf), mutableListOf()))
            val (plan, _) = inferOwnership(ir)
            val rust = RustEmitter(plan).emit(ir)
            dir.resolve("main.rs").writeText(rust.text)
            val target = validateRust("rustc", dir.toPath(), rust, false).single { it.severity == Severity.ERROR }
            assertEquals(native, target.code)
            assertNotNull(target.raw)
            assertNotNull(target.rendered)
            if (native != "E0597") assertEquals(target.location, error.location)
        }
    }
}
