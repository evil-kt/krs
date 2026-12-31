"""Concrete witness types for audited overloads. The signature, receiver and
result are part of the dispatch key; an Int instance proves nothing about an
arbitrary T. Kotlin and Rust use distinct generators for argument spelling."""
import re
from dataclasses import dataclass, field

NUM = dict(Byte="i8",Short="i16",Int="i32",Long="i64",Float="f32",Double="f64",
           UByte="u8",UShort="u16",UInt="u32",ULong="u64",Char="u16",Boolean="bool")
RUST = dict(NUM, Unit="()", String="&'static str", CharSequence="&'static str",Random="[u32;6]",StringBuilder="String")
RUST.update(CodePoint='i32',CodePointRange='(i32,i32)',CodePointProgression='(i32,i32,i64)',
            CharCategory='i32',DurationUnit='i32',Duration='i64',Instant='(i64,i32)',HexFormat='u8')
RUST.update({t+'Range':f'({r},{r})' for t,r in NUM.items()})
RUST.update({t+'Progression':f'({r},{r},i64)' for t,r in NUM.items()})
for t,bits in [('Int','32'),('Long','64')]:
    RUST['Atomic'+t]='std::sync::atomic::AtomicI'+bits
    RUST['Atomic'+t+'Array']='Vec<'+RUST['Atomic'+t]+'>'
ARRAYS = {t+"Array":t for t in NUM}
COLLS = ["Array","Collection","List","MutableList","Iterable","MutableCollection","Sequence","Set","MutableSet","HashSet","Map","MutableMap"]
DATA = [[3,1,4,1,5,2],[2],[],[1,2,3,4,5]]
TYPES = {"T":"Int","R":"Int","K":"Int","V":"Int","S":"Int","E":"Int","C":"MutableList<Int>","M":"MutableMap<Int,Int>"}

def split(s):
    result=[]; depth=0; start=0
    for i,ch in enumerate(s):
        if ch in "(<":depth+=1
        elif ch==")" or ch==">" and s[i-1]!="-":depth-=1
        elif ch=="," and depth==0:
            result.append(s[start:i]);start=i+1
    if s:result.append(s[start:])
    return result

def params(x):
    if x['kind']!='fun':return []
    return [re.sub(r'\b\w+:','',t) for t in split(x["signature"].split("(",1)[1][:-1])]

def concrete(s):
    s = re.sub(r'\b(?:out|in)(?=[A-Z])','',s)
    return re.sub(r'\b[A-Z]\b',lambda m:TYPES.get(m[0],m[0]),s)

def rust(t):
    if t in RUST:return RUST[t]
    if t.endswith("?"):return "Option<"+rust(t[:-1])+">"
    if t in ARRAYS:return 'Vec<'+NUM[ARRAYS[t]]+'>'
    if '<' in t and t.endswith('>'):
        root,body=t[:-1].split('<',1)
        vals=','.join(map(rust,split(body)))
        if root=='IndexedValue':return '(i32,'+vals+')'
        if root in ('Pair','Map.Entry'):return '('+vals+')'
        if root in ('ClosedRange','OpenEndRange','ClosedFloatingPointRange'):return '('+vals+','+vals+')'
        if root in ('Map','MutableMap'):return 'Vec<('+vals+')>'
        if root in ('HashMap','LinkedHashMap'):return 'Vec<('+vals+')>'
        if root in COLLS or root in ('ArrayList','LinkedHashSet','MutableIterable'):return 'Vec<'+vals+'>'
    raise ValueError(t)

def tag(t):
    if t.startswith("ClosedFloatingPointRange<"):return t.split('<')[1][:-1]+"Range"
    if t.startswith('MutableIterable<'):return tag(t.replace('MutableIterable<','Iterable<'))
    if t.startswith('IndexedValue<'):return 'Pair<Int,'+tag(t[13:-1])+'>'
    if t.startswith("Map.Entry<"):return tag(t.replace('Map.Entry<','Pair<',1))
    if t.startswith("ClosedRange<"):return t[12:-1]+"Range"
    if t.startswith("OpenEndRange<"):return t[13:-1]+"OpenRange"

    if t.endswith('?'):return tag(t[:-1])+'?'
    if t in ARRAYS:return 'Array<'+ARRAYS[t]+'>'
    if t=='CharSequence':return 'String'
    if t.startswith('(') and ')->' in t:
        inputs,result=t[1:].split(')->',1)
        return '('+','.join(map(tag,split(inputs)))+')->'+tag(result)
    if '<' in t:
        head,body=t[:-1].split('<',1)
        head={'ArrayList':'List','HashMap':'Map','LinkedHashMap':'Map','LinkedHashSet':'Set',
              'MutableList':'List','Collection':'List','Iterable':'List','MutableCollection':'List','MutableMap':'Map',
              'MutableSet':'Set','HashSet':'Set'}.get(head,head)
        return head+'<'+','.join(map(tag,split(body)))+'>'
    return t

def kotlin_value(t,z):
    if t=='Char':return '(%s + 64).toChar()'%z
    if t=='Boolean':return '((%s) %% 2 != 0)'%z
    if t=='Int':return z
    return f'({z}).to{t}()'
def rust_value(t,z):
    if t=='Boolean':return f'(({z}) % 2 != 0)'
    if t=='Char':return f'(({z})+64) as u16'
    return f'({z}) as {rust(t)}'
def vec_type(t):
    if t in ARRAYS:return ARRAYS[t]
    return t.split('<',1)[1][:-1]

def data(t):
    if t in ('String','CharSequence'):
        return ('text(n)','text(n)')
    ty=vec_type(t)
    return ('v'+t.split('<')[0]+ty+'(n)','v'+ty+'(n)')

def helper_kotlin(t):
    if t in ('String','CharSequence'):return ''
    ty=vec_type(t)
    head=t.split('<')[0]
    expr= 'base(n).map { x -> '+kotlin_value(ty,'x')+' }'
    if t in ARRAYS:expr+='.to'+t+'()'
    elif head=='Array': expr+='.toTypedArray()'
    elif head in ('MutableList','MutableCollection'):expr+='.toMutableList()'
    elif head=='Sequence':expr+='.asSequence()'
    elif head=='Set':expr+='.toSet()'
    return f'fun v{head}{ty}(n:Int): {t} = {expr}'

def helper_rust():
    return '\n'.join('fn v%s(n:i32)->Vec<%s>{base(n).into_iter().map(|x|%s).collect()}'%(t,code,rust_value(t,'x')) for t,code in NUM.items())

@dataclass
class Case:
    row:dict
    inputs:list=field(default_factory=list)
    kt:list=field(default_factory=list)
    rs:list=field(default_factory=list)
    callback:dict=field(default_factory=dict)
    helpers:set=field(default_factory=set)
    mutate:bool=False
    default:str=''
    prefix:str=''
    rust_prefix:str=''
    variants:tuple=(0,1,2,3)
    def __post_init__(self):
        x=self.row
        self.id=x["ordinal"]; self.name=x["name"]; self.fq=x["package"]+'.'+self.name
        self.rec=concrete(x["receiver"])
        self.out=concrete(x['return'])
        self.args=[concrete(p) for p in params(x)]
        self.varargs = {i for i,p in enumerate(x.get('parameters',[])) if p.startswith('vararg ')}
        self.comparators={}
        self.head=x['receiver'].split('<')[0].rstrip('?')
        if self.out=="_" and self.name in ['reverse','sort','fill','sortDescending','forEach','forEachIndexed','minusAssign','plusAssign','repeat']:self.out="Unit"
        if self.name in ['indices']:self.out='IntRange'
        self.result_tag=tag(self.out)
        self.observation='value'
        self.builder=False
        self.explicit=self.rec=='_' or self.head=='T'
        self.type_args=None
        self.jvm_suffix=''
        self.imports=[]
        self.projected_receiver=None
    def arguments(self,values):
        for i in self.varargs:
            values[i]='*'+values[i]
            for j in range(i+1,len(values)):
                values[j]=self.row['parameters'][j].split(':')[0].strip().split()[-1]+'='+values[j]
        return ','.join(values)
    def specialization(self):
        if self.type_args is not None:return self.type_args
        if self.explicit and self.row.get('generic'):return '<'+','.join('Int' for _ in self.row['generic'])+'>'
        return ''
    def arg(self,t,k,r):
        self.inputs.append(t);self.kt.append(k);self.rs.append(r)
    def vec(self,t,other=False):
        self.helpers.add(t)
        k,r=data(t)
        if other:k=k.replace('(n)','((n+1)%4)');r=r.replace('(n)','((n+1)%4)')
        self.arg(t,k,r)
    def scalar(self,t,z='2'):
        self.arg(t,kotlin_value(t,z),rust_value(t,z))
    def cb(self,types,ret,k,r):
        names=['p'+str(i) for i in range(len(types))]
        params=','.join(names)
        rt=','.join(n+':'+('&str' if t=='CharSequence' else rust(t)) for n,t in zip(names,types))
        f='('+','.join(types)+')->'+ret
        self.callback[len(self.inputs)]=(types,ret)
        self.arg(f,'{ '+(params+' -> ' if params else '')+'hits++; '+k+' }',
                 '|'+rt+'| -> '+rust(ret)+' {hits.set(hits.get()+1); '+r+'}')
    def callback_for(self,t):
        inputs,ret=t[1:].split(')->',1)
        ts=split(inputs); n=self.name
        def num(i):
            v='p'+str(i)
            if ts[i]=='Map.Entry<Int,Int>':return '('+v+'.key + '+v+'.value)','('+v+'.0 + '+v+'.1)'
            if ts[i]=='List<Int>':return v+'.size','('+v+'.len() as i32)'
            if ts[i]=='CharSequence':return v+'.length','('+v+'.encode_utf16().count() as i32)'
            if ts[i]=='Boolean':return '(if ('+v+') 1 else 0)','('+v+' as i32)'
            if ts[i]=='Char':return v+'.code','('+v+' as i32)'
            return v+'.toInt()','('+v+' as i32)'
        terms=[num(i) for i in range(len(ts))]
        k=' + '.join(a+' * '+str(i+1) for i,(a,b) in enumerate(terms))
        r=' + '.join(b+' * '+str(i+1) for i,(a,b) in enumerate(terms))
        if n.startswith('reduce') or n.startswith('runningReduce'):
            k='('+k+') % 7'; r='('+r+') % 7'
        if ret=='Unit':return self.cb(ts,ret,'Unit','()')
        if ret=='Boolean':return self.cb(ts,ret,'('+k+') % 2 == 1','('+r+') % 2 == 1')
        if ret=='Int?':return self.cb(ts,ret,k,'Some('+r+')')
        if ret in ['Iterable<Int>','List<Int>']:return self.cb(ts,ret,'listOf('+k+', 2)','vec!['+r+',2]')
        if ret=='Pair<Int,Int>':return self.cb(ts,ret,'('+k+') to 2','('+r+',2)')
        if ret not in NUM:raise ValueError('callback result '+ret)
        if n=='getOrElse' or n=='elementAtOrElse' or not ts:k='7';r='7'
        self.cb(ts,ret,kotlin_value(ret,k),rust_value(ret,r))
    def key(self):
        roles = []
        if self.varargs:roles.append('vararg')
        if self.rec=='_' and self.row.get('generic'):roles.append('generic')
        if self.name in ('zip','removeAll','retainAll','plusAssign','minusAssign','putAll') and self.args:
            arg=params(self.row)[0]
            roles.append('Function1' if arg.startswith('(') else 'T' if len(arg)==1 else arg.split('<')[0])
        return '|'.join([self.fq,'Entry' if self.head=='Map.Entry' else self.head,','.join(map(tag,self.inputs)),self.result_tag,','.join(roles)])
    def jvm(self):
        vars=[]; callargs=[]
        for i,(t,value) in enumerate(zip(self.inputs,self.kt)):
            v=f'a{i}'
            if i==0 and self.projected_receiver:t=self.projected_receiver
            if i in self.comparators:
                typ=self.comparators[i]
                vars.append(f'val {v}: Comparator<{typ}> = Comparator {value}')
            else:vars.append(f'val {v}: {t} = {value}')
            callargs.append(v)
        name='ref_'+self.name
        if self.rec!='_':name=callargs.pop(0)+'.'+name
        name+=self.specialization()
        if self.row['kind']=='fun':name+='('+self.arguments(callargs)+')'
        name+=self.jvm_suffix
        if self.out.startswith('HashSet<'):name+='.map { norm(it) }.sorted()'
        if self.out=='Random':name+=' .let { rng -> List(6) { rng.nextInt() } }'
        tail=' + ":" + norm(a0)' if self.mutate else ''
        if self.observation=='member':
            name='run { val choice='+name+'; if(choice==null) "null" else if(a0.any{it==choice}) "member" else "invalid" }'
        if self.observation=='permutation':
            sort='.map { norm(it) }.toList().sorted()'
            if self.mutate:tail=' + ":" + norm(a0'+sort+')'
            else:name+=sort
        if self.builder:
            if self.out=='StringBuilder':name='run { check('+name+' === a0); Unit }'
            tail=' + ":" + norm(a0.toString().toList())'
        return f'''fun d{self.id}(n: Int) {{
    var hits = 0
    {self.prefix}
    {chr(10).join(vars)}
    val res = try {{ norm({name}) }} catch (t:Throwable) {{ failure(t) }}
    println("{self.id}/" + n + "\\t" + res + "#" + hits{tail})
}}'''
    def native(self,record):
        params=[];temps=[]
        for i,(t,value,mode) in enumerate(zip(self.inputs,self.rs,record["modes"])):
            prefix={'COPY':'','MOVE':'','READ':'&','MUT':'&mut ','STATIC':''}[mode]
            if t in ('String','CharSequence') and mode=='READ':prefix=''
            v='a0' if i==0 and self.rec!='_' else '('+value+')'
            if t.startswith("Sequence<") and mode=="MOVE" and not record.get('caller'):v+='.into_iter()'
            if t=='Random':v=v.replace('seed(n+17)','__krs_seed((n+17) as i64)')
            if (i>0 or self.rec=='_') and t.startswith(('Array<','List<','Iterable<')) and mode=='READ':
                temps.append(f'let a{i}={v};')
                v='a'+str(i)
            params.append(prefix+v)
        pre='let mut a0 = '+self.rs[0]+';' if self.rec!='_' else ''
        pre+=''.join(temps)
        call='entry('+','.join(params)+')'
        result='.collect::<Vec<_>>()' if self.out.startswith('Sequence<') and not record.get('caller') else ''
        if self.out.startswith("HashSet<"):result+='.sorted_norm()'
        tail=' + ":" + &a0.norm()' if self.mutate else ''
        if self.observation=='permutation':
            if self.mutate:tail=' + ":" + &a0.sorted_norm().norm()'
            else:result+='.sorted_norm()'
        normalize='v'+result+'.norm()'
        if self.out=='Random':normalize='{let mut rng=v;(0..6).map(|_|__krs_word(&mut rng) as i32).collect::<Vec<_>>().norm()}'
        if self.observation=='member':
            population=self.rs[0]
            if self.rec in ('String','CharSequence'):population+='.encode_utf16().collect::<Vec<_>>()'
            if self.rec.endswith('Range'):test='a0.0<=e && e<=a0.1'
            else:test='('+population+').contains(&e)'
            choice='v' if self.out.endswith('?') else 'Some(v)'
            normalize='match '+choice+'{Some(e) if '+test+'=>"member".to_owned(),Some(_)=>"invalid".to_owned(),None=>"null".to_owned()}'
        if self.builder:
            tail=' + ":" + &a0.encode_utf16().collect::<Vec<_>>().norm()'
            if self.out=='StringBuilder' and not record.get('caller'):
                pre+='let before=std::ptr::from_ref(&a0);'
                normalize='{assert!(std::ptr::eq(before,std::ptr::from_ref(&*v)));().norm()}'
        if record['faults']:call='match '+call+' {Ok(v)=>'+normalize+',Err(e)=>format!("!{:?}",e.kind)}'
        else:call='{let v='+call+';'+normalize+'}'
        return f'''pub fn run(n:i32)->String {{
        let hits=std::cell::Cell::new(0i32);
        {self.rust_prefix}
        {pre}
        let res = {call};
        res + "#" + &hits.get().to_string(){tail}
    }}'''
