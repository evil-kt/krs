fun attach(parent: Node) {
    val child = Node(2)
    parent.next = child
    child.next = parent
}
