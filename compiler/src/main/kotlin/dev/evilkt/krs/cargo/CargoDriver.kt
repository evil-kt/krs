package dev.evilkt.krs.cargo

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.evilkt.krs.backend.rustDiagnostic
import java.io.File
import java.io.PrintStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardOpenOption.*
import kotlin.io.path.*

private data class Published(
    val packageId: String, val revision: String, val editor: String, val rust: String,
    val artifacts: List<String>, val key: String, val decision: Decision,
)

private fun metadata(manifest: Path, cargo: List<String>): JsonObject {
    val child = ProcessBuilder(cargo + listOf("metadata", "--no-deps", "--format-version=1", "--manifest-path", manifest.toString()))
        .directory(manifest.parent.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val text = child.inputStream.bufferedReader().readText()
    require(child.waitFor() == 0) { "Cargo could not load $manifest" }
    return JsonParser.parseString(text).asJsonObject
}

internal fun classpath(): String =
    System.getProperty("java.class.path").split(File.pathSeparator).joinToString(File.pathSeparator) {
        Path.of(it).toAbsolutePath().normalize().toString()
    }

internal fun runCargo(args: List<String>, out: PrintStream, err: PrintStream): Int {
    val action = args.firstOrNull()
    require(action in listOf("build", "check", "test", "run","doc","clippy")) { "Expected cargo build, check, test, run, clippy or doc" }
    var manifest = Path.of("Cargo.toml")
    var targetDir: Path? = null
    var rebuild = false
    var driver: AstDriver? = null
    val flags = mutableListOf<String>()
    val tokens = args.drop(1).iterator()
    while (tokens.hasNext()) {
        val arg = tokens.next()
        fun value(): String {
            require(tokens.hasNext()) { "Missing value for $arg" }
            return tokens.next()
        }
        when (arg) {
            "--ast" -> driver = AstDriver()
            "--no-incremental" -> rebuild = true
            "--manifest-path" -> manifest = Path.of(value())
            "--target-dir" -> targetDir = Path.of(value()).toAbsolutePath()
            "--features", "--target", "--bin", "--test", "--profile", "--package","-p" -> { flags += arg; flags += value() }
            "--workspace","--no-deps" -> flags += arg
            "--all-features", "--no-default-features", "--locked", "--offline", "--frozen",
            "--lib", "--release", "--tests", "--all-targets", "--quiet" -> flags += arg
            else -> if (!arg.startsWith("-") && Path.of(arg).isDirectory()) manifest = Path.of(arg, "Cargo.toml")
                else error("Unsupported cargo option: $arg")
        }
    }
    manifest = manifest.toRealPath()
    val cargo = driver?.cargo ?: listOf("cargo")
    val meta = metadata(manifest, cargo)
    if ("--workspace" in flags || action == "clippy" || action == "doc" || "-p" in flags || "--package" in flags) {
        return workspaceCargo(action!!, driver, meta, manifest, flags, targetDir, rebuild, out)
    }
    val pkg = meta["packages"].asJsonArray.map { it.asJsonObject }.singleOrNull {
        Path.of(it["manifest_path"].asString).toRealPath() == manifest
    } ?: error("Select a package Cargo.toml, not a virtual workspace")
    val id = pkg["id"].asString
    val base = targetDir ?: Path.of(meta["target_directory"].asString)
    val packageDir = base.resolve("krs").resolve(pkg["name"].asString)
    val folder = if (driver == null) packageDir else packageDir.resolve("ast")
    folder.createDirectories()
    if (targetDir != null) flags.addAll(listOf("--target-dir", targetDir.toString()))
    val command = cargo + listOf(action!!, "--manifest-path", manifest.toString(), "--message-format=json") + flags
    return FileChannel.open(folder.resolve("publish.lock"), CREATE, WRITE).use { channel ->
        channel.lock().use {
            val process = ProcessBuilder(command).directory(manifest.parent.toFile()).redirectErrorStream(true)
            process.environment().apply {
                dev.evilkt.krs.stdlib.StandardLibrary.environment(this)
                put("KRS_JAVA", Path.of(System.getProperty("java.home"), "bin/java").toString())
                put("KRS_CLASSPATH", classpath())
                put("KRS_COMPILER_ID", compilerId)
                if (rebuild) {
                    put("KRS_REBUILD", System.nanoTime().toString())
                    put("CARGO_INCREMENTAL", "0")
                } else remove("KRS_REBUILD")
            }
            val ast = driver?.prepare(process, manifest, pkg, folder, base, action, flags)
            val child = process.start()
            val outputs = linkedSetOf<Path>()
            var directory: Path? = null
            var fresh = true
            var finished = false
            val rustErrors = mutableListOf<JsonObject>()
            try {
                child.inputStream.bufferedReader().forEachLine { line ->
                    val event = if (!finished && line.startsWith('{')) runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull() else null
                    if (event == null || !event.has("reason")) {
                        out.println(line)
                    } else if (event["reason"].asString == "build-finished") {
                        finished = true
                    } else if (event["reason"].asString == "compiler-message") {
                        rustErrors += event.getAsJsonObject("message")
                    } else if (event["package_id"]?.asString == id) {
                        when (event["reason"].asString) {
                            "build-script-executed" -> if (ast == null) directory = Path.of(event["out_dir"].asString)
                            "compiler-artifact" -> {
                                if (event["target"].asJsonObject["kind"].asJsonArray[0].asString != "custom-build") {
                                    fresh = fresh && event["fresh"].asBoolean
                                    val test = event["profile"].asJsonObject["test"].asBoolean
                                    if (ast != null && Path.of(event["target"].asJsonObject["src_path"].asString).toRealPath() == ast.root &&
                                        (!test || directory == null)) {
                                        directory = ast.directory.resolve(if (test) "test" else "lib")
                                    }
                                    if (!test) {
                                        event["executable"]?.takeUnless { it.isJsonNull }?.let { outputs.add(Path.of(it.asString)) }
                                        event["filenames"].asJsonArray.map { Path.of(it.asString) }.filterTo(outputs) {
                                            it.extension in listOf("rlib", "dylib", "so", "dll", "a")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val status = child.waitFor()
                val candidate = directory?.let(::loadCandidate)
                val generated = if (ast == null) directory?.resolve("krs.rs") else Path.of("<krs-module>")
                for (msg in rustErrors) {
                    // Failed rustc units don't emit compiler-artifact events.
                    val source = candidate ?: ast?.let {
                        loadCandidate(it.directory.resolve(if (action == "test") "test" else "lib"))
                    }
                    val diagnostic = if (source == null) null else
                        rustDiagnostic(msg, source.rust, msg.toString(), generated)
                    if (diagnostic?.location != null) err.println(diagnostic.format())
                    else err.println(msg["rendered"]?.takeUnless { it.isJsonNull }?.asString ?: msg["message"].asString)
                }
                if (status != 0) return status
                requireNotNull(candidate) { "No krs compiler output in $id" }
                if (ast == null) {
                    check(requireNotNull(generated).readText() == candidate.rust.text) { "Stale or damaged generated module" }
                } else {
                    check(candidate.editor.inputs == ast.inputs) { "Stale AST module for $id" }
                }
                val current = folder.resolve(action).resolve("current.json")
                val previous = runCatching { json.fromJson(current.readText(), Published::class.java) }.getOrNull()
                if (!rebuild && fresh && previous?.key == candidate.key && Path.of(previous.editor).exists() &&
                    Path.of(previous.rust).isRegularFile() && Path.of(previous.rust).readText() == candidate.rust.text &&
                    previous.artifacts.size == outputs.size && outputs.all { file ->
                        val saved = current.parent.resolve(previous.revision).resolve(file.name)
                        saved.isRegularFile() && Files.mismatch(saved, file) == -1L
                    }) {
                    out.println("krs cargo-fresh $current")
                } else {
                    // Another action may already have built this Cargo unit. Do not
                    // report the previous build script's emissions as this run's work.
                    val result = if (fresh && !rebuild) candidate.reuse("cargo-fresh") else candidate
                    val decision = result.decision
                    val published = publish(current, id, outputs, result)
                    out.println("krs ${decision.reason} emitted=${decision.emitted} reused=${decision.reused}")
                    out.println("krs published $current")
                    published.artifacts.forEach { out.println("krs artifact $it") }
                }
                0
            } finally {
                if (child.isAlive) child.destroyForcibly()
            }
        }
    }
}

/** Publish an immutable revision. A single atomic pointer update commits all results. */
private fun publish(current: Path, id: String, outputs: Set<Path>, state: Candidate): Published {
    val dir = Files.createTempDirectory(current.parent.createDirectories(), "revision-")
    try {
        val source = dir.resolve("krs.rs")
        val editor = dir.resolve("editor.json")
        source.writeText(state.rust.text)
        editor.writeText(json.toJson(state.editor))
        dir.resolve("map.json").writeText(json.toJson(state.rust.mappings))
        dir.resolve("decision.json").writeText(json.toJson(state.decision))
        val files = outputs.map { Files.copy(it, dir.resolve(it.name), COPY_ATTRIBUTES).toString() }
        val artifact = Published(id, dir.name, editor.toString(), source.toString(), files, state.key, state.decision)
        atomicWrite(current, json.toJson(artifact))
        return artifact
    } catch (failure: Exception) {
        dir.toFile().deleteRecursively()
        throw failure
    }
}
