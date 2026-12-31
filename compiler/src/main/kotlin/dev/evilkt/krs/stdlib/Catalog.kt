package dev.evilkt.krs.stdlib

import dev.evilkt.kcore.jvm.KotlinSourceSession
import dev.evilkt.krs.cargo.atomicWrite
import dev.evilkt.krs.cargo.digest
import dev.evilkt.krs.cargo.json
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*
import java.io.PrintStream
import java.nio.file.Path
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlin.io.path.*

internal const val UPSTREAM_SHA = "c6ed1130d346535cc2efc31c329382f87f0af57c7928e57afe17d9fc1e5716fa"

/** Both the public inventory and the source-import pipeline use the same PSI identities. */
internal fun catalog(args: List<String>, out: PrintStream, audit: Boolean = false): Int {
    require(args.size == 3 && args[1] == "-o") { "stdlib catalog COMMON-SOURCES.jar -o FILE.tsv" }
    val jar = Path.of(args[0])
    val dest = Path.of(args[2]).toAbsolutePath()
    require(dest.extension == if (audit) "jsonl" else "tsv")
    val hash = MessageDigest.getInstance("SHA-256").digest(jar.readBytes()).joinToString("") { "%02x".format(it) }
    require(hash == UPSTREAM_SHA) {
        "Expected kotlin-stdlib-2.5.0-common-sources.jar"
    }
    val rows = mutableListOf<String>()
    val details = mutableMapOf<String,String>()
    KotlinSourceSession().use { parser ->
        ZipFile(jar.toFile()).use { zip ->
            val entries = zip.entries().asSequence().filter { it.name.startsWith("commonMain/") && it.name.endsWith(".kt") }
            for (entry in entries) {
                val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                val file = parser.factory.createFile(entry.name.substringAfterLast('/'), text)
                val whitespace = Regex("\\s+")
                fun type(t: KtTypeReference?) = t?.text?.replace(whitespace,"") ?: "_"
                for (decl in file.declarations.filterIsInstance<KtNamedDeclaration>()) {
                    if (decl.hasModifier(KtTokens.PRIVATE_KEYWORD) || decl.hasModifier(KtTokens.INTERNAL_KEYWORD) ||
                        decl.hasModifier(KtTokens.PROTECTED_KEYWORD)) continue
                    val name = decl.fqName?.asString() ?: continue
                    val kind = when (decl) {
                        is KtNamedFunction -> "fun"
                        is KtProperty -> if (decl.isVar) "var" else "val"
                        is KtTypeAlias -> "alias"
                        is KtClass -> if (decl.isInterface()) "interface" else "class"
                        is KtObjectDeclaration -> "object"
                        else -> continue
                    }
                    val signature = if (decl is KtNamedFunction) name + decl.valueParameters.joinToString(",", "(", ")") {
                        (if (it.isVarArg) "vararg:" else "") + type(it.typeReference)
                    } else name
                    val callable = decl as? KtCallableDeclaration
                    val row = listOf(kind,signature,type(callable?.receiverTypeReference),type(callable?.typeReference),
                        entry.name,decl.textOffset.toString()).joinToString("\t")
                    rows += row
                    if (!audit) continue
                    val function = decl as? KtNamedFunction
                    val property = decl as? KtProperty
                    val body = function?.bodyExpression ?: property?.getter?.bodyExpression ?: property?.initializer
                    val src = text.substring(decl.textRange.startOffset,decl.textRange.endOffset)
                    val flavor = when {
                        decl.hasModifier(KtTokens.EXPECT_KEYWORD) -> "expect"
                        decl.hasModifier(KtTokens.EXTERNAL_KEYWORD) -> "external"
                        body != null -> "body"
                        decl is KtClass && decl.isAnnotation() -> "annotation"
                        decl is KtClass && decl.isEnum() -> "enum"
                        decl is KtClassOrObject -> "type"
                        else -> "declaration"
                    }
                    check(details.put(row,json.toJson(mapOf(
                        "id" to "${entry.name}:${decl.textOffset}", "row" to row, "form" to flavor,
                        "sha256" to digest(src), "bodySha256" to body?.text?.let(::digest),
                        "name" to decl.name, "package" to file.packageFqName.asString(),
                        "generic" to (decl as? KtTypeParameterListOwner)?.typeParameters?.map { it.text },
                        "parameters" to callable?.valueParameters?.map { it.text },
                        "annotations" to decl.annotationEntries.map { it.text },
                        "classKind" to (decl as? KtClass)?.let {
                            when { it.isEnum() -> "enum"; it.isInterface() -> "interface"; it.isAnnotation() -> "annotation"; else -> "class" }
                        },
                        "start" to decl.textRange.startOffset, "end" to decl.textRange.endOffset,
                        "body" to body?.text, "declaration" to src,
                        "imports" to file.importDirectives.map { it.text }
                    ))) == null)
                }
            }
        }
    }
    val header = "# Kotlin 2.5.0 commonMain $hash\nkind\tsignature\treceiver\tresult\tsource\tutf16\n"
    val tsv = header + rows.sorted().joinToString("\n",postfix="\n")
    if (audit) {
        val pinned = checkNotNull(StandardLibrary::class.java.getResourceAsStream("/krs/stdlib/kotlin-2.5.0.tsv"))
            .bufferedReader().use { it.readText() }
        check(pinned == tsv && details.size == 4831) { "SDK catalog mismatch" }
        atomicWrite(dest,rows.sorted().joinToString("\n",postfix="\n") { details.getValue(it) })
    } else atomicWrite(dest,tsv)
    out.println("${rows.size} public top-level declarations: $dest")
    return 0
}
