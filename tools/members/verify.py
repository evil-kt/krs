"""Compile independent Kotlin member calls with K2/JVM and the installed krs.
Every failed compiler stage, exception and stdout difference stays per row."""
import argparse, hashlib, json, os, re, shutil, subprocess, sys
from functools import cache
from collections import Counter
from pathlib import Path
HERE=Path(__file__).resolve().parent
sys.path.insert(0,str(HERE.parent/'stdlib'))
from check import ROOT,UPSTREAM,read,digest,rustc
from oracle import JAVA, LIB, STDLIB
from witnesses_members import build,typename,signature,kind
DIR=ROOT/'build/members'
KRS=ROOT/'compiler/build/install/krs/bin/krs'

def host():
    cp=[str(LIB/'*')]
    if '--jar' in sys.argv:cp.insert(0,str(ROOT/'compiler/build/libs/compiler.jar'))
    return [JAVA,'-Xmx1550m','-Xss3m','-cp',os.pathsep.join(cp),'dev.evilkt.krs.cli.MainKt','stdlib']

def catalog():
    DIR.mkdir(parents=True,exist_ok=True)
    subprocess.run([*host(),'members',UPSTREAM,'-o',DIR/'inventory.jsonl'],check=True,cwd=ROOT)
    members=read(DIR/'inventory.jsonl')
    assert len(set(x['id']for x in members))==len(members)
    for i,x in enumerate(members):
        x['i']=i
        x['group']=kind(x)
    return members

def files(root,jobs):
    root.mkdir(parents=True,exist_ok=True)
    rows=[dict(id=d['id'],ordinal=d['i'],source=s)for d,s in jobs]
    path=root/'jobs.jsonl'
    path.write_text(''.join(json.dumps(r,ensure_ascii=False)+'\n' for r in rows))
    return path

def split_stdout(data, ids):
    arr=re.split(r'(?m)^#krs-member-(\d+)#\n',data)
    assert not arr[0] and len(arr)==len(ids)*2+1, data[-550:]
    result={int(k):v for k,v in zip(arr[1::2],arr[2::2])}
    assert set(ids)==set(result)
    return result

@cache
def compiler_key():
    files=(Path(shutil.which(str(JAVA))),STDLIB,next(LIB.glob("kotlin-reflect-*.jar")),
           next(LIB.glob("kotlin-compiler-embeddable-*.jar")))
    return [(str(x),hashlib.sha256(x.read_bytes()).hexdigest()) for x in files]

def jvm(root,jobs):
    root.mkdir(parents=True,exist_ok=True)
    sources={d['i']:s for d,s in jobs}
    reflect=next(LIB.glob("kotlin-reflect-*.jar"))
    key=digest(str(compiler_key())+json.dumps(sources)+Path(__file__).read_text().split('def native(')[0])
    cache=root/'jvm.json'
    if cache.is_file():
        record=json.loads(cache.read_text())
        if record['key']==key:return {int(k):v for k,v in record['results'].items()}
    for i,s in sources.items():(root/f'M{i}.kt').write_text(s)
    result={}
    remaining=list(sources)
    while remaining:
        runner='fun main() {\n'+''.join(f'println("#krs-member-{i}#"); try {{ m{i}.main() }} catch(t:Throwable) {{ println("#THROWN#"+t.javaClass.name) }}\n' for i in remaining)+'}\n'
        (root/'Runner.kt').write_text(runner)
        cmd=[JAVA,'-XX:ActiveProcessorCount=2','-Xmx1550m','-cp',str(LIB/'*'),
            'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-classpath',STDLIB,
            '-jvm-target','21','-nowarn','-Xno-optimize','-d','references.jar','Runner.kt',*[f'M{i}.kt' for i in remaining]]
        r=subprocess.run(cmd,cwd=root,capture_output=True,text=True,timeout=420)
        if r.returncode==0:break
        (root/'jvm.log').write_text(r.stderr)
        bad=set()
        for i,msg in re.findall(r'M(\d+)\.kt:\d+:\d+: error: ([^\n]+)',r.stderr):
            i=int(i)
            if i in remaining:
                bad.add(i)
                result.setdefault(i,{'stage':'jvm-compile','error':msg[:320]})
        if not bad:raise RuntimeError(r.stderr[-1500:])
        remaining=[i for i in remaining if i not in bad]
    if remaining:
        r=subprocess.run([JAVA,'-Xmx512m','-cp',os.pathsep.join(('references.jar',str(STDLIB),str(reflect))),'RunnerKt'],cwd=root,
                         capture_output=True,text=True,timeout=180,check=True)
        for i,s in split_stdout(r.stdout,remaining).items():
            if '#THROWN#' in s:result[i]={'stage':'jvm-runtime','error':s[:350]}
            else:
                assert s,(i,'no JVM observation')
                result[i]={'expected':s}
    assert set(result)==set(sources)
    cache.write_text(json.dumps(dict(key=key,results=result),ensure_ascii=False))
    return result

def native(root,jobs):
    data=files(root,jobs)
    subprocess.run([*host(),'types',data,'-o',root],cwd=ROOT,timeout=500,check=True)
    results=read(root/'types.jsonl')
    assert len(jobs)==len(results)
    accepted=[]
    info={}
    for (d,src),record in zip(jobs,results):
        assert record['id']==d['id']
        i=d['i']
        calls=record.get('calls',[])
        status=info[i]={'calls':calls}
        if record['stage']!='emitted':
            status.update(stage=record['stage'],error=record.get('code','')+' '+record.get('detail','')[:265])
            continue
        rust=record['rust']
        if re.search(r'\b(?:Rc|Arc|RefCell)\s*(?:::|<)|\bunsafe\s*\{',rust):
            status.update(stage='ownership',error='unexpected sharing or unsafe code in member probe')
            continue
        status.update(target=digest(rust))
        run='main().expect("uncaught error")' if 'fn main() -> Result<' in rust else 'main()'
        method='\npub fn run(){println!("#krs-member-'+str(i)+'#"); if std::panic::catch_unwind(||{'+run+';}).is_err(){println!("#PANIC#");} }\n'
        (root/f'd{i}.rs').write_text(rust+method)
        accepted.append(i)
    def run(ids):
        if not ids:return
        if len(ids)>90:
            run(ids[:90]);run(ids[90:]);return
        with (root/'errors.jsonl').open('a')as log:
            try:passed,failed=rustc(root,ids,log,compile_only=False)
            except RuntimeError:
                if len(ids)==1:raise
                half=len(ids)//2
                run(ids[:half]);run(ids[half:]);return
        for i,msg in failed.items():info[i].update(stage='rustc',error=msg)
        if passed:
            try:
                r=subprocess.run([root/'verify'],cwd=root,text=True,capture_output=True,check=True,timeout=12)
            except (subprocess.TimeoutExpired,subprocess.CalledProcessError) as exc:
                if len(passed)>1:
                    mid=len(passed)//2
                    run(passed[:mid]);run(passed[mid:])
                else:
                    info[passed[0]].update(stage='target-runtime',error=type(exc).__name__)
                return
            for i,s in split_stdout(r.stdout,passed).items():
                info[i]['actual']=s
                if '#PANIC#' in s:info[i].update(stage='panic',error='rustc target panicked')
    (root/'errors.jsonl').write_text('')
    run(accepted)
    return info

def verify(ds,selection,publish=False,check=False):
    from ledger import validate
    group=selection or 'all'
    chosen=[d for d in ds if not selection or selection in (d['group'],typename(d))]
    if not chosen:raise SystemExit('No members match '+str(selection))
    trace=DIR/group
    trace.mkdir(parents=True,exist_ok=True)
    jobs=[];records={}
    for d in chosen:
        i=d['i']
        src=build(d)
        rec=records[i]={'id':d['id'],'group':d['group']}
        if not src:rec['stage']='uncovered';continue
        rec['source']=digest(src)
        jobs.append((d,src))
    for j in range(0,len(jobs),200):
        batch=jobs[j:j+200]
        folder=trace/f'part{j}'
        oracle=jvm(folder,batch)
        generated=native(folder,batch)
        for d,_ in batch:
            i=d['i'];rec=records[i]
            rec.update(generated[i])
            if 'stage' in oracle[i]:
                rec['nativeStage']=rec.get('stage','ran')
                rec['nativeError']=rec.pop('error','')
            rec.update(oracle[i])
            if 'stage' not in rec:
                if rec['actual']==rec['expected']:rec['stage']='matched'
                else:rec.update(stage='mismatch',error=f"JVM {rec['expected']!r} vs Rust {rec['actual']!r}"[:300])
        print(group,j+len(batch),Counter(t.get('stage')for t in records.values()),flush=True)
        (trace/'results.json').write_text(json.dumps(records,ensure_ascii=False))
    if not jobs:(trace/'results.json').write_text(json.dumps(records))
    accepted=validate(chosen,records)
    if not selection:
        from ledger import report
        from usage import apps
        extra=list(apps(ds))
        folder=DIR/'usage'
        oracle=jvm(folder,extra)
        target=native(folder,extra)
        report(ds,records,accepted,extra,oracle,target,publish,check)

if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('groups',nargs='*')
    parser.add_argument('--jar',action='store_true')
    mode=parser.add_mutually_exclusive_group()
    mode.add_argument('--publish',action='store_true',help='write the verified member tables and source cases')
    mode.add_argument('--check',action='store_true',help='compare the full run with the checked-in evidence')
    opts=parser.parse_args()
    if opts.groups and (opts.publish or opts.check):parser.error('publishing or checking requires the full catalog')
    if not __debug__:parser.error('validation requires Python assertions')
    for key in ('KRS_STDLIB','KRS_OPTS','KRS_CAPABILITY'):os.environ.pop(key,None)
    ds=catalog()
    for s in opts.groups or [None]:verify(ds,s,opts.publish,opts.check)
