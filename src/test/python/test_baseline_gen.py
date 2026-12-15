import json
import subprocess
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
OUT = ROOT / "build" / "baseline"


class GenTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        subprocess.run([sys.executable, str(ROOT / "bin" / "baseline" / "gen.py")], check=True, capture_output=True)
        cls.cases = json.loads((OUT / "cases.json").read_text(encoding="utf-8"))["cases"]
        cls.readme = (ROOT / "bin" / "baseline" / "README.md").read_text(encoding="utf-8")

    def steps(self):
        return [(name, s) for name, case in self.cases.items() for s in case["steps"]]

    def test_every_function_a_case_names_is_generated(self):
        for name, case in self.cases.items():
            wanted = [s["check"] for s in case["steps"]] + [s["setup"] for s in case["steps"] if s["setup"]] + case["views"]
            for fn in wanted:
                self.assertTrue((OUT / "datapack/data/baseline/function" / f"{fn}.mcfunction").is_file(), f"{name}: {fn}")

    def test_readme_quotes_the_same_player_words(self):
        for name, s in self.steps():
            self.assertIn(f"「{s['words']}」", self.readme, name)

    def test_time_limits_add_up_to_what_the_readme_says(self):
        total = sum(s["minutes"] for _, s in self.steps())
        self.assertIn(f"合計 {total} 分鐘", self.readme)


if __name__ == "__main__":
    unittest.main()
