"""Bind the official mobile connector from the pinned catalog, without extracting it.

Network access is only used when this file is run with --fetch. The normal
inventory reads a local ZIP, checks the catalog pin, manifest and payload,
and parses the public connector as source. Interop stays in relay/verify_connector.py.
"""

from __future__ import annotations

import argparse
import ast
from hashlib import sha256
import io
from pathlib import Path
import urllib.request
import zipfile

from service_assets import yaml_file, locked_file
from service_index import HERMES, RELAY, PHONE
from service_python import route_key
from service_sources import android_payload, blobs
from ui_source import ROOT


NAME = "hermes-mobile-app-connector"
REPOSITORY = "https://github.com/NousResearch/hermes-official-plugins"
LIMIT = 48 * 1024 * 1024
DEFAULT_ARCHIVE = ROOT / "build/feature-audit/service-connector.zip"


def pin(directory=None):
    from service_assets import yaml_library
    yaml = yaml_library()
    payload = android_payload()
    directory = directory or ROOT / "build/hermes-cache" / f"hermes-v{payload.VERSION}"
    row, = blobs(directory, payload.REV, ["plugin-catalog/" + NAME + ".yaml"])
    metadata = yaml.safe_load(row[1])
    if metadata["repo"] != REPOSITORY or metadata["subdir"] != NAME:
        raise ValueError("Unexpected connector source")
    script = (ROOT / "relay/verify_connector.py").read_text(encoding="utf-8-sig")
    constants = {n.targets[0].id: ast.literal_eval(n.value) for n in ast.parse(script).body
                 if isinstance(n, ast.Assign) and isinstance(n.targets[0], ast.Name) and
                 n.targets[0].id in {"RELEASES", "PRIVACY_SHA256"}}
    commit = metadata["sha"]
    version, manifest = constants["RELEASES"][commit]
    return commit, version, {"plugin.yaml": manifest, "push/privacy.py": constants["PRIVACY_SHA256"]}


def inspect(raw, commit, expected):
    base = f"hermes-official-plugins-{commit}/{NAME}/"
    selected = {}
    if (len(raw) if isinstance(raw, bytes) else raw.stat().st_size) > LIMIT:
        raise ValueError("Oversized connector archive")
    with zipfile.ZipFile(io.BytesIO(raw) if isinstance(raw, bytes) else raw) as archive:
        total = 0
        for info in archive.infolist():
            if info.is_dir() or not info.filename.startswith(base):
                continue
            name = info.filename.removeprefix(base)
            total += info.file_size
            if total > LIMIT or name in selected or ".." in name.split("/") or "\\" in name:
                raise ValueError("Unexpected connector archive")
            selected[name] = archive.read(info)
    for name, value in expected.items():
        if sha256(selected[name]).hexdigest() != value:
            raise ValueError(f"Connector mismatch in {name}")
    return selected


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def fetch(directory=None):
    rev, version, expected = pin(directory)
    path = DEFAULT_ARCHIVE
    folder = path.parent
    folder.mkdir(parents=True, exist_ok=True)
    if not folder.resolve().is_relative_to(ROOT.resolve()) or path.is_symlink():
        raise ValueError("Invalid audit cache")
    if not path.exists():
        url = f"https://codeload.github.com/NousResearch/hermes-official-plugins/zip/{rev}"
        with urllib.request.build_opener(NoRedirect()).open(url, timeout=90) as response:
            if response.status != 200 or response.geturl() != url:
                raise ValueError("Unexpected connector response")
            raw = response.read(LIMIT + 1)
        if len(raw) > LIMIT:
            raise ValueError("Oversized connector download")
        inspect(raw, rev, expected)
        with path.open("xb") as out:
            out.write(raw)
    data = inspect(path, rev, expected)
    print(f"Verified {NAME} {version} at {rev}, {len(data)} files, ZIP {sha256(path.read_bytes()).hexdigest()}")


def connector(graph, archive, directory, yaml):
    rev, version, expected = pin(directory)
    files = inspect(archive, rev, expected)
    service = graph.service
    for name, data in sorted(files.items()):
        path = "plugins/" + NAME + "/" + name
        file = "connector/" + name
        if name.startswith("tests/") or name.startswith("test_"):
            locked_file(service, file, data, "connector-tests")
        elif name.endswith(".py"):
            text = data.decode("utf-8-sig")
            graph.scan(path, text, "connector", file)
            for node in ast.walk(ast.parse(text)):
                if not isinstance(node, ast.Call) or not isinstance(node.func, ast.Attribute):
                    continue
                if node.func.attr != "open_relay_request":
                    continue
                endpoint = {"device/__init__.py": "/devices/{id}/wake",
                            "push/adapter.py": "/notify", "push/activity.py": "/activity"}[name]
                rid = service.add(file, node.lineno, path, "open_relay_request", "connector.relay",
                                  "POST", endpoint, transport="https", executor=HERMES, downstream=RELAY,
                                  policy="relay", requirement="conditional", effect="push", scope="connector",
                                  condition="paired endpoint configured by server", evidence="connector-route")
                for hid in graph.handlers[route_key("POST", endpoint)]:
                    service.edges.add((rid, hid, "protocol-match"))
        elif name == "plugin.yaml":
            yaml_file(service, file, data.decode("utf-8-sig"), yaml, "connector")
        else:
            locked_file(service, file, data, "connector")
    return dict(connector=rev, connector_version=version, connector_files=len(files), **contracts(graph, files, yaml))


def contracts(graph, files, yaml):
    """Cross-check dynamic registration against the plugin, OpenAPI and Kotlin dispatch."""
    spec = yaml.safe_load(files["openapi.yaml"])
    names = set(yaml.safe_load(files["plugin.yaml"])["provides_tools"])
    documented = {route_key(m.upper(), path) for path, operations in spec["paths"].items()
                  for m in operations if m in {"get", "post", "delete", "put", "patch", "head"}}
    registered = {key for key in graph.handlers if "/api/plugins/" + NAME + "/" in key}
    if registered != documented:
        raise ValueError(f"Connector API mismatch: {sorted(registered ^ documented)}")
    bridge = ast.parse(files["device/bridge.py"])
    declarations = {n.targets[0].id: ast.literal_eval(n.value) for n in bridge.body if isinstance(n, ast.Assign)
                    and isinstance(n.targets[0], ast.Name) and n.targets[0].id in {"OPERATIONS", "WRITES"}}
    program = ast.parse(files["device/__init__.py"])
    tools = {}
    for n in ast.walk(program):
        if isinstance(n, ast.Tuple) and len(n.elts) == 5 and isinstance(n.elts[0], ast.Constant):
            if str(n.elts[0].value).startswith("mobile_") and isinstance(n.elts[1], ast.Constant):
                tools[n.elts[0].value] = (n.lineno, n.elts[1].value)
        if isinstance(n, ast.Call) and isinstance(n.func, ast.Name) and n.func.id == "add" and n.args:
            if isinstance(n.args[0], ast.Constant) and str(n.args[0].value).startswith("mobile_"):
                tools[n.args[0].value] = (n.lineno, "")
    if set(tools) != names or {op for _, op in tools.values() if op} != set(declarations["OPERATIONS"]):
        raise ValueError("Connector operations and tool manifest differ")
    service = graph.service
    actions = [r for r in service.rows.values() if r["kind"] == "device"]
    for row in actions:
        row["connector_support"] = ("declared-by-pin" if row["operation"] in declarations["OPERATIONS"]
                                    else "android-only-or-other-host")
    for name, (line, operation) in sorted(tools.items()):
        write = operation in declarations["WRITES"]
        rid = service.add("connector/device/__init__.py", line, "device.register", "register_tool",
                          "connector.device", name, operation or name, transport="host-queue" if operation else "store",
                          executor=HERMES, downstream=PHONE if operation else "", scope="connector", kind="tool",
                          policy="mutation" if write else "private", effect="device-write" if write else "read",
                          requirement="conditional" if operation else "none", evidence="registered-and-declared",
                          grant=declarations["OPERATIONS"].get(operation), condition="paired host and device scope")
        for row in actions:
            if operation == row["operation"]:
                service.edges.add((rid, row["id"], "connector-operation"))
    missing = set(declarations["OPERATIONS"]) - {row["operation"] for row in actions}
    if missing:
        raise ValueError(f"Missing Kotlin operations: {sorted(missing)}")
    return dict(connector_operations=len(declarations["OPERATIONS"]), connector_tools=len(tools),
                connector_routes=len(documented))


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--fetch", action="store_true", required=True, help="Fetch the pinned public ZIP if absent")
    ap.add_argument("--upstream", type=Path, help="Existing Hermes Git repository")
    opts = ap.parse_args()
    fetch(opts.upstream)
