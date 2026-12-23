"""Kotlin PSI and versioned source reader. No app build or keystore is used."""

from __future__ import annotations

import bisect
import contextlib
import dataclasses
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tomllib
import zlib

ROOT = Path(__file__).resolve().parents[2]
PSI = Path(__file__).with_name("ui_psi.java")
SOURCE_KINDS = {".kt", ".java", ".xml", ".js", ".json", ".html", ".htm", ".aidl"}
NON_PRODUCTION = {"test", "androidTest", "testFixtures", "androidHostTest", "androidDeviceTest"}


def classpath(root=ROOT):
    """Use the app's pinned compiler and its cached runtime dependencies."""
    override = os.environ.get("HERMES_AUDIT_CLASSPATH")
    if override:
        return override
    with (root / "gradle/libs.versions.toml").open("rb") as source:
        version = tomllib.load(source)["versions"]["kotlin"]
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))
    jars = cache / "caches/modules-2/files-2.1"

    def library(group, artifact, ver):
        choices = sorted((jars / group / artifact / ver).glob(f"*/{artifact}-{ver}.jar"))
        if not choices:
            raise FileNotFoundError(
                f"No cached {group}:{artifact}:{ver}. Compile the pinned project first "
                "or set HERMES_AUDIT_CLASSPATH to the compiler and its runtime jars."
            )
        return str(choices[0])

    # The compiler POM pins reflect and coroutines independently from the Android app.
    import xml.etree.ElementTree as ET
    module = "kotlin-compiler-embeddable"
    group = "org.jetbrains.kotlin"
    pom = sorted((jars / group / module / version).glob(f"*/{module}-{version}.pom"))
    if not pom:
        raise FileNotFoundError(f"Compiler POM missing for Kotlin {version}")
    result = [library(group, module, version)]
    for dep in ET.parse(pom[0]).findall("./{*}dependencies/{*}dependency"):
        if dep.findtext("{*}scope", "compile") in {"runtime", "compile"}:
            result.append(library(*(dep.findtext("{*}" + k) for k in ("groupId", "artifactId", "version"))))
    return os.pathsep.join(result)


class Parser:
    def __init__(self, root=ROOT):
        self.root = root
        self.process = None

    def __enter__(self):
        java = shutil.which("java")
        if not java:
            raise FileNotFoundError("The repository JDK must be on PATH")
        self.process = subprocess.Popen(
            [java, "-Xmx320m", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC",
             "-Djava.awt.headless=true", "-Dfile.encoding=UTF-8", "-cp",
             classpath(self.root), str(PSI)],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, cwd=self.root,
        )
        return self

    def parse(self, text):
        payload = text.encode("utf-8")
        self.process.stdin.write(struct.pack(">i", len(payload)) + payload)
        self.process.stdin.flush()
        data = self.process.stdout.readline()
        if not data:
            raise RuntimeError("Kotlin PSI stopped before parsing the complete source set")
        return data

    def __exit__(self, kind, *unused):
        with contextlib.suppress(BrokenPipeError, OSError):
            self.process.stdin.write(struct.pack(">i", -1))
            self.process.stdin.close()
        self.process.stdout.close()
        status = self.process.wait()
        if not kind and status:
            raise RuntimeError(f"Kotlin PSI exited with status {status}")


def selected(path):
    parts = path.split("/")
    return (
        len(parts) >= 4 and parts[:2] == ["app", "src"]
        and parts[2] not in NON_PRODUCTION
        and Path(path).suffix.lower() in SOURCE_KINDS
    )


def files(root=ROOT, revision=None):
    """Read the live tree, including new sources, or stream blobs without checking out a ref."""
    if not revision:
        directory = root / "app/src"
        for path in sorted(directory.rglob("*")):
            name = path.relative_to(root).as_posix()
            if not selected(name) or not path.is_file():
                continue
            if not path.resolve().is_relative_to(directory.resolve()):
                raise ValueError(f"Source points outside app/src: {name}")
            yield name, path.read_bytes()
        return
    sha = subprocess.check_output(
        ["git", "rev-parse", "--verify", "--end-of-options", revision + "^{commit}"],
        cwd=root, text=True,
    ).strip()
    listing = subprocess.check_output(
        ["git", "ls-tree", "-r", "--name-only", "-z", sha, "--", "app/src/"], cwd=root,
    ).decode("utf-8").split("\0")
    with subprocess.Popen(["git", "cat-file", "--batch", "-Z"], cwd=root,
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
        for name in listing:
            if not selected(name):
                continue
            proc.stdin.write(f"{sha}:{name}\0".encode("utf-8"))
            proc.stdin.flush()
            header = bytearray()
            while (byte := proc.stdout.read(1)) != b"\0":
                if not byte:
                    raise RuntimeError(f"Cannot read Git blob {name}")
                header += byte
            _, typ, size = header.split()
            if typ != b"blob":
                raise ValueError(f"Expected blob {name}")
            content = proc.stdout.read(int(size))
            if proc.stdout.read(1) != b"\0":
                raise ValueError(f"Truncated Git blob {name}")
            yield name, content
        proc.stdin.close()
        if proc.wait():
            raise RuntimeError("git cat-file failed")


def norm(value: str) -> str:
    return " ".join(value.split())


def digest(*values) -> str:
    key = "\x1f".join(values)
    return hashlib.sha256(key.encode("utf-8")).hexdigest()[:16]


@dataclasses.dataclass(slots=True)
class Source:
    path: str
    text: str
    checksum: str
    packed: bytes = b""
    lines: list[int] = dataclasses.field(init=False)

    def __post_init__(self):
        self.lines = [0, *(m.end() for m in re.finditer("\n", self.text))]

    def at(self, offset):
        return bisect.bisect_right(self.lines, offset)

    def span(self, start, end):
        return self.text[start:end] if start >= 0 else ""

    def rows(self):
        if not self.packed:
            return []
        return json.loads(zlib.decompress(self.packed))


def read_sources(root=ROOT, revision=None, cache=None):
    """Keep at most one PSI tree in the Java process. Cache syntax, never source copies."""
    sources = []
    stamp = digest(PSI.read_text(encoding="utf-8"), (root / "gradle/libs.versions.toml").read_text(encoding="utf-8"))
    if cache:
        cache.mkdir(parents=True, exist_ok=True)
    with contextlib.ExitStack() as stack:
        parser = None
        for name, content in files(root, revision):
            text = content.decode("utf-8-sig").replace("\r\n", "\n").replace("\r", "\n")
            source = Source(name, text, hashlib.sha256(text.encode()).hexdigest())
            if name.endswith(".kt"):
                path = cache / f"{stamp}-{source.checksum}.z" if cache else None
                if path and path.is_file():
                    source.packed = path.read_bytes()
                else:
                    if not parser:
                        parser = stack.enter_context(Parser(root))
                    data = parser.parse(text)
                    source.packed = zlib.compress(data, 1)
                    if path:
                        path.write_bytes(source.packed)
                errors = [(source.at(row[1]), row[3]) for row in source.rows() if row[0] == "!"]
                if errors:
                    raise SyntaxError(f"Invalid Kotlin in {name}: {errors}")
            sources.append(source)
            if len(sources) % 250 == 0:
                print(f"Read {len(sources)} sources", file=sys.stderr)
    if not any(s.packed for s in sources):
        raise ValueError("No Kotlin production sources found")
    return sources
