package dev.evilkt.krs.cycles

import dev.evilkt.krs.*
import java.io.File
import kotlin.test.*

class CycleTest {
    private fun sources(dir: File, name: String) = listOf("Node.kt", name).map {
        SourceFile(it, dir.resolve(it).readText())
    }

    @Test fun identityAndDestruction() {
        val dir = prepare("cycles", "rings")
        val target = dir.resolve("Rings.rs")
        val result = KrsCompiler().compile(CompileRequest(sources(dir, "Rings.kt"), Output.RUST, target.toPath()))
        assertTrue(result.successful, result.diagnostics.joinToString { it.format() })
        val rust = target.readText()
        assertEquals(rust, result.rust!!.text)
        assertEquals(listOf(1, 3), result.regions.filter { it.function == "localLoops" }.map { it.capacity })
        assertEquals(2, result.regions.single { it.function == "makeRing" }.capacity)
        dir.resolve("decisions.txt").writeText(result.regions.joinToString("\n"))
        for (token in listOf("Rc<", "Rc::", "Arc<", "Arc::", "Weak<", "Weak::", "RefCell", "leak(", "forget(", "DROPPED")) {
            assertFalse(token in rust, "Unexpected $token in generated program")
        }
        assertContains(rust, "#![forbid(unsafe_code)]")
        val expected = "true true false 17 10 20 10 true false true 42 10 true true false 5".split(' ')
        dir.comparePrograms("RingsKt", listOf("Node.kt", "Rings.kt"), "Rings.rs", expected)

        // The executable source remains uninstrumented. Resolve private names for the test crate only.
        val aliases = listOf("makeRing", "localLoops").joinToString("\n") { name ->
            val symbol = Regex("fn (krs_[0-9]+_$name)\\(").find(rust)!!.groupValues[1]
            "use $symbol as f_$name;"
        }
        dir.resolve("lifetime.rs").writeText(rust + "\n$aliases\ninclude!(\"drop_test.rs\");\n")
        dir.rustTests("lifetime.rs", 3)
    }

    @Test fun rejectUnprovedRegions() {
        val dir = prepare("cycles", "negative")
        val compiler = KrsCompiler("/missing/no-rustc")
        val failures = mapOf("BadStore" to "3:5 KRS-CYCLE-01", "BadLink" to "2:5 KRS-CYCLE-02",
            "BadGrowth" to "5:9 KRS-CYCLE-03")
        for ((name, expected) in failures) {
            val target = dir.resolve("$name.rs")
            val request = CompileRequest(sources(dir, "$name.kt"), Output.RUST, target.toPath())
            val result = compiler.compile(request)
            val error = result.diagnostics.single { it.severity == Severity.ERROR }
            assertEquals(Stage.OWNERSHIP, error.stage)
            assertEquals(expected.substringAfter(' '), error.code)
            assertEquals(expected.substringBefore(' '), "${error.location!!.line}:${error.location!!.column}")
            assertTrue(error.related.size >= 2)
            assertNull(result.rust)
            assertTrue(result.artifacts.isEmpty())
            assertFalse(target.exists())
            dir.resolve("diagnostics.txt").appendText("${error.format()}\n")
        }
    }
}
