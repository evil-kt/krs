package dev.evilkt.krs.cargo

import com.google.gson.GsonBuilder
import dev.evilkt.kcore.compiler.*
import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.SourceFile
import dev.evilkt.krs.SourceSpan
import dev.evilkt.krs.backend.Fragment
import dev.evilkt.krs.frontend.SourceIndex
import dev.evilkt.krs.ir.Program
import dev.evilkt.krs.ownership.Plan
import dev.evilkt.krs.stdlib.*
import com.google.gson.JsonObject
import java.nio.file.Path
import java.io.File
import java.security.MessageDigest
import kotlin.io.path.*

internal val json = GsonBuilder().disableHtmlEscaping().create()
internal fun digest(text: String): String =
    java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

internal val compilerId get() = binaryId + dev.evilkt.krs.stdlib.StandardLibrary.fingerprint
private val binaryId: String by lazy {
    val binaries = listOf(dev.evilkt.krs.KrsCompiler::class.java, IncrementalPlanner::class.java,
        dev.evilkt.kcore.k2.NativeFrontend::class.java, dev.evilkt.kcore.jvm.KotlinSourceSession::class.java,
        SymbolId::class.java)
    val hash = MessageDigest.getInstance("SHA-256")
    for (cls in binaries) {
        val path = File(cls.protectionDomain.codeSource.location.toURI())
        if (path.isFile) hash.update(path.readBytes())
        else path.walkTopDown().filter { it.extension == "class" }.sortedBy { it.path }.forEach { hash.update(it.readBytes()) }
    }
    digest(hash.digest().contentToString() + KotlinVersion.CURRENT + System.getProperty("java.version"))
}

internal data class DefinitionLink(val use: SourceSpan, val target: Span, val declaration: String)
internal fun Program.links(inputs: List<SourceFile>): List<DefinitionLink> {
    val indexes = inputs.associate { it.path to SourceIndex(it) }
    val bindings = external.bindings.associateBy { it.id }
    return external.uses.mapNotNull { use ->
        val binding = bindings.getValue(use.binding)
        val target = binding.origin.location ?: return@mapNotNull null
        val index = indexes[use.use.path] ?: return@mapNotNull null
        DefinitionLink(index.span(use.use.start, use.use.end), target, binding.origin.spelling)
    }
}

internal fun Program.callLinks(inputs: List<SourceFile>, data: JsonObject): List<DefinitionLink> {
    val docs = inputs.associate { it.path to it.text }.toMutableMap()
    val installed = Path.of(StandardLibrary::class.java.protectionDomain.codeSource.location.toURI())
        .parent.parent.resolve("sdk/src")
    val targets = module.declarations.mapNotNull { (id,def) ->
        val fn = def.signature
        val path = fn.site.path
        val sdk = path.startsWith(SDK_PATH)
        val source = if (sdk) installed.resolve(path.removePrefix(SDK_PATH)) else Path.of(path)
        val text = if (sdk) StandardLibrary.current.sources[path.removePrefix(SDK_PATH)] else docs[path]
        if (text == null || sdk && (!source.isRegularFile() || source.readText() != text)) return@mapNotNull null
        val at = Regex("\\b"+Regex.escape(fn.name)+"(?=\\s*\\()").find(text,fn.site.start)?.range?.first
            ?.takeIf { it < fn.site.end } ?: return@mapNotNull null
        id to Span(source.toString(), at, at+fn.name.length)
    }.toMap()
    val result = mutableListOf<DefinitionLink>()
    for ((site,id) in calls) {
        val target = targets[id] ?: continue
        val text = docs[site.path] ?: continue
        val token = Regex("[\\p{L}_][\\p{L}\\d_]*").find(text,site.start)?.takeIf { it.range.first == site.start } ?: continue
        val fn = module.declarations.getValue(id).signature
        val prefix = if (fn.site.path.startsWith(SDK_PATH)) "stdlib" else "kotlin"
        result += DefinitionLink(site.copy(end = token.range.last+1), target, "$prefix::${fn.name}")
    }
    for (row in data["kotlinUses"]?.asJsonArray?.toList().orEmpty()) {
        val obj = row.asJsonObject
        val name = obj["export"].asString
        val id = module.declarations.entries.singleOrNull {
            bindings?.cargo?.exports?.get(it.value.signature.publicName)?.rust == name
        }?.key ?: continue
        val target = targets[id] ?: continue
        val span = json.fromJson(obj["use"],Span::class.java)
        val text = docs.getOrPut(span.path) { File(span.path).readText() }
        val index = SourceIndex(SourceFile(span.path,text))
        fun normalized(i:Int)=text.take(i).replace("\r\n","\n").length
        result += DefinitionLink(index.span(normalized(span.start),normalized(span.end)),target,"kotlin::${module.declarations.getValue(id).signature.name}")
    }
    return result.distinct()
}

internal data class UnitState(
    val id: SymbolId, val label: String, val state: SymbolState<String>,
)
internal data class BuildState(
    val environment: String, val sources: Map<String, String>, val units: List<UnitState>,
    val edges: Set<SymbolDependency>,
) {
    fun module() = ModuleState("krs", environment, sources, units.associate { it.id to it.state }, edges)
}

internal data class Decision(
    val reason: String, val emitted: List<String>, val reused: List<String>,
    val invalidated: Map<String, List<String>>, val removed: List<String>,
)

/** Never reuse K2 objects. New source or contracts always go through ownership analysis.
 * Only reusable function text and its relative source map survive between requests. */
internal class Incremental(
    program: Program, plan: Plan, inputs: List<SourceFile>, environment: String, previous: Candidate?,
) {
    val state: BuildState
    val reusable: Map<String, Fragment>
    val decision: Decision
    init {
        val module = program.module
        val files = inputs.associate { it.path to digest(it.text) }.toMutableMap()
        for (lib in dev.evilkt.krs.stdlib.StandardLibrary.headers) files[lib.path] = digest(lib.text)
        val abi = program.bindings!!.cargo!!
        val units = mutableListOf<UnitState>()
        val edges = module.dependencies.toMutableSet()
        val bindings = program.external.bindings.associateBy { it.id }
        val ids = bindings.mapValues { it.value.id.source.declaration.symbol() }
        val native = "<cargo>"
        files[native] = digest(json.toJson(abi.contract))
        for ((key, binding) in bindings) {
            val fn = abi.contract.functions.firstOrNull { it.name == binding.name }
            val signature = json.toJson(fn ?: abi.contract.types.single { it.name == binding.name })
            val name = binding.origin.spelling
            units += UnitState(ids.getValue(key), name, SymbolState(native,
                digest(signature + name), location = json.toJson(binding.origin.location)))
        }
        val indexes = inputs.associate { it.path to SourceIndex(it) }
        for ((id, definition) in module.declarations) {
            val fn = definition.signature
            val label = fn.publicName ?: "${fn.site.path}#${fn.name}"
            val summary = plan.functions.getValue(id)
            val signature = listOf(fn.parameters.map { it.type }, fn.result, summary, fn.setter, fn.suspending,
                plan.effects[id], id in plan.effects.protectedFunctions,
                plan.callbacks.getValue(id).parameters, plan.regions.functions.getValue(id).reports()).joinToString()
            // Whole-file digest covers imports, receiver scope, declarations and synthetic temporaries.
            units += UnitState(id, label, SymbolState(fn.site.path, digest(signature),
                files.getValue(fn.site.path), json.toJson(fn.site)))
            for (use in program.external.uses) {
                if (use.use.path != fn.site.path) continue
                val span = indexes.getValue(fn.site.path).span(use.use.start, use.use.end)
                if (span.start in fn.site.start until fn.site.end)
                    edges += SymbolDependency(id, ids.getValue(use.binding), DependencySite.SIGNATURE)
            }
        }
        // Numbering, struct layouts and header order affect generated names. Rebuild
        // conservatively when a declaration is inserted or a representation changes.
        val documents = inputs.associateBy { it.path }
        val records = program.records.map { record ->
            val site = record.site
            documents.getValue(site.path).text.substring(site.start, site.end)
        }
        val layout = listOf(plan.effects.needsExit, module.declarations.keys.toList(), abi.contract.functions.map { it.name },
            abi.contract.types, records, abi.symbols.mapValues { it.value.path to it.value.field })
        state = BuildState(digest(environment + json.toJson(layout)), files, units, edges)
        val delta = IncrementalPlanner.plan(previous?.state?.module(), state.module())
        val reusableIds = delta.reusable.map { it.key }.toSet()
        reusable = previous?.fragments.orEmpty().filterKeys { it in reusableIds }
        val functions = units.filter { it.id in module.declarations }
        val labels = units.associate { it.id to it.label }
        decision = Decision(
            when {
                previous == null -> "initial"
                state.environment != previous.state.environment -> "environment"
                else -> "incremental"
            },
            functions.filter { it.id.key !in reusable }.map { it.label },
            functions.filter { it.id.key in reusable }.map { it.label },
            delta.invalidated.entries.associate { (id, causes) ->
                labels.getValue(id) to causes.map { it.name }.sorted()
            },
            previous?.state?.units.orEmpty().filter { it.id in delta.removed }.map { it.label },
        )
    }
}
