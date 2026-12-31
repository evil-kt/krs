package dev.evilkt.krs.lifetimes

import dev.evilkt.krs.*
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.random.Random
import kotlin.test.*

class LifecycleExperimentTest {
    private val seed = 60219

    /** Max RSS includes the entire process. Report it when the host has a supported time tool. */
    private fun File.measure(label: String, vararg command: String): Pair<String, Long?> {
        val os = System.getProperty("os.name")
        val mac = os.startsWith("Mac")
        val tool = File("/usr/bin/time")
        val log = resolve("$label-memory.txt")
        val timed = if (tool.canExecute() && (mac || os == "Linux"))
            invokeTool(tool.path, if (mac) "-l" else "-v", "-o", log.absolutePath, *command, success = false)
        else null
        val output = if (timed?.exit == 0) timed else invokeTool(*command)
        val report = if (log.exists()) log.readText() else ""
        val rss = if (mac) Regex("""(\d+)\s+maximum resident set size""").find(report)?.groupValues?.get(1)?.toLong()
        else Regex("""Maximum resident set size \(kbytes\):\s+(\d+)""").find(report)?.groupValues?.get(1)?.toLong()?.times(1024)
        resolve("$label.txt").writeText(output.text)
        return output.text to rss
    }

    @Test fun graphsHandlesAndResumption() {
        val dir = prepare("lifetimes", "stress")
        val random = Random(seed)
        val constants = List(32) { random.nextInt(-20, 21) to random.nextInt(4) }
        val source = dir.resolve("Graph.kt")
        val expected = mutableListOf((7 + 4094 * 4095 / 2).toString())
        source.appendText(buildString {
            appendLine("fun main() {")
            appendLine("    graph()")
            for ((n, limit) in constants) {
                val name = "input" + random.nextInt(1000000)
                appendLine("    val $name = $n")
                val call = if (random.nextBoolean()) "step($name)" else "step($name + 0)"
                appendLine("    println(runTask($limit) { $call })")
                if (limit > 0) {
                    if (limit > 1 && n < 0) expected += "-2"
                    if (limit > 2 && n >= 0) expected += n.toString()
                    expected += "-1"
                }
                expected += (limit > 2 || limit == 2 && n < 0).toString()
            }
            appendLine("    handles(4096)")
            appendLine("}")
        })
        expected += listOf("4096", "4096")
        val contract = RustContract.load(dir.resolve("meter.json").toPath())
        val binary = dir.resolve(executable("graph"))
        val started = System.nanoTime()
        val result = KrsCompiler().compile(CompileRequest(listOf(SourceFile("Graph.kt", source.readText())),
            Output.EXECUTABLE, binary.toPath(), contract))
        val nativeMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(result.successful, result.diagnostics.joinToString { it.format() })
        val rust = assertNotNull(result.rust).text
        dir.resolve("graph.rs").writeText(rust)
        assertEquals(4096, result.regions.single().capacity)
        assertEquals(1, Regex("Rc::clone").findAll(rust).count())
        assertFalse(".clone()" in rust)
        val (native, nativePeak) = dir.measure("native", binary.absolutePath)
        assertEquals(expected, native.trimEnd().lines())

        val jar = dir.resolve("reference.jar")
        val stdlib = File(Unit::class.java.protectionDomain.codeSource.location.toURI()).absolutePath
        val log = ByteArrayOutputStream()
        val beforeJvm = System.nanoTime()
        val exit = PrintStream(log).use { messages ->
            K2JVMCompiler().exec(messages, "-jvm-target", "21", "-no-stdlib", "-no-reflect", "-classpath", stdlib,
                "-d", jar.absolutePath, source.absolutePath, dir.resolve("Tasks.kt").absolutePath, dir.resolve("Meter.kt").absolutePath)
        }
        val jvmMs = (System.nanoTime() - beforeJvm) / 1_000_000
        assertEquals(ExitCode.OK, exit, log.toString())
        val java = File(System.getProperty("java.home"), "bin/${executable("java")}")
        val (jvm, jvmPeak) = dir.measure("jvm", java.path, "-cp", jar.absolutePath + File.pathSeparator + stdlib, "GraphKt")
        assertEquals(jvm.lines(), native.lines())
        dir.resolve("metrics.tsv").writeText(
            "target\tcompile_ms\tpeak_rss_bytes\tnodes\texplicit_duplicate_calls\tseed\tcases\tlines\n" +
                "krs\t$nativeMs\t${nativePeak ?: "NA"}\t4096\t4096\t$seed\t${constants.size}\t${expected.size}\n" +
                "jvm\t$jvmMs\t${jvmPeak ?: "NA"}\t4096\t4096\t$seed\t${constants.size}\t${expected.size}\n")
    }

    @Test fun diagnosticMutations() {
        val dir = prepare("lifetimes", "negative")
        val log = dir.resolve("diagnostics.tsv")
        log.writeText("code\tline\tcolumn\twitnesses\n")
        val checker = KrsCompiler("no-rustc")
        val random = Random(seed)
        repeat(8) { i ->
            val name = "value" + random.nextInt(1000000)
            val prefix = "import krs.concurrent.*\nclass Payload(val n: Int)\nfun main() {\n    val $name = Payload($i)\n"
            val move = if (i % 2 == 0) "moveToWorker { println($name.n) }" else "runTask { yieldNow(); println($name.n) }"
            val code = prefix + "    $move\n    println($name.n)\n}"
            dir.resolve("Move$i.kt").writeText(code)
            val request = CompileRequest(listOf(SourceFile("Move$i.kt", code)))
            val result = checker.compile(request)
            val error = result.diagnostics.first { it.severity == Severity.ERROR }
            assertEquals("KRS-MOVED", error.code, error.format())
            val site = assertNotNull(error.location)
            assertEquals(6, site.line)
            assertTrue(error.related.any { it.line == 5 })
            assertNull(result.rust)
            log.appendText("${error.code}\t${site.line}\t${site.column}\t${error.related.size}\n")
        }
    }
}
