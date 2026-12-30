import unittest
from run_m5_device import parse_metrics, summarize

class M5RunnerTest(unittest.TestCase):
    def test_scoped_numeric_markers(self):
        logs="""action route=rust at=99 us=2 gesture=0
scan route=rust at=110 start=101 us=9000 nodes=17 batches=2 jni_us=120 status=complete
prepare route=rust at=102 us=20 ok=1
action route=rust at=105 us=50 gesture=0
action route=fallback at=106 us=35 gesture=1
action route=java at=201 us=9 gesture=0"""
        m=parse_metrics(logs,100,200)
        self.assertEqual([a["route"] for a in m["actions"]],["rust","fallback"])
        self.assertEqual(m["scans"][0]["jni_us"],120)
        self.assertEqual(m["prepare"][0]["ok"],1)
    def test_outcome_not_inferred_from_issued(self):
        runs=[{"backend":"C","scenario":"normal","cause":"skip","wrong":0,"elapsed_ms":20,"cold_service":True,
               "metrics":{"actions":[{"route":"rust"}]}},
              {"backend":"C","scenario":"normal","cause":"timeout","wrong":0,"elapsed_ms":8000,"cold_service":False,
               "metrics":{"actions":[{"route":"fallback"}]}},
              {"backend":"C","scenario":"crowded","cause":"skip","wrong":0,"elapsed_ms":40,"cold_service":False,"metrics":{}}]
        m=summarize(runs)["C"]
        self.assertEqual((m["positive_success"],m["positive_total"]),(2,3))
        self.assertEqual(m["issued_route_markers"],{"rust":1,"java":0,"fallback":1})
        self.assertEqual(m["successful_positive_without_route_marker"],1)
        self.assertEqual(m["scenarios"]["normal"]["successful_ms"]["median"],20)
if __name__=="__main__":unittest.main()
