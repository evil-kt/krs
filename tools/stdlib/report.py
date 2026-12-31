"""Publish only rechecked entries, preserving failures in the same ordinal space."""
from publish import *
import io
from adapters import adapter

DOCS=ROOT/'docs/stdlib-2.5.0'
def load(path):return json.loads((DIR/path).read_text())
def nums(path):return {int(k):v for k,v in load(path).items()}
def tsv(rows):
    out=io.StringIO()
    for row in rows:
        out.write('\t'.join(re.sub(r'[\r\n\t]+',' ',str(x)) for x in row)+'\n')
    return out.getvalue()

def publish(check=False):
    docs=inputs()
    jobs,skip=collect(docs)
    previous=load('rust-check.json')
    assert previous['probe']==digest((DIR/'probe.jsonl').read_text())
    raw=set(previous['passed'])
    upstream_errors=nums('direct/fail.json')
    rust_errors=nums('fallback/fail.json')
    oracle=load('oracle.json')
    types=load('type-check.json')
    signatures={x['id']:x for x in read(DIR/'types.jsonl')}
    verified=nums('target/pass.json')
    intrinsics=nums('intrinsic.json')
    applications=nums('programs.json')
    assert set(intrinsics).isdisjoint(applications)
    intrinsics.update(applications)
    members=nums('members.json')
    platform=load('platform.json')
    unavailable={int(k):r for k,r in platform['entries'].items()}
    assert set(unavailable).isdisjoint(set(verified)|set(intrinsics))
    assert set(members).issubset({d['ordinal'] for d in docs if d['kind'] not in ('fun','val')})
    assert set(verified).isdisjoint(intrinsics)
    remaining=nums('remaining/results.json')
    expected_missing={d['ordinal'] for d in docs if d['kind'] in ('fun','val')}-set(verified)-set(intrinsics)
    assert set(remaining)==expected_missing
    errors=nums('target/fail.json')
    candidates={c.id:e for c,e in entries()}
    compiled={x['id']:x for x in read(DIR/'consumer.jsonl')}
    assert len(candidates)==len(compiled)
    assert set(compiled)=={e['id'] for e in candidates.values()}
    assert set(verified).isdisjoint(errors)
    assert set(verified)|set(errors)=={i for i,e in candidates.items() if compiled[e['id']]['stage']=='emitted'}
    sdk=[]; counts=Counter(); kinds=Counter()
    packages={}
    rows=[['ordinal','source:utf16','kind','signature','receiver','result','typeParameters','form','sourceSHA256','bodySHA256',
           'upstreamStage','upstreamDiagnostic','upstreamTestFailure','dispatchKey','providerOrBlocker','vectors','diagnostic',
           'forwarderStage','forwarderCode','forwarderDiagnostic']]
    vectors=[['ordinal','variant','implementation','observation','jvm','krs']]
    api=[['ordinal','source:utf16','declaration','receiver','hiddenSince','jvmVersion','jvmSymbol','jvmDescriptor','access','contract']]
    classes=[['ordinal','source:utf16','name','category','platform','declaredType','signature','diagnostic','memberCall','jvm','krs','testSHA256']]
    def program_trace(i,evidence):
        source=DIR/'programs'/f'D{i}.kt'
        assert digest(source.read_text())==evidence['source']
        assert evidence['id']==docs[i]['id']
        assert evidence['call']
        assert len(evidence['cases'])==1
        _,ref,got=evidence['cases'][0]
        assert ref==got and ref
        return [evidence['call'],json.dumps(ref,ensure_ascii=False),json.dumps(got,ensure_ascii=False),evidence['source']]
    for d in docs:
        i=d['ordinal']; key=d['id']; c=jobs.get(i)
        stage='rustc-ok' if i in raw else 'rustc' if d['stage']=='emitted' else d['stage']
        detail=previous['errors'].get(str(i),d.get('detail',''))
        failure=upstream_errors.get(i,'')
        n=0; note=''
        if d['kind'] not in ('fun','val'):
            test=signatures[key]
            if i in types['passed']:status='type-signature'
            else:
                status='type-'+('rustc' if test['stage']=='emitted' else test['stage'])
                note=types['errors'].get(str(i),test.get('detail',''))
            kind=d.get('classKind') or d['kind']
            if kind=='class' and re.search(r'\babstract\s+class\b',d['declaration']):kind='abstract'
            if kind=='class' and re.search(r'\bsealed\s+class\b',d['declaration']):kind='sealed'
            usage=program_trace(i,members[i]) if i in members else ['']*4
            classes.append([i,key,d['signature'],kind,'expect' if d['form']=='expect' else 'common',
                            ','.join(d.get('generic',[])),status,note,*usage])
        elif i in unavailable:
            data=unavailable[i]
            assert data['id']==key
            status='hidden' if data['hiddenSince'] else 'upstream-stub'
            note='hiddenSince '+data['hiddenSince'] if data['hiddenSince'] else data['reason']
            api.append([i,key,d['signature'],d['receiver'],data['hiddenSince'],platform['version'],
                        data['owner']+'.'+data['symbol'],data['descriptor'],data['access'],data['reason']])
        elif i in intrinsics:
            evidence=intrinsics[i]
            assert evidence['id']==key
            if i in applications:
                program_trace(i,evidence)
                note=evidence['call']
            else:
                assert digest((DIR/'intrinsic'/f'D{i}.kt').read_text())==evidence['source']
            status=evidence['provider']
            for variant,(stdin,ref,got) in enumerate(evidence['cases']):
                assert ref==got
                vectors.append([i,variant,status,'stdout '+json.dumps(stdin),json.dumps(ref),json.dumps(got)])
                n+=1
        elif i in verified:
            e=candidates[i];result=verified[i];status=e['provider']
            assert status==result['source']
            assert [j for j,v in result['cases']]==list(c.variants)
            assert result['rust'].split('// kotlin-stdlib',1)[-1] in compiled[key]['rust'].replace('fn krs_0_consume'+str(i)+'(', 'fn entry(').replace('fn krs_0_consume'+str(i)+'<','fn entry<')
            assert e['code'].replace('fn entry','fn __krs_sdk_'+str(i),1) in result['rust']
            if status=='kotlin':
                assert i in raw and e['code']==upstream(c)['rust'] and d['form']=='body'
            else:assert e['code']==adapter(c)['rust']
            for variant,got in result['cases']:
                ref=oracle['expected'][f'{i}/{variant}']
                assert ref==got and not got.startswith('!PANIC')
                vectors.append([i,variant,status,c.observation,ref,got]);n+=1
            sdk.append(e)
        elif i in errors:status='target';note=errors[i]
        elif i in candidates:
            test=compiled[key];status='caller-'+test['stage'];note=test.get('detail','')
        elif i in rust_errors:status='rust-test';note=rust_errors[i]
        elif str(i) in oracle['failed']:status='jvm';note=oracle['failed'][str(i)]
        elif c:status='missing-implementation';note=failure
        else:status='missing-witness';note=skip.get(i,'')
        counts[status]+=1
        kinds[status,bool(d.get('generic'))]+=1
        packages.setdefault(d['package'],Counter())[status]+=1
        probe=remaining.get(i,{})
        if probe:assert probe['id']==key
        rows.append([i,key,d['kind'],d['signature'],d['receiver'],d['return'],','.join(d.get('generic',[])),d['form'],d['sha256'],d.get('bodySha256',''),
                     stage,detail,failure,c.key() if c else '',status,n,note,
                     probe.get('stage',''),probe.get('code',''),probe.get('detail','')])
    assert len(sdk)==len(verified)
    assert set(raw).issubset(set(jobs)|set(intrinsics)|set(unavailable)), sorted(raw-set(jobs)-set(intrinsics)-set(unavailable))
    assert len(api)==26 and len(classes)==292
    regular=sum(len(e['cases']) for e in verified.values())
    complete=len(sdk)+len(intrinsics)
    pending=4540-complete-len(unavailable)
    assert len(set(x[0] for x in vectors[1:]))==complete
    assert all(x[-1]==x[-2] for x in vectors[1:])
    assert len(rows)==4832 and sum(counts.values())==4831
    def line(label,x):
        total=sum(x.values());a=x['kotlin'];b=x['rust'];t=sum(n for k,n in x.items() if k.startswith('type-'))
        io=x['rust-builtin'];constants=x['constant']+x['frontend']
        return f'| {label} | {total} | {a} | {b} | {io} | {constants} | {total-a-b-t-io-constants} | {t} |'
    body=sum(x['form']=='body' for x in docs)
    summary=f"""# Kotlin 2.5.0 commonMain 逐声明验证

固定清单共 4,831 项，含 4,540 个顶层函数或属性，以及 291 个类型声明。
其中 {body:,} 个可调用声明有源码体，{len(raw):,} 个通过原文独立编译和 rustc 类型检查。

**{complete:,} 个函数或属性通过目标运行，占 {complete/4540:.1%}。** 共完成 {len(vectors)-1:,} 次 JVM 对照。另有 {len(unavailable)} 项属于版本限制或上游占位实现。{'还有 '+str(pending)+' 项仍需补实现或调用验证。' if pending else '所有其余声明均有运行记录。'}以下各项按源码声明去重。

- 原文路径通过 {counts['kotlin']:,} 个，含 {kinds['kotlin',True]:,} 个泛型声明的具体实例。每项均有原文和生成代码的摘要。{len(upstream_errors)} 项未通过原文执行对照，错误保留在声明表中。
- Rust 实现通过 {counts['rust']+counts['rust-builtin']:,} 个，含索引中 {counts['rust']:,} 个实现和 {counts['rust-builtin']} 个内建实现。前者包括 {kinds['rust',True]:,} 个泛型实例。
- 前端处理 {counts['constant']} 个数学常量和 {counts['frontend']} 个由 K2 消去的语法或契约声明。后两项通过包含 `contract` 和 `suspend` 的 Kotlin 源程序验证，IR 中检查的是调用者或调用表达式，不把它们记作独立 Rust 函数。
- 普通 Kotlin 调用经 K2、所有权检查、SDK 重载匹配及 rustc 编译后，{len(sdk):,} 个具体签名通过 {regular:,} 次对照并进入内置索引。其余 {len(intrinsics)} 个使用[独立应用](../../tools/stdlib/intrinsics.py)与[组合程序](../../tools/stdlib/programs.py)验证。组合程序还核对 K2 选择的函数。stdout 列出 JSON 转义的标准输入，结果保留空行、换行与文件结束行为。
- [平台核对](platform.tsv)列出 {counts['hidden']} 个隐藏重载的起始版本，以及 {counts['upstream-stub']} 个直接抛出 NotImplementedError 的声明。JVM 描述符与可见性通过 javap 读取，JAR 版本 {platform['version']}，SHA-256 为 `{platform['jvmSHA256']}`。保留的二进制符号不代表 Kotlin 源码仍可调用。

| 包 | 总数 | 原文 | Rust 索引 | Rust 内建 | 前端 | 未通过的函数或属性 | 类型 |
|---|---:|---:|---:|---:|---:|---:|---:|
{line('全部',counts)}
"""+'\n'.join(line(p,c) for p,c in sorted(packages.items()))+f"""

## 验证边界

- 对没有运行记录的 {len(remaining)} 项，另用[调用签名生成器](../../tools/stdlib/signatures.py)构造 Kotlin 函数，按原类型接收参数并转发给目标重载。最后三列记录编译阶段、错误码和诊断。此项也受转发函数的泛型约束、内联和上下文语法限制，不能用来证明运行时行为。编译结果为 {'、'.join(k+' '+str(v) for k,v in sorted(Counter(r['stage'] for r in remaining.values()).items()))}。
- 默认随机源有 {sum(jobs[e['ordinal']].observation!='value' for e in sdk)} 个签名做性质对照。member 检查抽样属于输入，permutation 检查洗牌保留元素与重数，二者均检查空输入行为。显式种子按实际值对比。没有验证概率分布。
- [声明表](status.tsv) 以文件和 UTF-16 偏移区分重载，序号从 0 开始。源码体、源码声明分别取 SHA-256。空白的源码体摘要表示没有可独立执行的顶层表达式。
- [执行记录](cases.tsv) 对照返回值、异常类别、回调次数和用例中标明的可变接收者状态。浮点用规范化 NaN 后的位模式，Char 用 UTF-16 码元。每个样例的具体输入见 [生成器](../../tools/stdlib/cases.py) 和 [类型映射](../../tools/stdlib/model.py)。
- 原文路径保留上游包、导入和声明文本，临时文件附加诊断抑制项。K2 解析后按具体类型编译，使用 krs 的底层操作和异常模型。只对通过测试的签名发布 Rust 产物。没有假设泛型的其他实例、平台实现、所有边界输入或副作用都等价。
- [类型表](types.tsv)记录类、接口、枚举、对象和编译期注解，另列 expect 与 common 声明。{len(types['passed'])} 项通过具体参数的恒等函数往返签名检查。{len(members)} 项另有[构造或成员调用](../../tools/stdlib/member_cases.py)的双目标证据。两组有重叠，均不计入可调用实现。Kotlin/JVM 禁止把部分注解当普通参数类型。
- [成员报告](members/README.md)按 291 个类型另行列出 1,986 个直接或合成成员。构造器、属性、函数与枚举项均有程序和对照结果。这里的 71 个代表性调用保留作早期回归样例。
- 未覆盖常见原因包括缺少类型映射或样例、JVM 隐藏重载、签名无法表达借用、返回值或回调次数不同。未发布条目不走这个索引，原有内建和 SDK 功能独立保留。
- 全量复测见 [标准库说明](../stdlib.md)。函数或属性的最终状态和类型状态分别统计如下。

| 状态 | 数量 |
|---|---:|
"""+''.join(f'| {s} | {n} |\n' for s,n in sorted(counts.items()))
    DOCS.mkdir(exist_ok=True)
    outputs={DOCS/'README.md':summary,DOCS/'status.tsv':tsv(rows),DOCS/'cases.tsv':tsv(vectors),
             DOCS/'types.tsv':tsv(classes),DOCS/'platform.tsv':tsv(api),
             ROOT/'stdlib'/INDEX:''.join(json.dumps(e,ensure_ascii=False,separators=(',',':'))+'\n' for e in sdk)}
    for path,data in outputs.items():
        if check:assert path.read_text()==data,path
        else:path.write_text(data)
    print(summary[:270],counts)
if __name__=='__main__':publish('--check' in sys.argv)
