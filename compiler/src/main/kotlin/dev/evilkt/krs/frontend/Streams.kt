package dev.evilkt.krs.frontend

import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*
import dev.evilkt.krs.stdlib.*

/** Only fused, one-owner streams. Source loans and captures last through
 * the consuming call. An adapter can never duplicate an arbitrary T. */
internal fun streamOp(fq:String,args:List<Expr>,site:SourceSpan,result:()->Type): Expr? {
    val n=fq.substringAfterLast('.')
    val first=args.firstOrNull()?.type
    val receiver=(first as? Type.View)?.target ?: first
    val std=receiver as? Type.Std
    val array=receiver as? Type.Array
    val sequence=std?.shape==Shape.SEQUENCE
    val mutable=Pass.MUT
    val move=Pass.MOVE
    val read=Pass.READ
    fun make(op:String,modes:List<Pass>,out:Type=result(),fail:Fault?=null):Expr {
        if(out is Type.Array || (out as? Type.Std)?.shape==Shape.MAP)
            StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
        return Expr.Library("stream."+op,args,modes,out,site,fault=fail)
    }
    if(fq in setOf("kotlin.collections.Iterable","kotlin.sequences.Sequence") && first is Type.Callback &&
        (first.result as? Type.Std)?.shape==Shape.ITERATOR)
        return make("factory",listOf(move),Type.Std(Shape.SEQUENCE,first.result.args))
    if (fq=="kotlin.sequences.generateSequence") {
        val item=(result() as? Type.Std)?.args?.singleOrNull() ?: return null
        if(item!=Type.INT)return null
        val generator=first is Type.Callback
        val op=if(args.size==1)"generate" else if(generator)"seedWith" else "seed"
        return make(op,args.map{byValue(it.type)})
    }
    val cursorMode=if(first is Type.View)read else move
    if(fq=="kotlin.collections.withDefault" && std?.shape==Shape.MAP && std.args.all{it==Type.INT})
        return make("defaults",listOf(move,move),Type.Std(Shape.DEFAULT_MAP,std.args))
    if(n=="getValue" && std?.shape==Shape.DEFAULT_MAP && args.size==2)
        return make("defaultLookup",listOf(move,Pass.COPY))
    if(sequence && n=="ifEmpty")return make("ifEmpty",listOf(move,move))
    if(sequence && n=="flatten" && (std.args.firstOrNull() as? Type.Std)?.shape==Shape.SEQUENCE)
        return make("flatten",listOf(move))
    if (fq=="kotlin.sequences.asSequence" && std?.shape==Shape.ITERATOR)
        return make("consume",listOf(cursorMode))
    if (fq=="kotlin.sequences.asIterable" && sequence)
        return make("collect",listOf(move))
    if (fq=="kotlin.sequences.orEmpty" && first is Type.Optional &&
        (first.element as? Type.Std)?.shape==Shape.SEQUENCE) return make("orEmpty",listOf(move))
    if (std?.shape==Shape.ITERATOR) {
        if(n=="iterator")return args.first()
        if(n=="withIndex")return make(n,listOf(cursorMode))
        if(n=="forEach")return make(n,listOf(cursorMode,mutable))
    }
    if(std?.shape==Shape.MAP && n=="iterator" && std.args.all{it.copyable}) {
        val ty=Type.Std(Shape.ITERATOR,listOf(Type.PairOf(std.args[0],std.args[1])))
        if(args[0] !is Expr.Read)return make("ownedEntries",listOf(move),ty)
        return Expr.Library("stream.entries",args,listOf(read),Type.View(ty,read),site,from=0)
    }
    if(n=="groupingBy" && (sequence || array!=null || receiver==Type.TEXT || receiver?.ownedText==true)){
        val out=result() as? Type.Std ?: return null
        if(out.shape!=Shape.GROUPING || !out.args.all{it.copyable})return null
        val temporary=args.first() !is Expr.Read && args.first() !is Expr.Load
        return make(n,listOf(if(sequence || temporary && array!=null)move else read,move),out)
    }
    if(std?.shape==Shape.GROUPING && n in setOf("aggregate","aggregateTo","fold","foldTo","eachCount","eachCountTo","reduce","reduceTo")){
        if(std.args.last()!=Type.INT || std.args.first()!=Type.INT && !n.startsWith("eachCount"))return null
        val out=result() as? Type.Std ?: return null
        if(out.shape!=Shape.MAP || out.args.last()!=Type.INT)return null
        return make(n,args.mapIndexed{i,arg->when{
            i==0 || i==1 && n.endsWith("To")->move
            arg.type.callable->mutable
            else->byValue(arg.type)
        }},out)
    }
    if(n.startsWith("flatMap") && (args.lastOrNull()?.type as? Type.Callback)?.result.let{(it as? Type.Std)?.shape==Shape.SEQUENCE} &&
        (sequence || array?.element?.copyable==true || std?.shape==Shape.MAP && std.args.all { it.copyable })){
        val out=result()
        val lazy=(out as? Type.Std)?.shape==Shape.SEQUENCE
        return make(n,args.mapIndexed { i,_ -> when{
            i==0->if(sequence)move else read
            i==args.lastIndex->if(lazy)move else mutable
            else->move
        }},out)
    }
    if(sequence && n.startsWith("filterIsInstance") && std.args.single()==Type.INT){
        val out=result()
        if((out as? Type.Array)?.element!=Type.INT && (out as? Type.Std)?.args!=listOf(Type.INT))return null
        return make(if(n.endsWith("To"))"extend" else "consume",args.map{move},out)
    }
    return null
}
