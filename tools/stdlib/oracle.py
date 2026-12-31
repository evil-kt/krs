"""Generate ordinary Kotlin/JVM callers, using typed receivers and callback values.
Failures are attached to the individual declaration before retrying its neighbours."""
from check import *
from cases import collect, helper_kotlin, DATA
import time

LIB=ROOT/'compiler/build/install/krs/lib'
JAVA=Path(os.environ['JAVA_HOME'])/'bin/java' if os.environ.get('JAVA_HOME') else 'java'
STDLIB=LIB/'kotlin-stdlib-2.5.0.jar'
PRELUDE='''@file:OptIn(kotlin.ExperimentalUnsignedTypes::class, kotlin.ExperimentalStdlibApi::class)
@file:Suppress("DEPRECATION", "DEPRECATION_ERROR","OPT_IN_USAGE_ERROR","EXTENSION_SHADOWED_BY_MEMBER")
package reference
import kotlin.random.Random
import kotlin.concurrent.atomics.*
'''
BASE='''
fun base(n:Int):List<Int> = when(n) {
 0 -> listOf(3,1,4,1,5,2)
 1 -> listOf(2)
 2 -> emptyList()
 else -> listOf(1,2,3,4,5)
}
fun text(n:Int):String = when(n){0->"CAD AEB".replace(" ","");1->"B";2->"";else->"ABCDE"}
fun failure(t: Throwable):String = when (t) {
 is IndexOutOfBoundsException -> "!INDEX"
 is NoSuchElementException -> "!NO_ELEMENT"
 is IllegalArgumentException -> "!ARGUMENT"
 is UnsupportedOperationException -> "!UNSUPPORTED"
 is IllegalStateException -> "!STATE"
 is ArithmeticException -> "!ARITHMETIC"
 else -> throw t
}
fun norm(x:Any?):String=when(x){
 null -> "null"
 is Unit -> "unit"
 is AtomicInt -> norm(x.load())
 is AtomicLong -> norm(x.load())
 is AtomicIntArray -> norm((0 until x.size).map { x.loadAt(it) })
 is AtomicLongArray -> norm((0 until x.size).map { x.loadAt(it) })
 is Char -> x.code.toString()
 is Float -> x.toBits().toString()
 is Double -> x.toBits().toString()
 is IntRange -> "("+x.first+","+x.last+")"
 is LongRange -> "("+x.first+","+x.last+")"
 is CharRange -> "("+x.first.code+","+x.last.code+")"
 is UIntRange -> "("+x.first+","+x.last+")"
 is ULongRange -> "("+x.first+","+x.last+")"
 is IntProgression -> "("+x.first+","+x.last+","+x.step+")"
 is LongProgression -> "("+x.first+","+x.last+","+x.step+")"
 is UIntProgression -> "("+x.first+","+x.last+","+x.step+")"
 is ULongProgression -> "("+x.first+","+x.last+","+x.step+")"
 is CharProgression -> "("+x.first.code+","+x.last.code+","+x.step+")"
 is IndexedValue<*> -> norm(x.index to x.value)
 is Map.Entry<*,*> -> norm(x.key to x.value)
 is Map<*,*> -> norm(x.map{it.key to it.value})
 is Pair<*,*> -> "("+norm(x.first)+","+norm(x.second)+")"
 is Sequence<*> -> norm(x.toList())
 is Iterable<*> -> x.joinToString(",", "[", "]"){norm(it)}
 is Array<*> -> norm(x.toList())
'''
BASE+=''.join(' is '+t+'Array -> norm(x.toList())\n' for t in "Int Long Byte Short Boolean Double Float Char UInt ULong UByte UShort".split())
BASE+=' else -> x.toString()\n}\n'

def emit(root,batch):
    files=[];positions={}
    helpers=set()
    for offset in range(0,len(batch),50):
        part=batch[offset:offset+50]
        name=f'C{offset}.kt'
        imports=sorted(set(f'import {c.fq} as ref_{c.name}' for c in part))
        imports+=sorted({'import '+x for c in part for x in c.imports})
        if any(c.name=='rangeTo' for c in part):imports.append('import kotlin.ranges.rangeTo')
        imports+=sorted(set('import '+c.fq for c in part if c.name in ('Char','List','MutableList','toMutableMap','listOf','mutableListOf','linkedMapOf','mapOf','setOf','intArrayOf','downTo','code','toInt','arrayOf','map','toList','toTypedArray','toSet','asSequence','associateWith','to','AtomicIntArray','AtomicLongArray','any','sorted','run')))
        code=PRELUDE+'\n'.join(imports)+'\n'
        cases=[]
        for c in part:
            cases.append((code.count('\n')+1,c.id))
            code+=c.jvm()+'\n'
            helpers |= c.helpers
        code+=f'fun run{offset}() {{\n'
        for c in part:
            cases.append((code.count('\n')+1,c.id))
            code+='for (i in intArrayOf('+','.join(map(str,c.variants))+')) try { d'+str(c.id)+'(i) } '
            code+='catch (e:Throwable) { println("'+str(c.id)+'/" + i + "\\t!JVM:" + e.javaClass.name) }\n'
        code+='}\n'
        (root/name).write_text(code)
        files.append(name)
        positions[name]=(cases,imports)
    main=PRELUDE+BASE+'\n'+'\n'.join(helper_kotlin(t) for t in sorted(helpers))+'\nfun main(){\n'
    main+=''.join(f'run{i}()\n' for i in range(0,len(batch),50))+'}\n'
    (root/'Main.kt').write_text(main)
    return files+['Main.kt'],positions

def oracle(root,batch):
    failures={}
    while batch:
        files,positions=emit(root,batch)
        cmd=[JAVA,'-XX:ActiveProcessorCount=2','-Xmx1650m','-cp',str(LIB/'*'),
             'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-classpath',STDLIB,
             '-jvm-target','21','-Xno-optimize','-d','reference.jar',*files]
        p=subprocess.run(cmd,cwd=root,capture_output=True,text=True,timeout=540)
        if not p.returncode:break
        bad={}
        (root/'errors.log').open('a').write(p.stderr+'\n')
        for file,line,why in re.findall(r'(C\d+.kt):(\d+):\d+: error: ([^\n]+)',p.stderr):
            where,imports=positions[file]
            selected=[i for row,i in where if row<=int(line)]
            if selected:bad[selected[-1]]=why
            else:
                for c in batch:
                    if 'import '+c.fq+' as ref_'+c.name in imports and c.name in why:bad[c.id]=why
        if not bad:raise RuntimeError(p.stderr[:1300])
        failures.update(bad)
        batch=[c for c in batch if c.id not in bad]
    if not batch:return {},failures
    run=subprocess.run([JAVA,'-XX:ActiveProcessorCount=2','-Xmx512m','-cp','reference.jar'+os.pathsep+str(STDLIB),
                        'reference.MainKt'],text=True,capture_output=True,cwd=root,timeout=100,input='line\n'*8)
    if run.returncode: raise RuntimeError(run.stderr[:900])
    lines={k:v for k,v in (row.split('\t',1) for row in run.stdout.splitlines())}
    assert set(lines)=={f'{c.id}/{n}' for c in batch for n in c.variants}
    for key,v in lines.items():
        if v.startswith('!JVM:'):failures[int(key.split('/')[0])]=v
    return {k:v for k,v in lines.items() if int(k.split('/')[0]) not in failures},failures

def main():
    jobs,_=collect(inputs(probe=False))
    output=DIR/'jvm';output.mkdir(parents=True,exist_ok=True)
    expected={}; rejected={}
    cases=list(jobs.values())
    stable=lambda c:digest(BASE+PRELUDE+c.jvm()+str(c.variants)+str(sorted(helper_kotlin(t) for t in c.helpers)))
    if '--changed' in sys.argv and (output/'checked.json').exists():
        old=json.loads((output/'checked.json').read_text())
        cases=[c for c in cases if stable(c)!=old['version'].get(str(c.id)) or str(c.id) in old['failed']]
        changed={str(c.id) for c in cases}
        expected={k:v for k,v in old["expected"].items() if k.split('/')[0] not in changed and int(k.split('/')[0]) in jobs}
        output=output/'new'
        output.mkdir(exist_ok=True)
    for i in range(0,len(cases),420):
        batch=cases[i:i+420]
        root=output/f'part{i}';root.mkdir(exist_ok=True)
        version=digest(BASE+''.join(c.jvm()+str(c.variants) for c in batch)+Path(__file__).read_text()+Path(__file__).with_name('model.py').read_text())
        cached=root/'results.json'
        if cached.exists() and json.loads(cached.read_text()).get('version')==version:
            result=json.loads(cached.read_text())
        else:
            passed,errors=oracle(root,batch)
            result=dict(version=version,passed=passed,errors={str(k):v for k,v in errors.items()})
            cached.write_text(json.dumps(result))
        expected.update(result['passed']);rejected.update(result['errors'])
        print(i+len(batch),'JVM',len(expected),'outputs',len(rejected),'unresolved',flush=True)
    assert set(expected)=={f'{i}/{v}' for i,c in jobs.items() if str(i) not in rejected for v in c.variants}
    result=dict(expected=expected,failed=rejected,version={str(i):stable(c) for i,c in jobs.items()})
    (DIR/'oracle.json').write_text(json.dumps(result,sort_keys=True))
    (DIR/'jvm/checked.json').write_text(json.dumps(result))
if __name__=='__main__':main()
