package dev.evilkt.krs.cargo

import com.google.gson.JsonObject
import dev.evilkt.krs.stdlib.StandardLibrary
import java.io.PrintStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import kotlin.io.path.*

/** One Cargo graph for all selected roots. Rustc probes and unselected dependencies pass through. */
internal fun workspaceCargo(
    action: String, driver: AstDriver?, meta: JsonObject, manifest: Path, flags: List<String>,
    targetDir: Path?, rebuild: Boolean, out: PrintStream,
): Int {
    val root = Path.of(meta["workspace_root"].asString).toRealPath()
    val base = targetDir ?: Path.of(meta["target_directory"].asString)
    val cargo = driver?.cargo ?: listOf("cargo")
    val tool = action == "doc" || action == "clippy"
    val work = base.resolve("krs/workspace").createDirectories()
    val packageDirs = meta["packages"].asJsonArray.map { it.asJsonObject }.filter { pkg ->
        val src = Path.of(pkg["manifest_path"].asString).parent.resolve("src")
        src.isDirectory() && Files.walk(src).use { files -> files.anyMatch { it.extension == "kt" } }
    }
    fun command(op: String, dir: Path, selected: Path, options: List<String>, dest: Path) =
        ProcessBuilder(cargo + listOf(op, "--manifest-path", selected.toString(), "--target-dir", dest.toString()) + options)
            .directory(dir.toFile()).inheritIO().apply {
                environment().apply {
                    StandardLibrary.environment(this)
                    put("KRS_JAVA", Path.of(System.getProperty("java.home"), "bin/java").toString())
                    put("KRS_CLASSPATH", classpath())
                    put("KRS_COMPILER_ID", compilerId)
                    if (rebuild) { put("KRS_REBUILD", System.nanoTime().toString()); put("CARGO_INCREMENTAL","0") }
                }
            }
    if (driver == null) return command(action,root,manifest,flags,base).start().waitFor()
    require(packageDirs.isNotEmpty()) { "No mixed package under $root" }
    return FileChannel.open(work.resolve("lock"), CREATE, WRITE).use { channel ->
        channel.lock().use {
            val operation = if (tool) "check" else action
            val options = if (tool) flags - "--no-deps" else flags
            val proc = command(operation, root, manifest, options, base)
            val env = proc.environment()
            val keys = mutableListOf<String>()
            val packages = packageDirs.associate { pkg ->
                val folder = work.resolve(pkg["name"].asString)
                val unit = driver.prepare(proc, Path.of(pkg["manifest_path"].asString), pkg, folder, base, operation, options)
                keys += env.getValue("KRS_AST_INPUT")
                unit.root.toString() to unit.directory.toString()
            }
            env["KRS_AST_WORKSPACE"] = json.toJson(packages)
            env["KRS_AST_INPUT"] = digest(keys.sorted().joinToString())
            val status = proc.start().waitFor()
            if (status != 0) return status
            if (tool) {
                // clippy-driver and rustdoc own their driver callbacks. Run them on a
                // disposable workspace with the very same checked Kotlin modules.
                val stage = Files.createTempDirectory("krs-${action}-")
                try {
                    root.toFile().walkTopDown().onEnter { dir ->
                        dir.name !in setOf(".git","target",".gradle",".idea") &&
                            !dir.toPath().isSymbolicLink() && dir.toPath() != base
                    }.filter { it.isFile && !it.toPath().isSymbolicLink() }.forEach { file ->
                        val relative = file.toPath().relativeTo(root)
                        file.copyTo(stage.resolve(relative).toFile())
                    }
                    for ((path, dir) in packages) {
                        val original = Path.of(path)
                        require(original.startsWith(root)) { "Tool workspace cannot contain external members" }
                        val candidate = loadCandidate(Path.of(dir).resolve("lib")) ?: continue
                        stage.resolve(original.relativeTo(root)).appendText("\n" + candidate.rust.text)
                    }
                    val selected = stage.resolve(manifest.relativeTo(root))
                    val args = if (action=="doc" && "--no-deps" !in flags) flags+"--no-deps" else flags
                    val rc = command(action, stage, selected, args, base.resolve("krs/tools/$action")).start().waitFor()
                    if (rc != 0) return rc
                } finally { stage.toFile().deleteRecursively() }
            }
            val info = mapOf("action" to action, "inputs" to keys, "packages" to packages)
            atomicWrite(work.resolve(action).resolve("current.json"),json.toJson(info))
            out.println("krs workspace $action: ${packages.size} mixed roots")
            0
        }
    }
}
