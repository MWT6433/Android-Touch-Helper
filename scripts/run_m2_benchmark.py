#!/usr/bin/env python3
"""Interleave three real M1 Java and M2 Rust synthetic matcher runs on this host.

No JNI or device. Compiles rule snapshots outside timed loops for Rust and Java keywords.
Java widgets are the unchanged V1 linear matcher, Rust widgets use the exact index.
"""
import argparse
import hashlib
import json
import math
import os
import platform
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

def run(args, cwd=ROOT):
    return subprocess.check_output(args, cwd=cwd, text=True, encoding="utf-8")

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home", default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--sdk-root", default=os.environ.get("ANDROID_HOME"))
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--runs", type=int, default=3)
    args = parser.parse_args()
    if not args.java_home or not args.sdk_root or args.runs < 1:
        parser.error("Provide Java home, Android SDK and positive run count")
    java_runs, rust_runs = [], []
    for i in range(args.runs):
        def java():
            java_runs.append(json.loads(run([sys.executable, str(ROOT / "scripts/run_matcher_baseline.py"),
                                            "--java-home", args.java_home, "--sdk-root", args.sdk_root])))
        def rust():
            rows = [json.loads(line) for line in run(["cargo", "bench", "--locked", "--offline", "--bench", "matcher"],
                                                    ROOT / "rust").splitlines() if line.startswith("{")]
            if len(rows) != 8:
                raise RuntimeError(f"Expected 8 Rust cases, got {len(rows)}")
            rust_runs.append(rows)
        if i % 2:
            rust()
            java()
        else:
            java()
            rust()
    def grouped(runs):
        out = {}
        for rows in runs:
            assert len(rows) == 8
            for row in rows:
                key = (row["kind"], row["rules"], row["nodes"], row["hits"])
                assert len(row["durations_ns"]) == row["samples"]
                out.setdefault(key, []).extend(row["durations_ns"])
        return out
    java = grouped([j["results"] for j in java_runs])
    rust = grouped(rust_runs)
    if java.keys() != rust.keys() or len(java) != 8:
        raise RuntimeError("Fixture/hit counts differ")
    def stats(values):
        values = sorted(values)
        return {f"p{p}_ms": values[math.ceil(len(values) * p / 100) - 1] / 1e6 for p in (50, 95, 99)}
    aggregate = []
    for key in java:
        j, r = stats(java[key]), stats(rust[key])
        aggregate.append(dict(kind=key[0], rules=key[1], nodes=key[2], hits=key[3], samples=len(java[key]),
                              java=j, rust=r, p50_speedup=j["p50_ms"] / r["p50_ms"],
                              p95_speedup=j["p95_ms"] / r["p95_ms"]))
    tracked = sorted((ROOT / "rust/core").rglob("*.rs"))
    hashes = {str(p.relative_to(ROOT)).replace(os.sep, "/"): hashlib.sha256(p.read_bytes()).hexdigest()
              for p in tracked}
    result = dict(scope="Windows host synthetic matcher only, excludes compilation of rule snapshots, JNI, Android IPC, UI, battery",
                  base_commit=run(["git", "rev-parse", "HEAD"]).strip(),
                  rustc=run(["rustc", "--version", "--verbose"]).strip(),
                  java=java_runs[0]["java"], os=platform.platform(), architecture=platform.machine(),
                  rust_sources_sha256=hashes, aggregate=aggregate, java_runs=java_runs, rust_runs=rust_runs)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(aggregate, indent=2))
if __name__ == "__main__":
    main()
