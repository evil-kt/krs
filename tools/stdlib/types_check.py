"""Run real K2 -> krs -> rustc type round trips, independently of callable tests."""
from check import *
from collections import Counter

def make():
    rows=[]
    for d in inputs(probe=False):
        if d['kind'] in ('fun','val'):continue
        i=d['ordinal']
        args=['Int' for _ in d.get('generic',[])]
        if d['name'] in ('Enum','EnumEntries'):args=['kotlin.DeprecationLevel']
        if d['name']=='AbstractCoroutineContextKey':args=['kotlin.coroutines.CoroutineContext.Element']*2
        if d['name']=='ClosedFloatingPointRange':args=['Double']
        typ=f"Subject{i}"+('<'+','.join(args)+'>' if args else '')
        source='@file:Suppress("OPT_IN_USAGE_ERROR","DEPRECATION_ERROR","DEPRECATION","INVISIBLE_REFERENCE","INVISIBLE_MEMBER")\npackage typetest\n'
        source+=f"import {d['signature']} as Subject{i}\nfun identity{i}(v:{typ}):{typ} = v\n"
        rows.append(dict(ordinal=i,id=d['id'],source=source))
    assert len(rows)==291
    (DIR/'typejobs.jsonl').write_text(''.join(json.dumps(r)+'\n' for r in rows))

def check_types():
    jobs=read(DIR/'typejobs.jsonl')
    out=read(DIR/'types.jsonl')
    assert len(out)==len(jobs)==291
    root=DIR/'roundtrip'
    root.mkdir(exist_ok=True)
    emitted=[]
    for j,test in zip(jobs,out):
        assert j['id']==test['id']
        if test['stage']=='emitted':
            i=j['ordinal']
            (root/f'd{i}.rs').write_text(test['rust'])
            emitted.append(i)
    with (root/'errors.log').open('w') as log:
        passed,errors=rustc(root,emitted,log)
    (DIR/'type-check.json').write_text(json.dumps(dict(passed=passed,errors=errors)))
    print(Counter(x['stage'] for x in out),'rustc',len(passed))

if __name__=='__main__':
    if 'make' in sys.argv:make()
    if 'check' in sys.argv:check_types()
