from model import *
from witnesses import additional

def arrays(x):
    c=Case(x)
    if x['package'] not in ('kotlin.collections','kotlin.text','kotlin.sequences'):return
    rec=c.rec
    if rec.endswith('?') and rec[:-1] in ARRAYS and c.name in ('contentEquals','contentHashCode','contentToString'):
        plain=rec[:-1]
        c.helpers.add(plain)
        k,r=data(plain)
        c.arg(rec,'if(n==2) null else '+k,'if n==2 {None} else {Some('+r+')}')
        if c.args:
            c.arg(rec,'if(n==1||n==2) null else if(n==0) '+k+' else '+k.replace('(n)','(0)'),
                  'if n==1||n==2 {None} else if n==0 {Some('+r+')} else {Some('+r.replace('(n)','(0)')+')}')
        return c
    if not(rec in ARRAYS or c.head in ('Array','Iterable','List','Collection','Sequence','CharSequence','String')):return
    if rec.endswith('?') or rec=='Array<Int?>':return
    elem='Char' if rec in ('CharSequence','String') else vec_type(rec)
    if elem not in NUM:return
    c.vec(rec)
    n=c.name
    if n in ('groupingBy','joinTo','joinToString'):return
    if n in ('random','randomOrNull') and not c.args:c.observation='member'
    if n in ('shuffle','shuffled') and not c.args:c.observation='permutation'
    if n=='shuffle':c.mutate=True
    if n in ('single','singleOrNull') and not c.args and n=='single':c.variants=(0,1,2,3)
    if n in ('reverse','sort','sortDescending','fill','sortBy','sortByDescending','sortWith'):c.mutate=True
    if n in ('asByteArray','asIntArray','asShortArray','asLongArray','asUByteArray','asUIntArray','asUShortArray','asULongArray'):
        return  # aliasing views require a separate write-through witness
    for i,t in enumerate(c.args):
        if t=='Random':
            c.arg(t,'kotlin.random.Random(n+17)','seed(n+17)')
            continue
        if t.startswith("Comparator<"):
            typ=t[11:-1]
            if typ not in NUM:return
            c.comparators[len(c.inputs)]=typ
            cmp="p0.total_cmp(&p1)" if typ in ('Float','Double') else "p0.cmp(&p1)"
            c.cb([typ,typ],"Int","p0.compareTo(p1)",cmp+" as i32")
            continue
        if t=='MutableList<Int>' and (n.startswith("filter") or n=='toCollection'):
            t=c.out='MutableList<'+elem+'>'
            c.result_tag=tag(c.out)
            c.arg(t,'mutableListOf('+kotlin_value(elem,'9')+')','vec!['+rust_value(elem,'9')+']')
            continue
        if t=='MutableMap<Int,Int>' and n in ('associateWithTo','associateByTo','groupByTo'):
            k=elem if n=='associateWithTo' else 'Int'
            v=elem if n!='associateWithTo' and len(c.args)==2 else 'Int'
            if n=='groupByTo':v='MutableList<'+v+'>'
            t=c.out='MutableMap<'+k+','+v+'>'
            c.result_tag=tag(c.out)
            c.arg(t,'linkedMapOf()','Vec::<'+rust('Pair<'+k+','+v+'>')+'>::new()')
            continue
        if t.startswith('(') and ')->' in t:
            c.callback_for(t)
        elif t in NUM:
            if n in ('getOrNull','getOrElse','elementAt','elementAtOrNull','elementAtOrElse'):
                c.arg('Int','if (n==0) 2 else if (n==1) -1 else 9','if n==0 {2i32} else if n==1 {-1i32} else {9i32}')
            elif n in ('sort','reverse','fill','sortDescending','copyOfRange','sortWith','binarySearch') and t=='Int' and i>=len(c.args)-2:
                c.arg(t,('0' if i==len(c.args)-2 else 'base(n).size'),('0i32' if i==len(c.args)-2 else 'base(n).len() as i32'))
            elif n=='copyInto':
                c.arg(t,'0' if i<3 else 'base(n).size','0i32' if i<3 else 'base(n).len() as i32')
            elif n=='copyOf':c.scalar(t,'4')
            elif n in ('drop','take','dropLast','takeLast'): c.scalar(t,'2')
            else:c.scalar(t)
        elif t in ('MutableMap<Int,Int>','MutableList<Int>'):
            c.arg(t, 'linkedMapOf(99 to 33)' if 'Map' in t else 'mutableListOf(99)',
                  'vec![(99i32,33i32)]' if 'Map' in t else 'vec![99i32]')
        elif t in ARRAYS or t.startswith(('Array<','Iterable<','Collection<','Sequence<','List<')):
            if vec_type(t) not in NUM:return
            c.vec(t,n!='copyInto')
        elif t=='IntRange':
            c.arg(t,'0 until base(n).size','(0i32,base(n).len() as i32-1)')
        elif t in ('CharSequence','String'):c.arg(t,'"ABC"','"ABC"')
        else:return
    rust(c.out)
    return c

def numbers(x):
    c=Case(x)
    if x['kind'] not in ['fun','val'] or c.rec not in [*NUM,'_']:return
    if c.out not in RUST and not (c.out.endswith('?') and c.out[:-1] in NUM):return
    if any(p not in NUM for p in c.args):return
    if x['receiver']=='T':return
    if c.fq=='kotlin.io.readln':return
    for i,t in enumerate(([c.rec] if c.rec!='_' else [])+c.args):
        if i in c.varargs:
            c.vec('Array<Int>' if x.get('generic') else t+'Array')
            continue
        z=['n+1','3','5','6'][i%4]
        c.scalar(t,z)
    return c

def collect(docs):
    made={}; skipped={}
    for d in docs:
        i=d['ordinal']
        if d["kind"] not in ('fun','val'):continue
        try:
            case=additional(d) or extended(d) or builders(d) or atomics(d) or nullable(d) or core(d) or arrays(d) or ranges(d) or maps(d) or simple(d) or numbers(d)
            if case:made[i]=case
        except (ValueError,IndexError,KeyError) as e:
            skipped[i]=str(e)[:130]
    return made,skipped

def ranges(x):
    if x['package']!='kotlin.ranges':return
    c=Case(x)
    t=c.rec
    if c.name=='downTo':
        c.scalar(t,'n+1'); c.scalar(c.args[0],'2');return c
    if t.endswith('Progression'):
        elem=t[:-11]
        if elem not in NUM:return
        a=kotlin_value(elem,'n+1');b=kotlin_value(elem,'2')
        c.arg(t,a+' downTo '+b,'('+rust_value(elem,'n+1')+','+rust_value(elem,'2')+',-1i64)')
        if c.name=='step':c.scalar(c.args[0],'2')
        elif c.args:return
        return c
    if t in NUM and c.name=='until' and c.out.endswith('Range') and c.args[0] in NUM:
        c.scalar(t,'n+1'); c.scalar(c.args[0],'4');return c
    if t in NUM and c.name=='coerceIn' and c.args==['ClosedRange<'+t+'>']:
        c.scalar(t,'n+1')
        c.arg(c.args[0],kotlin_value(t,'2')+'..'+kotlin_value(t,'3'),
              '('+rust_value(t,'2')+','+rust_value(t,'3')+')')
        return c
    if t.startswith(('ClosedRange<','OpenEndRange<')):elem=t.split('<')[1][:-1]
    elif t.endswith('Range'):elem=t[:-5]
    else:return
    if elem not in NUM:return
    if c.name not in ('contains','first','firstOrNull','last','lastOrNull','random','randomOrNull'):return
    first=kotlin_value(elem,'n+1')
    last=kotlin_value(elem,'3')
    k=first+('..<' if t.startswith('OpenEnd') else '..')+last
    if elem in ('Short','Byte'):
        k='object : '+t+' { override val start='+first+'; override val '+('endExclusive' if t.startswith('OpenEnd') else 'endInclusive')+'='+last+' }'
    c.arg(t,k,'('+rust_value(elem,'n+1')+','+rust_value(elem,'3')+')')
    if c.name in ('random','randomOrNull'):
        if c.args:c.arg('Random','kotlin.random.Random(n+17)','seed(n+17)')
        else:c.observation='member'
    if c.name=='contains':
        if c.args[0] not in NUM:return
        c.scalar(c.args[0],'2')
    rust(c.out)
    return c

def maps(x):
    if x['package']!='kotlin.collections':return
    c=Case(x)
    if c.head not in ("Map","MutableMap","Set","MutableList","MutableCollection"):return
    if c.name in ('shuffle','shuffled') and not c.args:c.observation='permutation'
    if c.rec=='MutableCollection<Int>' and c.name in ('retainAll','removeAll') and c.args==['Collection<Int>']:
        c.projected_receiver='MutableCollection<out Int>'
    if c.rec not in ('Map<Int,Int>','MutableMap<Int,Int>','Set<Int>','MutableList<Int>','MutableCollection<Int>'):return
    if 'Map' in c.rec:
        c.arg(c.rec,'base(n).associateWith { it+1 }.toMutableMap()',
        '{let mut m=Vec::new();for e in base(n){if !m.contains(&(e,e+1)){m.push((e,e+1))}}m}')
    elif c.rec=='Set<Int>':
        c.arg(c.rec,'base(n).toSet()','{let mut s=Vec::new();for e in base(n){if !s.contains(&e){s.push(e)}}s}')
    else:c.vec(c.rec)
    if c.name in ('removeFirst','removeLast','removeFirstOrNull','removeLastOrNull','remove','reverse','sort','sortDescending','sortWith','sortBy','sortByDescending','retainAll','removeAll','fill','shuffle','putAll','plusAssign','minusAssign','getOrPut','getOrPutIfNull','getOrPutIfMissing','addAll'):c.mutate=True
    for i,t in enumerate(c.args):
        if t.startswith('Comparator<'):
            ty=t[11:-1]
            if ty not in NUM and ty!='Map.Entry<Int,Int>':return
            c.comparators[len(c.inputs)]=ty
            c.cb([ty,ty],"Int","p0.key.compareTo(p1.key)" if ty.startswith("Map.") else "p0.compareTo(p1)",
                 "p0.cmp(&p1) as i32")
        elif t.startswith('(') and ')->' in t:c.callback_for(t)
        elif t in NUM:c.scalar(t)
        elif t=='MutableMap<Int,Int>':
            c.arg(t,'linkedMapOf(9 to 3)','vec![(9i32,3i32)]')
        elif t=='MutableList<Int>':c.arg(t,'mutableListOf(9)','vec![9i32]')
        elif t=='Pair<Int,Int>':c.arg(t,'1 to 8','(1i32,8i32)')
        elif t in ['IntArray','Array<Int>','Iterable<Int>','List<Int>','Collection<Int>','Sequence<Int>']:c.vec(t,True)
        elif t in ['Array<Pair<Int,Int>>','Iterable<Pair<Int,Int>>','Sequence<Pair<Int,Int>>']:
            v='base(n).map { it to (it+3) }'
            c.arg(t,v+('.toTypedArray()' if t.startswith('Array') else '.asSequence()' if t.startswith('Sequence') else ''),'base(n).into_iter().map(|e|(e,e+3)).collect::<Vec<_>>()')
        elif t=='Map<Int,Int>':c.arg(t,'mapOf(1 to 8)','vec![(1i32,8i32)]')
        elif t=='Random':c.arg(t,'kotlin.random.Random(n+17)','seed(n+17)')
        else:return
    rust(c.out)
    return c

def simple(x):
    c=Case(x)
    if x['package']!='kotlin.collections' or c.rec!='_':return
    if c.name not in ('listOf','mutableListOf','emptyList','listOfNotNull','arrayListOf','setOf','mutableSetOf','emptySet','emptyMap','mutableMapOf','mapOf','List','MutableList','hashMapOf','hashSetOf','linkedMapOf','linkedSetOf','setOfNotNull'):return
    for i,t in enumerate(c.args):
        if i in c.varargs and t=='Int':c.vec('Array<Int>')
        elif i in c.varargs and t=='Int?':
            c.arg('Array<Int?>','base(n).map{if(it==1)null else it}.toTypedArray()','base(n).into_iter().map(|v|(v!=1).then_some(v)).collect::<Vec<_>>()')
        elif i in c.varargs and t=='Pair<Int,Int>':
            c.arg('Array<Pair<Int,Int>>','base(n).map{it to it+1}.toTypedArray()','base(n).into_iter().map(|v|(v,v+1)).collect::<Vec<_>>()')
        elif i in c.varargs:return
        elif t=='Int':c.scalar(t,'n+1')
        elif t=='Int?':c.arg(t,'if(n==2)null else 3','if n==2 {None}else{Some(3i32)}')
        elif t=='Pair<Int,Int>':c.arg(t,'4 to 8','(4i32,8i32)')
        elif t.startswith('('):c.callback_for(t)
        else:return
    rust(c.out)
    return c
def atomics(x):
    if x['package']!='kotlin.concurrent.atomics':return
    c=Case(x); t=c.out if c.rec=='_' else c.rec
    if t not in RUST:return
    elem='Long' if 'Long' in t else 'Int'
    if c.rec=='_':
        c.scalar('Int','n+1'); c.callback_for(c.args[1])
    else:
        c.mutate=True
        if t.endswith('Array'):
            c.arg(t,t+'(3){'+kotlin_value(elem,'it+n')+'}','(0..3).map(|i|'+rust(t[:-5])+'::new((i+n) as _)).collect::<Vec<_>>()')
        else:
            c.arg(t,t+'('+kotlin_value(elem,'n-1')+')',rust(t)+'::new((n-1) as _)')
        for a in c.args:
            if a in NUM:c.scalar(a,'n' if t.endswith('Array') else '3')
            elif a.startswith('('):c.callback_for(a)
            else:return
    return c

def nullable(x):
    if x['package'] not in ('kotlin.collections','kotlin.sequences','kotlin.text'):return
    c=Case(x)
    if c.rec in ('Array<Int?>','Iterable<Int?>','List<Int?>','Sequence<Int?>') and c.name in ('filterNotNull','filterNotNullTo','requireNoNulls'):
        v='base(n).map{if(it==1)null else it}'
        c.arg(c.rec,v+('.toTypedArray()' if c.head=='Array' else '.asSequence()' if c.head=='Sequence' else ''),
              'base(n).into_iter().map(|x|(x!=1).then_some(x)).collect::<Vec<_>>()')
        if c.args:c.arg('MutableList<Int>','mutableListOf(8)','vec![8i32]')
        return c
    if not c.rec.endswith('?') or c.name not in ('orEmpty','isNullOrEmpty','isNullOrBlank'):return
    if c.rec in ('Array<Int>?','List<Int>?','Collection<Int>?'):
        v=c.rec[:-1];c.helpers.add(v);k,r=data(v)
    elif c.head=='Set':k,r='base(n).toSet()','{let mut s=base(n);s.retain(|_|true);let mut d=vec![];for x in s{if !d.contains(&x){d.push(x)}}d}'
    elif c.head=='Map':k,r='base(n).associateWith { it }','{let mut d=vec![];for x in base(n){if !d.contains(&(x,x)){d.push((x,x))}}d}'
    elif c.head in ('String','CharSequence'):k,r='text(n)','text(n)'
    else:return
    c.arg(c.rec,'if(n==1)null else '+k,'if n==1 {None}else{Some('+r+')}')
    return c

def core(x):
    if x['package']!='kotlin':return
    c=Case(x)
    if c.rec=='_' and c.name in ('arrayOf','emptyArray','arrayOfNulls','repeat','booleanArrayOf','byteArrayOf','intArrayOf','longArrayOf','shortArrayOf','doubleArrayOf','floatArrayOf','charArrayOf','uintArrayOf','ubyteArrayOf','ulongArrayOf','ushortArrayOf'):
        for i,t in enumerate(c.args):
            if i in c.varargs:c.vec('Array<Int>' if c.name=='arrayOf' else t+'Array')
            elif t=='Int':c.scalar(t,'n')
            elif t.startswith('('):c.callback_for(t)
            else:return
        return c
    if c.head=='T' and c.name in ('takeIf','takeUnless'):
        c.scalar('Int','n');c.callback_for(c.args[0]);return c
    if c.rec=='Pair<Int,Int>' and c.name=='toList':
        c.arg(c.rec,'n to 2','(n,2i32)');return c
def builders(x):
    if x['package']!='kotlin.text' or x['receiver']!='StringBuilder':return
    c=Case(x)
    if c.name=='set':c.out=c.result_tag='Unit'
    if c.out not in ('StringBuilder','Unit') or c.varargs:return
    c.builder=True;c.mutate=True
    c.arg('StringBuilder','StringBuilder(text(n))','text(n).to_owned()')
    for i,t in enumerate(c.args):
        if t=='Int' and n_is_index(c.name,i):
            start=c.name=='deleteAt' or i==0 or (i==2 and c.name=='insertRange')
            c.arg(t,'0' if start else 'base(n).size','0i32' if start else 'base(n).len() as i32')
        elif t in NUM:c.scalar(t,'n+1')
        elif t in ('String','CharSequence'):c.arg(t,'text(n)','text(n)')
        elif t=='CharArray':c.vec(t)
        else:return
    return c

def n_is_index(name,i):
    return name in ('deleteAt','deleteRange','insert','insertRange','set','setRange','appendRange','append')
def extended(x):
    c=Case(x)
    n=c.name
    pkg=x['package']
    if pkg=='kotlin.text' and c.rec=='Char' and (n.startswith(('is','digit','lowercase','uppercase','titlecase','toUpper','toLower')) or n=='equals'):
        # Cover non-Latin letters, decimal digits, space characters, combining
        # marks and lone surrogates, as well as ordinary Latin case mappings.
        codes=[65,122,48,57,0x0662,0x212a,0x00df,0x01c5,0xa0,0x915,0x301,0x4e00,0x378,0x2167,31,0xd800,0xdc00]
        if c.out=='String':codes=codes[:-2]
        c.variants=tuple(range(len(codes)))
        vals=','.join(map(str,codes))
        c.arg('Char','intArrayOf('+vals+')[n].toChar()','['+vals+'][n as usize] as u16')
        for t in c.args:
            if t=='Char':c.scalar(t,'33')
            elif t=='Boolean':c.scalar(t,'n+1')
            elif t=='Int':c.scalar(t,'10')
            else:return
        return c
    if pkg=='kotlin.ranges' and c.head=='T' and n in ('coerceAtMost','coerceAtLeast'):
        c.scalar('Int','n');c.scalar('Int');return c
    if pkg=='kotlin' and n in ('also','apply','with','let','run','context','ifOrNull','onFalse','onTrue','to'):
        if n=='to':
            c.rec='Int';c.head='T';c.out='Pair<Int,Int>';c.result_tag=tag(c.out)
            c.scalar('Int','n');c.scalar('Int','5');return c
        if n=='context':
            for i in range(len(c.args)-1):c.scalar('Int','n+'+str(i))
            c.callback_for('('+','.join(['Int']*(len(c.args)-1))+')->Int')
            return c
        if c.rec!='_':c.scalar(c.rec,'n')
        for a in c.args:
            if a in NUM:c.scalar(a,'n')
            elif a.startswith('Int.()->'):c.callback_for(a.replace('Int.()', '(Int)'))
            elif a.startswith('('):c.callback_for(a)
            else:return
        return c
    if pkg=='kotlin.comparisons' and n in ('maxOf','minOf','compareValuesBy') and any(t.startswith('Comparator') for t in c.args):
        if c.varargs:return
        for i,t in enumerate(c.args):
            if t=='Int':c.scalar('Int','n+1' if i==0 else str(i+1))
            elif t.startswith('Comparator'):
                c.comparators[i]='Int'
                c.cb(['Int','Int'],'Int','p1.compareTo(p0)','p1.cmp(&p0) as i32')
            elif t.startswith('('):c.callback_for(t)
            else:return
        return c
    if pkg not in ('kotlin.collections','kotlin.sequences'):return
    if c.head=='Map.Entry' and n in ('component1','component2','toPair'):
        c.arg(c.rec,'mapOf(n to 8).entries.first()','(n,8i32)');return c
    if n in ('toMap','unzip') and c.head in ('Array','Iterable','Sequence'):
        vals='base(n).mapIndexed{index,x->x to index}'
        c.arg(c.rec,vals+{'Array':'.toTypedArray()','Iterable':'','Sequence':'.asSequence()'}[c.head],
              'base(n).into_iter().enumerate().map(|(i,e)|(e,i as i32)).collect::<Vec<_>>()')
        if c.args:c.arg('MutableMap<Int,Int>','linkedMapOf(9 to 3)','vec![(9i32,3i32)]')
        return c
    if n=='flatten' and c.rec in ('Iterable<Iterable<Int>>','Array<Array<Int>>','Sequence<Iterable<Int>>'):
        vals='base(n).map{listOf(it,2)}'
        if c.head=='Sequence':vals+='.asSequence()'
        if c.head=='Array':vals+='.map { it.toTypedArray() }.toTypedArray()'
        c.arg(c.rec,vals,'base(n).into_iter().map(|x|vec![x,2i32]).collect::<Vec<_>>()')
        return c
    if n=='emptySequence':return c
    if n=='sequenceOf':
        if c.varargs:c.vec('Array<Int>')
        elif c.args:c.scalar('Int','n+1')
        return c
