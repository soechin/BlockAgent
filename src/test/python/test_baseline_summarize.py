import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "bin" / "baseline"))
import summarize


def row(source, action, result=None, **extra):
    out = {"source": source, "action": action, **extra}
    if result is not None:
        out["result"] = result
    return out


class SummarizeTest(unittest.TestCase):
    def test_segments_run_from_running_until_it_stops(self):
        rows = [
            row("system", "session", "NO_WORLD -> READY (進入世界)"),
            row("system", "session", "READY -> RUNNING (暫停鍵)"),
            row("ai", "goto", "ok"),
            row("system", "session", "RUNNING -> PAUSED (暫停鍵)"),
            row("system", "session", "PAUSED -> RUNNING (暫停鍵)"),
            row("ai", "mine", "ok"),
        ]
        self.assertEqual([(1, 3), (4, 5)], summarize.segments(rows))

    def test_only_tools_count_as_calls(self):
        self.assertTrue(summarize.is_call(row("ai", "mine", "ok")))
        self.assertFalse(summarize.is_call(row("ai", "task_done", "mine block=iron_ore mined=3/3")))
        self.assertFalse(summarize.is_call(row("ai", "hunt_attack", "zombie")))
        self.assertFalse(summarize.is_call(row("reflex", "eat_start", "food=14")))

    def test_refused_is_an_error_code_not_ok(self):
        self.assertTrue(summarize.refused(row("ai", "craft", "MISSING_MATERIALS not enough materials")))
        self.assertFalse(summarize.refused(row("ai", "craft", "ok")))
        self.assertFalse(summarize.refused(row("ai", "mine", "OK started task=mine task_id=1")))
        self.assertFalse(summarize.refused(row("ai", "plan", "done step 4")))
        self.assertFalse(summarize.refused(row("ai", "get_self")))

    def test_deaths_prefer_the_delivered_event(self):
        event = row("system", "events_delivered", "wait_events urgent=1 died=1")
        cancelled = row("ai", "task_cancelled", "mine stopped: died block=end_stone mined=1/20")
        self.assertEqual([event], summarize.deaths([event, cancelled]))
        self.assertEqual([cancelled], summarize.deaths([cancelled]))
        self.assertEqual([], summarize.deaths([row("ai", "task_done", "mine block=log mined=6/6")]))


if __name__ == "__main__":
    unittest.main()
