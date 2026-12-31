"""Compile the exact entries destined for the SDK, execute every instance and
compare all its witnesses with independent Kotlin/JVM results."""
from check import *
from cases import collect, helper_kotlin, NUM
from model import helper_rust
from collections import Counter

PREAMBLE = r'''
#![forbid(unsafe_code)]
#![allow(unused, non_snake_case, non_camel_case_types, unreachable_code)]
#[derive(Debug, PartialEq, Eq, Copy, Clone)]
enum __KrsKind { STATE, ARGUMENT, RUNTIME, EXCEPTION, CANCELLED, THROWABLE, NO_ELEMENT, UNSUPPORTED, INDEX, NOT_IMPLEMENTED, CLASS_CAST }
#[derive(Debug, Copy, Clone)] struct __KrsFault { kind: __KrsKind, message: &'static str }
enum __KrsExit<V,R> {Value(V),Return(R),Fail(__KrsFault)}
trait Norm { fn norm(&self) -> String; }
macro_rules! simple { ($($t:ty),*) => { $(impl Norm for $t { fn norm(&self)->String {self.to_string()} })* } }
simple!(bool, i8, u8, i16, u16, i32, u32, i64, u64, usize, String, str, &str);
impl Norm for std::sync::atomic::AtomicI32 {fn norm(&self)->String{self.load(std::sync::atomic::Ordering::SeqCst).norm()}}
impl Norm for std::sync::atomic::AtomicI64 {fn norm(&self)->String{self.load(std::sync::atomic::Ordering::SeqCst).norm()}}
impl Norm for () {fn norm(&self)->String{"unit".into()}}
impl Norm for f32 {fn norm(&self)->String{(if self.is_nan() {f32::NAN.to_bits()} else {self.to_bits()} as i32).to_string()}}
impl Norm for f64 {fn norm(&self)->String{(if self.is_nan() {f64::NAN.to_bits()} else {self.to_bits()} as i64).to_string()}}
impl<A:Norm,B:Norm> Norm for (A,B) {fn norm(&self)->String{format!("({},{})",self.0.norm(),self.1.norm())}}
impl<A:Norm> Norm for (A,A,i64) {fn norm(&self)->String{format!("({},{},{})",self.0.norm(),self.1.norm(),self.2)}}
trait SortedNorm {fn sorted_norm(&self)->Vec<String>;}
impl<A:Norm> SortedNorm for Vec<A> {fn sorted_norm(&self)->Vec<String>{let mut a:Vec<_>=self.iter().map(Norm::norm).collect();a.sort();a}}
impl<T:Norm> Norm for Option<T>{fn norm(&self)->String{self.as_ref().map_or("null".to_owned(),|x|x.norm())}}
impl<T:Norm> Norm for Vec<T>{fn norm(&self)->String{format!("[{}]",self.iter().map(Norm::norm).collect::<Vec<_>>().join(","))}}
fn base(n:i32)->Vec<i32>{match n{0=>vec![3,1,4,1,5,2],1=>vec![2],2=>vec![],_=>vec![1,2,3,4,5]}}
fn text(n:i32)->&'static str{match n{0=>"CADAEB",1=>"B",2=>"",_=>"ABCDE"}}
''' + helper_rust() + (ROOT/'stdlib/rust/random.rs').read_text()

def upstream(c):
    d=c.row
    match=re.search(r'(?m)^fn krs_0_\w+',d['rust'])
    if not match:return
    body='fn entry'+d['rust'][match.end():].strip()
    faults=sorted(set(re.findall(r'__KrsKind::(\w+)',body)))
    if (' -> Result<' in body.split('{')[0])!=bool(faults):return
    if any(k in body for k in ('unsafe ', 'extern "', 'std::process')):raise RuntimeError(c.id)
    if len(d['modes'])!=len(c.inputs):return
    return {'source':'kotlin','rust':body,'modes':d['modes'],'faults':faults,
            'owned':bool(re.search(r'-> (?:Result<)?String\b',body.split('{',1)[0]))}

def native_batch(root, records, jobs, log, trace):
    remaining=list(records)
    errors={}
    while remaining:
        code=PREAMBLE + '\n'
        if any('__krs_math::' in (root/f'd{i}.rs').read_text() for i in remaining):
            code+=(ROOT/'stdlib/rust/libm/scalar.rs').read_text()+'\n'
        for i in remaining:code+=f'#[path="d{i}.rs"] mod d{i};\n'
        code+='\nfn main(){\nstd::panic::set_hook(Box::new(|_|{}));\n'
        for i in remaining:
            vs=','.join(str(v) for v in jobs[i].variants)
            code+=f'for n in [{vs}] {{ println!("{i}/{{}}\\t{{}}",n,std::panic::catch_unwind(||d{i}::run(n)).unwrap_or_else(|_|"!PANIC".into())); }}\n'
        code+='}\n'
        (root/'cases.rs').write_text(code)
        cmd=['rustc','--edition=2024','--error-format=json','-Ccodegen-units=2','-Cdebuginfo=0','-o','verify','cases.rs']
        process=subprocess.run(cmd,cwd=root,text=True,capture_output=True,timeout=300)
        if process.returncode==0:break
        before=len(errors)
        for line in process.stderr.splitlines():
            try:obj=json.loads(line)
            except ValueError:continue
            if obj.get('level')!='error':continue
            for loc in obj['spans']:
                m=re.search(r'd(\d+)[.]rs$',loc['file_name'])
                if not m or not loc['is_primary']:continue
                i=int(m[1])
                errors.setdefault(i,((obj.get('code') or {}).get('code') or 'rustc')+': '+obj['message'][:195])
                log.write(line+'\n')
        if len(errors)==before:raise RuntimeError(process.stderr[:1200])
        remaining=[i for i in remaining if i not in errors]
    if not remaining:return {},errors
    program=root/'verify'
    target=subprocess.run([program],cwd=root,capture_output=True,text=True,timeout=60)
    if target.returncode:raise RuntimeError(target.stderr[:700])
    trace.write(target.stdout)
    actual=dict(row.split('\t',1) for row in target.stdout.splitlines())
    assert set(actual)=={f'{i}/{v}' for i in remaining for v in jobs[i].variants}
    return actual,errors

def verify(name, records, jobs, oracle):
    parent=DIR/name;parent.mkdir(exist_ok=True)
    ids=list(records)
    passed={};failed={}
    with (parent/'errors.log').open('w') as log,(parent/'actual.tsv').open('w') as trace:
        for start in range(0,len(ids),120):
            group=ids[start:start+120]
            root=parent/str(start);root.mkdir(exist_ok=True)
            for i in group:
                fragment=records[i]['rust']+'\n'+jobs[i].native(records[i])
                (root/f'd{i}.rs').write_text('use super::*;\n'+fragment+'\n')
            actual,errors=native_batch(root,group,jobs,log,trace)
            failed.update(errors)
            for i in group:
                if i in errors:continue
                evidence=[]
                for n in jobs[i].variants:
                    key=f'{i}/{n}'; got=actual[key]; expected=oracle[key]
                    evidence.append([n,got])
                    if got!=expected or got.startswith('!PANIC'):
                        failed[i]=f'case {n}: expected {expected[:115]}, got {got[:115]}'
                if i not in failed:passed[i]=dict(records[i],cases=evidence)
            print(name,start+len(group),'pass',len(passed),'failed',len(failed),flush=True)
            (parent/'pass.json').write_text(json.dumps(passed,sort_keys=True))
            (parent/'fail.json').write_text(json.dumps(failed,sort_keys=True))
    return passed,failed

def main():
    jobs,_=collect(inputs())
    checked=json.loads((DIR/'rust-check.json').read_text())
    assert checked['probe']==digest((DIR/'probe.jsonl').read_text())
    oracle=json.loads((DIR/'oracle.json').read_text())['expected']
    good=[i for i in jobs if all(f'{i}/{n}' in oracle for n in jobs[i].variants)]
    if 'kotlin' in sys.argv:
        records={i:record for i in good if i in checked['passed'] and (record:=upstream(jobs[i]))}
        verify('direct',records,jobs,oracle)
    if 'rust' in sys.argv:
        from adapters import adapter
        known=json.loads((DIR/'direct/pass.json').read_text())
        records={i:entry for i in good if str(i) not in known and (entry:=adapter(jobs[i]))}
        verify('fallback',records,jobs,oracle)
if __name__=='__main__':main()
