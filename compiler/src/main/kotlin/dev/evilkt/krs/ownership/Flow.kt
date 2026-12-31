package dev.evilkt.krs.ownership

import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*

internal sealed interface Projection {
    data class Member(val name: String) : Projection
    data class Element(val index: Int?, val split: SplitElements?) : Projection
    data object Payload : Projection
}

internal data class Path(val root: Slot, val parts: List<Projection> = emptyList()) {
    fun covers(other: Path) = root == other.root && parts == other.parts.take(parts.size)

    fun overlaps(other: Path): Boolean {
        if (root != other.root) return false
        for ((a, b) in parts.zip(other.parts)) {
            if (a is Projection.Element && b is Projection.Element)
                return a.split == null || a.split !== b.split || a.index == b.index
            if (a == b) continue
            return false
        }
        return true
    }

    override fun toString() = root.name + parts.joinToString("") { part ->
        when (part) {
            is Projection.Member -> ".${part.name}"
            is Projection.Element -> "[${part.index ?: "?"}]"
            Projection.Payload -> "!!"
        }
    }
}

/** The origin is the storage that must remain valid, not necessarily the value being returned. */
internal data class Route(val path: Path, val via: List<Int> = emptyList()) {
    fun project(part: Projection) = copy(path = path.copy(parts = path.parts + part))
}

internal data class Loan(val id: Int, val route: Route, val mode: Pass, val site: SourceSpan)
internal data class OwnershipHint(val site: SourceSpan, val label: String, val reason: String, val uses: List<SourceSpan> = emptyList())
internal enum class Action { READ, STATIC, MUT, MOVE, TRANSFER, WRITE, INIT, UNINIT }
internal data class Access(val route: Route, val action: Action, val site: SourceSpan)
internal class Point(val access: Access? = null, val uses: Set<Int> = emptySet(), val defines: Int? = null,
                     val callSite: SourceSpan? = null, val pause: SourceSpan? = null) {
    val next = mutableSetOf<Point>()
    val previous = mutableSetOf<Point>()
    fun link(to: Point) {
        next += to
        to.previous += this
    }
}

/** One graph per function. Negative ids hold short loans until all arguments are evaluated. */
internal class Flow(
    private val program: Program,
    private val function: SymbolId,
    private val modes: Map<SymbolId, Summary>,
    private val callbacks: Map<SymbolId, Callbacks>,
    private val regions: Regions,
    private val effects: Effects,
    private val lambda: Expr.Lambda? = null,
) {
    val region = regions.functions.getValue(function)
    val groupLoans = mutableSetOf<Int>()
    val entry = Point()
    val loans = mutableMapOf<Int, Loan>()
    private val allocations = mutableListOf<OwnershipHint>()
    fun hints(): List<OwnershipHint> = buildList {
        addAll(allocations)
        val uses = mutableMapOf<Int, MutableList<SourceSpan>>()
        for (point in points) {
            val site = point.access?.site ?: point.callSite ?: continue
            for (id in point.uses) uses.getOrPut(id) { mutableListOf() }.add(site)
            val step = point.access ?: continue
            if (step.action == Action.MOVE || step.action == Action.TRANSFER) {
                add(OwnershipHint(step.site, "move", "转移 ${step.route.path} 的所有权"))
            }
        }
        for ((id, loan) in loans) {
            val label = if (loan.mode == Pass.MUT) "&mut" else "&"
            val sites = uses[id].orEmpty().distinct()
            add(OwnershipHint(loan.site, label, "借用 ${loan.route.path}", sites))
        }
    }
    val references = mutableMapOf<Int, Pass>()
    val children = mutableListOf<Flow>()
    private val facts = callbacks.getValue(function)
    private val resultKinds = mutableListOf<List<Kind>>()
    private var returnedCallback: Expr? = null
    private val capturedLoans = mutableMapOf<Int, List<Int>>()
    private val signature = program.module.declarations.getValue(function).signature
    private val summary = if (lambda == null) modes.getValue(function) else Summary(emptyList())
    private var temporary = -1
    private var tails = listOf(entry)
    private var faultTargets = emptyMap<Fault, Point>()
    private var returnTarget: Point? = null
    private var loop: Pair<Point, Point>? = null
    private val splits = mutableMapOf<Place, SplitElements>()
    private val returns = mutableListOf<Int?>()

    // Errors that depend on callee modes are reported only after summary convergence.
    private val pending = mutableListOf<Diagnostic>()
    fun checkConstraints() { pending.firstOrNull()?.let { throw Rejection(it) } }

    init {
        if (lambda == null) {
            facts.kinds.clear()
            facts.localKinds.clear()
            facts.borrowedProperties.clear()
            signature.parameters.forEachIndexed { i, slot ->
                if (summary.parameters[i].borrows && slot.type != Type.TEXT) references[slot.index] = summary.parameters[i]
                if (slot.type.callable) facts.localKinds[i] = listOf((facts.parameters[i] ?: Demand()).kind(slot.type))
            }
        }
        (lambda?.body ?: program.module.bodies.getValue(function)).forEach(::statement)
    }

    val points: List<Point> by lazy {
        val seen = linkedSetOf(entry)
        val work = ArrayDeque(listOf(entry))
        while (work.isNotEmpty()) {
            for (p in work.removeFirst().next) if (seen.add(p)) work.addLast(p)
        }
        seen.toList()
    }

    fun infer(): Summary {
        val parameters = summary.parameters.toMutableList()
        for (node in points) {
            val access = node.access ?: continue
            val i = access.route.path.root.index
            if (i !in parameters.indices || parameters[i] == Pass.COPY) continue
            when (access.action) {
                Action.STATIC -> if (access.route.path.root.type == Type.TEXT) parameters[i] = Pass.STATIC
                Action.MOVE -> parameters[i] = Pass.MOVE
                Action.WRITE, Action.MUT -> if (parameters[i] == Pass.READ) parameters[i] = Pass.MUT
                else -> Unit
            }
        }
        val returned = if (summary.viewMode?.borrows == true) {
            val index = returns.distinct().singleOrNull()
            if (index == null || index !in parameters.indices || !parameters[index].borrows) {
                failure("KRS-LIFETIME", "Returned view requires one live borrowed input", signature.site)
                null
            } else index
        } else summary.returned?.takeIf { parameters[it].borrows && returns.all { result -> result == it } }
        val result = resultKinds.firstOrNull().orEmpty()
        if (resultKinds.any { it != result }) failure("KRS-CALLBACK", "Incompatible callback return kinds", signature.site)
        return Summary(parameters, returned, summary.viewMode, result)
    }

    private fun emit(node: Point) {
        tails.forEach { it.link(node) }
        tails = listOf(node)
    }

    private fun route(slot: Slot): Route {
        val loan = loans[slot.index] ?: return Route(Path(slot))
        return loan.route.copy(via = loan.route.via + slot.index)
    }

    private fun access(route: Route, action: Action, site: SourceSpan, define: Int? = null) {
        val through = route.via.lastOrNull()
        val held = if (action == Action.INIT) emptyList() else capturedLoans[route.path.root.index].orEmpty()
        emit(Point(Access(route, action, site), setOfNotNull(through) + held, define))
    }

    private fun use(path: Route, mode: Pass, site: SourceSpan, held: MutableList<Int>? = null) {
        if (mode == Pass.MUT && path.path.parts.isEmpty() && !path.path.root.mutable &&
            path.path.root.type in listOf(Type.INT, Type.LONG, Type.BOOL))
            failure("KRS-BORROW", "A mutable scalar borrow needs a var binding", site, path.path.root.site)
        if (held != null) held.addAll(capturedLoans[path.path.root.index].orEmpty())
        val id = if (mode.borrows && held != null) temporary-- else null
        if (id != null) {
            loans[id] = Loan(id, path, mode, site)
            held!!.add(id)
        }
        val action = when (mode) {
            Pass.MOVE -> Action.MOVE
            Pass.MUT -> Action.MUT
            Pass.STATIC -> Action.STATIC
            else -> Action.READ
        }
        access(path, action, site, id)
    }

    private fun end(held: List<Int>, site: SourceSpan? = null) {
        if (held.isNotEmpty()) emit(Point(uses = held.toSet(), callSite = site))
    }

    private fun statement(s: Statement) {
        when (s) {
            is Bind -> bind(s)
            is Return -> {
                if (s.value.type.hasCallback) {
                    val first = returnedCallback
                    if (first != null && (first !is Expr.Read || s.value !is Expr.Read || first.slot != s.value.slot))
                        failure("KRS-CALLBACK", "Different closure values cannot share an opaque return type", s.site, first.site)
                    returnedCallback = s.value
                    resultKinds += kinds(s.value)
                }
                if (summary.viewMode?.borrows == true) {
                    val origin = eval(s.value, summary.viewMode)
                    returns += origin?.path?.root?.index
                    if (origin == null || origin.path.root.index !in signature.parameters.indices)
                        failure("KRS-LIFETIME", "Returned view borrows a local or temporary", s.site, origin?.path?.root?.site)
                } else {
                    val direct = (s.value as? Expr.Read)?.slot?.index
                    returns += direct
                    eval(s.value, if (summary.returned == direct) summary.resultMode ?: valueMode(s.value) else valueMode(s.value))
                }
                returnTarget?.let { target -> tails.forEach { it.link(target) } }
                tails = emptyList()
            }
            is Loop -> {
                val previous = loop
                val test = Point()
                val body = Point()
                val after = Point()
                loop = test to after
                emit(if (s.post) body else test)
                tails = listOf(test)
                eval(s.condition)
                tails.forEach { it.link(body); it.link(after) }
                tails = listOf(body)
                s.body.forEach(::statement)
                tails.forEach { it.link(test) }
                tails = listOf(after)
                loop = previous
            }
            is Jump -> {
                val (test, after) = checkNotNull(loop)
                tails.forEach { it.link(if (s.stop) after else test) }
                tails = emptyList()
            }
            is Expr -> eval(s, Pass.READ)
        }
    }

    private fun bind(s: Bind) {
        val value = s.value
        val slot = s.slot
        if (value == null) {
            access(Route(Path(slot)), Action.UNINIT, s.site, slot.index)
            return
        }
        if (value.type.hasCallback) {
            val held = mutableListOf<Int>()
            facts.localKinds[slot.index] = kinds(value)
            eval(value, Pass.MOVE, held)
            if (value is Expr.Read) held.addAll(capturedLoans[value.slot.index].orEmpty())
            capturedLoans[slot.index] = held
            access(Route(Path(slot)), Action.INIT, s.site, slot.index)
            return
        }
        val mode = when {
            slot.receiverTemp -> Pass.MUT
            value is Expr.Call -> modes.getValue(value.target).resultMode
            value.type is Type.View -> value.type.mode
            else -> null
        }
        if (mode != null && mode.borrows) {
            val origin = eval(value, mode)
            if (slot.mutable) failure("KRS-BORROW", "A borrowed binding cannot be reassigned", s.site)
            references[slot.index] = mode
            if (origin != null) {
                val movedView = value is Expr.Read && value.type is Type.View && mode == Pass.MUT
                val parent = if (movedView) origin.copy(via = origin.via.dropLast(1)) else origin
                loans[slot.index] = Loan(slot.index, parent, mode, value.site)
            } else if (!slot.receiverTemp) {
                failure("KRS-LIFETIME", "Borrow from a temporary cannot outlive this statement", value.site)
            }
            // A mutable view itself is affine. Moving its handle invalidates that binding only.
            if (value is Expr.Read && value.type is Type.View && mode == Pass.MUT)
                access(Route(Path(value.slot)), Action.MOVE, value.site)
        } else {
            eval(value)
        }
        access(Route(Path(slot)), Action.INIT, s.site, slot.index)
    }

    private fun kinds(e: Expr): List<Kind> = facts.kinds.getOrPut(e) {
        when (e) {
            is Expr.Lambda -> listOf(analyzeLambda(e))
            is Expr.Bound -> listOf(if (e.property.mutable) Kind.MUT else Kind.FN)
            is Expr.Read -> facts.localKinds[e.slot.index] ?: defaults(e.type)
            is Expr.Call -> modes.getValue(e.target).callbacks.ifEmpty { defaults(e.type) }
            is Expr.PairOf -> listOf(kinds(e.first).single(), kinds(e.second).single())
            is Expr.Load -> when (val p = e.place) {
                is Place.Part -> listOf(kinds(p.pair)[p.index])
                else -> defaults(e.type)
            }
            is Expr.Block -> kinds(e.value)
            is Expr.Wrap -> kinds(e.value)
            is Expr.Unwrap -> kinds(e.value)
            else -> defaults(e.type)
        }
    }

    private fun defaults(type: Type): List<Kind> = when (type) {
        is Type.Property -> listOf(if (type.mutable) Kind.MUT else Kind.FN)
        is Type.PairOf -> listOf(Kind.FN, Kind.FN)
        else -> listOf(Kind.MUT)
    }

    private fun capturePath(path: Path, escape: Boolean): Path {
        // A field that owns another object can be moved separately. Reading just
        // its Copy counter must still keep the owning object alive. Dynamic element
        // and optional projections stay attached to the containing location.
        var type = path.root.type
        val parts = path.parts.takeWhile { step ->
            if (step !is Projection.Member) return@takeWhile false
            if (!escape) return@takeWhile true
            val parent = type as? Type.Object ?: return@takeWhile false
            type = program.records[parent.id].fields.single { it.name == step.name }.type
            !type.copyable
        }
        return Path(path.root, parts)
    }

    private fun analyzeLambda(e: Expr.Lambda): Kind {
        val nested = Flow(program, function, modes, callbacks, regions, effects, e)
        children += nested
        references.putAll(nested.references)
        val captures = mutableListOf<Access>()
        for (point in nested.points) {
            val access = point.access ?: continue
            val path = access.route.path
            if (path.root.index >= e.firstLocal || access.action == Action.INIT || access.action == Action.UNINIT) continue
            val target = capturePath(path, e in facts.escaping)
            val overlaps = captures.filter { it.route.path.overlaps(target) }
            val common = (overlaps.map { it.route.path } + target).minBy { it.parts.size }
            val action = (overlaps.map { it.action } + access.action).maxBy { it.strength() }
            captures.removeAll(overlaps.toSet())
            captures += Access(Route(common), action, access.site)
        }
        facts.captures[e] = captures
        return when (captures.maxOfOrNull { it.action.strength() }) {
            2 -> Kind.ONCE
            1 -> Kind.MUT
            else -> Kind.FN
        }
    }

    private fun Action.strength() = when (this) {
        Action.MOVE -> 2
        Action.MUT, Action.WRITE -> 1
        else -> 0
    }

    private fun capture(e: Expr.Lambda, held: MutableList<Int>?) {
        kinds(e)
        val escape = e in facts.escaping
        val destination = facts.demands[e]?.destinations.orEmpty()
        val transfers = mutableMapOf<Group, Slot>()
        val borrowed = mutableMapOf<Group, Pair<Access, Pass>>()
        for (a in facts.captures.getValue(e)) {
            val slot = a.route.path.root
            val root = route(slot)
            val origin = root.copy(path = root.path.copy(parts = root.path.parts + a.route.path.parts))
            if (slot.index in destination || origin.path.root.index in destination)
                failure("KRS-CYCLE", "Callback retained by ${slot.name} captures that same object", a.site, e.site)
            if (escape && (origin.via.isNotEmpty() || slot.type is Type.View && slot.type.mode != Pass.STATIC ||
                    capturedLoans[slot.index].orEmpty().isNotEmpty()))
                failure("KRS-LIFETIME", "Escaping callback captures borrowed ${slot.name}", a.site, slot.site)
            val pass = when {
                escape && slot.mutable -> Pass.MOVE
                escape && slot.type == Type.TEXT -> Pass.STATIC
                escape && !slot.type.copyable || a.action == Action.MOVE -> Pass.MOVE
                escape && a.action.strength() == 1 -> Pass.MOVE
                escape -> Pass.COPY
                a.action.strength() == 1 -> Pass.MUT
                else -> Pass.READ
            }
            val group = region.of(slot)
            if (group != null && escape) {
                use(root, Pass.READ, a.site)
                transfers[group] = slot
            } else if (group != null && pass.borrows) {
                // Multiple cursors captured together borrow the same physical owner once.
                use(root, Pass.READ, a.site)
                if (group !in borrowed || pass == Pass.MUT) borrowed[group] = a to pass
            } else {
                use(origin, pass, a.site, held)
            }
        }
        for ((a, pass) in borrowed.values) {
            use(route(a.route.path.root), pass, a.site, held)
            if (held != null) groupLoans.add(held.last())
        }
        for (slot in transfers.values) access(route(slot), Action.TRANSFER, e.site)
    }

    private fun bindProperty(e: Expr.Bound, held: MutableList<Int>?) {
        val get = e.getter?.let { modes.getValue(it).parameters.first() }
        val set = e.setter?.let { modes.getValue(it).parameters.first() }
        if (get == Pass.MOVE || set == Pass.MOVE || get == Pass.MUT && !e.property.mutable)
            failure("KRS-BORROW", "Property accessor cannot retain the required receiver permissions", e.site)
        val escape = e in facts.escaping
        if (escape) {
            val slot = e.receiver.root()
            if (slot != null && slot.index in facts.demands[e]?.destinations.orEmpty())
                failure("KRS-CYCLE", "Property reference captures its owner", e.site, slot.site)
            eval(e.receiver)
            return
        }
        val target = address(e.receiver) ?: return
        if (e.property.mutable && e.receiver is Expr.Call && modes.getValue(e.receiver.target).resultMode == Pass.READ)
            failure("KRS-BORROW", "Cannot write a property through a shared return view", e.site, e.receiver.site)
        facts.borrowedProperties += e
        val location = if (e.field != null && e.getter == null && e.setter == null)
            target.project(Projection.Member(e.field.name)) else target
        use(location, if (e.property.mutable) Pass.MUT else Pass.READ, e.site, held)
    }

    private fun requireStorable(e: Expr) {
        if (kinds(e).singleOrNull() == Kind.ONCE)
            failure("KRS-FNONCE", "A reusable callback field cannot store a consuming closure", e.site)
    }

    private fun callbackArguments(e: Expr.Call, passes: List<Pass>): List<Pass> {
        if (e.arguments.none { it.type.callable }) return passes
        val callee = callbacks.getValue(e.target)
        val actual = passes.mapIndexed { i, pass ->
            val arg = e.arguments[i]
            if (!arg.type.callable) return@mapIndexed pass
            val demand = callee.parameters[i] ?: Demand()
            val kind = kinds(arg).single()
            if (kind == Kind.ONCE && (demand.count >= 2 || demand.escape))
                failure("KRS-FNONCE", "Consuming callback cannot be supplied to a reusable parameter", arg.site)
            when {
                demand.escape -> Pass.MOVE
                arg.type is Type.Property -> kind.access
                demand.count >= 2 -> Pass.MUT
                else -> kind.access
            }
        }
        facts.calls[e] = actual
        return actual
    }

    private fun valueMode(e: Expr) = if (e.type.copyable) Pass.COPY else Pass.MOVE
    private fun failure(code: String, message: String, site: SourceSpan, related: SourceSpan? = null) {
        pending += Diagnostic(Stage.OWNERSHIP, code, message, site, listOfNotNull(related))
    }

    private fun place(p: Place): Route? = when (p) {
        is Place.Local -> route(p.slot)
        is Place.Part -> address(p.pair)?.project(Projection.Member(p.index.toString()))
        is Place.Member -> address(p.receiver)?.project(Projection.Member(p.field.name))
        is Place.Element -> {
            val container = address(p.receiver)
            eval(p.index)
            container?.project(Projection.Element((p.index as? Expr.Literal)?.value as? Int, splits[p]))
        }
    }

    private fun address(e: Expr): Route? = when (e) {
        is Expr.Read -> route(e.slot)
        is Expr.Load -> place(e.place)
        is Expr.Unwrap -> address(e.value)?.project(Projection.Payload)
        else -> eval(e, Pass.READ)
    }

    private fun store(e: Expr.Store) {
        val dest = place(e.place)
        val held = mutableListOf<Int>()
        val receiver = when (val place = e.place) {
            is Place.Member -> place.receiver
            is Place.Element -> place.receiver
            is Place.Part -> place.pair
            is Place.Local -> null
        }
        if (dest != null && receiver != null && receiver !is Expr.Read && region.of(receiver) == null)
            use(dest, Pass.MUT, e.site, held)
        if (e.value.type.hasCallback && e.value !is Expr.Literal) requireStorable(e.value)
        if (e.place is Place.Member && regions.families.link(e.place.type)) link(e.value)
        else eval(e.value)
        end(held)
        if (dest != null) access(dest, Action.WRITE, e.site, (e.place as? Place.Local)?.slot?.index)
    }

    // A proven intra-region edge records an index. Ordinary val assignments
    // and moves of other fields retain the normal affine rules.
    private fun link(value: Expr) {
        when (value) {
            is Expr.Wrap -> link(value.value)
            is Expr.Branch -> {
                eval(value.condition)
                val start = tails
                link(value.yes)
                val yes = tails
                tails = start
                link(value.no)
                tails = (yes + tails).distinct()
            }
            else -> eval(value, Pass.READ)
        }
    }

    private fun invocation(
        args: List<Expr>, passes: List<Pass>, from: Int?, site: SourceSpan, setter: Boolean = false,
    ): Route? {
        val held = mutableListOf<Int>()
        var result: Route? = null
        // Stable setter receivers have already been evaluated by FIR2IR. Delay their
        // exclusive borrow until after the getter and the right-hand side have run.
        val order = if (setter && args.first() is Expr.Read) args.indices.reversed() else args.indices
        for (i in order) {
            val origin = eval(args[i], passes[i], held)
            if (from == i) result = origin
        }
        end(held, site)
        return result
    }

    private fun edge(faults: Set<Fault>, site: SourceSpan, pause: Boolean = false) {
        if (pause) allocations += OwnershipHint(site, "suspend", "状态机保存已拥有的值，恢复或取消时继续清理")
        if (faults.isEmpty() && !pause) return
        val call = Point(callSite = site, pause = site.takeIf { pause })
        emit(call)
        for (fault in faults) faultTargets[fault]?.let { call.link(it) }
    }

    /** Route returns, failed calls, cancellation and normal completion separately.
     * A handler cannot catch its own failure. A failure in finally replaces the pending exit. */
    private fun guarded(e: Expr.Try) {
        val outerFaults = faultTargets
        val outerReturn = returnTarget
        val pending = Fault.entries.associateWith { Point() }
        val returned = Point()
        val catches = e.handlers.associateWith { Point() }
        returnTarget = returned
        faultTargets = pending.mapValues { (fault, exit) ->
            catches.entries.firstOrNull { it.key.kind.accepts(fault) }?.value ?: exit
        }
        eval(e.body)
        val normal = tails.toMutableList()
        faultTargets = pending
        for ((handler, start) in catches) {
            tails = listOf(start)
            access(Route(Path(handler.slot)), Action.INIT, handler.slot.site, handler.slot.index)
            eval(handler.body)
            normal += tails
        }
        faultTargets = outerFaults
        returnTarget = outerReturn
        fun forward(start: Point, target: Point?) {
            if (start.previous.isEmpty()) return
            tails = listOf(start)
            e.cleanup?.let { eval(it, Pass.READ) }
            if (target != null) tails.forEach { it.link(target) }
        }
        forward(returned, outerReturn)
        for ((fault, point) in pending) forward(point, outerFaults[fault])
        tails = normal
        if (normal.isNotEmpty()) e.cleanup?.let { eval(it, Pass.READ) }
    }

    private fun task(e: Expr.Task) {
        e.cancelAfter?.let { eval(it) }
        val held = mutableListOf<Int>()
        capture(e.block, held)
        for (a in facts.captures.getValue(e.block)) {
            val slot = a.route.path.root
            if (e.kind.worker) {
                val shared = e.kind == TaskKind.SCOPED && a.action.strength() == 0
                effects.requireThread(slot.type, shared, a.site, e.site)
            }
            if (e.kind != TaskKind.SCOPED && slot.mutable && a.action.strength() == 1)
                failure("KRS-TASK-CAPTURE", "A moving task cannot write back a captured var; use scopedWorker", a.site, e.site)
        }
        end(held, e.site)
        edge(effects.tasks.getValue(e).faults, e.site)
    }

    private fun eval(e: Expr, mode: Pass = valueMode(e), held: MutableList<Int>? = null): Route? {
        if (mode == Pass.STATIC && e.type != Type.TEXT && (e.type as? Type.View)?.mode != Pass.STATIC)
            failure("KRS-LIFETIME", "Argument requires a static lifetime", e.site,
                (e as? Expr.Read)?.slot?.let { loans[it.index]?.site ?: it.site })
        val origin = when (e) {
            is Expr.Try -> { guarded(e); null }
            is Expr.Raise -> {
                eval(e.message, Pass.STATIC)
                edge(e.faults, e.site)
                tails = emptyList()
                null
            }
            is Expr.Pause -> { edge(setOf(Fault.CANCELLED), e.site, true); null }
            is Expr.Task -> { task(e); null }
            is Expr.Lambda -> { capture(e, held); null }
            is Expr.Bound -> { bindProperty(e, held); null }
            is Expr.PairOf -> {
                if (region.of(e) != null) { link(e.first); link(e.second) }
                else { eval(e.first); eval(e.second) }
                null
            }
            is Expr.Invoke -> {
                val kind = kinds(e.callback).single()
                val call = mutableListOf<Int>()
                val setter = e.callback.type is Type.Property && e.args.isNotEmpty() && e.callback is Expr.Read
                if (!setter) eval(e.callback, kind.access, call)
                e.args.forEach { eval(it) }
                if (setter) eval(e.callback, kind.access, call)
                end(call)
                null
            }
            is Expr.Read -> route(e.slot)
            is Expr.Load -> place(e.place)
            is Expr.Literal -> null
            is Expr.Unwrap -> address(e.value)?.project(Projection.Payload)
            is Expr.Call -> {
                val callee = modes.getValue(e.target)
                val fn = program.module.declarations.getValue(e.target).signature
                separateElements(e.arguments, callee.parameters)?.let { split ->
                    for (arg in e.arguments) splits[(arg as Expr.Load).place] = split
                }
                val passes = callbackArguments(e, callee.parameters).mapIndexed { i, pass ->
                    if (fn.generic && pass == Pass.MOVE && e.arguments[i].type.copyable) Pass.COPY else pass
                }
                val result = invocation(e.arguments, passes, callee.returned, e.site, fn.setter)
                val effect = effects[e.target]
                edge(effect.faults, e.site, effect.pauses)
                if (fn.result == Type.NEVER) tails = emptyList()
                result
            }
            is Expr.External -> {
                val fn = program.bindings!!.functions[e.index]
                val trait = program.bindings.cargo?.symbols?.get(fn.name)?.callback
                if (trait != null) for (arg in e.args.filter { it.type.callable }) {
                    val actual = kinds(arg).single()
                    if (trait == "Fn" && actual != Kind.FN || trait == "FnMut" && actual == Kind.ONCE)
                        failure("KRS-FNONCE", "Rust requires $trait but this callback is ${actual.trait}", arg.site)
                }
                if (fn.result.mode == Pass.MOVE && program.bindings.cargo != null) {
                    when {
                        e.type is Type.Array -> allocations += OwnershipHint(e.site, "Vec", "接收 Rust 返回的独占元素缓冲区")
                        e.type is Type.Native && e.type.declaration.kind == RustKind.RC ->
                            allocations += OwnershipHint(e.site, "Rc", "显式调用 ${fn.name} 取得共享句柄")
                        fn.result.type == "RustString" ->
                            allocations += OwnershipHint(e.site, "String", "接收 Rust 返回的自有字符串")
                    }
                }
                val result = invocation(e.args, fn.inputs.map { it.mode }, fn.result.from, e.site,
                    program.bindings.cargo?.symbols?.get(fn.name)?.setter == true)
                if (e.index in program.bindings.cargo?.asyncFunctions.orEmpty())
                    edge(setOf(Fault.CANCELLED),e.site,true)
                result
            }
            is Expr.Library -> {
                for ((i,arg) in e.args.withIndex()) if (arg.type.callable &&
                    i !in e.verified?.once.orEmpty()) requireStorable(arg)
                if ((e.type.ephemeral || e.op.startsWith("cmp.") && e.type.callable) && held != null) {
                    // A fused lazy pipeline keeps the source and all captures
                    // borrowed until the terminal operation finishes.
                    for ((i,arg) in e.args.withIndex()) eval(arg,e.modes[i],held)
                    return null
                }
                val result = invocation(e.args, e.modes, e.from, e.site)
                if (e.faults.isNotEmpty()) edge(e.faults, e.site)
                result
            }
            is Expr.Block -> {
                e.prefix.forEach(::statement)
                return eval(e.value, mode, held)
            }
            is Expr.Branch -> {
                eval(e.condition)
                val start = tails
                // Rust materializes a conditional value before borrowing its result.
                eval(e.yes)
                val yes = tails
                tails = start
                eval(e.no)
                tails = (yes + tails).distinct()
                return null
            }
            is Expr.Exit -> { statement(e.action); null }
            is Expr.Store -> { store(e); null }
            is Expr.Add -> { eval(e.left); eval(e.right); null }
            is Expr.Binary -> { eval(e.left); eval(e.right); null }
            is Expr.Not -> { eval(e.value); null }
            is Expr.Print -> { eval(e.value, Pass.READ); null }
            is Expr.Wrap -> { eval(e.value); null }
            is Expr.ArrayOf -> {
                allocations += OwnershipHint(e.site, "Vec", "可索引的元素存储，由容器独占")
                if (region.of(e) != null) e.elements.forEach(::link) else e.elements.forEach { eval(it) }
                null
            }
            is Expr.Compare -> {
                val reads = mutableListOf<Int>()
                for (operand in listOf(e.a, e.b)) {
                    val borrowed = if (operand is Expr.Wrap) operand.value else operand
                    eval(borrowed, Pass.READ, reads)
                }
                end(reads)
                null
            }
            is Expr.New -> {
                allocations += OwnershipHint(e.site, if (region.of(e) != null) "region" else "owned",
                    "构造 ${e.record.name}，" + if (region.of(e) != null) "随区域整体销毁" else "直接存储字段")
                val reads = mutableListOf<Int>()
                if (e.copyOf != null && e.copyOf !is Expr.Read) eval(e.copyOf, Pass.READ, reads)
                e.args.filterNotNull().forEach {
                    if (it.type.hasCallback) requireStorable(it)
                    if (regions.families.link(it.type)) link(it) else eval(it)
                }
                if (e.copyOf is Expr.Read) eval(e.copyOf, Pass.READ)
                for (field in e.record.fields) {
                    if (field.parameter != null && e.args[field.parameter] == null && !field.type.copyable)
                        failure("KRS-COPY", "copy() requires an explicit value for non-Copy field '${field.name}'", e.site)
                }
                end(reads)
                null
            }
        }
        if (origin != null) {
            if (mode == Pass.MOVE && (e is Expr.Call || e is Expr.External || e is Expr.Library))
                failure("KRS-BORROW", "Cannot move a non-Copy value out of a borrowed result", e.site)
            // TEXT is represented by &str. Storing it as an owned literal view
            // or forwarding it to a static sink constrains the caller's lifetime.
            val access = when {
                mode == Pass.COPY && e.type == Type.TEXT -> Pass.STATIC
                mode == Pass.MOVE && region.of(e) != null && (e is Expr.Load || e is Expr.Unwrap) -> Pass.READ
                else -> mode
            }
            if (access == Pass.MOVE && e.type.foreign && region.of(origin.path.root) != null)
                failure("KRS-CYCLE-04", "Cannot transfer a resource out of its region", e.site, origin.path.root.site)
            use(origin, access, e.site, held)
        }
        return origin
    }
}
