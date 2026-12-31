// Exercise the same application with krs and Kotlin/JVM. Use integer output
// so lone surrogates never go through an external character encoder.
fun main() {
    for (code in 0..65535) {
        val c = code.toChar()
        var flags = 0
        if (c.isDefined()) flags += 1
        if (c.isLetter()) flags += 2
        if (c.isLetterOrDigit()) flags += 4
        if (c.isDigit()) flags += 8
        if (c.isLowerCase()) flags += 16
        if (c.isUpperCase()) flags += 32
        if (c.isTitleCase()) flags += 64
        if (c.isWhitespace()) flags += 128
        if (c.isISOControl()) flags += 256
        if (c.isHighSurrogate()) flags += 512
        if (c.isLowSurrogate()) flags += 1024
        if (c.isSurrogate()) flags += 2048
        println(flags)
        println(c.uppercaseChar().code)
        println(c.lowercaseChar().code)
        println(c.titlecaseChar().code)
    }
}
