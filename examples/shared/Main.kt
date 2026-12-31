import rs.counter.*

fun controls(): Pair<() -> Unit, () -> Int> {
    val reader = share(40)
    val writer = cloneShared(reader)
    return Pair({ increment(writer, 2) }, { pages(reader) })
}

fun main() {
    val (add, read) = controls()
    println(read())
    add()
    println(read())
    add()
    println(read())
}
