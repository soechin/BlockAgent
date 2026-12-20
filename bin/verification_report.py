"""Evidence for a verification run. Source registrations and observed outcomes are distinct."""
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET

import gametest_diff

ROOT = Path(__file__).resolve().parents[1]
KIT = ROOT / "src/gametest/java/blockagent/testkit"
RESOURCES = ROOT / "src/test/resources/blockagent"
REGRESSIONS = {
    "partial_segment_loop 開路重算": "MakePathTaskFlowTest.partialRoadWithProgressStillReachesTheBarrierAfterReplan",
    "partial_segment_loop 移動重算": "GotoPartialLoopFlowTest.replanningMidwayBackToTheSameStopIsNotALoop",
}


def registrations():
    found = {}
    for file in KIT.rglob("*GameTest.java"):
        code, _ = gametest_diff.lex(file.read_text())
        constants = dict(re.findall(r'static final String (\w+) = "(\w+)";', code))
        code = re.sub(r'\.(test|run|continues)\((\w+),',
                      lambda m: f'.{m[1]}("{constants[m[2]]}",' if m[2] in constants else m[0], code)
        for match in gametest_diff.REGISTER.finditer(code):
            line = code.count("\n", 0, match.start()) + 1
            found[match[2]] = f"{file.relative_to(ROOT)}:{line}"
    return found


def suites():
    """Read the two Java registries, including the inline lists in TaskAcceptance.GROUPS."""
    result = {}
    for name in gametest_diff.REGISTRIES:
        code, _ = gametest_diff.lex((KIT / name).read_text())
        lists = dict(re.findall(r'List<String>\s+(\w+)\s*=\s*List.of\(([^)]*)\)', code))
        if "CASES" in lists:
            result["@nav"] = re.findall(r'"(\w+)"', lists["CASES"])
        for key, inline, ref in re.findall(r'"(@\w+)",\s*(?:List.of\(([^)]*)\)|(\w+))', code):
            result[key] = re.findall(r'"(\w+)"', inline or lists[ref])
    return result


def catalog():
    cases = registrations()
    tools = [t["name"] for t in json.loads((RESOURCES / "tools-snapshot.json").read_text())]
    goals = []
    for line in (RESOURCES / "verification-goals.txt").read_text().splitlines():
        if line and not line.startswith("#"):
            keys, label = line.split(" | ")
            case, *names = keys.split()
            goals.append(dict(case=case, tools=names, goal=label, location=cases.get(case)))
    safety = json.loads((ROOT / "config/break-checks.json").read_text())
    return dict(cases=cases, groups=suites(), tools=tools, goals=goals,
                safety={x["guarantee"]: x["expect"] for x in safety}, regressions=REGRESSIONS)


def offline_results(folder):
    """Collect JUnit outcomes only after a successful Gradle verification, before any further run."""
    result = {}
    for file in folder.glob("TEST-*.xml"):
        for case in ET.parse(file).iter("testcase"):
            key = case.get("classname").split(".")[-1] + "." + case.get("name").removesuffix("()")
            status = next((s for s in ("failure", "error", "skipped") if case.find(s) is not None), "pass")
            result[key] = status if key not in result else "ambiguous"
    return result
