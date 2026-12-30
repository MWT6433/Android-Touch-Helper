import unittest
from collections import Counter
from m61_soak import distribution, interval, outcome_error, scenario_plan, summarize_soak

def row(backend="J", scenario="normal", cause="skip", intended=1, wrong=0, route="java"):
    return {"backend":backend,"scenario":scenario,"cause":cause,"intended":intended,"wrong":wrong,
            "elapsed_ms":123,"metrics":{"actions":[{"route":route}] if route else [],"scans":[]}}

class M61Test(unittest.TestCase):
    def test_equal_balanced_plan(self):
        plan=scenario_plan(1,6)
        self.assertEqual(Counter(plan), {s:6 for s in ("normal","crowded","composite","fast_transition","noad")})
        self.assertEqual(plan[0],"normal")
        self.assertEqual(plan[4::5],["noad"]*6)
        self.assertEqual(plan,scenario_plan(1,6))
        self.assertNotEqual(plan,scenario_plan(2,6))
        for cycles in (0,21):
            with self.assertRaises(ValueError):scenario_plan(1,cycles)
    def test_routes_and_safety(self):
        self.assertIsNone(outcome_error(row()))
        self.assertIsNone(outcome_error(row("R",route="rust")))
        self.assertIsNotNone(outcome_error(row("R",route="java")))
        self.assertIsNotNone(outcome_error(row(route="fallback")))
        self.assertIsNotNone(outcome_error(row(route=None)))
        self.assertIsNotNone(outcome_error(row(intended=2)))
        self.assertIsNotNone(outcome_error(row(wrong=1)))
        self.assertIsNotNone(outcome_error(row(cause="timeout",intended=0)))
        for sc,cause in (("noad","no_ad"),("fast_transition","transition")):
            self.assertIsNone(outcome_error(row(scenario=sc,cause=cause,intended=0,route=None)))
            self.assertIsNotNone(outcome_error(row(scenario=sc,cause=cause,intended=0)))
    def test_distribution(self):
        self.assertEqual(distribution([]),{"n":0,"p50":None,"p95":None,"max":None})
        self.assertEqual(distribution(range(1,21)),{"n":20,"p50":10.5,"p95":19,"max":20})
    def test_interval_guards(self):
        a={"elapsed_s":0,"ticks":14,"pid_stable":True}
        b={"elapsed_s":10,"ticks":24,"pid_stable":True}
        self.assertEqual(interval(a,b)["ticks_per_s"],1.0)
        self.assertIsNone(interval(a,dict(b,ticks=4))["ticks"])
        self.assertIsNone(interval(a,dict(b,pid_stable=False))["ticks"])
        self.assertIsNone(interval(a,dict(b,ticks=None))["ticks"])
        self.assertIsNone(interval(a,dict(b,elapsed_s=0))["ticks"])
    def test_summary_separates_work_and_idle(self):
        s=summarize_soak([row(),row("R",route="rust"),row("R",route="fallback")],
             [{"backend":"J","process_stable":True,"samples":[],"active":{"elapsed_s":10,"ticks":20},"idle":{"elapsed_s":20,"ticks":5},"idle_scans":2}])
        self.assertEqual(s["J"]["phases"]["active"]["ticks_per_s"],2)
        self.assertEqual(s["J"]["phases"]["idle"]["ticks_per_s"],.25)
        self.assertEqual(s["J"]["idle_scans"],2)
        self.assertEqual(s["R"]["passed"],1)
        self.assertEqual(s["R"]["fallback_markers"],1)

if __name__=="__main__":unittest.main()
