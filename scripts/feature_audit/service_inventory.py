"""Reproduce the inverse network-dependency inventory without service probes.

Run from the project root. Outputs are disposable JSON Lines under build/.
The pinned upstream must be present in a local Git object database.
"""

from __future__ import annotations

import argparse
from collections import Counter
import hashlib
import json
from pathlib import Path
import subprocess
import sys

from service_android import scan_android
from service_assets import data_file, dependencies, javascript, locked_file, yaml_file
from service_build import build_inputs, locked_dependencies
from service_catalog import presets, scan_catalog
from service_connector import connector, DEFAULT_ARCHIVE
from service_components import android_inputs, gradle, manifest, relay
from service_http import scan_http
from service_evidence import annotate
from service_index import Inventory
from service_python import Graph
from service_rpc import scan_rpc
from service_sources import android_payload, blobs, selection
from service_sdk import sdk
from ui_graph import FileGraph, Index
from ui_source import ROOT, Source, files, read_sources


BASE = ROOT / "build/feature-audit"


def records(path):
    with path.open(encoding="utf-8") as stream:
        for line in stream:
            yield json.loads(line)


def checksum(items):
    result = hashlib.sha256()
    for name, sha in sorted(items):
        result.update(f"{name}\0{sha}\n".encode())
    return result.hexdigest()


def source_hash(root=ROOT, revision=None):
    return checksum((name, hashlib.sha256(data.decode("utf-8-sig").replace("\r\n", "\n")
                                         .replace("\r", "\n").encode()).hexdigest()) for name, data in files(root, revision))


def android(service):
    sources = read_sources(cache=BASE / "ui-cache")
    index = Index(sources)
    constants = presets(sources)
    for src in sources:
        service.source(src.path, src.text, "production")
        if src.packed:
            graph = FileGraph(src, index)
            scan_http(service, graph)
            scan_rpc(service, graph)
            scan_catalog(service, graph, constants)
            scan_android(service, graph)
    digest = checksum((s.path, s.checksum) for s in sources)
    return sources, digest


def frozen(service, origin):
    # Intermediate review only. A final run must parse the actual source.
    state, = records(origin / "service-manifest.jsonl")
    if state.get("scope") != "android-static":
        raise ValueError("Expected a frozen Android-only evidence set")
    for row in records(origin / "service-files.jsonl"):
        service.files[row["file"]] = row
    digest = checksum((p, row["sha256"]) for p, row in service.files.items())
    if digest != state["sourceDigest"]:
        raise ValueError("Inconsistent frozen source fingerprints")
    for row in records(origin / "service-calls.jsonl"):
        service.rows[row["id"]] = row
    sources = []
    current = {k: v for k, v in files() if not k.endswith(".kt")}
    for path, item in service.files.items():
        if path.endswith(".kt"):
            continue
        expected = item["sha256"]
        data = current.get(path, b"").decode("utf-8-sig").replace("\r\n", "\n").replace("\r", "\n")
        if path not in current or hashlib.sha256(data.encode()).hexdigest() != expected:
            # A concurrently edited resource may match the recorded Git blob.
            # Never combine new files or changed bytes with a frozen call ID.
            content = subprocess.check_output(["git", "-C", str(ROOT), "cat-file", "blob",
                                               state["revision"] + ":" + path])
            data = content.decode("utf-8-sig").replace("\r\n", "\n").replace("\r", "\n")
        if hashlib.sha256(data.encode()).hexdigest() != expected:
            raise ValueError(f"Changed Android resource {path}")
        sources.append(Source(path, data, expected))
    return sources, digest


def runtime(service, directory, yaml, parser, archive):
    payload = android_payload()
    directory = directory or ROOT / "build/hermes-cache" / f"hermes-v{payload.VERSION}"
    if not directory.is_dir():
        raise FileNotFoundError(f"Use --upstream to select the Git repository containing {payload.REV}")
    graph = Graph(service)
    gradle(service)
    build_inputs(graph)
    relay(graph)
    for target, item, _ in payload.mobile_files():
        path = item.relative_to(ROOT).as_posix()
        source = item.read_text(encoding="utf-8-sig")
        if path.endswith(".py"):
            graph.scan(path, source, "android-runtime")
        elif path.endswith(".yaml"):
            yaml_file(service, path, source, yaml, "android-runtime")
        else:
            raise ValueError(f"Unclassified runtime input {path}")
        service.files[path]["installed_as"] = target
    shell = "gateway/phone-shell/worker.js"
    javascript(service, shell, (ROOT / shell).read_text(encoding="utf-8-sig"), parser, "android-runtime")
    paths = selection(directory, payload.REV)
    scope = "pinned-runtime"
    for index, (path, data) in enumerate(blobs(directory, payload.REV, paths), 1):
        file = "upstream/" + path
        if path.endswith(".py"):
            graph.scan(path, data.decode("utf-8-sig"), scope, file)
        elif path.endswith(".yaml"):
            yaml_file(service, file, data.decode("utf-8-sig"), yaml, scope)
        elif path.endswith((".mjs", ".js")):
            javascript(service, file, data.decode("utf-8-sig"), parser, scope)
        elif path.endswith(".json"):
            data_file(service, file, data.decode("utf-8-sig"), scope)
        elif path == "uv.lock":
            locked_dependencies(service, file, data.decode("utf-8-sig"))
        else:
            locked_file(service, file, data, scope)
        if index % 1500 == 0:
            print(f"Read {index}/{len(paths)} pinned sources", file=sys.stderr)
    mobile = connector(graph, archive, directory, yaml)
    graph.finish()
    return dict(upstream=payload.REV, upstream_version=payload.VERSION, upstream_files=len(paths), **mobile)


def audit(output, upstream=None, baseline=None, merged=None, archive=DEFAULT_ARCHIVE,
          release=None, debug_report=None, release_report=None):
    service = Inventory()
    yaml, parser = dependencies()
    if baseline:
        if baseline.resolve() == output.resolve():
            raise ValueError("Frozen inputs and output must differ")
        sources, digest = frozen(service, baseline)
    else:
        sources, digest = android(service)
    android_inputs(service, sources, parser)
    libraries = {}
    for variant, xml, report in (("debug", merged, debug_report), ("release", release, release_report)):
        if xml:
            manifest(service, "generated/merged-" + variant + "/AndroidManifest.xml",
                     xml.read_text(encoding="utf-8-sig"), merged=variant)
        if report:
            if not xml:
                raise ValueError(f"Provide the matching {variant} merged manifest with its report")
            libraries[variant] = sdk(service, report, variant)
    lock = runtime(service, upstream, yaml, parser, archive)
    lock["libraries"] = libraries
    if not baseline and source_hash() != digest:
        raise RuntimeError("Android source changed during inventory. Rerun against a stable tree.")
    commit = subprocess.check_output(["git", "-C", str(ROOT), "rev-parse", "HEAD"]).decode().strip()
    annotate(service)
    if baseline:
        previous, = records(baseline / "service-manifest.jsonl")
        commit = previous["revision"]
    counts = service.write(output)
    state = dict(sourceDigest=digest, revision=commit, scope="android+runtime", schema=1, **lock,
                 source="frozen-android" if baseline else "workspace", counts=counts,
                 kinds=Counter(r["kind"] for r in service.rows.values()),
                 evidence=Counter(r["evidence_class"] for r in service.rows.values()),
                 inputDigest=checksum((k, item['sha256']) for k, item in service.files.items()),
                 verification="static; no live service requests")
    path = output / "service-manifest.jsonl"
    if path.is_symlink():
        raise ValueError(path)
    path.write_text(json.dumps(state, ensure_ascii=False) + "\n", encoding="utf-8", newline="\n")
    return state


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--output", type=Path, default=BASE / "service-current", help="Destination below build/")
    args.add_argument("--upstream", type=Path, help="Existing Git repository containing the pinned Hermes revision")
    args.add_argument("--baseline", type=Path, help="Review only: reuse the coordinator's frozen Android evidence")
    args.add_argument("--merged-debug", type=Path, help="Optional matching AGP merged debug manifest")
    args.add_argument("--merged-release", type=Path, help="Optional matching AGP merged release manifest")
    args.add_argument("--debug-report", type=Path, help="Optional debug merge report for cached AAR references")
    args.add_argument("--release-report", type=Path, help="Optional release merge report for cached AAR references")
    args.add_argument("--connector", type=Path, default=DEFAULT_ARCHIVE, help="Local pinned mobile connector ZIP")
    opts = args.parse_args()
    result = audit(opts.output, opts.upstream, opts.baseline, opts.merged_debug, opts.connector,
                   opts.merged_release, opts.debug_report, opts.release_report)
    print(json.dumps(result, indent=2, ensure_ascii=False))
    if result["counts"]["review"]:
        raise SystemExit("Review uncovered bindings in service-review.jsonl")


if __name__ == "__main__":
    main()
