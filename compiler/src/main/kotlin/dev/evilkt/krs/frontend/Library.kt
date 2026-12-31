package dev.evilkt.krs.frontend

import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*
import dev.evilkt.krs.stdlib.*

internal fun byValue(t: Type) = if (t.copyable) Pass.COPY else Pass.MOVE

internal fun appendText(args: List<Expr>,line:Boolean,site:SourceSpan):Expr {
    for (arg in args.drop(1)) {
        val t=(arg.type as? Type.Optional)?.element ?: arg.type
        if (t !in scalarTypes.values && t!=Type.TEXT && !t.ownedText && t!=Type.NULL && t!=Type.PairOf(Type.INT,Type.INT))
            throw Rejection(Diagnostic(Stage.CONTRACT,"KRS-LIBRARY","No static display implementation for $t",site))
    }
    return Expr.Library(if(line)"textLine" else "textAppend",args,
        listOf(Pass.MUT)+args.drop(1).map { if(it.type.copyable)Pass.COPY else Pass.READ },
        Type.View(args[0].type,Pass.MUT),site,from=0)
}

/** K2 has already selected the declaration. Operations bind modes before CFG construction. */
internal fun libraryCall(
    fq: String, args: List<Expr>, site: SourceSpan, result: () -> Type,
): Expr? {
    if (!fq.startsWith("kotlin.") && !fq.startsWith("java.lang.") && !fq.startsWith("java.util.") &&
        !fq.startsWith("java.nio.charset.") && !fq.startsWith("krs.platform.") && !fq.startsWith("rust.Rust")) return null
    val name = fq.substringAfterLast('.').removePrefix("<get-").removeSuffix(">")
    val input = args.firstOrNull()?.type
    val receiver = (input as? Type.View)?.target ?: input
    val shape = (receiver as? Type.Std)?.shape
    val int = Type.INT
    val string = Type.Std(Shape.TEXT)
    val bool = Type.BOOL
    fun reject(message: String): Nothing = throw Rejection(Diagnostic(Stage.OWNERSHIP, "KRS-LIBRARY", message, site))
    fun op(id: String, type: Type, first: Pass? = Pass.READ, from: Int? = null, fault: Fault? = null): Expr {
        if (type.ownedText || type is Type.Array || (type as? Type.Std)?.shape in setOf(Shape.MAP, Shape.SET, Shape.BUILDER))
            StandardLibrary.requireCapability(Capability.ALLOC, fq, site)
        return Expr.Library(id, args, args.mapIndexed { i, a ->
            if (i == 0 && first != null) first else byValue(a.type)
        }, type, site, from, fault)
    }
    if (fq.startsWith("krs.platform.") || fq == "kotlin.io.readln" || fq == "kotlin.io.readlnOrNull") {
        StandardLibrary.requireCapability(Capability.STD, fq, site)
        if (shape == Shape.FILE) return when(name) {
            "readText" -> op("readAll",string,Pass.MUT,fault=Fault.RUNTIME)
            "close" -> op("close",Type.UNIT,Pass.MOVE)
            else -> null
        }
        return when (name) {
            "openText" -> op("openText",Type.Std(Shape.FILE),fault=Fault.RUNTIME)
            "readText", "readln" -> op(name, string, fault = Fault.RUNTIME)
            "readlnOrNull" -> op(name, Type.Optional(string), fault=Fault.RUNTIME)
            "writeText" -> op(name, Type.UNIT, fault = Fault.RUNTIME)
            "epochMillis", "monotonicNanos" -> op(name, Type.LONG)
            "randomInt" -> op(name, int, Pass.COPY, fault = Fault.ARGUMENT)
            "environment", "joinPath" -> op(name, string, fault = Fault.RUNTIME)
            else -> null
        }
    }
    streamOp(fq,args,site,result)?.let { return it }
    if(shape==Shape.EXCEPTION_OBJECT){
        StandardLibrary.requireCapability(Capability.STD,fq,site)
        return when(name) {
            "addSuppressed" -> if(args[1].type==receiver)op("addSuppressed",Type.UNIT,Pass.MUT) else null
            "suppressedExceptions" -> op("suppressed",Type.View(Type.Array(receiver,true),Pass.READ),Pass.READ,0)
            "message" -> op("exceptionMessage",Type.Optional(Type.TEXT))
            "cause" -> op("exceptionCause",Type.Optional(Type.Std(Shape.EXCEPTION_OBJECT)),Pass.MOVE)
            "printStackTrace" -> op("printTrace",Type.UNIT)
            "stackTraceToString" -> op("traceText",string)
            else -> null
        }
    }
    if (shape==Shape.MONOTONIC && name=="asClock") {
        StandardLibrary.requireCapability(Capability.STD,fq,site)
        return op("makeClock",Type.Std(Shape.CLOCK))
    }
    if(shape==Shape.CLOCK && name=="now")return op("clockNow",Type.Std(Shape.INSTANT))
    if(shape==Shape.TIME_UNIT && name=="name")return op("unitName",Type.TEXT,Pass.COPY)
    if(shape==Shape.LOCAL_LAZY)return when(name){
        "value"->op("forceLazy",Type.INT,Pass.MUT)
        "isInitialized"->op("isInitialized",Type.BOOL)
        else->null
    }
    if(shape==Shape.REGEX) when(name){
        "replace","replaceFirst","split","splitToSequence" -> return libraryCall("kotlin.text."+name,
            listOf(args[1],args[0])+args.drop(2),site,result)
        "matchEntire","matchAt","matchesAt","findAll" -> {
            val operation=mapOf("matchEntire" to "Entire","matchAt" to "At","matchesAt" to "HasAt","findAll" to "All").getValue(name)
            return Expr.Library("pattern"+operation,args,listOf(Pass.READ,Pass.READ)+args.drop(2).map{Pass.COPY},result(),site,fault=Fault.INDEX)
        }
        "pattern"->return op("patternSource",Type.TEXT)
        "options"->return op("patternOptions",result())
    }
    if (shape==Shape.REGEX && name in listOf("containsMatchIn","matches","find")){
        StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
        return when(name){
            "find"->Expr.Library("patternFind",args,listOf(Pass.READ,Pass.READ,Pass.COPY),result(),site,fault=Fault.INDEX)
            "matches"->op("patternFull",bool)
            else->op("patternSome",bool)
        }
    }
    if(shape==Shape.MATCH)when(name){
        "range"->return op("matchRange",Type.Std(Shape.RANGE))
        "size"->return op("matchCount",Type.INT)
        "next"->return op("matchNext",Type.Optional(Type.Std(Shape.MATCH)),Pass.MOVE)
        "groupValues"->return op("matchValues",Type.Array(string,true))
        "destructured"->return op("matchGroups",Type.View(receiver,Pass.READ),Pass.READ,0)
        "toList"->return op("matchDestructured",Type.Array(string,true))
        "value"->return op("matchText",string)
        "groups"->return op("matchGroups",Type.View(receiver,Pass.READ),Pass.READ,0)
        "get"->if(args[1].type==Type.TEXT)return op("matchName",result(),fault=Fault.ARGUMENT)
            else if(args[1].type==Type.INT)return op("matchIndex",result(),fault=Fault.INDEX)
    }
    if ((receiver==Type.TEXT || receiver?.ownedText==true) && args.getOrNull(1)?.type==Type.Std(Shape.REGEX)){
        StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
        val both=listOf(Pass.READ,Pass.READ)
        when(name){
            "contains","matches" ->return Expr.Library("pattern"+name,args,both,bool,site)
            "replace","replaceFirst" -> {
                val transform=args.last().type.callable
                if(!transform){
                    val replacement=(args.last() as? Expr.Literal)?.value as? String
                    if(replacement==null || '$' in replacement || '\\' in replacement)
                        throw Rejection(Diagnostic(Stage.CONTRACT,"KRS-REGEX","Use a literal replacement without group references",site))
                }
                return Expr.Library(if(transform)"patternTransform" else "pattern"+name,args,
                    both+if(transform)Pass.MUT else Pass.READ,string,site)
            }
            "split","splitToSequence" ->return Expr.Library("pattern"+name,args,both+Pass.COPY,
                result().withOwnedStrings(),site,fault=Fault.ARGUMENT)
        }
    }
    if (fq.startsWith("kotlin.text.unicode.") && name in setOf("codePointIterator","asCodePointSequence")){
        StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
        return op(if(name=="codePointIterator")"pointIterator" else "pointSequence",result(),
            if(receiver is Type.Array)Pass.MOVE else Pass.READ,fault=Fault.INDEX)
    }
    if(shape==Shape.POINT_CURSOR)return when(name){
        "hasNext" -> op("pointHasNext",bool)
        "hasPrevious" -> op("pointHasPrevious",bool)
        "next","previous" -> op(if(name=="next")"pointNext" else "pointPrevious",Type.Std(Shape.CODE_POINT),Pass.MUT,fault=Fault.NO_ELEMENT)
        "nextIndex","previousIndex" -> op(if(name=="nextIndex")"pointNextIndex" else "pointPreviousIndex",Type.INT)
        "advanceByCodePoints" -> op("pointAdvance",Type.UNIT,Pass.MUT,fault=Fault.INDEX)
        else -> null
    }
    if (shape==Shape.BUILDER && name=="appendCodePoint" && args[1].type==Type.Std(Shape.CODE_POINT))
        return op("appendPoint",Type.View(receiver,Pass.MUT),Pass.MUT,0,Fault.ARGUMENT)
    if (shape == Shape.ATOMIC || shape == Shape.ATOMIC_ARRAY) {
        val element = (receiver as Type.Std).args.single()
        return when (name) {
            "load" -> op("atomicLoad",element)
            "store" -> op("atomicStore",Type.UNIT)
            "loadAt" -> op("atomicLoadAt",element,fault=Fault.INDEX)
            "storeAt" -> op("atomicStoreAt",Type.UNIT,fault=Fault.INDEX)
            else -> null
        }
    }
    if(shape==Shape.ENUM_ATOMIC || shape==Shape.ENUM_ATOMIC_ARRAY){
        val elem=(receiver as Type.Std).args.single()
        if(shape==Shape.ENUM_ATOMIC_ARRAY && name=="loadAt")
            return op(if(elem is Type.Optional)"nullableAtomicLoad" else "atomicLoadAt",elem,fault=Fault.INDEX)
        if(shape==Shape.ENUM_ATOMIC && name=="load")return op("atomicLoad",elem)
        val array=shape==Shape.ENUM_ATOMIC_ARRAY
        val operation=if(array)name.removeSuffix("At") else name
        if(elem==Type.Std(Shape.TIME_UNIT) && operation in setOf("fetchAndUpdate","updateAndFetch","update") &&
            args.last().type==Type.Callback(listOf(elem),elem))
            return Expr.Library("atomicEnum.$operation",args,
                if(array)listOf(Pass.READ,Pass.COPY,Pass.MUT) else listOf(Pass.READ,Pass.MUT),
                if(operation=="update") Type.UNIT else elem,site,fault=if(array)Fault.INDEX else null)
        reject("No identity-preserving atomic contract for $fq")
    }
    if (shape==Shape.CODE_POINT) when (name) {
        "code" -> return op("rawScalar",Type.INT,Pass.COPY)
        "size" -> return op("pointSize",Type.INT,Pass.COPY)
        "isBasic" -> return op("pointBasic",bool,Pass.COPY)
        "isSupplementary" -> return op("pointSupplementary",bool,Pass.COPY)
        "rangeTo" -> return op("range",result(),Pass.COPY)
    }
    if (shape==Shape.KTYPE && name=="isMarkedNullable") return op("typeNullable",bool,Pass.COPY)
    if (shape==Shape.KCLASS && name in setOf("simpleName","qualifiedName"))
        return op(name,Type.Optional(Type.TEXT),Pass.COPY)
    if (shape==Shape.TRIPLE && name=="toList" && (receiver as Type.Std).args.distinct().size==1)
        return op("tripleList",result(),Pass.MOVE)
    if (receiver is Type.Optional && receiver.element in setOf(Type.INT,Type.TEXT)) {
        if (fq=="kotlin.toString") return op("optionalFormat",string,Pass.COPY)
        if (fq=="kotlin.hashCode" && receiver.element==Type.INT) return op("optionalHash",int,Pass.COPY)
        if (fq=="kotlin.plus" && receiver.element==Type.TEXT && args[1].type==Type.TEXT)
            return op("optionalConcat",string,Pass.COPY)
    }
    if (shape==Shape.CATEGORY && name=="value") return op("rawScalar",Type.INT,Pass.COPY)
    if (shape==Shape.DURATION && name.startsWith("inWhole") && name.removePrefix("inWhole") in
        listOf("Nanoseconds","Microseconds","Milliseconds","Seconds","Minutes","Hours","Days"))
        return op(name,Type.LONG,Pass.COPY)
    if (fq == "kotlin.math.sqrt" && args.size == 1) return op("sqrt", Type.Std(Shape.DOUBLE), Pass.COPY)
    if (fq == "kotlin.collections.mapCapacity") return op("mapCapacity",int,Pass.COPY)
    if (fq == "kotlin.collections.collectionSizeOrDefault" && receiver is Type.Array)
        return op("size",int)
    if (fq in setOf("kotlin.collections.checkCountOverflow","kotlin.collections.checkIndexOverflow"))
        return op("checkSize",int,Pass.COPY,fault=Fault.RUNTIME)
    if (fq in setOf("kotlin.comparisons.minOf","kotlin.comparisons.maxOf") &&
        args.size == 2 && args.all { it.type == int }) return op(if (name=="minOf") "coerceAtMost" else "coerceAtLeast",int,Pass.COPY)
    if (fq == "kotlin.comparisons.compareValues" && args.all { it.type==Type.Optional(int) })
        return op("compare",int,Pass.COPY)
    if (shape == Shape.CONTEXT && name == "plus" && args.all { it.type == Type.Std(Shape.CONTEXT) })
        return op("emptyContext", Type.Std(Shape.CONTEXT),Pass.COPY)
    if (name=="hashCode" && args.size==1 && (receiver in listOf(Type.INT,Type.LONG,Type.BOOL,Type.TEXT) ||
        shape in setOf(Shape.BYTE,Shape.DOUBLE,Shape.CHAR,Shape.TEXT))) return op("hash",int)
    if (name == "iterator" && args.size == 1) {
        val elem = when {
            receiver is Type.Array -> receiver.element
            shape == Shape.RANGE || shape == Shape.REVERSED -> (receiver as Type.Std).args.firstOrNull() ?: int
            receiver == Type.TEXT || shape == Shape.TEXT -> Type.Std(Shape.CHAR)
            shape in setOf(Shape.SET,Shape.SEQUENCE) -> (receiver as Type.Std).args.first()
            else -> return null
        }
        val ty = Type.Std(Shape.ITERATOR,listOf(elem))
        if (shape == Shape.RANGE) return op("rangeIterator",ty,Pass.COPY)
        if (shape == Shape.REVERSED) return op("reverseIterator",ty,Pass.COPY)
        if (receiver==Type.TEXT) return op("textIterator",ty,Pass.COPY)
        if (shape==Shape.TEXT) return op("textIterator", Type.View(ty,Pass.READ),Pass.READ,0)
        if (args[0] !is Expr.Read) return op("ownedIterator",ty,Pass.MOVE)
        return op("iterator",Type.View(ty,Pass.READ),Pass.READ,0)
    }
    if (shape==Shape.ITERATOR) when(name) {
        "hasNext" -> return op("hasNext",bool)
        "next","nextInt","nextLong","nextChar","nextShort","nextByte","nextFloat","nextDouble","nextBoolean" -> {
            val elem = receiver.args.first()
            return if (input is Type.View && !elem.copyable) op("next",Type.View(elem,Pass.READ),Pass.READ,0)
                else op("next",elem)
        }
    }
    if (fq=="kotlin.random.Random" && args.size==1 && receiver in listOf(Type.INT,Type.LONG))
        return op("seed",Type.Std(Shape.RANDOM),Pass.COPY)
    if (name == "rangeTo" && receiver in scalarTypes.values && args[1].type==receiver)
        return op("range", result(), Pass.COPY)
    if (name in setOf("until","rangeUntil") && receiver == int && args[1].type==int) return op("until",Type.Std(Shape.RANGE),Pass.COPY)
    if (name == "downTo" && receiver == int && args[1].type==int) return op("downTo",Type.Std(Shape.REVERSED),Pass.COPY)
    if (shape==Shape.RANGE && name=="reversed") return op("reverseRange",(receiver as Type.Std).copy(shape=Shape.REVERSED),Pass.COPY)
    if (shape==Shape.RANGE && name=="isEmpty") return op("emptyRange",bool,Pass.COPY)
    if (shape == Shape.RANGE && name == "contains") {
        val item = args[1].type
        if (item == Type.NULL) return op("rangeNull",bool,Pass.COPY)
        if (item is Type.Optional) {
            val element = (receiver as Type.Std).args.firstOrNull() ?: Type.INT
            if (item.element != element) reject("Cannot test an optional element of a different range type")
            return op("rangeOptional",bool,Pass.COPY)
        }
        return op("rangeContains", bool, Pass.COPY)
    }
    if (shape == Shape.RANGE && name in setOf("first","last","start","endInclusive"))
        return op(if (name=="first" || name=="start") "rangefirst" else "rangelast", int, Pass.COPY)
    if (name == "coerceIn" && receiver in listOf(int, Type.LONG) && args.size == 3)
        return op("clamp", receiver!!, Pass.COPY, fault = Fault.ARGUMENT)
    if (name in setOf("toInt","toLong","toByte","toDouble","toFloat","toChar","code","toShort","toUInt","toULong","toUByte","toUShort") &&
        receiver in scalarTypes.values)
        return op("cast", result(), Pass.COPY)
    if (receiver in scalarTypes.values) {
        if (name in listOf("coerceAtLeast","coerceAtMost") && args.size == 2 && args[1].type==receiver)
            return op(name,receiver!!,Pass.COPY)
        if (name in setOf("isNaN","isInfinite","isFinite") && shape in setOf(Shape.FLOAT,Shape.DOUBLE))
            return op(name,Type.BOOL,Pass.COPY)
        if (name in setOf("plus","minus","times","div","rem","xor","and","or","shl","shr","ushr") &&
            args.size==2 && args[1].type in scalarTypes.values && result() in scalarTypes.values) {
            if (name !in setOf("plus","minus","times") || receiver !in listOf(Type.INT,Type.LONG) || args[1].type!=receiver)
                return op("number.$name",result(),Pass.COPY)
        }
        if (fq in setOf("kotlin.comparisons.minOf","kotlin.comparisons.maxOf","kotlin.math.min","kotlin.math.max") &&
            args.size==2 && args[1].type==receiver && receiver in listOf(Type.Std(Shape.FLOAT), Type.Std(Shape.DOUBLE)))
            return op(if (name.startsWith("min")) "minFloat" else "maxFloat",receiver!!,Pass.COPY)
    }
    if (receiver is Type.Array || receiver == Type.TEXT || shape == Shape.TEXT) {
        if (name=="lastIndex") return op("lastIndex",int)
        if (name=="indices") return op("indices",Type.Std(Shape.RANGE))
    }
    if (receiver == Type.TEXT || receiver?.ownedText == true || (receiver as? Type.View)?.target == Type.TEXT ||
        (receiver as? Type.Native)?.declaration?.name == "RustString") {
        when (name) {
            "length" -> return op("length", int)
            "get" -> return op("charAt", Type.Std(Shape.CHAR), fault = Fault.INDEX)
            "isEmpty", "isNotEmpty" -> return op(name, bool)
            "substring" -> if (args.size in 2..3) return op("substring", string, fault = Fault.RUNTIME)
            "trim", "uppercase", "lowercase" -> if (args.size == 1) return op(name, string)
            "toInt" -> return op("parseInt", int, fault = Fault.ARGUMENT)
            "toIntOrNull" -> return op("parseMaybe", Type.Optional(int))
            "encodeToByteArray" -> if (args.size == 1) return op("encode", Type.Array(Type.Std(Shape.BYTE)))
            "plus" -> return op("concat", string)
        }
    }
    if (shape == Shape.BUILDER) when (name) {
        "appendLine" -> return appendText(args,true,site)
        "appendRange" -> if (args.size==4 && (args[1].type==Type.TEXT || args[1].type.ownedText))
            return Expr.Library("textRange",args,listOf(Pass.MUT,Pass.READ,Pass.COPY,Pass.COPY),Type.View(receiver,Pass.MUT),
                site,from=0,fault=Fault.INDEX)
        "toCharArray" -> if (args.size==5 && args[1].type==Type.Array(Type.Std(Shape.CHAR)))
            return Expr.Library("textCopy",args,listOf(Pass.READ,Pass.MUT,Pass.COPY,Pass.COPY,Pass.COPY),Type.UNIT,
                site,fault=Fault.INDEX)
        "append" -> {
            if (args.size != 2) reject("Unsupported append overload")
            return op("append", Type.View(receiver, Pass.MUT), Pass.MUT, 0)
        }
        "length" -> return op("length", int)
        "toString" -> return op("snapshot", string)
    }
    if (name=="replaceFirstChar" && args.size==2 && (args[1].type as? Type.Callback)?.result==Type.TEXT)
        return op("replaceHead",string)
    if (shape == Shape.BOX && name == "unbox") return op("unbox",result(),Pass.MOVE)
    if (shape == Shape.NATIVE_RESULT) return when(name) {
        "isOk" -> op("isSuccess",bool)
        "unwrapOr" -> op("default",result(),Pass.MOVE)
        "errorOr" -> op("errorOr",result(),Pass.MOVE)
        "intoResult" -> {
            if (args.last().type != Type.TEXT) reject("Error conversion requires a static message")
            Expr.Library("intoResult",args,listOf(Pass.MOVE,Pass.STATIC),result(),site)
        }
        else -> null
    }
    if (shape==Shape.HASH_MAP) return when(name) {
        "get" -> if (result().copyable) op("nativeGet",result()) else reject("Map lookup needs a Copy value")
        "insert" -> op("nativePut",result(),Pass.MUT)
        else -> null
    }
    if (shape == Shape.RESULT) {
        val value = receiver.args.single()
        return when (name) {
            "exceptionOrNull" -> op("exceptionOrNull",Type.Optional(Type.Std(Shape.EXCEPTION_OBJECT)),Pass.MOVE)
            "toString" -> if(value==int) op("resultText",string) else null
            "isSuccess", "isFailure" -> op(name, bool)
            "getOrThrow" -> op("unwrapResult", value, Pass.MOVE, fault = Fault.THROWABLE)
            "getOrNull" -> op("ok", Type.Optional(value), Pass.MOVE)
            "getOrDefault" -> op("default", value, Pass.MOVE)
            else -> null
        }
    }
    if (shape in setOf(Shape.MAP, Shape.SET)) {
        val key = (receiver as Type.Std).args.first()
        val value = receiver.args.last()
        when (name) {
            "size" -> return op("size", int)
            "isEmpty","isNotEmpty" -> return op(name, bool)
            "contains", "containsKey" -> return op("contains", bool)
            "get" -> {
                if (!value.copyable) reject("Use getValue to borrow a non-Copy entry")
                return op("lookup", Type.Optional(value))
            }
            "getValue" -> return if (value.copyable) op("lookupValue", value, fault = Fault.RUNTIME)
                else op("lookupRef", Type.View(value,Pass.READ), Pass.READ,0,Fault.RUNTIME)
            "set","put" -> return op(name, if (name=="set") Type.UNIT else Type.Optional(value), Pass.MUT)
            "remove" -> return op("removeKey", if (shape==Shape.SET) bool else Type.Optional(value), Pass.MUT)
            "add" -> return op("insertKey", bool, Pass.MUT)
            "keys" -> if (key.copyable) return op("keys", Type.Std(Shape.SET,listOf(key)))
            "values" -> if (value.copyable) return op("values", Type.Array(value,true))
        }
    }
    if (receiver is Type.Array || shape == Shape.SEQUENCE || shape == Shape.SET) {
        val elem = if (receiver is Type.Array) receiver.element else (receiver as Type.Std).args.single()
        val sequence = shape == Shape.SEQUENCE
        when(name) {
            "toTypedArray" -> if (elem.copyable && receiver is Type.Array) return op("copyOf",result())
            "zip" -> if (receiver is Type.Array && elem.copyable && args.size in 2..3 && args[1].type is Type.Array) {
                val modes = listOf(Pass.READ,Pass.READ) + if (args.size==3) listOf(Pass.MUT) else emptyList()
                return Expr.Library("zip",args,modes,result(),site)
            }
            "filterTo","filterNotTo","filterIndexedTo","mapTo","mapIndexedTo","flatMapTo","flatMapIndexedTo" ->
                if (elem.copyable && args.size==3 && args[1].type is Type.Array && args[1] !is Expr.Read)
                    return Expr.Library(name,args,listOf(Pass.READ,Pass.MOVE,Pass.MUT),result(),site)
            "runningFold","runningFoldIndexed" -> if (elem.copyable && args.size==3)
                return Expr.Library(name,args,listOf(Pass.READ,byValue(args[1].type),Pass.MUT),result(),site)
            "forEachIndexed" -> if (elem.copyable) return op(name,Type.UNIT)
            "indexOf","lastIndexOf" -> if (elem.copyable && args.size==2) return op(name,int)
            "lastOrNull","singleOrNull" -> if(elem.copyable) return op(name,Type.Optional(elem))
            "last","single" -> if(elem.copyable && args.size==1) return op(name,elem,fault=Fault.NO_ELEMENT)
            "toMutableList","toSet","toMutableSet","reversed","copyOf","copyOfRange" ->
                if (elem.copyable && !sequence) return op(name,result())
            "reverse","sort","sortDescending" -> if (args.size==1 && elem.copyable) return op(name,Type.UNIT,Pass.MUT)
            "addAll" -> if (args.size==2 && elem.copyable && args[1].type is Type.Array)
                return Expr.Library("addAll",args,listOf(Pass.MUT,Pass.READ),bool,site)
            "size", "count" -> if (args.size == 1) return op(if (sequence) "iterCount" else "size",int,if(sequence) Pass.MOVE else Pass.READ)
            "isEmpty", "isNotEmpty", "contains" -> return op(name, bool)
            "add" -> if (args.size == 2) return op("push", bool, Pass.MUT)
            "removeAt" -> return op("removeAt", elem, Pass.MUT, fault = Fault.RUNTIME)
            "clear" -> return op("clear", Type.UNIT, Pass.MUT)
            "getOrNull" -> if (elem.copyable) return op("getOrNull",Type.Optional(elem))
            "decodeToString" -> if (elem == Type.Std(Shape.BYTE)) return op("decode",string,fault=Fault.ARGUMENT)
            "map","filter","fold","sorted","sortedDescending","take","sum","first","firstOrNull","any","all",
            "forEach","toList","asSequence","groupBy","find" -> {
                if (name=="asSequence" && !elem.copyable && receiver is Type.Array)
                    return op("ownedSequence",result(),Pass.MOVE)
                if (!elem.copyable && !(sequence && name=="toList") && name !in setOf("map","forEach","any","all","find","first"))
                    reject("$name cannot duplicate non-Copy elements of $elem")
                if (!elem.copyable && name=="first" && args.size==1)
                    return op("firstRef", Type.View(elem,Pass.READ), Pass.READ,0,Fault.RUNTIME)
                if (!elem.copyable && name=="find") reject("A nullable borrowed result needs a lifetime")
                if (args.drop(1).any { it.type.callable && it !is Expr.Lambda && it !is Expr.Read }) reject("Expected a direct, non-retained lambda")
                val returned = if (name=="toList" && elem.hasOwnedStrings) Type.Array(elem,true) else result()
                return op(name, returned, if (sequence) Pass.MOVE else Pass.READ, fault = if (name == "first") Fault.RUNTIME else null)
            }
        }
    }
    if (name == "toString" && args.size == 1 && receiver?.copyable == true) return op("format", string)
    return null
}
