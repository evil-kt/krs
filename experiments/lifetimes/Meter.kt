package rs.meter

class Handle(val value: Int)
private var count = 0
fun share(n: Int) = Handle(n)
fun duplicate(handle: Handle): Handle { count++; return handle }
fun value(handle: Handle) = handle.value
fun copies(seed: Handle): Int { check(seed.value == 1); return count }
