#!/usr/bin/env python3
"""Compile and measure the real Java matcher on synthetic, reproducible data.

Usage: python scripts/run_matcher_baseline.py --java-home <JDK17> --sdk-root <SDK>.
No device, app screen, network access, or Android runtime. Results are host-only.
"""
import argparse
import hashlib
import json
import os
import platform
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / "app/src/main/java/com/zfdang/touchhelper"
SOURCES = (SOURCE / "SkipAdRules.java", SOURCE / "PackageWidgetDescription.java", SOURCE / "RuleEvaluator.java", SOURCE / "JavaRuleEvaluator.java")
HARNESS = ROOT / "scripts/benchmarks/MatcherBaseline.java"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home", default=os.environ.get("JAVA_HOME"))
    parser.add_argument("--sdk-root", default=os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT"))
    parser.add_argument("--output", type=Path, help="Optional JSON report path (prefer scripts/output/)")
    args = parser.parse_args()
    if not args.java_home or not args.sdk_root:
        parser.error("Provide --java-home and --sdk-root or equivalent environment variables")
    suffix = ".exe" if os.name == "nt" else ""
    java = Path(args.java_home) / "bin" / ("java" + suffix)
    javac = Path(args.java_home) / "bin" / ("javac" + suffix)
    android = Path(args.sdk_root) / "platforms" / "android-36" / "android.jar"
    for item in (java, javac, android, *SOURCES, HARNESS):
        if not item.is_file():
            parser.error(f"Required file not found: {item}")
    version_run = subprocess.run([str(java), "-version"], capture_output=True, text=True, encoding="utf-8", errors="replace", check=True)
    version = (version_run.stderr or version_run.stdout).strip()
    with TemporaryDirectory(prefix="touchhelper-matcher-") as out:
        subprocess.run([str(javac), "-encoding", "UTF-8", "--release", "17", "-cp", str(android), "-d", out,
                        *map(str, SOURCES), str(HARNESS)], cwd=ROOT, check=True)
        classpath = os.pathsep.join([out, str(android)])
        output = subprocess.check_output([str(java), "-Xms256m", "-Xmx512m", "-cp", classpath,
                                          "com.zfdang.touchhelper.MatcherBaseline"], cwd=ROOT, text=True, encoding="utf-8")
    rows = [json.loads(line) for line in output.splitlines() if line.strip()]
    assert len(rows) == 8, f"Expected 8 scenarios, received {len(rows)}"
    report = {"scope": "synthetic host matcher only; not Android latency, memory or battery",
              "commit": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
              "sources_sha256": {str(path.relative_to(ROOT)).replace(os.sep, "/"): hashlib.sha256(path.read_bytes()).hexdigest() for path in (*SOURCES, HARNESS)},
              "java": version, "os": platform.system(), "architecture": platform.machine(),
              "jvm_flags": ["-Xms256m", "-Xmx512m"], "results": rows}
    rendered = json.dumps(report, indent=2, ensure_ascii=False) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(rendered, encoding="utf-8")
    print(rendered, end="")


if __name__ == "__main__":
    main()
