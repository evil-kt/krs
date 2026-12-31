"""Application-level tests for APIs with receivers, defaults and local effects.
K2 must select the expected declaration. A diagnostic is never a passing call."""
from check import *
from oracle import JAVA,LIB,STDLIB
from collections import Counter
from model import params
from dataclasses import dataclass
from publish import write_rows
from member_cases import member

ROOT_CASES=DIR/'programs'
@dataclass
class App:
    body:str
    imports:str=''
    intended:str=''
    suspend:bool=False
    definitions:str=''
    def source(self,i):
        return ('@file:Suppress("OPT_IN_USAGE_ERROR","OPT_IN_USAGE","DEPRECATION_ERROR","DEPRECATION","UNREACHABLE_CODE")\n'
                +f'package app{i}\n'+self.imports+'\n'+self.definitions+'\n'+('suspend ' if self.suspend else '')+'fun main() {\n'+self.body+'\n}\n')

def builders(d):
    n=d['name']
    cap='(4)' if len(params(d))>1 else ''
    if n=='buildList':return App('val a=buildList<Int>'+cap+' { add(4);add(7) };println(a.sum())')
    if n=='buildMap':return App('val a=buildMap<Int,Int>'+cap+' { put(1,4); put(1,7) };println(a.size);println(a[1])')
    if n=='buildSet':return App('val a=buildSet<Int>'+cap+' { add(4); add(4);add(7) };println(a.size)')
    if n=='buildString':return App('println(buildString'+cap+' { append("abc"); append(42) })')
    if n in ('joinTo','joinToString'):
        head=d['receiver'].split('<',1)[0]
        init={'BooleanArray':'booleanArrayOf(true,false,true)','DoubleArray':'doubleArrayOf(1.5,2.0,3.0)',
              'FloatArray':'floatArrayOf(1.5f,2.0f,3.0f)','CharArray':"charArrayOf('a','b','c')",
              'Array':'arrayOf(1,2,3)','Iterable':'listOf(1,2,3)','Sequence':'listOf(1,2,3).asSequence()'}
        values=init.get(head,head[0].lower()+head[1:]+'Of(1,2,3)')
        if n=='joinTo':
            return App(f'val b=StringBuilder();b.append("X");{values}.joinTo(b,"|","[","]",2,"...");println(b.toString())')
        return App(f'println({values}.joinToString());println({values}.joinToString("|",limit=2) {{ "v" }})')

def comparators(d):
    if d['package']!='kotlin.comparisons':return
    i=d['ordinal'];n=d['name']
    make={
      3307:'compareBy<Int>(key)',3308:'compareBy<Int,Int>(reverseOrder<Int>(), key)',
      3309:'compareBy<Int>(key,second)',3310:'compareByDescending<Int>(key)',
      3311:'compareByDescending<Int,Int>(reverseOrder<Int>(),key)',
      3388:'naturalOrder<Int>()',3389:'nullsFirst<Int>()',3390:'nullsFirst(reverseOrder<Int>())',
      3391:'nullsLast<Int>()',3392:'nullsLast(reverseOrder<Int>())',3393:'reverseOrder<Int>()',
      3394:'naturalOrder<Int>().flip()',3395:'compareBy<Int>(key).then(naturalOrder<Int>())',
      3396:'compareBy<Int>(key).thenBy(second)',3397:'compareBy<Int>(key).thenBy(reverseOrder<Int>(),second)',
      3398:'compareBy<Int>(key).thenByDescending(second)',3399:'compareBy<Int>(key).thenByDescending(reverseOrder<Int>(),second)',
      3400:'compareBy<Int>(key).thenComparator { a,b -> a-b }',
      3401:'compareBy<Int>(key).thenDescending(naturalOrder<Int>())'}
    prefix='val key:(Int)->Int={it%2};val second:(Int)->Int={it};'
    if i in (3313,3315):
        args='key,second' if i==3315 else 'key'
        return App(prefix+f'println(compareValuesBy(4,2,{args}));println(compareValuesBy(3,2,{args}))')
    if i not in make:return
    test='println(c.compare(4,2));println(c.compare(3,2));println(c.compare(3,3))'
    if n.startswith('nulls'):test+=';println(c.compare(null,2));println(c.compare(3,null));println(c.compare(null,null))'
    return App((prefix if 'key' in make[i] else '')+'val c='+make[i]+';'+test,
               'import kotlin.comparisons.reversed as flip' if i==3394 else '')

def effects(d):
    n=d['name'];i=d['ordinal']
    if d['receiver']=='Result<T>' and n in ('fold','onSuccess','onFailure','map','mapCatching','recoverCatching'):
        fragments=[]
        for fail in ['true','false']:
            expr='runCatching { check('+fail+'); 4 }'
            call={
              'fold':'.fold({ it+3 }, { 8 })',
              'onSuccess':'.onSuccess { observed+=it }.getOrDefault(7)',
              'onFailure':'.onFailure { observed+=1 }.getOrDefault(7)',
              'map':'.map { it+1 }.getOrDefault(8)',
              'mapCatching':'.mapCatching { check(it>5); it }.getOrDefault(9)',
              'recoverCatching':'.recoverCatching { check(false); 8 }.getOrDefault(6)'
            }[n]
            fragments.append('println('+expr+call+')')
        return App('var observed=0;'+ ';'.join(fragments)+';println(observed)')
    if n=='fromBits':
        return App('println(Float.fromBits(1065353216).toBits())' if i==3526 else
                   'println(Double.fromBits(4607182418800017408L).toBits())')
    if n=='TODO':
        reason='"deferred"' if params(d) else ''
        return App('println(runCatching { TODO('+reason+'); 42 }.isFailure)')
    if n in ('measureTime','measureTimedValue') and d['receiver']!='TimeSource':
        receiver='TimeSource.Monotonic.' if d['receiver']!='_' else ''
        value=n=='measureTimedValue'
        body='var calls=0;val t='+receiver+n+' { calls++; '+('42' if value else '')+' };println(calls);'
        body+=('println(t.value);println(t.duration.inWholeNanoseconds>=0L)' if value else 'println(t.inWholeNanoseconds>=0L)')
        return App(body,'import kotlin.time.*')

def platform(d):
    i=d['ordinal']
    reflection='import kotlin.reflect.*'
    coroutine='import kotlin.coroutines.*'
    if i==3888:return App('println(Int::class.cast(42));println(runCatching { Int::class.cast("wrong") }.isFailure)',reflection)
    if i==3889:return App('println(Int::class.safeCast(42));println(Int::class.safeCast("wrong"))',reflection)
    if i==3890:return App('println(typeOf<Int?>().isMarkedNullable);println(typeOf<String>().isMarkedNullable)',reflection)
    if i==4808:return App('println(coroutineContext==EmptyCoroutineContext)',coroutine,suspend=True)
    if i in (3465,3469):
        return App('val v=suspendCoroutine<Int> { it.resume(42) };println(v)',coroutine,suspend=True)
    if i==3466:
        return App('try { suspendCoroutine<Int> { it.resumeWithException(IllegalStateException("lost")) } } catch (e: IllegalStateException) { println("caught") }',coroutine,suspend=True)
    if i==4677:return App('val xs=Triple(20,12,10).toList();println(xs.sum())')
    if i==3534:return App('val x:Int?=null;val y:Int?=42; println(x.hashCode());println(y.hashCode())')
    if i==4680:return App('val x:Int?=null;val y:Int?=42; println(x.toString());println(y.toString())')
    if i==3668:return App('val x:String?=null;val y:String?="yes";println(x+"!");println(y+"!")')

def streams(d):
    i=d['ordinal'];n=d['name']
    if i in (3207,3208):
        make='mapOf' if i==3207 else 'mutableMapOf'
        expr=make+'(1 to 10).withDefault { calls++;it+10 }.getValue'
        return App(f'var calls=0;println({expr}(1));println({expr}(3));println(calls)')
    if i==3982:return App('println(sequenceOf(sequenceOf(1,2),sequenceOf(3,4)).flatten().sum())')
    if i==3995:return App('var calls=0;println(emptySequence<Int>().ifEmpty{ calls++;sequenceOf(41,1) }.sum());println(sequenceOf(4,8).ifEmpty{calls++;sequenceOf(1,2)}.sum());println(calls)')
    if i==4065:return App('val x:Sequence<Int>?=sequenceOf(1,2);val empty:Sequence<Int>?=null;println(x.orEmpty().sum());println(empty.orEmpty().count())')
    if i==4076:return App('println(sequenceOf<Int?>(1,2).requireNoNulls().toList().sum());println(runCatching { sequenceOf<Int?>(1,null,2).requireNoNulls().toList() }.isFailure)')
    if i in (1077,1081,1082,1097,1098,1113,1114,1127,1131,1132,3974,3976,3978,3980):
        head=d['receiver'].split('<')[0]
        src={'Array':'arrayOf(1,3)','Iterable':'listOf(1,3)','Map':'mapOf(1 to 2,3 to 4)','Sequence':'sequenceOf(1,3)'}[head]
        dest='(mutableListOf(9))' if n.endswith('To') else ''
        action='idx,x->sequenceOf(idx,x)' if 'Indexed' in n else 'e->sequenceOf(e.key,e.value)' if head=='Map' else 'e->sequenceOf(e,e+1)'
        return App(f'println({src}.{n}{dest} {{ {action} }}.sum())')
    if i in (246,247,814,815,1139,1154,1197,1198,2335,2434):
        pre='val m=listOf(1,3,2,4).groupingBy { it%2 }.'
        args=['mutableMapOf(0 to 5)'] if n.endswith('To') else []
        if n.startswith('aggregate'):args.append('{ _,a:Int?,e,first -> if(first) e else a!!+e }')
        if n.startswith('fold'):
            args+=['{ k,e -> k+e }','{ _,a,e -> a+e }'] if i in (1139,1197) else ['10','{ a,e -> a+e }']
        if n.startswith('reduce'):args.append('{ _,a,e -> a+e }')
        return App(pre+n+'('+','.join(args)+');println(m[0]);println(m[1])')
    if i in (1323,1324,3994,4281):
        src={1323:'arrayOf(1,3,2)',1324:'listOf(1,3,2)',3994:'sequenceOf(1,3,2)',4281:'"abc"'}[i]
        key='it.code' if i==4281 else 'it'
        return App('val m='+src+'.groupingBy { '+key+'%2 }.eachCount();println(m[1]);println(m[0])')
    if i in (3987,3988,3989):
        action={3987:'generateSequence { calls++; if (calls<4) calls else null }',
                3988:'generateSequence({seeds++; 1}) { calls++; it+1 }',
                3989:'generateSequence(1) { calls++; it+1 }'}[i]
        return App(('var seeds=0;' if i==3988 else '')+'var calls=0;println('+action+'.take(2).sum());println(calls)'+(';println(seeds)' if i==3988 else ''))
    if i==3924:return App('println(sequenceOf(1,2).asIterable().sum())')
    if i==3925:return App('val a=listOf(1,2);println(a.iterator().asSequence().sum())')
    if i==4004:return App('val it=iterator<Int> { yield(20); yield(22) };println(it.next()+it.next())')
    if i==4083:return App('println(sequence<Int> { yield(20); yield(22) }.sum())')
    if i==240:return App('println(Iterable<Int>{ listOf(20,22).iterator() }.sum())')
    if i==3916:return App('println(Sequence<Int>{ listOf(20,22).iterator() }.sum())')
    if i==3217:return App('val it=listOf(20,22).iterator().withIndex();println(it.next().value);println(it.next().index)')
    if i==4323:return App('val it="abc".iterator();println(it.nextChar());println(it.nextChar())')
    if i==1210:return App('val a=listOf(20,22);var total=0;a.iterator().forEach { total+=it };println(total)')
    if i==1480:return App('val a=listOf(42);val it=a.iterator().iterator();println(it.next())')
    if i in (1481,1482):
        start='mutableMapOf' if i==1482 else 'mapOf'
        return App(f'val m={start}(42 to 7);val it=m.iterator();println(it.next().key)')
    if i==3958:return App('println(sequenceOf(1,2).filterIsInstance<Int>().sum())')
    if i==3959:return App('println(sequenceOf(1,2).filterIsInstanceTo<Int,MutableList<Int>>(mutableListOf(4)).sum())')

def codepoints(d):
    i=d['ordinal'];imports='import kotlin.text.unicode.*'
    if i==4593:return App('val buf=StringBuilder();buf.appendCodePoint(CodePoint(128512));println(buf.length);println(buf.toString())',imports)
    receiver={4594:'val s:CharSequence="A😀B";',4595:'val s="A😀B";',4596:'val s="A😀B".toCharArray();',
        4608:'val s="A😀B".toCharArray();',4609:'val s:CharSequence="A😀B";',4610:'val s="A😀B";',
        4611:'val s="A😀B".toCharArray();',4612:'val s="A😀B".toCharArray();'}.get(i)
    if not receiver:return
    if i<=4596:
        args='1,4' if i==4596 else ''
        return App(receiver+f'println(s.asCodePointSequence({args}).count())',imports)
    params='1,4' if i==4611 else '1,0,4' if i==4612 else '1'
    return App(receiver+f'val it=s.codePointIterator({params});println(it.next().code);println(it.nextIndex());println(it.previousIndex());println(it.previous().code);it.advanceByCodePoints(1);println(it.next().code);println(it.hasNext())',imports)

def appenders(d):
    i=d['ordinal'];n=d['name']
    if i==4824:return App('val order=String.CASE_INSENSITIVE_ORDER;println(order.compare("A","a"));println(order.compare("a","D"))')
    if i==4430:return App('val f:(Char)->CharSequence={"xy"};println("abc".replaceFirstChar(f))')
    if i==4507:return App('val b=StringBuilder();b.append("Krs");val a=charArrayOf(\'a\',\'b\',\'c\',\'d\');b.toCharArray(a,1,0,3);println(a.concatToString())')
    specs={
        4160:'x',4164:'x,"a",null',4165:'cs,"b",null',4166:'s,"b",null',
        4167:'',4169:'x',4172:"'a'",4175:'cs',4176:'cs',4182:'s',4185:'"abc",1,3'}
    if i not in specs:return
    ty='Appendable' if i in (4165,4167,4172,4175,4185) else 'StringBuilder'
    arg=specs[i]
    head='val buf=StringBuilder();val b:'+ty+'=buf;'
    if arg.startswith('x'):head+='val x=42 to 1;' if i==4169 else 'val x=42;'
    if arg.startswith('s'):head+='val s:String?="S";'
    if arg.startswith('cs'):head+='val cs:CharSequence?=null;'
    return App(head+'b.call('+arg+');println(b.toString())','import kotlin.text.'+n+' as call',
               'kotlin.text.appendLine(StringBuilder,Any)' if i==4169 else '')

def patterns(d):
    i=d['ordinal']
    if i in (4539,4540,4541):
        args={4539:'',4540:'RegexOption.IGNORE_CASE',4541:'setOf(RegexOption.IGNORE_CASE,RegexOption.LITERAL)'}[i]
        return App(f'val p="aa".toRegex({args});println(p.matches("AA"));println(p.matches("aa"));println(p.matches("b"))')
    prefix='val p="[0-9]+".toRegex();val text="a12,b345.";'
    case={
        4211:'println(text.contains(p));println("abc".contains(p))',
        4345:'println(text.matches(p));println("003".matches(p))',
        4415:'var calls=0;println(text.replace(p) { calls++; "value" });println(calls)',
        4416:'println(text.replace(p,"_"))',
        4427:'println(text.replaceFirst(p,"_"))',
        4455:'val parts=text.split(p,2);println(parts.size);println(parts[0]);println(parts[1])',
        4458:'println(text.splitToSequence(p,0).count())'}
    if i in case:return App(prefix+case[i])
    if i==4274:return App('val m="(?<number>[0-9]+)".toRegex().find("x20",0)!!;println(m.groups["number"]!!.value)')

def local_objects(d):
    i=d['ordinal']
    if i==219:return App('val r=AutoCloseable(closeAction = { println("closed") });r.close()')
    if i==4704:return App('val x=AutoCloseable(closeAction = { println("closed") }).use { println("body");42 };println(x)')
    if i in (3549,3550,3551,3552):
        init={3549:'lazy',3550:'lazy(null)',3551:'lazy(LazyThreadSafetyMode.NONE)',3552:'lazyOf(42)'}[i]
        body=init+(' { println("init");42 }' if i!=3552 else '')
        return App('val x='+body+';println(x.isInitialized());println(x.value);println(x.value);println(x.isInitialized())')
    if i in (3496,3497,3498):
        op={3496:'enumValueOf<DurationUnit>("SECONDS").name',3497:'enumValues<DurationUnit>().size',3498:'enumEntries<DurationUnit>().size'}[i]
        return App('println('+op+')','import kotlin.enums.enumEntries\nimport kotlin.time.DurationUnit')
    if i==3450:return App('println(with(42){contextOf<Int>()})')
    if i in (4661,4662,4665):
        effect={4661:'val clock=s.asClock(Instant.DISTANT_FUTURE);println(clock.now().isDistantFuture)',
                4662:'var count=0;val elapsed=s.measureTime { count++ };println(count);println(elapsed.inWholeNanoseconds>=0L)',
                4665:'val answer=s.measureTimedValue { 42 };println(answer.value);println(answer.duration.inWholeNanoseconds>=0L)'}[i]
        return App('val s:TimeSource=TimeSource.Monotonic;'+effect,'import kotlin.time.*')

def applications(d):
    if d['kind'] not in ('fun','val'):
        case=member(d)
        if case:return App(case,'import kotlin.time.*\nimport kotlin.text.unicode.*\nimport kotlin.random.*\nimport kotlin.concurrent.atomics.*\nimport kotlin.reflect.*\nimport kotlin.coroutines.*')
        return
    return builders(d) or comparators(d) or effects(d) or platform(d) or streams(d) or codepoints(d) or appenders(d) or patterns(d) or local_objects(d)

def split_output(s,ids):
    rows={}
    parts=re.split(r'(?m)^@krs-app-(\d+)@\n',s)
    assert parts.pop(0)=='',s[:180]
    for i,text in zip(parts[::2],parts[1::2]):
        assert i not in rows
        rows[int(i)]=text
    assert set(ids)==set(rows)
    return rows

def reference(apps):
    source=ROOT_CASES
    ids=list(apps)
    for i in ids:(source/f'D{i}.kt').write_text(apps[i].source(i))
    runner='suspend fun main() {\n'+''.join(f'println("@krs-app-{i}@");app{i}.main()\n' for i in ids)+'}\n'
    (source/'Runner.kt').write_text(runner)
    cmd=[JAVA,'-XX:ActiveProcessorCount=2','-Xmx1200m','-cp',str(LIB/'*'),
         'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-classpath',STDLIB,
         '-jvm-target','21','-d','programs.jar','Runner.kt',*[f'D{i}.kt' for i in ids]]
    subprocess.run(cmd,cwd=source,check=True,timeout=240)
    run=subprocess.run([JAVA,'-cp','programs.jar'+os.pathsep+str(STDLIB),'RunnerKt'],cwd=source,
                       capture_output=True,text=True,timeout=90)
    if run.returncode:raise RuntimeError(run.stderr[-1200:])
    if 3669 in apps:assert 'IllegalStateException: hello' in run.stderr and 'app3669' in run.stderr
    return split_output(run.stdout,ids)

def target(apps,docs,stage):
    root=ROOT_CASES
    jobs=[dict(ordinal=i,id=docs[i]['id'],source=v.source(i)) for i,v in apps.items()]
    write_rows(root/'jobs.jsonl',jobs)
    cp=[str(LIB/'*')]
    if '--jar' in sys.argv:cp.insert(0,str(ROOT/'compiler/build/libs/compiler.jar'))
    if stage:cp.insert(0,str(stage))
    subprocess.run([JAVA,'-Xmx1550m','-Xss3m','-cp',os.pathsep.join(cp),'dev.evilkt.krs.cli.MainKt',
                    'stdlib','types',root/'jobs.jsonl','-o',root],check=True,timeout=400)
    out=read(root/'types.jsonl')
    assert len(out)==len(jobs)
    calls={}; errors={}
    for j,r in zip(jobs,out):
        i=j['ordinal']
        assert r['id']==j['id']
        if r['stage']!='emitted':
            errors[i]=r['stage']+' '+r['code']+' '+r['detail'][:170];continue
        expected=apps[i].intended or docs[i]['signature'].split('(')[0]
        selected=[v for v in r['calls'] if v==expected or v.split('(')[0]==expected]
        if docs[i]['kind'] not in ('fun','val'):selected=r['calls']
        if not selected:
            errors[i]='Expected '+expected+' in '+str(r['calls'])[:260];continue
        calls[i]=selected[0]
        run='main().expect("uncaught target error")' if 'fn main() -> Result<' in r['rust'] else 'main()'
        (root/f'd{i}.rs').write_text(r['rust']+'\npub fn run() {println!("@krs-app-'+str(i)+'@");'+run+';}\n')
    actual={}
    if calls:
        with (root/'errors.jsonl').open('w') as log:
            passed,failed=rustc(root,list(calls),log,compile_only=False)
        errors.update(failed)
        if passed:
            run=subprocess.run([root/'verify'],cwd=root,text=True,capture_output=True,timeout=60)
            if run.returncode:raise RuntimeError(run.stderr[-1500:])
            if 3669 in passed:assert 'IllegalStateException: hello' in run.stderr and len(run.stderr.splitlines())>1
            actual=split_output(run.stdout,passed)
    return actual,calls,errors

def main():
    ROOT_CASES.mkdir(exist_ok=True,parents=True)
    docs=inputs(probe=False)
    cases={d['ordinal']:a for d in docs if (a:=applications(d))}
    from boundary_cases import boundary
    extra={d['ordinal']:a for d in docs if d['kind'] in ('fun','val') and (a:=boundary(d))}
    assert set(cases).isdisjoint(extra)
    cases=extra if '--boundary' in sys.argv else {**cases,**extra}
    if '--probe' in sys.argv:
        if '--members' in sys.argv:cases={i:c for i,c in cases.items() if docs[i]['kind'] not in ('fun','val')}
        ids=[int(s) for s in sys.argv[1:] if s.isdigit()]
        if ids:cases={i:cases[i] for i in ids}
    ref=reference(cases)
    stage=DIR/'focus' if '--probe' in sys.argv else None
    if '--stage' in sys.argv:stage=DIR/'staging'
    actual,calls,errors=target(cases,docs,stage)
    evidence={}
    for i,got in actual.items():
        if got!=ref[i]:
            errors[i]=f'JVM {ref[i]!r}, krs {got!r}'
            continue
        evidence[i]=dict(id=docs[i]['id'],provider='frontend' if i in (3451,4135) else 'rust-builtin',source=digest(cases[i].source(i)),
                         call=calls[i],cases=[['',ref[i],got]])
    for i,v in sorted(errors.items()):print('error',i,v)
    print('programs',len(evidence),'of',len(cases))
    if '--probe' in sys.argv:
        (ROOT_CASES/'attempts.json').write_text(json.dumps(evidence))
        return
    assert '--boundary' not in sys.argv
    if errors:sys.exit(1)
    members={i:e for i,e in evidence.items() if docs[i]['kind'] not in ('fun','val')}
    (DIR/'members.json').write_text(json.dumps(members,ensure_ascii=False))
    (DIR/'programs.json').write_text(json.dumps({i:e for i,e in evidence.items() if i not in members},ensure_ascii=False))
if __name__=='__main__':main()
