package dev.evilkt.krs.ir

/** Enum metadata is read only from this closed list on the compiler's
 * Kotlin 2.5.0 classpath. Generated Rust contains the resolved names. */
internal val enumTypes=mapOf(
    "kotlin.DeprecationLevel" to Shape.DEPRECATION,
    "kotlin.LazyThreadSafetyMode" to Shape.LAZY_MODE,
    "kotlin.annotation.AnnotationRetention" to Shape.RETENTION,
    "kotlin.annotation.AnnotationTarget" to Shape.TARGET,
    "kotlin.contracts.InvocationKind" to Shape.INVOCATION,
    "kotlin.reflect.KVariance" to Shape.VARIANCE,
    "kotlin.RequiresOptIn.Level" to Shape.OPT_IN_LEVEL,
    "kotlin.text.CharCategory" to Shape.CATEGORY,
    "kotlin.text.RegexOption" to Shape.REGEX_OPTION,
    "kotlin.time.DurationUnit" to Shape.TIME_UNIT,
    "java.util.concurrent.TimeUnit" to Shape.TIME_UNIT
)
internal val enumNames by lazy {
    enumTypes.filterKeys { it!="kotlin.time.DurationUnit" }.entries.associate { (type,key) ->
        key to Class.forName(if(key==Shape.OPT_IN_LEVEL)"kotlin.RequiresOptIn\$Level" else type).enumConstants.map { (it as Enum<*>).name }
    }
}
internal fun enumValue(shape:Shape,ordinal:Int):Int=
    if(shape==Shape.CATEGORY && ordinal>=17)ordinal+1 else ordinal
