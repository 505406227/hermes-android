"""Read the packaged plugin catalog, runtime manifests and executable JavaScript."""

from __future__ import annotations

from hashlib import sha256
import json
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit

from service_index import HERMES, PHONE, RUNTIME
from service_python import safe_target
from ui_source import ROOT


def yaml_library():
    location = str(ROOT / "build/feature-audit/service-lib")
    if location not in sys.path:
        sys.path.insert(0, location)
    try:
        import yaml
    except ImportError as exc:
        raise RuntimeError("See docs/network/service-dependencies.md for the audit-only Python packages") from exc
    return yaml


def dependencies():
    yaml = yaml_library()
    try:
        import tree_sitter_javascript
        from tree_sitter import Language, Parser
    except ImportError as exc:
        raise RuntimeError("See docs/network/service-dependencies.md for the audit-only Python packages") from exc
    return yaml, Parser(Language(tree_sitter_javascript.language()))


def line_of(source, key):
    m = re.search(r"(?m)^" + re.escape(key) + r"\s*:", source)
    return source.count("\n", 0, m.start()) + 1 if m else 1


def catalog(service, file, source, row):
    scope = "pinned-catalog"
    if "removed" in row:
        for entry in row["removed"]:
            key = entry["name"]
            n = next((i for i, text in enumerate(source.splitlines(), 1)
                      if "name:" in text and key in text), 1)
            service.add(file, n, key, "removed", "market.removed", "removed", key,
                        scope=scope, kind="retired", transport="none", executor=HERMES,
                        policy="local", requirement="none", effect="metadata", evidence="tombstone")
        return
    plugin = str(row["name"])
    repo = row["repo"]
    host = urlsplit(repo).hostname
    if not host or not row["sha"]:
        raise ValueError(f"Incomplete upstream catalog entry {file}")
    flags = dict(plugin=plugin, pin=row["sha"], tier=row.get("tier"), category=row.get("category"),
                 subdir=row.get("subdir"), platforms=row.get("platforms"), install_status="unknown",
                 condition="not installed by this audit; check host eligibility, grant and installed revision")
    service.add(file, line_of(source, "repo"), plugin, "repo", "market.repo." + host,
                "acquire", safe_target(repo), kind="catalog", transport="git", executor=HERMES,
                effect="acquire", requirement="conditional", policy="artifact", scope=scope,
                evidence="catalog-declared-install-source", via="POST /api/dashboard/agent-plugins/install", **flags)
    for key in ("image", "screenshots", "docs_url", "homepage", "homepage_url", "attested_binaries"):
        values = row.get(key) or []
        if isinstance(values, str):
            values = [values]
        for i, raw in enumerate(values):
            if not isinstance(raw, str):
                raise ValueError(f"Unhandled {key} shape in {file}")
            line = next((n for n, text in enumerate(source.splitlines(), 1) if raw in text), line_of(source, key))
            host = urlsplit(raw).hostname
            service.add(file, line, plugin, f"{key}[{i}]", "market.resource." + key,
                        key, safe_target(raw), kind="resource", scope=scope, executor=HERMES,
                        transport="https" if host else "repository", effect="metadata", plugin=plugin,
                        policy="media" if key in {"image", "screenshots"} else "artifact" if not host else "link",
                        requirement="enhancement" if host else "conditional",
                        evidence="catalog-metadata-only", condition="not a direct Android download")


def yaml_file(service, file, source, yaml, scope):
    service.source(file, source, scope)
    if "/plugin-catalog/" not in file and not file.endswith("plugin.yaml"):
        return
    data = yaml.load(source, Loader=getattr(yaml, "CSafeLoader", yaml.SafeLoader))
    if "/plugin-catalog/" in file:
        catalog(service, file, source, data)
        return
    name = data.get("name", file.split("/")[-2])
    kind = data.get("kind", "plugin")
    service.add(file, line_of(source, "name"), str(name), "plugin", "manifest." + kind,
                str(name), file.rsplit("/", 1)[0], executor=HERMES if scope == "connector" else RUNTIME, kind="manifest", scope=scope,
                transport="plugin", effect="configuration", requirement="conditional", policy="runtime",
                condition="not proof of activation or installed optional SDK", evidence="plugin-manifest")
    for tool in data.get("provides_tools", []):
        service.add(file, line_of(source, "provides_tools"), str(name), "provides_tools", "manifest.tool",
                    str(tool), file.rsplit("/", 1)[0], executor=HERMES if scope == "connector" else RUNTIME, kind="manifest", scope=scope,
                    transport="plugin", effect="configuration", requirement="conditional", policy="runtime",
                    evidence="declared-tool")


def nodes(root):
    stack = [root]
    while stack:
        current = stack.pop()
        yield current
        stack.extend(reversed(current.named_children))


def js_owner(node):
    parent = node.parent
    while parent:
        if parent.type in {"function_declaration", "method_definition", "function_expression", "variable_declarator"}:
            if name := parent.child_by_field_name("name"):
                return name.text.decode("utf-8")[:80]
        parent = parent.parent
    return "<module>"


def javascript(service, file, source, parser, scope):
    service.source(file, source, scope)
    tree = parser.parse(source.encode("utf-8"))
    if tree.root_node.has_error:
        raise SyntaxError(file)
    count = 0
    android = scope != "pinned-runtime"
    worker = file.endswith("/worker.js")
    for item in nodes(tree.root_node):
        if item.type not in ("call_expression", "new_expression"):
            continue
        count += 1
        name = item.named_children[0].text.decode("utf-8")
        if not re.fullmatch(r"[\w$.]+", name):
            continue
        args = item.child_by_field_name("arguments")
        args = [n.text.decode("utf-8") for n in args.named_children] if args else []
        first = args[0] if args else ""
        op, sid, policy, target = name, "", "runtime", ""
        requirement, transport, action = "conditional", "js", "invoke"
        if name in {"browser.runtime.sendNativeMessage", "browser.runtime.connectNative", "port.postMessage"}:
            sid, policy, target = "browser.comment", "local", "WebCommentBridge"
            requirement, transport = "none", "native-messaging"
        elif worker and name in {"send", "interpreter.exec", "self.postMessage.bind"}:
            sid, policy, target = "browser.shell", "local", "PhoneShell"
            requirement, transport = "none", "worker-message"
        elif android:
            if name.split(".")[-1] in {"fetch", "XMLHttpRequest", "WebSocket", "EventSource", "sendBeacon",
                                      "WebTransport", "importScripts", "open", "import"}:
                service.unresolved(file, item.start_point.row + 1, name, "new JavaScript transport")
            continue
        elif name in {"SDK.fetchJSON", "api", "SDK.buildWsUrl", "WebSocket", "window.open", "fetch"}:
            sid = "upstream.dashboard." + file.split("plugins/", 1)[1].split("/")[0]
            path = re.search(r'["\x27\x60]([^"\x27\x60]+)["\x27\x60]', first)
            if path:
                target = path[1].replace("$" + "{API}", "/api/plugins/kanban")
                target = re.sub(r"\$\{[^}]+}", "{id}", target)
            else:
                target = "{dashboard URL}"
            method = re.search(r"""method:\s*["'](\w+)["']""", " ".join(args[1:]))
            if name in {"SDK.buildWsUrl", "WebSocket"}:
                transport, op, policy = "ws(s)", "WS", "stream"
            elif name == "window.open":
                transport, policy = "external-handler", "link"
            else:
                transport, op = "http(s)", method[1] if method else "GET"
                policy = "read" if op == "GET" else "mutation"
        elif "/photon/sidecar/" in file and name in {
            "Spectrum", "space.send", "space.stream", "message.read", "content.read", "im.space.get",
            "im.space.create", "server.listen", "app.close", "message.react", "message.reply",
        }:
            sid, target, transport = "upstream.photon", "Photon Spectrum", "sdk"
            if name == "server.listen":
                target, transport = "{sidecar listener}", "http"
        else:
            continue
        service.add(file, item.start_point.row + 1, js_owner(item), name, sid, op, target,
                    kind="javascript", scope=scope, transport=transport, policy=policy, requirement=requirement,
                    effect=action, evidence="js-ast", executor=PHONE if android else RUNTIME,
                    column=item.start_point.column)
    service.files[file]["calls"] = count


def string_leaves(node, where=""):
    if isinstance(node, dict):
        for key, value in node.items():
            yield from string_leaves(value, f"{where}.{key}" if where else key)
    elif isinstance(node, list):
        for i, item in enumerate(node):
            yield from string_leaves(item, f"{where}[{i}]")
    elif isinstance(node, str):
        yield where, node


def data_file(service, file, source, scope):
    service.source(file, source, scope)
    parsed = json.loads(source)
    if file.endswith("hermes_cli/local_runtime/catalog.json"):
        for model in parsed["models"]:
            model_id = model["id"]
            entries = [(v["quant"], artifact) for v in model["variants"] for artifact in v["files"]]
            entries.extend((name, model[name]) for name in ("draft", "mmproj", "mtp_head") if model.get(name))
            for role, data in entries:
                repo = data.get("repo", model["repo"])
                revision = data.get("revision", "{revision}")
                target = "https://huggingface.co/" + repo + "/resolve/" + revision + "/" + data["path"]
                line = next((i for i, text in enumerate(source.splitlines(), 1) if data["path"] in text), 1)
                service.add(file, line, model_id, role, "model.local-runtime", model_id, target, kind="model",
                            transport="https", executor=HERMES, requirement="conditional", effect="download",
                            policy="artifact", scope=scope, evidence="pinned-local-model-catalog",
                            condition="host runtime and hardware required; no install attempted",
                            via="hermes_cli/web_routers/local_models.py")
    for field, text in string_leaves(parsed):
        if re.match(r"^https?://\S+$", text):
            line = next((i for i, value in enumerate(source.splitlines(), 1) if text in value), 1)
            active = "/pm/" in file or file.endswith("sidecar/package-lock.json") and field.endswith(".resolved")
            service.add(file, line, field, "url", "upstream.data", "resource", safe_target(text),
                        kind="resource" if active else "literal", transport="https" if active else "none", executor=RUNTIME,
                        requirement="conditional" if active else "none", policy="artifact" if active else "local",
                        effect="configuration" if active else "constant", scope=scope, evidence="declared-input-only")


def locked_file(service, file, content, scope):
    """Track every other packaged file, including local binary assets."""
    service.files[file] = dict(file=file, scope=scope, sha256=sha256(content).hexdigest(), bytes=len(content))
    if file.endswith((".css", ".sh", ".service")):
        data = content.decode("utf-8-sig")
        for line, text in enumerate(data.splitlines(), 1):
            if text.lstrip().startswith(("#", "/*", "*")):
                continue
            if re.search(r"@import|url\(['\"]?https?://|(?<![\w.-])(curl|wget|nc|ssh|scp|sftp|git clone)\b", text):
                service.unresolved(file, line, Path(file).suffix, "review new shell or CSS request")
    elif file.endswith(".md") and ("/skills/" in file or "/optional-skills/" in file):
        for line, text in enumerate(content.decode("utf-8-sig").splitlines(), 1):
            for match in re.finditer(r"https?://[^ \t\n)\x60>\"]+", text):
                service.add(file, line, Path(file).stem, "reference", "upstream.skill", "reference",
                            safe_target(match[0]), kind="literal", executor=RUNTIME, requirement="none",
                            effect="constant", transport="none", policy="local", scope=scope, evidence="skill-text-only",
                            column=match.start())
