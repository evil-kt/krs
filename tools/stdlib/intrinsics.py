"""Exercise top-level compiler intrinsics and K2 constants through actual applications.
Compare bytes on stdout so that a missing newline cannot be normalized away."""
from check import *
from oracle import JAVA,LIB,STDLIB

def main():
    jobs={
        'kotlin.io.print(Any?)': ('print("Kotlin 😀")', ['']),
        'kotlin.io.println()': ('println()', ['']),
        'kotlin.io.println(Any?)': ('println("Rust 😀")', ['']),
        'kotlin.io.readln()': ('println(readln())', ['Kotlin\n','Rust\r\n','\n','😀']),
        'kotlin.io.readlnOrNull()': ('println(readlnOrNull())', ['Kotlin\n','Rust\r\n','\n','😀',''])
    }
    for name in ('E','PI','TAU'):
        jobs['kotlin.math.'+name]=('println(kotlin.math.'+name+'.toBits())',[''])
    wrappers={}
    for name,suffix in [('Int',''),('Long','L'),('UInt','u'),('ULong','uL'),('Char','')]:
        sig='kotlin.ranges.contains('+name+'?)'
        lo,hi,good,bad=(["'a'","'c'","'b'","'z'"] if name=='Char' else [v+suffix for v in '1324'])
        wrappers[sig]=f'fun inside(bounds: {name}Range, value: {name}?) = bounds.contains(value)\n'
        jobs[sig]=(f'val r={lo}..{hi};println(inside(r,{good}));println(inside(r,{bad}));println(inside(r,null))',[''])
    success='runCatching { 42 }'
    failure='runCatching { check(false); 42 }'
    for name,op in [
        ('getOrThrow()','.getOrThrow()'),
        ('getOrDefault(R)','.getOrDefault(5)'),
        ('getOrElse((exception:Throwable)->R)','.getOrElse { 6 }'),
        ('recover((exception:Throwable)->R)','.recover { 7 }.getOrThrow()')
    ]:
        rejected=failure+op
        if name=='getOrThrow()':rejected='runCatching { '+rejected+' }.getOrDefault(8)'
        jobs['kotlin.'+name]=('println('+success+op+');println('+rejected+')',[''])
    jobs['kotlin.runCatching(()->R)']=('println('+success+'.isSuccess);println('+failure+'.isFailure)',[''])
    jobs['kotlin.runCatching(T.()->R)']=('println(40.runCatching { this + 2 }.getOrThrow());println(5.runCatching { check(false); this }.isFailure)',[''])
    jobs['kotlin.error(Any)']=('println(runCatching { error("no"); 1 }.isFailure)',[''])
    root=DIR/'intrinsic';root.mkdir(parents=True,exist_ok=True)
    cli=ROOT/'compiler/build/install/krs/bin/krs'
    items=[d for d in inputs(False) if d['signature'] in jobs]
    assert len(items)==len(jobs)
    files=[]
    for d in items:
        i=d['ordinal']
        source=root/f'D{i}.kt'
        fragment=jobs[d['signature']][0]
        source.write_text(f'package application{i}\n'+wrappers.get(d["signature"],'')+f'fun main() {{ {fragment} }}\n')
        files.append(source)
    subprocess.run([JAVA,'-XX:ActiveProcessorCount=2','-Xmx900m','-cp',str(LIB/'*'),
                    'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-classpath',STDLIB,
                    '-jvm-target','21','-d','reference.jar',*files],check=True,cwd=root,timeout=160)
    records={}
    for d,src in zip(items,files):
        i=d['ordinal'];signature=d['signature']
        exe=root/f'app{i}'
        p=subprocess.run([cli,'compile',src,'-o',exe],cwd=root,capture_output=True,timeout=120)
        if p.returncode:raise RuntimeError(p.stderr.decode()[-600:])
        row=dict(id=d['id'],source=digest(src.read_text()),provider='constant' if d['package']=='kotlin.math' else 'rust-builtin',cases=[])
        for data in jobs[signature][1]:
            def run(cmd):
                result=subprocess.run(cmd,input=data.encode(),capture_output=True,cwd=root,timeout=20,check=True)
                return result.stdout.decode()
            ref=run([JAVA,'-cp','reference.jar'+os.pathsep+str(STDLIB),f'application{i}.D{i}Kt'])
            got=run([exe])
            assert ref==got,(signature,ref,got)
            row['cases'].append([data,ref,got])
        records[str(i)]=row
        print('matched',signature,len(row['cases']),flush=True)
    (DIR/'intrinsic.json').write_text(json.dumps(records,ensure_ascii=False))
if __name__=='__main__':main()
