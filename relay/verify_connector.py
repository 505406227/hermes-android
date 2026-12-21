"""Offline interop probe with an independently supplied, pinned connector ZIP.

The ZIP is never extracted. Only the exact public privacy module named below
is executed. A private scratch home supplies all volatile fixture credentials.
"""

import argparse
import hashlib
import json
import secrets
import sys
import tempfile
import threading
import urllib.request
import zipfile
from pathlib import Path
from types import ModuleType
from unittest.mock import patch
from wsgiref.simple_server import make_server

from ledger import Ledger, digest
from server import App, Quiet

PRIVACY_SHA256 = "081ebda6479464025e39a772d79dc4c80d884db3f5a0278cd5b801d31094839b"
MODULE = "hermes-mobile-app-connector/push/privacy.py"
RELEASES = {
    "b9edfe2e231aa896917703dc7c968cf51a7ac322": (
        "2.0.3", "eb4fb967ba92a7d56b3f8470efaba291371614f572ea0b8ed2698223c7a83c72",
    ),
    "104633dfa7e0f3a8e9fe20462ddc7dd3f16c0060": (
        "2.0.4", "b09d8f3e3580fc771122c1fee697a0f2be0078ddbb74a52611da3ba5ec01e381",
    ),
}


def checked(condition):
    if not condition:
        raise ValueError("Connector or relay fixture check failed")


def load_privacy(archive):
    with zipfile.ZipFile(archive) as source:
        # Several versions shipped identical privacy.py. A digest of that
        # file alone cannot establish the release that supplied the module.
        commit = source.comment.decode("ascii")
        checked(commit in RELEASES)
        version, expected = RELEASES[commit]
        manifest = f"hermes-official-plugins-{commit}/hermes-mobile-app-connector/plugin.yaml"
        checked(source.namelist().count(manifest) == 1 and source.getinfo(manifest).file_size <= 65536)
        checked(hashlib.sha256(source.read(manifest)).hexdigest() == expected)
        matches = [key for key in source.namelist() if key == MODULE or key.endswith("/" + MODULE)]
        checked(matches == [f"hermes-official-plugins-{commit}/{MODULE}"])
        checked(source.getinfo(matches[0]).file_size <= 32768)
        module = source.read(matches[0])
    checked(hashlib.sha256(module).hexdigest() == PRIVACY_SHA256)
    privacy = ModuleType("isolated_mobile_connector_privacy")
    exec(compile(module, MODULE, "exec"), privacy.__dict__)
    return privacy, {"connector": version, "commit": commit, "privacy_sha256": PRIVACY_SHA256}


def check_endpoint(origin, ledger, protect):
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    install_key = secrets.token_urlsafe(32)
    install, scope = digest(install_key), digest("isolated-android-bot")
    credential = secrets.token_urlsafe(32)
    phone = {"v": 1, "install": install, "scope": scope, "device": secrets.token_hex(16), "revision": 1}

    def post(path, payload, secret):
        request = urllib.request.Request(
            origin + path, data=json.dumps(payload).encode(),
            headers={"Content-Type": "application/json", "Authorization": "Bearer " + secret},
        )
        with opener.open(request, timeout=4) as response:
            checked(response.status == 200)
            return json.loads(response.read())

    def rpc(op, **body):
        reply = post("/v1/" + op, {**phone, **body}, credential)
        checked(reply["op"] == op and all(reply[key] == value for key, value in phone.items()))
        return reply

    enrollment = {**phone, "results": True, "requests": True, "proof": digest(credential)}
    registered = post("/v1/enroll", enrollment, ledger.invite(install, scope))
    checked(registered["status"] == "registered")
    kinds = ("reply", "approval", "clarify", "turn_error", "delivery", "input")
    for index, kind in enumerate(kinds):
        event = protect(
            {
                "kind": kind,
                "title": "Synthetic preview",
                "body": "Private test body",
                "hermes": {"session_id": "synthetic-session", "profile": "test-bot", "request_id": "test-request"},
            },
            install_key,
        )
        checked(event["hermes"]["sealed"]["v"] == 1)
        checked(post("/notify", event, install_key)["status"] == "queued")
        checked(post("/notify", event, install_key)["status"] == "skipped")
        events = rpc("sync", results=True, requests=True, after=0, fid=None)["events"]
        checked(len(events) == index + 1 and events[-1]["kind"] == kind and events[-1]["state"] == "ready")
        nonce = secrets.token_hex(16)
        stamp = digest("synthetic row or request:" + str(index))
        identity = {"attempt": nonce, "event": events[-1]["event"]}
        match = rpc("bind", event=identity["event"], candidates=[stamp])
        checked(match["status"] == "bound" and match["stamp"] == stamp)
        checked(rpc("claim", **identity, stamp=stamp)["granted"])
        checked(rpc("claim", **identity, stamp=stamp)["granted"])
        checked(rpc("posted", **identity)["status"] == "posted")
        checked(not rpc("claim", **identity, stamp=stamp)["granted"])
        checked(rpc("read", event=identity["event"])["status"] == "read")
    checked(rpc("retire")["status"] == "retired")
    data = ledger.path.read_bytes()
    for private in ("Private test body", "Synthetic preview", "test-bot", "test-request", credential, install_key):
        checked(private.encode() not in data)
    return {"kinds": kinds, "wire": "loopback", "duplicate_delivery": False, "private_fields_found": False}


def verify(archive):
    with tempfile.TemporaryDirectory() as directory:
        home = Path(directory)
        constants = ModuleType("hermes_constants")
        constants.get_hermes_home = lambda: home
        with patch.dict(sys.modules, {"hermes_constants": constants}):
            privacy, source = load_privacy(archive)
            checked(privacy._home() == home)
            privacy.load_key(create=True)
            ledger = Ledger(home / "fixture.sqlite")
            server = make_server("127.0.0.1", 0, App(ledger), handler_class=Quiet)
            thread = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.02}, daemon=True)
            thread.start()
            try:
                return {**source, **check_endpoint(f"http://127.0.0.1:{server.server_port}", ledger, privacy.protect)}
            finally:
                server.shutdown()
                server.server_close()
                thread.join(timeout=2)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("connector_zip")
    args = parser.parse_args()
    print(json.dumps(verify(args.connector_zip)))
