"""Differential check for the entire UTF-16 code unit domain."""
from check import *
from oracle import JAVA, LIB, STDLIB

def main():
    root=DIR/'characters';root.mkdir(exist_ok=True,parents=True)
    cli=ROOT/'compiler/build/install/krs/bin/krs'
    source=Path(__file__).with_name('Characters.kt').resolve()
    subprocess.run([cli,'compile',source,'-o',root/'chars'],cwd=root,check=True,timeout=120)
    subprocess.run([JAVA,'-XX:ActiveProcessorCount=2','-Xmx900m','-cp',str(LIB/'*'),
            'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-classpath',STDLIB,
            '-jvm-target','21','-d','reference.jar',source],check=True,cwd=root,timeout=120)
    def run(cmd):
        data=subprocess.check_output(cmd,cwd=root,timeout=90)
        values=data.splitlines()
        assert len(values)==65536*4
        return values
    expected=run([JAVA,'-cp','reference.jar'+os.pathsep+str(STDLIB),'CharactersKt'])
    actual=run([root/'chars'])
    for i,(ref,got) in enumerate(zip(expected,actual)):
        if got!=ref:raise AssertionError(f'U+{i//4:04X}, field {i%4}: expected {ref}, got {got}')
    print('UTF-16: 65,536 code units, 12 predicates and 3 case mappings matched')

if __name__=='__main__':main()
