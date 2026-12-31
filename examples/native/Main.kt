import rs.reader.*

fun main() {
    val shelf = library()
    val second = shelf.at(1)
    second.advance(2)
    println(second.pages())
    println(shelf.at(0).pages())
    val ticket = stamp()
    println(number(ticket))
    println(number(ticket))
}
