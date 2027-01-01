"""Limit ktlint's native baseline to exact, reviewed historical files and findings."""

import hashlib
import json
from collections import Counter
from pathlib import Path
from xml.etree import ElementTree as ET


def fingerprint(name, source, diagnostics):
    # Git checks out the same Kotlin text with CRLF on some Windows machines.
    content = hashlib.sha256(source.replace(b"\r\n", b"\n")).hexdigest()
    record = [name, content, sorted(diagnostics)]
    return hashlib.sha256(json.dumps(record, separators=(",", ":")).encode()).hexdigest()


def reviewed_baseline(module, observed):
    # This file is read-only input. Never seed it from the working tree or a current scan.
    approvals = {}
    for row in (module / "ktlint-baseline.sha256").read_text(encoding="utf-8").splitlines():
        if not row or row.startswith("#"):
            continue
        digest, name = row.split("  ", 1)
        if name in approvals or not name.startswith("src/") or ".." in name.split("/"):
            raise ValueError(f"Invalid ktlint baseline path: {name}")
        approvals[name] = digest

    accepted = ET.Element("baseline", version="1.0")
    files = ET.parse(observed).findall("file")
    occurrences = Counter(entry.attrib["name"].replace("\\", "/") for entry in files)
    for entry in files:
        name = entry.attrib["name"].replace("\\", "/")
        if name not in approvals or occurrences[name] != 1:
            continue
        errors = [
            (int(error.attrib["line"]), int(error.attrib["column"]), error.attrib["source"])
            for error in entry.findall("error")
        ]
        if fingerprint(name, (module / name).read_bytes(), errors) == approvals[name]:
            accepted.append(entry)
    return ET.ElementTree(accepted)


if __name__ == "__main__":
    import sys

    scripts_dir = Path(__file__).resolve().parent
    if str(scripts_dir) not in sys.path:
        sys.path.insert(0, str(scripts_dir))
    from python_version_guard import ensure_pinned_python

    ensure_pinned_python(require_debug=False)
    app = Path(__file__).resolve().parents[1] / "app"
    reports = app / "build" / "ktlint"
    reviewed_baseline(app, reports / "observed.xml").write(
        reports / "reviewed.xml", encoding="utf-8", xml_declaration=True
    )
