"""Check every emitted official declaration with rustc; never count a failed batch as a pass."""
from pathlib import Path
import hashlib, json, os, subprocess, re, sys
ROOT=Path(__file__).resolve().parents[2]
DIR=ROOT/'build'/'stdlib'
UPSTREAM=ROOT/'stdlib/upstream/kotlin-stdlib-2.5.0-common-sources.jar'
def digest(s):return hashlib.sha256(s.encode()).hexdigest()

def read(path):
    return [json.loads(line) for line in path.read_text().splitlines()]

def inputs(probe=True):
    docs=read(DIR/'inventory.jsonl')
    tests=read(DIR/'probe.jsonl') if probe else [dict(ordinal=i,id=d['id']) for i,d in enumerate(docs)]
    catalog=(ROOT/'stdlib/kotlin-2.5.0.tsv').read_text().splitlines()[2:]
    assert len(set(x['id'] for x in docs))==len(catalog)==len(tests)==len(docs)==4831
    for i,(entry,test,row) in enumerate(zip(docs,tests,catalog)):
        assert test['ordinal']==i and entry['id']==test['id'] and entry['row']==row
        assert digest(entry['declaration'])==entry['sha256']
        if entry.get('body'):assert digest(entry['body'])==entry['bodySha256']
        entry.update(test)
        entry['kind'],entry['signature'],entry['receiver'],entry['return'],entry['file'],entry['offset']=row.split('\t')
    return docs

def rustc(root,items,log,compile_only=True):
    errors={}
    verified=[]
    def run(batch):
        if not batch:return
        source='\n'.join(f'#[path="d{i}.rs"] mod d{i};' for i in batch)+'\n'
        if not compile_only:source+='fn main(){\n'+''.join(f'd{i}::run();\n' for i in batch)+'}\n'
        (root/'cases.rs').write_text(source)
        args=['rustc','--edition=2024','-A','warnings','--error-format=json','-Cdebuginfo=0']
        args+=['--crate-type=lib','--emit=metadata'] if compile_only else ['-o','verify']
        proc=subprocess.run([*args,'cases.rs'],cwd=root,text=True,capture_output=True)
        if proc.returncode==0:
            verified.extend(batch)
            return
        removed=set()
        for line in proc.stderr.splitlines():
            try:obj=json.loads(line)
            except ValueError:continue
            if obj.get('level')!='error':continue
            for span in obj['spans']:
                while span.get('expansion') and not re.search(r'd(\d+)[.]rs$',span['file_name']):
                    span=span['expansion']['span']
                m=re.search(r'd(\d+)[.]rs$',span['file_name'])
                if not m or not span['is_primary']:continue
                i=int(m[1])
                if i not in batch:continue
                removed.add(i)
                errors.setdefault(i,((obj.get("code") or {}).get("code") or "rustc")+": "+obj["message"][:220])
                log.write(line+'\n')
        if removed:
            return run([i for i in batch if i not in removed])
        if len(batch)==1:
            raise RuntimeError(proc.stderr[:1000])
        if not compile_only:raise RuntimeError(proc.stderr[:1000])
        run(batch[:len(batch)//2]);run(batch[len(batch)//2:])
    run(items)
    assert set(verified)|set(errors)==set(items) and not set(verified)&set(errors)
    return verified,errors

def check():
    docs=inputs()
    root=DIR/'isolated'
    root.mkdir(parents=True,exist_ok=True)
    ids=[]
    for d in docs:
        if d['stage']!='emitted':continue
        i=d['ordinal']
        ids.append(i)
        (root/f'd{i}.rs').write_text(d['rust'])
    with (root/'errors.jsonl').open('w') as log:
        passed,errors=rustc(root,ids,log)
    dest=DIR/'rust-check.json'
    dest.write_text(json.dumps(dict(passed=passed,errors=errors,probe=digest((DIR/'probe.jsonl').read_text())),indent=2))
    print('emitted',len(ids),'rustc passed',len(passed),'rustc rejected',len(errors))
if __name__=='__main__':check()
