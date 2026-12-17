"""Which game-test cases a change under src/gametest touches, read from the Java source before and after.

A case is registered as `arena.test("name", body)`, `arena.continues("name", body)` or `suite.run("name", body)`.
A case registered with `continues` picks up the state the case before it leaves, so it runs whenever that case
does, and when that case is deleted. The file is cut into the members of its top-level class; comments, whitespace and imports are ignored. A changed member belongs to
the cases whose registration names it, or to the cases of the one member that calls it. Anything else
answers None: a member several members call, one no case reaches, one named in another test file, the
registering method outside its registrations, the class header, a file with no registrations, a new or
deleted file. None means the caller runs the full regression.
"""
import re

REGISTER = re.compile(r"\b\w+\s*\.\s*(test|continues|run)\s*\(\s*\"(\w+)\"\s*,")
TOKEN = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])*\'|\w+|\S')
TYPE = re.compile(r"\b(?:class|interface|enum|record)\s+(\w+)")
ANNOTATION = re.compile(r"@\w+(?:\.\w+)*(?:\s*\([^()]*\))?")
IMPORT = re.compile(r"\bimport\s+(?:static\s+)?[\w.*]+\s*;")
# Case lists that -PtestCase=@name expands; an entry added to one names a case to run.
REGISTRIES = ("NavAcceptance.java", "TaskAcceptance.java")


def _blank(chars, begin, end):
    for i in range(begin, end):
        if chars[i] != "\n":
            chars[i] = " "


def lex(text):
    """(code, bare), both as long as text: comments blanked in both, literal contents also blanked in bare."""
    code, bare = list(text), list(text)
    i, n = 0, len(text)
    while i < n:
        if text.startswith("//", i):
            j = text.find("\n", i)
            j = n if j < 0 else j
            _blank(code, i, j)
            _blank(bare, i, j)
        elif text.startswith("/*", i):
            j = text.find("*/", i + 2)
            j = n if j < 0 else j + 2
            _blank(code, i, j)
            _blank(bare, i, j)
        elif text.startswith('"""', i):
            j = text.find('"""', i + 3)
            j = n if j < 0 else j + 3
            _blank(bare, i + 3, j - 3)
        elif text[i] in "\"'":
            j = i + 1
            while j < n and text[j] != text[i] and text[j] != "\n":
                j += 2 if text[j] == "\\" else 1
            j = min(j + 1, n)
            _blank(bare, i + 1, j - 1)
        else:
            j = i + 1
        i = j
    return "".join(code), "".join(bare)


def normalize(code):
    return " ".join(TOKEN.findall(code))


def _closing(bare, i):
    """Index just past the bracket that closes the one at i."""
    depth = 0
    for j in range(i, len(bare)):
        if bare[j] in "([{":
            depth += 1
        elif bare[j] in ")]}":
            depth -= 1
            if depth == 0:
                return j + 1
    return len(bare)


def _name(head):
    head = ANNOTATION.sub(" ", head)
    kind = TYPE.search(head)
    if kind:
        return kind[1]
    cut = re.split(r"[{;=]", head, maxsplit=1)[0]
    method = re.search(r"(\w+)\s*\(", cut)
    if method:
        return method[1]
    words = re.findall(r"\w+", cut)
    return words[-1] if words and words[-1] != "static" else "<initializer>"


class Source:
    """One Java file: its top-level members by name, its case registrations and the text outside both."""

    def __init__(self, text):
        self.code, self.bare = lex(text)
        found = TYPE.search(self.bare)
        if not found:
            raise ValueError("no type declaration")
        start = self.bare.index("{", found.end()) + 1
        self.close = _closing(self.bare, start - 1) - 1
        self.spans = {}
        begin = start
        i = start
        while i < self.close:
            ch = self.bare[i]
            if ch in "([":
                i = _closing(self.bare, i)
                continue
            if ch == "{":
                end = _closing(self.bare, i)
                head = re.sub(r"\([^()]*\)", "", self.bare[begin:i])
                if "=" in head:
                    i = end
                    continue
                self._add(begin, end)
                begin = i = end
                continue
            if ch == ";":
                self._add(begin, i + 1)
                begin = i + 1
            i += 1
        self.registrations = {}
        self.continued = set()
        for match in REGISTER.finditer(self.code):
            if self.bare[match.start():match.end()].count("(") != 1:
                continue
            end = _closing(self.bare, self.bare.index("(", match.start()))
            rest = re.match(r"\s*;", self.bare[end:])
            self.registrations[match[2]] = (match.start(), end + (rest.end() if rest else 0))
            if match[1] == "continues":
                self.continued.add(match[2])

    def _add(self, begin, end):
        if self.bare[begin:end].strip(" \t\n;"):
            self.spans.setdefault(_name(self.bare[begin:end]), []).append((begin, end))

    def _outside(self, text, spans):
        pieces, at = [], 0
        for b, e in sorted(spans):
            pieces.append(text[at:b])
            at = e
        return "".join(pieces) + text[at:]

    def header(self):
        members = [s for spans in self.spans.values() for s in spans]
        return normalize(IMPORT.sub(" ", self._outside(self.code, members)))

    def _member(self, text, name):
        regs = list(self.registrations.values())
        return " ".join(self._outside(text[b:e], [(max(rb, b) - b, min(re_, e) - b) for rb, re_ in regs
                                                  if b <= rb < e]) for b, e in self.spans.get(name, []))

    def body(self, name):
        """The member as written, minus comments, layout and the registrations inside it."""
        return normalize(self._member(self.code, name)) if name in self.spans else None

    def registration(self, case):
        b, e = self.registrations[case]
        return normalize(self.code[b:e])

    def callers(self, name):
        word = re.compile(rf"(?<![\w$]){re.escape(name)}(?![\w$])")
        cases = {c for c, (b, e) in self.registrations.items() if word.search(self.bare[b:e])}
        members = [m for m in self.spans if m != name and word.search(self._member(self.bare, m))]
        return cases, members


def _owners(src, name, others, seen=()):
    """(cases, None), or (None, why) when the member is shared or reached by no case."""
    word = re.compile(rf"(?<![\w$]){re.escape(name)}(?![\w$])")
    if any(word.search(o) for o in others):
        return None, f"{name} 也出現在別的測試檔"
    cases, members = src.callers(name)
    if len(members) > 1:
        return None, f"{name} 由 {'、'.join(sorted(members))} 共用"
    for member in members:
        if member in seen:
            return None, f"{name} 與 {member} 互相呼叫"
        more, why = _owners(src, member, others, seen + (name,))
        if more is None:
            return None, why
        cases = cases | more
    if not cases:
        return None, f"{name} 不屬於任何情境"
    return cases, None


def _followers(src, cases):
    """Cases registered with `continues` right after one of `cases`, following the chain."""
    found, previous = set(), None
    for case in src.registrations:
        if case in src.continued and previous in cases | found:
            found.add(case)
        previous = case
    return found - cases


def _registry(before, after):
    def skeleton(src):
        return normalize(re.sub(r'"(?:\\.|[^"\\\n])*"|,', " ", IMPORT.sub(" ", src.code)))

    if skeleton(before) != skeleton(after):
        return None, "題庫的結構有改動"
    def suites(src, name):
        """Case names per suite: a member holding several suites keys each list with an "@name" string."""
        found, key = {}, ""
        for b, e in src.spans.get(name, []):
            for s in re.findall(r'"(@?\w+)"', src.code[b:e]):
                if s.startswith("@"):
                    key = s
                found.setdefault(key, set()).add(s)
        return found

    added = set()
    for name in after.spans:
        old = suites(before, name)
        for key, cases in suites(after, name).items():
            added |= cases - old.get(key, set())
    if not added:
        return set(), "只改註解、排版或刪掉項目，不需開遊戲"
    return added, "題庫新增 " + "、".join(sorted(added))


def touched(path, before, after, others):
    """(cases, why) for one file under src/gametest; cases is None when only the full regression will do."""
    if before is None or after is None:
        return None, "新增或刪除的測試檔"
    try:
        old, new = Source(before), Source(after)
    except ValueError:
        return None, "讀不出類別"
    if path.rsplit("/", 1)[-1] in REGISTRIES:
        return _registry(old, new)
    if not old.registrations and not new.registrations:
        return None, "共用的測試程式(沒有登記情境)"
    if old.header() != new.header():
        return None, "類別宣告或檔案開頭有改動"
    common = [c for c in old.registrations if c in new.registrations]
    if common != [c for c in new.registrations if c in old.registrations]:
        return None, "情境的先後順序有改動"
    cases, notes = set(), []
    for case in new.registrations:
        if case not in old.registrations or old.registration(case) != new.registration(case):
            cases.add(case)
            notes.append(f"登記 {case}")
    gone = sorted(set(old.registrations) - set(new.registrations))
    if gone:
        notes.append("刪掉的情境 " + "、".join(gone) + " 不必跑")
        orphans = _followers(old, set(gone)) & set(new.registrations)
        if orphans:
            cases |= orphans
            notes.append("接著刪掉的情境做的 " + "、".join(sorted(orphans)))
    for name in sorted(old.spans.keys() | new.spans.keys()):
        if old.body(name) == new.body(name):
            continue
        if any(b <= rb < e for s in (old, new) for b, e in s.spans.get(name, []) for rb, _ in s.registrations.values()):
            return None, f"登記情境的 {name} 在登記以外的部分有改動"
        picked = set()
        for src in (s for s in (old, new) if name in s.spans):
            owners, why = _owners(src, name, others)
            if owners is None:
                return None, why
            picked |= owners
        picked &= set(new.registrations)
        cases |= picked
        notes.append(f"{name} → {'、'.join(sorted(picked)) or '(只屬於刪掉的情境)'}")
    if not notes:
        return set(), "只改註解、排版或 import，不需開遊戲"
    after = _followers(new, cases)
    if after:
        cases |= after
        notes.append("接著做的 " + "、".join(sorted(after)))
    return cases, "；".join(notes)
