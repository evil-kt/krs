package dev.evilkt.krs.backend

import dev.evilkt.krs.ir.*

internal fun emitBinary(e:Expr.Library):String {
    val n=e.op.substringAfter('.')
    val lib="__krs_binary"
    if(n.startsWith("encode") || n.startsWith("decode")){
        val into=n.contains("Into")
        val append=n=="encodeToAppendable"
        val offset=if(into)4 else if(append)3 else 2
        val from="__p$offset"
        val to=if(e.args[offset+1].type==Type.UNIT)"data.len()" else "__p${offset+1} as usize"
        val letters=e.args[1].type !is Type.Array
        val start=if(letters)"let data=__p1.as_bytes().to_vec();" else "let data=__p1.iter().map(|&x|x as u8).collect::<Vec<_>>();"
        val slice="let end=$to;let part=data.get($from as usize..end).ok_or(())?;"
        val value=if(n.startsWith("encode"))"let text=$lib::encode(&part.iter().map(|&x|x as i8).collect::<Vec<_>>(),__p0);"
            else "let result=$lib::decode(part,__p0)?;"
        val result=when {
            n=="encode"->"Ok(text)"
            append->"__p2.push_str(&text);Ok(())"
            else->(if(n.startsWith("encode"))"let result=text.bytes().map(|x|x as i8).collect::<Vec<_>>();" else "")+
                if(into)"$lib::copy(&result,__p2,__p3)" else "Ok(result)"
        }
        return "{ (||->Result<_,()>{$start $slice $value $result})()"+(if(append)".map(|_|__p2)" else "")+" }"
    }
    if(n.startsWith("parse")){
        val mode=if(n.startsWith("parseHexDash"))1 else if(n.startsWith("parseHex"))2 else 0
        return "$lib::parse_uuid(__p0,$mode)"+if(n.endsWith("OrNull"))"" else ".ok_or(())"
    }
    return when(n){
        "withPadding"->"(__p0&3)|((__p1 as u8)<<2)"
        "fromLongs","fromULongs"->"((__p0 as u128)<<64)|(__p1 as u64 as u128)"
        "fromByteArray","fromUByteArray"->"if __p0.len()==16{Ok(__p0.iter().fold(0u128,|v,&b|(v<<8)|(b as u8 as u128)))}else{Err(())}"
        "random","generateV4"->"$lib::generate(4,None)"
        "generateV7"->"$lib::generate(7,None)"
        "generateV7NonMonotonicAt"->"$lib::generate(7,Some(__p0.0*1000+(__p0.1 as i64/1000000)))"
        "order"->"|a:u128,b:u128|a.cmp(&b) as i32"
        "compareTo"->"__p0.cmp(&__p1) as i32"
        "equals"->"__p0==__p1"
        "hashCode"->"let x=(__p0>>64)as u64^(__p0 as u64);(x^(x>>32)) as i32"
        "toString","toHexDashString"->"$lib::uuid_text(__p0)"
        "toHexString"->"format!(\"{:032x}\",__p0)"
        "toByteArray"->"__p0.to_be_bytes().map(|b|b as i8).to_vec()"
        "toUByteArray"->"__p0.to_be_bytes().to_vec()"
        "toLongs"->"__p1((__p0>>64) as i64,__p0 as i64)"
        "toULongs"->"__p1((__p0>>64) as u64,__p0 as u64)"
        else->error(n)
    }
}
