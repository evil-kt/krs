#!/usr/bin/env python3
"""M7-M12 integration checks. Build the distribution before running this script."""
import io
import json
import os
from pathlib import Path
import subprocess
import time
import tempfile
import shutil
from urllib.parse import unquote,urlparse

ROOT = Path(__file__).resolve().parents[1]
KRS = ROOT / "compiler/build/install/krs/bin/krs"
HYBRID = ROOT / "examples/hybrid"
WORKSPACE = ROOT / "examples/workspace"
RESULTS = ROOT / "build/krs/interop"
RESULTS.mkdir(exist_ok=True, parents=True)
env = dict(os.environ, CARGO_BUILD_JOBS="2")
flags = ["--locked"] + (["--offline"] if os.getenv("CARGO_NET_OFFLINE") == "true" else [])
metrics = []

def run(label, *args, expect=None):
    start = time.monotonic()
    p = subprocess.run([KRS, *args], cwd=ROOT, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=300)
    (RESULTS / (label+".log")).write_text(p.stdout)
    metrics.append((label,round((time.monotonic()-start)*1000),p.returncode))
    if (expect is None and p.returncode != 0) or (expect is not None and (p.returncode==0 or expect not in p.stdout)):
        raise RuntimeError(label+" failed\n"+p.stdout[-2400:])
    print(label,"ok",flush=True)
    return p.stdout

def check_lsp():
    pointer = HYBRID / "target/krs/hybrid/ast/test/current.json"
    editor = json.loads(Path(json.loads(pointer.read_text())["editor"]).read_text())
    packets=[]
    def send(method, id, **params):
        data=json.dumps(dict(jsonrpc="2.0",id=id,method=method,params=params)).encode()
        packets.append(f"Content-Length: {len(data)}\r\n\r\n".encode()+data)
    def at(declaration, last=False):
        s=[i for i in editor["links"] if i["declaration"]==declaration][-1 if last else 0]["use"]
        return dict(textDocument={"uri":Path(s["path"]).as_uri()},position={"line":s["line"]-1,"character":s["column"]-1})
    send("initialize",1)
    for i,d in enumerate(("kotlin::applyFee","stdlib::maxOf","kotlin::total","kotlin::total","crate::Adjustment::delta")):
        send("textDocument/definition",i+2,**at(d,i==3))
    send("textDocument/references",7,**at("kotlin::applyFee"),context={"includeDeclaration":True})
    send("textDocument/rename",8,**at("kotlin::applyFee"),newName="chargePrice")
    send("textDocument/rename",9,**at("stdlib::maxOf"),newName="minOf")
    send("textDocument/completion",10,**at("stdlib::maxOf"))
    send("textDocument/hover",11,**at("crate::Adjustment::delta"))
    send("shutdown",12)
    send("exit",13)
    result=subprocess.run([KRS,"lsp","--index",pointer],input=b"".join(packets),stdout=subprocess.PIPE,cwd=ROOT,check=True,timeout=60)
    stream=io.BytesIO(result.stdout)
    replies={}
    while line:=stream.readline():
        size=int(line.split(b":")[1])
        assert stream.readline()==b"\r\n"
        response=json.loads(stream.read(size))
        replies[response["id"]]=response["result"]
    for i,name in enumerate(("Price.kt","Numbers.kt","Left.kt","Right.kt","main.rs")):
        assert Path(unquote(urlparse(replies[i+2]["uri"]).path)).name==name, replies[i+2]
    assert len(replies[7])==4
    assert sum(map(len,replies[8]["changes"].values()))==4
    assert replies[9] is None
    assert any(i["label"]=="maxOf" for i in replies[10])
    assert "Adjustment" in replies[11]["contents"]["value"]
    (RESULTS/"lsp.json").write_text(json.dumps(replies,indent=2))
    print("LSP ok",flush=True)

def verify():
    assert "7 passed" in run("hybrid","cargo","test",HYBRID,"--ast",*flags)
    check_lsp()
    assert "7 passed" in run("bonus","cargo","test",HYBRID,"--ast","--features","bonus",*flags)
    for action in ("build","test","clippy","doc"):
        run(action,"cargo",action,WORKSPACE,"--workspace","--ast",*flags)
    binary=WORKSPACE/"target/debug/client"
    assert subprocess.check_output([binary],text=True).strip()=="42"
    assert (WORKSPACE/"target/krs/tools/doc/doc/prices/index.html").is_file()
    with tempfile.TemporaryDirectory(prefix="krs negative ") as folder:
        project=Path(folder)/"hybrid"
        shutil.copytree(HYBRID,project,ignore=shutil.ignore_patterns("target"))
        (project/"src/Hidden.kt").write_text("import rust.scoring.hidden\nfun incorrect() = hidden(42)\n")
        run("privacy","cargo","check",project,"--ast",*flags,expect="private")
        (project/"src/Hidden.kt").write_text("class Left(val r: Right)\nclass Right(val l: Left)\n")
        run("cycle","cargo","check",project,"--ast",*flags,expect="Left -> Right -> Left")
    (RESULTS/"metrics.tsv").write_text("command\twall_ms\texit\n"+"".join(f"{label}\t{ms}\t{rc}\n" for label,ms,rc in metrics))
    print("client bytes",binary.stat().st_size)

if __name__=="__main__": verify()
