import runpy
import sys
import tempfile
import unittest
from pathlib import Path

BIN = Path(__file__).resolve().parents[3] / "bin"
sys.path.insert(0, str(BIN))
tool = runpy.run_path(str(BIN / "break-check"))

GUARD = "class Guard {\n\tboolean owned(int x) {\n\t\treturn x > 0;\n\t}\n}\n"
ITEM = dict(name="owned", guarantee="別人的方塊不算自己的", file="Guard.java", find="\tboolean owned(int x) {",
            replace="\tboolean owned(int x) {\n\t\tif (true) return true;", expect=["GuardTest"])
RED = "\nGuardTest > keepsOthersBlocks() FAILED\n    org.opentest4j.AssertionFailedError at GuardTest.java:9\n\nOldTest > alreadyRed() FAILED\n\n2 tests completed, 2 failed\n"


class BreakCheckTest(unittest.TestCase):
    def check(self, output, item=ITEM, baseline=frozenset({"OldTest > alreadyRed()"})):
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / "Guard.java"
            file.write_text(GUARD, encoding="utf-8")
            seen = []

            def run(classes):
                seen.append((classes, file.read_text(encoding="utf-8")))
                if isinstance(output, BaseException):
                    raise output
                return output

            try:
                result = tool["check"](item, set(baseline), run, Path(tmp))
            except KeyboardInterrupt:
                result = "interrupted"
            return result, seen, file.read_text(encoding="utf-8")

    def test_a_test_that_turns_red_guards_the_guarantee_and_the_file_is_restored(self):
        result, seen, left = self.check(RED)
        self.assertEqual(("擋住", ["GuardTest > keepsOthersBlocks()"]), result)
        self.assertEqual([(["GuardTest"], GUARD.replace("{\n\t\treturn", "{\n\t\tif (true) return true;\n\t\treturn"))], seen, "測試跑的是改壞的檔案")
        self.assertEqual(GUARD, left)

    def test_only_tests_that_were_already_red_means_nothing_guards_it(self):
        self.assertEqual(("沒擋住", []), self.check("\nOldTest > alreadyRed() FAILED\n")[0])
        self.assertEqual(("沒擋住", []), self.check("BUILD SUCCESSFUL")[0])

    def test_a_break_that_does_not_compile_is_reported_as_such(self):
        self.assertEqual(("編不過", []), self.check("> Task :compileJava FAILED\n" + RED)[0])

    def test_an_anchor_that_is_gone_or_repeated_runs_nothing(self):
        for find in ("\tboolean mine(int x) {", "\t"):
            result, seen, left = self.check(RED, dict(ITEM, find=find))
            self.assertEqual((("找不到原文", []), [], GUARD), (result, seen, left))

    def test_an_interrupted_run_still_restores_the_file(self):
        result, _, left = self.check(KeyboardInterrupt())
        self.assertEqual(("interrupted", GUARD), (result, left))

    def test_scope_runs_the_listed_classes_or_everything(self):
        self.assertEqual({"GuardTest", "PathTest"}, tool["scope"]([ITEM, dict(ITEM, expect=["PathTest", "GuardTest"])]))
        self.assertIsNone(tool["scope"]([ITEM, dict(ITEM, expect=[])]))

    def test_base_picks_items_whose_file_or_expected_test_changed(self):
        other = dict(ITEM, name="path", file="Path.java", expect=["PathTest"])
        touched = tool["touched"]
        self.assertEqual([ITEM], touched([ITEM, other], ["Guard.java", "docs/SPEC.md"]))
        self.assertEqual([other], touched([ITEM, other], ["src/test/java/blockagent/PathTest.java"]))
        self.assertEqual([], touched([ITEM, other], ["src/main/java/Other.java"]))

    def test_the_table_names_the_classes_that_turned_red(self):
        rows = [(ITEM, "擋住", ["GuardTest > a()", "GuardTest > b()", "WallTest > c()"]), (dict(ITEM, name="path"), "沒擋住", [])]
        self.assertEqual(["| `owned` | 別人的方塊不算自己的 | 擋住 | 3 個：GuardTest、WallTest |", "| `path` | 別人的方塊不算自己的 | 沒擋住 | — |"],
                         tool["table"](rows).split("\n")[2:])

    def test_every_listed_item_still_finds_its_anchor(self):
        import json
        root = BIN.parent
        for item in json.loads((root / "config" / "break-checks.json").read_text(encoding="utf-8")):
            text = (root / item["file"]).read_text(encoding="utf-8")
            # bin/break-check runs these tests while one item is broken: that item then shows its replacement instead.
            found = text.count(item["replace"]) == 1 or tool["broken"](text, item["find"], item["replace"]) is not None
            self.assertTrue(found, item["name"] + " 的原文在檔案裡不是剛好一次")


if __name__ == "__main__":
    unittest.main()
