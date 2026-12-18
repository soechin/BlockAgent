"""The long-term record of must-review assertions: one JSON line per sample, shared by every worktree of this repository.

`bin/verify` and `bin/flaky-rate` append what each game run measured; `bin/verify review` appends the review of a
failure. The file lives under the git common directory, so it is not committed, survives `./gradlew clean` and is the
same file from every worktree. BLOCKAGENT_LEDGER names another file.
"""
from collections import Counter, defaultdict
import json
from math import comb
import os
from pathlib import Path
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
# The cleanup of a case counts as one must-review assertion (TestKit prints [settle-timeout] when it does not hold).
SETTLES = "收拾時任務與反射 5 秒內停下"
# How many of the latest samples are compared with the ones before them. A design choice: fewer reacts to noise,
# more takes longer to show a drop.
RECENT = 30
# A drop is flagged when chance alone would give one this large less often than this (one-sided Fisher exact test).
CHANCE = 0.05


def _git(*args):
    return subprocess.run(["git", *args], cwd=ROOT, capture_output=True, text=True).stdout.strip()


def path():
    named = os.environ.get("BLOCKAGENT_LEDGER")
    if named:
        return Path(named)
    common = Path(_git("rev-parse", "--git-common-dir"))
    return (common if common.is_absolute() else ROOT / common) / "blockagent-verify" / "ledger.jsonl"


def stamp(source, rate):
    """What every sample of one game run shares: when, which commit, whether the tree had uncommitted changes."""
    return dict(time=time.strftime("%Y-%m-%dT%H:%M:%S"), commit=_git("rev-parse", "--short", "HEAD"),
                dirty=bool(_git("status", "--porcelain", "--untracked-files=no")), source=source, rate=rate)


def samples(reviews, passed, settle_timeouts, shared):
    """Rows for one run: each must-review assertion that ran, and each case's cleanup."""
    rows = [dict(shared, case=case, assertion=what, ok=held, count=1) for case, found in sorted(reviews.items()) for held, what, _ in found]
    stuck = Counter(line.split(" ", 1)[0] for line in settle_timeouts)
    for case, count in sorted(passed.items()):
        if count - stuck[case] > 0:
            rows.append(dict(shared, case=case, assertion=SETTLES, ok=True, count=count - stuck[case]))
    rows += [dict(shared, case=case, assertion=SETTLES, ok=False, count=count) for case, count in sorted(stuck.items())]
    return rows


def append(rows, file=None):
    if not rows:
        return
    file = file or path()
    file.parent.mkdir(parents=True, exist_ok=True)
    with file.open("a", encoding="utf-8") as out:
        out.write("".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows))


def read(file=None):
    file = file or path()
    if not file.is_file():
        return []
    return [json.loads(line) for line in file.read_text(encoding="utf-8").splitlines() if line.strip()]


def drop_chance(recent_ok, recent, earlier_ok, earlier):
    """How often chance alone puts this few passes or fewer among the recent samples (one-sided Fisher exact test)."""
    total, passes = recent + earlier, recent_ok + earlier_ok
    ways = comb(total, recent)
    return sum(comb(passes, k) * comb(total - passes, recent - k) for k in range(max(0, recent - (total - passes)), recent_ok + 1)) / ways


def history(rows, names=None, dirty=False):
    """A Markdown table, one row per must-review assertion, worst recent rate first; cleanups that never failed are left out."""
    runs, verdicts = defaultdict(list), defaultdict(Counter)
    for row in rows:
        key = row["case"], row["assertion"]
        if names and row["case"] not in names:
            continue
        if "verdict" in row:
            verdicts[key][row["verdict"]] += 1
        elif dirty or not row.get("dirty"):
            runs[key] += [(row["time"], row["ok"])] * row.get("count", 1)
    lines = []
    for (case, assertion), found in runs.items():
        found.sort()
        oks = [ok for _, ok in found]
        if assertion == SETTLES and all(oks):
            continue
        recent, earlier = oks[-RECENT:], oks[:-RECENT]
        note = ""
        if earlier and sum(recent) / len(recent) < sum(earlier) / len(earlier):
            chance = drop_chance(sum(recent), len(recent), sum(earlier), len(earlier))
            note = f"退化(碰巧的機率 {chance:.3f})" if chance < CHANCE else "比先前低，樣本還分不出來"
        last = next((when[:10] for when, ok in reversed(found) if not ok), "—")
        reviewed = "、".join(f"{k} {n}" for k, n in verdicts[case, assertion].most_common()) or "—"
        lines.append((sum(recent) / len(recent), case, assertion,
                      f"| `{case}` | {assertion} | {sum(oks)}/{len(oks)} | {sum(recent)}/{len(recent)} | "
                      f"{f'{sum(earlier)}/{len(earlier)}' if earlier else '—'} | {last} | {reviewed} | {note} |"))
    head = [f"| 情境 | 必審斷言 | 全部 | 最近 {RECENT} 次 | 之前 | 最後不成立 | 歷次審查 | |", "|---|---|---|---|---|---|---|---|"]
    return "\n".join(head + [line for *_, line in sorted(lines)])
