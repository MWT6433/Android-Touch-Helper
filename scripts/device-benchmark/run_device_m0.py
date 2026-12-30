#!/usr/bin/env python3
"""Controlled M0 Android fixture. Requires explicit device/temporary-accessibility approval.
Never clears logcat, reads private app screens, or replaces existing applications.
The two isolated test packages must already be installed, and disclosure accepted in M0.
"""
import argparse
import json
import re
import shlex
import statistics
import subprocess
import time
import uuid
from pathlib import Path

ORIGINAL = "com.zfdang.touchhelper/"
TEST = "com.zfdang.touchhelper.m0/"
TEST_COMPONENT = TEST + "com.zfdang.touchhelper.TouchHelperService"
FIXTURE = "com.zfdang.touchhelper.m0fixture"
FIXTURE_ACTIVITY = FIXTURE + "/.FixtureActivity"
KEY = "enabled_accessibility_services"
PATTERN = re.compile(r"trial=(\S+) scenario=(\S+) event=FINAL cause=(\S+) elapsed_ms=(-?\d+) intended=(\d+) wrong=(\d+)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", required=True)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--smoke-attempts", type=int, choices=range(1,4), default=1, help="Number of initial normal trials before positive-smoke decision; all count in the 12 trials")
    parser.add_argument("--fast-transition-only", action="store_true", help="Supplemental 50ms transition test after the full M0 run")
    parser.add_argument("--approved", action="store_true", help="I authorize temporary control of original/test AdSkip services and fixture navigation")
    args = parser.parse_args()
    if not args.approved:
        parser.error("Explicit approval is required")
    def adb(*cmd, timeout=15):
        return subprocess.check_output([args.adb, "-s", args.serial, *cmd], timeout=timeout, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace").strip()
    def current_services():
        raw = adb("shell", "settings", "get", "secure", KEY)
        return [x for x in raw.split(":") if x and x not in {"null", "None"}]
    def set_services(items):
        # Values come from Android's colon-separated component list, not user-supplied shell text.
        if not all(re.fullmatch(r"[A-Za-z0-9_.$/]+", item) for item in items):
            raise RuntimeError("Unexpected accessibility component format; refusing to write")
        if not items:
            adb("shell", "settings", "delete", "secure", KEY)
        else:
            adb("shell", "settings put secure " + KEY + " " + shlex.quote(":".join(items)))
        actual = current_services()
        if set(actual) != set(items):
            raise RuntimeError("Accessibility settings did not settle as requested")
    def is_original(component): return component.startswith(ORIGINAL)
    def is_test(component): return component.startswith(TEST)
    before = current_services()
    original = [x for x in before if is_original(x)]
    if any(is_test(x) for x in before):
        raise RuntimeError("Test service already enabled; reset test setup before starting")
    for pkg in (ORIGINAL[:-1], TEST[:-1], FIXTURE):
        if not adb("shell", "pm", "path", pkg).startswith("package:"):
            raise RuntimeError(f"Required package missing: {pkg}")
    report = {"scope":"controlled synthetic fixture; no end-to-end battery or production-app claims", "model":adb("shell","getprop","ro.product.model"),"android":adb("shell","getprop","ro.build.version.release"),"sdk":adb("shell","getprop","ro.build.version.sdk"),"other_services_before":len([x for x in before if not is_original(x)]),"original_enabled_before":bool(original),"runs":[],"restored":False}
    args.output.parent.mkdir(parents=True, exist_ok=True)
    def save(): args.output.write_text(json.dumps(report, indent=2, ensure_ascii=False)+"\n", encoding="utf-8")
    prefix=uuid.uuid4().hex[:10]
    def trial(mode, scenario, index):
        token=f"{prefix}-{mode}-{scenario}-{index}"
        adb("shell","input","keyevent","KEYCODE_HOME")
        adb("shell","am","force-stop",FIXTURE)
        time.sleep(0.25)
        launch=adb("shell","am","start","-W","-n",FIXTURE_ACTIVITY,"--es","trial",token,"--es","scenario",scenario)
        if "Error" in launch or "Exception" in launch: raise RuntimeError(f"Fixture launch failed: {token}")
        deadline=time.monotonic()+16
        row=None
        while time.monotonic()<deadline:
            pid=adb("shell","pidof",FIXTURE)
            if not re.fullmatch(r"\d+",pid):
                time.sleep(.4);continue
            logs=adb("logcat","-d","--pid",pid,"-v","brief","-s","M0Fixture:I","*:S")
            row=next((m for m in PATTERN.finditer(logs) if m[1]==token and m[2]==scenario),None)
            if row:break
            time.sleep(.45)
        if not row:
            result={"mode":mode,"scenario":scenario,"index":index,"cause":"missing_marker","elapsed_ms":None,"intended":None,"wrong":None}
        else:
            result={"mode":mode,"scenario":scenario,"index":index,"cause":row[3],"elapsed_ms":int(row[4]),"intended":int(row[5]),"wrong":int(row[6])}
        report["runs"].append(result);save();print(json.dumps(result),flush=True)
        return result
    try:
        # Do not disable or replace any other accessibility service or global accessibility state.
        set_services([x for x in before if not is_original(x)])
        time.sleep(1.2)
        for index in range(1 if args.fast_transition_only else 3):
            result=trial("off","fast_transition" if args.fast_transition_only else "normal",index)
            expected="transition" if args.fast_transition_only else "timeout"
            if result["cause"]!=expected or result["intended"]!=0 or result["wrong"]!=0:
                raise RuntimeError("OFF control invalid; potential interference or fixture failure")
        set_services([x for x in current_services() if not (is_original(x) or is_test(x))]+[TEST_COMPONENT])
        time.sleep(1.5)
        # Inspect only our isolated process/service. Never read other service logs or UI.
        service_dump=adb("shell","dumpsys","activity","services",TEST[:-1])
        test_pid=adb("shell","pidof",TEST[:-1])
        report["service_binding"]={"test_process_alive":bool(re.fullmatch(r"\d+",test_pid)),
                                   "service_record_present":"TouchHelperService" in service_dump}
        save()
        print(json.dumps({"service_binding":report["service_binding"]}),flush=True)
        if args.fast_transition_only:
            for index in range(5): trial("on","fast_transition",index)
        else:
            # Positive smoke case first; do not spend the full suite on a non-functional setup.
            first=[trial("on","normal",i) for i in range(args.smoke_attempts)]
            if not any(row["cause"]=="skip" for row in first) or any(row["wrong"]!=0 for row in first):
                raise RuntimeError("Positive smoke test failed; check service binding/disclosure")
            for scenario,count in [("normal",12),("composite",5),("sticky",2),("decoy",2),("noad",3),("transition",4)]:
                for index in range(args.smoke_attempts if scenario=="normal" else 0,count):
                    trial("on",scenario,index)
        # M4-only numeric action markers, restricted to the isolated process.
        if re.fullmatch(r"\d+",test_pid):
            native_logs=adb("logcat","-d","--pid",test_pid,"-v","brief","-s","RustActiveScan:I","*:S")
            report["native_issued"]=len(re.findall(r"issued native candidate kind=[012] mode=[01]",native_logs))
        # Read only the test process's PSS, after all fixture trials.
        adb("shell","input","keyevent","KEYCODE_HOME")
        adb("shell","am","force-stop",FIXTURE)
        time.sleep(2)
        mem=adb("shell","dumpsys","meminfo",TEST[:-1])
        match=re.search(r"TOTAL PSS:\s*(\d+)",mem)
        if not match: match=re.search(r"^\s*TOTAL\s+(\d+)",mem,re.M)
        report["idle_pss_kib"]=int(match[1]) if match else None
        good=[r["elapsed_ms"] for r in report["runs"] if r["mode"]=="on" and r["scenario"]=="normal" and r["cause"]=="skip"]
        report["normal_success"]={"n":len(good),"median_ms":statistics.median(good) if good else None,"min_ms":min(good) if good else None,"max_ms":max(good) if good else None}
        report["completed"]=True
    finally:
        try:
            # Preserve other services' current settings. Restore only the fields authorized for this test.
            live=current_services()
            others=[x for x in live if not (is_test(x) or is_original(x))]
            prior_others=[x for x in before if not (is_test(x) or is_original(x))]
            restored=before if set(others)==set(prior_others) else others+original
            set_services(restored)
            report["restored"]=not any(is_test(x) for x in current_services()) and set(original)=={x for x in current_services() if is_original(x)}
            report["other_services_unchanged"]=set(x for x in current_services() if not is_original(x))==set(x for x in before if not is_original(x))
        finally:
            save()
            print(json.dumps({"restored":report["restored"],"completed":report.get("completed",False),"runs":len(report["runs"])}),flush=True)
            # Only the synthetic fixture is force-stopped; no other app is affected.
            try: adb("shell","am","force-stop",FIXTURE)
            except Exception: pass


if __name__=="__main__": main()
