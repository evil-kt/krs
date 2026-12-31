import krs.concurrent.*
import rs.meter.*

class Node(val n: Int) {
    var next: Node? = null
}

fun graph() {
    val root = Node(7)
    root.next = root
    var i = 0
    while (i < 4095) {
        val child = Node(i)
        child.next = root.next
        root.next = child
        i++
    }
    var cursor = root
    var sum = 0
    var count = 0
    while (count < 4096) {
        sum += cursor.n
        cursor = cursor.next!!
        count++
    }
    println(sum)
}

fun handles(n: Int) {
    val seed = share(1)
    var i = 0
    var sum = 0
    while (i < n) {
        val copy = duplicate(seed)
        sum += value(copy)
        i++
    }
    println(sum)
    println(copies(seed))
}

suspend fun step(x: Int) {
    try {
        yieldNow()
        if (x < 0) throw IllegalArgumentException("bad")
        yieldNow()
        println(x)
    } catch (e: IllegalArgumentException) {
        println(-2)
    } finally {
        println(-1)
    }
}
