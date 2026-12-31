package dev.evilkt.krs

import dev.evilkt.krs.cli.runCli
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.*

class RegionTest {
    private val node = "class Node(var n: Int, var next: Node? = null)\n"
    private val checkOnly = KrsCompiler("/unavailable/no-rustc")

    private fun run(text: String, expected: String, contract: RustContract? = null): CompileResult {
        val request = CompileRequest(listOf(SourceFile("Main.kt", text)), contract = contract)
        val checked = checkOnly.compile(request)
        assertTrue(checked.successful, checked.diagnostics.joinToString { it.format() })
        assertNull(checked.rust)
        lateinit var result: CompileResult
        workspace { dir ->
            val program = dir.resolve("app")
            result = KrsCompiler().compile(request.copy(output = Output.EXECUTABLE, destination = program.toPath()))
            assertTrue(result.successful, result.diagnostics.joinToString { it.format() })
            assertEquals(checked.regions, result.regions)
            assertEquals(expected.split(' '), dir.execute(program.absolutePath))
            val rust = assertNotNull(result.rust).text
            for (bad in listOf("unsafe {", "Rc<", "Arc<", "Weak<", "RefCell", ".clone(", "forget(", "leak("))
                assertFalse(bad in rust, "$bad in $rust")
        }
        return result
    }

    private fun reject(text: String, code: String, contract: RustContract? = null): Diagnostic {
        val request = CompileRequest(listOf(SourceFile("Main.kt", text)), contract = contract)
        val checked = checkOnly.compile(request)
        val error = assertNotNull(checked.diagnostics.firstOrNull { it.severity == Severity.ERROR }, text)
        assertEquals(code, error.code, error.format())
        assertEquals(Stage.OWNERSHIP, error.stage)
        assertNotNull(error.location)
        assertNull(checked.rust)
        workspace { dir ->
            val file = dir.resolve("previous.rs").apply { writeText("good") }
            val result = checkOnly.compile(request.copy(output = Output.RUST, destination = file.toPath()))
            assertEquals(checked.diagnostics, result.diagnostics)
            assertNull(result.rust)
            assertTrue(result.artifacts.isEmpty())
            assertEquals("good", file.readText())
        }
        return error
    }

    @Test fun twoEntriesMoveTogetherIntoClosure() {
        val result = run(File("examples/regions/Main.kt").readText(), "true true 42 44")
        assertEquals("borrowed", result.regions.single { it.function == "connect" }.lifetime)
        assertEquals("returned", result.regions.single { it.function == "edges" }.lifetime)
        assertEquals("captured", result.regions.single { it.function == "counter" }.lifetime)
        assertEquals(2, result.regions.single { it.function == "edges" }.capacity)
    }

    @Test fun aCycleUsesRuntimeInstancesRatherThanJustTypes() {
        run(node + """
            fun make(i: Int): Node {
                val obj = Node(i)
                obj.next = obj
                return obj
            }
            fun forward(): Node { val obj = make(7); return obj }
            fun main() {
                val a = forward()
                val b = forward()
                println(a !== b)
                val saved = a.next!!
                a.next = null
                println(saved === a)
                println(saved !== b)
                println(a.next == null)
                println(b.next === b)
            }
        """, "true true true true true")
        reject(node + "fun main() { val a = Node(1); a.next = a; val b = a; println(a.n) }", "KRS-MOVED")
    }

    @Test fun mutualTypesAreOneRegion() {
        val result = run("""
            class Left(val n: Int) { var right: Right? = null }
            class Right(val n: Int) { var left: Left? = null }
            fun make(): Left {
                val a = Left(20)
                val b = Right(22)
                a.right = b
                b.left = a
                return a
            }
            fun main() {
                val a = make()
                val b = a.right!!
                println(a.n + b.n)
                println(b.left === a)
            }
        """, "42 true")
        assertEquals(setOf("Left", "Right"), result.regions.first().types.toSet())
        assertEquals(2, result.regions.first().capacity)
        assertEquals(4L, result.regions.first().storageSlots)
    }

    @Test fun savedCollectionEntriesSurviveRewiring() {
        run(node + """
            fun sum(entries: Array<Node>) = entries[0].n + entries[1].n
            fun roots(): Array<Node> {
                val a = Node(40)
                val b = Node(2, a)
                a.next = b
                return arrayOf(a, b)
            }
            fun main() {
                val entries = roots()
                val left = entries[0]
                val right = entries[1]
                val saved = left.next!!
                left.next = null
                println(saved === right)
                println(saved.next === left)
                println(sum(entries))
                println(sum(entries))
            }
        """, "true true 42 42")
    }

    @Test fun aCollectionCanKeepAnOldEntryAliveAcrossIterations() {
        val source = node + """
            fun replace(count: Int) {
                val root = Node(42)
                root.next = root
                val slots = arrayOf(root)
                val old = slots[0]
                var i = 0
                while (i < 3) {
                    val current = Node(i)
                    current.next = current
                    slots[0] = current
                    i++
                }
                println(old.next!!.n)
                println(slots[0].n)
                println(old === slots[0])
            }
            fun main() { replace(3) }
        """
        assertEquals(4, run(source, "42 2 false").regions.single().capacity)
        reject(source.replace("i < 3", "i < count"), "KRS-CYCLE-03")
    }

    @Test fun dataClassLinksDoNotParticipateInConstructorEquality() {
        run("""
            data class Vertex(val id: Int) { var next: Vertex? = null }
            fun main() {
                val a = Vertex(42)
                a.next = a
                val b = a.copy()
                println(a == b)
                println(a === b)
                println(b.next == null)
                println(a.next == b)
                println(a.next === b)
            }
        """, "true false true true false")
    }

    @Test fun connectRequiresAProvenCallerOwner() {
        val prefix = node + """
            fun connect(x: Node, y: Node) { x.next = y; y.next = x }
            fun link(x: Node, y: Node) { connect(x, y) }
            fun value(x: Node) = x.next!!.n
            fun fresh(): Node { val n = Node(42); n.next = n; return n }
        """
        run(prefix + "\nfun main() { val a = Node(1); val b = Node(42); link(a, b); println(value(a)) }", "42")
        val d = reject(prefix + "\nfun main() { val a = fresh(); val b = fresh(); link(a, b) }", "KRS-CYCLE-02")
        assertTrue(d.related.size >= 3, d.format())
        reject(node + "fun borrow(a: Node): Node = a.next!!\nfun main() {}", "KRS-CYCLE-04")
    }

    @Test fun oneIterationCanReleaseWithoutKnowingTheTripCount() {
        val result = run(node + """
            fun repeatRing(count: Int) {
                var i = 0
                while (i < count) {
                    val x = Node(i)
                    val y = Node(i + 1)
                    x.next = y
                    y.next = x
                    println(x.next!!.n)
                    i++
                }
            }
            fun main() { repeatRing(3) }
        """, "1 2 3")
        assertEquals(2, result.regions.single().capacity)
        assertEquals("iteration", result.regions.single().lifetime)
    }

    @Test fun boundedGrowthPreservesEveryPreviousNode() {
        val source = node + """
            fun build(count: Int): Node {
                val root = Node(20)
                var i = 0
                while (i < 4) {
                    val next = Node(i)
                    next.next = root.next
                    root.next = next
                    i++
                }
                return root
            }
            fun main() {
                val root = build(4)
                println(root.next!!.n)
                println(root.next!!.next!!.next!!.next!!.n)
            }
        """
        val result = run(source, "3 0")
        assertEquals(5, result.regions.single { it.function == "build" }.capacity)
        assertEquals(5, result.regions.single { it.function == "main" }.capacity)
        for (bad in listOf(source.replace("i < 4", "i < count"), source.replace("i++", "i = 0"),
            source.replace("i++", "if (i == 0) continue; i++"))) {
            val d = reject(bad, "KRS-CYCLE-03")
            assertTrue(d.related.size >= 2)
        }
    }

    @Test fun onlyOneClosureCanTakeTheOwner() {
        val prefix = node + """
            fun actions(): Pair<() -> Int, () -> Int> {
                val a = Node(1)
                val b = Node(2)
                a.next = b
                b.next = a
                return Pair({ a.n }, { b.n })
            }
            fun main() {}
        """
        reject(prefix, "KRS-CYCLE-04")
        reject(node + """
            fun main() {
                val a = Node(1)
                a.next = a
                val saved = a.next!!
                val keeper = { a.n }
                val both = Pair(keeper, { 42 })
                println(saved.n)
            }
        """, "KRS-CYCLE-04")
        run(prefix.replace("a.next = b", "a.next = a").replace("b.next = a", "b.next = b")
            .replace("fun main() {}", "fun main() { val p = actions(); println(p.first() + p.second()) }"), "3")
    }

    @Test fun localClosureBorrowGuardsAllAliases() {
        val head = node + "fun main() { val a = Node(1); a.next = a; val alias = a.next!!; val f = { a.n }; "
        reject(head + "alias.n++; println(f()) }", "KRS-BORROW")
        run(head + "println(f()); alias.n++; println(a.n) }", "1 2")
    }

    @Test fun callbackCannotBeRetainedByItsOwnRegion() {
        reject("""
            class N(val n: Int) {
                var next: N? = null
                var callback: (() -> Int)? = null
            }
            fun main() {
                val x = N(1)
                val y = N(2)
                x.next = y
                y.next = x
                y.callback = { x.n }
            }
        """, "KRS-CYCLE-04")
    }

    @Test fun strongCallbackEdgesCanCloseACycleBetweenIndependentOwners() {
        val source = """
            class N(val n: Int) {
                var next: N? = null
                var callback: (() -> Int)? = null
            }
            fun main() {
                val x = N(1)
                val y = N(2)
                x.next = x
                y.next = y
                x.callback = { y.n }
                y.callback = { x.n }
            }
        """
        val d = reject(source, "KRS-CYCLE-04")
        assertTrue(d.related.size >= 3)
        run(source.replace("y.callback = { x.n }", "println(x.callback!!())"), "2")
    }

    @Test fun oneLocalCallbackCanBorrowTwoEntriesTogether() {
        run(node + """
            fun main() {
                val a = Node(1)
                val b = Node(2)
                a.next = b
                b.next = a
                val f = { a.n++; b.n++ }
                f()
                println(a.n + b.n)
            }
        """, "5")
    }

    @Test fun temporaryOwnerAndRepeatedConditionAreDistinguished() {
        val factory = node + "fun make(): Node { val n = Node(41); n.next = n; return n }\n"
        run(factory + "fun main() { println(make().next!!.n + 1) }", "42")
        reject(factory + "fun main() { while (make().n < 0) { println(7) } }", "KRS-CYCLE-03")
    }

    @Test fun absentFactoryResultTransfersEmptyStorage() {
        val result = run(node + """
            fun fresh(): Node { val a = Node(42); a.next = a; return a }
            fun maybe(flag: Boolean): Node? = if (flag) fresh() else null
            fun main() {
                val absent = maybe(false)
                println(absent == null)
                val node = maybe(true)
                println(node!!.next!!.n)
            }
        """, "true 42")
        assertTrue(result.regions.all { it.capacity == 1 })
    }

    @Test fun resourcesDropExactlyOnceInReverseConstructionOrder() {
        val contract = RustContract(1, "rs.resources", """
            struct Resource(i32);
            fn acquire(n: i32) -> Resource { Resource(n) }
            impl Drop for Resource { fn drop(&mut self) { println!("{}", self.0); } }
        """.trimIndent(), listOf(RustType("Resource", RustKind.OWNED)),
            listOf(RustFunction("acquire", "acquire", null, listOf(RustParameter("Int", Pass.COPY)),
                RustResult("Resource", Pass.MOVE))))
        val source = """
            import rs.resources.*
            class Item(val res: Resource, val n: Int) { var next: Item? = null }
            fun make(): Item {
                val a = Item(acquire(1), 40)
                val b = Item(acquire(2), 2)
                a.next = b
                b.next = a
                return a
            }
            fun main() { val a = make(); println(a.n + a.next!!.n) }
        """
        run(source, "42 2 1", contract)
        reject(source.replace("println(a.n + a.next!!.n)", "val escaped = a.res"), "KRS-CYCLE-04", contract)
        val iterations = """
            import rs.resources.*
            class Item(val res: Resource) { var next: Item? = null }
            fun main() {
                var i = 0
                while (i < 3) {
                    val item = Item(acquire(i))
                    item.next = item
                    println(10 + i)
                    i++
                    continue
                }
            }
        """
        run(iterations, "10 0 11 1 12 2", contract)
        val retaining = contract.copy(
            source = contract.source + "\nfn remember(_: &'static Resource) {}",
            functions = contract.functions + RustFunction("remember", "remember", null,
                listOf(RustParameter("Resource", Pass.STATIC)), RustResult("Unit", Pass.COPY))
        )
        reject(source.replace("println(a.n + a.next!!.n)", "remember(a.res)"), "KRS-LIFETIME", retaining)
    }

    @Test fun reportsAreAvailableWithoutRustc() = workspace { dir ->
        val file = dir.resolve("Ring.kt").apply {
            writeText(node + "fun main() { val a = Node(42); a.next = a; println(a.next!!.n) }")
        }
        val out = ByteArrayOutputStream()
        assertEquals(0, runCli(listOf("check", file.path, "--dump-regions"), out = PrintStream(out)))
        assertContains(out.toString(), "capacity=1 lifetime=scope")
    }
}
