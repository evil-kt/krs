package dev.evilkt.krs.editor

import com.google.gson.*
import dev.evilkt.krs.*
import dev.evilkt.krs.cargo.*
import dev.evilkt.krs.stdlib.StandardLibrary
import java.io.*
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.*

private val rpc = GsonBuilder().serializeNulls().disableHtmlEscaping().create()
private fun uri(path: String) = Path.of(path).toUri().toASCIIString()
private fun position(text: String, raw: Int): Map<String, Int> {
    val offset = raw.coerceIn(0, text.length)
    return mapOf("line" to text.take(offset).count { it == '\n' },
        "character" to offset - text.lastIndexOf('\n', offset - 1) - 1)
}
private fun range(text: String, start: Int, end: Int) =
    mapOf("start" to position(text, start), "end" to position(text, end))

/** Full-document sync over stdio. Only the editor's in-memory draft changes on edits. */
internal class LanguageServer(private val pointer: Path) {
    private val open = linkedMapOf<String, String>()
    private lateinit var baseline: EditorIndex
    private var current: EditorIndex? = null
    private var problems = listOf<Diagnostic>()
    private var contents = mapOf<String, String>()

    private fun reload() {
        val doc = JsonParser.parseString(pointer.readText()).asJsonObject
        baseline = if (doc.has("editor")) json.fromJson(Path.of(doc["editor"].asString).readText(), EditorIndex::class.java)
            else json.fromJson(doc, EditorIndex::class.java)
    }

    private fun update() {
        val inputs = baseline.inputs.map { it.copy(text = open[it.path] ?: it.text) }
        val files = inputs.associate { it.path to it.text }.toMutableMap()
        for (path in baseline.links.flatMap { listOf(it.use.path, it.target.path) }.distinct()) {
            if (path !in files) runCatching { Path.of(path).readText() }.getOrNull()?.let { files[path] = it }
        }
        contents = files
        if (inputs == baseline.inputs) {
            current = baseline
            problems = baseline.diagnostics
            return
        }
        val diagnostics = mutableListOf<Diagnostic>()
        current = try {
            compileModule(baseline.request, inputs, null, diagnostics)?.editor
        } catch (error: Rejection) {
            diagnostics += error.diagnostic
            null
        } catch (error: Exception) {
            diagnostics += Diagnostic(Stage.INPUT, "KRS-EDITOR", error.message ?: "Analysis failed")
            null
        }
        problems = diagnostics
    }

    private fun location(site: SourceSpan): Any {
        val text = contents[site.path].orEmpty()
        return mapOf("uri" to uri(site.path), "range" to range(text, site.start, site.end))
    }

    private fun diagnostics(path: String): List<Any> = problems.mapNotNull { diagnostic ->
        val site = diagnostic.location
        if (site != null && site.path != path) return@mapNotNull null
        val text = contents[path].orEmpty()
        mapOf("range" to range(text, site?.start ?: 0, site?.end ?: 0), "source" to "krs",
            "code" to diagnostic.code, "message" to diagnostic.message,
            "severity" to if (diagnostic.severity == Severity.ERROR) 1 else 2,
            "relatedInformation" to diagnostic.related.map { mapOf("location" to location(it), "message" to "相关使用位置") })
    }

    private fun offset(text: String, pos: JsonObject): Int {
        var start = 0
        repeat(pos["line"].asInt) {
            val end = text.indexOf('\n', start)
            if (end < 0) return text.length
            start = end + 1
        }
        return (start + pos["character"].asInt).coerceIn(0, text.length)
    }

    private fun symbol(path: String, pos: JsonObject): DefinitionLink? {
        val offset = offset(contents[path] ?: return null, pos)
        val links = current?.links ?: return null
        val ref = links.filter { it.use.path == path && offset in it.use.start until it.use.end }
            .minByOrNull { it.use.end - it.use.start }
        return ref ?: links.firstOrNull { it.target.path == path && offset in it.target.start until it.target.end }
    }

    private fun definition(path: String, pos: JsonObject): Any? {
        val link = symbol(path, pos) ?: return null
        val target = link.target
        val text = contents[target.path] ?: return null
        val name = link.declaration.substringBefore("::<").substringAfterLast("::")
        if (target.end > text.length || text.substring(target.start, target.end) != name) return null
        return mapOf("uri" to uri(target.path), "range" to range(text, target.start, target.end))
    }

    private fun references(link: DefinitionLink, includeDefinition: Boolean): List<Any> {
        val sites = current!!.links.filter { it.target == link.target }.map { it.use }.distinct()
        val locations = sites.map { location(it) }.toMutableList()
        val t = link.target
        if (includeDefinition) contents[t.path]?.let {
            locations += mapOf("uri" to uri(t.path), "range" to range(it,t.start,t.end))
        }
        return locations
    }

    // Return a WorkspaceEdit only for exact occurrences, in the active module, on the published snapshot.
    private fun rename(link: DefinitionLink, name: String): Any? {
        if (current !== baseline || open.any { (file,text) -> text != contents[file] } ||
            !link.declaration.startsWith("kotlin::") ||
            !name.matches(Regex("[a-zA-Z_][a-zA-Z0-9_]*")) || name in reserved) return null
        val target = link.target
        val expected = link.declaration.substringAfterLast("::")
        if (baseline.inputs.none { it.path == target.path }) return null
        val edits = mutableMapOf<String,MutableList<Any>>()
        fun edit(file: String, start: Int, end: Int): Boolean {
            val source = contents[file] ?: return false
            if (end > source.length || source.substring(start,end) != expected ||
                runCatching { Path.of(file).readText() }.getOrNull() != source ||
                Regex("\\b$name\\b").containsMatchIn(source)) return false
            edits.getOrPut(uri(file)) { mutableListOf() }.add(mapOf("range" to range(source,start,end), "newText" to name))
            return true
        }
        if (!edit(target.path,target.start,target.end)) return null
        for (site in baseline.links.filter { it.target == target }.map { it.use }.distinct())
            if (!edit(site.path,site.start,site.end)) return null
        // Refuse incomplete renames (including unindexed imports or untracked uses).
        for (file in contents.keys.filter { uri(it) in edits }) {
            if (Regex("\\b"+Regex.escape(expected)+"\\b").findAll(contents.getValue(file)).count() != edits.getValue(uri(file)).size)
                return null
        }
        return mapOf("changes" to edits)
    }

    private val reserved = "fn fun type class struct mod if for match in is as use impl mut val var return self super package import async await move".split(' ')

    private fun completions(): List<Any> {
        val contract = baseline.request["contract"].asJsonObject
        val labels = mutableSetOf<String>()
        for (key in listOf("functions","types","exports")) for (item in contract[key].asJsonArray) {
            val obj = item.asJsonObject
            labels += (obj["name"] ?: obj["rust"]).asString
        }
        return labels.sorted().map { mapOf("label" to it,"detail" to "krs") } +
            StandardLibrary.current.declarations.map { mapOf("label" to it.signature.substringBefore("(").substringAfterLast('.'),
                "detail" to it.signature + " → " + it.result) }
    }

    private fun hints(path: String, requested: JsonObject): List<Any> {
        val snapshot = current ?: return emptyList()
        val text = contents[path] ?: return emptyList()
        val start = offset(text, requested.getAsJsonObject("start"))
        val end = offset(text, requested.getAsJsonObject("end"))
        return buildList {
            fun hint(site: SourceSpan, label: String, reason: String) {
                if (site.path == path && site.start in start until end)
                    add(mapOf("position" to position(text, site.start), "label" to label,
                        "tooltip" to reason, "paddingRight" to true))
            }
            for (h in snapshot.hints) {
                val last = h.uses.maxByOrNull { it.end }
                val interval = if (last == null) "" else {
                    val p = position(text, last.end)
                    "，使用至 ${p.getValue("line")+1} 行 ${p.getValue("character")+1} 列"
                }
                hint(h.site, h.label, h.reason + interval)
            }
            for (r in snapshot.regions) for (site in r.origins) hint(site,
                "region#${r.group} [${r.capacity ?: "caller"}]", "${r.lifetime}，预留槽位 ${r.storageSlots ?: "caller"}")
        }
    }

    fun serve(source: InputStream, sink: OutputStream): Int {
        val input = source.buffered()
        fun send(message: Any) {
            val bytes = rpc.toJson(message).toByteArray()
            sink.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray())
            sink.write(bytes)
            sink.flush()
        }
        fun publish(path: String, diagnostics: List<Any>) {
            send(mapOf("jsonrpc" to "2.0", "method" to "textDocument/publishDiagnostics",
                "params" to mapOf("uri" to uri(path), "diagnostics" to diagnostics)))
        }
        reload()
        update()
        var shutdown = false
        while (true) {
            val message = receive(input) ?: return 0
            val id = message["id"]
            val method = message["method"]?.asString ?: continue
            val params = message["params"]?.takeIf { it.isJsonObject }?.asJsonObject
            val document = params?.getAsJsonObject("textDocument")
            val path = document?.get("uri")?.asString?.let {
                val file = Path.of(URI.create(it))
                if (file.exists()) file.toRealPath().toString() else file.toString()
            }
            val result: Any? = when (method) {
                "initialize" -> mapOf("capabilities" to mapOf("positionEncoding" to "utf-16",
                    "textDocumentSync" to 1, "definitionProvider" to true, "inlayHintProvider" to true,
                    "referencesProvider" to true, "renameProvider" to true, "hoverProvider" to true,
                    "completionProvider" to mapOf("triggerCharacters" to listOf(".",":"))))
                "shutdown" -> { shutdown = true; null }
                "exit" -> return if (shutdown) 0 else 1
                "textDocument/didOpen", "textDocument/didChange", "textDocument/didClose", "workspace/didChangeWatchedFiles" -> {
                    when (method) {
                        "workspace/didChangeWatchedFiles" -> reload()
                        "textDocument/didClose" -> if (path != null) { open.remove(path); publish(path, emptyList()) }
                        else -> if (path in contents && path != null) {
                            open[path] = if (method.endsWith("didOpen")) document["text"].asString
                                else params.getAsJsonArray("contentChanges").last().asJsonObject["text"].asString
                        }
                    }
                    update()
                    open.keys.forEach { publish(it, diagnostics(it)) }
                    continue
                }
                "textDocument/definition" -> definition(path!!, params.getAsJsonObject("position"))
                "textDocument/completion" -> completions()
                "textDocument/references" -> symbol(path!!,params.getAsJsonObject("position"))?.let {
                    references(it,params["context"]?.asJsonObject?.get("includeDeclaration")?.asBoolean == true)
                }.orEmpty()
                "textDocument/rename" -> symbol(path!!,params.getAsJsonObject("position"))?.let {
                    rename(it,params["newName"].asString)
                }
                "textDocument/hover" -> symbol(path!!,params.getAsJsonObject("position"))?.let { link ->
                    val fn = baseline.request["contract"].asJsonObject["functions"].asJsonArray.map { it.asJsonObject }
                        .firstOrNull { it["path"]?.asString == link.declaration }
                    val detail = fn?.let { "\n" + it["parameters"] + " → " + it["result"] }.orEmpty()
                    mapOf("contents" to mapOf("kind" to "plaintext","value" to link.declaration + detail))
                }
                "textDocument/inlayHint" -> hints(path!!, params.getAsJsonObject("range"))
                else -> {
                    if (id != null) send(mapOf("jsonrpc" to "2.0", "id" to id,
                        "error" to mapOf("code" to -32601, "message" to "Unsupported method $method")))
                    continue
                }
            }
            if (id != null) send(mapOf("jsonrpc" to "2.0", "id" to id, "result" to result))
        }
    }

    private fun receive(input: BufferedInputStream): JsonObject? {
        var size = -1
        while (true) {
            val header = StringBuilder()
            while (true) {
                val byte = input.read()
                if (byte < 0) return null
                if (byte == 10) break
                if (byte != 13) header.append(byte.toChar())
            }
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true))
                size = header.toString().substringAfter(':').trim().toInt()
        }
        require(size >= 0) { "Missing Content-Length" }
        return JsonParser.parseString(input.readNBytes(size).decodeToString()).asJsonObject
    }
}
