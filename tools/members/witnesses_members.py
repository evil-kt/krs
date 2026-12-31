"""Typed application callers for commonMain members, independent of Rust lowering."""
import re
from pathlib import Path

TYPES={r[2]:r[3] for r in [s.split('\t')for s in (Path(__file__).resolve().parents[2]/'docs/stdlib-2.5.0/types.tsv').read_text().splitlines()[1:]]}
NUM=['Byte','Short','Int','Long','Float','Double','UByte','UShort','UInt','ULong','Char','Boolean']
def typename(d):return d['class'].split('.')[-1]
def signature(d):return d['name']+'('+','.join(p.get('type','?') for p in d['params'])+')'
def types(d):return [p.get('type','?')for p in d['params']]
def kind(d):
    t=typename(d)
    if t.startswith('Abstract') and t.removeprefix('Abstract').removeprefix('Mutable') in ('Set','Collection','Map','List'):return 'abstract'
    if t in ('ObservableProperty','Delegates','ReadWriteProperty','PropertyDelegateProvider','ReadOnlyProperty','Grouping','DeepRecursiveScope','DeepRecursiveFunction','MatchNamedGroupCollection'):return 'delegates'
    if t in ('Lazy','AutoCloseable','Comparator','Comparable','Sequence','SequenceScope','Enum','AbstractIterator','Iterator','ListIterator','MutableIterator','MutableListIterator') or (t.endswith('Iterator') and t[:-8] in NUM):return 'interfaces'
    if TYPES[d['class']]=='annotation':return 'annotations'
    if t in NUM or t=='Number':return 'numbers'
    if t in ['Array',*(a+'Array'for a in NUM)]:return 'arrays'
    if t.endswith('Exception') or t.endswith('Error') or t=='Throwable':return 'errors'
    if d['class'].startswith('kotlin.ranges.'):return 'ranges'
    if t in ('Text','String','CharSequence','StringBuilder','Typography','Appendable','HexFormat'):return 'text'
    if t=='AtomicArray' or t.startswith('Atomic'):return 'atomics'
    if TYPES[d['class']]=='enum':return 'enums'
    if t in ('ArrayList','ArrayDeque','List','Collection','MutableCollection','MutableList','Iterable','MutableIterable','Set','MutableSet','HashSet','LinkedHashSet','Map','MutableMap','HashMap','LinkedHashMap'):return 'collections'
    if t in ('Pair','Triple','IndexedValue','TimedValue','KotlinVersion','Result','Any','Unit'):return 'values'
    if d['class'].startswith('kotlin.time.'):return 'time'
    if t in ('CodePoint','CodePointRange','CodePointProgression','CodePointSequence','CodePointIndexedIterator','CodePointIterator'):return 'codepoints'
    if d['class'].startswith('kotlin.reflect.'):return 'reflection'
    if d['class'].startswith('kotlin.coroutines.'):return 'coroutines'
    return t
def number(t,v):
    if t=='Boolean':return 'true' if v%2 else 'false'
    if t=='Char':return "'"+chr(65+abs(v)%26)+"'"
    if t.startswith('U'):return str(v%256)+'u'+('L' if t=='ULong' else '')
    if t in ('Float','Double'):return str(v)+'.5'+('f' if t=='Float' else '')
    return str(v)+('L' if t=='Long' else '')
def show(expr,t):
    if t in ('Float','Double'):return f'println(({expr}).toBits())'
    if t=='Char':return f'println(({expr}).code)'
    if t.endswith('Range'):
        elem=t[:-5]
        return show('('+expr+').first',elem)+';'+show('('+expr+').last',elem)
    return f'println({expr})'
def numbers(d):
    t=typename(d);n=d['name'];out=d['type']
    if d['scope']=='companion':return show(t+'.'+n,out)
    if t=='Number' and d['kind']=='constructor':return
    values=[]
    for j,(a,b) in enumerate([(7,2),(-17,3)]):
        if t=='Number':
            start=f'val x{j}: Number = {a};'
        else:start=f'val x{j}: {t} = {number(t,a)};'
        arg=''
        if d['params']:
            ty=types(d)[0]
            if ty=='Any?':ty=t
            if ty not in NUM:return
            start+=f'val y{j}: {ty} = {number(ty,b)};'
            arg=f'y{j}'
        expr=f'x{j}.{n}({arg})'
        values.append(start+show(expr,out))
    return '\n'.join(values)

def arrays(d):
    t=typename(d);n=d['name']
    el=t[:-5] or 'Int'
    if n=='<init>':
        init=('Array<Int>' if t=='Array' else t)+'(3)'
        if len(d['params'])>1:
            val=number(el,7)
            if el not in ('Int','Char','Boolean','Double','Float','Long','UInt','ULong'):val=f'({val}).to{el}()'
            init+=' { '+val+' }'
        return 'val a='+init+';println(a.size);'+show('a[1]',el)
    factory=(t[0].lower()+t[1:]+'Of') if not t.startswith('U') else 'u'+t[1:-5].lower()+'ArrayOf'
    init=f'val x:{el}={number(el,5)};val y:{el}={number(el,2)};val a={factory}(x,y,x);'
    ops={'get':show('a.get(1)',el),'set':'a.set(0,y);'+show('a[0]',el),
         'size':'println(a.size)','isEmpty':'println(a.isEmpty())','contains':'println(a.contains(y))',
         'containsAll':'println(a.containsAll(listOf(y,x)))',
         'iterator':'val it=a.iterator();'+show('it.next()',el)+';'+show('it.next()',el)}
    if n in ops:return init+ops[n]

def build(d):
    g=kind(d)
    defs=''
    if g in ('ContractBuilder','SimpleEffect'):
        from metadata import contract
        defs,body=contract(d)
    elif g=='annotations':
        from annotations import annotation
        defs,body=annotation(d)
    elif g in ('reflection','coroutines','delegates'):
        from metadata import contexts,delegated,reflection
        if g=='reflection':
            body=reflection(d)
            if typename(d).startswith(('KProperty','KMutableProperty','KCallable')):
                defs='class Record(var value:Int)'
                if typename(d).endswith('2'):defs+=' { var Int.shifted:Int get()=value+this; set(x){value=x-this} }'
        else:defs,body=(contexts if g=='coroutines' else delegated)(d)
    elif g=='abstract':
        from interfaces import abstract_collection
        defs,body=abstract_collection(d)
    elif g=='interfaces' or (typename(d) in ('Random','Number') and d['kind']=='constructor') or typename(d) in ('AbstractDoubleTimeSource','AbstractLongTimeSource'):
        from interfaces import other
        defs,body=other(d)
    elif g=='numbers':body=numbers(d)
    elif g=='arrays':body=arrays(d)
    elif g in ('collections','ranges','atomics'):
        from containers import collections,ranges,atomics
        body={'collections':collections,'ranges':ranges,'atomics':atomics}[g](d)
    elif g in ('values','errors','enums','codepoints'):
        from scalars import enums,errors,point,values
        body={'enums':enums,'values':values,'errors':errors,'codepoints':point}[g](d)
    elif g in ('text','Random','Regex','MatchResult','MatchGroup','MatchGroupCollection','MatchNamedGroupCollection'):
        from platform_members import text,random,regex
        body={'text':text,'Random':random}.get(g,regex)(d)
    elif g=='time':
        from time_members import member
        body=member(d)
    elif g in ('Uuid','Base64'):
        from binary import binary
        body=binary(d)
    else:body=None
    if not body:return None
    return ('@file:Suppress("OPT_IN_USAGE_ERROR","OPT_IN_USAGE","DEPRECATION_ERROR","DEPRECATION","UNREACHABLE_CODE")\n'
            +f'package m{d["i"]}\n'
            +'import kotlin.concurrent.atomics.*\nimport kotlin.text.unicode.*\nimport kotlin.time.*\nimport kotlin.random.*\n'
            +(f'import kotlin.time.Duration.Companion.{d["name"]}\n' if g=='time' and d.get('receiver') else '')
            +('import kotlin.uuid.*\nimport kotlin.io.encoding.*\n' if g in ('Uuid','Base64') else '')
            +('import kotlin.reflect.*\nimport kotlin.properties.*\nimport kotlin.coroutines.*\n' if g in ('reflection','coroutines','delegates')else '')
            +defs+'\nfun main() {\n'+body+'\n}\n')
