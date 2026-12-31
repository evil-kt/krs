package client

import rust.prices.kotlin.Price
import rust.prices.kotlin.supplement

fun adjust(p: Price) = supplement(p)
