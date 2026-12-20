import json
import os
import runpy
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

BIN = Path(__file__).resolve().parents[3] / "bin"
sys.path.insert(0, str(BIN))
# Reviews recorded by these tests go to a throwaway ledger, never to the one the worktrees share.
os.environ["BLOCKAGENT_LEDGER"] = str(Path(tempfile.mkdtemp()) / "ledger.jsonl")
verify = runpy.run_path(str(BIN / "verify"))


GAME = "src/gametest/java/blockagent/testkit/FooGameTest.java"
FOO = """package blockagent.testkit;

import java.util.List;

/** Two cases sharing a helper. */
public class FooGameTest implements FabricClientGameTest {
	private static final int REACH = 4;

	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "FooGameTest");
		try (var arena = suite.arena(k -> k.myPos())) {
			arena.test("alpha", this::alpha);
			arena.test("beta", (k, c) -> beta(k, c, REACH));
			arena.test("beta_far", (k, c) -> beta(k, c, 8));
		}
		suite.finish();
	}

	/** Only alpha calls it. */
	private static String note(TestKit k) {
		return k.toString();
	}

	private static void shared(TestKit k) {
		k.cmd("time set day");
	}

	private void alpha(TestKit k, BlockPos c) {
		shared(k);
		check(note(k) != null, "alpha");
	}

	private void beta(TestKit k, BlockPos c, int far) {
		shared(k);
		check(far > 0, "beta {");
	}
}
"""


# FOO with a case that picks up where beta_far leaves off.
CHAIN = FOO.replace(
    '\t\t\tarena.test("beta_far", (k, c) -> beta(k, c, 8));\n',
    '\t\t\tarena.test("beta_far", (k, c) -> beta(k, c, 8));\n\t\t\tarena.continues("beta_after", (k, c) -> after(k));\n',
).replace("\n}\n", "\n\n\tprivate void after(TestKit k) {\n\t\tcheck(true, \"after\");\n\t}\n}\n")


class Tree:
    """`select`'s view of the files: FOO at the base, `now` as it is now, and the other game-test sources."""

    def __init__(self, now=None, base=None, others=None):
        self.now = now or {}
        self.base = base or {}
        self.others = others or {}

    def before(self, path):
        return self.base.get(path, FOO if path == GAME else None)

    def after(self, path):
        return self.now.get(path, self.before(path))

    def gametest(self):
        return {**self.others, **{p: t for p, t in {GAME: self.after(GAME), **self.now}.items() if p.startswith("src/gametest/") and t}}


def edit(old, new, text=FOO):
    assert text.count(old) == 1, old
    return text.replace(old, new)


class GametestSelectionTest(unittest.TestCase):
    def pick(self, now, paths=(GAME,), **tree):
        cases, reasons = verify["select"](set(paths), Tree(now, **tree))
        self.assertEqual(len(paths), len(reasons))
        return cases, " ".join(reasons)

    def test_a_case_method_body_runs_that_case(self):
        cases, why = self.pick({GAME: edit('"alpha");', '"alpha changed");')})
        self.assertEqual(["alpha"], cases)
        self.assertIn("alpha → alpha", why)

    def test_a_registration_runs_that_case(self):
        self.assertEqual(["beta_far"], self.pick({GAME: edit("beta(k, c, 8)", "beta(k, c, 9)")})[0])

    def test_a_method_two_registrations_call_runs_both(self):
        self.assertEqual(["beta", "beta_far"], self.pick({GAME: edit("far > 0", "far > 1")})[0])

    def test_a_helper_only_one_case_reaches_runs_that_case(self):
        self.assertEqual(["alpha"], self.pick({GAME: edit("return k.toString();", "return k.name();")})[0])

    def test_a_new_case_runs_only_itself(self):
        added = edit('\t\t}\n\t\tsuite.finish();', '\t\t\tarena.test("gamma", this::gamma);\n\t\t}\n\t\tsuite.finish();')
        added = edit("\n}\n", "\n\n\tprivate void gamma(TestKit k, BlockPos c) {\n\t\tcheck(true, \"g\");\n\t}\n}\n", added)
        cases, why = self.pick({GAME: added})
        self.assertEqual(["gamma"], cases)
        self.assertIn("登記 gamma", why)

    def test_a_deleted_case_needs_no_game(self):
        gone = edit('\t\t\tarena.test("alpha", this::alpha);\n', "")
        gone = edit("\tprivate void alpha(TestKit k, BlockPos c) {\n\t\tshared(k);\n\t\tcheck(note(k) != null, \"alpha\");\n\t}\n", "", gone)
        gone = edit("\t/** Only alpha calls it. */\n\tprivate static String note(TestKit k) {\n\t\treturn k.toString();\n\t}\n", "", gone)
        cases, why = self.pick({GAME: gone})
        self.assertEqual([], cases)
        self.assertIn("刪掉的情境 alpha", why)

    def test_comments_layout_and_imports_need_no_game(self):
        text = edit("/** Only alpha calls it. */", "/** Alpha's own helper. */")
        text = edit("\t\tshared(k);\n\t\tcheck(note(k)", "\t\t// set the time first\n\t\tshared( k );\n\t\tcheck(note(k)", text)
        text = edit("import java.util.List;", "import java.util.List;\nimport java.util.Map;", text)
        cases, why = self.pick({GAME: text})
        self.assertEqual([], cases)
        self.assertIn("不需開遊戲", why)

    def test_a_helper_several_cases_share_runs_everything(self):
        cases, why = self.pick({GAME: edit('"time set day"', '"time set noon"')})
        self.assertIsNone(cases)
        self.assertIn("shared 由 alpha、beta 共用", why)

    def test_a_case_and_a_shared_helper_in_one_file_run_everything(self):
        both = edit('"alpha");', '"alpha changed");', edit('"time set day"', '"time set noon"'))
        self.assertIsNone(self.pick({GAME: both})[0])

    def test_the_registering_method_outside_its_registrations_runs_everything(self):
        cases, why = self.pick({GAME: edit("suite.arena(k -> k.myPos())", "suite.vanillaArena(k -> k.myPos())")})
        self.assertIsNone(cases)
        self.assertIn("登記情境的 runTest 在登記以外的部分有改動", why)
        self.assertIsNone(self.pick({GAME: edit('new Suite(ctx, "FooGameTest")', 'new Suite(ctx, "Foo")')})[0])

    def test_a_constant_only_one_registration_reads_runs_that_case(self):
        self.assertEqual(["beta"], self.pick({GAME: edit("REACH = 4", "REACH = 5")})[0])

    def test_reordered_cases_run_everything(self):
        moved = edit('\t\t\tarena.test("alpha", this::alpha);\n', "")
        moved = edit("\t\t}\n\t\tsuite.finish();", '\t\t\tarena.test("alpha", this::alpha);\n\t\t}\n\t\tsuite.finish();', moved)
        self.assertIsNone(self.pick({GAME: moved})[0])

    def test_a_member_another_test_file_names_runs_everything(self):
        other = {"src/gametest/java/blockagent/testkit/BarGameTest.java": "class Bar { void x() { FooGameTest.note(null); } }"}
        cases, why = self.pick({GAME: edit("return k.toString();", "return k.name();")}, others=other)
        self.assertIsNone(cases)
        self.assertIn("別的測試檔", why)

    def test_shared_test_code_new_and_deleted_files_run_everything(self):
        kit = "src/gametest/java/blockagent/testkit/TestKit.java"
        self.assertIsNone(self.pick({kit: "class TestKit { void a() { b(); } }"}, [kit],
                                    base={kit: "class TestKit { void a() { } }"})[0])
        self.assertIsNone(self.pick({GAME: None})[0])
        fresh = "src/gametest/java/blockagent/testkit/NewGameTest.java"
        self.assertIsNone(self.pick({fresh: FOO}, [fresh])[0])
        self.assertIsNone(self.pick({}, ["src/gametest/resources/fabric.mod.json"])[0])

    def test_a_case_moved_to_another_suite_of_the_same_member_runs(self):
        suite = "src/gametest/java/blockagent/testkit/TaskAcceptance.java"
        text = 'final class TaskAcceptance {\n\tstatic final Map<String, List<String>> GROUPS = Map.of(\n\t\t"@combat", List.of(%s),\n\t\t"@reflex", List.of(%s));\n}\n'
        old = text % ('"crit", "shield"', '"eat"')
        moved = text % ('"shield"', '"eat", "crit"')
        self.assertEqual(["crit"], self.pick({suite: moved}, [suite], base={suite: old})[0])
        reordered = text % ('"shield", "crit"', '"eat"')
        self.assertEqual([], self.pick({suite: reordered}, [suite], base={suite: old})[0])

    def test_a_suite_entry_runs_the_case_it_adds(self):
        suite = "src/gametest/java/blockagent/testkit/TaskAcceptance.java"
        old = 'final class TaskAcceptance {\n\tstatic final List<String> MINE = List.of(\n\t\t// rule\n\t\t"a", "b");\n}\n'
        cases, why = self.pick({suite: old.replace('"b");', '"b", "c");')}, [suite], base={suite: old})
        self.assertEqual(["c"], cases)
        self.assertEqual([], self.pick({suite: old.replace("// rule", "// a rule")}, [suite], base={suite: old})[0])
        self.assertEqual([], self.pick({suite: old.replace('"a", ', "")}, [suite], base={suite: old})[0])
        self.assertIsNone(self.pick({suite: old.replace("List.of(", "Set.of(")}, [suite], base={suite: old})[0])

    def test_with_main_changes_both_selections_merge(self):
        herd = "src/main/java/blockagent/game/tasks/entity/HerdTask.java"
        cases, why = self.pick({GAME: edit('"alpha");', '"alpha changed");')}, [GAME, herd])
        self.assertIn("alpha", cases)
        self.assertIn("@herd", cases)
        self.assertNotIn("beta", cases)

    def test_test_resources_skip_the_game_unless_a_game_test_reads_them(self):
        self.assertEqual(["loads"], self.pick({}, ["src/test/resources/blockagent/tools-snapshot.json"])[0])
        self.assertEqual([], self.pick({}, ["src/test/resources/blockagent/layering-baseline.json"])[0])
        reads = {"src/gametest/java/blockagent/testkit/BarGameTest.java": 'class Bar { String f = "odd.json"; }'}
        self.assertIsNone(self.pick({}, ["src/test/resources/blockagent/odd.json"], others=reads)[0])

    def test_a_case_registered_with_continues_runs_itself(self):
        cases, why = self.pick({GAME: edit('check(true, "after")', 'check(false, "after")', CHAIN)}, base={GAME: CHAIN})
        self.assertEqual(["beta_after"], cases)
        self.assertIn("after → beta_after", why)

    def test_a_case_runs_the_cases_that_continue_from_it(self):
        cases, why = self.pick({GAME: edit("beta(k, c, 8)", "beta(k, c, 9)", CHAIN)}, base={GAME: CHAIN})
        self.assertEqual(["beta_after", "beta_far"], cases)
        self.assertIn("接著做的 beta_after", why)
        self.assertEqual(["beta", "beta_after", "beta_far"], self.pick({GAME: edit("far > 0", "far > 1", CHAIN)}, base={GAME: CHAIN})[0])
        self.assertEqual(["alpha"], self.pick({GAME: edit('"alpha");', '"alpha changed");', CHAIN)}, base={GAME: CHAIN})[0])

    def test_deleting_the_case_before_a_continued_one_runs_that_one(self):
        gone = edit('\t\t\tarena.test("beta_far", (k, c) -> beta(k, c, 8));\n', "", CHAIN)
        cases, why = self.pick({GAME: gone}, base={GAME: CHAIN})
        self.assertEqual(["beta_after"], cases)
        self.assertIn("接著刪掉的情境做的 beta_after", why)

    def test_turning_a_case_into_a_continued_one_runs_it(self):
        turned = edit('arena.continues("beta_after"', 'arena.test("beta_after"', CHAIN)
        self.assertEqual(["beta_after"], self.pick({GAME: turned}, base={GAME: CHAIN})[0])

    def test_one_real_case_selects_just_that_case(self):
        path = "src/gametest/java/blockagent/testkit/combat/RangedGameTest.java"
        real = (Path(__file__).resolve().parents[3] / path).read_text(encoding="utf-8")
        tree = dict(base={path: real}, others={})
        head = "private void bowPressesButton(TestKit k, BlockPos c) {"
        self.assertEqual(1, real.count(head))
        changed = real.replace(head, head + "\n\t\tk.ctx.waitTicks(1);")
        self.assertEqual(["bow_button"], self.pick({path: changed}, [path], **tree)[0])

    def test_a_real_portal_trip_selects_the_cases_that_continue_it(self):
        path = "src/gametest/java/blockagent/testkit/world/NetherEndGameTest.java"
        real = (Path(__file__).resolve().parents[3] / path).read_text(encoding="utf-8")
        head = "private void portalTrip(TestKit k, BlockPos c, int step) throws Exception {"
        self.assertEqual(1, real.count(head))
        changed = real.replace(head, head + "\n\t\tk.ctx.waitTicks(1);")
        self.assertEqual(["build_portal", "dimension_change_ends_task", "enter_portal", "nether_rules", "walk_around_portal"],
                         self.pick({path: changed}, [path], base={path: real}, others={})[0])


class VerifyTest(unittest.TestCase):
    def test_selection(self):
        select = verify["select"]
        herd = "src/main/java/blockagent/game/tasks/entity/HerdTask.java"
        farm = "src/main/java/blockagent/game/tasks/gather/FarmTask.java"
        self.assertTrue({"@herd", "@livestock", "@farm", "@mine"}.issubset(select([herd, farm])[0]))
        self.assertIsNone(select([herd, "build.gradle"])[0])
        self.assertIsNone(select([])[0])
        self.assertEqual([], select(["docs/PLAN.md", "src/test/java/SomeTest.java"])[0])

    def test_tools_the_game_never_reads_need_no_game(self):
        select = lambda paths: verify["select"](paths)[0]
        self.assertEqual([], select(["bin/assert-diff", "bin/break-check", "bin/flaky-rate", "bin/review_ledger.py", "config/break-checks.json"]))
        for path in ("bin/verify", "bin/game_results.py", "bin/gametest_diff.py", "bin/blockagent", "config/pmd/unused.xml"):
            self.assertIsNone(select([path]), path)

    def test_shared_layers_run_every_suite_instead_of_everything(self):
        def select(paths):
            return verify["select"](paths, Tree())[0]
        act = select(["src/main/java/blockagent/game/act/PlaceBlock.java"])
        self.assertTrue({"@farm", "@build", "@inventory", "@reflex", "@combat", "@nav", "@session"}.issubset(act))
        self.assertEqual(act, select(["src/main/java/blockagent/game/tasks/TaskRunner.java"]))
        self.assertEqual(["@herd", "@livestock", "farm_fenced_field_through_gate"],
                         select(["src/main/java/blockagent/game/tasks/PenDoor.java"]))
        self.assertIsNone(select(["src/main/java/blockagent/mixin/ClientLevelMixin.java"]))
        self.assertIsNone(select(["src/main/java/blockagent/game/Agent.java"]))
        self.assertIsNone(select(["src/gametest/java/blockagent/testkit/TestKit.java"]))

    def test_known_flaky_comes_from_the_failure_table(self):
        known = verify["known_flaky"]()
        self.assertIn("被殭屍追時應邊拉弓邊退", known["bow_kite"])
        self.assertNotIn("R93", known)
        self.assertNotIn("farm_melon", known)
        self.assertTrue(all(marks for marks in known.values()), known)

    def test_verdicts_separate_repeat_failures_from_flaky_ones(self):
        first = [dict(failed={"a": ["boom"], "b": ["sheep escaped=1"], "c": ["y", "z"]}, errors=[], exit=1)]
        retry = [dict(failed={"a": ["boom"]}, errors=[], exit=1)]
        found = verify["verdicts"](first, retry, {"b": ["escaped="], "c": ["other"]})
        self.assertEqual({"a": "failed", "b": "known_flaky", "c": "new_flaky"}, {n: v["kind"] for n, v in found.items()})
        self.assertEqual("y", found["c"]["first"])
        crashed = [dict(failed={}, errors=["未收到完整測試紀錄"], exit=1)]
        self.assertEqual({"failed"}, {v["kind"] for v in verify["verdicts"](first, crashed, {"b": ["escaped="]}).values()})
        self.assertEqual({"failed"}, {v["kind"] for v in verify["verdicts"](first, [], {"b": ["escaped="]}).values()})

    def test_a_known_case_failing_in_a_new_way_is_not_known(self):
        known = {"shear": ["不該有羊跑掉"]}
        first = [dict(failed={"shear": ["java.lang.AssertionError: 柵欄門應關上：OK started"]}, errors=[], exit=1)]
        passed = [dict(failed={}, errors=[], exit=0)]
        self.assertEqual("new_flaky", verify["verdicts"](first, passed, known)["shear"]["kind"])
        first[0]["failed"]["shear"] = ["java.lang.AssertionError: 不該有羊跑掉或漏撿：escaped=1"]
        self.assertEqual("known_flaky", verify["verdicts"](first, passed, known)["shear"]["kind"])

    def test_failed_cases_stamp_only_the_rows_whose_message_matches(self):
        table = "\n".join([
            "| 情境 | 症狀 | 下一步 | 最後失敗 | 失敗訊息特徵 |",
            "|---|---|---|---|---|",
            "| `FooGameTest/alpha`、`alpha_far` | x | y | 2026-12-01 | `boom` |",
            "| `FooGameTest/alpha_far` | 另一種症狀 | y | 2026-12-01 | `bang` |",
            "| `FooGameTest/beta` | x | y | 2026-12-01 | `boom` |",
            ""])
        stamped = verify["stamp_last_failed"](table, {"alpha_far": ["AssertionError: boom!"], "gamma": ["boom"]}, "2026-12-16")
        self.assertIn("| `FooGameTest/alpha`、`alpha_far` | x | y | 2026-12-16 | `boom` |", stamped)
        self.assertIn("| `FooGameTest/alpha_far` | 另一種症狀 | y | 2026-12-01 | `bang` |", stamped)
        self.assertIn("| `FooGameTest/beta` | x | y | 2026-12-01 | `boom` |", stamped)
        unknown = verify["stamp_last_failed"](table, {"alpha_far": ["no such message"]}, "2026-12-16")
        self.assertEqual(table, unknown, "訊息不符合任何一列就不改日期")
        retried = verify["stamp_last_failed"](table, {"alpha_far": ["boom", "bang"]}, "2026-12-16")
        self.assertIn("| `FooGameTest/alpha_far` | 另一種症狀 | y | 2026-12-16 | `bang` |", retried)

    def test_a_retry_that_fails_another_way_keeps_its_own_message(self):
        first = [dict(failed={"a": ["墊高失敗"]}, errors=[], exit=1)]
        retry = [dict(failed={"a": ["出口門 NOT_FOUND"]}, errors=[], exit=1)]
        found = verify["verdicts"](first, retry, {"a": ["墊高"]})
        self.assertEqual(dict(kind="failed", first="墊高失敗", known=True, retry="出口門 NOT_FOUND", retry_known=False), found["a"])
        self.assertEqual({"a": ["墊高失敗", "出口門 NOT_FOUND"]}, verify["failure_messages"](found))
        self.assertEqual("a：重跑仍失敗；首次(偶發失敗表已有這個訊息)：墊高失敗；重跑(偶發失敗表未收錄這個訊息)：出口門 NOT_FOUND",
                         verify["verdict_line"]("a", found["a"]))
        passed = verify["verdicts"](first, [dict(failed={}, errors=[], exit=0)], {"a": ["墊高"]})
        self.assertEqual("a：重跑通過，已知的偶發；首次：墊高失敗", verify["verdict_line"]("a", passed["a"]))
        self.assertNotIn("retry", passed["a"])

    def test_records_are_kept_from_each_game_directory(self):
        keep = verify["keep_records"]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for game in ("clientGameTest", "clientGameTest-1"):
                logs = root / "build" / "run" / game / "blockagent" / "logs" / "sp-New_World"
                logs.mkdir(parents=True)
                (logs / "run.jsonl").write_text(game)
            dumps = root / "build" / "run" / "clientGameTest" / "blockagent" / "nav-dumps"
            dumps.mkdir()
            (dumps / "trip-1-no_path.search.json").write_text("{}")
            out = root / "build" / "verify" / "1"
            with patch.dict(keep.__globals__, ROOT=root):
                keep(None, out, "200")
                keep("1/2", out, "200-1")
                keep("0/2", out, "200-0")
            self.assertEqual("clientGameTest", (out / "actions-200" / "sp-New_World" / "run.jsonl").read_text())
            self.assertTrue((out / "nav-dumps-200" / "trip-1-no_path.search.json").exists())
            self.assertEqual("clientGameTest-1", (out / "actions-200-1" / "sp-New_World" / "run.jsonl").read_text())
            self.assertFalse((out / "nav-dumps-200-1").exists(), "沒有傾印的遊戲目錄不建資料夾")
            self.assertFalse((out / "actions-200-0").exists())

    def test_a_settle_timeout_keeps_the_records_without_failing_the_run(self):
        run = verify["run"]
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp)
            (out / "200.log").write_text("".join("[STDOUT]: " + line + "\n" for line in (
                "[plan] 1 a", "[case] a", "[pass] a", "[time] a",
                "[settle-timeout] a task=goto task_id=7 reflex=none waited_ticks=100", "[complete] failures=0")))
            game = Mock(wait=Mock(return_value=0))
            kept = []
            with patch.dict(run.__globals__, launch=lambda *a: (game, Mock()), keep_records=lambda *a: kept.append(a)):
                record, _ = run(["a"], 200, out)
        self.assertEqual(({}, [], 1), (record["failed"], record["errors"], record["passed"]))
        self.assertEqual(["a task=goto task_id=7 reflex=none waited_ticks=100"], record["settle_timeouts"])
        self.assertEqual([(None, out, "200")], kept)
        with tempfile.TemporaryDirectory() as tmp:
            items = verify["pending"]([dict(record, log=str(Path(tmp) / "gone.log")), dict(log="old.log", failed={})], [], {}, {})
        self.assertEqual([("必審", "a", "收拾時任務與反射 5 秒內停下", "a task=goto task_id=7 reflex=none waited_ticks=100")],
                         [(i["tier"], i["case"], i["assertion"], i["message"]) for i in items])

    def game(self, tmp, *lines):
        """One run's record with a real log, as `run` leaves it."""
        log = Path(tmp) / "200.log"
        log.write_text("".join("[STDOUT]: " + line + "\n" for line in lines))
        (Path(tmp) / "actions-200").mkdir(exist_ok=True)
        result = verify["Results"](log)
        return dict(log=str(log), rate=200, exit=int(bool(result.failed)), failed=dict(result.failed), errors=[],
                    settle_timeouts=result.settle_timeouts, reviews=dict(result.reviews))

    def reviewed(self, first, retry=(), known=None):
        found = verify["verdicts"](first, list(retry), known or {})
        entry = dict(cases=["a"], offline=True, runs=first, retry=list(retry), verdicts=found,
                     pending=verify["pending"](first, list(retry), found, known or {}))
        return [entry]

    def test_a_must_review_failure_waits_for_review_without_failing_the_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            first = [self.game(tmp, "[plan] 1 ring", "[case] ring", "[review] ring fail 60 秒內清場 :: 剩 skeleton=3",
                               "[review] ring ok 結束時身邊沒有怪", "[pass] ring", "[time] ring", "[complete] failures=0")]
            history = self.reviewed(first, known={"ring": ["60 秒內清場"]})
            item, = history[0]["pending"]
            self.assertEqual(("必審", "ring", "60 秒內清場", "剩 skeleton=3", True),
                             (item["tier"], item["case"], item["assertion"], item["message"], item["known"]))
            self.assertEqual([f"{Path(tmp) / '200.log'}:3", str(Path(tmp) / "actions-200")], item["evidence"])
            self.assertEqual({}, history[0]["verdicts"], "必審不成立不算情境失敗，也不重跑")
            accepted, lines = verify["judge"](history)
            self.assertFalse(accepted, "表裡有同訊息也要審")
            self.assertEqual(["✓ 離線必過全過", "✓ 實機必過全過", "✗ 還沒審完：[1]", "✓ 沒有還沒處理的退步"], lines[:4])
            self.assertTrue(lines[4].endswith("｜待審"), lines[4])
            self.assertEqual({"ring": ["60 秒內清場 剩 skeleton=3"]}, verify["failure_messages"]({}, history[0]["pending"]))

    def test_a_must_pass_failure_that_passed_on_retry_still_waits_for_review_and_is_never_luck(self):
        with tempfile.TemporaryDirectory() as tmp, tempfile.TemporaryDirectory() as again:
            first = [self.game(tmp, "[plan] 1 a", "[case] a", "[FAIL] a：java.lang.AssertionError: 不應該死", "[time] a", "[complete] failures=1")]
            retry = [self.game(again, "[plan] 1 a", "[case] a", "[pass] a", "[time] a", "[complete] failures=0")]
            history = self.reviewed(first, retry)
            item, = history[0]["pending"]
            self.assertEqual(("必過", "通過", False), (item["tier"], item["retry"], item["known"]))
            self.assertFalse(verify["judge"](history)[0])
            record = verify["record_review"]
            self.assertIn("不能歸成隨機", record(history, 1, "隨機", "運氣不好", "me"))
            self.assertIn("類別要是其中之一", record(history, 1, "沒事", "x", "me"))
            self.assertEqual("要寫依據", record(history, 1, "環境", " ", "me"))
            self.assertEqual("沒有編號 2 的待審項目", record(history, 2, "環境", "x", "me"))
            self.assertIsNone(record(history, 1, "環境", "加速下才失敗，原速 3 次都過", "me"))
            accepted, lines = verify["judge"](history)
            self.assertTrue(accepted, lines)
            self.assertIn("已審：測試環境或測試設計的問題；加速下才失敗，原速 3 次都過(me)", lines[4])

    def test_acceptance_refuses_a_regression_an_unknown_cause_and_a_failure_that_repeats(self):
        with tempfile.TemporaryDirectory() as tmp:
            lines = ("[plan] 1 a", "[case] a", "[review] a fail 開到終點 :: stopped=lava", "[pass] a", "[time] a", "[complete] failures=0")
            for category, accepted in (("隨機", True), ("已知", True), ("缺陷", True), ("退步", False), ("紅線", False), ("不明", False)):
                history = self.reviewed([self.game(tmp, *lines)])
                self.assertIsNone(verify["record_review"](history, 1, category, "看過動作紀錄", "me"))
                self.assertEqual(accepted, verify["judge"](history)[0], category)
            failing = ("[plan] 1 a", "[case] a", "[FAIL] a：boom", "[time] a", "[complete] failures=1")
            history = self.reviewed([self.game(tmp, *failing)], [self.game(tmp, *failing)])
            self.assertEqual("仍失敗", history[0]["pending"][0]["retry"])
            self.assertIsNone(verify["record_review"](history, 1, "環境", "x", "me"))
            accepted, shown = verify["judge"](history)
            self.assertFalse(accepted, "審過也不行：必過要真的通過")
            self.assertEqual("✗ 實機必過：重跑仍失敗 a", shown[1])
            history[0]["offline"] = None
            self.assertEqual("✗ 離線必過：這份報告沒有跑過非遊戲檢查", verify["judge"](history)[1][0])

    def test_reruns_of_failures_keep_the_earlier_items_under_one_numbering(self):
        with tempfile.TemporaryDirectory() as tmp:
            failing = ("[plan] 1 a", "[case] a", "[FAIL] a：boom", "[time] a", "[complete] failures=1")
            history = self.reviewed([self.game(tmp, *failing)], [self.game(tmp, *failing)])
            later = self.reviewed([self.game(tmp, "[plan] 1 a", "[case] a", "[review] a fail 清場 :: 剩 1", "[pass] a", "[time] a",
                                             "[complete] failures=0")])
            later[0]["offline"] = None
            history += later
            verify["number_pending"](history)
            self.assertEqual([1, 2], [i["id"] for entry in history for i in entry["pending"]])
            accepted, shown = verify["judge"](history)
            self.assertEqual(["✓ 離線必過全過", "✓ 實機必過全過", "✗ 還沒審完：[1, 2]"], shown[:3], "先前那次的離線結果與失敗仍算數")
            for number in (1, 2):
                self.assertIsNone(verify["record_review"](history, number, "已知", "同偶發失敗表那一列", "me"))
            self.assertTrue(verify["judge"](history)[0])

    def test_staged_untracked_and_deleted(self):
        with patch("subprocess.check_output", side_effect=[b"deleted\0staged\0", b"new\0"]):
            self.assertEqual({"deleted", "staged", "new"}, verify["changed"]("HEAD"))

    def test_offline_runs_replace_stale_reports_even_on_failure(self):
        main = verify["main"]
        with tempfile.TemporaryDirectory() as tmp, patch.dict(main.__globals__, {"OUT": Path(tmp)}), \
                patch.object(sys, "argv", ["verify", "changed"]), \
                patch.dict(main.__globals__, {"changed": lambda base: {"docs/DEV_RULES.md"}}), \
                patch("subprocess.check_output", return_value="abc"), patch("subprocess.run") as run:
            for code in (0, 1):
                run.return_value.returncode = code
                self.assertEqual(code, main())
                history = json.loads((Path(tmp) / "latest.json").read_text())
                self.assertEqual(not code, verify["judge"](history)[0])
                self.assertEqual([], history[0]["attempts"])
                self.assertIn("僅離線" if not code else "離線必過失敗", (Path(tmp) / "latest.md").read_text())

    def test_real_changes_select_registered_new_cases_and_explain_shared_impact(self):
        select = verify["select"]
        tasks = "src/main/java/blockagent/game/tasks/"
        cases, reasons = select([tasks + "move/FollowTask.java", tasks + "gather/MineTask.java"])
        data = verify["report"].catalog()
        planned = verify["report"].expected(cases, data)
        self.assertIn("follow_turn_and_stop", planned)
        self.assertIn("mine_natural_return", planned)
        self.assertTrue(any("@mine" in line for line in reasons))
        self.assertTrue(any("@nav" in line for line in reasons))
        common, _ = select([tasks + "TaskRunner.java"])
        self.assertTrue(data["groups"].keys() <= set(common))

    def test_missing_execution_blocks_acceptance_even_after_successful_rerun(self):
        entry = dict(runs=[], offline=True, gaps=["漏跑 a"])
        self.assertFalse(verify["judge"]([entry, dict(runs=[], offline=None)])[0])

    def test_trace_from_selected_change_through_retry_and_review(self):
        report = verify["report"]
        data = report.catalog()
        cases, reasons = verify["select"](["src/test/resources/blockagent/tools-snapshot.json"])
        with tempfile.TemporaryDirectory() as tmp:
            retry = Path(tmp) / "retry"
            retry.mkdir()
            history = self.reviewed(
                [self.game(tmp, "[case] loads", "[FAIL] loads：missing", "[time] loads", "[complete] failures=1")],
                [self.game(retry, "[case] loads", "[pass] loads", "[time] loads", "[complete] failures=0")])
            entry = history[0]
            entry.update(cases=cases, reasons=reasons, catalog=data, version="test", command="verify", seconds=1)
            report.capture(entry, data)
            self.assertFalse(verify["judge"](history)[0])
            self.assertIsNone(verify["record_review"](history, 1, "環境", "synthetic missing", "test"))
            verify["save"](history, Path(tmp) / "latest.json")
            text = (Path(tmp) / "report.md").read_text()
            for token in ("tools-snapshot.json", "執行 loads　失敗", "診斷重跑 loads　通過", "synthetic missing", "可以驗收"):
                self.assertIn(token, text)
