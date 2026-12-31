package dev.evilkt.krs.backend

import dev.evilkt.krs.ir.*

internal fun textMember(e:Expr.Library):String {
    val key=e.op.substringAfter("text.")
    return when(key) {
        "stringCompare" -> """let mut diff=0i32;for (x,y) in __p0.encode_utf16().zip(__p1.encode_utf16()){
            if x!=y{diff=x as i32-y as i32;break;}}
            if diff!=0{diff}else{__p0.encode_utf16().count() as i32-__p1.encode_utf16().count() as i32}"""
        "stringEquals" -> "__p0==__p1"
        "capacity" -> "__p0.capacity().min(i32::MAX as usize) as i32"
        "trimToSize" -> "__p0.shrink_to_fit()"
        "ensureCapacity" -> "if __p1>0 {__p0.reserve_exact((__p1 as usize).saturating_sub(__p0.len()));}"
        "setLength" -> """{
            if __p1<0{Err(())}else{
                let mut units=__p0.encode_utf16().collect::<Vec<_>>();units.resize(__p1 as usize,0);
                String::from_utf16(&units).map(|v|{__p0.clear();__p0.push_str(&v)}).map_err(|_|())
            }
        }"""
        "indexOf","lastIndexOf" -> {
            val last=key=="lastIndexOf"
            val from=if(e.args.size==3)"__p2" else if(last)"i32::MAX" else "0i32"
            val direction=if(last)".rev()" else ""
            val comparison=if(last)"<=" else ">="
            """let all=__p0.encode_utf16().collect::<Vec<_>>();
              let pattern=__p1.encode_utf16().collect::<Vec<_>>();
              (0..=all.len())$direction.find(|&i|i as i32 $comparison $from && all[i..].starts_with(&pattern)).map_or(-1,|i|i as i32)"""
        }
        "reverse" -> "{let rev=__p0.chars().rev().collect::<String>();__p0.clear();__p0.push_str(&rev);__p0}"
        "insert","append" -> {
            val insert=key=="insert"
            val i=if(insert)2 else 1
            val item=e.args[i].type
            val piece=when {
                item is Type.Optional -> "__p$i.as_ref().map_or_else(||String::from(\"null\"),|v|v.to_string())"
                item is Type.Array -> "String::from_utf16(__p$i).map_err(|_|())?"
                item is Type.PairOf -> "format!(\"({}, {})\",__p$i.0,__p$i.1)"
                item==Type.Std(Shape.CHAR) -> "char::from_u32(__p$i as u32).ok_or(())?.to_string()"
                item==Type.Std(Shape.FLOAT) || item==Type.Std(Shape.DOUBLE) -> "format!(\"{:?}\",__p$i)"
                item==Type.NULL -> "String::from(\"null\")"
                else -> "__p$i.to_string()"
            }
            val limits=if(!insert && e.args.size==4)
                "let chars=part.encode_utf16().collect::<Vec<_>>();let part=String::from_utf16(chars.get(__p2 as usize..__p3 as usize).ok_or(())?).map_err(|_|())?;" else ""
            val write=if(insert)"""let units=__p0.encode_utf16().collect::<Vec<_>>();
                let prefix=String::from_utf16(units.get(..__p1 as usize).ok_or(())?).map_err(|_|())?;
                __p0.insert_str(prefix.len(),&part);""" else "__p0.push_str(&part);"
            // Keep the borrowed receiver outside the fallible closure.
            "{ (||->Result<(),()>{let part=$piece;$limits $write Ok(())})().map(|_|__p0) }"
        }
        "hexUpper" -> "__p0!=0"
        "hexPart" -> "__p0"
        "hexSeparator" -> "\"\""
        "hexDisplay" -> """format!("HexFormat(\n    upperCase = {},\n    bytes = BytesHexFormat(\n        bytesPerLine = 2147483647,\n        bytesPerGroup = 2147483647,\n        groupSeparator = \"  \",\n        byteSeparator = \"\",\n        bytePrefix = \"\",\n        byteSuffix = \"\"\n    ),\n    number = NumberHexFormat(\n        prefix = \"\",\n        suffix = \"\",\n        removeLeadingZeros = false,\n        minLength = 1\n    )\n)",__p0!=0)"""
        else -> error(key)
    }
}
