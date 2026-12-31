"""Text adapters. Indices and widths are Kotlin UTF-16 code units.
A substring that would not be representable as a Rust String is rejected."""
from model import rust

def decode(f,z):
    return 'match String::from_utf16('+z+'){Ok(s)=>s,Err(_)=>{'+f.fail('ARGUMENT')+'}}'

def lines(f):
    c=f.c;n=c.name
    # Kotlin keeps a final empty line and recognizes CRLF as one delimiter.
    head=r'''let text=v0.replace("\r\n","\n").replace('\r',"\n");
    let lines=text.split('\n').collect::<Vec<_>>();'''
    if n in ('lines','lineSequence'):
        f.owned=True
        if n=='lineSequence':
            f.outputType='impl Iterator<Item=String>'
            return r'''let mut rest=Some(v0);std::iter::from_fn(move||{
                let line=rest.take()?;
                match line.find(['\r','\n']){None=>Some(line.to_owned()),Some(i)=>{
                    let tail=&line[i+1..];rest=Some(if line.as_bytes()[i]==13{tail.strip_prefix('\n').unwrap_or(tail)}else{tail});
                    Some(line[..i].to_owned())
                }}
            })'''
        f.outputType='Vec<String>'
        return head+'lines.into_iter().map(str::to_owned).collect()'
    f.owned=True
    if n=='prependIndent':
        return head+r'''lines.iter().map(|line|if line.trim().is_empty(){
          if line.encode_utf16().count() < v1.encode_utf16().count(){v1.to_owned()}else{line.to_string()}
        }else{format!("{}{}",v1,line)}).collect::<Vec<_>>().join("\n")'''
    indent='v1' if n.startswith('replace') else '""'
    if 'Margin' in n:
        prefix='v2' if n=='replaceIndentByMargin' else 'v1'
        head+='let margin='+prefix+';if margin.trim().is_empty(){'+f.fail('ARGUMENT')+'}'
        action='line.trim_start().strip_prefix(margin).map_or_else(||line.to_owned(),|t|format!("{}{}",indent,t))'
    else:
        head+='let width=lines.iter().filter(|x|!x.trim().is_empty()).map(|x|x.chars().take_while(|x|x.is_whitespace()).count()).min().unwrap_or(0);'
        action='format!("{}{}",indent,line.chars().skip(width).collect::<String>())'
    return head+'let indent='+indent+r''';let last=lines.len()-1;
        lines.into_iter().enumerate().filter_map(|(i,line)|{
           if (i==0||i==last)&&line.trim().is_empty(){return None;}
           Some('''+action+r''')
        }).collect::<Vec<_>>().join("\n")'''

def hex_format(f):
    c=f.c
    fail=f.fail('ARGUMENT')
    if c.name=='toHexString':
        f.owned=True
        if c.rec.endswith('Array'):
            src='v0.as_slice()' if len(c.args)==1 else 'match v0.get(v1 as usize..v2 as usize){Some(x)=>x,None=>{'+f.fail('INDEX')+'}}'
            return 'let part='+src+';let mut out=String::with_capacity(part.len()*2);use std::fmt::Write;for &b in part {let _=write!(out,"{:02x}",b as u8);}if v'+str(len(c.args))+'==1{out.make_ascii_uppercase();}out'
        f.faults.clear()
        return 'let mut text=format!("{:0width$x}",v0,width=2*std::mem::size_of_val(&v0));if v1==1{text.make_ascii_uppercase();}text'
    if c.out.endswith('Array'):
        t=rust(c.out[:-5])
        return 'if !v0.is_ascii() || v0.len()%2!=0{'+fail+'}let mut out=vec![]; for i in (0..v0.len()).step_by(2){let Ok(v)=u8::from_str_radix(&v0[i..i+2],16) else{'+fail+'};out.push(v as '+t+');}out'
    t=rust(c.out)
    return 'let digits=v0.trim_start_matches(\'0\');if v0.is_empty()||!v0.bytes().all(|b|b.is_ascii_hexdigit())||digits.len()>2*std::mem::size_of::<'+t+'>(){'+fail+'}u64::from_str_radix(v0,16).unwrap_or(0) as '+t

def window(f):
    c=f.c
    chunk=c.name.startswith("chunk")
    lazy=c.out.startswith('Sequence')
    base='let step=v1;' if chunk else 'let step=v2;'
    partial='true' if chunk else 'v3'
    head=base+'if v1<=0||step<=0{'+f.fail('ARGUMENT')+'}let chars:Vec<_>=v0.encode_utf16().collect();'
    f.owned=not c.callback
    elem='String' if f.owned else 'i32'
    f.outputType=('impl Iterator<Item='+elem+'>' if lazy else 'Vec<'+elem+'>')
    if c.callback:
        i=max(c.callback)
        item='v%d(&text)'%i
        if lazy:f.modes[i]='MOVE'
    else:item='text'
    # Validate boundaries before returning an infallible lazy iterator.
    head+='let count=chars.len();let width=v1 as usize;let step=step as usize;'
    head+='let starts=(0..count).step_by(step).take_while(move |&i|'+partial+'||i+width<=count);'
    head+='let boundary=|i:usize|i==count||!(0xdc00..=0xdfff).contains(&chars[i]);'
    head+='if starts.clone().any(|i|!boundary(i)||!boundary((i+width).min(count))){'+f.fail("ARGUMENT")+'}'
    return head+'starts.map(move|i|{let text=String::from_utf16(&chars[i..(i+width).min(count)]).expect("validated boundaries");'+item+'})'+('' if lazy else '.collect()')

def implement(f):
    c=f.c;n=c.name
    if 'HexFormat' in c.args:return hex_format(f)
    if n=='category':
        from extensions import utf_property
        return utf_property('category','v0 as i32')
    if n=='String' and c.args and c.args[0]=='CharArray':
        f.owned=True
        if len(c.args)==1:return decode(f,'v0')
        return 'if v1<0||v2<0||v1 as usize+v2 as usize>v0.len(){'+f.fail("INDEX")+'}'+decode(f,'&v0[v1 as usize..v1 as usize+v2 as usize]')
    if n=='plus' and c.rec=='Char':
        f.owned=True
        return 'let Some(ch)=char::from_u32(v0 as u32)else{'+f.fail('ARGUMENT')+'};format!("{}{}",ch,v1)'
    if c.rec.endswith('?') and n in ('toBoolean','contentEquals','equals'):
        if n=='toBoolean':return 'v0.is_some_and(|s|s.eq_ignore_ascii_case("true"))'
        if len(c.args)==1:return 'v0==v1'
        return 'match (v0,v1){(Some(a),Some(b)) if v2 => a.chars().map(|x|x.to_uppercase().next()).eq(b.chars().map(|x|x.to_uppercase().next())),_=>v0==v1}'
    if c.rec not in ('String','CharSequence'):return
    if n in ('chunked','chunkedSequence','windowed','windowedSequence'):return window(f)
    if n in ('lines','lineSequence','trimIndent','trimMargin','prependIndent','replaceIndent','replaceIndentByMargin'):return lines(f)
    if n in ('filterTo','filterIndexedTo','filterNotTo'):
        f.modes[1]='MOVE'
        cond=('!' if n=='filterNotTo' else '')+'v2('+('i as i32,' if n=='filterIndexedTo' else '')+'x)'
        return 'let mut result=vec![];for (i,x) in v0.encode_utf16().enumerate(){if '+cond+'{result.push(x);}}v1.push_str(&'+decode(f,'&result')+');v1'
    if n=='partition':
        f.owned=True;f.outputType='(String,String)'
        return 'let (a,b):(Vec<_>,Vec<_>)=v0.encode_utf16().partition(|&x|v1(x));('+decode(f,'&a')+','+decode(f,'&b')+')'
    if c.varargs and n in ('trim','trimStart','trimEnd'):
        f.owned=True
        expr={'trim':'trim_matches','trimStart':'trim_start_matches','trimEnd':'trim_end_matches'}[n]
        return 'v0.'+expr+'(|x:char|u16::try_from(x as u32).is_ok_and(|u|v1.contains(&u))).to_owned()'
    if n in ('capitalize','decapitalize'):
        f.owned=True
        op='uppercase' if n=='capitalize' else 'lowercase'
        return 'let mut it=v0.chars();match it.next(){None=>String::new(),Some(c)=>format!("{}{}",c.to_'+op+'(),it.as_str())}'
    if n=='replaceFirstChar':
        f.owned=True
        return 'let mut units=v0.encode_utf16().collect::<Vec<_>>();if let Some(x)=units.first_mut(){*x=v1(*x);}'+decode(f,'&units')
    if n in ('replace','replaceFirst'):
        f.owned=True
        if c.args[0]=='Char':
            start='let pat='+decode(f,'&[v1]')+';let sub='+decode(f,'&[v2]')+';let (pat,sub)=(pat.as_str(),sub.as_str());'
        else:start='let (pat,sub)=(v1,v2);'
        limit='1' if n=='replaceFirst' else 'usize::MAX'
        return start+'let limit='+limit+''';if !v3||pat.is_empty(){v0.replacen(pat,sub,limit)}else{
           let mut i=0;let mut used=0;let mut result=String::new();let size=pat.chars().count();
           while i<v0.len(){let tail=&v0[i..];let end=tail.char_indices().nth(size).map_or(tail.len(),|x|x.0);
           if used<limit&&tail[..end].chars().flat_map(char::to_uppercase).eq(pat.chars().flat_map(char::to_uppercase)){
              result.push_str(sub);used+=1;i+=end;
           }else{let ch=tail.chars().next().unwrap();result.push(ch);i+=ch.len_utf8();}}
           result
        }'''
    if n in ('split','splitToSequence') and c.varargs:
        f.owned=True
        lazy=n=='splitToSequence'
        f.outputType='impl Iterator<Item=String>' if lazy else 'Vec<String>'
        start='if v3<0{'+f.fail("ARGUMENT")+'}'
        if c.args[0]=='Char':
            start+='let mut patterns=Vec::new();for &u in v1{patterns.push('+decode(f,'&[u]')+');}'
        else:start+='let patterns=v1;'
        return start+'''let mut pos=0;let mut start=0;let mut parts=0i32;let mut done=false;
          std::iter::from_fn(move||{
            if done{return None;}
            parts+=1;
            while parts!=v3 && pos<=v0.len(){
              let tail=&v0[pos..];
              for pat in patterns.iter(){
                let end=tail.char_indices().nth(pat.chars().count()).map_or(tail.len(),|x|x.0);
                let segment=&tail[..end];
                if segment==*pat || (v2&&segment.chars().flat_map(char::to_uppercase).eq(pat.chars().flat_map(char::to_uppercase))){
                    let part=v0[start..pos].to_owned();start=pos+end;
                    pos+=if end==0{tail.chars().next().map_or(1,char::len_utf8)}else{end};
                    return Some(part);
                }
              }
              pos+=tail.chars().next().map_or(1,char::len_utf8);
            }
            done=true;Some(v0[start..].to_owned())
          })'''+('' if lazy else '.collect()')
    if n in ('indexOfAny','lastIndexOfAny','findAnyOf','findLastAnyOf') and c.args[0]=='Collection<String>':
        last='Last' in n or n.startswith('last')
        find=n.startswith('find')
        it='v0.char_indices().map(|(i,_)|i).chain(std::iter::once(v0.len()))'+('.rev()' if last else '')
        return 'for i in '+it+'{let units=v0[..i].encode_utf16().count() as i32;if units'+('>' if last else '<')+'''v2{continue;}
           let tail=&v0[i..];for &pat in v1 {let end=tail.char_indices().nth(pat.chars().count()).map_or(tail.len(),|x|x.0);
           if tail[..end]==*pat || (v3&&tail[..end].chars().flat_map(char::to_uppercase).eq(pat.chars().flat_map(char::to_uppercase))){
             return '''+('Some((units,pat))' if find else 'units')+';}}}'+('None' if find else '-1')
