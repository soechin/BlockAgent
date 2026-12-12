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

    def test_staged_untracked_and_deleted(self):
        with patch("subprocess.check_output", side_effect=[b"deleted\0staged\0", b"new\0"]):
            self.assertEqual({"deleted", "staged", "new"}, verify["changed"]("HEAD"))
