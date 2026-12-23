"""Platform entry points outside the Compose view tree."""

from __future__ import annotations

from collections import defaultdict
import json
import re
from xml.parsers import expat

from ui_graph import brief
from ui_source import norm


COMPONENTS = {"activity", "activity-alias", "service", "receiver", "provider"}
XML_CONTROLS = {"Button", "ImageButton", "CheckBox", "EditText", "Switch", "RadioButton", "item"}
STR_REF = re.compile(r"(?:R\.string\.|@string/)(\w+)")


def elements(src):
    """Return XML tags with source lines; never fetch external entities."""
    parser = expat.ParserCreate()
    stack, nodes = [], []

    def start(tag, attrs):
        element = dict(tag=tag, line=parser.CurrentLineNumber, attrs=attrs,
                       parent=stack[-1]["tag"] if stack else "", body="", children=[])
        if stack:
            stack[-1]["children"].append(element)
        stack.append(element)
        nodes.append(element)

    def chars(raw):
        if stack and raw.strip():
            stack[-1]["body"] += raw

    parser.StartElementHandler = start
    parser.EndElementHandler = lambda unused: stack.pop()
    parser.CharacterDataHandler = chars
    parser.Parse(src.text, True)
    return nodes


def resources(sources):
    by_key = defaultdict(list)
    for src in sources:
        if "/res/values" not in src.path or not src.path.endswith(".xml"):
            continue
        for entry in elements(src):
            if entry["tag"] == "string":
                by_key[entry["attrs"]["name"]].append(dict(
                    file=src.path, line=entry["line"], text=entry["body"],
                    qualifier=src.path.split("/")[-2],
                ))
    return by_key


def resolve_text(raw, strings):
    names = list(dict.fromkeys(STR_REF.findall(raw)))
    return {name: strings.get(name, []) for name in names}


def manifest(src, out, action):
    for component in elements(src):
        tag, attrs = component["tag"], component["attrs"]
        if tag not in COMPONENTS or component["parent"] != "application":
            continue
        name = attrs.get("android:name", "")
        meta = dict(file=src.path, line=component["line"], owner=name, control=tag,
                    variant=src.path.split("/")[2], attrs=attrs)
        out.write("components", meta)
        if attrs.get("tools:node") in {"remove", "removeAll"}:
            continue
        filters = [f for f in component["children"] if f["tag"] == "intent-filter"]
        if not filters:
            action(**meta, event="explicit", label=attrs.get("android:label", name), target=name,
                   status="internal-component", review=["verify-caller"])
        for f in filters:
            data = [e["attrs"] for e in f["children"] if e["tag"] == "data"]
            for entry in f["children"]:
                if entry["tag"] != "action":
                    continue
                event = entry["attrs"]["android:name"]
                for mapping in data or [{}]:
                    kinds = ";".join(k.split(":")[-1] + "=" + v for k, v in sorted(mapping.items()))
                    action(**{**meta, "line": entry["line"]}, event=event,
                           label=(event.rsplit(".", 1)[-1] + " " + kinds).strip(),
                           conditions=[mapping] if mapping else [],
                           target=attrs.get("android:targetActivity", name),
                           status="intent", review=["verify-intent-dispatch"])


def layout(src, out, action):
    if not any(folder in src.path for folder in ("/res/layout", "/res/menu", "/res/xml/")):
        return
    for element in elements(src):
        attrs = element["attrs"]
        if "android:id" not in attrs and "android:onClick" not in attrs:
            continue
        label = attrs.get("android:contentDescription") or attrs.get("android:text") or attrs.get("android:title")
        meta = dict(file=src.path, line=element["line"], owner=src.path.split("/")[-1],
                    control=element["tag"], attrs=attrs)
        out.write("views", meta)
        if "android:onClick" in attrs or element["tag"] in XML_CONTROLS:
            action(**meta, label=label or attrs.get("android:id", ""),
                   event="onClick", target=attrs.get("android:onClick", ""),
                   status="layout", review=["verify-view-binding"])


def extension(src, out, action):
    """Match the checked-in browser extension's external command and listener surfaces."""
    if src.path.endswith("manifest.json"):
        out.write("extensions", dict(file=src.path, manifest=json.loads(src.text)))
        return
    if not src.path.endswith(".js"):
        return
    cases = list(re.finditer(r"(?m)^\s*case\s+['\"]([^'\"]+)['\"]\s*:", src.text))
    for match in cases:
        end = src.text.find("break;", match.end())
        effect = src.text[match.end():end] if end >= 0 else ""
        name = match[1]
        action(file=src.path, line=src.at(match.start(1)), owner="handleCommand",
               control="nativeMessaging", event=name, label=name, target=brief(effect),
               status="web-command", review=["verify-native-caller"])
    listeners = re.finditer(
        r"([\w.]+)\.addEventListener\(\s*['\"]([\w-]+)['\"]\s*,\s*([^,\n]+)", src.text)
    for match in listeners:
        action(file=src.path, line=src.at(match.start()), owner=match[1],
               control="addEventListener", event=match[2], label=match[2], target=norm(match[3]),
               status="web-listener", review=["verify-platform-event"])
    for match in re.finditer(r"([\w.]+)\.addListener\(\s*([^,\n]+)\);", src.text):
        action(file=src.path, line=src.at(match.start()), owner=match[1],
               control="addListener", event=match[1].rsplit(".", 1)[-1], label=match[1],
               target=norm(match[2]), status="web-listener", review=["verify-platform-event"])


def collect(src, out, action):
    if src.path.endswith("/AndroidManifest.xml"):
        manifest(src, out, action)
    elif src.path.endswith(".xml"):
        layout(src, out, action)
    elif src.path.endswith((".js", "manifest.json")):
        extension(src, out, action)
    elif src.path.endswith((".java", ".aidl", ".html", ".htm")):
        raise RuntimeError(f"New platform surface requires manual classification: {src.path}")
