"""Concrete constructor/member applications. No member test contributes a
second top-level callable to the standard library count."""
def member(d):
    name=d['signature']
    if d['kind'] in ('val','fun') or d.get('classKind')=='annotation':return
    simple=d['name']
    args={'Boolean':'true','Byte':'2','Short':'2','Int':'2','Long':'2L','Char':"'A'",
          'Float':'1.5f','Double':'1.5','UInt':'2u','ULong':'2uL','UByte':'2u','UShort':'2u'}
    if simple in args and name=='kotlin.'+simple:
        expr='!x' if simple=='Boolean' else 'x.code' if simple=='Char' else 'x.toInt()'
        return f'val x:{simple}={args[simple]};println({expr})'
    if simple.endswith('Array') and simple[:-5] in args and name=='kotlin.'+simple:
        op=simple[0].lower()+simple[1:]+'Of'
        if simple.startswith('U'):op='u'+simple[1:].lower().removesuffix('array')+'ArrayOf'
        return f'val a:{simple}={op}({args[simple[:-5]]});println(a.size);println(a[0])'
    if name in ('kotlin.ranges.IntRange','kotlin.ranges.CharRange','kotlin.ranges.LongRange','kotlin.ranges.UIntRange','kotlin.ranges.ULongRange'):
        t=simple[:-5]
        return f'val r:{simple}={args[t]}..{args[t]};println(r.contains({args[t]}))'
    if name.endswith('Progression') and simple[:-11] in args:
        t=simple[:-11]
        return f'val r:{simple}={args[t]} downTo {args[t]};println(r.first())'
    return {
        'kotlin.Array':'val a:Array<Int> = arrayOf(12);a[0]=42;println(a[0])',
        'kotlin.String':'val x:String="𐐀A";println(x.length);println(x[2])',
        'kotlin.CharSequence':'val x:CharSequence="abc";println(x[1])',
        'kotlin.Pair':'val p=Pair(12,30);println(p.first+p.second)',
        'kotlin.Triple':'val t=Triple(10,12,20);println(t.toList().sum())',
        'kotlin.Result':'val t=runCatching {42};println(t.isSuccess);println(t.getOrThrow())',
        'kotlin.collections.ArrayList':'val a=ArrayList<Int>();a.add(2);println(a.size)',
        'kotlin.collections.List':'val a:List<Int> = listOf(2,3);println(a[1])',
        'kotlin.collections.MutableList':'val a:MutableList<Int> = mutableListOf(1,2);a.add(3);println(a.removeAt(1))',
        'kotlin.collections.Set':'val a:Set<Int> = setOf(1,1,3);println(a.size)',
        'kotlin.collections.MutableSet':'val a:MutableSet<Int> = mutableSetOf(1);println(a.add(1));println(a.add(2))',
        'kotlin.collections.Map':'val a:Map<Int,Int> = mapOf(2 to 3);println(a[2])',
        'kotlin.collections.MutableMap':'val a:MutableMap<Int,Int> = mutableMapOf(2 to 3);a[2]=42;println(a[2])',
        'kotlin.collections.Iterable':'val a:Iterable<Int> = listOf(2,4);println(a.sum())',
        'kotlin.collections.Collection':'val a:Collection<Int> = listOf(2,4);println(a.size)',
        'kotlin.collections.MutableCollection':'val a:MutableCollection<Int> = mutableListOf(2);println(a.add(3));println(a.size)',
        'kotlin.collections.HashMap':'val a=HashMap<Int,Int>();a[3]=42;println(a[3])',
        'kotlin.collections.LinkedHashMap':'val a=LinkedHashMap<Int,Int>();a[3]=42;println(a[3])',
        'kotlin.collections.HashSet':'val a=HashSet<Int>();println(a.add(4));println(a.add(4))',
        'kotlin.collections.LinkedHashSet':'val a=LinkedHashSet<Int>();println(a.add(4));println(a.add(4))',
        'kotlin.Comparator':'val c=Comparator<Int>{a,b->a-b};println(c.compare(6,4))',
        'kotlin.concurrent.atomics.AtomicInt':'val a=AtomicInt(2);a.store(42);println(a.load())',
        'kotlin.concurrent.atomics.AtomicLong':'val a=AtomicLong(2L);a.store(42L);println(a.load())',
        'kotlin.concurrent.atomics.AtomicIntArray':'val a=AtomicIntArray(3){it};a.storeAt(1,42);println(a.loadAt(1))',
        'kotlin.concurrent.atomics.AtomicLongArray':'val a=AtomicLongArray(3){it.toLong()};a.storeAt(1,42L);println(a.loadAt(1))',
        'kotlin.random.Random':'val r=Random(17);println(r.nextUInt());println(r.nextULong(8uL))',
        'kotlin.text.StringBuilder':'val t=StringBuilder();t.append("A");t.append(7);println(t.length);println(t.toString())',
        'kotlin.text.HexFormat':'val fmt=HexFormat.Default;println(255.toHexString(fmt))',
        'kotlin.text.unicode.CodePoint':'val c=CodePoint(0x1F600);println(c.code);println(c.size);println(c.isSupplementary)',
        'kotlin.text.CharCategory':"println('a'.category.value)",
        'kotlin.time.Duration':'val t=2.toDuration(DurationUnit.SECONDS);println(t.inWholeMilliseconds)',
        'kotlin.time.DurationUnit':'println(1.toDuration(DurationUnit.MINUTES).inWholeSeconds)',
        'kotlin.time.Instant':'val past=Instant.DISTANT_PAST;println(past.isDistantPast)',
        'kotlin.time.TimedValue':'val t=measureTimedValue {42};println(t.value);println(t.duration.inWholeNanoseconds>=0L)',
        'kotlin.reflect.KClass':'println(Int::class.simpleName);println(Int::class.qualifiedName)',
        'kotlin.reflect.KType':'println(typeOf<Int?>().isMarkedNullable)',
        'kotlin.coroutines.EmptyCoroutineContext':'println(EmptyCoroutineContext==EmptyCoroutineContext)'
    }.get(name)
