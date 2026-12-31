package dev.evilkt.krs.ownership

import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*

/** Compute the least parameter permissions needed by each body. Direct recursion
 * and mutually recursive helpers use the same reverse call graph work list. */
internal fun inferOwnership(program: Program): Pair<Plan, List<Flow>> {
    val module = program.module
    val callbacks = callbackPlans(program)
    val regions = proveRegions(program, callbacks)
    val effects = Effects(program, regions)
    val callers = module.dependencies.groupBy({ it.to }, { it.from })
    val modes = module.declarations.mapValuesTo(linkedMapOf()) { (id, declaration) ->
        val fn = declaration.signature
        val last = (module.bodies.getValue(id).lastOrNull() as? Return)?.value as? Expr.Read
        val exact = last?.slot?.index?.takeIf {
            fn.isPrivate && !fn.suspending && !effects[id].fallible && id !in effects.protectedFunctions &&
                fn.result !is Type.View && !fn.result.copyable && !fn.result.hasCallback &&
                it in fn.parameters.indices && !fn.setter
        }
        val inputs = fn.parameters.map {
            when {
                it.type.callable -> (callbacks.getValue(id).parameters[it.index] ?: Demand()).parameterMode(it.type)
                it.type.copyable && it.type != Type.TEXT -> Pass.COPY
                fn.suspending && effects[id].pauses && it.type == Type.TEXT -> Pass.STATIC
                fn.suspending && effects[id].pauses -> Pass.MOVE
                else -> Pass.READ
            }
        }
        Summary(inputs, exact, (fn.result as? Type.View)?.mode)
    }
    val work = ArrayDeque(modes.keys)
    val queued = modes.keys.toMutableSet()
    val graphs = mutableMapOf<SymbolId, Flow>()
    while (work.isNotEmpty()) {
        val id = work.removeFirst()
        queued.remove(id)
        val graph = Flow(program, id, modes, callbacks, regions, effects)
        val next = graph.infer()
        if (next != modes[id]) {
            modes[id] = next
            for (caller in callers[id].orEmpty() + id) if (queued.add(caller)) work.addLast(caller)
        } else graphs[id] = graph
    }
    return Plan(modes, graphs.mapValues { it.value.references }, callbacks, regions, effects) to modes.keys.map(graphs::getValue)
}

internal fun analyzeOwnership(program: Program, hints: MutableList<OwnershipHint>? = null, library: Boolean = false): Plan {
    val (plan, graphs) = inferOwnership(program)
    fun check(graph: Flow) {
        graph.checkConstraints()
        graph.checkAccesses()
        hints?.addAll(graph.hints())
        graph.children.forEach(::check)
    }
    graphs.forEach(::check)
    if (!library && program.bindings?.cargo == null && program.module.declarations.values.none { it.signature.entry })
        throw Rejection(Diagnostic(Stage.OWNERSHIP, "KRS-MAIN", "Expected a zero-argument main returning Unit",
            program.module.declarations.values.lastOrNull()?.signature?.site))
    return plan
}

private data class Loss(val path: Path, val site: SourceSpan, val initialized: Boolean, val owner: Group? = null)

/** At a join, a possible move on any reaching edge makes a read invalid.
 * Definitions remove losses for the assigned subtree only. */
private fun Flow.unavailable(): Map<Point, Set<Loss>> {
    val before = points.associateWith { mutableSetOf<Loss>() }
    val work = ArrayDeque(points)
    while (work.isNotEmpty()) {
        val node = work.removeFirst()
        val state = before.getValue(node).toMutableSet()
        val use = node.access
        if (use != null) {
            val path = use.route.path
            when (use.action) {
                Action.TRANSFER -> state.add(Loss(path, use.site, true, region.of(path.root)))
                Action.MOVE -> state.add(Loss(path, use.site, true))
                Action.UNINIT, Action.WRITE, Action.INIT -> {
                    state.removeAll { it.owner == null && path.covers(it.path) }
                    if (use.action == Action.UNINIT) state.add(Loss(path, use.site, false))
                }
                else -> Unit
            }
        }
        for (next in node.next) if (before.getValue(next).addAll(state)) work.addLast(next)
    }
    return before
}

/** A loan is live exactly where a path still reaches a use before its next definition.
 * Retain one witness per live loan to explain conflicts, including across loop backedges. */
private fun Flow.liveLoans(): Map<Point, Map<Int, SourceSpan>> {
    val live = points.associateWith { mutableMapOf<Int, SourceSpan>() }
    val work = ArrayDeque(points.asReversed())
    while (work.isNotEmpty()) {
        val node = work.removeFirst()
        val state = live.getValue(node)
        val count = state.size
        for (id in node.uses) state[id] = node.access?.site ?: node.callSite ?: loans.getValue(id).site
        for (next in node.next) for ((id, site) in live.getValue(next)) {
            if (id != node.defines) state.putIfAbsent(id, site)
        }
        if (state.size != count) work.addAll(node.previous)
    }
    return live
}

private fun Flow.checkAccesses() {
    val lost = unavailable()
    val live = liveLoans()
    for (node in points) {
        if (node.pause != null) {
            for ((id, later) in live.getValue(node)) {
                val loan = loans.getValue(id)
                reject("KRS-SUSPEND-BORROW", "Borrow of ${loan.route.path} remains live across suspension",
                    node.pause, loan.site, later)
            }
        }
        val use = node.access ?: continue
        val path = use.route.path
        val through = use.route.via
        val write = use.action == Action.WRITE
        if (use.action == Action.INIT || use.action == Action.UNINIT) continue
        val group = region.of(path.root)
        val movedOwner = lost.getValue(node).firstOrNull { group != null && it.owner == group }
        if (movedOwner != null) reject("KRS-CYCLE-04", "The owner of $path already moved into a closure",
            use.site, movedOwner.site, path.root.site)
        val missing = lost.getValue(node).firstOrNull { loss ->
            (loss.path.overlaps(path) && !(write && path.covers(loss.path))) || loss.path.root.index in through
        }
        if (missing != null) {
            val what = if (missing.initialized) "moved" else "uninitialized"
            reject(if (missing.initialized) "KRS-MOVED" else "KRS-UNINITIALIZED",
                "Cannot access $path: ${missing.path} is $what", use.site, missing.site, path.root.site)
        }
        if (use.action == Action.MOVE) {
            if (through.isNotEmpty())
                reject("KRS-BORROW", "Cannot move $path through a borrow", use.site, loans[through.last()]?.site)
            if (path.parts.any { it is Projection.Element })
                reject("KRS-INDEX-MOVE", "Cannot move a non-Copy element out of $path", use.site, path.root.site)
        }
        val read = use.action == Action.READ || use.action == Action.STATIC
        if (!read) {
            val shared = through.firstOrNull { loans[it]?.mode == Pass.READ }
            if (shared != null) reject("KRS-BORROW", "Cannot modify $path through a shared view",
                use.site, loans.getValue(shared).site)
        }
        for ((id, later) in live.getValue(node)) {
            val loan = loans.getValue(id)
            if (id in through || read && loan.mode == Pass.READ) continue
            if (!path.overlaps(loan.route.path) &&
                !(group != null && (id in groupLoans || node.defines in groupLoans || use.action == Action.TRANSFER) &&
                    region.of(loan.route.path.root) === group)) continue
            val kind = if (loan.mode == Pass.MUT) "exclusive" else "shared"
            val action = if (use.action == Action.MUT) "mutably borrow" else use.action.name.lowercase()
            reject("KRS-BORROW", "Cannot $action $path during an active $kind borrow",
                use.site, loan.site, later)
        }
    }
}
