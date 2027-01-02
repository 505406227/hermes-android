"""Collect the unmodified third-party source archives for the combined Android APK."""

import argparse
import hashlib
import json
import urllib.request
import zipfile
from contextlib import nullcontext
from pathlib import Path

HERE = Path(__file__).resolve().parent
SOURCES = HERE / "component-sources.json"


def local_sources():
    """Public files distributed alongside the locked upstream archives."""
    for name in ("component-sources.json", "sources.json", "prepare.py", "rootfs.py",
                 "boot.py", "cli.py", "phone_accounts.py", "runtime_payload.py", "runtime_manifest.py", "verify_abi.py", "source_archive.py",
                 "phone_documents/__init__.py", "phone_documents/plugin.yaml",
                 "phone_documents/office.py", "phone_documents/feeds.py",
                 "phone_documents/folder.py", "phone_documents/attachments.py",
                 "phone_calendar/__init__.py", "phone_calendar/plugin.yaml",
                 "phone_calendar/events.py",
                 "phone_weekly_reminder/__init__.py", "phone_weekly_reminder/plugin.yaml"):
        yield "gateway/runtime/" + name, HERE / name
    for name in ("prepare.py", "worker.js"):
        yield "gateway/phone-shell/" + name, HERE.parent / "phone-shell" / name
    for notice in sorted((HERE.parent / "notices").glob("*.txt")):
        yield "gateway/notices/" + notice.name, notice
    for name in ("docs/local-gateway.md", "THIRD_PARTY_NOTICES.md", ".python-version", "scripts/python_version_guard.py"):
        yield name, HERE.parents[1] / name


def check_source(name, spec, data):
    if len(data) != spec["length"] or hashlib.sha256(data).hexdigest() != spec["sha256"]:
        raise ValueError("source digest mismatch for " + name)


def verify(archive):
    entries = json.loads(SOURCES.read_text(encoding="utf-8"))
    local = dict(local_sources())
    with zipfile.ZipFile(archive) as z:
        if len(z.infolist()) != len(entries) + len(local) or set(z.namelist()) != entries.keys() | local.keys():
            raise ValueError("unexpected, duplicate or missing source ZIP entries")
        for name, spec in entries.items():
            with z.open(name) as stream:
                check_source(name, spec, stream.read(spec["length"] + 1))
        for name, path in local.items():
            with z.open(name) as stream:
                if stream.read(path.stat().st_size + 1) != path.read_bytes():
                    raise ValueError("stale local source: " + name)


def package(cache, output, offline=False, previous=None):
    entries = json.loads(SOURCES.read_text(encoding="utf-8"))
    cache = cache.resolve()
    if output.exists():
        raise FileExistsError(output)
    previous_zip = zipfile.ZipFile(previous) if previous else nullcontext()
    with previous_zip as prior, zipfile.ZipFile(output, "x") as dest:
        available = set(prior.namelist()) if prior else set()
        if prior and len(prior.infolist()) != len(available):
            raise ValueError("duplicate entry in previous source ZIP")
        for name, spec in entries.items():
            file = (cache / name).resolve()
            if not file.is_relative_to(cache) or file.relative_to(cache).as_posix() != name:
                raise ValueError("invalid source path")
            downloaded = False
            if file.is_file():
                data = file.read_bytes()
            elif name in available:
                # Only reuse individual upstream inputs that match today's lock.
                with prior.open(name) as stream:
                    data = stream.read(spec["length"] + 1)
            elif offline:
                raise FileNotFoundError(name)
            else:
                url = spec["url"]
                if not url.startswith("https://"):
                    raise ValueError(name)
                with urllib.request.urlopen(url, timeout=150) as response:
                    if not response.url.startswith("https://"):
                        raise ValueError(name)
                    data = response.read(spec["length"] + 1)
                downloaded = True
            check_source(name, spec, data)
            if downloaded:
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_bytes(data)
            dest.writestr(zipfile.ZipInfo(name), data)
        for name, path in local_sources():
            dest.writestr(zipfile.ZipInfo(name), path.read_bytes())
    print(f"Verified {len(entries)} source files. Wrote {output.name}.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--previous-sources", type=Path, help="Reuse locked components from a previous source ZIP")
    args = parser.parse_args()
    package(args.cache, args.out, args.offline, args.previous_sources)
