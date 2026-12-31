#!/usr/bin/env python3
"""Exercise an extracted distribution using only a preinstalled JDK and Rust toolchain."""
from pathlib import Path
import hashlib
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile

root = Path(__file__).resolve().parents[1]
archive = Path(sys.argv[1] if len(sys.argv) > 1 else root / "build/krs-sdk.tar.gz").absolute()
with tempfile.TemporaryDirectory(prefix="krs clean ") as raw:
    folder = Path(raw)
    with tarfile.open(archive) as tar:
        tar.extractall(folder, filter="data")
    home = folder / "krs"
    if (home / "LICENSE").read_bytes() != (root / "LICENSE").read_bytes():
        sys.exit("SDK license differs from the repository license")
    for line in (home / "SHA256SUMS").read_text().splitlines():
        hash, name = line.split("  ", 1)
        if hashlib.sha256((home / name).read_bytes()).hexdigest() != hash:
            sys.exit("Damaged SDK file: " + name)
    project = folder / "project"
    shutil.copytree(home / "examples/workspace", project)
    cli = home / "bin/krs"
    cargo = folder / "empty cargo"
    cargo.mkdir()
    env = dict(os.environ, CARGO_HOME=str(cargo), CARGO_NET_OFFLINE="true", CARGO_BUILD_JOBS="2")
    for key in ("KRS_STDLIB","KRS_CAPABILITY","CARGO_TARGET_DIR","KRS_CLASSPATH","KRS_COMPILER_ID"):
        env.pop(key,None)
    def run(*args):
        subprocess.run([cli, *args],env=env,cwd=folder,check=True)
    run("compile", home / "examples/stdlib", "--stdlib",home / "sdk/stdlib.json","-o",folder / "demo")
    assert subprocess.check_output([folder / "demo"], text=True).splitlines() == ["42", "40"]
    run("compile", home / "examples/verified", "-o",folder / "verified")
    assert subprocess.check_output([folder / "verified"], text=True).splitlines() == [
        "4","24","14","14","3","1","41","42","42","-1","16"
    ]
    run("compile",home/"examples/stdlib-platform","-o",folder/"platform")
    assert subprocess.check_output([folder/"platform"], text=True).splitlines()==[
        "128512","2","3","66600","true","000000ff","3000","2615433874","3","AA","b","4","4607626529066517258"
    ]
    run("compile",home/"examples/stdlib-members","-o",folder/"members")
    assert subprocess.check_output([folder/"members"],text=True).splitlines()==[
        "42","true","false","1500","ABEiM0RVZneImaq7zN3u/w==","00112233-4455-6677-8899-aabbccddeeff"
    ]
    run("cargo","build",project,"--ast","--locked","--offline","--workspace")
    assert subprocess.check_output([project / "target/debug/client"],text=True).strip() == "42"
    print("OK: manifest, SDK calls, workspace and empty Cargo cache")
