"""Unit tests for the isolated phone_calendar embedded-gateway plugin."""
import io
import json
import os
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import phone_calendar
from phone_calendar import events


class _StubCalendarBridge:
    def __init__(self, handler_fn):
        self.handler_fn = handler_fn
        self.requests = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self):
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length)
                outer.requests.append({
                    "path": self.path,
                    "headers": {k.lower(): v for k, v in self.headers.items()},
                    "body": json.loads(raw.decode("utf-8")),
                })
                status, response = outer.handler_fn(self.path, self.headers, outer.requests[-1]["body"])
                encoded = json.dumps(response, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(encoded)))
                self.end_headers()
                self.wfile.write(encoded)

            def log_message(self, format, *args):
                pass

        self.server = HTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        self.grant = "a1" * 32
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, exc_type, exc, tb):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)


class PhoneCalendarRegistrationAndIsolationTest(unittest.TestCase):
    def test_register_exposes_only_phone_calendar_on_local_channel(self):
        calls = []
        phone_calendar.register(SimpleNamespace(register_tool=lambda **tool: calls.append(tool)))
        self.assertEqual(len(calls), 1)
        tool = calls[0]
        self.assertEqual(tool["name"], "phone_calendar")
        self.assertEqual(tool["toolset"], "phone_calendar")
        schema = json.loads(json.dumps(tool["schema"]))
        self.assertEqual(schema["name"], "phone_calendar")
        self.assertFalse(schema["parameters"]["additionalProperties"])
        self.assertEqual(schema["parameters"]["required"], ["action"])
        self.assertEqual(
            schema["parameters"]["properties"]["action"]["enum"],
            ["list_calendars", "list", "find", "create", "reschedule", "update", "delete"],
        )
        self.assertEqual(
            schema["parameters"]["properties"]["recurrence_scope"]["enum"],
            ["this_only", "following", "all"],
        )
        self.assertIn("LOCAL_CALENDAR_BRIDGE", schema["description"])
        self.assertIn("system_calendar", schema["description"])
        self.assertNotIn("CONNECTOR_V2", schema["description"].replace("not exposed through CONNECTOR_V2", ""))

    def test_rejects_connector_channel_or_unknown_fields(self):
        for bad in (
            {"action": "list_calendars", "channel": "CONNECTOR_V2"},
            {"action": "list_calendars", "task_id": "t-1"},
            {"action": "create", "title": "Standup", "start": "2026-12-30T09:00:00+08:00",
             "end": "2026-12-30T09:30:00+08:00", "connector": "v2"},
            {"action": "delete", "event_id": "e1", "reminder_minutes": [15]},
        ):
            with self.subTest(bad=bad):
                res = json.loads(phone_calendar.handle(bad))
                self.assertEqual(res["code"], "invalid_request")
                self.assertEqual(res["channel"], "LOCAL_CALENDAR_BRIDGE")


class PhoneCalendarValidationTest(unittest.TestCase):
    def test_fails_closed_on_missing_or_invalid_timezone(self):
        naive = {
            "action": "create",
            "title": "Meeting",
            "start": "2026-12-30T09:00:00",
            "end": "2026-12-30T10:00:00",
            "reminder_minutes": [15],
        }
        with patch.object(events.http.client, "HTTPConnection") as http_conn:
            res = json.loads(phone_calendar.handle(naive))
            http_conn.assert_not_called()
        self.assertEqual(res["code"], "missing_timezone")

        bad_zone = {
            "action": "create",
            "title": "Meeting",
            "start": "2026-12-30T09:00:00+08:00",
            "end": "2026-12-30T10:00:00+08:00",
            "timezone": "Mars/Olympus",
        }
        res = json.loads(phone_calendar.handle(bad_zone))
        self.assertEqual(res["code"], "invalid_timezone")

        recurring_without_zone = {
            "action": "create",
            "title": "Weekly sync",
            "start": "2026-12-30T09:00:00+08:00",
            "end": "2026-12-30T10:00:00+08:00",
            "rrule": "FREQ=WEEKLY;BYDAY=WE",
        }
        res = json.loads(phone_calendar.handle(recurring_without_zone))
        self.assertEqual(res["code"], "missing_timezone")

    def test_fails_closed_on_invalid_reminder_offset(self):
        for bad_reminders in (15, "15", [-1], [40321], [True], [1.5], list(range(17))):
            with self.subTest(bad_reminders=bad_reminders):
                req = {
                    "action": "create",
                    "title": "Meeting",
                    "start": "2026-12-30T09:00:00+08:00",
                    "end": "2026-12-30T10:00:00+08:00",
                    "reminder_minutes": bad_reminders,
                }
                res = json.loads(phone_calendar.handle(req))
                self.assertEqual(res["code"], "invalid_reminder_offset")

    def test_normalizes_valid_reminders_and_rrule(self):
        payload = events.prepare_request({
            "action": "create",
            "title": "Daily standup",
            "start": "2026-12-30T09:00:00+08:00",
            "end": "2026-12-30T09:30:00+08:00",
            "timezone": "Asia/Shanghai",
            "rrule": "RRULE:FREQ=WEEKLY;BYDAY=FR,MO;INTERVAL=1",
            "reminder_minutes": [30, 15, 15],
        })
        self.assertEqual(payload["channel"], "LOCAL_CALENDAR_BRIDGE")
        self.assertEqual(payload["reminder_minutes"], [15, 30])
        self.assertEqual(payload["rrule"], "FREQ=WEEKLY;BYDAY=MO,FR")

    def test_recurring_scope_requires_valid_enum_and_instance_start(self):
        bad_scope = events.handle({
            "action": "reschedule",
            "event_id": "evt-1",
            "new_start": "2026-12-30T10:00:00+08:00",
            "recurrence_scope": "series",
        })
        self.assertEqual(json.loads(bad_scope)["code"], "invalid_recurrence_scope")

        missing_instance = events.handle({
            "action": "reschedule",
            "event_id": "evt-1",
            "new_start": "2026-12-30T10:00:00+08:00",
            "recurrence_scope": "this_only",
        })
        self.assertEqual(json.loads(missing_instance)["code"], "instance_start_required")

        missing_instance_following = events.handle({
            "action": "delete",
            "event_id": "evt-1",
            "recurrence_scope": "following",
        })
        self.assertEqual(json.loads(missing_instance_following)["code"], "instance_start_required")

    def test_fails_closed_when_bridge_env_missing_or_invalid(self):
        req = {"action": "list_calendars"}
        with patch.dict(os.environ, {}, clear=True):
            self.assertEqual(json.loads(events.handle(req))["code"], "bridge_unavailable")
        with patch.dict(os.environ, {"PHONE_CALENDAR_PORT": "99999", "PHONE_CALENDAR_GRANT": "ab" * 32}, clear=True):
            self.assertEqual(json.loads(events.handle(req))["code"], "bridge_unavailable")
        with patch.dict(os.environ, {"PHONE_CALENDAR_PORT": "12345", "PHONE_CALENDAR_GRANT": "short"}, clear=True):
            self.assertEqual(json.loads(events.handle(req))["code"], "bridge_unavailable")

    def test_update_rejects_empty_or_conflicting_clear_flags(self):
        self.assertEqual(
            json.loads(events.handle({"action": "update", "event_id": "e1"}))["code"],
            "invalid_request",
        )
        self.assertEqual(
            json.loads(events.handle({"action": "update", "event_id": "e1", "clear_notes": False}))["code"],
            "invalid_request",
        )
        self.assertEqual(
            json.loads(events.handle({"action": "update", "event_id": "e1", "notes": "hi", "clear_notes": True}))["code"],
            "invalid_request",
        )
        self.assertEqual(
            json.loads(events.handle({"action": "reschedule", "new_start": "2026-12-30T10:00:00+08:00"}))["code"],
            "invalid_request",
        )


class PhoneCalendarLoopbackBridgeTest(unittest.TestCase):
    def test_create_reschedule_and_delete_send_bearer_without_origin(self):
        def respond(path, headers, body):
            action = body["action"]
            if action == "create":
                return 200, {
                    "channel": "LOCAL_CALENDAR_BRIDGE",
                    "reminder_owner": "system_calendar",
                    "created": True,
                    "event": {
                        "id": "e-1",
                        "title": body["title"],
                        "start": body["start"],
                        "end": body["end"],
                        "reminder_minutes": body["reminder_minutes"],
                    },
                    "active_alert_times": ["2026-12-30T08:45:00+08:00"],
                }
            if action == "reschedule":
                return 200, {
                    "channel": "LOCAL_CALENDAR_BRIDGE",
                    "reminder_owner": "system_calendar",
                    "updated": True,
                    "previous_start": "2026-12-30T09:00:00+08:00",
                    "previous_end": "2026-12-30T10:00:00+08:00",
                    "previous_reminder_minutes": [15],
                    "previous_alert_times": ["2026-12-30T08:45:00+08:00"],
                    "active_alert_times": ["2026-12-30T09:45:00+08:00"],
                    "silenced_alert_times": ["2026-12-30T08:45:00+08:00"],
                    "applied_scope": "single",
                }
            return 200, {
                "channel": "LOCAL_CALENDAR_BRIDGE",
                "reminder_owner": "system_calendar",
                "deleted": True,
                "silent": True,
                "active_alert_times": [],
                "silenced_alert_times": ["2026-12-30T09:45:00+08:00"],
                "applied_scope": "single",
            }

        with _StubCalendarBridge(respond) as bridge:
            env = {"PHONE_CALENDAR_PORT": str(bridge.port), "PHONE_CALENDAR_GRANT": bridge.grant}
            with patch.dict(os.environ, env, clear=True):
                created = json.loads(phone_calendar.handle({
                    "action": "create",
                    "title": "明早开会",
                    "start": "2026-12-30T09:00:00+08:00",
                    "end": "2026-12-30T10:00:00+08:00",
                    "reminder_minutes": [15],
                }))
                moved = json.loads(phone_calendar.handle({
                    "action": "reschedule",
                    "event_id": "e-1",
                    "new_start": "2026-12-30T10:00:00+08:00",
                }))
                deleted = json.loads(phone_calendar.handle({
                    "action": "delete",
                    "event_id": "e-1",
                }))

        self.assertEqual(created["active_alert_times"], ["2026-12-30T08:45:00+08:00"])
        self.assertEqual(moved["silenced_alert_times"], ["2026-12-30T08:45:00+08:00"])
        self.assertEqual(moved["active_alert_times"], ["2026-12-30T09:45:00+08:00"])
        self.assertTrue(deleted["deleted"])
        self.assertTrue(deleted["silent"])
        self.assertEqual(deleted["active_alert_times"], [])
        for req in bridge.requests:
            self.assertEqual(req["path"], "/phone/calendar")
            self.assertEqual(req["headers"]["authorization"], "Bearer " + bridge.grant)
            self.assertNotIn("origin", req["headers"])
            self.assertEqual(req["body"]["channel"], "LOCAL_CALENDAR_BRIDGE")

    def test_surfaces_ambiguous_match_candidates_and_rejects_spoofed_owner(self):
        def ambiguous(path, headers, body):
            return 409, {
                "code": "ambiguous_event_match",
                "error": "Multiple events match query.",
                "candidates": [
                    {"id": "e-1", "title": "Meeting", "start": "2026-12-30T09:00:00+08:00", "secret": "drop-me"},
                    {"id": "e-2", "title": "Meeting", "start": "2026-12-30T14:00:00+08:00"},
                ],
            }

        with _StubCalendarBridge(ambiguous) as bridge:
            env = {"PHONE_CALENDAR_PORT": str(bridge.port), "PHONE_CALENDAR_GRANT": bridge.grant}
            with patch.dict(os.environ, env, clear=True):
                res = json.loads(phone_calendar.handle({
                    "action": "reschedule",
                    "query": "Meeting",
                    "new_start": "2026-12-30T10:00:00+08:00",
                }))
        self.assertEqual(res["code"], "ambiguous_event_match")
        self.assertEqual(len(res["candidates"]), 2)
        self.assertNotIn("secret", res["candidates"][0])

        response = io.BytesIO(json.dumps({"channel": "LOCAL_CALENDAR_BRIDGE", "reminder_owner": "alarm_manager"}).encode())
        response.status = 200
        bad_owner = json.loads(events.read_response(response))
        self.assertEqual(bad_owner["code"], "bridge_error")


if __name__ == "__main__":
    unittest.main()
