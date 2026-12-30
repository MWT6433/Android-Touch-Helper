#!/usr/bin/env python3
"""Real JDK/JNI M4 state test; does not access devices or real rules."""
import argparse
import json
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

ROOT=Path(__file__).resolve().parents[1]
SOURCE=ROOT/"app/src/main/java/com/zfdang/touchhelper"
BENCH=ROOT/"scripts/benchmarks"

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--java-home",type=Path,required=True)
    p.add_argument("--library-dir",type=Path,required=True)
    p.add_argument("--output",type=Path,required=True)
    args=p.parse_args()
    names=("PackageWidgetDescription.java","RuleEvaluator.java","SkipAdRules.java",
           "RustNativeBridge.java","NativeBatchMatcher.java","NativeDecisionSession.java")
    java=args.java_home/"bin/java"
    javac=args.java_home/"bin/javac"
    with TemporaryDirectory(prefix="m4-state-host-") as tmp:
        subprocess.run([str(javac),"-encoding","UTF-8","--release","17","-d",tmp,
                        str(BENCH/"m2-stubs/android/graphics/Rect.java"),
                        *[str(SOURCE/n) for n in names],str(BENCH/"M4SessionHarness.java")],check=True)
        run=subprocess.run([str(java),"-Xcheck:jni",f"-Djava.library.path={args.library_dir.resolve()}","-cp",tmp,
                            "com.zfdang.touchhelper.M4SessionHarness"],text=True,capture_output=True,check=True)
        if run.stderr.strip() or "M4 actual JNI checks=20" not in run.stdout:
            raise RuntimeError(run.stdout+run.stderr)
    report={"scope":"real host JNI, synthetic states only","checks":20,"jni_checker":"pass","result":run.stdout.strip()}
    args.output.parent.mkdir(parents=True,exist_ok=True)
    args.output.write_text(json.dumps(report,indent=2)+"\n",encoding="utf-8")
    print(json.dumps(report,indent=2))

if __name__=="__main__":main()
