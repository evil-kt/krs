class Book(var read: Int)

fun pages(b: Book): Int = b.read

fun advance(b: Book, n: Int): Book {
    b.read += n
    return b
}

fun localAlias(): Int {
    val book = Book(40)
    val other = book
    val returned = advance(other, 2)
    println(pages(book))
    return pages(returned)
}

fun deliver(): Book {
    val book = Book(40)
    advance(book, 2)
    return book
}

fun reader(): () -> Int {
    val book = Book(42)
    return { pages(book) }
}

fun controls(): Pair<() -> Unit, () -> Int> {
    val book = Book(40)
    val other = book
    return Pair({ advance(other, 2) }, { pages(book) })
}

fun independent(): Pair<() -> Unit, () -> Int> {
    val book = Book(40)
    val other = Book(40)
    return Pair({ advance(other, 2) }, { pages(book) })
}

fun observers(): Pair<() -> Int, () -> Int> {
    val book = Book(7)
    return Pair({ pages(book) }, { pages(book) })
}

fun main() {
    println(localAlias())
    val item = deliver()
    println(pages(item))
    val later = reader()
    println(later())
    val pair = controls()
    val add = pair.first
    val see = pair.second
    println(see())
    add()
    println(see())
    add()
    println(see())
    val separate = independent()
    val edit = separate.first
    val read = separate.second
    edit()
    println(read())
    val views = observers()
    val left = views.first
    val right = views.second
    println(left())
    println(right())
}
