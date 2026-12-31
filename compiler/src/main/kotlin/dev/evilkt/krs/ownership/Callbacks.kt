package dev.evilkt.krs.ownership

import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*

internal enum class Kind(val trait: String, val access: Pass) {
    FN("Fn", Pass.READ), MUT("FnMut", Pass.MUT), ONCE("FnOnce", Pass.MOVE)
}

/** Saturated call count. destinations are roots whose fields can retain this callback. */
internal data class Demand(val count: Int = 0, val escape: Boolean = false, val destinations: Set<Int> = emptySet()) {
    operator fun plus(other: Demand) = Demand(minOf(2, count + other.count),
        escape || other.escape, destinations + other.destinations)

    fun kind(type: Type): Kind = when {
        type is Type.Property -> if (type.mutable) Kind.MUT else Kind.FN
        escape || count >= 2 -> Kind.MUT
        else -> Kind.ONCE
    }

    fun parameterMode(type: Type) = if (escape) Pass.MOVE else kind(type).access
}

internal class Callbacks {
    val parameters = mutableMapOf<Int, Demand>()
    val demands = mutableMapOf<Expr, Demand>()
    val bindings = mutableMapOf<Int, Expr>()
    val captures = mutableMapOf<Expr.Lambda, List<Access>>()
    val kinds = mutableMapOf<Expr, List<Kind>>()
    val localKinds = mutableMapOf<Int, List<Kind>>()
    val calls = mutableMapOf<Expr.Call, List<Pass>>()
    val escaping = mutableSetOf<Expr>()
    val borrowedProperties = mutableSetOf<Expr.Bound>()
}

internal fun Expr.root(): Slot? = when (this) {
    is Expr.Read -> slot
    is Expr.Load -> place.root()
    is Expr.Unwrap -> value.root()
    else -> null
}

internal fun Place.root(): Slot? = when (this) {
    is Place.Local -> slot
    is Place.Member -> receiver.root()
    is Place.Element -> receiver.root()
    is Place.Part -> pair.root()
}

private val retained = Demand(escape = true)

/** Propagate use back through local bindings, then across call edges to a fixed point. */
internal fun callbackPlans(program: Program): Map<SymbolId, Callbacks> {
    val module = program.module
    val plans = module.declarations.keys.associateWith { Callbacks() }.toMutableMap()
    val callers = module.dependencies.groupBy({ it.to }, { it.from })
    val queue = ArrayDeque(plans.keys)
    val queued = plans.keys.toMutableSet()
    while (queue.isNotEmpty()) {
        val id = queue.removeFirst()
        queued.remove(id)
        val facts = Callbacks()
        val size = module.declarations.getValue(id).signature.parameters.size
        val pass = DemandPass(size, facts, plans)
        module.bodies.getValue(id).forEach { pass.visit(it) }
        pass.propagate()
        val previous = plans.put(id, facts)!!
        if (previous.parameters != facts.parameters) {
            for (caller in callers[id].orEmpty()) if (queued.add(caller)) queue.add(caller)
        }
    }
    return plans
}

private class DemandPass(
    val params: Int, val facts: Callbacks, val callees: Map<SymbolId, Callbacks>,
) {
    private var inLoop = false
    private val enclosing = ArrayDeque<Expr.Lambda>()
    private val captured = mutableMapOf<Expr.Lambda, MutableMap<Int, Expr.Read>>()
    private val origins = mutableMapOf<Int, Int>()

    // A wrapper can retain another callback or invoke it once per outer invocation.
    // A single invocation has already been counted when visiting the wrapper body.
    fun propagate() {
        val done = mutableMapOf<Expr.Lambda, Demand>()
        do {
            var changed = false
            for ((lambda, values) in captured) {
                val demand = facts.demands[lambda] ?: continue
                val forwarded = demand.copy(count = if (demand.count >= 2) 2 else 0)
                if (done[lambda] == forwarded) continue
                done[lambda] = forwarded
                changed = true
                values.values.forEach { requireUse(it, forwarded) }
            }
        } while (changed)
    }

    private fun destinations(slot: Slot?): Set<Int> {
        if (slot == null) return emptySet()
        return setOfNotNull(slot.index, origins[slot.index])
    }

    private fun requireUse(e: Expr, need: Demand) {
        if (!e.type.hasCallback) return
        val demand = if (inLoop && need.count > 0) need.copy(count = 2) else need
        when (e) {
            is Expr.Read -> {
                if (e.slot.index < params) {
                    val old = facts.parameters[e.slot.index] ?: Demand()
                    facts.parameters[e.slot.index] = old + demand.copy(destinations = demand.destinations.filter { it < params }.toSet())
                } else facts.bindings[e.slot.index]?.let { requireUse(it, demand) }
            }
            is Expr.Wrap -> requireUse(e.value, demand)
            is Expr.Library -> if (e.op.startsWith("cmp.") && e.type.callable) {
                for (capture in e.args) requireUse(capture,demand.copy(count=2,escape=true))
            }
            is Expr.Block -> requireUse(e.value, demand)
            is Expr.Lambda, is Expr.Bound -> {
                facts.demands[e] = (facts.demands[e] ?: Demand()) + demand
                if (need.escape) facts.escaping += e
            }
            else -> Unit
        }
    }

    private fun visitPlace(p: Place) {
        when (p) {
            is Place.Local -> Unit
            is Place.Part -> visit(p.pair)
            is Place.Member -> visit(p.receiver)
            is Place.Element -> { visit(p.receiver); visit(p.index) }
        }
    }

    fun visit(s: Statement) {
        when (s) {
            is Expr.Raise -> visit(s.message)
            is Expr.Try -> {
                visit(s.body)
                s.handlers.forEach { visit(it.body) }
                s.cleanup?.let(::visit)
            }
            is Expr.Task -> {
                s.cancelAfter?.let(::visit)
                requireUse(s.block, Demand(1, escape = s.kind != TaskKind.SCOPED))
                visit(s.block)
            }
            is Expr.Pause -> Unit
            is Bind -> s.value?.let {
                if (s.slot.type.hasCallback) facts.bindings[s.slot.index] = it
                if (it is Expr.Read && !s.slot.mutable && !it.type.copyable)
                    origins[s.slot.index] = origins[it.slot.index] ?: it.slot.index
                visit(it)
            }
            is Return -> { requireUse(s.value, retained); visit(s.value) }
            is Loop -> {
                val before = inLoop
                inLoop = true
                visit(s.condition)
                s.body.forEach(::visit)
                inLoop = before
            }
            is Jump, is Expr.Literal -> Unit
            is Expr.Read -> if (s.slot.type.hasCallback) {
                for (lambda in enclosing) if (s.slot.index < lambda.firstLocal)
                    captured.getOrPut(lambda) { mutableMapOf() }[s.slot.index] = s
            }
            is Expr.Lambda -> {
                enclosing.addLast(s)
                s.body.forEach(::visit)
                enclosing.removeLast()
            }
            is Expr.Bound -> visit(s.receiver)
            is Expr.Invoke -> {
                requireUse(s.callback, Demand(1))
                visit(s.callback)
                s.args.forEach(::visit)
            }
            is Expr.PairOf -> {
                for (item in listOf(s.first, s.second)) {
                    requireUse(item, retained)
                    visit(item)
                }
            }
            is Expr.Call -> {
                val callee = callees.getValue(s.target)
                for ((i, arg) in s.arguments.withIndex()) {
                    val demand = callee.parameters[i] ?: Demand()
                    val targets = demand.destinations.flatMap { destinations(s.arguments[it].root()) }.toSet()
                    requireUse(arg, demand.copy(destinations = targets))
                    visit(arg)
                }
            }
            is Expr.Store -> {
                visitPlace(s.place)
                requireUse(s.value, retained.copy(destinations = destinations(s.place.root())))
                visit(s.value)
            }
            is Expr.New -> {
                s.copyOf?.let(::visit)
                for (arg in s.args.filterNotNull()) { requireUse(arg, retained); visit(arg) }
            }
            is Expr.Load -> visitPlace(s.place)
            is Expr.Add -> { visit(s.left); visit(s.right) }
            is Expr.Compare -> { visit(s.a); visit(s.b) }
            is Expr.Binary -> { visit(s.left); visit(s.right) }
            is Expr.External -> s.args.forEach {
                if (it.type.callable) requireUse(it, Demand(1))
                visit(it)
            }
            is Expr.Library -> for ((i,arg) in s.args.withIndex()) {
                if (arg.type.callable) requireUse(arg, Demand(if (i in s.verified?.once.orEmpty()) 1 else 2,
                    escape=s.op in setOf("newLazy","syncBlock","newCompletion")))
                visit(arg)
            }
            is Expr.Print -> visit(s.value)
            is Expr.Not -> visit(s.value)
            is Expr.Unwrap -> visit(s.value)
            is Expr.Wrap -> visit(s.value)
            is Expr.ArrayOf -> s.elements.forEach(::visit)
            is Expr.Block -> { s.prefix.forEach(::visit); visit(s.value) }
            is Expr.Branch -> { visit(s.condition); visit(s.yes); visit(s.no) }
            is Expr.Exit -> visit(s.action)
        }
    }
}
