import runpy
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

BIN = Path(__file__).resolve().parents[3] / "bin"
sys.path.insert(0, str(BIN))
tool = runpy.run_path(str(BIN / "assert-diff"))

UNIT = "src/test/java/blockagent/FooTest.java"
FOO = """package blockagent;

class FooTest {
	@Test
	void walksBack() {
		Trip trip = plan();
		assertTrue(trip.returnable(), "每一步走得回來");
		assertEquals(3, trip.steps().size());
	}

	@Test
	void keepsWidth() {
		assertEquals(1, width(), "寬度");
		assertFalse(wide());
	}

	private static void sane(Trip trip) {
		assertNotNull(trip);
	}
}
"""

GAME = "src/gametest/java/blockagent/testkit/combat/RingGameTest.java"
RING = """package blockagent.testkit.combat;

public class RingGameTest implements FabricClientGameTest {
	@Override
	public void runTest(ClientGameTestContext ctx) {
		Suite suite = new Suite(ctx, "RingGameTest");
		try (var arena = suite.arena(k -> k.myPos())) {
			arena.test("ring_geared", this::ring);
			arena.test("ring_unarmed", this::ring);
		}
	}

	private void ring(TestKit k, BlockPos c) {
		check(alive(k), "不應該死");
		check(settled,
			"60 秒內應該打完(剩 " + left + ")");
	}
}
"""

PYTHON = "src/test/python/test_foo.py"
PY = """import unittest


class FooTest(unittest.TestCase):
    def test_reads(self):
        self.assertEqual(1, read("a"))  # one
        again = read
        assert read("b")

    def test_writes(self):
        self.assertTrue(write())
"""


def edit(text, old, new):
    assert old in text, old
    return text.replace(old, new)


def report(*files, full=False):
    """The lines the tool prints for (path, before, after) files, or (old path, new path, before, after)."""
    renamed = [f if len(f) == 4 else (f[1] is not None and f[0] or None, f[2] is not None and f[0] or None, f[1], f[2]) for f in files]
    return tool["render"](tool["compare"](renamed), full).split("\n")


class AssertDiffTest(unittest.TestCase):
    def test_a_deleted_assertion_is_listed_with_its_old_line(self):
        after = edit(FOO, '\t\tassertTrue(trip.returnable(), "每一步走得回來");\n', "")
        self.assertEqual([UNIT, '  刪除 斷言 L7  assertTrue(trip.returnable(), "每一步走得回來");', "合計：刪除斷言 1"],
                         report((UNIT, FOO, after)))

    def test_an_edited_assertion_shows_the_line_it_became(self):
        after = edit(FOO, "assertEquals(3, trip.steps().size());", "// 放寬\n\t\tassertTrue(trip.steps().size() >= 1);")
        self.assertEqual([UNIT, "  修改 斷言 L8  assertEquals(3, trip.steps().size());",
                          "          → L9  assertTrue(trip.steps().size() >= 1);", "合計：修改斷言 1"], report((UNIT, FOO, after)))

    def test_an_unrelated_new_assertion_in_the_same_test_does_not_make_a_deleted_one_an_edit(self):
        after = edit(FOO, 'assertTrue(trip.returnable(), "每一步走得回來");', "sane(trip);\n\t\tcheck(done);")
        self.assertEqual([UNIT, '  刪除 斷言 L7  assertTrue(trip.returnable(), "每一步走得回來");', "合計：刪除斷言 1"],
                         report((UNIT, FOO, after)))

    def test_an_assertion_commented_out_is_deleted(self):
        after = edit(FOO, "\t\tassertFalse(wide());", "\t\t// assertFalse(wide());")
        self.assertEqual([UNIT, "  刪除 斷言 L14  assertFalse(wide());", "合計：刪除斷言 1"], report((UNIT, FOO, after)))

    def test_a_change_on_a_continuation_line_is_an_edit_of_the_whole_assertion(self):
        after = edit(RING, '"60 秒內應該打完(剩 "', '"600 秒內應該打完(剩 "')
        self.assertEqual([GAME, '  修改 斷言 L15  check(settled, "60 秒內應該打完(剩 " + left + ")");',
                          '          → L15  check(settled, "600 秒內應該打完(剩 " + left + ")");', "合計：修改斷言 1"],
                         report((GAME, RING, after)))

    def test_a_must_pass_assertion_made_must_review_is_a_demotion(self):
        after = edit(RING, 'check(settled,\n\t\t\t"60 秒內應該打完(剩 " + left + ")");',
                     'check(settled || fled, "應該打完或甩掉");\n\t\tif (review(settled, "60 秒內應該打完", "剩 " + left)) done();')
        self.assertEqual([GAME, '  降級 斷言 L15  check(settled, "60 秒內應該打完(剩 " + left + ")");',
                          '          → L16  if (review(settled, "60 秒內應該打完", "剩 " + left)) done();', "合計：降級斷言 1"],
                         report((GAME, RING, after)))
        loosened = edit(after, 'review(settled, "60 秒內應該打完"', 'review(settled || fled, "60 秒內應該打完"')
        self.assertEqual("  修改 斷言 L16  if (review(settled, \"60 秒內應該打完\", \"剩 \" + left)) done();", report((GAME, after, loosened))[1])
        self.assertEqual('  刪除 斷言 L16  if (review(settled, "60 秒內應該打完", "剩 " + left)) done();',
                         report((GAME, after, edit(after, '\t\tif (review(settled, "60 秒內應該打完", "剩 " + left)) done();', "")))[1])

    def test_a_deleted_test_takes_its_assertions_with_it_in_one_line(self):
        after = edit(FOO, '\t@Test\n\tvoid keepsWidth() {\n\t\tassertEquals(1, width(), "寬度");\n\t\tassertFalse(wide());\n\t}\n\n', "")
        self.assertEqual([UNIT, "  刪除 測試 L12  void keepsWidth() {  (連同裡面 2 條斷言)", "合計：刪除斷言 2、刪除測試 1"],
                         report((UNIT, FOO, after)))

    def test_a_test_that_loses_its_annotation_is_deleted(self):
        after = edit(FOO, "\t@Test\n\tvoid keepsWidth", "\tvoid keepsWidth")
        self.assertEqual([UNIT, "  刪除 測試 L12  void keepsWidth() {", "合計：刪除測試 1"], report((UNIT, FOO, after)))

    def test_a_renamed_test_is_an_edit_and_its_assertions_are_compared_inside_it(self):
        after = edit(edit(FOO, "void keepsWidth()", "void keepsWidthOfOne()"), "assertFalse(wide());", "assertTrue(wide() || narrow());")
        self.assertEqual([UNIT, "  修改 測試 L12  void keepsWidth() {", "          → L12  void keepsWidthOfOne() {",
                          "  修改 斷言 L14  assertFalse(wide());", "          → L14  assertTrue(wide() || narrow());",
                          "合計：修改斷言 1、修改測試 1"], report((UNIT, FOO, after)))

    def test_an_unrelated_new_test_does_not_make_a_deleted_one_a_rename(self):
        after = edit(FOO, "void keepsWidth() {\n\t\tassertEquals(1, width(), \"寬度\");\n\t\tassertFalse(wide());",
                     "void bridgesTheGap() {\n\t\tassertFalse(wide());")
        self.assertEqual([UNIT, "  刪除 測試 L12  void keepsWidth() {  (連同裡面 1 條斷言)", "合計：刪除斷言 1、刪除測試 1"],
                         report((UNIT, FOO, after)))

    def test_new_assertions_and_tests_are_not_listed(self):
        after = edit(FOO, "\t\tassertFalse(wide());", "\t\tassertFalse(wide());\n\t\tassertTrue(narrow());")
        self.assertEqual(["沒有刪除或修改的斷言、測試與情境，也沒有新增的停用標記"], report((UNIT, FOO, after)))
        self.assertEqual(["沒有刪除或修改的斷言、測試與情境，也沒有新增的停用標記"], report((UNIT, None, FOO)))

    def test_the_same_text_moved_or_reindented_is_only_counted(self):
        moved = edit(edit(FOO, "\t\tassertFalse(wide());\n", ""), "\t\tTrip trip = plan();\n", "\t\tTrip trip = plan();\n\t\tassertFalse( wide() );\n")
        self.assertEqual([UNIT, "  (未逐條列出：1 條斷言原文不變，只搬位置或改排版)",
                          "沒有刪除或修改的斷言、測試與情境，也沒有新增的停用標記"], report((UNIT, FOO, moved)))

    def test_the_same_text_moved_deeper_is_listed(self):
        after = edit(FOO, "\t\tassertFalse(wide());", "\t\tif (strict) {\n\t\t\tassertFalse(wide());\n\t\t}")
        self.assertEqual([UNIT, "  加深 斷言 L14 → L15  assertFalse(wide());", "合計：加深斷言 1"], report((UNIT, FOO, after)))

    def test_a_newly_disabled_test_is_listed_and_a_moved_mark_is_not(self):
        after = edit(FOO, "\t@Test\n\tvoid keepsWidth", '\t@Test\n\t@Disabled("flaky")\n\tvoid keepsWidth')
        self.assertEqual([UNIT, '  新增 停用 L12  @Disabled("flaky")', "合計：新增停用 1"], report((UNIT, FOO, after)))
        again = edit(after, '\t@Test\n\t@Disabled("flaky")\n', '\t@Disabled("flaky")\n\t@Test\n')
        self.assertEqual(["沒有刪除或修改的斷言、測試與情境，也沒有新增的停用標記"], report((UNIT, after, again)))
        assumed = edit(FOO, "\t\tTrip trip = plan();", "\t\tassumeTrue(fast());\n\t\tTrip trip = plan();")
        self.assertEqual([UNIT, "  新增 停用 L6  assumeTrue(fast());", "合計：新增停用 1"], report((UNIT, FOO, assumed)))
        fresh = report(("src/test/java/blockagent/NewTest.java", None, after))
        self.assertEqual('  新增 停用 L12  @Disabled("flaky")', fresh[1])

    def test_tests_and_assertions_that_move_to_another_file_are_only_counted(self):
        cut = '\t@Test\n\tvoid keepsWidth() {\n\t\tassertEquals(1, width(), "寬度");\n\t\tassertFalse(wide());\n\t}\n\n'
        other = "src/test/java/blockagent/WidthTest.java"
        split = "package blockagent;\n\nclass WidthTest {\n" + cut + "}\n"
        self.assertEqual([UNIT, "  (未逐條列出：2 個斷言原文搬到別的檔案；1 個測試搬到別的檔案)",
                          "沒有刪除或修改的斷言、測試與情境，也沒有新增的停用標記"],
                         report((UNIT, FOO, edit(FOO, cut, "")), (other, None, split)))

    def test_a_deleted_file_lists_its_tests_and_the_assertions_outside_them(self):
        self.assertEqual([UNIT + "(整個檔案刪除)", "  刪除 測試 L5  void walksBack() {  (連同裡面 2 條斷言)",
                          "  刪除 測試 L12  void keepsWidth() {  (連同裡面 2 條斷言)", "  刪除 斷言 L18  assertNotNull(trip);",
                          "合計：刪除斷言 5、刪除測試 2"], report((UNIT, FOO, None)))

    def test_a_renamed_file_is_compared_with_what_it_was(self):
        moved = "src/test/java/blockagent/nav/FooTest.java"
        after = edit(FOO, "\t\tassertNotNull(trip);\n", "")
        self.assertEqual([f"{UNIT} → {moved}", "  刪除 斷言 L18  assertNotNull(trip);", "合計：刪除斷言 1"],
                         report((UNIT, moved, FOO, after)))

    def test_a_game_case_that_is_no_longer_registered_is_deleted(self):
        after = edit(RING, '\t\t\tarena.test("ring_unarmed", this::ring);\n', "")
        self.assertEqual([GAME, '  刪除 情境 L9  arena.test("ring_unarmed", this::ring);', "合計：刪除情境 1"], report((GAME, RING, after)))

    def test_an_entry_dropped_from_an_acceptance_suite_is_deleted(self):
        path = "src/gametest/java/blockagent/testkit/NavAcceptance.java"
        before = 'final class NavAcceptance {\n\tstatic final List<String> CASES = List.of(\n\t\t// 到得了\n\t\t"goto_a", "goto_b",\n\t\t"goto_c");\n}\n'
        after = edit(before, '"goto_a", "goto_b",', '"goto_a",')
        self.assertEqual([path, '  刪除 題庫項目 L4  "goto_a", "goto_b",', "合計：刪除題庫項目 1"], report((path, before, after)))

    def test_declarations_comments_and_strings_are_not_assertions(self):
        before = edit(FOO, "\tprivate static void sane(Trip trip) {",
                      '\tstatic void check(boolean ok, String why) {\n\t}\n\n\t// assertTrue(old());\n\tstatic final String NOTE = "fail(now)";\n\n'
                      "\tprivate static void sane(Trip trip) {")
        after = edit(edit(edit(before, "static void check(boolean ok, String why)", "static void check(boolean ok)"),
                          "\t// assertTrue(old());\n", ""), '"fail(now)"', '"fail(later)"')
        self.assertEqual(["沒有刪除或修改的斷言、測試與情境，也沒有新增的停用標記"], report((UNIT, before, after)))

    def test_python_tests_are_read_the_same_way(self):
        after = edit(edit(edit(PY, 'self.assertEqual(1, read("a"))  # one', 'self.assertIn(read("a"), (1, 2))  # one or two'),
                          '        assert read("b")\n', ""),
                     "    def test_writes(self):\n        self.assertTrue(write())\n",
                     '    @unittest.skip("slow")\n    def test_reads_again(self):\n        pass\n')
        self.assertEqual([PYTHON, '  修改 斷言 L6  self.assertEqual(1, read("a"))  # one',
                          '          → L6  self.assertIn(read("a"), (1, 2))  # one or two', '  刪除 斷言 L8  assert read("b")',
                          '  新增 停用 L9  @unittest.skip("slow")', "  刪除 測試 L10  def test_writes(self):  (連同裡面 1 條斷言)",
                          "合計：刪除斷言 2、刪除測試 1、修改斷言 1、新增停用 1"], report((PYTHON, PY, after)))

    def test_a_long_edited_assertion_shows_what_differs(self):
        steps = ", ".join(f'"t{i} click slot {i} button 0 PICKUP"' for i in range(12))
        before = edit(FOO, "assertEquals(3, trip.steps().size());", f"assertEquals(List.of({steps}), sent);")
        after = edit(before, '"t7 click slot 7', '"t9 click slot 7')
        short = report((UNIT, before, after))
        self.assertEqual(['  修改 斷言 L8  …", "t6 click slot 6 button 0 PICKUP", "t7 click slot 7 button 0 PICKUP", "t8 clic…',
                          '          → L8  …", "t6 click slot 6 button 0 PICKUP", "t9 click slot 7 button 0 PICKUP", "t8 clic…'], short[1:3])
        self.assertEqual(f"  修改 斷言 L8  assertEquals(List.of({steps}), sent);", report((UNIT, before, after), full=True)[1])

    def test_changed_files_come_from_git_with_renames_and_untracked_files(self):
        status = "M\0src/test/java/A.java\0R090\0src/test/java/B.java\0src/test/java/nav/B.java\0D\0src/gametest/java/C.java\0" \
                 "A\0src/test/python/test_d.py\0M\0src/test/resources/blockagent/tools-snapshot.json\0"
        calls = []

        def git(*args):
            calls.append(args)
            return (status if args[0] == "diff" else "src/test/java/New.java\0src/test/notes.txt\0").encode()

        pairs = tool["pairs"]
        with patch.dict(pairs.__globals__, git=git):
            self.assertEqual([("src/gametest/java/C.java", None), ("src/test/java/A.java", "src/test/java/A.java"),
                              (None, "src/test/java/New.java"), ("src/test/java/B.java", "src/test/java/nav/B.java"),
                              (None, "src/test/python/test_d.py")], pairs("main", None))
            self.assertEqual(2, len(calls), "工作區才看未追蹤的檔案")
            self.assertEqual(4, len(pairs("main", "HEAD")))
            self.assertEqual(("diff", "--name-status", "-M", "-z", "main", "HEAD", "--", "src/test", "src/gametest"), calls[-1])


if __name__ == "__main__":
    unittest.main()
