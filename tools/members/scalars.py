from witnesses_members import typename,types,show
def enums(d):
    t=d['class'];n=d['name']
    if d['kind']=='enum-entry':return f'val v={t}.{n};println(v.name);println(v.ordinal)'
    if n=='entries':return f'val all={t}.entries;println(all.size);println(all[1].name)'
    if n=='values':return f'val all={t}.values();println(all.size);println(all[0].name)'
    if n=='valueOf':return f'val key={t}.entries[1].name;println({t}.valueOf(key).ordinal)'
    if n=='contains':return "println(CharCategory.LOWERCASE_LETTER.contains('q'));println(CharCategory.LOWERCASE_LETTER.contains('Q'))"
    if n=='code':return 'println(CharCategory.LOWERCASE_LETTER.code);println(CharCategory.CURRENCY_SYMBOL.code)'

def errors(d):
    t=d['class'];n=d['name'];a=types(d)
    if n=='<init>':
        inputs=['IllegalStateException("root")' if 'Throwable' in s else '"problem"' for s in a]
        call=t+'('+','.join(inputs)+')'
        if len(a)==1 and 'Throwable' in a[0]:
            return 'val e='+call+';println(e.cause!!.message)'
        return 'val e='+call+';println(e.message)'+(';println(e.cause!!.message)' if len(a)>1 else '')
    if n=='message':return 'val e:Throwable=Throwable("broken");println(e.message)'
    if n=='cause':return 'val e:Throwable=Throwable("outer",Throwable("inner"));println(e.cause!!.message)'

def values(d):
    t=typename(d);n=d['name'];a=types(d)
    if t=='Any':
        return 'val a=Any();val b=Any();'+{
            '<init>':'println(a!==b)','hashCode':'println(a.hashCode()==a.hashCode())',
            'equals':'println(a.equals(a));println(a.equals(b))','toString':'println(a.toString().startsWith("java.lang.Object@"))'}[n]
    if t=='Result':
        return {'success':'println(Result.success(42).getOrNull())','failure':'println(Result.failure<Int>(IllegalArgumentException("bad")).isFailure)',
                'isSuccess':'println(runCatching { 42 }.isSuccess)','isFailure':'println(runCatching { check(false);42 }.isFailure)',
                'getOrNull':'println(runCatching { 42 }.getOrNull());println(runCatching { check(false);42 }.getOrNull())',
                'exceptionOrNull':'println(runCatching { check(false);42 }.exceptionOrNull()!=null)',
                'toString':'println(runCatching { 42 }.toString())'}[n]
    if t=='KotlinVersion':
        if n=='CURRENT':return 'println(KotlinVersion.CURRENT.toString())'
        if n=='MAX_COMPONENT_VALUE':return 'println(KotlinVersion.MAX_COMPONENT_VALUE)'
        if n=='<init>':return 'val v=KotlinVersion('+('1,2,3' if len(a)==3 else '2,1')+');println(v.toString())'
        arg={'compareTo':'KotlinVersion(1,0,0)','equals':'KotlinVersion(1,2,3)','isAtLeast':'1,2,4' if len(a)==3 else '1,2'}.get(n,'')
        return 'val v=KotlinVersion(1,2,3);println(v.'+n+('('+arg+')' if d['kind']=='fun' else '')+')'
    if t in ('Pair','Triple','IndexedValue','TimedValue'):
        timed=t=='TimedValue'
        init='val a='+t+'('+{'Pair':'20,22','Triple':'10,12,20','IndexedValue':'3,42','TimedValue':'42,3.toDuration(DurationUnit.SECONDS)'}[t]+');'
        if n=='equals':
            values={'Pair':'10,1','Triple':'10,12,22','IndexedValue':'9,42','TimedValue':'41,3.toDuration(DurationUnit.SECONDS)'}[t]
            return init+'println(a.equals('+init.split('=',1)[1][:-1]+'));println(a.equals('+t+'('+values+')))'
        if n in ('<init>','copy'):
            start=init
            if n=='copy':
                args={'Pair':'4,5','Triple':'1,2,3','IndexedValue':'2,6','TimedValue':'5,2.toDuration(DurationUnit.MINUTES)'}[t]
                start+=f'val v=a.copy({args});'
            else:start+='val v=a;'
            return start+{'Pair':'println(v.first+v.second)','Triple':'println(v.first+v.second+v.third)',
                          'IndexedValue':'println(v.index+v.value)','TimedValue':'println(v.value);println(v.duration.inWholeSeconds)'}[t]
        call='a.'+n+('()' if d['kind']=='fun' else '')
        if timed and n in ('duration','component2'):call+='.inWholeSeconds'
        return init+'println('+call+')'

def point(d):
    from containers import ranges
    if typename(d)=='CodePointIndexedIterator':
        init='val it:CodePointIndexedIterator="A😀B".codePointIterator(1);'
        n=d['name']
        if n=='advanceByCodePoints':return init+'it.advanceByCodePoints(1);println(it.nextIndex());it.advanceByCodePoints(-1);println(it.nextIndex())'
        return init+'println(it.'+n+'()'+('.code' if n in ('next','previous') else '')+')'
    if typename(d)=='CodePointSequence':
        return 'val it="😀B".asCodePointSequence().iterator();println(it.next().code)'
    if typename(d)!='CodePoint':
        if typename(d) in ('CodePointProgression','CodePointRange'):return ranges(d)
        return
    n=d['name'];a=types(d)
    if n in ('MIN_VALUE','MAX_VALUE'):return f'println(CodePoint.{n}.code)'
    if n=='fromChar':return "println(CodePoint.fromChar('A').code)"
    if n=='fromSurrogatePair':return 'println(CodePoint.fromSurrogatePair(55357.toChar(),56832.toChar()).code)'
    if n=='isSurrogatePair':return 'println(CodePoint.isSurrogatePair(55357.toChar(),56832.toChar()))'
    init='val p=CodePoint(128512);'
    if n=='<init>':return init+'println(p.code)'
    if n=='toSingleChar':return 'println(CodePoint(65).toSingleChar().code)'
    if n=='toCharArray':return init+'val arr=p.toCharArray();println(arr.size);println(arr[1].code)'
    if n=='toSurrogatePair':
        return init+('println(p.toSurrogatePair { hi,lo -> hi.code+lo.code })' if a else 'val pair=p.toSurrogatePair();println(pair.first.code);println(pair.second.code)')
    arg='CodePoint(128513)' if a==['CodePoint'] else '3' if a else ''
    call='p.'+n+('('+arg+')' if d['kind']=='fun' else '')
    if d['type']=='CodePoint':call+='.code'
    if d['type']=='CodePointRange':call+='.last.code'
    return init+'println('+call+')'
