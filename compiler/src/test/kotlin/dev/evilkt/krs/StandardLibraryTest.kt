package dev.evilkt.krs

import dev.evilkt.krs.cli.runCli
import dev.evilkt.krs.cargo.*
import dev.evilkt.krs.stdlib.StandardLibrary
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.test.*
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler

class StandardLibraryTest {
    @Test fun membersComposeInAnOrdinaryProgram() = workspace { root ->
        val rust=run(root, File("examples/stdlib-members/Main.kt").readText(), listOf(
            "42","true","false","1500","ABEiM0RVZneImaq7zN3u/w==","00112233-4455-6677-8899-aabbccddeeff"
        ), jvm=true)
        assertTrue(".drain(" in rust)
        assertFalse("RefCell" in rust || "Rc<" in rust || "unsafe {" in rust)
    }

    @Test fun collectionAndContextProjectionMustPreserveBehavior() {
        checkError("""
            class Changed(private val values: List<Int>) : AbstractList<Int>() {
                override val size get() = values.size
                override fun get(index: Int) = values[index] + 1
            }
            fun main() { println(Changed(listOf(1))[0]) }
        """.trimIndent(), "KRS-UNSUPPORTED")
        checkError("""
            import kotlin.coroutines.*
            class Filter : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor {
                override fun <T> interceptContinuation(continuation:Continuation<T>):Continuation<T> {
                    println(1)
                    return continuation
                }
            }
            fun main() { Filter() }
        """.trimIndent(), "KRS-UNSUPPORTED")
        checkError("""
            fun main() {
                val items = mutableListOf(1, 2, 3)
                val cursor = items.listIterator()
                items.add(4)
                println(cursor.next())
            }
        """.trimIndent(), "KRS-BORROW")
    }

    @Test fun recursiveFramesForwardErrorsAndPreserveCallOrder() = workspace { root ->
        run(root, """
            @file:Suppress("DEPRECATION_ERROR", "UNREACHABLE_CODE")
            fun main() {
                val first = DeepRecursiveFunction<Int,Int> { n -> if(n==0) 1 else callRecursive(n-1)+2 }
                val next = DeepRecursiveFunction<Int,Int> { n -> first.callRecursive(n)+3 }
                println(next(10000))
                val other = DeepRecursiveFunction<Int,Int> { it }
                val forbidden = DeepRecursiveFunction<Int,Int> { n -> if(n==0) 4 else other(n) }
                val outer = DeepRecursiveFunction<Int,Int> { n -> forbidden.callRecursive(n)+2 }
                println(outer(0))
                try { println(outer(1)) } catch(e:UnsupportedOperationException) { println(e.message) }
            }
        """.trimIndent(),listOf("20004","6","Should not be called from DeepRecursiveScope"),jvm=true)
    }

    @Test fun rejectUnprovenRuntimeContracts() {
        checkError("""
            @file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
            import kotlin.concurrent.atomics.*
            fun main() { val cell=AtomicReference("a");cell.update { it+"!" } }
        """.trimIndent(),"KRS-ATOMIC-REFERENCE")
        checkError("""
            import kotlin.coroutines.*
            fun main() {
                val k=Continuation<Int>(EmptyCoroutineContext) { println(it.getOrDefault(-1)) }
                k.resume(1)
                k.resume(2)
            }
        """.trimIndent(),"KRS-MOVED")
        checkError("""
            fun main() {
                var calls=0
                println(generateSequence({calls++;1}) { calls++;it+1 }.take(2).sum())
            }
        """.trimIndent(),"KRS-BORROW")
        checkError("""
            fun main() {
                val pattern=readln()
                println(pattern.toRegex().matches("abc"))
            }
        """.trimIndent(),"KRS-REGEX")
        checkError("""
            lateinit var s:String
            fun read()=s
            fun main() { s="x";println(read()) }
        """.trimIndent(),"KRS-GLOBAL-STATE")
        checkError("""
            @file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
            import kotlin.concurrent.atomics.AtomicReference
            fun unsafeIdentity(value: AtomicReference<Int>):Int = value.load()
            fun main() {}
        """.trimIndent(),"KRS-ATOMIC-REFERENCE")
        checkError("""
            import kotlin.coroutines.Continuation
            fun hold(c:Continuation<Int>)=c
            fun main() {}
        """.trimIndent(),"KRS-CONTINUATION")
        checkError("""
            import kotlin.reflect.typeOf
            fun main(){ println(typeOf<List<Int>>().isMarkedNullable) }
        """.trimIndent(),"KRS-REFLECTION")
    }
    @Test fun scopeClosesExactlyOnceOnBothPaths() = workspace { root ->
        run(root,"""
            fun main() {
                val n=AutoCloseable(closeAction={println("closed")}).use { println("ok"); 42 }
                println(n)
                println(runCatching {
                    AutoCloseable(closeAction={println("cleanup")}).use { check(false); 3 }
                }.isFailure)
            }
        """.trimIndent(),listOf("ok","closed","42","cleanup","true"),jvm=true)
    }
    @Test fun omittedArgumentsUseTheReceiverAndDeclaredDefaults() = workspace { root ->
        run(root, """
            @file:Suppress("OPT_IN_USAGE_ERROR", "OPT_IN_USAGE")
            import kotlin.io.encoding.Base64
            import kotlin.random.Random
            import kotlin.reflect.*
            import kotlin.time.*

            fun main() {
                val a = Pair(8, 9)
                println(a.copy(second = 34).toString())
                println(Triple(1,2,3).copy(first = 8).third)
                println(IndexedValue(1, 8).copy(index = 3).index)
                val elapsed = 3100.toDuration(DurationUnit.MILLISECONDS)
                println(TimedValue(4,elapsed).copy(value = 9).duration.toString(DurationUnit.SECONDS))
                val p = KTypeProjection.invariant(typeOf<Int>())
                println(p.copy(variance = KVariance.OUT).toString())
                val bytes = byteArrayOf(65, 66)
                val text = Base64.encode(bytes)
                println(text)
                println(Base64.decode(text).decodeToString())
                val rng = Random(17)
                val buf = ByteArray(8)
                rng.nextBytes(buf, fromIndex=2)
                println(buf.contentHashCode())
                val d = Deprecated("old")
                println(d.level.name)
                println(d.replaceWith.expression.length)
                println(kotlin.annotation.Retention().value.name)
                println(kotlin.jvm.JvmSuppressWildcards().suppress)
                println(NotImplementedError().message)
            }
        """.trimIndent(),listOf("(8, 34)","3","3","3s","out kotlin.Int","QUI=","AB",
            "-579505824","WARNING","0","RUNTIME","true","An operation is not implemented."),jvm=true,reflect=true)
    }

    private fun run(root: File, code: String, expected: List<String>, jvm: Boolean = false, reflect:Boolean=false): String {
        val program = root.resolve("app")
        val input = root.resolve("Main.kt").apply { writeText(code) }
        val req = CompileRequest(listOf(SourceFile(input.path,code)),Output.EXECUTABLE,program.toPath())
        val result = KrsCompiler().compile(req)
        assertTrue(result.successful, result.diagnostics.joinToString { it.format() })
        assertEquals(expected,root.execute(program.path))
        if (jvm) {
            val lib = File(Unit::class.java.protectionDomain.codeSource.location.toURI())
            val jar = root.resolve("test.jar")
            val messages = ByteArrayOutputStream()
            val exit = K2JVMCompiler().exec(PrintStream(messages),"-no-stdlib","-no-reflect","-classpath",lib.path,"-d",jar.path,input.path)
            assertEquals(ExitCode.OK,exit,messages.toString())
            val classpath=mutableListOf(jar.path,lib.path)
            if(reflect)classpath+=File("compiler/build/install/krs/lib").listFiles()!!
                .single { it.name.startsWith("kotlin-reflect-") }.absolutePath
            assertEquals(expected,root.execute(File(System.getProperty("java.home"),"bin/java").path,
                "-cp",classpath.joinToString(File.pathSeparator),"MainKt"))
        }
        return result.rust!!.text
    }
    private fun checkError(code: String, expected: String): Diagnostic {
        val r = KrsCompiler("/no/rustc").compile(CompileRequest(listOf(SourceFile("Main.kt",code))))
        assertNull(r.rust)
        val d = r.diagnostics.first { it.severity == Severity.ERROR }
        assertEquals(expected,d.code,d.format())
        return d
    }

    @Test fun bundledAndReloaded() = workspace { root ->
        val out = ByteArrayOutputStream()
        val source = File("stdlib").copyRecursively(root.resolve("sdk"))
        assertTrue(source)
        val sdk = root.resolve("index.json")
        val output = PrintStream(out)
        fun build() = runCli(listOf("stdlib",root.resolve("sdk").path,"-o",sdk.path),output,output)
        assertEquals(0,build(),out.toString())
        val bytes = sdk.readBytes()
        assertEquals(0,build())
        assertContentEquals(bytes,sdk.readBytes())
        val code = File("examples/stdlib/Main.kt").readText()
        val previous = StandardLibrary.using(sdk.path,null) {
            val rust = run(root,code,listOf("42","40"),jvm=true)
            assertFalse("minOf" in rust)
            val request = JsonParser.parseString("""{"version":1,"environment":{},"contract":{
                "package":"rs.lib","types":[],"functions":[],"exports":[{"kotlin":"main","rust":"start",
                "parameters":[],"result":{"type":"Unit","mode":"COPY"}}]}}""").asJsonObject
            assertNotNull(compileModule(request,listOf(SourceFile("Test.kt",code)),null,mutableListOf()))
        }
        val numbers = root.resolve("sdk/Numbers.kt")
        numbers.writeText(numbers.readText().replace("if (a > b) a else b","if (a < b) a else b"))
        assertEquals(0,build())
        StandardLibrary.using(sdk.path,null) {
            run(root,code,listOf("40","40"))
            val next = assertNotNull(compileModule(previous.editor.request,previous.editor.inputs,previous,mutableListOf()))
            assertEquals("environment",next.decision.reason)
            assertEquals(next.rust,compileModule(previous.editor.request,previous.editor.inputs,null,mutableListOf())?.rust)
        }
        assertTrue(numbers.delete())
        assertEquals(0,build())
        StandardLibrary.using(sdk.path,null) {
            assertEquals(6,checkError(code,"KRS-STDLIB").location?.line)
            run(root,"fun maxOf(n:Int) = n\nfun main(){ println(maxOf(4)) }",listOf("4"))
        }
        sdk.writeText(sdk.readText().replace("2.5.0","0.0.0"))
        val app = root.resolve("app")
        val old = app.readBytes()
        assertNotEquals(0,runCli(listOf("compile","examples/stdlib","--stdlib",sdk.path,"-o",app.path),output,output))
        assertContains(out.toString(),"KRS-SDK-VERSION")
        assertContentEquals(old,app.readBytes())
    }

    @Test fun algorithmsAndUnicode() = workspace { root ->
        val lines = listOf("41","7","14","10","5","2","42","2","Key(code=2)","3","2","42","3","65","😀","ok","5","A😀","42")
        val rust = run(root, File("examples/collections/Main.kt").readText(),lines,jvm=true)
        assertFalse(".clone(" in rust)
        assertFalse("Rc<" in rust)
        assertFalse("Mutex<" in rust)
    }

    @Test fun officialBodiesAndRustFallbacksCompose() = workspace { root ->
        val source = File("examples/verified/Main.kt").readText()
        val rust = run(root, source, listOf("4","24","14","14","3","1","41","42","42","-1","16"),jvm=true)
        assertContains(rust,"[kotlin]")
        assertContains(rust,"[rust]")
        assertContains(rust,"__krs_sdk_1607(") // IntArray.mapIndexed
        assertContains(rust,"__krs_sdk_2286(") // IntArray.random(Random)
        assertFalse("__krs_sdk_1608(" in rust)
        assertFalse("Rc<" in rust)
        assertFalse("RefCell<" in rust)
    }

    @Test fun unicodeBuilderAndPairs() = workspace { root ->
        run(root, """
            fun main() {
                println('中'.isLetter())
                println('٢'.digitToInt())
                println('ß'.uppercase())
                println('ǅ'.isTitleCase())
                println(4 to 2)
                val s = StringBuilder()
                s.appendLine(42)
                s.insert(0, 3.toByte())
                println(s.length)
                s.deleteAt(0)
                println(s.length)
                s.clear()
                println(s.length)
                val xs = intArrayOf(4, 2, 1)
                println(xs.asList().sum())
            }
        """.trimIndent(),listOf("true","2","SS","true","(4, 2)","4","3","0","7"),jvm=true)
    }

    @Test fun inputAndEndOfFile() = workspace { root ->
        val program = root.resolve("console")
        val source = """
            fun main() {
                print("[")
                print(readln())
                println("]")
                println()
                val second = readlnOrNull()
                println(second)
                println(readlnOrNull())
            }
        """.trimIndent()
        val result = KrsCompiler().compile(CompileRequest(listOf(SourceFile("Main.kt",source)),Output.EXECUTABLE,program.toPath()))
        assertTrue(result.successful, result.diagnostics.joinToString { it.format() })
        val process = ProcessBuilder(program.absolutePath).redirectErrorStream(true).start()
        process.outputStream.bufferedWriter().use { it.write("Kotlin\r\nRust\n") }
        val text = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0,process.waitFor(),text)
        assertEquals("[Kotlin]\n\nRust\nnull\n",text)
    }

    @Test fun arrayConversionTransfersTheOwner() {
        val problem = checkError("""
            fun main() {
                val a = intArrayOf(1, 2, 3)
                val b = a.asList()
                println(a[0])
                println(b[0])
            }
        """.trimIndent(),"KRS-MOVED")
        assertEquals(4,problem.location?.line)
    }

    @Test fun nullableRangeAndResultReceiver() = workspace { root ->
        run(root,"""
            fun contains(r: IntRange, k: Int?) = r.contains(k)
            fun main() {
                println(contains(1..3, 2))
                println(contains(1..3, null))
                println(contains(1..3, 4))
                println(40.runCatching { this + 2 }.getOrThrow())
            }
        """.trimIndent(),listOf("true","false","false","42"),jvm=true)
    }

    @Test fun ownedWindowsAndPlatformAPIs() = workspace { root ->
        run(root,File("examples/stdlib-platform/Main.kt").readText(),listOf(
            "128512","2","3","66600","true","000000ff","3000","2615433874","3","AA","b","4","4607626529066517258"
        ),jvm=true)
    }

    @Test fun ownerCanForwardAScalarSequence() = workspace { root ->
        val code = """
            fun forward(xs: Sequence<Int>): Sequence<Int> = xs
            fun main() { println(forward(sequenceOf(20,22)).sum()) }
        """.trimIndent()
        val rust=run(root,code,listOf("42"),jvm=true)
        assertContains(rust,"impl Iterator<Item=i32>")
    }

    @Test fun originalSequenceBodiesStopAtTheFirstMatch() = workspace { root ->
        val code = """
            fun main() {
                val source = listOf(3, 1, 4, 2)
                var calls = 0
                val found = source.asSequence().asSequence().find { calls++; it > 3 }
                println(found)
                println(calls)
                println(source.sum())
                println(source.asSequence().find { it > 5 })
            }
        """.trimIndent()
        val rust=run(root,code,listOf("4","3","10","null"),jvm=true)
        assertContains(rust,"fn __krs_sdk_3926(")
        assertContains(rust,"fn __krs_sdk_3965<")
    }

    @Test fun memberEvidenceCoversThePinnedTypes() = workspace { root ->
        val log=ByteArrayOutputStream()
        val file=root.resolve("members.jsonl")
        val args=listOf("stdlib","members","stdlib/upstream/kotlin-stdlib-2.5.0-common-sources.jar","-o",file.path)
        assertEquals(0,runCli(args,PrintStream(log),PrintStream(log)),log.toString())
        val inventory=file.readLines().map { JsonParser.parseString(it).asJsonObject }
        val dir=File("docs/stdlib-2.5.0/members")
        val rows=dir.resolve("members.tsv").readLines().drop(1).map{ it.split('\t') }
        val examples=dir.resolve("probes.jsonl").readLines()
        val types=dir.resolve("by-type.tsv").readLines().drop(1).map { it.split('\t') }
        val supplement=dir.resolve("supplement.jsonl").readLines().map { JsonParser.parseString(it).asJsonObject }
        assertEquals(291,types.distinctBy { it[0] }.size)
        assertEquals(1986,inventory.distinctBy { it["id"].asString }.size)
        assertEquals(inventory.size,rows.size)
        assertEquals(rows.size,examples.size)
        assertEquals(mapOf("platform" to 25,"protected" to 2,"frontend" to 38,"throws" to 2,
            "value" to 1882,"invariant" to 37),rows.groupingBy { it[10] }.eachCount())
        for ((i,d) in inventory.withIndex()){
            val row=rows[i]
            val example=JsonParser.parseString(examples[i]).asJsonObject
            assertEquals(d["id"].asString,row[1])
            assertEquals(d["owner"].asString,row[2])
            assertEquals(d["class"].asString,row[3])
            assertEquals(d["sha256"].asString,row[16])
            assertEquals(digest(example["source"].asString),row[17])
            assertTrue(row[11].isNotEmpty())
            if(row[10] in setOf("platform","protected")){
                assertTrue(row[14]!="null" && row[15]!="null")
                assertEquals("null",row[12])
                assertEquals("null",row[13])
            }else{
                assertTrue(row[12]!="null" && row[18].length==64)
                assertEquals(row[12],row[13],row[1])
            }
        }
        val counts=rows.groupingBy { it[2] }.eachCount()
        val extra=supplement.associateBy { it["name"].asString }
        assertEquals(35,extra.size)
        for(row in types) {
            assertEquals(counts[row[0]] ?: 0,row[4].toInt())
            if(row[4]=="0" || row.last().isNotEmpty())assertEquals(row.last(),extra.getValue(row[1])["status"].asString)
        }
    }

    @Test fun catalogAndPublishedSignaturesRemainInSync() {
        val rows = File("stdlib/kotlin-2.5.0.tsv").readLines().drop(2)
        val audit = File("docs/stdlib-2.5.0/status.tsv").readLines().drop(1).map { it.split('\t') }
        val published = File("stdlib/verified/entries.jsonl").readLines().map { JsonParser.parseString(it).asJsonObject }
        assertEquals(4831, rows.size)
        assertEquals(rows.size,audit.size)
        val traces=File("docs/stdlib-2.5.0/cases.tsv").readLines().drop(1).map{it.split('\t')}
        val runs=traces.groupingBy { it[0] }.eachCount()
        for (v in traces) assertEquals(v[4],v[5],v.take(2).toString())
        assertEquals(291,File("docs/stdlib-2.5.0/types.tsv").readLines().size-1)
        assertEquals(25,File("docs/stdlib-2.5.0/platform.tsv").readLines().size-1)
        val byId = published.associateBy { it["ordinal"].asInt }
        assertEquals(published.size,byId.size)
        assertEquals(published.size,published.distinctBy { it["key"].asString }.size)
        rows.forEachIndexed { i, row ->
            val (source,offset) = row.split('\t').takeLast(2)
            val proof = audit[i]
            assertEquals(proof[15].toInt(),runs[i.toString()] ?: 0,proof[1])
            if(proof[2] in setOf("fun","val") && proof[14] !in setOf("hidden","upstream-stub"))
                assertTrue(proof[15].toInt()>0,proof[1])
            assertEquals(i.toString(),proof[0])
            assertEquals("$source:$offset",proof[1])
            val entry = byId[i]
            if (proof[14] in listOf("kotlin","rust")) {
                assertNotNull(entry)
                assertEquals(proof[1],entry["id"].asString)
                assertEquals(proof[8],entry["declaration"].asString)
                assertEquals(proof[13],entry["key"].asString)
                assertEquals(proof[14],entry["provider"].asString)
                assertEquals(digest(entry["code"].asString),entry["implementation"].asString)
                assertTrue(proof[15].toInt()>0)
            } else assertNull(entry)
        }
    }

    @Test fun everyIndexedKotlinBodyRunsOnBothTargets() = workspace { root ->
        val cases = StandardLibrary.current.declarations
        val expected = mutableListOf<String>()
        val body = buildString {
            appendLine("fun main() {")
            for (entry in cases) {
                val function = entry.signature.substringBefore('(')
                val suffix = if (entry.result == "Long") "L" else ""
                val args = entry.parameters.indices.joinToString { i -> "${i-3}$suffix" }
                appendLine("    println($function($args))")
                expected += when (function.substringAfterLast('.')) {
                    "min","minOf" -> "-3"
                    "max","maxOf" -> (entry.parameters.size - 4).toString()
                    "abs" -> "3"
                    else -> error("Missing reference for ${entry.signature}")
                }
            }
            appendLine("}")
        }
        run(root,body,expected,jvm=true)
        val report = File("compiler/build/reports/krs/stdlib.tsv")
        report.parentFile.mkdirs()
        report.writeText("signature\tresult\tchecks\n" + cases.joinToString("\n") { "${it.signature}\t${it.result}\tjvm,rust" } + "\n")
    }

    @Test fun scopedReceiverAndEarlyReturn() = workspace { root ->
        run(root,"""
            class Counter(var n: Int)
            fun Counter.gain(n: Int) { this.n += n }
            fun render(n: Int) = "value=${'$'}n"
            fun early(n: Int): Int {
                n.let { if (it > 0) return it }
                return 0
            }
            fun main() {
                val counter = Counter(39).apply { gain(1) }.also { it.gain(1) }
                println(counter.run { n + 1 })
                println(with(counter) { n })
                println(render(42))
                println(early(7))
                println(minOf(-9, 1, 2))
                println(maxOf(-9223372036854775807L, 9223372036854775807L))
                println(kotlin.math.sqrt(4.0).toInt())
            }
        """.trimIndent(),listOf("42","41","value=42","7","-9","9223372036854775807","2"),jvm=true)
    }

    @Test fun ownershipAndTargetCapabilities() {
        val error = checkError("""
            class Book(val pages: Int)
            fun main() {
                val books = mutableListOf(Book(1))
                val b = books[0]
                books.add(Book(2))
                println(b.pages)
            }
        """.trimIndent(),"KRS-BORROW")
        assertEquals(5,error.location?.line)
        assertTrue(error.related.any { it.line==6 })
        StandardLibrary.using(null,"core") {
            checkError("fun main() { println(1) }","KRS-CAPABILITY")
            checkError("fun main() { val x = listOf(1) }","KRS-CAPABILITY")
            val code="fun main(){ val n = maxOf(1,2) }"
            assertTrue(KrsCompiler("missing").compile(CompileRequest(listOf(SourceFile("Core.kt",code)))).successful)
        }
        StandardLibrary.using(null,"alloc") {
            checkError("fun main() { krs.platform.epochMillis() }","KRS-CAPABILITY")
        }
    }

    @Test fun platformAndResource() = workspace { root ->
        root.resolve("values.txt").writeText("40\n")
        run(root,File("examples/platform/Main.kt").readText(),listOf("42","true","true","true"))
        run(root,"""
            import krs.platform.*
            fun main(){
                writeText("output.txt","42")
                println(openText("output.txt").use { it.readText().toInt() })
                println(runCatching { readText("missing").toInt() }.getOrDefault(7))
            }
        """.trimIndent(),listOf("42","7"))
        checkError("import krs.platform.*\nfun main(){ val f=openText(\"a\"); f.use { it.readText() }; f.readText() }","KRS-MOVED")
    }

    @Test fun continuationsAndRecovery() = workspace { root ->
        run(root,"""
            import kotlin.coroutines.*
            suspend fun fail(): Int = suspendCoroutine { c -> c.resumeWithException(IllegalStateException("bad")) }
            suspend fun main() {
                val ctx = coroutineContext + EmptyCoroutineContext
                println(ctx == EmptyCoroutineContext)
                val n = runCatching { fail() }.recover { error -> println(error.message); 42 }
                println(n.getOrThrow())
                println(runCatching { check(false); 1 }.getOrElse { 7 })
            }
        """.trimIndent(),listOf("true","bad","42","7"),jvm=true)
    }

    @Test fun rangeAndUtf8Boundaries() = workspace { root ->
        run(root,"""
            fun main() {
                println(runCatching { "A😀".substring(0,2).length }.getOrDefault(-1))
                println("A😀"[1].code)
                println((-4).coerceIn(1,7))
                println(runCatching { "42".toInt() }.isSuccess)
            }
        """.trimIndent(),listOf("-1","55357","1","true"))
    }

    @Test fun catchCanReturnInsteadOfProducingAnOwnedElement() = workspace { root ->
        run(root,"""
            class Item(val n: Int)
            fun read(index: Int): Int {
                val list = mutableListOf(Item(42))
                val item = try { list.removeAt(index) } catch (e: RuntimeException) { return 7 }
                return item.n
            }
            fun main() { println(read(3)); println(read(0)) }
        """.trimIndent(),listOf("7","42"),jvm=true)
    }

    @Test fun boxedFloatingKeysAndPrimitiveOrder() = workspace { root ->
        run(root,"""
            fun main() {
                val xs = listOf(Double.NaN, 0.0, -0.0, 1.0).sorted()
                println(xs[0])
                println(xs[1])
                println(xs[3])
                val keys = mutableSetOf(Double.NaN, Double.NaN, 0.0, -0.0)
                println(keys.size)
                println(keys.add(Double.NaN))
                println(Double.NaN.hashCode())
                println(maxOf(Int.MIN_VALUE, Int.MAX_VALUE))
            }
        """.trimIndent(),listOf("-0.0","0.0","NaN","3","false","2146959360","2147483647"),jvm=true)
    }
}
