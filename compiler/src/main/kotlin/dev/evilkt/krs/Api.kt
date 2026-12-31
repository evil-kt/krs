package dev.evilkt.krs

import java.nio.file.Path

/** Paths identify source buffers. Their contents may differ from the files on disk. */
data class SourceFile(val path: String, val text: String)

enum class Output { CHECK, VERIFY, RUST, EXECUTABLE }

data class CompileRequest(
    val sources: List<SourceFile>,
    val output: Output = Output.CHECK,
    val destination: Path? = null,
    val contract: RustContract? = null,
)

/** Half-open UTF-16 offsets in the original buffer. Line and column are one-based. */
data class SourceSpan(val path: String, val start: Int, val end: Int, val line: Int, val column: Int)

enum class Stage { INPUT, CONTRACT, K2, LOWERING, OWNERSHIP, RUSTC, PUBLISH }
enum class Severity { ERROR, WARNING }

data class Diagnostic(
    val stage: Stage,
    val code: String,
    val message: String,
    val location: SourceSpan? = null,
    val related: List<SourceSpan> = emptyList(),
    val severity: Severity = Severity.ERROR,
    val rendered: String? = null,
    val raw: String? = null,
) {
    fun format(): String = buildString {
        location?.let { append("${it.path}:${it.line}:${it.column}: ") }
        append("${severity.name.lowercase()} [$code] $message")
        for (site in related) append("\n  -> ${site.path}:${site.line}:${site.column}")
        if (location == null && rendered != null) append("\n${rendered.trimEnd()}")
    }
}

data class Artifact(val kind: Output, val path: Path)

/** Half-open byte range in the generated UTF-8 Rust file. */
data class Mapping(
    val start: Int, val end: Int, val source: SourceSpan,
    val aliases: List<SourceSpan> = emptyList(),
)
data class RustSource(val text: String, val mappings: List<Mapping>)

/** Upper bounds on node counts, not estimates of the byte size of native resources. */
data class RegionInfo(
    val function: String, val group: Int, val types: List<String>, val capacity: Int?,
    val lifetime: String, val origins: List<SourceSpan>, val links: List<SourceSpan>,
) {
    /** A component with heterogeneous nodes has one fixed bank per concrete type. */
    val storageSlots: Long? get() = capacity?.toLong()?.times(types.size)
}

data class CompileResult(
    val diagnostics: List<Diagnostic>,
    val artifacts: List<Artifact> = emptyList(),
    val rust: RustSource? = null,
    val regions: List<RegionInfo> = emptyList(),
) {
    val successful: Boolean get() = diagnostics.none { it.severity == Severity.ERROR }
}

internal class Rejection(val diagnostic: Diagnostic) : RuntimeException(diagnostic.message)
