package dev.evilkt.krs.inference

import dev.evilkt.kcore.compiler.*
import dev.evilkt.kcore.jvm.K2Frontend
import dev.evilkt.kcore.jvm.KotlinSourceSession
import org.jetbrains.kotlin.psi.*
import java.io.File

// Closed-module experiment. A class has one mutable Int. Plain functions are lowered
// with their callers, including exact parameter returns. No Rust signatures as input.
private data class Effect(val name: String, val writes: Boolean, val returnsFirstArgument: Boolean)
private class Site(val name: String, val initial: Int) {
    var localWrite = false
    var owners = 0
    var capturedWrite = false
    val shared get() = owners > 1
    val cell get() = capturedWrite // An escaping Kotlin () -> Unit is callable through Fn.
}
private data class Use(val site: Site, val effect: Effect, val delta: Int?)
private fun KtCallExpression.args() = valueArguments.map { it.getArgumentExpression()!! }
private fun KtCallExpression.callee() = calleeExpression!!.text
private fun KtExpression.literal() = (this as KtConstantExpression).text.toInt()
private fun KtExpression.variable() = (this as KtNameReferenceExpression).getReferencedName()

private class Compiler(val file: KtFile, result: FrontendResult) {
    val record = file.declarations.filterIsInstance<KtClass>().single()
    val ty = record.name!!
    val property = record.primaryConstructorParameters.single().also {
        require(it.isMutable && it.typeReference?.text == "Int" && record.body == null)
    }.name!!
    val functions = file.declarations.filterIsInstance<KtNamedFunction>()
    val helperFns = functions.filter { it.valueParameters.isNotEmpty() }
    val effects = helperFns.associateBy({ it.name!! }, ::infer)
    val calls = result.calls.filter { it.use.path == file.name }.groupBy { it.use.start }
    val out = StringBuilder()
    val decisions = StringBuilder()
    fun line(s: String = "") { out.appendLine(s) }

    // Accept only a field read or a field increment followed by return of the exact parameter.
    // Returning some other value of the same type must never trigger alias elimination.
    private fun infer(f: KtNamedFunction): Effect {
        val p = f.valueParameters.first()
        require(p.typeReference?.text == ty)
        fun field(x: KtExpression): Boolean = x is KtDotQualifiedExpression &&
            x.receiverExpression.variable() == p.name && x.selectorExpression?.text == property
        val body = f.bodyExpression!!
        if (field(body)) {
            require(f.valueParameters.size == 1)
            return Effect(f.name!!, false, false)
        }
        val stmts = (body as KtBlockExpression).statements
        val add = stmts.first() as KtBinaryExpression
        require(field(add.left!!) && add.operationReference.text == "+=")
        require(f.valueParameters.size == 2 && f.valueParameters[1].typeReference?.text == "Int")
        require(add.right!!.variable() == f.valueParameters[1].name)
        require(stmts.size == 2 && (stmts.last() as KtReturnExpression).returnedExpression!!.variable() == p.name)
        return Effect(f.name!!, true, true)
    }

    private fun resolve(c: KtCallExpression): Effect {
        val offset = c.calleeExpression!!.textRange.startOffset
        val targets = calls[offset].orEmpty().mapNotNull { it.target }.distinct()
        val fn = helperFns.singleOrNull { f ->
            Span(file.name, f.textRange.startOffset, f.textRange.endOffset) in targets
        } ?: error("Unresolved helper ${c.text}: ${calls[offset]}")
        return effects.getValue(fn.name!!)
    }

    // A helper returning exactly its first argument is lowered to its effect, with the alias tracked
    // at the call site. These specialized signatures are private to the generated module.
    private fun helper(e: Effect, cell: Boolean) {
        val tyName = if (cell) "${ty}Cell" else ty
        val name = e.name + (if (cell) "_cell" else "")
        val x = "b.$property"
        if (e.writes) {
            val write = if (cell) "$x.set($x.get().wrapping_add(n))" else "$x = $x.wrapping_add(n)"
            val borrow = if (cell) "&" else "&mut "
            line("fn $name(b: $borrow$tyName, n: i32) { $write; }")
        } else {
            val value = if (cell) "$x.get()" else x
            line("fn $name(b: &$tyName) -> i32 { $value }")
        }
    }

    private fun render(u: Use, name: String = u.site.name): String {
        val borrow = if (u.effect.writes && !u.site.cell) "&mut " else "&"
        val function = u.effect.name + if (u.site.cell) "_cell" else ""
        return "$function($borrow$name" + (u.delta?.let { ", $it" } ?: "") + ")"
    }

    private fun lower(f: KtNamedFunction) {
        val env = mutableMapOf<String, Site>()
        val sites = mutableListOf<Site>()
        val actions = mutableListOf<() -> String>()
        val captures = mutableListOf<Use>()
        val body = f.bodyBlockExpression!!.statements
        fun site(expr: KtExpression) = env.getValue(expr.variable())
        fun use(c: KtCallExpression, capture: Boolean = false): Use {
            val args = c.args()
            val obj = site(args.first())
            val info = resolve(c)
            if (capture) {
                obj.owners++
                obj.capturedWrite = obj.capturedWrite || info.writes
            } else obj.localWrite = obj.localWrite || info.writes
            return Use(obj, info, if (info.writes) args[1].literal() else null)
        }
        fun capture(e: KtExpression) {
            val stmt = (e as KtLambdaExpression).bodyExpression!!.statements.single()
            captures += use(stmt as KtCallExpression, true)
        }
        for (s in body.dropLast(1)) {
            when (s) {
                is KtProperty -> {
                    require(!s.isVar)
                    val v = s.name!!
                    val init = s.initializer!!
                    env[v] = when {
                        init is KtNameReferenceExpression -> site(init)
                        init is KtCallExpression && init.callee() == ty -> {
                            val obj = Site(v, init.args().single().literal())
                            sites += obj
                            actions += {
                                val mut = if (obj.localWrite && !obj.cell) "mut " else ""
                                val type = if (obj.cell) "${ty}Cell" else ty
                                val value = if (obj.cell) "Cell::new(${obj.initial})" else obj.initial.toString()
                                "let $mut$v = $type { $property: $value };"
                            }
                            obj
                        }
                        else -> {
                            val u = use(init as KtCallExpression)
                            require(u.effect.returnsFirstArgument)
                            actions += { render(u) + ";" }
                            u.site
                        }
                    }
                }
                is KtCallExpression -> if (s.callee() == "println") {
                    val u = use(s.args().single() as KtCallExpression)
                    require(!u.effect.writes)
                    actions += { "println!(\"{}\", ${render(u)});" }
                } else {
                    val u = use(s)
                    actions += { render(u) + ";" }
                }
                else -> error("Outside subset: ${s.text}")
            }
        }
        val ret = (body.last() as KtReturnExpression).returnedExpression!!
        var tail: String? = null
        var retType: String? = null
        when {
            ret is KtLambdaExpression -> capture(ret)
            ret is KtCallExpression && ret.callee() == "Pair" -> {
                require(ret.args().size == 2)
                ret.args().forEach { capture(it) }
            }
            ret is KtNameReferenceExpression -> {
                val owned = site(ret)
                owned.owners++
                retType = ty
                tail = owned.name
            }
            ret is KtCallExpression -> {
                val u = use(ret)
                require(!u.effect.writes)
                retType = "i32"
                tail = render(u)
            }
            else -> error(ret.text)
        }
        if (captures.isNotEmpty()) {
            val names = mutableSetOf<Site>()
            val types = mutableListOf<String>()
            val closures = mutableListOf<String>()
            val remaining = captures.groupingBy { it.site }.eachCount().toMutableMap()
            captures.forEachIndexed { i, u ->
                val obj = u.site
                val n = obj.name
                if (obj.shared && names.add(obj)) actions += { "let $n = Rc::new($n);" }
                val left = remaining.getValue(obj) - 1
                remaining[obj] = left
                val value = if (left > 0) "Rc::clone(&$n)" else n
                val binding = "capture_$i"
                actions += { "let $binding = $value;" }
                types += if (u.effect.writes) "impl Fn()" else "impl Fn() -> i32"
                closures += "move || " + render(u, binding)
            }
            fun tuple(xs: List<String>) = if (xs.size == 1) xs.single() else xs.joinToString(", ", "(", ")")
            retType = tuple(types)
            tail = tuple(closures)
            val expected = types.map { if (it == "impl Fn()") "() -> Unit" else "() -> Int" }
            require(f.typeReference?.text == if (expected.size == 1) expected.single() else expected.joinToString(", ", "Pair<", ">"))
        }
        line("fn ${f.name}() -> ${checkNotNull(retType)} {")
        actions.forEach { line("    " + it()) }
        line("    ${checkNotNull(tail)}")
        line("}")
        for (obj in sites) {
            val type = if (obj.cell) "${ty}Cell" else ty
            val physical = if (obj.shared) "Rc<$type>" else type
            decisions.appendLine("${f.name}.${obj.name} aliases=${env.filterValues { it === obj }.keys} owners=${obj.owners} storage=$physical")
        }
    }

    private fun entry(f: KtNamedFunction) {
        val factories = functions.filter { it.valueParameters.isEmpty() && it.name != "main" }.map { it.name }.toSet()
        val locals = mutableSetOf<String>()
        fun expr(e: KtExpression): String = when (e) {
            is KtNameReferenceExpression -> e.variable().also { check(it in locals) }
            is KtDotQualifiedExpression -> {
                val index = when (e.selectorExpression!!.text) {
                    "first" -> 0
                    "second" -> 1
                    else -> error(e.text)
                }
                expr(e.receiverExpression) + ".$index"
            }
            is KtCallExpression -> {
                val fn = e.callee()
                when {
                    fn == "println" -> "println!(\"{}\", ${expr(e.args().single())})"
                    fn in effects -> {
                        val info = resolve(e)
                        check(!info.writes)
                        "${info.name}(&${expr(e.args().single())})"
                    }
                    else -> {
                        check((fn in locals || fn in factories) && e.args().isEmpty())
                        "$fn()"
                    }
                }
            }
            else -> error(e.text)
        }
        line("fn main() {")
        for (s in f.bodyBlockExpression!!.statements) {
            if (s is KtProperty) {
                require(!s.isVar)
                line("    let ${s.name} = ${expr(s.initializer!!)};")
                check(locals.add(s.name!!))
            } else {
                line("    ${expr(s)};")
            }
        }
        line("}")
    }

    fun compile(): String {
        require(functions.map { it.name }.distinct().size == functions.size)
        line("#![forbid(unsafe_code)]")
        line("#![allow(non_snake_case, unused_imports, dead_code)]")
        line("use std::{cell::Cell, rc::Rc};")
        line("struct $ty { $property: i32 }")
        line("struct ${ty}Cell { $property: Cell<i32> }")
        for (e in effects.values) {
            decisions.appendLine("${e.name} read=true write=${e.writes} returnsFirstArgument=${e.returnsFirstArgument}")
            helper(e, false)
            helper(e, true)
        }
        for (fn in functions.filter { it.valueParameters.isEmpty() && it.name != "main" }) lower(fn)
        entry(functions.single { it.name == "main" })
        return out.toString()
    }
}

internal fun inferBooks(dir: File) {
    val src = Source("Books.kt", dir.resolve("Books.kt").readText())
    val result = K2Frontend().analyze(ModuleInput("ordinary", "krs", listOf(src)), emptyList())
    check(result.successful) { result.diagnostics }
    KotlinSourceSession().use { session ->
        val file = session.files(listOf(src)).getValue(src.path)
        val compiler = Compiler(file, result)
        dir.resolve("books.rs").writeText(compiler.compile())
        dir.resolve("decisions.txt").writeText(compiler.decisions.toString())
    }
}
