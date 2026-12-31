package dev.evilkt.krs.backend

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.evilkt.krs.*
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.*

internal fun validateRust(
    command: String,
    work: Path,
    rust: RustSource,
    link: Boolean,
): List<Diagnostic> {
    val args = mutableListOf(command, "--edition=2024", "--crate-name=krs_app", "--crate-type=bin", "--error-format=json")
    if (!link) args += "--emit=metadata"
    args += listOf("main.rs", "-o", if (link) "app" else "check.rmeta")
    val log = work.resolve("rustc.log")
    val process = try {
        ProcessBuilder(args).directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
    } catch (e: IOException) {
        return listOf(Diagnostic(Stage.RUSTC, "KRS-RUSTC", "Cannot start $command: ${e.message}"))
    }
    try {
        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            return listOf(Diagnostic(Stage.RUSTC, "KRS-TIMEOUT", "rustc timed out"))
        }
    } finally {
        if (process.isAlive) process.destroyForcibly().waitFor()
    }
    val output = log.readText()
    val diagnostics = output.lineSequence().mapNotNull { line ->
        val json = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() ?: return@mapNotNull null
        if (json.get("level")?.asString !in listOf("warning", "error")) return@mapNotNull null
        // rustc also sends a final count with no spans or code.
        if (json.getAsJsonArray("spans").isEmpty && json["code"].isJsonNull) return@mapNotNull null
        rustDiagnostic(json, rust, line)
    }.toMutableList()
    if (process.exitValue() != 0 && diagnostics.none { it.severity == Severity.ERROR }) {
        diagnostics += Diagnostic(Stage.RUSTC, "KRS-RUSTC", "rustc failed (exit ${process.exitValue()})",
            rendered = output.ifBlank { null })
    }
    return diagnostics
}

internal fun rustDiagnostic(data: JsonObject, rust: RustSource, raw: String, generated: Path? = null): Diagnostic {
    val spans = data.getAsJsonArray("spans").map { it.asJsonObject }
    fun map(span: JsonObject): Mapping? {
        val file = span["file_name"].asString
        if (generated == null && file != "main.rs" || generated != null && file != generated.toString()) return null
        val start = span["byte_start"].asInt
        val end = span["byte_end"].asInt
        return rust.mappings.asSequence()
            .filter { it.start <= start && start < it.end && end <= it.end }
            .minByOrNull { it.end - it.start }
    }
    val primary = spans.firstOrNull { it["is_primary"].asBoolean }?.let(::map)?.source
    val related = spans.mapNotNull(::map).flatMap { listOf(it.source) + it.aliases }
    val code = data["code"].takeUnless { it.isJsonNull }?.asJsonObject?.get("code")?.asString
    return Diagnostic(
        Stage.RUSTC, code ?: "KRS-RUSTC", data["message"].asString, primary,
        related.distinct().filterNot { it == primary },
        if (data["level"].asString == "error") Severity.ERROR else Severity.WARNING,
        data["rendered"]?.takeUnless { it.isJsonNull }?.asString,
        raw,
    )
}
