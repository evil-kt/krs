import rs.shelf.*
import rs.shelf.finish as publish

fun last_use() {
    val b = fresh()
    val t = title(b)
    checkTitle(t)
    val r = advance(b, 2)
    checkRead(r, 42)
    checkRead(b, 42)
    publish(b)
}

fun two_books() {
    val a = fresh()
    val b = fresh()
    updateBoth(a, b)
    checkRead(a, 41)
    checkRead(b, 41)
}

fun shared_position() {
    val b = share(fresh())
    val other = cloneShared(b)
    val pos = position(other)
    setRead(pos, 44)
    checkShared(b, 44)
    setRead(pos, 42)
    checkShared(other, 42)
}

fun after_move() {
    val b = fresh()
    publish(b)
    checkRead(b, 40)
}

fun read_across_write() {
    val b = fresh()
    val t = title(b)
    advance(b, 2)
    checkTitle(t)
}

fun duplicate_mut() {
    val b = fresh()
    updateBoth(b, b)
}

fun mut_result_live() {
    val b = fresh()
    val r = advance(b, 2)
    checkRead(b, 42)
    checkRead(r, 42)
}

fun escaping() {
    val b = fresh()
    val t = title(b)
    retain(t)
}
