from witnesses_members import typename,types,show

def member(d):
    t=typename(d);n=d['name'];a=types(d)
    init='val v=1500.toDuration(DurationUnit.MILLISECONDS);'
    if t=='Duration':
        if d.get('receiver'):
            ty=d['receiver']
            val={'Int':'2','Long':'2L','Double':'2.5'}[ty]
            return f'val x:{ty}={val};println(x.{n}.inWholeNanoseconds)'
        if n=='convert':return 'println(Duration.convert(120.0,DurationUnit.SECONDS,DurationUnit.MINUTES).toBits())'
        if n in ('ZERO','INFINITE'):return f'println(Duration.{n}.toString())'
        if n.startswith('parse'):
            value='"PT1H30M"' if 'Iso' in n else '"1h 30m"'
            return 'println(Duration.'+n+'('+value+')'+('!!' if n.endswith('OrNull') else '')+'.inWholeSeconds)'
        if n=='toComponents':
            count=a[0].split(')')[0].count(':')
            params=['x'+str(j) for j in range(count)]
            fn=' { '+','.join(params)+' -> '+'+'.join('('+v+'.toLong()*'+str(i+1)+'L)' for i,v in enumerate(params))+' }'
            return 'val duration=90061001L.toDuration(DurationUnit.MILLISECONDS);println(duration.toComponents'+fn+')'
        if not a:body='v.'+n+('()' if d['kind']=='fun'else '')
        else:
            op={'Int':'2','Double':'2.5','Duration':'3.toDuration(DurationUnit.SECONDS)','DurationUnit':'DurationUnit.MILLISECONDS'}
            body='v.'+n+'('+','.join(op[s]for s in a)+')'
        if d['type']=='Duration':body+='.inWholeNanoseconds'
        return init+show(body,d['type'])
    if t=='Instant':
        init='val x=Instant.fromEpochSeconds(1712345678L,123456789);'
        if n in ('DISTANT_PAST','DISTANT_FUTURE'):return f'println(Instant.{n}.epochSeconds)'
        if n in ('parse','parseOrNull'):return f'println(Instant.{n}("2024-04-05T19:34:38.123456789Z")'+('!!' if n=='parseOrNull' else '')+'.toEpochMilliseconds())'
        if n=='now':return 'try{println(Instant.now().epochSeconds)}catch(e:NotImplementedError){println(e.message)}'
        if n.startswith('fromEpoch'):
            args=['-1234L']
            if len(a)==2:args.append('1500000000'+('L' if a[1]=='Long' else ''))
            return 'val x=Instant.'+n+'('+','.join(args)+');println(x.epochSeconds);println(x.nanosecondsOfSecond)'
        arg=''
        if a:arg='2.toDuration(DurationUnit.SECONDS)' if a==['Duration'] else 'Instant.fromEpochSeconds(1712345678L,0)'
        y='x.'+n+('('+arg+')' if d['kind']=='fun' else '')
        if d['type']=='Duration':y+='.inWholeNanoseconds'
        if d['type']=='Instant':y+='.toEpochMilliseconds()'
        return init+'println('+y+')'
    if t=='Clock':return 'val c:Clock=Clock.System;println(c.now().epochSeconds>0L)'
    if t=='TimeSource':return 'val s:TimeSource=TimeSource.Monotonic;println(s.markNow().hasPassedNow())'
    if t=='TestTimeSource':
        return 'val s=TestTimeSource();val m=s.markNow();'+('s+=2.toDuration(DurationUnit.SECONDS);' if n!='<init>' else '')+('println(s.read())' if n=='read' else 'println(m.elapsedNow().inWholeSeconds)')
    if t in ('TimeMark','ComparableTimeMark'):
        init=f'val m:{t}=TimeSource.Monotonic.markNow();val delta=5.toDuration(DurationUnit.MINUTES);'
        op={'hasPassedNow':'m.hasPassedNow()','hasNotPassedNow':'m.hasNotPassedNow()',
            'elapsedNow':'m.elapsedNow().inWholeNanoseconds>=0L','plus':'m.plus(delta).hasNotPassedNow()',
            'minus':'m.minus(delta).hasPassedNow()' if a==['Duration'] else 'm.minus(m).inWholeNanoseconds',
            'compareTo':'m.compareTo(m)','equals':'m.equals(m)','hashCode':'m.hashCode()==m.hashCode()'}
        return init+'println('+op[n]+')'
