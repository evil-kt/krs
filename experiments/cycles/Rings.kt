fun makeRing(second: Boolean): Node {
    val a = Node(10)
    val b = Node(20)
    a.next = b
    b.next = a
    return if (second) b else a
}

fun localLoops() {
    val a = Node(7)
    val b = Node(11)
    val c = Node(13)
    val d = Node(17)
    a.next = a
    b.next = c
    c.next = d
    d.next = b
    val self = a.next!!
    val c1 = b.next!!
    val d1 = c1.next!!
    val back = d1.next!!
    println(self === a)
    println(back === b)
    println(self === back)
    println(d1.value)
}

fun choose(flag: Boolean): Node {
    val x = Node(3)
    val y = Node(5)
    x.next = if (flag) x else y
    y.next = x
    return x
}

fun main() {
    localLoops()
    val first = makeRing(false)
    val second = makeRing(true)
    val neighbor = second.next!!
    val again = neighbor.next!!
    println(first.value)
    println(second.value)
    println(neighbor.value)
    println(again === second)
    println(neighbor === first)
    second.next = null
    println(second.next == null)
    neighbor.value += 32
    println(neighbor.value)
    println(first.value)
    second.next = neighbor
    val saved = second.next!!
    println(saved === neighbor)
    val one = choose(true)
    val two = choose(false)
    val oneNext = one.next!!
    val twoNext = two.next!!
    println(oneNext === one)
    println(twoNext === two)
    println(twoNext.value)
}
