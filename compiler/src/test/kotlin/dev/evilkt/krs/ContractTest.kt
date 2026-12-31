package dev.evilkt.krs

import dev.evilkt.krs.cli.runCli
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path
import kotlin.test.*

class ContractTest {
    @Test fun genericBuilderOwnsEachNativeElementUntilDrop() {
        val binding = RustContract(1,"rs.tokens","""
            struct Token(i32);
            impl Drop for Token {
                fn drop(&mut self) { println!("dropped {}",self.0); }
            }
            impl Token { fn value(&self)->i32 { self.0 } }
            fn create(n:i32)->Token { println!("created {}",n); Token(n) }
        """.trimIndent(),listOf(RustType("Token",RustKind.OWNED)),listOf(
            RustFunction("create","create",null,listOf(RustParameter("Int",Pass.COPY)),RustResult("Token",Pass.MOVE)),
            RustFunction("value","value",RustParameter("Token",Pass.READ),emptyList(),RustResult("Int",Pass.COPY))))
        execute("""
            import rs.tokens.*
            fun main() {
                val values = buildList<Token> { add(create(20)); add(create(22)) }
                println(values[0].value() + values[1].value())
            }
        """.trimIndent(),binding,listOf("created 20","created 22","42","dropped 20","dropped 22"))
        failure("""
            import rs.tokens.*
            fun main() {
                val token = create(7)
                val values = buildList<Token> { add(token) }
                println(token.value())
                println(values.size)
            }
        """.trimIndent(),binding,"KRS-MOVED")
        failure("""
            import rs.tokens.*
            fun main() {
                val items=mutableListOf(create(7))
                val first=items[0]
                items.add(create(8))
                println(first.value())
            }
        """.trimIndent(),binding,"KRS-BORROW")
    }
    private val compiler = KrsCompiler()
    private val shelf = RustContract.load(Path.of("experiments/interop/shelf.json"))
    private val reader = RustContract.load(Path.of("examples/native/reader.json"))

    private fun failure(text: String, contract: RustContract, code: String): Diagnostic {
        val output = if (code.startsWith("E")) Output.VERIFY else Output.CHECK
        val result = compiler.compile(CompileRequest(listOf(SourceFile("Input.kt", text)), output, contract = contract))
        assertFalse(result.successful)
        assertTrue(result.artifacts.isEmpty())
        return result.diagnostics.first { it.severity == Severity.ERROR }.also {
            assertEquals(code, it.code, result.diagnostics.toString())
        }
    }

    private fun execute(text: String, contract: RustContract, expected: List<String>) = workspace { dir ->
        val exe = dir.resolve("native")
        val result = compiler.compile(CompileRequest(listOf(SourceFile("Input.kt", text)), Output.EXECUTABLE, exe.toPath(), contract))
        assertTrue(result.successful, result.diagnostics.toString())
        assertEquals(expected, dir.execute(exe.absolutePath))
    }

    @Test fun receiverReborrowAndCopyWitness() {
        execute(File("examples/native/Main.kt").readText(), reader, listOf("42", "11", "7", "7"))
        val withoutCopy = reader.copy(source = reader.source.replace("#[derive(Clone, Copy)]", ""))
        val error = failure("fun main() {}", withoutCopy, "E0277")
        assertEquals(Stage.RUSTC, error.stage)
        assertContains(error.rendered!!, "Copy")
        assertNull(error.location)
    }

    @Test fun moveThroughAliasInvalidatesTheOriginal() {
        val code = """
            import rs.shelf.*
            import rs.shelf.finish as publish
            fun main() {
                val b = fresh()
                val alias = b
                publish(alias)
                checkRead(b, 40)
            }
        """.trimIndent()
        val error = failure(code, shelf, "KRS-MOVED")
        assertEquals(code.lastIndexOf("b,"), error.location!!.start)
        assertEquals(Stage.OWNERSHIP, error.stage)
        assertTrue(error.related.any { it.start == code.indexOf("b\n", code.indexOf("val alias")) }, error.format())
    }

    @Test fun subobjectWithTheSameTypeKeepsItsOwnIdentity() {
        val methods = listOf(
            RustFunction("root", "root", null, emptyList(), RustResult("Tree", Pass.MOVE)),
            RustFunction("child", "child", RustParameter("Tree", Pass.MUT), emptyList(), RustResult("Tree", Pass.MUT, 0)),
            RustFunction("increment", "increment", RustParameter("Tree", Pass.MUT), emptyList(), RustResult("Unit", Pass.COPY)),
            RustFunction("value", "value", RustParameter("Tree", Pass.READ), emptyList(), RustResult("Int", Pass.COPY)),
        )
        val binding = RustContract(1, "rs.tree", """
            struct Tree(i32, Option<Box<Tree>>);
            fn root() -> Tree { Tree(1, Some(Box::new(Tree(41, None)))) }
            impl Tree {
                fn child(&mut self) -> &mut Tree { self.1.as_deref_mut().unwrap() }
                fn increment(&mut self) { self.0 += 1; }
                fn value(&self) -> i32 { self.0 }
            }
        """.trimIndent(), listOf(RustType("Tree", RustKind.OWNED)), methods)
        execute("""
            import rs.tree.*
            fun main() {
                val parent = root()
                val child = parent.child()
                child.increment()
                println(child.value())
                println(parent.value())
            }
        """.trimIndent(), binding, listOf("42", "1"))
        failure("""
            import rs.tree.*
            fun main() {
                val parent = root()
                val child = parent.child()
                println(parent.value())
                child.increment()
            }
        """.trimIndent(), binding, "KRS-BORROW")
    }

    @Test fun growWhileBorrowingAnElementIsRejected() {
        val code = """
            import rs.reader.*
            fun main() {
                val shelf = library()
                val saved = shelf.at(0)
                shelf.append()
                println(saved.pages())
            }
        """.trimIndent()
        val error = failure(code, reader, "KRS-BORROW")
        assertEquals(5, error.location!!.line)
        assertTrue(error.related.any { it.line == 4 })
        assertTrue(error.related.any { it.line == 6 })
    }

    @Test fun preciseUtf16DiagnosticsAcrossNativeAndKotlinUnicode() = workspace { dir ->
        val input = dir.resolve("借用.kt")
        val text = "import rs.shelf.*\r\nfun main() { val 图书 = fresh(); println(\"中文📚\"); updateBoth(图书, 图书) }"
        input.writeText(text)
        val cliTarget = dir.resolve("app.rs").apply { writeText("unchanged") }
        val req = CompileRequest(listOf(SourceFile(input.path, text)), Output.RUST, cliTarget.toPath(), shelf)
        val result = compiler.compile(req)
        val error = result.diagnostics.single { it.severity == Severity.ERROR }
        assertEquals("KRS-BORROW", error.code)
        val primary = assertNotNull(error.location)
        val start = text.lastIndexOf("图书")
        assertEquals(SourceSpan(input.path, start, start + 2, 2, start - text.indexOf('\n')), primary)
        assertTrue(error.related.any { it.start == text.indexOf("图书,") && it.end == it.start + 2 }, error.format())
        assertEquals(Stage.OWNERSHIP, error.stage)
        assertNull(result.rust)
        assertNull(error.raw)

        val sink = ByteArrayOutputStream()
        val status = runCli(listOf("compile", "--contract", "experiments/interop/shelf.json", input.path,
            "-o", cliTarget.path), err = PrintStream(sink))
        assertEquals(1, status)
        assertEquals(result.diagnostics.joinToString("\n") { it.format() }, sink.toString().trim())
        assertEquals("unchanged", cliTarget.readText())
    }

    @Test fun noImplicitCopyWhenTheContractRequiresConsumption() {
        val sink = RustFunction("consume", "consume", null, listOf(RustParameter("Ticket", Pass.MOVE)),
            RustResult("Unit", Pass.COPY))
        val opaque = reader.copy(
            source = reader.source + "\nfn consume(_: Ticket) {}",
            types = listOf(RustType("Ticket", RustKind.OWNED)),
            functions = listOf(RustFunction("stamp", "stamp", null, emptyList(), RustResult("Ticket", Pass.MOVE)), sink)
        )
        failure("import rs.reader.*\nfun main() { val t = stamp(); consume(t); consume(t) }", opaque, "KRS-MOVED")
    }

    @Test fun staticRetentionAndLifetimeValidation() {
        execute("import rs.shelf.*\nfun main() { retain(\"常量📚\") }", shelf, emptyList())
        execute("import rs.shelf.*\nfun main() { val b = fresh(); println(title(b) == \"海风来信\") }",
            shelf, listOf("true"))
        val code = "import rs.shelf.*\nfun main() { val b = fresh(); retain(title(b)) }"
        failure(code, shelf, "KRS-LIFETIME")
        val select = RustFunction("select", "select", null, List(2) { RustParameter("Book", Pass.READ) },
            RustResult("Book", Pass.READ, 0))
        val mismatched = shelf.copy(functions = shelf.functions + select,
            source = shelf.source + "\nfn select<'b>(_: &Book, b: &'b Book) -> &'b Book { b }")
        val error = failure("fun main() {}", mismatched, "E0621")
        assertNotNull(error.raw)
        assertEquals(Stage.RUSTC, error.stage)
    }

    @Test fun invalidContractsFailBeforeCodeGeneration() = workspace { dir ->
        val invalid = listOf(
            shelf.copy(version = 2),
            shelf.copy(functions = shelf.functions + shelf.functions.first()),
            shelf.copy(types = emptyList()),
            shelf.copy(functions = listOf(RustFunction("bad", "bad", null, listOf(RustParameter("Book", Pass.READ)),
                RustResult("Book", Pass.MUT, 0)))),
            shelf.copy(functions = listOf(RustFunction("bad", "bad", null, emptyList(), RustResult("Book", Pass.READ, 7)))),
            shelf.copy(functions = listOf(RustFunction("bad", "bad", null, emptyList(), RustResult("Book", Pass.COPY)))),
        )
        for (contract in invalid) {
            assertEquals(Stage.CONTRACT, failure("fun main() {}", contract, "KRS-CONTRACT").stage)
        }
        val json = File("experiments/interop/shelf.json").readText().replace("\"READ\"", "\"UNSPECIFIED\"")
        val invalidFile = dir.resolve("bad.json").apply { writeText(json) }
        val err = ByteArrayOutputStream()
        assertEquals(1, runCli(listOf("check", "--contract", invalidFile.path, "examples/twice"), err = PrintStream(err)))
        assertContains(err.toString(), "KRS-CONTRACT")
    }
}
