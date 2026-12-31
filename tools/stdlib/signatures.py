"""Ask K2 and the target backend about the remaining callable signatures.
These are compile-only forwarders, never evidence for a working implementation."""
from check import *
from collections import Counter

WORK=DIR/'remaining'
def source_type(s):
    # The TSV intentionally strips whitespace. Drop declaration-only
    # inference annotations and reinsert spacing for type modifiers.
    s=re.sub(r'@(?:(?:kotlin\.internal\.)?(?:NoInfer|Exact)|receiver:AccessibleLateinitPropertyLiteral)','',s)
    return re.sub(r'\b(in|out|suspend)(?=[A-Z(])',r'\1 ',s)

def forwarder(d):
    i=d['ordinal']
    package=d['package']
    generic=d.get('generic',[])
    formals=[]
    args=[]
    receiver=d['receiver']
    if receiver!='_':
        receiver=source_type(receiver)
        formals.append('subject: '+receiver)
    for p in d.get('parameters',[]):
        p=p.split('=',1)[0].strip()
        name=re.search(r'([\w`]+)\s*:',p)
        if not name:raise ValueError((i,p))
        formals.append(re.sub(r'\b(?:noinline|crossinline)\s+','',p))
        args.append(('*' if 'vararg ' in p else '')+name.group(1))
    prefix='@file:Suppress("OPT_IN_USAGE_ERROR","DEPRECATION_ERROR","DEPRECATION","NOTHING_TO_INLINE","INVISIBLE_MEMBER","INVISIBLE_REFERENCE")\n'
    imports=['import '+package+'.*',*d.get('imports',[]),'import '+package+'.'+d['name']+' as operation'+str(i)]
    if d['name'][0].isupper():imports.insert(0,'import '+package+'.'+d['name'])
    prefix+='package signaturecheck\n'+'\n'.join(dict.fromkeys(imports))+'\n'
    raw=d['declaration']
    declaration=raw[:raw.rfind(d['body'])] if d.get('body') else raw
    if d['name']=='coroutineContext' or re.search(r'\bsuspend\s+(?:(?:public|actual|expect|operator|infix|inline)\s+)*fun\b',declaration):
        prefix+='suspend '
    if 'reified ' in str(generic):prefix+='inline '
    prefix+='fun '+('<'+','.join(generic)+'> ' if generic else '')+'probe'+str(i)+'('+','.join(formals)+')'
    if d['return']!='_':
        prefix+=': '+source_type(d['return'])
    constraint=re.search(r'\bwhere\s+([A-Z][\s\S]*)\Z',declaration.strip())
    if constraint:prefix+=' where '+constraint[1].strip().removesuffix('=').strip()
    call=('subject.' if receiver!='_' else '')+'operation'+str(i)
    if d['kind']=='fun':
        if generic:call+='<'+','.join(g.split(':',1)[0].split()[-1] for g in generic)+'>'
        call+='('+','.join(args)+')'
    return prefix+' = '+call+'\n'

def main():
    WORK.mkdir(parents=True,exist_ok=True)
    docs=inputs()
    verified=json.loads((DIR/'target/pass.json').read_text())
    intrinsic={**json.loads((DIR/'intrinsic.json').read_text()),**json.loads((DIR/'programs.json').read_text())}
    pending=[d for d in docs if d['kind'] in ('fun','val') and str(d['ordinal']) not in verified and str(d['ordinal']) not in intrinsic]
    jobs=[dict(ordinal=d['ordinal'],id=d['id'],source=forwarder(d)) for d in pending]
    path=WORK/'sources.jsonl'
    path.write_text(''.join(json.dumps(j)+'\n' for j in jobs))
    cli=ROOT/'compiler/build/install/krs/bin/krs'
    subprocess.run([cli,'stdlib','types',path,'-o',WORK],check=True,timeout=360,
                   env=dict(os.environ,KRS_OPTS='-Xmx1550m -Xss3m'))
    results=read(WORK/'types.jsonl')
    assert len(results)==len(jobs)
    emitted=[]
    checked={}
    for job,r in zip(jobs,results):
        assert job['id']==r['id']
        i=job['ordinal']
        checked[i]=dict(id=r['id'],stage=r['stage'],code=r.get('code',''),detail=r.get('detail',''))
        if r['stage']=='emitted':
            emitted.append(i)
            (WORK/f'd{i}.rs').write_text(r['rust'])
    with (WORK/'rustc.jsonl').open('w') as log:
        success,errors=rustc(WORK,emitted,log)
    for i in success:checked[i].update(stage='rustc-ok')
    for i,error in errors.items():checked[i].update(stage='rustc',detail=error)
    print('Forwarders:',len(checked),Counter(r['stage'] for r in checked.values()))
    (WORK/'results.json').write_text(json.dumps(checked,sort_keys=True))

if __name__=='__main__':main()
