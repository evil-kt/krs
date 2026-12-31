package dev.evilkt.krs

import dev.evilkt.krs.backend.RustEmitter
import dev.evilkt.krs.backend.validateRust
import dev.evilkt.krs.frontend.analyze
import dev.evilkt.krs.interop.Bindings
import dev.evilkt.krs.ownership.analyzeOwnership
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import kotlin.io.path.*

/** One request produces at most one published file. CHECK never touches the destination. */
class KrsCompiler(private val rustc: String = "rustc") {
    fun compile(request: CompileRequest): CompileResult {
        val diagnostics = mutableListOf<Diagnostic>()
        var generated: RustSource? = null
        var stage = Stage.INPUT
        try {
            val destination = validate(request)
            stage = Stage.CONTRACT
            val bindings = request.contract?.let(::Bindings)
            stage = Stage.K2
            val program = analyze(request.sources, bindings, diagnostics) ?: return CompileResult(diagnostics)
            stage = Stage.OWNERSHIP
            val plan = analyzeOwnership(program)
            val regions = plan.regions.reports()
            if (request.output == Output.CHECK) return CompileResult(diagnostics, regions = regions)
            stage = Stage.LOWERING
            val rust = RustEmitter(plan).emit(program)
            generated = rust

            stage = Stage.PUBLISH
            // Stage on the destination filesystem. A failed check or link cannot replace a good build.
            val work = if (destination == null) Files.createTempDirectory("krs-check-")
                else Files.createTempDirectory(destination.parent.createDirectories(), ".krs-")
            try {
                val source = work.resolve("main.rs")
                source.writeText(rust.text)
                stage = Stage.RUSTC
                diagnostics += validateRust(rustc, work, rust, request.output == Output.EXECUTABLE)
                if (destination == null || diagnostics.any { it.severity == Severity.ERROR })
                    return CompileResult(diagnostics, rust = rust, regions = regions)
                stage = Stage.PUBLISH
                val artifact = if (request.output == Output.RUST) source else work.resolve("app")
                Files.move(artifact, destination, ATOMIC_MOVE, REPLACE_EXISTING)
                return CompileResult(diagnostics, listOf(Artifact(request.output, destination)), rust, regions)
            } finally {
                work.toFile().deleteRecursively()
            }
        } catch (e: Rejection) {
            diagnostics += e.diagnostic
        } catch (e: IOException) {
            diagnostics += Diagnostic(stage, "KRS-IO", e.message ?: "I/O failure")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            diagnostics += Diagnostic(stage, "KRS-INTERRUPTED", "Compilation interrupted")
        } catch (e: RuntimeException) {
            diagnostics += Diagnostic(stage, "KRS-INTERNAL", "${e.javaClass.simpleName}: ${e.message}")
        }
        return CompileResult(diagnostics, rust = generated)
    }

    private fun validate(request: CompileRequest): Path? {
        fun fail(message: String): Nothing = throw Rejection(Diagnostic(Stage.INPUT, "KRS-INPUT", message))
        if (request.sources.isEmpty()) fail("Expected at least one Kotlin source")
        val names = mutableSetOf<String>()
        for (source in request.sources) {
            if (!source.path.endsWith(".kt")) fail("Expected a .kt source: ${source.path}")
            if (!names.add(source.path)) fail("Duplicate Kotlin source: ${source.path}")
        }
        if (request.output == Output.CHECK || request.output == Output.VERIFY) {
            if (request.destination != null) fail("check has no output file")
            return null
        }
        val output = request.destination?.toAbsolutePath()?.normalize() ?: fail("Missing output path")
        if (output.parent == null || output.isDirectory() || output.extension.equals("kt", ignoreCase = true))
            fail("Expected an output file distinct from Kotlin inputs: $output")
        if (output.exists() && !output.isRegularFile()) fail("Not a regular file: $output")
        return output
    }
}
