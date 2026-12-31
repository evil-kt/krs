package dev.evilkt.krs.backend

import dev.evilkt.krs.Pass
import dev.evilkt.krs.ir.*

internal fun emitStream(e:Expr.Library,target:String):String {
    val n=e.op.removePrefix("stream.")
    if(n=="yields" || n=="yieldIterator"){
        val values=e.args.indices.joinToString(","){"__p$it"}
        return "[$values].into_iter()"+if(n=="yieldIterator")".peekable()" else ""
    }
    val first=e.args[0].type
    val shape=(first as? Type.Std)?.shape
    val it=when {
        shape==Shape.SEQUENCE -> "__p0"
        first==Type.TEXT || first.ownedText -> "__p0.encode_utf16()"
        e.modes.first()==Pass.MOVE -> "__p0.into_iter()"
        else -> "__p0.iter().copied()"
    }
    if(n.startsWith("flatMap")){
        val transform="__p${e.args.lastIndex}"
        val stream=if("Indexed" in n)"$it.enumerate().flat_map(move |(i,v)|$transform(i as i32,v))"
            else "$it.flat_map($transform)"
        return when {
            n.endsWith("To")->"__p1.extend($stream);__p1"
            e.type.ephemeral->stream
            else->"$stream.collect::<Vec<_>>()"
        }
    }
    return when(n){
        "generate"->"std::iter::from_fn(__p0).fuse()"
        "seed","seedWith"->{
            val initial=if(n=="seedWith")"__p0()" else if(first==Type.INT)"Some(__p0)" else "__p0"
            "let mut started=false;let mut last=None;std::iter::from_fn(move||{last=if !started{started=true;$initial}else{last.and_then(&mut __p1)};last})"
        }
        "collect"->"__p0.collect::<Vec<_>>()"
        "consume"->"__p0"
        "factory"->"std::iter::once_with(move ||__p0()).flatten()"
        "extend"->"__p1.extend(__p0);__p1"
        "orEmpty"->"__p0.into_iter().flatten()"
        "noNulls"->"__p0.collect::<Option<Vec<_>>>().ok_or(())"
        "defaults"->"(__p0,__p1)"
        "defaultLookup"->"__p0.0.iter().find(|p|p.0==__p1).map(|p|p.1).unwrap_or_else(||(__p0.1)(__p1))"
        "flatten"->"__p0.flatten()"
        "ifEmpty"->"""let mut source=__p0.peekable();
            let mut fallback=None;let mut checked=false;
            std::iter::from_fn(move||{
                if !checked{checked=true;if source.peek().is_none(){fallback=Some(__p1());}}
                if let Some(iter)=fallback.as_mut(){iter.next()}else{source.next()}
            })"""
        "entries"->"__p0.iter().copied().peekable()"
        "ownedEntries"->"__p0.into_iter().peekable()"
        "withIndex"->"__p0.enumerate().map(|(i,x)|(i as i32,x)).peekable()"
        "forEach"->"__p0.for_each(__p1)"
        "groupingBy"->"$it.map(move|x|(__p1(x),x))"
        else->{
            val dest=n.endsWith("To")
            val idx=if(dest)2 else 1
            val init=if(dest)"__p1" else "Vec::new()"
            val update=when(n.removeSuffix("To")){
                "eachCount"->"prev.unwrap_or(0i32).wrapping_add(1)"
                "aggregate"->"__p$idx(k,prev,x,prev.is_none())"
                "reduce"->"prev.map_or(x,|a|__p$idx(k,a,x))"
                "fold"->if(e.args[idx].type.callable)
                    "__p${idx+1}(k,prev.unwrap_or_else(||__p$idx(k,x)),x)"
                    else "__p${idx+1}(prev.unwrap_or(__p$idx),x)"
                else->error("Unhandled grouping operation $n")
            }
            """let mut out:$target=$init;
              for (k,x) in __p0 {
                let slot=out.iter().position(|p|p.0==k);
                let prev=slot.map(|i|out[i].1);
                let next=$update;
                if let Some(i)=slot {out[i].1=next;} else {out.push((k,next));}
              }
              out"""
        }
    }
}
