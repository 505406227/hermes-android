"""Find witnesses through callbacks, state-driven pages and declared interfaces.

The index does not resolve Kotlin data-flow, implicit conversions, or runtime dispatch.
In particular do not turn the existence (or absence) of a witness into a verdict.
"""

from __future__ import annotations

from collections import defaultdict, deque
from dataclasses import dataclass
import hashlib
import re

from matrix_index import ROOT, insist, ref


@dataclass(slots=True, frozen=True)
class Edge:
    target: str
    via: str
    kind: str


def matches_arity(decl, site):
    params = decl.get("params", {})
    args = site.get("args", ())
    required = sum(1 for _, default, variadic in params.values() if not default and not variadic)
    return (len(args) >= required and
            (len(args) <= len(params) or any(v[2] for v in params.values())) and
            all(arg == "trailing" or arg.startswith("#") or arg in params for arg, *_ in args))


def override_table(decls):
    """Keep all implementation candidates. Several implementations may be valid."""
    methods, bindings = defaultdict(list), defaultdict(list)
    for did, d in decls.items():
        if d["kind"] != "function":
            continue
        parent = decls.get(d.get("parent"))
        if parent:
            methods[parent["name"], d["name"], len(d.get("params", {}))].append(did)
    for did, d in decls.items():
        if not d.get("override"):
            continue
        for base in decls.get(d.get("parent"), {}).get("extends", []):
            name = base.split("<")[0].split(".")[-1]
            for src in methods.get((name, d["name"], len(d.get("params", {}))), ()):
                if src != did:
                    bindings[src].append(Edge(did, name, "override"))
    return bindings


def normalized(text):
    return re.sub(r"\s+|\?", "", text)


def written(text):
    m = re.match(r"^\s*([\w?.]+)\s*(?:[+\-*/]?=|\+\+|--)\s*(.*)$", text)
    return (normalized(m[1]), m[2].strip()) if m else ("", "")


def conditional(conditions, name, value):
    """State names must match exactly within the same enclosing declaration."""
    for condition in conditions:
        if len(condition) < 2:
            continue
        kind, expr = condition[:2]
        if kind == "when" and expr.strip() == name:
            values = condition[2] if len(condition) > 2 else []
            if value and value in values:
                yield "when-match"
            elif "else" in values or not value or not re.fullmatch(r'"[^"]*"|true|false|null|\w+\.\w+', value):
                yield "when-check"
        elif kind in ("if", "unless") and name in identifiers(expr):
            if expr.strip() in (name, "!" + name) and value in ("true", "false"):
                shown = (kind == "if") ^ expr.strip().startswith("!")
                if shown != (value == "true"):
                    continue
            yield "guard"


def identifiers(text):
    # Only a cue. No evaluation or background-probe assumptions.
    unquoted = re.sub(r'"[^"]*"', " ", text)
    return set(re.findall(r"\b\w+(?:\.\w+)*", re.sub(r"\s*\??\.\s*", ".", unquoted)))


def edge_path(chain):
    return " → ".join(f"{edge.via}/{edge.kind}/{edge.target}" for edge in chain)


def same_text(root, file, expected):
    """Never read a new version as if it matched frozen PSI positions."""
    path = root / file
    if not path.is_file() or not path.resolve().is_relative_to((root / "app/src").resolve()):
        return ""
    text = path.read_text(encoding="utf-8-sig")
    return text if hashlib.sha256(text.encode()).hexdigest() == expected else ""


class Trace:
    def __init__(self, inventory):
        self.inv = inventory
        self.pages = {p["id"] for p in inventory.table("pages")}
        self.paths = override_table(inventory.decls)
        self.contracts = defaultdict(set)
        for declared, expanded in self.paths.items():
            for edge in expanded:
                self.contracts[edge.target].add(declared)
        self.edges = defaultdict(list)
        self.controls = defaultdict(list)
        self.handlers = {}
        self.unresolved = defaultdict(list)
        self.page_links = defaultdict(list)
        self.watch = defaultdict(list)
        self.uncertain_keys = set()
        self.by_call = defaultdict(set)
        self.segments = {}
        self.calls = defaultdict(list)
        self.connect()
        self.dynamic_reads()

    def connect(self):
        by_name = defaultdict(list)
        for did, decl in self.inv.decls.items():
            if decl["kind"] == "function" and did not in self.pages:
                by_name[decl["name"]].append(did)
        for key, item in self.inv.services.items():
            if cid := item.get("call_id"):
                self.by_call[cid].add(key)
            elif did := item.get("declaration"):
                if item["evidence_class"] != "reference":
                    self.paths[did].append(Edge(key, did, "declared"))
        for row in self.inv.table("bindings"):
            handle = row["handler"]
            self.handlers[row["call"], handle["event"]] = (row.get("declaration"), handle)
        for page in self.inv.table("page-links"):
            if page.get("reference"):
                continue
            self.page_links[page["declaration"]].append(page)
            for name in page.get("parameters", {}):
                key = page["call"], name
                if key in self.handlers:
                    self.controls[page["page"], name].append(key)
        roots = {cid for link in self.inv.links.values() for cid in link["seeds"]}
        linked = set()
        for call in self.inv.table("calls"):
            cid, did = call["id"], call.get("declaration")
            if cid in self.by_call:
                linked.add(cid)
                for service in sorted(self.by_call[cid]):
                    item = self.inv.services[service]
                    insist(all(call.get(k) == item.get(k) for k in ("line", "file", "owner", "declaration")),
                           f"Different call id binding {cid}")
                    self.edges[cid].append(Edge(service, cid, "site"))
            options = [i for i in call.get("matches", ()) if i not in self.pages
                       and self.inv.decls[i]["kind"] == "function"]
            # PSI may bind 'client.submit()' inside 'override fun submit()' to itself.
            # Surface same-name delegations with compatible required arguments. They
            # remain explicitly uncertain and require confirmation of receiver type.
            if (did in options or call["resolution"] == "unresolved-receiver") and "." in call["target"]:
                alternatives = [i for i in by_name.get(call["control"], ()) if i != did
                                and i not in self.contracts.get(did, ()) and not self.inv.decls[i].get("override")
                                and matches_arity(self.inv.decls[i], call)]
                if len(alternatives) == 1 and (did in options or did in self.inv.decls and
                                               self.inv.decls[did].get("override")):
                    self.edges[cid].append(Edge(alternatives[0], cid, "check-receiver"))
                elif alternatives:
                    self.unresolved[did].append((cid, "receiver", alternatives))
            for candidate in options:
                if candidate != did:
                    self.edges[cid].append(Edge(candidate, cid, call["resolution"]))
            if call["resolution"] == "parameter":
                bindings = self.controls.get((did, call["control"]), [])
                self.unresolved[did].append((cid, "callback", [f"{c}.{e}" for c, e in bindings]))
            if did and self.edges.get(cid):
                self.paths[did].extend(self.edges[cid])
            if cid in roots or self.edges.get(cid):
                self.segments[cid] = (did, call["line"], call["target"])
            if did:
                self.calls[did].append(cid)
        insist(linked == self.by_call.keys(), "Unresolved network call IDs")
        for key, link in self.inv.links.items():
            insist(set(link["seeds"]) <= self.segments.keys(), f"Missing seed for {key}")
            for match in link["candidates"]:
                insist(set(match["evidence"]) <= self.by_call.get(match["path"][-1], set()), key)

    def dynamic_reads(self):
        # Only effect keys/guards can trigger immediate effects. Other conditions
        # and parameter reads are retained, without inheriting that page's buttons.
        text = ""
        file = None
        for row in self.inv.table("effects"):
            if "handler" not in row:
                continue
            did = row["declaration"]
            handle = row["handler"]
            if row["file"] != file:
                file = row["file"]
                text = same_text(ROOT, file, self.inv.hashes[file])
            identifiers_read = set()
            if text and handle.get("startOffset") is not None:
                prefix = text[:handle["startOffset"]]
                same_line = prefix.rsplit("\n", 1)[-1]
                if row["control"] in same_line:
                    identifiers_read = identifiers(same_line.rsplit(row["control"], 1)[-1])
                else:
                    self.uncertain_keys.add(row["call"])
            else:
                self.uncertain_keys.add(row["call"])
            self.watch[did].append((identifiers_read, row))

    def state(self, action):
        seen = set()
        for pair in zip(action["trace"], action["callbackPath"]):
            did, handler = self.handlers[pair]
            for entry in handler.get("writes", ()):
                name, value = written(entry)
                if not name or not did or (did, name, value) in seen:
                    continue
                seen.add((did, name, value))
                for row in self.page_links.get(did, ()):
                    sources = list(conditional(row.get("conditions", []), name, value))
                    for parameter, expression in row.get("parameters", {}).items():
                        if (row["call"], parameter) not in self.handlers and name in identifiers(expression):
                            sources.append("argument:" + parameter)
                    for kind in sources:
                        yield pair, entry, row, kind
                for keys, row in self.watch.get(did, ()):
                    if name in keys:
                        yield pair, entry, row, "effect-key"
                    for label in conditional(row.get("conditions", []), name, value):
                        yield pair, entry, row, "effect-" + label

    def seeds(self, action):
        for call in self.inv.links[action["id"]]["seeds"]:
            for edge in self.edges.get(call, ()):
                yield (edge,)
        for pair, assignment, row, kind in self.state(action):
            start = Edge(row["call"], f"{pair[0]}.{pair[1]}:{assignment}", kind)
            if "handler" in row:
                effects = [row]
            elif kind != "when-check" and not kind.startswith("argument:"):
                effects = [r for _, r in self.watch.get(row["page"], ())]
            else:
                effects = []
            for effect in effects:
                via = () if effect == row else (Edge(effect["call"], row["page"], "page-effect"),)
                for call in effect["handler"].get("calls", []):
                    for edge in self.edges.get(call, ()):
                        yield (start, *via, edge)

    def witnesses(self, seeds):
        # A shortest witness per endpoint site, with any retained branch ambiguity
        # visible in the route/callback and reverse service ledgers. No arbitrary cap.
        seen = set()
        pending = deque()
        for chain in seeds:
            target = chain[-1].target
            if target not in seen:
                pending.append(chain)
                seen.add(target)
        while pending:
            chain = pending.popleft()
            target = chain[-1].target
            if target in self.inv.services:
                yield target, chain
                continue
            for edge in self.paths.get(target, ()):
                if edge.target not in seen:
                    pending.append((*chain, edge))
                    seen.add(edge.target)
