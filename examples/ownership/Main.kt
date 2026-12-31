class Book(var pages: Int)

fun read(book: Book) = book.pages
fun advance(book: Book, by: Int) { book.pages += by }
fun transfer(book: Book): Book {
    val owned = book
    return owned
}

fun main() {
    val first = Book(40)
    var i = 0
    while (i < 2) {
        advance(first, 1)
        i++
    }
    val second = transfer(first)
    println(read(second))
}
