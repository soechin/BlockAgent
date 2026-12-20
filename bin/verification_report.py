"""Evidence for a verification run. Source registrations and observed outcomes are distinct."""
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET

import gametest_diff
from game_results import BODY, LINE, REVIEW, TAG, Results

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


# These entries require explicit selection, or report an error setting up the server.
SPECIAL = {"perch_podium", "full", "full_iron", "full_diamond", "dedicated_server_setup",
           "nether_fortress_roads", "nether_fortress_terrain"}


def expected(cases, data):
    if cases is None:
        return sorted(data["cases"].keys() - SPECIAL)
    names = set()
    for choice in cases:
        if choice.startswith("@"):
            names.update(data["groups"].get(choice, [choice]))
        else:
            names.add(choice.split("@", 1)[0])
    return sorted(names)


def samples(path):
    """One record per occurrence. Do not attribute data after teardown to the next case."""
    current = None
    for number, line in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1):
        if "[STDOUT]: [data] " in line and current:
            current["data"].append(line.split("[STDOUT]: [data] ", 1)[1])
            continue
        match = LINE.search(line.rstrip())
        if not match:
            continue
        kind, rest = match.groups()
        tag = TAG.match(rest)
        if not tag:
            continue
        key = tag.group()
        if kind == "case":
            if current:
                yield current
            current = dict(case=tag[1], key=key, line=number, outcome="未完成", reviews=[], data=[])
        elif current and current["key"] == key:
            if kind == "review":
                check = REVIEW.match(rest)
                if check:
                    current["reviews"].append((check[3], check[2], number))
            elif kind in ("pass", "FAIL"):
                if kind == "pass" or rest.startswith(key + "："):
                    current["end"] = kind
            elif kind == "time":
                current["outcome"] = {"pass": "通過", "FAIL": "失敗"}.get(current.get("end"), "未完成")
                if body := BODY.search(rest):
                    current["seconds"] = float(body[1])
                yield current
                current = None
    if current:
        yield current


# A condition must be observed and have a corresponding review on the same attempt.
ROAD = "自然地獄開路抵達且有站位"
TREK = "夜行應完成導航且伺服器位置進入四格內"
RISKS = [
    ("開路時終點未載入", "nether_road_sample", r"targetLoadedAtStart=false", ROAD),
    ("部分路徑", "nether_road_sample", r"\bpartial=[1-9]", ROAD),
    ("危險重算", "nether_road_sample", r"\bhazardReplans=[1-9]", ROAD),
    ("部分路徑與危險重算同趟出現", "nether_road_sample", r"partial=[1-9]\d* hazardReplans=[1-9]", ROAD),
    ("單次回程", "nether_road_sample", r"command=goto ", "自然地獄單次回程抵達且有站位"),
    ("前期夜行交戰", "open_early_trek", r"engaged=true", TREK),
    ("山地夜行交戰", "hills_geared_trek", r"engaged=true", TREK),
    ("森林題伏擊交戰", "forest_geared_ambush", r"engaged=true", "自然伏擊應存活"),
    ("山地題伏擊交戰", "hills_early_ambush", r"engaged=true", "自然伏擊應存活"),
]


def risk_result(sample, pattern, assertion):
    if not sample["data"] or sample["outcome"] == "未完成":
        return "證據不足"
    if not any(re.search(pattern, x) for x in sample["data"]):
        return "未觀察到"
    outcomes = [status for label, status, _ in sample["reviews"] if label == assertion]
    if not outcomes:
        return "觸發未核對"
    return "未達" if "fail" in outcomes else "達成"


def observe(runs):
    rows, gaps = [], []
    for run in runs:
        for log in run.get("logs", [run["log"]]):
            path = Path(log)
            if not path.is_file():
                gaps.append("缺紀錄 " + log)
                continue
            result = Results(path)
            if not result.complete or result.errors and result.started:
                gaps.append("紀錄不完整 " + log)
            for sample in samples(path):
                row = dict(sample, log=log, rate=run["rate"])
                if sample["outcome"] == "未完成":
                    gaps.append("缺少結束證據 " + sample["case"])
                rows.append(row)
    return rows, gaps
