import krs.concurrent.*

class Book(var pages: Int)

fun checkedPages(n: Int): Int {
    try {
        if (n < 0) throw IllegalArgumentException("negative")
        return n
    } finally {
        println(1)
    }
}

suspend fun advance(book: Book) {
    try {
        yieldNow()
        book.pages += 2
        println(book.pages)
    } finally {
        println(2)
    }
}

fun main() {
    try {
        println(checkedPages(-1))
    } catch (e: IllegalArgumentException) {
        println(e.message)
    } finally {
        println(3)
    }
    val first = Book(40)
    val completed = runMigrating { advance(first) }
    println(completed)
    val second = Book(40)
    val secondCompleted = runTask(cancelAfter = 1) { advance(second) }
    println(secondCompleted)
    val last = Book(39)
    scopedWorker { last.pages += 1 }
    moveToWorker { println(last.pages + 2) }
}
