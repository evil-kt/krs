package dev.evilkt.krs.ownership

import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*

/** Prove region shape once, before move and loan checks. Calls borrow a single
 * enclosing region or transfer a whole fresh result, never an unpaired index. */
internal fun proveRegions(program: Program, callbacks: Map<SymbolId, Callbacks>): Regions {
    val families = Families(program)
    val module = program.module
    val plans = module.declarations.mapValues { (_, d) ->
        val fn = d.signature
        val scope = FunctionRegions(fn.name, families)
        for (param in fn.parameters) {
            val family = families.of(param.type) ?: continue
            val base = scope.input ?: Group(0, family, Origin.PARAMETER, param.site, null).also {
                scope.groups += it
                scope.input = it
            }
            if (base.family != family) reject("KRS-CYCLE-02", "Unrelated region inputs", param.site, base.site)
            scope.slots[param.index] = base
        }
        scope
    }
    val regions = Regions(families, plans)
    val proofs = module.bodies.mapValues { (id, body) ->
        Proof(program, id, regions, callbacks.getValue(id)).apply { scan(body) }
    }
    // Only calls from an entry point establish a closed-world co-location proof.
    val exports = program.bindings?.cargo?.exports.orEmpty()
    val reachable = module.declarations.filterValues { it.signature.entry || it.signature.publicName in exports }.keys.toMutableSet()
    val calls = module.dependencies.groupBy { it.from }
    val queue = ArrayDeque(reachable)
    while (queue.isNotEmpty()) {
        for (edge in calls[queue.removeFirst()].orEmpty()) if (reachable.add(edge.to)) queue.add(edge.to)
    }
    do {
        var changed = false
        for ((_, scope) in plans) for ((call, actual) in scope.calls) {
            if (plans.getValue(call.target).writes && actual.root() == scope.input && !scope.writes) {
                scope.writes = true
                changed = true
            }
        }
    } while (changed)
    for ((id, proof) in proofs) proof.finish(id in reachable)
    val pending = mutableSetOf<Group>()
    val complete = mutableSetOf<Group>()
    fun resolve(group: Group) {
        if (group in complete) return
        if (!pending.add(group)) reject("KRS-CYCLE-03", "Recursive factory has no finite region bound", group.site)
        val producer = group.producer
        if (producer != null) {
            val output = plans.getValue(producer).output?.root()
                ?: reject("KRS-CYCLE-04", "Factory did not transfer a region", group.site)
            resolve(output)
            group.capacity = output.capacity
        }
        pending.remove(group)
        complete.add(group)
    }
    for (scope in plans.values) scope.roots().forEach(::resolve)
    return regions
}

private class Proof(
    val program: Program, val id: SymbolId, val regions: Regions, val callbacks: Callbacks,
) {
    private val families = regions.families
    private val scope = regions.functions.getValue(id)
    private val fn = program.module.declarations.getValue(id).signature
    private var loop: Loop? = null
    private var condition: Loop? = null
    private var conditional = false
    private val loops = mutableMapOf<Loop, Int?>()
    private val outer = mutableMapOf<Loop, Loop?>()
    private val lambdas = mutableListOf<Expr.Lambda>()
    private val captures = mutableMapOf<Expr.Lambda, MutableList<Group>>()
    private val definitions = mutableMapOf<Int, Loop?>()
    private val returnSites = mutableListOf<Pair<Return, Group?>>()

    private fun fresh(family: Int, site: SourceSpan, origin: Origin): Group {
        condition?.let { reject("KRS-CYCLE-03", "Repeated allocation in a loop condition has no body lifetime", site, it.site) }
        if (lambdas.isNotEmpty()) reject("KRS-CYCLE-03", "Cannot bound allocation inside an independently invoked closure", site)
        return Group(scope.groups.size, family, origin, site, loop).also { scope.groups += it }
    }

    private fun join(x: Group?, y: Group?, site: SourceSpan, witness: SourceSpan? = null): Group? {
        val a = x?.root() ?: return y
        val b = y?.root() ?: return x
        a.links += site
        if (a === b) return a
        if (a.origin == Origin.PARAMETER || b.origin == Origin.PARAMETER) {
            val local = if (a.origin == Origin.PARAMETER) b else a
            reject("KRS-CYCLE-01", "Local storage cannot be retained by a borrowed region", site,
                local.site, scope.input?.site, witness)
        }
        if (a.family != b.family || a.origin != Origin.LOCAL || b.origin != Origin.LOCAL)
            reject("KRS-CYCLE-02", "Cannot link separately owned regions", site, a.site, b.site, witness)
        val first = if (a.id < b.id) a else b
        val other = if (first === a) b else a
        first.merge(other)
        first.links += other.links
        return first
    }

    fun scan(body: List<Statement>) {
        if (scope.slots.size > 1) scope.common = fn.site
        statements(body)
    }

    private fun statements(body: List<Statement>) {
        for ((i, stmt) in body.withIndex()) when (stmt) {
            is Bind -> {
                definitions[stmt.slot.index] = loop
                val value = stmt.value
                if (value != null) {
                    val group = visit(value, stmt.site)
                    if (group != null) scope.slots[stmt.slot.index] = group
                }
            }
            is Return -> {
                val group = visit(stmt.value)
                if (lambdas.isEmpty() && families.of(fn.result) != null) returnSites += stmt to group
                else if (group != null) reject("KRS-CYCLE-04", "Cannot return a bare region entry from a callback", stmt.site, group.site)
            }
            is Loop -> {
                val enclosing = condition
                condition = stmt
                visit(stmt.condition)
                condition = enclosing
                val previous = loop
                outer[stmt] = previous
                loops[stmt] = iterationBound(body.getOrNull(i - 1), stmt)
                loop = stmt
                statements(stmt.body)
                loop = previous
            }
            is Jump -> Unit
            is Expr -> visit(stmt)
        }
    }

    private fun receiver(p: Place): Group? = when (p) {
        is Place.Local -> scope.of(p.slot)
        is Place.Member -> visit(p.receiver)
        is Place.Part -> visit(p.pair)
        is Place.Element -> visit(p.receiver).also { visit(p.index) }
    }

    private fun read(e: Expr.Read): Group? {
        val group = scope.of(e.slot) ?: return null
        for (lambda in lambdas) if (e.slot.index < lambda.firstLocal)
            captures.getOrPut(lambda) { mutableListOf() } += group
        return group
    }

    private fun store(e: Expr.Store) {
        val target = receiver(e.place)
        val value = visit(e.value)
        val root = e.place.root()
        if (target?.root() == scope.input && scope.input != null) scope.writes = true
        if (value == null) return
        val site = (e.place as? Place.Member)?.receiver?.site ?: e.site
        if (target == null) {
            if (e.place is Place.Local && families.of(e.place.type) != null) {
                if (loop !== definitions[e.place.slot.index])
                    reject("KRS-CYCLE-03", "A loop entry may outlive its iteration", site, value.site, loop?.site)
                scope.slots[e.place.slot.index] = value
                return
            }
            reject("KRS-CYCLE-04", "An external holder could retain an unowned entry", site, value.site, root?.site)
        }
        if (root != null && target == scope.input && scope.slots.size >= 2 && scope.common == fn.site)
            scope.common = site
        join(target, value, site, root?.site)
    }

    private fun create(e: Expr.New, site: SourceSpan): Group? {
        val family = families.of(e.type)
        val group = family?.let { fresh(it, site, Origin.LOCAL) }
        e.copyOf?.let { visit(it) }
        for (arg in e.args.filterNotNull()) {
            val child = visit(arg) ?: continue
            if (group == null) reject("KRS-CYCLE-04", "Unproved constructor storage", arg.site, child.site)
            join(group, child, arg.site)
        }
        return group
    }

    private fun call(e: Expr.Call, site: SourceSpan): Group? {
        val target = regions.functions.getValue(e.target)
        var input: Group? = null
        for (arg in e.arguments) {
            val group = visit(arg) ?: continue
            input = join(input, group, arg.site, target.common ?: program.module.declarations.getValue(e.target).signature.site)
        }
        if (target.input != null) {
            if (input == null) reject("KRS-CYCLE-02", "Missing owner for borrowed entry", e.site)
            scope.calls[e] = input
        } else if (input != null) reject("KRS-CYCLE-04", "Unknown argument retention", e.site, input.site)
        return families.of(e.type)?.let { family ->
            fresh(family, site, Origin.FACTORY).also {
                it.producer = e.target
                it.conditional = conditional
            }
        }
    }

    private fun visit(e: Expr, site: SourceSpan = e.site): Group? {
        val group = when (e) {
            is Expr.Raise -> {
                if (visit(e.message) != null) reject("KRS-EXCEPTION-PAYLOAD", "A region cannot escape in an exception", e.site)
                null
            }
            is Expr.Try -> {
                val before = scope.groups.size
                val old = conditional
                conditional = true
                val values = listOf(e.body) + e.handlers.map { it.body }
                for (value in values) if (visit(value) != null)
                    reject("KRS-CYCLE-04", "A try result cannot transfer an unproven region", value.site, e.site)
                e.cleanup?.let { visit(it) }
                conditional = old
                if (scope.groups.size != before)
                    reject("KRS-CYCLE-04", "A protected allocation needs a region local to that cleanup scope",
                        scope.groups[before].site, e.site)
                null
            }
            is Expr.Task -> { e.cancelAfter?.let { visit(it) }; visit(e.block); null }
            is Expr.Pause -> null
            is Expr.Read -> read(e)
            is Expr.New -> create(e, site)
            is Expr.Call -> call(e, site)
            is Expr.Load -> receiver(e.place).takeIf { families.of(e.type) != null }
            is Expr.Store -> { store(e); null }
            is Expr.Wrap -> visit(e.value, site)
            is Expr.Unwrap -> visit(e.value, site)
            is Expr.Block -> { statements(e.prefix); visit(e.value, site) }
            is Expr.Branch -> {
                visit(e.condition)
                val before = conditional
                conditional = true
                val merged = join(visit(e.yes), visit(e.no), e.site)
                conditional = before
                merged
            }
            is Expr.Exit -> { statements(listOf(e.action)); null }
            is Expr.ArrayOf -> {
                var owner: Group? = null
                for (item in e.elements) owner = join(owner, visit(item), item.site)
                owner
            }
            is Expr.PairOf -> {
                val left = visit(e.first)
                val right = visit(e.second)
                if (!e.type.hasCallback && (left == null) != (right == null))
                    reject("KRS-CYCLE-04", "Both entries need a common region owner", e.site, left?.site, right?.site)
                join(left, right, e.site)
            }
            is Expr.External -> {
                for (arg in e.args) {
                    val holder = visit(arg)
                    if (holder != null) reject("KRS-CYCLE-04", "Native code cannot retain a region index", arg.site, holder.site)
                }
                null
            }
            is Expr.Library -> {
                for (arg in e.args) if (visit(arg) != null)
                    reject("KRS-CYCLE-04", "Library operation cannot retain a region entry", arg.site, e.site)
                null
            }
            is Expr.Lambda -> {
                if (families.of(e.signature.result) != null || e.signature.inputs.any { families.of(it) != null })
                    reject("KRS-CYCLE-04", "Callback signatures cannot transport region indices", e.site)
                lambdas += e
                statements(e.body)
                lambdas.removeLast()
                null
            }
            is Expr.Bound -> {
                val owner = visit(e.receiver)
                if (owner != null) reject("KRS-CYCLE-04", "Region property handles need a proven keeper", e.site, owner.site)
                null
            }
            is Expr.Invoke -> {
                visit(e.callback)
                e.args.forEach { arg ->
                    visit(arg)?.let { reject("KRS-CYCLE-04", "Callback could retain an entry", arg.site, it.site) }
                }
                null
            }
            is Expr.Add -> { visit(e.left); visit(e.right); null }
            is Expr.Binary -> { visit(e.left); visit(e.right); null }
            is Expr.Compare -> { visit(e.a); visit(e.b); null }
            is Expr.Print -> { visit(e.value); null }
            is Expr.Not -> { visit(e.value); null }
            is Expr.Literal -> null
        }
        if (families.of(e.type) != null && e !is Expr.Exit) {
            if (group != null) scope.values[e] = group
            else if (e.type !is Type.Optional)
                reject("KRS-CYCLE-04", "No proven live owner for this entry", e.site, e.root()?.site)
        }
        return group
    }

    fun finish(reachable: Boolean) {
        val common = scope.common
        if (!reachable && common != null)
            reject("KRS-CYCLE-02", "No proven caller supplies a common owner to ${fn.name}", common,
                *fn.parameters.map { it.site }.toTypedArray())
        for ((ret, group) in returnSites) {
            val g = group?.root()
            if (g == null || g.origin == Origin.PARAMETER)
                reject("KRS-CYCLE-04", "Return cannot transfer an unowned entry", ret.site, g?.site, fn.site)
            if (scope.output != null && scope.output !== g)
                reject("KRS-CYCLE-04", "Return paths require different owners", ret.site, scope.output?.site, g.site)
            scope.output = g
        }
        if (families.of(fn.result) != null && scope.output == null)
            reject("KRS-CYCLE-04", "No region return proof", fn.site)
        val strong = mutableMapOf<Group, MutableList<Pair<Group, SourceSpan>>>()
        for ((closure, groups) in captures) {
            val owners = groups.map { it.root() }.distinct()
            scope.captures[closure] = owners
            val retained = callbacks.demands[closure]?.destinations.orEmpty()
            for (g in owners) {
                for (slot in retained) {
                    val holder = scope.slots[slot]?.root() ?: continue
                    strong.getOrPut(holder) { mutableListOf() } += g to closure.site
                }
                if (closure in callbacks.escaping) {
                    if (g.origin == Origin.PARAMETER || g.loop != null)
                        reject("KRS-CYCLE-04", "Cannot hand this region to an escaping closure", closure.site, g.site, g.loop?.site)
                    g.transfer = true
                }
            }
        }
        // Index edges have been collapsed. A closure field can still retain
        // another whole owner. Follow these strong edges before accepting the plan.
        val active = linkedMapOf<Group, SourceSpan>()
        val finished = mutableSetOf<Group>()
        fun checkOwner(owner: Group) {
            if (owner in finished) return
            for ((child, site) in strong[owner].orEmpty()) {
                active[owner] = site
                if (child in active) reject("KRS-CYCLE-04", "Callback retention closes a strong cycle between regions",
                    site, child.site, owner.site, *active.values.toTypedArray(), child.links.firstOrNull())
                checkOwner(child)
                active.remove(owner)
            }
            finished += owner
        }
        strong.keys.forEach(::checkOwner)
        for (g in scope.groups) {
            val root = g.root()
            if (g.origin != Origin.LOCAL) continue
            val count = when {
                g.loop === root.loop -> 1
                g.loop != null && outer[g.loop] === root.loop -> loops[g.loop]
                else -> null
            } ?: reject("KRS-CYCLE-03", "Allocation reaches a longer-lived region without a proven loop bound",
                g.site, g.loop?.site, root.site, root.links.lastOrNull())
            if (root.capacity.toLong() + count > Int.MAX_VALUE)
                reject("KRS-CYCLE-03", "Region bound exceeds the supported index range", g.site, root.site)
            root.capacity += count
        }
    }
}

/** Recognize an induction variable initialized just before the loop, tested
 * against a constant, and unconditionally incremented exactly once at its tail.
 * No skipped increment, hidden mutation, wrapping limit or nested control flow. */
private fun iterationBound(previous: Statement?, loop: Loop): Int? {
    val init = previous as? Bind ?: return null
    val start = (init.value as? Expr.Literal)?.value as? Int ?: return null
    val cond = loop.condition as? Expr.Binary ?: return null
    if (loop.post || cond.op !in setOf("<", "<=") || (cond.left as? Expr.Read)?.slot != init.slot) return null
    val last = (cond.right as? Expr.Literal)?.value as? Int ?: return null
    val end = last.toLong() + if (cond.op == "<=") 1 else 0
    if (end > Int.MAX_VALUE || end - start > Int.MAX_VALUE) return null

    fun unchanged(s: Statement): Boolean = when (s) {
        is Bind -> s.value?.let(::unchanged) != false
        is Expr.Store -> when (val place = s.place) {
            is Place.Member -> place.receiver is Expr.Read && unchanged(s.value)
            is Place.Element -> place.receiver is Expr.Read && unchanged(place.index) && unchanged(s.value)
            else -> false
        }
        is Expr.Load -> s.place is Place.Member && unchanged(s.place.receiver)
        is Expr.New -> s.copyOf == null && s.args.filterNotNull().all(::unchanged)
        is Expr.Literal, is Expr.Read -> true
        is Expr.Wrap -> unchanged(s.value)
        is Expr.Unwrap -> unchanged(s.value)
        is Expr.Print -> unchanged(s.value)
        is Expr.Add -> unchanged(s.left) && unchanged(s.right)
        else -> false
    }

    if (!loop.body.dropLast(1).all(::unchanged)) return null
    val tail = mutableListOf<Statement>()
    fun flatten(s: Statement) {
        if (s is Expr.Block) { s.prefix.forEach(::flatten); flatten(s.value) }
        else tail += s
    }
    flatten(loop.body.lastOrNull() ?: return null)
    val update = tail.filterIsInstance<Expr.Store>().singleOrNull() ?: return null
    if ((update.place as? Place.Local)?.slot != init.slot || tail.any { it !== update && !unchanged(it) }) return null
    val sum = update.value as? Expr.Add ?: return null
    if ((sum.right as? Expr.Literal)?.value != 1) return null
    val lhs = (sum.left as? Expr.Read)?.slot ?: return null
    if (lhs != init.slot && tail.filterIsInstance<Bind>().none {
            it.slot == lhs && (it.value as? Expr.Read)?.slot == init.slot
        }) return null
    return (end - start).coerceAtLeast(0).toInt()
}
