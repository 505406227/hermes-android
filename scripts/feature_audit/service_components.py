"""Manifest, resource, third-party SDK and relay boundary cross-checks."""

from __future__ import annotations

import ast
import json
from pathlib import Path
import re
import tomllib
from xml.etree import ElementTree as ET

from service_assets import javascript, locked_file
from service_index import OS, RELAY, PHONE, BUILD
from service_python import route_key, safe_target
from ui_source import ROOT


NS = "{http://schemas.android.com/apk/res/android}"
TOOLS = "{http://schemas.android.com/tools}"
TAGS = {"activity", "activity-alias", "receiver", "service", "provider"}
# Each declaration is a trigger or an exposure boundary. Link to actual
# operations separately; do not count declarations as a network request.
COMPONENTS = {
    ".RelayMessagingService": ("google.fcm", "relay", "authorized Firebase enrollment"),
    ".RelaySyncJob": ("relay.jobs", "relay", "legacy job must pass account eligibility"),
    ".gateway.GatewayService": ("runtime.binder", "runtime", "private guest, selected provider only"),
    ".MobileReminderReceiver": ("android.reminders", "local", "notification only"),
    ".MobileReminderActivity": ("android.reminders", "local", "local review"),
    ".ComposerFileProvider": ("android.documents", "local", "scoped file access"),
    ".WorkspaceWidgetProvider": ("android.widget", "local", "local widget entry"),
    ".LoginTabService": ("oauth.hermes", "oauth", "user sign-in"),
    ".ListeningService": ("android.tts", "private", "voice choice and permission"),
    ".MobileConnectorBackgroundService": ("hermes.connector.poll", "private", "foreground authorization"),
    ".MobileConnectorWakeReceiver": ("hermes.connector.wake", "private", "current binding only"),
    ".NotificationQuickReplyReceiver": ("hermes.reply", "mutation", "explicit reply"),
    ".MobileRemindersBootReceiver": ("android.reminders", "local", "restore local alarms"),
    ".HermesQuickTileService": ("android.tile", "local", "launch only"),
    ".ProcessTextActivity": ("android.share", "local", "draft handoff"),
    ".PhoneAssistService": ("android.assist", "local", "selected target or draft"),
    ".SessionReplyActivity": ("hermes.reply", "mutation", "explicit reply"),
    ".PhoneAssistActivity": ("android.assist", "local", "draft handoff"),
    ".MainActivity": ("android.navigation", "runtime", "launch, share and deep links"),
    ".ViewPermissionUsageActivity": ("android.health", "local", "local rationale"),
    ".AppUpdateService": ("github.release.check", "artifact", "release variant only"),
    ".ClientApkProvider": ("android.package", "local", "release installer handoff"),
}
SDK = {
    "androidx.browser": ("browser.custom-tab", "link", "external browser service"),
    "androidx.health.connect.client": ("android.health", "local", "system Health Connect service"),
    "androidx.work.runtime.ktx": ("android.work", "signal", "scheduler only"),
    "okhttp": ("http.stack", "runtime", "HTTP and WebSocket call sites"),
    "geckoview.arm64": ("gecko.runtime", "unknown", "ARM64 engine, internal networking not proven silent"),
    "geckoview.x8664": ("gecko.runtime", "unknown", "x86_64 engine, internal networking not proven silent"),
    "firebase.messaging": ("google.fcm", "relay", "opt-in, manual initialization"),
    "mlkit.text.recognition.chinese": ("mlkit.ocr", "local", "bundled recognition model"),
    "play.services.tasks": ("google.tasks", "local", "task API; no independent reachability signal"),
}


def line_number(text, token):
    pos = text.find(token)
    if pos < 0:
        raise ValueError(f"Missing binding {token}")
    return text.count("\n", 0, pos) + 1


def manifest(service, file, source, *, merged=False):
    root = ET.fromstring(source)
    app = root.find("application")
    scope = "merged-" + merged + "-evidence" if merged else "production"
    service.source(file, source, scope)
    for node in root.findall("queries/package") + root.findall("queries/intent/action"):
        target = node.attrib.get(NS + "name", "")
        if target:
            service.add(file, line_number(source, target), "queries", node.tag, "android.packages", "query", target,
                        kind="manifest", transport="android", requirement="none", policy="local",
                        scope=scope, effect="declaration", evidence="package-visibility-only")
    for item in app:
        name = item.attrib.get(NS + "name", "")
        if not name:
            continue
        line = line_number(source, name)
        if item.tag == "meta-data" and name.startswith("firebase_"):
            service.add(file, line, "application", name, "google.firebase", "flag", name,
                        kind="manifest", requirement="none", effect="configuration", transport="none",
                        policy="local", scope=scope, condition=item.attrib[NS + "value"])
            continue
        if item.tag not in TAGS:
            continue
        if merged:
            if name.startswith("app.hermes.android."):
                continue
            sensitive = name.startswith(("com.google.", "org.mozilla."))
            for metadata in item.findall("meta-data"):
                key = metadata.attrib.get(NS + "name", "")
                if not key:
                    continue
                service.add(file, line_number(source, key), name, "registrar", "android.transitive",
                            "initializer", key, kind="manifest", transport="sdk", effect="declaration",
                            scope=scope, requirement="unknown", policy="unknown", evidence="merged-initializer",
                            condition="startup or registrar metadata only")
            service.add(file, line, name, item.tag, "android.transitive", item.tag, name, kind="manifest",
                        requirement="unknown" if sensitive else "none", policy="unknown" if sensitive else "local",
                        transport="sdk", effect="declaration", scope=scope, evidence="merged-manifest-only",
                        condition="no service endpoint or SDK traffic inferred from component presence")
            continue
        if item.attrib.get(TOOLS + "node") == "remove":
            sid, policy, reason = "google.firebase", "local", "removed provider"
            if name != "com.google.firebase.provider.FirebaseInitProvider":
                service.unresolved(file, line, name, "unclassified removed component")
        elif name in COMPONENTS:
            sid, policy, reason = COMPONENTS[name]
        else:
            service.unresolved(file, line, name, "new application component")
            sid, policy, reason = "android.component", "unknown", "unclassified"
        service.add(file, line, name, item.tag, sid, item.tag, name, kind="manifest",
                    requirement="none" if policy == "local" else "conditional", effect="declaration",
                    policy=policy, transport="android", condition=reason, scope=scope,
                    exported=item.attrib.get(NS + "exported", "unspecified"))
        for action in item.findall("./intent-filter/action"):
            label = action.attrib.get(NS + "name", "")
            service.add(file, line_number(source, label), name, "intent-filter", sid, "receive", label,
                        kind="intent", requirement="none", transport="android", effect="dispatch", policy="local",
                        condition=reason, scope=scope, evidence="entry-declaration")


def android_inputs(service, sources, parser):
    for s in sources:
        if s.path.endswith("/AndroidManifest.xml"):
            manifest(service, s.path, s.text)
        elif s.path.endswith(".js"):
            javascript(service, s.path, s.text, parser, "production")
        elif s.path.endswith(".xml"):
            root = ET.fromstring(s.text)
            for node in root.iter():
                fields = [*node.attrib.values(), node.text or ""]
                for field in fields:
                    if re.match(r"^(?:https?|wss?)://", field):
                        line = line_number(s.text, field.split("&", 1)[0])
                        service.add(s.path, line, node.tag, "reference", "android.resource",
                                    node.attrib.get("name", "resource"), field, kind="literal",
                                    transport="none", policy="local", effect="constant", requirement="none",
                                    evidence="resource-only")
                if any("fontProvider" in key for key in node.attrib):
                    service.unresolved(s.path, 1, node.tag, "downloadable font")
                if node.tag == "domain" and "network" in s.path:
                    service.add(s.path, line_number(s.text, node.text), "network-security-config", "domain",
                                "android.cleartext", "exception", node.text, kind="guard", transport="none",
                                policy="local", requirement="none", effect="guard")
        elif s.path.endswith("/web-comment-ext/manifest.json"):
            manifest_data = json.loads(s.text)
            for entry in manifest_data["content_scripts"]:
                for script in entry["js"]:
                    service.add(s.path, line_number(s.text, script), "GeckoView", "content_scripts",
                                "browser.comment", "inject", script, kind="manifest", policy="local",
                                requirement="none", effect="inject", transport="extension",
                                condition=",".join(entry["matches"]), evidence="no-network-inferred")
    resources = (ROOT / "app/src/main/assets", ROOT / "app/src/main/res")
    for path in sorted(path for folder in resources for path in folder.rglob("*")):
        if path.is_file() and path.relative_to(ROOT).as_posix() not in service.files:
            file = path.relative_to(ROOT).as_posix()
            if path.suffix not in {".png", ".svg", ".webp", ".ttf", ".otf", ".txt", ".jpg"}:
                service.unresolved(file, 1, path.suffix, "new packaged asset type")
                continue
            locked_file(service, file, path.read_bytes(), "app-asset")
            notice = "/licenses/" in file
            service.add(file, 1, path.name, "asset", "android.notices" if notice else "android.local-art",
                        "display", file, kind="asset", policy="local", requirement="none", effect="display",
                        transport="asset", via="AboutHermes.packagedNotices" if notice else "Android resources")
    for path in ("THIRD_PARTY_NOTICES.md", "README.md"):
        source = (ROOT / path).read_text(encoding="utf-8-sig")
        service.source(path, source, "documentation")
        for n, line in enumerate(source.splitlines(), 1):
            for m in re.finditer(r"\]\((https?://[^)\s]+)\)", line):
                service.add(path, n, "attribution", "reference", "documentation.reference", "reference",
                            safe_target(m[1]), kind="literal", transport="none", policy="local", effect="constant",
                            requirement="none", scope="documentation", evidence="documentation-only", column=m.start())


def gradle(service):
    file = "gradle/libs.versions.toml"
    source = (ROOT / file).read_text(encoding="utf-8-sig")
    service.source(file, source, "build")
    catalog = tomllib.loads(source)
    libs = {key.replace("-", "."): v for key, v in catalog["libraries"].items()}
    file = "app/build.gradle.kts"
    source = (ROOT / file).read_text(encoding="utf-8-sig")
    service.source(file, source, "build")
    for line, text in enumerate(source.splitlines(), 1):
        if not re.match(r"\s*(implementation|api|runtimeOnly)\(", text):
            continue
        for key in re.findall(r"\blibs\.([\w.]+)", text):
            dep = libs[key]
            sid, policy, reason = SDK.get(key, ("android.library", "local", "UI, parsing or platform library"))
            version = dep.get("version", "")
            if isinstance(version, dict):
                version = catalog["versions"][version["ref"]]
            service.add(file, line, "dependencies", "implementation", sid, "library", dep["module"],
                        kind="dependency", scope="production", transport="sdk", effect="dependency",
                        requirement="none" if policy in {"local", "signal"} else "conditional",
                        policy=policy, condition=reason, evidence="dependency-only", version=version)
    for name in ("settings.gradle.kts", "gradle/wrapper/gradle-wrapper.properties", "build.gradle.kts"):
        source = (ROOT / name).read_text(encoding="utf-8-sig")
        service.source(name, source, "build")
        for line, text in enumerate(source.splitlines(), 1):
            urls = re.findall(r'https?://[^\s"]+', text.replace("\\:", ":"))
            if text.strip() in {"google()", "mavenCentral()", "gradlePluginPortal()"}:
                urls.append(text.strip())
            for url in urls:
                service.add(name, line, "repository", "resolve", "build.gradle", "resolve", url, kind="dependency",
                            scope="build", transport="https", executor=BUILD, effect="download", policy="build")


def relay(graph):
    service = graph.service
    for path in ("relay/ledger.py", "relay/server.py"):
        source = (ROOT / path).read_text(encoding="utf-8-sig")
        graph.scan(path, source, "relay")
    ops = ast.literal_eval(next(n.value for n in ast.parse(source).body if isinstance(n, ast.Assign) and
                                getattr(n.targets[0], "id", "") == "OPS"))
    for method, endpoint in [("GET", "/v1/activity"), ("POST", "/activity"), ("POST", "/notify"),
                             ("POST", "/devices/{id}/wake")] + [("POST", "/v1/" + op) for op in sorted(ops)]:
        location = "DEVICE_WAKE_PATH.fullmatch" if "{" in endpoint else (
            "op in OPS" if method == "POST" and "/v1/" in endpoint else '"' + endpoint + '"')
        rid = service.add(path, line_number(source, location), "relay.server", "handle", "relay.endpoint", method,
                          endpoint, kind="handler", transport="http(s)", executor=RELAY, scope="relay",
                          effect="receive", policy="relay", evidence="wsgi-route")
        graph.handlers[route_key(method, endpoint)].append(rid)
        service.edges.add((rid, "relay.server.App.handle", "handler"))
    service.add(path, line_number(source, "google.auth.default"), "relay.server", "credentials", "google.auth",
                "authorize", "Google application default credentials", executor=RELAY, scope="relay",
                effect="authorize", policy="private", requirement="conditional", transport="sdk",
                evidence="FCM scope, deployment-dependent issuance")
