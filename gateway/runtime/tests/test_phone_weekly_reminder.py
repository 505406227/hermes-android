"""Local weekly reminder registration, routing and delivery receipts."""
import hashlib
import json
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from ruamel.yaml import YAML

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
import phone_weekly_reminder as weekly

NAME = "phone_weekly_reminder"
ARGS = {"time": "09:00", "label": "交周报", "weekdays": ["monday", "friday"]}
RECEIPT = {
    **ARGS, "weekdays": ["friday", "monday"], "skip_holidays": False,
    "id": "371dbaaf-ec1a-495e-9ddf-83981ca6713a", "state": "scheduled", "kind": "alarm",
    "fire_at": "2027-01-04T01:00:00Z", "delivery": "app_notification", "timezone": "Asia/Shanghai",
}


def tool(request_client):
    registered = []
    weekly.register(SimpleNamespace(register_tool=lambda **item: registered.append(item), request_client=request_client))
    entry, = registered
    return entry


class WeeklyReminderTest(unittest.TestCase):
    def setUp(self):
        self.call = Mock(return_value="actual-call")
        self.interrupted = Mock(return_value=False)
        self.enterContext(patch.dict(sys.modules, {
            "approval.context": SimpleNamespace(current_tool_call_id=self.call),
            "tools.context": SimpleNamespace(is_interrupted=self.interrupted),
        }))
        self.client = Mock(return_value=RECEIPT.copy())
        self.handler = tool(self.client)["handler"]

    def invoke(self, args=ARGS, **context):
        ids = {"task_id": "task-A", "session_id": "session-B", "conversation_id": "chat-C",
               "tool_call_id": "ignored", "call_id": "ignored", **context}
        return json.loads(self.handler(args, **ids))

    def test_independent_manifest_toolset_schema_and_client_per_profile(self):
        with (ROOT / NAME / "plugin.yaml").open(encoding="utf8") as manifest:
            info = YAML(typ="safe", pure=True).load(manifest)
        self.assertEqual(info["name"], NAME)
        self.assertEqual(info["provides_tools"], [NAME])
        second = Mock(return_value={"code": "authorization_revoked", "error": "Revoked"})
        entry = tool(second)
        self.assertEqual((entry["name"], entry["toolset"], entry["schema"]["name"]), (NAME,) * 3)
        params = entry["schema"]["parameters"]
        self.assertEqual(set(params["properties"]), {*ARGS, "skip_holidays", "holiday_region"})
        self.assertEqual(set(params["required"]), set(ARGS))
        self.assertIs(params["additionalProperties"], False)
        self.assertIs(params["properties"]["skip_holidays"]["default"], False)
        self.assertEqual(self.invoke(), RECEIPT)
        self.handler = entry["handler"]
        self.assertEqual(self.invoke(), second.return_value)
        self.client.assert_called_once()
        second.assert_called_once()

    def test_call_context_and_exact_wire_payload(self):
        self.assertEqual(self.invoke(), RECEIPT)
        envelope = {
            "channel": "LOCAL_WEEKLY_REMINDER", "call_id": "actual-call",
            "idempotency_key": hashlib.sha256(b"phone_weekly_reminder\0task-A\0actual-call").hexdigest(),
            "request": {**ARGS, "skip_holidays": False},
        }
        self.client.assert_called_once_with("session-B", "reminders.weekly", envelope, timeout=180.0)
        self.call.return_value = "next"
        self.invoke()
        self.invoke(task_id="other")
        keys = [call.args[2]["idempotency_key"] for call in self.client.call_args_list]
        self.assertEqual(len(set(keys)), 3)

    def test_holiday_regions_and_replayed_creation_without_label(self):
        for region in ("CN", "US", "JP", "UK", "DE", "SG"):
            with self.subTest(region=region):
                args = dict(ARGS, skip_holidays=True, holiday_region=region)
                receipt = dict(RECEIPT, skip_holidays=True, holiday_region=region)
                if region in ("CN", "SG"):
                    receipt["holiday_calendar_through"] = "2027-12-31"
                self.client.return_value = receipt.copy()
                self.assertEqual(self.invoke(args), receipt)
                wire = self.client.call_args.args[2]
                self.assertEqual(wire["request"], args)
                del receipt["label"]
                receipt["replayed"] = True
                self.client.return_value = receipt
                self.assertEqual(self.invoke(args), receipt)
                self.assertEqual(self.client.call_args.args[2], wire)
                self.client.return_value = {**receipt, "holiday_region": "DE" if region == "CN" else "CN"}
                self.assertEqual(self.invoke(args)["code"], "outcome_unknown")

    def test_calendar_and_utc_dates_use_the_same_forms_as_the_phone(self):
        args = dict(ARGS, skip_holidays=True, holiday_region="CN")
        receipt = dict(RECEIPT, skip_holidays=True, holiday_region="CN")
        for key, values in (
            ("holiday_calendar_through", (None, 20271231, "0000-01-01", "2027-02-29", "20270201", "2027-W01-1")),
            ("fire_at", ("2027-02-01T24:00:00Z", "2027-02-01T23:59:60Z", "2027-02-01T01:00:00+00:00")),
        ):
            for value in values:
                with self.subTest(key=key, value=value):
                    self.client.return_value = {**receipt, key: value}
                    self.assertEqual(self.invoke(args)["code"], "outcome_unknown")
        good = dict(receipt, holiday_calendar_through="2028-02-29", fire_at="2027-02-01T01:00:00.001Z")
        self.client.return_value = good
        self.assertEqual(self.invoke(args), good)
        self.client.return_value = dict(good, holiday_region="US")
        self.assertEqual(self.invoke(dict(args, holiday_region="US"))["code"], "outcome_unknown")

    def test_local_clock_and_unicode_boundaries(self):
        for clock in ("00:00", "23:59"):
            args = dict(ARGS, time=clock, label="📅" * 100, skip_holidays=False)
            self.client.return_value = dict(RECEIPT, **args)
            self.assertEqual(self.invoke(args), self.client.return_value)
            self.assertEqual(self.client.call_args.args[2]["request"], args)

    def test_malformed_or_extra_fields_never_dispatch(self):
        for key, values in {
            "time": (None, "9:00", "24:00", "23:60", "23:59\n", "٠٩:٠٠", "09:00:00", 900),
            "weekdays": (None, [], ["monday"] * 2, ["mon"], ["Monday"], "monday", [1], [[]], ["monday", ""]),
            "label": (None, 1, "", "  ", "x\n", "x\u202e", "\ud800", "📅" * 101),
            "skip_holidays": (None, 0, 1, "false", [], True),
            "holiday_region": (None, "CN", "", "GB"),
        }.items():
            for value in values:
                with self.subTest(key=key, value=value):
                    self.assertEqual(self.invoke({**ARGS, key: value})["code"], "invalid_request")
        for region in ("", "cn", "GB", "US ", None, 1, {}):
            args = dict(ARGS, skip_holidays=True, holiday_region=region)
            self.assertEqual(self.invoke(args)["code"], "invalid_request")
        for key in ("task_id", "owner", "session_id", "call_id", "channel", "idempotency_key", "timezone",
                    "action", "system_clock", "at", "recurrence", "skip_holiday"):
            self.assertEqual(self.invoke({**ARGS, key: "override"})["code"], "invalid_request")
        for bad in (None, [], {}, *({k: v for k, v in ARGS.items() if k != field} for field in ARGS)):
            self.assertEqual(self.invoke(bad)["code"], "invalid_request")
        self.client.assert_not_called()

    def test_missing_context_and_user_stop_do_not_dispatch(self):
        for context in ({"task_id": None}, {"session_id": " "}, {"task_id": 5}, {"session_id": "x\0y"}):
            self.assertEqual(self.invoke(**context)["code"], "bridge_error")
        for value in ("", None, "bad\0call", "x" * 257):
            self.call.return_value = value
            self.assertEqual(self.invoke()["code"], "bridge_error")
        self.call.return_value = "active"
        self.interrupted.return_value = True
        self.assertEqual(self.invoke()["code"], "cancelled")
        self.client.assert_not_called()
        self.handler = tool(None)["handler"]
        self.assertEqual(self.invoke()["code"], "bridge_error")

    def test_explicit_refusal_and_unknown_outcome_do_not_expose_private_fields(self):
        for code in ("invalid_request", "authorization_required", "authorization_revoked", "confirmation_unavailable",
                     "user_cancelled", "cancelled", "permission_required", "outcome_unknown", "bridge_error",
                     "storage_unavailable", "call_conflict", "capacity_reached", "stale_schedule", "check_unavailable"):
            self.client.return_value = {"code": code, "error": "Declined", "internal": "hidden"}
            self.assertEqual(self.invoke(), {"code": code, "error": "Declined"})
        for failure in (TimeoutError(), RuntimeError("hidden"), ConnectionError()):
            self.client.reset_mock()
            self.client.side_effect = failure
            response = self.invoke()
            self.assertEqual(response["code"], "outcome_unknown")
            self.assertNotIn("hidden", response["error"])
            self.client.assert_called_once()

    def test_partial_inconsistent_or_ambiguous_replies_are_not_success(self):
        missing = [{k: v for k, v in RECEIPT.items() if k != key} for key in RECEIPT]
        changed = [{**RECEIPT, k: v} for k, v in (
            ("id", "other"), ("state", "paused"), ("kind", "timer"), ("time", "10:00"),
            ("weekdays", ["monday"]), ("weekdays", None), ("fire_at", "2027-02-30T00:00:00Z"),
            ("fire_at", "2027-02-28T00:00:00"), ("timezone", ""), ("delivery", "clock"),
            ("label", "other"), ("skip_holidays", 0), ("skip_holidays", True), ("holiday_region", "CN"),
            ("internal", True), ("replayed", True),
        )]
        for reply in (None, [], {}, True, {"ok": True}, {"code": "unknown", "error": "internal"},
                      {"error": "internal"}, {"code": "cancelled"}, *missing, *changed):
            with self.subTest(reply=reply):
                self.client.reset_mock()
                self.client.return_value = reply
                self.assertEqual(self.invoke()["code"], "outcome_unknown")
                self.client.assert_called_once()
