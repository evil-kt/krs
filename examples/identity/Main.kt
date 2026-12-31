data class Book(val title: String, var pages: Int)

fun main() {
    val original = Book("海风来信", 40)
    val copy = original.copy()
    println(original === original)
    println(copy === original)
    println(copy == original)
    val moved = original
    moved.pages += 2
    println(moved.pages)
    println(copy == moved)
    val saved: Book? = moved
    println(saved != null)
    val missing: Book? = null
    println(missing == null)
}
