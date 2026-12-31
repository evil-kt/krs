package model

import rust.*

fun <T> echo(v: T): T = v

fun inventory(): Int {
    val rows = batch()
    val moved = try { rows.removeAt(1) } catch (e: RuntimeException) { return 0 }
    return identity_copy(moved.cents + boxed().unbox())
}

fun choose() = maybe(read_slice(numbers()))
fun list() = numbers()
fun fault() = result(false).errorOr(0L)
fun converted() = result(false).intoResult("invalid price")
fun lookup(): Int {
    val items = values()
    items.insert(2, 7)
    return items[1]!!
}
