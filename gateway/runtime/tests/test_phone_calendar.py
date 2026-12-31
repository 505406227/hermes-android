"""Unit tests for phone_calendar over upstream v1.1.2 plugin.request (#1267, #1273)."""
import contextvars
import json
import os
import sys
import unittest
from contextlib import contextmanager
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import phone_calendar
from phone_calendar import events

_TOOL_CALL_ID_VAR: contextvars.ContextVar[str] = contextvars.ContextVar("approval_tool_call_id", default="")


def _approval_context_module():
    return SimpleNamespace(
        current_tool_call_id=lambda: _TOOL_CALL_ID_VAR.get(),
        set_current_observability_context=lambda **kw: _TOOL_CALL_ID_VAR.set(kw.get("tool_call_id", "")),
        reset_current_observability_context=lambda token: _TOOL_CALL_ID_VAR.reset(token),
    )


@contextmanager
def _bind_upstream_call(tool_call_id: str):
    token = _TOOL_CALL_ID_VAR.set(tool_call_id)
    try:
        yield
    finally:
        _TOOL_CALL_ID_VAR.reset(token)


class _StubClientError(Exception):
    def __init__(self, message: str, reason: str = "unanswered"):
        super().__init__(message)
        self.reason = reason


class PhoneCalendarPluginRequestTest(unittest.TestCase):
    def _mock_runtime(self, interrupted=False, include_approval=True):
        modules = {"tools.context": SimpleNamespace(is_interrupted=lambda: interrupted)}
        if include_approval:
            modules["approval.context"] = _approval_context_module()
        return patch.dict(sys.modules, modules)

    def _register(self, request_client):
        calls = []
        phone_calendar.register(
            SimpleNamespace(
                request_client=request_client,
                register_tool=lambda **tool: calls.append(tool),
            )
        )
        self.assertEqual(len(calls), 1)
        return calls[0]

    def test_calendar_only_uses_plugin_request_without_user_device_descriptor(self):
        # Upstream tools/user_device/descriptor.py:38-43 always adds DEVICE_TOOL_NAMES
        # when any non-null UserDeviceDescriptor is declared. Using ctx.request_client
        # avoids declaring a device descriptor at all, so zero file tools are exposed.
        seen = []

        def fake_request_client(session_id, name, payload, *, timeout):
            self.assertEqual(session_id, "sess-cal-only")
            self.assertEqual(name, "calendar.execute")
            self.assertEqual(timeout, 180.0)
            self.assertEqual(payload["channel"], "LOCAL_CALENDAR_BRIDGE")
            self.assertNotIn("device_id", payload)
            seen.append((payload["call_id"], payload["idempotency_key"], payload["request"]))
            action = payload["request"]["action"]
            if action == "create":
                return {
                    "channel": "LOCAL_CALENDAR_BRIDGE",
                    "reminder_owner": "system_calendar",
                    "created": True,
                    "event": {"id": "e-1", "title": payload["request"]["title"]},
                    "active_alert_times": ["2026-12-30T08:45:00+08:00"],
                    "planned_alert_times": ["2026-12-30T08:45:00+08:00"],
                    "delivery_status": "scheduled_in_calendar_db",
                }
            if action == "reschedule":
                return {
                    "channel": "LOCAL_CALENDAR_BRIDGE",
                    "reminder_owner": "system_calendar",
                    "updated": True,
                    "silenced_alert_times": ["2026-12-30T08:45:00+08:00"],
                    "removed_alert_times": ["2026-12-30T08:45:00+08:00"],
                    "active_alert_times": ["2026-12-30T09:45:00+08:00"],
                    "planned_alert_times": ["2026-12-30T09:45:00+08:00"],
                    "delivery_status": "scheduled_in_calendar_db",
                }
            return {
                "channel": "LOCAL_CALENDAR_BRIDGE",
                "reminder_owner": "system_calendar",
                "deleted": True,
                "silent": True,
                "active_alert_times": [],
                "planned_alert_times": [],
                "silenced_alert_times": ["2026-12-30T09:45:00+08:00"],
                "removed_alert_times": ["2026-12-30T09:45:00+08:00"],
                "delivery_status": "removed_from_calendar_db",
            }

        tool = self._register(fake_request_client)
        self.assertEqual(tool["name"], "phone_calendar")
        self.assertEqual(tool["toolset"], "phone_calendar")
        source = Path(events.__file__).read_text(encoding="utf-8")
        self.assertNotIn("route_for_task", source)
        self.assertNotIn("device.calendar", source)
        self.assertNotIn("RPC_METHOD", source)
        self.assertNotIn("import uuid", source)
        self.assertNotIn('kwargs.get("tool_call_id")', source)
        self.assertNotIn("http.client", source)

        dispatch_kwargs = {"task_id": "task-1", "session_id": "sess-cal-only", "conversation_id": "c-1"}
        with self._mock_runtime():
            with _bind_upstream_call("call_create"):
                created = json.loads(tool["handler"]({
                    "action": "create", "title": "明早开会",
                    "start": "2026-12-30T09:00:00+08:00", "end": "2026-12-30T10:00:00+08:00",
                    "reminder_minutes": [15],
                }, **dispatch_kwargs))
                replay = json.loads(tool["handler"]({
                    "action": "create", "title": "明早开会",
                    "start": "2026-12-30T09:00:00+08:00", "end": "2026-12-30T10:00:00+08:00",
                    "reminder_minutes": [15],
                }, **dispatch_kwargs))
            with _bind_upstream_call("call_move"):
                moved = json.loads(tool["handler"]({
                    "action": "reschedule", "event_id": "e-1", "new_start": "2026-12-30T10:00:00+08:00",
                }, **dispatch_kwargs))
            with _bind_upstream_call("call_del"):
                deleted = json.loads(tool["handler"]({"action": "delete", "event_id": "e-1"}, **dispatch_kwargs))

        self.assertEqual(seen[0][1], seen[1][1])
        self.assertNotEqual(seen[0][1], seen[2][1])
        self.assertTrue(created["created"])
        self.assertTrue(replay["created"])
        self.assertEqual(moved["silenced_alert_times"], ["2026-12-30T08:45:00+08:00"])
        self.assertEqual(moved["active_alert_times"], ["2026-12-30T09:45:00+08:00"])
        self.assertEqual(moved["removed_alert_times"], ["2026-12-30T08:45:00+08:00"])
        self.assertEqual(moved["planned_alert_times"], ["2026-12-30T09:45:00+08:00"])
        self.assertEqual(moved["delivery_status"], "scheduled_in_calendar_db")
        self.assertTrue(deleted["deleted"])
        self.assertTrue(deleted["silent"])
        self.assertEqual(deleted["planned_alert_times"], [])
        self.assertEqual(deleted["removed_alert_times"], ["2026-12-30T09:45:00+08:00"])
        self.assertEqual(deleted["delivery_status"], "removed_from_calendar_db")
        for payload in (created, replay, moved, deleted):
            for hidden in ("channel", "call_id", "idempotency_key", "retry_safe", "replayed"):
                self.assertNotIn(hidden, payload)

    def test_weekly_days_reach_create_and_update_without_losing_spaced_tokens(self):
        requests = []

        def capture(session_id, name, payload, *, timeout):
            request = payload["request"]
            requests.append(request)
            return {"channel": events.CHANNEL, "reminder_owner": events.REMINDER_OWNER, "event": {"rrule": request["rrule"]}}

        tool = self._register(capture)
        create = {
            "action": "create", "title": "Standup", "start": "2026-12-30T09:00:00Z", "end": "2026-12-30T10:00:00Z",
        }
        update = {"action": "update", "event_id": "e-1", "recurrence_scope": "all"}
        rules = (
            ("FREQ=WEEKLY;BYDAY=MO, WE, FR", "FREQ=WEEKLY;BYDAY=MO,WE,FR"),
            ("RRULE:count=10;BYDAY=fr , we , Mo , FR;freq=weekly;interval=2",
             "FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE,FR;COUNT=10"),
            ("FREQ=WEEKLY;BYDAY=su , sa , fr , th , we , tu , mo;UNTIL=20271231",
             "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR,SA,SU;UNTIL=20271231"),
        )
        with self._mock_runtime():
            for action in (create, update):
                for raw, expected in rules:
                    with self.subTest(action=action["action"], rrule=raw), _bind_upstream_call(f"call-{len(requests)}"):
                        result = json.loads(tool["handler"](
                            dict(action, timezone="UTC", rrule=raw), task_id="t", session_id="s",
                        ))
                        self.assertEqual(requests[-1]["rrule"], expected)
                        self.assertEqual(result["event"]["rrule"], expected)
        self.assertEqual(len(requests), 2 * len(rules))

    def test_invalid_weekly_days_never_reach_the_phone(self):
        sent = []
        tool = self._register(lambda *args, **kwargs: sent.append(args))
        with self._mock_runtime(), _bind_upstream_call("invalid-days"):
            for days in ("", "MO,", ",WE", "MO, ,FR", "MO,,FR", "MO,XX,FR", "1MO", "MO;BYDAY=WE"):
                with self.subTest(days=days):
                    result = json.loads(tool["handler"]({
                        "action": "update", "event_id": "e-1", "timezone": "UTC", "rrule": f"FREQ=WEEKLY;BYDAY={days}",
                    }, task_id="t", session_id="s"))
                    self.assertEqual(result["code"], "invalid_rrule")
        self.assertEqual(sent, [])

    def test_missing_call_id_session_id_task_id_and_refusal_fail_closed(self):
        called = []

        def fake_client(session_id, name, payload, *, timeout):
            called.append((session_id, name, payload))
            return {"channel": "LOCAL_CALENDAR_BRIDGE", "reminder_owner": "system_calendar"}

        tool = self._register(fake_client)
        with self._mock_runtime():
            self.assertEqual(
                json.loads(tool["handler"]({"action": "list_calendars"}, task_id="task-1", session_id="s-1"))["code"],
                "missing_call_id",
            )
            with _bind_upstream_call("call-1"):
                self.assertEqual(
                    json.loads(tool["handler"]({"action": "list_calendars"}, task_id="task-1"))["code"],
                    "missing_task_route",
                )
                self.assertEqual(
                    json.loads(tool["handler"]({"action": "list_calendars"}, session_id="s-1"))["code"],
                    "missing_task_route",
                )
                self.assertEqual(
                    json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="t", session_id="s"))["code"],
                    "route_unavailable",
                )
        self.assertEqual(called, [])

    def test_per_profile_register_closures_do_not_cross_talk(self):
        profile_hits = []
        tool_a = self._register(
            lambda sid, name, payload, *, timeout: profile_hits.append(("a", sid))
            or {"channel": "LOCAL_CALENDAR_BRIDGE", "reminder_owner": "system_calendar", "calendars": []}
        )
        tool_b = self._register(
            lambda sid, name, payload, *, timeout: profile_hits.append(("b", sid))
            or {"channel": "LOCAL_CALENDAR_BRIDGE", "reminder_owner": "system_calendar", "calendars": []}
        )
        with self._mock_runtime():
            with _bind_upstream_call("call-a"):
                tool_a["handler"]({"action": "list_calendars"}, task_id="t-1", session_id="s-a")
            with _bind_upstream_call("call-b"):
                tool_b["handler"]({"action": "list_calendars"}, task_id="t-2", session_id="s-b")
        self.assertEqual(profile_hits, [("a", "s-a"), ("b", "s-b")])

    def test_unanswered_and_failed_plugin_requests_and_model_visible_hygiene(self):
        plugin_yaml = (Path(__file__).resolve().parents[1] / "phone_calendar/plugin.yaml").read_text(encoding="utf-8")
        schema_text = json.dumps(phone_calendar.SCHEMA, ensure_ascii=False)
        self.assertEqual(phone_calendar.SCHEMA["parameters"]["properties"]["recurrence_scope"]["enum"], ["all"])
        self.assertNotIn("instance_start", phone_calendar.SCHEMA["parameters"]["properties"])
        forbidden = (
            "LOCAL_CALENDAR_BRIDGE",
            "CONNECTOR_V2",
            "device.calendar",
            "plugin.request",
            "calendar.execute",
            "PhoneBridge",
            "retry_safe",
            "idempotency_key",
            "call_id",
            "check the receipt",
            "do not retry",
            "you should",
            "you must",
            "ask the user",
            "always confirm",
        )
        for text in (plugin_yaml, schema_text):
            for token in forbidden:
                self.assertNotIn(token.lower(), text.lower())

        def raise_unanswered(sid, name, payload, *, timeout):
            raise _StubClientError("no viewer answered", reason="unanswered")

        def raise_failed(sid, name, payload, *, timeout):
            raise _StubClientError("handler threw", reason="failed")

        def raise_no_client(sid, name, payload, *, timeout):
            raise _StubClientError("no client attached", reason="no_client")

        def raise_unsupported(sid, name, payload, *, timeout):
            raise _StubClientError("unsupported client request", reason="unsupported")

        def return_auth_denied(sid, name, payload, *, timeout):
            return {"error": "Calendar authorization has been revoked.", "code": "authorization_revoked"}

        tool_unanswered = self._register(raise_unanswered)
        tool_failed = self._register(raise_failed)
        tool_no_client = self._register(raise_no_client)
        tool_unsupported = self._register(raise_unsupported)
        tool_denied = self._register(return_auth_denied)
        kw = {"task_id": "task-7", "session_id": "sess-7"}
        create_args = {
            "action": "create", "title": "Dentist",
            "start": "2026-12-30T09:00:00+08:00", "end": "2026-12-30T10:00:00+08:00",
        }
        with self._mock_runtime():
            with _bind_upstream_call("call-u"):
                mut = json.loads(tool_unanswered["handler"](create_args, **kw))
                rd = json.loads(tool_unanswered["handler"]({"action": "list_calendars"}, **kw))
            with _bind_upstream_call("call-f"):
                mut_failed = json.loads(tool_failed["handler"](create_args, **kw))
                rd_failed = json.loads(tool_failed["handler"]({"action": "list_calendars"}, **kw))
            with _bind_upstream_call("call-nc"):
                mut_no_client = json.loads(tool_no_client["handler"](create_args, **kw))
            with _bind_upstream_call("call-us"):
                mut_unsupported = json.loads(tool_unsupported["handler"](create_args, **kw))
            with _bind_upstream_call("call-d"):
                denied = json.loads(tool_denied["handler"](create_args, **kw))

        self.assertEqual(mut, {
            "error": "The write outcome could not be confirmed.",
            "code": "outcome_unknown",
            "outcome_unknown": True,
        })
        self.assertEqual(rd, {"error": "Phone calendar is unavailable.", "code": "bridge_unavailable"})
        # Upstream reason="failed" is NOT proof of authorization denial.
        self.assertEqual(mut_failed, {
            "error": "The write outcome could not be confirmed.",
            "code": "outcome_unknown",
            "outcome_unknown": True,
        })
        self.assertEqual(rd_failed, {"error": "Calendar request failed.", "code": "bridge_error"})
        # Proven pre-dispatch reasons (no_client, unsupported) are bridge_unavailable, not outcome_unknown.
        self.assertEqual(mut_no_client, {"error": "Phone calendar is unavailable.", "code": "bridge_unavailable"})
        self.assertEqual(mut_unsupported, {"error": "Phone calendar is unavailable.", "code": "bridge_unavailable"})
        # Explicit authorization denial from the handler remains distinct.
        self.assertEqual(denied, {
            "error": "Calendar authorization has been revoked.",
            "code": "authorization_revoked",
        })
        for payload in (mut, rd, mut_failed, rd_failed, denied):
            for token in forbidden:
                self.assertNotIn(token.lower(), json.dumps(payload).lower())

        with patch.dict(os.environ, {"PHONE_CALENDAR_PORT": "12345", "PHONE_CALENDAR_GRANT": "ab" * 32}, clear=True):
            self.assertEqual(json.loads(phone_calendar.handle({"action": "list_calendars"}))["code"], "route_unavailable")


class PhoneCalendarValidationTest(unittest.TestCase):
    def test_timezone_reminder_rrule_and_recurrence_validation(self):
        for bad, code in (
            ({"action": "create", "title": "M", "start": "2026-12-30T09:00:00", "end": "2026-12-30T10:00:00"},
             "missing_timezone"),
            ({"action": "create", "title": "M", "start": "2026-12-30T09:00:00+08:00",
              "end": "2026-12-30T10:00:00+08:00", "timezone": "Mars/Olympus"}, "invalid_timezone"),
            ({"action": "create", "title": "M", "start": "2026-12-30T09:00:00+08:00",
              "end": "2026-12-30T10:00:00+08:00", "rrule": "FREQ=WEEKLY;BYDAY=WE"}, "missing_timezone"),
            ({"action": "create", "title": "M", "start": "2026-12-30T09:00:00+08:00",
              "end": "2026-12-30T10:00:00+08:00", "reminder_minutes": [True]}, "invalid_reminder_offset"),
            ({"action": "create", "title": "M", "start": "2026-12-30T09:00:00+08:00",
              "end": "2026-12-30T10:00:00+08:00", "timezone": "Asia/Shanghai", "rrule": "FREQ=WEEKLY;INTERVAL=+2"},
             "invalid_rrule"),
            ({"action": "update", "event_id": "e1", "clear_notes": False}, "invalid_request"),
            ({"action": "reschedule", "event_id": "e1", "new_start": "2026-12-30T10:00:00+08:00",
              "recurrence_scope": "this_only"}, "unsupported_recurrence_scope"),
            ({"action": "reschedule", "event_id": "e1", "new_start": "2026-12-30T10:00:00+08:00",
              "recurrence_scope": "following"}, "unsupported_recurrence_scope"),
            ({"action": "reschedule", "event_id": "e1", "new_start": "2026-12-30T10:00:00+08:00",
              "instance_start": "2026-12-30T09:00:00+08:00"}, "unsupported_recurrence_scope"),
            ({"action": "delete", "event_id": "e1", "recurrence_scope": "series"}, "invalid_recurrence_scope"),
            ({"action": "list_calendars", "bot_profile": "other"}, "invalid_request"),
            ({"action": "list_calendars", "device_id": "other"}, "invalid_request"),
        ):
            with self.subTest(bad=bad):
                with self.assertRaises(events.CalendarRequestError) as ctx:
                    events.prepare_request(bad)
                self.assertEqual(ctx.exception.code, code)
        self.assertEqual(
            events.prepare_request({"action": "delete", "event_id": "e1", "recurrence_scope": "all"})["recurrence_scope"],
            "all",
        )

    def test_spoofed_owner_response_is_rejected_and_candidates_are_sanitized(self):
        self.assertEqual(
            events._sanitize_public_response({"channel": "LOCAL_CALENDAR_BRIDGE", "reminder_owner": "alarm_manager"})["code"],
            "bridge_error",
        )
        cleaned = events._sanitize_public_response({
            "error": "Multiple events match query.",
            "code": "ambiguous_event_match",
            "candidates": [{"id": "e1", "title": "Sync", "secret": "drop-me"}],
            "idempotency_key": "hide-me",
        })
        self.assertEqual(cleaned["candidates"], [{"id": "e1", "title": "Sync"}])
        self.assertNotIn("idempotency_key", cleaned)

    def test_schema_and_validator_share_action_constraints_without_echoing_bad_inputs(self):
        desc = events.SCHEMA["description"]
        props = events.SCHEMA["parameters"]["properties"]
        self.assertIn("list: action, start, end, calendar_ids, query, limit", desc)
        self.assertIn("find: action, query, start, end, calendar_ids, limit", desc)
        self.assertIn("not used by list or find", desc)
        self.assertIn("planned_alert_times", desc)
        self.assertIn("removed_alert_times", desc)
        self.assertIn("scheduled_in_calendar_db", desc)
        self.assertIn("removed_from_calendar_db", desc)
        self.assertIn("no_reminders_scheduled", desc)
        self.assertIn("legacy calendar-database deletion flag", desc)
        self.assertIn("unspecified", desc)
        self.assertIn("do not confirm that OS alarms were silenced", desc)
        self.assertIn("list/find", props["start"]["description"])
        self.assertIn("list/find", props["end"]["description"])
        self.assertIn("reschedule/update/delete only", props["window_start"]["description"])
        self.assertIn("reschedule/update/delete only", props["window_end"]["description"])
        for action, params in events._ACTION_SUPPORTED_PARAMS.items():
            self.assertTrue(set(params).issubset(events._ACTION_ALLOWED_KEYS[action]))
            self.assertIn(f"{action}: {', '.join(params)}", desc)
            for p in params:
                self.assertIn(p, props)

        secret_key = "private_user_field_xyz"
        secret_val = "sensitive-payload-999"
        for action, bad_args in (
            ("list", {"action": "list", "window_start": "2027-01-01T00:00:00Z", "window_end": "2027-01-02T00:00:00Z"}),
            ("find", {"action": "find", "window_start": "2027-01-01T00:00:00Z", "window_end": "2027-01-02T00:00:00Z"}),
            ("list", {"action": "list", secret_key: secret_val}),
            ("list_calendars", {"action": "list_calendars", "bot_profile": "other"}),
        ):
            with self.subTest(action=action, bad_args=bad_args):
                with self.assertRaises(events.CalendarRequestError) as ctx:
                    events.prepare_request(bad_args)
                self.assertEqual(ctx.exception.code, "invalid_request")
                msg = ctx.exception.message
                self.assertIn(f"action '{action}'", msg)
                for p in events._ACTION_SUPPORTED_PARAMS[action]:
                    self.assertIn(p, msg)
                self.assertNotIn(secret_key, msg)
                self.assertNotIn(secret_val, msg)
                if action in ("list", "find"):
                    self.assertNotIn("window_start", msg)
                    self.assertNotIn("window_end", msg)


if __name__ == "__main__":
    unittest.main()
