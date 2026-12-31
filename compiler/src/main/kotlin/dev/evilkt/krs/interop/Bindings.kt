package dev.evilkt.krs.interop

import dev.evilkt.kcore.compiler.*
import dev.evilkt.krs.*
import dev.evilkt.krs.cargo.CargoAbi

internal const val HEADER = "<krs>/Rust.kt"
private val scalar = mapOf("Int" to "i32", "Long" to "i64", "Boolean" to "bool", "Unit" to "()")
private val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
internal fun invalidContract(reason: String): Nothing =
    throw Rejection(dev.evilkt.krs.Diagnostic(Stage.CONTRACT, "KRS-CONTRACT", reason))

/** ABI v1. Extension receivers become Rust method receivers. A borrow origin is never an identity. */
internal class Bindings(val contract: RustContract, val cargo: CargoAbi? = null) : ProjectionProvider {
    val types = contract.types.associateBy { it.name }
    val functions = contract.functions
    private val index = functions.withIndex().associate { it.value.name to it.index }
    private val typeUses = mutableListOf<Pair<Span, String>>()

    fun typeUse(site: Span, target: String) {
        if (target.substringBeforeLast('.') == contract.packageName && target.substringAfterLast('.') in types)
            typeUses += site to target.substringAfterLast('.')
    }

    init {
        if (contract.version != 1) invalidContract("Unsupported version ${contract.version}")
        if (contract.source.isBlank()) invalidContract("Empty Rust implementation")
        if (!contract.packageName.split('.').all { identifier.matches(it) }) invalidContract("Invalid Kotlin package")
        if (types.size != contract.types.size || index.size != functions.size) invalidContract("Duplicate declaration")
        for (name in types.keys) {
            val type = types.getValue(name)
            if (type.kind == RustKind.RC && (type.send || type.sync)) invalidContract("Rc is neither Send nor Sync")
            if (!identifier.matches(name) || name in scalar || name == "String") invalidContract("Invalid type $name")
        }
        for (fn in functions) {
            if (!identifier.matches(fn.name) || !identifier.matches(fn.rust) || fn.name in types)
                invalidContract("Invalid function ${fn.name}")
            for (p in fn.inputs) validate(p.type, p.mode)
            val result = fn.result
            validate(result.type, result.mode)
            if (result.mode == Pass.READ || result.mode == Pass.MUT) {
                val p = result.from?.let { fn.inputs.getOrNull(it) }
                if (p == null || p.mode !in setOf(Pass.READ, Pass.MUT) || result.mode == Pass.MUT && p.mode != Pass.MUT)
                    invalidContract("${fn.name}: borrowed result requires a compatible input lifetime")
            } else if (result.from != null) invalidContract("${fn.name}: unexpected return lifetime")
        }
    }

    private fun validate(name: String, mode: Pass) {
        if (cargo != null && name == "IntCallback" && mode == Pass.MOVE) return
        if (cargo != null && name in setOf("Double","Char") && mode == Pass.COPY) return
        if (cargo != null && (name == "T" || '<' in name)) {
            if (!name.matches(Regex("[A-Za-z0-9_.<>,?]+"))) invalidContract("Invalid type $name")
            if (name != "T" && mode == Pass.COPY) invalidContract("Cannot implicitly copy $name")
            return
        }
        if (cargo?.exported(name) == true) {
            if (mode == Pass.COPY) invalidContract("Kotlin records must preserve move semantics")
            return
        }
        if (cargo != null && name == "IntArray") {
            if (mode == Pass.COPY) invalidContract("A Vec cannot be copied implicitly")
            return
        }
        if (cargo != null && name.endsWith('?')) {
            val base = name.dropLast(1)
            if (base.endsWith('?') || base == "String" || base == "Unit") invalidContract("Invalid Option element $base")
            return validate(base, mode)
        }
        if (name !in scalar && name !in types && name != "String") invalidContract("Unknown type $name")
        val copy = name in scalar || types[name]?.kind == RustKind.COPY
        if (mode == Pass.COPY && !copy || mode == Pass.MOVE && copy)
            invalidContract("Missing or conflicting Copy evidence for $name")
        if (name == "String" && mode != Pass.READ && mode != Pass.STATIC)
            invalidContract("String in contract v1 is a borrowed str")
        if (name == "Unit" && mode != Pass.COPY) invalidContract("Unit must be COPY")
    }

    fun rustType(name: String): String = when {
        cargo != null -> cargo.rustType(name)
        name in scalar -> scalar.getValue(name)
        name == "String" -> "str"
        types.getValue(name).kind == RustKind.RC -> "std::rc::Rc<$name>"
        else -> name
    }

    // Absence of Copy evidence must stay conservative even if an implementation
    // later derives Copy. This wrapper travels by value, never through a borrow.
    fun ownedType(name: String): String = if (cargo == null && types[name]?.kind == RustKind.OWNED)
        "__KrsOwned<${rustType(name)}>" else rustType(name)

    fun header() = Source(HEADER, buildString {
        appendLine("package ${contract.packageName}")
        cargo?.traits?.values?.filter { it.native }?.forEach { appendLine(it.header()) }
        fun declare(fn: RustFunction, member: Boolean) {
            val receiver = if (member) "" else fn.receiver?.let { "${it.type}." }.orEmpty()
            val target = cargo?.symbols?.get(fn.name)
            val name = if (member || target?.module != null) fn.rust else fn.name
            if (cargo?.symbols?.get(fn.name)?.field == true) {
                appendLine("var $receiver$name: ${fn.result.type} external get external set")
                return
            }
            val params = fn.parameters.mapIndexed { i, p -> "p$i: " + if (p.type == "IntCallback") "(Int) -> Int" else p.type }.joinToString()
            val generics = if (target?.generic == true) "<T> " else ""
            val prefix = if (target?.async == true) "suspend" else "external"
            val body = if (target?.async == true) " = error(\"Rust Future\")" else ""
            appendLine("$prefix fun $generics$receiver$name($params): ${fn.result.type}$body")
        }
        val members = cargo?.inferred == true
        for (type in types.keys) {
            val constructor = cargo?.constructors?.get(type)?.let { i ->
                val fields = cargo.symbols.getValue(functions[i].name).fields
                functions[i].parameters.mapIndexed { n, p -> "${fields[n]}: ${p.type}" }.joinToString(", ", "(", ")")
            } ?: " private constructor()"
            appendLine("class $type$constructor {")
            if (members) for (fn in functions) if (fn.receiver?.type == type) declare(fn, true)
            appendLine("}")
        }
        for (fn in functions) if ((!members || fn.receiver == null) && cargo?.symbols?.get(fn.name)?.module == null) declare(fn, false)
    })

    fun moduleHeaders(): List<Source> = cargo?.symbols?.values.orEmpty().mapNotNull { it.module }.distinct().map { mod ->
        val list = functions.filter { cargo?.symbols?.get(it.name)?.module == mod && it.receiver == null &&
            cargo.symbols.getValue(it.name).fields.isEmpty() }
        Source("$HEADER/$mod.kt", buildString {
            appendLine("package rust.$mod")
            appendLine("import rust.*")
            for (type in types.keys) if (cargo?.symbols?.get(type)?.module == mod)
                appendLine("typealias $type = rust.$type")
            for (fn in list) {
                val sym = cargo!!.symbols.getValue(fn.name)
                val params = fn.parameters.mapIndexed { i, p -> "p$i: ${p.type}" }.joinToString()
                val generics = if (sym.generic) "<T> " else ""
                val prefix = if (sym.async) "suspend" else "external"
                val body = if (sym.async) " = error(\"Rust Future\")" else ""
                appendLine("$prefix fun $generics${fn.rust}($params): ${fn.result.type}$body")
            }
        })
    }

    override fun project(input: ModuleInput, headers: List<Source>, result: FrontendResult): ExternalSnapshot {
        val entries = mutableListOf<ExternalBinding>()
        result.forEachHeader(headers) { _, owners, declaration, span ->
            if (!span.path.startsWith(HEADER)) return@forEachHeader
            val owner = if (span.path == HEADER) owners.singleOrNull() else span.path.substringAfter("$HEADER/").removeSuffix(".kt").replace('.', '_')
            val key = cargo?.bindingName(owner, declaration.name) ?: declaration.name
            val i = index[key]
            val target = cargo?.symbols?.get(key)
            if (i == null) {
                if (target != null && declaration.name in types) {
                    val link = LinkName(input.name, contract.packageName, owners, "rust-type", target.path, declaration.name)
                    entries += ExternalBinding(BindingId(ExternalId(input.target, "cargo", link), declaration.name),
                        declaration.name, span, DeclarationOrigin(target.path, target.origin),
                        PlatformPayload("rust.type", 1, mapOf("kind" to types.getValue(declaration.name).kind.name)))
                }
                return@forEachHeader
            }
            val fn = functions[i]
            val link = LinkName(input.name, contract.packageName, owners, "rust", target?.path ?: fn.rust, fn.name)
            val id = BindingId(ExternalId(input.target, input.environment.variant, link), fn.name)
            val payload = PlatformPayload("rust.function", contract.version, mapOf("index" to i.toString()))
            entries += ExternalBinding(id, fn.name, span, DeclarationOrigin(target?.path ?: fn.rust, target?.origin), payload)
        }
        if (entries.count { it.payload.kind == "rust.function" } != functions.size) invalidContract("Not all Rust functions were bound by K2")
        val snapshot = ExternalSnapshot.link(result, entries)
        val byName = entries.associateBy { it.name }
        val typeLinks = typeUses.map { (site, name) -> BoundUse(site, byName.getValue(name).id) }
        return snapshot.copy(uses = (snapshot.uses + typeLinks).distinct())
    }

    // A typed adapter makes rustc verify the declared borrow relationship, even for unused imports.
    fun adapters(onItem: (String, Int, Int) -> Unit = { _, _, _ -> }) = buildString {
        appendLine(contract.source)
        if (cargo == null && types.values.any { it.kind == RustKind.OWNED })
            appendLine("#[repr(transparent)] struct __KrsOwned<T>(T);")
        for (type in types.values.filter { it.kind == RustKind.COPY }) {
            val start = length
            appendLine("fn __krs_copy_${type.name}() { fn proof<T: Copy>() {} proof::<${rustType(type.name)}>(); }")
            onItem(type.name, start, length)
        }
        for (type in types.values) {
            val bounds = listOfNotNull("std::marker::Send".takeIf { type.send }, "std::marker::Sync".takeIf { type.sync })
            if (bounds.isEmpty()) continue
            val start = length
            appendLine("fn __krs_thread_${type.name}() { fn proof<T: ${bounds.joinToString(" + ")}>() {} proof::<${rustType(type.name)}>(); }")
            onItem(type.name, start, length)
        }
        for ((i, fn) in functions.withIndex()) {
            fun ty(type: String, pass: Pass, tied: Boolean): String {
                val life = if (tied) "'a " else ""
                if (pass == Pass.MOVE) return ownedType(type)
                return when (pass) {
                    Pass.COPY, Pass.MOVE -> ""
                    Pass.STATIC -> "&'static "
                    Pass.MUT -> "&${life}mut "
                    Pass.READ -> "&$life"
                } + rustType(type)
            }
            val from = fn.result.from
            val lifetime = if (from == null) "" else "<'a>"
            val params = fn.inputs.mapIndexed { j, p -> "p$j: " + ty(p.type, p.mode, j == from) }
            val inputs = fn.inputs.mapIndexed { j, p ->
                when {
                    p.type == "Char" && cargo != null -> "char::from_u32(p$j as u32).expect(\"verified scalar\")"
                    cargo == null && p.mode == Pass.MOVE && types[p.type]?.kind == RustKind.OWNED -> "p$j.0"
                    else -> "p$j"
                }
            }
            val args = inputs.drop(if (fn.receiver != null) 1 else 0)
            val callee = if (fn.receiver != null) "${inputs.first()}.${fn.rust}" else fn.rust
            val result = ty(fn.result.type, fn.result.mode, from != null)
            val target = cargo?.symbols?.getValue(fn.name)
            val call = when {
                target == null -> "$callee(${args.joinToString()})"
                target.setter -> "{ p0.${fn.rust} = p1; }"
                target.fields.isNotEmpty() -> target.path + target.fields.mapIndexed { i, field ->
                    "$field: p$i"
                }.joinToString(", ", " { ", " }")
                target.field -> "p0.${fn.rust}"
                else -> "${target.path}(${inputs.joinToString()})"
            }
            val body = if (cargo == null && fn.result.mode == Pass.MOVE && types[fn.result.type]?.kind == RustKind.OWNED)
                "__KrsOwned($call)" else call
            val start = length
            val generic = when {
                target?.generic == true -> "<T: Copy>"
                target?.callback != null -> "<T: ${target.callback}(i32) -> i32>"
                else -> lifetime
            }
            val prefix = if (target?.async == true) "async " else ""
            val suffix = if (target?.async == true) ".await" else ""
            appendLine("${prefix}fn __krs_ffi_$i$generic(${params.joinToString()}) -> $result { $body$suffix }")
            onItem(fn.name, start, length)
        }
    }
}
