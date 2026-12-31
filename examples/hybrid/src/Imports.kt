package model

import rust.scoring.score as scoreBook
import rust.letters.is_xid_start as startsName

fun priceFor(n: Int) = scoreBook(n)
fun validInitial() = startsName('书')
