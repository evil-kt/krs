package dev.evilkt.krs.backend

import dev.evilkt.krs.ir.*

internal fun memberOperation(e:Expr.Library,target:String):String {
    val op=e.op.removePrefix("member.")
    if(op.startsWith("random."))return randomMember(e,target)
    if(op.startsWith("text."))return textMember(e)
    if(op=="emptyRange")return "(1,0)"
    val a=e.args[0].type
    if(op=="repeatIterator")return "std::iter::repeat(__p0).peekable()"
    val b=e.args.getOrNull(1)?.type
    if(op.startsWith("field"))return "__p0."+op.last()
    if(op=="tupleCopy")return e.args.indices.drop(1).joinToString(",","(",")"){"__p$it"}
    if(op.startsWith("dataCopy.")){
        val mask=op.substringAfter('.')
        var next=1
        return mask.indices.joinToString(",","(",")") { i->if(mask[i]=='0')"__p0.$i" else "__p${next++}" }
    }
    if(op=="dataEquals")return "__p0==__p1"
    if(op=="projectionHash")return """__p0.0.unwrap_or(-1i32).wrapping_mul(31).wrapping_add(
        __p0.1.map_or(0,|s|s.encode_utf16().fold(0i32,|h,c|h.wrapping_mul(31).wrapping_add(c as i32))))"""
    if(op=="indexedText")return "format!(\"IndexedValue(index={}, value={})\",__p0.0,__p0.1)"
    if(op=="tupleHash"){
        val fields=if(a is Type.PairOf)listOf(a.first,a.second) else (a as Type.Std).args
        return fields.mapIndexed{i,t-> when(t){
            Type.TEXT->"__p0.$i.encode_utf16().fold(0i32,|h,c|h.wrapping_mul(31).wrapping_add(c as i32))"
            Type.Std(Shape.DURATION)->"""{
                let ns=__p0.$i;
                let raw=match ns {
                    i64::MAX=>i64::MAX,i64::MIN=>-i64::MAX+2,
                    x if x.unsigned_abs()<=4_611_686_018_426_999_999=>x*2,
                    x=>x/1_000_000*2+1
                };
                (raw^(raw>>32)) as i32
            }"""
            else->"__p0.$i"
        }}.reduce { hash,v->"($hash).wrapping_mul(31).wrapping_add($v)" }
    }
    if(op=="version"){
        val patch=if(e.args.size==3)"__p2" else "0i32"
        return "if [__p0,__p1,$patch].iter().all(|&x| (0..=255).contains(&x)){Ok((__p0<<16)|(__p1<<8)|$patch)}else{Err(())}"
    }
    if(op.startsWith("version."))return when(op.substringAfter('.')){
        "major"->"__p0>>16"; "minor"->"(__p0>>8)&255"; "patch"->"__p0&255"
        "hashCode"->"__p0"; "compareTo"->"__p0-__p1";"equals"->"__p0==__p1"
        "isAtLeast" -> "(__p0>>16,(__p0>>8)&255,__p0&255)>=(__p1,__p2,"+(if(e.args.size==4)"__p3" else "0i32")+")"
        else -> "format!(\"{}.{}.{}\",__p0>>16,(__p0>>8)&255,__p0&255)"
    }
    if(op=="progression"){
        val ty=target.substringAfter('(').substringBefore(',')
        val min=if(e.args[2].type==Type.LONG)"i64::MIN" else "i32::MIN"
        return """{
          let first=__p0 as i128;let last=__p1 as i128;let step=__p2 as i128;
          if step==0 || __p2==$min { Err(()) }
          else { let distance=last-first;
              let adjusted=if distance.signum()==step.signum(){last-distance%step}else{last};
              Ok((__p0,adjusted as $ty,step as i64)) }
        }"""
    }
    if(a is Type.Std && a.shape in setOf(Shape.RANGE,Shape.OPEN_RANGE,Shape.REVERSED))
        return rangeOperation(a,op,target)
    if(op.startsWith("atomic."))return emitAtomic(e,op.substringAfter('.'))
    if(op.startsWith("cursor."))return when(op.substringAfter('.')){
        "next" -> "if __p0.1<__p0.0.len(){let value=__p0.0[__p0.1];__p0.2=Some(__p0.1);__p0.1+=1;Ok(value)}else{Err(())}"
        "previous" -> "if __p0.1>0{__p0.1-=1;__p0.2=Some(__p0.1);Ok(__p0.0[__p0.1])}else{Err(())}"
        "remove" -> "if let Some(i)=__p0.2.take(){__p0.0.remove(i);if i<__p0.1{__p0.1-=1;}Ok(())}else{Err(())}"
        "add" -> "__p0.0.insert(__p0.1,__p1);__p0.1+=1;__p0.2=None;"
        "set" -> "if let Some(i)=__p0.2{__p0.0[i]=__p1;Ok(())}else{Err(())}"
        "hasNext" -> "__p0.1<__p0.0.len()"
        "hasPrevious" -> "__p0.1>0"
        "nextIndex" -> "__p0.1 as i32"
        else -> "__p0.1 as i32-1"
    }
    val floating=when{
        a==Type.Std(Shape.DOUBLE)||b==Type.Std(Shape.DOUBLE)->"f64"
        a==Type.Std(Shape.FLOAT)||b==Type.Std(Shape.FLOAT)->"f32"
        else->null
    }
    return when(op){
        "byteHash" -> "__p0.iter().fold(1i32,|h,&x|h.wrapping_mul(31).wrapping_add(x as i32))"
        "ctxMinus"->"__p0"
        "ctxEmpty"->"<$target>::None"
        "ctxFold"->"__p1"
        "ctxHash"->"0i32"
        "randomAccess"->"true"
        "ctxText"->"String::from(\"EmptyCoroutineContext\")"
        "enumHash" -> "__p0 as i32"
        "enumCompare" -> "__p0-__p1"
        "equalList"->"__p0==__p1"
        "equalSet","equalMap"->"__p0.len()==__p1.len() && __p0.iter().all(|x|__p1.contains(x))"
        "hashList"->"__p0.iter().fold(1i32,|h,&x|h.wrapping_mul(31).wrapping_add(x as i32))"
        "hashSet"->"__p0.iter().fold(0i32,|h,&x|h.wrapping_add(x as i32))"
        "hashMap"->"__p0.iter().fold(0i32,|h,&(a,b)|h.wrapping_add(a^b))"
        "showList","showSet"->"format!(\"{:?}\",__p0)"
        "showMap"->"""format!("{{{}}}",__p0.iter().map(|(k,v)|format!("{}={}",k,v)).collect::<Vec<_>>().join(", "))"""
        "compare" -> when {
            a==Type.BOOL->"__p0.cmp(&__p1) as i32"
            floating==null->"(__p0 as i128).cmp(&(__p1 as i128)) as i32"
            else->"""let a=__p0 as $floating;let b=__p1 as $floating;
                if a.is_nan() || b.is_nan(){a.is_nan().cmp(&b.is_nan()) as i32}else{a.total_cmp(&b) as i32}"""
        }
        "equals" -> when {
            a!=b->"false"
            floating!=null->"__p0.to_bits()==__p1.to_bits() || (__p0.is_nan() && __p1.is_nan())"
            else->"__p0==__p1"
        }
        "inc","dec" -> if (floating!=null) "__p0 ${if(op=="inc")"+" else "-"} 1.0"
            else "__p0.wrapping_${if(op=="inc")"add" else "sub"}(1)"
        "unaryPlus"->"__p0 as $target"
        "unaryMinus"->if(floating!=null)"-__p0" else "(__p0 as $target).wrapping_neg()"
        "inv","not"->"!__p0"
        "rangeTo","rangeUntil" -> {
            val ty=target.substringAfter('(').substringBefore(',')
            if(op=="rangeTo")"(__p0 as $ty,__p1 as $ty)"
            else "{let end=__p1 as $ty;if end==$ty::MIN{(1$ty,0$ty)}else{(__p0 as $ty,end-1)}}"
        }
        "mod","floorDiv"->{
            val kind=if(op=="mod")"rem" else "div"
            "(__p0 as u64).checked_$kind(__p1 as u64).map(|x|x as $target).ok_or(())"
        }
        "narrowFloat"->"__p0 as i32 as $target"
        "formatScalar"->when {
            a==Type.Std(Shape.CHAR)->"char::from_u32(__p0 as u32).unwrap_or(char::REPLACEMENT_CHARACTER).to_string()"
            floating!=null->"if __p0.is_infinite(){if __p0.is_sign_negative(){String::from(\"-Infinity\")}else{String::from(\"Infinity\")}}else{format!(\"{:?}\",__p0)}"
            else ->"__p0.to_string()"
        }
        "containsAll"->"__p1.iter().all(|x|__p0.contains(x))"
        "sameAny"->if (a==b)"std::ptr::eq(&**__p0,&**__p1)" else "false"
        "hashAny"->"std::ptr::from_ref(&**__p0) as usize as i32"
        "textAny"->"format!(\"java.lang.Object@{:x}\",std::ptr::from_ref(&**__p0) as usize as u32)"
        "tupleText" -> if(a is Type.PairOf)"format!(\"({}, {})\",__p0.0,__p0.1)" else "format!(\"({}, {}, {})\",__p0.0,__p0.1,__p0.2)"
        "containsValue"->"__p0.iter().any(|(_,v)|*v==__p1)"
        "putAll"->"for &(k,v) in __p1 {if let Some(p)=__p0.iter_mut().find(|x|x.0==k){p.1=v}else{__p0.push((k,v))}}"
        "size"->"__p0.len() as i32"
        "clear"->"__p0.clear()"
        "copy"->"__p0.to_vec()"
        "distinctCopy"->"let mut out=Vec::new();for &x in __p0{if !out.contains(&x){out.push(x)}}out"
        "allocate"->"if __p0<0 "+(if(e.args.size==2)"|| !(__p1>0.0)" else "")+"{Err(())}else{Ok(Vec::with_capacity(__p0 as usize))}"
        "trim"->"__p0.shrink_to_fit()"
        "reserve"->"if __p1>0{__p0.reserve((__p1 as usize).saturating_sub(__p0.len()));}"
        "get"->"__p0.get(__p1 as usize).copied().ok_or(())"
        "set"->"__p0.get_mut(__p1 as usize).map(|item|std::mem::replace(item,__p2)).ok_or(())"
        "insert"->"if __p1<0||__p1 as usize>__p0.len(){Err(())}else{__p0.insert(__p1 as usize,__p2);Ok(())}"
        "splice"->"if __p1<0||__p1 as usize>__p0.len(){Err(())}else{__p0.splice(__p1 as usize..__p1 as usize,__p2.iter().copied());Ok(!__p2.is_empty())}"
        "addAll"->"__p0.extend_from_slice(__p1);!__p1.is_empty()"
        "insertAll"->"let before=__p0.len();for &x in __p1 {if !__p0.contains(&x){__p0.push(x)}}__p0.len()!=before"
        "removeValue"->"if let Some(i)=__p0.iter().position(|v|*v==__p1){__p0.remove(i);true}else{false}"
        "removeAll","retainAll"->"let size=__p0.len();__p0.retain(|x|${if(op=="removeAll")"!" else ""}__p1.contains(x));__p0.len()!=size"
        "addFirst"->"__p0.insert(0,__p1)"
        "addLast"->"__p0.push(__p1)"
        "removeFirst"->"if __p0.is_empty(){Err(())}else{Ok(__p0.remove(0))}"
        "removeFirstOrNull"->"if __p0.is_empty(){None}else{Some(__p0.remove(0))}"
        "removeLast"->"__p0.pop().ok_or(())"
        "removeLastOrNull"->"__p0.pop()"
        "listIterator"->if(e.args.size==1)"Ok::<_,()>((__p0,0usize,None::<usize>))"
            else "(__p1>=0&&__p1 as usize<=__p0.len()).then_some((__p0,__p1 as usize,None::<usize>)).ok_or(())"
        "slice"->"__p0.get(__p1 as usize..__p2 as usize).ok_or(())"
        "drain"->"""if 0<=__p1 && __p1<=__p2 && __p2 as usize<=__p0.len(){
            drop(__p0.drain(__p1 as usize..__p2 as usize)); Ok(()) }else{ Err(()) }"""
        "atomicSize","atomicItems"-> {
            val atomic=target.substringAfter('<').dropLast(1)
            if(op=="atomicSize") "usize::try_from(__p0).map(|n|(0..n).map(|_|$atomic::new(0)).collect::<$target>())"
            else "__p0.iter().copied().map($atomic::new).collect::<$target>()"
        }
        "atomicText"->{
            val cell=a as Type.Std
            val format=if(cell.shape==Shape.ENUM_ATOMIC || cell.shape==Shape.ENUM_ATOMIC_ARRAY)
              """if x<0{String::from("null")}else{["NANOSECONDS","MICROSECONDS","MILLISECONDS","SECONDS","MINUTES","HOURS","DAYS"][x as usize].to_owned()}"""
              else "x.to_string()"
            if(cell.shape==Shape.ATOMIC_ARRAY || cell.shape==Shape.ENUM_ATOMIC_ARRAY)
                "format!(\"[{}]\",__p0.iter().map(|v|{let x=v.load(std::sync::atomic::Ordering::SeqCst);$format}).collect::<Vec<_>>().join(\", \"))"
            else "let x=__p0.load(std::sync::atomic::Ordering::SeqCst);$format"
        }
        else->error("Unknown member operation $op")
    }
}

private fun rangeOperation(range:Type.Std,op:String,target:String):String {
    val item=range.args.firstOrNull() ?: Type.INT
    val step=range.shape==Shape.REVERSED
    fun empty(v:String)=if(step)"(($v.2>0 && $v.0>$v.1)||($v.2<0 && $v.0<$v.1))"
        else if(range.shape==Shape.OPEN_RANGE)"!($v.0<$v.1)" else "!($v.0<=$v.1)"
    fun display(v:String)=if(item==Type.Std(Shape.CHAR) || item==Type.Std(Shape.CODE_POINT))"char::from_u32($v as u32).unwrap_or(char::REPLACEMENT_CHARACTER)" else v
    fun hash(v:String)=if(item==Type.LONG || item==Type.Std(Shape.ULONG))
        "(($v as u64 ^ ($v as u64 >> 32)) as i32)" else "($v as i32)"
    val stride=if(step)"__p0.2" else "1i64"
    val first=display("__p0.0")
    val last=display("__p0.1")
    return when(op){
        "rangeStart"->"__p0.0"
        "rangeEnd"->"__p0.1"
        "exclusive"->"__p0.1.checked_add(1).ok_or(())"
        "openRange"->"__p0.1.checked_add(1).map(|v|(__p0.0,v)).ok_or(())"
        "stride"->"__p0.2 as $target"
        "rangeEmpty"->empty("__p0")
        "rangeEqual"->"__p0==__p1 || (${empty("__p0")} && ${empty("__p1")})"
        "rangeHash"->"if ${empty("__p0")} {-1i32}else{31i32.wrapping_mul(${hash("__p0.0")}).wrapping_add(${hash("__p0.1")}).wrapping_mul(31).wrapping_add(${hash(stride)})}"
        "rangeString"->if(step)"""if __p0.2>0{format!("{}..{} step {}",$first,$last,__p0.2)}
            else{format!("{} downTo {} step {}",$first,$last,-__p0.2)}""" else """format!("{}..{}",$first,$last)"""
        "lessOrEqual"->"__p1<=__p2"
        "openContains"->"__p0.0<=__p1 && __p1<__p0.1"
        else->error(op)
    }
}

private fun emitAtomic(e:Expr.Library,op:String):String {
    val array=(e.args.first().type as Type.Std).shape in listOf(Shape.ATOMIC_ARRAY,Shape.ENUM_ATOMIC_ARRAY)
    val index=if(array)2 else 1
    val a="__p$index";val b="__p${index+1}"
    val call=when(op){
        "load"->"cell.load(SeqCst)"
        "store"->"cell.store($a,SeqCst)"
        "exchange"->"cell.swap($a,SeqCst)"
        "compareAndSet"->"cell.compare_exchange($a,$b,SeqCst,SeqCst).is_ok()"
        "compareAndExchange"->"cell.compare_exchange($a,$b,SeqCst,SeqCst).unwrap_or_else(|old|old)"
        "fetchAndAdd"->"cell.fetch_add($a,SeqCst)"
        "addAndFetch"->"cell.fetch_add($a,SeqCst).wrapping_add($a)"
        else->error(op)
    }
    return if(array)"__p0.get(__p1 as usize).map(|cell|{use std::sync::atomic::Ordering::SeqCst;$call}).ok_or(())"
        else "use std::sync::atomic::Ordering::SeqCst;let cell=__p0;$call"
}
private fun randomMember(e:Expr.Library,target:String):String {
    val count=e.args.size-1
    val n=e.op.substringAfterLast('.')
    val word="__krs_word(__p0)"
    val unit="(((($word>>6) as u64)<<27)+(($word>>5) as u64)) as f64 / 9007199254740992.0"
    val a=if(count==1)"0" else "__p1"
    val b="__p$count"
    return when(n) {
        "nextBits" -> "if (0..=32).contains(&__p1){Ok($word.checked_shr(32-__p1 as u32).unwrap_or(0) as i32)}else{Err(())}"
        "nextBoolean" -> "$word>>31!=0"
        "nextFloat" -> "($word>>8) as f32/16777216.0"
        "nextDouble" -> if(count==0)unit else """{
            let lo=$a as f64;let hi=$b;
            if lo<hi{let f=$unit;let span=hi-lo;
                let v=if span.is_infinite() && lo.is_finite() && hi.is_finite(){
                  let x=f*(hi/2.0-lo/2.0);lo+x+x
                }else{lo+f*span};
                Ok(if v>=hi{hi.next_down()}else{v})
            }else{Err(())}
        }"""
        "nextBytes" -> {
            val start=if(count==3)"__p2" else "0i32"
            val end=if(count==3 && e.args.last().type!=Type.UNIT)"__p3" else "buf.len() as i32"
            val dest=e.args[1].type is Type.Array
            val setup=if(dest)"let mut buf=__p1;" else "let mut buf=vec![0i8;__p1.max(0) as usize];"
            val body="""let dst=&mut buf[lo as usize..hi as usize];
                let mut words=dst.chunks_exact_mut(4);
                for w in &mut words{w.copy_from_slice(&$word.to_le_bytes().map(|x|x as i8));}
                let tail=words.into_remainder();
                let x=$word.checked_shr(32-tail.len() as u32*8).unwrap_or(0);
                tail.copy_from_slice(&x.to_le_bytes().map(|v|v as i8)[..tail.len()]);"""
            val check=if(dest)"lo>=0 && lo<=hi && hi as usize<=buf.len()" else "__p1>=0"
            "{$setup let lo=$start;let hi=$end;"+(if(e.fault==null)"$body buf" else "if $check {$body Ok(buf)}else{Err(())}")+"}"
        }
        else -> if(count==0) {
            if(n=="nextInt")"$word as i32" else "(($word as i64)<<32).wrapping_add($word as i32 as i64)"
        } else """{let lo=$a as i128;let hi=$b as i128;
          if hi<=lo{Err(())}else{Ok((lo+__krs_draw_range(__p0,(hi-lo) as u128,${n=="nextLong"}) as i128) as $target)}}"""
    }
}
internal fun reflectionMember(e:Expr.Library):String {
    fun wrap(i:Int)=when(e.args[i].type){Type.NULL->"None";is Type.Optional->"__p$i";else->"Some(__p$i)"}
    return when(val op=e.op.substringAfter('.')){
        "STAR" -> "(None::<i32>,None::<&'static str>)"
        "projection" -> "(${wrap(0)},${wrap(1)})"
        "projectionCopy" -> "(${wrap(1)},${wrap(2)})"
        "invariant","contravariant","covariant" -> "(Some(${listOf("invariant","contravariant","covariant").indexOf(op)}i32),Some(__p0))"
        "projectionType" -> "__p0.1"
        "variance" -> "__p0.0"
        "projectionText" -> """match *__p0 { (Some(v),Some(t))=>format!("{}{}",if v==1{"in "}else if v==2{"out "}else{""},t),_=>String::from("*") }"""
        "parameter" -> "(__p0,__p1,__p2,__p3)"
        "paramname" -> "__p0.0"
        "paramvariance" -> "__p0.1"
        "paramisReified" -> "__p0.2"
        "paramupperBounds" -> "__p0.3.to_vec()"
        "classifier" -> "Some(__p0.trim_end_matches('?'))"
        "arguments" -> "Vec::<(Option<i32>,Option<&'static str>)>::new()"
        "classHash" -> "__p0.encode_utf16().fold(0i32,|h,c|h.wrapping_mul(31).wrapping_add(c as i32))"
        "classEquals" -> "*__p0==__p1"
        "same" -> "__p0==Some(__p1)"
        "yes" -> "true"
        "no" -> "false"
        else -> error(op)
    }
}
