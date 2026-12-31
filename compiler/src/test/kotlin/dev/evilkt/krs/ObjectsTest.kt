package dev.evilkt.krs

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.*

internal fun File.execute(vararg command: String): List<String> {
    val process = ProcessBuilder(*command).directory(this).redirectErrorStream(true).start()
    try {
        assertTrue(process.waitFor(15, TimeUnit.SECONDS))
        val lines = process.inputStream.bufferedReader().readLines()
        assertEquals(0, process.exitValue(), lines.toString())
        return lines
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

internal fun workspace(test: (File) -> Unit) {
    val root = Files.createTempDirectory("krs M1 ").toFile()
    try { test(root) } finally { root.deleteRecursively() }
}

class ObjectsTest {
    private fun compare(source: String, expected: String) = workspace { dir ->
        val src = dir.resolve("Main.kt").apply { writeText(source) }
        val jar = dir.resolve("main.jar")
        val stdlib = File(Unit::class.java.protectionDomain.codeSource.location.toURI()).absolutePath
        assertEquals(ExitCode.OK, K2JVMCompiler().exec(System.err, "-no-stdlib", "-no-reflect",
            "-classpath", stdlib, "-d", jar.absolutePath, src.absolutePath))
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val jvm = dir.execute(java, "-cp", jar.absolutePath + File.pathSeparator + stdlib, "MainKt")
        assertEquals(expected.split(' '), jvm)
        val exe = dir.resolve("program")
        val request = CompileRequest(listOf(SourceFile(src.name, source)), Output.EXECUTABLE, exe.toPath())
        val result = KrsCompiler().compile(request)
        assertTrue(result.successful, result.diagnostics.toString())
        assertEquals(jvm, dir.execute(exe.absolutePath))
        assertContains(assertNotNull(result.rust).text, "#![forbid(unsafe_code)]")
    }

    @Test fun identityAndExplicitCopy() = compare(File("examples/identity/Main.kt").readText(),
        "true false true 42 false true true")

    @Test fun mutableFieldsAndOptionalValues() = compare("""
        class Box(var n: Int)
        data class Holder(var item: Box?, val count: Int?)
        fun bump(b: Box) { b.n += 1 }
        fun main() {
            val a = Box(40)
            val b = Box(40)
            println(a == b)
            println(a === b)
            val h = Holder(a, null)
            val c = h.copy(item = Box(40), count = 2)
            println(h == c)
            println(c.count!!)
            val old = h.item!!
            h.item = null
            println(h.item == null)
            println(c.item !== old)
            c.item = b
            println(c.item !== old)
            bump(old)
            println(old === old)
            println(old.n)
        }
    """.trimIndent(), "false false false 2 true true true true 41")

    @Test fun receiverIndexGetterDeltaSetterRunOnceInOrder() = compare("""
        class Position(var raw: Int) {
            var x: Int
                get() { println(3); return raw }
                set(v) { println(5); raw = v }
        }
        class Row(val position: Position)
        fun rows(): Array<Row> { println(1); return arrayOf(Row(Position(40))) }
        fun next(): Int { println(2); return 0 }
        fun delta(): Int { println(4); return 2 }
        fun main() {
            val r = rows()
            r[next()].position.x += delta()
            println(r[0].position.raw)
            val items = intArrayOf(40)
            items[next()] += delta()
            println(items[0])
        }
    """.trimIndent(), "1 2 3 4 5 42 2 4 42")

    @Test fun customBackingFieldAndCopyDefaults() = compare("""
        class Meter {
            var current = 7
                get() { println(1); return field }
                set(v) { println(2); field = v }
        }
        data class PairOfInts(var a: Int, val b: Int)
        fun change(p: PairOfInts): Int { p.a = 42; return 0 }
        fun main() {
            val m = Meter()
            m.current++
            println(m.current)
            val p = PairOfInts(1, 3)
            val other = p.copy(b = change(p))
            println(other.a)
            println(other.b)
        }
    """.trimIndent(), "1 2 1 8 42 0")

    @Test fun containerEqualityAndReplacement() = compare("""
        class Entry(var n: Int)
        data class Page(val cells: Array<Entry>)
        fun main() {
            val a = Entry(40)
            val rows = arrayOf(a)
            val page = Page(rows)
            check(page == page)
            println(page == Page(arrayOf(Entry(40))))
            page.cells[0].n += 2
            println(page.cells[0].n)
            page.cells[0] = Entry(7)
            println(page.cells[0].n)
            val list = mutableListOf(40)
            list[0] += 2
            println(list == mutableListOf(42))
            println(list === mutableListOf(42))
        }
    """.trimIndent(), "false 42 7 true false")

    @Test fun unprovedCyclesAndStructuralChangesAreRejected() {
        for ((source, code) in listOf(
            "class Loop(val next: Loop)\nfun main() {}" to "KRS-CYCLE",
            "class Item(val n: Int)\nfun main() { val xs = mutableListOf(Item(42)); val item = xs[0]; xs.clear(); println(item.n) }" to "KRS-BORROW"
        )) {
            val result = KrsCompiler().compile(CompileRequest(listOf(SourceFile("Input.kt", source))))
            val error = result.diagnostics.single { it.severity == Severity.ERROR }
            assertEquals(code, error.code, error.format())
            assertNotNull(error.location)
            assertNull(result.rust)
        }
    }
}
