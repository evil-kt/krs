"""Safe Rust implementations for standard types with platform-dependent behavior."""
from model import rust, NUM, ARRAYS

VALUE_TYPES={'CodePoint','CodePointRange','CodePointProgression','CharCategory','Duration','DurationUnit','Instant','HexFormat'}

def supplemental(f):
    c=f.c
    for i,t in enumerate(c.inputs):
        if t.rstrip('?') in VALUE_TYPES:f.modes[i]='COPY'
    if c.name in ('ifEmpty','ifBlank') and c.head=='T':
        if c.rec=='String':
            f.owned=True
            return 'if v0'+('.trim()' if c.name=='ifBlank' else '')+'.is_empty(){v1().to_owned()}else{v0.to_owned()}'
        f.modes[0]='MOVE'
        return 'if v0.is_empty(){v1()}else{v0}'
    if c.name in ('onEach','onEachIndexed') and c.head=='T':
        if c.rec=='String':
            f.owned=True
            it='v0.encode_utf16()'
        else:
            it='v0.iter().copied()';f.modes[0]='MOVE'
        return 'for (i,e) in '+it+'.enumerate(){v1('+('i as i32,' if 'Indexed' in c.name else '')+'e);}'+('v0.to_owned()' if f.owned else 'v0')
    if c.rec=='Array<Int>?' and c.name.startswith('content'):
        if c.name.endswith('Equals'):return 'v0==v1'
        if c.name.endswith('HashCode'):return 'v0.as_ref().map_or(0,|items|items.iter().fold(1i32,|h,x|h.wrapping_mul(31).wrapping_add(*x)))'
        f.owned=True
        return 'v0.as_ref().map_or_else(||"null".to_owned(),|v|format!("{:?}",v))'
    if c.row['package']=='kotlin.ranges':
        if c.name in ('rangeTo','rangeUntil'):return '(v0,v1)'
        if c.name=='contains' and c.rec=='IntRange' and c.args==['Int?']:
            f.modes[1]='COPY'
            return 'v1.is_some_and(|x|v0.0<=x&&x<=v0.1)'
        if c.name=='coerceIn' and c.args==['Int?','Int?']:
            f.modes=['COPY']*3
            return 'let lo=v1.unwrap_or(i32::MIN);let hi=v2.unwrap_or(i32::MAX);if lo>hi{'+f.fail('ARGUMENT')+'}v0.clamp(lo,hi)'
    if c.row['package']=='kotlin':
        if c.name in ('UByteArray','UIntArray','ULongArray','UShortArray'):
            return 'if v0<0{'+f.fail("ARGUMENT")+'}(0..v0).map(v1).collect()'
        if c.name in ('checkNotNull','requireNotNull','check','require') and (len(c.inputs)>1 or c.inputs[0].endswith('?')):
            error=f.fail('STATE' if c.name.startswith('check') else 'ARGUMENT')
            if len(c.inputs)>1:error=error.replace('message:"'+c.name+' failed"','message:v1()')
            if c.name.endswith('NotNull'):
                f.modes[0]='COPY'
                return 'match v0{Some(x)=>x,None=>{'+error+'}}'
            return 'if !v0{'+error+'}'
    if c.name=='compareValues' and c.args==['Int?','Int?']:
        f.modes=['COPY','COPY']
        return 'v0.cmp(&v1) as i32'
    if c.name in ('maxOf','minOf') and c.varargs and c.comparators:
        return 'v1.iter().copied().fold(v0,|a,b|if v2(a,b)'+('>=' if c.name=='maxOf' else '<=')+'0{a}else{b})'
    if c.row['package']=='kotlin.text.unicode':return unicode_ops(f)
    if c.rec=='Random':return random_ops(f)
    if c.row['package']=='kotlin.time':return time_ops(f)
    if c.row['package']=='kotlin.text':return text_ops(f)
    return collections_ops(f)

def collections_ops(f):
    c=f.c;n=c.name
    if c.row['package']!='kotlin.collections':return
    if n=='indices' and c.head=='Collection':return '(0i32,v0.len() as i32-1)'
    if n.startswith('as') and c.rec in ARRAYS and c.out in ARRAYS:
        f.modes[0]='MOVE'
        return 'v0.into_iter().map(|e|e as '+rust(ARRAYS[c.out])+').collect()'
    if n=='copy' and c.head=='Map.Entry':return '*v0'
    if n in ('filterIsInstance','filterIsInstanceTo'):
        if c.args:
            f.modes[1]='MOVE'
            return 'v1.extend_from_slice(v0);v1'
        return 'v0.to_vec()'
    if n in ('binarySearch','binarySearchBy') and c.args[0]=='Int?':
        f.modes[1]='COPY'
        item='v0[mid]' if n=='binarySearch' else 'v4(v0[mid])'
        return 'if v2>v3{'+f.fail('ARGUMENT')+'}if v2<0||v3 as usize>v0.len(){'+f.fail('INDEX')+'}let mut lo=v2 as usize;let mut hi=v3 as usize;while lo<hi{let mid=(lo+hi-1)/2;match '+item+'.cmp(&v1){std::cmp::Ordering::Less=>lo=mid+1,std::cmp::Ordering::Greater=>hi=mid,std::cmp::Ordering::Equal=>return Ok(mid as i32)}}-(lo as i32)-1'
    if n in ('removeAll','retainAll') and c.head=='MutableIterable':
        f.modes[0]='MUT'
        return 'let len=v0.len();v0.retain(|&e|'+('!' if n=='removeAll' else '')+'v1(e));len!=v0.len()'

def random_ops(f):
    c=f.c;n=c.name
    f.modes[0]='MUT'
    if n=='nextUBytes':
        if c.args==['Int']:
            setup='if v1<0{'+f.fail('ARGUMENT')+'}let mut buf=vec![0u8;v1 as usize];'
        else:
            f.modes[1]='MOVE'
            setup='let mut buf=v1;'
        if len(c.args)>1:
            setup+='let Some(dst)=buf.get_mut(v2 as usize..v3 as usize) else {'+f.fail('ARGUMENT')+'};'
        else:setup+='let dst=&mut buf[..];'
        return setup+'''let mut words=dst.chunks_exact_mut(4);
            for w in &mut words{w.copy_from_slice(&__krs_word(v0).to_le_bytes());}
            let end=words.into_remainder();
            let tail=__krs_word(v0).checked_shr(32-8*end.len() as u32).unwrap_or(0);
            end.copy_from_slice(&tail.to_le_bytes()[..end.len()]);buf'''
    wide='Long' in n
    if not c.args:
        return '((__krs_word(v0) as u64)<<32).wrapping_add(__krs_word(v0) as i32 as u64)' if wide else '__krs_word(v0)'
    if c.args[0].endswith('Range'):
        f.modes[1]='COPY'
        setup='let lo=v1.0 as i128;let hi=v1.1 as i128+1;'
    elif len(c.args)==2:setup='let lo=v1 as i128;let hi=v2 as i128;'
    else:setup='let lo=0i128;let hi=v1 as i128;'
    return setup+'if hi<=lo{'+f.fail("ARGUMENT")+'}(lo+__krs_draw_range(v0,(hi-lo) as u128,'+str(wide).lower()+') as i128) as '+rust(c.out)

def time_ops(f):
    c=f.c
    if c.name=='isDistantFuture':return 'v0.0>=3093527980800'
    if c.name=='isDistantPast':return 'v0.0<= -3217862419201'
    if c.name not in ('times','toDuration'):return
    start='let unit=v1;' if c.name=='times' else 'let unit=[1i64,1000,1000000,1000000000,60000000000,3600000000000,86400000000000][v1 as usize];'
    if c.rec=='Double':
        return start+'let x=v0*(unit as f64); if !x.is_finite()||x>=9223372036854775808.0||x< -9223372036854775808.0{'+f.fail('ARGUMENT')+'} (x.floor()+if x-x.floor()>=0.5{1.0}else{0.0}) as i64'
    return start+'match (v0 as i64).checked_mul(unit){Some(v)=>v,None=>{'+f.fail('ARGUMENT')+'}}'

def utf_property(name,unit):
    from adapters import unicode_data
    data=','.join(unicode_data()['cp_'+name])
    return ('{const R:&[(i32,i32,i32)]=&['+data+'];let p='+unit+
            ';let i=R.partition_point(|&(_,end,_)|end<p);R.get(i).filter(|&&(start,_,_)|start<=p).map_or(0,|e|e.2)}')

# At a boundary a lone high/low surrogate counts as one Kotlin code point.
POINT_READER='''let read=|a:&[u16],i:usize|->(i32,usize){
    let first=a[i] as i32;
    if (0xd800..0xdc00).contains(&first)&&i+1<a.len()&&(0xdc00..0xe000).contains(&a[i+1]){
        (0x10000+(first-0xd800)*1024+(a[i+1] as i32-0xdc00),2)
    }else{(first,1)}
};
let prev=|a:&[u16],end:usize|->usize{
    if end>=2&&read(a,end-2).1==2{end-2}else{end-1}
};'''

def unicode_ops(f):
    c=f.c;n=c.name
    if n=='toCodePoint':return '(v0 as i32).rem_euclid(0x110000)'
    if n=='contains':
        if c.rec=='CharCategory':return 'v0=='+utf_property('category','v1')
        if c.args[0].endswith('?'):return 'v1.is_some_and(|p|v0.0<=p&&p<=v0.1)'
        return 'v0.0<=v1 as i32&&v1 as i32<=v0.1'
    if c.rec=='CodePoint':
        if n=='until':return 'if v1==0{(1,0)}else{(v0,v1-1)}'
        if n=='downTo':return '(v0,v1,-1i64)'
        if n=='isISOControl':return 'v0<32||(127..160).contains(&v0)'
        if n in ('isLowerCase','isUpperCase'):return '('+utf_property(n,'v0')+')!=0'
        if n=='category':return utf_property('category','v0')
        if n.startswith('is'):
            cat='let cat='+utf_property('category','v0')+';'
            return cat+{'isDefined':'cat!=0','isDigit':'cat==9','isLetter':'(1..=5).contains(&cat)',
                       'isLetterOrDigit':'(1..=5).contains(&cat)||cat==9','isTitleCase':'cat==3',
                       'isWhitespace':'(12..=14).contains(&cat)||(9..=13).contains(&v0)||(28..=31).contains(&v0)'}[n]
        if n.endswith('caseCodePoint'):return 'v0+'+utf_property(n.split('case')[0],'v0')
        if n in ('titlecase','uppercase','lowercase'):
            f.owned=True
            start='let Some(ch)=char::from_u32(v0 as u32)else{'+f.fail('ARGUMENT')+'};'
            if n=='titlecase':
                return start+'let up=ch.to_uppercase().collect::<String>(); if up.chars().count()==1{char::from_u32((v0+'+utf_property("title","v0")+') as u32).unwrap_or(ch).to_string()}else if v0==329{up}else{let mut it=up.chars();format!("{}{}",it.next().unwrap_or(ch),it.as_str().to_lowercase())}'
            return start+'ch.to_'+n+'().collect()'
    if c.rec=='CodePointProgression':
        from adapters import progression
        return progression(f)
    if n.startswith('random'):
        from adapters import random_ops as pick
        return pick(f)
    if c.builder:
        return edit_point(f)
    start=POINT_READER+('let a=&v0[..];' if c.rec=='CharArray' else 'let data:Vec<_>=v0.encode_utf16().collect();let a=&data[..];')
    bounds=f.fail('INDEX')
    if n=='codePointAt':
        if len(c.args)==2:start+='let Some(a)=a.get(..v2 as usize)else{'+bounds+'};'
        return start+'if v1<0||v1 as usize>=a.len(){'+bounds+'}read(a,v1 as usize).0'
    if n=='codePointBefore':
        low='v2' if len(c.args)>1 else '0'
        return start+'let low='+low+';if low<0||v1<=low||v1 as usize>a.len(){'+bounds+'}let i=prev(&a[low as usize..],(v1-low) as usize);read(&a[low as usize..v1 as usize],i).0'
    if n=='offsetByCodePoints':
        if len(c.args)==4:start+='let Some(a)=a.get(v3 as usize..v4 as usize)else{'+bounds+'};let v1=v1-v3;'
        return start+'if v1<0||v1 as usize>a.len(){'+bounds+'}let mut i=v1 as usize;for _ in 0..v2.unsigned_abs(){if v2<0{if i==0{'+bounds+'}i=prev(a,i);}else{if i==a.len(){'+bounds+'}i+=read(a,i).1;}}i as i32'+('+v3' if len(c.args)==4 else '')
    if n in ('codePointCount','forEachCodePoint'):
        if n=='codePointCount' or c.rec=='CharArray':start+='let Some(a)=a.get(v1 as usize..v2 as usize)else{'+bounds+'};'
        action='count+=1;' if n=='codePointCount' else 'v%d(p);'%max(c.callback)
        return start+'let mut count=0i32;let mut i=0;while i<a.len(){let (p,size)=read(a,i);'+action+'i+=size;}'+('count' if n=='codePointCount' else '()')

def edit_point(f):
    f.modes[0]='MUT'
    n=f.c.name
    start=POINT_READER+'let mut data:Vec<_>=v0.encode_utf16().collect();let index=v1 as usize;'
    start+='if index'+('>' if n=='insertCodePointAt' else '>=')+'data.len(){'+f.fail('INDEX')+'}'
    end='index' if n=='insertCodePointAt' else 'index+read(&data,index).1'
    expr='std::iter::empty()'
    if n!='deleteCodePointAt':
        start+='let Some(ch)=char::from_u32(v2 as u32)else{'+f.fail('ARGUMENT')+'};'
        expr='ch.to_string().encode_utf16()'
    return start+'data.splice(index..'+end+','+expr+');*v0=match String::from_utf16(&data){Ok(s)=>s,Err(_)=>{'+f.fail('ARGUMENT')+'}};v0'

def text_ops(f):
    from text_kernels import implement
    return implement(f)
