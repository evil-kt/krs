package shelf

import rs.shelf.identity
import rs.shelf.maybe

fun adjust(amount: Int) = identity(amount + amount)
fun chosen(flag: Boolean) = maybe(flag)
