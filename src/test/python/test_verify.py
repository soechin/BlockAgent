import runpy
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

BIN = Path(__file__).resolve().parents[3] / "bin"
sys.path.insert(0, str(BIN))
verify = runpy.run_path(str(BIN / "verify"))


class VerifyTest(unittest.TestCase):
    def test_selection(self):
        select = verify["select"]
        herd = "src/main/java/blockagent/game/tasks/entity/HerdTask.java"
        farm = "src/main/java/blockagent/game/tasks/gather/FarmTask.java"
        self.assertTrue({"@herd", "@livestock", "@farm", "@mine"}.issubset(select([herd, farm])))
        self.assertIsNone(select([herd, "build.gradle"]))
        self.assertIsNone(select([]))
        self.assertEqual([], select(["docs/REVIEW.md", "src/test/java/SomeTest.java"]))

    def test_shared_layers_run_every_suite_instead_of_everything(self):
        select = verify["select"]
        act = select(["src/main/java/blockagent/game/act/PlaceBlock.java"])
        self.assertTrue({"@farm", "@build", "@inventory", "@reflex", "@combat", "@nav", "@session"}.issubset(act))
        self.assertEqual(act, select(["src/main/java/blockagent/game/tasks/TaskRunner.java"]))
        self.assertEqual(["@herd", "@livestock", "farm_fenced_field_through_gate"],
                         select(["src/main/java/blockagent/game/tasks/PenDoor.java"]))
        self.assertIsNone(select(["src/main/java/blockagent/mixin/ClientLevelMixin.java"]))
        self.assertIsNone(select(["src/main/java/blockagent/game/Agent.java"]))
        self.assertIsNone(select(["src/gametest/java/blockagent/testkit/TestKit.java"]))

    def test_known_flaky_comes_from_the_review_table(self):
        known = verify["known_flaky"]()
        self.assertIn("herd_lead_into_pen", known)
        self.assertIn("livestock_breed_5x5", known)
        self.assertNotIn("R93", known)
        self.assertNotIn("farm_melon", known)

    def test_verdicts_separate_repeat_failures_from_flaky_ones(self):
        first = [dict(failed={"a": ["boom"], "b": ["x"], "c": ["y", "z"]}, errors=[], exit=1)]
        retry = [dict(failed={"a": ["boom"]}, errors=[], exit=1)]
        found = verify["verdicts"](first, retry, {"b"})
        self.assertEqual({"a": "failed", "b": "known_flaky", "c": "new_flaky"}, {n: v["kind"] for n, v in found.items()})
        self.assertEqual("y", found["c"]["first"])
        crashed = [dict(failed={}, errors=["未收到完整測試紀錄"], exit=1)]
        self.assertEqual({"failed"}, {v["kind"] for v in verify["verdicts"](first, crashed, {"b"}).values()})
        self.assertEqual({"failed"}, {v["kind"] for v in verify["verdicts"](first, [], {"b"}).values()})

    def test_staged_untracked_and_deleted(self):
        with patch("subprocess.check_output", side_effect=[b"deleted\0staged\0", b"new\0"]):
            self.assertEqual({"deleted", "staged", "new"}, verify["changed"]("HEAD"))
