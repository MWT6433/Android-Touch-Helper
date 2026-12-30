"""End-to-end runner control-flow tests; no adb or device is ever invoked."""
import contextlib
import io
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import run_m5_device as runner

class FakeLab:
    def __init__(self, fault=None, m62=False,m63=False):
        self.m62=m62;self.m63=m63
        self.fault=fault
        self.clock=100.
        self.original=runner.ORIGINAL+"/com.zfdang.touchhelper.TouchHelperService"
        self.other="example.other/.Service"
        self.services=[self.original,self.other]
        self.registration_race_seen=False
        self.packages={runner.ORIGINAL}
        self.route=None
        self.marker=False
        self.token=self.scenario=None
        self.started=0
        self.fpid=200
    def monotonic(self):return self.clock
    def sleep(self,seconds):self.clock+=seconds
    def run(self,args,**kw):
        assert args[:5]==["fake-adb","-s","fake-device","shell","pm"],args
        assert args[5]=="path",args
        pkg=args[6]
        return subprocess.CompletedProcess(args,0 if pkg in self.packages else 1,
                                           "package:synthetic.apk" if pkg in self.packages else "","")
    def check(self,args,**kw):
        if args[0]=="fake-aapt":
            name=Path(args[-1]).name
            pkg=runner.FIXTURE if name in ("fixture-m61.apk","fixture-m62.apk","fixture-m63.apk") else runner.APP
            return f"package: name='{pkg}'"
        assert args[:3]==["fake-adb","-s","fake-device"],args
        cmd=args[3:]
        self.clock+=.02
        if cmd[0]=="install":
            name=Path(cmd[1]).name
            pkg=runner.FIXTURE if name in ("fixture-m61.apk","fixture-m62.apk","fixture-m63.apk") else runner.APP
            self.packages.add(pkg)
            if pkg==runner.APP:self.route="rust" if name.startswith("C-") else "java"
            return "Success"
        if cmd[0]=="uninstall":
            self.packages.remove(cmd[1])
            return "Success"
        if cmd[0]=="logcat":
            positive=self.scenario in ("normal","crowded","composite","burst")
            on=runner.COMPONENT in self.services
            intended=2 if self.m63 and self.scenario=="sticky" and on else int(positive and on)
            cause="skip" if positive and intended else {"noad":"no_ad","burst_noad":"no_ad","fast_transition":"transition"}.get(self.scenario,"timeout")
            start=int(self.started*1000)
            if "M0Fixture:I" in cmd:
                out=f"trial={self.token} scenario={self.scenario} event=FINAL cause={cause} elapsed_ms=100 intended={intended} wrong=0 created_ms={start} shown_ms={start+1} final_ms={start+200}"+(f" target_ms={start+10}" if self.m62 and intended else "")
                if self.fault=="late_wrong" and self.scenario=="noad" and self.clock-self.started>25:
                    out+=f"\ntrial={self.token} scenario=noad event=WRONG wrong=1"
                return out
            assert "M5Perf:I" in cmd
            if not intended:return ""
            route="fallback" if self.fault=="fallback" else self.route
            return "\n".join(f"action route={route} at={start+50+i*10} us=20 gesture=0" for i in range(intended))
        assert cmd[0]=="shell",cmd
        x=cmd[1:]
        k=x[0]
        if k=="getprop":return "fake-model" if x[1]=="ro.product.model" else "36"
        if x[:2]==["settings","get"]:return ":".join(self.services)
        if k.startswith("settings put secure "):
            self.services=k.split(" ")[-1].strip("'").split(":")
            if self.fault=="registration_race" and runner.COMPONENT in self.services and not self.registration_race_seen:
                self.services.remove(runner.COMPONENT)
                self.registration_race_seen=True
            return ""
        if k.startswith("command -v nohup"):return "/system/bin/nohup"
        if k.startswith(("printf %s","sh -n","kill -0")):return ""
        if k.startswith("read -r uptime rest < /proc/uptime"):self.marker=True;return ""
        if k.startswith("test -f "):
            if not self.marker:raise RuntimeError("marker missing")
            assert " && mv -f " in k and ".next" in k and "kill -0 777" in k, k
            return ""
        if k.startswith("nohup sh "):
            assert (" 540 " if (self.m62 or self.m63) else " 600 ") in k
            return "777"
        if k.startswith("rm -f "):self.marker=False;return ""
        if k.startswith("if [ -e "):return "no" if not self.marker else "yes"
        if k=="pidof":return str(self.fpid if x[1]==runner.FIXTURE else 100)
        if x[:2]==["cat","/proc/uptime"]:return f"{self.clock:.2f} 0"
        if k=="cat" and x[1].endswith("/stat"):
            return "100 (lab) "+" ".join(["S"]+["0"]*10+[str(int(self.clock*2)),"0"]+["0"]*5)
        if x[:2]==["dumpsys","meminfo"]:return "TOTAL PSS: 51000"
        if x[:2]==["dumpsys","battery"]:return "temperature: 290\nlevel: 79\nUSB powered: true"
        if x[:3]==["cmd","package","query-services"]:return runner.COMPONENT if runner.APP in self.packages else "No services found"
        if k=="input":return ""
        if x[:2]==["am","force-stop"]:return ""
        if x[:2]==["am","start"]:
            if "--es" in x:
                self.token=x[x.index("trial")+1];self.scenario=x[x.index("scenario")+1]
                self.fpid+=1; self.started=self.clock
            return "Status: ok"
        raise AssertionError(cmd)

class RunnerFlow(unittest.TestCase):
    def execute(self,fault=None,m62=False,m63=False):
        lab=FakeLab(fault,m62,m63)
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            names=("J-m63-guard-lab.apk","fixture-m63.apk") if m63 else (("J-m62-off.apk","J-m62-on.apk","fixture-m62.apk") if m62 else ("B-m51-java.apk","C-m51-rust.apk","fixture-m61.apk"))
            for name in names:(root/name).write_bytes(b"fiction")
            out=root/"report.json"
            cli=["runner","--adb","fake-adb","--serial","fake-device","--aapt2","fake-aapt",
                 "--apk-dir",tmp,"--output",str(out),"--approved"]
            cli+=["--m63"] if m63 else (["--m62"] if m62 else ["--soak","--soak-cycles","1","--soak-idle-seconds","30","--soak-budget-minutes","10"])
            with patch.object(runner.sys if hasattr(runner,"sys") else __import__("sys"),"argv",cli), \
                 patch.object(runner.subprocess,"check_output",lab.check), \
                 patch.object(runner.subprocess,"run",lab.run), \
                 patch.object(runner.time,"monotonic",lab.monotonic), \
                 patch.object(runner.time,"sleep",lab.sleep), contextlib.redirect_stdout(io.StringIO()):
                if fault and fault!="registration_race":
                    with self.assertRaises(RuntimeError):runner.main()
                else:runner.main()
            report=json.loads(out.read_text(encoding="utf-8"))
            self.assertEqual(lab.packages,{runner.ORIGINAL})
            self.assertEqual(set(lab.services),{lab.original,lab.other})
            self.assertFalse(lab.marker)
            self.assertTrue(report["restored"] and report["removed"] and report["watchdog_disarmed"])
            return report
    def test_complete(self):
        r=self.execute()
        self.assertTrue(r["completed"])
        self.assertEqual(len(r["runs"]),23)
        self.assertEqual(len(r["blocks"]),4)
        self.assertEqual(r["soak_summary"]["J"]["passed"],10)
        self.assertEqual(r["soak_summary"]["R"]["passed"],10)
        self.assertEqual(r["soak_summary"]["R"]["stable_blocks"],2)
    def test_m62_paired_run_and_restoration(self):
        r=self.execute(m62=True)
        self.assertTrue(r["completed"])
        self.assertEqual(len(r["runs"]),39)
        self.assertEqual(r["summary"]["B"]["positive_success"],10)
        self.assertEqual(r["summary"]["B"]["scenarios"]["burst"]["total"],4)
        self.assertEqual(r["summary"]["B"]["burst_target_latency_ms"]["median"],91)
    def test_m62_registration_race_retries_without_overwriting_other_services(self):
        r=self.execute("registration_race",m62=True)
        self.assertTrue(r["completed"])
        self.assertEqual(r["activation"][0]["result"],"activation_unsettled")
        self.assertEqual(r["activation"][1]["result"],"enabled")
        self.assertEqual(len(r["runs"]),39)
    def test_m63_guarded_fixture_full_flow(self):
        r=self.execute(m63=True)
        self.assertTrue(r["completed"])
        self.assertEqual(len(r["runs"]),23)
        self.assertEqual(r["summary"]["G"]["positive_success"],8)
        sticky=[x for x in r["runs"] if x["scenario"]=="sticky"]
        self.assertEqual(len(sticky),2)
        self.assertTrue(all(x["intended"]==2 for x in sticky))
    def test_failed_route_restores(self):
        r=self.execute("fallback")
        self.assertFalse(r.get("completed",False))
        self.assertLess(len(r["runs"]),23)
    def test_late_wrong_restores(self):
        r=self.execute("late_wrong")
        self.assertFalse(r.get("completed",False))
        self.assertEqual(len(r["runs"]),8)

if __name__=="__main__":unittest.main()
