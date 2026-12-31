package dev.evilkt.krs.frontend

import dev.evilkt.krs.SourceSpan
import dev.evilkt.krs.Pass
import dev.evilkt.krs.ir.*

/** A composed comparator owns its selector closures. The callback planner
 * checks their captures and repeated-use requirements before Rust emission. */
internal fun comparator(name: String,args: List<Expr>,out: Type,site: SourceSpan): Expr.Library? {
    val compare = name == "compareValuesBy"
    val nullable = name=="nullsFirst" || name=="nullsLast"
    val element=if (nullable) Type.Optional(Type.INT) else Type.INT
    if (compare) {
        if (args.take(2).any { it.type!=Type.INT } || args.size<3) return null
    } else if (out!=Type.Callback(listOf(element,element),Type.INT)) return null
    val callbacks=args.drop(if(compare) 2 else 0)
    if (callbacks.any {
        val ty=it.type as? Type.Callback
        ty==null || ty.inputs.size !in 1..2 || ty.inputs.any { arg -> arg!=Type.INT } ||
            (ty.result!=Type.INT && !(ty.inputs.size==1 && ty.result==Type.Optional(Type.INT)))
    }) return null
    if (compare && (callbacks.first().type as Type.Callback).inputs.size==2) return null
    return Expr.Library("cmp.$name",args,args.map { if (compare && it.type.callable) Pass.MUT else byValue(it.type) },out,site)
}
