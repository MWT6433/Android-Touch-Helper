#!/usr/bin/env python3
"""Balanced isolated A/B/C Android release benchmark. Requires current user consent."""
import argparse, hashlib, json, random, re, shlex, statistics, subprocess, time, uuid
from pathlib import Path
import m61_soak as soak

ORIGINAL="com.zfdang.touchhelper"
APP=ORIGINAL+".m0"
COMPONENT=APP+"/com.zfdang.touchhelper.TouchHelperService"
FIXTURE=APP+"fixture"
FIXTURE_ACTIVITY=FIXTURE+"/.FixtureActivity"
KEY="enabled_accessibility_services"
NAMES={"A":"A-original.apk","B":"B-guarded-java.apk","C":"C-active-rust.apk"}
ORDERS=("ABC","BCA","CAB")
FINAL=re.compile(r"trial=(\S+) scenario=(\S+) event=FINAL cause=(\S+) elapsed_ms=(-?\d+) intended=(\d+) wrong=(\d+) created_ms=(\d+) shown_ms=(\d+) final_ms=(\d+)(?: target_ms=(-?\d+))?")
ACTION=re.compile(r"action route=(java|rust|fallback) at=(\d+) us=(\d+) gesture=([01])")
SCAN=re.compile(r"scan route=(java|rust|fallback) at=(\d+) start=(\d+) us=(\d+) nodes=(\d+) batches=(\d+) jni_us=(\d+) status=(\w+)(?: child_reads=(-?\d+))?")
CONTENT=re.compile(r"content kind=(source|direct|merged|trailing|refresh_miss) at=(\d+)")
PREP=re.compile(r"prepare route=rust at=(\d+) us=(\d+) ok=([01])(?: reason=(\w+))?")

def parse_metrics(logs,created,final):
    actions=[];scans=[];prepare=[];content=[]
    for m in ACTION.finditer(logs):
        at=int(m[2])
        if created<=at<=final:
            actions.append({"route":m[1],"at_ms":at,"us":int(m[3]),"gesture":int(m[4])})
    for m in SCAN.finditer(logs):
        if created<=int(m[3])<=final:
            scans.append({"route":m[1],"at_ms":int(m[2]),"start_ms":int(m[3]),"us":int(m[4]),
                          "nodes":int(m[5]),"batches":int(m[6]),"jni_us":int(m[7]),"status":m[8],"child_reads":int(m[9]) if m[9] is not None else None})
    for m in PREP.finditer(logs):
        if created<=int(m[1])<=final:
            prepare.append({"at_ms":int(m[1]),"us":int(m[2]),"ok":int(m[3]),"reason":m[4] or "unrecorded"})
    for m in CONTENT.finditer(logs):
        at=int(m[2])
        if created<=at<=final:content.append({"kind":m[1],"at_ms":at})
    return {"actions":actions,"scans":scans,"prepare":prepare,"content":content}

def stats(xs):
    return {"n":len(xs),"median":statistics.median(xs) if xs else None,
            "min":min(xs) if xs else None,"max":max(xs) if xs else None}

def summarize(runs,names=None,instrumented=None):
    names=names or NAMES
    instrumented=set(instrumented or ("B","C"))
    out={}
    positives_scenarios=("normal","crowded","composite","burst")
    for group in names:
        rr=[r for r in runs if r["backend"]==group]
        positives=[r for r in rr if r["scenario"] in positives_scenarios]
        route={k:sum(a["route"]==k for r in rr for a in r.get("metrics",{}).get("actions",[]))
               for k in ("rust","java","fallback")}
        out[group]={"trials":len(rr),"wrong":sum(r.get("wrong") or 0 for r in rr),
                    "missing":sum(r["cause"]=="missing_marker" for r in rr),
                    "positive_success":sum(r["cause"]=="skip" for r in positives),"positive_total":len(positives),
                    "issued_route_markers":route,"successful_positive_without_route_marker":
                    sum(r["cause"]=="skip" and not r.get("metrics",{}).get("actions") for r in positives) if group in instrumented else None,
                    "first_normal_ms":stats([r["elapsed_ms"] for r in rr if r["cold_service"] and r["cause"]=="skip"])}
        out[group]["scenarios"]={}
        for sc in ("normal","crowded","composite","fast_transition","noad","burst","burst_noad","decoy","disabled","sticky"):
            trials=[r for r in rr if r["scenario"]==sc]
            out[group]["scenarios"][sc]={"total":len(trials),"skip":sum(r["cause"]=="skip" for r in trials),
               "successful_ms":stats([r["elapsed_ms"] for r in trials if r["cause"]=="skip"]),
               "target_ms":stats([r["target_latency_ms"] for r in trials if r.get("target_latency_ms") is not None]),
               "scans":sum(len(r.get("metrics",{}).get("scans",[])) for r in trials),
               "content_events":{k:sum(m["kind"]==k for r in trials for m in r.get("metrics",{}).get("content",[]))
                                 for k in ("source","direct","merged","trailing","refresh_miss")}}
        out[group]["content_events"]={k:sum(m["kind"]==k for r in rr for m in r.get("metrics",{}).get("content",[]))
                                      for k in ("source","direct","merged","trailing","refresh_miss")}
        out[group]["burst_target_latency_ms"]=stats([r["target_latency_ms"] for r in rr if r["scenario"]=="burst" and r.get("target_latency_ms") is not None])
        out[group]["scan_us"]={k:stats([s["us"] for r in rr for s in r.get("metrics",{}).get("scans",[]) if s["route"]==k])
                               for k in ("java","rust","fallback")}
    return out

def main():
    p=argparse.ArgumentParser(description=__doc__)
    for name in ("adb","serial","aapt2","apk-dir","output"):p.add_argument("--"+name,required=True)
    p.add_argument("--approved",action="store_true")
    p.add_argument("--corrected",action="store_true",help="Use C-active-rust-fixed.apk, balanced short confirmation")
    p.add_argument("--m51",action="store_true",help="Paired Java/Rust before-after release short benchmark")

    p.add_argument("--m63",action="store_true",help="Formal guarded Java policy fixture acceptance")
    p.add_argument("--m62",action="store_true",help="Paired Java off/on event burst test")
    p.add_argument("--soak",action="store_true",help="M6.1 paired warm-service soak")
    p.add_argument("--soak-cycles",type=int,default=6,help="Five trials per cycle per block (1..20)")
    p.add_argument("--soak-idle-seconds",type=int,default=120,help="Benign fixture dwell per block (30..300)")
    p.add_argument("--soak-budget-minutes",type=int,default=35,help="Hard device recovery bound (10..60)")
    a=p.parse_args()
    if sum((a.soak,a.corrected,a.m51,a.m62,a.m63))>1:p.error("choose only one experiment mode")
    if a.soak and not (1<=a.soak_cycles<=20 and 30<=a.soak_idle_seconds<=300 and 10<=a.soak_budget_minutes<=60):
        p.error("soak settings outside safe bounds")
    if not a.approved:p.error("Explicit isolated device consent required")
    names=dict(NAMES)
    orders=ORDERS
    instrumented={"B","C"}
    if a.corrected and a.m51:p.error("choose corrected or m51")
    if a.m51:
        names={"A":"B-guarded-java.apk","B":"B-m51-java.apk","C":"C-active-rust-fixed.apk","D":"C-m51-rust.apk"}
        orders=("ABCD","DCBA")
        instrumented=set(names)
    if a.corrected:
        names["C"]="C-active-rust-fixed.apk"
        orders=("CAB","ABC","BCA")
    if a.soak:
        names=dict(soak.NAMES);orders=soak.ORDERS;instrumented=set(names)
    if a.m62:
        names={"A":"J-m62-off.apk","B":"J-m62-on.apk"};orders=("AB","BA");instrumented=set(names)
    if a.m63:
        names={"G":"J-m63-guard-lab.apk"};orders=("G","G");instrumented=set(names)
    fixture_name="fixture-m63.apk" if a.m63 else ("fixture-m62.apk" if a.m62 else ("fixture-m61.apk" if a.soak else "fixture.apk"))
    apkdir=Path(a.apk_dir);out=Path(a.output)
    out.parent.mkdir(parents=True,exist_ok=True)
    if out.exists():p.error("Refusing to overwrite report")
    def adb(*cmd,timeout=20):
        return subprocess.check_output([a.adb,"-s",a.serial,*cmd],text=True,encoding="utf-8",errors="replace",
                                       stderr=subprocess.STDOUT,timeout=timeout).strip()
    def installed(pkg):
        r=subprocess.run([a.adb,"-s",a.serial,"shell","pm","path",pkg],text=True,encoding="utf-8",errors="replace",capture_output=True,timeout=15)
        if r.returncode not in (0,1) or r.stderr.strip():raise RuntimeError("Package query failed")
        return r.stdout.startswith("package:")
    def services():
        raw=adb("shell","settings","get","secure",KEY)
        return [x for x in raw.split(":") if x not in ("","null","None")]
    def set_services(items):
        if not all(re.fullmatch(r"[A-Za-z0-9_.$/]+",s) for s in items):raise RuntimeError("Unexpected service format")
        if items:adb("shell","settings put secure "+KEY+" "+shlex.quote(":".join(items)))
        else:adb("shell","settings","delete","secure",KEY)
        for _ in range(12):
            if set(services())==set(items):return
            time.sleep(.25)
        raise RuntimeError("Service settings did not settle")
    def is_own(s):return s.startswith((APP+"/",ORIGINAL+"/"))
    def pid(pkg):
        v=adb("shell","pidof",pkg)
        if not re.fullmatch(r"\d+",v):raise RuntimeError("Expected isolated single process")
        return v
    def pss():
        raw=adb("shell","dumpsys","meminfo",APP)
        m=re.search(r"TOTAL PSS:\s*(\d+)",raw) or re.search(r"^\s*TOTAL\s+(\d+)",raw,re.M)
        return int(m[1]) if m else None
    def cpu_ticks(process):
        try:
            raw=adb("shell","cat","/proc/"+process+"/stat")
            fields=raw[raw.rindex(")")+2:].split()
            return int(fields[11])+int(fields[12])
        except (ValueError,IndexError,subprocess.SubprocessError):return None
    def battery():
        raw=adb("shell","dumpsys","battery")
        allowed={}
        for k in ("temperature","level","USB powered","AC powered"):
            m=re.search(r"^\s*"+re.escape(k)+r":\s*(\S+)",raw,re.M)
            if m:allowed[k]=m[1]
        return allowed
    apks={}
    for name,pkg in [(v,APP) for v in names.values()]+[(fixture_name,FIXTURE)]:
        path=apkdir/name
        badging=subprocess.check_output([a.aapt2,"dump","badging",str(path)],text=True,encoding="utf-8",errors="replace")
        if f"package: name='{pkg}'" not in badging or "application-debuggable" in badging:
            raise RuntimeError("Wrong package or debug APK: "+name)
        apks[name]={"sha256":hashlib.sha256(path.read_bytes()).hexdigest(),"bytes":path.stat().st_size}
    if installed(APP) or installed(FIXTURE) or not installed(ORIGINAL):raise RuntimeError("Unsafe preexisting test packages or missing original")
    before=services()
    if any(x.startswith(APP+"/") for x in before):raise RuntimeError("Test service already present")
    others=[x for x in before if not is_own(x)]
    def set_lab_services(items):
        if (a.soak or a.m62 or a.m63) and set(x for x in services() if not is_own(x))!=set(others):
            raise RuntimeError("Unrelated accessibility services changed; stop without overwriting them")
        set_services(items)
    report={"scope":"isolated synthetic warm-service Java/Rust soak; no real app/battery claim" if a.soak else
                    "isolated synthetic equal release-build "+" / ".join(names)+"; no real app/battery claim",
            "device":{"model":adb("shell","getprop","ro.product.model"),"android":adb("shell","getprop","ro.build.version.release"),
                      "sdk":adb("shell","getprop","ro.build.version.sdk")},
            "orders":list(orders),"corrected":a.corrected,"m51":a.m51,"backend_names":names,"apks":apks,"runs":[],"blocks":[],"restored":False,"removed":False}
    if a.m62:report.update(m62=True,activation=[])
    if a.m63:report.update(m63=True,activation=[])
    if a.soak:report.update(soak=True,cycles_per_block=a.soak_cycles,idle_seconds_per_block=a.soak_idle_seconds,
                            watchdog_budget_minutes=a.soak_budget_minutes)
    prefix=uuid.uuid4().hex[:10]
    run_start=time.monotonic()
    host_deadline=run_start+a.soak_budget_minutes*60-60 if a.soak else (run_start+480 if (a.m62 or a.m63) else None)
    def save():
        report["summary"]=summarize(report["runs"],names,instrumented)
        if a.soak:report["soak_summary"]=soak.summarize_soak(report["runs"],report["blocks"])
        tmp=out.with_name(out.name+".tmp")
        tmp.write_text(json.dumps(report,indent=2)+"\n",encoding="utf-8")
        tmp.replace(out)
    def trial(backend,scenario,round_no,idx,cold=False):
        heartbeat()
        token=f"{prefix}-{backend}-{round_no}-{idx}"
        adb("shell","input","keyevent","KEYCODE_HOME");adb("shell","am","force-stop",FIXTURE);time.sleep(.25)
        started=adb("shell","am","start","-W","-n",FIXTURE_ACTIVITY,"--es","trial",token,"--es","scenario",scenario)
        if "Error" in started or "Exception" in started:raise RuntimeError("Fixture launch failed")
        deadline=time.monotonic()+17;row=None
        while time.monotonic()<deadline:
            try:fpid=pid(FIXTURE)
            except (RuntimeError,subprocess.CalledProcessError):time.sleep(.3);continue
            logs=adb("logcat","-d","--pid",fpid,"-v","brief","-s","M0Fixture:I","*:S")
            row=next((m for m in FINAL.finditer(logs) if m[1]==token and m[2]==scenario),None)
            if row:break
            time.sleep(.35)
        r={"backend":backend,"round":round_no,"index":idx,"scenario":scenario,"cold_service":cold,
           "cause":"missing_marker","elapsed_ms":None,"intended":None,"wrong":None}
        if row:
            r.update(cause=row[3],elapsed_ms=int(row[4]),intended=int(row[5]),wrong=int(row[6]),
                     created_ms=int(row[7]),shown_ms=int(row[8]),final_ms=int(row[9]))
            if row[10] is not None and int(row[10])>=0 and r["cause"]=="skip":
                r["target_added_ms"]=int(row[10])
                r["target_latency_ms"]=r["shown_ms"]+r["elapsed_ms"]-r["target_added_ms"]
            if backend in instrumented:
                process=pid(APP)
                logs=adb("logcat","-d","--pid",process,"-v","brief","-s","M5Perf:I","*:S")
                r["metrics"]=parse_metrics(logs,r["created_ms"],r["final_ms"])
        report["runs"].append(r);save()
        print(json.dumps({k:v for k,v in r.items() if k not in ("metrics","created_ms","shown_ms","final_ms")}),flush=True)
        if r["cause"]=="missing_marker" or r["wrong"]!=0:raise RuntimeError("Failed fixture marker or wrong click; stop and restore")
        if a.soak and backend in instrumented:
            issue=soak.outcome_error(r)
            if issue:raise RuntimeError("Soak acceptance: "+issue)
        if a.m62 and backend in instrumented:
            positive=scenario in ("normal","crowded","composite","burst")
            expected="skip" if positive else ("transition" if scenario=="fast_transition" else "no_ad")
            marks=r.get("metrics",{}).get("actions",[])
            if r["cause"]!=expected or r["intended"]!=int(positive) or len(marks)!=int(positive) or any(m["route"]!="java" for m in marks):
                raise RuntimeError("M6.2 correctness/Java route failed")
            if scenario=="burst" and (r.get("target_latency_ms") is None or r["target_latency_ms"]<0):
                raise RuntimeError("M6.2 target timing missing")
        if a.m63 and backend in instrumented:
            positive=scenario in ("normal","crowded","composite","burst")
            marks=r.get("metrics",{}).get("actions",[])
            if any(m["route"]!="java" for m in marks):raise RuntimeError("M6.3 non-Java action")
            if scenario=="sticky":
                if r["cause"]!="timeout" or not 1<=r["intended"]<=2 or not 1<=len(marks)<=2:
                    raise RuntimeError("M6.3 sticky retry bound failed")
            else:
                expected="skip" if positive else {"fast_transition":"transition","noad":"no_ad","burst_noad":"no_ad"}.get(scenario,"timeout")
                if r["cause"]!=expected or r["intended"]!=int(positive) or len(marks)!=int(positive):
                    raise RuntimeError("M6.3 guarded outcome/action route failed")
        return r
    touched_app=False;touched_fixture=False
    watchdog_marker=None
    watchdog_script=None
    watchdog_pid=None

    def boot_seconds_command(path):
        return "read -r uptime rest < /proc/uptime && printf '%s\\n' \"${uptime%%.*}\" > "+path

    def heartbeat():
        if host_deadline is not None and time.monotonic()>=host_deadline:
            raise RuntimeError("Host test deadline reached; restoring before watchdog")
        if watchdog_marker:
            path=shlex.quote(watchdog_marker)
            # Atomic replacement prevents the device watchdog reading a truncated
            # heartbeat. Check both marker and live watchdog before updating.
            script=shlex.quote(watchdog_script)
            pending=shlex.quote(watchdog_marker+".next")
            guard="test -f "+path+" && test -f "+script+" && kill -0 "+watchdog_pid
            adb("shell",guard+" && "+boot_seconds_command(pending)+" && "+guard+" && mv -f "+pending+" "+path)

    def arm_watchdog():
        nonlocal watchdog_marker,watchdog_script,watchdog_pid
        if not (a.m51 or a.soak or a.m62 or a.m63):return
        if not adb("shell","command -v nohup").strip():raise RuntimeError("Device nohup unavailable; refusing isolated test without restoration failsafe")
        stem="/data/local/tmp/touchhelper-m51-"+prefix
        watchdog_marker=stem+".heartbeat";watchdog_script=stem+".sh"
        source=Path(__file__).with_name("m51_restore_watchdog.sh").read_text(encoding="utf-8")
        adb("shell","printf %s "+shlex.quote(source)+" > "+shlex.quote(watchdog_script))
        adb("shell","sh -n "+shlex.quote(watchdog_script))
        adb("shell",boot_seconds_command(shlex.quote(watchdog_marker)))
        original_on="1" if any(x.startswith(ORIGINAL+"/") for x in before) else "0"
        launch="nohup sh "+shlex.quote(watchdog_script)+" "+shlex.quote(watchdog_marker)+" "+shlex.quote(watchdog_script)+" "+original_on+" "+str(a.soak_budget_minutes*60 if a.soak else 540)+" </dev/null >/dev/null 2>&1 & echo $!"
        watch_pid=adb("shell",launch)
        if not re.fullmatch(r"\d+",watch_pid):raise RuntimeError("Watchdog launch failed")
        adb("shell","kill -0 "+watch_pid)
        watchdog_pid=watch_pid
        report["watchdog_armed"]=True;save()
    def disarm_watchdog():
        if not watchdog_marker:return
        adb("shell","rm -f "+shlex.quote(watchdog_marker))
        if not report.get("watchdog_armed"):
            adb("shell","rm -f "+shlex.quote(watchdog_script))
            report["watchdog_disarmed"]=True
            return
        # The watchdog exits on its next 5-second poll and removes its own source.
        for _ in range(8):
            exists=adb("shell","if [ -e "+shlex.quote(watchdog_script)+" ]; then echo yes; else echo no; fi")
            if exists=="no":
                report["watchdog_disarmed"]=True
                return
            time.sleep(1)
        raise RuntimeError("Watchdog exit could not be verified")

    def launch_lab():
        launch=adb("shell","am","start","-W","-n",APP+"/com.zfdang.touchhelper.MainActivity")
        if "Error" in launch or "Exception" in launch:raise RuntimeError("Lab launch failed")
        adb("shell","input","keyevent","KEYCODE_HOME")
        time.sleep(.5)

    def lab_registered():
        # Install success may precede Samsung post-install optimization/force-stop.
        # Verify the exact declared service, not merely package presence.
        try:
            raw=adb("shell","cmd","package","query-services","--brief","--components",
                    "--user","0","-a","android.accessibilityservice.AccessibilityService","-p",APP)
            return any(line.strip()==COMPONENT for line in raw.splitlines())
        except subprocess.CalledProcessError:
            return False

    def activate_m62(backend,round_no):
        for attempt in range(1,4):
            heartbeat()
            live=services()
            if any(x.startswith(ORIGINAL+"/") for x in live):
                raise RuntimeError("Original service restored during test; refusing to re-disable")
            if set(x for x in live if not is_own(x))!=set(others):
                raise RuntimeError("Unrelated accessibility services changed; stop")
            diagnostic={"backend":backend,"round":round_no,"attempt":attempt,"result":"waiting_registration"}
            report["activation"].append(diagnostic);save()
            # Wait for PackageManager registration and a short quiet interval.
            for _ in range(8):
                heartbeat()
                if lab_registered():
                    time.sleep(1.5)
                    if lab_registered():break
                time.sleep(.5)
            else:
                diagnostic["result"]="service_not_registered";save()
                continue
            launch_lab()
            heartbeat()
            try:
                set_lab_services(others+[COMPONENT])
                time.sleep(1.0)
                heartbeat()
                if set(services())!=set(others+[COMPONENT]):
                    raise RuntimeError("Service settings did not settle")
                process=pid(APP)
            except (RuntimeError,subprocess.CalledProcessError):
                # A bounded retry is allowed only while the original is still
                # disabled, all unrelated services remain intact, and the
                # device-local watchdog is live; never bypass system restrictions.
                diagnostic["result"]="activation_unsettled";save()
                time.sleep(1)
                continue
            diagnostic["result"]="enabled";save()
            return process
        raise RuntimeError("Lab service activation did not settle after registration and 3 attempts")

    def sample(process, phase):
        heartbeat()
        stable=pid(APP)==process
        data={"elapsed_s":round(time.monotonic()-run_start,3),"phase":phase,
              "pid_stable":stable,"ticks":cpu_ticks(process) if stable else None,
              "pss_kib":pss(),"battery":battery()}
        return data

    def require_sample(data):
        if not data["pid_stable"]:raise RuntimeError("Soak service PID changed")
        temp=data["battery"].get("temperature")
        if temp is not None and float(temp)>=420:raise RuntimeError("Soak battery temperature reached 42C")

    def device_ms():
        return int(float(adb("shell","cat","/proc/uptime").split()[0])*1000)

    def idle_dwell(block,process,last_trial):
        # Last no-ad trial remains visible and keeps display awake: no real app is opened.
        fixture_process=pid(FIXTURE)
        token=f"{prefix}-{block['backend']}-{block['round']}-{last_trial['index']}"
        start=sample(process,"idle_start");block["samples"].append(start);save();require_sample(start)
        start_ms=device_ms()
        until=time.monotonic()+a.soak_idle_seconds
        while time.monotonic()<until:
            heartbeat()
            time.sleep(min(30,max(0,until-time.monotonic())))
            snap=sample(process,"idle");block["samples"].append(snap);save();require_sample(snap)
        end_ms=device_ms()
        end=block["samples"][-1]
        block["idle"]=soak.interval(start,end)
        if pid(FIXTURE)!=fixture_process:raise RuntimeError("Idle fixture process changed")
        logs=adb("logcat","-d","--pid",fixture_process,"-v","brief","-s","M0Fixture:I","*:S")
        if not any(m[1]==token for m in FINAL.finditer(logs)):raise RuntimeError("Idle fixture marker lost")
        if re.search(r"trial="+re.escape(token)+r" scenario=noad event=WRONG\b",logs):
            raise RuntimeError("Wrong tap during idle fixture")
        logs=adb("logcat","-d","--pid",process,"-v","brief","-s","M5Perf:I","*:S")
        metrics=parse_metrics(logs,start_ms,end_ms)
        block["idle_scans"]=len(metrics["scans"])
        block["idle_actions"]=len(metrics["actions"])
        save()
        if metrics["actions"]:raise RuntimeError("Action marker during idle fixture")

    try:
        arm_watchdog()
        touched_fixture=True
        if "Success" not in adb("install",str(apkdir/fixture_name),timeout=90):raise RuntimeError("Fixture install failed")
        set_lab_services(others)
        for idx,scenario in enumerate(("normal","crowded","fast_transition")):
            r=trial("OFF",scenario,0,idx)
            if r["intended"] or r["cause"]!=("transition" if scenario=="fast_transition" else "timeout"):raise RuntimeError("OFF control invalid")
        for round_no,order in enumerate(orders,1):
            rest=(["crowded","composite","fast_transition"] if (a.corrected or a.m51) else ["normal","crowded","crowded","composite","fast_transition","noad"])
            random.Random(20261231+round_no).shuffle(rest)
            scenarios=soak.scenario_plan(round_no,a.soak_cycles) if a.soak else ["normal"]+rest
            if a.m62:
                tail=["crowded","composite","fast_transition","noad","burst","burst_noad","burst","burst_noad"]
                random.Random(6200+round_no).shuffle(tail);scenarios=["normal"]+tail
            if a.m63:
                tail=["crowded","composite","fast_transition","noad","burst","burst_noad","decoy","disabled","sticky"]
                random.Random(6300+round_no).shuffle(tail);scenarios=["normal"]+tail
            for backend in order:
                print(f"round={round_no} backend={backend} scenarios={','.join(scenarios)}",flush=True)
                heartbeat()
                touched_app=True
                if "Success" not in adb("install",str(apkdir/names[backend]),timeout=90):raise RuntimeError("Install failed")
                # Android may discard enabled service entries for freshly installed/stopped
                # packages. Launch only our consented fixture-limited lab, then leave it.
                if a.m62 or a.m63:
                    process=activate_m62(backend,round_no)
                else:
                    launch_lab()
                    set_lab_services(others+[COMPONENT]);time.sleep(2)
                    process=pid(APP)
                block={"backend":backend,"round":round_no,"battery_before":battery(),
                       "cpu_ticks_before":cpu_ticks(process),"pss_before_kib":pss()}
                first=len(report["runs"])
                if a.soak:
                    block["samples"]=[sample(process,"active_start")]
                    report["blocks"].append(block);save();require_sample(block["samples"][0])
                for i,scenario in enumerate(scenarios):
                    last_trial=trial(backend,scenario,round_no,i,i==0)
                    if a.soak:
                        if pid(APP)!=process:raise RuntimeError("Service restarted during active trials")
                        if (i+1)%5==0:
                            snap=sample(process,"active");block["samples"].append(snap);save();require_sample(snap)
                if a.soak:
                    block["active"]=soak.interval(block["samples"][0],block["samples"][-1])
                    idle_dwell(block,process,last_trial)
                adb("shell","input","keyevent","KEYCODE_HOME");adb("shell","am","force-stop",FIXTURE);time.sleep(1)
                end_process=pid(APP)
                block["process_stable"]=process==end_process
                block.update(cpu_ticks_after=cpu_ticks(end_process),pss_after_kib=pss(),battery_after=battery())
                block["positive_success"]=sum(r["cause"]=="skip" for r in report["runs"][first:])
                if not a.soak:report["blocks"].append(block)
                save()
                set_lab_services(others)
                if "Success" not in adb("uninstall",APP):raise RuntimeError("Test uninstall failed")
                touched_app=False
                if not block["positive_success"]:raise RuntimeError("No positive success in block")
                if a.soak and not block["process_stable"]:raise RuntimeError("Service process changed during block")
                if ((a.corrected and backend=="C") or (a.m51 and backend in ("C","D"))) and not any(
                    marker["route"]=="rust" for r in report["runs"][first:] for marker in r.get("metrics",{}).get("actions",[])):
                    raise RuntimeError("Corrected C still produced no Rust action marker; stop and diagnose")
        report["completed"]=True
    except BaseException as fault:
        report["failure_kind"]=type(fault).__name__
        # Do not serialize subprocess commands/errors containing the device serial.
        if type(fault) is RuntimeError:report["failure_reason"]=str(fault)
        raise
    finally:
        try:
            live=services()
            remaining=[x for x in live if not is_own(x)]
            original=[x for x in before if x.startswith(ORIGINAL+"/")]
            set_services(before if set(remaining)==set(others) else remaining+original)
            report["restored"]=set(services())==set(before)
        finally:
            cleanup_errors=[]
            for pkg,touched in [(APP,touched_app),(FIXTURE,touched_fixture)]:
                try:
                    if touched and installed(pkg):adb("uninstall",pkg)
                except Exception:cleanup_errors.append(pkg)
            report["removed"]=not cleanup_errors and not installed(APP) and not installed(FIXTURE) and installed(ORIGINAL)
            try:
                if report["restored"] and report["removed"]:disarm_watchdog()
            finally:
                save()
            print(json.dumps({"summary":report.get("soak_summary",report["summary"]),"restored":report["restored"],"removed":report["removed"],
                                    "completed":report.get("completed",False)},indent=2),flush=True)
            if not report["restored"] or not report["removed"]:raise RuntimeError("Restoration incomplete")

if __name__=="__main__":main()
