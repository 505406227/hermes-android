"""Validate the disposable static network inventory, with an optional matching UI crosswalk.

The crosswalk follows exact call IDs and unambiguous lexical calls. It is a review
aid, never a conclusion that an action is local, executable or verified.
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict, deque
import json
from pathlib import Path
import re

from service_inventory import BASE, checksum, records
from service_python import route_key
from ui_source import ROOT


def require(value, message):
    if not value:
        raise ValueError(message)


def items(path, key="id"):
    result = {}
    for row in records(path):
        token = row[key]
        require(token not in result, f"Duplicate {token} in {path.name}")
        result[token] = row
    return result


def save(root, name, entries):
    require(root.resolve().is_relative_to((ROOT / "build").resolve()), "Write only to build/")
    dest = root / ("service-" + name + ".jsonl")
    tmp = dest.with_suffix(".partial")
    require(not dest.is_symlink() and not tmp.is_symlink(), "Linked output")
    with tmp.open("w", encoding="utf-8", newline="\n") as stream:
        for row in entries:
            stream.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")
    tmp.replace(dest)


def protocol(row, handler=False):
    if handler:
        return ("RPC " + row["endpoint"]) if row["operation"] == "RPC" else route_key(
            row["operation"], row["endpoint"])
    sid = row["service_id"]
    if sid.startswith("hermes.rpc."):
        return "RPC " + row["operation"]
    if sid.startswith("hermes.ws."):
        return route_key("WS", row["endpoint"])
    return route_key(row["operation"], row["endpoint"])


def check(folder):
    state, = records(folder / "service-manifest.jsonl")
    require(state["scope"] == "android+runtime", "Expected Android and runtime evidence")
    counts = state["counts"]
    for key, expected in counts.items():
        with (folder / f"service-{key}.jsonl").open("rb") as stream:
            require(sum(1 for _ in stream) == expected, f"Count mismatch for {key}")
    require(not counts["review"], "Review service-review.jsonl before interpreting results")
    files = items(folder / "service-files.jsonl", "file")
    hashes = {path: r["sha256"] for path, r in files.items()}
    for file, row in files.items():
        require(not re.search(r"(^[./\\]|^[A-Za-z]:|\\|/\.\./)", file), f"Non-repository path {file}")
        require(re.fullmatch("[0-9a-f]{64}", row["sha256"]), f"Missing hash {file}")
        if "total_calls" in row:
            require(row["calls"] == row["total_calls"], f"Partial AST walk for {file}")
    require(checksum(hashes.items()) == state["inputDigest"], "Evidence manifest and inputs diverged")
    android = {file: hashes[file] for file, row in files.items() if row["scope"] == "production"}
    require(checksum(android.items()) == state["sourceDigest"], "Mismatched Android input")
    for prefix, field in (("upstream/", "upstream_files"), ("connector/", "connector_files")):
        require(sum(file.startswith(prefix) for file in files) == state[field], "Unexpected " + prefix + " size")
    rows = items(folder / "service-calls.jsonl")
    policies = items(folder / "service-policies.jsonl", "policy")
    catalog = items(folder / "service-catalog.jsonl", "service_id")
    by_service = Counter(row["service_id"] for row in rows.values())
    require(by_service == Counter({k: v["records"] for k, v in catalog.items()}), "Service roll-up differs")
    require(Counter(r["kind"] for r in rows.values()) == state["kinds"], "Kind roll-up differs")
    require(Counter(r["evidence_class"] for r in rows.values()) == state["evidence"], "Type roll-up differs")
    edges = defaultdict(lambda: defaultdict(set))
    for edge in records(folder / "service-edges.jsonl"):
        a, b, rel = edge["source"], edge["target"], edge["relation"]
        require(b not in edges[rel][a], "Duplicate edge")
        edges[rel][a].add(b)
        if rel == "protocol-match":
            require(rows[b]["kind"] == "handler", "Protocol edge ending outside registered handlers")
            require(protocol(rows[a]) == protocol(rows[b], True), f"Protocol mismatch {a} {b}")
        elif rel == "connector-operation":
            require(rows[a]["kind"] == "tool" and rows[b]["kind"] == "device" and
                    rows[a]["endpoint"] == rows[b]["operation"], f"Connector mismatch {a} {b}")
        elif rel == "handler":
            require(rows[a]["kind"] == "handler", "Handler edge has wrong source")
        elif rel == "source":
            require(rows[b]["owner"] == a, "Python source edge has wrong owner")
        else:
            require(rel == "symbol", "Unknown relation " + rel)
    bindings, connector, directories = [], set(), defaultdict(set)
    for key, row in rows.items():
        require(all(row.get(k) for k in ("file", "line", "owner", "target", "service_id", "operation", "endpoint",
                                         "executor", "requirement", "effect", "policy", "qualification", "evidence_class")), f"Incomplete evidence {key}")
        require(row["file"] in files and row["policy"] in policies, "Missing file or policy " + key)
        require(row["verification"] == "static" and row["runtime_evidence"] == "not-executed" and
                row["availability"] == ("not-applicable" if row["requirement"] == "none" else "unknown"),
                "Static evidence must not assert availability " + key)
        if row["kind"] == "catalog":
            require(row["install_status"] == "unknown" and row["pin"] and row["plugin"], "Invalid market row")
            directories[row["file"]].add(key)
        if row["kind"] == "handler":
            require(set(row["handler_symbols"]) == edges["handler"][key], "Handler linkage " + key)
        if row.get("server_binding"):
            require(row["server_binding"] == "pinned-route" and row.get("handlers"), "Unresolved endpoint " + key)
            bindings.append(row)
        if row.get("handlers"):
            require(set(row["handlers"]) == edges["protocol-match"][key], "Protocol linkage " + key)
        if row["kind"] == "tool" and row["service_id"] == "connector.device":
            if key in edges["connector-operation"]:
                connector.add(row["endpoint"])
            else:
                require(row["operation"] in {"mobile_devices", "mobile_request_result"}, "Unmapped tool " + key)
    declared = {s for s in files if s.startswith("upstream/plugin-catalog/") and s.endswith(".yaml")
                and s != "upstream/plugin-catalog/removed.yaml"}
    require(set(directories) == declared and all(len(v) == 1 for v in directories.values()),
            "Active plugin row missing or duplicated")
    require(len(connector) == state["connector_operations"], "Connector coverage mismatch")
    result = dict(sourceDigest=state["sourceDigest"], inputs=len(files), rows=len(rows),
                  python_files=sum("total_calls" in f for f in files.values()),
                  python_calls=sum(f.get("total_calls", 0) for f in files.values()),
                  services=len(catalog), market_rows=len(declared), app_protocol_sites=len(bindings),
                  unique_protocol_keys=len({protocol(row) for row in bindings}),
                  multiple_handlers=sum(len(row["handlers"]) > 1 for row in bindings),
                  limited_handlers=[protocol(r) for r in bindings if r.get("binding_limits")],
                  conditional_errors=[protocol(r) for r in bindings if r.get("conditional_errors")])
    return rows, android, result


BOUNDARIES = set("""
newCall newWebSocket openObservedSocket loadUri loadUrl loadDataWithBaseURL openConnection startActivity startActivityForResult
openUri launchUrl openInputStream openOutputStream openFileDescriptor openAssetFileDescriptor OpenDocument
OpenDocumentTree OpenMultipleDocuments CreateDocument ServerSocket Socket getAllByName setDataSource setVideoURI
createSpeechRecognizer startListening TextToSpeech synthesizeToFile getNetworkCapabilities
registerDefaultNetworkCallback unregisterNetworkCallback registerNetworkCallback setRequiredNetworkType
""".split())


def action_candidates(source, calls, handlers, direct, outgoing):
    # Include only this particular callback forwarding chain. Joining all users
    # of a composable such as LinkRow would attach every link to every action.
    seeds = set(source.get("calls", ())) | set(source.get("trace", ()))
    if source.get("call"):
        seeds.add(source["call"])
    for alias in source.get("aliases", ()):
        seeds.update(alias.get("calls", ()))
    for call, event in zip(source.get("trace", ()), source.get("callbackPath", ())):
        seeds.update(handlers.get((call, event), ()))
    seeds.intersection_update(calls)
    queue = deque([c] for c in sorted(seeds))
    visited = set(seeds)
    witnesses = []
    while queue:
        path = queue.popleft()
        here = path[-1]
        if here in direct:
            witnesses.append(dict(path=path, evidence=sorted(direct[here])))
        for target in outgoing.get(here, ()):
            if target not in visited:
                visited.add(target)
                queue.append([*path, target])
    return dict(action=source["id"], seeds=sorted(seeds), candidates=witnesses,
                result="review-candidates" if witnesses else "no-static-join")


def crosswalk(ui, folder, rows, android, result):
    meta, = records(ui / "ui-manifest.jsonl")
    require(meta["sourceDigest"] == result["sourceDigest"], "UI sourceDigest differs. Do not join these versions.")
    hashes = {r["file"]: r["sha256"] for r in records(ui / "ui-files.jsonl")}
    require(hashes == android, "UI and service sources differ")
    calls = items(ui / "ui-calls.jsonl")
    decls = items(ui / "ui-declarations.jsonl")
    refs = defaultdict(set)
    for row in rows.values():
        if did := row.get("declaration"):
            require(did in decls and decls[did]["file"] == row["file"], "Declaration linkage " + row["id"])
        if cid := row.get("call_id"):
            require(cid in calls and all(calls[cid].get(k) == row.get(k) for k in ("file", "line", "owner", "declaration")),
                    "Call linkage " + row["id"])
            refs[cid].add(row["id"])
    stats = Counter()
    for cid, call in calls.items():
        if call["control"] in BOUNDARIES and not call.get("reference"):
            require(cid in refs, f"Unindexed platform boundary {call['file']}:{call['line']} {call['target']}")
            stats[call["control"]] += 1
    result.update(ui_calls=len(calls), indexed_calls=len(refs), boundary_sites=stats)
    if meta["graphOnly"]:
        return
    handlers = defaultdict(set)
    for binding in records(ui / "ui-bindings.jsonl"):
        handler = binding["handler"]
        handlers[binding["call"], handler["event"]].update(handler.get("calls", []))
    pages = {row["id"] for row in records(ui / "ui-pages.jsonl")}
    children = defaultdict(list)
    outgoing = {}
    for cid, call in calls.items():
        if call.get("declaration"):
            children[call["declaration"]].append(cid)
    for cid, call in calls.items():
        targets = call.get("matches", [])
        if len(targets) == 1 and call["resolution"] == "lexical" and targets[0] not in pages:
            if decls[targets[0]]["kind"] == "function":
                outgoing[cid] = children.get(targets[0], ())
    actions = items(ui / "ui-actions.jsonl")
    require(len(actions) == meta["counts"]["actions"], "UI action count mismatch")
    statuses = Counter()

    def joined():
        for source in actions.values():
            match = action_candidates(source, calls, handlers, refs, outgoing)
            statuses[match["result"]] += 1
            yield match

    save(folder, "ui-links", joined())
    result.update(ui_actions=len(actions), candidates=statuses)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inventory", type=Path, default=BASE / "service-current")
    parser.add_argument("--ui", type=Path, help="UI tables with the same source digest")
    args = parser.parse_args()
    rows, android, result = check(args.inventory)
    if args.ui:
        crosswalk(args.ui, args.inventory, rows, android, result)
    print(json.dumps(result, indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
