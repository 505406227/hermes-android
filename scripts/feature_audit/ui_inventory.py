"""Build reproducible UI evidence from the actual production tree or Git objects.

Run 'python scripts/feature_audit/ui_inventory.py --help' from the repository.
This command writes only generated evidence under build/feature-audit.
"""

from __future__ import annotations

import argparse
from collections import Counter
import contextlib
import hashlib
import json
from pathlib import Path
import subprocess

from ui_source import ROOT, files, read_sources
from ui_graph import FileGraph, Index


class Output:
    def __init__(self, folder):
        self.folder = folder
        if not folder.resolve().is_relative_to(ROOT.resolve() / "build"):
            raise ValueError(f"Output must be in build/: {folder}")
        self.counts = Counter()
        self.stack = contextlib.ExitStack()
        self.streams = {}

    def __enter__(self):
        self.folder.mkdir(parents=True, exist_ok=True)
        return self

    def __exit__(self, *exc):
        self.stack.close()
        if not exc[0]:
            for stream in self.streams:
                dest = self.folder / f"ui-{stream}.jsonl"
                dest.with_suffix(".partial").replace(dest)

    def stream(self, name):
        if name not in self.streams:
            path = self.folder / f"ui-{name}.partial"
            if path.is_symlink():
                raise ValueError(path)
            self.streams[name] = self.stack.enter_context(path.open("w", encoding="utf-8", newline="\n"))
            self.counts[name] = 0
        return self.streams[name]

    def write(self, name, record):
        self.stream(name).write(json.dumps(record, ensure_ascii=False, separators=(",", ":")) + "\n")
        self.counts[name] += 1


def build(folder, revision, graph_only=False):
    sha = subprocess.check_output(
        ["git", "rev-parse", "--verify", "--end-of-options", (revision or "HEAD") + "^{commit}"],
        cwd=ROOT, text=True,
    ).strip()
    revision = sha if revision else None
    sources = read_sources(revision=revision, cache=ROOT / "build/feature-audit/ui-cache")
    index = Index(sources)
    with Output(folder) as out:
        events = None
        if not graph_only:
            from ui_events import Inventory
            events = Inventory(index, out)
        for symbol in index.all.values():
            out.write("declarations", symbol.record())
            if symbol.composable:
                out.write("pages", symbol.record())
        for src in sources:
            graph = FileGraph(src, index)
            data = dict(file=src.path, sha256=src.checksum, lines=len(src.lines), calls=len(graph.calls))
            if src.packed:
                counts = Counter(row[0] for row in src.rows())
                data.update(functions=counts["F"], branches=counts["W"], lambdas=counts["B"])
            out.write("files", data)
            for call in graph.calls:
                out.write("calls", call.record())
            if events:
                events.scan(graph)
        if events:
            events.finish()
        tree = hashlib.sha256()
        for src in sorted(sources, key=lambda x: x.path):
            tree.update(f"{src.path}\0{src.checksum}\n".encode("utf-8"))
        out.write("manifest", dict(
            schema=1, idVersion=1, revision=sha, source="git" if revision else "workspace",
            sourceDigest=tree.hexdigest(), graphOnly=graph_only, counts=dict(out.counts),
        ))
        if not revision:
            current = {name: hashlib.sha256(raw.decode("utf-8-sig").replace("\r\n", "\n").replace("\r", "\n").encode()).hexdigest()
                       for name, raw in files()}
            initial = {src.path: src.checksum for src in sources}
            changes = sorted(k for k in set(current) | set(initial) if current.get(k) != initial.get(k))
            if changes:
                raise RuntimeError(f"Sources changed during scan; rerun on a stable snapshot: {changes}")
    return dict(out.counts)


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--revision", help="Read Git blobs in memory instead of the live source tree.")
    args.add_argument("--output", type=Path, help="Write below build/. Defaults to build/feature-audit.")
    args.add_argument("--graph-only", action="store_true", help="Skip action expansion, emit only syntax and declaration tables.")
    opts = args.parse_args()
    root = ROOT / "build/feature-audit"
    dest = opts.output or (root / "original" if opts.revision else root)
    if opts.graph_only and not opts.output:
        dest = dest / "graph"
    counts = build(dest, opts.revision, graph_only=opts.graph_only)
    print(json.dumps(counts, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
