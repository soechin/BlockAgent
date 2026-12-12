"""Read TestKit runs, including partial logs and pre-plan logs."""
from collections import Counter, defaultdict
from pathlib import Path
import re

LINE = re.compile(r"\[STDOUT\]: \[(plan|case|pass|FAIL|time|complete)\] (.*)$")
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
