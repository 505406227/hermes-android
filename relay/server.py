"""Optional notification relay for a self-hosted Android installation.

The built-in server binds to loopback. Place it behind HTTPS and a small
request size / rate limit. No route changes a Hermes server or the connector.
"""

import argparse
import json
import os
import re
import sqlite3
import threading
import time
from http import HTTPStatus
from pathlib import Path
from wsgiref.simple_server import WSGIRequestHandler, make_server

from ledger import Ledger, Rejected, require

LIMIT = 16384
OPS = {"enroll", "sync", "bind", "claim", "posted", "read", "local", "result", "retire", "firebase"}


def fields(pairs):
    data = {}
    for key, value in pairs:
        require(key not in data)
        data[key] = value
    return data


def reject_constant(_):
    raise Rejected()


class App:
    def __init__(self, ledger, firebase=None):
        self.ledger, self.firebase = ledger, firebase

    def handle(self, environ):
        require(environ["REQUEST_METHOD"] == "POST", 405, "post_required")
        require(not environ.get("QUERY_STRING"))
        path = environ["PATH_INFO"]
        op = path.rsplit("/", 1)[-1]
        require(path == "/notify" or (op in OPS and path == "/v1/" + op), 404, "missing")
        content_type = environ.get("CONTENT_TYPE", "").partition(";")[0].strip().lower()
        require(content_type == "application/json", 415, "json_required")
        length = environ.get("CONTENT_LENGTH", "")
        require(length.isdigit() and len(length) < 8 and 0 < int(length) <= LIMIT, 413, "size")
        token = environ.get("HTTP_AUTHORIZATION", "")
        require(token.startswith("Bearer "), 401, "unknown")
        raw = environ["wsgi.input"].read(int(length))
        require(len(raw) == int(length))
        payload = json.loads(raw.decode("utf8"), object_pairs_hook=fields, parse_constant=reject_constant)
        return self.ledger.apply(op, token[7:], payload, self.firebase)

    def __call__(self, environ, start_response):
        try:
            reply = self.handle(environ)
            status = 200
        except Rejected as problem:
            status, reply = problem.status, {"error": problem.reason}
        except (ValueError, TypeError, RecursionError, UnicodeError, OverflowError):
            status, reply = 400, {"error": "invalid"}
        except Exception:
            status, reply = 503, {"error": "unavailable"}
        data = json.dumps(reply, separators=(",", ":"), allow_nan=False).encode()
        start_response(
            "%d %s" % (status, HTTPStatus(status).phrase),
            [("Content-Type", "application/json"), ("Cache-Control", "no-store"), ("Content-Length", str(len(data)))],
        )
        return [data]


def firebase_settings(file):
    # This file contains only the public client options. Never serve an
    # arbitrary google-services.json file, ADC file or user-controlled URL.
    raw = json.loads(Path(file).read_text(encoding="utf8"), object_pairs_hook=fields)
    require(type(raw) is dict and set(raw) == {"project", "application", "key", "package"})
    require(all(type(value) is str for value in raw.values()))
    require(re.fullmatch(r"[a-z][a-z0-9-]{4,28}[a-z0-9]", raw["project"]))
    require(re.fullmatch(r"1:[0-9]{4,24}:android:[a-f0-9]{12,64}", raw["application"]))
    require(re.fullmatch(r"AIza[A-Za-z0-9_-]{35}", raw["key"]))
    require(raw["package"] in {"app.hermes.android", "app.hermes.android.debug", "app.hermes.android.preview"})
    return raw


def wake_body(fid):
    # All registrations of the same app instance use the same empty wake.
    # No invitation, owner, bot, session, event, request or preview goes to FCM.
    return {
        "message": {
            "fid": fid,
            "data": {"hermes_sync": "1"},
            "android": {"priority": "HIGH", "ttl": "90s", "collapse_key": "hermes_sync"},
        }
    }


class Firebase:
    def __init__(self, config):
        import google.auth
        from google.auth.transport.requests import AuthorizedSession

        credentials, _ = google.auth.default(scopes=["https://www.googleapis.com/auth/firebase.messaging"])
        self.http = AuthorizedSession(credentials)
        self.url = "https://fcm.googleapis.com/v1/projects/" + config["project"] + "/messages:send"

    def send(self, fid):
        response = self.http.post(self.url, json=wake_body(fid), allow_redirects=False, timeout=8)
        result = response.json()
        if response.status_code == 200 and type(result.get("name")) is str and result["name"]:
            return "sent"  # accepted by FCM, no claim about display on Android
        details = result.get("error", {}).get("details", [])
        if response.status_code == 404 and any(
            isinstance(item, dict)
            and item.get("@type") == "type.googleapis.com/google.firebase.fcm.v1.FcmError"
            and item.get("errorCode") == "UNREGISTERED"
            for item in details
        ):
            return "invalid"
        return "retry"


def deliver(ledger, firebase):
    row = ledger.next_wake()
    if row is None:
        return False
    try:
        outcome = firebase.send(row["fid"])
    except Exception:
        outcome = "retry"
    ledger.wake_result(row, outcome)
    return True


def work(ledger, firebase):
    while True:
        try:
            if not deliver(ledger, firebase):
                time.sleep(1)
        except (OSError, sqlite3.Error):
            time.sleep(5)


class Quiet(WSGIRequestHandler):
    def log_message(self, fmt, *args):
        pass


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--db", required=True)
    parts = parser.add_subparsers(dest="operation", required=True)
    invite = parts.add_parser("invite")
    invite.add_argument("--install", required=True)
    invite.add_argument("--scope", required=True)
    retire = parts.add_parser("retire")
    retire.add_argument("--device", required=True)
    parts.add_parser("summary")
    serve = parts.add_parser("serve")
    serve.add_argument("--port", type=int, default=8719)
    serve.add_argument("--firebase")
    args = parser.parse_args()
    if hasattr(os, "umask"):
        os.umask(0o077)
    try:
        ledger = Ledger(args.db)
        if args.operation == "invite":
            print(ledger.invite(args.install, args.scope))
        elif args.operation == "retire":
            ledger.revoke(args.device)
        elif args.operation == "summary":
            print(json.dumps(ledger.summary()))
        else:
            cfg = firebase_settings(args.firebase) if args.firebase else None
            with make_server("127.0.0.1", args.port, App(ledger, cfg), handler_class=Quiet) as server:
                if cfg:
                    sender = Firebase(cfg)
                    threading.Thread(target=work, args=(ledger, sender), daemon=True).start()
                server.serve_forever()
    except Rejected as failure:
        parser.error(failure.reason)
    except (ValueError, OSError, ImportError, sqlite3.Error):
        parser.error("Check local configuration, permissions and optional dependencies.")


if __name__ == "__main__":
    main()
