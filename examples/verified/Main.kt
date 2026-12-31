@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.updateAndFetch
import kotlin.random.Random

fun main() {
    val a = intArrayOf(3, 1, 4, 1, 5)
    println(a.component3())
    println(a.mapIndexed { i, value -> i + value }.sum())
    println(a.fold(0) { sum, x -> sum + x })
    var calls = 0
    val answer = a.asSequence().map { calls++; it * 2 }.filter { it > 3 }.take(2).sum()
    println(answer)
    println(calls)
    val seed = Random(42)
    println(a.random(seed))
    val counter = AtomicInt(40)
    println(counter.incrementAndFetch())
    println(counter.updateAndFetch { it + 1 })
    println(counter.load())
    println(runCatching { intArrayOf(1).component3() }.getOrDefault(-1))
    var total = 0
    for (i in 7 downTo 1 step 2) total += i
    println(total)
}
