package krs.sdk.kotlin.math

internal fun abs(n: Int): Int = if (n < 0) 0 - n else n
internal fun abs(n: Long): Long = if (n < 0L) 0L - n else n
internal fun max(a: Int, b: Int): Int = if (a > b) a else b
internal fun min(a: Int, b: Int): Int = if (a < b) a else b
