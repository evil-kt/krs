"""Fail closed on uncovered, misbound or divergent probes."""
from collections import Counter, defaultdict
import hashlib, json, re
from pathlib import Path
from witnesses_members import build, typename, signature, types
from annotations import marker
from check import ROOT, digest, UPSTREAM

DOCS=ROOT/'docs/stdlib-2.5.0/members'
KINDS=('constructor','val','fun','enum-entry')
STATES=('value','invariant','throws','frontend','platform','protected')
THROWS={
    ('kotlin.time.Instant','now'): 'An operation is not implemented.\n',
    ('kotlin.DeepRecursiveScope','invoke'): 'Should not be called from DeepRecursiveScope\n',
}
PROTECTED={('kotlin.collections.ArrayDeque','removeRange'),('kotlin.time.TestTimeSource','read')}
DERIVED={'Enum','Number','AbstractIterator','Random','ObservableProperty','AbstractCoroutineContextElement',
         'AbstractCoroutineContextKey','AbstractLongTimeSource','AbstractDoubleTimeSource',
         'ByteIterator','ShortIterator','IntIterator','LongIterator','FloatIterator','DoubleIterator',
         'BooleanIterator','CharIterator'}

def erased(ty):
    ty=ty.removeprefix('@UnsafeVariance ')
    if '->' in ty:
        args=ty.split('->')[0].split('(')[-1].split(')')[0].strip()
        n=0 if not args else len(args.split(','))
        return ('Suspend' if ty.startswith('suspend ') else '')+'Function'+str(n+int('.(' in ty))
    return ty.split('<')[0].split('.')[-1].rstrip('?')

def shapes(d,r):
    # IR traces include dispatch/extension receivers and erase generic arguments.
    want=['Array' if p['vararg'] else erased(t) for t,p in zip(types(d),d['params'])]
    if d.get('receiver'):want.insert(0,erased(d['receiver']))
    for call in r['calls']:
        if '.'+d['name']+'(' not in call:continue
        owner,params=call.split('(',1)
        actual=[x.lstrip('*')for x in params[:-1].split(',') if x]
        if d['kind']=='constructor':
            if owner.split('.')[-2]!=typename(d):continue
        elif actual and d['scope']!='enum':
            actual=actual[1:]
        if len(want)==len(actual):
            yield want,actual,call

def compatible(want,actual):
    return all(a==b or (a in ('T','R','E','U','A','B','C','V','K','S','D') and b in ('T','Int')) or
               (a in ('Collection','Map') and b=='Mutable'+a)
               for a,b in zip(want,actual))

def receiver_matches(d,call):
    owner=call.split('(')[0].rsplit('.',1)[0]
    name=d['class']
    if owner in (name,name+'.Companion',name+'.Default'):return True
    prefix,_,simple=owner.rpartition('.')
    t=typename(d)
    if simple==t and prefix in {'java.lang','java.util','java.util.concurrent','java.nio.charset','kotlin.jvm'}:
        return True
    impl={'AbstractIterator':'Cursor','AbstractCoroutineContextElement':'Keyed',
          'AbstractDoubleTimeSource':'Custom','AbstractLongTimeSource':'Custom',
          'ObservableProperty':'Value','StackTraceRecoverable':'Fault'}
    if t in impl:return owner==f"m{d['i']}.{impl[t]}"
    if t=='KCallable':return owner=='kotlin.reflect.KMutableProperty1'
    return t.startswith('KProperty') and owner==name.replace('KProperty','KMutableProperty')


def frontend(d):
    return d['group'] in ('ContractBuilder','SimpleEffect') or (
        d['kind']=='constructor' and (marker(d) or typename(d) in ('OptIn','RequiresOptIn')))

def invariant(d):
    t,n=typename(d),d['name']
    return ((t=='Random' and d['scope']=='companion') or
            (t=='Uuid' and (n.startswith('generate') or n=='random')) or
            (t in ('TimeMark','ComparableTimeMark','Clock','TimeSource')) or
            (t=='Any' and n in ('hashCode','toString')) or
            (n=='hashCode' and t in ('KClass','KTypeProjection','Enum')))

def classify(d,r,s):
    key=d['class'],d['name']
    if r.get('id')!=d['id'] or not s or r.get('source')!=digest(s):
        raise ValueError('stale or missing caller')
    if r.get('stage')=='jvm-compile' and r.get('nativeStage')=='k2':
        if key in PROTECTED and 'protected' in r['error'] and r['nativeError'].startswith('INVISIBLE_REFERENCE '):
            return 'protected','visibility'
        if (d['class'].startswith(('kotlin.js.','kotlin.native.')) and not marker(d)
                and '@OptionalExpectation' in r['error'] and
                r['nativeError'].startswith('OPTIONAL_DECLARATION_OUTSIDE_OF_ANNOTATION_ENTRY ')):
            return 'platform','optional-expectation'
    if (r.get('stage')!='matched' or not r.get('target') or not r.get('expected') or
            r['expected']!=r.get('actual') or '#PANIC#' in r['actual'] or '#THROWN#' in r['actual']):
        raise ValueError(str((r.get('stage'),r.get('error'),r.get('nativeError'))))
    if frontend(d):
        if d['group'] in ('ContractBuilder','SimpleEffect'):
            if 'contract {' not in s or d['name'] not in s:raise ValueError('missing effect')
        elif typename(d) not in s:raise ValueError('missing attribute')
        return 'frontend','k2'
    t=typename(d)
    if d['kind']=='constructor' and t in DERIVED:
        if (('enum class ' if t=='Enum' else t) not in s) or not r['calls']:raise ValueError('missing subclass')
        evidence='derived'
    elif d['kind'] in ('constructor','fun'):
        evidence=next((call for a,b,call in shapes(d,r) if compatible(a,b)),None)
    elif d['kind']=='enum-entry':
        evidence=next((c for c in r['calls'] if c.endswith('.'+d['name'])),None)
    else:
        evidence=next((c for c in r['calls'] if '.'+d['name']+'(' in c),None)
        if not evidence and t=='Typography' and t+'.'+d['name'] in s:evidence='constant'
        if not evidence and d['scope']=='companion' and t+'.'+d['name'] in s and (
            d['name'] in ('SIZE_BITS','SIZE_BYTES','MIN_VALUE','MAX_VALUE','NaN','POSITIVE_INFINITY',
                         'NEGATIVE_INFINITY','MAX_COMPONENT_VALUE') or t=='Char' and d['name'].endswith('SURROGATE')):
            evidence='constant'
    if not evidence or ('(' in evidence and not receiver_matches(d,evidence)):
        raise ValueError('unconfirmed binding '+str(r['calls']))
    if key in THROWS:
        if r['expected']!=THROWS[key]:raise ValueError('exception message changed')
        return 'throws',evidence
    return ('invariant' if invariant(d) else 'value'),evidence

def encode(value):
    return json.dumps(value,ensure_ascii=False,separators=(',',':'))

def table(rows):
    def cell(x):
        s=str(x)
        if any(c in s for c in '\r\n\t'):raise ValueError('Unescaped TSV control character')
        return s
    return ''.join('\t'.join(map(cell,row))+'\n' for row in rows)

def type_index(ds):
    result={}
    top=(ROOT/'stdlib/kotlin-2.5.0.tsv').read_text().splitlines()[2:]
    for line in (DOCS.parent/'types.tsv').read_text().splitlines()[1:]:
        cols=line.split('\t')
        i,name=int(cols[0]),cols[2]
        if name in result or top[i].split('\t')[1]!=name:raise ValueError('type mismatch: '+name)
        result[name]=(i,cols[3],cols[4])
    if len(result)!=291 or any(result[d['class']][0]!=d['owner'] for d in ds):
        raise ValueError('incomplete parent index')
    return result

def validate(ds,results):
    if set(results)!={d['i'] for d in ds}:raise ValueError('unexpected member set')
    issues=[]
    accepted={}
    for d in ds:
        try:accepted[d['i']]=classify(d,results[d['i']],build(d))
        except ValueError as err:issues.append(f"{d['id']} {d['class']}.{signature(d)} {err}")
    if issues:
        raise SystemExit(f'{len(issues)} invalid member checks\n'+'\n'.join(issues[:32]))
    return accepted


def report(ds,results,checks,extra,oracle,target,publish,check):
    index=type_index(ds)
    if len(ds)!=1986 or len({d['id'] for d in ds})!=len(ds):
        raise ValueError('review changed member inventory')
    counts=Counter()
    owners=defaultdict(Counter)
    summary=defaultdict(Counter)
    cases=[]
    rows=[['ordinal','source:utf16','typeOrdinal','class','scope','kind','signature','receiver','returns',
           'origin','status','binding','jvm','krs','jvmError','krsError','sourceSHA256','probeSHA256','rustSHA256']]
    for d in ds:
        i=d['i']
        r=results[i]
        state,binding=checks[i]
        counts[state]+=1
        summary[d['kind']][state]+=1
        owners[d['class']][state]+=1
        sig=signature(d) if d['kind'] in ('constructor','fun') else d['name']
        rows.append([i,d['id'],d['owner'],d['class'],d['scope'],d['kind'],sig,d.get('receiver') or '',
                     d['type'],d['origin'],state,binding,encode(r.get('expected')),encode(r.get('actual')),
                     encode(r.get('error')),encode(r.get('nativeError')),d['sha256'],r['source'],r.get('target','')])
        cases.append(encode(dict(member=d,source=build(d),calls=r['calls'])))
    if (counts['platform'],counts['protected'],counts['throws'],counts['frontend'])!=(25,2,2,38):
        raise ValueError('review changed availability or call classification')
    used={}
    additional=[]
    for d,source in extra:
        i,name=d['i'],d['class']
        j,k=oracle[i],target[i]
        if name in used or name not in index:raise ValueError('unexpected supplemental use '+name)
        if name=='kotlin.native.FreezingIsDeprecated':
            if ('does not declare any constructors' not in j.get('error','') or k.get('stage')!='k2' or
                    not k.get('error','').startswith('NO_IMPLICIT_DEFAULT_CONSTRUCTOR_ON_EXPECT_CLASS ')):
                raise ValueError('expect constructor diagnostic changed')
            status='no-constructor'
        else:
            if (not j.get('expected') or j['expected']!=k.get('actual') or k.get('stage') or
                    not k.get('target') or '#PANIC#' in k['actual']):
                raise ValueError(f'{name} supplementary check failed {j} {k}')
            if d['id'].startswith('indirect:'):status='public-protocol'
            elif owners.get(name,{}).get('platform'):status='annotation-site'
            elif name.startswith('kotlin.contracts.'):status='contract-effect'
            else:status='type-use'
        used[name]=status
        additional.append(encode(dict(typeOrdinal=index[name][0],name=name,status=status,
                                     source=source,jvm=j,krs=k)))
    expected={name for name in index if name not in owners or owners[name]['platform'] or owners[name]['protected']}
    if set(used)!=expected:raise ValueError('supplemental set mismatch '+repr(set(used)^expected))
    by_type=[['ordinal','class','category','platform','candidates',*STATES,'supplement']]
    empty=len(index)-len(owners)
    for name,(i,kind,platform) in index.items():
        c=owners[name]
        by_type.append([i,name,kind,platform,sum(c.values()),*[c[s] for s in STATES],used.get(name,'')])
    observed=sum(counts[s] for s in ('value','invariant','throws'))
    distinct=sum(bool(c['value']+c['invariant']+c['throws']) for c in owners.values())
    lines=[]
    for key in (*KINDS,'all'):
        c=counts if key=='all' else summary[key]
        label={'constructor':'构造器','fun':'函数','val':'属性','enum-entry':'枚举项','all':'合计'}[key]
        lines.append('| '+' | '.join(str(x) for x in (label,sum(c.values()),*(c[s] for s in STATES)))+' |')
    combinations='\n'.join(lines)
    explicit=sum(d['origin']=='declared' for d in ds)
    archive=hashlib.sha256(UPSTREAM.read_bytes()).hexdigest()
    page=overview(len(ds),explicit,empty,observed,distinct,counts,combinations,archive)
    outputs={'README.md':page,'members.tsv':table(rows),'by-type.tsv':table(by_type),
             'probes.jsonl':'\n'.join(cases)+'\n','supplement.jsonl':'\n'.join(additional)+'\n'}
    if publish:DOCS.mkdir(exist_ok=True,parents=True)
    for filename,contents in outputs.items():
        path=DOCS/filename
        if check and path.read_text()!=contents:raise SystemExit('stale evidence: '+str(path))
        if publish:path.write_text(contents)
    print('members',dict(counts),'supplement',dict(Counter(used.values())),flush=True)

def overview(total,explicit,empty,observed,distinct,counts,combinations,archive):
    return f"""# Kotlin 2.5.0 标准库成员对照

[逐项结果](members.tsv) · [291 个类型](by-type.tsv) · [每项 Kotlin 源程序和调用记录](probes.jsonl) · [额外使用场景](supplement.jsonl) · [顶层目录](../README.md)

291 个类型中，{291-empty} 个有直接成员，{empty} 个没有独立成员。共提取 **{total:,} 项**，其中 {explicit:,} 项来自显式声明，{total-explicit} 项由 Kotlin 隐式提供。{distinct} 个类型的 {observed:,} 项有运行时对照，另有 {counts['frontend']} 项由编译器处理的语法或元数据通过调用方验证。共 {observed+counts['frontend']:,} 项两端输出一致。其余 {counts['platform']+counts['protected']} 项两端都拒绝直接调用。

| 类别 | 项数 | 结果对照 | 性质对照 | 抛错对照 | 编译期 | 平台限制 | 受保护 |
|---|---:|---:|---:|---:|---:|---:|---:|
{combinations}

## 如何核对

- [目录提取器](../../../compiler/src/main/kotlin/dev/evilkt/krs/stdlib/Members.kt)检查官方 commonMain 源码包 SHA-256 `{archive}`，按文件和 UTF-16 偏移关联到顶层目录。提取直接声明、主构造属性、伴生对象成员、枚举项、隐式构造器、枚举合成成员和数据类合成函数。显式 private、internal、protected 成员、仅继承的成员、单独嵌套类型和平台 actual 新增成员不重复计入。覆盖方法可能继承保护级别，保留其编译诊断。
- [对照程序](../../../tools/members/verify.py)为每项生成独立包和入口。相同源码送入 Kotlin/JVM 与 krs。krs 经过 K2、所有权检查和正式 Rust 发射器，再由 rustc 编译运行。程序按批编译，输出按入口分隔。异常、编译失败和缺失用例会阻止发布，只有确认过的受保护或平台诊断可按负例归档。
- `binding` 记录降级时观察到的目标和擦除后的参数。检查调用名、参数个数和参数类型，允许 JVM 实现类、平台集合映射、泛型特化和继承分派。类型参数和空性保留在源码清单。编译期常量、枚举基类和通过具体子类构造的抽象类型另作标记。调用记录不包含 K2 已消去的表达式。
- `value` 比较同一输入下的输出。部分测试观察的是返回对象的字段、长度、消息或集合变化。浮点结果按位比较。`invariant` 检查默认随机源、标识与哈希的一致性、时间先后关系或 UUID 格式。`throws` 用指定异常类型捕获并核对消息，包含已弃用的 `Instant.now()` 和 `DeepRecursiveScope.invoke`。
- `frontend` 包括 29 个选择加入标记或注解用法及 9 个契约 DSL 成员。K2 检查使用方式，再比较调用者输出。没有为这些语法构造虚构运行时函数。
- `platform` 包括 15 个 JS 或 Native 可选注解的构造器及 10 个属性。JVM 拒绝将它们用作普通对象。另用具名参数验证 15 个注解在声明位置的用法，仅在这些用法中抑制非 common 源集诊断。没有验证 JS 或 Native 后端的导出、命名及运行期效果。
- `protected` 包括 `ArrayDeque.removeRange` 和 `TestTimeSource.read`。直接调用必须失败。另通过 `subList(...).clear()` 与 `markNow().elapsedNow()` 验证公开行为。
- [补充记录](supplement.jsonl)共 35 条，单独统计。还包括 {empty} 个无直接成员的类型，涵盖继承调用、静态引用、标记接口和契约表达式。唯一没有可用构造器的注解 `FreezingIsDeprecated` 在两端均得到 expect 类型缺少构造器的诊断。

## 复现

在仓库根目录使用 JDK 21、Python 3 和支持 edition 2024 的 rustc。

```sh
./gradlew --offline :compiler:installDist
python3 tools/members/verify.py --check
python3 tools/members/verify.py ArrayDeque Instant
```

更新证据使用 `--publish`。中间文件保存在 `build/members`。JVM 参考侧使用发行包内的 Kotlin 2.5.0 编译器和标准库，反射用例使用同一发行包的 kotlin-reflect。每次都会重新执行 krs 和 rustc。缓存键覆盖 JVM 工具链、调用者和运行器源码。

单个重载的结论限于归档用例。任意泛型实例、复杂继承、自定义调度器、跨线程恢复、动态反射、全部 Unicode 或极端时间值均未获得完整等价证明。见[实现边界](../../stdlib.md#当前实验的支持边界)。
"""
