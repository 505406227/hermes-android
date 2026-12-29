"""Unit tests for the task-bound phone_calendar embedded-gateway plugin (#1263)."""
import json
import os
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import phone_calendar
from phone_calendar import events


class _StubRoute:
    def __init__(self, handler=None, device_id="phone-1", withdrawn=False, connected=True):
        self.descriptor = {"device_id": device_id} if device_id is not None else {}
        self.withdrawn = withdrawn
        self._connected = connected
        self._handler = handler
        self.calls = []

    def connected(self):
        return self._connected

    def request(self, method, params, **kwargs):
        self.calls.append((method, params, kwargs))
        if self._handler is None:
            raise AssertionError("route.request should not have been called")
        return self._handler(method, params, kwargs)


class PhoneCalendarRegistrationAndRoutingTest(unittest.TestCase):
    def _mock_binding(self, route_fn, interrupted=False):
        return patch.dict(
            sys.modules,
            {
                "tools.context": SimpleNamespace(is_interrupted=lambda: interrupted),
                "tools.user_device.binding": SimpleNamespace(route_for_task=route_fn),
            },
        )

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
        self.assertIn("LOCAL_CALENDAR_BRIDGE", schema["description"])
        self.assertIn("system_calendar", schema["description"])
        self.assertIn("outcome_unknown", schema["description"])
        self.assertNotIn("CONNECTOR_V2", schema["description"].replace("not exposed through CONNECTOR_V2", ""))

    def test_no_standalone_port_or_grant_env_bypass(self):
        source = Path(events.__file__).read_text(encoding="utf-8")
        self.assertNotIn("PHONE_CALENDAR_PORT", source)
        self.assertNotIn("PHONE_CALENDAR_GRANT", source)
        self.assertNotIn("http.client", source)
        env = {"PHONE_CALENDAR_PORT": "12345", "PHONE_CALENDAR_GRANT": "ab" * 32}
        with patch.dict(os.environ, env, clear=True):
            res = json.loads(phone_calendar.handle({"action": "list_calendars"}))
        self.assertEqual(res["code"], "missing_task_route")

    def test_missing_task_id_or_route_errors_fail_closed_without_execution(self):
        for bad_task in (None, "", "   ", 123, "bad\ntask"):
            with self.subTest(bad_task=bad_task):
                called = []
                with self._mock_binding(lambda tid: called.append(tid)):
                    res = json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id=bad_task))
                self.assertEqual(res["code"], "missing_task_route")
                self.assertEqual(called, [])

        def boom(tid):
            raise RuntimeError("binding lookup failed")

        with self._mock_binding(boom):
            res = json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="task-1"))
        self.assertEqual(res["code"], "route_unavailable")

        for route in (
            None,
            _StubRoute(withdrawn=True),
            _StubRoute(connected=False),
            _StubRoute(device_id=None),
        ):
            with self.subTest(route=route):
                with self._mock_binding(lambda tid, r=route: r):
                    res = json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="task-1"))
                self.assertIn(res["code"], ("route_unavailable", "ownership_required"))

    def test_rejects_model_spoofed_ownership_and_channel_fields_before_dispatch(self):
        route = _StubRoute()
        spoof_cases = (
            {"action": "list_calendars", "channel": "CONNECTOR_V2"},
            {"action": "list_calendars", "bot_profile": "other-bot"},
            {"action": "list_calendars", "profile": "other-bot"},
            {"action": "list_calendars", "device_id": "other-device"},
            {"action": "list_calendars", "session_id": "other-session"},
            {"action": "list_calendars", "account_identity": "other-account"},
            {"action": "list_calendars", "server_origin": "https://other.example"},
            {"action": "list_calendars", "task_id": "other-task"},
            {"action": "list_calendars", "call_id": "call-spoof"},
            {"action": "list_calendars", "idempotency_key": "idem-spoof"},
            {"action": "list_calendars", "connector": "v2"},
            {"action": "delete", "event_id": "e1", "reminder_minutes": [15]},
        )
        with self._mock_binding(lambda tid: route):
            for bad in spoof_cases:
                with self.subTest(bad=bad):
                    res = json.loads(phone_calendar.handle(bad, task_id="task-1", tool_call_id="tc-1"))
                    self.assertEqual(res["code"], "invalid_request")
                    self.assertEqual(res["channel"], "LOCAL_CALENDAR_BRIDGE")
        self.assertEqual(route.calls, [])

    def test_interrupted_task_fails_closed_before_dispatch(self):
        route = _StubRoute()
        with self._mock_binding(lambda tid: route, interrupted=True):
            res = json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="task-1"))
        self.assertEqual(res["code"], "cancelled")
        self.assertEqual(route.calls, [])


class PhoneCalendarValidationTest(unittest.TestCase):
    def test_fails_closed_on_missing_or_invalid_timezone(self):
        route = _StubRoute()
        for bad in (
            {
                "action": "create", "title": "Meeting",
                "start": "2026-12-30T09:00:00", "end": "2026-12-30T10:00:00",
                "reminder_minutes": [15],
            },
            {
                "action": "create", "title": "Weekly sync",
                "start": "2026-12-30T09:00:00+08:00", "end": "2026-12-30T10:00:00+08:00",
                "rrule": "FREQ=WEEKLY;BYDAY=WE",
            },
        ):
            with patch.dict(sys.modules, {
                "tools.context": SimpleNamespace(is_interrupted=lambda: False),
                "tools.user_device.binding": SimpleNamespace(route_for_task=lambda tid: route),
            }):
                res = json.loads(phone_calendar.handle(bad, task_id="task-1"))
            self.assertEqual(res["code"], "missing_timezone")
        self.assertEqual(route.calls, [])

        with self.assertRaises(events.CalendarRequestError) as ctx:
            events.prepare_request({
                "action": "create", "title": "Meeting",
                "start": "2026-12-30T09:00:00+08:00", "end": "2026-12-30T10:00:00+08:00",
                "timezone": "Mars/Olympus",
            })
        self.assertEqual(ctx.exception.code, "invalid_timezone")

    def test_fails_closed_on_invalid_reminder_offset_and_signed_rrule_digits(self):
        for bad_reminders in (15, "15", [-1], [40321], [True], [1.5], list(range(17))):
            with self.subTest(bad_reminders=bad_reminders):
                with self.assertRaises(events.CalendarRequestError) as ctx:
                    events.prepare_request({
                        "action": "create", "title": "Meeting",
                        "start": "2026-12-30T09:00:00+08:00", "end": "2026-12-30T10:00:00+08:00",
                        "reminder_minutes": bad_reminders,
                    })
                self.assertEqual(ctx.exception.code, "invalid_reminder_offset")

        for bad_rule in ("FREQ=WEEKLY;INTERVAL=+2", "FREQ=DAILY;COUNT=+5", "FREQ=HOURLY"):
            with self.subTest(bad_rule=bad_rule):
                with self.assertRaises(events.CalendarRequestError) as ctx:
                    events.prepare_request({
                        "action": "create", "title": "Meeting",
                        "start": "2026-12-30T09:00:00+08:00", "end": "2026-12-30T10:00:00+08:00",
                        "timezone": "Asia/Shanghai", "rrule": bad_rule,
                    })
                self.assertEqual(ctx.exception.code, "invalid_rrule")

    def test_normalizes_valid_reminders_rrule_and_rejects_noop_clear_and_unscoped_instance(self):
        payload = events.prepare_request({
            "action": "create",
            "title": "Daily standup",
            "start": "2026-12-30T09:00:00+08:00",
            "end": "2026-12-30T09:30:00+08:00",
            "timezone": "Asia/Shanghai",
            "rrule": "RRULE:FREQ=WEEKLY;BYDAY=FR,MO;INTERVAL=1",
            "reminder_minutes": [30, 15, 15],
        })
        self.assertEqual(payload["reminder_minutes"], [15, 30])
        self.assertEqual(payload["rrule"], "FREQ=WEEKLY;BYDAY=MO,FR")

        for bad, code in (
            ({"action": "update", "event_id": "e1", "clear_notes": False}, "invalid_request"),
            ({"action": "update", "event_id": "e1", "notes": "hi", "clear_notes": True}, "invalid_request"),
            ({"action": "reschedule", "event_id": "e1", "new_start": "2026-12-30T10:00:00+08:00",
              "recurrence_scope": "this_only"}, "instance_start_required"),
            ({"action": "delete", "event_id": "e1", "recurrence_scope": "following"}, "instance_start_required"),
            ({"action": "delete", "event_id": "e1", "recurrence_scope": "series"}, "invalid_recurrence_scope"),
        ):
            with self.subTest(bad=bad):
                with self.assertRaises(events.CalendarRequestError) as ctx:
                    events.prepare_request(bad)
                self.assertEqual(ctx.exception.code, code)


class PhoneCalendarRouteLifecycleAndIdempotencyTest(unittest.TestCase):
    def _mock_binding(self, route):
        return patch.dict(
            sys.modules,
            {
                "tools.context": SimpleNamespace(is_interrupted=lambda: False),
                "tools.user_device.binding": SimpleNamespace(route_for_task=lambda tid: route),
            },
        )

    def test_timeout_or_disconnect_on_mutation_returns_outcome_unknown(self):
        for exc in (TimeoutError("20s"), ConnectionError("socket dropped")):
            with self.subTest(exc=type(exc).__name__):
                def fail(method, params, kwargs):
                    raise exc

                route = _StubRoute(handler=fail)
                with self._mock_binding(route):
                    res = json.loads(phone_calendar.handle({
                        "action": "create",
                        "title": "Dentist",
                        "start": "2026-12-30T09:00:00+08:00",
                        "end": "2026-12-30T10:00:00+08:00",
                    }, task_id="task-7", tool_call_id="call-7"))
                self.assertEqual(res["code"], "outcome_unknown")
                self.assertFalse(res["retry_safe"])
                self.assertIn("Do not retry-create blindly", res["error"])
                self.assertEqual(res["call_id"], "call-7")
                self.assertEqual(len(res["idempotency_key"]), 64)
                self.assertEqual(len(route.calls), 1)

        def read_timeout(method, params, kwargs):
            raise TimeoutError("20s")

        read_route = _StubRoute(handler=read_timeout)
        with self._mock_binding(read_route):
            res = json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="task-7", tool_call_id="r-1"))
        self.assertEqual(res["code"], "timeout")
        self.assertTrue(res["retry_safe"])

    def test_same_tool_call_reuses_idempotency_key_and_verifies_owner(self):
        seen_keys = []

        def respond(method, params, kwargs):
            self.assertEqual(method, "device.calendar")
            self.assertEqual(params["device_id"], "phone-1")
            self.assertEqual(params["channel"], "LOCAL_CALENDAR_BRIDGE")
            seen_keys.append(params["idempotency_key"])
            action = params["request"]["action"]
            if action == "create":
                return {
                    "channel": "LOCAL_CALENDAR_BRIDGE",
                    "reminder_owner": "system_calendar",
                    "created": True,
                    "replayed": len(seen_keys) > 1,
                    "active_alert_times": ["2026-12-30T08:45:00+08:00"],
                }
            if action == "reschedule":
                return {
                    "channel": "LOCAL_CALENDAR_BRIDGE",
                    "reminder_owner": "system_calendar",
                    "updated": True,
                    "silenced_alert_times": ["2026-12-30T08:45:00+08:00"],
                    "active_alert_times": ["2026-12-30T09:45:00+08:00"],
                }
            return {"channel": "LOCAL_CALENDAR_BRIDGE", "reminder_owner": "alarm_manager"}

        route = _StubRoute(handler=respond)
        with self._mock_binding(route):
            req = {
                "action": "create", "title": "明早开会",
                "start": "2026-12-30T09:00:00+08:00", "end": "2026-12-30T10:00:00+08:00",
                "reminder_minutes": [15],
            }
            first = json.loads(phone_calendar.handle(req, task_id="task-9", tool_call_id="tc-9"))
            replay = json.loads(phone_calendar.handle(req, task_id="task-9", tool_call_id="tc-9"))
            moved = json.loads(phone_calendar.handle({
                "action": "reschedule", "event_id": "e-1", "new_start": "2026-12-30T10:00:00+08:00",
            }, task_id="task-9", tool_call_id="tc-10"))
            spoofed_owner = json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="task-9"))

        self.assertEqual(seen_keys[0], seen_keys[1])
        self.assertNotEqual(seen_keys[0], seen_keys[2])
        self.assertFalse(first["replayed"])
        self.assertTrue(replay["replayed"])
        self.assertEqual(moved["silenced_alert_times"], ["2026-12-30T08:45:00+08:00"])
        self.assertEqual(moved["active_alert_times"], ["2026-12-30T09:45:00+08:00"])
        self.assertEqual(spoofed_owner["code"], "bridge_error")


if __name__ == "__main__":
    unittest.main()
