package dev.evilkt.krs.cargo

import com.google.gson.JsonParser
import com.google.gson.JsonObject
import dev.evilkt.krs.backend.Fragment
import dev.evilkt.krs.ownership.OwnershipHint
import dev.evilkt.krs.*
import dev.evilkt.krs.backend.RustEmitter
import dev.evilkt.krs.frontend.analyze
import dev.evilkt.krs.interop.Bindings
import dev.evilkt.krs.ownership.analyzeOwnership
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import kotlin.io.path.*

internal fun sources(roots: List<String>) = roots.flatMap { path ->
    Files.walk(Path.of(path)).use { stream ->
        stream.filter { it.isRegularFile() && it.extension == "kt" }.map { it.toAbsolutePath().normalize() }.toList()
    }
}.distinct().sorted().map { SourceFile(it.toString(), it.readText()) }

internal fun atomicWrite(path: Path, text: String) {
    if (path.isRegularFile() && path.readText() == text) return
    path.parent.createDirectories()
    val temp = Files.createTempFile(path.parent, ".krs-", ".tmp")
    try {
        temp.writeText(text)
        Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally { temp.deleteIfExists() }
}

internal data class EditorIndex(
    val request: JsonObject, val inputs: List<SourceFile>, val links: List<DefinitionLink>,
    val hints: List<OwnershipHint>, val regions: List<RegionInfo>, val diagnostics: List<Diagnostic>,
)

internal data class Candidate(
    val key: String, val state: BuildState, val decision: Decision, val fragments: Map<String, Fragment>,
    val rust: RustSource, val editor: EditorIndex,
) {
    fun reuse(reason: String): Candidate {
        val labels = state.units.filter { it.id.key in fragments }.map { it.label }
        return copy(decision = Decision(reason, emptyList(), labels, emptyMap(), emptyList()))
    }
}

internal fun loadCandidate(out: Path): Candidate? = runCatching {
    val data = out.resolve("krs-cache.json").readText()
    check(digest(data) == out.resolve("krs-cache.digest").readText())
    json.fromJson(data, Candidate::class.java).also { it.state.module() }
}.getOrNull()

internal fun compileModule(
    data: JsonObject, inputs: List<SourceFile>, previous: Candidate?, diagnostics: MutableList<Diagnostic>,
): Candidate? {
    require(data["version"].asInt == 1)
    require(inputs.isNotEmpty()) { "No Kotlin input" }
    val env = digest(compilerId + data.getAsJsonObject("environment").toString())
    val key = digest(env + data + json.toJson(inputs))
    if (previous?.key == key) {
        diagnostics.addAll(previous.editor.diagnostics)
        return previous.reuse("hit")
    }
    val abi = CargoAbi(data.getAsJsonObject("contract"))
    val program = analyze(inputs, Bindings(abi.contract, abi), diagnostics) ?: return null
    val hints = mutableListOf<OwnershipHint>()
    val plan = analyzeOwnership(program, hints)
    val incremental = Incremental(program, plan, inputs, env, previous)
    val emitter = RustEmitter(plan)
    val links = program.links(inputs) + program.callLinks(inputs,data)
    val rust = emitter.emit(program, incremental.reusable, links.groupBy({ it.declaration }, { it.use }))
    val editor = EditorIndex(data, inputs, links, hints.distinct(), plan.regions.reports(), diagnostics.toList())
    return Candidate(key, incremental.state, incremental.decision, emitter.fragments, rust, editor)
}

internal fun cargoEmit(request: Path, err: PrintStream): Int {
    val diagnostics = mutableListOf<Diagnostic>()
    return try {
        val data = JsonParser.parseString(request.readText()).asJsonObject
        // In AST mode both sessions must operate on the exact Kotlin snapshot used by PSI.
        val files = data.remove("inputs")?.asJsonArray?.map { json.fromJson(it, SourceFile::class.java) }
            ?: sources(data.getAsJsonArray("sources").map { it.asString })
        val out = request.toAbsolutePath().parent
        val previous = if (System.getenv("KRS_REBUILD") == null) loadCandidate(out) else null
        val candidate = compileModule(data, files, previous, diagnostics)
        diagnostics.forEach { err.println(it.format()) }
        if (candidate == null) return 1
        val state = json.toJson(candidate)
        atomicWrite(out.resolve("krs-cache.json"), state)
        atomicWrite(out.resolve("krs-cache.digest"), digest(state))
        if (data["contract"].asJsonObject["inferred"]?.asBoolean != true)
            atomicWrite(out.resolve("krs.rs"), candidate.rust.text)
        0
    } catch (e: Rejection) {
        err.println(e.diagnostic.format())
        1
    } catch (e: Exception) {
        err.println("krs cargo: ${e.message}")
        1
    }
}
