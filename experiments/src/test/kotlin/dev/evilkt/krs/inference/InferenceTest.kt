package dev.evilkt.krs.inference

import dev.evilkt.krs.comparePrograms
import dev.evilkt.krs.prepare
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class InferenceTest {
    @Test fun original() = verify("books")
    @Test fun swappedAliases() = verify("swapped")
    @Test fun renamedSymbols() = verify("renamed")

    private fun verify(case: String) {
        val dir = prepare("inference", case)
        val input = dir.resolve("Books.kt")
        val source = input.readText()
        val swapped = case == "swapped"
        val renamed = case == "renamed"
        if (swapped) {
            val start = source.indexOf("fun controls()")
            val split = source.indexOf("fun independent()")
            input.writeText(
                source.take(start) +
                    source.substring(start, split).replace("val other = book", "val other = Book(40)") +
                    source.substring(split).replace("val other = Book(40)", "val other = book")
            )
        }
        if (renamed) {
            input.writeText(source.replace("Book", "Story").replace("advance(", "increment(")
                .replace("pages(", "count(").replace(".read", ".number").replace("var read:", "var number:"))
        }
        inferBooks(dir)
        val expected = if (swapped) "42 42 42 42 40 40 40 42 7 7" else "42 42 42 42 40 42 44 40 7 7"
        dir.comparePrograms("BooksKt", listOf(input.name), "books.rs", expected.split(' '))

        val code = dir.resolve("books.rs").readText()
        fun body(name: String): String {
            val marker = "fn $name("
            assertContains(code, marker)
            return code.substringAfter(marker).substringBefore("\n}")
        }
        assertContains(code, "#![forbid(unsafe_code)]")
        assertEquals(2, code.lines().count { "Rc::new(" in it })
        assertEquals(2, code.lines().count { "Rc::clone(" in it })
        assertContains(body("localAlias"), "&mut ")
        assertContains(body("reader"), "move ||")
        val shared = if (swapped) "independent" else "controls"
        val separate = if (swapped) "controls" else "independent"
        for (name in listOf("localAlias", "deliver", "reader", separate)) assertFalse("Rc::" in body(name))
        assertContains(body(shared), "Rc::new(")
        assertContains(body(shared), if (renamed) "StoryCell" else "BookCell")
        assertContains(body("observers"), "Rc::new(")
        assertFalse("Cell" in body("observers"))
    }
}
