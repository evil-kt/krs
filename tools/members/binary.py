from witnesses_members import typename,types
def binary(d):
    n=d['name'];a=types(d)
    if typename(d)=='Uuid':
        h='00112233445566778899aabbccddeeff'
        dash='00112233-4455-6677-8899-aabbccddeeff'
        head=f'val x=Uuid.parse("{dash}");'
        if n in ('NIL','SIZE_BITS','SIZE_BYTES'):body=f'println(Uuid.{n}'+('.toString()' if n=='NIL' else '')+')'
        elif n.startswith('parse'):
            source=h if n in ('parseHex','parseHexOrNull')else dash
            body=f'println(Uuid.{n}("{source}")'+('!!' if n.endswith('OrNull')else '')+'.toString())'
            if n.endswith('OrNull'):body+=f';println(Uuid.{n}("bad")==null)'
        elif n in ('fromByteArray','fromUByteArray'):
            body=f'println(Uuid.{n}(x.to'+n[4:]+'()).toString())'
        elif n in ('toByteArray','toUByteArray'):
            body=f'println(x.{n}().toHexString())'
        elif n in ('fromLongs','fromULongs'):
            args='3L,4L' if n=='fromLongs'else '3uL,4uL'
            body=f'println(Uuid.{n}({args}).toString())'
        elif n in ('toLongs','toULongs'):
            body=f'println(x.{n} {{ hi,lo -> hi xor lo }})'
        elif n in ('random','generateV4','generateV7','generateV7NonMonotonicAt'):
            arg='Instant.fromEpochMilliseconds(123456789L)' if a else ''
            body=f'val v=Uuid.{n}({arg});val buf=v.toUByteArray();println(buf.size);println(buf[6].toInt().shr(4));println(buf[8].toInt().shr(6))'
            if a:body+=';println(v.toHexString().take(12))'
        elif n=='LEXICAL_ORDER':body='println(Uuid.LEXICAL_ORDER.compare(x,Uuid.NIL))'
        elif n in ('equals','compareTo'):body='println(x.'+n+'(Uuid.NIL))'
        else:body=f'println(x.{n}())'
        return head+body
    if typename(d)=='Base64':
        head='val bytes=byteArrayOf(65,66,67,68);val encoded="QUJDRA==";val out=ByteArray(16);'
        if n in ('UrlSafe','Pem','Mime'):return head+f'println(Base64.{n}.encode(bytes))'
        if n=='withPadding':return head+'println(Base64.withPadding(Base64.PaddingOption.ABSENT).encode(bytes))'
        if n=='encode':return head+'println(Base64.encode(bytes,0,4))'
        if n=='encodeToByteArray':return head+'println(Base64.encodeToByteArray(bytes,1,4).decodeToString())'
        if n=='encodeIntoByteArray':return head+'println(Base64.encodeIntoByteArray(bytes,out,1,0,4));println(out[1])'
        if n=='encodeToAppendable':return head+'val b=StringBuilder();Base64.encodeToAppendable(bytes,b,0,4);println(b.toString())'
        source='encoded' if a[0]=='CharSequence' else 'encoded.encodeToByteArray()'
        if n=='decode':return head+f'println(Base64.decode({source},0,8).decodeToString())'
        if n=='decodeIntoByteArray':return head+f'println(Base64.decodeIntoByteArray({source},out,2,0,8));println(out[2]);println(out[5])'
