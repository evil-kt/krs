fun connect(left: Node, right: Node) {
    left.next = right
    right.next = left
}
