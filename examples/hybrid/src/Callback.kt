package model

import rust.reduce
import rust.call_once

fun callback(): Int {
    var calls = 0
    val result = reduce { n ->
        calls++
        n
    }
    return call_once { n -> n + calls + result - 41 }
}
fun transform(n: Int, block: (Int) -> Int) = block(n)
fun increase(delta: Int): (Int) -> Int = { n -> n + delta }
