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
    return dict(cases=cases, groups=suites(), risks=RISKS, tools=tools, goals=goals,
                safety={x["guarantee"]: x["expect"] for x in safety}, regressions=REGRESSIONS)


def offline_results(folder):
    """Collect JUnit outcomes only after a successful Gradle verification, before any further run."""
    result, totals = {}, {}
    for file in folder.glob("TEST-*.xml"):
        for case in ET.parse(file).iter("testcase"):
            key = case.get("classname").split(".")[-1] + "." + case.get("name").removesuffix("()")
            status = next((s for s in ("failure", "error", "skipped") if case.find(s) is not None), "pass")
            # Parameterized methods can have the same display name. Count every invocation,
            # but keep the individual mapping ambiguous instead of choosing one of them.
            counts = totals.setdefault(key.split(".", 1)[0], {"passed": 0, "total": 0})
            counts["total"] += 1
            counts["passed"] += status == "pass"
            result[key] = status if key not in result else "ambiguous"
    return result, totals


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
        if current and "[STDOUT]: [village-trip] " in line:
            current["data"].append("village-trip " + line.split("[village-trip] ", 1)[1])
            continue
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


# None denotes a mandatory check in the case itself. Review labels identify individual optional outcomes.
ROAD = "自然地獄開路抵達且有站位"
TREK = "夜行應完成導航且伺服器位置進入四格內"
RISKS = [
    ("天然鐵礦採集與返回", "mine_natural_return", r"natural iron seed=", None),
    ("接手後重種與實收", "harvest_resumes_after_takeover", r"replanted=\d+ stored=", None),
    ("跟隨轉彎與停止", "follow_turn_and_stop", r"follow target=.*serverDistance=", None),
    ("村莊與野外往返", "village_and_wild_round_trips", r"village-trip ", "村莊與野外每趟應抵達指定範圍"),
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
    if assertion is None:
        return "達成" if sample["outcome"] == "通過" else "觸發未核對"
    outcomes = [status for label, status, _ in sample["reviews"] if label == assertion]
    if sample["case"] == "village_and_wild_round_trips" and len(outcomes) != sum(
            s.startswith("village-trip ") for s in sample["data"]):
        return "觸發未核對"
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
            if not result.complete or (result.errors and result.started):
                gaps.append("紀錄不完整 " + log)
            for sample in samples(path):
                row = dict(sample, log=log, rate=run["rate"])
                if sample["outcome"] == "未完成":
                    gaps.append("缺少結束證據 " + sample["case"])
                rows.append(row)
    return rows, gaps


def capture(entry, data):
    """Freeze the test scope at execution time. Later reviews must not use newer source or JUnit XML."""
    rows, gaps = observe(entry["runs"])
    retry, retry_gaps = observe(entry["retry"])
    gaps.extend(retry_gaps)
    planned = expected(entry["cases"], data)
    absent = set(planned) - {r["case"] for r in rows}
    if absent and entry["offline"] is not False:
        gaps.append("漏跑 " + "、".join(sorted(absent)))
    for run in entry["runs"] + entry["retry"]:
        gaps.extend(run["errors"])
    for run in entry["runs"]:
        for name in run["failed"]:
            if not any(x["case"] == name and x["outcome"] != "未完成" for x in retry):
                gaps.append("缺少重跑 " + name)
    entry.update(expected=planned, attempts=rows, retries=retry, gaps=gaps)


def summary(history, accepted, verdict):
    """Generate from the recorded snapshot. Unknown formats cannot borrow current evidence."""
    first = history[0]
    if "catalog" not in first:
        return "# 歷史驗證\n\n缺少當時的版本或題庫快照，無法判斷本版覆蓋。\n"
    data = first["catalog"]
    lines = ["# 驗收報告", "", "## 驗收結論", "", "可以驗收" if accepted else "還不能驗收",
             "", "程式碼覆蓋率未量測。Baseline AI 未執行。代表結果不涵蓋工具所有參數或所有玩法。",
             "", "~~~text", *verdict, "~~~"]
    offline = first.get("offline_tests", {})
    for number, entry in enumerate(history, 1):
        rows, retries = entry["attempts"], entry["retries"]
        observed = {x["case"] for x in rows}
        scope = set(entry["expected"])
        gaps = entry["gaps"]
        lines.extend(["", f"## 第 {number} 輪", "", entry["version"], "", entry["command"],
                      "", f"應跑 {len(scope)} 題，首次開始 {len(observed)} 題，診斷重跑 {len(retries)} 次。"
                      f"本輪耗時 {entry['seconds']} 秒。", "",
                      "未選 " + ("、".join(sorted(data["cases"].keys() - scope)) or "無"),
                      "", *["- " + gap for gap in gaps], "", "### 選題依據", "",
                      *["- " + why for why in entry["reasons"]], "", "應跑清單 " + ("、".join(sorted(scope)) or "無")])
        if number == 1:
            totals = first.get("offline_totals", {})
            if totals:
                runs = sum(c["total"] for c in totals.values())
                held = sum(c["passed"] for c in totals.values())
                lines.append(f"\nJUnit 執行 {runs} 次，通過 {held} 次。重名的參數化案例逐次計入，單例對照標為 ambiguous。")
            lines.extend(["", "### 功能代表結果(首次)", ""])
            mapped = {t for g in data["goals"] if g["location"] for t in g["tools"]}
            lines.append(f"工具入口 {len(data['tools'])} 個，有對應情境 {len(mapped)} 個。"
                         "只顯示整題結果，分支命中另查斷言。")
            passed = 0
            for goal in data["goals"]:
                name = goal["case"]
                matching = [r for r in rows if r["case"] == name]
                status = "缺測" if not goal["location"] else "未執行"
                if matching and goal["location"]:
                    status = "證據不足" if gaps else "通過"
                    if any(x["outcome"] != "通過" for x in matching):
                        status = "失敗或未完成"
                    elif any(s == "fail" for x in matching for _, s, _ in x["reviews"]):
                        status = "必審未達"
                passed += status == "通過"
                lines.append(f"- {status}　{' '.join(goal['tools'])}　{goal['goal']}　{name}　{goal['location']}")
            lines.extend(["", f"共 {len(data['goals'])} 項代表結果，首次整題通過 {passed} 項。",
                          "", "### 安全與缺陷", "", "離線紀錄按 JUnit 類別列出，未執行改壞檢查時不推定攔截能力。"])
            for goal, classes in data["safety"].items():
                counts = []
                for cls in classes:
                    hits = totals.get(cls)
                    counts.append(f"{cls} 通過 {hits['passed']}/{hits['total']}" if hits else cls + " 無紀錄")
                lines.append(f"- {goal}　" + ("、".join(counts) or "未指定測試類別"))
            for goal, key in data["regressions"].items():
                lines.append(f"- {goal}　{key}　{offline.get(key, '無紀錄')}")
        lines.extend(["", "### 情境與樣本", "", "依同一次執行的觀察與核對統計，缺資料時不推定條件成立。"])
        checked = 0
        risks = data.get("risks", RISKS)
        for label, case, pattern, assertion in risks:
            outcomes = [risk_result(row, pattern, assertion) for row in rows + retries if row["case"] == case]
            count = outcomes.count("達成") + outcomes.count("未達")
            checked += count > 0
            lines.append(f"- {label}　樣本 {len(outcomes)}，命中且核對 {count}，" + ("、".join(outcomes) or "未執行"))
        lines.append(f"\n列管 {len(risks)} 種條件，命中且核對 {checked} 種。")
        lines.extend(["", "### 逐次執行與核對", ""])
        for stage, attempts in (("執行", rows), ("診斷重跑", retries)):
            for row in attempts:
                lines.append(f"- {stage} {row['key']}　{row['outcome']}　{row['rate']} tick/s　"
                             f"{row['log']}:{row['line']}")
                for check, status, line in row["reviews"]:
                    lines.append(f"  - L{line} {status} {check}")
                for detail in row["data"]:
                    if detail.startswith(("seed=", "sample version=", "trek=", "replay ", "command=", "return ",
                                          "horizontal=", "roadSearches=", "damageTenths=", "village-trip ",
                                          "natural iron seed=", "follow target=", "replanted=")):
                        lines.append("  - " + detail)
        lines.extend(costs(rows, retries))
    return "\n".join(lines) + "\n"


def costs(rows, retries):
    """Sum measured test bodies, not concurrent wall time. Rank the largest contributors first."""
    totals = {}
    for retry, samples_ in ((False, rows), (True, retries)):
        for row in samples_:
            item = totals.setdefault((row["case"], row["rate"]), [0, 0, 0, 0.0])
            item[0] += 1
            item[1] += retry
            if "seconds" in row:
                item[2] += 1
                item[3] += row["seconds"]
    if not totals:
        return []
    lines = ["", "### 執行成本", "",
             "依情境本體累計秒數排序。排除未取得的計時，不含建世界、收拾與啟動。分片可同時執行，合計非等候時間。",
             "", "|情境|設定 tick/s|樣本|含診斷重跑|有計時|累計秒|", "|---|---:|---:|---:|---:|---:|"]
    for (name, rate), (n, retried, timed, total) in sorted(totals.items(), key=lambda x: -x[1][3]):
        elapsed = f"{total:.2f}" if timed else "未知"
        lines.append(f"|{name}|{rate}|{n}|{retried}|{timed}|{elapsed}|")
    return lines
