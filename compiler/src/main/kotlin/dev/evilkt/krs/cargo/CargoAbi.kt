package dev.evilkt.krs.cargo

import com.google.gson.JsonObject
import dev.evilkt.kcore.compiler.Span
import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.interop.invalidContract
import dev.evilkt.krs.ir.*
import dev.evilkt.krs.ownership.Plan

internal data class NativeSymbol(val path: String, val origin: Span?, val field: Boolean,
    val setter: Boolean = false, val fields: List<String> = emptyList(),
    val generic: Boolean = false, val async: Boolean = false, val module: String? = null, val callback: String? = null)
internal data class Export(val rust: String, val expected: RustFunction?)
internal class BridgeTrait(raw: JsonObject) {
    val name = raw.id("name")
    val native = raw.has("path")
    val kotlin = if (native) "rust.$name" else raw.string("kotlin")
    private val path = if (native) raw.declaration().path else name
    private val associated = if (raw.has("associated")) raw.id("associated") else null
    private val methods = raw.getAsJsonArray("methods").map { it.asJsonObject }
    fun header() = buildString {
        appendLine("interface $name${if (associated != null) "<Output>" else ""} {")
        for (m in methods) {
            val params = m.getAsJsonArray("parameters").mapIndexed { i,p -> "p$i: ${p.asString}" }
            appendLine("fun ${m.id("name")}(${params.joinToString()}): ${m.id("output")}")
        }
        appendLine("}")
    }
    fun rust(abi: CargoAbi, owner: String?, output: (String) -> String = { "" }) = buildString {
        if (owner == null) append("pub trait $name { ") else append("impl $path for $owner { ")
        val concrete = associated?.let { key ->
            val method = methods.firstOrNull { it.string("output") == "Output" }
                ?: invalidContract("Expected an associated output on $name")
            output(method.id("name")).also { append("type $key = $it; ") }
        }
        for (m in methods) {
            val field = m.id("name")
            val args = m.getAsJsonArray("parameters").mapIndexed { i,p -> "p$i: ${abi.rustType(p.asString)}" }
            val mode = if (m["mutable"].asBoolean) "&mut self" else "&self"
            val params = (listOf(mode) + args).joinToString()
            val ret = if (m.string("output") == "Output") concrete!! else abi.rustType(m.string("output"))
            append("fn $field($params) -> $ret")
            if (owner == null) append("; ") else {
                val call = (listOf("self") + args.indices.map { "p$it" }).joinToString()
                append(" { $owner::$field($call) } ")
            }
        }
        append("}")
    }
}
private data class PublicRecord(val name: String, val fields: Map<String, String>)

private val rustName = Regex("[A-Za-z_][A-Za-z_0-9]*")
private val qualified = Regex("[A-Za-z_][A-Za-z_0-9]*(?:::[A-Za-z_][A-Za-z_0-9]*)*(?:::<(?:i32|i64|bool)>)?")
private fun JsonObject.string(key: String) = get(key).asString
private fun JsonObject.id(key: String) = string(key).also {
    if (!rustName.matches(it)) invalidContract("Invalid identifier: $it")
}
private fun JsonObject.declaration(): NativeSymbol {
    val path = string("path")
    if (!qualified.matches(path)) invalidContract("Invalid Rust path: $path")
    val span = getAsJsonObject("origin")?.let { Span(it.string("path"), it["start"].asInt, it["end"].asInt) }
    return NativeSymbol(path, span, get("field")?.asBoolean == true, generic = get("generic")?.asBoolean == true,
        async = get("async")?.asBoolean == true, module = get("module")?.asString,
        callback = get("callback")?.asString?.also { if (it !in setOf("Fn","FnMut","FnOnce")) invalidContract("Unknown callable kind $it") })
}

private fun JsonObject.function(export: Boolean): RustFunction {
    fun JsonObject.mode() = Pass.valueOf(string("mode"))
    fun JsonObject.param() = RustParameter(string("type"), mode())
    val result = getAsJsonObject("result")
    return RustFunction(
        if (export) string("kotlin") else id("name"), id("rust"), getAsJsonObject("receiver")?.param(),
        getAsJsonArray("parameters").map { it.asJsonObject.param() },
        RustResult(result.string("type"), result.mode(), result["from"]?.asInt)
    )
}

/** Qualified Rust imports plus the public facade. Internal specialization never changes this contract. */
internal class CargoAbi(json: JsonObject) {
    val symbols = mutableMapOf<String, NativeSymbol>()
    val inferred = json["inferred"]?.asBoolean == true
    val modules = json["modules"]?.asString.orEmpty()
    val traits = listOf("traits","interfaces").flatMap { k ->
        json[k]?.asJsonArray?.map { BridgeTrait(it.asJsonObject) }.orEmpty()
    }.associateBy { it.kotlin }
    val exports = json.getAsJsonArray("exports").associate {
        val item = it.asJsonObject
        item.string("kotlin") to Export(item.id("rust"), if (inferred) null else item.function(true))
    }
    private val records = json["records"]?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet().orEmpty().associate { (name, raw) ->
        val obj = raw.asJsonObject
        name to PublicRecord(obj.id("name"), obj.getAsJsonObject("fields").entrySet().associate { it.key to it.value.asString })
    }
    val contract: RustContract
    val setters = mutableMapOf<String, Int>()
    val constructors = mutableMapOf<String, Int>()
    val asyncFunctions = mutableSetOf<Int>()
    fun exported(name: String?) = inferred && name in records

    // Flat identifiers in the M5 contract, true member names in Kotlin.
    fun bindingName(owner: String?, name: String) =
        if (inferred && owner != null) "_krs_${owner.length}_${owner}_$name" else name

    init {
        val types = json.getAsJsonArray("types").map { raw ->
            val t = raw.asJsonObject
            val name = t.id("name")
            symbols[name] = t.declaration()
            RustType(name, RustKind.valueOf(t.string("kind")), t["send"]?.asBoolean == true, t["sync"]?.asBoolean == true)
        }
        val imports = json.getAsJsonArray("functions").mapIndexed { i, it ->
            val raw = it.asJsonObject.function(false)
            val target = it.asJsonObject.declaration()
            val fn = raw.copy(name = bindingName(target.module?.replace('.', '_') ?: raw.receiver?.type, raw.name))
            symbols[fn.name] = target
            if (target.async) asyncFunctions += i
            fn
        }.toMutableList()
        for (fn in imports.toList()) {
            val target = symbols.getValue(fn.name)
            if (!target.field) continue
            val name = "_write_${fn.name}"
            setters[fn.name] = imports.size
            symbols[name] = target.copy(setter = true, field = false)
            imports += RustFunction(name, fn.rust, null, listOf(fn.receiver!!.copy(mode = Pass.MUT),
                RustParameter(fn.result.type, Pass.COPY)), RustResult("Unit", Pass.COPY))
        }
        for (t in json.getAsJsonArray("types").map { it.asJsonObject }) {
            val fields = t["constructor"]?.asJsonArray?.map { it.asJsonObject } ?: continue
            val owner = t.id("name")
            val name = "_construct_$owner"
            symbols[name] = symbols.getValue(owner).copy(fields = fields.map { it.id("name") }, module = null)
            constructors[owner] = imports.size
            imports += RustFunction(name, owner, null, fields.map { RustParameter(it.id("type"), Pass.COPY) },
                RustResult(owner, if (t.string("kind") == "COPY") Pass.COPY else Pass.MOVE))
        }
        if (exports.isEmpty() && records.isEmpty() && traits.isEmpty() || exports.size != json.getAsJsonArray("exports").size() ||
            exports.values.distinctBy { it.rust }.size != exports.size)
            invalidContract("Expected a non-empty set of distinct Rust exports")
        contract = RustContract(1, json.string("package"), "// Cargo provides the bound Rust declarations.", types, imports)
    }

    fun rustType(name: String): String = when (name) {
        "Int" -> "i32"
        "Boolean" -> "bool"
        "Char" -> "u16"
        "OwnedText" -> "std::string::String"
        "Double" -> "f64"
        "Long" -> "i64"
        "Unit" -> "()"
        "IntArray" -> "Vec<i32>"
        "String" -> "str"
        "T", "IntCallback" -> "T"
        else -> when {
            exported(name) -> "crate::kotlin::${records.getValue(name).name}"
            name.endsWith('?') -> "Option<${rustType(name.dropLast(1))}>"
            '<' in name && name.endsWith('>') -> {
                val container = when(name.substringBefore('<')) {
                    "MutableList" -> "Vec"
                    "RustBox" -> "Box"
                    "RustResult" -> "Result"
                    "KotlinResult" -> "Result"
                    "RustMap" -> "std::collections::HashMap"
                    else -> invalidContract("Unknown container $name")
                }
                val parts = mutableListOf<String>()
                var depth = 0
                var start = 0
                val content = name.substringAfter('<').dropLast(1)
                for ((i,c) in content.withIndex()) when(c) {
                    '<' -> depth++
                    '>' -> depth--
                    ',' -> if (depth == 0) { parts += content.substring(start,i); start = i+1 }
                }
                parts += content.substring(start)
                if (name.startsWith("KotlinResult<")) "Result<${rustType(parts.single())},__KrsFault>"
                else container + parts.joinToString(",", "<", ">") { rustType(it) }
            }
            contract.types.any { it.name == name && it.kind == RustKind.RC } ->
                "std::rc::Rc<${symbols.getValue(name).path}>"
            else -> symbols[name]?.path ?: records.values.singleOrNull { it.name == name }?.name
                ?: invalidContract("Unbound Rust type $name")
        }
    }

    private fun failure(message: String, site: SourceSpan? = null): Nothing =
        throw Rejection(Diagnostic(Stage.CONTRACT, "KRS-ABI", message, site))

    private fun typeName(type: Type, program: Program): String = when (type) {
        Type.INT -> "Int"
        Type.LONG -> "Long"
        Type.TEXT -> "String"
        Type.UNIT -> "Unit"
        Type.BOOL -> "Boolean"
        is Type.Native -> type.declaration.name
        is Type.Optional -> typeName(type.element, program) + "?"
        is Type.Array -> if (type.element == Type.INT && !type.list) "IntArray"
            else if (inferred) "MutableList<${typeName(type.element,program)}>" else failure("Unsupported exported element")
        is Type.Std -> {
            val name = when(type.shape) {
                Shape.DOUBLE -> "Double"
                Shape.TEXT -> "OwnedText"
                Shape.CHAR -> "Char"
                Shape.BOX -> "RustBox"
                Shape.NATIVE_RESULT -> "RustResult"
                Shape.RESULT -> "KotlinResult"
                Shape.HASH_MAP -> "RustMap"
                Shape.PARAMETER -> "T"
                else -> failure("No stable Cargo representation for $type")
            }
            if (type.args.isEmpty()) name else name + type.args.joinToString(",", "<", ">") { typeName(it,program) }
        }
        is Type.View -> typeName(type.target, program)
        is Type.Object -> records[program.records[type.id].publicName]?.name ?: failure("Unpublished record")
        else -> failure("No stable Cargo representation for $type")
    }

    /** Each facade item has a Kotlin span even though its Rust name is chosen by the crate. */
    fun facade(program: Program, plan: Plan, names: Map<SymbolId, String>): List<Pair<SourceSpan,String>> = buildList {
        for ((key, record) in records) {
            val decl = program.records.singleOrNull { it.publicName == key } ?: failure("Cannot export record $key")
            if (plan.regions.families.of(Type.Object(decl.id)) != null ||
                decl.fields.any { field ->
                    val nested = (field.type as? Type.Object)?.let { exported(program.records[it.id].publicName) } == true
                    (!nested && field.type !in listOf(Type.INT, Type.LONG, Type.BOOL)) || !rustName.matches(field.name)
                }) failure("Expected scalar fields or a closed public record", decl.site)
            val fields = decl.fields.associate { it.name to rustType(typeName(it.type, program)) }
            if (fields != record.fields) failure("Public fields changed for $key, expected ${record.fields}, found $fields", decl.site)
            if (inferred) {
                val args = decl.fields.sortedBy { it.parameter }.joinToString { "${it.name}: ${fields.getValue(it.name)}" }
                add(decl.site to "impl ${record.name} { pub fn new($args) -> Self { Self { ${fields.keys.joinToString()} } } }")
                for (base in decl.interfaces) add(decl.site to traits.getValue(base).rust(this@CargoAbi,record.name) { method ->
                    val target = program.module.declarations.values.single { it.signature.memberOf == key && it.signature.name == method }
                    rustType(typeName(target.signature.result,program))
                })
                for ((id, def) in program.module.declarations) {
                    val f = def.signature
                    if (f.memberOf != key) continue
                    val summary = plan.functions.getValue(id)
                    if (plan.effects[id].fallible || f.suspending || !rustName.matches(f.name))
                        failure("Unsupported public method ${f.name}", f.site)
                    val parameters = f.parameters.drop(1)
                    val receiver = when (summary.parameters.first()) {
                        Pass.READ -> "&self"
                        Pass.MUT -> "&mut self"
                        else -> "self"
                    }
                    val args = parameters.mapIndexed { i, p ->
                        val mode = summary.parameters[i+1]
                        val prefix = when(mode) { Pass.READ -> "&"; Pass.MUT -> "&mut "; else -> "" }
                        "p$i: $prefix${rustType(typeName(p.type, program))}"
                    }
                    val params = (listOf(receiver) + args).joinToString()
                    val call = (listOf("self") + args.indices.map { "p$it" }).joinToString()
                    val result = rustType(typeName(f.result, program))
                    add(f.site to "impl ${record.name} { pub fn ${f.name}($params) -> $result { ${names.getValue(id)}($call) } }")
                }
                continue
            }
            val body = fields.entries.joinToString { (name, ty) -> "pub $name: $ty" }
            add(decl.site to "pub struct ${record.name} { $body }")
        }
        for ((key, api) in exports) {
            val definition = program.module.declarations.values.singleOrNull { it.signature.publicName == key }
                ?: failure("Expected one public Kotlin function named $key")
            val f = definition.signature
            val modes = plan.functions.getValue(definition.id)
            val result = f.result
            if (inferred && (result is Type.Callback || f.parameters.any { it.type.callable })) {
                fun ty(t: Type): String = rustType(typeName(t,program))
                fun callable(t: Type.Callback, kind: String) =
                    "$kind(${t.inputs.joinToString { ty(it) }}) -> ${ty(t.result)}"
                if (f.suspending || f.generic || modes.returned != null) failure("Unsupported callable export", f.site)
                val generics = mutableListOf<String>()
                val args = f.parameters.mapIndexed { i,p ->
                    val mode = modes.parameters[i]
                    val prefix = when(mode) { Pass.READ -> "&"; Pass.MUT -> "&mut "; else -> "" }
                    val t = if (p.type is Type.Callback) {
                        val demand = plan.callbacks.getValue(definition.id).parameters[i] ?: dev.evilkt.krs.ownership.Demand()
                        generics += "C$i: " + callable(p.type,demand.kind(p.type).trait) + if (demand.escape) " + 'static" else ""
                        "C$i"
                    } else ty(p.type)
                    "p$i: $prefix$t"
                }
                val params = if (generics.isEmpty()) "" else generics.joinToString(", ","<",">")
                val ret = if (result is Type.Callback) "impl " + callable(result,modes.callbacks.single().trait) else ty(result)
                val call = args.indices.joinToString { "p$it" }
                add(f.site to "pub fn ${api.rust}$params(${args.joinToString()}) -> $ret { ${names.getValue(definition.id)}($call) }")
                continue
            }
            val output = modes.resultMode ?: when {
                result == Type.TEXT -> Pass.STATIC
                result.copyable -> Pass.COPY
                else -> Pass.MOVE
            }
            val actual = f.parameters.mapIndexed { i, p -> RustParameter(typeName(p.type, program), modes.parameters[i]) }
            val ret = RustResult(typeName(result, program), output, modes.returned)
            if (!inferred && f.parameters.any { it.type is Type.Object }) failure("Unsupported record argument for $key", f.site)
            val expected = api.expected
            if (expected != null && (actual != expected.parameters || ret != expected.result))
                failure("Signature mismatch for $key: expected ${expected.parameters} -> ${expected.result}, inferred $actual -> $ret", f.site)
            fun ty(name: String, mode: Pass, tied: Boolean): String {
                val life = if (tied) "'a " else ""
                return when (mode) {
                    Pass.MUT -> "&${life}mut "
                    Pass.READ -> "&$life"
                    Pass.STATIC -> "&'static "
                    else -> ""
                } + rustType(name)
            }
            val args = actual.mapIndexed { i, p -> "p$i: ${ty(p.type, p.mode, modes.returned == i)}" }
            val call = names.getValue(definition.id) + actual.indices.joinToString(", ", "(", ")") { "p$it" }
            val life = when {
                f.generic && ret.from != null -> "<'a,T>"
                f.generic -> "<T>"
                ret.from != null -> "<'a>"
                else -> ""
            }
            if (f.suspending) {
                val inputs = actual.indices.joinToString("") { ", p$it" }
                val outputType = ty(ret.type,ret.mode,false)
                add(f.site to """
                    pub async fn ${api.rust}$life(${args.joinToString()}) -> Result<$outputType, __KrsFault> {
                        let flag = __KrsCancel::new(false);
                        let mut future = std::pin::pin!(${names.getValue(definition.id)}(&flag$inputs));
                        __KrsAwait { task: future.as_mut(), cancel: &flag, pending: false }.await
                    }
                """.trimIndent())
                continue
            }
            val body = if (result is Type.Object && !inferred) {
                val fields = program.records[result.id].fields.joinToString { "${it.name}: value.f${it.index}" }
                "let value = $call; ${ret.type} { $fields }"
            } else call
            add(f.site to "pub fn ${api.rust}$life(${args.joinToString()}) -> ${ty(ret.type, ret.mode, ret.from != null)} { $body }")
        }
    }
}
