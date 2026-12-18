import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "bin"))
import review_ledger as ledger

RING = "60 秒內清場"


def rows(oks, start=0, **more):
    return [dict(dict(time=f"2026-12-{1 + (start + i) // 20:02d}T10:{(start + i) % 20:02d}:00", commit="abc", dirty=False,
                      source="verify", rate=200, case="ring", assertion=RING, ok=ok, count=1), **more) for i, ok in enumerate(oks)]


class LedgerTest(unittest.TestCase):
    def test_a_run_records_every_review_that_ran_and_every_cleanup(self):
        found = ledger.samples({"ring": [(True, RING, ""), (False, RING, "剩 3")]}, {"ring": 2, "walk": 3},
                               ["walk task=goto task_id=7 reflex=none waited_ticks=100"], dict(source="verify"))
        self.assertEqual([("ring", RING, True, 1), ("ring", RING, False, 1), ("ring", ledger.SETTLES, True, 2),
                          ("walk", ledger.SETTLES, True, 2), ("walk", ledger.SETTLES, False, 1)],
                         [(r["case"], r["assertion"], r["ok"], r["count"]) for r in found])
        self.assertTrue(all(r["source"] == "verify" for r in found))

    def test_rows_are_appended_to_one_file_and_read_back(self):
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / "deep" / "ledger.jsonl"
            with patch.dict(os.environ, BLOCKAGENT_LEDGER=str(file)):
                self.assertEqual([], ledger.read())
                ledger.append(rows([True]))
                ledger.append(rows([False], start=1))
                ledger.append([])
                self.assertEqual([True, False], [r["ok"] for r in ledger.read()])
                self.assertEqual(file, ledger.path())

    def test_the_default_file_is_shared_by_every_worktree(self):
        with patch.dict(os.environ), patch.object(ledger, "_git", return_value="/repo/.git"):
            os.environ.pop("BLOCKAGENT_LEDGER", None)
            self.assertEqual(Path("/repo/.git/blockagent-verify/ledger.jsonl"), ledger.path())

    def test_history_flags_a_drop_only_when_chance_does_not_explain_it(self):
        steady = ledger.history(rows([True] * 27 + [False] * 3) + rows([True] * 27 + [False] * 3, start=30))
        self.assertIn("| `ring` | 60 秒內清場 | 54/60 | 27/30 | 27/30 | 2026-12-03 | — |  |", steady)
        dropped = ledger.history(rows([True] * 29 + [False]) + rows([True] * 15 + [False] * 15, start=30))
        self.assertIn("| 44/60 | 15/30 | 29/30 |", dropped)
        self.assertIn("退化(碰巧的機率 0.000)", dropped)
        slight = ledger.history(rows([True] * 29 + [False]) + rows([True] * 27 + [False] * 3, start=30))
        self.assertIn("比先前低，樣本還分不出來", slight)
        self.assertIn("| 5/5 | 5/5 | — | — | — |  |", ledger.history(rows([True] * 5)))

    def test_history_leaves_out_dirty_samples_clean_cleanups_and_other_cases(self):
        mixed = rows([True] * 4) + rows([False] * 2, start=4, dirty=True) + rows([True], start=6, assertion=ledger.SETTLES, count=9)
        self.assertIn("| 4/4 |", ledger.history(mixed))
        self.assertNotIn(ledger.SETTLES, ledger.history(mixed))
        self.assertIn("| 4/6 |", ledger.history(mixed, dirty=True))
        self.assertNotIn("ring", ledger.history(mixed, {"walk"}))
        stuck = mixed + rows([False], start=7, assertion=ledger.SETTLES)
        self.assertIn(f"| `ring` | {ledger.SETTLES} | 9/10 |", ledger.history(stuck))

    def test_history_counts_the_reviews_of_each_assertion(self):
        reviewed = rows([True, False, False]) + [dict(time="t", case="ring", assertion=RING, verdict="隨機", by="me")] * 2 \
            + [dict(time="t", case="ring", assertion=RING, verdict="已知", by="me")]
        self.assertIn("| 隨機 2、已知 1 |", ledger.history(reviewed))

    def test_drop_chance_matches_a_hand_count(self):
        # 2 passes among 4 samples, 2 recent: both recent ones failing happens in 1 of the 6 ways to pick them.
        self.assertAlmostEqual(1 / 6, ledger.drop_chance(0, 2, 2, 2))
        self.assertAlmostEqual(1.0, ledger.drop_chance(2, 2, 0, 2))


if __name__ == "__main__":
    unittest.main()
