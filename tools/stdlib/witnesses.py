"""Platform-sensitive and ownership-sensitive overloads. Each case contains
typed inputs, with independent argument expressions for the two compilers."""
from model import *

def result(c,t):
    c.out=t
    c.result_tag=tag(t)

def literal_set(c,t,k,r):
    c.arg(t,'listOf('+','.join(k)+')[n]','['+','.join(r)+'][n as usize]')
    c.variants=tuple(range(len(k)))

def point(c):
    n=c.name
    c.imports=['kotlin.text.unicode.*']
    if c.out=='CodePoint':c.jvm_suffix='.code'
    if c.out=='CodePoint?':c.jvm_suffix='?.code'
    if c.out=='CharCategory':c.jvm_suffix='.value'
    if c.out=='CodePointRange':c.jvm_suffix='.let { it.first.code to it.last.code }'
    if c.out=='CodePointProgression':c.jvm_suffix='.let { "("+it.first.code+","+it.last.code+","+it.step+")" }'
    if n=='forEachCodePoint':result(c,'Unit')
    if n in ('codePointAt','codePointBefore','codePointCount','forEachCodePoint','offsetByCodePoints'):
        s='"A😀B𝄞"'
        if c.rec=='CharArray':c.arg('CharArray',s+'.toCharArray()',s+'.encode_utf16().collect::<Vec<_>>()')
        else:c.arg(c.rec,s,s)
        for i,t in enumerate(c.args):
            if t.startswith('('):
                c.cb(['CodePoint'],'Unit','hits+=p0.code;Unit','hits.set(hits.get()+p0);')
                continue
            vals={'codePointAt':[[0,1,2,5,6,-1],[6]*6],
                  'codePointBefore':[[1,2,3,6,7,0],[0]*6],
                  'codePointCount':[[0,1,2,3,6,5],[6,4,6,3,6,4]],
                  'forEachCodePoint':[[0,1,2,3,6,5],[6,4,6,3,6,4]],
                  'offsetByCodePoints':[[0,1,3,6,0,6],[2,2,-2,-1,-1,1],[0]*6,[6]*6]}[n][i]
            literal_set(c,'Int',list(map(str,vals)),list(map(str,vals)))
        return c
    if n=='toCodePoint':
        if c.rec=='Int':
            vals=['65','128512','-1','1114112','55296','1114111']
            literal_set(c,'Int',vals,vals)
        else:c.scalar('Char','n+1')
        return c
    if c.head=='CodePointRange':
        c.arg(c.rec,'CodePoint(65+n)..CodePoint(67)','(65+n,67i32)')
        if n=='contains':
            if c.args[0]=='Char':c.scalar('Char')
            else:c.arg('CodePoint?','if(n==2)null else CodePoint(66)','if n==2{None}else{Some(66)}')
        elif c.args:c.arg('Random','Random(n+17)','seed(n+17)')
        else:c.observation='member';c.jvm_suffix=''
        return c
    if c.head=='CodePointProgression':
        c.arg(c.rec,'CodePoint(68+n) downTo CodePoint(65)','(68+n,65i32,-1i64)')
        c.scalar('Int');return c
    if c.rec=='CodePoint' and n in ('until','downTo'):
        c.arg(c.rec,'CodePoint(65+n)','65+n')
        c.arg(c.rec,'CodePoint(67)','67i32')
        return c
    if c.rec in ('CodePoint','CharCategory'):
        if c.rec=='CharCategory':c.arg('CharCategory','CharCategory.UPPERCASE_LETTER','1i32')
        values=['65','223','32','50','128512','66560','66600','119070','453','55296','1114111']
        if c.out=='String':values.remove('55296')
        literal_set(c,'CodePoint',['CodePoint('+x+')' for x in values],values)
        return c
    if c.rec=='StringBuilder':
        c.arg('StringBuilder','StringBuilder("A😀B")','"A😀B".to_owned()')
        c.builder=c.mutate=True
        c.arg('Int','if(n==2)3 else if(n==3)7 else n','if n==2{3}else if n==3{7}else{n}')
        if len(c.args)>1:c.arg('CodePoint','CodePoint(119070)','119070i32')
        return c

def random_case(c):
    if c.rec!='Random':return
    c.arg('Random','Random(n+17)','__krs_seed((n+17) as i64)')
    for i,t in enumerate(c.args):
        if t=='UByteArray':c.vec(t)
        elif t=='Int' and c.name=='nextUBytes':
            if i==0:c.scalar('Int','n*3')
            else:c.arg('Int','0' if i==1 else 'base(n).size','0i32' if i==1 else 'base(n).len() as i32')
        elif t.endswith('Range'):
            ty=t[:-5]
            c.arg(t,kotlin_value(ty,'n+1')+'..'+kotlin_value(ty,'8'),
                '('+rust_value(ty,'n+1')+','+rust_value(ty,'8')+')')
        else:c.scalar(t,'n+1' if len(c.args)==2 and i==0 else '8')
    return c

def text(c):
    n=c.name
    if n=='category' and c.rec=='Char':
        c.scalar('Char','n');c.jvm_suffix='.value';return c
    if n=='String' and c.args[0]=='CharArray':
        c.vec('CharArray')
        if len(c.args)>1:
            c.scalar('Int','0');c.arg('Int','base(n).size','base(n).len() as i32')
        return c
    if n=='plus' and c.rec=='Char':c.scalar('Char','n');c.arg('String','text(n)','text(n)');return c
    if c.rec in ('CharSequence?','String?') and n in ('contentEquals','equals','toBoolean'):
        c.arg(c.rec,'if(n==1)null else if(n==0)"TRUE" else text(n)','if n==1{None}else if n==0{Some("TRUE")}else{Some(text(n))}')
        if c.args:c.arg(c.args[0],'if(n==1||n==2)null else "true"','if n==1||n==2{None}else{Some("true")}')
        if len(c.args)>1:c.scalar('Boolean','n+1')
        return c
    if n in ('filterIndexedTo','filterNotTo','filterTo') and c.rec=='CharSequence':
        c.vec(c.rec)
        c.arg('StringBuilder','StringBuilder("X")','String::from("X")')
        result(c,'StringBuilder')
        c.callback_for(c.args[1])
        c.jvm_suffix='.toString()'
        return c
    if n in ('trim','trimStart','trimEnd','split','splitToSequence') and c.varargs:
        c.vec(c.rec)
        if c.args[0]=='Char':
            c.arg('CharArray',"charArrayOf('C','A')","vec![67u16,65]")
        else:c.arg('Array<String>','arrayOf("CA","A")','vec!["CA","A"]')
        if n.startswith('split'):
            c.scalar('Boolean','n')
            c.scalar('Int','n')
        return c
    if n in ('indexOfAny','lastIndexOfAny','findAnyOf','findLastAnyOf') and c.args[0]=='Collection<String>':
        c.vec(c.rec)
        c.arg('Collection<String>','listOf("a","CA","B")','vec!["a","CA","B"]')
        c.scalar('Int','n')
        c.scalar('Boolean','n+1')
        return c
    if any(t=='HexFormat' for t in c.args):
        if c.rec in ('ByteArray','UByteArray'):c.vec(c.rec)
        elif c.rec=='String':
            codes=['"01"','"ff"','"ABC"','"z9"','""','"1aA0"']
            literal_set(c,'String',codes,codes)
        else:c.scalar(c.rec,'n-2')
        if len(c.args)==3:
            c.scalar('Int','0');c.arg('Int','base(n).size','base(n).len() as i32')
        c.arg('HexFormat','HexFormat.Default','0u8');return c

def time(c):
    c.imports=['kotlin.time.*']
    if c.name in ('isDistantFuture','isDistantPast'):
        vals=['0','3217862419201','-3217862419201','1001']
        literal_set(c,'Instant',['Instant.fromEpochSeconds('+v+'L)' for v in vals],['('+v+'i64,0i32)' for v in vals])
        return c
    if c.name in ('toDuration','times'):
        c.scalar(c.rec,'n-2')
        if c.name=='toDuration':
            c.arg('DurationUnit','DurationUnit.entries[n]','n')
            c.variants=tuple(range(7))
        else:c.arg('Duration','kotlin.time.Duration.parse("1.5s")','1500000000i64')
        c.jvm_suffix='.inWholeNanoseconds'
        return c

def additional(d):
    c=Case(d);n=c.name;p=d['package']
    extended=generic(c)
    if extended:return extended
    if p=='kotlin.text.unicode':return point(c)
    if p=='kotlin.random':return random_case(c)
    if p=='kotlin.text':return text(c)
    if p=='kotlin.time':return time(c)
    if p=='kotlin.math' and ((c.args==['Double'] and n in ('acosh','asinh','atan','cosh','exp','expm1','ln','ln1p','sin','sinh','tan')) or (n=='asin' and c.args==['Float'])):
        ty=c.args[0]
        vals=['1.0','2.0','3.0','4.0','0.0','-0.0','-1.0','-2.0','0.5','-0.5']
        k=[v+('f' if ty=='Float' else '') for v in vals]+[ty+'.NaN',ty+'.POSITIVE_INFINITY',ty+'.NEGATIVE_INFINITY']
        r=[v+rust(ty) for v in vals]+[rust(ty)+'::'+k for k in ('NAN','INFINITY','NEG_INFINITY')]
        literal_set(c,ty,k,r)
        return c
def generic(c):
    n=c.name; package=c.row['package']; rec=c.rec
    if package=='kotlin' and n in ('UByteArray','UIntArray','ULongArray','UShortArray'):
        c.imports=['kotlin.'+n]
        c.scalar('Int','n');c.callback_for(c.args[1]);return c
    if n in ('checkNotNull','requireNotNull','check','require') and (c.args and ('?' in c.args[0] or len(c.args)==2)):
        if c.args[0]=='Boolean':c.scalar('Boolean','n')
        else:c.arg('Int?','if(n==0)null else n','if n==0 {None}else{Some(n)}')
        if len(c.args)==2:c.cb([],'String','"problem"','"problem"')
        return c
    if package=='kotlin.comparisons' and n=='compareValues':
        c.arg('Int?','if(n<2)null else n','if n<2{None}else{Some(n)}')
        c.arg('Int?','if(n==0||n==2)null else 3','if n==0||n==2{None}else{Some(3)}')
        return c
    if package=='kotlin.comparisons' and n in ('maxOf','minOf') and c.varargs and c.args[-1].startswith('Comparator'):
        c.scalar('Int','n')
        c.vec('Array<Int>')
        c.comparators[2]='Int'
        c.cb(['Int','Int'],'Int','p1.compareTo(p0)','p1.cmp(&p0) as i32')
        return c
    if package=='kotlin.ranges':
        if n=='coerceIn' and c.args==['Int?','Int?']:
            c.explicit=True;c.scalar('Int','n')
            c.arg('Int?','if(n==3) null else 1','if n==3{None}else{Some(1)}')
            c.arg('Int?','if(n==1) null else 2','if n==1{None}else{Some(2)}')
            return c
        if n=='coerceIn' and 'ClosedFloatingPointRange' in c.args[0]:
            c.rec='Double';c.type_args='<Double>';result(c,'Double')
            c.scalar('Double','n');c.arg('ClosedFloatingPointRange<Double>','1.0..2.0','(1.0f64,2.0f64)');return c
        if n in ('rangeTo','rangeUntil'):
            c.scalar(rec,'n');c.scalar(c.args[0],'2')
            end='endInclusive' if n=='rangeTo' else 'endExclusive'
            c.jvm_suffix='.let { it.start to it.'+end+' }'
            return c
        if n=='contains' and c.head=='R' and not any('hiddenSince' in a for a in c.row['annotations']):
            c.rec='IntRange';c.head='T';c.type_args='<Int,IntRange>'
            c.arg('IntRange','1..2','(1i32,2i32)')
            c.arg('Int?','if(n==0)null else n','if n==0{None}else{Some(n)}')
            return c
    if package=='kotlin.collections':
        if c.rec in ARRAYS and n.startswith('as') and c.out in ARRAYS:
            c.vec(c.rec);return c
        if rec in ('Array<Int>?','Array<*>?') and n in ('isNullOrEmpty','contentDeepEquals','contentEquals','contentHashCode','contentDeepHashCode','contentToString','contentDeepToString'):
            c.arg('Array<Int>?','if(n==1)null else base(n).toTypedArray()','if n==1{None}else{Some(base(n))}')
            if c.args:c.arg('Array<Int>?','if(n==1)null else base(0).toTypedArray()','if n==1{None}else{Some(base(0))}')
            return c
        if n=='copy' and c.head=='Map.Entry':
            c.arg(rec,'mapOf(n to 3).entries.first()','(n,3i32)');return c
        if n=='containsKey' and c.head=='Map':
            c.arg('Map<Int,Int>','mapOf(n to 3)','vec![(n,3i32)]')
            c.scalar('Int');return c
        if n=='indices' and c.head=='Collection':
            c.vec('Collection<Int>');return c
        if n in ('binarySearch','binarySearchBy') and c.args[0]=='Int?':
            if n=='binarySearch':c.arg('List<Int?>','listOf(null,1,2,4)','vec![None,Some(1i32),Some(2),Some(4)]')
            else:c.arg('List<Int>','listOf(0,1,2,4)','vec![0i32,1,2,4]')
            c.arg('Int?','if(n==0)null else n','if n==0{None}else{Some(n)}')
            c.scalar('Int','0');c.scalar('Int','4')
            if n=='binarySearchBy':c.callback_for(c.args[-1])
            return c
        if c.head=='MutableIterable' and n in ('retainAll','removeAll'):
            c.arg(rec,'base(n).toMutableList()','base(n)');c.mutate=True;c.callback_for(c.args[0]);return c
        if n in ('filterIsInstance','filterIsInstanceTo'):
            a='Array<Int>' if c.head=='Array' else 'Iterable<Int>'
            c.vec(a)
            if c.args:
                c.arg('MutableList<Int>','mutableListOf(8)','vec![8i32]')
                result(c,'MutableList<Int>')
                c.type_args='<Int,MutableList<Int>>'
            else:c.type_args='<Int>';result(c,'List<Int>')
            return c
    if n in ('onEach','onEachIndexed') and c.head in ('S','M','C'):
        if package=='kotlin.text':
            c.rec='String';c.vec(c.rec)
        elif c.head=='M':
            c.rec='Map<Int,Int>';c.arg(c.rec,'mapOf(n to 2)','vec![(n,2i32)]')
        else:
            c.rec='List<Int>';c.vec(c.rec)
        c.head='T';c.type_args='';result(c,c.rec);c.callback_for(c.args[0]);return c
    if n in ('ifEmpty','ifBlank') and c.head in ('C','M'):
        if package=='kotlin.text':
            t='String';c.vec(t);c.cb([],t,'"fallback"','"fallback"')
        elif c.head=='M':
            t='Map<Int,Int>'
            c.arg(t,'if(n==0)emptyMap() else mapOf(n to 2)','if n==0 {vec![]}else{vec![(n,2i32)]}')
            c.cb([],t,'mapOf(1 to 9)','vec![(1i32,9i32)]')
        else:
            t='Array<Int>' if 'Array<*>' in c.row['declaration'] else 'List<Int>'
            c.vec(t);c.cb([],t,'arrayOf(9)' if t.startswith('Array') else 'listOf(9)','vec![9i32]')
        c.rec=t;c.head='T';c.type_args='';result(c,t);return c
