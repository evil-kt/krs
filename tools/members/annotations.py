from witnesses_members import typename

def args(d):
    name=typename(d)
    table={
        'ContextFunctionTypeParams':'2','Deprecated':'"old",ReplaceWith("new"),DeprecationLevel.WARNING',
        'DeprecatedSinceKotlin':'"1.0","1.2","1.3"','EqualityBound':'Int::class',
        'IntroducedAt':'"2.0"','OptIn':'ExperimentalStdlibApi::class','ParameterName':'"arg"',
        'ReplaceWith':'"new","kotlin.String"','RequiresOptIn':'"reason",RequiresOptIn.Level.ERROR',
        'SinceKotlin':'"1.1"','SubclassOptInRequired':'ExperimentalStdlibApi::class',
        'Suppress':'"UNUSED_VARIABLE"','Throws':'IllegalArgumentException::class',
        'Retention':'AnnotationRetention.RUNTIME','Target':'AnnotationTarget.FUNCTION',
        'JvmSuppressWildcards':'true','CName':'"f","x"','ObjCEnum':'"Name","Other"','ObjCName':'"x","y",true',
        'JsName':'"x"','JsFileName':'"Demo"','JsSymbol':'"x"','JvmExposeBoxed':'"name"','JvmName':'"name"'}
    return table.get(name,'')

def marker(d):return d['marker']

def annotation(d):
    name=d['class']
    if marker(d):
        return '@OptIn('+name+'::class) fun granted(): Int = 7','println(granted())'
    if name=='kotlin.OptIn' and d['kind']=='constructor':
        return '@OptIn(ExperimentalStdlibApi::class) fun granted(): Int = 7','println(granted())'
    if name=='kotlin.RequiresOptIn' and d['kind']=='constructor':
        return '@RequiresOptIn("test") annotation class Gate\n@OptIn(Gate::class) fun allowed(): String = "yes"','println(allowed())'
    head='val a='+name+'('+args(d)+');'
    if d['kind']=='constructor':return '',head+'println(a.annotationClass.simpleName)'
    ty=d['type'];value='a.'+d['name']
    if ty=='ReplaceWith':value+='.expression'
    if ty in ('AnnotationRetention','DeprecationLevel','Level'):value+='.name'
    if ty.startswith('KClass'):value+='.simpleName'
    if d['name'] in ('names','allowedTargets','exceptionClasses','imports','markerClass'):
        value='a.'+d['name']+'.size'
    return '',head+'println('+value+')'
