package dev.evilkt.krs

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Each case owns a separate build directory. Source fixtures are never compiler outputs. */
internal fun prepare(fixture: String, case: String): File {
    val dir = File(System.getProperty("krs.results")).resolve(fixture).resolve(case)
    if (dir.exists()) check(dir.deleteRecursively())
    check(File(fixture).copyRecursively(dir))
    return dir
}

internal data class Outcome(val exit: Int, val text: String)

internal fun File.invokeTool(vararg command: String, success: Boolean = true): Outcome {
    val log = resolve("process.log")
    val process = ProcessBuilder(*command).directory(this).redirectErrorStream(true).redirectOutput(log).start()
    if (!process.waitFor(90, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        error("Timeout in $name: ${command.joinToString(" ")}")
    }
    val result = Outcome(process.exitValue(), log.readText())
    if (success) check(result.exit == 0) { "${command.joinToString(" ")}\n${result.text}" }
    return result
}

private val windows = System.getProperty("os.name").startsWith("Windows")
internal fun executable(name: String): String = if (windows) "$name.exe" else name

internal fun File.rustTests(source: String, count: Int) {
    val exe = executable("rust-tests")
    invokeTool("rustc", "--edition=2024", "--test", source, "-o", exe)
    val text = invokeTool(resolve(exe).absolutePath, "--test-threads=1").text
    resolve("rust-tests.txt").writeText(text)
    assertTrue("test result: ok. $count passed;" in text, text)
}

/** Use the same pinned K2 distribution for the JVM reference and the kCore frontend. */
internal fun File.comparePrograms(main: String, sources: List<String>, rust: String, expected: List<String>) {
    val stdlib = File(Unit::class.java.protectionDomain.codeSource.location.toURI()).absolutePath
    val jar = resolve("reference.jar")
    val log = ByteArrayOutputStream()
    val exit = PrintStream(log).use { messages ->
        K2JVMCompiler().exec(
            messages, "-jvm-target", "21", "-no-stdlib", "-no-reflect", "-classpath", stdlib, "-d", jar.absolutePath,
            *sources.map { resolve(it).absolutePath }.toTypedArray()
        )
    }
    assertEquals(ExitCode.OK, exit, log.toString())
    val java = File(System.getProperty("java.home"), "bin/${executable("java")}")
    val jvmText = invokeTool(java.absolutePath, "-cp", jar.absolutePath + File.pathSeparator + stdlib, main).text
    resolve("jvm.txt").writeText(jvmText)
    assertEquals(expected, jvmText.trimEnd().lines())

    val program = executable("native-program")
    invokeTool("rustfmt", "--edition", "2024", rust)
    invokeTool("rustc", "--edition=2024", rust, "-o", program)
    val rustText = invokeTool(resolve(program).absolutePath).text
    resolve("rust.txt").writeText(rustText)
    assertEquals(expected, rustText.trimEnd().lines())
    assertEquals(jvmText.lines(), rustText.lines())
}
