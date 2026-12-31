package dev.evilkt.krs

import dev.evilkt.krs.cli.runCli
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.*
import kotlin.test.*

class CompilerTest {
    private val compiler = KrsCompiler()

    private fun inProject(test: (Path) -> Unit) {
        val root = Files.createTempDirectory("krs test ")
        try {
            test(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun run(binary: Path): List<String> {
        val proc = ProcessBuilder(binary.toString()).redirectErrorStream(true).start()
        try {
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS))
            val text = proc.inputStream.bufferedReader().readLines()
            assertEquals(0, proc.exitValue(), text.toString())
            return text
        } finally {
            if (proc.isAlive) proc.destroyForcibly()
        }
    }

    private fun cli(status: Int, vararg args: String): String {
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        val actual = runCli(args.toList(), PrintStream(stdout), PrintStream(stderr))
        assertEquals(status, actual, stderr.toString())
        if (status != 0) assertEquals("", stdout.toString())
        return stderr.toString().trim()
    }

    @Test fun successfulFailedThenCorrectedBuildsAreIsolated() = inProject { root ->
        val file = root.resolve("Main.kt")
        val app = root.resolve("out dir/twice")
        fun program(value: String) = "fun twice(x: Int) = x + x\nfun main() { println(twice($value)) }"
        fun compile() = compiler.compile(CompileRequest(
            listOf(SourceFile(file.toString(), file.readText())), Output.EXECUTABLE, app
        ))
        file.writeText(program("21"))
        val first = compile()
        assertTrue(first.successful, first.diagnostics.toString())
        assertEquals(listOf(Artifact(Output.EXECUTABLE, app)), first.artifacts)
        assertEquals(listOf("42"), run(app))
        val bytes = app.readBytes()

        for ((input, stage, code) in listOf(
            Triple(program("\"oops\""), Stage.K2, "ARGUMENT_TYPE_MISMATCH"),
            Triple("fun main() { val n = Any(); println(n) }", Stage.LOWERING, "KRS-UNSUPPORTED"),
            Triple("fun twice(x: Int) = x + x", Stage.OWNERSHIP, "KRS-MAIN"),
        )) {
            file.writeText(input)
            val failed = compile()
            assertFalse(failed.successful)
            assertTrue(failed.artifacts.isEmpty())
            val error = failed.diagnostics.single { it.severity == Severity.ERROR }
            assertEquals(code, error.code, error.toString())
            assertEquals(stage, error.stage)
            assertEquals(file.toString(), error.location?.path)
            assertEquals(failed.diagnostics.joinToString("\n") { it.format() },
                cli(1, "compile", file.toString(), "-o", app.toString()))
            assertContentEquals(bytes, app.readBytes())
            assertEquals(listOf("42"), run(app))
            assertEquals(listOf(app), app.parent.listDirectoryEntries())
        }
        file.writeText(program("22"))
        cli(0, "compile", file.toString(), "-o", app.toString())
        assertEquals(listOf("44"), run(app))
    }

    @Test fun resolvesAcrossFilesAndPreservesArgumentOrderAndOverflow() = inProject { root ->
        val a = SourceFile("a/Lib.kt", "package a\nfun twice(x: Int) = x + x")
        val b = SourceFile("b/Lib.kt", "package b\nfun twice(x: Int) = x + 1")
        val main = SourceFile("Main.kt", """
            import a.twice as doubleIt
            import b.twice as next
            fun main() {
                val x = doubleIt(21)
                println(x)
                println(next(21))
                println(first(right = echo(1), left = echo(2)))
                println(first(2147483647))
            }
            fun echo(n: Int): Int {
                println(n)
                return n
            }
            fun first(n: Int) = n + 1
            fun first(left: Int, right: Int) = left
        """.trimIndent())
        val app = root.resolve("order")
        val request = CompileRequest(listOf(b, main, a), Output.EXECUTABLE, app)
        val result = compiler.compile(request)
        assertTrue(result.successful, result.diagnostics.toString())
        assertEquals(listOf("42", "22", "1", "2", "2", "-2147483648"), run(app))
        val rust = assertNotNull(result.rust)
        assertContains(rust.text, "#![forbid(unsafe_code)]")
        assertContains(rust.text, ".wrapping_add(")
        assertEquals(setOf(a.path, b.path, main.path), rust.mappings.map { it.source.path }.toSet())
        val check = compiler.compile(CompileRequest(request.sources.reversed(), Output.VERIFY))
        assertTrue(check.successful, check.diagnostics.toString())
        assertEquals(rust, check.rust)
        assertTrue(check.artifacts.isEmpty())
    }

    @Test fun checkAndRustOutputUseTheSameTargetValidation() = inProject { root ->
        val input = root.resolve("src").createDirectory().resolve("Main.kt")
        val rs = root.resolve("app.rs")
        input.writeText("fun main() = println(42)")
        cli(0, "check", input.parent.toString())
        assertEquals(listOf(input), input.parent.listDirectoryEntries())
        cli(0, "compile", input.toString(), "-o", rs.toString())
        val good = rs.readText()
        assertContains(good, "fn main()")
        assertContains(good, "println!")
        input.writeText("// 🎯\r\nfun twice(x: Int) = x + x")
        val expected = cli(1, "check", input.toString())
        assertContains(expected, "$input:2:1: error [KRS-MAIN]")
        assertEquals(expected, cli(1, "compile", input.toString(), "-o", rs.toString()))
        assertEquals(good, rs.readText())
    }

    @Test fun offsetsReferToOriginalUtf16Buffer() {
        val code = "import java.util.Date // 📚\r\nfun main() { /*🌙*/ val 数字 = Date() }"
        val diagnostic = compiler.compile(CompileRequest(listOf(SourceFile("示例.kt", code))))
            .diagnostics.single { it.severity == Severity.ERROR }
        val span = assertNotNull(diagnostic.location)
        assertEquals(Stage.LOWERING, diagnostic.stage)
        assertEquals(2, span.line)
        assertEquals(code.indexOf("Date()"), span.start)
        assertEquals("Date()", code.substring(span.start, span.end))
        assertEquals(code.indexOf("Date()") - code.indexOf('\n'), span.column)
    }

    @Test fun rejectsMissingToolAndInvalidRequestsWithoutPublishing() = inProject { root ->
        val src = SourceFile("Example.kt", "fun main() { println(42) }")
        val target = root.resolve("last.rs")
        target.writeText("previous")
        val request = CompileRequest(listOf(src), Output.RUST, target)
        val unavailable = KrsCompiler(root.resolve("absent-rustc").toString()).compile(request)
        assertEquals("KRS-RUSTC", unavailable.diagnostics.single().code)
        assertEquals("previous", target.readText())
        assertFalse(compiler.compile(request.copy(destination = root.resolve("Source.kt"))).successful)
        assertFalse(compiler.compile(request.copy(sources = listOf(src, src))).successful)
        assertFalse(compiler.compile(CompileRequest(emptyList())).successful)
        assertContains(cli(2, "check", "-o", "out"), "Usage:")
        assertContains(cli(2, "compile", root.toString()), "No .kt files")
    }
}
