@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package dev.evilkt.krs.frontend

import dev.evilkt.kcore.compiler.DependencySite
import dev.evilkt.kcore.compiler.ExternalSnapshot
import dev.evilkt.kcore.compiler.LinkName
import dev.evilkt.kcore.compiler.ModuleIrBuilder
import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.interop.*
import dev.evilkt.krs.ir.*
import dev.evilkt.krs.stdlib.*
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrStatement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.symbols.IrPropertySymbol
import org.jetbrains.kotlin.ir.symbols.IrValueSymbol
import org.jetbrains.kotlin.ir.types.isNothing
import org.jetbrains.kotlin.ir.types.isNullable
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable

private data class Declaration(
    val source: SourceIndex, val function: IrSimpleFunction, val id: SymbolId, val signature: Signature,
)

internal fun lower(
    module: IrModuleFragment, paths: Map<String, SourceIndex>, bindings: Bindings?, external: ExternalSnapshot,
    only: String? = null, specialize: Boolean = false, callTrace: MutableList<String>? = null,
): Program {
    val program = ModuleIrBuilder<Signature, List<Statement>>("krs")
    val symbols = linkedMapOf<IrSimpleFunctionSymbol, Declaration>()
    val native = mutableMapOf<IrSimpleFunctionSymbol, Int>()
    val files = module.files.filter { only == null || paths.getValue(it.fileEntry.name).path == only }
        .sortedBy { paths.getValue(it.fileEntry.name).path }
        .associateWith { paths.getValue(it.fileEntry.name) }
    val intrinsics = files.filterValues { it.path == TASK_HEADER }.keys.flatMap { it.declarations }
        .filterIsInstance<IrSimpleFunction>().associate { it.symbol to it.name.asString() }
    val records = Records(files.filterValues { !it.path.startsWith("<krs>/") }, bindings, specialize)
    var entry: SourceSpan? = null
    for ((file, source) in files) {
        if (source.path in setOf(TASK_HEADER,PLATFORM_HEADER,ADT_HEADER)) continue
        if (source.path.startsWith(HEADER)) {
            fun register(item: IrDeclaration, owner: String?) {
                val fn = when (item) {
                    is IrSimpleFunction -> if (item.isExternal || item.isSuspend) item else return
                    is IrProperty -> item.getter ?: invalidContract("Missing Rust field getter")
                    else -> return
                }
                val name = (item as IrDeclarationWithName).name.asString()
                val key = bindings?.cargo?.bindingName(owner, name) ?: name
                val binding = external.bindings.singleOrNull {
                    it.name == key && it.header.path == source.path &&
                        it.header.start < item.endOffset && item.startOffset < it.header.end
                } ?: invalidContract("Missing projection for $name at ${item.startOffset}..${item.endOffset}")
                native[fn.symbol] = binding.payload.fields.getValue("index").toInt()
                if (item is IrProperty && item.setter != null) {
                    val write = bindings?.cargo?.setters?.get(key) ?: invalidContract("Missing setter $key")
                    native[item.setter!!.symbol] = write
                }
            }
            for (item in file.declarations) {
                if (item is IrClass) item.declarations.forEach { register(it, item.name.asString()) }
                else register(item, if (source.path == HEADER) null else source.path.substringAfter("$HEADER/").removeSuffix(".kt").replace('.', '_'))
            }
            continue
        }
        fun declare(fn: IrSimpleFunction, owner: String? = null, setter: Boolean = false, member: String? = null) {
            if (fn.isExternal || fn.body == null || !records.specialize && (fn.typeParameters.size > 1 ||
                fn.typeParameters.any { p -> !p.intRangeBounds() && p.superTypes.any { it.classOrNull?.owner?.fqNameWhenAvailable?.asString() != "kotlin.Any" } }))
                source.reject(fn, "Expected an ordinary function with a body")
            val parameters = fn.parameters.mapIndexed { i, p ->
                if ((p.kind !in listOf(IrParameterKind.Regular, IrParameterKind.ExtensionReceiver) && !(owner != null && p.kind == IrParameterKind.DispatchReceiver)) ||
                    p.defaultValue != null || p.varargElementType != null)
                    source.reject(p, "Unsupported parameter")
                Slot(i, records.type(p.type, p, source), source.at(p), p.name.asString())
            }
            val name = fn.name.asString()
            val result = if (fn.returnType.isNothing()) Type.NEVER else records.type(fn.returnType, fn, source)
            val signature = Signature(name, parameters, result, source.at(fn),
                DescriptorVisibilities.isPrivate(fn.visibility), setter,
                if (owner == null && fn.visibility == DescriptorVisibilities.PUBLIC) fn.fqNameWhenAvailable?.asString() else null,
                fn.isSuspend, member?.takeIf { fn.visibility == DescriptorVisibilities.PUBLIC }, !records.specialize && fn.typeParameters.any{!it.intRangeBounds()})
            if (parameters.any { it.type.hasCallback && !it.type.callable } ||
                signature.result is Type.Optional && signature.result.hasCallback)
                source.reject(fn, "Callback parameters must be plain function or bound property types")
            if (signature.entry) {
                val prior = entry
                if (prior != null) throw Rejection(Diagnostic(Stage.LOWERING, "KRS-MAIN",
                    "Multiple zero-argument main functions", signature.site, listOf(prior)))
                entry = signature.site
            }
            val namespace = file.packageFqName.asString().ifEmpty { "<root>" }
            val scope = listOfNotNull(owner, source.path.takeIf { DescriptorVisibilities.isPrivate(fn.visibility) })
            val id = LinkName("krs", namespace, scope, "function", name, parameters.joinToString { it.type.toString() }).symbol()
            symbols[fn.symbol] = Declaration(source, fn, id, signature)
        }
        for (node in file.declarations) when (node) {
            is IrSimpleFunction -> declare(node)
            is IrProperty -> when {
                records.specialize && node.getter!=null -> declare(node.getter!!)
                node.isLateinit && node.backingField?.type?.classOrNull?.owner?.fqNameWhenAvailable?.asString()=="kotlin.String" ->
                    records.localProperties.add(node)
                else -> source.reject(node, "Expected a top-level function or class")
            }
            is IrClass -> {
              if(records.projected(node.symbol))continue
              if (node.kind == org.jetbrains.kotlin.descriptors.ClassKind.INTERFACE) continue
              for (method in node.declarations.filterIsInstance<IrSimpleFunction>()) {
                if (!method.isFakeOverride && method.origin != IrDeclarationOrigin.GENERATED_DATA_CLASS_MEMBER)
                    declare(method, node.fqNameWhenAvailable?.asString(), member = node.fqNameWhenAvailable?.asString())
              }
              for (property in node.declarations.filterIsInstance<IrProperty>()) {
                for (accessor in listOfNotNull(property.getter, property.setter)) {
                    if (accessor.symbol !in records.accessors && !accessor.isFakeOverride)
                        declare(accessor, node.name.asString(), accessor === property.setter && accessor.parameters.size==2)
                }
              }
            }
            else -> source.reject(node, "Expected a top-level function or class")
        }
    }
    // Propagate the representation of a forwarded native view before lowering callers.
    // The source parameter is proven separately on the CFG, including early returns.
    val views = mutableMapOf<IrSimpleFunctionSymbol, Pass>()
    for ((symbol, index) in native) {
        val mode = bindings!!.functions[index].result.mode
        if (mode in setOf(Pass.MUT, Pass.READ, Pass.STATIC)) views[symbol] = mode
    }
    fun forwarded(value: IrExpression?): Pass? = when (value) {
        is IrStringConcatenation -> Pass.MOVE
        is IrCall -> views[value.symbol] ?: if (value.symbol !in symbols && value.symbol !in native &&
            (value.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() in setOf("kotlin.String","kotlin.CharSequence") &&
                value.symbol.owner.name.asString() in setOf("plus","substring","trim","uppercase","lowercase","decodeToString",
                    "toString","readText","readln","joinPath","environment","joinToString","buildString") ||
                !records.specialize && (VerifiedLibrary.ownedResult(value.symbol.owner.fqNameWhenAvailable?.asString()) ||
                    value.symbol.owner.fqNameWhenAvailable?.asString() == "kotlin.sequences.toList" &&
                        value.arguments.firstOrNull()?.let(::forwarded) == Pass.MOVE))) Pass.MOVE else null
        is IrGetValue -> (value.symbol.owner as? IrVariable)?.takeUnless { it.isVar }?.let { forwarded(it.initializer) }
        else -> null
    }
    do {
        val previous = views.size
        for ((symbol, decl) in symbols) {
            if (symbol in views) continue
            val body = decl.function.body
            val value = if (body is IrExpressionBody) body.expression
                else ((body as? IrBlockBody)?.statements?.lastOrNull() as? IrReturn)?.value
            forwarded(value)?.let { views[symbol] = it }
        }
    } while (previous != views.size)
    for ((symbol, decl) in symbols) {
        val mode = views[symbol]
        val signature = when (mode) {
            null -> decl.signature
            Pass.MOVE -> decl.signature.copy(result = decl.signature.result.withOwnedStrings())
            else -> decl.signature.copy(result = Type.View(decl.signature.result, mode))
        }
        symbols[symbol] = decl.copy(signature = signature)
    }
    val byId = symbols.values.associateBy { it.id }
    if(records.localProperties.isNotEmpty() && symbols.values.filterNot{it.source.path.startsWith(SDK_PATH)}
        .singleOrNull()?.signature?.entry!=true)
        throw Rejection(Diagnostic(Stage.OWNERSHIP,"KRS-GLOBAL-STATE",
            "A lateinit global can only be localized in a single entry point", symbols.values.firstOrNull()?.signature?.site))
    val sdk = symbols.values.filter { it.source.path.startsWith(SDK_PATH) }.associateBy { it.function.sdkKey().removePrefix("krs.sdk.") }
    val queue = ArrayDeque<Declaration>()
    val calls = mutableListOf<Pair<SourceSpan,SymbolId>>()
    val seen = mutableSetOf<SymbolId>()
    fun add(decl: Declaration) {
        if (!seen.add(decl.id)) return
        program.declare(decl.id, decl.signature)
        queue.addLast(decl)
    }
    symbols.values.filterNot { it.source.path.startsWith(SDK_PATH) }.forEach(::add)
    while (queue.isNotEmpty()) {
        val declaration = queue.removeFirst()
        val body = Body(declaration, symbols, records, native, intrinsics, sdk,callTrace) { target, site ->
            calls += site to target
            add(byId.getValue(target))
            program.reference(declaration.id, target, DependencySite.IMPLEMENTATION)
        }
        program.implement(declaration.id, body.lower())
    }
    return Program(program.build(), records.records, bindings, external, calls)
}

private fun IrSimpleFunction.sdkKey() = fqNameWhenAvailable?.asString().orEmpty() +
    parameters.joinToString(",", "(", ")") { it.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() ?: "?" }

private class Body(
    val declaration: Declaration,
    val symbols: Map<IrSimpleFunctionSymbol, Declaration>,
    val records: Records,
    val native: Map<IrSimpleFunctionSymbol, Int>,
    val intrinsics: Map<IrSimpleFunctionSymbol, String>,
    val sdk: Map<String, Declaration>,
    val callTrace: MutableList<String>?,
    val reference: (SymbolId, SourceSpan) -> Unit,
) {
    private val source = declaration.source
    private val fn = declaration.function
    private var current = fn
    private var resultType = declaration.signature.result
    private val slots = mutableMapOf<IrValueSymbol, Slot>()
    private val handlers = mutableMapOf<IrValueSymbol, Pair<Fault, Slot>>()
    private val lateSlots=mutableMapOf<IrPropertySymbol,Slot>()
    private val markSources=mutableMapOf<Int,Slot>()
    private val memberProperties=mutableMapOf<IrValueSymbol,IrProperty>()
    private val names=mutableMapOf<IrValueSymbol,String>()
    private fun callableName(variable:IrVariable):String? {
        if(variable.isVar || variable.type.isNullable())return null
        val api=variable.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()
        if(api !in setOf("kotlin.reflect.KFunction","kotlin.reflect.KProperty","kotlin.reflect.KMutableProperty"))return null
        val decl=when(val ref=variable.initializer) {
            is IrRichFunctionReference -> if(ref.boundValues.isEmpty())ref.reflectionTargetSymbol?.owner else null
            is IrRichPropertyReference -> if(ref.boundValues.isEmpty())ref.reflectionTargetSymbol?.owner else null
            else->null
        }
        return (decl as? IrDeclarationWithName)?.name?.asString()
    }
    private fun resolveMemberProperty(local:IrVariable):IrProperty? {
        val single=local.initializer as? IrCall ?: return null
        if(single.symbol.owner.fqNameWhenAvailable?.asString()!="kotlin.collections.single")return null
        val filter=single.arguments.singleOrNull() as? IrCall ?: return null
        if(filter.symbol.owner.fqNameWhenAvailable?.asString()!="kotlin.collections.filterIsInstance")return null
        val expected=filter.typeArguments.singleOrNull()?.classOrNull?.owner?.fqNameWhenAvailable?.asString()
        if(expected !in setOf("kotlin.reflect.KMutableProperty2","kotlin.reflect.KProperty2"))return null
        val members=filter.arguments.singleOrNull() as? IrCall ?:return null
        if(members.symbol.owner.fqNameWhenAvailable?.asString()!="kotlin.reflect.KClass.<get-members>")return null
        val token=members.arguments.singleOrNull() as? IrClassReference ?:return null
        val owner=token.classType.classOrNull?.owner ?:return null
        if(local.isVar || owner.modality!=org.jetbrains.kotlin.descriptors.Modality.FINAL)
            source.reject(local,"A reflected property must be statically unique")
        return owner.declarations.filterIsInstance<IrProperty>().singleOrNull {
            val getter=it.getter
            getter!=null && getter.symbol in symbols && getter.parameters.size==2 &&
                (expected=="kotlin.reflect.KProperty2" || it.isVar)
        } ?:source.reject(local,"Expected exactly one concrete extension property")
    }
    private var nextSlot = declaration.signature.parameters.size
    private val loops = ArrayDeque<IrLoop>()

    fun lower(): List<Statement> {
        fn.parameters.forEachIndexed { i, p -> slots[p.symbol] = declaration.signature.parameters[i] }
        val prelude=if(declaration.signature.entry)records.localProperties.map { field ->
            val site=source.at(field)
            val t=Type.Optional(Type.TEXT)
            val slot=Slot(nextSlot++,t,site,field.name.asString(),true)
            lateSlots[field.symbol]=slot
            Bind(slot,Expr.Wrap(Expr.Literal(null,Type.NULL,site),t),site)
        } else emptyList()
        return prelude+when (val body = fn.body) {
            is IrBlockBody -> body.statements.map(::statement)
            is IrExpressionBody -> listOf(Return(expr(body.expression).asType(declaration.signature.result), source.at(body)))
            else -> source.reject(fn, "Unsupported function body")
        }
    }

    private fun statement(node: IrStatement): Statement = when (node) {
        is IrVariable -> {
            val property=resolveMemberProperty(node)
            val staticName=callableName(node)
            if(staticName!=null) {
                names[node.symbol]=staticName
                Expr.Literal(Unit,Type.UNIT,source.at(node))
            } else if(property!=null) {
                memberProperties[node.symbol]=property
                Expr.Literal(Unit,Type.UNIT,source.at(node))
            } else {
            var value = node.initializer?.let(::expr)
            val p = (value as? Expr.Load)?.place as? Place.Element
            if (p != null && (p.receiver.type as? Type.Array)?.list == true && !p.type.copyable) {
                value = Expr.Library("atRef", listOf(p.receiver,p.index), listOf(Pass.READ,Pass.COPY),
                    Type.View(p.type,Pass.READ), value.site, 0, Fault.RUNTIME)
            }
            if (node.type.isNullable() && node.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()=="kotlin.sequences.Sequence") {
                val type=records.type(node.type,node,source) as Type.Optional
                val seq=type.element as Type.Std
                val constructor=(node.initializer as? IrCall)?.symbol?.owner?.fqNameWhenAvailable?.asString()
                if (value?.type==Type.NULL) value=Expr.Library("emptyOptionalSequence",emptyList(),emptyList(),type,source.at(node))
                else if (value!=null && !node.isVar && seq.args.single().copyable &&
                    constructor in setOf("kotlin.sequences.sequenceOf","kotlin.sequences.emptySequence"))
                    value=value.asType(type)
            }
            if ((value?.type as? Type.Std)?.shape in setOf(Shape.SEQUENCE,Shape.GROUPING,Shape.DEFAULT_MAP))
                source.reject(node, "Consume the lazy view in one expression")
            val numericLocal=!node.isVar && value?.type in scalarTypes.values &&
                node.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() in setOf("kotlin.Number","kotlin.Comparable")
            val knownFunction=!node.isVar && !node.type.isNullable() && value?.type is Type.Callback &&
                node.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()=="kotlin.Function"
            val type = if (value != null && (knownFunction || numericLocal || value.type==Type.Std(Shape.TEST_MARK) || (value.type as? Type.Std)?.shape in setOf(Shape.ANNOTATION,Shape.DELEGATE,Shape.INTERCEPTOR)
                || value.type is Type.View || value.type.hasOwnedStrings || value.type.ephemeral ||
                (value.type as? Type.Std)?.shape==Shape.LOCAL_LAZY)) value.type
                else records.type(node.type, node, source)
            val name = node.name.asString()
            val temp = node.origin == IrDeclarationOrigin.IR_TEMPORARY_VARIABLE &&
                (name == "<receiver>" || name == "<array>") && !type.copyable
            if ((type is Type.View || type.hasCallback) && node.isVar)
                source.reject(node, "Cannot rebind a view or callable local")
            if (type.hasCallback && type is Type.Optional) source.reject(node, "Nullable callbacks require field storage")
            val slot = Slot(nextSlot++, type, source.at(node), name, node.isVar, temp)
            if(value is Expr.Library && value.op=="time.capture"){
                val origin=(value.args.single() as? Expr.Read)?.slot ?: source.reject(node,"A test clock needs a stable owner")
                markSources[slot.index]=origin
            }
            slots[node.symbol] = slot
            Bind(slot, value?.asType(type), slot.site)
            }
        }
        is IrLoop -> {
            loops.addLast(node)
            val items = when (val body = node.body) {
                null -> emptyList()
                is IrContainerExpression -> body.statements.map(::statement)
                else -> listOf(statement(body))
            }
            loops.removeLast()
            Loop(expr(node.condition), items, node is IrDoWhileLoop, source.at(node))
        }
        is IrBreakContinue -> {
            if (node.loop !== loops.lastOrNull()) source.reject(node, "Labelled loop jump")
            Jump(node is IrBreak, source.at(node))
        }
        is IrReturn -> {
            if (node.returnTargetSymbol != current.symbol) source.reject(node, "Non-local return")
            val value = expr(node.value)
            if (current != fn && value.type is Type.View)
                throw Rejection(Diagnostic(Stage.OWNERSHIP, "KRS-LIFETIME", "Cannot return a borrowed callback result", value.site))
            Return(value.asType(resultType), source.at(node))
        }
        is IrExpression -> expr(node)
        else -> source.reject(node, "Unsupported statement")
    }

    private fun raise(node: IrExpression, site: SourceSpan): Expr {
        handlers[(node as? IrGetValue)?.symbol]?.let { (kind, slot) ->
            return Expr.Raise(kind, Expr.Read(slot, site), site, slot)
        }
        val ctor = node as? IrConstructorCall ?: source.reject(node, "Expected a direct exception constructor")
        val name = ctor.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()
        val tag = exceptionTypes[name] ?: source.reject(node, "Unsupported exception $name")
        val message = ctor.arguments.filterNotNull()
        if (message.size > 1) source.reject(node, "Exception causes cannot retain objects")
        val value = message.firstOrNull()?.let(::expr) ?: Expr.Literal(
            if(tag==Fault.NOT_IMPLEMENTED)"An operation is not implemented." else "null", Type.TEXT, site)
        if (value.type != Type.TEXT) throw Rejection(Diagnostic(Stage.OWNERSHIP, "KRS-EXCEPTION-PAYLOAD",
            "An exception cannot carry a borrowed view, region entry or resource", value.site))
        return Expr.Raise(tag, value, site)
    }

    private fun expr(node: IrExpression): Expr {
        val site = source.at(node)
        if (node is IrGetField) constant(node.symbol.owner.fqNameWhenAvailable?.asString(),site)?.let { return it }
        return when (node) {
            is IrTry -> guarded(node)
            is IrThrow -> raise(node.value,site)
            is IrReturn, is IrBreakContinue -> Expr.Exit(statement(node), Type.UNIT)
            is IrConst -> literal(node, source)
            is IrVararg -> {
                val ty = records.type(node.type,node,source) as? Type.Array ?: source.reject(node, "Expected an array")
                if (node.elements.size == 1 && node.elements.first() is IrSpreadElement)
                    return expr((node.elements.first() as IrSpreadElement).expression)
                Expr.ArrayOf(node.elements.map { expr(it as? IrExpression ?: source.reject(node,"Mixed spread")).asType(ty.element) },ty,site)
            }
            is IrStringConcatenation -> {
                val args = node.arguments.map(::expr)
                StandardLibrary.requireCapability(Capability.ALLOC, "String interpolation", site)
                Expr.Library("concat", args, args.map { Pass.READ }, Type.Std(Shape.TEXT), site)
            }
            is IrGetValue -> if(node.symbol in names)throw Rejection(Diagnostic(Stage.CONTRACT,"KRS-REFLECTION",
                "An unbound declaration token only supports static name lookup",site))
            else Expr.Read(slots[node.symbol] ?: source.reject(node, "Unknown local"), site)
            is IrSetValue -> {
                val slot = slots[node.symbol] ?: source.reject(node, "Unknown local")
                Expr.Store(Place.Local(slot), expr(node.value).asType(slot.type), site)
            }
            is IrWhen -> branch(node)
            is IrFunctionExpression -> if(node.function.isSuspend) synchronousBlock(node) else lambda(node)
            is IrRichPropertyReference -> property(node)
            is IrClassReference -> {
                val klass=node.classType
                val name=klass.classOrNull?.owner?.fqNameWhenAvailable?.asString()
                    ?: source.reject(node,"An unresolved class has no static token")
                if(klass.classOrNull?.owner?.kind==org.jetbrains.kotlin.descriptors.ClassKind.ANNOTATION_CLASS || name in exceptionTypes)
                    return Expr.Literal(name,Type.Std(Shape.KCLASS),site)
                val ty=records.type(klass,node,source)
                if (ty !in scalarTypes.values && ty!=Type.TEXT && ty !is Type.Object)
                    source.reject(node,"Only concrete scalar or final-class tokens are supported")
                Expr.Literal(name,Type.Std(Shape.KCLASS,listOf(ty)),site)
            }
            is IrGetEnumValue -> {
                val kind=records.type(node.type,node,source) as? Type.Std ?: source.reject(node,"Unknown enum type")
                val key=node.symbol.owner.name.asString()
                val index=if(kind.shape==Shape.PADDING)listOf("PRESENT","ABSENT","PRESENT_OPTIONAL","ABSENT_OPTIONAL").indexOf(key)
                    else enumNames[kind.shape]?.indexOf(key) ?: -1
                if(index<0)source.reject(node,"No enum projection for $key")
                callTrace?.add("${node.type.classOrNull?.owner?.fqNameWhenAvailable}.$key")
                Expr.Literal(enumValue(kind.shape,index),kind,site)
            }
            is IrGetObjectValue -> if (node.symbol in records.contextKeys)
                Expr.Literal(records.contextKeys.getValue(node.symbol),Type.Std(Shape.CTX_KEY),site)
            else if(node.symbol.owner.fqNameWhenAvailable?.asString()=="kotlin.coroutines.ContinuationInterceptor.Key")
                Expr.Literal(-1,Type.Std(Shape.CTX_KEY),site)
            else if(node.symbol.owner.fqNameWhenAvailable?.asString()=="kotlin.random.Random.Default"){
                StandardLibrary.requireCapability(Capability.STD,"Random.Default",site)
                Expr.Library("randomDefault",emptyList(),emptyList(),Type.Std(Shape.RANDOM),site)
            }
            else if(node.symbol.owner.fqNameWhenAvailable?.asString()=="kotlin.io.encoding.Base64.Default")
                Expr.Literal(0,Type.Std(Shape.BASE64),site)
            else if(node.symbol.owner.fqNameWhenAvailable?.asString()=="kotlin.time.Clock.System") {
                StandardLibrary.requireCapability(Capability.STD,"Clock.System",site)
                Expr.Library("time.systemClock",emptyList(),emptyList(),Type.Std(Shape.CLOCK),site)
            }
            else if (node.symbol.owner.fqNameWhenAvailable?.asString()=="kotlin.time.TimeSource.Monotonic")
                Expr.Library("emptyContext",emptyList(),emptyList(),Type.Std(Shape.MONOTONIC),site)
            else if (node.symbol.owner.fqNameWhenAvailable?.asString()=="kotlin.coroutines.EmptyCoroutineContext")
                Expr.Library("emptyContext",emptyList(),emptyList(),Type.Std(Shape.CONTEXT),site)
                else if (records.type(node.type, node, source) == Type.UNIT) Expr.Literal(Unit, Type.UNIT, site)
                else source.reject(node, "Unsupported object reference")
            is IrConstructorCall -> {
                val nativeType = node.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()
                callTrace?.add("$nativeType.<init>("+node.symbol.owner.parameters.joinToString(",") {
                    it.type.classOrNull?.owner?.name?.asString()?:"T" }+")")
                if(node.type.classOrNull in records.identityInterceptors)
                    return Expr.Library("newIdentity",emptyList(),emptyList(),Type.Std(Shape.INTERCEPTOR),site)
                if(node.type.classOrNull in records.observables)
                    return Expr.Library("delegate.value",listOf(expr(node.arguments.single()!!)),listOf(Pass.COPY),Type.Std(Shape.DELEGATE),site)
                if(node.type.classOrNull?.owner?.kind==org.jetbrains.kotlin.descriptors.ClassKind.ANNOTATION_CLASS && !records.specialize){
                    val values=node.arguments.mapIndexed { i,it->
                        val param=node.symbol.owner.parameters[i]
                        if(it==null && param.varargElementType!=null)
                            Expr.ArrayOf(emptyList(),records.type(param.type,node,source) as Type.Array,site)
                        else if (it!=null)expr(it)
                        else annotationDefault(nativeType,param.name.asString(),node)
                    }
                    val args=listOf(Expr.Literal(nativeType!!,Type.TEXT,site))+values
                    return Expr.Library("annotation",args,args.map{byValue(it.type)},Type.Std(Shape.ANNOTATION,values.map{it.type}),site)
                }
                if(nativeType=="kotlin.reflect.KTypeProjection"){
                    val pair=node.arguments.map{expr(it!!)}
                    return Expr.Library("reflect.projection",pair,pair.map{byValue(it.type)},Type.Std(Shape.PROJECTION),site)
                }
                if(node.type.classOrNull in records.wrappers)return expr(node.arguments.single()!!)
                records.repeatIterators[node.type.classOrNull]?.let {
                    return Expr.Library("member.repeatIterator",listOf(literal(it,source)),listOf(Pass.COPY),
                        Type.Std(Shape.ITERATOR,listOf(Type.INT)),site)
                }
                records.fixedClocks[node.type.classOrNull]?.let {return Expr.Literal(it,Type.Std(Shape.TEST_TIME),site)}
                if(nativeType=="kotlin.time.TestTimeSource")return Expr.Literal(0L,Type.Std(Shape.TEST_TIME),site)
                if(nativeType=="kotlin.Any" && !records.specialize) {
                    StandardLibrary.requireCapability(Capability.ALLOC,nativeType,site)
                    return Expr.Library("newIdentity",emptyList(),emptyList(),Type.Std(Shape.IDENTITY),site)
                }
                if(nativeType=="kotlin.KotlinVersion"){
                    val values=node.arguments.filterNotNull().map(::expr)
                    return Expr.Library("member.version",values,values.map{Pass.COPY},Type.Std(Shape.VERSION),site,fault=Fault.ARGUMENT)
                }
                if(nativeType=="kotlin.collections.IndexedValue" || nativeType=="kotlin.time.TimedValue")
                    return Expr.PairOf(expr(node.arguments[0]!!),expr(node.arguments[1]!!),records.type(node.type,node,source) as Type.PairOf,site)
                if(nativeType=="kotlin.DeepRecursiveFunction")return deepFunction(node)
                if(nativeType in exceptionTypes && !records.specialize){
                    StandardLibrary.requireCapability(Capability.STD,nativeType!!,site)
                    if(exceptionTypes[nativeType]==Fault.CANCELLED) {
                        val msg=node.arguments.singleOrNull()?.let(::expr) ?: Expr.Literal(null,Type.NULL,site)
                        return Expr.Library("cancelError",listOf(msg.asType(Type.Optional(Type.TEXT))),listOf(Pass.COPY),Type.Std(Shape.CANCEL_ERROR),site)
                    }
                    val label=Expr.Literal(nativeType,Type.TEXT,site)
                    val actual=node.arguments.filterNotNull().map(::expr)
                    val cause=actual.lastOrNull()?.takeIf { it.type==Type.Std(Shape.EXCEPTION_OBJECT) }
                    val message=actual.firstOrNull()?.takeUnless { it===cause } ?:
                        if(nativeType=="kotlin.NotImplementedError" && actual.isEmpty())
                            Expr.Literal("An operation is not implemented.",Type.TEXT,site)
                        else Expr.Literal(null,Type.NULL,site)
                    if(actual.size>1 && cause==null || message.type !in listOf(Type.TEXT,Type.NULL))
                        source.reject(node,"A stored error cannot retain a borrowed payload")
                    val inputs=listOfNotNull(label,message.asType(Type.Optional(Type.TEXT)),cause)
                    return Expr.Library("newException",inputs,inputs.map{byValue(it.type)},Type.Std(Shape.EXCEPTION_OBJECT),site)
                }
                if(nativeType=="kotlin.concurrent.atomics.AtomicReference"){
                    val cell=records.type(node.type,node,source) as Type.Std
                    if(cell.args.single() is Type.Optional)source.rejectAtomic(node)
                    return Expr.Library("atomic",listOf(expr(node.arguments.single()!!)),listOf(Pass.COPY),cell,site)
                }
                if (nativeType in setOf("kotlin.concurrent.atomics.AtomicArray","kotlin.concurrent.atomics.AtomicIntArray",
                        "kotlin.concurrent.atomics.AtomicLongArray")){
                    val ty=records.type(node.type,node,source) as Type.Std
                    val initial=expr(node.arguments.single()!!)
                    StandardLibrary.requireCapability(Capability.ALLOC,nativeType!!,site)
                    if (ty.args[0] is Type.Optional)source.rejectAtomic(node)
                    return if (initial.type==Type.INT) Expr.Library("member.atomicSize",listOf(initial),listOf(Pass.COPY),
                        ty,site,fault=Fault.ARGUMENT)
                    else Expr.Library("member.atomicItems",listOf(initial),listOf(Pass.READ),ty,site)
                }
                if(nativeType=="kotlin.text.Regex") return patternLiteral(node.arguments.toList(),site)
                if (nativeType=="kotlin.Triple") {
                    val args=node.arguments.map { expr(it!!) }
                    return Expr.Library("triple",args,args.map { byValue(it.type) },records.type(node.type,node,source),site)
                }
                if (nativeType=="kotlin.text.unicode.CodePoint")
                    return Expr.Library("newPoint",listOf(expr(node.arguments.single()!!)),listOf(Pass.COPY),
                        Type.Std(Shape.CODE_POINT),site,fault=Fault.ARGUMENT)
                if (nativeType in setOf("kotlin.concurrent.atomics.AtomicInt","kotlin.concurrent.atomics.AtomicLong","kotlin.concurrent.atomics.AtomicBoolean"))
                    return Expr.Library("atomic",listOf(expr(node.arguments.single()!!)),listOf(Pass.COPY),
                        records.type(node.type,node,source),site)
                if (nativeType in setOf("java.util.ArrayList","kotlin.collections.ArrayList","kotlin.collections.ArrayDeque",
                        "java.util.HashSet","kotlin.collections.HashSet", "java.util.LinkedHashSet","kotlin.collections.LinkedHashSet",
                        "java.util.LinkedHashMap","java.util.HashMap","kotlin.collections.LinkedHashMap","kotlin.collections.HashMap")) {
                    val args = node.arguments.filterNotNull().map(::expr)
                    StandardLibrary.requireCapability(Capability.ALLOC,nativeType!!,site)
                    val container=records.type(node.type,node,source)
                    if(args.size==1 && args[0].type!=Type.INT){
                        val copy=when(container){
                            is Type.Array -> container.element.copyable
                            is Type.Std -> container.args.all { it.copyable }
                            else -> false
                        }
                        if(!copy)source.reject(node,"Collection copy requires Copy elements")
                        return Expr.Library(if ((container as? Type.Std)?.shape==Shape.SET)"member.distinctCopy" else "member.copy",
                            args,listOf(Pass.READ),container,site)
                    }
                    if(args.isNotEmpty())return Expr.Library("member.allocate",args,args.map {Pass.COPY},container,site,fault=Fault.ARGUMENT)
                    return Expr.Library("allocate",args,args.map { Pass.COPY },records.type(node.type,node,source),site)
                }
                if (nativeType=="kotlin.Array" || nativeType?.startsWith("kotlin.") == true && nativeType.endsWith("Array") &&
                    nativeType.removePrefix("kotlin.").removeSuffix("Array") in scalarTypes) {
                    val args = node.arguments.filterNotNull().map(::expr)
                    StandardLibrary.requireCapability(Capability.ALLOC,nativeType,site)
                    return Expr.Library("newArray",args,args.map { byValue(it.type) },records.type(node.type,node,source),site)
                }
                if(nativeType in setOf("kotlin.ranges.LongRange","kotlin.ranges.CharRange","kotlin.ranges.UIntRange",
                    "kotlin.ranges.ULongRange","kotlin.text.unicode.CodePointRange"))
                    return Expr.Library("range",node.arguments.map{expr(it!!)},listOf(Pass.COPY,Pass.COPY),records.type(node.type,node,source),site)
                if (nativeType == "kotlin.ranges.IntRange") return Expr.Library("range",
                    node.arguments.map { expr(it!!) }, listOf(Pass.COPY, Pass.COPY), Type.Std(Shape.RANGE),site)
                if (node.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() in setOf("java.lang.StringBuilder", "kotlin.text.StringBuilder")) {
                    StandardLibrary.requireCapability(Capability.ALLOC, "StringBuilder", site)
                    val args = node.arguments.filterNotNull().map(::expr)
                    return Expr.Library("builder", args, args.map { Pass.READ }, Type.Std(Shape.BUILDER), site)
                }
                if ((node.symbol.owner.parent as? IrClass)?.fqNameWhenAvailable?.asString() == "kotlin.Pair") {
                    val type = records.type(node.type, node, source) as Type.PairOf
                    return Expr.PairOf(expr(node.arguments[0]!!).asType(type.first),
                        expr(node.arguments[1]!!).asType(type.second), type, site)
                }
                val cls = node.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()
                val cargo = records.bindings?.cargo
                if (cls?.substringBeforeLast('.') == "rust" && cargo != null)
                    cargo.constructors[cls.substringAfterLast('.')]?.let { i ->
                        return external(node, i, node.arguments.map { expr(it ?: source.reject(node, "Missing field")) })
                    }
                val record = records.constructors[node.symbol] ?: source.reject(node, "Unknown constructor")
                construct(record, node.arguments, null, site)
            }
            is IrGetField -> Expr.Load(member(node), site)
            is IrSetField -> {
                val field = member(node)
                Expr.Store(field, expr(node.value).asType(field.type), site)
            }
            is IrCall -> call(node)
            is IrTypeOperatorCall -> {
                if(node.operator==IrTypeOperator.CAST && node.argument is IrGetValue &&
                    node.argument.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()=="kotlin.Function"){
                    val callable=expr(node.argument)
                    if(callable.type is Type.Callback && callable.type==records.type(node.typeOperand,node,source))
                        return callable
                    source.reject(node,"Cannot recover a different callback signature")
                }
                if(node.operator==IrTypeOperator.INSTANCEOF && !node.argument.type.isNullable() &&
                    node.typeOperand.classOrNull?.owner?.fqNameWhenAvailable?.asString() in
                        setOf("kotlin.collections.RandomAccess","java.util.RandomAccess") &&
                    node.argument.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() in
                        setOf("kotlin.collections.ArrayList","java.util.ArrayList"))
                    return Expr.Library("member.randomAccess",listOf(expr(node.argument)),listOf(Pass.READ),Type.BOOL,site)
                if(node.operator==IrTypeOperator.SAM_CONVERSION && node.argument is IrFunctionExpression &&
                    node.typeOperand.classOrNull?.owner?.fqNameWhenAvailable?.asString() in
                    setOf("kotlin.properties.ReadOnlyProperty","kotlin.properties.PropertyDelegateProvider")){
                    val provider=node.typeOperand.classOrNull!!.owner.name.asString()=="PropertyDelegateProvider"
                    val closure=lambda(node.argument as IrFunctionExpression,expected=Type.Callback(
                        listOf(Type.NULL,Type.Std(Shape.PROP_KEY)),Type.INT))
                    return Expr.Library("delegate.action",listOf(closure),listOf(Pass.MOVE),
                        Type.Std(if(provider)Shape.PROVIDER else Shape.READ_ONLY),site)
                }
                if(node.operator==IrTypeOperator.CAST && node.typeOperand.classOrNull?.owner?.fqNameWhenAvailable?.asString()=="kotlin.text.MatchNamedGroupCollection"){
                    val groups=expr(node.argument)
                    if((groups.type as? Type.View)?.target!=Type.Std(Shape.MATCH))source.reject(node,"Expected known regex groups")
                    return groups
                }
                if(node.operator==IrTypeOperator.SAM_CONVERSION && node.argument is IrFunctionExpression &&
                    node.typeOperand.classOrNull?.owner?.fqNameWhenAvailable?.asString() in
                    setOf("java.lang.AutoCloseable","kotlin.AutoCloseable"))
                    return lambda(node.argument as IrFunctionExpression,expected=Type.Callback(emptyList(),Type.UNIT))
                if (node.operator==IrTypeOperator.IMPLICIT_CAST &&
                    node.typeOperand.classOrNull?.owner?.fqNameWhenAvailable?.asString()=="kotlin.Any") {
                    val value=expr(node.argument)
                    if (value.type==Type.Std(Shape.BUILDER) || value.type in scalarTypes.values || value.type==Type.TEXT ||
                        (value.type as? Type.Std)?.shape==Shape.KCLASS ||
                        value.type.ownedText || (value.type as? Type.Std)?.shape in setOf(Shape.UUID,Shape.MARK))
                        return value
                    source.reject(node,"Any requires a concrete representable value")
                }
                if (node.operator == IrTypeOperator.IMPLICIT_NOTNULL ||
                    node.operator == IrTypeOperator.IMPLICIT_CAST && node.argument.type.isNullable() &&
                        !node.typeOperand.isNullable() && node.argument.type.classOrNull == node.typeOperand.classOrNull) {
                    val value=expr(node.argument)
                    val expected=records.type(node.typeOperand,node,source)
                    if ((value.type as? Type.View)?.target==expected)return value
                    if (value.type==expected && value.type !is Type.Optional) return value
                    if ((value.type as? Type.Optional)?.element==expected) return Expr.Unwrap(value,expected,site)
                    source.reject(node,"No non-null conversion from ${value.type} to $expected")
                }
                if (node.operator in setOf(IrTypeOperator.SAM_CONVERSION,IrTypeOperator.IMPLICIT_CAST) &&
                    (node.type.classOrNull?.owner?.fqNameWhenAvailable?.asString() in setOf("kotlin.Comparator","java.util.Comparator") ||
                        node.typeOperand.classOrNull?.owner?.fqNameWhenAvailable?.asString() in setOf("kotlin.Comparator","java.util.Comparator"))) {
                    val signature=records.type(node.typeOperand,node,source) as? Type.Callback
                    if(node.argument is IrFunctionExpression && signature!=null)
                        return lambda(node.argument as IrFunctionExpression,expected=signature)
                    return expr(node.argument)
                }
                if (node.operator != IrTypeOperator.IMPLICIT_COERCION_TO_UNIT) source.reject(node, "Unsupported conversion ${node.operator} to ${node.type.classOrNull?.owner?.name}")
                (node.argument as? IrTry)?.let { return guarded(it, discard = true) }
                Expr.Block(listOf(expr(node.argument)), Expr.Literal(Unit, Type.UNIT, site), site)
            }
            is IrBlock -> {
                val items = node.statements.map(::statement)
                val last = items.lastOrNull()
                when {
                    last !is Expr -> Expr.Block(items, Expr.Literal(Unit, Type.UNIT, site), site)
                    else -> Expr.Block(items.dropLast(1), last, site)
                }
            }
            else -> source.reject(node, "Unsupported expression: ${node.javaClass.simpleName.removeSuffix("Impl")}")
        }
    }

    private fun guarded(node: IrTry, discard: Boolean = false): Expr {
        val type = if (discard || node.type.isNothing()) Type.UNIT else records.type(node.type, node, source)
        if (type.hasCallback) source.reject(node, "Callback result of try")
        fun arm(value: IrExpression): Expr {
            val e = expr(value)
            if (e.type is Type.View) source.reject(value, "A borrowed try result needs a single proven origin")
            return if (type == Type.UNIT && e.type != Type.UNIT)
                Expr.Block(listOf(e), Expr.Literal(Unit, Type.UNIT, e.site), e.site)
            else e.asType(type)
        }
        val body = arm(node.tryResult)
        val catches = node.catches.map { clause ->
            val p = clause.catchParameter
            val name = p.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()
            val tag = exceptionTypes[name] ?: source.reject(p, "Unsupported catch type $name")
            val slot = Slot(nextSlot++, Type.TEXT, source.at(p), p.name.asString())
            handlers[p.symbol] = tag to slot
            Handler(tag, slot, arm(clause.result))
        }
        return Expr.Try(body, catches, node.finallyExpression?.let(::expr), type, source.at(node))
    }

    /** Each step returns (done/next/rejected, value or next argument, additive continuation).
     * Only tail calls and a constant addition after a call are representable. */
    private fun deepFunction(node:IrConstructorCall):Expr {
        val site=source.at(node)
        StandardLibrary.requireCapability(Capability.ALLOC,"DeepRecursiveFunction",site)
        val fn=(node.arguments.singleOrNull() as? IrFunctionExpression)?.function
            ?:source.reject(node,"Expected a literal recursive block")
        val param=fn.parameters.last()
        if(records.type(param.type,param,source)!=Type.INT || records.type(fn.returnType,fn,source)!=Type.INT)
            source.reject(node,"The explicit frame representation supports Int arguments and results")
        val input=Slot(nextSlot++,Type.INT,source.at(param),param.name.asString())
        slots[param.symbol]=input
        val frame=Type.Std(Shape.TRIPLE,listOf(Type.INT,Type.INT,Type.INT))
        fun recursive(e:IrExpression?):Boolean = e is IrCall &&
            e.symbol.owner.fqNameWhenAvailable?.asString()=="kotlin.DeepRecursiveScope.callRecursive"
        fun step(e:IrExpression):Expr {
            if(e is IrWhen){
                val branches=e.branches
                if(branches.lastOrNull() !is IrElseBranch)source.reject(e,"Expected a terminal branch")
                var value=step(branches.last().result)
                for(branch in branches.dropLast(1).asReversed())
                    value=Expr.Branch(expr(branch.condition),step(branch.result),value,frame,source.at(branch))
                return value
            }
            if(e is IrBlock && e.statements.size==1 && e.statements.first() is IrExpression)
                return step(e.statements.first() as IrExpression)
            val call=e as? IrCall
            if(call?.symbol?.owner?.fqNameWhenAvailable?.asString()=="kotlin.DeepRecursiveScope.invoke"){
                traceCall(call)
                // Preserve evaluation and ownership of both operands. This
                // forbidden overload signals a failure at the invocation site.
                val other=expr(call.arguments[1]!!)
                if(other.type!=Type.Std(Shape.DEEP_FUNCTION))source.reject(call,"Expected a bound deep function")
                val argument=expr(call.arguments.last()!!).asType(Type.INT)
                return Expr.Library("deepForbidden",listOf(other,argument),listOf(Pass.READ,Pass.COPY),frame,site)
            }
            val add=call?.symbol?.owner?.fqNameWhenAvailable?.asString()=="kotlin.Int.plus" &&
                recursive(call.arguments.firstOrNull())
            val recur=if(add)call!!.arguments.first() as IrCall else if(recursive(call))call else null
            if(recur!=null)traceCall(recur)
            val delta=if(add) (call!!.arguments.last() as? IrConst)?.value as? Int
                ?: source.reject(e,"A deferred addition must be a constant") else 0
            val value=expr(if(recur!=null)recur.arguments.last()!! else e).asType(Type.INT)
            if (recur!=null && recur.arguments.size>2) {
                val target=expr(recur.arguments[1]!!)
                if(target.type!=Type.Std(Shape.DEEP_FUNCTION))
                    source.reject(recur,"Expected a statically bound deep function")
                return Expr.Library("deepForward",listOf(target,value,Expr.Literal(delta,Type.INT,site)),
                    listOf(Pass.MUT,Pass.COPY,Pass.COPY),frame,site)
            }
            return Expr.Library("triple",listOf(Expr.Literal(if(recur!=null)1 else 0,Type.INT,site),value,
                Expr.Literal(delta,Type.INT,site)),List(3){Pass.COPY},frame,site)
        }
        val body=(fn.body as? IrBlockBody)?.statements?.singleOrNull() as? IrExpression
            ?:source.reject(fn,"Expected an expression body for the recursive block")
        val closure=Expr.Lambda(input.index,listOf(input),listOf(Return(step(if(body is IrReturn)body.value else body),site)),
            Type.Callback(listOf(Type.INT),frame),site)
        return Expr.Library("syncBlock",listOf(closure),listOf(Pass.MOVE),Type.Std(Shape.DEEP_FUNCTION),site)
    }

    private fun synchronousBlock(node:IrFunctionExpression):Expr {
        val action=node.function
        val params=action.parameters.map { records.type(it.type,it,source) }
        val output=records.type(action.returnType,node,source)
        if(params.size>1 || params.any { !it.copyable } || !output.copyable)
            source.reject(node,"Synchronous coroutine blocks require scalar inputs and output")
        val closure=lambda(node,expected=Type.Callback(params,output),synchronous=true)
        return Expr.Library("syncBlock",listOf(closure),listOf(Pass.MOVE),Type.Std(Shape.SYNC_BLOCK,params+output),source.at(node))
    }

    private fun lambda(node: IrFunctionExpression, task: TaskKind? = null, expected:Type.Callback?=null, synchronous:Boolean=false): Expr.Lambda {
        val function = node.function
        if (!synchronous && (function.isSuspend && task?.async != true || function.parameters.any { it.kind != IrParameterKind.Regular }))
            source.reject(node, "Suspend lambdas must run inside an explicit task")
        val type = if (task != null) Type.Callback(emptyList(), Type.UNIT)
            else expected ?: records.type(node.type, node, source) as? Type.Callback ?: source.reject(node, "Expected a function type")
        val first = nextSlot
        val parameters = function.parameters.mapIndexed { i, p ->
            Slot(nextSlot++, type.inputs[i], source.at(p), p.name.asString()).also { slots[p.symbol] = it }
        }
        val outer = current
        val previous = resultType
        current = function
        resultType = type.result
        val statements = try {
            when (val body = function.body) {
                is IrBlockBody -> body.statements.map(::statement)
                is IrExpressionBody -> listOf(Return(expr(body.expression).asType(type.result), source.at(body)))
                else -> source.reject(node, "Missing closure body")
            }
        } finally {
            current = outer
            resultType = previous
        }
        return Expr.Lambda(first, parameters, statements, type, source.at(node))
    }

    private fun property(node: IrRichPropertyReference): Expr.Bound {
        val property = node.reflectionTargetSymbol?.owner as? IrProperty ?: source.reject(node, "Missing property target")
        val receiver = expr(node.boundValues.singleOrNull() ?: source.reject(node, "Expected a bound property"))
        val type = records.type(node.type, node, source) as? Type.Property ?: source.reject(node, "Expected a property reference")
        val field = property.backingField?.let { records.fields[it.symbol] }
        fun accessor(fn: IrSimpleFunction?): SymbolId? {
            if (fn == null || fn.symbol in records.accessors) return null
            val target = symbols[fn.symbol] ?: source.reject(node, "Unknown property accessor")
            reference(target.id, source.at(node))
            return target.id
        }
        val get = accessor(property.getter)
        val set = if (type.mutable) accessor(property.setter) else null
        if (field == null && (get == null || type.mutable && set == null)) source.reject(node, "No accessor implementation")
        return Expr.Bound(receiver, field, get, set, type, source.at(node))
    }

    /** Delegate metadata must be a statically resolved property literal.
     * A receiver expression with side effects cannot be discarded. */
    private fun delegate(node:IrCall, set:Boolean):Expr {
        val site=source.at(node)
        val key=node.arguments[2] as? IrRichPropertyReference
            ?:source.reject(node,"Expected a static property key")
        val symbol=key.reflectionTargetSymbol?.owner as? IrProperty
            ?:source.reject(node,"Missing property declaration")
        if(key.boundValues.isNotEmpty())source.reject(key,"A bound key needs an explicit receiver lifetime")
        val ref=node.arguments.first()
        if(ref is IrRichPropertyReference && ref.boundValues.isEmpty()){
            val property=ref.reflectionTargetSymbol?.owner as? IrProperty ?: source.reject(ref,"Unknown field")
            val field=property.backingField?.let { records.fields[it.symbol] }
                ?:source.reject(ref,"Cannot prove a stored property without a backing field")
            if(!field.type.copyable)source.reject(node,"Delegated property reads need Copy or a declared loan")
            val place=Place.Member(expr(node.arguments[1]!!),field)
            return if(set)Expr.Store(place,expr(node.arguments.last()!!).asType(field.type),site)
                else Expr.Load(place,site)
        }
        if(node.arguments[1] !is IrConst || (node.arguments[1] as IrConst).value!=null)
            source.reject(node,"Only a null delegation owner is supported here")
        val receiver=expr(ref!!)
        val type=receiver.type
        val value=if(set)listOf(expr(node.arguments.last()!!)) else emptyList()
        if(type is Type.Std && type.shape in setOf(Shape.DELEGATE,Shape.OBSERVE,Shape.VETO,Shape.READ_ONLY,Shape.PROVIDER)){
            val keyName=Expr.Literal(symbol.name.asString(),Type.TEXT,site)
            val operation=when{
                type.shape==Shape.PROVIDER || type.shape==Shape.READ_ONLY->"read"
                !set->"get"
                type.shape==Shape.OBSERVE->"observe"
                type.shape==Shape.VETO->"veto"
                else->"set"
            }
            val args=listOf(receiver,keyName)+value
            return Expr.Library("delegate.$operation",args,listOf(if(operation=="get")Pass.READ else Pass.MUT)+
                args.drop(1).map{Pass.COPY},if(set)Type.UNIT else Type.INT,site,
                fault=if(operation=="get")Fault.STATE else null)
        }
        if(type is Type.Property)return Expr.Invoke(receiver,value,if(set)Type.UNIT else type.value,site)
        if(type is Type.Std && type.shape==Shape.LOCAL_LAZY && !set)
            return Expr.Library("forceLazy",listOf(receiver),listOf(Pass.MUT),Type.INT,site)
        if(type is Type.Std && type.shape==Shape.MAP && type.args==listOf(Type.TEXT,Type.INT)){
            val args=listOf(receiver,Expr.Literal(symbol.name.asString(),Type.TEXT,site))+value
            if(set)return Expr.Library("set",args,listOf(Pass.MUT,Pass.COPY,Pass.COPY),Type.UNIT,site)
            return Expr.Library("lookupValue",args,listOf(Pass.READ,Pass.COPY),Type.INT,site,fault=Fault.NO_ELEMENT)
        }
        source.reject(node,"Unverified property delegate")
    }

    private fun branch(node: IrWhen): Expr {
        val type = if (node.type.isNothing()) Type.UNIT else records.type(node.type, node, source)
        if (type.hasCallback) source.reject(node, "A conditional callback needs a common concrete representation")
        val unit = Expr.Literal(Unit, Type.UNIT, source.at(node))
        fun arm(e: IrExpression): Expr {
            if (e is IrReturn || e is IrBreakContinue) return Expr.Exit(statement(e), type)
            val value = expr(e)
            if (value.type is Type.View) source.reject(e, "Conditional borrowed results need a single proven origin")
            return if (type == Type.UNIT && value.type != Type.UNIT) Expr.Block(listOf(value), unit, value.site)
                else value.asType(type)
        }
        var other: Expr? = if (type == Type.UNIT) unit else null
        for (branch in node.branches.asReversed()) {
            val result = arm(branch.result)
            other = if (branch is IrElseBranch) result else Expr.Branch(expr(branch.condition), result,
                other ?: source.reject(node, "Missing else branch"), type, source.at(node))
        }
        return other ?: source.reject(node, "Empty conditional")
    }

    private fun member(node: IrFieldAccessExpression): Place.Member {
        val field = records.fields[node.symbol] ?: source.reject(node, "Unsupported field")
        return Place.Member(expr(node.receiver ?: source.reject(node, "Static field")), field)
    }

    private fun construct(record: Record, args: List<IrExpression?>, copyOf: Expr?, site: SourceSpan): Expr {
        val fields = record.fields.filter { it.parameter != null }.sortedBy { it.parameter }
        val values = args.mapIndexed { i, arg -> arg?.let { expr(it).asType(fields[i].type) } }
        val actual = if (copyOf != null) values else values.mapIndexed { i, arg ->
            arg ?: Expr.Literal(null, Type.NULL, site).asType(fields[i].type)
        }
        return Expr.New(record, actual, copyOf, site)
    }

    /** Substitute a direct inline block in this control-flow graph, so non-local returns
     * still target the Kotlin caller. Bind the receiver exactly once. */
    private fun inlineScope(node: IrCall, fq: String): Expr {
        val site = source.at(node)
        val lambda = (node.arguments.lastOrNull() as? IrFunctionExpression)?.function
            ?: source.reject(node, "An inline scope requires a literal lambda")
        val prefix = mutableListOf<Statement>()
        val builder = fq in setOf("kotlin.collections.buildList","kotlin.collections.buildMap",
            "kotlin.collections.buildSet","kotlin.text.buildString")
        val receiver = if (builder) {
            StandardLibrary.requireCapability(Capability.ALLOC, fq, site)
            val type = if (fq=="kotlin.text.buildString") Type.Std(Shape.BUILDER) else records.type(node.type,node,source)
            val capacity=node.arguments.dropLast(1).filterNotNull().map(::expr)
            Expr.Library("newBuilder",capacity,capacity.map { Pass.COPY },type,site,
                fault=if(capacity.isEmpty()) null else Fault.ARGUMENT)
        } else if (node.arguments.size == 2) expr(node.arguments.first()!!) else null
        val recover = fq == "kotlin.getOrElse" || fq == "kotlin.recover"
        val exception = if (recover) lambda.parameters.singleOrNull()?.let {
            val slot = Slot(nextSlot++,Type.TEXT,site,"error")
            handlers[it.symbol] = Fault.THROWABLE to slot
            slot
        } else null
        val value = receiver?.takeUnless { recover }?.let {
            if (it is Expr.Read && !it.type.copyable) it.slot
            else Slot(nextSlot++, it.type, it.site, "receiver").also { slot -> prefix += Bind(slot,it,it.site) }
        }
        if (value != null) lambda.parameters.singleOrNull()?.let { slots[it.symbol] = value }
        val body = (lambda.body as? IrBlockBody)?.statements ?: source.reject(node, "Expected inline body")
        val before = body.dropLast(1).map(::statement)
        val last = body.lastOrNull()
        val tail = when {
            last is IrReturn && last.returnTargetSymbol == lambda.symbol -> expr(last.value)
            last is IrExpression -> expr(last)
            last == null -> Expr.Literal(Unit, Type.UNIT, site)
            else -> Expr.Block(listOf(statement(last)), Expr.Literal(Unit, Type.UNIT, site), site)
        }
        val block = Expr.Block(before, tail, site)
        if (builder) {
            val built=Expr.Read(requireNotNull(value),site)
            val result=if (fq=="kotlin.text.buildString")
                Expr.Library("finishText",listOf(built),listOf(Pass.MOVE),Type.Std(Shape.TEXT),site) else built
            return Expr.Block(prefix+block,result,site)
        }
        if (fq in setOf("kotlin.time.measureTime","kotlin.time.measureTimedValue")) {
            StandardLibrary.requireCapability(Capability.STD,fq,site)
            if (value!=null && value.type!=Type.Std(Shape.MONOTONIC))
                source.reject(node,"Expected the monotonic time source")
            val clock=Slot(nextSlot++,Type.Std(Shape.TIMER),site,"start")
            prefix+=Bind(clock,Expr.Library("timerStart",emptyList(),emptyList(),clock.type,site),site)
            val elapsed=Expr.Library("elapsed",listOf(Expr.Read(clock,site)),listOf(Pass.MOVE),Type.Std(Shape.DURATION),site)
            if (fq=="kotlin.time.measureTime") return Expr.Block(prefix+block,elapsed,site)
            val output=Slot(nextSlot++,block.type,site,"timed")
            prefix+=Bind(output,block,site)
            return Expr.Block(prefix,Expr.PairOf(Expr.Read(output,site),elapsed,Type.PairOf(block.type,elapsed.type),site),site)
        }
        if (fq.endsWith(".use")) {
            val handle=value ?: source.reject(node,"Missing close receiver")
            val closeKind=when(handle.type){
                Type.Std(Shape.FILE)->"close"
                Type.Callback(emptyList(),Type.UNIT)->"closeCallback"
                else->source.reject(node,"Unverified close contract")
            }
            val close = Expr.Library(closeKind,listOf(Expr.Read(handle,site)),listOf(Pass.MOVE),Type.UNIT,site)
            return Expr.Block(prefix,Expr.Try(block,emptyList(),close,block.type,site),site)
        }
        if (fq == "kotlin.runCatching") {
            val ty = records.type(node.type,node,source)
            val slot = Slot(nextSlot++, Type.TEXT, site, "caught")
            val ok = Expr.Library("success", listOf(block), listOf(byValue(block.type)),ty,site)
            val failure = Expr.Library("failed", listOf(Expr.Read(slot,site)),listOf(Pass.READ),ty,site)
            val attempt = Expr.Try(ok,listOf(Handler(Fault.THROWABLE,slot,failure)),null,ty,site)
            return if (prefix.isEmpty()) attempt else Expr.Block(prefix,attempt,site)
        }
        if (recover) return Expr.Library(fq.substringAfterLast('.')+"#"+(exception?.index ?: 0),listOf(receiver!!,block),
            listOf(Pass.MOVE,byValue(block.type)), records.type(node.type,node,source), site)
        if (fq == "kotlin.apply" || fq == "kotlin.also")
            return Expr.Block(prefix + block, Expr.Read(value!!,site),site)
        return Expr.Block(prefix + before,tail,site)
    }

    // Evaluate a Result receiver exactly once and lower only the selected
    // callback at runtime. The normal CFG sees both the move and failure edges.
    private fun resultOperation(node: IrCall, name: String): Expr {
        val site=source.at(node)
        val value=expr(node.arguments[0]!!)
        val r=value.type as? Type.Std ?: source.reject(node,"Expected Result receiver")
        if (r.shape!=Shape.RESULT) source.reject(node,"Expected Result receiver")
        val item=r.args.single()
        val output=records.type(node.type,node,source)
        val temp=Slot(nextSlot++,r,site,"receiver")
        val input=Expr.Read(temp,site)
        fun pass(op:String,t:Type,mode:Pass) = Expr.Library(op,listOf(input),listOf(mode),t,site)
        fun invoke(index:Int, failure:Boolean): Expr {
            val lambda=(node.arguments[index] as? IrFunctionExpression)?.function
                ?: source.reject(node,"Expected an inline result lambda")
            val p=lambda.parameters.single()
            val arg=if (failure) pass("failureMessage",Type.TEXT,Pass.READ) else
                pass("successValue",item,if (item.copyable) Pass.READ else Pass.MOVE)
            val slot=Slot(nextSlot++,arg.type,site,"payload")
            slots[p.symbol]=slot
            if (failure) handlers[p.symbol]=Fault.THROWABLE to slot
            val body=(lambda.body as? IrBlockBody)?.statements ?: source.reject(node,"Expected inline body")
            val prefix=mutableListOf<Statement>(Bind(slot,arg,site))
            prefix+=body.dropLast(1).map(::statement)
            val last=body.lastOrNull()
            val tail=when {
                last is IrReturn && last.returnTargetSymbol==lambda.symbol -> expr(last.value)
                last is IrExpression -> expr(last)
                last==null -> Expr.Literal(Unit,Type.UNIT,site)
                else -> Expr.Block(listOf(statement(last)),Expr.Literal(Unit,Type.UNIT,site),site)
            }
            return Expr.Block(prefix,tail,site)
        }
        fun wrap(block: Expr, trap:Boolean): Expr {
            val ok=Expr.Library("success",listOf(block),listOf(byValue(block.type)),output,site)
            if(!trap)return ok
            val error=Slot(nextSlot++,Type.TEXT,site,"failure")
            val failed=Expr.Library("failed",listOf(Expr.Read(error,site)),listOf(Pass.READ),output,site)
            return Expr.Try(ok,listOf(Handler(Fault.THROWABLE,error,failed)),null,output,site)
        }
        val yes=when(name){
            "fold" -> invoke(1,false).asType(output)
            "map","mapCatching" -> wrap(invoke(1,false),name=="mapCatching")
            "onSuccess" -> {
                if(!item.copyable)source.reject(node,"onSuccess requires a borrowed payload contract")
                Expr.Block(listOf(invoke(1,false)),input,site)
            }
            else -> input
        }
        val no=when(name){
            "fold" -> invoke(2,true).asType(output)
            "recoverCatching" -> wrap(invoke(1,true),true)
            "onFailure" -> Expr.Block(listOf(invoke(1,true)),input,site)
            "map","mapCatching" -> pass("forwardFailure",output,Pass.MOVE)
            else -> input
        }
        return Expr.Block(listOf(Bind(temp,value,site)),
            Expr.Branch(pass("isSuccess",Type.BOOL,Pass.READ),yes,no,output,site),site)
    }

    private fun constant(path: String?, site: SourceSpan): Expr? {
        val key = path?.replace(".Companion.",".")?.replace("<get-","")?.removeSuffix(">")
        return when (key) {
            "kotlin.Int.MIN_VALUE" -> Expr.Literal(Int.MIN_VALUE,Type.INT,site)
            "kotlin.Int.MAX_VALUE" -> Expr.Literal(Int.MAX_VALUE,Type.INT,site)
            "kotlin.Long.MIN_VALUE" -> Expr.Literal(Long.MIN_VALUE,Type.LONG,site)
            "kotlin.Long.MAX_VALUE" -> Expr.Literal(Long.MAX_VALUE,Type.LONG,site)
            "kotlin.Double.NaN" -> Expr.Literal(Double.NaN,Type.Std(Shape.DOUBLE),site)
            "kotlin.Double.POSITIVE_INFINITY" -> Expr.Literal(Double.POSITIVE_INFINITY,Type.Std(Shape.DOUBLE),site)
            "kotlin.Double.NEGATIVE_INFINITY" -> Expr.Literal(Double.NEGATIVE_INFINITY,Type.Std(Shape.DOUBLE),site)
            else -> null
        }
    }

    /** Only defaults in the pinned library are known. Never evaluate an
     * arbitrary user-defined annotation initializer in the compiler. */
    private fun annotationDefault(owner:String?,name:String,node:IrConstructorCall):Expr {
        val site=source.at(node)
        fun text(value:String)=Expr.Literal(value,Type.TEXT,site)
        fun enum(shape:Shape,entry:String)=Expr.Literal(enumNames.getValue(shape).indexOf(entry),Type.Std(shape),site)
        return when("$owner.$name"){
            "kotlin.Deprecated.replaceWith" -> Expr.Library("annotation",
                listOf(text("kotlin.ReplaceWith"),text(""),Expr.ArrayOf(emptyList(),Type.Array(Type.TEXT),site)),
                listOf(Pass.COPY,Pass.COPY,Pass.MOVE),Type.Std(Shape.ANNOTATION,listOf(Type.TEXT,Type.Array(Type.TEXT))),site)
            "kotlin.Deprecated.level" -> enum(Shape.DEPRECATION,"WARNING")
            "kotlin.annotation.Retention.value" -> enum(Shape.RETENTION,"RUNTIME")
            "kotlin.DeprecatedSinceKotlin.warningSince","kotlin.DeprecatedSinceKotlin.errorSince",
            "kotlin.DeprecatedSinceKotlin.hiddenSince","kotlin.jvm.JvmExposeBoxed.jvmName" -> text("")
            "kotlin.jvm.JvmSuppressWildcards.suppress" -> Expr.Literal(true,Type.BOOL,site)
            else -> source.reject(node,"Unsupported annotation default $owner.$name")
        }
    }

    private fun traceCall(node: IrCall) {
        callTrace?.let { trace ->
            val target = node.symbol.owner
            val name=target.fqNameWhenAvailable?.asString()?.replace(".<get-", ".")?.removeSuffix(">")
            val parameters=target.parameters.joinToString(",") { p ->
                val type=p.varargElementType ?: p.type
                (if (p.varargElementType!=null) "*" else "") +
                    (type.classOrNull?.owner?.name?.asString() ?: "T")
            }
            trace += "$name($parameters)"
        }
    }

    private fun call(node: IrCall): Expr {
        traceCall(node)
        val site = source.at(node)
        intrinsics[node.symbol]?.let { name ->
            StandardLibrary.requireCapability(Capability.STD, name, site)
            val kind = when (name) {
                "yieldNow" -> return Expr.Pause(site)
                "runTask" -> TaskKind.LOCAL
                "runMigrating" -> TaskKind.MIGRATING
                "moveToWorker" -> TaskKind.MOVE
                "scopedWorker" -> TaskKind.SCOPED
                else -> source.reject(node, "Unknown intrinsic $name")
            }
            val block = node.arguments.last() as? IrFunctionExpression
                ?: source.reject(node, "A task needs a direct lambda to prove its captures and exclude reentry")
            val count = if (node.arguments.size > 1) expr(node.arguments.first()!!) else null
            return Expr.Task(kind, count, lambda(block, kind), site)
        }
        val receiver = node.arguments.firstOrNull() as? IrGetValue
        if (node.symbol.owner.name.asString() == "<get-message>" && receiver != null)
            handlers[receiver.symbol]?.let { return Expr.Read(it.second, site) }
        records.copies[node.symbol]?.let { record ->
            return construct(record, node.arguments.drop(1), expr(node.arguments.first()!!), site)
        }
        val fq = node.symbol.owner.fqNameWhenAvailable?.asString()
        if (fq=="kotlin.collections.MutableList.clear") {
            val view=node.arguments.singleOrNull() as? IrCall
            // MutableList.subList(...).clear() mutates the owner. Keep the
            // exclusive borrow until drain finishes and never copy the slice.
            if (view?.symbol?.owner?.fqNameWhenAvailable?.asString() in setOf(
                    "kotlin.collections.ArrayDeque.subList","kotlin.collections.MutableList.subList",
                    "java.util.ArrayList.subList","kotlin.collections.ArrayList.subList")) {
                traceCall(view!!)
                val inputs=view.arguments.map { expr(it!!) }
                if ((inputs[0].type as? Type.Array)?.list!=true)source.reject(view,"Expected an owned list")
                return Expr.Library("member.drain",inputs,listOf(Pass.MUT,Pass.COPY,Pass.COPY),Type.UNIT,site,fault=Fault.INDEX)
            }
        }
        if(fq in setOf("kotlin.properties.Delegates.observable","kotlin.properties.Delegates.vetoable","kotlin.properties.Delegates.notNull")){
            val values=node.arguments.drop(1).map{expr(it!!)}
            if(fq!!.endsWith("notNull")){
                if(node.typeArguments.firstOrNull()?.classOrNull?.owner?.name?.asString()!="Int")
                    source.reject(node,"notNull currently supports a concrete Int payload")
                return Expr.Library("delegate.unset",emptyList(),emptyList(),Type.Std(Shape.DELEGATE),site)
            }
            if(values.first().type!=Type.INT || values.size!=2)source.reject(node,"Unsupported observable payload")
            return Expr.Library("delegate.track",values,listOf(Pass.COPY,Pass.MOVE),
                Type.Std(if(fq.endsWith("vetoable"))Shape.VETO else Shape.OBSERVE),site)
        }
        if(fq!=null && (fq.startsWith("kotlin.properties.") ||
            node.arguments.firstOrNull()?.type?.classOrNull in records.observables) && node.arguments.getOrNull(2) is IrRichPropertyReference &&
            fq.substringAfterLast('.') in setOf("getValue","setValue","provideDelegate"))
            return delegate(node,fq.endsWith("setValue"))
        if(fq in setOf("kotlin.collections.Grouping.keyOf","kotlin.collections.Grouping.sourceIterator")){
            val group=node.arguments.first() as? IrCall
            if(group?.symbol?.owner?.name?.asString()=="groupingBy"){
                val sourceExpr=expr(group.arguments[0]!!)
                val action=expr(group.arguments[1]!!)
                if(fq!!.endsWith("keyOf"))return Expr.Library("delegate.key",listOf(sourceExpr,action,expr(node.arguments.last()!!)),
                    listOf(Pass.READ,Pass.MUT,Pass.COPY),records.type(node.type,node,source),site)
                val ty=records.type(node.type,node,source)
                return Expr.Library("iterator",listOf(sourceExpr,action),listOf(Pass.READ,Pass.MOVE),Type.View(ty,Pass.READ),site,from=0)
            }
        }
        val token=node.arguments.firstOrNull()
        if(token is IrGetValue && fq?.startsWith("kotlin.reflect.")==true && fq.endsWith(".<get-name>"))
            names[token.symbol]?.let { return Expr.Literal(it,Type.TEXT,site) }
        memberProperties[(token as? IrGetValue)?.symbol]?.let { property ->
            val target=when(node.symbol.owner.name.asString()){
                "get" ->property.getter
                "set" ->property.setter
                else ->source.reject(node,"Only direct get/set may consume the property descriptor")
            }
            val callee=symbols[target?.symbol]?:source.reject(node,"No property body")
            val values=node.arguments.drop(1).mapIndexed{i,arg->expr(arg!!).asType(callee.signature.parameters[i].type)}
            reference(callee.id,site)
            return Expr.Call(callee.id,values,callee.signature.result,site)
        }
        if(fq=="kotlin.reflect.KClass.<get-typeParameters>" && token is IrClassReference) {
            val owner=token.classType.classOrNull?.owner ?:source.reject(node,"Unknown class token")
            val ty=Type.Std(Shape.TYPE_PARAMETER)
            val args=owner.typeParameters.map { p ->
                val v=when(p.variance.name){"IN_VARIANCE"->1;"OUT_VARIANCE"->2;else->0}
                val upper=p.superTypes.map { b ->
                    val typeName=b.classOrNull?.owner?.fqNameWhenAvailable?.asString()
                        ?:source.reject(node,"Unresolved upper bound")
                    Expr.Literal(typeName+if(b.isNullable())"?" else "",Type.Std(Shape.KTYPE),site)
                }
                val items=listOf(Expr.Literal(p.name.asString(),Type.TEXT,site),Expr.Literal(v,Type.INT,site),
                    Expr.Literal(p.isReified,Type.BOOL,site),Expr.ArrayOf(upper,Type.Array(Type.Std(Shape.KTYPE),true),site))
                Expr.Library("reflect.parameter",items,items.map{byValue(it.type)},ty,site)
            }
            return Expr.ArrayOf(args,Type.Array(ty,true),site)
        }
        if(token is IrRichPropertyReference && token.boundValues.isEmpty()){
            val prop=token.reflectionTargetSymbol?.owner as? IrProperty ?:source.reject(node,"No property declaration")
            if(fq?.endsWith(".<get-name>")==true)return Expr.Literal(prop.name.asString(),Type.TEXT,site)
            if (fq in setOf("kotlin.reflect.KProperty1.get","kotlin.reflect.KMutableProperty1.get","kotlin.reflect.KMutableProperty1.set")){
                val field=prop.backingField?.let{records.fields[it.symbol]} ?:source.reject(node,"Expected a field-backed property")
                if(!field.type.copyable)source.reject(node,"Property read requires Copy")
                val place=Place.Member(expr(node.arguments[1]!!),field)
                return if(node.arguments.size==2) Expr.Load(place,site)
                    else Expr.Store(place,expr(node.arguments[2]!!).asType(field.type),site)
            }
        }
        val constantEntry=node.arguments.firstOrNull() as? IrGetEnumValue
        if(constantEntry!=null && constantEntry.type.classOrNull in records.valueEnums){
            val list=constantEntry.type.classOrNull!!.owner.declarations.filterIsInstance<IrEnumEntry>()
            val index=list.indexOf(constantEntry.symbol.owner)
            if(index<0)source.reject(node,"Unknown enum entry")
            return when(node.symbol.owner.name.asString()){
                "<get-ordinal>" -> Expr.Literal(index,Type.INT,site)
                "<get-name>" -> Expr.Literal(constantEntry.symbol.owner.name.asString(),Type.TEXT,site)
                else -> source.reject(node,"This enum requires a payload layout")
            }
        }
        if(!records.specialize && fq!=null){
            if(fq=="kotlin.Result.Companion.success" || fq=="kotlin.Result.Companion.failure"){
                val item=expr(node.arguments.last()!!)
                val result=records.type(node.type,node,source)
                return Expr.Library(if(fq.endsWith("success"))"success" else "resultFailure",
                    listOf(item),listOf(byValue(item.type)),result,site)
            }
            val staticType=fq.substringBeforeLast('.').removeSuffix(".Companion")
            val operation=fq.substringAfterLast('.').removePrefix("<get-").removeSuffix(">")
            if(staticType=="kotlin.reflect.KTypeProjection"){
                val values=node.arguments.drop(1).filterNotNull().map(::expr)
                if(operation in setOf("STAR","invariant","contravariant","covariant"))
                    return Expr.Library("reflect.$operation",values,values.map{Pass.COPY},Type.Std(Shape.PROJECTION),site)
            }
            if(staticType=="kotlin.uuid.Uuid" && ".Companion." in fq){
                if(operation=="NIL")return Expr.Literal(0,Type.Std(Shape.UUID),site)
                if(operation=="SIZE_BYTES"||operation=="SIZE_BITS")return Expr.Literal(if(operation=="SIZE_BITS")128 else 16,Type.INT,site)
                if(operation=="LEXICAL_ORDER")return Expr.Library("binary.order",emptyList(),emptyList(),records.type(node.type,node,source),site)
                val values=node.arguments.drop(1).filterNotNull().map(::expr)
                if(operation in setOf("random","generateV4","generateV7","generateV7NonMonotonicAt"))
                    StandardLibrary.requireCapability(Capability.STD,fq,site)
                return Expr.Library("binary.$operation",values,values.map { if(it.type.copyable)Pass.COPY else Pass.READ },
                    records.type(node.type,node,source),site,fault=when{
                        operation.startsWith("generate") || operation=="random"->Fault.RUNTIME
                        operation.endsWith("OrNull") || operation.endsWith("Longs")->null
                        else->Fault.ARGUMENT
                    })
            }
            if(staticType.startsWith("kotlin.io.encoding.Base64") && operation in listOf("UrlSafe","Mime","Pem"))
                return Expr.Literal(listOf("Default","UrlSafe","Mime","Pem").indexOf(operation),Type.Std(Shape.BASE64),site)
            if((staticType in setOf("kotlin.time.Duration","kotlin.time.Instant") && ".Companion." in fq &&
                operation !in listOf("DISTANT_PAST","DISTANT_FUTURE")) || staticType=="kotlin.time.Clock.System" && operation=="now"){
                val values=node.arguments.drop(1).mapIndexed { i,arg->
                    if(arg==null && i==1 && operation=="fromEpochSeconds")Expr.Literal(0,Type.INT,site)
                    else expr(arg?:source.reject(node,"Missing time argument"))
                }
                timeMember(if(staticType.endsWith("System"))staticType else "$staticType.Companion",
                    operation,values,site){records.type(node.type,node,source)}?.let{return it}
            }
            if(staticType=="kotlin.text.Regex"){
                if(operation=="fromLiteral")return patternLiteral(node.arguments.drop(1),site,true)
                if(operation in setOf("escape","escapeReplacement"))return Expr.Library("pattern$operation",
                    listOf(expr(node.arguments.last()!!)),listOf(Pass.READ),Type.Std(Shape.TEXT),site)
            }
            val enum=enumTypes[staticType]
            if(enum!=null && operation in setOf("entries","values","valueOf")){
                val values=node.arguments.filterNotNull().filterNot{it is IrGetObjectValue}.map(::expr)
                val item=Type.Std(enum)
                val ty=if(operation=="valueOf")item else Type.Array(item,operation=="entries")
                if(ty is Type.Array)StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
                return Expr.Library("enum.$operation",values,values.map{Pass.READ},ty,site,
                    fault=if(operation=="valueOf")Fault.ARGUMENT else null)
            }
            if(staticType=="kotlin.KotlinVersion")when(operation){
                "CURRENT"->return Expr.Literal(0x020500,Type.Std(Shape.VERSION),site)
                "MAX_COMPONENT_VALUE"->return Expr.Literal(255,Type.INT,site)
            }
            if(staticType=="kotlin.text.unicode.CodePoint" && operation in setOf("fromChar","fromSurrogatePair","isSurrogatePair","MIN_VALUE","MAX_VALUE")){
                val values=node.arguments.drop(1).map{expr(it!!)}
                return Expr.Library("point.$operation",values,values.map{Pass.COPY},records.type(node.type,node,source),site,
                    fault=if(operation=="fromSurrogatePair")Fault.ARGUMENT else null)
            }
        }
        if(!records.specialize && (fq?.startsWith("kotlin.ranges.")==true ||
                fq?.startsWith("kotlin.text.unicode.CodePoint")==true)){
            if(fq.endsWith("Range.Companion.<get-EMPTY>"))
                return Expr.Library("member.emptyRange",emptyList(),emptyList(),records.type(node.type,node,source),site)
            if(fq.endsWith("Progression.Companion.fromClosedRange"))
                return Expr.Library("member.progression",node.arguments.drop(1).map{expr(it!!)},List(3){Pass.COPY},
                    records.type(node.type,node,source),site,fault=Fault.ARGUMENT)
        }
        if(fq in setOf("kotlin.coroutines.getPolymorphicElement","kotlin.coroutines.minusPolymorphicKey")){
            val element=expr(node.arguments.first()!!)
            val requested=(node.arguments.last() as? IrGetObjectValue)?.symbol
            val key=records.keyBases[requested] ?: requested
            if(key==null || records.contextKeys[key]!=(element.type as? Type.Object)?.id || key !in records.contextKeys)
                source.reject(node,"An element and its literal context key must have the same type")
            if(fq!!.endsWith("getPolymorphicElement"))
                return Expr.Library("contextElement",listOf(element),listOf(Pass.READ),Type.View(element.type,Pass.READ),site,from=0)
            return Expr.Library("emptyContext",listOf(element),listOf(Pass.READ),Type.Std(Shape.CONTEXT),site)
        }
        if(fq=="kotlin.<get-isInitialized>"){
            val ref=node.arguments.single() as? IrRichPropertyReference
            val slot=lateSlots[ref?.reflectionTargetSymbol] ?:source.reject(node,"Expected a localized lateinit property")
            return Expr.Library("lateCheck",listOf(Expr.Read(slot,site)),listOf(Pass.READ),Type.BOOL,site)
        }
        lateSlots[node.symbol.owner.correspondingPropertySymbol]?.let { slot ->
            return if(node.arguments.isEmpty()) Expr.Library("lateRead",listOf(Expr.Read(slot,site)),listOf(Pass.READ),Type.TEXT,site,fault=Fault.STATE)
                else Expr.Store(Place.Local(slot),expr(node.arguments.single()!!).asType(slot.type),site)
        }
        if(fq=="kotlin.coroutines.intrinsics.<get-COROUTINE_SUSPENDED>")
            return Expr.Library("suspendedMarker",emptyList(),emptyList(),Type.Std(Shape.SUSPENDED),site)
        if (fq in setOf("kotlin.collections.getValue","kotlin.collections.setValue","kotlin.getValue","kotlin.setValue") &&
            node.arguments.size>=3) return delegate(node,fq!!.endsWith("setValue"))
        if (fq=="kotlin.text.HexFormat") {
            val action=(node.arguments.singleOrNull() as? IrFunctionExpression)?.function
            val statements=(action?.body as? IrBlockBody)?.statements ?: source.reject(node,"Expected a literal hex format")
            var upper=false
            for(st in statements){
                val set=(if(st is IrReturn)st.value else st) as? IrCall ?: source.reject(st,"Expected upperCase assignment")
                if(set.symbol.owner.name.asString()!="<set-upperCase>" ||
                    (set.arguments.firstOrNull() as? IrGetValue)?.symbol!=action.parameters.single().symbol)
                    source.reject(st,"Only the default layout and upperCase can be represented")
                upper=(set.arguments.lastOrNull() as? IrConst)?.value as? Boolean ?: source.reject(set,"Expected a constant case flag")
            }
            return Expr.Literal(if(upper)1 else 0,Type.Std(Shape.HEX_FORMAT),site)
        }
        if(fq in setOf("kotlin.concurrent.atomics.AtomicArray","kotlin.concurrent.atomics.atomicArrayOfNulls")){
            val cell=records.type(node.type,node,source) as Type.Std
            val nullable=fq!!.endsWith("Nulls")
            if((cell.args.single() is Type.Optional)!=nullable)source.rejectAtomic(node)
            StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
            val values=node.arguments.map { expr(it!!) }
            return Expr.Library(if(nullable)"emptyAtomicArray" else "initAtomicArray",values,
                values.map { if(it.type.callable) Pass.MUT else Pass.COPY },cell,site,fault=Fault.ARGUMENT)
        }
        if(fq=="kotlin.suspend"){
            val action=node.arguments.single() as? IrFunctionExpression ?:source.reject(node,"Expected inline suspend lambda")
            return synchronousBlock(action)
        }
        if(fq=="kotlin.coroutines.cancellation.CancellationException"){
            val args=node.arguments
            val cause=args.last()
            if ((if(cause is IrTypeOperatorCall)cause.argument else cause).let{it !is IrConst || it.value!=null})
                source.reject(node,"A cancellation cause requires an owned error payload")
            val msg=if(args.size>1)expr(args.first()!!)else Expr.Literal(null,Type.NULL,site)
            val text=msg.asType(Type.Optional(Type.TEXT))
            return Expr.Library("cancelError",listOf(text),listOf(Pass.COPY),Type.Std(Shape.CANCEL_ERROR),site)
        }
        if(fq=="kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn"){
            val action=(node.arguments.singleOrNull() as? IrFunctionExpression)?.function
            val ret=(action?.body as? IrBlockBody)?.statements?.singleOrNull() as? IrReturn
            val constant=ret?.value as? IrConst ?:throw Rejection(Diagnostic(Stage.OWNERSHIP,"KRS-CONTINUATION",
                "The raw continuation must return immediately and cannot be retained",site))
            return expr(constant).asType(records.type(node.type,node,source))
        }
        if(fq in setOf("kotlin.enumValues","kotlin.enumValueOf","kotlin.enums.enumEntries")){
            val item=node.typeArguments.singleOrNull()?.let { records.type(it,node,source) }
            if(item!=Type.Std(Shape.TIME_UNIT)) source.reject(node,"Only the closed DurationUnit enum is projected")
            if(fq=="kotlin.enumValueOf")
                return Expr.Library("unitFromName",listOf(expr(node.arguments.single()!!)),listOf(Pass.READ),item,site,fault=Fault.ARGUMENT)
            StandardLibrary.requireCapability(Capability.ALLOC,fq!!,site)
            return Expr.Library("unitEntries",emptyList(),emptyList(),Type.Array(item,fq=="kotlin.enums.enumEntries"),site)
        }
        if (fq=="kotlin.contextOf") {
            val argument=expr(node.arguments.single()!!)
            if(!argument.type.copyable)source.reject(node,"A non-Copy context value needs a lifetime")
            return argument
        }
        if(fq=="kotlin.AutoCloseable"){
            val closure=expr(node.arguments.single()!!)
            if(closure.type!=Type.Callback(emptyList(),Type.UNIT))source.reject(node,"Expected a cleanup action")
            return closure
        }
        if(fq=="kotlin.lazy" || fq=="kotlin.lazyOf"){
            val init=expr(node.arguments.last()!!)
            val item=if(fq=="kotlin.lazyOf")init.type else (init.type as? Type.Callback)?.result
            if(item!=Type.INT)source.reject(node,"A lazy payload needs a concrete ownership contract")
            if(node.arguments.size>1){
                val mode=node.arguments.first()
                if(mode !is IrGetEnumValue && !(mode is IrConst && mode.value==null))
                    source.reject(node,"An external lazy lock requires an explicit Rust synchronization contract")
            }
            return Expr.Library(if(fq=="kotlin.lazyOf")"initializedLazy" else "newLazy",
                listOf(init),listOf(byValue(init.type)),Type.Std(Shape.LOCAL_LAZY,listOf(item)),site)
        }
        if(fq=="kotlin.text.toRegex") return patternLiteral(node.arguments.toList(),site)
        if(fq=="kotlin.text.<get-CASE_INSENSITIVE_ORDER>") {
            return Expr.Library("caseOrder",emptyList(),emptyList(),Type.Callback(listOf(Type.TEXT,Type.TEXT),Type.INT),site)
        }
        if(fq=="kotlin.text.append" && node.arguments.lastOrNull() is IrVararg) {
            val array=node.arguments.last() as IrVararg
            if (array.elements.any{it !is IrExpression}) source.reject(array,"Spread append needs an element contract")
            val args=listOf(expr(node.arguments.first()!!))+array.elements.map{expr(it as IrExpression)}
            if(args.first().type!=Type.Std(Shape.BUILDER)) source.reject(node,"Expected a concrete append destination")
            return appendText(args,false,site)
        }
        if(fq=="kotlin.sequences.toList"){
            val previous=node.arguments.singleOrNull() as? IrCall
            if(previous?.symbol?.owner?.fqNameWhenAvailable?.asString()=="kotlin.sequences.requireNoNulls"){
                callTrace?.add("kotlin.sequences.requireNoNulls(Sequence)")
                val input=expr(previous.arguments.single()!!)
                val item=(input.type as? Type.Std)?.args?.singleOrNull()
                if(item !is Type.Optional)source.reject(node,"Expected nullable sequence elements")
                StandardLibrary.requireCapability(Capability.ALLOC,fq,site)
                return Expr.Library("stream.noNulls",listOf(input),listOf(Pass.MOVE),Type.Array(item.element,true),site,fault=Fault.ARGUMENT)
            }
        }
        if(fq=="kotlin.sequences.iterator" || fq=="kotlin.sequences.sequence") {
            val builder=(node.arguments.singleOrNull() as? IrFunctionExpression)?.function
                ?: source.reject(node,"Expected a literal sequence builder")
            val statements=(builder.body as? IrBlockBody)?.statements ?: source.reject(node,"Expected a sequence body")
            val single=statements.singleOrNull()?.let { if(it is IrReturn)it.value else it } as? IrCall
            if(single?.symbol?.owner?.fqNameWhenAvailable?.asString()=="kotlin.sequences.SequenceScope.yieldAll"){
                val data=single.arguments.last()!!
                val arg=expr(data)
                val signature=single.symbol.owner.parameters.last().type.classOrNull?.owner?.name?.asString()
                callTrace?.add("kotlin.sequences.SequenceScope.yieldAll(SequenceScope,$signature)")
                if(data !is IrCall || data.symbol.owner.fqNameWhenAvailable?.asString() !in setOf("kotlin.collections.listOf","kotlin.sequences.sequenceOf","kotlin.collections.List.iterator"))
                    source.reject(node,"An effectful yieldAll requires a resumable state machine")
                return Expr.Library(if(fq.endsWith("iterator"))"ownedIterator" else "ownedSequence",
                    listOf(arg),listOf(Pass.MOVE),records.type(node.type,node,source),site)
            }
            // Only immutable scalar yields can be moved across a suspension
            // without retaining a continuation or changing evaluation order.
            val items=statements.map { s ->
                val yield=(if (s is IrReturn) s.value else s) as? IrCall
                if(yield!=null)traceCall(yield)
                val value=yield?.arguments?.lastOrNull()
                if (yield?.symbol?.owner?.fqNameWhenAvailable?.asString()!="kotlin.sequences.SequenceScope.yield" ||
                    !(value is IrConst || value is IrGetValue && (value.symbol.owner as? IrVariable)?.isVar==false))
                    source.reject(node,"A sequence with effects or branches requires a resumable state machine")
                expr(value).also { if(!it.type.copyable)source.reject(value,"A yield must have a Copy value") }
            }
            val out=records.type(node.type,node,source)
            return Expr.Library(if (fq.endsWith("iterator"))"stream.yieldIterator" else "stream.yields",
                items,items.map { Pass.COPY },out,site)
        }
        if (fq=="kotlin.reflect.typeOf") {
            val argument=node.typeArguments.singleOrNull() ?: source.reject(node,"Expected a reified type token")
            val name=argument.classOrNull?.owner?.fqNameWhenAvailable?.asString()
                ?: source.reject(node,"Expected a closed type token")
            if (argument.classOrNull!!.owner.typeParameters.isNotEmpty())
                throw Rejection(Diagnostic(Stage.CONTRACT,"KRS-REFLECTION","Cannot erase type arguments from a KType",site))
            return Expr.Literal(name+if(argument.isNullable()) "?" else "",Type.Std(Shape.KTYPE),site)
        }
        if (fq in setOf("kotlin.fold","kotlin.map","kotlin.mapCatching","kotlin.onFailure","kotlin.onSuccess","kotlin.recoverCatching"))
            return resultOperation(node,fq!!.substringAfterLast('.'))
        if (fq=="kotlin.fromBits") {
            val bits=expr(node.arguments.last()!!)
            return Expr.Library("fromBits",listOf(bits),listOf(Pass.COPY),records.type(node.type,node,source),site)
        }
        if (fq=="kotlin.TODO") {
            val reason=node.arguments.singleOrNull()?.let(::expr)
            if (reason!=null && reason.type!=Type.TEXT) source.reject(node,"TODO reason must be static text")
            return Expr.Raise(Fault.NOT_IMPLEMENTED,reason ?: Expr.Literal("An operation is not implemented.",Type.TEXT,site),site)
        }
        if (fq=="kotlin.text.HexFormat.Companion.<get-Default>") return Expr.Literal(0,Type.Std(Shape.HEX_FORMAT),site)
        if (fq=="kotlin.text.HexFormat.Companion.<get-UpperCase>") return Expr.Literal(1,Type.Std(Shape.HEX_FORMAT),site)
        if (fq=="kotlin.time.Instant.Companion.<get-DISTANT_PAST>" || fq=="kotlin.time.Instant.Companion.<get-DISTANT_FUTURE>")
            return Expr.Library(if ("_PAST" in fq) "distantPast" else "distantFuture",emptyList(),emptyList(),Type.Std(Shape.INSTANT),site)
        // K2 processes the contracts DSL before this pass. Ownership never
        // relies on a callsInPlace assertion without examining the body.
        if (fq == "kotlin.contracts.contract") return Expr.Literal(Unit,Type.UNIT,site)
        constant(fq,site)?.let { return it }
        if (fq in setOf("kotlin.io.use","kotlin.use","kotlin.jdk7.use")) return inlineScope(node,fq!!)
        if (fq == "kotlin.coroutines.<get-coroutineContext>")
            return Expr.Library("emptyContext",emptyList(),emptyList(),Type.Std(Shape.CONTEXT),site)
        if (fq == "kotlin.coroutines.suspendCoroutine") {
            val action = (node.arguments.singleOrNull() as? IrFunctionExpression)?.function
                ?: source.reject(node, "An escaping continuation needs an explicit runtime")
            val resume = (action.body as? IrBlockBody)?.statements?.singleOrNull() as? IrCall
                ?: source.reject(node, "Expected a single synchronous continuation resume")
            val resumeName = resume.symbol.owner.fqNameWhenAvailable?.asString()
            callTrace?.add(resumeName+"(Continuation,T)")
            if (resumeName !in setOf("kotlin.coroutines.resume","kotlin.coroutines.resumeWithException") ||
                (resume.arguments.firstOrNull() as? IrGetValue)?.symbol != action.parameters.singleOrNull()?.symbol)
                source.reject(node, "Cannot prove exactly-once resumption")
            if (resumeName == "kotlin.coroutines.resumeWithException") return raise(resume.arguments.last()!!,site)
            return expr(resume.arguments.last()!!)
        }
        if (fq?.startsWith("kotlin.io.") == true) StandardLibrary.requireCapability(Capability.STD, fq, site)
        if (fq in setOf("kotlin.arrayOf", "kotlin.intArrayOf", "kotlin.byteArrayOf", "kotlin.longArrayOf",
                "kotlin.booleanArrayOf", "kotlin.charArrayOf", "kotlin.doubleArrayOf", "kotlin.collections.mutableListOf",
                "kotlin.floatArrayOf", "kotlin.shortArrayOf", "kotlin.uintArrayOf", "kotlin.ulongArrayOf", "kotlin.ushortArrayOf", "kotlin.ubyteArrayOf",
            "kotlin.collections.listOf", "kotlin.collections.emptyList", "kotlin.collections.mapOf", "kotlin.collections.mutableMapOf",
            "kotlin.collections.emptyMap", "kotlin.collections.setOf", "kotlin.collections.mutableSetOf", "kotlin.collections.emptySet")) {
            StandardLibrary.requireCapability(Capability.ALLOC, fq!!, site)
            val ty = records.type(node.type, node, source)
            val simple = if (!records.specialize && node.arguments.all { arg ->
                    arg is IrVararg && arg.elements.singleOrNull() is IrSpreadElement || arg !is IrVararg && arg != null
                }) {
                val args = node.arguments.map { expr(it!!) }
                VerifiedLibrary.select(node.symbol.owner, fq, args, site) { ty }?.let { return it }
                if (node.arguments.any { it is IrVararg }) source.reject(node,"Unsupported spread type")
                args
            } else null
            val elements = simple ?: node.arguments.filterNotNull().flatMap { arg ->
                if (arg is IrVararg) arg.elements.map { expr(it as? IrExpression ?: source.reject(node, "Spread elements")) }
                else listOf(expr(arg))
            }
            if (ty is Type.Std) return Expr.Library("ordered", elements, elements.map { byValue(it.type) }, ty, site)
            ty as Type.Array
            return Expr.ArrayOf(elements.map { it.asType(ty.element) }, ty, site)
        }
        if (fq in setOf("kotlin.time.measureTime","kotlin.time.measureTimedValue",
                "kotlin.collections.buildList","kotlin.collections.buildSet","kotlin.collections.buildMap",
                "kotlin.text.buildString","kotlin.let","kotlin.run","kotlin.also","kotlin.apply","kotlin.with","kotlin.runCatching",
                "kotlin.getOrElse", "kotlin.recover") && node.arguments.lastOrNull() !is IrGetValue)
            return inlineScope(node, fq!!)
        if (fq?.startsWith("kotlin.comparisons.")==true &&
            !(fq.endsWith(".compareValuesBy") && node.symbol.owner.parameters.getOrNull(2)?.type?.classOrNull?.owner?.name?.asString()=="Comparator") &&
            fq.substringAfterLast('.') in setOf(
                "compareBy","compareByDescending","compareValuesBy","naturalOrder","reverseOrder",
                "then","thenBy","thenByDescending","thenComparator","thenDescending","reversed","nullsFirst","nullsLast")) {
            val name=fq.substringAfterLast('.')
            val arguments=node.arguments.flatMap { arg ->
                if (arg is IrVararg) arg.elements.map { expr(it as? IrExpression ?: source.reject(node,"Spread comparator")) }
                else listOf(expr(arg ?: source.reject(node,"Missing comparator")))
            }
            comparator(name,arguments,records.type(node.type,node,source),site)?.let { return it }
            source.reject(node,"Comparator needs scalar keys and a proven callback lifetime")
        }
        if(fq in setOf("kotlin.Pair.copy","kotlin.Triple.copy","kotlin.time.TimedValue.copy",
                "kotlin.collections.IndexedValue.copy","kotlin.reflect.KTypeProjection.copy") &&
            node.arguments.any{it==null}) {
            val original=expr(node.arguments.first()!!)
            val projection=original.type==Type.Std(Shape.PROJECTION)
            val fields=when(val t=original.type){
                is Type.PairOf -> listOf(t.first,t.second)
                is Type.Std -> if(projection)listOf(Type.Optional(Type.Std(Shape.VARIANCE)),
                    Type.Optional(Type.Std(Shape.KTYPE))) else t.args
                else -> emptyList()
            }
            if(fields.size!=node.arguments.size-1 || fields.any{!it.copyable})
                source.reject(node,"Copying a default field requires a Copy value")
            // Read omitted fields from the same receiver, evaluated exactly once.
            val provided=node.arguments.drop(1)
            val mask=provided.joinToString(""){ if(it==null)"0" else "1" }
            val values=provided.mapIndexedNotNull{i,x->x?.let{expr(it).asType(fields[i])}}
            return Expr.Library("member.dataCopy.$mask",listOf(original)+values,
                listOf(Pass.READ)+values.map{Pass.COPY},original.type,site)
        }
        val args = node.arguments.mapIndexed { index, arg ->
            if (arg!=null) expr(arg)
            else {
                val p=node.symbol.owner.parameters[index]
                val key=p.name.asString()
                if (fq?.startsWith("kotlin.")!=true) source.reject(node,"Missing argument $key")
                when {
                    fq.startsWith("kotlin.io.encoding.Base64.") && key=="endIndex" ||
                        fq.startsWith("kotlin.random.Random.") && key=="toIndex"->Expr.Literal(Unit,Type.UNIT,site)
                    fq=="kotlin.time.Duration.toString" && key=="decimals"->Expr.Literal(0,Type.INT,site)
                    fq.startsWith("kotlin.io.encoding.Base64.") && key=="destinationOffset"->Expr.Literal(0,Type.INT,site)
                    fq.substringAfterLast('.') in setOf("joinTo","joinToString") -> when (key) {
                        "limit" -> Expr.Literal(-1,Type.INT,site)
                        "transform" -> Expr.Literal(null,Type.NULL,site)
                        "separator","prefix","postfix","truncated" -> Expr.Literal(
                            when(key) { "separator" -> ", "; "truncated" -> "..."; else -> "" },Type.TEXT,site)
                        else -> source.reject(node,"Missing argument $key in $fq")
                    }
                    p.varargElementType!=null -> Expr.ArrayOf(emptyList(),records.type(p.type,node,source) as Type.Array,site)
                    p.type.classOrNull?.owner?.fqNameWhenAvailable?.asString()=="kotlin.text.HexFormat" ->
                        Expr.Literal(0,Type.Std(Shape.HEX_FORMAT),site)
                    key in setOf("ignoreCase","partialWindows","throwOnInvalidSequence") -> Expr.Literal(false,Type.BOOL,site)
                    key=="step" && "windowed" in fq -> Expr.Literal(1,Type.INT,site)
                    key=="index" && fq.endsWith(".codePointIterator") -> Expr.Literal(0,Type.INT,site)
                    key in setOf("limit","startIndex","fromIndex") && ("lastIndex" !in fq && "findLast" !in fq) ->
                        Expr.Literal(0,Type.INT,site)
                    key=="newIndent" -> Expr.Literal("",Type.TEXT,site)
                    key=="marginPrefix" -> Expr.Literal("|",Type.TEXT,site)
                    else -> source.reject(node,"Missing argument $key in $fq")
                }
            }
        }
        val receiverType = args.firstOrNull()?.type
        if(receiverType is Type.Object && receiverType.id in records.contextKeys.values && fq?.endsWith(".<get-key>")==true)
            return Expr.Library("ctx.key",args+Expr.Literal(receiverType.id,Type.INT,site),listOf(Pass.READ,Pass.COPY),Type.Std(Shape.CTX_KEY),site)
        if(receiverType==Type.Std(Shape.INTERCEPTOR)){
            when(node.symbol.owner.name.asString()){
                "interceptContinuation"->return Expr.Library("ctx.identity",args,listOf(Pass.READ,Pass.MOVE),args[1].type,site)
                "releaseInterceptedContinuation"->return Expr.Library("ctx.release",args,listOf(Pass.READ,Pass.MOVE),Type.UNIT,site)
                "get","minusKey"->{
                    if((args[1] as? Expr.Literal)?.value != -1)source.reject(node,"An interceptor requires its own key")
                    return if(node.symbol.owner.name.asString()=="get")
                        Expr.Library("contextElement",args,listOf(Pass.READ,Pass.COPY),Type.View(receiverType,Pass.READ),site,from=0)
                    else Expr.Library("emptyContext",args,listOf(Pass.READ,Pass.COPY),Type.Std(Shape.CONTEXT),site)
                }
            }
        }
        if((receiverType as? Type.Std)?.shape==Shape.DELEGATE && node.symbol.owner.name.asString()=="toString")
            return Expr.Library("delegate.show",args,listOf(Pass.READ),Type.Std(Shape.TEXT),site)
        val ann=(receiverType as? Type.View)?.target ?: receiverType
        if (ann is Type.Std && ann.shape==Shape.ANNOTATION){
            if(fq?.endsWith(".<get-annotationClass>")==true)return Expr.Library("annClass",args,listOf(Pass.READ),Type.Std(Shape.KCLASS),site)
            val property=node.symbol.owner.correspondingPropertySymbol?.owner
            val parent=property?.parent as? IrClass
            val index=parent?.declarations?.filterIsInstance<IrConstructor>()?.firstOrNull()?.parameters?.indexOfFirst {
                it.name==property?.name
            } ?: -1
            if(index in ann.args.indices){
                val value=ann.args[index]
                return if(value.copyable) Expr.Library("annField.$index",args,listOf(Pass.READ),value,site)
                    else Expr.Library("annRef.$index",args,listOf(Pass.READ),Type.View(value,Pass.READ),site,from=0)
            }
        }
        if(receiverType is Type.Std && receiverType.shape==Shape.KCLASS && fq=="kotlin.reflect.KClass.isInstance"){
            val actual=args[1].type
            if(actual !in scalarTypes.values && actual!=Type.TEXT && actual!=Type.NULL && actual !is Type.Object)
                source.reject(node,"Only statically closed instance checks are supported")
            return Expr.Library(if(receiverType.args.singleOrNull()==actual)"reflect.yes" else "reflect.no",args,
                listOf(Pass.COPY,Pass.READ),Type.BOOL,site)
        }
        if (receiverType==Type.Std(Shape.TEST_MARK) && fq?.endsWith(".elapsedNow")==true){
            val owner=markSources[(args[0] as? Expr.Read)?.slot?.index]
                ?: (((args[0] as? Expr.Library)?.args?.singleOrNull()) as? Expr.Read)?.slot
                ?:source.reject(node,"A time mark cannot escape its test clock")
            return Expr.Library("time.testElapsed",args+Expr.Read(owner,site),listOf(Pass.COPY,Pass.READ),Type.Std(Shape.DURATION),site)
        }
        if(receiverType==Type.Std(Shape.DEEP_FUNCTION) && fq=="kotlin.invoke")
            return Expr.Library("deepInvoke",args,listOf(Pass.MUT,Pass.COPY),Type.INT,site,fault=Fault.UNSUPPORTED)
        if(fq=="kotlin.compareTo" && args.size==2 && args.all{it.type==Type.INT})
            return Expr.Library("compare",args,listOf(Pass.COPY,Pass.COPY),Type.INT,site)
        if(fq=="kotlin.coroutines.Continuation"){
            if(args.firstOrNull()?.type!=Type.Std(Shape.CONTEXT) || args.last() !is Expr.Lambda)
                source.reject(node,"Only an empty context and local completion are supported")
            val result=(args.last().type as Type.Callback).inputs.single() as Type.Std
            return Expr.Library("newCompletion",args,listOf(Pass.COPY,Pass.MOVE),Type.Std(Shape.COMPLETION,result.args),site)
        }
        if(receiverType is Type.Std && receiverType.shape==Shape.COMPLETION) {
            if(fq=="kotlin.coroutines.Continuation.<get-context>")
                return Expr.Library("emptyContext",args,listOf(Pass.READ),Type.Std(Shape.CONTEXT),site)
            if(fq=="kotlin.coroutines.Continuation.resumeWith")
                return Expr.Library("ctx.resume",args,listOf(Pass.MOVE,Pass.MOVE),Type.UNIT,site)
            if(fq=="kotlin.coroutines.intrinsics.intercepted")return args.first()
            if(fq=="kotlin.coroutines.resume")
                return Expr.Library("completeNow",args,listOf(Pass.MOVE,byValue(args[1].type)),Type.UNIT,site)
        }
        if(receiverType is Type.Std && receiverType.shape==Shape.SYNC_BLOCK) {
            val short=fq?.substringAfterLast('.')
            val op=when(short) {
                "invoke"->"runSync"
                "startCoroutine"->"startSync"
                "createCoroutine","createCoroutineUnintercepted"->"createSync"
                "startCoroutineUninterceptedOrReturn"->"runImmediate"
                else->source.reject(node,"Unsupported continuation operation")
            }
            if(op!="runSync" && (args.last().type as? Type.Std)?.shape!=Shape.COMPLETION)
                source.reject(node,"A nonlocal continuation requires a scheduler contract")
            val out=when(op) {
                "createSync"->Type.Std(Shape.COMPLETION,listOf(Type.UNIT))
                "startSync"->Type.UNIT
                else->receiverType.args.last()
            }
            return Expr.Library(op,args,args.map { byValue(it.type) },out,site)
        }
        if (receiverType==Type.Std(Shape.CANCEL_ERROR) && fq?.endsWith(".<get-message>")==true)
            return Expr.Library("cancelMessage",args,listOf(Pass.COPY),Type.Optional(Type.TEXT),site)
        if (receiverType==Type.Std(Shape.CANCEL_ERROR) && fq?.endsWith(".<get-cause>")==true)
            return Expr.Block(listOf(args.first()),Expr.Wrap(Expr.Literal(null,Type.NULL,site),Type.Optional(Type.TEXT)),site)
        if (receiverType==Type.Callback(emptyList(),Type.UNIT) && fq in setOf("java.lang.AutoCloseable.close","kotlin.AutoCloseable.close"))
            return Expr.Invoke(args[0],emptyList(),Type.UNIT,site)
        if(receiverType==Type.Std(Shape.BUILDER) && fq in setOf("kotlin.text.append","kotlin.text.appendLine") &&
            node.symbol.owner.parameters.any { it.type.classOrNull?.owner?.name?.asString() in setOf("Appendable","Any") ||
                it.type.isNullable() }) return appendText(args,fq!!.endsWith("Line"),site)
        if(fq=="kotlin.sequences.sequenceOf" && receiverType is Type.Array &&
            (receiverType.element is Type.Optional || receiverType.element.ephemeral))
            return Expr.Library("ownedSequence",args,listOf(Pass.MOVE),records.type(node.type,node,source),site)
        if(receiverType is Type.PairOf && fq in setOf("kotlin.collections.IndexedValue.<get-index>","kotlin.collections.IndexedValue.<get-value>")){
            val index=if(fq!!.endsWith("index>"))0 else 1
            return Expr.Load(Place.Part(args.single(),index,if(index==0)receiverType.first else receiverType.second),site)
        }
        if (receiverType is Type.Std && receiverType.shape==Shape.KCLASS &&
            fq in setOf("kotlin.reflect.cast","kotlin.reflect.safeCast")) {
            val expected=receiverType.args.single()
            val obj=args[1]
            val safe=fq=="kotlin.reflect.safeCast"
            val exact=expected==obj.type
            if (obj.type !in scalarTypes.values && obj.type !in listOf(Type.TEXT,Type.NULL) && obj.type !is Type.Object)
                throw Rejection(Diagnostic(Stage.CONTRACT,"KRS-REFLECTION","A dynamic cast requires concrete, disjoint final types",site))
            val op=if (safe) {if(exact)"safeCastHit" else "safeCastMiss"} else if(exact)"castHit" else "castMiss"
            return Expr.Library(op,args,listOf(Pass.COPY,if(exact)byValue(obj.type) else Pass.READ),
                if(safe)Type.Optional(expected) else expected,site,fault=if(!exact&&!safe)Fault.CLASS_CAST else null)
        }
        if (receiverType is Type.PairOf && fq in setOf("kotlin.time.TimedValue.<get-value>","kotlin.time.TimedValue.<get-duration>")) {
            val first=fq!!.endsWith("<get-value>")
            return Expr.Load(Place.Part(args.single(),if(first)0 else 1,if(first)receiverType.first else receiverType.second),site)
        }
        if (fq in setOf("kotlin.collections.asSequence","kotlin.sequences.asSequence") &&
            receiverType is Type.Array && args.size==1 && args.first() !is Expr.Read && args.first() !is Expr.Load)
            return Expr.Library("ownedSequence",args,listOf(Pass.MOVE),records.type(node.type,node,source),site)
        if (fq in setOf("kotlin.collections.joinTo","kotlin.collections.joinToString",
            "kotlin.sequences.joinTo","kotlin.sequences.joinToString")) {
            StandardLibrary.requireCapability(Capability.ALLOC,fq!!,site)
            val buffer=fq.endsWith(".joinTo")
            val seq=(receiverType as? Type.Std)?.shape==Shape.SEQUENCE
            val elem=when(receiverType){
                is Type.Array -> receiverType.element
                is Type.Std -> receiverType.args.firstOrNull()
                else -> null
            }
            if (elem !in scalarTypes.values && elem!=Type.TEXT && elem?.ownedText!=true)
                source.reject(node,"join requires a scalar or string element")
            if (buffer && args[1].type!=Type.Std(Shape.BUILDER)) source.reject(node,"Expected a StringBuilder destination")
            if (args.last().type!=Type.NULL && args.last().type !is Type.Callback)
                source.reject(node,"A join transform must be non-null or omitted")
            val modes=args.mapIndexed { index,arg -> when {
                index==0 -> if(seq) Pass.MOVE else Pass.READ
                index==1 && buffer -> Pass.MUT
                arg.type is Type.Callback -> Pass.MUT
                else -> if(arg.type.copyable) Pass.COPY else Pass.READ
            } }
            return Expr.Library(if(buffer)"joinTo" else "joinToString",args,modes,
                if(buffer) Type.View(args[1].type,Pass.MUT) else Type.Std(Shape.TEXT),site,from=if(buffer) 1 else null)
        }
        if (receiverType is Type.PairOf && fq in setOf("kotlin.collections.Map.Entry.<get-key>","kotlin.collections.Map.Entry.<get-value>",
            "kotlin.collections.MutableMap.MutableEntry.<get-key>","kotlin.collections.MutableMap.MutableEntry.<get-value>")) {
            val index = if (fq!!.endsWith("-key>")) 0 else 1
            return Expr.Load(Place.Part(args.single(),index,if (index==0) receiverType.first else receiverType.second), site)
        }
        if (receiverType is Type.Callback && fq in setOf("kotlin.Comparator.compare","java.util.Comparator.compare"))
            return Expr.Invoke(args[0], args.drop(1).mapIndexed { i,e -> e.asType(receiverType.inputs[i]) },Type.INT,site)
        if (records.specialize && fq == "kotlin.Comparable.compareTo" && args.size==2 && args.all { it.type==Type.INT })
            return Expr.Library("compare",args,listOf(Pass.COPY,Pass.COPY),Type.INT,site)
        if (receiverType is Type.PairOf && fq in setOf("kotlin.Pair.<get-first>", "kotlin.Pair.<get-second>",
                "kotlin.Pair.component1", "kotlin.Pair.component2")) {
            val first = fq == "kotlin.Pair.<get-first>" || fq == "kotlin.Pair.component1"
            return Expr.Load(Place.Part(args.single(), if (first) 0 else 1,
                if (first) receiverType.first else receiverType.second), site)
        }
        if (receiverType is Type.Callback && fq?.startsWith("kotlin.Function") == true && fq.endsWith(".invoke")) {
            return Expr.Invoke(args.first(), args.drop(1).mapIndexed { i, e -> e.asType(receiverType.inputs[i]) },
                receiverType.result, site)
        }
        if (receiverType is Type.Property && fq?.substringBeforeLast('.') in
            setOf("kotlin.reflect.KProperty0", "kotlin.reflect.KMutableProperty0")) {
            when (fq?.substringAfterLast('.')) {
                "get", "invoke" -> return Expr.Invoke(args.single(), emptyList(), receiverType.value, site)
                "set" -> return Expr.Invoke(args.first(), listOf(args[1].asType(receiverType.value)), Type.UNIT, site)
            }
        }
        records.accessors[node.symbol]?.let { field ->
            val member = Place.Member(args.first(), field)
            return if (args.size == 1) Expr.Load(member, site)
            else Expr.Store(member, args[1].asType(member.type), site)
        }
        val callee = symbols[node.symbol] ?: sdk[node.symbol.owner.sdkKey()]
        if (callee != null) {
            reference(callee.id, site)
            val values = args.mapIndexed { i, e ->
                val expected = callee.signature.parameters[i].type
                if (callee.signature.generic || (e.type as? Type.View)?.target == expected || expected == Type.TEXT && e.type.ownedText) e
                else e.asType(expected)
            }
            return Expr.Call(callee.id, values, if (callee.signature.generic) records.type(node.type,node,source) else callee.signature.result, site)
        }
        native[node.symbol]?.let { return external(node, it, args) }
        // JVM members can hide an otherwise applicable common extension.
        // Use the common overload only when the complete Kotlin signature matches.
        if (!records.specialize && fq in setOf("java.lang.StringBuilder.insert","java.lang.StringBuilder.append") &&
            receiverType == Type.Std(Shape.BUILDER)) {
            val name = "kotlin.text." + fq!!.substringAfterLast('.')
            VerifiedLibrary.select(node.symbol.owner,name,args,site,dispatchHead="StringBuilder") {
                // Both return this. K2 gives the Java member a flexible platform type.
                Type.Std(Shape.BUILDER)
            }?.let { return it }
        }
        if (!records.specialize && fq != null && fq.startsWith("kotlin.")) {
            if (fq.startsWith("kotlin.math.") || fq.startsWith("kotlin.comparisons.")) {
                val signature = fq + node.symbol.owner.parameters.joinToString(",", "(", ")") {
                    it.type.classOrNull?.owner?.name?.asString() ?: "?"
                }
                if (StandardLibrary.omitted(signature))
                    throw Rejection(Diagnostic(Stage.CONTRACT,"KRS-STDLIB","No target implementation of $signature",site))
            }
            VerifiedLibrary.select(node.symbol.owner, fq, args, site) {
                records.type(node.type,node,source)
            }?.let { return it }
        }
        if (fq == "kotlin.to" && args.size == 2)
            return Expr.PairOf(args[0], args[1], records.type(node.type, node, source) as Type.PairOf, site)
        // Operator assignment is a store. In particular a[i] += v reads a[i]
        // before writing it. An explicit a.set(i,v) also returns the old element.
        val indexedStore=fq=="kotlin.collections.MutableList.set" && node.origin!=null
        if (fq!=null && !records.specialize && !indexedStore)
            member(fq,args,site) { records.type(node.type,node,source) }?.let { return it }
        val array = ((receiverType as? Type.View)?.target ?: receiverType) as? Type.Array
        if (array != null && fq?.substringBeforeLast('.') in setOf("kotlin.Array", "kotlin.IntArray", "kotlin.ByteArray", "kotlin.CharArray",
                "kotlin.LongArray", "kotlin.DoubleArray","kotlin.BooleanArray","kotlin.collections.List","kotlin.collections.MutableList","kotlin.enums.EnumEntries",
                "kotlin.FloatArray","kotlin.ShortArray","kotlin.UIntArray","kotlin.UByteArray","kotlin.ULongArray","kotlin.UShortArray")) {
            when (fq?.substringAfterLast('.')) {
                "get" -> return if (records.specialize && array.element.copyable)
                    Expr.Library("checkedGet",args,listOf(Pass.READ,Pass.COPY),array.element,site,fault=Fault.INDEX)
                else Expr.Load(Place.Element(args[0], args[1], array.element), site)
                "set" -> return Expr.Store(Place.Element(args[0], args[1], array.element), args[2].asType(array.element), site)
                "remove" -> throw Rejection(Diagnostic(Stage.LOWERING,
                    "KRS-INVALIDATION", "Structural changes may invalidate a saved element position", site))
            }
        }
        if (receiverType is Type.Object && records.records[receiverType.id].data &&
            node.symbol.owner.name.asString() in listOf("toString","hashCode") && args.size==1) {
            val hash = node.symbol.owner.name.asString()=="hashCode"
            if (records.records[receiverType.id].fields.any { !it.type.copyable || it.type is Type.Optional })
                source.reject(node,"Data class formatting requires scalar fields")
            return Expr.Library(if(hash) "dataHash" else "dataText",args,listOf(Pass.READ),if(hash) Type.INT else Type.Std(Shape.TEXT),site)
        }
        if (fq != null) libraryCall(fq, args, site) { records.type(node.type,node,source) }?.let { return it }
        if (fq?.startsWith("kotlin.comparisons.") == true || fq?.startsWith("kotlin.math.") == true)
            throw Rejection(Diagnostic(Stage.CONTRACT, "KRS-STDLIB", "No target implementation of ${node.symbol.owner.sdkKey()}", site))
        when (fq) {
            "kotlin.Int.unaryMinus" -> return Expr.Binary(Expr.Literal(0, Type.INT, site), "-", args.single(), Type.INT, site)
            "kotlin.Long.unaryMinus" -> return Expr.Binary(Expr.Literal(0L, Type.LONG, site), "-", args.single(), Type.LONG, site)
            "kotlin.Double.unaryMinus" -> return Expr.Library("negative", args, listOf(Pass.COPY), Type.Std(Shape.DOUBLE),site)
            "kotlin.Int.times", "kotlin.Long.times" -> if (args[0].type == args[1].type)
                return Expr.Binary(args[0], "*", args[1], args[0].type, site)
            "kotlin.Int.plus", "kotlin.Long.plus" -> if (args[0].type == args[1].type)
                return Expr.Add(args[0], args[1], site)
            "kotlin.Int.inc", "kotlin.Long.inc" -> return Expr.Add(args[0], Expr.Literal(1, args[0].type, site), site)
            "kotlin.Int.minus", "kotlin.Long.minus" -> if (args[0].type == args[1].type)
                return Expr.Binary(args[0], "-", args[1], args[0].type, site)
            "kotlin.Int.dec", "kotlin.Long.dec" ->
                return Expr.Binary(args[0], "-", Expr.Literal(1, args[0].type, site), args[0].type, site)
            "kotlin.internal.ir.less", "kotlin.internal.ir.lessOrEqual",
            "kotlin.internal.ir.greater", "kotlin.internal.ir.greaterOrEqual" -> {
                val op = when (fq.substringAfterLast('.')) {
                    "less" -> "<"
                    "lessOrEqual" -> "<="
                    "greater" -> ">"
                    else -> ">="
                }
                return Expr.Binary(args[0], op, args[1], Type.BOOL, site)
            }
            "kotlin.Boolean.not" -> return Expr.Not(args.single(), site)
            "kotlin.internal.ir.EQEQ", "kotlin.internal.ir.EQEQEQ" ->
                return compare(node, args[0], args[1], fq.endsWith("EQEQEQ"))
            "kotlin.internal.ir.CHECK_NOT_NULL" -> {
                val value = args.single()
                return if (value.type is Type.Optional) Expr.Unwrap(value, value.type.element, site) else value
            }
            "kotlin.error" -> if (args.singleOrNull()?.type == Type.TEXT) return Expr.Raise(Fault.STATE, args.single(), site)
            "kotlin.check", "kotlin.require" -> if (args.size == 1) {
                val check = fq == "kotlin.check"
                return Expr.Branch(args.single(), Expr.Literal(Unit, Type.UNIT, site),
                    Expr.Raise(if (check) Fault.STATE else Fault.ARGUMENT,
                        Expr.Literal(if (check) "Check failed." else "Failed requirement.", Type.TEXT, site), site),
                    Type.UNIT, site)
            }
            "kotlin.io.println","kotlin.io.print" -> {
                val newline = fq.endsWith("println")
                if (args.isEmpty() && newline) return Expr.Print(Expr.Literal("",Type.TEXT,site),site)
                val value = args.single()
                val t = value.type
                fun plain(t: Type) = t == Type.TEXT || t.ownedText ||
                    t in scalarTypes.values && (t as? Type.Std)?.shape !in setOf(Shape.CHAR,Shape.FLOAT,Shape.DOUBLE)
                if (t == Type.NULL) return Expr.Print(Expr.Literal("null",Type.TEXT,site),site,newline)
                if (t in scalarTypes.values || plain(t) || t is Type.View && t.target == Type.TEXT ||
                    t is Type.PairOf && plain(t.first) && plain(t.second) ||
                    t is Type.Optional && plain(t.element)) return Expr.Print(value,site,newline)
            }
        }
        source.reject(node, "Unsupported call: $fq")
    }

    private fun external(node: IrFunctionAccessExpression, index: Int, args: List<Expr>): Expr {
        val contract = records.bindings!!.functions[index]
        if (records.bindings.cargo?.symbols?.get(contract.name)?.generic == true &&
            args.withIndex().any { (i,e) -> contract.inputs[i].type == "T" && !e.type.copyable })
            throw Rejection(Diagnostic(Stage.CONTRACT,"KRS-BOUND","A Rust Copy bound is not satisfied",source.at(node)))
        for ((i, e) in args.withIndex()) {
            if (contract.inputs[i].type == "Char" && ((e as? Expr.Literal)?.value as? Char)?.isSurrogate() != false)
                source.reject(node, "Rust char requires a proven Unicode scalar")
            val pass = contract.inputs[i].mode
            val view = e.type as? Type.View ?: continue
            if (pass == Pass.MOVE || pass == Pass.MUT && view.mode != Pass.MUT)
                throw Rejection(Diagnostic(Stage.LOWERING, "KRS-BORROW", "Cannot $pass through a ${view.mode} view", e.site))
        }
        val type = records.type(node.type, node, source)
        val result = when (val mode = contract.result.mode) {
            Pass.READ, Pass.MUT, Pass.STATIC -> Type.View(type, mode)
            else -> type
        }
        return Expr.External(index, args, result, source.at(node))
    }

    private fun compare(node: IrCall, left: Expr, right: Expr, identity: Boolean): Expr {
        if ((left.type as? Type.Optional)?.element==Type.Std(Shape.KCLASS) && (right.type as? Type.Std)?.shape==Shape.KCLASS)
            return Expr.Library("reflect.same",listOf(left,right),listOf(Pass.COPY,Pass.COPY),Type.BOOL,source.at(node))
        if(left.type==Type.Std(Shape.CTX_KEY)&&right.type==left.type)
            return Expr.Compare(left,right,false,source.at(node))
        if(identity && (left.type as? Type.View)?.target==right.type && (right.type is Type.Object||right.type==Type.Std(Shape.INTERCEPTOR)))
            return Expr.Library("sameMarker",listOf(left,right),listOf(Pass.READ,Pass.READ),Type.BOOL,source.at(node))
        if (left.type==Type.Std(Shape.SUSPENDED) && right.type==left.type)
            return Expr.Library("sameMarker",listOf(left,right),listOf(Pass.COPY,Pass.COPY),Type.BOOL,source.at(node))
        fun text(t: Type) = t == Type.TEXT || t.ownedText || t is Type.View && t.target == Type.TEXT
        if (!identity && text(left.type) && text(right.type))
            return Expr.Compare(left, right, false, source.at(node))
        val element = listOf(left.type, right.type).firstOrNull { it != Type.NULL }
            ?: return Expr.Literal(true, Type.BOOL, source.at(node))
        val base = if (element is Type.Optional) element.element else element
        if (base.hasCallback && left.type != Type.NULL && right.type != Type.NULL)
            source.reject(node, "Only a null test is supported for callbacks")
        val nullable = left.type == Type.NULL || right.type == Type.NULL ||
            left.type is Type.Optional || right.type is Type.Optional
        if (base.foreign || identity && !base.handle && left.type != Type.NULL && right.type != Type.NULL)
            source.reject(node, "No object identity for these operands")
        val type = if (nullable) Type.Optional(base) else base
        return Expr.Compare(left.asType(type), right.asType(type), identity || base is Type.Array && !base.list, source.at(node))
    }
}

internal val exceptionTypes = buildMap {
    for (name in listOf("ArithmeticException","NullPointerException","ConcurrentModificationException",
            "NumberFormatException","UninitializedPropertyAccessException","NoWhenBranchMatchedException",
            "CharacterCodingException","Error","AssertionError")){
        val kind=if(name.endsWith("Error"))Fault.THROWABLE else Fault.RUNTIME
        for(pkg in listOf("kotlin","kotlin.text","kotlin.collections","java.lang","java.nio.charset","java.util"))
            put("$pkg.$name",kind)
    }
    put("kotlin.ClassCastException",Fault.CLASS_CAST)
    put("java.lang.ClassCastException",Fault.CLASS_CAST)
    put("kotlin.NotImplementedError",Fault.NOT_IMPLEMENTED)
    put("java.util.NoSuchElementException", Fault.NO_ELEMENT)
    put("kotlin.NoSuchElementException", Fault.NO_ELEMENT)
    put("java.lang.UnsupportedOperationException", Fault.UNSUPPORTED)
    put("kotlin.UnsupportedOperationException", Fault.UNSUPPORTED)
    put("java.lang.IndexOutOfBoundsException", Fault.INDEX)
    put("kotlin.IndexOutOfBoundsException", Fault.INDEX)
    val basic = mapOf("Throwable" to Fault.THROWABLE, "Exception" to Fault.EXCEPTION,
        "RuntimeException" to Fault.RUNTIME, "IllegalStateException" to Fault.STATE,
        "IllegalArgumentException" to Fault.ARGUMENT)
    for ((name, tag) in basic) {
        put("kotlin.$name", tag)
        put("java.lang.$name", tag)
    }
    put("kotlin.coroutines.cancellation.CancellationException", Fault.CANCELLED)
    put("java.util.concurrent.CancellationException", Fault.CANCELLED)
}
