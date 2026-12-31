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

/** Keep the top-level ordinal stable. Offsets are in the same UTF-16 source
 * coordinates as the public inventory. Synthesized members have a named suffix. */
internal fun memberCatalog(args:List<String>, out:PrintStream):Int {
    require(args.size==3 && args[1]=="-o") { "stdlib members COMMON-SOURCES.jar -o FILE.jsonl" }
    val jar=Path.of(args[0])
    val digest=java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar.readBytes()))
    require(digest==UPSTREAM_SHA)
    val baseline=checkNotNull(StandardLibrary::class.java.getResourceAsStream("/krs/stdlib/kotlin-2.5.0.tsv"))
        .bufferedReader().use { it.readLines().drop(2) }.mapIndexedNotNull { i,row ->
            val c=row.split('\t')
            if(c[0] in listOf("class","object","interface")) (c[4]+":"+c[5]) to (i to c[1]) else null
        }.toMap()
    val seen=mutableSetOf<Int>()
    val entries=sortedMapOf<Pair<Int,String>,String>(compareBy({it.first},{it.second}))
    fun visible(d:KtModifierListOwner?)=d==null || !d.hasModifier(KtTokens.PRIVATE_KEYWORD) &&
        !d.hasModifier(KtTokens.INTERNAL_KEYWORD) && !d.hasModifier(KtTokens.PROTECTED_KEYWORD)
    fun param(p:KtParameter)=mapOf("name" to p.name,"type" to p.typeReference?.text,
        "default" to p.defaultValue?.text,"vararg" to p.isVarArg)
    KotlinSourceSession().use { parser ->
        ZipFile(jar.toFile()).use { zip ->
            for (fileName in baseline.keys.map{it.substringBeforeLast(':')}.distinct()) {
                val src=zip.getInputStream(zip.getEntry(fileName)).bufferedReader().use{it.readText()}
                val file=parser.factory.createFile(fileName.substringAfterLast('/'),src)
                for (root in file.declarations.filterIsInstance<KtClassOrObject>()) {
                    val (owner,path)=baseline["$fileName:${root.textOffset}"] ?: continue
                    check(seen.add(owner) && root.fqName?.asString()==path)
                    fun walk(cls:KtClassOrObject, target:String, scope:String) {
                        val klass=cls as? KtClass
                        fun emit(decl:KtDeclaration,kind:String,name:String,ret:String?=null,
                                 params:List<KtParameter> = emptyList(),synth:String?=null) {
                            val id="$fileName:${decl.textOffset}"+(synth?.let{"#$it"} ?: "")
                            fun argument(name:String,ty:String)=listOf(mapOf("name" to name,"type" to ty,
                                "default" to null,"vararg" to false))
                            val input=when(synth){
                                "enum-valueOf" -> argument("name","String")
                                "data-equals" -> argument("other","Any?")
                                "data-copy" -> params.map { param(it)+("default" to "this.${it.name}") }
                                else -> params.map(::param)
                            }
                            val static=kind=="enum-entry" || synth?.startsWith("enum-")==true
                            val value=mapOf("id" to id,"owner" to owner,"class" to path,"declaring" to target,
                                "scope" to (if(static)"enum" else scope),"kind" to kind,"name" to name,"type" to (ret ?: "_"),
                                "marker" to root.annotationEntries.any { it.shortName?.asString()=="RequiresOptIn" },
                                "params" to input,"generics" to cls.typeParameters.map{it.text},
                                "receiver" to (decl as? KtCallableDeclaration)?.receiverTypeReference?.text,
                                "abstract" to decl.hasModifier(KtTokens.ABSTRACT_KEYWORD),
                                "suspend" to decl.hasModifier(KtTokens.SUSPEND_KEYWORD),
                                "annotations" to decl.annotationEntries.map{it.text},
                                "origin" to (synth ?: "declared"),"sha256" to digest(decl.text))
                            check(entries.put(owner to id,json.toJson(value))==null) { "$target.$name $id" }
                        }
                        if (klass!=null && !klass.isInterface() && !klass.isEnum()){
                            val primary=klass.primaryConstructor
                            if(primary!=null && visible(primary))
                                emit(primary,"constructor","<init>",target,primary.valueParameters)
                            else if(primary==null && klass.secondaryConstructors.isEmpty() &&
                                !klass.hasModifier(KtTokens.EXPECT_KEYWORD) && !root.hasModifier(KtTokens.EXPECT_KEYWORD) &&
                                !klass.hasModifier(KtTokens.SEALED_KEYWORD))
                                emit(klass,"constructor","<init>",target,synth="implicit-constructor")
                        }
                        for ((i,p) in cls.primaryConstructorParameters.withIndex()) {
                            if(!p.hasValOrVar() || !visible(p))continue
                            val ty=p.typeReference?.text
                            emit(p,if(p.isMutable)"var" else "val",p.name!!,if(p.isVarArg)"Array<out $ty>" else ty)
                            if(klass?.isData()==true)
                                emit(p,"fun","component${i+1}",p.typeReference?.text,synth="component${i+1}")
                        }
                        if(klass?.isData()==true){
                            if(visible(klass.primaryConstructor))
                                emit(cls,"fun","copy",target,klass.primaryConstructorParameters,"data-copy")
                            for ((method,ret) in mapOf("equals" to "Boolean","hashCode" to "Int","toString" to "String"))
                                if(klass.declarations.filterIsInstance<KtNamedFunction>().none {
                                    it.name==method && it.hasModifier(KtTokens.OVERRIDE_KEYWORD)
                                }) emit(cls,"fun",method,ret,synth="data-$method")
                        }
                        if(klass?.isEnum()==true) {
                            emit(cls,"val","entries","EnumEntries<$target>",synth="enum-entries")
                            emit(cls,"fun","values","Array<$target>",synth="enum-values")
                            emit(cls,"fun","valueOf",target,synth="enum-valueOf")
                        }
                        for (d in cls.declarations.filter(::visible)) when(d){
                            is KtEnumEntry->emit(d,"enum-entry",d.name!!,target)
                            is KtNamedFunction->emit(d,"fun",d.name!!,d.typeReference?.text,d.valueParameters)
                            is KtProperty->emit(d,if(d.isVar && visible(d.setter))"var" else "val",d.name!!,d.typeReference?.text)
                            is KtSecondaryConstructor->emit(d,"constructor","<init>",target,d.valueParameters)
                            is KtObjectDeclaration-> if(d.isCompanion()) walk(d,target,"companion")
                        }
                    }
                    walk(root,path,if(root is KtObjectDeclaration)"object" else "instance")
                }
            }
        }
    }
    check(seen.size==291 && seen.size==baseline.size)
    atomicWrite(Path.of(args[2]).toAbsolutePath(),entries.values.joinToString("\n",postfix="\n"))
    out.println("${entries.size} member candidates, ${seen.size} top-level types")
    return 0
}
