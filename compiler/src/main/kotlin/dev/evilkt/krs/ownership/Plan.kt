package dev.evilkt.krs.ownership

import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*

/** READ < MUT < MOVE. A return origin is a proof about a Kotlin body, never a guess from its type. */
internal data class Summary(
    val parameters: List<Pass>, val returned: Int? = null, val viewMode: Pass? = null,
    val callbacks: List<Kind> = emptyList(),
) {
    val resultMode get() = viewMode ?: returned?.let { parameters[it] }
}

internal class Plan(
    val functions: Map<SymbolId, Summary>,
    val references: Map<SymbolId, Map<Int, Pass>>,
    val callbacks: Map<SymbolId, Callbacks>,
    val regions: Regions,
    val effects: Effects,
)

internal val Pass.borrows get() = this == Pass.READ || this == Pass.MUT

internal fun reject(code: String, message: String, site: SourceSpan, vararg related: SourceSpan?): Nothing =
    throw Rejection(Diagnostic(Stage.OWNERSHIP, code, message, site,
        related.filterNotNull().distinct().filterNot { it == site }))

/** A distinct literal pair on a stable receiver can lower to split_at_mut. Unsupported
 * shapes remain overlapping even if the source contains two different index expressions. */
internal class SplitElements(val array: Expr.Read, val indices: List<Int>) {
    val high = indices.max()
}

internal fun separateElements(args: List<Expr>, modes: List<Pass>): SplitElements? {
    if (args.size != 2 || modes.any { !it.borrows } || Pass.MUT !in modes) return null
    val elements = args.map { (it as? Expr.Load)?.place as? Place.Element ?: return null }
    val array = elements[0].receiver as? Expr.Read ?: return null
    if ((elements[1].receiver as? Expr.Read)?.slot != array.slot) return null
    val indices = elements.map { (it.index as? Expr.Literal)?.value as? Int ?: return null }
    if (indices.any { it < 0 } || indices[0] == indices[1]) return null
    return SplitElements(array, indices)
}
