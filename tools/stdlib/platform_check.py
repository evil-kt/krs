"""Audit Kotlin source visibility independently of JVM binary presence."""
from check import *
from oracle import STDLIB,JAVA
from zipfile import ZipFile

CODES=dict(Byte='B',Short='S',Int='I',Long='J',Double='D',Float='F',Boolean='Z')
OWNERS=('kotlin.collections.ArraysKt___ArraysKt','kotlin.ranges.RangesKt___RangesKt',
        'kotlin.ranges.RangesKt__RangesKt','kotlin.text.StringsKt__StringBuilderKt')

def methods():
    javap=JAVA.with_name('javap') if isinstance(JAVA,Path) else 'javap'
    run=subprocess.run([javap,'-s','-p','-classpath',STDLIB,*OWNERS],capture_output=True,text=True,check=True)
    found={}
    for line in run.stdout.splitlines():
        if line.startswith('class '):owner=line.split()[1]
        elif line.rstrip().endswith(');'):
            method=line.split('(')[0].split()[-1];access=line.strip().split()[0]
        elif line.strip().startswith('descriptor: ('):
            found[owner,method,line.split()[-1]]=access
    return found

def audit():
    docs=inputs()
    symbol=methods()
    with ZipFile(STDLIB) as z:
        version=re.search(r'^Implementation-Version: (\S+)',z.read('META-INF/MANIFEST.MF').decode(),re.M)[1]
    assert version.startswith('2.5.0')
    rows={}
    for d in docs:
        i=d['ordinal']
        hidden=re.search(r'hiddenSince\s*=\s*"([0-9.]+)"',' '.join(d['annotations']))
        if d['kind']!='fun' or not hidden and not (d['name']=='append' and d.get('body')=='throw NotImplementedError()'):continue
        name=d['name']
        if d['receiver'].endswith('Array'):
            owner=OWNERS[0];arg=CODES[d['receiver'][:-5]]
            desc='(['+arg+arg+')'+CODES[d['return']]
        elif d['receiver'].startswith('ClosedRange'):
            owner=OWNERS[1];name=re.search(r'JvmName\("([^"]+)"',' '.join(d['annotations']))[1]
            desc='(Lkotlin/ranges/ClosedRange;'+CODES[d['parameters'][0].split(':')[-1].strip()]+')Z'
        elif d['receiver']=='R':
            owner=OWNERS[2];t='ClosedRange' if 'ClosedRange<' in d['declaration'] else 'OpenEndRange'
            desc='(Lkotlin/ranges/'+t+';Ljava/lang/Object;)Z'
        elif name=='append':
            owner=OWNERS[3];desc='(Ljava/lang/StringBuilder;[CII)Ljava/lang/StringBuilder;'
        else:raise AssertionError(d['id'])
        access=symbol[owner,name,desc]
        assert access==('private' if '@kotlin.internal.InlineOnly' in d['annotations'] else 'public')
        rows[i]=dict(id=d['id'],hiddenSince=hidden[1] if hidden else '',access=access,owner=owner,
                     symbol=name,descriptor=desc,reason='hidden' if hidden else 'throws NotImplementedError')
    assert len(rows)==25
    (DIR/'platform.json').write_text(json.dumps(dict(entries=rows,version=version,
        jvmSHA256=hashlib.sha256(STDLIB.read_bytes()).hexdigest()),indent=2))
    print('JVM',version,len(rows),'descriptors checked')

if __name__=='__main__':audit()
