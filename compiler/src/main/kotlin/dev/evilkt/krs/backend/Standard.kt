package dev.evilkt.krs.backend

import dev.evilkt.krs.ir.*

internal fun standardType(t: Type.Std, types: List<String>): String = when (t.shape) {
    Shape.CHAR -> "u16"
    Shape.CODE_POINT, Shape.CATEGORY, Shape.TIME_UNIT -> "i32"
    Shape.POINT_CURSOR -> "__KrsPoints"
    Shape.ENUM_ATOMIC -> "std::sync::atomic::AtomicI32"
    Shape.ENUM_ATOMIC_ARRAY -> "Vec<std::sync::atomic::AtomicI32>"
    Shape.SUSPENDED -> "&'static u8"
    Shape.DEPRECATION,Shape.LAZY_MODE,Shape.RETENTION,Shape.TARGET,Shape.INVOCATION,
    Shape.VARIANCE,Shape.REGEX_OPTION,Shape.VERSION -> "i32"
    Shape.IDENTITY -> "Box<u8>"
    Shape.EXCEPTION_OBJECT -> "__KrsException"
    Shape.REGEX -> "__KrsPattern"
    Shape.MATCH -> "__KrsMatch"
    Shape.DEFAULT_MAP -> "_"
    Shape.HEX_FORMAT -> "u8"
    Shape.DURATION -> "i64"
    Shape.INSTANT -> "(i64,i32)"
    Shape.PARAMETER -> "T"
    Shape.FILE -> "std::fs::File"
    Shape.CONTEXT, Shape.MONOTONIC -> "std::marker::PhantomData<()>"
    Shape.TIMER -> "std::time::Instant"
    Shape.MARK -> "i128"
    Shape.TEST_TIME, Shape.TEST_MARK -> "i64"
    Shape.UUID -> "u128"
    Shape.ANNOTATION -> "(&'static str,("+types.joinToString("") { "$it," }+"))"
    Shape.PROP_KEY -> "&'static str"
    Shape.CTX_KEY -> "i32"
    Shape.CTX_ELEMENT -> "()"
    Shape.INTERCEPTOR -> "Box<u8>"
    Shape.OPT_IN_LEVEL -> "i32"
    Shape.DELEGATE -> "Option<i32>"
    Shape.OBSERVE,Shape.VETO,Shape.READ_ONLY,Shape.PROVIDER -> "_"
    Shape.BASE64,Shape.PADDING -> "u8"
    Shape.CLOCK -> "(std::time::Instant,(i64,i32))"
    Shape.SYNC_BLOCK, Shape.COMPLETION, Shape.DEEP_FUNCTION -> "_"
    Shape.CANCEL_ERROR -> "Option<&'static str>"
    Shape.LOCAL_LAZY -> "_"
    Shape.KCLASS,Shape.KTYPE -> "&'static str"
    Shape.PROJECTION -> "(Option<i32>,Option<&'static str>)"
    Shape.TYPE_PARAMETER->"(&'static str,i32,bool,Vec<&'static str>)"
    Shape.TRIPLE -> "(${types.joinToString()})"
    Shape.BYTE -> "i8"
    Shape.SHORT -> "i16"
    Shape.FLOAT -> "f32"
    Shape.UBYTE -> "u8"
    Shape.USHORT -> "u16"
    Shape.UINT -> "u32"
    Shape.ULONG -> "u64"
    Shape.DOUBLE -> "f64"
    Shape.BUILDER, Shape.TEXT -> "String"
    Shape.RANDOM -> "[u32; 6]"
    Shape.ATOMIC, Shape.ATOMIC_ARRAY -> {
        val cell = "std::sync::atomic::Atomic" + if (types.single()=="bool") "Bool" else types.single().uppercase()
        if (t.shape == Shape.ATOMIC) cell else "Vec<$cell>"
    }
    Shape.RANGE, Shape.OPEN_RANGE -> (types.firstOrNull() ?: "i32").let { "($it,$it)" }
    Shape.REVERSED -> (types.firstOrNull() ?: "i32").let { "($it,$it,i64)" }
    Shape.MAP -> "Vec<(${types.joinToString()})>"
    Shape.SET -> "Vec<${types.single()}>"
    Shape.RESULT -> "Result<${types.single()},__KrsFault>"
    Shape.NATIVE_RESULT -> "Result<${types.joinToString()}>"
    Shape.BOX -> "Box<${types.single()}>"
    Shape.HASH_MAP -> "std::collections::HashMap<${types.joinToString()}>"
    Shape.SEQUENCE, Shape.ITERATOR, Shape.GROUPING -> "_"
    Shape.LIST_CURSOR -> "(Vec<${types.single()}>,usize,Option<usize>)"
}

/** The emitter binds the arguments once, left to right, using the modes checked by Flow. */
internal fun standardOperation(e: Expr.Library, target: String, records: List<Record>): String {
    if(e.op.startsWith("delegate."))return when(e.op.substringAfter('.')){
        "track" -> "(Some(__p0),__p1)"
        "action" -> "__p0"
        "value" -> "Some(__p0)"
        "read" -> "__p0(None::<()>,__p1)"
        "unset" -> "None::<i32>"
        "get" -> if(e.args[0].type==Type.Std(Shape.DELEGATE))"(*__p0).ok_or(())" else "__p0.0.ok_or(())"
        "set" -> "*__p0=Some(__p2)"
        "observe" -> "let prior=__p0.0.replace(__p2).expect(\"initialized\");(__p0.1)(__p1,prior,__p2)"
        "veto" -> "if (__p0.1)(__p1,__p0.0.expect(\"initialized\"),__p2){__p0.0=Some(__p2);}"
        "show" -> "format!(\"ObservableProperty(value={})\",__p0.unwrap())"
        "key" -> "__p1(__p2)"
        else -> error(e.op)
    }
    if(e.op=="annotation")return "(__p0,("+e.args.indices.drop(1).joinToString(""){"__p$it,"}+"))"
    if(e.op=="annClass")return "__p0.0"
    if(e.op.startsWith("annField."))return "__p0.1."+e.op.substringAfter('.')
    if(e.op.startsWith("annRef."))return "&__p0.1."+e.op.substringAfter('.')
    if(e.op.startsWith("reflect."))return reflectionMember(e)
    if(e.op.startsWith("time."))return emitTime(e,target)
    if(e.op.startsWith("binary."))return emitBinary(e)
    if(e.op.startsWith("enum."))return stockEnumOperation(e)
    if(e.op.startsWith("point."))return pointOperation(e)
    if(e.op.startsWith("member."))return memberOperation(e,target)
    if (e.op.startsWith("cmp.")) return comparison(e)
    if (e.op.startsWith("stream.")) return emitStream(e,target)
    if (e.op.startsWith("atomicEnum.")) {
        val indexed=e.args.size==3
        val update=if(indexed)"__p2" else "__p1"
        val value=when(e.op.substringAfter('.')){
            "update"->"()";"fetchAndUpdate"->"prev";else->"next"
        }
        val run="""use std::sync::atomic::Ordering::SeqCst;
            let mut prev=cell.load(SeqCst);
            loop { let next=$update(prev);
                match cell.compare_exchange(prev,next,SeqCst,SeqCst){
                    Ok(_)=>break $value, Err(actual)=>prev=actual
                }
            }"""
        return if (indexed)"__p0.get(__p1 as usize).map(|cell|{$run}).ok_or(())"
            else "{let cell=__p0;$run}"
    }
    val first = e.args.firstOrNull()?.type
    val shape = (first as? Type.Std)?.shape
    val map = shape == Shape.MAP
    val lazy = shape == Shape.SEQUENCE
    val elem = (first as? Type.Array)?.element
    val iter = when {
        lazy -> "__p0"
        elem?.copyable == false -> "__p0.iter()"
        else -> "__p0.iter().copied()"
    }
    fun finish(stream: String) = if (e.type.ephemeral) stream else "$stream.collect::<Vec<_>>()"
    val parameters = e.args.indices.joinToString { "__p$it" }
    fun display(i: Int) = if (e.args[i].type == Type.Std(Shape.CHAR))
        "char::from_u32(__p$i as u32).expect(\"unpaired surrogate\")" else "__p$i"
    val key = if (map) "x.0" else "*x"
    val keyType = if (map || shape == Shape.SET) first.args.first() else elem
    fun equal(k: Type?, a: String, b: String) = if (k == Type.Std(Shape.DOUBLE))
        "($a).to_bits() == ($b).to_bits() || (($a).is_nan() && ($b).is_nan())" else "$a == $b"
    val eq = equal(keyType,key,"__p1")
    val index = "__p0.iter().position(|x| $eq)"
    val size = if (first==Type.TEXT || first?.ownedText==true) "__p0.encode_utf16().count()" else "__p0.len()"
    if (e.op.startsWith("number.")) {
        val op = e.op.substringAfter('.')
        val floating = target in setOf("f32","f64")
        val a = "(__p0 as $target)"
        val b = "(__p1 as $target)"
        return when (op) {
            "and" -> "$a & $b"
            "or" -> "$a | $b"
            "xor" -> "$a ^ $b"
            "shl" -> "$a.wrapping_shl(__p1 as u32)"
            "shr" -> "$a.wrapping_shr(__p1 as u32)"
            "ushr" -> "(__p0 as u${target.drop(1)}).wrapping_shr(__p1 as u32) as $target"
            else -> if (floating) "$a ${mapOf("plus" to "+","minus" to "-","times" to "*","div" to "/","rem" to "%").getValue(op)} $b"
              else "$a.wrapping_${mapOf("plus" to "add","minus" to "sub","times" to "mul","div" to "div","rem" to "rem").getValue(op)}($b)"
        }
    }
    return when (e.op) {
        "seed" -> "__krs_seed(__p0 as i64)"
        "randomDefault" -> "{ use std::hash::BuildHasher; __krs_seed(std::collections::hash_map::RandomState::new().hash_one(()) as i64) }"
        "compare" -> "__p0.cmp(&__p1) as i32"
        "mapCapacity" -> "if __p0 < 0 {__p0} else if __p0 < 3 {__p0+1} else {(__p0 as f32/0.75+1.0) as i32}"
        "checkSize" -> "if __p0<0 { Err(()) } else { Ok(__p0) }"
        "zip" -> if (e.args.size==2) "$iter.zip(__p1.iter().copied()).collect::<Vec<_>>()"
            else "$iter.zip(__p1.iter().copied()).map(|(a,b)|__p2(a,b)).collect::<Vec<_>>()"
        "filterTo","filterNotTo","filterIndexedTo","mapTo","mapIndexedTo","flatMapTo","flatMapIndexedTo" -> {
            val call = if ("Indexed" in e.op) "__p2(i as i32,e)" else "__p2(e)"
            val operation = when {
                e.op.startsWith("filter") -> "if ${if(e.op=="filterNotTo") "!" else ""}$call { __p1.push(e); }"
                e.op.startsWith("flat") -> "__p1.extend($call);"
                else -> "__p1.push($call);"
            }
            "for (i,e) in $iter.enumerate() { $operation } __p1"
        }
        "runningFold","runningFoldIndexed" -> {
            val index = if (e.op.endsWith("Indexed")) "i as i32," else ""
            "let mut out=vec![__p1]; for (i,e) in $iter.enumerate(){__p1=__p2(${index}__p1,e);out.push(__p1);} out"
        }
        "forEachIndexed" -> "$iter.enumerate().for_each(|(i,x)|__p1(i as i32,x))"
        "allocate" -> if (e.args.isEmpty()) "Vec::new()" else "Vec::with_capacity(__p0 as usize)"
        "atomic" -> "$target::new(__p0)"
        "atomicLoad" -> "__p0.load(std::sync::atomic::Ordering::SeqCst)"
        "emptyAtomicArray","initAtomicArray" -> {
            val init=if(e.op=="emptyAtomicArray")"-1i32" else "__p1(i as i32)"
            "usize::try_from(__p0).map(|size|(0..size).map(|i|std::sync::atomic::AtomicI32::new($init)).collect::<Vec<_>>())"
        }
        "nullableAtomicLoad" -> "__p0.get(__p1 as usize).map(|a|{let n=a.load(std::sync::atomic::Ordering::SeqCst);(n>=0).then_some(n)}).ok_or(())"
        "atomicStore" -> "__p0.store(__p1,std::sync::atomic::Ordering::SeqCst)"
        "atomicLoadAt" -> "__p0.get(__p1 as usize).map(|a|a.load(std::sync::atomic::Ordering::SeqCst)).ok_or(())"
        "atomicStoreAt" -> "__p0.get(__p1 as usize).map(|a|a.store(__p2,std::sync::atomic::Ordering::SeqCst)).ok_or(())"
        "newArray" -> if (e.args.size==1) "vec![Default::default(); usize::try_from(__p0).expect(\"negative array length\")]"
            else "(0..__p0).map(__p1).collect::<Vec<_>>()"
        "indices" -> "(0i32, $size as i32 - 1)"
        "lastIndex" -> "($size as i32 - 1)"
        "until" -> "if __p1 == i32::MIN { (0,-1) } else { (__p0,__p1-1) }"
        "downTo" -> "(__p0,__p1,-1i64)"
        "progression" -> "(__p0.0,__p0.1,1i64)"
        "checkedGet" -> "__p0.get(__p1 as usize).copied().ok_or(())"
        "emptyRange" -> "__p0.0 > __p0.1"
        "reverseRange" -> "(__p0.1,__p0.0,-1i64)"
        "reverseIterator" -> "let (a,b,s)=__p0; std::iter::successors(((s>0 && a<=b)||(s<0 && a>=b)).then_some(a), " +
            "move |&x| (x!=b).then(|| (x as i128 + s as i128) as _)).peekable()"
        "textIterator" -> "__p0.encode_utf16().peekable()"
        "isNaN" -> "__p0.is_nan()"
        "isInfinite" -> "__p0.is_infinite()"
        "isFinite" -> "__p0.is_finite()"
        "maxFloat", "minFloat" -> {
            val cmp = if (e.op == "minFloat") "is_le" else "is_ge"
            "if __p0.is_nan() || (!__p1.is_nan() && __p0.total_cmp(&__p1).$cmp()) { __p0 } else { __p1 }"
        }
        "coerceAtLeast" -> "if __p0 < __p1 {__p1} else {__p0}"
        "coerceAtMost" -> "if __p0 > __p1 {__p1} else {__p0}"
        "indexOf" -> "$index.map_or(-1,|i|i as i32)"
        "lastIndexOf" -> "__p0.iter().rposition(|x| $eq).map_or(-1,|i|i as i32)"
        "lastOrNull" -> if (e.args.size==1) "$iter.last()" else "$iter.rfind(|x| __p1(*x))"
        "singleOrNull" -> "{let mut xs=${if (e.args.size==1) iter else "$iter.filter(|x| __p1(*x))"}; xs.next().filter(|_|xs.next().is_none())}"
        "last" -> "$iter.last().ok_or(())"
        "single" -> "if __p0.len()==1 { Ok(__p0[0]) } else { Err(()) }"
        "copyOf" -> if(e.args.size==1) "__p0.to_vec()" else "{let mut a=__p0.to_vec(); a.resize(usize::try_from(__p1).unwrap(),Default::default());a}"
        "copyOfRange" -> "__p0[__p1 as usize..__p2 as usize].to_vec()"
        "reverse" -> "__p0.reverse()"
        "sort","sortDescending" -> {
            val cmp=if (e.op=="sort") "a.cmp(b)" else "b.cmp(a)"
            "__p0.sort_by(|a,b|$cmp)"
        }
        "reversed" -> "$iter.rev().collect::<Vec<_>>()"
        "toMutableList" -> "__p0.to_vec()"
        "toSet","toMutableSet" -> "{ let mut s = Vec::new(); for x in $iter { if !s.contains(&x) {s.push(x);} } s }"
        "addAll" -> "{ __p0.extend_from_slice(__p1); !__p1.is_empty() }"
        "rangeIterator" -> "(__p0.0..=__p0.1).peekable()"
        "iterator" -> "$iter.peekable()"
        "ownedIterator" -> "__p0.into_iter().peekable()"
        "next" -> "__p0.next().expect(\"next after hasNext\")"
        "hasNext" -> "__p0.peek().is_some()"
        "hash" -> kotlinHash(first!!, "(*__p0)")
        "dataHash","dataText" -> {
            val record = records[(first as Type.Object).id]
            val fields = record.fields.filter { it.parameter!=null }.sortedBy { it.parameter }
            if (e.op=="dataHash") fields.fold("0i32") { h,f ->
                "$h.wrapping_mul(31).wrapping_add(${kotlinHash(f.type,"__p0."+f.rustName)})"
            } else {
                val pattern = fields.joinToString { "${it.name}={}" }
                "format!(\"${record.name}($pattern)\", ${fields.joinToString { "__p0."+it.rustName }})"
            }
        }
        "ordered" -> {
            val entries = (e.type as Type.Std).shape == Shape.MAP
            buildString {
                append("let mut out: $target = Vec::new(); ")
                for (i in e.args.indices) if (entries) {
                    val same = equal(e.type.args.first(),"x.0","__p$i.0")
                    append("if let Some(x) = out.iter_mut().find(|x| $same) { x.1 = __p$i.1; } else { out.push(__p$i); } ")
                } else {
                    val same = equal(e.type.args.first(),"*x","__p$i")
                    append("if !out.iter().any(|x| $same) { out.push(__p$i); } ")
                }
                append("out")
            }
        }
        "size" -> "__p0.len() as i32"
        "isEmpty" -> "__p0.is_empty()"
        "isNotEmpty" -> "!__p0.is_empty()"
        "push" -> "__p0.push(__p1); true"
        "clear" -> "__p0.clear()"
        "removeAt" -> "if (__p1 as usize) < __p0.len() { Ok(__p0.remove(__p1 as usize)) } else { Err(()) }"
        "getOrNull" -> "__p0.get(__p1 as usize).copied()"
        "atRef" -> "__p0.get(__p1 as usize).ok_or(())"
        "contains" -> "$index.is_some()"
        "lookup" -> "$index.map(|i| __p0[i].1)"
        "lookupValue" -> "$index.map(|i| __p0[i].1).ok_or(())"
        "lookupRef" -> "$index.map(|i| &__p0[i].1).ok_or(())"
        "set", "put" -> "let old = if let Some(i) = $index { Some(std::mem::replace(&mut __p0[i].1, __p2)) } " +
            "else { __p0.push((__p1, __p2)); None }; " + if (e.op == "put") "old" else "()"
        "removeKey" -> if (map) "$index.map(|i| __p0.remove(i).1)" else "$index.map(|i| __p0.remove(i)).is_some()"
        "insertKey" -> "if $index.is_some() { false } else { __p0.push(__p1); true }"
        "keys" -> "__p0.iter().map(|x| x.0).collect::<Vec<_>>()"
        "values" -> "__p0.iter().map(|x| x.1).collect::<Vec<_>>()"
        "length" -> "__p0.encode_utf16().count() as i32"
        "charAt" -> "__p0.encode_utf16().nth(__p1 as usize).ok_or(())"
        "substring" -> {
            val end = if (e.args.size == 3) "__p2 as usize" else "units.len()"
            "{ let units = __p0.encode_utf16().collect::<Vec<_>>(); units.get(__p1 as usize..$end).and_then(|s| String::from_utf16(s).ok()).ok_or(()) }"
        }
        "trim" -> "__p0.trim().to_owned()"
        "uppercase" -> "__p0.to_uppercase()"
        "lowercase" -> "__p0.to_lowercase()"
        "parseInt" -> "__p0.parse::<i32>()"
        "parseMaybe" -> "__p0.parse::<i32>().ok()"
        "cast" -> "__p0 as $target"
        "format" -> "format!(\"{}\", ${display(0)})"
        "encode" -> "__p0.as_bytes().iter().map(|b| *b as i8).collect::<Vec<_>>()"
        "decode" -> "String::from_utf8(__p0.iter().map(|b| *b as u8).collect())"
        "concat" -> "format!(\"${"{}".repeat(e.args.size)}\", ${e.args.indices.joinToString { display(it) }})"
        "builder" -> when {
            first == null -> "String::with_capacity(16)"
            first == Type.INT -> "String::with_capacity((*__p0).max(0) as usize)"
            else -> "{let mut s=String::with_capacity(16+__p0.len());s.push_str(__p0);s}"
        }
        "append" -> "{ use std::fmt::Write; write!(__p0, \"{}\", ${display(1)}).unwrap(); __p0 }"
        "textLine","textAppend" -> buildString {
            append("use std::fmt::Write as _;")
            for(i in 1 until e.args.size) {
                val ty=e.args[i].type
                val value="__p$i"
                when {
                    ty==Type.NULL -> append("__p0.push_str(\"null\");")
                    ty is Type.PairOf -> append("let _=write!(__p0,\"({}, {})\",$value.0,$value.1);")
                    ty is Type.Optional -> append("if let Some(item)=&$value {let _=write!(__p0,\"{}\",item);}else{__p0.push_str(\"null\");}")
                    ty==Type.Std(Shape.CHAR) -> append("__p0.push(char::from_u32($value as u32).unwrap_or(char::REPLACEMENT_CHARACTER));")
                    else -> append("let _=write!(__p0,\"{}\",$value);")
                }
            }
            if (e.op=="textLine")append("__p0.push('\\n');")
            append("__p0")
        }
        "textRange" -> """{
           let units=__p1.encode_utf16().collect::<Vec<_>>();
           units.get(__p2 as usize..__p3 as usize).and_then(|s|String::from_utf16(s).ok())
              .map(|text|{__p0.push_str(&text);__p0}).ok_or(())
        }"""
        "textCopy" -> """{
           let units=__p0.encode_utf16().collect::<Vec<_>>();
           units.get(__p3 as usize..__p4 as usize).and_then(|s|__p1.get_mut(__p2 as usize..__p2 as usize+s.len())
              .map(|dst|dst.copy_from_slice(s))).ok_or(())
        }"""
        "replaceHead" -> """{
            let mut chars=__p0.chars();
            match chars.next(){None=>String::new(),Some(ch)=>format!("{}{}",__p1(ch as u16),chars.as_str())}
        }"""
        "caseOrder" -> """|a:&str,b:&str|->i32{
            let fold=|s:&str|s.chars().flat_map(char::to_lowercase).collect::<String>();
            let a=fold(a);let b=fold(b);
            for (x,y) in a.encode_utf16().zip(b.encode_utf16()){if x!=y{return x as i32-y as i32;}}
            a.encode_utf16().count() as i32-b.encode_utf16().count() as i32
        }"""
        "snapshot" -> "__p0.to_string()"
        "range" -> "(__p0, __p1)"
        "rangeContains" -> "(__p0.0..=__p0.1).contains(&__p1)"
        "rangeOptional" -> "__p1.is_some_and(|v|(__p0.0..=__p0.1).contains(&v))"
        "rangeNull" -> "false"
        "rangefirst" -> "__p0.0"
        "rangelast" -> "__p0.1"
        "clamp" -> "if __p1 <= __p2 { Ok(__p0.clamp(__p1,__p2)) } else { Err(()) }"
        "sqrt" -> "__p0.sqrt()"
        "emptyContext" -> "std::marker::PhantomData::<()>"
        "ctx.key","ctx.identity" -> "__p1"
        "ctx.release" -> "drop(__p1)"
        "ctx.resume" -> "__p0(__p1)"
        "newIdentity" -> "Box::new(0u8)"
        "newException" -> if(e.args.size==2)"__KrsException::new(__p0,__p1)"
            else "{let mut item=__KrsException::new(__p0,__p1);item.cause=Some(Box::new(__p2));item}"
        "exceptionCause" -> "__p0.cause.map(|c|*c)"
        "resultFailure" -> "<$target>::Err(__KrsFault{kind:__KrsKind::ARGUMENT,message:__p0.message.unwrap_or(\"\")})"
        "exceptionOrNull" -> "__p0.err().map(|e|__KrsException::new(\"Exception\",Some(e.message)))"
        "resultText" -> "match __p0{Ok(v)=>format!(\"Success({})\",v),Err(e)=>format!(\"Failure({:?}: {})\",e.kind,e.message)}"
        "exceptionMessage" -> "__p0.message"
        "addSuppressed" -> "__p0.suppressed.push(__p1)"
        "suppressed" -> "&__p0.suppressed"
        "traceText" -> "__p0.render()"
        "printTrace" -> "eprint!(\"{}\",__p0.render())"
        "suspendedMarker" -> "&__KRS_SUSPENDED"
        "contextElement" -> "__p0"
        "lateCheck" -> "__p0.is_some()"
        "lateRead" -> "__p0.ok_or(())"
        "sameMarker" -> "std::ptr::eq(__p0,__p1)"
        "timerStart" -> "std::time::Instant::now()"
        "newCompletion" -> "__p1"
        "cancelMessage","cancelError","syncBlock" -> "__p0"
        "completeNow" -> "__p0(Ok::<_,__KrsFault>(__p1))"
        "startSync","createSync","runImmediate","runSync" -> {
            val last=e.args.lastIndex
            val withReceiver=if(e.op=="runSync")last==1 else last==2
            val call=if(withReceiver)"__p0(__p1)" else "__p0()"
            when(e.op) {
                "startSync"->"__p$last(Ok::<_,__KrsFault>($call))"
                "createSync"->"move |v:Result<(),__KrsFault>|__p$last(v.map(|_|$call))"
                else->call
            }
        }
        "makeClock" -> "(std::time::Instant::now(),__p1)"
        "clockNow" -> """{let elapsed=__p0.0.elapsed();let ns=__p0.1.1 as u32+elapsed.subsec_nanos();
            (__p0.1.0+elapsed.as_secs() as i64+(ns/1000000000) as i64,(ns%1000000000) as i32)}"""
        "unitEntries" -> "(0i32..7).collect::<Vec<_>>()"
        "unitFromName" -> """["NANOSECONDS","MICROSECONDS","MILLISECONDS","SECONDS","MINUTES","HOURS","DAYS"]
            .iter().position(|&name|name==__p0).map(|i|i as i32).ok_or(())"""
        "unitName" -> """["NANOSECONDS","MICROSECONDS","MILLISECONDS","SECONDS","MINUTES","HOURS","DAYS"][__p0 as usize]"""
        "newLazy" -> "(None::<i32>,__p0)"
        "initializedLazy" -> "(Some(__p0),||0i32)"
        "forceLazy" -> "*__p0.0.get_or_insert_with(&mut __p0.1)"
        "isInitialized" -> "__p0.0.is_some()"
        "closeCallback" -> "__p0()"
        "elapsed" -> "__p0.elapsed().as_nanos().min(i64::MAX as u128) as i64"
        "newBuilder" -> {
            val storage=if ((e.type as? Type.Std)?.shape==Shape.BUILDER) "String" else "Vec"
            if (e.args.isEmpty()) "$storage::new()" else
                "usize::try_from(__p0).map(|capacity|$storage::with_capacity(capacity))"
        }
        "finishText" -> "__p0"
        "joinTo","joinToString" -> {
            val buf=e.op=="joinTo"
            val s=if (buf) 2 else 1
            val start=if (buf) "let out=__p1;" else "let mut text=String::new();let out=&mut text;"
            val ty=elem ?: (first as Type.Std).args.single()
            val render=when {
                e.args.last().type is Type.Callback -> "out.push_str(&__p${s+5}(item));"
                ty==Type.Std(Shape.CHAR) -> "out.push(char::from_u32(item as u32).unwrap_or(char::REPLACEMENT_CHARACTER));"
                ty in listOf(Type.Std(Shape.FLOAT),Type.Std(Shape.DOUBLE)) -> "let _=write!(out,\"{:?}\",item);"
                else -> "let _=write!(out,\"{}\",item);"
            }
            "use std::fmt::Write as _; $start out.push_str(&__p${s+1}); for (i,item) in $iter.enumerate(){ " +
                "if i>0 {out.push_str(&__p$s);} if __p${s+3}>=0 && i>=__p${s+3} as usize {out.push_str(&__p${s+4});break;} " +
                "$render } out.push_str(&__p${s+2}); " + if(buf) "out" else "text"
        }
        "ownedSequence" -> "__p0.into_iter()"
        "newPoint" -> "(0..=0x10ffff).contains(&__p0).then_some(__p0).ok_or(())"
        "rawScalar","inWholeNanoseconds" -> "__p0"
        "patterncontains","patternmatches" -> "!__p1.spans(__p0,${e.op=="patternmatches"}).is_empty()"
        "patternFull","patternSome" -> "!__p0.spans(__p1,${e.op=="patternFull"}).is_empty()"
        "patternFind" -> "__p0.find_match(__p1,__p2,false,false)"
        "patternEntire" -> "__p0.find_match(__p1,0,true,true)"
        "patternAt" -> "__p0.find_match(__p1,__p2,true,false)"
        "patternHasAt" -> "__p0.find_match(__p1,__p2,true,false).map(|v|v.is_some())"
        "patternAll" -> "__p0.results(__p1,__p2,false,false).map(|v|{let g=__p0.group;v.into_iter().map(move|(s,i)|__KrsMatch::item(g,s,i))})"
        "patternSource" -> "__p0.source"
        "patternOptions" -> {
            val names=enumNames.getValue(Shape.REGEX_OPTION)
            val ignore=names.indexOf("IGNORE_CASE")
            val literal=names.indexOf("LITERAL")
            "let mut out=vec![]; if __p0.fold_case{out.push($ignore);}if __p0.literal{out.push($literal);}out"
        }
        "patternescape" -> "__krs_escape(__p0,false)"
        "patternescapeReplacement" -> "__krs_escape(__p0,true)"
        "matchText" -> "__p0.value.to_owned()"
        "matchRange" -> "__p0.range"
        "matchNext" -> "__p0.next_match()"
        "matchGroups" -> "__p0"
        "matchCount" -> "if __p0.group.is_some(){2i32}else{1i32}"
        "matchValues" -> "vec![__p0.value.to_owned();if __p0.group.is_some(){2}else{1}]"
        "matchDestructured" -> "vec![__p0.value.to_owned();if __p0.group.is_some(){1}else{0}]"
        "matchIndex" -> "if __p1==0 || __p1==1&&__p0.group.is_some(){Ok(Some(__p0.group_item()))}else{Err(())}"
        "matchName" -> "if __p0.group==Some(__p1){Ok(Some(__p0.group_item()))}else{Err(())}"
        "patternreplace","patternreplaceFirst" -> "__p1.replace(__p0,${e.op=="patternreplaceFirst"},|_|__p2.to_owned())"
        "patternTransform" -> "__p1.replace(__p0,false,|s|__p2(__KrsMatch::item(__p1.group,s.to_owned(),0)).to_owned())"
        "patternsplit" -> "__p1.parts(__p0,__p2)"
        "patternsplitToSequence" -> "__p1.parts(__p0,__p2).map(|v|v.into_iter())"
        "inWholeMicroseconds" -> "__p0 / 1000i64"
        "inWholeMilliseconds" -> "__p0 / 1000000i64"
        "inWholeSeconds" -> "__p0 / 1000000000i64"
        "inWholeMinutes" -> "__p0 / 60000000000i64"
        "inWholeHours" -> "__p0 / 3600000000000i64"
        "inWholeDays" -> "__p0 / 86400000000000i64"
        "distantPast" -> "(-3217862419201i64,999999999i32)"
        "distantFuture" -> "(3093527980800i64,0i32)"
        "pointSize" -> "if __p0>65535 {2i32}else{1i32}"
        "pointBasic" -> "__p0<=65535"
        "pointIterator","pointSequence" -> {
            val data=if (first is Type.Array)"__p0" else "__p0.encode_utf16().collect::<Vec<_>>()"
            val bounds=when(e.args.size){
                1 -> "0,0,end"
                2 -> "__p1,0,end"
                3 -> "__p1,__p1,__p2"
                else -> "__p1,__p2,__p3"
            }
            "{let units=$data;let end=units.len() as i32; __KrsPoints::new(units,$bounds)}"
        }
        "pointHasNext" -> "__p0.pos<__p0.hi"
        "pointHasPrevious" -> "__p0.pos>__p0.lo"
        "pointNext" -> "__p0.next().ok_or(())"
        "pointPrevious" -> "__p0.previous().ok_or(())"
        "pointNextIndex" -> "__p0.pos as i32"
        "pointPreviousIndex" -> "__p0.previous_index()"
        "pointAdvance" -> "__p0.advance(__p1)"
        "appendPoint" -> "char::from_u32(__p1 as u32).map(|ch|{__p0.push(ch);__p0}).ok_or(())"
        "pointSupplementary" -> "__p0>65535"
        "negative" -> "-__p0"
        "readText" -> "std::fs::read_to_string(__p0)"
        "openText" -> "std::fs::File::open(__p0)"
        "readAll" -> "{ use std::io::Read; let mut s = String::new(); __p0.read_to_string(&mut s).map(|_| s) }"
        "close" -> "drop(__p0)"
        "writeText" -> "std::fs::write(__p0,__p1)"
        "readln","readlnOrNull" -> {
            val eof = if (e.op=="readln") "Err(())" else "Ok(None)"
            val done = if (e.op=="readln") "Ok(input)" else "Ok(Some(input))"
            "{ let mut input=String::new(); match std::io::stdin().read_line(&mut input) { Err(_)=>Err(()), Ok(0)=>$eof, " +
                "Ok(_)=>{if input.ends_with('\\n'){input.pop();if input.ends_with('\\r'){input.pop();}} $done} } }"
        }
        "environment" -> "std::env::var(__p0)"
        "joinPath" -> "std::path::Path::new(__p0).join(__p1).into_os_string().into_string()"
        "epochMillis" -> "std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap().as_millis() as i64"
        "monotonicNanos" -> "{ static START: std::sync::OnceLock<std::time::Instant> = std::sync::OnceLock::new(); START.get_or_init(std::time::Instant::now).elapsed().as_nanos() as i64 }"
        "randomInt" -> """
            if __p0 <= 0 { Err(()) } else {
                use std::hash::BuildHasher;
                let bound = __p0 as u64;
                let generator = std::collections::hash_map::RandomState::new();
                let mut i = 0u64;
                loop {
                    let r = generator.hash_one(i);
                    if r >= bound.wrapping_neg() % bound { break Ok((r % bound) as i32); }
                    i = i.wrapping_add(1);
                }
            }
        """.trimIndent()
        "asSequence" -> iter
        "map" -> finish("$iter.map(__p1)")
        "filter" -> finish("$iter.filter(|x| __p1(*x))")
        "fold" -> "$iter.fold(__p1,__p2)"
        "any","all" -> "$iter.${e.op}(__p1)"
        "forEach" -> "$iter.for_each(__p1)"
        "sum" -> "$iter.fold(0$target, $target::wrapping_add)"
        "take" -> finish("$iter.take(__p1.max(0) as usize)")
        "first", "firstRef", "firstOrNull", "find" -> {
            val selection = if (e.args.size == 1) "$iter.next()" else "$iter.find(|x| __p1(*x))"
            if (e.fault != null) "$selection.ok_or(())" else selection
        }
        "iterCount" -> "$iter.count() as i32"
        "toList" -> "$iter.collect::<Vec<_>>()"
        "sorted", "sortedDescending" -> {
            val compare = if (elem == Type.Std(Shape.DOUBLE)) {
                val order = "if a.is_nan() || b.is_nan() { a.is_nan().cmp(&b.is_nan()) } else { a.total_cmp(b) }"
                if(e.op=="sorted") order else "($order).reverse()"
            } else if (e.op == "sorted") "a.cmp(b)" else "b.cmp(a)"
            "{ let mut items = $iter.collect::<Vec<_>>(); items.sort_by(|a,b| $compare); items }"
        }
        "groupBy" -> """
            let mut groups: $target = Vec::new();
            for element in $iter {
                let key = __p1(element);
                if let Some(g) = groups.iter_mut().find(|x| x.0 == key) { g.1.push(element); }
                else { groups.push((key,vec![element])); }
            }
            groups
        """.trimIndent()
        "success" -> "Ok::<_, __KrsFault>(__p0)"
        "successValue" -> if (e.modes.first()==dev.evilkt.krs.Pass.READ) "*__p0.as_ref().expect(\"checked success\")" else "__p0.expect(\"checked success\")"
        "failureMessage" -> "__p0.as_ref().err().expect(\"checked failure\").message"
        "forwardFailure" -> "Err(__p0.err().expect(\"checked failure\"))"
        "fromBits" -> "$target::from_bits(__p0 as _)"
        "triple" -> "(__p0,__p1,__p2)"
        "deepForbidden" -> "(2i32,0i32,0i32)"
        "deepInvoke","deepForward" -> """{let mut arg=__p1;let mut pending=Vec::new();
            let result=loop {
                let (state,value,add)=__p0(arg);
                if state==2 { break Err(()); }
                if state==0 { break Ok(pending.into_iter().rev().fold(value,i32::wrapping_add)); }
                if add!=0{pending.push(add);}
                arg=value;
            };
            """+(if(e.op=="deepInvoke")"result" else
                "match result { Ok(x)=>(0i32,x.wrapping_add(__p2),0i32), Err(())=>(2i32,0i32,0i32) }")+"}"
        "tripleList" -> "vec![__p0.0,__p0.1,__p0.2]"
        "castHit" -> "__p1"
        "castMiss" -> "Err::<$target,()>(())"
        "safeCastHit" -> "Some(__p1)"
        "safeCastMiss" -> "<$target>::None"
        "simpleName" -> "__p0.rsplit('.').next()"
        "qualifiedName" -> "Some(__p0)"
        "typeNullable" -> "__p0.ends_with('?')"
        "optionalFormat" -> "__p0.map_or_else(||String::from(\"null\"),|x|x.to_string())"
        "optionalHash" -> "__p0.unwrap_or(0)"
        "optionalConcat" -> "format!(\"{}{}\",__p0.unwrap_or(\"null\"),__p1)"
        "isSuccess" -> "__p0.is_ok()"
        "isFailure" -> "__p0.is_err()"
        "ok" -> "__p0.ok()"
        "errorOr" -> "__p0.err().unwrap_or(__p1)"
        "intoResult" -> "__p0.map_err(|_| __KrsFault { kind:__KrsKind::RUNTIME, message:__p1 })"
        "unbox" -> "*__p0"
        "nativeGet" -> "__p0.get(&__p1).copied()"
        "nativePut" -> "__p0.insert(__p1,__p2)"
        "default" -> "__p0.unwrap_or(__p1)"
        "unwrapResult" -> "__p0"
        else -> error("No Rust implementation of ${e.op}($parameters)")
    }
}

private fun kotlinHash(type: Type, v: String) = when(type) {
    Type.Std(Shape.FLOAT) -> "{if $v.is_nan(){0x7fc00000i32}else{$v.to_bits() as i32}}"
    Type.TEXT, Type.Std(Shape.TEXT) -> "$v.encode_utf16().fold(0i32,|h,c|h.wrapping_mul(31).wrapping_add(c as i32))"
    Type.BOOL -> "(if $v {1231i32} else {1237i32})"
    Type.LONG -> "(($v ^ ($v >> 32)) as i32)"
    Type.Std(Shape.DOUBLE) -> "{ let b=if $v.is_nan(){0x7ff8000000000000u64}else{$v.to_bits()}; (b ^ (b>>32)) as i32 }"
    else -> "($v as i32)"
}
