"""Inventory only files selected by the Android runtime packaging rules.

The upstream checkout may be bare or use --no-checkout. Source is streamed
from immutable Git blobs, never imported, executed, extracted or downloaded.
"""

from __future__ import annotations

import ast
import importlib.util
import subprocess
from threading import Thread

from ui_source import ROOT


RUNTIME = ROOT / "gateway/runtime"


def android_payload():
    spec = importlib.util.spec_from_file_location("runtime_payload", RUNTIME / "runtime_payload.py")
    payload = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(payload)
    return payload


def settings():
    """Read the build's SOURCE_DIRS and additional export_hermes file lists."""
    source = (RUNTIME / "prepare.py").read_text(encoding="utf-8-sig")
    script = ast.parse(source)
    module = {n.targets[0].id: n.value for n in script.body if isinstance(n, ast.Assign) and
              len(n.targets) == 1 and isinstance(n.targets[0], ast.Name)}
    dirs = module["SOURCE_DIRS"]
    if not isinstance(dirs, ast.Call) or dirs.func.attr != "split":
        raise ValueError("Review SOURCE_DIRS")
    prefixes = ast.literal_eval(dirs.func.value).split()
    export = next(n for n in script.body if isinstance(n, ast.FunctionDef) and n.name == "export_hermes")
    wanted = next(n.value for n in export.body if isinstance(n, ast.Assign) and
                  isinstance(n.targets[0], ast.Name) and n.targets[0].id == "wanted")
    if 'endswith(".py")' not in ast.get_source_segment(source, wanted):
        raise ValueError("Review root-level Python selection")
    for node in ast.walk(wanted):
        if isinstance(node, ast.List):
            prefixes.extend(ast.literal_eval(node))
    return set(prefixes)


def selection(directory, rev):
    includes = settings()
    git = ["git", "-C", str(directory)]
    git += ["-c", "core.quotepath=false"]
    if subprocess.check_output(git + ["rev-parse", "--verify", rev + "^{commit}"]).decode().strip() != rev:
        raise RuntimeError("Runtime revision mismatch")
    listing = subprocess.check_output(git + ["ls-tree", "-r", "--name-only", "-z", rev])
    files = []
    subtrees = tuple(x + "/" for x in includes)
    for name in listing.decode().split("\0"):
        if not name:
            continue
        if name in includes or name.startswith(subtrees) or ("/" not in name and name.endswith(".py")):
            files.append(name)
    missing = sorted(p for p in includes if not any(f == p or f.startswith(p + "/") for f in files))
    if missing:
        raise ValueError(f"Upstream packaging input missing: {missing}")
    return files


def blobs(directory, rev, paths):
    git = ["git", "-C", str(directory)]
    with subprocess.Popen(git + ["cat-file", "--batch", "-Z"], stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        paths = list(paths)

        def request():
            with proc.stdin:
                for path in paths:
                    proc.stdin.write(f"{rev}:{path}\0".encode())

        sender = Thread(target=request, daemon=True)
        sender.start()
        for path in paths:
            header = bytearray()
            while (byte := proc.stdout.read(1)) != b"\0":
                if not byte:
                    raise RuntimeError(f"Missing Git blob {path}")
                header += byte
            _, kind, size = header.split()
            if kind != b"blob":
                raise ValueError(f"Non-blob source: {path}")
            data = proc.stdout.read(int(size))
            if proc.stdout.read(1) != b"\0":
                raise ValueError(f"Truncated source: {path}")
            yield path, data
        sender.join()
        if proc.wait():
            raise RuntimeError("git cat-file failed")
