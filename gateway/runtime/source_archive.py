"""Collect the unmodified third-party source archives for the combined Android APK."""

import argparse
import hashlib
import json
import urllib.request
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SOURCES = HERE / "component-sources.json"


def package(cache, output, offline=False):
    entries = json.loads(SOURCES.read_text(encoding="utf-8"))
    cache = cache.resolve()
    if output.exists():
        raise FileExistsError(output)
    with zipfile.ZipFile(output, "x", compression=zipfile.ZIP_STORED) as dest:
        for name, spec in entries.items():
            file = (cache / name).resolve()
            if not file.is_relative_to(cache) or file.relative_to(cache).as_posix() != name:
                raise ValueError("invalid source path")
            if file.is_file():
                data = file.read_bytes()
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
            if len(data) != spec["length"] or hashlib.sha256(data).hexdigest() != spec["sha256"]:
                raise ValueError("source digest mismatch for " + name)
            if not file.exists():
                file.parent.mkdir(parents=True, exist_ok=True)
                file.write_bytes(data)
            dest.writestr(name, data)
        for name in ("component-sources.json", "sources.json", "prepare.py", "rootfs.py",
                     "boot.py", "cli.py", "phone_accounts.py", "runtime_payload.py", "verify_abi.py", "source_archive.py",
                     "phone_documents/__init__.py", "phone_documents/plugin.yaml",
                     "phone_documents/office.py", "phone_documents/feeds.py",
                     "phone_documents/folder.py", "phone_documents/attachments.py"):
            dest.write(HERE / name, "gateway/runtime/" + name)
        for name in ("prepare.py", "worker.js"):
            dest.write(HERE.parent / "phone-shell" / name, "gateway/phone-shell/" + name)
        for notice in sorted((HERE.parent / "notices").glob("*.txt")):
            dest.write(notice, "gateway/notices/" + notice.name)
        dest.write(HERE.parents[1] / "docs" / "local-gateway.md", "docs/local-gateway.md")
        dest.write(HERE.parents[1] / "THIRD_PARTY_NOTICES.md", "THIRD_PARTY_NOTICES.md")
    print(f"Verified {len(entries)} source files. Wrote {output.name}.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    package(args.cache, args.out, args.offline)
