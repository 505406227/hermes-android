"""Reconcile evidence and compare snapshots. This is not a business-coverage verdict."""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path

from ui_source import ROOT, digest, norm

DEFAULT = ROOT / "build/feature-audit"


def demand(ok, details):
    if not ok:
        raise ValueError(details)


def records(path):
    with path.open(encoding="utf-8") as stream:
        for number, line in enumerate(stream, 1):
            row = json.loads(line)
            demand(isinstance(row, dict), f"{path}:{number}: expected JSON object")
            yield row


def indexed(rows, key):
    result = {}
    for row in rows:
        value = row[key]
        demand(value not in result, f"Duplicate {key}: {value}")
        result[value] = row
    return result


def output(path, rows):
    demand(path.resolve().is_relative_to(ROOT.resolve() / "build"), f"Use a generated path under build/: {path}")
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_suffix(".partial")
    demand(not temp.is_symlink() and not path.is_symlink(), f"Unexpected output link: {path}")
    with temp.open("w", encoding="utf-8", newline="\n") as stream:
        for row in rows:
            stream.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")
    temp.replace(path)


def check(folder, unbound_review=None):
    def table(name):
        return records(folder / f"ui-{name}.jsonl")

    (manifest,) = table("manifest")
    demand(not manifest["graphOnly"] and manifest["idVersion"] == 1, "Requires full inventory version 1")
    files = indexed(table("files"), "file")
    source = hashlib.sha256()
    for path, row in sorted(files.items()):
        demand("\\" not in path and path.startswith("app/src/"), path)
        source.update(f"{path}\0{row['sha256']}\n".encode("utf-8"))
    demand(source.hexdigest() == manifest["sourceDigest"], "File evidence does not match manifest")
    counts = Counter()
    calls = set()
    declarations = {r["id"] for r in table("declarations")}
    for site in table("calls"):
        cid = site["id"]
        demand(cid not in calls, f"Duplicate call ID: {cid}")
        calls.add(cid)
        demand(site["file"] in files, cid)
        counts[site["file"]] += 1
        demand(not site.get("declaration") or site["declaration"] in declarations, cid)
        demand(set(site.get("matches", [])) <= declarations, cid)
    demand(all(counts[path] == row["calls"] for path, row in files.items()), "Lost call evidence")
    demand(len(declarations) == manifest["counts"]["declarations"], "Duplicate or missing declarations")
    pages = {r["id"] for r in table("pages")}
    unbound = indexed(table("unbound"), "id")
    rendered = set()
    for edge in table("page-links"):
        demand(edge["page"] in pages and edge["call"] in calls, edge)
        if not edge.get("reference"):
            rendered.add(edge["page"])
    demand(pages - rendered == set(unbound), "A page has neither a render call nor an unbound record")
    if unbound_review:
        review = indexed(records(unbound_review), "id")
        demand(set(review) == set(unbound), f"Update unbound decisions: {set(review) ^ set(unbound)}")
        for key, row in review.items():
            demand(row["name"] == unbound[key]["name"] and row["decision"] and row["evidence"], row)
            demand(set(row.get("callers", [])) <= calls, row)
    bindings = set()
    for row in table("bindings"):
        value = row["handler"]
        key = (row["call"], value["event"])
        demand(key not in bindings and key[0] in calls, key)
        bindings.add(key)
        demand(set(value["calls"]) <= calls, key)
    for row in table("flow"):
        key = row["call"], row["event"]
        demand(key in bindings, key)
        for nxt in row["next"]:
            demand(nxt["declaration"] in declarations, nxt)
            demand("call" not in nxt or (nxt["call"], nxt["event"]) in bindings, nxt)
    ids = indexed(table("actions"), "id")
    physical = set()
    for row in table("controls"):
        key = row["call"], row["event"]
        demand(key in bindings and bool(row["ids"]) != bool(row["exclusions"]), key)
        for identity in row["ids"]:
            demand(identity in ids and identity not in physical, identity)
            physical.add(identity)
            entry = ids[identity]
            demand(key == (entry["trace"][0], entry["callbackPath"][0]), key)
    copies = {r["call"] for r in table("copies")}
    for key, row in ids.items():
        demand(row["file"] in files and 0 < row["line"] <= files[row["file"]]["lines"], key)
        demand(set(row["trace"] + row["calls"]) <= calls, key)
        demand(set(row["copyRefs"]) <= copies, key)
        demand(not row.get("parent") or row["parent"] in calls, key)
        demand(not row.get("page") or row["page"] in declarations, key)
        if row["callbackPath"]:
            demand(key in physical and len(row["trace"]) == len(row["callbackPath"]), key)
            demand(set(zip(row["trace"], row["callbackPath"])) <= bindings, key)
        for alias in row["aliases"]:
            demand(set(alias["calls"]) <= calls, key)
    for name in ("routes", "hints"):
        for row in table(name):
            demand(set(row["calls"]) <= calls, [name, row["file"], row["line"]])
    for key, count in manifest["counts"].items():
        with (folder / f"ui-{key}.jsonl").open("rb") as stream:
            demand(sum(1 for _ in stream) == count, f"Count mismatch: {key}")
    demand(not manifest["counts"]["collisions"], "Inspect ui-collisions.jsonl")
    return manifest, ids, len(physical)


def fingerprint(row):
    """Ignore line movement. Recheck feature behavior even when an ID survives."""
    relevant = {k: row.get(k) for k in (
        "pageOwner", "event", "binding", "label", "target", "targets", "conditions", "calls", "writes",
        "status", "option", "options", "trace", "callbackPath", "semantics", "resources",
    )}
    value = json.dumps(relevant, ensure_ascii=False, sort_keys=True)
    return hashlib.sha256(value.encode()).hexdigest()


def match_keys(row):
    """Candidate lookup only. A matching form does not establish business equivalence."""
    owner = row["owner"]
    option = json.dumps(row.get("option"), ensure_ascii=False)
    event, label, target = (norm(row.get(name, "")) for name in ("event", "label", "target"))
    result = {}
    if label:
        result["local-label"] = digest(owner, event, label, option)
    if target and target not in ("{}", "{ }", "{ Unit }", "null", "Unit", "true", "false"):
        result["local-handler"] = digest(owner, event, target, option)
        if label:
            result["label-handler"] = digest(label, target, option)
            result["local-label-handler"] = digest(owner, label, target, option)
    return result


def keys(manifest, actions):
    for key, row in sorted(actions.items()):
        yield dict(id=key, digest=fingerprint(row), file=row["file"], line=row["line"],
                   owner=row["owner"], control=row["control"], event=row["event"],
                   label=row["label"], target=row["target"], option=row.get("option"),
                   matchKeys=match_keys(row), sourceDigest=manifest["sourceDigest"])


def delta(old, new):
    # Index all current entries, including retained ones. A former shortcut
    # may have been absorbed into an existing menu or split across controls.
    by_key = defaultdict(list)
    for identity, row in sorted(new.items()):
        for name, value in row.get("matchKeys", {}).items():
            by_key[name, value].append(identity)
    for identity in sorted(set(old) | set(new)):
        before, after = old.get(identity), new.get(identity)
        if before is None:
            change = "added"
        elif after is None:
            change = "removed"
        elif before["digest"] != after["digest"]:
            change = "changed"
        else:
            change = "retained"
        peers = defaultdict(list)
        if change == "removed":
            for name, value in before.get("matchKeys", {}).items():
                for peer in by_key[name, value]:
                    peers[peer].append(name)
        yield dict(id=identity, change=change, before=before, after=after,
                   candidates=[dict(id=peer, reasons=reasons) for peer, reasons in sorted(
                       peers.items(), key=lambda pair: (-len(pair[1]), pair[0]))])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--folder", type=Path, default=DEFAULT)
    parser.add_argument("--unbound-review", type=Path, help="Require exactly one decision per unbound declaration")
    parser.add_argument("--variants", type=Path, help="Validate manual current option and prior anchor references")
    parser.add_argument("--keys", type=Path, help="Retain a compact comparison index below build/")
    parser.add_argument("--compare", type=Path, help="Earlier --keys JSONL index")
    parser.add_argument("--delta", type=Path, help="Write all added, removed and changed evidence below build/")
    opts = parser.parse_args()
    manifest, actions, physical = check(opts.folder, opts.unbound_review)
    summary = dict(revision=manifest["revision"], sourceDigest=manifest["sourceDigest"],
                   evidence=len(actions), physicalInstances=physical,
                   reviewFlags=sum(bool(row["review"]) for row in actions.values()),
                   status=Counter(r["status"] for r in actions.values()))
    variants = indexed(records(opts.variants), "id") if opts.variants else {}
    for key, row in variants.items():
        demand(key not in actions and row["evidence"] and row["option"] and row["target"], key)
        demand(row["anchors"] and set(row["anchors"]) <= actions.keys(), key)
        demand(not row.get("previous") or opts.compare, f"{key}: prior links require --compare")
    if variants:
        summary["manualEntries"] = len(variants)
    new = indexed(keys(manifest, actions), "id")
    if opts.compare:
        old = indexed(records(opts.compare), "id")
        demand(old and len({r["sourceDigest"] for r in old.values()}) == 1, "Invalid earlier index")
        for key, row in variants.items():
            demand(set(row.get("previous", [])) <= old.keys(), key)
        changes = list(delta(old, new))
        summary["changes"] = Counter(r["change"] for r in changes)
        summary["removedCandidates"] = Counter(
            "none" if not r["candidates"] else "one" if len(r["candidates"]) == 1 else "several"
            for r in changes if r["change"] == "removed"
        )
        if opts.delta:
            output(opts.delta, (r for r in changes if r["change"] != "retained"))
    elif opts.delta:
        parser.error("--delta requires --compare")
    if opts.keys:
        demand(not opts.compare or opts.keys.resolve() != opts.compare.resolve(), "Use different snapshot names")
        output(opts.keys, new.values())
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
