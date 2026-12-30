#!/usr/bin/env python3
"""Authorized isolated M3 JNI instrumentation only. No screen/service changes.

Refuses existing lab IDs, verifies identities, and uninstalls only the two temporary packages
created by this invocation. No accessibility writes, no app UI, no logcat reads.
"""
import argparse
import json
import re
import subprocess
from pathlib import Path

LAB="com.zfdang.touchhelper.m3lab"
TEST=LAB+".test"
ORIGINAL="com.zfdang.touchhelper"
RUNNER=TEST+"/androidx.test.runner.AndroidJUnitRunner"

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--adb",required=True)
    p.add_argument("--serial",required=True)
    p.add_argument("--aapt2",required=True)
    p.add_argument("--app",required=True,type=Path)
    p.add_argument("--test",required=True,type=Path)
    p.add_argument("--output",required=True,type=Path)
    p.add_argument("--approved",action="store_true")
    args=p.parse_args()
    if not args.approved:p.error("Explicit approval for isolated test packages is required")
    def cmd(*items, timeout=60):
        return subprocess.run([args.adb,"-s",args.serial,*items],capture_output=True,text=True,encoding="utf-8",errors="replace",timeout=timeout)
    def require(*items, timeout=60):
        r=cmd(*items,timeout=timeout)
        if r.returncode:raise RuntimeError(f"ADB command failed: {items[0]}: {r.stdout} {r.stderr}")
        return r.stdout.strip()
    def present(package):
        r=cmd("shell","pm","path",package)
        if r.returncode==0 and r.stdout.startswith("package:"):return True
        # A disconnected device is not proof that a package has been removed.
        if require("get-state")!="device":raise RuntimeError("Device unavailable during package check")
        if not r.stdout.strip() and not r.stderr.strip():return False
        raise RuntimeError("Unexpected package check response")
    def verify(apk,expected):
        badging=subprocess.check_output([args.aapt2,"dump","badging",str(apk.resolve())],text=True,encoding="utf-8",errors="replace")
        if not re.search(r"^package: name='"+re.escape(expected)+r"'",badging,re.M):
            raise RuntimeError("Refusing unexpected APK package")
        return badging
    verify(args.app,LAB);test_badging=verify(args.test,TEST)
    # Runner will additionally be verified after install against exact target.
    if LAB not in test_badging:raise RuntimeError("Test APK target identity missing")
    if require("get-state")!="device":raise RuntimeError("Device is not authorized")
    if present(LAB) or present(TEST):raise RuntimeError("Lab package already exists; refusing to overwrite")
    original_before=present(ORIGINAL)
    before_services=require("shell","settings","get","secure","enabled_accessibility_services")
    report={"scope":"isolated Android instrumented JNI synthetic test; no accessibility or UI action",
            "sdk":require("shell","getprop","ro.build.version.sdk"),"abi":require("shell","getprop","ro.product.cpu.abi"),
            "original_present_before":original_before,"tests":None,"cleanup":None}
    attempted=[]
    args.output.parent.mkdir(parents=True,exist_ok=True)
    try:
        for package,apk in [(LAB,args.app),(TEST,args.test)]:
            attempted.append(package)
            out=require("install","-t",str(apk.resolve()),timeout=120)
            if "Success" not in out or not present(package):raise RuntimeError("Isolated installation failed")
        registrations=require("shell","pm","list","instrumentation",LAB)
        if RUNNER not in registrations or f"(target={LAB})" not in registrations:
            raise RuntimeError("Instrumentation target mismatch")
        run=cmd("shell","am","instrument","-w","-r","-e","class","com.zfdang.touchhelper.M3DeviceBridgeTest",RUNNER,timeout=180)
        output=run.stdout+"\n"+run.stderr
        metrics={}
        for key in ("m3_parity","m3_lifecycle","m3_timing"):
            rows=re.findall(r"^INSTRUMENTATION_STATUS: "+key+r"=(\{[^\r\n]*\})",output,re.M)
            metrics[key]=[json.loads(row) for row in rows]
        passed=run.returncode==0 and bool(re.search(r"OK \(3 tests\)",output)) and "FAILURES!!!" not in output
        report["tests"]={"pass":passed,"metrics":metrics,"instrumentation_output":output.strip()}
        if not passed or len(metrics["m3_parity"])!=1 or len(metrics["m3_lifecycle"])!=1 or len(metrics["m3_timing"])!=6:
            raise RuntimeError("Instrumentation not fully successful; see report")
    finally:
        # Only the identities that were verified absent before and attempted here.
        cleanup={}
        for package in reversed(attempted):
            try:
                if present(package):require("uninstall",package,timeout=120)
                cleanup[package]=not present(package)
            except Exception:cleanup[package]=False
        try:original_unchanged=present(ORIGINAL)==original_before
        except Exception:original_unchanged=False
        try:services_unchanged=require("shell","settings","get","secure","enabled_accessibility_services")==before_services
        except Exception:services_unchanged=False
        report["cleanup"]={"packages_removed":cleanup,
            "original_present_unchanged":original_unchanged,"accessibility_services_unchanged":services_unchanged}
        args.output.write_text(json.dumps(report,ensure_ascii=False,indent=2)+"\n",encoding="utf-8")
        print(json.dumps({k:v for k,v in report.items() if k!="tests"},ensure_ascii=False))
        if report["tests"]:
            print(json.dumps({"pass":report["tests"]["pass"],"metrics":report["tests"]["metrics"]},ensure_ascii=False))
        if not all(cleanup.values()) or not report["cleanup"]["original_present_unchanged"] or not report["cleanup"]["accessibility_services_unchanged"]:
            raise RuntimeError("Cleanup or unchanged-state verification failed")
if __name__=="__main__":main()
