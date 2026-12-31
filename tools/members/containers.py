from witnesses_members import typename,types,show,number

def collections(d):
    t=typename(d);n=d['name'];args=types(d)
    ismap='Map' in t;isset='Set' in t
    element='Int,Int' if ismap else 'Int'
    source='mapOf(1 to 2,2 to 3)' if ismap else 'listOf(1,2,3)'
    if n=='<init>':
        params=','.join({'Int':'8','Float':'0.75f'}.get(a,source) for a in args)
        return f'val a={t}<{element}>({params});println(a.size);println(a.isEmpty())'
    if ismap:
        init='mutableMapOf(1 to 2,2 to 3)' if t in ('MutableMap','Map') else t+'<Int,Int>()'
        setup=f'val a:{t}<Int,Int> = {init};'
        if t not in ('MutableMap','Map'):setup+='a.put(1,2);a.put(2,3);'
        op={'size':'println(a.size)','isEmpty':'println(a.isEmpty())','get':'println(a.get(2));println(a.get(9))',
            'containsKey':'println(a.containsKey(1));println(a.containsKey(9))',
            'containsValue':'println(a.containsValue(3));println(a.containsValue(5))',
            'keys':'println(a.keys.size);println(a.keys.contains(1))','values':'println(a.values.size);println(a.values.contains(3))',
            'entries':'println(a.entries.size)','clear':'a.clear();println(a.size)',
            'put':'println(a.put(1,5));println(a[1])','remove':'println(a.remove(1));println(a.size)',
            'putAll':'a.putAll(mapOf(2 to 4,7 to 9));println(a[2]);println(a.size)'}
    else:
        if t in ('ArrayList','ArrayDeque','LinkedHashSet','HashSet'):
            setup=f'val a={t}<Int>();a.add(1);a.add(2);a.add(3);'
        else:
            init='mutableSetOf(1,2,3)' if isset else 'mutableListOf(1,2,3)'
            setup=f'val a:{t}<Int> = {init};'
        op={
            'size':'println(a.size)','isEmpty':'println(a.isEmpty())',
            'get':'println(a.get(1))','set':'println(a.set(1,42));println(a[1])',
            'contains':'println(a.contains(2));println(a.contains(9))',
            'containsAll':'println(a.containsAll(listOf(2,3)));println(a.containsAll(listOf(9)))',
            'indexOf':'println(a.indexOf(2));println(a.indexOf(9))','lastIndexOf':'println(a.lastIndexOf(1));println(a.lastIndexOf(9))',
            'iterator':'val it=a.iterator();println(it.hasNext());println(it.next())',
            'listIterator':'val it=a.listIterator('+('1' if args else '')+');println(it.next());println(it.previous())',
            'subList':'val s=a.subList(1,3);println(s.size);println(s[0])','clear':'a.clear();println(a.size)',
            'add':'a.add(1,7);println(a[1]);println(a.size)' if len(args)==2 else 'println(a.add(7));println(a.size)',
            'addAll':'println(a.addAll(1,listOf(4,5)));println(a[2])' if len(args)==2 else 'println(a.addAll(listOf(2,4)));println(a.size)',
            'remove':'println(a.remove(1));println(a.size);println(a.remove(7))',
            'removeAll':'println(a.removeAll(listOf(2,3)));println(a.size);println(a.contains(1))',
            'retainAll':'println(a.retainAll(listOf(2,3)));println(a.size);println(a.contains(1))',
            'removeAt':'println(a.removeAt(1));println(a.size)',
            'trimToSize':'a.trimToSize();println(a.size)','ensureCapacity':'a.ensureCapacity(10);println(a[2])',
            'first':'println(a.first())','last':'println(a.last())','firstOrNull':'println(a.firstOrNull())',
            'lastOrNull':'println(a.lastOrNull())',
            'addFirst':'a.addFirst(7);println(a[0])','addLast':'a.addLast(7);println(a[3])',
            'removeRange':'a.removeRange(1,3);println(a.size)',
            'toArray':'println(a.toArray('+('arrayOf(0,0,0)' if args else '')+').size)'}
        if n.startswith('removeFirst') or n.startswith('removeLast'):op[n]=f'println(a.{n}());println(a.size)'
    return setup+op[n] if n in op else None

def ranges(d):
    t=typename(d);n=d['name'];a=types(d)
    if t in ('OpenEndRange','ClosedRange','ClosedFloatingPointRange'):
        if t=='ClosedFloatingPointRange':
            return 'val a:ClosedFloatingPointRange<Double> = 1.0..5.0;'+{
                'isEmpty':'println(a.isEmpty())','contains':'println(a.contains(3.0))','lessThanOrEquals':'println(a.lessThanOrEquals(3.0,4.0))'}[n]
        init=f'val a:{t}<Int> = 1..5;'
        return init+('println(a.contains(3))' if n=='contains' else 'println(a.isEmpty())' if n=='isEmpty' else f'println(a.{n})')
    point=t.startswith('CodePoint')
    bare=t.removesuffix('Range').removesuffix('Progression')
    if bare not in ('Char','Int','Long','UInt','ULong','CodePoint'):return
    def value(v):return f'CodePoint({65+v})' if point else number(bare,v)
    def display(s):return show(s,'Char') if bare=='Char' else f'println(({s}).code)' if point else 'println('+s+')'
    lo,hi=value(1),value(8)
    step='2L' if bare in ('Long','ULong')else '2'
    base=f'{t}.fromClosedRange({lo},{hi},{step})' if t.endswith('Progression') else f'{t}({lo},{hi})'
    if n=='EMPTY':return f'println({t}.EMPTY.isEmpty())'
    init=f'val r={base};'
    if n in ('<init>','fromClosedRange'):return init+display('r.first')+';'+display('r.last')
    if n in ('start','endInclusive','endExclusive','first','last'):return init+display('r.'+n)
    if n=='step':return init+'println(r.step)'
    if n=='iterator':return init+'val it=r.iterator();'+display('it.next()')+';'+display('it.next()')
    if n=='contains':return init+f'println(r.contains({value(2)}));println(r.contains({value(9)}))'
    if n=='equals':return init+f'println(r.equals({base}))'
    return init+f'println(r.{n}())'

def atomics(d):
    t=typename(d);n=d['name'];a=types(d)
    array=t.endswith('Array')
    ref=t in ('AtomicReference','AtomicArray')
    ty='DurationUnit' if ref else t.removeprefix('Atomic').removesuffix('Array')
    val=['DurationUnit.SECONDS','DurationUnit.HOURS'] if ref else [number(ty,3),number(ty,2)]
    one,two=val;idx='0,' if array else ''
    load='a.loadAt(0)' if array else 'a.load()'
    def display(v):return 'println(('+v+').name)' if ref else 'println('+v+')'
    factory='arrayOf' if ref else ty.lower()+'ArrayOf'
    new=t+('('+factory+'('+one+','+two+'))' if array else '('+one+')')
    if n=='<init>' and array and a==['Int']:new=t+'(2)'
    init='val a='+new+';'
    if n=='<init>':return init+display(load)
    if n=='size':return init+'println(a.size)'
    if n=='toString':return init+'println(a.toString())'
    name=n.removesuffix('At')
    if name=='load':return init+display(load)
    args=idx+((one+',') if name.startswith('compare') else '')+two
    call='a.'+n+'('+args+')'
    if name=='store':op=call
    elif name=='compareAndSet':op='println('+call+');println('+call+')'
    else:op=display(call)
    return init+op+';'+display(load)
