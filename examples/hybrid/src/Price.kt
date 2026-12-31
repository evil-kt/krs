package model

import rust.Adjustment
import rust.charge

interface Printable { fun number(): Int }

class Receipt(val price: Price)

data class Price(var cents: Int) : rust.Measure<Int>, Printable {
    override fun total(): Int = cents
    override fun number(): Int = cents
    fun reward(amount: Int) { cents += amount }
}

fun applyFee(price: Price) {
    val change = Adjustment(1)
    change.delta = maxOf(2, change.delta)
    charge(price, change)
}

fun roundtrip(price: Price): Price = price
