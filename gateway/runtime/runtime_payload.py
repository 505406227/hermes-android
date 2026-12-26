"""App-owned files in the packaged gateway, shared by assembly and prebuilt verification."""
import argparse
import json
import tarfile
from pathlib import Path


ROOT = Path(__file__).resolve().parent
VERSION = "1.1.1"
REV = "4f19896848cf7d09d934ec99c12f1c2e6c7de6ec"
STAMP = "app/install-stamp.json"


def verify_stamp(stamp):
    expected = {
        "commit": REV, "baseVersion": VERSION, "displayVersion": VERSION,
        "updateMechanism": "external",
    }
    if not isinstance(stamp, dict) or stamp.get("dirty") is not False or any(stamp.get(k) != v for k, v in expected.items()):
        raise ValueError(f"Expected Hermes v{VERSION} at {REV}")


def mobile_files():
    for name in ("boot.py", "cli.py", "phone_accounts.py"):
        yield "runtime/" + name, ROOT / name, 0o600
    plugin = ROOT / "phone_documents"
    for name in ("__init__.py", "plugin.yaml", "office.py", "feeds.py", "attachments.py", "folder.py"):
        yield "app/plugins/phone_documents/" + name, plugin / name, 0o644


def verify(archive):
    expected = {path: source.read_bytes().replace(b"\r\n", b"\n") for path, source, _ in mobile_files()}
    required = {STAMP, "app/hermes_sdk/__init__.py", "app/hermes_secret_port/__init__.py", "app/hermes_cli/main.py"}
    seen = set()
    with tarfile.open(archive, mode="r|gz", bufsize=256 * 1024) as runtime:
        for item in runtime:
            name = item.name.removeprefix("./")
            if name in required:
                if name in seen or not item.isfile() or item.size == 0:
                    raise ValueError(f"Unexpected upstream entry: {name}")
                if name == STAMP:
                    if item.size > 16384:
                        raise ValueError("Oversized install stamp")
                    verify_stamp(json.loads(runtime.extractfile(item).read()))
                seen.add(name)
                continue
            if name not in expected:
                continue
            if name in seen or not item.isfile() or item.size > 2 * len(expected[name]):
                raise ValueError(f"Unexpected mobile gateway entry: {name}")
            if runtime.extractfile(item).read().replace(b"\r\n", b"\n") != expected[name]:
                raise ValueError(f"Stale mobile gateway file: {name}")
            seen.add(name)
    if missing := (expected.keys() | required) - seen:
        raise ValueError(f"Missing mobile gateway files: {', '.join(sorted(missing))}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--stamp", type=Path)
    args = parser.parse_args()
    try:
        verify(args.archive)
    except (ValueError, tarfile.TarError) as error:
        raise SystemExit(f"{error}. Rebuild the runtime or omit -PgatewayRuntime.") from None
    if args.stamp:
        args.stamp.parent.mkdir(parents=True, exist_ok=True)
        args.stamp.write_text("verified\n", encoding="ascii")
