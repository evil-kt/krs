data class Key(val code: Int)
class Book(var pages: Int)

fun main() {
    val rows = mutableListOf(Book(41), Book(7))
    val first = rows[0]
    println(first.pages)
    rows.add(Book(3))
    val second = rows.removeAt(1)
    println(second.pages)
    val numbers = listOf(1, 2, 3, 4)
    println(numbers.map { it * 2 }.filter { it > 4 }.sum())
    println(numbers.fold(0) { acc, n -> acc + n })
    var calls = 0
    val total = numbers.asSequence().map { calls++; it + 1 }.take(2).sum()
    println(total)
    println(calls)
    val prices = mutableMapOf(Key(1) to 40, Key(2) to 7)
    prices[Key(1)] = 42
    println(prices[Key(1)]!!)
    println(Key(2).hashCode())
    println(Key(2).toString())
    val keys = mutableSetOf(1, 2, 2)
    keys.add(3)
    println(keys.size)
    val groups = numbers.groupBy { it > 2 }
    println(groups.size)
    var sum = 0
    for (n in 1..6) sum += n
    for (n in listOf(20, 1)) sum += n
    println(sum)
    val title = "A😀"
    println(title.length)
    println(title[0].code)
    println(title.substring(1, 3))
    val buffer = StringBuilder()
    buffer.append("ok")
    println(buffer.toString())
    val bytes = title.encodeToByteArray()
    println(bytes.size)
    println(bytes.decodeToString())
    println(runCatching { "oops".toInt() }.recover { 42 }.getOrThrow())
}
