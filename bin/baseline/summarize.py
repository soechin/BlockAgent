#!/usr/bin/env python3
"""把一份 ActionLog 整理成基準紀錄表要填的數字。各案例要看哪些數字見同目錄的 README.md。

用法：
  python3 bin/baseline/summarize.py                 # 開發版最新一份紀錄的最後一段
  python3 bin/baseline/summarize.py <紀錄檔或資料夾>   # 指定檔案；給資料夾就挑裡面最新的一份
  python3 bin/baseline/summarize.py --run 2          # 第 2 段(段落表見輸出開頭)
  python3 bin/baseline/summarize.py --run 2-4        # 第 2 到第 4 段合起來算(中途接手過的一輪)

一段 = AI 從開始跑到停下來(按暫停鍵、被接手、離開世界)。
"""
import argparse
import collections
import datetime
import glob
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DEV_LOGS = os.path.join(ROOT, "run", "blockagent", "logs")
SNAPSHOT = os.path.join(ROOT, "src", "test", "resources", "blockagent", "tools-snapshot.json")
TASK_EVENTS = ("task_start", "task_done", "task_failed", "task_cancelled")
with open(SNAPSHOT, encoding="utf-8") as _f:
    TOOLS = {tool["name"] for tool in json.load(_f)}
ERROR = re.compile(r"^[A-Z][A-Z_]+\b")


def newest(path):
    if os.path.isfile(path):
        return path
    files = glob.glob(os.path.join(path, "**", "*.jsonl"), recursive=True)
    if not files:
        sys.exit(f"找不到紀錄：{path}")
    return max(files, key=os.path.basename)  # 檔名是開始時間；複製過的紀錄修改時間不可靠


def load(path):
    rows = []
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            row["_t"] = datetime.datetime.fromisoformat(row["t"].replace("Z", "+00:00")).astimezone()
            rows.append(row)
    return rows


def segments(rows):
    """[(開始列, 結束列)]：session 進入 RUNNING 到離開 RUNNING(或紀錄結束)。"""
    out, start = [], None
    for i, r in enumerate(rows):
        if r.get("source") != "system" or r.get("action") != "session":
            continue
        result = r.get("result", "")
        if "-> RUNNING" in result:
            start = i
        elif result.startswith("RUNNING ->") and start is not None:
            out.append((start, i))
            start = None
    if start is not None:
        out.append((start, len(rows) - 1))
    return out


def is_call(r):
    return r.get("source") == "ai" and r.get("action") in TOOLS


def refused(r):
    result = r.get("result")
    return isinstance(result, str) and bool(ERROR.match(result)) and result.split(None, 1)[0].lower() != "ok"


def deaths(rows):
    """死亡的列：送給 AI 的 died 事件；沒有就看因死亡被取消的任務。次數以核對指令印出的為準。"""
    def died(r):
        return re.search(r"\bdied\b", str(r.get("result", ""))) is not None
    return [r for r in rows if r.get("action") == "events_delivered" and died(r)] \
        or [r for r in rows if r.get("action") == "task_cancelled" and died(r)]


def short(value, width):
    text = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False)
    text = text.replace("\n", " ")
    return text if len(text) <= width else text[: width - 1] + "…"


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("path", nargs="?", default=DEV_LOGS)
    ap.add_argument("--run", help="段落編號或範圍，例如 3 或 2-4；預設最後一段")
    ap.add_argument("--width", type=int, default=150, help="每列最多顯示幾個字")
    args = ap.parse_args()

    path = newest(args.path)
    rows = load(path)
    segs = segments(rows)
    print(f"紀錄：{os.path.relpath(path)}　共 {len(rows)} 列")
    if not segs:
        sys.exit("這份紀錄裡 AI 沒有開始跑過。")

    print("\n段落")
    for n, (a, b) in enumerate(segs, 1):
        calls = sum(1 for r in rows[a:b + 1] if is_call(r))
        secs = (rows[b]["_t"] - rows[a]["_t"]).total_seconds()
        print(f"  {n:>2}. {rows[a]['_t']:%H:%M:%S}–{rows[b]['_t']:%H:%M:%S}　{secs / 60:5.1f} 分　工具呼叫 {calls:>3}　結束：{short(rows[b].get('result', '紀錄結束'), 40)}")

    if args.run:
        lo, _, hi = args.run.partition("-")
        lo, hi = int(lo), int(hi or lo)
    else:
        lo = hi = len(segs)
    if not (1 <= lo <= hi <= len(segs)):
        sys.exit(f"--run 要在 1 到 {len(segs)} 之間")
    a, b = segs[lo - 1][0], segs[hi - 1][1]
    part = rows[a:b + 1]
    t0 = part[0]["_t"]

    calls = [r for r in part if is_call(r)]
    by_tool = collections.Counter(r["action"] for r in calls)
    bad = [r for r in calls if refused(r)]
    tasks = collections.Counter(r["action"] for r in part if r.get("source") == "ai" and r.get("action") in TASK_EVENTS)
    takeovers = [r for r in part if r.get("source") == "user" and r.get("action") != "toggle"]
    reflexes = collections.Counter(r["action"] for r in part if r.get("source") == "reflex" and r["action"].endswith("_start"))
    died = deaths(part)

    label = f"第 {lo} 段" if lo == hi else f"第 {lo}–{hi} 段"
    print(f"\n{label}　{t0:%Y-%m-%d %H:%M:%S} 起　{(part[-1]['_t'] - t0).total_seconds() / 60:.1f} 分")
    print(f"  工具呼叫 {len(calls)}　當下被拒 {len(bad)}")
    print("  各工具　" + "　".join(f"{k} {v}" for k, v in by_tool.most_common()))
    print(f"  背景任務　啟動 {tasks['task_start']}　完成 {tasks['task_done']}　失敗 {tasks['task_failed']}　取消 {tasks['task_cancelled']}")
    print(f"  玩家接手 {len(takeovers)}　死亡(約) {len(died)}　反射 " + ("　".join(f"{k[:-6]} {v}" for k, v in reflexes.most_common()) or "0"))

    print("\n依序(＋秒　來源　動作　參數 → 結果)")
    for r in part:
        src, action = r.get("source"), r.get("action")
        if src == "system" and action != "session":
            continue
        if src == "reflex" and not action.endswith("_start"):
            continue
        mark = "✗" if (is_call(r) and refused(r)) or action == "task_failed" else " "
        args_text = short(r["args"], args.width // 2) if "args" in r else ""
        result = short(r.get("result", ""), args.width)
        print(f" {mark}+{(r['_t'] - t0).total_seconds():6.0f}  {src:<6} {action:<16} {args_text}{' → ' if args_text else ''}{result}")


if __name__ == "__main__":
    main()
