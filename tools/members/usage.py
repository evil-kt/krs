"""Supplementary use sites for the types without declared members and platform attributes."""
from annotations import args
from witnesses_members import typename

def platform(d):
    t=typename(d)
    values=args(d).split(',') if args(d) else []
    params=d.get('params',[])
    if len(values)!=len(params):raise ValueError('missing annotation argument '+t)
    attr='@'+d['class']+'('+','.join(p['name']+'='+v for p,v in zip(params,values))+')'
    decl, call=attr+' fun named(x:Int)=x+1','named(41)'
    if t=='JsFileName':
        return attr.replace('@','@file:')+'\n','fun named(x:Int)=x+1','println(named(41))'
    if t in ('HidesFromObjC','RefinesInSwift'):
        decl=attr+' annotation class Hint\n@Hint fun named(x:Int)=x+1'
    if t in ('JsNoRuntime','ThreadLocal','FreezingIsDeprecated'):
        decl,call=attr+' class Entry(val value:Int)','Entry(42).value'
    if t=='ObjCEnum':
        decl,call=attr+' enum class Choice { One, Two }','Choice.Two.ordinal'
    if t=='SharedImmutable':
        decl,call='class Entry('+attr+' val value:Int)','Entry(42).value'
    return '',decl,'println('+call+')'

def source(i,parts):
    header,decl,body=parts
    return (header+'@file:Suppress("OPT_IN_USAGE","OPT_IN_USAGE_ERROR","DEPRECATION","DEPRECATION_ERROR","OPTIONAL_DECLARATION_USAGE_IN_NON_COMMON_SOURCE")\n'
            +f'package m{i}\n'+decl+'\nfun main(){\n'+body+'\n}\n')

def apps(ds):
    for d in ds:
        if d['kind']=='constructor' and d['class'].startswith(('kotlin.js.','kotlin.native.')) and not d['marker']:
            i=2000+d['i']
            yield {'i':i,'id':d['id'],'class':d['class']},source(i,platform(d))

    # These types add no direct member of their own in the pinned common sources.
    # Exercise inherited APIs, declaration metadata, or their role in the DSL.
    for i,(name,parts) in enumerate(empty_types().items(),5000):
        yield {'i':i,'id':'type:'+name,'class':name},source(i,parts)
    # Protected implementations are only reachable through their public protocol.
    yield {'i':5100,'id':'indirect:removeRange','class':'kotlin.collections.ArrayDeque'},source(5100,
        ('','','val q=ArrayDeque<Int>();q.add(1);q.add(2);q.add(3);q.subList(0,2).clear();println(q.size);println(q.first())'))
    yield {'i':5101,'id':'indirect:read','class':'kotlin.time.TestTimeSource'},source(5101,
        ('','import kotlin.time.*\n','val clock=TestTimeSource();val mark=clock.markNow();clock+=3.toDuration(DurationUnit.SECONDS);println(mark.elapsedNow().inWholeMilliseconds)'))

def empty_types():
    uses={
        'kotlin.native.FreezingIsDeprecated':platform({'class':'kotlin.native.FreezingIsDeprecated'}),
        'kotlin.Unit': ('','fun noop():Unit = Unit','noop();println(Unit==Unit)'),
        'kotlin.Nothing':('','fun stop():Nothing = throw IllegalArgumentException("stop")',
            'try {stop()}catch(e:IllegalArgumentException){println(e.message)}'),
        'kotlin.Annotation':('','','val a:Annotation=Suppress("unused");println(a.annotationClass.simpleName)'),
        'kotlin.Function':('','','val f:Function<Int> = {42}; println((f as ()->Int)())'),
        'kotlin.collections.RandomAccess':('','','val a=ArrayList<Int>();a.add(42);println(a is RandomAccess);println(a[0])'),
        'kotlin.enums.EnumEntries':('','import kotlin.time.DurationUnit\n',
            'val es:kotlin.enums.EnumEntries<DurationUnit> = DurationUnit.entries;println(es[1].name)'),
        'kotlin.text.unicode.CodePointIterator':('','import kotlin.text.unicode.*\n',
            'val c:CodePointIterator="😀B".codePointIterator();println(c.next().code)'),
        'kotlin.reflect.KClassifier':('','','val c:kotlin.reflect.KClassifier=Int::class;println(c==Int::class)'),
        'kotlin.reflect.KFunction':('','fun answer()=42','val f:kotlin.reflect.KFunction<Int> = ::answer;println(f.name)'),
        'kotlin.reflect.KProperty':('','class Record(val data:Int)','val p:kotlin.reflect.KProperty<Int> = Record::data;println(p.name)'),
        'kotlin.reflect.KMutableProperty':('','class Record(var data:Int)','val p:kotlin.reflect.KMutableProperty<Int> = Record::data;println(p.name)'),
    }
    from metadata import contract
    # The type of each DSL expression comes from the corresponding common declaration.
    for name,method in [('Effect','returns'),('Returns','returns'),('ReturnsNotNull','returnsNotNull'),
                        ('ConditionalEffect','implies'),('CallsInPlace','callsInPlace'),('HoldsIn','holdsIn')]:
        decl,body=contract({'class':'SimpleEffect','name':method,'params':[]})
        uses['kotlin.contracts.'+name]=('',decl,body)
    return uses
