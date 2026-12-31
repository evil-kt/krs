package prices

data class Price(var cents: Int)

fun supplement(p: Price) { p.cents += 2 }
