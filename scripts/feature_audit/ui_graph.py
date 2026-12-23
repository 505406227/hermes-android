"""Resolve source-level ownership and invocation bindings from Kotlin PSI records."""

from __future__ import annotations

import bisect
from collections import Counter, defaultdict
from dataclasses import dataclass, field
import re

from ui_source import Source, digest, norm

IDENT = re.compile(r"^[A-Za-z_]\w*$")
MAX_SNIPPET = 170


def brief(code):
    line = norm(code)
    return line if len(line) <= MAX_SNIPPET else line[:MAX_SNIPPET - 1] + "…"


def type_name(value):
    """An explicit Kotlin type name, not an inferred runtime type."""
    value = value.split("<", 1)[0].rstrip("?").rsplit(".", 1)[-1]
    return value if IDENT.fullmatch(value) else ""


def receiver_name(code):
    # Preserve enough of a chain to distinguish foo.bar from baz.bar, even
    # if it follows an arbitrarily long builder with a lambda argument.
    return norm(code) if len(code) < MAX_SNIPPET else "…" + norm(code[-MAX_SNIPPET:])


def scoped_rows(source):
    """PSI reports nodes in syntax order. Spans let us recover all ancestors."""
    ancestors = []
    for row in source.rows():
        while ancestors and ancestors[-1][2] <= row[1]:
            ancestors.pop()
        yield row, ancestors
        ancestors.append(row)


@dataclass(slots=True, eq=False)
class Symbol:
    id: str
    name: str
    owner: str
    src: Source
    row: list
    enclosing: Symbol | None
    kind: str
    private: bool = False
    params: dict = field(default_factory=dict)
    types: dict = field(default_factory=dict)
    receiver: str = ""
    annotations: tuple = ()

    @property
    def composable(self):
        return "Composable" in self.annotations

    @property
    def line(self):
        return self.src.at(self.row[1])

    def record(self):
        row, src = self.row, self.src
        data = dict(id=self.id, file=src.path, line=self.line, end=src.at(row[2] - 1),
                    owner=self.owner, kind=self.kind, name=self.name)
        if self.enclosing:
            data["parent"] = self.enclosing.id
        if self.params:
            data["params"] = {
                name: [norm(typ), brief(src.span(start, end)), vararg]
                for name, (_, typ, start, end, vararg) in self.params.items()
            }
        if self.kind == "function":
            data.update(annotations=self.annotations, receiver=self.receiver,
                        returns=norm(row[8]), override=row[9])
        if row[0] == "T":
            data["extends"] = row[6]
        return data

    def lineage(self):
        owner = self
        while owner:
            yield owner
            owner = owner.enclosing

    def callback(self, name):
        for owner in self.lineage():
            if name in owner.params:
                typ = owner.params[name][1]
                return owner if "->" in typ or "Function" in typ else None
        return None


class Index:
    def __init__(self, sources):
        self.by_name = defaultdict(list)
        self.at = {}
        self.imports = {}
        self.packages = {}
        self.enums = defaultdict(list)
        self.enum_values = defaultdict(list)
        self.properties = defaultdict(list)
        self.lists = {}
        self.all = {}
        for source in sources:
            if source.packed:
                self._index_file(source)

    def _index_file(self, src):
        imports = self.imports[src.path] = {}
        repeated = Counter()
        stack = []
        for row in src.rows():
            kind, start, end, name = row[:4]
            while stack and stack[-1].row[2] <= start:
                stack.pop()
            enclosing = stack[-1] if stack else None
            if kind == "K":
                package = name
                self.packages[src.path] = name
                continue
            if kind == "U":
                imports[row[4] or name.rsplit(".", 1)[-1]] = name
                continue
            if kind == "E" and enclosing:
                self.enums[enclosing.name].append((row[3], src.path, src.at(start)))
                if row[4]:
                    params = self.bind(enclosing, row[4])
                    self.enum_values[f"{enclosing.name}.{name}"].append({
                        (params[i] if params else key or f"#{i}"): brief(src.span(a, b))
                        for i, (key, a, b, _) in enumerate(row[4])
                    })
            if kind == "D" and enclosing:
                typ = type_name(row[4])
                if typ:
                    enclosing.types[name] = typ
            if kind == "C" and enclosing and enclosing.kind == "property" and enclosing.row[5] == start:
                self.lists[enclosing.id] = (name, [(a, b) for _, a, b, _ in row[6]])
            if kind not in ("T", "F", "D", "E") or (kind == "D" and row[7]):
                continue
            name = name or ("<object>" if kind == "T" else "<anonymous>")
            parent = enclosing.owner if enclosing else package
            if not enclosing and kind in ("F", "D"):
                parent += "." + src.path.rsplit("/", 1)[-1][:-3] + "Kt"
            owner = parent + "." + name
            params = {p[0]: p for p in row[5]} if kind in ("T", "F") else {}
            receiver = norm(row[7]) if kind == "F" else ""
            signature = [owner, receiver, *(norm(p[1]) for p in params.values())]
            base = digest(src.path, kind, *signature)
            repeated[base] += 1
            sid = "s-" + base + (f"-{repeated[base]}" if repeated[base] > 1 else "")
            if sid in self.all:
                raise ValueError(f"Duplicate declaration {sid} at {src.path}:{src.at(start)}")
            decl = {"F": "function", "D": "property", "E": "constant", "T": "type"}[kind]
            if kind == "T":
                decl = row[7]
            symbol = Symbol(sid, name, owner, src, row, enclosing, decl,
                            row[4] if kind in ("T", "F") else False, params,
                            {p[0]: type_name(p[1]) for p in params.values()}, receiver,
                            tuple(row[6]) if kind == "F" else ())
            if kind == "D":
                self.properties[name].append(symbol)
            self.all[sid] = symbol
            self.at[src.path, start, kind] = symbol
            if kind in ("T", "F"):
                self.by_name[name].append(symbol)
            stack.append(symbol)

    @staticmethod
    def bind(symbol, args, reference=False):
        if reference:
            return []
        params = list(symbol.params)
        position = 0
        names = []
        for name, start, end, trailing in args:
            if trailing and params:
                name = params[-1]
            if not name:
                if position >= len(params):
                    return None
                name = params[position]
                if not symbol.params[name][4]:
                    position += 1
            elif position < len(params) and params[position] == name:
                # Kotlin permits a positional argument after a named argument
                # that occupied its declared position.
                position += 1
            if name not in symbol.params or (name in names and not symbol.params[name][4]):
                return None
            names.append(name)
        for p, (_, _, start, _, vararg) in symbol.params.items():
            if p not in names and start < 0 and not vararg:
                return None
        return names

    def resolve(self, call):
        """Resolve explicit receivers and lexical functions; keep tied overloads."""
        name = call.name
        owner = call.owner
        imports = self.imports[call.src.path]
        if owner and not call.receiver and call.kind != "R" and owner.callback(name):
            return "parameter", [], []
        imported = imports.get(name)
        if imported and not imported.startswith("app.hermes."):
            return "import", [], []
        if imported:
            name = imported.rsplit(".", 1)[-1]
        if name not in self.by_name:
            return "external-or-unresolved", [], []
        receiver = call.receiver.rsplit(".", 1)[-1].strip("?!")
        chain = list(owner.lineage()) if owner else []
        bound = next((m.types[receiver] for m in chain if m.types.get(receiver)), None)
        if receiver and not bound and receiver[0].isupper():
            bound = receiver
        viable = []
        for option in self.by_name[name]:
            if option.private and option.src.path != call.src.path:
                continue
            obj = option.enclosing
            if not obj:
                pkg = self.packages[option.src.path]
                if imported and imported != f"{pkg}.{name}":
                    continue
                if not imported and self.packages[call.src.path] != pkg and pkg not in imports.values():
                    continue
            if obj and obj.kind == "function" and obj not in chain:
                continue
            if obj and obj.kind in {"class", "object", "enum"} and obj not in chain:
                if not bound or obj.name != bound:
                    if not imported or not imported.endswith(f".{obj.name}.{name}"):
                        continue
            if call.receiver and not obj and not option.receiver and not imported:
                if not option.owner.startswith(call.receiver + "."):
                    continue
            names = self.bind(option, call.arguments, call.kind == "R")
            if names is not None:
                viable.append((option, names))
        local = [v for v in viable if v[0].src.path == call.src.path and v[0].private]
        viable = local or viable
        if not viable:
            return "unresolved-receiver", [], []
        matches = [v[0] for v in viable]
        if len(matches) != 1:
            return "overload", matches, []
        return "lexical", matches, viable[0][1]


@dataclass(slots=True, eq=False)
class Call:
    id: str
    owner: Symbol | None
    src: Source
    kind: str
    name: str
    receiver: str
    start: int
    end: int
    arguments: list
    parent: Call | None
    guards: list
    resolution: str = ""
    matches: list = field(default_factory=list)
    slots: list = field(default_factory=list)

    @property
    def line(self):
        return self.src.at(self.start)

    @property
    def code(self):
        return self.src.span(self.start, self.end)

    @property
    def display(self):
        return (self.receiver + "." if self.receiver else "") + self.name

    @property
    def signature(self):
        return self.owner.owner if self.owner else "<file>"

    def params(self):
        for i, (key, a, b, trailing) in enumerate(self.arguments):
            alias = self.slots[i] if self.slots else key or ("trailing" if trailing else f"#{i}")
            yield alias, a, b

    def record(self):
        row = dict(id=self.id, file=self.src.path, line=self.line, end=self.src.at(self.end - 1),
                   owner=self.signature, declaration=self.owner.id if self.owner else None,
                   control=self.name, target=self.display, resolution=self.resolution)
        if self.kind == "R":
            row["reference"] = True
        if self.parent:
            row["parent"] = self.parent.id
        if self.matches:
            row["matches"] = [s.id for s in self.matches]
        if self.arguments:
            row["args"] = [[name, self.src.at(a), self.src.at(b - 1)] for name, a, b in self.params()]
        return row

    def ancestors(self):
        current = self.parent
        while current:
            yield current
            current = current.parent


class FileGraph:
    """All edges for one file. The complete call table is streamed to JSONL."""

    def __init__(self, src, index):
        self.src = src
        self.calls = []
        self.writes = []
        self.branches = []
        self.props = []
        self.callbacks = []
        self.strings = []
        self.scopes = {}
        self.variables = defaultdict(list)
        self.if_expr = {}
        self.loops = {}
        self.edges = {}
        self.receiver_ranges = {}
        serial = Counter()
        for row, ancestors in scoped_rows(src):
            kind, start, end = row[:3]
            if kind in {"S", "M", "D", "W", "L", "Q"}:
                self.scopes[start] = next((owner for r in reversed(ancestors)
                    if r[0] in ("T", "F", "D") and (owner := index.at.get((src.path, r[1], r[0])))), None)
            if kind in {"S", "M"}:
                self.writes.append(row)
            elif kind == "D":
                self.props.append(row)
                block = next((r[2] for r in reversed(ancestors) if r[0] in {"X", "F", "T"}), len(src.text))
                self.variables[row[3]].append((row, block))
            elif kind == "A":
                self.callbacks.append(row)
            elif kind == "Q":
                self.strings.append(row)
            elif kind == "L":
                self.loops[start] = row
            elif kind == "I" and row[6] >= 0:
                self.if_expr.setdefault(brief(src.span(start, end)), []).append(row)
            elif kind == "W":
                self.branches.append(row)
            if kind not in ("C", "R"):
                continue
            owner = parent = None
            guards = []
            for source_row in reversed(ancestors):
                key, begin = source_row[:2]
                if not owner and key in ("T", "F", "D"):
                    owner = index.at.get((src.path, begin, key))
                    if owner:
                        break
                if not parent and key == "C":
                    parent = self.edges[begin, source_row[2]]
                if key == "I" and 0 <= source_row[5] <= start:
                    neg = 0 <= source_row[6] <= start
                    guards.append(("unless" if neg else "if", brief(src.span(*source_row[3:5]))))
                if key == "W" and source_row[5] <= start:
                    guards.append(("when", brief(source_row[3]), source_row[4] or ["else"]))
                if key == "L":
                    guards.append(("for", source_row[3], brief(source_row[4])))
            name = brief(row[3])
            if kind == "R":
                receiver, arguments = row[4], []
            else:
                receiver, arguments = receiver_name(src.span(row[4], row[5])), row[6]
            base = digest(owner.id if owner else src.path, kind, name, receiver)
            serial[base] += 1
            cid = f"c-{base}-{serial[base]}"
            call = Call(cid, owner, src, kind, name, receiver, start, end, arguments, parent, guards[::-1])
            call.resolution, call.matches, call.slots = index.resolve(call)
            self.calls.append(call)
            self.edges[start, end] = call
            if kind == "C":
                self.receiver_ranges[cid] = row[4], row[5]
        self.starts = [c.start for c in self.calls]
        self.write_at = [w[1] for w in self.writes]
        self.callback_at = [r[1] for r in self.callbacks]

    def variable(self, name, before):
        for row, until in reversed(self.variables.get(name, [])):
            if row[2] <= before < until:
                return row
        return None

    def callback_refs(self, start, end):
        a, b = bisect.bisect_left(self.callback_at, start), bisect.bisect_left(self.callback_at, end)
        return self.callbacks[a:b]

    def within(self, start, end):
        return self.calls[bisect.bisect_left(self.starts, start):bisect.bisect_left(self.starts, end)]

    def mutations(self, start, end):
        a, b = bisect.bisect_left(self.write_at, start), bisect.bisect_left(self.write_at, end)
        return self.writes[a:b]

    def text(self, start, end):
        return self.src.span(start, end)
