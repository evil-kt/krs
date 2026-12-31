"""Assemble the build-only candidate SDK and prove dispatch through actual K2
application callers. Nothing in the build directory is read by normal krs."""
import csv
from native import *
from oracle import PRELUDE

STAGE=DIR/'staging'
INDEX=Path("verified/entries.jsonl")

def consumer(c):
    # Name aliases select extension functions even when the receiver has a
    # member of the same name. Kotlin still performs overload resolution.
    types=c.inputs[:]
    if c.projected_receiver:types[0]=c.projected_receiver
    for i,t in c.comparators.items():types[i]='Comparator<'+t+'>'
    for i,t in enumerate(types):
        if t.startswith("Sequence<"):types[i]=t.replace("Sequence<","List<")
    params=','.join(f'v{i}: {t}' for i,t in enumerate(types))
    args=[f'v{i}' for i in range(len(types))]
    name='ref_'+c.name
    if c.rec!='_':name=args.pop(0)+('.asSequence()' if c.head=='Sequence' else '')+'.'+name
    for i,t in enumerate(c.args):
        if t.startswith("Sequence<"):args[i]+='.asSequence()'
    name+=c.specialization()
    call=name+('('+c.arguments(args)+')' if c.row['kind']=='fun' else '')
    ret='Array<out Int>' if c.row['return']=='Array<outT>' else c.out
    if ret.startswith("Sequence<"):
        ret=ret.replace("Sequence<","List<",1)
        call+='.toList()'
    extra=f'import {c.fq}\n' if c.name in ('Char','List','MutableList','AtomicIntArray','AtomicLongArray') else ''
    extra+=''.join('import '+x+'\n' for x in c.imports)
    body='Unit { '+call+' }' if c.builder else ret+' = '+call
    return PRELUDE+extra+f'import {c.fq} as ref_{c.name}\nfun consume{c.id}({params}): {body}\n'

def entries():
    rows=inputs()
    jobs,_=collect(rows)
    direct=json.loads((DIR/'direct/pass.json').read_text())
    fallback=json.loads((DIR/'fallback/pass.json').read_text())
    assert not set(direct).intersection(fallback)
    records={int(k):v for k,v in {**direct,**fallback}.items()}
    expected=json.loads((DIR/'oracle.json').read_text())['expected']
    keys={}
    for i,d in sorted(records.items()):
        c=jobs[i]
        assert len(d['cases'])==len(c.variants) and all(expected[f'{i}/{n}']==v for n,v in d['cases'])
        assert c.key() not in keys,(c.key(),i,keys.get(c.key()))
        keys[c.key()]=i
        cap='ALLOC' if any(s in d['rust'] for s in ['Vec','vec!','String','collect()','.to_owned()','.to_vec()']) else 'CORE'
        if c.observation!='value':cap='STD'
        yield c,dict(ordinal=i,id=c.row['id'],key=c.key(),provider=d['source'],modes=d['modes'],faults=d['faults'],
                     code=d['rust'],implementation=digest(d['rust']),capability=cap,
                     returnsReceiver=c.builder and c.out=='StringBuilder',
                     ownedText=d.get('owned',False),declaration=c.row['sha256'],
                     once=[int(n) for n in re.findall(r'C(\d+): FnOnce',d['rust'])])

def write_rows(dest,items):
    dest.parent.mkdir(exist_ok=True,parents=True)
    dest.write_text("".join(json.dumps(obj,ensure_ascii=False,separators=(',',':'))+'\n' for obj in items))

def stage():
    location=STAGE/'krs/stdlib'/INDEX
    records=list(entries())
    write_rows(location,[obj for _,obj in records])
    write_rows(DIR/'consumers.jsonl',[dict(id=obj['id'],ordinal=case.id,source=consumer(case)) for case,obj in records])
    print(location,len(records))

def target():
    tests=read(DIR/'consumer.jsonl')
    expected=json.loads((DIR/'oracle.json').read_text())['expected']
    items=list(entries())
    assert len(tests)==len(items)
    jobs={};records={}
    for (case,entry),test in zip(items,tests):
        assert test['id']==entry['id']
        if test['stage']!='emitted':continue
        assert '__krs_sdk_'+str(case.id)+'(' in test['rust']
        code=test['rust'][test['rust'].index('// kotlin-stdlib 2.5.0'):]
        code=code.replace('fn krs_0_consume'+str(case.id)+'(', 'fn entry(').replace('fn krs_0_consume'+str(case.id)+'<','fn entry<')
        assert 'fn entry' in code
        jobs[case.id]=case
        records[case.id]=dict(source=entry['provider'],rust=code,modes=test['modes'],faults=entry['faults'],caller=True)
    print('callers',Counter(t['stage'] for t in tests),len(records),flush=True)
    verify('target',records,jobs,expected)

if __name__=='__main__':
    if 'stage' in sys.argv:stage()
    if 'target' in sys.argv:target()
