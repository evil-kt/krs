"""Safe Rust target definitions, used only when the original body didn't pass.
All templates are closed over checked receiver/parameter types; user source
never supplies Rust syntax. Reference cases are deliberately kept elsewhere."""
from model import NUM, rust, vec_type, split, ARRAYS
from check import DIR
from functools import lru_cache

class Fn:
    def __init__(self,c):
        self.c=c
        self.types=c.inputs[:]
        self.modes=['MUT' if i in c.callback else 'COPY' if t in NUM or t=='IntRange' else 'READ' for i,t in enumerate(c.inputs)]
        self.out=c.out
        self.faults=set()
        self.owned=False
        self.outputType=None

    def fail(self,kind):
        self.faults.add(kind)
        return 'return Err(__KrsFault{kind:__KrsKind::'+kind+',message:"'+self.c.name+' failed"})'

    def finish(self,body):
        if not body:return
        gens=[];params=[]
        for i,(t,m) in enumerate(zip(self.types,self.modes)):
            if t.startswith('Sequence<') and m=='MOVE':
                typ="I"+str(i)
                gens.append(typ+":Iterator<Item="+rust(vec_type(t))+">")
            elif i in self.c.callback:
                ins,ret=self.c.callback[i]
                typ='F'+str(i)
                gens.append(typ+':FnMut('+','.join('&str' if t=='CharSequence' else rust(t) for t in ins)+')->'+rust(ret))
            else:typ=rust(t)
            prefix={'MOVE':'','READ':'&','MUT':'&mut ','COPY':''}[m]
            if t in ('String','CharSequence'):
                prefix=''
                if m=='READ':typ='&str'
            params.append(f'mut v{i}: {prefix}{typ}')
        result=self.outputType or ('String' if self.owned else rust(self.out))
        if self.c.builder and self.out=='StringBuilder':
            gens.insert(0,"'a")
            params[0]=params[0].replace('&mut ',"&'a mut ")
            result="&'a mut String"
        if self.faults:
            result='Result<'+result+',__KrsFault>'
            body='Ok({'+body+'})'
        generics='<'+','.join(gens)+'>' if gens else ''
        code=f'fn entry{generics}('+','.join(params)+')->'+result+' {\n    '+body+'\n}'
        return dict(source='rust',rust=code,modes=self.modes,faults=sorted(self.faults),owned=self.owned)

def cmp(t, a,b):
    if t in ('Float','Double'):
        return f'if {a}.is_nan() || {b}.is_nan() {{ {a}.is_nan().cmp(&{b}.is_nan()) }} else {{ {a}.total_cmp(&{b}) }}'
    return f'{a}.cmp(&{b})'

def eq(t,a,b):
    if t in ('Float','Double'):
        return f'(({a}).to_bits()==({b}).to_bits() || (({a}).is_nan() && ({b}).is_nan()))'
    return f'({a} == {b})'

def extreme(n,t,a,b):
    op='min' if n.startswith('min') else 'max'
    if t in ('Float','Double'):
        return f'if {a}.is_nan() || (!{b}.is_nan() && ({cmp(t,a,b)}).is_{"le" if op=="min" else "ge"}()) {{ {a} }} else {{ {b} }}'
    return f'{a}.{op}({b})'

def numeric(f):
    c=f.c;n=c.name
    if n=='require' and c.inputs==['Boolean']:return 'if !v0{'+f.fail("ARGUMENT")+'}'
    if c.rec=='Char' or n=='digitToChar':
        body=char_ops(f)
        if body:return body
    if c.varargs and n in ('minOf','maxOf') and c.rec=='_':
        return 'v1.iter().copied().fold(v0, |a,b|'+extreme(n,c.out,'a','b')+')'
    if not all(t in NUM for t in c.inputs):return
    t=c.inputs[0] if c.inputs else c.out
    ty=rust(t); dest=rust(c.out)
    floating=t in ('Float','Double')
    if n in ('maxOf','minOf','max','min') and len(c.inputs) in (2,3) and c.out==t:
        expr=extreme(n,t,'v0','v1')
        if len(c.inputs)==3: expr='let x='+expr+'; '+extreme(n,t,'x','v2')
        return expr
    if n=='toString' and c.args==['Int']:
        f.owned=True
        return 'if !(2..=36).contains(&v1){'+f.fail('ARGUMENT')+'}let value=v0 as i128;let mut magnitude=value.unsigned_abs();let base=v1 as u128;let mut out=Vec::new();loop{out.push(b"0123456789abcdefghijklmnopqrstuvwxyz"[(magnitude%base) as usize]);magnitude/=base;if magnitude==0{break;}}if value<0{out.push(b\'-\');}out.into_iter().rev().map(char::from).collect()'
    if n in ('abs','absoluteValue'):return 'v0.abs()' if floating else 'v0.wrapping_abs()'
    if n=='coerceAtLeast':return 'if v0<v1 {v1} else {v0}'
    if n=='coerceAtMost':return 'if v0>v1 {v1} else {v0}'
    if n=='coerceIn' and len(c.inputs)==3:return 'if v1>v2 {'+f.fail('ARGUMENT')+'} if v0<v1 {v1} else if v0>v2 {v2} else {v0}'
    if n in ('PI','E','TAU'):return 'std::'+dest+'::consts::'+n
    if n in ('countOneBits','countLeadingZeroBits','countTrailingZeroBits'):
        return 'v0.'+{'countOneBits':'count_ones','countLeadingZeroBits':'leading_zeros','countTrailingZeroBits':'trailing_zeros'}[n]+'() as i32'
    if n=='takeLowestOneBit':return 'v0 & v0.wrapping_neg()'
    if n=='takeHighestOneBit':return f'if v0==0 {{0}} else {{(1{ty}).wrapping_shl({ty}::BITS - 1 - v0.leading_zeros())}}'
    if n in ('rotateLeft','rotateRight'):return 'v0.rotate_'+n[6:].lower()+'(v1 as u32)'
    if n in ('floorDiv','mod') and not floating:
        wide='i64' if 'Long' in c.inputs else 'i32'
        op='q.wrapping_sub(1)' if n=='floorDiv' else 'r.wrapping_add(b)'
        return f'let a=v0 as {wide};let b=v1 as {wide}; if b==0 {{'+f.fail('RUNTIME')+'} let r=a.wrapping_rem(b);let q=a.wrapping_div(b);(if r!=0 && (r<0)!=(b<0) {'+op+'}else{'+('q' if n=='floorDiv' else 'r')+'}) as '+dest
    if n in ('toUInt','toULong','toUByte','toUShort','toInt','toLong','toShort','toByte','toDouble','toFloat') and c.out in NUM:
        return 'v0 as '+dest
    if n=='Char':return 'if v0 as u64>65535 {'+f.fail('ARGUMENT')+'} v0 as u16'
    if n=='code':return 'v0 as i32'
    if n in ('and','or','xor','inv'):
        return '!v0' if n=='inv' else 'v0 '+{'and':'&','or':'|','xor':'^'}[n]+' v1'
    if n in ('isHighSurrogate','isLowSurrogate','isSurrogate','isISOControl') and t=='Char':
        return {'isHighSurrogate':'(0xd800..=0xdbff).contains(&v0)','isLowSurrogate':'(0xdc00..=0xdfff).contains(&v0)','isSurrogate':'(0xd800..=0xdfff).contains(&v0)','isISOControl':'v0 < 32 || (127..=159).contains(&v0)'}[n]
    if t=='Char' and n in ('isDigit','isLetter','isLetterOrDigit','isWhitespace','isUpperCase','isLowerCase','uppercaseChar','lowercaseChar','toUpperCase','toLowerCase'):
        # These predicates need Kotlin's Unicode tables for general non-ASCII input.
        return
    if n=='sign':
        if floating:return 'if v0==0.0 || v0.is_nan() {v0} else {v0.signum()}'
        return 'v0.signum() as '+dest
    if not floating:return
    if t=='Float' and n=='asin':return '(v0 as f64).asin() as f32'
    if t=='Double':
        if n in ('exp','expm1','sin','tan','sinh','cosh','atan','ln','ln1p'):
            return '__krs_math::'+{'ln':'log','ln1p':'log1p'}.get(n,n)+'(v0)'
        if n=='log':return 'if v1<=0.0 || v1==1.0 {f64::NAN} else { __krs_math::log(v0)/__krs_math::log(v1) }'
        if n=='acosh':
            return '''if v0<1.0 {f64::NAN}
                else if v0>67108864.0 {__krs_math::log(v0)+std::f64::consts::LN_2}
                else if v0-1.0 < 1.0e-8 {let d=v0-1.0;(2.0*d).sqrt()*(1.0-d/12.0)}
                else {__krs_math::log(v0+(v0*v0-1.0).sqrt())}'''
        if n=='asinh':
            return '''let x=v0.abs();
                (if x>67108864.0 {__krs_math::log(x)+std::f64::consts::LN_2}
                else if x<0.0001220703125 {x-x*x*x/6.0}
                else {__krs_math::log(x+(x*x+1.0).sqrt())}).copysign(v0)'''
    methods={'sin':'sin','cos':'cos','tan':'tan','asin':'asin','acos':'acos','atan':'atan','sinh':'sinh','cosh':'cosh',
             'tanh':'tanh','asinh':'asinh','acosh':'acosh','atanh':'atanh','sqrt':'sqrt','ln':'ln','ln1p':'ln_1p',
             'log2':'log2','log10':'log10','exp':'exp','expm1':'exp_m1','ceil':'ceil','floor':'floor','cbrt':'cbrt',
             'round':'round_ties_even','truncate':'trunc','nextUp':'next_up','nextDown':'next_down',
             'isNaN':'is_nan','isFinite':'is_finite','isInfinite':'is_infinite'}
    if n in methods:return 'v0.'+methods[n]+'()'
    if n in ('toBits','toRawBits'):
        canon=f'if v0.is_nan() {{{ty}::NAN}}else{{v0}}' if n=='toBits' else 'v0'
        return '('+canon+').to_bits() as '+dest
    if n in ('roundToInt','roundToLong'):
        return 'if v0.is_nan() {'+f.fail('ARGUMENT')+'} (v0.floor()+if v0-v0.floor()>=0.5 {1.0} else {0.0}) as '+dest
    if n=='pow':return 'v0.powi(v1)' if c.args[0]=='Int' else 'v0.powf(v1)'
    if n=='log':return f'if v1<=0.0 || v1==1.0 {{{ty}::NAN}} else {{ v0.log(v1) }}'
    if n=='ulp':return f'let a=v0.abs(); if a.is_infinite() {{a}} else if a=={ty}::MAX {{a-a.next_down()}} else {{a.next_up()-a}}'
    if n=='nextTowards':return f'if v0.is_nan()||v1.is_nan() {{{ty}::NAN}} else if v0==v1 {{v1}} else if v0<v1 {{v0.next_up()}} else {{v0.next_down()}}'
    if n in ('atan2','hypot','withSign'):
        if n=='withSign' and c.args[0]=='Int':return 'if v1==0 {v0} else {v0.copysign(v1 as '+ty+')}'
        return 'v0.'+('copysign' if n=='withSign' else n)+'(v1)'
    if n=='mod':return f'let v0=v0 as {dest};let v1=v1 as {dest};let r=v0%v1; if r!=0.0 && (r<0.0)!=(v1<0.0) {{r+v1}} else {{r}}'

def array_op(f):
    c=f.c;n=c.name;args=c.args;t=vec_type(c.rec)
    x='v0.iter().copied()'
    is_iter=c.head in ('Iterable','Sequence','Collection')
    ty=rust(t)
    # Transfer the allocation. An alias to the old mutable owner cannot
    # survive this conversion in krs.
    if n in ('asList','asIterable','asReversed'):
        f.modes[0]='MOVE'
        return 'v0.reverse();v0' if n=='asReversed' else 'v0'
    if n in ('withIndex',):
        return x+'.enumerate().map(|(i,e)|(i as i32,e)).collect()'
    if n=='binarySearch' and c.head=='List':
        lo,hi,compare=('v3','v4','v2(v0[mid],v1)') if c.comparators else ('v1','v2','v3(v0[mid])')
        return 'if '+lo+'>'+hi+'{'+f.fail('ARGUMENT')+'}if '+lo+'<0||'+hi+' as usize>v0.len(){'+f.fail('INDEX')+'}let mut l='+lo+' as usize;let mut h='+hi+' as usize;while l<h{let mid=(l+h-1)/2;let order='+compare+';if order==0{return Ok(mid as i32);}if order<0{l=mid+1;}else{h=mid;}}-(l as i32)-1'
    if n.startswith('reduceRight'):
        miss='return None' if n.endswith('OrNull') else f.fail('UNSUPPORTED')
        update='v1('+('i as i32,' if 'Indexed' in n else '')+'v0[i],acc)'
        return 'let Some(&mut_acc)=v0.last() else {'+miss+'};let mut acc=mut_acc;for i in (0..v0.len()-1).rev(){acc='+update+';}'+('Some(acc)' if n.endswith('OrNull') else 'acc')
    if n.startswith('component') and n[-1].isdigit():
        return 'match v0.get('+str(int(n[-1])-1)+'){Some(&e)=>e,None=>{'+f.fail("INDEX")+'}}'
    if n in ('firstNotNullOf','firstNotNullOfOrNull'):
        expr=x+'.find_map(v1)'
        return expr if n.endswith('OrNull') else 'match '+expr+'{Some(e)=>e,None=>{'+f.fail("NO_ELEMENT")+'}}'
    if n in ('chunked','windowed'):
        width='v1 as usize'
        step='v2 as usize' if n=='windowed' else width
        valid='v1<=0 || v2<=0' if n=='windowed' else 'v1<=0'
        partial='v3' if n=='windowed' else 'true'
        item='v%d(chunk)'%max(c.callback) if c.callback else 'chunk'
        return 'if '+valid+'{'+f.fail('ARGUMENT')+'} let mut r=Vec::new();for i in (0..v0.len()).step_by('+step+'){let end=i+'+width+'; if end>v0.len() && !'+partial+' {break;}let chunk=v0[i..end.min(v0.len())].to_vec(); r.push('+item+');}r'
    if n=='zipWithNext':
        return 'v0.windows(2).map(|w|'+('v1' if c.callback else '')+'(w[0],w[1])).collect()'
    if n in ('plus','minus') and args and args[0].startswith('Sequence<'):
        f.modes[1]='MOVE'
        return x+'.chain(v1).collect()' if n=='plus' else 'let omit:Vec<_>=v1.collect();'+x+'.filter(|e|!omit.contains(e)).collect()'
    if c.comparators:
        if n=='isSortedWith':return "v0.windows(2).all(|w|v1(w[0],w[1])<=0)"
        if n in ("sortWith","sortedWith","sortedArrayWith"):return stable_sort(f)
        if not n.startswith(('min','max')):return
        best='v2(e)' if len(c.callback)>1 else 'e'
        op='>' if n.startswith('max') else '<'
        expr=f'let opt={x}.map(|e|{best}).reduce(|a,b|if v1(b,a){op}0 {{b}} else {{a}});'
        if n.endswith("OrNull"):return expr+"opt"
        return expr+"match opt {Some(v)=>v,None=>{"+f.fail("NO_ELEMENT")+"}}"
    if n=='copyInto':
        f.modes[1]='MOVE'
        return 'if v3>v4{'+f.fail("ARGUMENT")+'} if v2<0||v3<0||v4 as usize>v0.len()||v2 as usize + (v4-v3) as usize>v1.len(){'+f.fail("INDEX")+'} v1[v2 as usize..v2 as usize+(v4-v3) as usize].copy_from_slice(&v0[v3 as usize..v4 as usize]); v1'
    if n in ('indexOf','lastIndexOf','contains'):
        pos='position' if n!='lastIndexOf' else 'rposition'
        index=f'{x}.{pos}(|x|x==v1)'
        return index+('.is_some()' if n=='contains' else '.map_or(-1,|i|i as i32)')
    if n in ('first','last','find','findLast','firstOrNull','lastOrNull','single','singleOrNull','elementAt','elementAtOrNull','getOrNull','getOrElse','elementAtOrElse'):
        if n.startswith(('elementAt','get')):
            result='v0.get(v1 as usize).copied()'
            if n.endswith('Else'):return result+'.unwrap_or_else(||v2(v1))'
        elif n.startswith('single'):
            seq=x+('.filter(|&e|v1(e))' if args else '')
            many='None' if n.endswith('OrNull') else f.fail('ARGUMENT')
            result='{let mut it='+seq+'; let r=it.next(); if it.next().is_some() {'+many+'} else {r}}'
        elif n.startswith(('first','find')) and n!='findLast':
            result=x+('.find(|&e|v1(e))' if args else '.next()')
        else:
            result=x+('.filter(|&e|v1(e)).last()' if args and is_iter else '.rfind(|&e|v1(e))' if args else '.last()')
        if n.endswith('OrNull') or n.startswith('find'):return result
        return 'match '+result+'{Some(z)=>z,None=>{'+f.fail("INDEX" if n=='elementAt' else 'NO_ELEMENT')+'}}'
    if n in ('indexOfLast','indexOfFirst'):
        if n=='indexOfLast' and not is_iter:return x+'.rposition(|e|v1(e)).map_or(-1,|i|i as i32)'
        if n=='indexOfLast':return x+'.enumerate().filter(|&(_,e)|v1(e)).last().map_or(-1,|(i,_)|i as i32)'
        return x+'.position(|e|v1(e)).map_or(-1,|i|i as i32)'
    if n in ('all','any','none','count','isEmpty','isNotEmpty'):
        if args:
            return {'all':x+'.all(v1)','any':x+'.any(v1)','none':'!'+x+'.any(v1)','count':x+'.filter(|&e|v1(e)).count() as i32'}.get(n)
        return {'isEmpty':'v0.is_empty()','isNotEmpty':'!v0.is_empty()','count':'v0.len() as i32',
                'any':'!v0.is_empty()','none':'v0.is_empty()'}.get(n)
    if n in ('allDistinct','allDistinctBy','allEqual','allEqualBy'):
        key='v1(e)' if args else 'e'
        cond=eq('Int' if args else t,'*p','k')
        if n.startswith('allDistinct'):
            return 'let mut seen=Vec::new(); v0.len()<2 || '+x+'.all(|e|{let k='+key+';if seen.iter().any(|p|'+cond+'){false}else{seen.push(k);true}})'
        return 'let mut first:Option<'+('i32' if args else ty)+'>=None; v0.len()<2 || '+x+'.all(|e|{let k='+key+';if let Some(p)=first.as_ref(){'+cond+'}else{first=Some(k);true}})'
    if n in ('copyOf','copyOfRange','toTypedArray','toList','toMutableList','reversed','reversedArray'):
        if n=='copyOfRange':
            return 'if v1<0||v2<0||v2 as usize>v0.len(){'+f.fail("INDEX")+'} if v1>v2{'+f.fail("ARGUMENT")+'} v0[v1 as usize..v2 as usize].to_vec()'
        if n=='copyOf' and args:
            if c.out=='Array<Int?>':return 'if v1<0{'+f.fail('ARGUMENT')+'}(0..v1 as usize).map(|i|v0.get(i).copied()).collect()'
            init='v2(i as i32)' if len(args)>1 else 'Default::default()'
            return 'if v1<0 {'+f.fail("ARGUMENT")+'} (0..v1 as usize).map(|i|v0.get(i).copied().unwrap_or_else(||'+init+')).collect()'
        return x+('.rev()' if n.startswith('reversed') else '')+'.collect()'
    if n in ('drop','take','dropLast','takeLast'):
        index='v0.len().saturating_sub(v1 as usize)' if n.endswith('Last') else 'v1 as usize'
        op='skip' if n in ('drop','takeLast') else 'take'
        return 'if v1<0 {'+f.fail("ARGUMENT")+'} '+x+'.'+op+'('+index+').collect()'
    if n in ('dropWhile','takeWhile','dropLastWhile','takeLastWhile'):
        if 'Last' not in n:return x+('.skip_while' if n=='dropWhile' else '.take_while')+'(|&e|v1(e)).collect()'
        cut='v0.iter().rposition(|&e|!v1(e)).map_or(0,|i|i+1)'
        return 'let i='+cut+'; '+('v0[..i]' if n=='dropLastWhile' else 'v0[i..]')+'.to_vec()'
    if n in ('sort','sortDescending','sorted','sortedArray','sortedArrayDescending','sortedDescending','reverse','fill'):
        mut=c.mutate
        start='let mut buf=v0.to_vec();let items=&mut buf[..];' if not mut else 'let items=&mut v0[..];'
        if mut:f.modes[0]='MUT'
        if len(args)>=2:
            i=len(args)-1;j=len(args)
            start+='if v%d<0 || v%d as usize>v0.len(){'%(i,j)+f.fail("INDEX")+'} if v%d>v%d{'%(i,j)+f.fail("ARGUMENT")+'} let items=&mut v0[v%d as usize..v%d as usize];'%(i,j)
        desc='Descending' in n
        compare=cmp(t,'(*b)' if desc else '(*a)','(*a)' if desc else '(*b)')
        operation='items.fill(v1)' if n=='fill' else 'items.reverse()' if n=='reverse' else 'items.sort_by(|a,b|'+compare+')'
        return start+operation+(';' if mut else '; buf')
    if n in ('sortedBy','sortedByDescending','sortBy','sortByDescending'):return stable_sort(f)
    if n in ('isSorted','isSortedDescending','isSortedBy','isSortedByDescending'):
        key='v1(e)' if args else 'e'
        op='<' if 'Descending' in n else '>'
        return 'let mut prev=None; v0.len()<2 || '+x+'.all(|e|{let k='+key+'; let ok=!prev.is_some_and(|p| p'+op+'k); prev=Some(k);ok})'
    if n in ('asByteArray','asUByteArray','asUIntArray','asIntArray','asShortArray','asUShortArray','asLongArray','asULongArray'):return
    if n.startswith('to') and n.endswith('Array') and c.out in ARRAYS:
        return x+'.map(|e|e as '+rust(ARRAYS[c.out])+').collect()'
    if n=='containsAll':return 'v1.iter().all(|x|v0.contains(x))'
    if n=='contentDeepEquals':return 'v0==v1'
    if n=='contentDeepHashCode':return 'v0.iter().fold(1i32,|h,&x|h.wrapping_mul(31).wrapping_add(x))'
    if n=='contentDeepToString':
        f.owned=True
        return 'format!("{:?}",v0)'
    if n in ('plus','plusElement','minus','minusElement'):
        scalar=args[0] in NUM
        if n in ('minus','minusElement'):
            return ('let mut a=v0.to_vec();if let Some(i)=a.iter().position(|&e|e==v1){a.remove(i);}a'
                    if scalar else x+'.filter(|e|!v1.contains(e)).collect()')
        return 'let mut a=v0.to_vec();'+('a.push(v1);' if scalar else 'a.extend_from_slice(v1);')+'a'
    if n in ('toSet','toMutableSet','distinct','distinctBy','intersect','subtract','union','toHashSet'):
        src=x+('.chain(v1.iter().copied())' if n=='union' else '')
        key='v1(e)' if n=='distinctBy' else 'e'
        same=eq('Int' if n=='distinctBy' else t,'*k','key')
        cond='if !v1.contains(&e){continue;}' if n=='intersect' else 'if v1.contains(&e){continue;}' if n=='subtract' else ''
        return 'let mut keys=Vec::<'+('i32' if n=='distinctBy' else ty)+'>::new();let mut out=Vec::new(); for e in '+src+'{'+cond+'let key='+key+';if !keys.iter().any(|k|'+same+'){keys.push(key);out.push(e);}} out'
    if n in ('zip','zipWithNext'):
        items=x+'.zip(v1.iter().copied())' if n=='zip' else x+'.zip(v0.iter().skip(1).copied())'
        if c.callback:items+='.map(|(a,b)|v%d(a,b))'%max(c.callback)
        return items+'.collect()'
    if n in ('sliceArray','slice'):
        if c.args==['IntRange']:return 'if v1.0>v1.1 {vec![]}else{match v0.get(v1.0 as usize..=v1.1 as usize){Some(s)=>s.to_vec(),None=>{'+f.fail("INDEX")+'}}}'
        return 'let mut r=Vec::new();for &i in v1 {match v0.get(i as usize) {Some(&x)=>r.push(x),None=>{'+f.fail("INDEX")+'}}}r'
    if n in ('average','sum','sumOf','sumBy','sumByDouble'):
        ty=rust(c.out)
        a='v1(e)' if c.callback else 'e'
        if n=='average':return 'if v0.is_empty(){f64::NAN}else{'+x+'.map(|e|e as f64).sum::<f64>()/v0.len() as f64}'
        if ty in ('f32','f64'):return x+f'.fold(0.0{ty},|s,e|s+({a} as {ty}))'
        return x+f'.fold(0{ty},|s,e|s.wrapping_add({a} as {ty}))'
    if n in ('min','minOrNull','minOf','minOfOrNull','max','maxOrNull','maxOf','maxOfOrNull','minBy','maxBy','minByOrNull','maxByOrNull'):
        by='By' in n
        selected='Of' in n
        out=c.out.rstrip('?')
        if by:
            comp='<' if n.startswith('min') else '>'
            expr='let opt=if v0.len()<=1{v0.first().copied()}else{let mut best=v0[0];let mut k=v1(best);for &v in &v0[1..]{let z=v1(v);if z'+comp+'k {k=z;best=v;}} Some(best)};'
        else:
            fold=extreme(n,out,'a','b')
            expr='let opt='+x+('.map(v1)' if selected else '')+'.reduce(|a,b|'+fold+');'
        if n.endswith('OrNull'):return expr+'opt'
        return expr+'match opt {Some(v)=>v,None=>{'+f.fail('NO_ELEMENT')+'}}'
    if n in ('forEach','forEachIndexed','onEach','onEachIndexed'):
        if n.startswith('onEach'):f.modes[0]='MOVE'
        return 'for (i,&e) in v0.iter().enumerate(){'+('v1(i as i32,e)' if 'Indexed' in n else 'v1(e)')+';} '+('v0' if n.startswith('onEach') else '()')
    if n in ('fold','foldRight','foldIndexed','foldRightIndexed','runningFold','runningFoldIndexed','scan','scanIndexed'):
        right='Right' in n
        accum=n.startswith(('running','scan'))
        params=('i as i32,' if 'Indexed' in n else '')+('e,a' if right else 'a,e')
        return 'let mut a=v1;'+('let mut r=vec![a];' if accum else '')+'for (i,e) in '+x+'.enumerate()'+('.rev()' if right else '')+'{ a=v2('+params+');'+('r.push(a);' if accum else '')+'}'+('r' if accum else 'a')
    if n.startswith(('map','flatMap','filter','toCollection')):
        dest=n.endswith('To') or n=='toCollection'
        if dest:f.modes[1]='MOVE'
        params=('i as i32,' if 'Indexed' in n else '')+'e'
        call='v%d(%s)'%(2 if dest else 1,params)
        if n=='toCollection':act='out.push(e);'
        elif 'NotNull' in n:act='if let Some(z)='+call+'{out.push(z);}'
        elif n.startswith('filter'):act='if '+('!' if 'Not' in n else '')+call+'{out.push(e);}'
        elif n.startswith('flatMap'):act='out.extend('+call+');'
        else:act='out.push('+call+');'
        return 'let mut out='+('v1' if dest else 'Vec::new()')+';for (i,e) in '+x+'.enumerate(){'+act+'}out'
    if n.startswith(('associate','groupBy')):
        dest=n.endswith('To')
        if dest:f.modes[1]='MOVE'
        i=2 if dest else 1
        if n in ('associate','associateTo'):pair='v%d(e)'%i
        elif 'With' in n:pair='(e,v%d(e))'%i
        else:pair='(v%d(e),'%i+('v%d(e)'%(i+1) if i+1 in c.callback else 'e')+')'
        op=('if let Some(p)=out.iter_mut().find(|p|p.0==k){p.1.push(v);}else{out.push((k,vec![v]));}' if 'group' in n else
            'if let Some(p)=out.iter_mut().find(|p|p.0==k){p.1=v;}else{out.push((k,v));}')
        return 'let mut out:'+rust(c.out)+'='+('v1' if dest else 'Vec::new()')+';for e in '+x+'{let (k,v)='+pair+';'+op+'}out'
    if n=='partition':return x+'.partition(|&e|v1(e))'
    if n=='lastIndex':return 'v0.len() as i32 - 1'
    if n=='indices':return '(0,v0.len() as i32-1)'

def adapter(c):
    f=Fn(c)
    from extensions import supplemental
    special=supplemental(f)
    if special is not None:return f.finish(special)
    if c.builder:body=builder_ops(f)
    elif c.name in ('toMap','unzip','flatten') and c.head in ('Array','Iterable','Sequence'):body=nested_ops(f)
    elif c.name in ('maxOf','minOf') and c.comparators and c.rec=='_':
        idx=max(c.comparators)
        order='>=' if c.name=='maxOf' else '<='
        body=f'let a=if v{idx}(v0,v1){order}0{{v0}}else{{v1}};'
        body+=f'if v{idx}(a,v2){order}0{{a}}else{{v2}}' if idx==3 else 'a'
    elif c.fq=='kotlin.random.Random':body='__krs_seed(v0 as i64)'
    elif c.fq.startswith('kotlin.concurrent.atomics.'):body=atomic_ops(f)
    elif c.name in ('shuffle','shuffled','random','randomOrNull'):body=random_ops(f)
    elif c.name in ('concatToString','decodeToString') and c.rec in ('CharArray','ByteArray'):body=decode(f)
    elif c.name in ('orEmpty','isNullOrEmpty','isNullOrBlank','filterNotNull','filterNotNullTo','requireNoNulls'):body=optional_ops(f)
    elif c.row['package']=='kotlin' and (c.out in ARRAYS or c.name in ('arrayOf','emptyArray','arrayOfNulls','repeat','takeIf','takeUnless','toList')):body=core_ops(f)
    elif c.out.startswith('Sequence<'):body=lazy_ops(f)
    elif c.fq.startswith('kotlin.ranges.') and (c.out.endswith('Progression') or c.rec.endswith('Progression')):body=progression(f)
    elif c.fq.startswith('kotlin.ranges.') and (
        c.rec.endswith('Range') or c.head in ['ClosedRange','OpenEndRange'] or
        c.out.endswith('Range') or any('Range<' in s for s in c.args)):body=range_ops(f)
    elif c.fq.startswith('kotlin.collections.') and c.rec=='_':body=factory(f)
    elif c.rec in NUM or c.rec=='_':body=numeric(f)
    elif c.rec.endswith('?') and c.rec[:-1] in ARRAYS:body=content(f)
    elif c.head in ('Map','MutableMap'):body=mapping(f)
    elif c.head in ('MutableList','MutableCollection','Set'):body=mutable(f)
    elif c.rec in ('String','CharSequence'):body=text_ops(f)
    elif c.head=='Sequence':body=sequence(f)
    elif c.rec in ARRAYS or c.head in ('Array','Iterable','List','Collection','MutableList'):
        body=array_op(f)
    else:return
    return f.finish(body)


def content(f):
    c=f.c
    t=ARRAYS[c.rec[:-1]]
    if c.name=='contentEquals':
        cond=eq(t,'*a','*b')
        return 'match (v0,v1) {(None,None)=>true, (Some(a),Some(b))=>a.len()==b.len()&&a.iter().zip(b).all(|(a,b)|'+cond+'),_=>false}'
    if c.name=='contentToString':
        f.owned=True
        value={'Char':'char::from_u32(*x as u32).unwrap_or(char::REPLACEMENT_CHARACTER).to_string()',
               'Float':'format!("{:?}",x)','Double':'format!("{:?}",x)'}.get(t,'x.to_string()')
        return 'match v0 { None=>"null".to_owned(), Some(a)=>format!("[{}]",a.iter().map(|x|'+value+').collect::<Vec<_>>().join(", ")) }'
    if c.name=='contentHashCode':
        part={'Boolean':'if *x {1231} else {1237}', 'Long':'(*x ^ (*x>>32)) as i32','ULong':'(*x ^ (*x>>32)) as i32',
            'Float':'(if x.is_nan(){f32::NAN}else{*x}).to_bits() as i32',
            'Double':'{let b=(if x.is_nan(){f64::NAN}else{*x}).to_bits();(b^(b>>32)) as i32}'}.get(t,'*x as i32')
        return 'v0.as_ref().map_or(0i32,|v|v.iter().fold(1i32,|h,x|h.wrapping_mul(31).wrapping_add('+part+')))'
def text_ops(f):
    c=f.c;n=c.name
    f.owned=c.out in ('String','CharSequence')
    more=string_ops(f)
    if more:return more
    if n in ('trim','trimStart','trimEnd','uppercase','lowercase','toLowerCase','toUpperCase') and not c.args:
        return {'trim':'v0.trim().to_owned()','trimStart':'v0.trim_start().to_owned()','trimEnd':'v0.trim_end().to_owned()',
            'uppercase':'v0.to_uppercase()','lowercase':'v0.to_lowercase()','toLowerCase':'v0.to_lowercase()','toUpperCase':'v0.to_uppercase()'}[n]
    if n in ('isEmpty','isNotEmpty','isBlank','isNotBlank'):
        return ('!' if 'Not' in n else '')+('v0.trim()' if 'Blank' in n else 'v0')+'.is_empty()'
    if n in ('toBoolean','toBooleanStrictOrNull','toBooleanStrict'):
        if n=='toBoolean':return 'v0.eq_ignore_ascii_case("true")'
        err='None' if n.endswith('OrNull') else f.fail('ARGUMENT')
        return 'match v0 {"true"=>Some(true),"false"=>Some(false),_=>{'+err+'}}' if n.endswith('OrNull') else 'match v0 {"true"=>true,"false"=>false,_=>{'+err+'}}'
    if n.startswith('to') and n[2:].removesuffix('OrNull') in NUM and c.args in ([],['Int']):
        base=n[2:].removesuffix('OrNull')
        if base in ('Boolean','Char'):return
        ty=rust(base)
        parse='v0.parse::<'+ty+'>()'
        prefix=''
        if c.args:
            if base in ('Double','Float'):return
            parse=ty+'::from_str_radix(v0,v1 as u32)'
            prefix='if !(2..=36).contains(&v1) {'+f.fail('ARGUMENT')+'} '
        if n.endswith('OrNull'):return prefix+parse+'.ok()'
        return prefix+'match '+parse+' {Ok(x)=>x,Err(_)=>{'+f.fail('ARGUMENT')+'}}'
    if n=='encodeToByteArray' and not c.args:return 'v0.as_bytes().iter().map(|b|*b as i8).collect()'
    if n=='toCharArray' and not c.args:return 'v0.encode_utf16().collect()'
    if n=='repeat' and len(c.args)==1:return 'if v1<0 {'+f.fail('ARGUMENT')+'} v0.repeat(v1 as usize)'
    if n in ('lastIndex','indices'):return 'v0.encode_utf16().count() as i32 - 1' if n=='lastIndex' else '(0, v0.encode_utf16().count() as i32-1)'
    if n in ('count','length') and not c.args:return 'v0.encode_utf16().count() as i32'
    if n=='toCharArray' and c.args and c.args[0]=='CharArray':
        f.modes[1]='MOVE'
        return 'let chars:Vec<_>=v0.encode_utf16().collect();let Some(src)=chars.get(v3 as usize..v4 as usize)else{'+f.fail('INDEX')+'};if v2<0||v2 as usize+src.len()>v1.len(){'+f.fail("INDEX")+'}v1[v2 as usize..v2 as usize+src.len()].copy_from_slice(src);v1'
    if n in ('substring','toCharArray','encodeToByteArray') and c.args and all(p in ('Int','Boolean','IntRange') for p in c.args):
        rng='v1.0 as usize..v1.1.saturating_add(1) as usize' if c.args[0]=='IntRange' else ('v1 as usize..v2 as usize' if len(c.args)>1 else 'v1 as usize..')
        head='let chars:Vec<u16>=v0.encode_utf16().collect();let s=match chars.get('+rng+'){Some(s)=>s,None=>{'+f.fail('INDEX')+'}};'
        if n=='toCharArray':return head+'s.to_vec()'
        head+='let text=match String::from_utf16(s){Ok(s)=>s,Err(_)=>{'+f.fail('ARGUMENT')+'}};'
        return head+('text.into_bytes().into_iter().map(|x|x as i8).collect()' if n=='encodeToByteArray' else 'text')
    # Structures shared with arrays, with explicit Kotlin UTF-16 units. Preserve
    # scalar vs owned String results; a split surrogate cannot become a Rust str.
    if n in ('contains','indexOf','lastIndexOf','plus','minus','toString','sliceArray','sort','sortDescending','isSorted','isSortedDescending'):return
    if c.mutate:return
    original=c.rec
    try:
        c.rec='CharArray'
        body=array_op(f)
    finally:c.rec=original
    if not body:return
    head='let units=v0.encode_utf16().collect::<Vec<u16>>();let v0=&units;'
    if f.owned:
        if n not in ('drop','take','dropLast','takeLast','takeLastWhile','dropLastWhile','takeWhile','dropWhile','filter','filterIndexed','filterNot','reversed','slice'):return
        return head+'let result: Vec<u16>={'+body+'}; match String::from_utf16(&result) {Ok(s)=>s,Err(_)=>{'+f.fail('ARGUMENT')+'}}'
    return head+body

def sequence(f):
    # A terminal operation takes an iterator by value. Never materialize a
    # sequence merely to call a terminal function over it.
    c=f.c
    n=c.name
    f.modes[0]='MOVE'
    if n in ('count','any','none','all'):
        if c.args:
            return {'all':'v0.all(v1)','any':'v0.any(v1)','none':'!v0.any(v1)','count':'v0.filter(|&e|v1(e)).count() as i32'}[n]
        return {'count':'v0.count() as i32','any':'v0.next().is_some()','none':'v0.next().is_none()'}.get(n)
    if n in ('elementAt','getOrNull','elementAtOrNull','elementAtOrElse'):
        value='if v1<0 {None} else {v0.nth(v1 as usize)}'
        if n=='elementAtOrElse':return '('+value+').unwrap_or_else(||v2(v1))'
        if n.endswith('OrNull'):return value
        return 'match ('+value+') {Some(e)=>e,None=>{'+f.fail('INDEX')+'}}'
    if n in ('first','firstOrNull','find','last','lastOrNull','findLast'):
        if n in ('last','lastOrNull','findLast'):
            value='v0.filter(|e|v1(*e)).last()' if c.args else 'v0.last()'
        else:value='v0.find(|e|v1(*e))' if c.args else 'v0.next()'
        if n in ('first','last'):return 'match '+value+' { Some(e)=>e,None=>{'+f.fail('NO_ELEMENT')+'}}'
        return value
    if n in ('indexOfFirst','indexOfLast','indexOf','lastIndexOf','contains'):
        cond='v1(e)' if c.callback else 'e==v1'
        if n=='contains':return 'v0.any(|e|'+cond+')'
        if n in ('lastIndexOf','indexOfLast'):return 'v0.enumerate().filter(|&(_,e)|'+cond+').last().map_or(-1,|(i,_)|i as i32)'
        return 'v0.position(|e|'+cond+').map_or(-1,|i|i as i32)'
    if n in ('toList','toMutableList'):return 'v0.collect()'
    if n=='asIterable':return
    if n in ('allDistinct','allDistinctBy','allEqual','allEqualBy'):
        key='v1(e)' if c.callback else 'e'
        init='let Some(e)=v0.next() else{return true;};let mut it=v0.peekable();if it.peek().is_none(){return true;}'
        if n.startswith('allEqual'):return init+'let first='+key+';it.all(|e|first=='+key+')'
        return init+'let mut seen=vec!['+key+'];it.all(|e|{let k='+key+';if seen.contains(&k){false}else{seen.push(k);true}})'
    if n in ('isSortedBy','isSortedByDescending'):
        sign='<' if n.endswith('Descending') else '>'
        return 'let Some(a)=v0.next()else{return true;};let mut it=v0.peekable();if it.peek().is_none(){return true;}let mut key=v1(a);for b in it{let z=v1(b);if key'+sign+'z{return false;}key=z;}true'
    if n=='average':return 'let (s,n)=v0.fold((0.0,0usize),|(s,n),x|(s+x as f64,n+1)); s/(n as f64)'
    if n in ('single','singleOrNull'):
        seq='v0.filter(|&e|v1(e))' if c.args else 'v0'
        return 'let mut it='+seq+';let x=it.next();if it.next().is_some(){'+('return None' if n.endswith("OrNull") else f.fail('ARGUMENT'))+'}'+('x' if n.endswith('OrNull') else 'match x{Some(e)=>e,None=>{'+f.fail('NO_ELEMENT')+'}}')
    if n.startswith(('maxBy','minBy')):
        sign='>' if n.startswith('max') else '<'
        return ('let Some(mut best)=v0.next() else {'+('return None' if n.endswith('OrNull') else f.fail('NO_ELEMENT'))+'};let mut it=v0.peekable();if it.peek().is_some(){let mut key=v1(best);for e in it{let k=v1(e);if k'+sign+'key{key=k;best=e;}}}'+('Some(best)' if n.endswith('OrNull') else 'best'))
    if n.startswith('reduce'):
        op='v1(' + ('(i+1) as i32,' if 'Indexed' in n else '') + 'acc,e)'
        return 'let Some(mut acc)=v0.next() else {'+('return None' if n.endswith('OrNull') else f.fail('UNSUPPORTED'))+'};for (i,e) in v0.enumerate(){acc='+op+';}'+('Some(acc)' if n.endswith('OrNull') else 'acc')
    if n.startswith('isSorted'):
        expr='v1(a,b)>0' if n.endswith('With') else ('v1(a)' if c.args else 'a')+('<' if 'Descending' in n else '>')+('v1(b)' if c.args else 'b')
        return 'let Some(mut a)=v0.next() else{return true;};for b in v0 {if '+expr+'{return false;}a=b;}true'
    body=array_op(f)
    if body:
        body=body.replace('v0.iter().copied()','v0').replace('for (i,&e) in v0.iter().enumerate()','for (i,e) in v0.enumerate()')
        if 'v0.len()' not in body and 'v0.iter()' not in body:return body

def mapping(f):
    c=f.c;n=c.name
    if n=='asIterable':
        f.modes[0]='MOVE'
        return 'v0'
    if n in ('getOrElseIfMissing','getOrElseIfNull','getOrPut','getOrPutIfNull','getOrPutIfMissing'):
        write=n.startswith('getOrPut')
        if write:f.modes[0]='MUT'
        return 'if let Some(p)=v0.iter().find(|p|p.0==v1){p.1}else{let v=v2();'+('v0.push((v1,v));' if write else '')+'v}'
    if n=='toMap' and c.args:
        f.modes[1]='MOVE'
        return 'for &(k,v) in v0{if let Some(p)=v1.iter_mut().find(|p|p.0==k){p.1=v}else{v1.push((k,v))}}v1'
    if n in ('minusAssign','plusAssign','putAll','remove'):
        f.modes[0]='MUT'
        if c.args[0].startswith('Sequence<'):f.modes[1]='MOVE'
        if n=='remove':return 'v0.iter().position(|p|p.0==v1).map(|i|v0.remove(i).1)'
        if n=='minusAssign':
            if c.args[0] in NUM:return 'v0.retain(|p|p.0!=v1);'
            return ('let v1:Vec<_>=v1.collect();' if f.modes[1]=='MOVE' else '')+'v0.retain(|p|!v1.contains(&p.0));'
        src='v1' if f.modes[1]=='MOVE' else 'std::iter::once(*v1)' if c.args[0].startswith('Pair') else 'v1.iter().copied()'
        return 'for (k,v) in '+src+'{if let Some(p)=v0.iter_mut().find(|p|p.0==k){p.1=v}else{v0.push((k,v))}}'
    if n=='forEach':return 'v0.iter().copied().for_each(v1)'
    if n.startswith('firstNotNullOf'):
        val='v0.iter().copied().find_map(v1)'
        return val if n.endswith('OrNull') else 'match '+val+'{Some(x)=>x,None=>{'+f.fail("NO_ELEMENT")+'}}'
    if n in ('count','any','none','isNotEmpty','isEmpty','all') or n.startswith(('max','min')) and n not in ('minus','minusElement'):
        old=c.rec
        try:
            c.rec='Array<Pair<Int,Int>>'
            return array_op(f)
        finally:c.rec=old
    if n.startswith(('map','filter','flatMap')):
        dest=n.endswith('To')
        if dest:f.modes[1]='MOVE'
        index=2 if dest else 1
        arg='k' if n=='filterKeys' else 'v' if n=='filterValues' else '(k,v)'
        call=f'v{index}({arg})'
        if n.startswith('filter'):code='if '+('!' if 'Not' in n else '')+call+' { out.push((k,v)); }'
        elif n.startswith('mapKeys'):code='let z='+call+';if let Some(p)=out.iter_mut().find(|p|p.0==z){p.1=v}else{out.push((z,v))}'
        elif n.startswith('mapValues'):code='out.push((k,'+call+'));'
        elif n.startswith('flatMap'):code='out.extend('+call+');'
        elif n.startswith('mapNotNull'):code='if let Some(z)='+call+'{out.push(z);}'
        else:code='out.push('+call+');'
        return 'let mut out:'+rust(c.out)+'='+('v1' if dest else 'Vec::new()')+';for &(k,v) in v0{'+code+'}out'
    if n in ('get','contains','containsKey','containsValue','getValue','getOrElse'):
        if n=='containsValue':return 'v0.iter().any(|x| x.1==v1)'
        find='v0.iter().find(|p|p.0==v1)'
        if n in ('contains','containsKey'):return find+'.is_some()'
        if n=='getValue':return 'match '+find+'{Some(p)=>p.1,None=>{'+f.fail("NO_ELEMENT")+'}}'
        return find+'.map(|p|p.1)'+('.unwrap_or_else(v2)' if n=='getOrElse' else '')
    if n in ('toList','toMutableMap','toMap') and not c.args:return 'v0.to_vec()'
    if n=='plus':
        vals='std::iter::once(*v1)' if c.args[0].startswith('Pair') else 'v1.iter().copied()'
        if c.args[0].startswith('Sequence<'):
            f.modes[1]='MOVE'
            vals='v1'
        return 'let mut r=v0.to_vec(); for (k,v) in '+vals+'{if let Some(p)=r.iter_mut().find(|p|p.0==k){p.1=v}else{r.push((k,v))}} r'
    if n=='minus':
        start=''
        if c.args[0].startswith('Sequence<'):
            f.modes[1]='MOVE'
            start='let v1:Vec<_>=v1.collect();'
        return start+'v0.iter().copied().filter(|(k,_)|'+('*k!=v1' if c.args[0]=='Int' else '!v1.contains(k)')+').collect()'

def mutable(f):
    c=f.c;n=c.name
    if c.mutate:f.modes[0]='MUT'
    start=''
    if c.args and c.args[0].startswith('Sequence<'):
        f.modes[1]='MOVE'
        start='let seq:Vec<_>=v1.collect();let v1=&seq;'
    if c.head=='Set':
        if n in ('plusElement','minusElement'):
            return 'let mut r=v0.to_vec();if !r.contains(&v1){r.push(v1);}r' if n=='plusElement' else 'v0.iter().copied().filter(|&x|x!=v1).collect()'
        if n in ('minus','plus'):
            if c.args==['Int']:return ('let mut r=v0.to_vec(); if !r.contains(&v1){r.push(v1);}r' if n=='plus'
                else 'v0.iter().copied().filter(|x|*x!=v1).collect()')
            return start+('let mut r=v0.to_vec();for &v in v1{if !r.contains(&v){r.push(v);}} r' if n=='plus'
                else 'v0.iter().copied().filter(|x|!v1.contains(x)).collect()')
        return
    if n in ('removeFirst','removeLast','removeFirstOrNull','removeLastOrNull'):
        val='v0.pop()' if 'Last' in n else 'if v0.is_empty(){None}else{Some(v0.remove(0))}'
        return val if n.endswith("OrNull") else 'match ('+val+'){Some(v)=>v,None=>{'+f.fail("NO_ELEMENT")+'}}'
    if n in ('removeAll','retainAll'):
        cond='v1(*x)' if c.callback else 'v1.contains(x)'
        return start+'let len=v0.len();v0.retain(|x|'+('!' if n=='removeAll' else '')+cond+');len!=v0.len()'
    if n in ('plusAssign','minusAssign','addAll'):
        f.modes[0]='MUT'
        if n=='minusAssign':return 'if let Some(i)=v0.iter().position(|x|*x==v1){v0.remove(i);}' if c.args==['Int'] else start+'v0.retain(|x|!v1.contains(x));'
        if c.args==['Int']:return 'v0.push(v1);'
        return start+'v0.extend_from_slice(v1);'+('!v1.is_empty()' if n=='addAll' else '')
    if n=='remove':
        if c.out=='Boolean':return 'if let Some(i)=v0.iter().position(|e|*e==v1){v0.remove(i);true}else{false}'
        return 'if v1<0 || v1 as usize>=v0.len(){'+f.fail("INDEX")+'} v0.remove(v1 as usize)'
    if n=='asReversed':
        f.modes[0]='MOVE'
        return 'v0.reverse();v0'
    if n in ('sortBy','sortByDescending'):
        return stable_sort(f)
    if n in ('fill','sort','sortDescending','sortWith','reverse'):return array_op(f)

def factory(f):
    c=f.c;n=c.name
    if not c.args:return 'Vec::new()'
    if n in ('List','MutableList'):
        return 'if v0<0{'+f.fail("ARGUMENT")+'}(0..v0).map(v1).collect()'
    if c.varargs:
        if n in ('listOf','mutableListOf','arrayListOf'):return 'v0.to_vec()'
        if n in ('setOf','mutableSetOf','hashSetOf','linkedSetOf'):return 'let mut s=Vec::new();for &x in v0{if !s.contains(&x){s.push(x);}}s'
        if n in ('mapOf','mutableMapOf','hashMapOf','linkedMapOf'):
            order=''
            if n=='hashMapOf':
                order='let mask=(v0.len()+v0.len()/3+1).next_power_of_two()-1;out.sort_by_key(|&(k,_)|{let h=k as u32;(h^(h>>16)) as usize & mask});'
            return 'let mut out:Vec<(i32,i32)>=Vec::new();for &(k,v) in v0{if let Some(p)=out.iter_mut().find(|p|p.0==k){p.1=v;}else{out.push((k,v));}}'+order+'out'
        if n=='listOfNotNull':return 'v0.iter().copied().flatten().collect()'
        if n=='setOfNotNull':return 'let mut s=Vec::new();for &x in v0.iter().flatten(){if !s.contains(&x){s.push(x);}}s'
        return
    if n in ('listOf','setOf','mapOf'):return 'vec!['+('*v0' if c.args[0].startswith('Pair') else 'v0')+']'
    if n in ('listOfNotNull','setOfNotNull'):return 'v0.iter().copied().collect()'

def random_ops(f):
    c=f.c
    prefix=''
    if c.args==['Random']:f.modes[1]='MUT'
    else:
        prefix='use std::hash::BuildHasher;let v1=&mut __krs_seed(std::collections::hash_map::RandomState::new().hash_one(()) as i64);'
    if c.rec.endswith('Range'):
        f.modes[0]='COPY'
        size='(v0.1 as i128-v0.0 as i128+1) as u128'
        pick='__krs_draw_range(v1,'+size+','+('true' if 'Long' in c.rec else 'false')+')'
        value='(v0.0 as i128+'+pick+' as i128) as '+rust(c.rec[:-5])
        if c.name.endswith('OrNull'):return prefix+'if v0.0>v0.1{None}else{Some('+value+')}'
        return prefix+'if v0.0>v0.1{'+f.fail("NO_ELEMENT")+'}'+value
    if c.name in ('shuffle','shuffled'):
        loops='for i in (1..v0.len()).rev(){let j=__krs_draw(v1,i+1);v0.swap(i,j);}'
        if c.name=='shuffle':
            f.modes[0]='MUT'
            return prefix+loops
        if c.head=='Sequence':
            f.modes[0]='MOVE'
            if c.args:f.modes[1]='MOVE'
            else:prefix=prefix.replace('let v1=&mut ', 'let mut v1=')
            f.outputType='impl Iterator<Item=i32>'
            return prefix+'let mut source=Some(v0);let mut buf=vec![];std::iter::from_fn(move ||{if let Some(it)=source.take(){buf.extend(it);}if buf.is_empty(){return None;}let i=__krs_draw(&mut v1,buf.len());Some(buf.swap_remove(i))})'
        return prefix+'let mut v0=v0.to_vec();'+loops+'v0'
    if c.head=='Sequence':
        f.modes[0]='MOVE'
        val='{let mut choice=None;for (i,e) in v0.enumerate(){if __krs_draw(v1,i+1)==0 {choice=Some(e);}}choice}'
    else:val='if v0.is_empty(){None}else{Some(v0[__krs_draw(v1,v0.len())])}'
    if c.rec in ('String','CharSequence'):val='{let v0:Vec<u16>=v0.encode_utf16().collect();'+val+'}'
    if c.name=='randomOrNull':return prefix+val
    return prefix+'match ('+val+'){Some(x)=>x,None=>{'+f.fail("NO_ELEMENT")+'}}'

def range_ops(f):
    c=f.c
    f.modes=['COPY']*len(c.inputs)
    if c.name=='until':
        ty=rust(c.out[:-5])
        return f'let end=v1 as {ty};if end=={ty}::MIN {{(1,0)}} else {{(v0 as {ty},end-1)}}'
    if c.name=='coerceIn':return 'if v1.0>v1.1{'+f.fail("ARGUMENT")+'}v0.clamp(v1.0,v1.1)'
    if c.name=='contains':
        ty=c.rec.split('<')[1][:-1] if '<' in c.rec else c.rec[:-5]
        test='<' if c.head=='OpenEndRange' else '<='
        if ty in ('Float','Double') or c.args[0] in ('Float','Double'):
            return 'let k=v1 as f64;(v0.0 as f64)<=k && k'+test+'(v0.1 as f64)'
        return 'let k=v1 as i128;(v0.0 as i128)<=k && k'+test+'(v0.1 as i128)'
    element='v0.0' if c.name.startswith('first') else 'v0.1'
    if c.name.endswith('OrNull'):return '(v0.0<=v0.1).then_some('+element+')'
    return 'if v0.0>v0.1{'+f.fail("NO_ELEMENT")+'}'+element
def progression(f):
    c=f.c;n=c.name
    f.modes=['COPY']*len(c.inputs)
    if n=='downTo':
        t=rust(c.out[:-11])
        return f'(v0 as {t},v1 as {t},-1i64)'
    if n=='reversed':return '(v0.1,v0.0,-v0.2)'
    empty='(v0.2>0 && v0.0>v0.1) || (v0.2<0 && v0.0<v0.1)'
    if n=='step':
        t=rust(c.rec[:-11])
        return 'if v1<=0{'+f.fail('ARGUMENT')+'}let step=if v0.2<0 {-(v1 as i64)} else {v1 as i64};let a=v0.0 as i128;let b=v0.1 as i128;let last=if '+empty+'{v0.1}else{(b-(b-a)%(step as i128)) as '+t+'};(v0.0,last,step)'
    value='v0.0' if n.startswith('first') else 'v0.1'
    if n.startswith(('first','last')):
        if n.endswith('OrNull'):return 'if '+empty+' {None}else{Some('+value+')}'
        return 'if '+empty+'{'+f.fail('NO_ELEMENT')+'}'+value

def lazy_ops(f):
    c=f.c;n=c.name
    f.outputType="impl Iterator<Item="+rust(vec_type(c.out))+">"
    if n in ('emptySequence','sequenceOf'):
        if c.varargs:
            f.modes[0]='MOVE'
            return 'v0.into_iter()'
        return 'std::iter::once(v0)' if c.args else 'std::iter::empty()'
    if n=='asSequence':
        if c.rec in ('String','CharSequence'):return 'v0.encode_utf16()'
        if c.head in ('Array','List','Collection','Iterable','Map') or c.rec in ARRAYS:return 'v0.iter().copied()'
    if c.head!='Sequence':return
    for i,t in enumerate(c.inputs):
        if i in c.callback or t.startswith('Sequence<'):f.modes[i]='MOVE'
    if n in ('asSequence','constrainOnce'):return 'v0'
    if n=='withIndex':return 'v0.enumerate().map(|(i,e)|(i as i32,e))'
    if n in ('map','mapNotNull','mapIndexed','mapIndexedNotNull','flatMap','flatMapIndexed'):
        if c.args[0].endswith('Sequence<Int>'):return
        op='flat_map' if n.startswith('flat') else 'filter_map' if 'NotNull' in n else 'map'
        return 'v0'+('.enumerate().'+op+'(move |(i,e)|v1(i as i32,e))' if 'Indexed' in n else '.'+op+'(v1)')
    if n=='onEach':return 'v0.inspect(move |&e|v1(e))'
    if n=='onEachIndexed':return 'v0.enumerate().map(move |(i,e)|{v1(i as i32,e);e})'
    if n in ('filter','filterNot'):return 'v0.filter(move |&x|'+('!' if n=='filterNot' else '')+'v1(x))'
    if n=='filterIndexed':return 'v0.enumerate().filter_map(move |(i,e)|v1(i as i32,e).then_some(e))'
    if n in ('drop','take'):
        return 'if v1<0{'+f.fail('ARGUMENT')+'}v0.'+('skip' if n=='drop' else 'take')+'(v1 as usize)'
    if n in ('dropWhile','takeWhile'):
        return 'v0.'+('skip' if n.startswith('drop') else 'take')+'_while(move |&e|v1(e))'
    if n=='zip':return 'v0.zip(v1)'+('.map(move |(a,b)|v2(a,b))' if c.callback else '')
    if n=='zipWithNext':
        return 'let mut last=None;v0.filter_map(move |e|last.replace(e).map(|a|'+('v1' if c.callback else '')+'(a,e)))'
    if n.startswith(('runningFold','scan')):
        return 'let mut a=v1; std::iter::once(a).chain(v0.enumerate().map(move |(i,e)|{a=v2('+('i as i32,' if 'Indexed' in n else '')+'a,e);a}))'
    if n.startswith('runningReduce'):
        return 'let mut last=None;v0.enumerate().map(move |(i,e)|{let z=last.map_or(e,|a|v1('+('i as i32,' if 'Indexed' in n else '')+'a,e));last=Some(z);z})'
    if n.startswith('distinct'):
        key='v1(e)' if c.callback else 'e'
        return 'let mut seen=Vec::new();v0.filter(move |&e|{let k='+key+';if seen.contains(&k){false}else{seen.push(k);true}})'
    if n in ('plus','plusElement'):
        return 'v0.chain('+('std::iter::once(v1)' if c.args[0] in NUM else 'v1' if c.args[0].startswith('Sequence<') else 'v1.iter().copied()')+')'
    if n in ('minus','minusElement'):
        if c.args[0] in NUM:return 'let mut removed=false;v0.filter(move |&e|{if !removed && e==v1{removed=true;false}else{true}})'
        if c.args[0].startswith('Sequence<'):
            return 'let mut it=Some(v1); let mut blocked=Vec::new(); v0.filter(move |e|{if let Some(omit)=it.take(){blocked.extend(omit);} !blocked.contains(e)})'
        return 'v0.filter(move |e|!v1.contains(e))'
    if n in ('sorted','sortedDescending','sortedWith','sortedBy','sortedByDescending'):
        if c.args:
            sorted_body=stable_sort(f).replace('let mut a=v0.to_vec();','let mut a:Vec<_>=v0.collect();')
            return 'std::iter::once_with(move ||{let values={'+sorted_body+'};values.into_iter()}).flatten()'
        compare='v1(*a,*b).cmp(&0)' if n=='sortedWith' else 'v1(*a).cmp(&v1(*b))' if c.args else 'a.cmp(b)'
        if n.endswith('Descending'):compare+='.reverse()'
        return 'std::iter::once_with(move ||{let mut a:Vec<_>=v0.collect();a.sort_by(|a,b|'+compare+');a.into_iter()}).flatten()'
    if n in ('chunked','windowed'):
        step='v2' if n=='windowed' else 'v1'
        partial='v3' if n=='windowed' else 'true'
        item='v%d(chunk)'%max(c.callback) if c.callback else 'chunk'
        return 'if v1<=0||'+step+'<=0{'+f.fail('ARGUMENT')+'} let mut buf=std::collections::VecDeque::new();let mut advance=0;std::iter::from_fn(move ||{for _ in 0..advance {buf.pop_front().or_else(||v0.next())?;}while buf.len()<v1 as usize{if let Some(e)=v0.next(){buf.push_back(e)}else{break;}}if buf.is_empty()||(!'+partial+'&&buf.len()<v1 as usize){return None;}advance='+step+';let chunk=buf.iter().copied().collect::<Vec<_>>();Some('+item+')})'
def core_ops(f):
    c=f.c;n=c.name
    if c.varargs:return 'v0.to_vec()'
    if n=='emptyArray':return 'Vec::new()'
    if n=='arrayOfNulls':return 'if v0<0{'+f.fail('ARGUMENT')+'}vec![None;v0 as usize]'
    if n=='repeat':return 'for i in 0..v0{v1(i);}'
    if n=='toList':return 'vec![v0.0,v0.1]'
    if n in ('takeIf','takeUnless'):return ('(!v1(v0))' if n=='takeUnless' else 'v1(v0)')+'.then_some(v0)'

def optional_ops(f):
    c=f.c;n=c.name
    if n in ('isNullOrEmpty','isNullOrBlank'):
        return 'v0.as_ref().is_none_or(|a|a'+('.trim()' if n=='isNullOrBlank' else '')+'.is_empty())'
    if n=='orEmpty':
        f.modes[0]='MOVE'
        return 'v0.unwrap_or_default()'
    if c.head=='Sequence':
        if n=='requireNoNulls':return
        f.modes[0]='MOVE';it='v0'
        if n=='filterNotNull':
            f.outputType='impl Iterator<Item=i32>'
            return 'v0.flatten()'
    else:it='v0.iter().copied()'
    if n=='requireNoNulls':
        f.modes[0]='MOVE'
        return 'match v0.into_iter().collect::<Option<Vec<_>>>(){Some(x)=>x,None=>{'+f.fail('ARGUMENT')+'}}'
    if n=='filterNotNull':return it+'.flatten().collect()'
    if n=='filterNotNullTo':
        f.modes[1]='MOVE'
        return 'v1.extend('+it+'.flatten());v1'

def atomic_ops(f):
    c=f.c;n=c.name
    if c.rec=='_':
        return 'if v0<0{'+f.fail('ARGUMENT')+'}(0..v0).map(|i|'+rust(c.out[:-5])+'::new(v1(i))).collect()'
    arr=c.rec.endswith('Array')
    # Kotlin's strong atomic operations use sequential consistency. A retried
    # transformation recomputes the replacement using the observed value.
    out='use std::sync::atomic::Ordering::SeqCst;'
    out+='let a=match v0.get(v1 as usize){Some(cell)=>cell,None=>{'+f.fail('INDEX')+'}};' if arr else 'let a=v0;'
    if n in ('plusAssign','minusAssign'):
        return out+'a.fetch_'+('add' if n=='plusAssign' else 'sub')+'(v1,SeqCst);'
    if c.callback:
        value='old' if n.startswith('fetchAnd') else 'next' if 'AndFetch' in n else '()'
        return out+'let mut old=a.load(SeqCst);loop{let next=v%d(old);'%max(c.callback)+'match a.compare_exchange(old,next,SeqCst,SeqCst){Ok(_)=>break '+value+',Err(observed)=>old=observed}}'
    op='sub' if 'decrement' in n.lower() else 'add'
    return out+'a.fetch_'+op+'(1,SeqCst)'+('' if n.startswith('fetchAnd') else '.wrapping_'+op+'(1)')
def stable_sort(f):
    c=f.c
    if c.out=='Unit' and not c.mutate:return
    if c.mutate:f.modes[0]='MUT'
    cmp='v1(a,b).cmp(&0)' if c.comparators else 'v1(b).cmp(&v1(a))' if 'Descending' in c.name else 'v1(a).cmp(&v1(b))'
    start='let mut a=v0.to_vec();let items=&mut a[..];' if not c.mutate else 'let items=&mut v0[..];'
    if len(c.args)==3:
        start='if v2<0||v3 as usize>v0.len(){'+f.fail('INDEX')+'}if v2>v3{'+f.fail("ARGUMENT")+'}let items=&mut v0[v2 as usize..v3 as usize];'
    # Detect a monotone run, then binary-insert its short tail. Preserve the
    # order of equal elements, including the first descending run.
    return start+'let mut cmp=|a,b|'+cmp+''';
    let len=items.len();
    if len>=32 {items.sort_by(|a,b|cmp(*a,*b));}
    else if len>1 {
        let down=cmp(items[1],items[0]).is_lt();
        let mut end=2;
        while end<len && cmp(items[end],items[end-1]).is_lt()==down{end+=1;}
        if down{items[..end].reverse();}
        for i in end..len{
            let mut lo=0;let mut hi=i;
            while lo<hi{
                let mid=(lo+hi)/2;
                if cmp(items[i],items[mid]).is_lt(){hi=mid;}else{lo=mid+1;}
            }
            items[lo..=i].rotate_right(1);
        }
    }'''+('' if c.mutate else 'a')

def decode(f):
    c=f.c
    f.owned=True
    start='let data=v0.as_slice();'
    if c.args:start='let Some(data)=v0.get(v1 as usize..v2 as usize)else{'+f.fail("INDEX")+'};'
    if c.rec=='CharArray':return start+'match String::from_utf16(data){Ok(t)=>t,Err(_)=>{'+f.fail('ARGUMENT')+'}}'
    start+='let bytes:Vec<u8>=data.iter().map(|&x|x as u8).collect();'
    if c.args:start+='if v3 && std::str::from_utf8(&bytes).is_err(){'+f.fail("ARGUMENT")+'}'
    return start+'String::from_utf8_lossy(&bytes).into_owned()'

def string_ops(f):
    c=f.c;n=c.name
    units='let chars:Vec<u16>=v0.encode_utf16().collect();'
    if n=='asIterable':return 'v0.encode_utf16().collect()'
    def string(z):
        return 'match String::from_utf16('+z+'){Ok(s)=>s,Err(_)=>{'+f.fail("ARGUMENT")+'}}'
    if n in ('removePrefix','removeSuffix','removeSurrounding'):
        if n!='removeSurrounding':
            return 'v0.strip_'+('prefix' if n.endswith('Prefix') else 'suffix')+'(v1).unwrap_or(v0).to_owned()'
        return 'v0.strip_prefix(v1).and_then(|s|s.strip_suffix('+('v2' if len(c.args)>1 else 'v1')+')).unwrap_or(v0).to_owned()'
    if n=='hasSurrogatePairAt':
        return units+'v1>=0 && chars.get(v1 as usize..v1 as usize+2).is_some_and(|p|(0xd800..=0xdbff).contains(&p[0]) && (0xdc00..=0xdfff).contains(&p[1]))'
    if n in ('padStart','padEnd'):
        return 'if v1<0{'+f.fail('ARGUMENT')+'}'+units+'let pad=vec![v2;(v1 as usize).saturating_sub(chars.len())];'+string('&['+('pad,chars' if n=='padStart' else 'chars,pad')+'].concat()')
    if n in ('removeRange','replaceRange','subSequence'):
        a,b,last=('v1.0','v1.1.saturating_add(1)','v2') if c.args[0]=='IntRange' else ('v1','v2','v3')
        start=units+'let a='+a+' as usize;let b='+b+' as usize;if a>b||b>chars.len(){'+f.fail('INDEX')+'}'
        if n=='subSequence':return start+string('&chars[a..b]')
        if n=='removeRange' and c.args[0]=='Int':start='if v1==v2{return Ok(v0.to_owned());}'+start
        return start+'let mut result=chars[..a].to_vec();'+('result.extend('+last+'.encode_utf16());' if n=='replaceRange' else '')+'result.extend_from_slice(&chars[b..]);'+string('&result')
    if n in ('trim','trimStart','trimEnd') and c.callback:
        left='while lo<hi && v1(chars[lo]){lo+=1;}' if n!='trimEnd' else ''
        right='while lo<hi && v1(chars[hi-1]){hi-=1;}' if n!='trimStart' else ''
        return units+'let mut lo=0;let mut hi=chars.len();'+left+right+string('&chars[lo..hi]')
    if n in ('substringAfter','substringBefore','substringAfterLast','substringBeforeLast',
             'replaceAfter','replaceBefore','replaceAfterLast','replaceBeforeLast'):
        start='let sep=v1;' if c.args[0]!='Char' else 'let sep=match char::from_u32(v1 as u32){Some(c)=>c,None=>return v'+str(len(c.args))+'.to_owned()};'
        split='rsplit_once' if 'Last' in n else 'split_once'
        if n.startswith('substring'):part='a.to_owned()' if 'Before' in n else 'b.to_owned()'
        else:part='format!("{}{}{}",v2,sep,b)' if 'Before' in n else 'format!("{}{}{}",a,sep,v2)'
        return start+'match v0.'+split+'(sep){Some((a,b))=>'+part+',None=>v'+str(len(c.args))+'.to_owned()}'
    if n=='zip':
        rest='.map(|(a,b)|v2(a,b))' if c.callback else ''
        return 'v0.encode_utf16().zip(v1.encode_utf16())'+rest+'.collect()'
    if n in ('startsWith','endsWith','contains','regionMatches','indexOf','lastIndexOf','indexOfAny','lastIndexOfAny','compareTo','commonSuffixWith','commonPrefixWith') and not c.varargs:
        return search_ops(f,units)

def search_ops(f,units):
    c=f.c;n=c.name;params=c.args
    if not params or params[-1]!='Boolean':return
    pre=units+'let insensitive=v'+str(len(params))+''';
    let fold=|x:u16|->u16{if !insensitive{return x;}
        char::from_u32(x as u32).and_then(|c|{
            let mut up=c.to_uppercase();let u=up.next()?;
            let chosen=if up.next().is_some(){c}else{u};
            chosen.to_lowercase().next().and_then(|it|u16::try_from(it as u32).ok())
        }).unwrap_or(x)};
    let same=|a:&[u16],b:&[u16]|a.len()==b.len()&&a.iter().zip(b).all(|(&x,&y)|fold(x)==fold(y));'''
    if n=='regionMatches':
        return pre+'''if v1<0||v3<0||v4<0{return false;}
        let other:Vec<u16>=v2.encode_utf16().collect();
        match (chars.get(v1 as usize..v1 as usize+v4 as usize),other.get(v3 as usize..v3 as usize+v4 as usize)){
          (Some(a),Some(b))=>same(a,b),_=>false}'''
    if params[0]=='CharArray':pre+='let needle=v1;'
    elif params[0]=='Char':pre+='let needle=&[v1];'
    elif params[0] in ('String','CharSequence'):pre+='let needle=&v1.encode_utf16().collect::<Vec<_>>();'
    else:return
    if n=='compareTo':
        return pre+'for (&a,&b) in chars.iter().zip(needle){let d=fold(a) as i32-fold(b) as i32;if d!=0{return d;}}chars.len() as i32-needle.len() as i32'
    if n in ('commonSuffixWith','commonPrefixWith'):
        end=n=='commonSuffixWith'
        part='&chars[chars.len()-len..]' if end else '&chars[..len]'
        reverse='.rev()' if end else ''
        return pre+'let len=chars.iter()'+reverse+'.zip(needle.iter()'+reverse+').take_while(|(a,b)|fold(**a)==fold(**b)).count();let mut part='+part+';'+('if part.first().is_some_and(|c|(0xdc00..=0xdfff).contains(c)){part=&part[1..];}' if end else 'if part.last().is_some_and(|c|(0xd800..=0xdbff).contains(c)){part=&part[..part.len()-1];}')+'String::from_utf16_lossy(part)'
    if n.endswith('Any'):
        pred='needle.iter().any(|&e|fold(e)==fold(chars[i]))'
        limit='0..chars.len()'
    else:
        pre+='let matches=|i:usize|chars.get(i..i+needle.len()).is_some_and(|s|same(s,needle));'
        pred='matches(i)';limit='0..=chars.len()'
    if n=='startsWith':return pre+('v2>=0 && matches(v2 as usize)' if len(params)==3 else 'matches(0)')
    if n=='endsWith':return pre+'chars.len()>=needle.len() && matches(chars.len()-needle.len())'
    if n=='contains':return pre+'('+limit+').any(matches)'
    if len(params)!=3:return
    desc=n.startswith('last')
    return pre+'('+limit+')'+('.rev()' if desc else '')+'.find(|&i|(i as i32)'+('<=' if desc else '>=')+'v2 && '+pred+').map_or(-1,|i|i as i32)'
def builder_ops(f):
    c=f.c;n=c.name
    f.modes[0]='MUT'
    head='let mut units:Vec<u16>=v0.encode_utf16().collect();'
    if n=='clear':return 'v0.clear();v0'
    if n in ('append','appendLine','appendRange','insert','insertRange'):
        offset=2 if n.startswith('insert') else 1
        if not c.args:part='Vec::<u16>::new()'
        else:
            arg='v'+str(offset)
            t=c.inputs[offset]
            if t=='Char':part='vec!['+arg+']'
            elif t=='CharArray':part=arg+'.to_vec()'
            elif t in ('String','CharSequence'):part=arg+'.encode_utf16().collect::<Vec<_>>()'
            elif t in ('Double','Float'):part='format!("{:?}",'+arg+').encode_utf16().collect::<Vec<_>>()'
            else:part=arg+'.to_string().encode_utf16().collect::<Vec<_>>()'
        head+='let data='+part+';'
        if len(c.inputs)>offset+1:
            head+='let Some(data)=data.get(v%d as usize..v%d as usize) else {'%(offset+1,offset+2)+f.fail("INDEX")+'};'
        if n.startswith('insert'):
            head+='if v1<0||v1 as usize>units.len(){'+f.fail('INDEX')+'}units.splice(v1 as usize..v1 as usize,data.iter().copied());'
        else:head+='units.extend_from_slice(&data);'
        if n=='appendLine':head+='units.push(10);'
    elif n in ('deleteAt','set'):
        head+='if v1<0 || v1 as usize>=units.len(){'+f.fail('INDEX')+'}'+('units.remove(v1 as usize);' if n=='deleteAt' else 'units[v1 as usize]=v2;')
    elif n in ('deleteRange','setRange'):
        head+='if v1<0||v2<v1||v1 as usize>units.len(){'+f.fail('INDEX')+'}let end=(v2 as usize).min(units.len());'
        head+='units.splice(v1 as usize..end,'+('v3.encode_utf16()' if n=='setRange' else 'std::iter::empty()')+');'
    else:return
    return head+'*v0=match String::from_utf16(&units){Ok(t)=>t,Err(_)=>{'+f.fail('ARGUMENT')+'}};'+('v0' if c.out=='StringBuilder' else '()')
@lru_cache
def unicode_data():
    result={}
    for row in (DIR/'unicode.tsv').read_text().splitlines():
        name,a,b,v=row.split('\t')
        result.setdefault(name,[]).append('('+a+','+b+','+v+')')
    return result

def char_ops(f):
    c=f.c;n=c.name
    def table(name):
        values=','.join(unicode_data()[name])
        return 'let '+name+'=|unit:u16|{const R:&[(u16,u16,i32)]=&['+values+'];let i=R.partition_point(|&(_,end,_)|end<unit);R.get(i).filter(|&&(start,_,_)|start<=unit).map_or(0,|e|e.2)};'
    if n in unicode_data() and n.startswith("is"):
        return table(n)+n+'(v0)!=0'
    mapper={'uppercaseChar':'upper','lowercaseChar':'lower','titlecaseChar':'title','toLowerCase':'lower','toUpperCase':'upper'}.get(n)
    if mapper:return table(mapper)+'(v0 as i32+'+mapper+'(v0)) as u16'
    if n=='equals':
        return table('upper')+table('lower')+'let fold=|x:u16|{let up=(x as i32+upper(x)) as u16;up as i32+lower(up)};v0==v1||(v2&&fold(v0)==fold(v1))'
    if n in ('uppercase','lowercase','titlecase'):
        f.owned=True
        start='let Some(ch)=char::from_u32(v0 as u32) else{'+f.fail('ARGUMENT')+'};'
        if n=='titlecase':
            return start+table('title')+'let mut it=ch.to_uppercase();let first=it.next().unwrap();let tail:String=it.collect();if tail.is_empty(){char::from_u32((v0 as i32+title(v0)) as u32).unwrap().to_string()}else if v0==329{ch.to_uppercase().collect()}else{format!("{}{}",first,tail.to_lowercase())}'
        return start+'ch.to_'+n+'().collect()'
    if n in ('digitToChar','digitToInt','digitToIntOrNull'):
        radix='v1' if c.args else '10i32'
        head='let base='+radix+';'
        if c.args:head+='if !(2..=36).contains(&base){'+f.fail('ARGUMENT')+'}'
        if n=='digitToChar':return head+'if v0<0||v0>=base{'+f.fail('ARGUMENT')+'}b"0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ"[v0 as usize] as u16'
        head+=table('digit')+'let d=digit(v0)-1;'
        if n.endswith('OrNull'):return head+'(0..base).contains(&d).then_some(d)'
        return head+'if !(0..base).contains(&d){'+f.fail('ARGUMENT')+'}d'
def nested_ops(f):
    c=f.c
    seq=c.head=='Sequence'
    if seq:f.modes[0]='MOVE'
    it='v0' if seq else 'v0.iter().copied()'
    if c.name=='unzip':return it+'.unzip()'
    if c.name=='flatten':
        if seq:
            f.outputType='impl Iterator<Item=i32>'
            return 'v0.flatten()'
        return 'v0.iter().flatten().copied().collect()'
    if c.args:f.modes[1]='MOVE'
    return 'let mut out:Vec<(i32,i32)>='+('v1' if c.args else 'Vec::new()')+';for (k,v) in '+it+'{if let Some(p)=out.iter_mut().find(|p|p.0==k){p.1=v;}else{out.push((k,v));}}out'
