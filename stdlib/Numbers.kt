package krs.sdk.kotlin.comparisons

internal fun maxOf(a: Int, b: Int): Int = if (a > b) a else b
internal fun maxOf(a: Long, b: Long): Long = if (a > b) a else b
internal fun minOf(a: Int, b: Int): Int = if (a < b) a else b
internal fun minOf(a: Long, b: Long): Long = if (a < b) a else b
internal fun maxOf(a: Int, b: Int, c: Int): Int = maxOf(maxOf(a, b), c)
internal fun minOf(a: Int, b: Int, c: Int): Int = minOf(minOf(a, b), c)
