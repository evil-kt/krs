package dev.evilkt.krs.stdlib

import com.google.gson.JsonParser
import dev.evilkt.kcore.compiler.Source
import dev.evilkt.kcore.jvm.KotlinSourceSession
import dev.evilkt.krs.*
import dev.evilkt.krs.cargo.atomicWrite
import dev.evilkt.krs.cargo.digest
import dev.evilkt.krs.cargo.json
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.*
import org.jetbrains.kotlin.psi.KtNamedFunction

internal const val SDK_PATH = "<krs>/stdlib/"
internal enum class Capability { CORE, ALLOC, STD }
internal data class LibraryEntry(val signature: String, val result: String, val file: String, val parameters: List<String>)
internal data class LibraryIndex(
    val format: Int, val kotlin: String, val sources: Map<String,String>, val declarations: List<LibraryEntry>,
    val intrinsics: List<String>,
)

/** Each build selects an immutable SDK. The JVM stdlib supplies K2 declarations only. */
internal object StandardLibrary {
    private const val VERSION = "2.5.0"
    private const val FORMAT = 1
    private fun bundled(name: String) = checkNotNull(javaClass.getResourceAsStream("/krs/stdlib/$name")) {
        "Missing bundled standard library: $name"
    }.bufferedReader().use { it.readText() }
    private val builtin by lazy {
        val names = bundled("sources.list").lines().filter(String::isNotBlank)
        index(names.associateWith(::bundled), bundled("builtins.tsv"))
    }
    private val catalog by lazy {
        bundled("kotlin-2.5.0.tsv").lineSequence().drop(2).filter(String::isNotEmpty)
            .map { it.split('\t') }.filter { it[0] == "fun" && it[2] == "_" }
            .map { it[1] to it[3] }.toSet()
    }
    private val selected = ThreadLocal<LibraryIndex>()
    private val path = ThreadLocal<String>()
    private val limit = ThreadLocal<Capability>()
    val current: LibraryIndex get() = selected.get() ?: builtin
    val capability get() = limit.get() ?: Capability.STD
    private val memberRuntime by lazy {
        digest(listOf("time","binary","exception","random","pattern").joinToString { digest(bundled("rust/$it.rs")) })
    }
    val fingerprint get() = digest(json.toJson(current) + capability.name + VerifiedLibrary.fingerprint + memberRuntime)
    val headers get() = current.sources.map { (name, body) -> Source(SDK_PATH + name, body) }

    /** A replacement SDK controls the declarations in the source bundle,
     * including the decision to omit one. Never silently restore it. */
    fun omitted(signature: String): Boolean = selected.get() != null &&
        builtin.declarations.any { it.signature == signature } &&
        current.declarations.none { it.signature == signature }

    fun environment(env: MutableMap<String,String>) {
        path.get()?.let { env["KRS_STDLIB"] = it }
        env["KRS_CAPABILITY"] = capability.name
    }

    fun requireCapability(required: Capability, call: String, site: SourceSpan) {
        if (capability < required) throw Rejection(Diagnostic(Stage.CONTRACT, "KRS-CAPABILITY",
            "$call requires ${required.name.lowercase()} (selected ${capability.name.lowercase()})", site))
    }

    fun <T> using(file: String?, cap: String?, block: () -> T): T {
        val previous = selected.get()
        val oldPath = path.get()
        val before = limit.get()
        try {
            if (file != null) {
                val input = Path.of(file).toRealPath()
                val raw = JsonParser.parseString(input.readText()).asJsonObject
                val data = raw.getAsJsonObject("library")
                require(data["format"].asInt == FORMAT && data["kotlin"].asString == VERSION) {
                    "KRS-SDK-VERSION: expected krs format $FORMAT, Kotlin $VERSION"
                }
                val loaded = json.fromJson(data, LibraryIndex::class.java)
                require(digest(json.toJson(loaded)) == raw["digest"].asString) { "KRS-SDK: damaged index" }
                require(loaded == index(loaded.sources, loaded.intrinsics.joinToString("\n"))) { "KRS-SDK: inconsistent declarations" }
                selected.set(loaded)
                path.set(input.toString())
            }
            if (cap != null) limit.set(Capability.valueOf(cap.uppercase()))
            return block()
        } finally {
            selected.set(previous)
            limit.set(before)
            path.set(oldPath)
        }
    }

    private fun index(sources: Map<String,String>, manifest: String): LibraryIndex {
        val entries = KotlinSourceSession().use { session ->
            session.files(sources.map { Source(it.key,it.value) }).flatMap { (name, file) ->
                require(name.matches(Regex("[A-Za-z0-9_-]+\\.kt")) && file.packageFqName.asString().startsWith("krs.sdk.kotlin.")) {
                    "KRS-SDK: expected a Kotlin SDK package in $name"
                }
                file.declarations.map { fn ->
                    require(fn is KtNamedFunction && fn.hasBody() && fn.receiverTypeReference == null)
                    val types = fn.valueParameters.map { requireNotNull(it.typeReference).text }
                    val result = requireNotNull(fn.typeReference).text
                    require((types + result).all { it in setOf("Int","Long","Boolean") }) { "Expected a scalar SDK signature" }
                    val key = fn.fqName!!.asString().removePrefix("krs.sdk.") + types.joinToString(",", "(", ")")
                    LibraryEntry(key, result, name, types.map { "COPY" })
                }
            }.sortedBy { it.signature }
        }
        require(entries.distinctBy { it.signature }.size == entries.size) { "Duplicate SDK signature" }
        for (entry in entries) require(entry.signature to entry.result in catalog) {
            "KRS-SDK: ${entry.signature} -> ${entry.result} is not in the Kotlin $VERSION public catalog"
        }
        return LibraryIndex(FORMAT, VERSION, sources.toSortedMap(), entries,
            manifest.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith('#') }.sorted())
    }

    fun build(args: List<String>, out: PrintStream, err: PrintStream): Int {
        if (args.firstOrNull() == "members") return memberCatalog(args.drop(1),out)
        if (args.firstOrNull() == "catalog") return catalog(args.drop(1),out)
        if (args.firstOrNull() == "audit") return catalog(args.drop(1),out,audit = true)
        if (args.firstOrNull() == "probe") return probe(args.drop(1), out)
        if (args.firstOrNull() == "verify") return probe(args.drop(1),out,consumers=true)
        if (args.firstOrNull() == "types") return probe(args.drop(1),out,consumers=true,types=true)
        val input = args.firstOrNull()?.takeUnless { it == "-o" }?.let { Path.of(it) }
        val rest = args.drop(if (input == null) 0 else 1)
        require(rest.isEmpty() || rest.size == 2 && rest.first() == "-o") { "stdlib [source-directory] [-o FILE]" }
        val target = Path.of(rest.getOrNull(1) ?: "build/krs/stdlib.json").toAbsolutePath()
        val lib = if (input == null) builtin else {
            val sources = input.listDirectoryEntries("*.kt").sorted().associate { it.name to it.readText() }
            index(sources, input.resolve("builtins.tsv").readText())
        }
        require(target.extension == "json") { "The SDK output must have a .json extension" }
        // Type-check all implementations, including bodies no application has requested yet.
        val previous = selected.get()
        try {
            selected.set(lib.copy(sources = emptyMap(), declarations = emptyList()))
            val programs = lib.sources.map { SourceFile(it.key, it.value) } + SourceFile("Verify.kt", "fun main() {}")
            val checked = KrsCompiler().compile(CompileRequest(programs))
            checked.diagnostics.forEach { err.println(it.format()) }
            if (!checked.successful) return 1
        } finally { selected.set(previous) }
        val hash = digest(json.toJson(lib))
        atomicWrite(target, json.toJson(mapOf("library" to lib, "digest" to hash)))
        out.println("Kotlin $VERSION: ${lib.declarations.size} functions, ${lib.intrinsics.size} intrinsics, $hash")
        out.println(target)
        return 0
    }
}
