@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.evilkt.krs.frontend

import dev.evilkt.krs.*
import dev.evilkt.krs.interop.Bindings
import dev.evilkt.krs.ir.*
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable
import org.jetbrains.kotlin.ir.util.isNullable

internal fun SourceIndex.at(node: IrElement) = span(node.startOffset, node.endOffset)

internal fun SourceIndex.reject(node: IrElement, reason: String): Nothing =
    throw Rejection(Diagnostic(Stage.LOWERING, "KRS-UNSUPPORTED", reason, at(node)))

internal fun SourceIndex.rejectAtomic(node:IrElement):Nothing =
    throw Rejection(Diagnostic(Stage.OWNERSHIP,"KRS-ATOMIC-REFERENCE",
        "Reference CAS requires stable identity and a proven lifetime for every reader",at(node)))

// IntRange is the sole target projection implementing these intersections.
// Calls still check the concrete non-generic parameter before emission.
internal fun IrTypeParameter.intRangeBounds():Boolean {
    if (superTypes.size!=2) return false
    val names=superTypes.map { it.classOrNull?.owner?.fqNameWhenAvailable?.asString() }
    return "kotlin.collections.Iterable" in names &&
        names.any { it=="kotlin.ranges.ClosedRange" || it=="kotlin.ranges.OpenEndRange" } &&
        superTypes.all { (it as? IrSimpleType)?.arguments?.singleOrNull()?.typeOrNull?.isInt()==true }
}

internal fun literal(node: IrConst, source: SourceIndex): Expr {
    val unsigned = node.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()?.removePrefix("kotlin.")
    if (unsigned in setOf("UByte","UShort","UInt","ULong"))
        return Expr.Literal(node.value, scalarTypes.getValue(unsigned!!),source.at(node))
    val type = when (node.value) {
        null -> Type.NULL
        is Int -> Type.INT
        is Long -> Type.LONG
        is Char -> Type.Std(Shape.CHAR)
        is Byte -> Type.Std(Shape.BYTE)
        is Short -> Type.Std(Shape.SHORT)
        is Float -> Type.Std(Shape.FLOAT)
        is Double -> Type.Std(Shape.DOUBLE)
        is Boolean -> Type.BOOL
        is String -> {
            if (!Charsets.UTF_8.newEncoder().canEncode(node.value as String))
                source.reject(node, "String contains an unpaired surrogate")
            Type.TEXT
        }
        else -> source.reject(node, "Unsupported literal")
    }
    return Expr.Literal(node.value, type, source.at(node))
}

internal fun Expr.asType(expected: Type): Expr {
    if((type as? Type.Std)?.shape==Shape.KCLASS && expected==Type.Std(Shape.KCLASS))return this
    if(type is Type.Std && type.shape==Shape.RANGE && expected is Type.Std && expected.shape==Shape.OPEN_RANGE &&
        (type.args.firstOrNull() ?: Type.INT)==expected.args.singleOrNull())
        return Expr.Library("member.openRange",listOf(this),listOf(Pass.COPY),expected,site,fault=Fault.STATE)
    if (this is Expr.Raise || this is Expr.Exit || type == Type.NEVER) return this
    if (type == expected) return this
    if (expected.ownedText && type == Type.TEXT && this is Expr.Literal)
        return Expr.Library("snapshot",listOf(this),listOf(Pass.READ),expected,site)
    if (this is Expr.Block) {
        // FIR emits a synthetic Unit after a terminal statement. Keeping that
        // Unit would make a diverging catch arm appear to produce a value.
        val last = prefix.lastOrNull()
        if (last is Return || last is Jump) return Expr.Block(prefix.dropLast(1), Expr.Exit(last,expected), site)
        return Expr.Block(prefix, value.asType(expected), site)
    }
    if (this is Expr.Bound && expected is Type.Property && !expected.mutable && expected.value == property.value)
        return Expr.Bound(receiver, field, getter, null, expected, site)
    if (type is Type.Property && expected is Type.Callback && expected.inputs.isEmpty() && expected.result == type.value) {
        if (this is Expr.Bound) return Expr.Bound(receiver, field, getter, null,
            property.copy(mutable = false), site, expected)
        if (this is Expr.Read) {
            val read = Expr.Invoke(this, emptyList(), type.value, site)
            return Expr.Lambda(Int.MAX_VALUE, emptyList(), listOf(Return(read, site)), expected, site)
        }
    }
    if (expected is Type.Optional && (type == Type.NULL || type == expected.element)) return Expr.Wrap(this, expected)
    throw Rejection(Diagnostic(Stage.LOWERING, "KRS-TYPE", "Unsupported conversion from $type to $expected", site))
}

internal class Records(files: Map<IrFile, SourceIndex>, val bindings: Bindings?, val specialize: Boolean = false) {
    private val ids = linkedMapOf<IrClassSymbol, Int>()
    val records = mutableListOf<Record>()
    val fields = mutableMapOf<IrFieldSymbol, Field>()
    val accessors = mutableMapOf<IrSimpleFunctionSymbol, Field>()
    val constructors = mutableMapOf<IrConstructorSymbol, Record>()
    val copies = mutableMapOf<IrSimpleFunctionSymbol, Record>()
    val contextKeys = mutableMapOf<IrClassSymbol,Int>()
    // Derived keys have their own identity. Only the polymorphic lookup can
    // follow a statically proven identity cast to the base key.
    val keyBases = mutableMapOf<IrClassSymbol,IrClassSymbol>()
    val localProperties = mutableListOf<IrProperty>()
    val wrappers=mutableMapOf<IrClassSymbol,IrType>()
    val repeatIterators=mutableMapOf<IrClassSymbol,IrConst>()
    val valueEnums=mutableSetOf<IrClassSymbol>()
    val observables=mutableSetOf<IrClassSymbol>()
    val identityInterceptors=mutableSetOf<IrClassSymbol>()
    val fixedClocks=mutableMapOf<IrClassSymbol,Long>()
    fun projected(c:IrClassSymbol)=c in wrappers || c in repeatIterators || c in valueEnums || c in fixedClocks || c in observables || c in identityInterceptors || c in keyBases ||
        c.owner.kind==ClassKind.ANNOTATION_CLASS

    init {
        for (file in files.keys) for (c in file.declarations.filterIsInstance<IrClass>()){
            if(c.kind==ClassKind.ANNOTATION_CLASS)continue
            if(c.kind==ClassKind.ENUM_CLASS && c.declarations.none { it is IrProperty && it.backingField!=null && !it.isFakeOverride ||
                        it is IrAnonymousInitializer || it is IrEnumEntry && it.correspondingClass!=null }){
                valueEnums+=c.symbol
                continue
            }
            val base=c.superTypes.singleOrNull { !it.isAny() }?.classOrNull?.owner?.fqNameWhenAvailable?.asString()
            val ctor=c.declarations.filterIsInstance<IrConstructor>().singleOrNull()
            val delegation=(ctor?.body as? IrBlockBody)?.statements?.filterIsInstance<IrDelegatingConstructorCall>()?.singleOrNull()
            if(base=="kotlin.coroutines.AbstractCoroutineContextKey" && c.kind==ClassKind.OBJECT &&
                c.declarations.all { it is IrConstructor || it is IrSimpleFunction && it.isFakeOverride || it is IrProperty && it.isFakeOverride }){
                val args=(c.superTypes.single() as IrSimpleType).arguments.map { it.typeOrNull }
                val key=(delegation?.arguments?.getOrNull(0) as? IrGetObjectValue)?.symbol
                val cast=(delegation?.arguments?.getOrNull(1) as? IrFunctionExpression)?.function
                val ret=(cast?.body as? IrBlockBody)?.statements?.singleOrNull() as? IrReturn
                val check=ret?.value as? IrTypeOperatorCall
                if(args.size==2 && args[0]==args[1] && key!=null && key.owner.parent==args[0]?.classOrNull?.owner &&
                    check?.operator==IrTypeOperator.SAFE_CAST && check.typeOperand.classOrNull==args[1]?.classOrNull &&
                    cast!=null && (check.argument as? IrGetValue)?.symbol==cast.parameters.single().symbol){
                    keyBases[c.symbol]=key
                    contextKeys[c.symbol]=-1-keyBases.size
                    continue
                }
            }
            if(c.superTypes.any{it.classOrNull?.owner?.fqNameWhenAvailable?.asString()=="kotlin.coroutines.ContinuationInterceptor"} &&
                (delegation?.arguments?.singleOrNull() as? IrGetObjectValue)?.symbol?.owner?.fqNameWhenAvailable?.asString()=="kotlin.coroutines.ContinuationInterceptor.Key" &&
                c.modality==Modality.FINAL && ctor?.parameters?.isEmpty()==true &&
                c.declarations.none{it is IrAnonymousInitializer || it is IrProperty && !it.isFakeOverride}){
                val method=c.declarations.filterIsInstance<IrSimpleFunction>().singleOrNull{!it.isFakeOverride}
                val ret=(method?.body as? IrBlockBody)?.statements?.singleOrNull() as? IrReturn
                if(method?.name?.asString()=="interceptContinuation" &&
                    (ret?.value as? IrGetValue)?.symbol==method.parameters.last().symbol){
                    identityInterceptors+=c.symbol
                    continue
                }
            }
            if(base=="kotlin.properties.ObservableProperty" && ctor?.parameters?.singleOrNull()?.type?.isInt()==true &&
                c.declarations.all{it is IrConstructor || it is IrSimpleFunction && it.isFakeOverride || it is IrProperty && it.isFakeOverride}){
                val delegate=(ctor.body as? IrBlockBody)?.statements?.filterIsInstance<IrDelegatingConstructorCall>()?.singleOrNull()
                if((delegate?.arguments?.singleOrNull() as? IrGetValue)?.symbol==ctor.parameters[0].symbol){
                    observables+=c.symbol
                    continue
                }
            }
            if(base in setOf("kotlin.collections.AbstractIterator","kotlin.time.AbstractDoubleTimeSource","kotlin.time.AbstractLongTimeSource")
                && c.modality==Modality.FINAL && ctor?.parameters?.isEmpty()==true &&
                c.declarations.none{it is IrAnonymousInitializer || it is IrProperty && !it.isFakeOverride}){
                val action=c.declarations.filterIsInstance<IrSimpleFunction>().singleOrNull{!it.isFakeOverride}
                val last=(action?.body as? IrBlockBody)?.statements?.singleOrNull()
                val body=if(last is IrReturn)last.value else last
                if(base=="kotlin.collections.AbstractIterator" && action?.name?.asString()=="computeNext" &&
                    body is IrCall && body.symbol.owner.name.asString()=="setNext"){
                    val constant=body.arguments.last() as? IrConst
                    if(constant?.value is Int){repeatIterators[c.symbol]=constant;continue}
                }
                if(action?.name?.asString()=="read" && body is IrConst && body.value is Number) {
                    val call=(ctor.body as? IrBlockBody)?.statements?.filterIsInstance<IrDelegatingConstructorCall>()?.singleOrNull()
                    val unit=(call?.arguments?.singleOrNull() as? IrGetEnumValue)?.symbol?.owner?.name?.asString()
                    val scale=enumNames.getValue(Shape.TIME_UNIT).indexOf(unit)
                    if(scale>=0){
                        val multiplier=listOf(1L,1000L,1000000L,1000000000L,60000000000L,3600000000000L,86400000000000L)[scale]
                        fixedClocks[c.symbol]=((body.value as Number).toDouble()*multiplier).toLong()
                        continue
                    }
                }
            }
            val storage=forwardedStorage(c)
            if(storage!=null)wrappers[c.symbol]=storage
            else if(c.kind!=ClassKind.INTERFACE)ids[c.symbol]=ids.size
        }
        for ((file, source) in files) for (c in file.declarations.filterIsInstance<IrClass>()) {
            if(projected(c.symbol))continue
            if (c.kind == ClassKind.INTERFACE && c.fqNameWhenAvailable?.asString() in bindings?.cargo?.traits.orEmpty()) continue
            collect(c, source)
        }
    }

    fun type(t: IrType, node: IrElement, source: SourceIndex): Type {
        if ((t as? IrSimpleType)?.classifier is IrTypeParameterSymbol) {
            if (!specialize) return if ((t.classifier as IrTypeParameterSymbol).owner.intRangeBounds())
                Type.Std(Shape.RANGE) else Type.Std(Shape.PARAMETER)
            // Probe one concrete instantiation. Never grant Copy to arbitrary user T.
            val parameter = (t.classifier as IrTypeParameterSymbol).owner
            val concrete = when (parameter.superTypes.firstOrNull()?.classOrNull?.owner?.fqNameWhenAvailable?.asString()) {
                "kotlin.collections.MutableCollection", "kotlin.collections.MutableList" -> Type.Array(Type.INT,true)
                "kotlin.collections.MutableMap" -> Type.Std(Shape.MAP, listOf(Type.INT, Type.INT))
                else -> Type.INT
            }
            return if (t.nullability.name=="MARKED_NULLABLE") Type.Optional(concrete) else concrete
        }
        if (t.isNullable()) {
            val payload = type(t.makeNotNull(), node, source)
            if (payload.foreign && (bindings?.cargo == null || payload !is Type.Native))
                source.reject(node, "Nullable Rust resources require an explicit Option projection")
            return Type.Optional(payload)
        }
        when {
            t.isInt() -> return Type.INT
            t.isLong() -> return Type.LONG
            t.isBoolean() -> return Type.BOOL
            t.isString() -> return Type.TEXT
            t.isUnit() -> return Type.UNIT
        }
        wrappers[t.classOrNull]?.let { return type(it,node,source) }
        if(t.classOrNull in observables)return Type.Std(Shape.DELEGATE)
        if(t.classOrNull in identityInterceptors)return Type.Std(Shape.INTERCEPTOR)
        if(t.classOrNull in repeatIterators)return Type.Std(Shape.ITERATOR,listOf(Type.INT))
        if(t.classOrNull in fixedClocks)return Type.Std(Shape.TEST_TIME)
        ids[t.classOrNull]?.let { return Type.Object(it) }
        val name = t.classOrNull?.owner?.fqNameWhenAvailable?.asString()
        standardScalars[name]?.let { return Type.Std(it) }
        enumTypes[name]?.let { return Type.Std(it) }
        if(name=="kotlin.KotlinVersion")return Type.Std(Shape.VERSION)
        if(name=="kotlin.uuid.Uuid")return Type.Std(Shape.UUID)
        if(name=="kotlin.io.encoding.Base64" || name=="kotlin.io.encoding.Base64.Default")return Type.Std(Shape.BASE64)
        if(name=="kotlin.io.encoding.Base64.PaddingOption")return Type.Std(Shape.PADDING)
        if(name=="kotlin.Any" && !specialize)return Type.Std(Shape.IDENTITY)
        if(name in exceptionTypes && exceptionTypes[name]!=Fault.CANCELLED)return Type.Std(Shape.EXCEPTION_OBJECT)
        if (name?.startsWith("kotlin.") == true) {
            val short = name.removePrefix("kotlin.")
            scalarTypes[short]?.let { return it }
            if (short.endsWith("Array")) scalarTypes[short.removeSuffix("Array")]?.let { return Type.Array(it) }
        }
        fun arguments() = (t as IrSimpleType).arguments.map {
            type(it.typeOrNull ?: source.reject(node, "Unknown callback type argument"), node, source)
        }
        if (name?.matches(Regex("kotlin\\.Function[0-9]+")) == true) {
            val parts = arguments()
            if (parts.any { it.hasCallback || it is Type.View })
                source.reject(node, "Nested function types require a separate callback contract")
            return Type.Callback(parts.dropLast(1), parts.last())
        }
        if (name == "kotlin.reflect.KMutableProperty0" || name == "kotlin.reflect.KProperty0") {
            val value = arguments().single()
            if (!value.copyable || value.foreign) source.reject(node, "Bound reads require a Copy value")
            return Type.Property(value, name == "kotlin.reflect.KMutableProperty0")
        }
        if(name?.startsWith("kotlin.collections.Abstract")==true && name.substringAfterLast('.') in abstractContainers){
            val types=arguments()
            return when{
                name.endsWith("Map")->Type.Std(Shape.MAP,types)
                name.endsWith("Set")->Type.Std(Shape.SET,types)
                else ->Type.Array(types.single(),true)
            }
        }
        if(name=="kotlin.Enum" && arguments().singleOrNull()?.let{(it as? Type.Std)?.shape in enumTypes.values}==true)
            return arguments().single()
        when (name) {
            "kotlin.random.Random","kotlin.random.Random.Default" -> return Type.Std(Shape.RANDOM)
            "kotlin.coroutines.CoroutineContext.Element"->return Type.Std(Shape.CTX_ELEMENT)
            "kotlin.coroutines.cancellation.CancellationException","java.util.concurrent.CancellationException" ->
                return Type.Std(Shape.CANCEL_ERROR)
            "kotlin.text.Regex" -> return Type.Std(Shape.REGEX)
            "kotlin.text.MatchResult","kotlin.text.MatchGroup","kotlin.text.MatchGroupCollection" -> return Type.Std(Shape.MATCH)
            "kotlin.Triple" -> return Type.Std(Shape.TRIPLE,arguments().also { args ->
                if (args.any { it.foreign || it.hasCallback }) source.reject(node,"Triple cannot retain borrows or callbacks")
            })
            "kotlin.reflect.KClass" -> return Type.Std(Shape.KCLASS,
                if((t as IrSimpleType).arguments.any{it.typeOrNull==null||it.typeOrNull?.classOrNull?.owner?.fqNameWhenAvailable?.asString() in setOf("kotlin.Annotation","kotlin.Throwable")})emptyList() else arguments())
            "kotlin.reflect.KProperty" ->return Type.Std(Shape.PROP_KEY)
            "kotlin.reflect.KType" -> return Type.Std(Shape.KTYPE)
            "kotlin.reflect.KTypeProjection" ->return Type.Std(Shape.PROJECTION)
            "kotlin.reflect.KTypeParameter" ->return Type.Std(Shape.TYPE_PARAMETER)
            "kotlin.reflect.KClassifier" ->return Type.Std(Shape.KCLASS)
            "kotlin.concurrent.atomics.AtomicReference","kotlin.concurrent.atomics.AtomicArray" -> {
                // Each DurationUnit is an immortal enum singleton. Its ordinal
                // represents reference identity. No boxed value or reclaimable
                // object may use this projection.
                val arg=(t as IrSimpleType).arguments.singleOrNull()?.typeOrNull ?: source.rejectAtomic(node)
                if(standardScalars[arg.classOrNull?.owner?.fqNameWhenAvailable?.asString()]!=Shape.TIME_UNIT)
                    source.rejectAtomic(node)
                return Type.Std(if(name.endsWith("Array"))Shape.ENUM_ATOMIC_ARRAY else Shape.ENUM_ATOMIC,arguments())
            }
            "kotlin.coroutines.Continuation","kotlin.coroutines.ContinuationInterceptor" ->
                throw Rejection(Diagnostic(Stage.OWNERSHIP,"KRS-CONTINUATION",
                    "A stored continuation needs a unique resumption and cancellation contract",source.at(node)))
            "kotlin.time.TimeSource","kotlin.time.TimeSource.Monotonic" -> return Type.Std(Shape.MONOTONIC)
            "kotlin.time.Clock" -> return Type.Std(Shape.CLOCK)
            "kotlin.time.TestTimeSource" ->return Type.Std(Shape.TEST_TIME)
            "kotlin.time.TimeMark","kotlin.time.ComparableTimeMark","kotlin.time.TimeSource.Monotonic.ValueTimeMark" -> return Type.Std(Shape.MARK)
            "java.lang.AutoCloseable","kotlin.AutoCloseable" -> return Type.Callback(emptyList(),Type.UNIT)
            "kotlin.enums.EnumEntries" -> return Type.Array(arguments().single(),true)
            "kotlin.time.TimedValue" -> return Type.PairOf(arguments().single(),Type.Std(Shape.DURATION))
            "kotlin.collections.Map.Entry" -> return Type.PairOf(arguments()[0],arguments()[1])
            "kotlin.text.unicode.CodePointRange" -> return Type.Std(Shape.RANGE,listOf(Type.Std(Shape.CODE_POINT)))
            "kotlin.text.unicode.CodePointIndexedIterator","kotlin.text.unicode.CodePointIterator" -> return Type.Std(Shape.POINT_CURSOR)
            "kotlin.text.unicode.CodePointSequence" -> return Type.Std(Shape.SEQUENCE,listOf(Type.Std(Shape.CODE_POINT)))
            "kotlin.text.Appendable","java.lang.Appendable" -> return Type.Std(Shape.BUILDER)
            "kotlin.text.unicode.CodePointProgression" -> return Type.Std(Shape.REVERSED,listOf(Type.Std(Shape.CODE_POINT)))
            "kotlin.ranges.ClosedFloatingPointRange", "kotlin.ranges.ClosedRange" -> {
                val element = arguments().single()
                return Type.Std(Shape.RANGE, listOf(element).filterNot { it == Type.INT })
            }
            "kotlin.ranges.OpenEndRange" -> return Type.Std(Shape.OPEN_RANGE, arguments())
            "kotlin.ranges.LongRange", "kotlin.ranges.CharRange", "kotlin.ranges.UIntRange","kotlin.ranges.ULongRange" ->
                return Type.Std(Shape.RANGE,listOf(scalarTypes.getValue(name.substringAfterLast('.').removeSuffix("Range"))))
            "kotlin.Comparator","java.util.Comparator" -> {
                val t = arguments().single()
                return Type.Callback(listOf(t,t), Type.INT)
            }
            "kotlin.Char" -> return Type.Std(Shape.CHAR)
            "kotlin.Byte" -> return Type.Std(Shape.BYTE)
            "kotlin.Double" -> return Type.Std(Shape.DOUBLE)
            "java.lang.StringBuilder", "kotlin.text.StringBuilder" -> return Type.Std(Shape.BUILDER)
            "kotlin.ByteArray" -> return Type.Array(Type.Std(Shape.BYTE))
            "kotlin.BooleanArray" -> return Type.Array(Type.BOOL)
            "kotlin.LongArray" -> return Type.Array(Type.LONG)
            "kotlin.CharArray" -> return Type.Array(Type.Std(Shape.CHAR))
            "kotlin.DoubleArray" -> return Type.Array(Type.Std(Shape.DOUBLE))
            "kotlin.ranges.IntRange" -> return Type.Std(Shape.RANGE)
            "kotlin.ranges.IntProgression" -> return Type.Std(Shape.REVERSED)
            "kotlin.ranges.LongProgression","kotlin.ranges.CharProgression","kotlin.ranges.UIntProgression","kotlin.ranges.ULongProgression" ->
                return Type.Std(Shape.REVERSED,listOf(scalarTypes.getValue(name.substringAfterLast('.').removeSuffix("Progression"))))
            "kotlin.collections.IndexedValue" -> return Type.PairOf(Type.INT,arguments().single())
            "kotlin.concurrent.atomics.AtomicInt", "kotlin.concurrent.atomics.AtomicLong",
            "kotlin.concurrent.atomics.AtomicIntArray", "kotlin.concurrent.atomics.AtomicLongArray" ->
                return Type.Std(if (name.endsWith("Array")) Shape.ATOMIC_ARRAY else Shape.ATOMIC,
                    listOf(if ("Long" in name) Type.LONG else Type.INT))
            "kotlin.concurrent.atomics.AtomicBoolean" -> return Type.Std(Shape.ATOMIC,listOf(Type.BOOL))
            "kotlin.collections.ArrayDeque" -> return Type.Array(arguments().single(),true)
            "kotlin.collections.ListIterator","kotlin.collections.MutableListIterator","java.util.ListIterator" ->
                return Type.Std(Shape.LIST_CURSOR,arguments())
            "kotlin.CharSequence" -> return Type.TEXT
            "kotlin.collections.Iterable","kotlin.collections.MutableIterable","kotlin.collections.Collection","kotlin.collections.MutableCollection",
            "kotlin.collections.ArrayList","java.util.ArrayList" -> return Type.Array(arguments().single(),true)
            "kotlin.collections.Map", "kotlin.collections.MutableMap", "java.util.LinkedHashMap","java.util.HashMap",
            "kotlin.collections.LinkedHashMap","kotlin.collections.HashMap" -> return Type.Std(Shape.MAP, arguments())
            "kotlin.collections.Set", "kotlin.collections.MutableSet", "java.util.HashSet","kotlin.collections.HashSet",
            "java.util.LinkedHashSet","kotlin.collections.LinkedHashSet" -> return Type.Std(Shape.SET, arguments())
            "kotlin.sequences.Sequence" -> return Type.Std(Shape.SEQUENCE, arguments())
            "kotlin.collections.Grouping" -> return Type.Std(Shape.GROUPING,arguments())
            "kotlin.collections.Iterator","kotlin.collections.MutableIterator" -> return Type.Std(Shape.ITERATOR,arguments())
            "kotlin.collections.CharIterator","kotlin.collections.ByteIterator","kotlin.collections.ShortIterator","kotlin.collections.BooleanIterator",
            "kotlin.collections.FloatIterator","kotlin.collections.DoubleIterator","kotlin.collections.LongIterator","kotlin.collections.IntIterator" ->
                return Type.Std(Shape.ITERATOR,listOf(scalarTypes.getValue(name.substringAfterLast('.').removeSuffix("Iterator"))))
            "kotlin.collections.MutableMap.MutableEntry" -> return Type.PairOf(arguments()[0],arguments()[1])
            "kotlin.Result" -> return Type.Std(Shape.RESULT, arguments())
            "rust.RustResult" -> return Type.Std(Shape.NATIVE_RESULT, arguments())
            "rust.RustBox" -> return Type.Std(Shape.BOX, arguments())
            "rust.RustMap" -> return Type.Std(Shape.HASH_MAP, arguments())
            "krs.platform.TextFile" -> return Type.Std(Shape.FILE)
            "kotlin.coroutines.EmptyCoroutineContext", "kotlin.coroutines.CoroutineContext" -> return Type.Std(Shape.CONTEXT)
        }
        if (name == "kotlin.Pair") {
            val (first, second) = arguments()
            if (first.hasCallback != second.hasCallback) source.reject(node, "Mixed callback pair")
            return Type.PairOf(first, second)
        }
        if (name == "kotlin.IntArray") return Type.Array(Type.INT)
        if (name == "kotlin.Array" || name == "kotlin.collections.MutableList" || name == "kotlin.collections.List") {
            val element = (t as IrSimpleType).arguments.single().typeOrNull ?: source.reject(node, "Unknown element type")
            val ty = type(element, node, source)
            if (ty.hasCallback) source.reject(node, "Containers of callbacks are not supported")
            if (ty is Type.View) source.reject(node, "A collection cannot retain a borrowed element")
            val list = name != "kotlin.Array"
            if (name == "kotlin.collections.MutableList" && (ty is Type.Array || ty is Type.Optional && ty.element is Type.Array))
                source.reject(node, "Nested containers in a MutableList need element equality rules")
            return Type.Array(ty, list)
        }
        if (bindings != null && name?.substringBeforeLast('.') == bindings.contract.packageName) {
            bindings.types[name.substringAfterLast('.')]?.let { return Type.Native(it) }
        }
        if (name?.startsWith("kotlin.reflect.")==true) throw Rejection(Diagnostic(Stage.CONTRACT,
            "KRS-REFLECTION","Dynamic member access requires a statically known receiver and signature",source.at(node)))
        source.reject(node, "Unsupported type $name")
    }

    private fun collect(c: IrClass, source: SourceIndex) {
        val statelessException=c.superTypes.any{it.classOrNull?.owner?.fqNameWhenAvailable?.asString()=="kotlin.coroutines.debug.StackTraceRecoverable"} &&
            c.declarations.none{it is IrAnonymousInitializer || it is IrProperty && !it.isFakeOverride ||
                it is IrConstructor && it.parameters.isNotEmpty()}
        if (!statelessException && c.superTypes.any {
            it.classOrNull?.owner?.fqNameWhenAvailable?.asString() in exceptionTypes
        }) throw Rejection(Diagnostic(Stage.OWNERSHIP, "KRS-EXCEPTION-PAYLOAD",
            "Custom exceptions cannot carry resources or region entries without an ownership proof", source.at(c)))
        val bases = c.superTypes.filterNot { it.isAny() }.map { it.classOrNull?.owner?.fqNameWhenAvailable?.asString().orEmpty() }
        val elementBase="kotlin.coroutines.AbstractCoroutineContextElement"
        val key=if(bases==listOf(elementBase)){
            val companion=c.declarations.filterIsInstance<IrClass>().singleOrNull()
            val keyType=companion?.superTypes?.filterNot { it.isAny() }?.singleOrNull() as? IrSimpleType
            val init=c.declarations.filterIsInstance<IrConstructor>().singleOrNull()?.body as? IrBlockBody
            val base=init?.statements?.filterIsInstance<IrDelegatingConstructorCall>()?.singleOrNull()
            val keyArg=base?.arguments?.singleOrNull() as? IrGetObjectValue
            if(companion==null || !companion.isCompanion || keyArg?.symbol!=companion.symbol ||
                keyType?.classOrNull?.owner?.fqNameWhenAvailable?.asString()!="kotlin.coroutines.CoroutineContext.Key" ||
                keyType.arguments.singleOrNull()?.typeOrNull?.classOrNull!=c.symbol ||
                companion.declarations.any { it is IrAnonymousInitializer || it is IrProperty && it.backingField!=null })
                throw Rejection(Diagnostic(Stage.CONTRACT,"KRS-CONTEXT-KEY","Expected one statically bound companion key",source.at(c)))
            contextKeys[companion.symbol]=ids.getValue(c.symbol)
            companion
        }else null
        val stockBase=statelessException || bases.singleOrNull()?.let { it=="kotlin.Number"||it=="kotlin.random.Random"||
            it.matches(Regex("kotlin[.]collections[.](Boolean|Char|Byte|Short|Int|Long|Double|Float)Iterator")) }==true
        if (c.kind != ClassKind.CLASS || c.modality != Modality.FINAL || c.isValue ||
            c.typeParameters.isNotEmpty() || key==null && !stockBase && bases.any { it !in bindings?.cargo?.traits.orEmpty() })
            source.reject(c, "Expected a final class without inheritance or type parameters")
        val ctor = c.declarations.filterIsInstance<IrConstructor>().singleOrNull()?.takeIf { it.isPrimary }
            ?: source.reject(c, "Expected one primary constructor")
        if (ctor.parameters.any { it.defaultValue?.expression?.let { v -> v !is IrConst || v.value != null } == true ||
                it.kind != IrParameterKind.Regular })
            source.reject(ctor, "Unsupported constructor parameters")
        val members = mutableListOf<Field>()
        for (d in c.declarations) when (d) {
            key -> Unit
            is IrConstructor -> Unit
            is IrProperty -> {
                if (d.isDelegated || d.isLateinit) source.reject(d, "Delegated and lateinit properties are not supported")
                val f = d.backingField ?: continue // Computed properties have accessor bodies only.
                val ty = type(f.type, d, source)
                if (ty.hasCallback && (c.isData || ty !is Type.Callback && (ty as? Type.Optional)?.element !is Type.Callback))
                    source.reject(d, "Callback storage requires a regular class and a function field")
                if (ty.foreign && (ty !is Type.Native || ty.declaration.kind != RustKind.OWNED || d.isVar))
                    source.reject(d, "Only immutable owned resources can be stored in a region")
                val init = f.initializer?.expression ?: source.reject(d, "Expected a field initializer")
                val parameter = (init as? IrGetValue)?.let { get -> ctor.parameters.indexOfFirst { it.symbol == get.symbol } }
                val constant = (init as? IrConst)?.let { literal(it, source).asType(ty) }
                if (parameter == -1 || parameter == null && constant == null)
                    source.reject(init, "Expected a constructor property or a constant field initializer")
                val rustName = if (bindings?.cargo?.exported(c.fqNameWhenAvailable?.asString()) == true) d.name.asString()
                    else "f${members.size}"
                val field = Field(members.size, d.name.asString(), ty, d.isVar, parameter, constant, rustName)
                members += field
                fields[f.symbol] = field
                for (accessor in listOfNotNull(d.getter, d.setter)) {
                    if (accessor.origin == IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR)
                        accessors[accessor.symbol] = field
                }
            }
            is IrSimpleFunction -> Unit // Collected alongside top-level functions, including the receiver.
            else -> source.reject(d, "Unsupported class initializer or nested declaration")
        }
        if (members.mapNotNull { it.parameter }.sorted() != ctor.parameters.indices.toList())
            source.reject(ctor, "Each parameter must initialize one property")
        val public = org.jetbrains.kotlin.descriptors.DescriptorVisibilities.PUBLIC
        val visible = c.visibility == public && c.declarations.filterIsInstance<IrProperty>().all { it.visibility == public }
        val record = Record(ids.getValue(c.symbol), c.name.asString(), c.isData, members, source.at(c),
            if (visible) c.fqNameWhenAvailable?.asString() else null, if(key!=null||stockBase)emptyList() else bases)
        records += record
        constructors[ctor.symbol] = record
        for (d in c.declarations.filterIsInstance<IrSimpleFunction>())
            if (d.origin == IrDeclarationOrigin.GENERATED_DATA_CLASS_MEMBER && d.name.asString() == "copy")
                copies[d.symbol] = record
    }
}
