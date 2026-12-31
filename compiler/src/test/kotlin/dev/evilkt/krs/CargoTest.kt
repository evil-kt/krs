package dev.evilkt.krs

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.evilkt.krs.cargo.*
import dev.evilkt.krs.editor.LanguageServer
import java.io.*
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.test.*

internal fun File.cargo(action: String, vararg flags: String, succeeds: Boolean = true): String {
    val krs = File("compiler/build/install/krs/bin/krs").canonicalFile
    val log = resolve("build-output.txt")
    val cmd = ProcessBuilder(krs.path, "cargo", action, "--locked", *flags)
        .directory(this).redirectErrorStream(true).redirectOutput(log)
    cmd.environment()["JAVA_HOME"] = System.getProperty("java.home")
    if (java.lang.Boolean.getBoolean("krs.cargo.offline")) cmd.environment()["CARGO_NET_OFFLINE"] = "true"
    val process = cmd.start()
    try {
        assertTrue(process.waitFor(240, TimeUnit.SECONDS), "Timed out: ${log.readText()}")
        val output = log.readText()
        assertEquals(succeeds, process.exitValue() == 0, output)
        return output
    } finally {
        if (process.isAlive) process.destroyForcibly()
    }
}

class CargoTest {
    private fun project(root: File): File {
        for (path in listOf("examples/mixed", "cargo/krs-build")) {
            val base = File(path)
            base.walkTopDown().onEnter { it.name != "target" }.filter { it.isFile }.forEach {
                it.copyTo(root.resolve(path).resolve(it.relativeTo(base)))
            }
        }
        return root.resolve("examples/mixed")
    }

    private fun File.pointer(action: String) = resolve("target/krs/mixed-shelf/$action/current.json")
    private fun File.document() = JsonParser.parseString(readText()).asJsonObject
    private fun File.publishedRust() = File(pointer("build").document()["rust"].asString).readText()

    @Test fun mixedCratePublicationAndIncrementalEquivalence() = workspace { root ->
        val crate = project(root)
        val sdkUse = crate.resolve("kotlin/Numbers.kt")
        sdkUse.writeText(sdkUse.readText().replace("identity(amount + amount)", "identity(maxOf(amount + amount, 0))"))
        assertContains(crate.cargo("build"), "krs initial")
        val pointer = crate.pointer("build")
        val manifest = pointer.document()
        val artifacts = manifest["artifacts"].asJsonArray.map { File(it.asString) }
        assertTrue(artifacts.any { it.name.endsWith(".rlib") && it.isFile })
        val exe = artifacts.single { it.name == "mixed-shelf" }
        assertEquals(listOf("42", "海风 / 42"), root.execute(exe.path))
        val original = crate.publishedRust()
        assertContains(original, "_maxOf(")
        assertContains(original, "crate::catalog::Book::advance")
        assertContains(original, "scoring::score")
        assertContains(original, "pub fn heading<'a>")
        assertContains(original, "pub struct Report")
        assertContains(crate.cargo("build"), "krs cargo-fresh")
        val test = crate.cargo("test", "--features", "bonus")
        assertContains(test, "2 passed")
        val bonus = File(crate.pointer("test").document()["editor"].asString).document()
        val features = bonus["request"].asJsonObject["environment"].asJsonObject["features"].asJsonArray
        assertTrue(features.any { it.asString == "bonus" })
        val user = crate.resolve("kotlin/Numbers.kt")
        val numbers = user.readText()
        user.writeText(numbers.replace("amount + amount", "amount + 1"))
        val partial = crate.cargo("build")
        assertContains(partial, "krs incremental")
        val changed = crate.publishedRust()
        assertNotEquals(original, changed)
        val decision = pointer.document()["decision"].asJsonObject
        assertTrue(decision["reused"].asJsonArray.any { it.asString == "shelf.progress" })
        assertTrue(decision["emitted"].asJsonArray.any { it.asString == "shelf.adjust" })
        crate.cargo("build", "--no-incremental")
        assertEquals(changed, crate.publishedRust())
        val previous = pointer.readText()
        val catalog = crate.resolve("src/catalog.rs")
        val valid = catalog.readText()
        catalog.writeText(valid.replace("audit(text: &str)", "audit(text: &'static str)"))
        val rejected = crate.cargo("build", succeeds = false)
        assertContains(rejected, "KRS-LIFETIME")
        assertContains(rejected, "Shelf.kt:")
        assertEquals(previous, pointer.readText())
        catalog.writeText(valid.replace("pub fn advance", "fn advance"))
        val inaccessible = crate.cargo("build", succeeds = false)
        assertContains(inaccessible, "E0624")
        assertContains(inaccessible, "Shelf.kt:10:30:")
        assertEquals(previous, pointer.readText())
        catalog.writeText(valid + "\ncompile_error!(\"native compile failure\");\n")
        assertContains(crate.cargo("build", succeeds = false), "native compile failure")
        assertEquals(previous, pointer.readText())
        assertEquals(listOf("42", "海风 / 42"), root.execute(exe.path))
        catalog.writeText(valid)
        user.writeText(numbers)
        crate.cargo("build")
        assertEquals(original, crate.publishedRust())
        val tested = crate.pointer("test").readText()
        crate.resolve("tests/roundtrip.rs").appendText("\n#[test] fn deliberate_failure() { panic!(\"test failed\"); }\n")
        assertContains(crate.cargo("test", "--features", "bonus", succeeds = false), "deliberate_failure")
        assertEquals(tested, crate.pointer("test").readText())
        checkEditing(crate)
    }

    private fun checkEditing(crate: File) {
        val file = crate.resolve("kotlin/Shelf.kt")
        val uri = file.toURI().toString()
        val text = file.readText()
        val input = ByteArrayOutputStream()
        val output = ByteArrayOutputStream()
        fun send(method: String, id: Int? = null, params: Map<String, Any> = emptyMap()) {
            val data = json.toJson(mapOf("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params)).toByteArray()
            input.write("Content-Length: ${data.size}\r\n\r\n".toByteArray())
            input.write(data)
        }
        val doc = mapOf("uri" to uri)
        val range = mapOf("start" to mapOf("line" to 0, "character" to 0),
            "end" to mapOf("line" to 200, "character" to 0))
        fun change(code: String) = send("textDocument/didChange", params = mapOf(
            "textDocument" to doc, "contentChanges" to listOf(mapOf("text" to code))))
        fun definition(name: String, id: Int) {
            val line = text.lines().indexOfFirst { name in it && !it.startsWith("import") }
            send("textDocument/definition", id, mapOf("textDocument" to doc, "position" to
                mapOf("line" to line, "character" to text.lines()[line].indexOf(name))))
        }
        send("initialize", 1)
        send("textDocument/didOpen", params = mapOf("textDocument" to doc + ("text" to text)))
        definition("advance", 2)
        definition("Book", 3)
        definition("defaultScore", 4)
        val extra = "\nclass Node(val n: Int) { var next: Node? = null }\n" +
            "private fun graph(): Int { val x = Node(42); x.next = x; return x.next!!.n }\n"
        change(text + extra)
        send("textDocument/inlayHint", 5, mapOf("textDocument" to doc, "range" to range))
        change(text.replace("consume(text)", "consume(text) + consume(text)"))
        change(text)
        send("shutdown", 6)
        send("exit")
        val server = LanguageServer(crate.pointer("build").toPath())
        assertEquals(0, server.serve(input.toByteArray().inputStream(), output))
        val replies = output.toByteArray().inputStream()
        val messages = buildList {
            while (replies.available() > 0) {
                val header = StringBuilder()
                while (!header.endsWith("\r\n\r\n")) {
                    val byte = replies.read()
                    check(byte >= 0)
                    header.append(byte.toChar())
                }
                val size = header.toString().removePrefix("Content-Length: ").trim().toInt()
                add(JsonParser.parseString(replies.readNBytes(size).decodeToString()).asJsonObject)
            }
        }
        fun reply(id: Int) = messages.single { it["id"]?.asInt == id }["result"]
        for ((i, name) in listOf("advance", "Book", "score").withIndex()) {
            val result = reply(i + 2).asJsonObject
            val dest = File(URI(result["uri"].asString))
            val start = result["range"].asJsonObject["start"].asJsonObject
            assertTrue(dest.readLines()[start["line"].asInt].substring(start["character"].asInt).startsWith(name))
        }
        val labels = reply(5).asJsonArray.map { it.asJsonObject["label"].asString }
        assertTrue(labels.containsAll(listOf("&", "&mut", "move", "Vec", "owned", "String", "Rc")), labels.toString())
        assertTrue(reply(5).asJsonArray.any { "使用至" in it.asJsonObject["tooltip"].asString })
        assertTrue(labels.any { it.startsWith("region#") })
        val reports = messages.filter { it["method"]?.asString == "textDocument/publishDiagnostics" }
            .map { it["params"].asJsonObject["diagnostics"].asJsonArray }
        assertTrue(reports.any { issues -> issues.any { it.asJsonObject["code"].asString == "KRS-MOVED" } })
        assertTrue(reports.last().isEmpty)
        assertEquals(text, file.readText())
    }

    @Test fun contractAndEnvironmentInvalidateIndependentOfKotlinTypes() {
        fun request(mode: String, feature: String = "default") = JsonParser.parseString("""
            {"version":1,"environment":{"features":["$feature"]},"contract":{
              "package":"native.bindings","types":[],
              "functions":[{"name":"audit","rust":"audit","path":"crate::audit",
                "parameters":[{"type":"String","mode":"$mode"}],"result":{"type":"Unit","mode":"COPY"}}],
              "exports":[{"kotlin":"api.inspected","rust":"inspected","parameters":[],
                "result":{"type":"Int","mode":"COPY"}}]}}
        """).asJsonObject
        val files = listOf(SourceFile("Example.kt",
            "package api\nimport native.bindings.audit\nfun inspected(): Int { audit(\"ok\"); return 42 }\nfun independent() = 7"))
        fun compile(data: JsonObject, previous: Candidate? = null): Candidate {
            val diagnostics = mutableListOf<Diagnostic>()
            return assertNotNull(compileModule(data, files, previous, diagnostics), diagnostics.toString())
        }
        val first = compile(request("READ"))
        assertEquals("hit", compile(request("READ"), first).decision.reason)
        val retained = compile(request("STATIC"), first)
        assertContains(retained.decision.invalidated.getValue("api.inspected"), "DEPENDENCY")
        assertContains(retained.decision.reused, "api.independent")
        assertEquals(compile(request("STATIC")).rust, retained.rust)
        val feature = compile(request("STATIC", "changed"), retained)
        assertEquals("environment", feature.decision.reason)
        assertTrue(feature.decision.reused.isEmpty())
        val bad = request("STATIC")
        bad["contract"].asJsonObject["exports"].asJsonArray[0].asJsonObject["result"].asJsonObject.addProperty("type", "Long")
        val failure = assertFailsWith<Rejection> { compile(bad, retained) }
        assertEquals("KRS-ABI", failure.diagnostic.code)
        assertEquals("Example.kt", failure.diagnostic.location?.path)
    }
}
