import unittest
from pathlib import Path
from run_m65_upgrade import execute, PACKAGE

class FakeDevice:
    def __init__(self, fail=None, already=False):
        self.fail=fail
        self.present=already
        self.operations=[]
    def preflight(self):self.operations.append("preflight")
    def installed(self,pkg):return self.present if pkg==PACKAGE else True
    def services(self):return "synthetic/unchanged"
    def install(self,path,replace):
        self.operations.append(("install",path.name,replace))
        self.present=True
    def stop(self):self.operations.append("stop")
    def probe(self,phase,version):
        self.operations.append((phase,version))
        if phase==self.fail:raise RuntimeError("probe_failed")
    def uninstall(self):
        self.operations.append("uninstall")
        self.present=False

class UpgradeFlowTest(unittest.TestCase):
    def run_flow(self,device):
        report={"phases":[]}
        saves=[]
        result=execute(device,Path("synthetic"),report,lambda:saves.append(len(report["phases"])))
        return result,report
    def test_upgrade_forward_rollback_and_cleanup(self):
        d=FakeDevice();result,r=self.run_flow(d)
        self.assertTrue(result)
        self.assertEqual([278,279,279,280],[p["version"] for p in r["phases"]])
        self.assertEqual([("install","m65-baseline.apk",False),("install","m65-candidate.apk",True),("install","m65-rollback.apk",True)],
                         [op for op in d.operations if isinstance(op,tuple) and op[0]=="install"])
        self.assertFalse(d.present);self.assertTrue(r["services_unchanged"])
    def test_failed_probe_stops_and_removes_only_lab(self):
        d=FakeDevice("upgrade");result,r=self.run_flow(d)
        self.assertFalse(result);self.assertTrue(r["removed"])
        self.assertEqual(["seed"],[p["phase"] for p in r["phases"]])
        self.assertNotIn(("rollback",280),d.operations)
    def test_preexisting_lab_not_touched(self):
        d=FakeDevice(already=True);result,r=self.run_flow(d)
        self.assertFalse(result);self.assertTrue(d.present)
        self.assertEqual(["preflight"],d.operations)
    def test_ambient_service_change_is_not_overwritten(self):
        class Changed(FakeDevice):
            def services(self):return "before" if not self.operations.count("uninstall") else "after"
        d=Changed();result,r=self.run_flow(d)
        self.assertFalse(result);self.assertFalse(r["services_unchanged"])
        self.assertTrue(r["removed"])
