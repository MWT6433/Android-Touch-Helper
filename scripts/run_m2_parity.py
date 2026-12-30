#!/usr/bin/env python3
"""Generate cases from the real M1 Java rules and compare the independent Rust matcher.

Use JDK 17, Cargo and Python 3. No Android SDK, JNI, or device required.
"""
import argparse
import os
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
JAVA = ROOT / "app/src/main/java/com/zfdang/touchhelper"
BENCH = ROOT / "scripts/benchmarks"

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--java-home", default=os.environ.get("JAVA_HOME"))
    p.add_argument("--regenerate-fold", action="store_true")
    args = p.parse_args()
    if not args.java_home:
        p.error("--java-home must point to JDK 17")
    tool = Path(args.java_home) / "bin"
    java, javac = (tool / (name + (".exe" if os.name == "nt" else "")) for name in ("java", "javac"))
    version = subprocess.check_output([str(java), "-version"], stderr=subprocess.STDOUT, text=True)
    if 'version "17.' not in version:
        p.error("Use JDK 17, the host parity reference")
    with tempfile.TemporaryDirectory(prefix="m2-oracle-") as tmp:
        subprocess.run([str(javac), "-encoding", "UTF-8", "--release", "17", "-d", tmp,
                        str(BENCH / "m2-stubs/android/graphics/Rect.java"),
                        *[str(JAVA / n) for n in ("SkipAdRules.java", "RuleEvaluator.java", "PackageWidgetDescription.java")],
                        str(BENCH / "M2Oracle.java")], check=True)
        command = [str(java), "-cp", tmp, "com.zfdang.touchhelper.M2Oracle"]
        fold = subprocess.check_output(command + ["fold"], text=True, encoding="utf-8")
        target = ROOT / "rust/core/src/java_fold.rs"
        if args.regenerate_fold:
            target.write_text(fold, encoding="utf-8", newline="\n")
        elif target.read_text(encoding="utf-8") != fold:
            raise SystemExit("JDK case fold table does not match committed source")
        fixtures = Path(tmp) / "cases.tsv"
        with fixtures.open("wb") as f:
            subprocess.run(command, stdout=f, check=True)
        subprocess.run(["cargo", "run", "--locked", "--release", "--example", "parity", "--", str(fixtures)],
                       cwd=ROOT / "rust", check=True)

if __name__ == "__main__":
    main()
