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
            self.assertEqual({"T.ok": "pass", "T.b": "skipped", "T.x": "ambiguous"}, report.offline_results(folder))
