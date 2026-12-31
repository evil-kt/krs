class Book(var pages: Int)

fun applyTwice(action: () -> Unit) {
    action()
    action()
}

fun makeCounter(book: Book): (Int) -> Int = { by ->
    book.pages += by
    book.pages
}

fun independent(): Pair<() -> Unit, () -> Int> {
    val first = Book(40)
    val second = Book(7)
    return Pair({ first.pages += 2 }, { second.pages })
}

fun position(book: Book) = book::pages

fun main() {
    val b = Book(40)
    applyTwice { b.pages++ }
    println(b.pages)
    val count = makeCounter(b)
    println(count(1))
    println(count(2))
    val pair = independent()
    pair.first()
    println(pair.second())
    val saved = position(Book(40))
    saved.set(saved.get() + 2)
    println(saved.get())
}
