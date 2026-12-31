package shelf

import rust.Book
import rust.open
import rust.score

fun create(pages: Int) = open(pages)

fun progress(book: Book, amount: Int): Int {
    book.advance(amount)
    return score(book.pages)
}

fun heading(book: Book) = book.title()
