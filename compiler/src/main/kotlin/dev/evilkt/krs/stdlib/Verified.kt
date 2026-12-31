@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package dev.evilkt.krs.stdlib

import dev.evilkt.krs.*
import dev.evilkt.krs.cargo.digest
import dev.evilkt.krs.cargo.json
import dev.evilkt.krs.ir.*
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.types.classOrNull

/** Only the immutable compiler resources can provide Rust code. An application
 * --stdlib index may supply Kotlin implementations, never arbitrary target text. */
internal data class Verified(
    val ordinal: Int, val id: String, val key: String, val provider: String,
    val modes: List<Pass>, val faults: Set<Fault>, val code: String,
    val implementation: String, val capability: Capability, val ownedText: Boolean, val once: Set<Int>,
    val returnsReceiver: Boolean,
) {
    val symbol get() = "__krs_sdk_$ordinal"
}

private fun Type.wire(): String = when (this) {
    Type.UNIT -> "Unit"
    Type.TEXT -> "String"
    is Type.Optional -> element.wire() + "?"
    is Type.Array -> (if (list) "List" else "Array") + "<" + element.wire() + ">"
    is Type.PairOf -> "Pair<${first.wire()},${second.wire()}>"
    is Type.Callback -> inputs.joinToString(",", "(", ")->") { it.wire() } + result.wire()
    is Type.Std -> when (shape) {
        Shape.RANGE -> (args.firstOrNull()?.wire() ?: "Int") + "Range"
        Shape.REVERSED -> (args.firstOrNull()?.wire() ?: "Int") + "Progression"
        Shape.OPEN_RANGE -> args.single().wire() + "OpenRange"
        Shape.RANDOM -> "Random"
        Shape.BUILDER -> "StringBuilder"
        Shape.CODE_POINT -> "CodePoint"
        Shape.DURATION -> "Duration"
        Shape.TIME_UNIT -> "DurationUnit"
        Shape.INSTANT -> "Instant"
        Shape.CATEGORY -> "CharCategory"
        Shape.HEX_FORMAT -> "HexFormat"
        Shape.ATOMIC -> "Atomic" + args.single().wire()
        Shape.ATOMIC_ARRAY -> "Atomic" + args.single().wire() + "Array"
        Shape.SET -> "Set<${args.single().wire()}>"
        Shape.MAP -> "Map<${args[0].wire()},${args[1].wire()}>"
        Shape.SEQUENCE -> "Sequence<${args.single().wire()}>"
        Shape.TEXT -> "String"
        else -> scalarTypes.entries.singleOrNull { it.value == this }?.key ?: "!"
    }
    else -> scalarTypes.entries.singleOrNull { it.value == this }?.key ?: "!"
}

internal object VerifiedLibrary {
    private const val PATH = "/krs/stdlib/verified/entries.jsonl"
    private val payload by lazy { checkNotNull(javaClass.getResourceAsStream(PATH)).bufferedReader().use { it.readText() } }
    val fingerprint by lazy { digest(payload) }
    private val entries by lazy {
        val library = payload.lineSequence().filter { it.isNotBlank() }.map { line ->
            json.fromJson(line,Verified::class.java).also {
                check(it.code.startsWith("fn entry") && digest(it.code)==it.implementation) { "Invalid SDK entry ${it.id}" }
            }
        }.toList()
        check(library.distinctBy { it.ordinal }.size == library.size)
        library.associateBy { it.key }.also { check(it.size == library.size) }
    }
    private val names by lazy { entries.keys.mapTo(mutableSetOf()) { it.substringBefore('|') } }
    private val strings by lazy { entries.values.filter { it.ownedText }.mapTo(mutableSetOf()) { it.key.substringBefore('|') } }
    fun ownedResult(fq: String?) = fq in strings
    fun charCategory(value:Expr,site:SourceSpan):Expr {
        val impl=entries.getValue("kotlin.text.category|Char|Char|CharCategory|")
        return Expr.Library(impl.symbol,listOf(value),impl.modes,Type.Std(Shape.CATEGORY),site,verified=impl)
    }

    fun select(fn: IrSimpleFunction, fq: String, args: List<Expr>, site: SourceSpan,
               dispatchHead: String? = null, result: () -> Type): Expr.Library? {
        val name = fq.replace(".<get-", ".").removeSuffix(">")
        if (name !in names || args.size != fn.parameters.size) return null
        val receiver = fn.parameters.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
        val head = dispatchHead ?: receiver?.type?.classOrNull?.owner?.name?.asString() ?: if (receiver == null) "_" else "T"
        val short = name.substringAfterLast('.')
        val extra = buildList {
            if (fn.parameters.any { it.varargElementType != null }) add("vararg")
            if (receiver == null && fn.typeParameters.isNotEmpty()) add("generic")
            if (receiver != null && args.size > 1 && short in setOf("zip","removeAll","retainAll","plusAssign","minusAssign","putAll"))
                add(fn.parameters[1].type.classOrNull?.owner?.name?.asString() ?: "T")
        }
        val first = args.firstOrNull()?.type as? Type.Std
        val actual = if (head.endsWith("Progression") && first?.shape == Shape.RANGE) {
            listOf(Expr.Library("progression",args.take(1),listOf(Pass.COPY),first.copy(shape=Shape.REVERSED),site)) + args.drop(1)
        } else args
        val inputs = actual.joinToString(",") { it.type.wire() }
        if ('!' in inputs) return null
        val output = result()
        val key = listOf(name,head,inputs,output.wire(),extra.joinToString(",")).joinToString("|")
        val impl = entries[key] ?: return null
        if (args.indices.any { args[it].type.ownedText && impl.modes[it] != Pass.READ }) return null
        StandardLibrary.requireCapability(impl.capability, name, site)
        val resultType = when {
            impl.returnsReceiver -> Type.View(output,Pass.MUT)
            impl.ownedText -> output.withOwnedStrings()
            else -> output
        }
        return Expr.Library(impl.symbol,actual,impl.modes,resultType,site,
            from = if (impl.returnsReceiver) 0 else null, fault = impl.faults.firstOrNull(), verified = impl)
    }
}
