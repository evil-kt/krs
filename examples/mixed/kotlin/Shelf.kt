package shelf

import rs.shelf.*
import rs.shelf.addPages as advance

class Report(val pages: Int, val bytes: Int)

fun progress(book: Book, amount: Int): Int {
    audit(book.title())
    return defaultScore(book.advance(amount))
}

fun heading(book: Book) = book.title()
fun owned(book: Book) = label(book)
fun duplicate(book: RcBook) = copyHandle(book)

fun report(book: Book): Report {
    val values = samples(40)
    val text = label(book)
    return Report(values[1], consume(text))
}
