"""Unit tests for phone_calendar under upstream v1.1.2 approval.context binding (#1267)."""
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
    """Mirrors upstream v1.1.2 tools/calls.py::_approval_observability + approval/context.py:196."""
    token = _TOOL_CALL_ID_VAR.set(tool_call_id)
    try:
        yield
    finally:
        _TOOL_CALL_ID_VAR.reset(token)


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


class PhoneCalendarUpstreamCallContextTest(unittest.TestCase):
    def _mock_runtime(self, route_fn, interrupted=False, include_approval=True):
        modules = {
            "tools.context": SimpleNamespace(is_interrupted=lambda: interrupted),
            "tools.user_device.binding": SimpleNamespace(route_for_task=route_fn),
        }
        if include_approval:
            modules["approval.context"] = _approval_context_module()
        return patch.dict(sys.modules, modules)

    def test_replay_and_distinct_calls_use_approval_context_not_kwargs(self):
        seen = []

        def respond(method, params, kwargs):
            self.assertEqual(method, "device.calendar")
            self.assertEqual(params["device_id"], "phone-1")
            self.assertEqual(params["channel"], "LOCAL_CALENDAR_BRIDGE")
            seen.append((params["call_id"], params["idempotency_key"]))
            return {
                "channel": "LOCAL_CALENDAR_BRIDGE",
                "reminder_owner": "system_calendar",
                "call_id": params["call_id"],
                "idempotency_key": params["idempotency_key"],
                "replayed": len(seen) == 2,
                "created": True,
                "active_alert_times": ["2026-12-30T08:45:00+08:00"],
            }

        route = _StubRoute(handler=respond)
        req = {
            "action": "create",
            "title": "明早开会",
            "start": "2026-12-30T09:00:00+08:00",
            "end": "2026-12-30T10:00:00+08:00",
            "reminder_minutes": [15],
        }
        # Mirror upstream v1.1.2 tools/calls.py:410-418: NO tool_call_id in kwargs.
        dispatch_kwargs = {"task_id": "task-9", "session_id": "sess-9", "conversation_id": "conv-9", "user_task": "meeting"}
        with self._mock_runtime(lambda tid: route):
            with _bind_upstream_call("call_same"):
                first = json.loads(phone_calendar.handle(req, **dispatch_kwargs))
                replay = json.loads(phone_calendar.handle(req, **dispatch_kwargs))
            with _bind_upstream_call("call_second"):
                second = json.loads(phone_calendar.handle(req, **dispatch_kwargs))

        self.assertEqual(seen[0], seen[1])
        self.assertEqual(seen[0][0], "call_same")
        self.assertNotEqual(seen[0][1], seen[2][1])
        self.assertEqual(seen[2][0], "call_second")
        self.assertTrue(first["created"])
        self.assertTrue(replay["created"])
        self.assertTrue(second["created"])
        # Internal transport/debug keys must not leak to model-visible output.
        for payload in (first, replay, second):
            for hidden in ("channel", "call_id", "idempotency_key", "retry_safe", "replayed"):
                self.assertNotIn(hidden, payload)

    def test_missing_call_id_never_fakes_uuid_idempotency_or_trusts_kwargs(self):
        source = Path(events.__file__).read_text(encoding="utf-8")
        self.assertNotIn("import uuid", source)
        self.assertNotIn('kwargs.get("tool_call_id")', source)
        self.assertNotIn("http.client", source)
        route = _StubRoute()

        with self._mock_runtime(lambda tid: route, include_approval=True):
            # Empty contextvar must ignore any kwarg tool_call_id and fail closed.
            res_kwarg = json.loads(
                phone_calendar.handle({"action": "create", "title": "X"}, task_id="task-1", tool_call_id="kwarg-spoof")
            )
            self.assertEqual(res_kwarg["code"], "missing_call_id")
            self.assertFalse(res_kwarg["idempotent"])
            with _bind_upstream_call("   "):
                res_blank = json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="task-1"))
                self.assertEqual(res_blank["code"], "missing_call_id")
                self.assertFalse(res_blank["idempotent"])

        with patch.dict(sys.modules, {
            "approval.context": None,
            "tools.context": SimpleNamespace(is_interrupted=lambda: False),
            "tools.user_device.binding": SimpleNamespace(route_for_task=lambda tid: route),
        }):
            res_absent = json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="task-1"))
            self.assertEqual(res_absent["code"], "missing_call_id")
            self.assertFalse(res_absent["idempotent"])

        self.assertEqual(route.calls, [])

    def test_missing_task_id_route_failures_spoofing_and_interrupt_fail_closed(self):
        route = _StubRoute()
        with self._mock_runtime(lambda tid: route):
            with _bind_upstream_call("call-1"):
                for bad_task in (None, "", "   ", 123, "bad\ntask"):
                    res = json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id=bad_task))
                    self.assertEqual(res["code"], "missing_task_route")
                for bad in (
                    {"action": "list_calendars", "channel": "CONNECTOR_V2"},
                    {"action": "list_calendars", "bot_profile": "other"},
                    {"action": "list_calendars", "device_id": "other"},
                    {"action": "list_calendars", "session_id": "other"},
                    {"action": "list_calendars", "account_identity": "other"},
                    {"action": "list_calendars", "task_id": "other"},
                    {"action": "list_calendars", "call_id": "other"},
                    {"action": "list_calendars", "idempotency_key": "other"},
                ):
                    res = json.loads(phone_calendar.handle(bad, task_id="task-1"))
                    self.assertEqual(res["code"], "invalid_request")
        with self._mock_runtime(lambda tid: (_ for _ in ()).throw(RuntimeError("boom"))):
            with _bind_upstream_call("call-1"):
                self.assertEqual(
                    json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="task-1"))["code"],
                    "route_unavailable",
                )
        with self._mock_runtime(lambda tid: route, interrupted=True):
            with _bind_upstream_call("call-1"):
                self.assertEqual(
                    json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="task-1"))["code"],
                    "cancelled",
                )
        self.assertEqual(route.calls, [])

    def test_model_visible_schema_plugin_yaml_and_errors_are_factual_and_clean(self):
        plugin_yaml = (Path(__file__).resolve().parents[1] / "phone_calendar/plugin.yaml").read_text(encoding="utf-8")
        schema_text = json.dumps(phone_calendar.SCHEMA, ensure_ascii=False)
        forbidden = (
            "LOCAL_CALENDAR_BRIDGE",
            "CONNECTOR_V2",
            "device.calendar",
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
            lowered = text.lower()
            for token in forbidden:
                self.assertNotIn(token.lower(), lowered)

        def fail_timeout(method, params, kwargs):
            raise TimeoutError("20s")

        route = _StubRoute(handler=fail_timeout)
        with self._mock_runtime(lambda tid: route):
            with _bind_upstream_call("call-timeout"):
                mut = json.loads(phone_calendar.handle({
                    "action": "create", "title": "Dentist",
                    "start": "2026-12-30T09:00:00+08:00", "end": "2026-12-30T10:00:00+08:00",
                }, task_id="task-7"))
                rd = json.loads(phone_calendar.handle({"action": "list_calendars"}, task_id="task-7"))

        self.assertEqual(mut, {
            "error": "The write outcome could not be confirmed.",
            "code": "outcome_unknown",
            "outcome_unknown": True,
        })
        self.assertEqual(rd, {"error": "Calendar read timed out.", "code": "timeout"})
        for payload in (mut, rd):
            lowered = json.dumps(payload).lower()
            for token in forbidden:
                self.assertNotIn(token.lower(), lowered)

        with patch.dict(os.environ, {"PHONE_CALENDAR_PORT": "12345", "PHONE_CALENDAR_GRANT": "ab" * 32}, clear=True):
            self.assertEqual(json.loads(phone_calendar.handle({"action": "list_calendars"}))["code"], "missing_task_route")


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
              "recurrence_scope": "this_only"}, "instance_start_required"),
            ({"action": "delete", "event_id": "e1", "recurrence_scope": "series"}, "invalid_recurrence_scope"),
        ):
            with self.subTest(bad=bad):
                with self.assertRaises(events.CalendarRequestError) as ctx:
                    events.prepare_request(bad)
                self.assertEqual(ctx.exception.code, code)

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


if __name__ == "__main__":
    unittest.main()
