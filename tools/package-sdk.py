#!/usr/bin/env python3
"""Assemble a reproducible SDK from the Gradle distribution, without network access."""
from pathlib import Path
import hashlib
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import zipfile

root = Path(__file__).resolve().parents[1]
dest = Path(sys.argv[1] if len(sys.argv) > 1 else root / "build/krs-sdk.tar.gz").absolute()
dist = root / "compiler/build/distributions/krs.zip"
if not dist.is_file():
    sys.exit("Run ./gradlew :compiler:distZip first")
dest.parent.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(dir=dest.parent) as temp:
    stage = Path(temp) / "krs"
    with zipfile.ZipFile(dist) as z:
        z.extractall(temp)
    cli = stage / "bin/krs"
    cli.chmod(0o755)
    rust = stage / "rustc"
    env = dict(os.environ)
    for key in ("KRS_STDLIB", "KRS_CAPABILITY", "RUSTUP_TOOLCHAIN"):
        env.pop(key, None)
    subprocess.run([cli, "stdlib", root / "stdlib", "-o", stage / "sdk/stdlib.json"], check=True, env=env)
    vendor = stage / "vendor"
    subprocess.run(["cargo","vendor","--locked","--offline","--versioned-dirs",vendor],
                   cwd=rust,env=env,check=True,stdout=subprocess.DEVNULL)
    config = rust / ".cargo"
    config.mkdir(exist_ok=True)
    (config/"config.toml").write_text('[source.crates-io]\nreplace-with = "bundled"\n[source.bundled]\ndirectory = "../vendor"\n')
    shutil.copytree(root / "stdlib",stage / "sdk/src", dirs_exist_ok=True)
    for name in ("stdlib", "verified", "stdlib-platform", "stdlib-members", "collections", "platform", "workspace", "transparent"):
        shutil.copytree(root / "examples" / name,stage / "examples" / name,
                        ignore=shutil.ignore_patterns("target", "build", ".DS_Store"))
    shutil.copytree(root / "docs", stage / "docs")
    shutil.copyfile(root / "TODO.md",stage / "TODO.md")
    (stage / "README.md").write_text("""# krs SDK

使用 JDK 21 和 Rust 2024。双会话模式需要已安装的 nightly-2026-12-26、rustc-dev 和 llvm-tools。
在解包后的 krs 目录中运行以下命令。编译器、索引、库实现、示例和驱动依赖都包含在归档中。

```sh
shasum -a 256 -c SHA256SUMS
bin/krs check examples/stdlib
bin/krs compile examples/collections -o build/demo
./build/demo
bin/krs compile examples/verified -o build/verified
./build/verified
bin/krs compile examples/stdlib-platform -o build/platform
./build/platform
bin/krs compile examples/stdlib-members -o build/members
./build/members
bin/krs cargo build examples/workspace --workspace --ast --locked --offline
examples/workspace/target/debug/client
```

SDK 源码位于 sdk/src，预构建索引为 sdk/stdlib.json。支持范围见 docs/m7-m12.md。
逐项验证结果位于 docs/stdlib-2.5.0，内置实现见 sdk/src/verified/entries.jsonl。
开发文档中的 Gradle 任务、测试与源码链接以完整的 krs 开发仓库为准。
""")
    def paths():
        return sorted(p for p in stage.rglob("*") if p.is_file())
    with (stage / "SHA256SUMS").open("w") as checks:
        for p in paths():
            if p.name != "SHA256SUMS":
                print(hashlib.sha256(p.read_bytes()).hexdigest(), " " + str(p.relative_to(stage)), file=checks)
    tmp = Path(temp) / "dist"
    import gzip
    with tmp.open('wb') as data, gzip.GzipFile(filename="",fileobj=data,mode="wb",mtime=0,compresslevel=2) as buf:
        with tarfile.open(fileobj=buf, mode="w") as tar:
            for p in paths():
                info = tar.gettarinfo(str(p), str(p.relative_to(temp)))
                info.uid = info.gid = info.mtime = 0
                info.uname = info.gname = ""
                info.mode = 0o755 if p == cli else 0o644
                with p.open("rb") as f: tar.addfile(info, f)
    tmp.replace(dest)
print(hashlib.sha256(dest.read_bytes()).hexdigest(),dest)
