"""Read TestKit runs, including partial logs and pre-plan logs."""
from collections import Counter, defaultdict
from pathlib import Path
import re

LINE = re.compile(r"\[STDOUT\]: \[(plan|case|pass|FAIL|time|complete|settle-timeout|review)\] (.*)$")
# TestKit.review prints the assertion's fixed name, then this and the detail when it did not hold.
REVIEW = re.compile(r"^(\w+)(?:#\d+/\d+)? (ok|fail) (.*?)(?: :: (.*))?$")
# TestKit marks the timeouts its own self-test makes on purpose.
SIMULATED = " simulated=true"
TAG = re.compile(r"^(\w+)(?:#(\d+)/(\d+))?")
BODY = re.compile(r"\bbody=([\d.]+)s")


class Results:
    def __init__(self, log):
        self.requested = Counter()
        self.started = Counter()
        self.passed = Counter()
        self.failed = defaultdict(list)
        self.bodies = defaultdict(list)
        self.complete = False
        self.planned = False
        self.errors = []
        # Cases whose task or reflex would not stop at cleanup (the world was discarded); not failures.
        self.settle_timeouts = []
        # Must-review assertions that ran, per case: (held, name, detail); they never fail the case.
        self.reviews = defaultdict(list)
        active = {}
        for line in Path(log).read_text(encoding="utf-8", errors="replace").splitlines():
            match = LINE.search(line)
            if not match:
                continue
            kind, rest = match.groups()
            if kind == "plan":
                count, names = rest.split(" ", 1)
                self.planned = True
                for name in names.split(","):
                    self.requested[name] += int(count)
                continue
            if kind == "complete":
                self.complete = True
                continue
            if kind == "settle-timeout":
                if not rest.endswith(SIMULATED):
                    self.settle_timeouts.append(rest)
                continue
            if kind == "review":
                found = REVIEW.match(rest)
                if found:
                    self.reviews[found[1]].append((found[2] == "ok", found[3], found[4] or ""))
                continue
            tag = TAG.match(rest)
            if not tag:
                continue
            name, _, total = tag.groups()
            key = tag.group()
            if kind == "case":
                self.started[name] += 1
                if not self.planned:
                    self.requested[name] = max(self.requested[name], int(total or 1), self.started[name])
                active[key] = None
            elif key in active:
                if kind == "pass":
                    active[key] = True
                elif kind == "FAIL" and rest.startswith(key + "："):
                    active[key] = False
                    self.failed[name].append(rest.split("：", 1)[1])
                elif kind == "time":
                    if active.pop(key):
                        self.passed[name] += 1
                    if body := BODY.search(rest):
                        self.bodies[name].append(float(body[1]))
        for name in self.requested.keys() | self.started.keys():
            if self.requested[name] != self.started[name] or self.finished(name) != self.started[name]:
                self.errors.append(name)
        if active or not self.started or self.planned and not self.complete:
            self.errors.append("未收到完整測試紀錄")

    def finished(self, name):
        return self.passed[name] + len(self.failed.get(name, []))
