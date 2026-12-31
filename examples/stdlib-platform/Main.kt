@file:OptIn(kotlin.text.unicode.ExperimentalUnicodeApi::class)
import kotlin.text.unicode.*
import kotlin.time.*
import kotlin.random.*
fun main() {
    val text="A😀B"
    println(text.codePointAt(1).code)
    println(text.codePointBefore(3).size)
    println(text.codePointCount(0,4))
    println(0x10400.toCodePoint().lowercaseCodePoint().code)
    println(CodePoint(65).isLetter())
    println(255.toHexString())
    println(3.toDuration(DurationUnit.SECONDS).inWholeMilliseconds)
    val r=Random(17)
    println(r.nextUInt())
    val a="AABBC".chunked(2)
    println(a.size)
    println(a[0])
    val b="a,b,c".split(',')
    println(b[1])
    println("abc".windowed(2) { it.length }.sum())
    println(kotlin.math.ln(3.0).toBits())
}
