#!/usr/bin/env python3
"""M4 isolated debug device acceptance; no production apps or settings modified permanently."""
import argparse, json, re, shlex, subprocess, sys
from pathlib import Path

APP="com.zfdang.touchhelper.m0"
ORIGINAL="com.zfdang.touchhelper"
TEST=APP+".test"
FIXTURE=APP+"fixture"
KEY="enabled_accessibility_services"

def main():
    p=argparse.ArgumentParser(description=__doc__)
    for name in ("adb","serial","aapt2","app","test","fixture","output"):
        p.add_argument("--"+name,required=True)
    p.add_argument("--approved",action="store_true")
    a=p.parse_args()
    if not a.approved:p.error("Explicit current M4 device consent required")
    out=Path(a.output);out.parent.mkdir(parents=True,exist_ok=True)
    def adb(*args,timeout=60):
        return subprocess.check_output([a.adb,"-s",a.serial,*args],text=True,encoding="utf-8",errors="replace",stderr=subprocess.STDOUT,timeout=timeout).strip()
    def installed(pkg):
        r=subprocess.run([a.adb,"-s",a.serial,"shell","pm","path",pkg],text=True,encoding="utf-8",errors="replace",
                         capture_output=True,timeout=15)
        if r.returncode not in (0,1) or r.stderr.strip():raise RuntimeError("Package query failed")
        return r.stdout.startswith("package:")
    def services():return adb("shell","settings","get","secure",KEY)
    def items(raw):return [x for x in raw.split(":") if x not in ("","null","None")]
    def restore(raw):
        xs=items(raw)
        if not all(re.fullmatch(r"[A-Za-z0-9_.$/]+",x) for x in xs):raise RuntimeError("Unexpected accessibility component")
        if xs:adb("shell","settings put secure "+KEY+" "+shlex.quote(":".join(xs)))
        else:adb("shell","settings","delete","secure",KEY)
    for path,pkg in [(a.app,APP),(a.test,TEST),(a.fixture,FIXTURE)]:
        data=subprocess.check_output([a.aapt2,"dump","badging",path],text=True,encoding="utf-8",errors="replace")
        if f"package: name='{pkg}'" not in data:raise RuntimeError("APK package ID mismatch")
        if installed(pkg):raise RuntimeError("Refusing preexisting isolated package: "+pkg)
    if not installed(ORIGINAL):raise RuntimeError("Original app absent")
    before=services()
    if any(x.startswith(APP+"/") for x in items(before)):raise RuntimeError("Test service already present")
    report={"scope":"isolated synthetic debug test; no whole-app performance claim",
            "instrumentation":False,"native_issued":0,"restored":False,"removed":False}
    attempted=[]
    def save():out.write_text(json.dumps(report,indent=2)+"\n",encoding="utf-8")
    try:
        for path,pkg in [(a.app,APP),(a.test,TEST),(a.fixture,FIXTURE)]:
            attempted.append(pkg)
            if "Success" not in adb("install",path):raise RuntimeError("Install failed: "+pkg)
        result=adb("shell","am","instrument","-w","-e","class","com.zfdang.touchhelper.M4DeviceSessionTest",
                   TEST+"/androidx.test.runner.AndroidJUnitRunner",timeout=120)
        report["instrumentation"]="OK (2 tests)" in result;save()
        if not report["instrumentation"]:print(result,flush=True)
        if not report["instrumentation"]:raise RuntimeError("M4 native device test failed")
        runner=Path(__file__).resolve().parent/"device-benchmark/run_device_m0.py"
        for name,fast in [("fixture",False),("fast_transition",True)]:
            dest=out.with_name(out.stem+"-"+name+".json")
            cmd=[sys.executable,str(runner),"--adb",a.adb,"--serial",a.serial,"--output",str(dest),
                 "--smoke-attempts","3","--approved"]
            if fast:cmd.append("--fast-transition-only")
            subprocess.run(cmd,check=True)
            data=json.loads(dest.read_text(encoding="utf-8"))
            report[name]=data.get("completed",False) and data.get("restored",False)
            report[name+"_wrong"]=sum(x.get("wrong") or 0 for x in data["runs"])
            report["native_issued"]=max(report["native_issued"],data.get("native_issued",0))
            save()
            if report[name+"_wrong"] or not report[name]:raise RuntimeError("Fixture safety/cleanup failed")
        if report["native_issued"]<=0:raise RuntimeError("No Rust action marker; cannot prove active routing")
    finally:
        try:
            live=services()
            if set(items(live))!=set(items(before)):
                # Preserve unrelated service changes; restore only the authorized original/test IDs.
                others=[x for x in items(live) if not x.startswith((APP+"/",ORIGINAL+"/"))]
                original=[x for x in items(before) if x.startswith(ORIGINAL+"/")]
                restore(before if set(others)=={x for x in items(before) if not x.startswith(ORIGINAL+"/")} else ":".join(others+original))
            report["restored"]=set(items(services()))==set(items(before))
        finally:
            # Attempt every cleanup even if one uninstall fails.
            errors=[]
            for pkg in reversed(attempted):
                try:
                    if installed(pkg):adb("uninstall",pkg)
                except Exception:errors.append(pkg)
            report["removed"]=not errors and all(not installed(pkg) for pkg in (APP,TEST,FIXTURE)) and installed(ORIGINAL)
            save();print(json.dumps(report,indent=2))
            if not report["restored"] or not report["removed"]:raise RuntimeError("Restoration incomplete")

if __name__=="__main__":main()
