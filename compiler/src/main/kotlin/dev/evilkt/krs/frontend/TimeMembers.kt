package dev.evilkt.krs.frontend

import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*
import dev.evilkt.krs.stdlib.*

internal val timeUnits=listOf("nanoseconds","microseconds","milliseconds","seconds","minutes","hours","days")
internal fun timeMember(cls:String,n:String,args:List<Expr>,site:SourceSpan,result:()->Type):Expr? {
    val receiver=(args.firstOrNull()?.type as? Type.Std)?.shape
    val duration=Type.Std(Shape.DURATION)
    val instant=Type.Std(Shape.INSTANT)
    val text=Type.Std(Shape.TEXT)
    fun op(name:String,ty:Type,fail:Fault?=null,passes:List<Pass> =args.map{if(it.type.callable)Pass.MUT else if (it.type.ownedText)Pass.READ else byValue(it.type)}):Expr {
        if(ty==text)StandardLibrary.requireCapability(Capability.ALLOC,cls,site)
        return Expr.Library("time.$name",args,passes,ty,site,fault=fail)
    }
    if(cls=="kotlin.time.Duration.Companion"){
        if(n in timeUnits)return op("unit"+timeUnits.indexOf(n),duration)
        when(n) {
            "parse","parseIsoString","parseOrNull","parseIsoStringOrNull" ->return op("duration$n",result(),
                if(n.endsWith("OrNull"))null else Fault.ARGUMENT)
            "ZERO" -> return Expr.Literal(0L,duration,site)
            "INFINITE" -> return Expr.Literal(Long.MAX_VALUE,duration,site)
            "convert" -> return op("convert",result())
        }
    }
    if(cls=="kotlin.time.Instant.Companion")when(n){
        "fromEpochMilliseconds","fromEpochSeconds"->return op(n,instant)
        "parse","parseOrNull"->return op("instant$n",result(),if(n=="parse")Fault.ARGUMENT else null)
        // The deprecated companion function is a throwing stub upstream.
        "now"->return op("deprecatedNow",instant,Fault.NOT_IMPLEMENTED)
    }
    if(cls=="kotlin.time.Clock.System" && n=="now"){
        StandardLibrary.requireCapability(Capability.STD,"Clock.System.now",site)
        return op("now",instant)
    }
    if(receiver==Shape.INSTANT)when(n){
        "epochSeconds","nanosecondsOfSecond","toEpochMilliseconds","hashCode","equals","compareTo","plus","minus" ->
            return op("instant$n",result())
        "toString" -> return op("instantText",text)
    }
    if(receiver==Shape.DURATION)when(n){
        "toString","toIsoString" -> return op(n,text)
        "toComponents" ->return op("components",result())
        "unaryMinus","absoluteValue","plus","minus","times","div","isNegative","isPositive","isInfinite","isFinite",
        "toDouble","toInt","toLong","compareTo" ->return op(n,result())
    }
    if(receiver==Shape.MONOTONIC && n=="markNow"){
        StandardLibrary.requireCapability(Capability.STD,cls,site)
        return op("mark",Type.Std(Shape.MARK),passes=listOf(Pass.READ))
    }
    if(receiver==Shape.MARK)when(n){
        "elapsedNow","hasNotPassedNow","hasPassedNow","compareTo","equals","hashCode","plus","minus"->return op("mark$n",result())
    }
    if(receiver==Shape.TEST_TIME)when(n){
        "markNow"->return op("capture",Type.Std(Shape.TEST_MARK),passes=listOf(Pass.READ))
        "plusAssign"->return op("advance",Type.UNIT,Fault.ARGUMENT,listOf(Pass.MUT,Pass.COPY))
    }
    return null
}
