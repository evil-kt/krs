package dev.evilkt.krs.frontend

import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*
import dev.evilkt.krs.stdlib.*

/** Only reached after K2 resolves the overload. A primitive receiver in
 * another package must never silently select a similarly named operation. */
internal fun member(fq:String,args:List<Expr>,site:SourceSpan,result:()->Type):Expr? {
    val cls=fq.substringBeforeLast('.')
    val name=fq.substringAfterLast('.').removePrefix("<get-").removeSuffix(">")
    val first=args.firstOrNull()?.type ?: return null
    val receiver=(first as? Type.View)?.target ?: first
    val shape=(receiver as? Type.Std)?.shape
    fun op(key:String,ty:Type,passes:List<Pass> = args.map{ byValue(it.type) },fault:Fault?=null):Expr {
        if (ty.ownedText || ty is Type.Array) StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
        return Expr.Library("member.$key",args,passes,ty,site,fault=fault)
    }
    val text=Type.Std(Shape.TEXT)
    if(shape==Shape.CONTEXT)when(name){
        "get"->return op("ctxEmpty",result(),listOf(Pass.READ,Pass.COPY))
        "minusKey"->return op("ctxMinus",receiver,listOf(Pass.COPY,Pass.COPY))
        "fold"->return op("ctxFold",args[1].type,listOf(Pass.READ,byValue(args[1].type),Pass.MUT))
        "hashCode"->return op("ctxHash",Type.INT)
        "toString"->return op("ctxText",text)
    }
    if (shape==Shape.PROJECTION && name=="equals" && args[1].type==receiver)
        return op("dataEquals",Type.BOOL,listOf(Pass.READ,Pass.READ))
    if (shape==Shape.PROJECTION && name=="hashCode")
        return op("projectionHash",Type.INT,listOf(Pass.READ))
    if (shape in listOf(Shape.KTYPE,Shape.TYPE_PARAMETER,Shape.PROJECTION,Shape.KCLASS)){
        val operation=when(shape){
            Shape.KTYPE->when(name){"classifier"->"classifier";"arguments"->"arguments";else->null}
            Shape.KCLASS->when(name){"hashCode"->"classHash";"equals"->"classEquals";else->null}
            Shape.TYPE_PARAMETER->when(name){"name","isReified","variance","upperBounds"->"param$name";else->null}
            else->when(name){"variance","component1"->"variance";"type","component2"->"projectionType";
                "toString"->"projectionText";"copy"->"projectionCopy";else->null}
        }
        if(operation!=null){
            val ty=when(operation){"projectionText"->text;"classifier"->Type.Optional(Type.Std(Shape.KCLASS));else->result()}
            return Expr.Library("reflect.$operation",args,listOf(Pass.READ)+args.drop(1).map{byValue(it.type)},ty,site)
        }
    }
    if(shape==Shape.ITERATOR && name in setOf("next","hasNext"))
        return Expr.Library(name,args,listOf(Pass.READ),if(name=="next")(receiver as Type.Std).args.first() else Type.BOOL,site)
    if(fq=="kotlin.Comparable.compareTo" && args.all{it.type==Type.INT})return op("compare",Type.INT)
    if(shape in enumTypes.values && cls=="kotlin.Enum"){
        if(name=="compareTo")return op("enumCompare",Type.INT)
        if(name=="equals")return op("equals",Type.BOOL)
        if(name=="hashCode")return op("enumHash",Type.INT)
    }
    if(shape==Shape.UUID){
        val output=if(name in listOf("toString","toHexString","toHexDashString"))text else result()
        if(output.ownedText || output is Type.Array)StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
        return Expr.Library("binary.$name",args,args.map { if(it.type.callable)Pass.MUT else byValue(it.type) },output,site)
    }
    if(shape==Shape.BASE64){
        StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
        val write=name.contains("Into") || name=="encodeToAppendable"
        val append=name=="encodeToAppendable"
        val output=if(append)Type.View(args[2].type,Pass.MUT) else if(name=="encode")text else result()
        return Expr.Library("binary.$name",args,args.mapIndexed{i,x->when{
            i==2 && write->Pass.MUT
            x.type.copyable->Pass.COPY
            else->Pass.READ
        }},output,site,if(append)2 else null,if(name=="withPadding")null else Fault.ARGUMENT)
    }
    if(name=="contentHashCode" && receiver is Type.Array && receiver.element==Type.Std(Shape.BYTE))
        return op("byteHash",Type.INT,listOf(Pass.READ))
    if(fq.startsWith("kotlin.time.") || shape==Shape.TEST_TIME)timeMember(cls,name,args,site,result)?.let{return it}
    if(shape==Shape.RANDOM && name in setOf("nextBits","nextInt","nextLong","nextDouble","nextFloat","nextBoolean","nextBytes")){
        val buffer=args.getOrNull(1)
        val dest=name=="nextBytes" && buffer?.type is Type.Array
        val borrow=dest && buffer is Expr.Read
        val modes=args.mapIndexed{i,arg->when{
            i==0 || i==1 && borrow->Pass.MUT
            else->byValue(arg.type)
        }}
        val out=if(borrow)Type.View(buffer!!.type,Pass.MUT) else result()
        if(name=="nextBytes")StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
        return Expr.Library("member.random.$name",args,modes,out,site,if(borrow)1 else null,
            if(args.size>1 && (!dest||args.size>2))Fault.ARGUMENT else null)
    }
    if(shape==Shape.HEX_FORMAT)when(name){
        "upperCase" ->return op("text.hexUpper",Type.BOOL)
        "bytes","number" ->return op("text.hexPart",receiver)
        "byteSeparator","prefix" ->return op("text.hexSeparator",Type.TEXT)
        "toString" ->return op("text.hexDisplay",text)
    }
    if((receiver==Type.TEXT || receiver.ownedText || shape==Shape.BUILDER) &&
        cls in setOf("kotlin.CharSequence","kotlin.String","kotlin.text.StringBuilder","java.lang.StringBuilder",
            "java.lang.AbstractStringBuilder","java.lang.Appendable","kotlin.text.Appendable")){
        val read=Pass.READ; val edit=Pass.MUT; val copy=Pass.COPY
        when(name){
            "toString"->return Expr.Library("snapshot",args,listOf(read),text,site)
            "subSequence","substring"->return Expr.Library("substring",args,listOf(read)+args.drop(1).map{copy},text,site,fault=Fault.INDEX)
            "compareTo","equals"->if(args[1].type==Type.TEXT || args[1].type.ownedText)
                return op(if(name=="equals")"text.stringEquals" else "text.stringCompare",
                    if(name=="equals")Type.BOOL else Type.INT,listOf(read,read))
        }
        if(shape==Shape.BUILDER)when(name){
            "get","charAt"->return Expr.Library("charAt",args,listOf(read,copy),Type.Std(Shape.CHAR),site,fault=Fault.INDEX)
            "trimToSize","ensureCapacity","setLength" ->return op("text.$name",Type.UNIT,listOf(edit)+args.drop(1).map{copy},
                if(name=="setLength")Fault.INDEX else null)
            "reverse"->return Expr.Library("member.text.reverse",args,listOf(edit),Type.View(receiver,edit),site,from=0)
            "capacity"->return op("text.capacity",Type.INT,listOf(read))
            "indexOf","lastIndexOf" ->return op("text.$name",Type.INT,listOf(read,read)+args.drop(2).map{copy})
            "append","insert"-> {
                val value=args[if(name=="append")1 else 2].type
                val safe=name=="append" && args.size==2 && (value in scalarTypes.values || value==Type.TEXT || value.ownedText)
                if(!safe)return Expr.Library("member.text.$name",args,listOf(edit)+args.drop(1).map{ if(it.type.copyable)copy else read },
                    Type.View(receiver,edit),site,from=0,fault=Fault.INDEX)
            }
        }
    }
    if (shape in enumTypes.values && name in setOf("name","ordinal","toString","code")){
        val ty=when(name){"ordinal"->Type.INT;"toString"->text;else->Type.TEXT}
        return Expr.Library("enum.$name",args,listOf(Pass.COPY),ty,site)
    }
    if(shape==Shape.CATEGORY && name=="contains" && args[1].type==Type.Std(Shape.CHAR))
        return Expr.Compare(args.first(),VerifiedLibrary.charCategory(args[1],site),false,site)
    if(shape==Shape.CODE_POINT && name in setOf("toSingleChar","toCharArray","toSurrogatePair","inc","dec",
        "rangeUntil","toString","compareTo","plus","minus")){
        val ty=if(name=="toString")text else result()
        val modes=args.map{if(it.type.callable)Pass.MUT else Pass.COPY}
        return Expr.Library("point.$name",args,modes,ty,site,
            fault=if(name in setOf("toSingleChar","toSurrogatePair","toString"))Fault.ARGUMENT else null)
    }
    if(shape==Shape.IDENTITY)when(name){
        "equals" -> return op("sameAny",Type.BOOL,listOf(Pass.READ,Pass.READ))
        "hashCode" -> return op("hashAny",Type.INT,listOf(Pass.READ))
        "toString" -> return op("textAny",text,listOf(Pass.READ))
    }
    if(shape==Shape.VERSION){
        if(name in setOf("major","minor","patch","hashCode","compareTo"))return op("version.$name",Type.INT)
        if(name in setOf("equals","isAtLeast"))return op("version.$name",Type.BOOL)
        if(name=="toString")return op("version.$name",text)
    }
    if(receiver is Type.PairOf || shape==Shape.TRIPLE){
        val tuple=if(receiver is Type.PairOf)listOf(receiver.first,receiver.second) else (receiver as Type.Std).args
        if(tuple.all{it==Type.INT || it==Type.TEXT || it==Type.Std(Shape.DURATION)}) {
            if(name=="equals" && args[1].type==receiver)
                return op("dataEquals",Type.BOOL,listOf(Pass.READ,Pass.READ))
            if(name=="hashCode")return op("tupleHash",Type.INT,listOf(Pass.READ))
            if(name=="toString" && cls=="kotlin.collections.IndexedValue")return op("indexedText",text,listOf(Pass.READ))
            if(name=="toString" && cls=="kotlin.time.TimedValue") {
                StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
                return Expr.Library("time.timedText",args,listOf(Pass.READ),text,site)
            }
        }
        val i=when(name){"component1","first"->0;"component2","second"->1;"component3","third"->2;else->-1}
        if(i in tuple.indices && tuple[i].copyable)return op("field$i",tuple[i],listOf(Pass.READ))
        if (name=="copy" && args.size==tuple.size+1 && tuple.all{it.copyable})
            return op("tupleCopy",receiver,listOf(Pass.READ)+tuple.map{Pass.COPY})
        if(name=="toString" && tuple.all{it==Type.INT || it==Type.TEXT})return op("tupleText",text,listOf(Pass.READ))
    }
    if(shape in setOf(Shape.RANGE,Shape.OPEN_RANGE,Shape.REVERSED)){
        val elem=(receiver as Type.Std).args.firstOrNull() ?: Type.INT
        when(name){
            "first","start" -> return op("rangeStart",elem)
            "last","endInclusive" -> return op("rangeEnd",elem)
            "endExclusive" -> return if(shape==Shape.OPEN_RANGE)op("rangeEnd",elem) else op("exclusive",elem,fault=Fault.STATE)
            "step" -> if(args.size==1)return op("stride",result())
            "isEmpty" -> return op("rangeEmpty",Type.BOOL)
            "equals" -> if(args[1].type==receiver)return op("rangeEqual",Type.BOOL)
            "hashCode" -> return op("rangeHash",Type.INT)
            "toString" -> return op("rangeString",Type.Std(Shape.TEXT))
            "lessThanOrEquals" -> return op("lessOrEqual",Type.BOOL)
            "contains" -> if(shape==Shape.OPEN_RANGE && args[1].type==elem)return op("openContains",Type.BOOL)
        }
    }
    if (cls.startsWith("kotlin.") && cls.removePrefix("kotlin.") in scalarTypes && receiver in scalarTypes.values) {
        when(name){
            "compareTo" -> if (args.size==2 && args[1].type in scalarTypes.values) return op("compare",Type.INT)
            "equals" -> if (args[1].type in scalarTypes.values || args[1].type==Type.NULL)
                return op("equals",Type.BOOL)
            // The region proof recognizes the canonical Int induction step.
            // Keep the core arithmetic path used by while-loop lowering.
            "inc" -> if(receiver!=Type.INT)return op(name,result())
            "dec","unaryPlus","unaryMinus","inv","not" -> return op(name,result())
            "rangeTo","rangeUntil" -> return op(name,result())
            "mod","floorDiv" -> return op(name,result(),fault=Fault.RUNTIME)
            "toChar","toByte","toShort" -> if (receiver in listOf(Type.Std(Shape.FLOAT),Type.Std(Shape.DOUBLE)))
                return op("narrowFloat",result())
            "hashCode" -> return Expr.Library("hash",args,listOf(Pass.READ),Type.INT,site)
            "toString" -> return op("formatScalar",Type.Std(Shape.TEXT))
        }
    }
    if (shape in setOf(Shape.ENUM_ATOMIC,Shape.ENUM_ATOMIC_ARRAY,Shape.ATOMIC,Shape.ATOMIC_ARRAY)) {
        val cell=receiver as Type.Std
        val indexed=shape in setOf(Shape.ENUM_ATOMIC_ARRAY,Shape.ATOMIC_ARRAY)
        if (name=="size" && indexed)return op("size",Type.INT,listOf(Pass.READ))
        if (name=="toString")return op("atomicText",Type.Std(Shape.TEXT),listOf(Pass.READ))
        val n=name.removeSuffix("At")
        if(n in setOf("load","store","exchange","compareAndSet","compareAndExchange","fetchAndAdd","addAndFetch")){
            val out=when(n){"store"->Type.UNIT;"compareAndSet"->Type.BOOL;else->cell.args[0]}
            if(cell.args[0] is Type.Optional)return null
            return op("atomic.$n",out,listOf(Pass.READ)+args.drop(1).map{Pass.COPY},if(indexed)Fault.INDEX else null)
        }
    }
    if(shape==Shape.LIST_CURSOR) {
        val elem=(receiver as Type.Std).args[0]
        if(name in setOf("set","add","remove") && first is Type.View && first.mode==Pass.MUT)
            return op("cursor.$name",Type.UNIT,listOf(Pass.MUT)+args.drop(1).map { Pass.COPY },
                if(name=="add")null else Fault.STATE)
        if(name in setOf("next","previous","hasNext","hasPrevious","nextIndex","previousIndex"))
            return op("cursor.$name",if(name=="next"||name=="previous")elem else result(),listOf(Pass.READ),
                if(name=="next"||name=="previous")Fault.NO_ELEMENT else null)
    }
    if (name=="containsAll" && receiver is Type.Array &&
        cls in setOf("kotlin.UByteArray","kotlin.UShortArray","kotlin.UIntArray","kotlin.ULongArray"))
        return op("containsAll",Type.BOOL,listOf(Pass.READ,Pass.READ))
    if(!cls.startsWith("kotlin.collections.") && !cls.startsWith("java.util."))return null
    if(cls.substringAfterLast('.') in abstractContainers){
        val group=when(shape){Shape.SET->"Set";Shape.MAP->"Map";else->"List"}
        if(name=="equals" && args[1].type==receiver)return op("equal$group",Type.BOOL,listOf(Pass.READ,Pass.READ))
        if(name=="hashCode")return op("hash$group",Type.INT,listOf(Pass.READ))
        if(name=="toString")return op("show$group",text,listOf(Pass.READ))
    }
    val read=Pass.READ;val edit=Pass.MUT;val copy=Pass.COPY
    if (shape==Shape.MAP){
        val types=(receiver as Type.Std).args
        if(types.all{it.copyable})when(name){
            "containsValue"->return op("containsValue",Type.BOOL,listOf(read,copy))
            "putAll"->return op("putAll",Type.UNIT,listOf(edit,read))
            "clear"->return op("clear",Type.UNIT,listOf(edit))
            "entries"->return op("copy",Type.Std(Shape.SET,listOf(Type.PairOf(types[0],types[1]))),listOf(read))
        }
    }
    if(receiver !is Type.Array && shape!=Shape.SET)return null
    val elem=if(receiver is Type.Array) receiver.element else (receiver as Type.Std).args.single()
    if(!elem.copyable)return null
    when(name){
        "containsAll"->return op("containsAll",Type.BOOL,listOf(read,read))
        "addAll"->return if(args.size==3)op("splice",Type.BOOL,listOf(edit,copy,read),Fault.INDEX)
            else op(if(shape==Shape.SET)"insertAll" else "addAll",Type.BOOL,listOf(edit,read))
        "removeAll","retainAll"->if(args[1].type is Type.Array || (args[1].type as? Type.Std)?.shape==Shape.SET)
            return op(name,Type.BOOL,listOf(edit,read))
        "remove"->return op("removeValue",Type.BOOL,listOf(edit,copy))
        "toArray"->if(args.size<=1 || args[1].type==Type.Array(elem))
            return op("copy",Type.Array(elem),listOf(read)+args.drop(1).map{read})
    }
    if(receiver !is Type.Array || !receiver.list)return null
    if ((name=="listIterator" || name=="iterator") && cls=="kotlin.collections.MutableList" && args[0] is Expr.Read)
        return Expr.Library("member.listIterator",args,listOf(edit)+args.drop(1).map{copy},
            Type.View(Type.Std(Shape.LIST_CURSOR,listOf(elem)),edit),site,from=0,fault=Fault.INDEX)
    when(name){
        "get"->return op("get",elem,listOf(read,copy),Fault.INDEX)
        "set"->return op("set",elem,listOf(edit,copy,copy),Fault.INDEX)
        "add"->if(args.size==3)return op("insert",Type.UNIT,listOf(edit,copy,copy),Fault.INDEX)
        "trimToSize"->return op("trim",Type.UNIT,listOf(edit))
        "ensureCapacity"->return op("reserve",Type.UNIT,listOf(edit,copy))
        "listIterator"->return Expr.Library("member.listIterator",args,listOf(read)+args.drop(1).map{copy},
            Type.View(Type.Std(Shape.LIST_CURSOR,listOf(elem)),read),site,from=0,fault=Fault.INDEX)
        "subList"->return Expr.Library("member.slice",args,listOf(read,copy,copy),Type.View(receiver,read),site,from=0,fault=Fault.INDEX)
        "addFirst","addLast"->return op(name,Type.UNIT,listOf(edit,copy))
        "removeFirst","removeLast"->return op(name,elem,listOf(edit),Fault.NO_ELEMENT)
        "removeFirstOrNull","removeLastOrNull"->return op(name,Type.Optional(elem),listOf(edit))
    }
    return null
}
