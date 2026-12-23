"""Reconcile matched UI, network and human behavior evidence. No service requests."""

from __future__ import annotations

import argparse
from contextlib import ExitStack
import json
from pathlib import Path
import subprocess
import sys

from matrix_index import BASE, FROZEN, ORIGINAL, ROOT, Inventory, history
from matrix_facts import insist
from matrix_controls import export_controls
from matrix_report import (Tables, count_groups, make_entries, make_history, make_services,
                           make_support, output)
from matrix_review import FactBook
from matrix_scope import closure, work_queues
from matrix_trace import Trace
from service_inventory import source_hash


def refresh(args):
    """Use only the existing audit cache and pinned sources. No automatic installs."""
    def execute(script, *options):
        subprocess.run([sys.executable, "-B", "-X", "utf8", str(Path(__file__).with_name(script)), *options],
                       check=True, cwd=ROOT)

    for path, prefix in ((args.ui, "ui-final"), (args.service, "service-final")):
        insist(path.resolve().parent == BASE.resolve() and path.resolve().name == path.name
               and (path.name == prefix or path.name.startswith(prefix + "-")),
               f"Refusing to regenerate a shared or non-audit snapshot: {path}")
    insist(args.ui.resolve() != args.service.resolve(), "UI and network output paths must differ")
    options = []
    for name in ("upstream", "merged_debug", "merged_release", "debug_report", "release_report", "connector"):
        if value := getattr(args, name):
            options += ["--" + name.replace("_", "-"), str(value.resolve())]
    execute("ui_inventory.py", "--output", args.ui.resolve())
    execute("ui_check.py", "--folder", args.ui.resolve())
    execute("service_inventory.py", "--output", args.service.resolve(), *options)
    execute("service_check.py", "--inventory", args.service.resolve(), "--ui", args.ui.resolve())


def report(inv, histories, folder, current):
    if current:
        insist(inv.manifest_net["source"] == "workspace" and inv.manifest["source"] == "workspace"
               and source_hash() == inv.source_digest, "Rebuild both inventories from the active tree")
    book = FactBook(inv)
    graph = Trace(inv)
    with ExitStack() as stack:
        tables = Tables(folder, stack)
        count_groups(inv, tables)
        counts, reverse = make_entries(inv, graph, tables, book.assigned)
        support = make_support(inv, graph, tables, book.assigned)
        make_services(inv, tables, reverse, book.assigned)
        export_controls(inv, graph, tables, book.assigned)
        old = make_history(inv, tables, histories, book.prior)
        results = book.export(inv, tables, support, histories)
        queues = work_queues(inv, tables, book, support, histories)
        status = closure(inv, book, results, queues, histories, current)
        if current:
            insist(source_hash() == inv.source_digest, "Source changed during report")
    summary = dict(sourceDigest=inv.source_digest, inputDigest=inv.manifest_net["inputDigest"],
                   revision=inv.manifest["revision"], activeTree=current, checks=inv.check,
                   inventory=counts, history=old, decisions=results, queue=queues,
                   tables=tables.counts, independent=status)
    with output(folder, "summary.json") as stream:
        json.dump(summary, stream, ensure_ascii=False, sort_keys=True, indent=2)
        stream.write("\n")
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", action="store_true", help="Read the protected integration comparison")
    parser.add_argument("--refresh", action="store_true", help="Rebuild live evidence from available pinned inputs first")
    parser.add_argument("--strict", action="store_true", help="Fail with unresolved reviews or investigation gaps")
    parser.add_argument("--ui", type=Path)
    parser.add_argument("--service", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--previous", type=Path, default=BASE / "ui-main.keys.jsonl")
    parser.add_argument("--integration", type=Path, default=BASE / "ui-integration.keys.jsonl")
    for name in ("upstream", "merged-debug", "merged-release", "debug-report", "release-report", "connector"):
        parser.add_argument("--" + name, type=Path, help="Passed through to service_inventory.py with --refresh")
    args = parser.parse_args()
    if args.baseline:
        insist(not args.refresh, "Do not overwrite the frozen snapshot")
        args.ui = args.ui or BASE
        args.service = args.service or BASE / "service-upstream"
        args.output = args.output or BASE / "matrix"
    else:
        args.ui = args.ui or BASE / "ui-final"
        args.service = args.service or BASE / "service-final"
        args.output = args.output or BASE / "matrix-final"
    if args.refresh:
        refresh(args)
    inv = Inventory(args.ui, args.service)
    if args.baseline:
        insist(inv.source_digest == FROZEN, "This is not the integration baseline")
    histories = {}
    for kind, path, checksum in (("previous", args.previous, ORIGINAL), ("integration", args.integration, FROZEN)):
        if path.is_file() and checksum != inv.source_digest:
            histories[kind] = history(path, checksum)
    summary = report(inv, histories, args.output, not args.baseline)
    print(json.dumps({k: summary[k] for k in ("sourceDigest", "tables", "inventory", "decisions", "independent")},
                     ensure_ascii=False, indent=2))
    valid = summary["independent"]
    if args.strict and (valid["blockers"] or valid["pendingChecks"] or valid["networkPercent"] != 100
                        or valid["guidancePercent"] != 100
                        or summary["decisions"].get("independentlyVerified", 0) != valid["denominator"]):
        raise SystemExit("Investigation is incomplete. See pending.csv, questions.csv and summary.json.")


if __name__ == "__main__":
    main()
