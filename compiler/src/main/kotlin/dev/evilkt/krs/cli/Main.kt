package dev.evilkt.krs.cli

import dev.evilkt.krs.*
import dev.evilkt.krs.stdlib.StandardLibrary
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.*
import kotlin.system.exitProcess

private const val USAGE = """Usage:
  krs stdlib [source-directory] [-o FILE.json]
  krs stdlib catalog COMMON-SOURCES.jar -o FILE.tsv
  krs stdlib audit COMMON-SOURCES.jar -o FILE.jsonl
  krs stdlib members COMMON-SOURCES.jar -o FILE.jsonl
  krs stdlib probe COMMON-SOURCES.jar -o DIRECTORY
  krs <command> [--stdlib FILE.json] [--capability core|alloc|std]
  krs lsp --index <current.json|editor.json>
  krs cargo <build|check|test|run|doc|clippy> [package-dir] [--ast] [--workspace] [--features NAMES] [--target TRIPLE] [--no-incremental]
  krs check <file.kt|directory>... [--contract FILE.json] [--verify-rust] [--dump-regions]
  krs compile <file.kt|directory>... [--contract FILE.json] [-o FILE] [--dump-regions]

--ast runs two pinned Nightly rustc sessions for a mixed crate with Kotlin under src/.
check runs K2 and krs ownership checks. --verify-rust also checks the generated crate.
compile writes an executable (default build/krs/app), or checked Rust source for a .rs output."""

fun main(args: Array<String>) {
    exitProcess(runCli(args.toList()))
}

internal fun runCli(args: List<String>, out: PrintStream = System.out, err: PrintStream = System.err): Int {
    if (args == listOf("--help") || args == listOf("-h")) {
        out.println(USAGE)
        return 0
    }
    fun invalid(reason: String): Int {
        err.println("krs: $reason\n$USAGE")
        return 2
    }
    try {
        val options = args.toMutableList()
        fun option(name: String): String? {
            val i = options.indexOf(name)
            if (i < 0) return null
            require(i + 1 < options.size) { "Missing value for $name" }
            options.removeAt(i)
            return options.removeAt(i)
        }
        val bundled = Path.of(KrsCompiler::class.java.protectionDomain.codeSource.location.toURI())
            .parent.parent.resolve("sdk/stdlib.json")
        val library = option("--stdlib") ?: System.getenv("KRS_STDLIB")
            ?: bundled.takeIf { args.firstOrNull() != "stdlib" && it.isRegularFile() }?.toString()
        val capability = option("--capability") ?: System.getenv("KRS_CAPABILITY")
        return StandardLibrary.using(library, capability) { execute(options, out, err, ::invalid) }
    } catch (e: Exception) {
        err.println("krs: ${e.message}")
        return 1
    }
}

private fun execute(args: List<String>, out: PrintStream, err: PrintStream, invalid: (String) -> Int): Int {
    try {
        val command = args.firstOrNull()
        if (command == "stdlib") return StandardLibrary.build(args.drop(1), out, err)
        if (command == "lsp") {
            if (args.size != 3 || args[1] != "--index") return invalid("Expected --index FILE")
            return dev.evilkt.krs.editor.LanguageServer(Path.of(args[2])).serve(System.`in`, out)
        }
        if (command == "cargo") return dev.evilkt.krs.cargo.runCargo(args.drop(1), out, err)
        if (command == "cargo-emit" && args.size == 2)
            return dev.evilkt.krs.cargo.cargoEmit(Path.of(args[1]), err)
        if (command != "check" && command != "compile") return invalid("Expected check or compile")
        val inputs = mutableListOf<Path>()
        var dest: Path? = null
        var contract: Path? = null
        var verify = false
        var dumpRegions = false
        val tokens = args.drop(1).iterator()
        while (tokens.hasNext()) {
            val arg = tokens.next()
            when {
                arg == "--dump-regions" -> dumpRegions = true
                arg == "--verify-rust" -> {
                    if (command != "check" || verify) return invalid("Invalid --verify-rust")
                    verify = true
                }
                arg == "--contract" -> {
                    if (contract != null || !tokens.hasNext()) return invalid("Expected one --contract FILE.json")
                    contract = Path.of(tokens.next()).toAbsolutePath().normalize()
                }
                arg == "-o" -> {
                    if (command != "compile" || dest != null || !tokens.hasNext()) return invalid("Invalid -o")
                    val name = tokens.next()
                    if (name.isBlank() || name.startsWith("-")) return invalid("Expected an output file")
                    dest = Path.of(name)
                }
                arg.startsWith("-") -> return invalid("Unknown option $arg")
                else -> {
                    val path = Path.of(arg).normalize()
                    when {
                        path.isDirectory() -> Files.walk(path).use { files ->
                            inputs.addAll(files.filter { it.isRegularFile() && it.extension == "kt" }.sorted().toList())
                        }
                        path.isRegularFile() && path.extension == "kt" -> inputs.add(path)
                        else -> return invalid("Missing or invalid Kotlin source: $arg")
                    }
                }
            }
        }
        if (inputs.isEmpty()) return invalid("No .kt files found")
        if (command == "compile" && dest == null) dest = Path.of("build/krs/app")
        val kind = when {
            verify -> Output.VERIFY
            dest == null -> Output.CHECK
            dest.extension == "rs" -> Output.RUST
            else -> Output.EXECUTABLE
        }
        val sources = inputs.map { SourceFile(it.toString(), it.readText()) }
        val bindings = contract?.let { path ->
            try {
                RustContract.parse(path.readText()) {
                    val implementation = path.resolveSibling(it).normalize()
                    require(dest?.toAbsolutePath()?.normalize() !in listOf(path, implementation)) {
                        "Output must not overwrite the contract or its Rust source"
                    }
                    implementation.readText()
                }
            } catch (e: Exception) {
                err.println("error [KRS-CONTRACT] $path: ${e.message}")
                return 1
            }
        }
        val result = KrsCompiler().compile(CompileRequest(sources, kind, dest, bindings))
        result.diagnostics.forEach { err.println(it.format()) }
        if (!result.successful) return 1
        if (dumpRegions) for (region in result.regions) {
            val sites = region.origins.joinToString { "${it.path}:${it.line}" }
            out.println("${region.function}#${region.group} types=${region.types.joinToString()} " +
                "capacity=${region.capacity ?: "caller"} lifetime=${region.lifetime} slots=${region.storageSlots ?: "caller"} " +
                "links=${region.links.size} sites=[$sites]")
        }
        for (artifact in result.artifacts) out.println(artifact.path)
        return 0
    } catch (e: IOException) {
        return invalid(e.message ?: "Cannot read sources")
    } catch (e: IllegalStateException) {
        err.println("krs: ${e.message}")
        return 1
    } catch (e: IllegalArgumentException) {
        return invalid(e.message ?: "Invalid path")
    }
}
