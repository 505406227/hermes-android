"""Keep developer/release artifact origins out of every runtime probe set."""

import ast
import json
import re
import tomllib

from service_components import line_number
from service_index import BUILD
from service_python import safe_target
from ui_source import ROOT


def build_reference(service, file, line, family, op, target, **more):
    service.add(file, line, family, op, "build." + family, op, target, kind="dependency",
                scope="build", transport="artifact", executor=BUILD, effect="acquire",
                policy="build", requirement="conditional", **more)


def assignments(source):
    return {n.targets[0].id: n.value for n in ast.parse(source).body if isinstance(n, ast.Assign)
            and isinstance(n.targets[0], ast.Name)}


def build_inputs(graph):
    service = graph.service
    for py in ("gateway/runtime/prepare.py", "gateway/runtime/rootfs.py", "gateway/runtime/source_archive.py",
               "gateway/runtime/runtime_payload.py", "gateway/runtime/verify_abi.py", "gateway/phone-shell/prepare.py"):
        text = (ROOT / py).read_text(encoding="utf-8-sig")
        graph.scan(py, text, "build")
    shell = assignments(text)
    for module, (version, _, _) in ast.literal_eval(shell["SOURCES"]).items():
        uri = f"https://registry.npmjs.org/{module}/-/{module}-{version}.tgz"
        build_reference(service, py, line_number(text, '"' + module + '"'), "node", module, uri,
                        evidence="pinned-worker-distribution")
    conf = assignments((ROOT / "gateway/runtime/prepare.py").read_text(encoding="utf-8-sig"))
    termux = ast.literal_eval(conf["TERMUX_REPOSITORIES"])
    docker = ast.literal_eval(conf["INDEX"])
    path = "gateway/runtime/sources.json"
    text = (ROOT / path).read_text(encoding="utf-8-sig")
    service.source(path, text, "build")
    for abi, data in json.loads(text).items():
        for package in data["deb"]:
            for i, origin in enumerate(termux):
                build_reference(service, path, line_number(text, package), "termux", abi, origin + package,
                                condition="priority " + str(i+1) + ", next mirror on 404 or 410")
        manifest = data["ociManifest"]
        build_reference(service, path, line_number(text, manifest), "docker", abi, docker + "manifests/" + manifest)
        for layer in data["ociLayers"]:
            build_reference(service, path, line_number(text, layer), "docker", abi, docker + "blobs/sha256:" + layer)
    path = "gateway/runtime/component-sources.json"
    text = (ROOT / path).read_text(encoding="utf-8-sig")
    service.source(path, text, "build")
    for name, info in json.loads(text).items():
        build_reference(service, path, line_number(text, info["url"]), "source-archive", name, info["url"])
    path = "relay/requirements.txt"
    text = (ROOT / path).read_text(encoding="utf-8-sig")
    service.source(path, text, "build")
    for line, dependency in enumerate(text.splitlines(), 1):
        if m := re.match(r"^([\w.-]+)==([\w.+-]+)", dependency):
            build_reference(service, path, line, "relay", m[1], "{deployment package index}", version=m[2])


def locked_dependencies(service, file, source):
    service.source(file, source, "build")
    for package in tomllib.loads(source)["package"]:
        item = package["source"]
        if "editable" in item:
            continue
        name = package["name"]
        key, location = next(iter(item.items()))
        match = re.search(r"(?m)^name = " + re.escape('"' + name + '"') + r"\nversion = " +
                          re.escape('"' + package["version"] + '"'), source)
        line = source.count("\n", 0, match.start()) + 1 if match else line_number(source, 'name = "' + name + '"')
        build_reference(service, file, line, "python", name, safe_target(location), version=package["version"],
                        evidence="uv-lock-" + key, condition="lock entry, not proof of installed wheel")
