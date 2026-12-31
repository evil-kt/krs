package dev.evilkt.krs.backend

import dev.evilkt.krs.ir.Expr
import dev.evilkt.krs.ir.Type

internal fun comparison(e: Expr.Library): String {
    val name=e.op.removePrefix("cmp.")
    fun compare(i: Int, reverse: Boolean=false): String {
        val (a,b)=if (reverse) "b" to "a" else "a" to "b"
        val fn=e.args[i].type as Type.Callback
        return if (fn.inputs.size==2) "__p$i($a,$b)"
        else "__p$i($a).cmp(&__p$i($b)) as i32"
    }
    fun keyed(i: Int): String {
        val reverse=name.endsWith("Descending")
        if (e.args.size==i+1) return compare(i,reverse)
        val (a,b)=if (reverse) "b" to "a" else "a" to "b"
        return "__p$i(__p${i+1}($a),__p${i+1}($b))"
    }
    val expr=when(name) {
        "naturalOrder" -> "a.cmp(&b) as i32"
        "reverseOrder" -> "b.cmp(&a) as i32"
        "reversed" -> compare(0,true)
        "nullsFirst","nullsLast" -> {
            val first=if (name=="nullsFirst") -1 else 1
            val order=if (e.args.isEmpty()) "a.cmp(&b) as i32" else compare(0)
            return "move |a:Option<i32>,b:Option<i32>| match (a,b) { (None,None)=>0, (Some(a),Some(b))=>$order,"+
                "(None,_)=>$first, (_,None)=>${-first} }"
        }
        "then","thenComparator","thenDescending","thenBy","thenByDescending" ->
            "let sign=${compare(0)}; if sign==0 { ${keyed(1)} } else { sign }"
        else -> {
            val offset=if (name=="compareValuesBy") 2 else 0
            if ((e.args[offset].type as Type.Callback).inputs.size==2) keyed(offset)
            else (offset until e.args.size).reversed().fold("0i32") { rest,i ->
                "let sign=${compare(i,name.endsWith("Descending"))}; if sign==0 { $rest } else { sign }"
            }
        }
    }
    return if (name=="compareValuesBy") "let (a,b)=(__p0,__p1); $expr"
        else "move |a:i32,b:i32| { $expr }"
}
