import krs.platform.*

fun main() {
    val input = readText("values.txt")
    val parsed = runCatching { input.trim().toInt() }.getOrDefault(0)
    val values = listOf(parsed, 2)
    println(values.sum())
    println(randomInt(10) in 0..9)
    println(epochMillis() > 0L)
    println(monotonicNanos() >= 0L)
}
