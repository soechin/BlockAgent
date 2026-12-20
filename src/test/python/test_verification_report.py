import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "bin"))
import verification_report as report


class EvidenceTest(unittest.TestCase):
    def test_every_goal_and_suite_resolves_to_registered_cases(self):
        data = report.catalog()
        self.assertCountEqual(data["tools"], [t for g in data["goals"] for t in g["tools"]])
        self.assertFalse([g for g in data["goals"] if not g["location"]])
        for group, cases in data["groups"].items():
            self.assertTrue(cases, group)
            self.assertFalse(set(cases) - data["cases"].keys(), group)
        self.assertIn("goto_block_and_look", data["groups"]["@nav"])
        self.assertIn("mine_natural_return", data["groups"]["@mine"])
        self.assertIn("left_world", data["groups"]["@session"])

    def test_skipped_and_ambiguous_are_not_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            (folder / "TEST-a.xml").write_text('<testsuite><testcase classname="a.T" name="ok()"/>'
                '<testcase classname="a.T" name="b"><skipped/></testcase>'
                '<testcase classname="a.T" name="x"/><testcase classname="b.T" name="x"/></testsuite>')
            methods, totals = report.offline_results(folder)
            self.assertEqual({"T.ok": "pass", "T.b": "skipped", "T.x": "ambiguous"}, methods)
            self.assertEqual({"passed": 3, "total": 4}, totals["T"])

    def test_a_retry_cannot_supply_an_earlier_missing_assertion(self):
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "200.log"
            log.write_text("".join("[STDOUT]: " + row + "\n" for row in [
                "[case] a#1/2", "[data] partial=2", "[pass] a#1/2", "[time] a#1/2 body=1s",
                "[case] a#2/2", "[data] partial=0", "[review] a#2/2 ok reached",
                "[pass] a#2/2", "[time] a#2/2 body=2s", "[complete] failures=0"]))
            rows, errors = report.observe([dict(log=str(log), rate=200)])
            self.assertFalse(errors)
            self.assertEqual(["觸發未核對", "未觀察到"],
                             [report.risk_result(x, r"partial=[1-9]", "reached") for x in rows])
            self.assertEqual([1, 2], [x["seconds"] for x in rows])
            log.write_text("[STDOUT]: [case] a\n[STDOUT]: [pass] a\n")
            rows, errors = report.observe([dict(log=str(log), rate=200)])
            self.assertTrue(errors)
            self.assertEqual("未完成", rows[0]["outcome"])

    def test_combination_requires_one_trip_and_an_outcome(self):
        _, _, pattern, label = next(r for r in report.RISKS if "同趟" in r[0])
        row = dict(case="nether_road_sample", data=["partial=1 hazardReplans=0", "partial=0 hazardReplans=1"],
                   reviews=[(label, "fail", 2)], outcome="通過")
        self.assertEqual("未觀察到", report.risk_result(row, pattern, label))
        row["data"] = ["partial=15 hazardReplans=3"]
        self.assertEqual("未達", report.risk_result(row, pattern, label))
        self.assertEqual(["a", "b"], report.expected(["@x", "a"], {"groups": {"@x": ["a", "b"]}}))

    def test_missing_selected_case_cannot_look_verified(self):
        entry = dict(cases=["@nav"], offline=True, runs=[], retry=[], seconds=0, version="abc",
                     command="bin/verify cases @nav", reasons=["example"], catalog=report.catalog())
        report.capture(entry, entry["catalog"])
        self.assertIn("follow_turn_and_stop", entry["gaps"][0])
        text = report.summary([entry], False, ["拒絕"])
        self.assertIn("未執行　follow stop", text)
        self.assertIn("首次整題通過 0 項", text)
        self.assertIn("無法判斷", report.summary([{}], True, []))

    def test_missing_timing_and_different_rates_stay_separate(self):
        a = dict(case="a", rate=200, seconds=2)
        table = report.costs([a, dict(case="b", rate=20), dict(a, rate=20)], [a])
        self.assertEqual("|a|200|2|1|2|4.00|", table[-3])
        self.assertIn("|a|20|1|0|1|2.00|", table)
        self.assertIn("|b|20|1|0|0|未知|", table)

    def test_village_reviews_must_account_for_each_trip(self):
        _, case, pattern, label = next(r for r in report.RISKS if r[1] == "village_and_wild_round_trips")
        row = dict(case=case, data=["village-trip a", "village-trip b"], reviews=[(label, "ok", 1)], outcome="通過")
        self.assertEqual("觸發未核對", report.risk_result(row, pattern, label))
        row["reviews"].append((label, "fail", 2))
        self.assertEqual("未達", report.risk_result(row, pattern, label))
