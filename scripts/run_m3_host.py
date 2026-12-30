#!/usr/bin/env python3
"""Actual JVM/DLL parity, failure and batch timing; no Android hardware."""
import argparse
import json
import math
import os
import platform
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

ROOT=Path(__file__).resolve().parent.parent
SOURCE=ROOT/"app/src/main/java/com/zfdang/touchhelper"
BENCH=ROOT/"scripts/benchmarks"

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--java-home",default=os.environ.get("JAVA_HOME"))
    p.add_argument("--library-dir",required=True,type=Path)
    p.add_argument("--runs",type=int,default=3)
    p.add_argument("--output",required=True,type=Path)
    args=p.parse_args()
    if not args.java_home or args.runs<1:p.error("JDK 17 and positive runs required")
    jdk=Path(args.java_home)/"bin"
    suffix=".exe" if os.name=="nt" else ""
    java,javac=[str(jdk/(n+suffix)) for n in ("java","javac")]
    java_version=subprocess.check_output([java,"-version"],stderr=subprocess.STDOUT,text=True).strip()
    if 'version "17.' not in java_version:p.error("JDK 17 required")
    lib=args.library_dir.resolve()
    with TemporaryDirectory(prefix="m3-host-") as tmp:
        subprocess.run([javac,"-encoding","UTF-8","--release","17","-d",tmp,
           str(BENCH/"m2-stubs/android/graphics/Rect.java"),
           *[str(SOURCE/name) for name in ("PackageWidgetDescription.java","RuleEvaluator.java","SkipAdRules.java","RustNativeBridge.java","NativeBatchMatcher.java")],
           str(BENCH/"M3BridgeHarness.java")],check=True)
        def run(mode,library):
            cmd=[java,"-Xms256m","-Xmx512m","-Xcheck:jni",f"-Djava.library.path={library}","-cp",tmp,
                "com.zfdang.touchhelper.M3BridgeHarness",mode]
            process=subprocess.run(cmd,text=True,encoding="utf-8",capture_output=True,check=True)
            output=process.stdout
            if "WARNING in native method" in output+process.stderr or "FATAL ERROR in native method" in output+process.stderr:
                raise RuntimeError("JVM -Xcheck:jni reported an invalid native call")
            return [json.loads(line) for line in output.splitlines() if line.startswith("{")]
        validation=run("test",lib)[0]
        missing=run("missing",Path(tmp))[0]
        raw=[run("bench",lib) for _ in range(args.runs)]
    groups={}
    for rows in raw:
        assert len(rows)==15
        for row in rows:
            key=(row["keywords"],row["widgets"],row["batch"],row["nodes"],row["hits"])
            group=groups.setdefault(key,{"java_ns":[],"jni_full_ns":[],"jni_prepacked_ns":[]})
            for name in group:
                assert len(row[name])==100
                group[name].extend(row[name])
    def stats(values):
        values=sorted(values)
        return {f"p{p}_ms": values[math.ceil(len(values)*p/100)-1]/1e6 for p in (50,95,99)}
    aggregate=[]
    for key,group in groups.items():
        result=dict(zip(("keywords","widgets","batch","nodes","hits"),key))
        result.update({name.removesuffix("_ns"):stats(values) for name,values in group.items()})
        result["samples"]=len(group["java_ns"])
        result["full_speedup"]=result["java"]["p50_ms"]/result["jni_full"]["p50_ms"]
        aggregate.append(result)
    result={"scope":"Windows JVM synthetic matching; full JNI includes encoding, array copies, invocation, reply decode; prepacked excludes encoding but validates returned indices, not Android IPC or shadow overhead",
            "java":java_version,"os":platform.platform(),"validation":validation,"missing_library":missing,
            "aggregate":aggregate,"raw":raw}
    args.output.parent.mkdir(parents=True,exist_ok=True)
    args.output.write_text(json.dumps(result,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
    print(json.dumps({"validation":validation,"missing":missing,"aggregate":aggregate},indent=2))

if __name__=="__main__":main()
