package dev.evilkt.krs.ownership

import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*

internal data class Effect(
    val faults: Set<Fault> = emptySet(), val pauses: Boolean = false, val trap: Boolean = false,
) {
    operator fun plus(other: Effect) = Effect(faults + other.faults, pauses || other.pauses, trap || other.trap)
    val fallible get() = faults.isNotEmpty()
}

private fun Place.children(): List<Expr> = when (this) {
    is Place.Local -> emptyList()
    is Place.Member -> listOf(receiver)
    is Place.Element -> listOf(receiver, index)
    is Place.Part -> listOf(pair)
}

private fun Statement.children(): List<Statement> = when (this) {
    is Bind -> listOfNotNull(value)
    is Return -> listOf(value)
    is Loop -> body + condition
    is Jump, is Expr.Literal, is Expr.Read, is Expr.Pause -> emptyList()
    is Expr.Raise -> listOf(message)
    is Expr.Try -> listOfNotNull(body, cleanup) + handlers.map { it.body }
    is Expr.Task -> listOfNotNull(cancelAfter, block)
    is Expr.Call -> arguments
    is Expr.External -> args
    is Expr.Library -> args
    is Expr.Lambda -> this.body
    is Expr.Invoke -> args + callback
    is Expr.Bound -> listOf(receiver)
    is Expr.PairOf -> listOf(first, second)
    is Expr.Add -> listOf(left, right)
    is Expr.Binary -> listOf(left, right)
    is Expr.Compare -> listOf(a, b)
    is Expr.Exit -> listOf(action)
    is Expr.Branch -> listOf(condition, yes, no)
    is Expr.New -> args.filterNotNull() + listOfNotNull(copyOf)
    is Expr.Block -> prefix + value
    is Expr.ArrayOf -> elements
    is Expr.Load -> place.children()
    is Expr.Store -> place.children() + value
    is Expr.Wrap -> listOf(value)
    is Expr.Unwrap -> listOf(value)
    is Expr.Print -> listOf(value)
    is Expr.Not -> listOf(value)
}

/** Monotone summaries for exceptional edges. A catch only handles the protected body.
 * Task boundaries join before returning; cancellation is observed as a false result. */
internal class Effects(val program: Program, val regions: Regions) {
    private val module = program.module
    private val summaries = module.declarations.keys.associateWith { Effect() }.toMutableMap()
    val tasks = mutableMapOf<Expr.Task, Effect>()
    val protectedFunctions = mutableSetOf<SymbolId>()
    val standardFunctions = sortedMapOf<Int,dev.evilkt.krs.stdlib.Verified>()
    var needsExit = false
    var needsAsync = false
    var needsRandom = false
    var needsTime = false
    var needsBinary = false
    var needsPoints = false
    var needsPattern = false
    var needsExceptions = false
    var needsMarker = false
    operator fun get(id: SymbolId) = summaries.getValue(id)

    private fun scan(body: List<Statement>): Effect = body.fold(Effect()) { effect, s -> effect + scan(s) }

    private fun scan(s: Statement): Effect = when (s) {
        is Expr.Call -> get(s.target) + scan(s.arguments)
        is Expr.External -> scan(s.args) + if (s.index in program.bindings?.cargo?.asyncFunctions.orEmpty())
            Effect(setOf(Fault.CANCELLED), true) else Effect()
        is Expr.Library -> scan(s.args) + Effect(s.faults)
        is Expr.Raise -> Effect(s.faults) + scan(s.message)
        is Expr.Pause -> Effect(setOf(Fault.CANCELLED), true)
        is Expr.Try -> {
            val body = scan(s.body)
            val uncaught = body.faults.filterTo(mutableSetOf()) { f -> s.handlers.none { it.kind.accepts(f) } }
            body.copy(faults = uncaught) + scan(s.handlers.map { it.body }) + scan(listOfNotNull(s.cleanup))
        }
        is Expr.Lambda -> Effect()
        is Expr.Task -> {
            val block = scan(s.block.body)
            val output = block.copy(pauses = false,
                faults = if (s.kind.async) block.faults - Fault.CANCELLED else block.faults)
            tasks[s] = output
            output + scan(listOfNotNull(s.cancelAfter))
        }
        else -> {
            val trap = s is Expr.Invoke || s is Expr.Unwrap || s is Expr.Load && s.place is Place.Element ||
                s is Expr.Store && s.place is Place.Element
            scan(s.children()) + Effect(trap = trap)
        }
    }

    init {
        val callers = module.dependencies.groupBy({ it.to }, { it.from })
        val queue = ArrayDeque(summaries.keys)
        val queued = summaries.keys.toMutableSet()
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            queued.remove(id)
            val next = scan(module.bodies.getValue(id))
            if (summaries.put(id, next) != next)
                for (caller in callers[id].orEmpty()) if (queued.add(caller)) queue.addLast(caller)
        }
        for ((id, def) in module.declarations) {
            val f = def.signature
            if ((f.result as? Type.Std)?.shape==Shape.EXCEPTION_OBJECT ||
                f.parameters.any { (it.type as? Type.Std)?.shape==Shape.EXCEPTION_OBJECT }) needsExceptions=true
            if ((f.result as? Type.Std)?.shape==Shape.REGEX ||
                f.parameters.any { (it.type as? Type.Std)?.shape==Shape.REGEX }) needsPattern=true
            if ((f.result as? Type.Std)?.shape==Shape.POINT_CURSOR ||
                f.parameters.any { (it.type as? Type.Std)?.shape==Shape.POINT_CURSOR }) needsPoints=true
            if ((f.result as? Type.Std)?.shape == Shape.RESULT ||
                f.parameters.any { (it.type as? Type.Std)?.shape == Shape.RESULT }) needsExit = true
            fun hasGuard(s: Statement): Boolean = s is Expr.Try ||
                s !is Expr.Lambda && s.children().any(::hasGuard)
            if (module.bodies.getValue(id).any(::hasGuard)) protectedFunctions += id
            val effect = get(id)
            val r = regions.functions.getValue(id)
            if (f.suspending) {
                needsAsync = true
                if (r.input != null || r.output != null || f.result is Type.View || f.parameters.any { it.type.hasCallback })
                    reject("KRS-SUSPEND", "A suspend signature needs owned arguments and a self-contained result", f.site)
                val seen = mutableSetOf<SymbolId>()
                fun recursive(i: SymbolId): Boolean = seen.add(i) && module.dependencies.any {
                    it.from == i && (it.to == id || recursive(it.to))
                }
                if (recursive(id)) reject("KRS-SUSPEND", "Recursive future size cannot be proved finite", f.site)
            }
            if (effect.fallible || f.suspending) {
                if (f.publicName in program.bindings?.cargo?.exports.orEmpty() &&
                    !(f.suspending && program.bindings?.cargo?.inferred == true))
                    reject("KRS-ABI", "Handle failure and complete the task before crossing the Rust facade", f.site)
                if (r.output != null || f.result.hasCallback || f.result is Type.View)
                    reject("KRS-UNWIND", "Cannot combine a fallible or suspend result with an escaping view, region or callback", f.site)
            }
            validate(module.bodies.getValue(id), false, f.result)
        }
    }

    private fun validate(nodes: List<Statement>, guarded: Boolean, output: Type) {
        for (s in nodes) when (s) {
            is Expr.Try -> {
                needsExit = true
                if (output.hasCallback || output is Type.View || regions.families.of(output) != null)
                    reject("KRS-UNWIND", "Protected return needs a directly owned representation", s.site)
                if (scan(s).trap) reject("KRS-UNWIND", "Unchecked indexing, !! or an indirect callback in a protected path needs an exception edge", s.site)
                if (s.cleanup != null && scan(s.cleanup).pauses)
                    reject("KRS-CANCEL", "Cleanup cannot suspend during cancellation", s.cleanup.site, s.site)
                validate(s.children(), true, output)
            }
            is Expr.Literal -> if ((s.type as? Type.Std)?.shape==Shape.REGEX) needsPattern=true
            is Expr.Raise -> needsExit = true
            is Expr.External -> {
                if (s.index in program.bindings?.cargo?.asyncFunctions.orEmpty()) {
                    val native = program.bindings!!.functions[s.index]
                    if (native.inputs.any { it.mode.borrows })
                        reject("KRS-SUSPEND-BORROW","A native future requires owned inputs or a proven static lifetime",s.site)
                }
                validate(s.args,guarded,output)
            }
            is Expr.Library -> {
                if(s.op.startsWith("pattern")||s.op.startsWith("match"))needsPattern=true
                if(s.op=="newException" || s.op=="exceptionOrNull")needsExceptions=true
                if(s.op=="suspendedMarker")needsMarker=true
                if(s.op.startsWith("time."))needsTime=true
                if(s.op.startsWith("binary."))needsBinary=true
                if (s.op in setOf("newCompletion","createSync","completeNow","startSync"))needsExit=true
                if(s.op=="pointIterator" || s.op=="pointSequence")needsPoints=true
                if (s.op == "seed" || s.op=="randomDefault" || s.op.startsWith("member.random.") || s.verified?.code?.let {
                        "__krs_draw" in it || "__krs_seed" in it || "__krs_word" in it
                    } == true) needsRandom = true
                s.verified?.let { standardFunctions[it.ordinal] = it }
                if (s.fault != null || (s.type as? Type.Std)?.shape == Shape.RESULT) needsExit = true
                validate(s.args, guarded, output)
            }
            is Expr.Pause -> needsAsync = true
            is Expr.Task -> {
                needsExit = true
                if (s.kind.async) needsAsync = true
                scan(s)
                validate(listOfNotNull(s.cancelAfter), guarded, output)
                validate(s.block.body, false, Type.UNIT)
                if (s.kind == TaskKind.MIGRATING) {
                    val seen = mutableSetOf<SymbolId>()
                    // Conservative for Drop types and temporaries kept by a suspended child.
                    fun checkState(n: Statement) {
                        if (n is Bind && n.slot.type !is Type.View)
                            requireThread(n.slot.type, false, n.site, s.site)
                        if (n is Expr && n.type !is Type.View && (n.type.foreign || n.type.handle))
                            requireThread(n.type, false, n.site, s.site)
                        if (n is Expr.Call && module.declarations.getValue(n.target).signature.suspending && seen.add(n.target)) {
                            for (p in module.declarations.getValue(n.target).signature.parameters)
                                requireThread(p.type, false, p.site, s.site)
                            module.bodies.getValue(n.target).forEach(::checkState)
                        }
                        if (n !is Expr.Lambda && n !is Expr.Task) n.children().forEach(::checkState)
                    }
                    s.block.body.forEach(::checkState)
                }
            }
            is Expr.Lambda -> {
                if (scan(s.body).fallible) reject("KRS-UNWIND", "A stored or generic callback must handle its exceptions locally", s.site)
                validate(s.body, false, s.signature.result)
            }
            is Expr.Bound -> if (listOfNotNull(s.getter, s.setter).any { get(it).fallible })
                reject("KRS-UNWIND", "A bound accessor cannot propagate exceptions", s.site)
            is Jump -> if (guarded) reject("KRS-UNWIND", "Loop jumps in protected scopes need a cleanup target", s.site)
            else -> validate(s.children(), guarded, output)
        }
    }

    /** No inferred locking. A moved T or &mut T needs Send. A scoped &T needs Sync. */
    fun requireThread(type: Type, shared: Boolean, site: SourceSpan, boundary: SourceSpan) {
        val seen = mutableSetOf<Int>()
        val trait = if (shared) "Sync" else "Send"
        fun check(t: Type) {
            when (t) {
                is Type.Native -> {
                    val native = t.declaration
                    if (native.kind == RustKind.RC || !(if (shared) native.sync else native.send))
                        reject("KRS-${trait.uppercase()}", "Missing $trait evidence for ${native.name}", site, boundary)
                }
                is Type.Object -> if (seen.add(t.id)) program.records[t.id].fields.forEach { check(it.type) }
                is Type.Optional -> check(t.element)
                is Type.Array -> check(t.element)
                is Type.Std -> {
                    if (t.shape in setOf(Shape.COMPLETION,Shape.SYNC_BLOCK))
                        reject("KRS-CONTINUATION","Local resumptions cannot migrate to another thread",site,boundary)
                    if (t.shape==Shape.LOCAL_LAZY)
                        reject("KRS-LAZY-THREAD","A local lazy initializer cannot cross threads",site,boundary)
                    t.args.forEach(::check)
                }
                is Type.View -> if (t.mode != Pass.STATIC)
                    reject("KRS-THREAD-BORROW", "Cannot transfer an unproven view", site, boundary) else check(t.target)
                is Type.Callback, is Type.Property, is Type.PairOf ->
                    reject("KRS-THREAD-CALLBACK", "Cannot prove callback capture isolation or rule out reentry", site, boundary)
                else -> Unit
            }
        }
        check(type)
    }
}
