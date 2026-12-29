"""Optional notification relay for a self-hosted Android installation.

The built-in server binds to loopback. Place it behind HTTPS and a small
request size / rate limit. No route changes a Hermes server or the connector.
"""

import argparse
import json
import os
import re
import select
import socket
import sqlite3
import sys
import threading
import time
from http import HTTPStatus
from pathlib import Path
from socketserver import ThreadingMixIn
from urllib.parse import parse_qsl
from wsgiref.simple_server import WSGIRequestHandler, WSGIServer, make_server

from ledger import Ledger, Rejected, require

LIMIT = 16384
ACTIVITY_LIMIT = 32768
MAX_CONCURRENT_REQUESTS = 32
REQUEST_TIMEOUT_SECONDS = 15
OPS = {"enroll", "sync", "bind", "claim", "posted", "read", "local", "result", "retire", "firebase", "activity"}
DEVICE_WAKE_PATH = re.compile(r"^/devices/([A-Za-z0-9_-]{1,128})/wake$")
ACTIVITY_QUERY_KEYS = {"device", "install", "scope", "profile_key"}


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

    def _read_json(self, environ, max_size, token, allow_empty=False):
        length = environ.get("CONTENT_LENGTH", "")
        if allow_empty and (length == "" or length == "0"):
            require(token.startswith("Bearer "), 401, "unknown")
            return {}
        content_type = environ.get("CONTENT_TYPE", "").partition(";")[0].strip().lower()
        require(content_type == "application/json", 415, "json_required")
        require(length.isdigit() and len(length) < 8 and 0 < int(length) <= max_size, 413, "size")
        require(token.startswith("Bearer "), 401, "unknown")
        raw = environ["wsgi.input"].read(int(length))
        require(len(raw) == int(length))
        return json.loads(raw.decode("utf8"), object_pairs_hook=fields, parse_constant=reject_constant)

    def handle(self, environ):
        method = environ["REQUEST_METHOD"]
        path = environ["PATH_INFO"]
        query = environ.get("QUERY_STRING", "")
        token = environ.get("HTTP_AUTHORIZATION", "")
        if path == "/v1/activity" and method == "GET":
            require(token.startswith("Bearer "), 401, "unknown")
            params = {}
            if query:
                for key, value in parse_qsl(query, keep_blank_values=True, strict_parsing=True):
                    require(key in ACTIVITY_QUERY_KEYS and key not in params)
                    params[key] = value
            return self.ledger.get_activity_by_device_token(token[7:], **params)
        require(method == "POST", 405, "post_required")
        require(not query)
        if path == "/activity":
            payload = self._read_json(environ, ACTIVITY_LIMIT, token)
            return self.ledger.record_activity(token[7:], payload)
        wake_match = DEVICE_WAKE_PATH.fullmatch(path)
        if wake_match:
            payload = self._read_json(environ, LIMIT, token, allow_empty=True)
            return self.ledger.request_device_wake(token[7:], wake_match.group(1), payload)
        op = path.rsplit("/", 1)[-1]
        require(path == "/notify" or (op in OPS and path == "/v1/" + op), 404, "missing")
        payload = self._read_json(environ, LIMIT, token)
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


def device_wake_body(fid, device_id):
    # Silent FCM data wake for background mobile_* tool execution.
    return {
        "message": {
            "fid": fid,
            "data": {"hermes_wake": "1", "device_id": device_id},
            "android": {"priority": "HIGH", "ttl": "90s", "collapse_key": "hermes_wake"},
        }
    }


class Firebase:
    def __init__(self, config):
        import google.auth
        from google.auth.transport.requests import AuthorizedSession

        credentials, _ = google.auth.default(scopes=["https://www.googleapis.com/auth/firebase.messaging"])
        self.http = AuthorizedSession(credentials)
        self.url = "https://fcm.googleapis.com/v1/projects/" + config["project"] + "/messages:send"

    def _post_wake(self, body):
        response = self.http.post(self.url, json=body, allow_redirects=False, timeout=8)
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

    def send(self, fid):
        return self._post_wake(wake_body(fid))

    def send_device_wake(self, fid, device_id):
        return self._post_wake(device_wake_body(fid, device_id))


def deliver(ledger, firebase):
    device_row = ledger.next_device_wake()
    if device_row is not None:
        try:
            if hasattr(firebase, "send_device_wake"):
                outcome = firebase.send_device_wake(device_row["fid"], device_row["target_device_id"])
            else:
                outcome = firebase.send(device_row["fid"])
        except Exception:
            outcome = "retry"
        ledger.device_wake_result(device_row, outcome)
        return True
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


class BoundedThreadingWSGIServer(ThreadingMixIn, WSGIServer):
    daemon_threads = True
    block_on_close = False
    request_queue_size = 64

    def __init__(self, server_address, handler_class, bind_and_activate=True,
                 max_concurrent=MAX_CONCURRENT_REQUESTS, request_timeout=REQUEST_TIMEOUT_SECONDS):
        self._concurrency = threading.BoundedSemaphore(max_concurrent)
        self._request_timeout = request_timeout
        super().__init__(server_address, handler_class, bind_and_activate=bind_and_activate)

    def process_request_thread(self, request, client_address):
        try:
            request.settimeout(self._request_timeout)
            super().process_request_thread(request, client_address)
        finally:
            self._concurrency.release()

    def process_request(self, request, client_address):
        if not self._concurrency.acquire(blocking=False):
            body = b'{"error":"unavailable"}'
            try:
                request.sendall(
                    b"HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\n"
                    b"Cache-Control: no-store\r\nContent-Length: 23\r\nConnection: close\r\n\r\n" + body
                )
            except OSError:
                pass
            try:
                request.shutdown(socket.SHUT_WR)
            except OSError:
                pass
            try:
                request.setblocking(False)
                deadline = time.monotonic() + 0.05
                drained = 0
                tail = b""
                saw_headers = False
                while drained < 65536:
                    if saw_headers:
                        try:
                            chunk = request.recv(4096)
                        except BlockingIOError:
                            break
                    else:
                        remaining = deadline - time.monotonic()
                        if remaining <= 0:
                            break
                        readable, _, _ = select.select([request], [], [], remaining)
                        if not readable:
                            break
                        try:
                            chunk = request.recv(4096)
                        except BlockingIOError:
                            continue
                    if not chunk:
                        break
                    drained += len(chunk)
                    if not saw_headers:
                        probe = tail + chunk
                        if b"\r\n\r\n" in probe:
                            saw_headers = True
                        else:
                            tail = probe[-3:]
            except OSError:
                pass
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client_address)
        except Exception:
            self._concurrency.release()
            self.shutdown_request(request)
            raise

    def handle_error(self, request, client_address):
        if not isinstance(sys.exc_info()[1], (TimeoutError, ConnectionError, BrokenPipeError)):
            super().handle_error(request, client_address)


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
            with make_server("127.0.0.1", args.port, App(ledger, cfg),
                             server_class=BoundedThreadingWSGIServer, handler_class=Quiet) as server:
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
