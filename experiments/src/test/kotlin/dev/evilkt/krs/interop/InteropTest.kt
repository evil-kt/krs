package dev.evilkt.krs.interop

import dev.evilkt.kcore.compiler.Source
import dev.evilkt.kcore.jvm.KotlinSourceSession
import dev.evilkt.krs.*
import org.jetbrains.kotlin.psi.KtNamedFunction
import kotlin.test.*

class InteropTest {
    @Test fun neighborModels() {
        prepare("interop", "models").rustTests("models.rs", 5)
    }

    @Test fun nativeCalls() {
        val dir = prepare("interop", "calls")
        val contract = RustContract.load(dir.resolve("shelf.json").toPath())
        val input = Source("Cases.kt", dir.resolve("Cases.kt").readText())
        val cases = KotlinSourceSession().use { session ->
            session.files(listOf(input)).getValue(input.path).declarations
                .filterIsInstance<KtNamedFunction>().associate { it.name!! to it.textRange }
        }
        val errors = mapOf(
            "after_move" to ("KRS-MOVED" to "checkRead(b, 40)"),
            "read_across_write" to ("KRS-BORROW" to "advance(b, 2)"),
            "duplicate_mut" to ("KRS-BORROW" to "updateBoth(b, b)"),
            "mut_result_live" to ("KRS-BORROW" to "checkRead(b, 42)"),
            "escaping" to ("KRS-LIFETIME" to "retain(t)"),
        )
        assertEquals(errors.keys + setOf("last_use", "two_books", "shared_position"), cases.keys)
        val compiler = KrsCompiler()
        for (name in cases.keys) {
            // Mask the other independent programs without shifting the original Kotlin offsets.
            val buffer = input.text.toCharArray()
            for ((other, range) in cases) if (other != name) {
                for (i in range.startOffset until range.endOffset) if (buffer[i] != '\n') buffer[i] = ' '
            }
            val src = SourceFile(input.path, buffer.concatToString() + "\nfun main() { $name() }\n")
            val target = dir.resolve(executable(name))
            val result = compiler.compile(CompileRequest(listOf(src), Output.EXECUTABLE, target.toPath(), contract))
            val expected = errors[name]
            if (expected == null) {
                assertTrue(result.successful, result.diagnostics.toString())
                val rust = assertNotNull(result.rust, "$name: ${result.diagnostics}")
                dir.resolve("$name.rs").writeText(rust.text)
                dir.resolve("$name.map").writeText(rust.mappings.joinToString("\n") {
                    "${it.start}..${it.end}\t${it.source.path}:${it.source.line}:${it.source.column}"
                })
                dir.invokeTool(target.absolutePath)
            } else {
                assertFalse(target.exists())
                val error = result.diagnostics.single { it.severity == Severity.ERROR }
                assertEquals(Stage.OWNERSHIP, error.stage)
                assertNull(result.rust)
                assertEquals(expected.first, error.code, error.format())
                val location = assertNotNull(error.location)
                assertEquals(expected.second, input.text.lines()[location.line - 1].trim())
                dir.resolve("diagnostics.txt").appendText("$name\n${error.format()}\n")
            }
        }
    }
}
