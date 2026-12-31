package dev.evilkt.krs.cargo

import com.google.gson.JsonObject
import dev.evilkt.kcore.compiler.Source
import dev.evilkt.kcore.jvm.KotlinSourceSession
import dev.evilkt.krs.SourceFile
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import java.nio.file.Path
import kotlin.io.path.*

/** PSI supplies names and closed structural declarations. K2 verifies the actual
 * signatures after rustc resolves the native surface. Never guess a borrow mode. */
private fun outline(inputs: List<SourceFile>) = KotlinSourceSession().use { session ->
    val files = session.files(inputs.map { Source(it.path, it.text) })
    val names = mutableSetOf<String>()
    val functions = buildList {
        for ((path, file) in files) {
            for (fn in file.declarations.filterIsInstance<KtNamedFunction>()) {
                if (fn.hasModifier(KtTokens.PRIVATE_KEYWORD) || fn.hasModifier(KtTokens.INTERNAL_KEYWORD)) continue
                val name = fn.name ?: error("Missing function name in $path")
                require(name.matches(Regex("[a-zA-Z_][a-zA-Z_0-9]*"))) { "Unsupported Rust export name '$name' in $path" }
                add(requireNotNull(fn.fqName).asString())
            }
        }
    }
    require(functions.distinct().size == functions.size) { "Rust needs unique overload names within each Kotlin package" }
    val exports = functions.map { qualified ->
        val name = qualified.substringAfterLast('.')
        val target = if (functions.count { it.substringAfterLast('.') == name } == 1) name
            else "__krs_" + qualified.split('.').joinToString("_") { "${it.length}_$it" }
        require(names.add(target)) { "Duplicate Rust export $target" }
        mapOf("rust" to target,"kotlin" to qualified)
    }
    val records = linkedMapOf<String, Any>()
    val interfaces = mutableListOf<Map<String, Any>>()
    val types = mapOf("Int" to "i32", "Long" to "i64", "Boolean" to "bool")
    val identifiers = Regex("[A-Za-z_][A-Za-z_0-9]*")
    val pending = mutableMapOf<String,Map<String,String>>()
    for (file in files.values) for (decl in file.declarations.filterIsInstance<KtClass>()) {
        if (decl.isInterface() && !decl.hasModifier(KtTokens.PRIVATE_KEYWORD) && !decl.hasModifier(KtTokens.INTERNAL_KEYWORD)) {
            val name = requireNotNull(decl.name)
            require(identifiers.matches(name) && names.add(name))
            val methods = decl.declarations.map { method ->
                require(method is KtNamedFunction && !method.hasBody() && identifiers.matches(method.name.orEmpty())) {
                    "Expected an abstract scalar method on $name"
                }
                val result = method.typeReference?.text ?: "Unit"
                require(result in types || result == "Unit")
                mapOf("name" to method.name, "output" to result, "mutable" to false,
                    "parameters" to method.valueParameters.map { requireNotNull(it.typeReference?.text?.takeIf(types::containsKey)) })
            }
            interfaces += mapOf("name" to name, "kotlin" to decl.fqName!!.asString(), "methods" to methods)
            continue
        }
        if (decl.isInterface() || decl.hasModifier(KtTokens.PRIVATE_KEYWORD) ||
            decl.hasModifier(KtTokens.INTERNAL_KEYWORD) || decl.primaryConstructorParameters.isEmpty() ||
            decl.declarations.any { it is KtProperty }) continue
        val fields = linkedMapOf<String, String>()
        for (p in decl.primaryConstructorParameters) {
            if (!p.hasValOrVar() || p.hasModifier(KtTokens.PRIVATE_KEYWORD) || p.hasModifier(KtTokens.INTERNAL_KEYWORD)) continue
            val id = p.name ?: continue
            val ty = p.typeReference?.text ?: continue
            require(identifiers.matches(id))
            fields[id] = ty
        }
        if (fields.size != decl.primaryConstructorParameters.size) continue
        val name = requireNotNull(decl.name)
        require(identifiers.matches(name)) { "Invalid Kotlin record $name" }
        pending[decl.fqName!!.asString()] = fields
    }
    // Resolve direct by-value dependencies regardless of declaration order.
    // Nullable links and non-record fields stay with the private ownership pass.
    val resolving = linkedSetOf<String>()
    val unexported = mutableSetOf<String>()
    fun resolve(key: String): String? {
        val name = key.substringAfterLast('.')
        if (key in records) return name
        if (key in unexported) return null
        val declared = pending[key] ?: return null
        if (!resolving.add(key)) error("KRS-SIGNATURE-CYCLE: " + (resolving.toList() + key).joinToString(" -> "))
        try {
            val fields = linkedMapOf<String,String>()
            for ((field,raw) in declared) {
                val child = if ('.' in raw || '.' !in key) raw else key.substringBeforeLast('.') + "." + raw
                val ty = types[raw] ?: resolve(child)
                if (ty == null) {
                    unexported += key
                    return null
                }
                fields[field] = ty
            }
            require(names.add(name)) { "Ambiguous Kotlin export $name" }
            records[key] = mapOf("name" to name, "fields" to fields)
            return name
        } finally { resolving.remove(key) }
    }
    pending.keys.forEach { resolve(it) }
    val uses = files.values.flatMap { file ->
        file.collectDescendantsOfType<KtNameReferenceExpression>().map { it.getReferencedName() }
    }.distinct().sorted()
    val imports = files.values.flatMap { it.importDirectives }.mapNotNull { directive ->
        val path = directive.importedFqName?.asString() ?: return@mapNotNull null
        if (!path.startsWith("rust.") || directive.isAllUnder) return@mapNotNull null
        path.removePrefix("rust.").replace(".", "::")
    }
    require(exports.isNotEmpty() || records.isNotEmpty() || interfaces.isNotEmpty()) { "--ast needs public Kotlin declarations" }
    val symbols = exports.associate { it.getValue("kotlin") to it.getValue("rust") } +
        records.keys.associateWith { it.substringAfterLast('.') } + interfaces.associate {
            it.getValue("kotlin").toString() to it.getValue("name").toString()
        }
    fun modules(members: Map<String,String>): String = buildString {
        for ((name,group) in members.entries.groupBy { it.key.substringBefore('.') }.toSortedMap()) {
            require(identifiers.matches(name)) { "Invalid Rust module identifier $name" }
            val children = group.filter { '.' in it.key }
            if (children.isNotEmpty()) {
                append("pub mod $name { ")
                append(modules(children.associate { it.key.substringAfter('.') to it.value }))
                append("} ")
            }
            for (item in group.filterNot { '.' in it.key })
                append("pub use crate::kotlin::${item.value} as $name; ")
        }
    }
    mapOf("exports" to exports, "records" to records, "interfaces" to interfaces, "uses" to uses,
        "imports" to imports, "modules" to modules(symbols.filterKeys { '.' in it }))
}

internal class AstDriver {
    private val distribution = Path.of(javaClass.protectionDomain.codeSource.location.toURI()).parent.parent.resolve("rustc")
    private val toolchain = distribution.resolve("rust-toolchain.toml").readLines()
        .single { it.startsWith("channel = ") }.substringAfter('"').substringBefore('"')
    val cargo = listOf("rustup", "run", toolchain, "cargo")

    private fun build(directory: Path, flags: List<String>): Path {
        val command = cargo + listOf("build", "--locked", "--quiet", "--target-dir", directory.toString()) +
            flags.filter { it == "--offline" || it == "--frozen" }
        val process = ProcessBuilder(command).directory(distribution.toFile()).inheritIO()
        // The wrapper itself runs on the host, even when the output is cross-compiled.
        for (key in listOf("CARGO_BUILD_TARGET", "RUSTFLAGS", "CARGO_ENCODED_RUSTFLAGS"))
            process.environment().remove(key)
        check(process.start().waitFor() == 0) {
            "Cannot build krs-rustc. Install with rustup toolchain install $toolchain --profile minimal --component rustc-dev,llvm-tools,rustfmt"
        }
        return directory.resolve("debug/krs-rustc").toRealPath()
    }

    fun prepare(
        process: ProcessBuilder, manifest: Path, pkg: JsonObject, folder: Path, target: Path,
        action: String, flags: List<String>,
    ): AstRun {
        val targets = pkg["targets"].asJsonArray.map { it.asJsonObject }
        val root = targets.singleOrNull { it["kind"].asJsonArray.any { kind -> kind.asString in setOf("lib", "rlib") } }
            ?: targets.singleOrNull { it["kind"].asJsonArray.first().asString == "bin" }
            ?: error("--ast requires one library or one binary target")
        val src = Path.of(root["src_path"].asString).toRealPath()
        val inputs = sources(listOf(manifest.parent.resolve("src").toString()))
        require(inputs.isNotEmpty()) { "--ast expects Kotlin files under src/" }
        val outline = outline(inputs)
        val wrapper = build(target.resolve("krs/tooling"), flags)
        val driverId = digest(distribution.toFile().walkTopDown().filter { it.isFile }
            .sortedBy { it.path }.joinToString { it.name + digest(it.readText()) })
        val environment = mapOf("package" to pkg["id"].asString, "toolchain" to toolchain, "driver" to driverId)
        val data = json.toJson(mapOf("version" to 1, "environment" to environment, "inputs" to inputs) + outline)
        // Keep feature, profile and target variants separate even when Cargo reuses an old artifact.
        val mode = if (action == "run") "build" else action
        val variant = listOf(mode, flags, System.getenv("KRS_DEBUG_SPANS"),System.getenv("CARGO_BUILD_TARGET"), System.getenv("RUSTFLAGS"),
            System.getenv("CARGO_ENCODED_RUSTFLAGS"))
        val dir = folder.resolve("units").resolve(digest(json.toJson(variant)))
        atomicWrite(dir.resolve("outline.json"), data)
        process.environment().apply {
            put("RUSTC_WORKSPACE_WRAPPER", wrapper.toString())
            put("KRS_AST_CRATE", src.toString())
            put("KRS_AST_DIR", dir.toString())
            put("KRS_AST_INPUT", digest(data + compilerId + dir + get("KRS_REBUILD")))
        }
        return AstRun(src, dir, inputs)
    }
}

internal data class AstRun(val root: Path, val directory: Path, val inputs: List<SourceFile>)
