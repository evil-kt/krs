"""Calls requiring runtime contracts or language constructs outside the
common scalar and collection projections. These programs must run on the JVM.
A krs diagnostic is recorded separately, never as a positive runtime result."""
from programs import App

def boundary(d):
    i=d['ordinal'];n=d['name']
    if i in (228,3669,4134,4823):
        setup='val ex=IllegalStateException("hello");'
        body={228:'ex.addSuppressed(IllegalArgumentException("extra"));println(ex.suppressedExceptions.size)',
              3669:'ex.dump();println(ex.message)',
              4134:'println(ex.stackTraceToString().contains("hello"))',
              4823:'ex.addSuppressed(IllegalArgumentException("two"));println(ex.suppressedExceptions[0].message)'}
        return App(setup+body[i],'import kotlin.printStackTrace as dump' if i==3669 else '')
    if i in (1264,1265,2601):
        source='val m='+('mapOf' if i==1264 else 'mutableMapOf')+'("length" to 7);'
        body='m.setValue(null,String::length,42);println(m["length"])' if i==2601 else 'val x:Int=m.getValue(null,String::length);println(x)'
        return App(source+body)
    if i==3306:return App('println(1.order(3));println(3.order(1))','import kotlin.compareTo as order')
    if d['package']=='kotlin.concurrent.atomics' and (i in (3402,3405) or d['receiver'].startswith(('AtomicReference<','AtomicArray<'))):
        imports='import kotlin.concurrent.atomics.*\nimport kotlin.time.DurationUnit'
        if i==3402:return App('val a=AtomicArray<DurationUnit>(2) { DurationUnit.SECONDS };println(a.loadAt(0).name)',imports)
        if i==3405:return App('val a=atomicArrayOfNulls<DurationUnit>(2);println(a.loadAt(1)==null)',imports)
        array=n.endswith("At")
        setup='val a=AtomicArray<DurationUnit>(2) { DurationUnit.SECONDS };' if array else 'val a=AtomicReference(DurationUnit.SECONDS);'
        operation='a.'+n+('(0)' if array else '')+' { if (it==DurationUnit.SECONDS) DurationUnit.DAYS else DurationUnit.HOURS }'
        result='println(a.loadAt(0).name);println(a.loadAt(1).name)' if array else 'println(a.load().name)'
        if n not in ('update','updateAt'):operation='println('+operation+'.name)'
        return App(setup+operation+';'+result,imports)
    if i==3451:
        return App('println(f(42))','import kotlin.contracts.*','app3451.f(Int)',
            definitions='@OptIn(ExperimentalContracts::class) fun f(n:Int?):Int { contract { returns() implies (n!=null) };return requireNotNull(n) }')
    if d['package'].startswith('kotlin.coroutines') or i==4135:
        imports='import kotlin.coroutines.*\nimport kotlin.coroutines.intrinsics.*\nimport kotlin.coroutines.cancellation.*'
        k='val k=Continuation<Int>(EmptyCoroutineContext) { println(it.getOrDefault(-1)) };'
        if i==3452:return App(k+'k.resume(42)',imports)
        if i==3453:return App('val e=CancellationException("cancel",null);println(e.message)',imports)
        if i==3454:return App('val e=CancellationException(null as Throwable?);println(e.cause==null)',imports)
        if i in (3455,3456,3458,3459,3461,3462,3467,3468):
            with_arg=i in (3456,3459,3462,3468)
            receiver='val f:suspend Int.()->Int = {this+2};' if with_arg else 'val f:suspend ()->Int = {42};'
            call='f.'+n+'('+('40,' if with_arg else '')+'k)'
            if n.startswith('create'):call+='.resume(Unit)'
            if n.startswith('startCoroutineUnintercepted'):call='println('+call+')'
            return App(k+receiver+call,imports)
        if i in (3457,3464):
            op='println(x.getPolymorphicElement(Label)===x)' if i==3457 else 'println(x.minusPolymorphicKey(Label)==EmptyCoroutineContext)'
            return App('val x=Label();'+op,imports,definitions='class Label:AbstractCoroutineContextElement(Key) {companion object Key:CoroutineContext.Key<Label>}')
        if i==3460:return App(k+'k.intercepted().resume(42)',imports)
        if i==3463:return App('val n=suspendCoroutineUninterceptedOrReturn<Int>{42};println(n)',imports,suspend=True)
        if i==4809:return App('println(COROUTINE_SUSPENDED===COROUTINE_SUSPENDED)',imports)
        if i==4135:return App('val f=suspend { 42 };println(f())',imports,'kotlin.coroutines.SuspendFunction0.invoke(SuspendFunction0)',suspend=True)
    if i in (3531,3532,3533,4131,4132):
        defs='class Box(var n:Int)'
        call={3531:'println(p.getValue(null,::score))',
              3532:'println(lazyOf(42).getValue(null,::score))',
              3533:'println(Box::n.getValue(b,::score))',
              4131:'p.setValue(null,::score,7);println(b.n)',
              4132:'Box::n.setValue(b,::score,7);println(b.n)'}[i]
        return App(('' if i==3532 else 'val b=Box(42);val p=b::n;')+call.replace('::score','String::length'),definitions=defs)
    if i==3537:return App('val f=DeepRecursiveFunction<Int,Int> { n -> if (n==0) 3 else callRecursive(n-1)+2 };println(f(0));println(f(8));println(f(100000))')
    if i in (3776,3778):
        bound='ClosedRange' if i==3776 else 'OpenEndRange'
        defs=f'fun <R> inBounds(r:R,value:Int?):Boolean where R:{bound}<Int>,R:Iterable<Int> = r.contains(value)'
        return App('println(inBounds(1..3,2));println(inBounds(1..3,null));println(inBounds(1..3,4))',definitions=defs)
    if i==4154:return App('val fmt=HexFormat { upperCase=true };println(255.toHexString(fmt))')
    if i==4810:return App('println(::text.isInitialized);text="ok";println(::text.isInitialized)',definitions='lateinit var text:String')
