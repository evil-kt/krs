class Node(var value: Int) {
    var next: Node? = null
}

fun connect(a: Node, b: Node) {
    a.next = b
    b.next = a
}

fun edges(): Pair<Node, Node> {
    val first = Node(40)
    val second = Node(2)
    connect(first, second)
    return Pair(first, second)
}

fun counter(): () -> Int {
    val (a, b) = edges()
    return {
        a.value += b.value
        a.value
    }
}

fun main() {
    val (left, right) = edges()
    val saved = left.next!!
    left.next = null
    println(saved === right)
    println(saved.next!! === left)
    val step = counter()
    println(step())
    println(step())
}
