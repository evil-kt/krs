#!/usr/bin/env python3
"""Collect the most recent completed local runs into one reviewable Markdown report."""
import csv
import hashlib
import re
import xml.etree.ElementTree as ET
from pathlib import Path

base = Path(__file__).resolve().parents[1]
logs = base / "build/krs/interop"
def table(file):
    with file.open() as data:
        return list(csv.DictReader(data, delimiter="\t"))
def log(file):
    return (logs/file).read_text()
def require(test, reason):
    if not test:
        raise SystemExit(reason)

testlog = log("full-check.log")
require("BUILD SUCCESSFUL" in testlog, "Full check missing or not successful")
if (logs/"compiler-final.log").exists():
    compiler = log("compiler-final.log")
    require("BUILD SUCCESSFUL" in compiler,"Compiler verification still pending or not successful")
    testlog += "\n" + compiler
require("OK: manifest" in log("verify-release.log"), "Offline SDK verification missing")
archive = base / "build/krs-sdk.tar.gz"
checksum = hashlib.sha256(archive.read_bytes()).hexdigest()
require(checksum == (base/"build/krs-sdk.tar.gz.sha256").read_text().split()[0], "Checksum mismatch")
rows = ["# krs 混编和标准库验收", "", "## 本机回归", "",
        "| 用例组 | 通过 | 失败 | 跳过 |", "|---|---:|---:|---:|"]
count = 0
for name,folder in [("编译器","compiler/build/test-results/test"),
                    ("双会话驱动","compiler/build/test-results/astTest"),
                    ("差分实验","experiments/build/test-results/test")]:
    suites = [ET.parse(p).getroot() for p in (base/folder).glob("TEST-*.xml")]
    n,failed,errors,skip = [sum(int(s.get(k)) for s in suites) for k in ("tests","failures","errors","skipped")]
    require(n>0 and failed+errors+skip==0,folder)
    count += n
    rows.append(f"| {name} | {n} | {failed+errors} | {skip} |")
require(count == len(set(line for line in testlog.splitlines() if line.endswith(" PASSED"))),
        "Report and Gradle run differ")
for name,file in [("混编默认配置","hybrid.log"),("混编 bonus","bonus.log")]:
    matches = re.findall(r"test result: ok\. (\d+) passed; 0 failed",log(file))
    require(matches and sum(map(int,matches))>0,file)
    rows.append(f"| {name} | {sum(map(int,matches))} | 0 | 0 |")
rows += ["", "## 目标端实际运行的 Kotlin 标准库重载", "",
         "| 签名 | 返回类型 | 对照 |", "|---|---|---|"]
for item in table(base/"compiler/build/reports/krs/stdlib.tsv"):
    rows.append(f"| `{item['signature']}` | {item['result']} | {item['checks']} |")
rows += ["","公共目录与后端内建单独统计，表中仅列有 Kotlin 实现体并通过逐项对照的重载。","",
         "## 图、共享句柄和协程","",
         "| 目标 | 编译毫秒 | 进程峰值 RSS 字节 | 节点 | 显式复制 | 调度变体 | 输出行数 |",
         "|---|---:|---:|---:|---:|---:|---:|"]
for item in table(base/"experiments/build/results/krs/lifetimes/stress/metrics.tsv"):
    rows.append("| " + " | ".join(item[k] for k in ("target","compile_ms","peak_rss_bytes","nodes","explicit_duplicate_calls","cases","lines")) + " |")
rows += ["","RSS 包含进程启动开销，JVM 数值包含虚拟机。各列是单次观察值，不用作性能承诺。","",
         "## 构建与拒绝用例","","| 操作 | 墙钟毫秒 | 退出码 |","|---|---:|---:|"]
for item in table(logs/"metrics.tsv"):
    negative=item["command"] in ("privacy","cycle")
    require((int(item["exit"]) != 0) == negative,item["command"])
    rows.append("| " + " | ".join(item.values()) + " |")
client=(base/"examples/workspace/target/debug/client").stat().st_size
rows += ["","privacy 和 cycle 预期编译失败。耗时包含工具启动和 Cargo 缓存影响。","",
         f"工作区 client 为 {client:,} 字节。SDK 为 {archive.stat().st_size:,} 字节，通过空 Cargo 缓存的离线构建。",
         "",f"SDK SHA-256 为 `{checksum}`。",""]
(logs/"summary.md").write_text("\n".join(rows))
print(logs/"summary.md")
