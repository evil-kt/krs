package dev.evilkt.krs.ir

import dev.evilkt.kcore.compiler.ModuleIr
import dev.evilkt.kcore.type.SymbolId
import dev.evilkt.krs.*
import dev.evilkt.krs.interop.Bindings

/** All identities here are detached from K2. Types describe representation, never object identity. */
internal class Program(
    val module: ModuleIr<Signature, List<Statement>>,
    val records: List<Record>,
    val bindings: Bindings?,
    val external: dev.evilkt.kcore.compiler.ExternalSnapshot,
    val calls: List<Pair<SourceSpan,SymbolId>> = emptyList(),
)

internal sealed interface Type {
    data object INT : Type
    data object LONG : Type
    data object BOOL : Type
    data object UNIT : Type
    data object NEVER : Type
    data object TEXT : Type
    data object NULL : Type
    data class Object(val id: Int) : Type
    data class Optional(val element: Type) : Type
    data class Array(val element: Type, val list: Boolean = false) : Type
    data class Std(val shape: Shape, val args: List<Type> = emptyList()) : Type
    data class Native(val declaration: RustType) : Type
    data class View(val target: Type, val mode: Pass) : Type
    data class Callback(val inputs: List<Type>, val result: Type) : Type
    data class Property(val value: Type, val mutable: Boolean) : Type
    data class PairOf(val first: Type, val second: Type) : Type
}

internal enum class Shape {
    CHAR, BYTE, SHORT, FLOAT, UBYTE, USHORT, UINT, ULONG, DOUBLE, TEXT, BUILDER, MAP, SET,
    RANGE, REVERSED, ITERATOR, SEQUENCE, RESULT, NATIVE_RESULT, BOX, HASH_MAP, PARAMETER,
    FILE, CONTEXT, RANDOM, OPEN_RANGE, ATOMIC, ATOMIC_ARRAY,
    CODE_POINT, CATEGORY, HEX_FORMAT, DURATION, TIME_UNIT, INSTANT, MONOTONIC, TIMER, KCLASS, KTYPE, TRIPLE, GROUPING,
    POINT_CURSOR, DEFAULT_MAP, REGEX, MATCH, CLOCK, LOCAL_LAZY, COMPLETION, SYNC_BLOCK, CANCEL_ERROR,
    ENUM_ATOMIC, ENUM_ATOMIC_ARRAY, SUSPENDED, EXCEPTION_OBJECT, DEEP_FUNCTION, LIST_CURSOR,
    DEPRECATION, LAZY_MODE, RETENTION, TARGET, INVOCATION, VARIANCE, REGEX_OPTION, VERSION, IDENTITY,
    MARK, TEST_TIME, TEST_MARK, UUID, BASE64, PADDING, PROJECTION, TYPE_PARAMETER, ANNOTATION, PROP_KEY, DELEGATE, OBSERVE, VETO, PROVIDER, READ_ONLY, OPT_IN_LEVEL,
    CTX_KEY, CTX_ELEMENT, INTERCEPTOR
}
internal val standardScalars = mapOf(
    "kotlin.text.unicode.CodePoint" to Shape.CODE_POINT, "kotlin.text.CharCategory" to Shape.CATEGORY,
    "kotlin.text.HexFormat" to Shape.HEX_FORMAT, "kotlin.time.Duration" to Shape.DURATION,
    "kotlin.time.DurationUnit" to Shape.TIME_UNIT, "java.util.concurrent.TimeUnit" to Shape.TIME_UNIT,
    "kotlin.time.Instant" to Shape.INSTANT
)
internal val scalarTypes = mapOf(
    "Int" to Type.INT, "Long" to Type.LONG, "Boolean" to Type.BOOL,
    "Short" to Type.Std(Shape.SHORT), "Float" to Type.Std(Shape.FLOAT), "Char" to Type.Std(Shape.CHAR),
    "Byte" to Type.Std(Shape.BYTE), "Double" to Type.Std(Shape.DOUBLE),
    "UByte" to Type.Std(Shape.UBYTE), "UShort" to Type.Std(Shape.USHORT),
    "UInt" to Type.Std(Shape.UINT), "ULong" to Type.Std(Shape.ULONG))
internal val Type.ownedText get() = this is Type.Std && shape == Shape.TEXT
internal fun Type.withOwnedStrings(): Type = when (this) {
    Type.TEXT -> Type.Std(Shape.TEXT)
    is Type.Array -> copy(element=element.withOwnedStrings())
    is Type.Optional -> Type.Optional(element.withOwnedStrings())
    is Type.PairOf -> Type.PairOf(first.withOwnedStrings(),second.withOwnedStrings())
    is Type.Std -> copy(args=args.map { it.withOwnedStrings() })
    else -> this
}
internal val Type.hasOwnedStrings: Boolean get() = when (this) {
    is Type.Std -> ownedText || args.any { it.hasOwnedStrings }
    is Type.Array -> element.hasOwnedStrings
    is Type.Optional -> element.hasOwnedStrings
    is Type.PairOf -> first.hasOwnedStrings || second.hasOwnedStrings
    else -> false
}
internal val Type.ephemeral get() = this is Type.Std && shape in setOf(Shape.ITERATOR, Shape.LIST_CURSOR,Shape.SEQUENCE,Shape.GROUPING,Shape.DEFAULT_MAP,Shape.COMPLETION,Shape.SYNC_BLOCK,Shape.DEEP_FUNCTION,Shape.OBSERVE,Shape.VETO,Shape.READ_ONLY,Shape.PROVIDER)

internal val Type.callable get() = this is Type.Callback || this is Type.Property
internal val Type.hasCallback: Boolean get() = when (this) {
    is Type.Optional -> element.hasCallback
    is Type.PairOf -> first.hasCallback || second.hasCallback
    else -> callable
}

internal val Type.handle: Boolean get() = when (this) {
    is Type.Object, is Type.Array -> true
    is Type.Std -> !copyable
    is Type.Optional -> element.handle
    else -> false
}

internal val Type.foreign: Boolean get() = when (this) {
    is Type.Std -> args.any { it.foreign }
    is Type.Native, is Type.View -> true
    is Type.Optional -> element.foreign
    is Type.Array -> element.foreign
    else -> false
}

internal val Type.copyable: Boolean get() = when (this) {
    is Type.Object, is Type.Array, is Type.Callback, is Type.Property -> false
    is Type.PairOf -> first.copyable && second.copyable
    is Type.Std -> this in scalarTypes.values || shape in standardScalars.values || shape in enumTypes.values || shape in setOf(Shape.VERSION,Shape.MARK,Shape.TEST_MARK,Shape.UUID,Shape.BASE64,Shape.PADDING) ||
        shape in setOf(Shape.RANGE, Shape.OPEN_RANGE, Shape.REVERSED, Shape.CONTEXT,Shape.KCLASS,Shape.KTYPE) ||
        shape==Shape.TRIPLE && args.all { it.copyable }
    is Type.Optional -> element.copyable
    is Type.Native -> declaration.kind == RustKind.COPY
    is Type.View -> mode != Pass.MUT
    else -> true
}

internal data class Field(val index: Int, val name: String, val type: Type, val mutable: Boolean, val parameter: Int?, val initial: Expr?,
    val rustName: String = "f$index")
internal data class Record(
    val id: Int, val name: String, val data: Boolean, val fields: List<Field>, val site: SourceSpan,
    val publicName: String? = null, val interfaces: List<String> = emptyList(),
)
internal data class Slot(
    val index: Int, val type: Type, val site: SourceSpan, val name: String,
    val mutable: Boolean = false, val receiverTemp: Boolean = false,
)
internal data class Signature(
    val name: String, val parameters: List<Slot>, val result: Type, val site: SourceSpan,
    val isPrivate: Boolean, val setter: Boolean, val publicName: String? = null, val suspending: Boolean = false,
    val memberOf: String? = null, val generic: Boolean = false,
) {
    val entry get() = name == "main" && parameters.isEmpty() && result == Type.UNIT
}

internal sealed interface Statement { val site: SourceSpan }
internal data class Bind(val slot: Slot, val value: Expr?, override val site: SourceSpan) : Statement
internal data class Return(val value: Expr, override val site: SourceSpan) : Statement
internal data class Loop(val condition: Expr, val body: List<Statement>, val post: Boolean, override val site: SourceSpan) : Statement
internal data class Jump(val stop: Boolean, override val site: SourceSpan) : Statement

internal enum class Fault {
    STATE, ARGUMENT, RUNTIME, EXCEPTION, CANCELLED, THROWABLE, NO_ELEMENT, UNSUPPORTED, INDEX, NOT_IMPLEMENTED, CLASS_CAST;

    fun accepts(value: Fault) = this == value || this == THROWABLE ||
        this == EXCEPTION && value !in setOf(THROWABLE, NOT_IMPLEMENTED) ||
        this == RUNTIME && value !in setOf(EXCEPTION, THROWABLE, NOT_IMPLEMENTED) ||
        this == STATE && value == CANCELLED
}

internal data class Handler(val kind: Fault, val slot: Slot, val body: Expr)
internal enum class TaskKind(val async: Boolean, val worker: Boolean) {
    LOCAL(true, false), MIGRATING(true, true), MOVE(false, true), SCOPED(false, true)
}

/** The receiver and index are real expressions, including FIR2IR temporaries for compound writes. */
internal sealed class Place(val type: Type) {
    class Part(val pair: Expr, val index: Int, type: Type) : Place(type)
    class Local(val slot: Slot) : Place(slot.type)
    class Member(val receiver: Expr, val field: Field) : Place(field.type)
    class Element(val receiver: Expr, val index: Expr, element: Type) : Place(element)
}

internal sealed class Expr(val type: Type, final override val site: SourceSpan) : Statement {
    class Raise(val fault: Fault, val message: Expr, site: SourceSpan, val rethrow: Slot? = null) : Expr(Type.UNIT, site) {
        val faults = if (rethrow == null) setOf(fault) else Fault.entries.filterTo(mutableSetOf(), fault::accepts)
    }
    class Try(val body: Expr, val handlers: List<Handler>, val cleanup: Expr?, type: Type, site: SourceSpan) : Expr(type, site)
    class Pause(site: SourceSpan) : Expr(Type.UNIT, site)
    class Task(val kind: TaskKind, val cancelAfter: Expr?, val block: Lambda, site: SourceSpan) :
        Expr(if (kind.async) Type.BOOL else Type.UNIT, site)
    class Lambda(
        val firstLocal: Int, val parameters: List<Slot>, val body: List<Statement>,
        val signature: Type.Callback, site: SourceSpan
    ) : Expr(signature, site)
    class Bound(
        val receiver: Expr, val field: Field?, val getter: SymbolId?, val setter: SymbolId?,
        val property: Type.Property, site: SourceSpan, type: Type = property
    ) : Expr(type, site)
    class Invoke(val callback: Expr, val args: List<Expr>, type: Type, site: SourceSpan) : Expr(type, site)
    class PairOf(val first: Expr, val second: Expr, type: Type.PairOf, site: SourceSpan) : Expr(type, site)
    class Literal(val value: Any?, type: Type, site: SourceSpan) : Expr(type, site)
    class Read(val slot: Slot, site: SourceSpan) : Expr(slot.type, site)
    class Add(val left: Expr, val right: Expr, site: SourceSpan) : Expr(left.type, site)
    class Binary(val left: Expr, val op: String, val right: Expr, type: Type, site: SourceSpan) : Expr(type, site)
    class Branch(val condition: Expr, val yes: Expr, val no: Expr, type: Type, site: SourceSpan) : Expr(type, site)
    class Exit(val action: Statement, type: Type) : Expr(type, action.site)
    class Call(val target: SymbolId, val arguments: List<Expr>, result: Type, site: SourceSpan) : Expr(result, site)
    class External(val index: Int, val args: List<Expr>, result: Type, site: SourceSpan) : Expr(result, site)
    class Library(val op: String, val args: List<Expr>, val modes: List<Pass>, result: Type, site: SourceSpan,
        val from: Int? = null, val fault: Fault? = null, val verified: dev.evilkt.krs.stdlib.Verified? = null) : Expr(result, site) {
        val faults get() = verified?.faults ?: setOfNotNull(fault)
        init { require(args.size == modes.size) { "Invalid $op signature" } }
    }
    class Print(val value: Expr, site: SourceSpan, val newline: Boolean = true) : Expr(Type.UNIT, site)
    class Block(val prefix: List<Statement>, val value: Expr, site: SourceSpan) : Expr(value.type, site)
    class New(val record: Record, val args: List<Expr?>, val copyOf: Expr?, site: SourceSpan) : Expr(Type.Object(record.id), site)
    class ArrayOf(val elements: List<Expr>, type: Type.Array, site: SourceSpan) : Expr(type, site)
    class Load(val place: Place, site: SourceSpan) : Expr(place.type, site)
    class Store(val place: Place, val value: Expr, site: SourceSpan) : Expr(Type.UNIT, site)
    class Compare(val a: Expr, val b: Expr, val identity: Boolean, site: SourceSpan) : Expr(Type.BOOL, site)
    class Not(val value: Expr, site: SourceSpan) : Expr(Type.BOOL, site)
    class Wrap(val value: Expr, type: Type.Optional) : Expr(type, value.site)
    class Unwrap(val value: Expr, type: Type, site: SourceSpan) : Expr(type, site)
}
