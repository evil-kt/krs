from witnesses_members import typename,types,show

def text(d):
    t=typename(d);n=d['name'];a=types(d)
    if t=='Typography':return f'println(kotlin.text.Typography.{n}.code)'
    if t=='HexFormat':
        expr={'Default':'HexFormat.Default.upperCase','UpperCase':'HexFormat.UpperCase.upperCase',
              'upperCase':'HexFormat { upperCase=true }.upperCase','number':'HexFormat.Default.number.prefix.length',
              'bytes':'HexFormat.Default.bytes.byteSeparator.length',
              'toString':'HexFormat.Default.toString().contains("upperCase = false")'}
        return 'println('+expr[n]+')'
    if t in ('String','CharSequence'):
        var=f'val s:{t}="ab😀c";'
        return var+{'length':'println(s.length)','get':'println(s.get(1).code);println(s[2].code)',
            'plus':'println(s.plus(42))','compareTo':'println(s.compareTo("ad"))',
            'subSequence':'println(s.subSequence(1,4).toString())','equals':'println(s.equals("ab😀c"));println(s.equals("c"))',
            'toString':'println(s.toString())'}[n]
    if n=='<init>':
        if not a:return 'val b=StringBuilder();println(b.length)'
        if a[0]=='Int':return 'val b=StringBuilder(25);println(b.capacity())'
        return f'val input:{a[0]}="ab😀";val b=StringBuilder(input);println(b.toString())'
    init=f'val b:{t}=StringBuilder();b.append("abcd");'
    if n in ('append','insert'):
        ty=a[0 if n=='append' else 1]
        expr={'Boolean':'true','Char':"'X'",'CharArray':"charArrayOf('X','Y')",'Int':'42','Long':'43L',
              'Float':'1.5f','Double':'2.5','Any?':'(2 to 3)','CharSequence?':'"xyz"','String?':'"xyz"'}[ty]
        init+=('val value=' if ty=='Any?' else f'val value:{ty}=')+expr+';'
        args=('1,' if n=='insert' else '')+'value'+(',1,3' if len(a)==3 else '')
        return init+f'b.{n}({args});println(b.toString())'
    op={'setLength':'b.setLength(2);println(b.toString())',
        'capacity':'println(b.capacity())','ensureCapacity':'b.ensureCapacity(50);println(b.capacity()>=50)',
        'trimToSize':'b.trimToSize();println(b.capacity())','length':'println(b.length)',
        'reverse':'b.reverse();println(b.toString())','get':'println(b.get(1).code)',
        'subSequence':'println(b.subSequence(1,3).toString())',
        'substring':'println(b.substring(1'+(',3' if len(a)>1 else '')+'))'}
    if n in ('indexOf','lastIndexOf'):
        return init+f'println(b.{n}("bc"'+(',2' if len(a)>1 else '')+'))'
    return init+op[n]

def random(d):
    n=d['name'];a=types(d);seeded=d['scope']=='instance'
    if n=='<init>':return
    init='val rng=Random(17);' if seeded else 'val rng=Random.Default;'
    args={'nextInt':['2','8'],'nextBits':['8'],'nextBoolean':[],'nextLong':['2L','8L'],
          'nextDouble':['2.0','8.0'],'nextFloat':[],'nextBytes':['byteArrayOf(1,2,3,4,5,6)','1','5']}[n]
    if n=='nextBytes':args=['7'] if a==['Int'] else args[:len(a)]
    else:args=args[-len(a):] if a else []
    call='rng.'+n+'('+','.join(args)+')'
    if n=='nextBytes':
        return init+'val bytes='+call+';println(bytes.size);'+('println(bytes.contentHashCode())' if seeded else 'println(bytes[0]);println(bytes[5])' if len(a)>1 else 'println(bytes.isNotEmpty())')
    if seeded:return init+show(call,d['type'])+';'+show(call,d['type'])
    if n=='nextBits':return init+'val x='+call+';println(x>=0 && x<256)'
    if n in ('nextInt','nextLong','nextDouble','nextFloat'):
        t={'nextInt':'','nextLong':'L','nextDouble':'.0','nextFloat':'.0f'}[n]
        if n in ('nextInt','nextLong') and not args:
            return init+'var changed=false;val x='+call+';for(i in 1..64) if('+call+'!=x) changed=true;println(changed)'
        lo=args[0] if len(args)==2 else '0'+t
        hi=args[-1] if args else '1'+t
        return init+'val x='+call+f';println(x>={lo} && x<{hi})'
    return init+'val x='+call+';var changed=false;for(i in 1..64) if('+call+'!=x) changed=true;println(changed)'

def regex(d):
    n=d['name'];a=types(d);t=typename(d)
    init='val r=Regex("[0-9]+");'
    if t!='Regex':
        init+='val match=r.find("a12x3",0)!!;'
        body={'range':'println(match.range.first);println(match.range.last)',
              'value':'println(match.value)' if t=='MatchResult' else 'println(match.groups[0]!!.value)',
              'groups':'println(match.groups.size)','groupValues':'println(match.groupValues[0])',
              'next':'println(match.next()!!.value)','destructured':'println(match.destructured.toList().size)',
              'get':'println(match.groups[0]!!.value)'}
        if t=='MatchNamedGroupCollection':return
        return init+body[n]
    if n=='<init>':
        arg='' if len(a)==1 else ',RegexOption.IGNORE_CASE' if a[1]=='RegexOption' else ',setOf(RegexOption.IGNORE_CASE)'
        return 'val r=Regex("abc"'+arg+');println(r.matches("ABC"));println(r.matches("abc"))'
    if n=='fromLiteral':return 'val r=Regex.fromLiteral("a.b");println(r.matches("a.b"));println(r.matches("axb"))'
    if n in ('escape','escapeReplacement'):return 'println(Regex.'+n+'("a.b$1"))'
    op={'pattern':'println(r.pattern)','options':'println(r.options.size)',
        'containsMatchIn':'println(r.containsMatchIn("a12"))','matches':'println(r.matches("a12"));println(r.matches("12"))',
        'matchEntire':'println(r.matchEntire("12")!!.value)','matchAt':'println(r.matchAt("aa12",2)!!.value)',
        'matchesAt':'println(r.matchesAt("aa12",2));println(r.matchesAt("aa12",0))',
        'find':'println(r.find("aa12",1)!!.value)','findAll':'println(r.findAll("a1b22",0).count())',
        'replaceFirst':'println(r.replaceFirst("a12b3","-"))',
        'replace':'println(r.replace("a12b3","-"))' if a and a[-1]=='String' else 'println(r.replace("a12b3") { "!" })',
        'split':'val xs=r.split("a12b3",2);println(xs.size);println(xs[1])',
        'splitToSequence':'println(r.splitToSequence("a12b3",0).count())'}
    return init+op[n]
