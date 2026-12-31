package dev.evilkt.krs.backend

import dev.evilkt.krs.ir.*

internal fun stockEnumOperation(e:Expr.Library):String {
    val op=e.op.substringAfter('.')
    val type=when(op){
        "values","entries" -> (e.type as Type.Array).element
        "valueOf" -> e.type
        else -> e.args.first().type
    } as Type.Std
    val names=enumNames.getValue(type.shape)
    val category=type.shape==Shape.CATEGORY
    val labels=names.joinToString(",","[","]"){"\"$it\""}
    fun ordinal(v:String):String = if(category)"($v - i32::from($v>=18))" else v
    return when(op){
        "entries","values" -> names.indices.joinToString(",","vec![","]"){enumValue(type.shape,it).toString()+"i32"}
        "name" -> "$labels[${ordinal("__p0")} as usize]"
        "ordinal" -> ordinal("__p0")
        "toString" -> "$labels[${ordinal("__p0")} as usize].to_owned()"
        "valueOf" -> "$labels.iter().position(|&k|k==__p0).map(|n|n as i32"+
            (if(category)" + i32::from(n>=17)" else "")+").ok_or(())"
        "code" -> kotlin.text.CharCategory.entries.joinToString(",","[","][${ordinal("__p0")} as usize]"){"\"${it.code}\""}
        else -> error(op)
    }
}

internal fun pointOperation(e:Expr.Library):String {
    val pair="(0xd800..=0xdbff).contains(&__p0) && (0xdc00..=0xdfff).contains(&__p1)"
    return when(e.op.substringAfter('.')){
        "MIN_VALUE" -> "0i32"
        "MAX_VALUE" -> "0x10ffffi32"
        "fromChar" -> "__p0 as i32"
        "isSurrogatePair" -> pair
        "fromSurrogatePair" -> "if $pair { Ok(65536+((__p0 as i32-55296)<<10)+(__p1 as i32-56320)) } else {Err(())}"
        "toSingleChar" -> "u16::try_from(__p0)"
        "toCharArray" -> "if __p0<=65535{vec![__p0 as u16]}else{let v=__p0-65536;vec![(0xd800+(v>>10))as u16,(0xdc00+(v&1023))as u16]}"
        "toSurrogatePair" -> {
            val pairExpr=if(e.args.size==2)"__p1(hi,lo)" else "(hi,lo)"
            "if __p0<65536 {Err(())} else {let v=__p0-65536;let hi=(0xd800+(v>>10))as u16;let lo=(0xdc00+(v&1023))as u16;Ok($pairExpr)}"
        }
        "plus" -> "(__p0 as i64+__p1 as i64).rem_euclid(0x110000) as i32"
        "minus" -> if(e.type==Type.INT)"__p0-__p1" else "(__p0 as i64-__p1 as i64).rem_euclid(0x110000) as i32"
        "inc" -> "(__p0+1)%0x110000"
        "dec" -> "(__p0-1).rem_euclid(0x110000)"
        "toString" -> "char::from_u32(__p0 as u32).ok_or(()).map(|s|s.to_string())"
        "compareTo" -> "__p0.cmp(&__p1) as i32"
        "rangeUntil" -> "if __p1==0{(1i32,0i32)}else{(__p0,__p1-1)}"
        else->error(e.op)
    }
}
