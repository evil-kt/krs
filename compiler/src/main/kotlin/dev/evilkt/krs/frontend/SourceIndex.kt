package dev.evilkt.krs.frontend

import dev.evilkt.krs.SourceFile
import dev.evilkt.krs.SourceSpan

/** K2 sees LF text. Preserve original offsets even for editor buffers with mixed newlines. */
internal class SourceIndex(file: SourceFile) {
    val path = file.path
    val text = file.text.replace("\r\n", "\n").replace('\r', '\n')
    private val starts = buildList {
        add(0)
        for (i in text.indices) if (text[i] == '\n') add(i + 1)
    }
    private val originalStarts = buildList {
        add(0)
        for ((i, ch) in file.text.withIndex()) {
            if (ch == '\n' || ch == '\r' && file.text.getOrNull(i + 1) != '\n') add(i + 1)
        }
    }

    fun offset(line: Int, column: Int): Int? {
        val start = starts.getOrNull(line - 1) ?: return null
        if (column < 1) return null
        return (start + column - 1).coerceAtMost(text.length)
    }

    private fun lineOf(offset: Int): Int = starts.binarySearch(offset).let { if (it >= 0) it else -it - 2 }

    fun span(start: Int, end: Int): SourceSpan {
        val from = start.coerceIn(0, text.length)
        val to = end.coerceIn(from, text.length)
        val first = lineOf(from)
        val last = lineOf(to)
        val col = from - starts[first]
        return SourceSpan(path, originalStarts[first] + col, originalStarts[last] + to - starts[last], first + 1, col + 1)
    }
}
