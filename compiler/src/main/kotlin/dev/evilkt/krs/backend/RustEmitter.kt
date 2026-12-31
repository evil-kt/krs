package dev.evilkt.krs.backend

import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*
import dev.evilkt.krs.ownership.*

/** Relative offsets are in the emitter's UTF-16 buffer. Rebase before the final UTF-8 conversion. */
internal data class Fragment(val code: String, val positions: List<Mapping>)

/** Assign Rust identifiers only after K2 resolution. Never inject Kotlin spelling as Rust code. */
internal class RustEmitter(private val plan: Plan) {
    val fragments = linkedMapOf<String, Fragment>()
    private val families = plan.regions.families
    private lateinit var region: FunctionRegions
    private lateinit var summary: Summary
    private lateinit var references: Map<Int, Pass>
    private lateinit var callbacks: Callbacks
    private var lambdaDepth = 0
    private var exitLabel: String? = null
    private var catchLabel: String? = null
    private var exitIndex = 0
    private var fallible = false
    private var returnRust = "()"
    private val text = StringBuilder()
    private val mappings = mutableListOf<Mapping>()
    private lateinit var names: Map<SymbolId, String>
    private lateinit var program: Program

    fun emit(
        program: Program, reusable: Map<String, Fragment> = emptyMap(),
        nativeUses: Map<String, List<SourceSpan>> = emptyMap(),
    ): RustSource {
        this.program = program
        val module = program.module
        var next = 0
        names = module.declarations.mapValues { (_, declaration) ->
            val f = declaration.signature
            val suffix = f.name.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' }
            if (f.entry && f.suspending) "__krs_async_main" else if (f.entry) "main" else "krs_${next++}_$suffix"
        }
        val cargo = program.bindings?.cargo
        if (cargo == null) {
            text.appendLine("#![forbid(unsafe_code)]")
            text.appendLine("#![allow(dead_code, unused_variables, non_snake_case, unused_mut, unused_parens, unused_braces)]")
        } else {
            if (cargo.inferred) {
                text.appendLine("#[allow(clippy::explicit_auto_deref, clippy::unused_unit, clippy::needless_return)]")
                text.appendLine("pub mod kotlin {")
            }
            text.appendLine("#[forbid(unsafe_code)]")
            text.appendLine("#[allow(dead_code, unused_variables, non_snake_case, unused_mut, unused_parens, unused_braces)]")
            text.appendLine("mod __krs_module {")
        }
        program.bindings?.let { bindings ->
            val base = text.length
            val header = bindings.adapters { name, start, end ->
                val path = cargo?.symbols?.get(name)?.path ?: return@adapters
                val sites = nativeUses[path].orEmpty()
                if (sites.isNotEmpty()) mappings += Mapping(base + start, base + end, sites.first(), sites.drop(1))
            }
            text.appendLine(header.replace("\r\n", "\n"))
        }
        text.taskRuntime(plan.effects)
        if(plan.effects.needsBinary)
            text.appendLine(checkNotNull(javaClass.getResourceAsStream("/krs/stdlib/rust/binary.rs"))
                .bufferedReader().use { it.readText() })
        if(plan.effects.needsTime)
            text.appendLine(checkNotNull(javaClass.getResourceAsStream("/krs/stdlib/rust/time.rs"))
                .bufferedReader().use { it.readText() })
        if(plan.effects.needsExceptions)
            text.appendLine(checkNotNull(javaClass.getResourceAsStream("/krs/stdlib/rust/exception.rs"))
                .bufferedReader().use { it.readText() })
        if(plan.effects.needsMarker)text.appendLine("static __KRS_SUSPENDED:u8=0;")
        if(plan.effects.needsPattern)
            text.appendLine(checkNotNull(javaClass.getResourceAsStream("/krs/stdlib/rust/pattern.rs"))
                .bufferedReader().use { it.readText() })
        if(plan.effects.needsPoints)
            text.appendLine(checkNotNull(javaClass.getResourceAsStream("/krs/stdlib/rust/points.rs"))
                .bufferedReader().use { it.readText() })
        if (plan.effects.standardFunctions.values.any { "__krs_math::" in it.code })
            text.appendLine(checkNotNull(javaClass.getResourceAsStream("/krs/stdlib/rust/libm/scalar.rs"))
                .bufferedReader().use { it.readText() })
        if (plan.effects.needsRandom) text.appendLine(checkNotNull(javaClass.getResourceAsStream(
            "/krs/stdlib/rust/random.rs")).bufferedReader().use { it.readText() })
        for (fn in plan.effects.standardFunctions.values) {
            text.appendLine("// kotlin-stdlib 2.5.0 ${fn.id} [${fn.provider}]")
            text.appendLine("#[allow(unreachable_code, unused_labels)]")
            text.appendLine(fn.code.replaceFirst("fn entry", "fn " + fn.symbol))
        }
        for (record in program.records) emitRecord(record)
        text.regionStorage(families)
        for ((id, definition) in module.declarations) {
            val offset = text.length
            val firstMapping = mappings.size
            val prior = reusable[id.key]
            if (prior != null) {
                text.append(prior.code)
                for (m in prior.positions) mappings += m.copy(start = m.start + offset, end = m.end + offset)
                fragments[id.key] = prior
                continue
            }
            val fn = definition.signature
            val effect = plan.effects[id]
            fallible = effect.fallible || fn.suspending
            exitLabel = null
            exitIndex = 0
            returnRust = if (fn.result.hasCallback) "()" else fn.result.signatureType()
            region = plan.regions.functions.getValue(id)
            summary = plan.functions.getValue(id)
            references = plan.references.getValue(id)
            callbacks = plan.callbacks.getValue(id)
            mapped(fn.site) {
                // Rust 2024 otherwise ties the opaque result to every input lifetime,
                // including a receiver used only to compute a Copy snapshot.
                val generics = mutableListOf<String>()
                if (summary.returned != null) generics += "'a"
                if (fn.generic) generics += "T"
                if (region.input != null) generics += "const N: usize"
                val typeArgs = mutableListOf<String>()
                for (slot in fn.parameters.filter { it.type.callable }) {
                    val demand = callbacks.parameters[slot.index] ?: Demand()
                    val name = "C${slot.index}"
                    typeArgs += name
                    generics += "$name: " + trait(slot.type, demand.kind(slot.type)) +
                        if (demand.escape) " + 'static" else ""
                }
                val bounds = if (generics.isEmpty()) "" else generics.joinToString(", ", "<", ">")
                val captures = typeArgs.joinToString(", ", " + use<", ">")
                text.appendLine()
                if (plan.effects.needsExit || fn.suspending) text.appendLine("#[allow(unreachable_code, unused_labels)]")
                if (fn.suspending) text.append("async ")
                text.append("fn ${names.getValue(id)}$bounds(")
                if (fn.suspending) text.append("__ctx: &__KrsCancel, ")
                region.input?.let {
                    val permission = if (region.writes) "&mut " else "&"
                    text.append("${it.name}: $permission${it.rust}, ")
                }
                fn.parameters.forEachIndexed { i, slot ->
                    if (i > 0) text.append(", ")
                    val mode = summary.parameters[i]
                    val ty = if (region.of(slot) != null && slot.type !is Type.Array) slot.type.rust() else if (slot.type.callable) {
                        val prefix = when (mode) {
                            Pass.READ -> "&"
                            Pass.MUT -> "&mut "
                            else -> ""
                        }
                        prefix + "C$i"
                    } else refType(slot.type, mode, i == summary.returned)
                    mapped(slot.site) { text.append("${binding(slot)}: $ty") }
                }
                text.append(")")
                val output = region.output?.root()
                if (fallible) text.append(" -> Result<$returnRust, __KrsFault>")
                else if (output != null) text.append(" -> (${output.rust}, ${fn.result.rust()})")
                else if (fn.result != Type.UNIT) text.append(" -> " + when (val type = fn.result) {
                    is Type.PairOf -> if (!type.hasCallback) type.rust() else "(impl ${trait(type.first, summary.callbacks[0])}$captures, " +
                        "impl ${trait(type.second, summary.callbacks[1])}$captures)"
                    is Type.Callback, is Type.Property -> "impl " + trait(type, summary.callbacks.single()) + captures
                    else -> refType(type, summary.resultMode, true)
                })
                text.appendLine(" {")
                storage(null, "    ")
                module.bodies.getValue(id).forEach { statement(it, "    ") }
                if (fn.result == Type.UNIT && fallible) text.appendLine("    Ok(())")
                if (fn.result != Type.UNIT && id in plan.effects.protectedFunctions)
                    text.appendLine("    unreachable!(\"K2 verified all return paths\")")
                text.appendLine("}")
                if (fn.suspending && fn.entry) text.appendLine("""
                    fn main() -> Result<(), __KrsFault> {
                        let cancel = __KrsCancel::new(false);
                        __krs_run(__krs_async_main(&cancel), &cancel, -1).map(|_| ())
                    }
                """.trimIndent())
            }
            if (cargo != null) fragments[id.key] = Fragment(text.substring(offset),
                mappings.subList(firstMapping, mappings.size).map { it.copy(start = it.start - offset, end = it.end - offset) })
        }
        if (cargo != null) {
            for (trait in cargo.traits.values.filterNot { it.native }) text.appendLine(trait.rust(cargo,null))
            for ((site, item) in cargo.facade(program, plan, names)) mapped(site) { text.appendLine(item) }
            text.appendLine("}")
            text.appendLine("pub use self::__krs_module::*;")
            if (cargo.inferred) {
                text.appendLine(cargo.modules)
                text.appendLine("}")
            }
        }
        // Rust may include non-ASCII text from the bound implementation or Kotlin literals.
        val code = text.toString()
        val offset = IntArray(code.length + 1)
        var i = 0
        while (i < code.length) {
            val cp = code.codePointAt(i)
            val nextChar = i + Character.charCount(cp)
            offset[nextChar] = offset[i] + when {
                cp < 0x80 -> 1
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            i = nextChar
        }
        return RustSource(code, mappings.map { it.copy(start = offset[it.start], end = offset[it.end]) })
    }

    private fun binding(slot: Slot) = (if (slot.mutable || !slot.type.copyable || slot.type.foreign ||
        (slot.type as? Type.View)?.target?.ephemeral==true) "mut " else "") + "v${slot.index}"

    private fun refType(type: Type, mode: Pass?, tied: Boolean): String {
        if (mode == null || !mode.borrows) return type.signatureType()
        val target = (type as? Type.View)?.target ?: type
        val storage = when (target) {
            Type.TEXT -> "str"
            is Type.Native -> program.bindings!!.rustType(target.declaration.name)
            else -> target.signatureType()
        }
        return "&" + (if (tied) "'a " else "") + (if (mode == Pass.MUT) "mut " else "") + storage
    }

    // Locals can infer concrete adapter types. Item signatures instead need
    // an owned iterator (or an explicit loan of that iterator).
    private fun Type.signatureType():String = when {
        this is Type.Std && shape==Shape.SEQUENCE -> "impl Iterator<Item=${args.single().rust()}>"
        this is Type.Std && shape==Shape.ITERATOR ->
            "std::iter::Peekable<impl Iterator<Item=${args.single().rust()}>>"
        this is Type.Std && shape==Shape.GROUPING ->
            "impl Iterator<Item=(${args[1].rust()},${args[0].rust()})>"
        else -> rust()
    }

    private fun Type.rust(): String = when (this) {
        is Type.Callback -> "Box<dyn ${trait(this, Kind.MUT)}>"
        is Type.PairOf -> "(${first.rust()}, ${second.rust()})"
        is Type.Property -> error("Callable tuples and bound properties use inferred local types")
        Type.INT -> "i32"
        Type.LONG -> "i64"
        Type.BOOL -> "bool"
        Type.UNIT -> "()"
        Type.NEVER -> "std::convert::Infallible"
        Type.TEXT -> "&'static str"
        Type.NULL -> "Option<()>"
        is Type.Object -> if (families.of(this) != null) "usize" else "KrsObject$id"
        is Type.Optional -> "Option<${element.rust()}>"
        is Type.Array -> "Vec<${element.rust()}>"
        is Type.Std -> standardType(this, args.map { it.rust() })
        is Type.Native -> program.bindings!!.ownedType(declaration.name)
        is Type.View -> (when (mode) {
            Pass.MUT -> "&mut "
            Pass.STATIC -> "&'static "
            else -> "&"
        }) + when (target) {
            Type.TEXT -> "str"
            is Type.Native -> program.bindings!!.rustType(target.declaration.name)
            else -> target.rust()
        }
    }

    private inline fun mapped(site: SourceSpan, emit: () -> Unit) {
        val start = text.length
        emit()
        mappings += Mapping(start, text.length, site)
    }

    private fun emitRecord(record: Record) {
        mapped(record.site) {
            val name = "KrsObject${record.id}"
            val public = program.bindings?.cargo?.exported(record.publicName) == true
            if (public) text.appendLine("type $name = ${record.name};\npub struct ${record.name} {")
            else text.appendLine("struct $name {")
            // Prevent zero-sized instances from sharing an address during an identity comparison.
            if (record.needsPadding) text.appendLine("    _identity: u8,")
            for (field in record.fields) {
                text.appendLine("    ${if (public) "pub " else ""}${field.rustName}: ${field.type.rust()},")
            }
            text.appendLine("}")
            text.appendLine("impl PartialEq for $name {")
            text.append("    fn eq(&self, other: &Self) -> bool { ")
            if (!record.data) text.append("std::ptr::eq(self, other)")
            else record.fields.filter { it.parameter != null }.sortedBy { it.parameter }.forEachIndexed { i, field ->
                if (i > 0) text.append(" && ")
                val left = "self.${field.rustName}"
                val right = "other.${field.rustName}"
                val type = (field.type as? Type.Optional)?.element ?: field.type
                if (type is Type.Array && !type.list) identity(field.type, { text.append(left) }, { text.append(right) })
                else text.append("($left == $right)")
            }
            text.appendLine(" }\n}")
        }
    }

    private fun statement(stmt: Statement, indent: String) {
        mapped(stmt.site) {
            text.append(indent)
            when (stmt) {
                is Bind -> {
                    text.append("let ${binding(stmt.slot)}")
                    if (stmt.slot.index !in references && !stmt.slot.type.hasCallback && !stmt.slot.type.ephemeral)
                        text.append(": ${stmt.slot.type.rust()}")
                    if (stmt.value != null) {
                        text.append(" = ")
                        if (stmt.slot.receiverTemp && (region.of(stmt.slot) == null || stmt.slot.type is Type.Array)) {
                            text.append("&mut ")
                            address(stmt.value, indent, true)
                        } else expression(stmt.value, indent)
                    }
                }
                is Return -> {
                    val label = exitLabel
                    text.append(when {
                        label != null -> "break '$label __KrsExit::Return("
                        fallible -> "return Ok("
                        else -> "return "
                    })
                    val owner = region.output?.root()
                    if (lambdaDepth == 0 && owner != null) {
                        text.append("{ let entry = ")
                        expression(stmt.value, indent)
                        text.append("; (${owner.name}, entry) }")
                    } else if (lambdaDepth != 0 || summary.viewMode != null) expression(stmt.value, indent)
                    else argument(stmt.value, summary.resultMode, indent, false)
                    if (label != null || fallible) text.append(")")
                }
                is Jump -> text.append(if (stmt.stop) "break" else "continue")
                is Loop -> {
                    if (stmt.post) {
                        text.append("{ let mut first = true; while { if first { first = false; true } else { ")
                        expression(stmt.condition, indent)
                        text.append(" } }")
                    } else {
                        text.append("while ")
                        expression(stmt.condition, indent)
                    }
                    text.appendLine(" {")
                    storage(stmt, indent + "    ")
                    stmt.body.forEach { statement(it, indent + "    ") }
                    text.append("$indent}")
                    if (stmt.post) text.append(" }")
                }
                is Expr -> {
                    if (stmt is Expr.Read || stmt is Expr.Load) text.append("let _ = &")
                    expression(stmt, indent)
                }
            }
            text.appendLine(";")
        }
    }

    private fun expression(e: Expr, indent: String) {
        fun emit(child: Expr) = expression(child, indent)
        mapped(e.site) {
            when (e) {
                is Expr.Library -> emitLibrary(e, indent)
                is Expr.Try -> guarded(e, indent)
                is Expr.Raise -> {
                    text.append("{ let error = ")
                    if (e.rethrow != null) text.append("__caught${e.rethrow.index}")
                    else {
                        text.append("__KrsFault { kind: __KrsKind::${e.fault}, message: ")
                        emit(e.message)
                        text.append(" }")
                    }
                    text.append("; ")
                    propagate()
                    text.append(" }")
                }
                is Expr.Pause -> {
                    text.append("(match __krs_pause(__ctx).await")
                    unwrapResult()
                }
                is Expr.Task -> task(e, indent)
                is Expr.Lambda -> emitLambda(e, indent)
                is Expr.Bound -> emitBound(e, indent)
                is Expr.Invoke -> invoke(e, indent)
                is Expr.PairOf -> { text.append("("); emit(e.first); text.append(", "); emit(e.second); text.append(")") }
                is Expr.Literal -> text.append(when (e.type) {
                    is Type.Std -> when ((e.value)) {
                        is dev.evilkt.krs.ir.Pattern -> {
                            val pattern=e.value
                            val atoms=pattern.atoms.joinToString(","){ atom ->
                                val spans=atom.intervals.joinToString(",") { "(${it.first},${it.last})" }
                                "(&[$spans],${atom.negated},'${atom.quantifier}')"
                            }
                            val group=pattern.group?.let { "Some(${rustString(it)})" } ?: "None"
                            "__KrsPattern{atoms:&[$atoms],start:${pattern.start},end:${pattern.end},fold_case:${pattern.foldCase},group:$group,source:${rustString(pattern.source)},literal:${pattern.literal}}"
                        }
                        is String -> rustString(e.value)
                        is Char -> "${e.value.code}u16"
                        is Double -> when {
                            e.value.isNaN() -> "f64::NAN"
                            e.value == Double.POSITIVE_INFINITY -> "f64::INFINITY"
                            e.value == Double.NEGATIVE_INFINITY -> "f64::NEG_INFINITY"
                            else -> "${e.value}f64"
                        }
                        is Float -> when {
                            e.value.isNaN() -> "f32::NAN"
                            e.value == Float.POSITIVE_INFINITY -> "f32::INFINITY"
                            e.value == Float.NEGATIVE_INFINITY -> "f32::NEG_INFINITY"
                            else -> "${e.value}f32"
                        }
                        else -> "(${e.value}${if(e.type.shape in setOf(Shape.UBYTE,Shape.USHORT,Shape.UINT,Shape.ULONG)) "i128 as " else ""}${e.type.rust()})"
                    }
                    Type.NULL -> "None::<()>"
                    Type.UNIT -> "()"
                    Type.TEXT -> rustString(e.value as String)
                    Type.BOOL -> e.value.toString()
                    else -> "${e.value}${e.type.rust()}"
                })
                is Expr.Read -> {
                    val v = "v${e.slot.index}"
                    val borrowed = e.slot.index in references && e.type !is Type.View &&
                        (region.of(e.slot) == null || e.type is Type.Array)
                    text.append(if (borrowed) "(*$v)" else v)
                }
                is Expr.Add -> {
                    text.append("(")
                    emit(e.left)
                    text.append(").wrapping_add(")
                    emit(e.right)
                    text.append(")")
                }
                is Expr.Call -> {
                    val callee = program.module.declarations.getValue(e.target).signature
                    val result = callee.suspending || plan.effects[e.target].fallible
                    if (callee.result == Type.NEVER) text.append("(match ")
                    if (result) text.append("(match ")
                    val modes = callbacks.calls[e] ?: plan.functions.getValue(e.target).parameters
                    val split = separateElements(e.arguments, modes)
                    if (region.of(e) != null || e in region.calls) regionCall(e, indent)
                    else if (split != null && !callee.suspending) {
                        text.append("{ let (lo, hi) = ")
                        address(split.array, indent, true)
                        text.append(".split_at_mut(${split.high}); ${names.getValue(e.target)}(")
                        for (i in 0..1) {
                            if (i == 1) text.append(", ")
                            mapped(e.arguments[i].site) {
                                text.append(if (modes[i] == Pass.MUT) "&mut " else "&")
                                text.append(if (split.indices[i] == split.high) "hi[0]" else "lo[${split.indices[i]}]")
                            }
                        }
                        text.append(") }")
                    } else if (callee.setter && e.arguments.first() is Expr.Read) {
                        // The RHS may call the getter. Evaluate it before activating the setter borrow.
                        text.append("{ let rhs = ")
                        argument(e.arguments[1], modes[1], indent, false)
                        text.append("; ${names.getValue(e.target)}(")
                        argument(e.arguments[0], modes[0], indent, false)
                        text.append(", rhs) }")
                    } else {
                        text.append(names.getValue(e.target)).append('(')
                        if (callee.suspending) text.append("__ctx, ")
                        e.arguments.forEachIndexed { i, arg ->
                            if (i > 0) text.append(", ")
                            argument(arg, modes[i], indent, false)
                        }
                        text.append(")")
                    }
                    if (callee.suspending) text.append(".await")
                    if (result) unwrapResult()
                    if (callee.result == Type.NEVER) text.append(" {})")
                }
                is Expr.External -> {
                    val fn = program.bindings!!.functions[e.index]
                    val inputs = fn.inputs
                    val async = e.index in program.bindings!!.cargo?.asyncFunctions.orEmpty()
                    if (async) text.append("(match __krs_native(__ctx, ")
                    val setter = program.bindings!!.cargo?.symbols?.get(fn.name)?.setter == true && e.args.first() is Expr.Read
                    if (setter) {
                        text.append("{ let rhs = ")
                        emit(e.args[1])
                        text.append("; ")
                    }
                    text.append("__krs_ffi_${e.index}(")
                    e.args.forEachIndexed { i, arg ->
                        if (i > 0) text.append(", ")
                        if (setter && i == 1) text.append("rhs") else argument(arg, inputs[i].mode, indent, true)
                    }
                    text.append(")")
                    if (setter) text.append(" }")
                    if (async) {
                        text.append(").await")
                        unwrapResult()
                    }
                }
                is Expr.Binary -> {
                    text.append("("); emit(e.left)
                    when (e.op) {
                        "-" -> text.append(").wrapping_sub(")
                        "*" -> text.append(").wrapping_mul(")
                        else -> text.append(" ${e.op} ")
                    }
                    emit(e.right); text.append(")")
                }
                is Expr.Branch -> {
                    text.append("if "); emit(e.condition); text.append(" { ")
                    emit(e.yes); text.append(" } else { "); emit(e.no); text.append(" }")
                }
                is Expr.Exit -> {
                    text.append("{ "); statement(e.action, ""); text.append(" }")
                }
                is Expr.Print -> {
                    text.append(if (e.newline) "println!" else "print!")
                    text.append("(\"{}\", ")
                    if (e.value.type is Type.PairOf) {
                        text.append("{let pair = &(");emit(e.value);text.append("); format!(\"({}, {})\",pair.0,pair.1)}")
                    } else if (e.value.type is Type.Optional) {
                        text.append("(");emit(e.value);text.append(").as_ref().map_or_else(||String::from(\"null\"),ToString::to_string)")
                    } else if (e.value.type == Type.Std(Shape.CHAR)) {
                        text.append("char::from_u32(("); emit(e.value); text.append(") as u32).unwrap_or(char::REPLACEMENT_CHARACTER)")
                    } else if (e.value.type in listOf(Type.Std(Shape.DOUBLE),Type.Std(Shape.FLOAT))) {
                        text.append("{let n = "); emit(e.value)
                        text.append("; if n.is_infinite() { if n.is_sign_positive() {\"Infinity\".to_owned()} else {\"-Infinity\".to_owned()} } else { format!(\"{:?}\", n) }}")
                    } else emit(e.value)
                    text.append(")")
                }
                is Expr.Not -> { text.append("!("); emit(e.value); text.append(")") }
                is Expr.Wrap -> if (e.value.type == Type.NULL) {
                    text.append("None::<${(e.type as Type.Optional).element.rust()}>")
                } else { text.append("Some("); emit(e.value); text.append(")") }
                is Expr.Unwrap -> { text.append("("); emit(e.value); text.append(").expect(\"null assertion\")") }
                is Expr.Compare -> {
                    if (families.of(e.a.type) != null && e.a.type !is Type.Array) regionCompare(e, indent)
                    else if (e.a.type.hasCallback || (e.a as? Expr.Wrap)?.value?.type==Type.NULL ||
                        (e.b as? Expr.Wrap)?.value?.type==Type.NULL) {
                        val value = if ((e.a as? Expr.Wrap)?.value?.type == Type.NULL) e.b else e.a
                        text.append("("); emit(value); text.append(").is_none()")
                    } else if (e.a.type is Type.Optional) {
                        fun option(arg: Expr) {
                            if (arg !is Expr.Wrap) {
                                text.append("("); emit(arg); text.append(").as_ref()")
                            } else if (arg.value.type == Type.NULL) {
                                text.append("None::<&${(arg.type as Type.Optional).element.rust()}>")
                            } else {
                                text.append("Some(&"); emit(arg.value); text.append(")")
                            }
                        }
                        if (e.identity && e.a.type.handle) {
                            text.append("(match ("); option(e.a); text.append(", "); option(e.b)
                            text.append(") { (Some(a), Some(b)) => std::ptr::eq(a,b), (None,None) => true, _ => false })")
                        } else { text.append("("); option(e.a); text.append(" == "); option(e.b); text.append(")") }
                    } else if (e.identity && e.a.type.handle) identity(e.a.type,
                        { address(e.a, indent, false) }, { address(e.b, indent, false) })
                    else {
                        text.append("("); address(e.a, indent, false)
                        text.append(" == "); address(e.b, indent, false); text.append(")")
                    }
                }
                is Expr.Block -> {
                    text.appendLine("{")
                    val inner = indent + "    "
                    e.prefix.forEach { statement(it, inner) }
                    text.append(inner)
                    expression(e.value, inner)
                    text.append("\n$indent}")
                }
                is Expr.New -> {
                    val group = region.of(e)
                    if (group == null) construct(e, indent)
                    else {
                        text.append("{ let node = "); construct(e, indent)
                        text.append("; ${group.name}.add${e.record.id}(node) }")
                    }
                }
                is Expr.ArrayOf -> {
                    text.append("vec![")
                    for (element in e.elements) { emit(element); text.append(", ") }
                    text.append("]")
                }
                is Expr.Load -> place(e.place, indent)
                is Expr.Store -> store(e, indent)
            }
        }
    }

    private fun emitLibrary(e: Expr.Library, indent: String) {
        if (e.op=="emptyOptionalSequence") {
            val item=((e.type as Type.Optional).element as Type.Std).args.single()
            text.append("None::<std::iter::Empty<${item.rust()}>>")
            return
        }
        e.verified?.let { fn ->
            if (fn.faults.isNotEmpty()) text.append("(match ")
            text.append(fn.symbol).append('(')
            for ((i,arg) in e.args.withIndex()) {
                if (i != 0) text.append(", ")
                argument(arg,fn.modes[i],indent,false)
            }
            text.append(")")
            if (fn.faults.isNotEmpty()) unwrapResult()
            return
        }
        text.append("{ ")
        if (e.op == "failed") {
            text.append("Err(__caught${(e.args.single() as Expr.Read).slot.index}) }")
            return
        }
        val recovery = e.op.substringBefore('#') in setOf("recover","getOrElse")
        for ((i, arg) in e.args.withIndex()) {
            if (i == 1 && recovery) break
            text.append("let mut __p$i = ")
            if(i==0 && e.op.startsWith("member.cursor.")) {
                if(arg is Expr.Read)text.append("&mut v${arg.slot.index}")else expression(arg,indent)
            } else if (i==0 && e.op.startsWith("stream.") && (arg.type as? Type.View)?.target?.ephemeral==true) {
                if (arg is Expr.Read) text.append("&mut v${arg.slot.index}") else expression(arg,indent)
            } else if(e.op in listOf("hasNext","next") && arg is Expr.Library && (arg.type as? Type.View)?.target?.ephemeral==true){
                expression(arg,indent)
            } else if (e.op in listOf("hasNext","next") && arg is Expr.Read) {
                text.append("&mut v${arg.slot.index}")
            } else if (arg is Expr.Lambda && i == 1 && (e.args.first().type as? Type.Array)?.element?.copyable == false) {
                val p = arg.parameters.single()
                text.append("|v${p.index}: &${p.type.rust()}| -> ${arg.signature.result.rust()} {")
                lambdaBody(arg,indent,false)
            } else argument(arg, e.modes[i], indent, false)
            text.append("; ")
        }
        if (recovery) {
            val slot = e.op.substringAfter('#').toInt()
            val wrap = e.op.startsWith("recover")
            text.append("match __p0 { Ok(v) => ${if(wrap) "Ok(v)" else "v"}, Err(error) => { ")
            text.append("let __caught$slot=error; let v$slot=error.message; ")
            if (wrap) text.append("Ok(")
            expression(e.args[1],indent)
            if (wrap) text.append(")")
            text.append(" } } }")
            return
        }
        val rust = standardOperation(e, e.type.rust(), program.records)
        if (e.fault == null) text.append(rust)
        else {
            text.append("match $rust { Ok(v) => v, Err(reason) => { let error = ")
            if (e.op == "unwrapResult") text.append("reason")
            else {
                val detail=when(e.op) {
                    "time.deprecatedNow" -> "An operation is not implemented."
                    "deepInvoke" -> "Should not be called from DeepRecursiveScope"
                    else -> "${e.op} failed"
                }
                text.append("__KrsFault { kind: __KrsKind::${e.fault}, message: \"$detail\" }")
            }
            text.append("; ")
            propagate()
            text.append(" } }")
        }
        text.append(" }")
    }

    private fun address(e: Expr, indent: String, mutable: Boolean) {
        when (e) {
            is Expr.Load -> place(e.place, indent, mutable)
            is Expr.Unwrap -> {
                // Borrow the unwrapped owner itself. Borrowing through as_ref()
                // on a fresh Option would drop it before the next operation.
                if (e.value is Expr.Library && e.value.from==null && e.value.type is Type.Optional) {
                    expression(e,indent)
                    return
                }
                text.append("(*(")
                address(e.value, indent, mutable)
                text.append(if (mutable) ").as_mut()" else ").as_ref()")
                text.append(".expect(\"null assertion\"))")
            }
            is Expr.Call -> {
                if (e.type !is Type.View && plan.functions.getValue(e.target).returned != null) {
                    text.append("(*"); expression(e, indent); text.append(")")
                } else expression(e, indent)
            }
            else -> expression(e, indent)
        }
    }

    private fun place(p: Place, indent: String, mutable: Boolean = false) {
        when (p) {
            is Place.Part -> { address(p.pair, indent, mutable); text.append(".${p.index}") }
            is Place.Local -> text.append("v${p.slot.index}")
            is Place.Member -> {
                val group = region.of(p.receiver)
                if (group == null) address(p.receiver, indent, mutable)
                else {
                    val id = (p.receiver.type as Type.Object).id
                    val borrow = if (mutable) "as_mut" else "as_ref"
                    text.append("({ let idx = ")
                    expression(p.receiver, indent)
                    text.append("; ${group.name}.n$id[idx].$borrow().unwrap() })")
                }
                text.append(".${p.field.rustName}")
            }
            is Place.Element -> {
                address(p.receiver, indent, mutable)
                text.append("["); expression(p.index, indent); text.append(" as usize]")
            }
        }
    }

    private fun store(e: Expr.Store, indent: String) {
        text.append("{ ")
        when (val p = e.place) {
            is Place.Part -> error("Cannot assign a Pair component")
            is Place.Local -> { place(p, indent); text.append(" = "); expression(e.value, indent) }
            is Place.Member -> {
                if (region.of(p.receiver) != null) regionStore(p, e, indent)
                else if (p.receiver is Expr.Read) {
                    place(p, indent); text.append(" = "); stored(e.value, indent)
                } else {
                    text.append("let target = &mut "); place(p, indent, true)
                    text.append("; *target = "); stored(e.value, indent)
                }
            }
            is Place.Element -> {
                val simple = p.receiver is Expr.Read
                if (!simple) {
                    text.append("let container = &mut "); address(p.receiver, indent, true); text.append("; ")
                }
                text.append("let index = "); expression(p.index, indent)
                text.append("; let item = "); expression(e.value, indent)
                text.append("; ")
                if (simple) expression(p.receiver, indent) else text.append("container")
                text.append("[index as usize] = item")
            }
        }
        text.append("; }")
    }

    private fun argument(arg: Expr, pass: Pass?, indent: String, external: Boolean) {
        mapped(arg.site) {
            val view = arg.type is Type.View
            text.append(when (pass) {
                Pass.COPY -> if (view) "*" else ""
                Pass.MUT -> if (view) "&mut *" else "&mut "
                Pass.READ, Pass.STATIC -> when {
                    arg.type == Type.TEXT -> ""
                    view -> "&*"
                    else -> "&"
                }
                else -> ""
            })
            if (pass?.borrows == true) address(arg, indent, pass == Pass.MUT) else expression(arg, indent)
            val borrowedNative = arg is Expr.Read && arg.slot.index in references ||
                arg is Expr.Call && plan.functions.getValue(arg.target).returned != null
            if (program.bindings?.cargo == null && !borrowedNative && (external || pass?.borrows == true) && pass != Pass.MOVE &&
                (arg.type as? Type.Native)?.declaration?.kind == RustKind.OWNED)
                text.append(".0")
        }
    }

    private fun identity(type: Type, left: () -> Unit, right: () -> Unit) {
        if (type is Type.Optional) {
            text.append("(match (&"); left(); text.append(", &"); right()
            text.append(") { (Some(a), Some(b)) => std::ptr::eq(a, b), (None, None) => true, _ => false })")
        } else {
            text.append("std::ptr::eq(&"); left(); text.append(", &"); right(); text.append(")")
        }
    }

    private val Record.needsPadding get() = fields.all { it.type == Type.UNIT }

    private fun construct(e: Expr.New, indent: String) {
        text.append("{ ")
        val stableBase = e.copyOf is Expr.Read
        fun base(value: Expr) {
            val g = region.of(value)
            if (g != null) {
                text.append("let origin = "); expression(value, indent)
                text.append("; let base = ${g.name}.n${e.record.id}[origin].as_ref().unwrap(); ")
            } else {
                text.append("let base = &"); expression(value, indent); text.append("; ")
            }
        }
        if (e.copyOf != null && !stableBase) base(e.copyOf)
        for ((i, arg) in e.args.withIndex()) if (arg != null) {
            text.append("let p$i = "); stored(arg, indent); text.append("; ")
        }
        if (e.copyOf != null && stableBase) base(e.copyOf)
        text.append("KrsObject${e.record.id} { ")
        if (e.record.needsPadding) text.append("_identity: 0, ")
        for (field in e.record.fields) {
            text.append("${field.rustName}: ")
            val index = field.parameter
            if (index == null) expression(field.initial!!, indent)
            else if (e.args[index] == null) text.append("base.${field.rustName}")
            else text.append("p$index")
            text.append(", ")
        }
        text.append("} }")
    }

    // A temporary text window may be borrowed for the duration of an
    // invocation when the result is a scalar and cannot contain the slice.
    private fun callbackInput(type: Type, result: Type) =
        if (type == Type.TEXT && (result in scalarTypes.values || result==Type.UNIT)) "&str" else type.rust()

    private fun trait(type: Type, kind: Kind): String = when (type) {
        is Type.Callback -> "${kind.trait}(${type.inputs.joinToString { callbackInput(it,type.result) }}) -> ${type.result.rust()}"
        is Type.Property -> if (type.mutable)
            "FnMut(Option<${type.value.rust()}>) -> Option<${type.value.rust()}>"
            else "Fn() -> ${type.value.rust()}"
        else -> error("Not a callback type")
    }

    private fun propagate() {
        text.append(when {
            catchLabel != null -> "break '$catchLabel error"
            exitLabel != null -> "break '$exitLabel __KrsExit::Fail(error)"
            fallible -> "return Err(error)"
            else -> "unreachable!(\"all fault tags were handled\")"
        })
    }

    private fun unwrapResult() {
        text.append(" { Ok(value) => value, Err(error) => { ")
        propagate()
        text.append(" } })")
    }

    private fun guarded(e: Expr.Try, indent: String) {
        val outer = exitLabel
        val enclosingCatch = catchLabel
        val id = exitIndex++
        val ty = "__KrsExit<${e.type.rust()}, $returnRust>"
        val inner = "$indent    "
        text.appendLine("{")
        exitLabel = "finish$id"
        catchLabel = if (e.handlers.isNotEmpty()) "catch$id" else null
        text.appendLine("${inner}let outcome: $ty = '$exitLabel: {")
        // Only failed paths reach the catch block. Joining the normal path first
        // would lose Rust's proof that a later move did not run on those paths.
        if (catchLabel != null) text.appendLine("${inner}let error: __KrsFault = '$catchLabel: {")
        text.append("${inner}break '$exitLabel __KrsExit::Value(")
        expression(e.body, inner)
        text.appendLine(");")
        catchLabel = null
        if (e.handlers.isNotEmpty()) {
            text.appendLine("$inner}; match error.kind {")
            for (handler in e.handlers) {
                val pattern = Fault.entries.filter { handler.kind.accepts(it) }.joinToString(" | ") { "__KrsKind::$it" }
                text.append("${inner}    kind if matches!(kind, $pattern) => { ")
                text.append("let __caught${handler.slot.index} = error; let v${handler.slot.index} = error.message; __KrsExit::Value(")
                expression(handler.body, "$inner    ")
                text.appendLine(") },")
            }
            text.appendLine("${inner}    _ => __KrsExit::Fail(error),\n$inner}")
        }
        text.appendLine("$inner};")
        exitLabel = outer
        catchLabel = enclosingCatch
        e.cleanup?.let { statement(it, inner) }
        text.appendLine("${inner}match outcome {")
        text.appendLine("${inner}    __KrsExit::Value(value) => value,")
        val ret = when {
            outer != null -> "break '$outer __KrsExit::Return(value)"
            fallible -> "return Ok(value)"
            else -> "return value"
        }
        text.appendLine("${inner}    __KrsExit::Return(value) => $ret,")
        text.append("${inner}    __KrsExit::Fail(error) => { ")
        propagate()
        text.appendLine(" },\n$inner}")
        text.append("$indent}")
    }

    private fun task(e: Expr.Task, indent: String) {
        val inner = "$indent    "
        text.append("(match { ")
        if (e.kind.async) {
            text.append("let limit = ")
            if (e.cancelAfter == null) text.append("-1") else expression(e.cancelAfter, indent)
            text.appendLine("; let flag = __KrsCancel::new(false); let __ctx = &flag;")
            text.appendLine("${inner}let job = async move {")
        } else {
            text.append("std::thread::scope(|scope| scope.spawn(")
            if (e.kind == TaskKind.MOVE) text.append("move ")
            text.appendLine("|| -> Result<(), __KrsFault> {")
        }
        lambdaBody(e.block, inner, true)
        if (e.kind.async) {
            val scheduler = if (e.kind.worker) "__krs_migrate" else "__krs_run"
            text.append("; $scheduler(job, __ctx, limit)")
        } else text.append(").join().expect(\"worker panic\"))")
        text.append(" }")
        unwrapResult()
    }

    private fun emitLambda(e: Expr.Lambda, indent: String) {
        if (e in callbacks.escaping) text.append("move ")
        text.append(e.parameters.joinToString(", ", "|", "|") { "${binding(it)}: ${callbackInput(it.type,e.signature.result)}" })
        text.appendLine(" -> ${e.signature.result.rust()} {")
        lambdaBody(e, indent, false)
    }

    private fun lambdaBody(e: Expr.Lambda, indent: String, task: Boolean) {
        val outer = exitLabel
        val enclosingCatch = catchLabel
        val previous = fallible
        val result = returnRust
        exitLabel = null
        catchLabel = null
        fallible = task
        returnRust = e.signature.result.rust()
        if (e in callbacks.escaping) {
            for (g in region.captures[e].orEmpty()) text.appendLine("$indent    let _hold${g.id} = &${g.name};")
            // Anchor the precise owned subobject even if only a Copy field is read.
            for (capture in callbacks.captures.getValue(e)) {
                val path = capture.route.path
                if (path.root.type.copyable || region.of(path.root) != null) continue
                var type = path.root.type
                text.append("$indent    let _owner${path.root.index} = &v${path.root.index}")
                for (part in path.parts) {
                    val record = program.records[(type as Type.Object).id]
                    val field = record.fields.single { it.name == (part as Projection.Member).name }
                    text.append(".${field.rustName}")
                    type = field.type
                }
                text.appendLine(";")
            }
        }
        lambdaDepth++
        e.body.forEach { statement(it, "$indent    ") }
        if (task) text.appendLine("$indent    Ok::<(), __KrsFault>(())")
        lambdaDepth--
        returnRust = result
        fallible = previous
        exitLabel = outer
        catchLabel = enclosingCatch
        text.append("$indent}")
    }

    /** Only stored, type-erased function fields use unique boxes. A local closure
     * and each returned impl Fn* keep their concrete Rust types. */
    private fun stored(e: Expr, indent: String) {
        val value = if (e is Expr.Wrap) e.value else e
        if (value.type !is Type.Callback || value is Expr.Load && value.place is Place.Member) {
            expression(e, indent)
            return
        }
        if (e is Expr.Wrap) text.append("Some(")
        text.append("Box::new(")
        expression(value, indent)
        text.append(") as ${value.type.rust()}")
        if (e is Expr.Wrap) text.append(")")
    }

    private fun invoke(e: Expr.Invoke, indent: String) {
        val property = e.callback.type as? Type.Property
        val write = property != null && e.args.isNotEmpty()
        val staged = write && e.callback is Expr.Read
        if (staged) {
            text.append("{ let next_value = ")
            expression(e.args.single(), indent)
            text.append("; ")
        }
        if (write) text.append("{ ")
        text.append("(")
        address(e.callback, indent, callbacks.kinds[e.callback]?.singleOrNull() == Kind.MUT)
        text.append(")(")
        if (property?.mutable == true) {
            if (write) {
                text.append("Some(")
                if (staged) text.append("next_value") else expression(e.args.single(), indent)
                text.append(")")
            } else text.append("None")
        } else {
            for ((i, value) in e.args.withIndex()) {
                if (i > 0) text.append(", ")
                expression(value, indent)
            }
        }
        text.append(")")
        if (property?.mutable == true && !write) text.append(".expect(\"property read\")")
        if (write) text.append("; }")
        if (staged) text.append(" }")
    }

    private fun emitBound(e: Expr.Bound, indent: String) {
        val write = e.property.mutable
        val borrowed = e in callbacks.borrowedProperties
        val fieldOnly = borrowed && e.getter == null && e.setter == null
        text.append("{ let mut bound = ")
        if (borrowed) text.append(if (write) "&mut " else "&")
        address(e.receiver, indent, write)
        if (fieldOnly) text.append(".${e.field!!.rustName}")
        text.append("; move ")
        val target = if (borrowed) "(*bound)" else "bound"
        fun access(id: SymbolId?, set: Boolean): String {
            if (id == null) {
                val member = if (fieldOnly) target else "$target.${e.field!!.rustName}"
                return member + if (set) " = new_value" else ""
            }
            val pass = plan.functions.getValue(id).parameters.first()
            val prefix = if (pass == Pass.MUT) "&mut " else "&"
            val tail = if (set) ", new_value" else ""
            return "${names.getValue(id)}($prefix$target$tail)"
        }
        if (write) {
            text.append("|value: Option<${e.property.value.rust()}>| match value { ")
            text.append("Some(new_value) => { ${access(e.setter, true)}; None }, ")
            text.append("None => Some(${access(e.getter, false)}) }")
        } else text.append("|| ${access(e.getter, false)}")
        text.append(" }")
    }

    private fun storage(loop: Loop?, indent: String) {
        for (group in region.roots()) {
            if (group.loop !== loop || group.origin == Origin.PARAMETER) continue
            text.append("${indent}let mut ${group.name}: ${group.rust}")
            // A factory skipped by an optional branch can still transfer a None entry.
            if (group.origin == Origin.LOCAL || group.conditional)
                text.append(" = KrsRegion${group.family}::new()")
            text.appendLine(";")
        }
    }

    private fun regionCall(e: Expr.Call, indent: String) {
        val target = plan.regions.functions.getValue(e.target)
        val input = region.calls[e]?.root()
        val result = region.of(e)
        text.append("{ ")
        val params = plan.functions.getValue(e.target).parameters
        for ((i, arg) in e.arguments.withIndex()) {
            text.append("let arg$i = ")
            if (families.of(arg.type) != null && arg.type !is Type.Array) expression(arg, indent)
            else argument(arg, params[i], indent, false)
            text.append("; ")
        }
        if (result != null) text.append("let (owner, entry) = ")
        text.append(names.getValue(e.target)).append('(')
        if (input != null) {
            val borrow = if (target.writes) "&mut " else "&"
            text.append(borrow)
            if (input.origin == Origin.PARAMETER) text.append("*")
            text.append("${input.name}, ")
        }
        text.append(e.arguments.indices.joinToString { "arg$it" }).append(')')
        if (result != null) text.append("; ${result.name} = owner; entry")
        text.append(" }")
    }

    private fun regionCompare(e: Expr.Compare, indent: String) {
        val left = region.of(e.a)
        val right = region.of(e.b)
        text.append("{ let a = "); expression(e.a, indent)
        text.append("; let b = "); expression(e.b, indent)
        val ty = (e.a.type as? Type.Optional)?.element ?: e.a.type
        if (!e.identity && ty is Type.Object && program.records[ty.id].data && left != null && right != null) {
            fun read(g: Group, v: String): String {
                val slots = "${g.name}.n${ty.id}"
                return if (e.a.type is Type.Optional) "$v.map(|i| $slots[i].as_ref().unwrap())" else "$slots[$v].as_ref().unwrap()"
            }
            text.append("; ${read(left, "a")} == ${read(right, "b")}")
        } else if (left === right) text.append("; a == b")
        else if (e.a.type is Type.Optional) text.append("; a.is_none() && b.is_none()")
        else text.append("; false")
        text.append(" }")
    }

    private fun regionStore(p: Place.Member, e: Expr.Store, indent: String) {
        val g = requireNotNull(region.of(p.receiver))
        val id = (p.receiver.type as Type.Object).id
        text.append("let idx = "); expression(p.receiver, indent)
        text.append("; let item = "); stored(e.value, indent)
        text.append("; ${g.name}.n$id[idx].as_mut().unwrap().${p.field.rustName} = item")
    }

    private fun rustString(value: String): String = buildString {
        append('"')
        for (c in value) when (c) {
            '\\', '"' -> append('\\').append(c)
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(c)
        }
        append('"')
    }
}
