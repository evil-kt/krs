package dev.evilkt.krs.stdlib

import com.google.gson.JsonParser
import dev.evilkt.kcore.compiler.ExternalSnapshot
import dev.evilkt.krs.*
import dev.evilkt.krs.backend.RustEmitter
import dev.evilkt.krs.cargo.atomicWrite
import dev.evilkt.krs.cargo.json
import dev.evilkt.krs.frontend.analyze
import dev.evilkt.krs.frontend.lower
import dev.evilkt.krs.ownership.analyzeOwnership
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.*

/** Preserve the upstream package, imports and declaration verbatim. Each target
 * gets an independent backend pass; a broken neighbour must not poison a batch. */
internal fun probe(args: List<String>, out: PrintStream, consumers: Boolean = false, types: Boolean = false): Int {
    require(args.size == 3 && args[1] == "-o")
    val dir = Path.of(args[2]).toAbsolutePath().createDirectories()
    val inventory = if (consumers) Path.of(args[0]) else dir.resolve("inventory.jsonl")
    if (!consumers) catalog(listOf(args[0], "-o", inventory.toString()),out,true)
    val items = inventory.readLines().map { JsonParser.parseString(it).asJsonObject }
    val results = mutableMapOf<String,Map<String, Any>>()
    val slices = items.mapIndexedNotNull { i, obj ->
        val key = "d$i.kt"
        if (consumers) return@mapIndexedNotNull SourceFile(key,obj["source"].asString)
        val form = obj["form"].asString
        if (form != "body") {
            results[key] = mapOf("stage" to form)
            return@mapIndexedNotNull null
        }
        val text = buildString {
            appendLine("@file:Suppress(\"INVISIBLE_MEMBER\",\"INVISIBLE_REFERENCE\",\"DEPRECATION_ERROR\",\"DEPRECATION\",\"OPT_IN_USAGE_ERROR\")")
            appendLine("package " + obj["package"].asString)
            obj["imports"].asJsonArray.forEach { appendLine(it.asString) }
            appendLine(obj["declaration"].asString)
        }
        SourceFile(key,text)
    }
    fun process(batch: List<SourceFile>) {
        if (batch.isEmpty()) return
        val diagnostics = mutableListOf<Diagnostic>()
        var delivered = false
        var failure: Exception? = null
        try {
            analyze(batch,null,diagnostics) { ir, paths ->
                delivered = true
                for (file in batch) {
                    var stage = "lowering"
                    results[file.path] = try {
                        val trace = mutableListOf<String>()
                        val program = lower(ir,paths,null,ExternalSnapshot.EMPTY,file.path,specialize=!consumers,
                            callTrace=if (types) trace else null)
                        require(types || program.module.declarations.size == 1) { "Expected a single callable" }
                        stage = "ownership"
                        val plan = analyzeOwnership(program,library=true)
                        if (consumers && !types) {
                            val actual = plan.effects.standardFunctions.values.map { it.id }
                            require(items[file.path.drop(1).substringBefore('.').toInt()]["id"].asString in actual) {
                                "Unmatched SDK overload, actual: $actual"
                            }
                        }
                        stage = "emitter"
                        val source = RustEmitter(plan).emit(program)
                        if (types && program.module.declarations.size != 1) {
                            results[file.path]=mapOf("stage" to "emitted","rust" to source.text,"calls" to trace.distinct())
                            continue
                        }
                        val signature = program.module.declarations.values.single().signature
                        val summary = plan.functions.values.single()
                        mapOf("stage" to "emitted","rust" to source.text,"calls" to trace.distinct(),
                            "input" to signature.parameters.map { it.type.toString() },
                            "modes" to summary.parameters, "result" to signature.result.toString())
                    } catch (e: Rejection) {
                        mapOf("stage" to e.diagnostic.stage.name.lowercase(),"code" to e.diagnostic.code,"detail" to e.diagnostic.message)
                    } catch (e: Exception) {
                        mapOf("stage" to stage,"code" to e.javaClass.simpleName,"detail" to e.message.orEmpty().take(180))
                    }
                }
            }
        } catch (e: Exception) { failure = e }
        if (delivered && failure == null) return
        val errors = diagnostics.filter { it.severity == Severity.ERROR }
        val untested = batch.filter { source ->
            val d = errors.firstOrNull { it.location?.path == source.path }
            if (d != null) results[source.path] = mapOf("stage" to "k2","code" to d.code,"detail" to d.message)
            d == null
        }
        if (untested.size < batch.size) process(untested)
        else if (batch.size > 1) {
            process(batch.take(batch.size/2))
            process(batch.drop(batch.size/2))
        } else results[batch.single().path] = mapOf("stage" to "k2","code" to (errors.firstOrNull()?.code ?: "K2"),
            "detail" to (failure?.message ?: errors.firstOrNull()?.message ?: "No IR").take(300))
    }
    fun save() {
        val data = items.mapIndexedNotNull { i, obj ->
            results["d$i.kt"]?.let { json.toJson(it + mapOf("id" to obj["id"].asString, "ordinal" to i)) }
        }
        val name = when { types -> "types"; consumers -> "consumer"; else -> "probe" }
        atomicWrite(dir.resolve("$name.jsonl"),data.joinToString("\n",postfix="\n"))
    }
    for (batch in slices.chunked(240)) {
        process(batch)
        save()
        out.println("${results.size}/${items.size} " + results.values.groupingBy { it["stage"] }.eachCount())
    }
    check(results.size == items.size)
    return 0
}
