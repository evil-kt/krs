class Book(var read: Long)
fun advance(book: Book, amount: Long): Book {
    book.read = book.read + amount
    return book
}
fun peek(book: Book) = book.read
fun main(): Int {
    val b = Book(40L)
    val other = advance(b, 2L)
    return if (peek(b) == peek(other)) 0 else 1
}
