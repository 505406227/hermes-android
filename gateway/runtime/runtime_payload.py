"""App-owned files in the packaged gateway, shared by assembly and prebuilt verification."""
import argparse
import hashlib
import json
import sys
import tarfile
from pathlib import Path


ROOT = Path(__file__).resolve().parent
VERSION = "1.1.2"
REV = "d8778557d325ba4ad5c7da02ec9717c7e7b72e66"
STAMP = "app/install-stamp.json"
CONNECTOR_NAME = "hermes-mobile-app-connector"
CONNECTOR_VERSION = "2.0.4"
CONNECTOR_REV = "104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060"
CONNECTOR_MANIFEST = f"app/plugins/{CONNECTOR_NAME}/plugin.yaml"
CONNECTOR_INIT = f"app/plugins/{CONNECTOR_NAME}/__init__.py"
CONNECTOR_PRIVACY = f"app/plugins/{CONNECTOR_NAME}/push/privacy.py"
CONNECTOR_DASHBOARD_MANIFEST = f"app/plugins/{CONNECTOR_NAME}/dashboard/manifest.json"
CONNECTOR_DASHBOARD_API = f"app/plugins/{CONNECTOR_NAME}/dashboard/plugin_api.py"
CONNECTOR_LICENSE = f"app/plugins/{CONNECTOR_NAME}/LICENSE"
CONNECTOR_MANIFEST_SHA256 = "b09d8f3e3580fc771122c1fee697a0f2be0078ddbb74a52611da3ba5ec01e381"
CONNECTOR_PRIVACY_SHA256 = "081ebda6479464025e39a772d79dc4c80d884db3f5a0278cd5b801d31094839b"
CONNECTOR_DASHBOARD_MANIFEST_SHA256 = "a6aea1937363d9585e2e677674503741e7a065e8a56056099e0a97a57b7d92f9"
CONNECTOR_DASHBOARD_API_SHA256 = "c4bc61d2347eee562b1ef667a5ee1380895e424c17030e79b5211bcdd86ae831"


def verify_stamp(stamp):
    expected = {
        "commit": REV, "baseVersion": VERSION, "displayVersion": VERSION,
        "updateMechanism": "external",
    }
    if not isinstance(stamp, dict) or stamp.get("dirty") is not False or any(stamp.get(k) != v for k, v in expected.items()):
        raise ValueError(f"Expected Hermes v{VERSION} at {REV}")


def verify_connector_manifest(data):
    if hashlib.sha256(data).hexdigest() != CONNECTOR_MANIFEST_SHA256:
        raise ValueError(f"Expected {CONNECTOR_NAME} {CONNECTOR_VERSION} ({CONNECTOR_REV}) manifest")


def verify_connector_privacy(data):
    if hashlib.sha256(data).hexdigest() != CONNECTOR_PRIVACY_SHA256:
        raise ValueError(f"Expected {CONNECTOR_NAME} {CONNECTOR_VERSION} ({CONNECTOR_REV}) privacy module")


def verify_connector_dashboard_manifest(data):
    if hashlib.sha256(data).hexdigest() != CONNECTOR_DASHBOARD_MANIFEST_SHA256:
        raise ValueError(f"Expected {CONNECTOR_NAME} {CONNECTOR_VERSION} ({CONNECTOR_REV}) dashboard manifest")
    parsed = json.loads(data)
    if (
        not isinstance(parsed, dict)
        or parsed.get("name") != CONNECTOR_NAME
        or parsed.get("version") != CONNECTOR_VERSION
        or parsed.get("api") != "plugin_api.py"
    ):
        raise ValueError(f"Unexpected {CONNECTOR_NAME} dashboard manifest metadata")


def verify_connector_dashboard_api(data):
    if hashlib.sha256(data).hexdigest() != CONNECTOR_DASHBOARD_API_SHA256:
        raise ValueError(f"Expected {CONNECTOR_NAME} {CONNECTOR_VERSION} ({CONNECTOR_REV}) dashboard API")


def mobile_files():
    for name in ("boot.py", "cli.py", "phone_accounts.py"):
        yield "runtime/" + name, ROOT / name, 0o600
    plugin = ROOT / "phone_documents"
    for name in ("__init__.py", "plugin.yaml", "office.py", "feeds.py", "attachments.py", "folder.py"):
        yield "app/plugins/phone_documents/" + name, plugin / name, 0o644
    cal_plugin = ROOT / "phone_calendar"
    for name in ("__init__.py", "plugin.yaml", "events.py"):
        yield "app/plugins/phone_calendar/" + name, cal_plugin / name, 0o644
    for name in ("__init__.py", "plugin.yaml"):
        yield "app/plugins/phone_weekly_reminder/" + name, ROOT / "phone_weekly_reminder" / name, 0o644


def _check_stamp_bytes(data):
    verify_stamp(json.loads(data))


# The ABI scan allows a 64 KiB stamp. Prebuilt and release payloads also enforce 16 KiB.
GUEST_METADATA = {
    STAMP: ("runtime stamp", 65536, _check_stamp_bytes),
    CONNECTOR_MANIFEST: ("connector manifest", 65536, verify_connector_manifest),
    CONNECTOR_PRIVACY: ("connector privacy module", 32768, verify_connector_privacy),
    CONNECTOR_DASHBOARD_MANIFEST: ("connector dashboard manifest", 16384, verify_connector_dashboard_manifest),
    CONNECTOR_DASHBOARD_API: ("connector dashboard API", 32768, verify_connector_dashboard_api),
}


class PayloadFiles:
    """Track required entries and compare app-owned files during a streaming tar scan."""

    required = {
        STAMP,
        "app/hermes_sdk/__init__.py",
        "app/hermes_secret_port/__init__.py",
        "app/hermes_cli/main.py",
        "deps/anthropic/__init__.py",
        "deps/docstring_parser/__init__.py",
        CONNECTOR_MANIFEST,
        CONNECTOR_INIT,
        CONNECTOR_PRIVACY,
        CONNECTOR_DASHBOARD_MANIFEST,
        CONNECTOR_DASHBOARD_API,
        CONNECTOR_LICENSE,
    }

    def __init__(self):
        self.expected = {path: source.read_bytes().replace(b"\r\n", b"\n") for path, source, _ in mobile_files()}
        self.seen = set()

    def check(self, runtime, item):
        """Return any bytes consumed here so executable entries can still be checked as ELF."""
        name = item.name.removeprefix("./")
        if name in self.required:
            if name in self.seen or not item.isfile() or item.size == 0:
                raise ValueError(f"Unexpected upstream entry: {name}")
            if name == STAMP and item.size > 16384:
                raise ValueError("Oversized install stamp")
            self.seen.add(name)
            if name in GUEST_METADATA:
                label, limit, check = GUEST_METADATA[name]
                if item.size > limit:
                    raise ValueError("Oversized " + label)
                data = runtime.extractfile(item).read()
                check(data)
                return data
        elif name in self.expected:
            if name in self.seen or not item.isfile() or item.size > 2 * len(self.expected[name]):
                raise ValueError(f"Unexpected mobile gateway entry: {name}")
            data = runtime.extractfile(item).read()
            if data.replace(b"\r\n", b"\n") != self.expected[name]:
                raise ValueError(f"Stale mobile gateway file: {name}")
            self.seen.add(name)
            return data

    def finish(self):
        if missing := (self.expected.keys() | self.required) - self.seen:
            raise ValueError(f"Missing mobile gateway files: {', '.join(sorted(missing))}")


def verify(archive):
    payload = PayloadFiles()
    # stream=True was added in Python 3.13; keep 256 KiB buffering on 3.12 and 3.13+.
    stream_kw = {"stream": True} if sys.version_info >= (3, 13) else {}
    with tarfile.open(archive, mode="r|gz", bufsize=256 * 1024, **stream_kw) as runtime:
        for item in runtime:
            payload.check(runtime, item)
    payload.finish()


if __name__ == "__main__":
    scripts_dir = ROOT.parents[1] / "scripts"
    if str(scripts_dir) not in sys.path:
        sys.path.insert(0, str(scripts_dir))
    from python_version_guard import ensure_pinned_python

    ensure_pinned_python(require_debug=False)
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
