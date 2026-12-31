package dev.evilkt.krs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.nio.file.Path
import kotlin.io.path.readText

/** The Rust implementation is explicit input. No crate or host symbol discovery. */
data class RustContract(
    val version: Int,
    val packageName: String,
    val source: String,
    val types: List<RustType>,
    val functions: List<RustFunction>,
) {
    companion object {
        fun load(path: Path): RustContract = parse(path.readText()) { path.resolveSibling(it).readText() }

        /** Resolve the implementation relative to the manifest, or from an editor buffer. */
        fun parse(json: String, readSource: (String) -> String): RustContract {
            val reader = JsonReader(json.reader()).apply { strictness = Strictness.STRICT }
            val doc = JsonParser.parseReader(reader).asJsonObject
            require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing data in Rust contract" }
            doc.fields("version", "package", "source", "types", "functions")
            val types = doc.array("types").map {
                it.fields("name", "kind", "send", "sync")
                RustType(it.string("name"), RustKind.valueOf(it.string("kind")), it.flag("send"), it.flag("sync"))
            }
            val functions = doc.array("functions").map { fn ->
                fn.fields("name", "rust", "receiver", "parameters", "result")
                val result = fn.required("result").asJsonObject
                result.fields("type", "mode", "from")
                RustFunction(
                    fn.string("name"), fn.string("rust"),
                    fn["receiver"]?.asJsonObject?.parameter(),
                    fn.array("parameters").map { it.parameter() },
                    RustResult(result.string("type"), Pass.valueOf(result.string("mode")), result["from"]?.let { result.integer("from") })
                )
            }
            return RustContract(doc.integer("version"), doc.string("package"), readSource(doc.string("source")), types, functions)
        }
    }
}

enum class RustKind { OWNED, COPY, RC }
enum class Pass { COPY, MOVE, READ, MUT, STATIC }
data class RustType(val name: String, val kind: RustKind, val send: Boolean = false, val sync: Boolean = false)

private fun JsonObject.flag(key: String): Boolean {
    val value = get(key) ?: return false
    require(value.isJsonPrimitive && value.asJsonPrimitive.isBoolean) { "Expected boolean for $key" }
    return value.asBoolean
}
data class RustParameter(val type: String, val mode: Pass)
/** from indexes the complete input list, including the optional receiver at index zero. */
data class RustResult(val type: String, val mode: Pass, val from: Int? = null)
data class RustFunction(
    val name: String, val rust: String, val receiver: RustParameter?,
    val parameters: List<RustParameter>, val result: RustResult,
) {
    val inputs get() = listOfNotNull(receiver) + parameters
}

private fun JsonObject.fields(vararg keys: String) {
    val extra = keySet() - keys.toSet()
    require(extra.isEmpty()) { "Unknown contract fields: $extra" }
}
private fun JsonObject.required(key: String) = requireNotNull(get(key)) { "Missing contract field: $key" }
private fun JsonObject.string(key: String): String {
    val value = required(key)
    require(value.isJsonPrimitive && value.asJsonPrimitive.isString) { "Expected string for $key" }
    return value.asString
}
private fun JsonObject.integer(key: String): Int {
    val value = required(key)
    require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber) { "Expected integer for $key" }
    return value.asString.toInt()
}
private fun JsonObject.array(key: String) = required(key).asJsonArray.map { it.asJsonObject }
private fun JsonObject.parameter(): RustParameter {
    fields("type", "mode")
    return RustParameter(string("type"), Pass.valueOf(string("mode")))
}
