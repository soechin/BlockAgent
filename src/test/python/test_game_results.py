import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "bin"))
from game_results import Results


class ResultsTest(unittest.TestCase):
    def read(self, *lines):
        with TemporaryDirectory() as tmp:
            log = Path(tmp) / "log"
            log.write_text("".join("[STDOUT]: " + line + "\n" for line in lines))
            return Results(log)

    def test_cleanup_failure_wins(self):
        r = self.read("[case] a", "[pass] a", "[FAIL] a：cleanup", "[time] a body=0.2s")
        self.assertEqual((0, 1, []), (r.passed["a"], r.finished("a"), r.errors))

    def test_missing_and_aborted(self):
        r = self.read("[plan] 2 a,b", "[case] a#1/2", "[pass] a#1/2", "[time] a#1/2", "[case] a#2/2")
        self.assertEqual(1, r.finished("a"))
        self.assertTrue({"a", "b"}.issubset(r.errors))

    def test_finished(self):
        r = self.read("[plan] 1 a", "[case] a", "[pass] a", "[time] a", "[complete] failures=0")
        self.assertEqual((1, []), (r.passed["a"], r.errors))
