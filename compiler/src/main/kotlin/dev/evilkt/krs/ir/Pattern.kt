package dev.evilkt.krs.ir

// Closed regex literals carry data, never Rust source supplied by an application.
internal data class Atom(val intervals:List<IntRange>, val negated:Boolean, val quantifier:Char)
internal data class Pattern(
    val atoms:List<Atom>, val start:Boolean, val end:Boolean,
    val foldCase:Boolean, val group:String?,val source:String,val literal:Boolean
)
