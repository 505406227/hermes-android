"""Validate compact, human-curated behavior records. No network or Gradle access."""

from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[2]
DOC = ROOT / "docs/feature-audit"
NET = {"required": "必需", "optional": "可选", "enhance": "增强", "none": "无依赖", "unknown": "未知"}
HELP = {"direct", "setup", "context", "gesture", "permission", "confirm", "background"}
LAYERS = "source compile unit integration emulator hermes model external device release".split()
MODES = {"static", "simulated", "automated", "real"}
RESULTS = {"pass", "fail", "untested", "na"}
POLICIES = {"normal", "suppress", "retain", "alternate", "cache", "offline", "lazy", "demand", "partial", "refresh", "retry"}
AVAILABILITY = {"available": "完全可用", "partial": "部分可用", "unavailable": "不可用", "unknown": "未知"}
VECS = set("source services anchors previous integration evidence policies".split())
FACT = set("id name entry path condition place net normal degrade recover help text why check".split()) | VECS
OPTIONAL = set(("goal knowledge gap change first progressive context idle trigger form end repeat "
                "error adapt access strategy proof").split())
RUN = set("ids layer mode build environment case result observed limit".split())
ID = re.compile(r"[A-Z]{2}[0-9]{2}(?:[.][A-Za-z0-9_:-]+)+")
SHA = re.compile(r"[0-9a-f]{64}")


def insist(ok, problem):
    if not ok:
        raise ValueError(problem)


TASK_CATALOG_START = "<!-- TASK_CATALOG_START -->"
TASK_CATALOG_END = "<!-- TASK_CATALOG_END -->"


def tasks(path=ROOT / "docs/feature-coverage.md"):
    text = path.read_text(encoding="utf-8-sig")
    if TASK_CATALOG_START in text or TASK_CATALOG_END in text:
        insist(
            text.count(TASK_CATALOG_START) == 1 and text.count(TASK_CATALOG_END) == 1,
            f"Malformed task catalog markers in {path}",
        )
        start = text.index(TASK_CATALOG_START) + len(TASK_CATALOG_START)
        end = text.index(TASK_CATALOG_END)
        insist(start < end, f"Reversed task catalog markers in {path}")
        outside = text[: text.index(TASK_CATALOG_START)] + text[end + len(TASK_CATALOG_END) :]
        for line in outside.splitlines():
            insist(not re.match(r"^\| [A-Z]{2}\d{2} \|", line), f"Task row outside catalog markers: {line}")
        lines = text[start:end].splitlines()
    else:
        lines = text.splitlines()
    result = {}
    for line in lines:
        if re.match(r"^\| [A-Z]{2}\d{2} \|", line):
            parts = [p.strip() for p in line.split("|")]
            key = parts[1]
            insist(key not in result and len(parts) == 8, f"Invalid task: {line}")
            result[key] = dict(status=parts[2], place=parts[3], goal=parts[4],
                               scope=parts[5], tests=parts[6])
    insist(result, f"Missing task table: {path}")
    return result


def valid_id(value, scope):
    insist(isinstance(value, str) and ID.fullmatch(value) and value[:4] in scope,
           f"Use an existing task and an independent action key: {value}")


def field_types(row, vectors):
    for name, value in row.items():
        if name in vectors:
            insist(isinstance(value, list) and all(isinstance(v, str) and v.strip() for v in value),
                   f"{name}: expected an array of non-empty strings")
            insist(len(set(value)) == len(value) or name == "source", f"Duplicate value in {name}")
        else:
            insist(isinstance(value, str), f"{name}: expected text")


def fact_record(row, scope):
    insist("id" in row, "Missing id")
    valid_id(row["id"], scope)
    insist(not (row.keys() - FACT - OPTIONAL), f"Unknown fields: {row.keys() - FACT - OPTIONAL}")
    field_types(row, VECS)
    insist(row.get("net", "unknown") in NET, f"Unknown net for {row['id']}")
    insist(not row.get("help") or row["help"] in HELP, f"Unknown help for {row['id']}")
    insist(set(row.get("policies", ())) <= POLICIES, f"Unknown policy for {row['id']}")
    insist(row.get("net") != "none" or not row.get("services"), f"Local record lists services: {row['id']}")
    for ref in row.get("source", []):
        file, _, symbol = ref.partition("#")
        insist(not file.startswith(("/", ".")) and not set(file) & {"\\", ":"}
               and ".." not in file and file and symbol and "#" not in symbol,
               f"Use a relative repository filename and #symbol: {ref}")


def missing(row):
    required = (FACT - {"anchors", "previous", "integration", "evidence", "services", "net", "policies"})
    fields = {f for f in required if not row.get(f)}
    if (row.get("integration") or row.get("previous")) and not row.get("change"):
        fields.add("change")
    if row.get("net", "unknown") == "unknown":
        fields.add("net")
    if "services" not in row or (row.get("net") != "none" and not row["services"]):
        fields.add("services")
    return sorted(fields)


def run_record(row, scope):
    insist(RUN <= row.keys() <= RUN | {"digest", "availability"}, f"Run fields missing {RUN - row.keys()}, "
           f"unexpected {row.keys() - RUN - {'digest', 'availability'}}")
    field_types(row, {"ids"})
    insist(all(row.values()) and all(not isinstance(v, str) or v.strip() for v in row.values()), "Empty verification field")
    for action in row["ids"]:
        valid_id(action, scope)
    insist(row["layer"] in LAYERS and row["mode"] in MODES and row["result"] in RESULTS, "Unknown verification type")
    insist("digest" not in row or SHA.fullmatch(row["digest"]), "digest must be a full source fingerprint")
    if "availability" in row:
        insist(row["availability"] in AVAILABILITY and row["layer"] not in {"source","compile"} and row["result"] in ("pass", "fail"), "Availability requires an actual outcome")
    if row["layer"] == "source" or row["mode"] == "static":
        insist(row["layer"] == "source" and row["mode"] == "static", "Static analysis is source evidence only")


def unique_keys(pairs):
    obj = dict(pairs)
    insist(len(obj) == len(pairs), f"Repeated JSON key: {[k for k, n in Counter(k for k, _ in pairs).items() if n > 1]}")
    return obj


def curated(folder, scope, check):
    for path in sorted(folder.glob("*.jsonl")):
        with path.open(encoding="utf-8-sig") as stream:
            for number, item in enumerate(stream, 1):
                location = f"{folder.name}/{path.name}:{number}"
                try:
                    row = json.loads(item, object_pairs_hook=unique_keys)
                    insist(isinstance(row, dict), "Expected a JSON object")
                    check(row, scope)
                except (ValueError, TypeError, KeyError) as error:
                    raise ValueError(f"{location}: {error}") from error
                yield row, location


def read_facts(folder, scope):
    facts, sources = {}, {}
    for row, where in curated(folder / "facts", scope, fact_record):
        key = row["id"]
        insist(key not in facts, f"{where} repeats {key} from {sources.get(key)}")
        facts[key] = row
        sources[key] = where
    runs = list(curated(folder / "runs", scope, run_record))
    return facts, sources, runs


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--folder", type=Path, default=DOC)
    parser.add_argument("--missing", action="store_true", help="Print IDs and fields still needed")
    args = parser.parse_args()
    scope = tasks()
    facts, sources, runs = read_facts(args.folder, scope)
    gaps = {k: missing(f) for k, f in facts.items() if missing(f)}
    if args.missing:
        for key, fields in gaps.items():
            print(key, sources[key], ", ".join(fields))
    print(json.dumps(dict(taskIndex=len(scope), records=len(facts), incomplete=len(gaps), runs=len(runs),
                          gapNotes=sum(bool(f.get("gap")) for f in facts.values()),
                          runsWithoutFact=sorted({k for r, _ in runs for k in r["ids"]} - facts.keys()),
                          interpretation="Format check only. No coverage inferred."), ensure_ascii=False))


if __name__ == "__main__":
    main()
