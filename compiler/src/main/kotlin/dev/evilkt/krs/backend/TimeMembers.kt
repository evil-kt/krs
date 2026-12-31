package dev.evilkt.krs.backend

import dev.evilkt.krs.ir.*

internal fun emitTime(e:Expr.Library,target:String):String{
    val name=e.op.removePrefix("time.")
    val arg=e.args.getOrNull(1)?.type
    val u="__krs_time::UNITS"
    val ns="__krs_time::nanos"
    if(name.startsWith("unit")){
        val scale="$u[${name.drop(4)}]"
        return if(e.args[0].type==Type.Std(Shape.DOUBLE))"$ns(__p0*$scale as f64)" else "(__p0 as i64).saturating_mul($scale)"
    }
    if(name.startsWith("durationparse")||name.startsWith("instantparse")){
        val parsed=if(name.startsWith("duration"))"__krs_time::parse_duration(__p0,${"Iso" in name})" else "__krs_time::parse_instant(__p0)"
        return parsed+if(name.endsWith("OrNull"))"" else ".ok_or(())"
    }
    return when(name){
        "timedText"->"format!(\"TimedValue(value={}, duration={})\",__p0.0,__krs_time::duration(__p0.1,false))"
        "unaryMinus"->"__p0.saturating_neg()"
        "absoluteValue"->"__p0.saturating_abs()"
        "plus"->"__p0.saturating_add(__p1)"
        "minus"->"__p0.saturating_sub(__p1)"
        "times"->if(arg==Type.INT)"__p0.saturating_mul(__p1 as i64)" else "$ns(__p0 as f64*__p1)"
        "div"->if(arg==Type.Std(Shape.DURATION))"__p0 as f64 / __p1 as f64"
            else "$ns(__p0 as f64 / __p1 as f64)"
        "isNegative"->"__p0<0"
        "isPositive"->"__p0>0"
        "isInfinite"->"__p0==i64::MAX || __p0==i64::MIN"
        "isFinite"->"__p0!=i64::MAX && __p0!=i64::MIN"
        "compareTo","instantcompareTo","markcompareTo"->"__p0.cmp(&__p1) as i32"
        "convert"->"__p0*$u[__p1 as usize] as f64/$u[__p2 as usize] as f64"
        "toDouble"->"__p0 as f64 / $u[__p1 as usize] as f64"
        "toLong"->"__p0 / $u[__p1 as usize]"
        "toInt"->"(__p0 / $u[__p1 as usize]).clamp(i32::MIN as i64,i32::MAX as i64) as i32"
        "toString"->if(e.args.size==1)"__krs_time::duration(__p0,false)"
            else """format!("{:.*}{}",__p2.clamp(0,12) as usize,__p0 as f64/$u[__p1 as usize] as f64,__krs_time::NAMES[__p1 as usize])"""
        "toIsoString"->"__krs_time::duration(__p0,true)"
        "components"->{
            val count=(arg as Type.Callback).inputs.size
            val scales=listOf(86400000000000L,3600000000000L,60000000000L,1000000000L,1L).takeLast(count)
            val params=scales.mapIndexed { i,scale ->
                if(i==0)"__p0/${scale}i64" else "((__p0%${scales[i-1]}i64)/${scale}i64) as i32"
            }
            "__p1("+params.joinToString()+")"
        }
        "deprecatedNow"->"Err::<$target,()>(())"
        "now"->"__krs_time::now()"
        "systemClock"->"(std::time::Instant::now(),__krs_time::now())"
        "fromEpochMilliseconds"->"(__p0.div_euclid(1000),(__p0.rem_euclid(1000)*1000000) as i32)"
        "fromEpochSeconds"->"__krs_time::instant(__p0,__p1 as i64)"
        "instantepochSeconds"->"__p0.0"
        "instantnanosecondsOfSecond"->"__p0.1"
        "instanttoEpochMilliseconds"->"__p0.0.saturating_mul(1000).saturating_add(__p0.1 as i64/1000000)"
        "instantplus"->"__krs_time::instant(__p0.0,__p1.saturating_add(__p0.1 as i64))"
        "instantminus"->if(arg==Type.Std(Shape.INSTANT))
            "((__p0.0 as i128-__p1.0 as i128)*1000000000+(__p0.1 as i128-__p1.1 as i128)).clamp(i64::MIN as i128,i64::MAX as i128) as i64"
            else "__krs_time::instant(__p0.0,(__p0.1 as i64).saturating_sub(__p1))"
        "instantequals","markequals"->"__p0==__p1"
        "instanthashCode"->"((__p0.0^(__p0.0>>32)) as i32).wrapping_add(__p0.1.wrapping_mul(51))"
        "instantText"->"__krs_time::format_instant(__p0)"
        "mark"->"__krs_time::ticks()"
        "markelapsedNow"->"(__krs_time::ticks()-__p0) as i64"
        "markhasPassedNow"->"__krs_time::ticks()>=__p0"
        "markhasNotPassedNow"->"__krs_time::ticks()<__p0"
        "markplus"->"__p0+__p1 as i128"
        "markminus"->"(__p0-__p1 as i128) as $target"
        "markhashCode"->"(__p0^(__p0>>32)) as i32"
        "capture"->"*__p0"
        "testElapsed"->"(*__p1).wrapping_sub(__p0)"
        "advance"->"__p0.checked_add(__p1).map(|next|*__p0=next).ok_or(())"
        else->error("Unsupported time member $name")
    }
}
