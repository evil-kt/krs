fun replace(count: Int): Node {
    val root = Node(0)
    var i = 0
    while (i < count) {
        val item = Node(i)
        item.next = root
        root.next = item
        i++
    }
    return root
}
