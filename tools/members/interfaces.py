"""Exercise abstract members through concrete, statically typed receivers."""
from witnesses_members import typename,types,number,show
from containers import collections

def abstract_collection(d):
    t=typename(d)
    mutable="Mutable" in t
    storage=t.replace('Abstract','')
    item='Int,Int' if 'Map' in t else 'Int'
    src={'Map':'mapOf(1 to 2,2 to 3)','Set':'setOf(1,2,3)','List':'listOf(1,2,3)',
         'Collection':'listOf(1,2,3)'}[storage.replace('Mutable','')]
    if mutable:src='mutable'+src[0].upper()+src[1:]
    methods=''
    if 'Map' in t:
        methods='override val entries get()=back.entries'
        if mutable:methods+='\noverride fun put(key:Int,value:Int)=back.put(key,value)'
    elif 'List' in t:
        methods='override val size get()=back.size\noverride fun get(index:Int)=back.get(index)'
        if mutable:
            methods+='\noverride fun add(index:Int,element:Int)=back.add(index,element)\noverride fun set(index:Int,element:Int)=back.set(index,element)\noverride fun removeAt(index:Int)=back.removeAt(index)'
    else:
        methods='override val size get()=back.size\noverride fun iterator()=back.iterator()'
        if mutable:methods+='\noverride fun add(element:Int)=back.add(element)'
    definition=f'class Items(private val back:{storage}<{item}>):{t}<{item}>(){{\n{methods}\n}}'
    init=f'val a:{t}<{item}> = Items({src});'
    op={'equals':f'println(a.equals({src}))','hashCode':'println(a.hashCode())','toString':'println(a.toString())'}
    if d['name']in op:return definition,init+op[d['name']]
    base=collections(dict(d,**{'class':'kotlin.collections.'+storage}))
    return definition,init+base.split(';',1)[1]

def other(d):
    t=typename(d);n=d['name'];args=types(d)
    if t in ('Iterator','MutableIterator','ListIterator','MutableListIterator'):
        mutable=t.startswith('Mutable')
        factory='mutableListOf' if mutable else 'listOf'
        cursor='listIterator' if 'ListIterator' in t else 'iterator'
        init=f'val data={factory}(2,3,5);val it:{t}<Int> = data.{cursor}();'
        if n in ('remove','set','add'):
            v='' if n=='remove' else '7'
            return '',init+f'it.next();it.{n}({v});println(data.size);println(data[0]);println(data[1])'
        if n in ('previous','hasPrevious','previousIndex','nextIndex'):init+='it.next();'
        return '',init+'println(it.'+n+'())'
    if t.endswith('Iterator') and t[:-8] in ('Boolean','Char','Int','Short','Long','Float','Double','Byte'):
        ty=t[:-8]
        if n=='<init>':
            decl=f'class Cursor:{t}() {{override fun hasNext()=true;override fun next{ty}():{ty}={number(ty,5)} }}'
            return decl,'val it=Cursor();'+show('it.next'+ty+'()',ty)
        head=ty.lower()+'ArrayOf'
        return '',f'val it:{t}={head}({number(ty,5)}).iterator();'+show('it.'+n+'()',ty)
    if t=='Number' and n=='<init>':
        methods='\n'.join('override fun to'+x+'()=v.to'+x+'()' for x in ('Byte','Short','Int','Long','Float','Double'))
        return 'class Count(val v:Int):Number(){'+methods+'}', 'val x=Count(4);println(x.toLong())'
    if t=='Random' and n=='<init>':
        return 'class Zeros:Random(){override fun nextBits(bitCount:Int)=0}', 'val r=Zeros();println(r.nextBits(12))'
    if t=='Sequence':return '','val it=sequenceOf(2,3).iterator();println(it.next())'
    if t=='AutoCloseable':return '','val r=AutoCloseable(closeAction={println("released")});r.close()'
    if t=='Lazy':return '','val r=lazy { 42 };'+('println(r.isInitialized());println(r.value);println(r.isInitialized())' if n=='isInitialized' else 'println(r.value)')
    if t=='Comparable':return '','val a:Comparable<Int> = 2;println(a.compareTo(7))'
    if t=='Comparator':return '','val c=Comparator<Int>{a,b -> a-b};println(c.compare(4,6))'
    if t=='Enum':
        if n=='<init>':return 'enum class Choice { FIRST, SECOND }','println(Choice.FIRST.ordinal)'
        init='val e:Enum<DurationUnit> = DurationUnit.SECONDS;'
        return '',init+{'hashCode':'println(e.hashCode()==e.hashCode())','equals':'println(e.equals(DurationUnit.HOURS))',
            'compareTo':'println(e.compareTo(DurationUnit.DAYS))','toString':'println(e.toString())',
            'name':'println(e.name)','ordinal':'println(e.ordinal)'}[n]
    if t=='SequenceScope':
        source='yield(3)' if n=='yield' else ('yieldAll('+{'Iterator<T>':'listOf(2,3).iterator()','Sequence<T>':'sequenceOf(2,3)','Iterable<T>':'listOf(2,3)'}[args[0]]+')')
        return '',f'println(sequence<Int>{{ {source} }}.sum())'
    if t=='AbstractIterator':
        return 'class Cursor:AbstractIterator<Int>() { override fun computeNext(){setNext(42)} }','val it=Cursor();println(it.'+('next' if n=='<init>' else n)+'())'
    if t in ('AbstractDoubleTimeSource','AbstractLongTimeSource'):
        ty='Double' if 'Double' in t else 'Long'
        return 'class Custom:'+t+'(DurationUnit.MILLISECONDS){ override fun read()='+number(ty,4)+' }','val clock=Custom();println(clock.markNow().elapsedNow().inWholeNanoseconds)'
