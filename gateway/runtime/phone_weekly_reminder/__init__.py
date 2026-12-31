"""Weekly app notifications on the phone hosting this Hermes instance."""
import hashlib
import json
import re
from datetime import date, datetime
from uuid import UUID

PLUGIN_ID = "phone_weekly_reminder"
CLIENT_REQUEST_NAME = "reminders.weekly"
CHANNEL = "LOCAL_WEEKLY_REMINDER"
RPC_TIMEOUT_S = 180.0
WEEKDAYS = ("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
REGIONS = ("CN", "US", "JP", "UK", "DE", "SG")
CLOCK = r"(?:[01][0-9]|2[0-3]):[0-5][0-9]"
UNSAFE_TEXT = re.compile(r"[\x00-\x1f\x7f-\x9f\ud800-\udfff\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]")
ERROR_CODES = (
    "invalid_request", "authorization_required", "authorization_revoked", "confirmation_unavailable",
    "user_cancelled", "cancelled", "permission_required", "outcome_unknown", "bridge_error",
    "storage_unavailable", "call_conflict", "capacity_reached", "stale_schedule", "check_unavailable",
)

SCHEMA = {
    "name": PLUGIN_ID,
    "description": (
        "Create a weekly Android app notification at local phone time, with optional regional holiday "
        "exclusions. Returns the reminder ID, schedule, time zone, delivery and next fire time. "
        "A replayed receipt describes the original creation. Errors contain code and error."
    ),
    "parameters": {
        "type": "object",
        "properties": {
            "time": {"type": "string", "description": "Local phone time, HH:mm.", "pattern": f"^{CLOCK}$"},
            "weekdays": {
                "type": "array", "items": {"type": "string", "enum": list(WEEKDAYS)},
                "minItems": 1, "uniqueItems": True,
            },
            "label": {"type": "string", "description": "Notification text.", "minLength": 1, "maxLength": 100},
            "skip_holidays": {"type": "boolean", "default": False},
            "holiday_region": {
                "type": "string", "enum": list(REGIONS),
                "description": "Required only when skip_holidays is true. Otherwise absent.",
            },
        },
        "required": ["time", "weekdays", "label"],
        "additionalProperties": False,
    },
}


def _text(value, limit):
    return isinstance(value, str) and 0 < len(value) <= limit and bool(value.strip()) and not UNSAFE_TEXT.search(value)


def _request(args):
    if not isinstance(args, dict) or args.keys() - {"time", "weekdays", "label", "skip_holidays", "holiday_region"}:
        raise ValueError("Unexpected weekly reminder fields.")
    clock, days, label = args.get("time"), args.get("weekdays"), args.get("label")
    if not isinstance(clock, str) or not re.fullmatch(CLOCK, clock):
        raise ValueError("Time must be HH:mm.")
    if (not isinstance(days, list) or not 1 <= len(days) <= len(WEEKDAYS)
            or any(day not in WEEKDAYS for day in days) or len(set(days)) != len(days)):
        raise ValueError("Weekdays must be distinct full lowercase English names.")
    if not _text(label, 100):
        raise ValueError("Notification text must be nonblank, without control characters, up to 100 characters.")
    skip = args.get("skip_holidays", False)
    if not isinstance(skip, bool):
        raise ValueError("skip_holidays must be a boolean.")
    request = {"time": clock, "weekdays": list(days), "label": label, "skip_holidays": skip}
    if skip:
        if args.get("holiday_region") not in REGIONS:
            raise ValueError("Holiday region must be CN, US, JP, UK, DE or SG.")
        request["holiday_region"] = args["holiday_region"]
    elif "holiday_region" in args:
        raise ValueError("Holiday region applies only when skipping holidays.")
    return request


def _error(code, message):
    return json.dumps({"code": code, "error": message}, ensure_ascii=False)


def _unknown():
    return _error("outcome_unknown", "Weekly reminder creation could not be confirmed.")


def _matches_receipt(result, request):
    if (result.get("state") != "scheduled" or result.get("kind") != "alarm"
            or result.get("delivery") != "app_notification" or not _text(result.get("timezone"), 256)
            or result.get("time") != request["time"] or result.get("skip_holidays") is not request["skip_holidays"]):
        return False
    weekdays = result.get("weekdays")
    if not isinstance(weekdays, list) or sorted(weekdays) != sorted(request["weekdays"]):
        return False
    if str(UUID(result["id"])) != result["id"]:
        return False
    fire_at = result["fire_at"]
    if not re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T" + CLOCK + r":[0-5][0-9](?:\.[0-9]{1,9})?Z", fire_at):
        return False
    datetime.fromisoformat(fire_at)
    expected = {"id", "state", "kind", "delivery", "fire_at", "timezone", "time", "weekdays", "skip_holidays"}
    if request["skip_holidays"]:
        if result.get("holiday_region") != request["holiday_region"]:
            return False
        expected.add("holiday_region")
        if "holiday_calendar_through" in result and request["holiday_region"] in ("CN", "SG"):
            through = result["holiday_calendar_through"]
            if date.fromisoformat(through).isoformat() != through:
                return False
            expected.add("holiday_calendar_through")
    if result.get("replayed") is True:
        expected.add("replayed")
    elif result.get("label") == request["label"]:
        expected.add("label")
    else:
        return False
    return result.keys() == expected


def _handle(args, request_client, task_id, session_id):
    try:
        from approval.context import current_tool_call_id
        from tools.context import is_interrupted
        call_id = current_tool_call_id()
        if not callable(request_client) or not all(_text(x, 256) for x in (task_id, session_id, call_id)):
            return _error("bridge_error", "No active weekly reminder request.")
    except Exception:
        return _error("bridge_error", "Weekly reminders are unavailable.")
    try:
        request = _request(args)
    except ValueError as exc:
        return _error("invalid_request", str(exc))

    key = hashlib.sha256(f"{PLUGIN_ID}\0{task_id.strip()}\0{call_id.strip()}".encode("utf-8")).hexdigest()
    envelope = {"channel": CHANNEL, "call_id": call_id.strip(), "idempotency_key": key, "request": request}
    try:
        if is_interrupted():
            return _error("cancelled", "Weekly reminder request cancelled.")
        result = request_client(session_id.strip(), CLIENT_REQUEST_NAME, envelope, timeout=RPC_TIMEOUT_S)
        if isinstance(result, dict):
            if result.get("code") in ERROR_CODES and _text(result.get("error"), 500):
                return _error(result["code"], result["error"])
            if _matches_receipt(result, request):
                return json.dumps(result, ensure_ascii=False)
    except Exception:
        # The phone may have committed the reminder before a timeout, disconnect or malformed reply.
        return _unknown()
    return _unknown()


def register(ctx):
    request_client = getattr(ctx, "request_client", None)

    def handler(args, task_id=None, session_id=None, **kwargs):
        return _handle(args, request_client, task_id, session_id)

    ctx.register_tool(name=PLUGIN_ID, toolset=PLUGIN_ID, schema=SCHEMA, handler=handler)
