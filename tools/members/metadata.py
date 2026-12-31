from witnesses_members import typename,types

def reflection(d):
    t=typename(d);n=d['name'];a=types(d)
    if t=='KClass':
        return 'val c=Int::class;'+{'qualifiedName':'println(c.qualifiedName)','simpleName':'println(c.simpleName)',
            'isInstance':'println(c.isInstance(42));println(c.isInstance("value"))','equals':'println(c.equals(Int::class));println(c.equals(Long::class))',
            'hashCode':'println(c.hashCode()==c.hashCode())'}[n]
    if t=='KType':
        return 'val x=typeOf<Int?>();'+{'arguments':'println(x.arguments.size)','isMarkedNullable':'println(x.isMarkedNullable)',
            'classifier':'println(x.classifier==Int::class)'}[n]
    if t=='KTypeProjection':
        pre='val p=KTypeProjection(KVariance.INVARIANT,typeOf<Int?>());'
        if n=='equals':return pre+'println(p.equals(KTypeProjection.invariant(typeOf<Int?>())));println(p.equals(KTypeProjection.STAR))'
        if n=='hashCode':return pre+'println(p.hashCode()==KTypeProjection.invariant(typeOf<Int?>()).hashCode())'
        if n in ('invariant','contravariant','covariant'):return 'println(KTypeProjection.'+n+'(typeOf<Int>()).toString())'
        if n=='STAR':return 'println(KTypeProjection.STAR.toString())'
        if n=='copy':return pre+'println(p.copy(KVariance.OUT,typeOf<String>()).toString())'
        if n=='<init>' or n=='toString':return pre+'println(p.toString())'
        prop=n if not n.startswith('component') else n+'()'
        return pre+'println(p.'+prop+'!!'+('.name' if n in ('variance','component1')else'.isMarkedNullable')+')'
    if t=='KTypeParameter':
        return 'val params=List::class.typeParameters;val a=params[0];println(a.'+n+{'variance':'.name','upperBounds':'.size'}.get(n,'')+')'
    if t=='KCallable':return 'println(Record::value.name)'
    if t=='KProperty0':return 'val r=Record(42);val p=r::value;println(p.get())'
    if t=='KMutableProperty0':return 'val r=Record(42);val p=r::value;p.set(5);println(r.value)'
    if t=='KProperty1':return 'val r=Record(42);println(Record::value.get(r))'
    if t=='KMutableProperty1':return 'val r=Record(42);Record::value.set(r,5);println(r.value)'
    if t in ('KProperty2','KMutableProperty2'):
        return 'val r=Record(42);val p=Record::class.members.filterIsInstance<KMutableProperty2<Record,Int,Int>>().single();'+(
            'println(p.get(r,1))' if n=='get' else 'p.set(r,1,8);println(r.value)')
    raise ValueError(t)

def delegated(d):
    t=typename(d);n=d['name'];a=types(d)
    prop='String::length'
    if t=='MatchNamedGroupCollection':
        return '', 'val p=Regex("(?<name>[a-z]+)");val m=p.find("23hi",0)!!;val groups=m.groups as MatchNamedGroupCollection;println(groups["name"]!!.value)'
    if t in ('DeepRecursiveScope','DeepRecursiveFunction'):
        if n=='invoke':return '', 'val g=DeepRecursiveFunction<Int,Int>{it};val f=DeepRecursiveFunction<Int,Int>{x->g(x)};try{println(f(4))}catch(e:UnsupportedOperationException){println(e.message)}'
        if a==['U']:return '','val a=DeepRecursiveFunction<Int,Int> {x->x+1};val b=DeepRecursiveFunction<Int,Int> {n->a.callRecursive(n)};println(b(3))'
        return '','val f=DeepRecursiveFunction<Int,Int>{n->if(n==0) 3 else callRecursive(n-1)+2};println(f(10))'
    if t=='Grouping':
        return '','val g=listOf(1,2);'+('println(g.groupingBy { it%2 }.sourceIterator().next())' if n=='sourceIterator' else 'println(g.groupingBy { it%2 }.keyOf(5))')
    if t=='ObservableProperty':
        pre='val d=Value(4);'
        body={'<init>':'println(d.getValue(null,String::length))','getValue':'println(d.getValue(null,String::length))',
              'setValue':'d.setValue(null,String::length,7);println(d.getValue(null,String::length))','toString':'println(d.toString())'}
        return 'class Value(v:Int):ObservableProperty<Int>(v)',pre+body[n]
    if t=='Delegates':
        init={'observable':'Delegates.observable(4){_,old,new -> println(old+new)}',
              'vetoable':'Delegates.vetoable(4){_,_,new -> new<10}',
              'notNull':'Delegates.notNull<Int>()'}[n]
        return '','val x='+init+'; x.setValue(null,String::length,7); x.setValue(null,String::length,12);println(x.getValue(null,String::length))'
    if t=='ReadWriteProperty':
        return '','val x:ReadWriteProperty<Any?,Int> = Delegates.notNull<Int>();x.setValue(null,String::length,42);println(x.getValue(null,String::length))'
    if t=='ReadOnlyProperty':
        return '','val x=ReadOnlyProperty<Any?,Int>{_,_->42};println(x.getValue(null,String::length))'
    if t=='PropertyDelegateProvider':
        return '','val p=PropertyDelegateProvider<Any?,Int>{_,_->42};println(p.provideDelegate(null,String::length))'
    raise ValueError(t)

def contexts(d):
    t=typename(d);n=d['name']
    element='class Keyed:AbstractCoroutineContextElement(Key) {companion object Key:CoroutineContext.Key<Keyed>}'
    if t=='Continuation':
        return '', 'val k=Continuation<Int>(EmptyCoroutineContext){println(it.getOrDefault(-1))};'+(
            'println(k.context==EmptyCoroutineContext)' if n=='context' else 'k.resumeWith(Result.success(42))')
    if t=='AbstractCoroutineContextElement':return element,'val e=Keyed();println(e.key===Keyed)'
    if t=='AbstractCoroutineContextKey':
        return element+'\nobject Derived:AbstractCoroutineContextKey<Keyed,Keyed>(Keyed,{it as? Keyed})', 'val e=Keyed();println(e.getPolymorphicElement(Derived)===e);println(e.minusPolymorphicKey(Derived)==EmptyCoroutineContext)'
    if t in ('CoroutineContext','EmptyCoroutineContext'):
        init='val c:'+t+'=EmptyCoroutineContext;'
        action={'get':'println(c[Keyed]==null)','minusKey':'println(c.minusKey(Keyed)==EmptyCoroutineContext)',
                'plus':'println(c.plus(EmptyCoroutineContext)==EmptyCoroutineContext)',
                'fold':'println(c.fold(2){x,_ -> x+1})','toString':'println(c.toString())','hashCode':'println(c.hashCode())'}
        return (element if n in ('get','minusKey') else ''),init+action[n]
    if t=='ContinuationInterceptor':
        decl='class Filter:AbstractCoroutineContextElement(ContinuationInterceptor),ContinuationInterceptor {override fun <T> interceptContinuation(continuation:Continuation<T>):Continuation<T> = continuation}'
        op={'get':'println(f[ContinuationInterceptor]===f)','minusKey':'println(f.minusKey(ContinuationInterceptor)==EmptyCoroutineContext)',
            'interceptContinuation':'f.interceptContinuation(k).resume(42)','releaseInterceptedContinuation':'f.releaseInterceptedContinuation(k);println("released")'}
        return decl,'val f:ContinuationInterceptor=Filter();val k=Continuation<Int>(EmptyCoroutineContext){println(it.getOrDefault(0))};'+op[n]
    if t=='StackTraceRecoverable':
        return 'class Fault:Exception(),kotlin.coroutines.debug.StackTraceRecoverable<Fault> {override fun copyForStackTraceRecovery():Fault=Fault()}','val f=Fault();println(f.copyForStackTraceRecovery()!==f)'
    raise ValueError(t)


def contract(d):
    n=d['name']
    pre='import kotlin.contracts.*\n@OptIn(ExperimentalContracts::class,ExperimentalExtendedContracts::class)\n'
    if n in ('holdsIn','callsInPlace','returnsResultOf'):
        clause={'holdsIn':'(x!=null) holdsIn block','callsInPlace':'callsInPlace(block,InvocationKind.EXACTLY_ONCE)',
                'returnsResultOf':'returnsResultOf(block)'}[n]
        test='x:Int?,' if n=='holdsIn' else ''
        ret='if(x!=null) block() else 0' if n=='holdsIn' else 'block()'
        call='runIt(1){42}' if test else 'runIt{42}'
        return pre+f'inline fun runIt({test}block:()->Int):Int {{ contract {{ {clause} }};return {ret} }}','println('+call+')'
    if n=='returnsParameter':
        return pre+'fun keep(x:Int):Int { contract { returnsParameter(x) }; return x }','println(keep(42))'
    if n=='returnsNotNull' or (n=='implies' and typename(d)=='ContractBuilder'):
        clause='(x!=null) implies returnsNotNull()' if n=='implies' else 'returnsNotNull() implies (x!=null)'
        return pre+'fun keep(x:Int?):Int? { contract { '+clause+' };return x }','println(keep(42));println(keep(null))'
    if n=='returns' and not types(d):
        return pre+'fun checked(x:Int?):Int { contract { returns() implies (x!=null) };return requireNotNull(x) }','println(checked(42))'
    return pre+'fun valid(x:Int?):Boolean { contract { returns(true) implies (x!=null) };return x!=null }','println(valid(42));println(valid(null))'
