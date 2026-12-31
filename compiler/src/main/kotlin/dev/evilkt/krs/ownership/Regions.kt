package dev.evilkt.krs.ownership

import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*

/** Strongly connected *types* give candidates for indexed fields. A runtime
 * instance still has to pass the per-function ownership and capacity proofs. */
internal class Families(val program: Program) {
    val members = linkedMapOf<Int, List<Record>>()
    private val ids = mutableMapOf<Int, Int>()

    fun of(type: Type): Int? = when (type) {
        is Type.Object -> ids[type.id]
        is Type.Optional -> of(type.element)
        is Type.Array -> of(type.element)
        is Type.PairOf -> if (type.hasCallback) null else of(type.first)
        else -> null
    }

    fun link(type: Type) = type is Type.Optional && type.element is Type.Object && of(type) != null

    init {
        val records = program.records
        fun target(type: Type): Int? = when (type) {
            is Type.Object -> type.id
            is Type.Optional -> target(type.element)
            is Type.Array -> target(type.element)
            else -> null
        }
        val edges = records.map { r -> r.fields.mapNotNull { target(it.type) } }
        val index = IntArray(records.size) { -1 }
        val low = IntArray(records.size)
        val active = mutableSetOf<Int>()
        val stack = ArrayDeque<Int>()
        var seq = 0
        fun visit(i: Int) {
            index[i] = seq++
            low[i] = index[i]
            stack.addLast(i)
            active += i
            for (j in edges[i]) {
                if (index[j] < 0) {
                    visit(j)
                    low[i] = minOf(low[i], low[j])
                } else if (j in active) low[i] = minOf(low[i], index[j])
            }
            if (index[i] != low[i]) return
            val component = mutableListOf<Record>()
            do {
                val j = stack.removeLast()
                active.remove(j)
                component += records[j]
            } while (j != i)
            if (component.size > 1 || i in edges[i]) {
                val family = component.minOf { it.id }
                members[family] = component.sortedBy { it.id }
                component.forEach { ids[it.id] = family }
            }
        }
        for (i in records.indices) if (index[i] < 0) visit(i)

        for (r in records) for (f in r.fields) {
            val family = ids[r.id]
            val child = of(f.type)
            if (child != null && (child != family || !link(f.type) || r.data && f.parameter != null))
                reject("KRS-CYCLE", "Unproved ownership edge ${r.name}.${f.name}: expected a nullable link in one region",
                    r.site, records[target(f.type) ?: r.id].site)
            if (f.type.foreign && r.data)
                reject("KRS-CYCLE-04", "Data class field ${r.name}.${f.name} cannot duplicate a native resource", r.site)
            if (family != null && child == null && !f.type.copyable && !f.type.foreign && !f.type.hasCallback)
                reject("KRS-CYCLE-04", "No destruction contract for ${r.name}.${f.name}", r.site)
        }
    }
}

internal enum class Origin { LOCAL, PARAMETER, FACTORY }

/** Equivalence classes of storage, deliberately distinct from Kotlin bindings. */
internal class Group(
    val id: Int, val family: Int, val origin: Origin, val site: SourceSpan, val loop: Loop?,
) {
    private var parent: Group? = null
    fun root(): Group {
        val next = parent ?: return this
        return next.root().also { parent = it }
    }
    fun merge(other: Group) {
        other.parent = this
    }
    val name get() = "region$id"
    var capacity = 0
    var transfer = false
    var producer: SymbolId? = null
    var conditional = false
    val links = mutableListOf<SourceSpan>()
    val rust get() = "KrsRegion$family<${if (origin == Origin.PARAMETER) "N" else capacity}>"
}

internal class FunctionRegions(val name: String, val families: Families) {
    val groups = mutableListOf<Group>()
    val slots = mutableMapOf<Int, Group>()
    val values = mutableMapOf<Expr, Group>()
    val calls = mutableMapOf<Expr.Call, Group>()
    val captures = mutableMapOf<Expr.Lambda, List<Group>>()
    var input: Group? = null
    var output: Group? = null
    var common: SourceSpan? = null
    var writes = false
    fun of(slot: Slot) = slots[slot.index]?.root()
    fun of(value: Expr) = values[value]?.root()
    fun roots() = groups.filter { it === it.root() }
    fun reports() = roots().map { root ->
        RegionInfo(name, root.id, families.members.getValue(root.family).map { it.name },
            root.capacity.takeUnless { root.origin == Origin.PARAMETER }, when {
                root.origin == Origin.PARAMETER -> "borrowed"
                root == output?.root() -> "returned"
                root.transfer -> "captured"
                root.loop != null -> "iteration"
                else -> "scope"
            }, groups.filter { it.root() === root }.map { it.site }, root.links.distinct())
    }
}

internal class Regions(val families: Families, val functions: Map<SymbolId, FunctionRegions>) {
    fun reports() = functions.values.flatMap { it.reports() }
}
