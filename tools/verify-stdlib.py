#!/usr/bin/env python3
"""Rebuild the declaration audit using a preinstalled krs distribution, offline."""
import argparse
import os
from pathlib import Path
import subprocess
import sys

root = Path(__file__).resolve().parents[1]
env = os.environ.copy()
jdk = Path(env["JAVA_HOME"])
dist = root / "compiler/build/install/krs"
lib = dist / "lib"
build = root / "build/stdlib"
scripts = root / "tools/stdlib"

def run(*cmd):
    subprocess.run(cmd, cwd=root, env=env, check=True)

def tool(name,*args):
    run(sys.executable,"-u",scripts / (name + ".py"),*args)

def krs(action,src,staging=False):
    cp=[str(lib / "*")]
    if staging:cp.insert(0,str(build / "staging"))
    run(jdk / "bin/java", "-Xmx1550m", "-Xss3m", "-cp", os.pathsep.join(cp),
        "dev.evilkt.krs.cli.MainKt","stdlib",action,src,"-o",build)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--publish",action="store_true",help="write the verified registry and the declaration, platform, type and execution reports")
    p.add_argument("--members",action="store_true",help="also verify the direct members of the 291 common types")
    args=p.parse_args()
    for k in ("KRS_STDLIB","KRS_CAPABILITY","KRS_OPTS"):env.pop(k,None)
    if not (dist / "bin/krs").is_file():sys.exit("Run ./gradlew :compiler:installDist first")
    build.mkdir(exist_ok=True,parents=True)
    krs("probe",root / "stdlib/upstream/kotlin-stdlib-2.5.0-common-sources.jar")
    tool("check")
    tool("types_check","make")
    krs("types",build / "typejobs.jsonl")
    tool("types_check","check")
    tool("platform_check")
    with (build / "unicode.tsv").open("w") as tables:
        subprocess.run([jdk / "bin/java",scripts / "UnicodeData.java"],cwd=root,env=env,check=True,stdout=tables)
    tool("oracle")
    tool("native","kotlin","rust")
    tool("publish","stage")
    krs("verify",build / "consumers.jsonl",staging=True)
    tool("publish","target")
    tool("intrinsics")
    tool("programs","--stage")
    tool("signatures")
    tool("report",*([] if args.publish else ["--check"]))
    if not args.publish:tool("characters")
    if args.members:
        run(sys.executable,"-u",root/"tools/members/verify.py","--publish" if args.publish else "--check")

if __name__=="__main__":main()
