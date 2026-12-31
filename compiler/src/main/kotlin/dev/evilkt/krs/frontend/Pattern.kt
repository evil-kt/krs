@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)
package dev.evilkt.krs.frontend

import dev.evilkt.krs.*
import dev.evilkt.krs.ir.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.util.fqNameWhenAvailable

/** Compile literal concatenations and regular character classes. There is
 * no host regex dependency, fallthrough to a different grammar or backtracking. */
internal fun patternLiteral(args:List<IrExpression?>, site:SourceSpan,forceLiteral:Boolean=false):Expr {
    fun reject(why:String):Nothing = throw Rejection(Diagnostic(Stage.CONTRACT,"KRS-REGEX",why,site))
    val pattern=(args.firstOrNull() as? IrConst)?.value as? String
        ?:reject("Regex requires a compile-time string")
    val options=mutableSetOf<String>()
    fun option(x:IrExpression?) {
        when(x){
            null->Unit
            is IrGetEnumValue->options+=x.symbol.owner.name.asString()
            is IrVararg->x.elements.forEach { option(it as? IrExpression ?: reject("Spread regex options")) }
            is IrCall->{
                if(x.symbol.owner.fqNameWhenAvailable?.asString() !in setOf("kotlin.collections.setOf","kotlin.collections.emptySet"))
                    reject("Expected a constant set of RegexOption")
                x.arguments.forEach(::option)
            }
            else->reject("Expected a constant RegexOption")
        }
    }
    option(args.getOrNull(1))
    if(!setOf("LITERAL","IGNORE_CASE").containsAll(options))reject("Only LITERAL and IGNORE_CASE options are available")
    val atoms=mutableListOf<Atom>()
    val literal=forceLiteral || "LITERAL" in options
    var text=pattern
    var group:String?=null
    if(!literal && text.startsWith("(?<") && text.endsWith(')')){
        val split=text.indexOf('>')
        if(split<4) reject("Expected a named capturing group")
        group=text.substring(3,split)
        if(!group.matches(Regex("[A-Za-z][A-Za-z0-9]*")))reject("Invalid group name")
        text=text.substring(split+1,text.lastIndex)
    }
    val codes=text.codePoints().toArray()
    var i=0
    val start=!literal && codes.firstOrNull()=='^'.code
    if(start)i++
    var end=false
    fun accept(ch:Char):Boolean {
        if(codes.getOrNull(i)!=ch.code)return false
        i++
        return true
    }
    fun next():Int {
        if(i>=codes.size)reject("Unterminated regex atom")
        val cp=codes[i++]
        if(cp in 0xd800..0xdfff)reject("Unpaired surrogate in pattern")
        return cp
    }
    fun scalar():Int {
        if(!accept('\\'))return next()
        val ch=next()
        return when(ch) {
            't'.code->9;'r'.code->13;'n'.code->10
            else->if(Character.isLetterOrDigit(ch))reject("Unsupported regex escape") else ch
        }
    }
    while(i<codes.size){
        if(!literal && i==codes.lastIndex && accept('$')){end=true;break}
        var invert=false
        val ranges=mutableListOf<IntRange>()
        if(literal){
            val c=next();ranges+=c..c
        }else if(accept('[')){
            invert=accept('^')
            while(!accept(']')){
                if(codes.getOrNull(i)=='['.code || codes.getOrNull(i)=='&'.code)reject("Nested character classes are unsupported")
                val lo=scalar()
                val hi=if(codes.getOrNull(i+1)!=']'.code && accept('-'))scalar() else lo
                if(lo>hi)reject("Backwards character range")
                ranges+=lo..hi
            }
            if(ranges.isEmpty())reject("Empty character class")
        }else if(accept('.')){
            invert=true;ranges+=listOf(10..10,13..13,133..133,8232..8233)
        }else if(codes.getOrNull(i)=='\\'.code && codes.getOrNull(i+1) in "dDsSwW".map{it.code}){
            i++
            val tag=next().toChar()
            invert=tag.isUpperCase()
            ranges+=when(tag.lowercaseChar()){
                'd'->listOf(48..57)
                's'->listOf(9..13,32..32)
                else->listOf(48..57,65..90,95..95,97..122)
            }
        }else{
            if(codes[i] in "()|*+?{}^$".map{it.code})reject("Unsupported regex operator")
            val c=scalar();ranges+=c..c
        }
        val count=when{
            literal->'1'
            accept('+')->'+'
            accept('*')->'*'
            accept('?')->'?'
            else->'1'
        }
        atoms+=Atom(ranges,invert,count)
    }
    if(atoms.none{it.quantifier=='1'||it.quantifier=='+'})reject("Zero-width matches need an explicit advancement rule")
    return Expr.Literal(Pattern(atoms,start,end,"IGNORE_CASE" in options,group,pattern,literal),Type.Std(Shape.REGEX),site)
}
