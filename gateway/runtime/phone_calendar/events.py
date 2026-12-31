"""System Calendar lifecycle over upstream v1.1.2 plugin client requests.

Security & correlation invariants (#1263, #1267, #1273):
- Uses upstream v1.1.2 ``ctx.request_client(session_id, "calendar.execute", ...)``
  (``plugin.request`` -> ``gateway/session_plugin_rpc.py::ask_session_client``),
  closed over per profile in ``register(ctx)``.
- Does NOT require ``UserDeviceDescriptor`` (``client.capabilities {device}``),
  so calendar-only users never receive unsolicited ``DEVICE_TOOL_NAMES`` file
  tools (``tools/user_device/descriptor.py:38-43``) or a false screen-control
  prompt block (``agent/user_device_prompt.py``).
- Reads the active tool call ID strictly from ``approval.context.current_tool_call_id()``
  (never from plugin ``kwargs`` and never substituting a random UUID).
- Never accepts ownership or routing fields from model arguments.
- Keeps internal transport names, debug flags, and receipt-lookup hints out of
  model-visible schema and returned payloads.
"""
from __future__ import annotations

import hashlib
import json
import re
from datetime import datetime
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

PLUGIN_ID = "phone_calendar"
CLIENT_REQUEST_NAME = "calendar.execute"
CHANNEL = "LOCAL_CALENDAR_BRIDGE"
REMINDER_OWNER = "system_calendar"
RPC_TIMEOUT_S = 180.0

ACTIONS = frozenset(("list_calendars", "list", "find", "create", "reschedule", "update", "delete"))
MUTATING_ACTIONS = frozenset(("create", "reschedule", "update", "delete"))
RECURRENCE_SCOPES = frozenset(("this_only", "following", "all"))
RRULE_FREQUENCIES = frozenset(("DAILY", "WEEKLY", "MONTHLY", "YEARLY"))
RRULE_DAYS = frozenset(("MO", "TU", "WE", "TH", "FR", "SA", "SU"))

MAX_REQUEST_BYTES = 65536
MAX_REMINDER_MINUTES = 40320
MAX_REMINDERS_COUNT = 16
MAX_TITLE_LEN = 1000
MAX_NOTES_LEN = 4000
MAX_LOCATION_LEN = 1000
MAX_QUERY_LEN = 200
MAX_RRULE_LEN = 512
MAX_CALENDAR_IDS = 50
MAX_LIST_LIMIT = 200
MAX_ID_LEN = 256

_ISO_TZ_RE = re.compile(
    r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d{1,9})?)?(?:Z|[+-]\d{2}:\d{2})"
)
_CTRL_SINGLE = re.compile(r"[\x00-\x1f\x7f-\x9f]")
_CTRL_MULTILINE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f]")
_SAFE_TZ_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_+./-]{0,63}")

_FORBIDDEN_OWNERSHIP_KEYS = frozenset((
    "device_id",
    "bot_profile",
    "profile",
    "session_id",
    "account_identity",
    "server_origin",
    "task_id",
    "call_id",
    "idempotency_key",
    "channel",
    "connector",
))

_INTERNAL_RESPONSE_KEYS = frozenset((
    "channel",
    "call_id",
    "idempotency_key",
    "retry_safe",
    "replayed",
))

_ACTION_SUPPORTED_PARAMS: dict[str, tuple[str, ...]] = {
    "list_calendars": ("action",),
    "list": ("action", "start", "end", "calendar_ids", "query", "limit"),
    "find": ("action", "query", "start", "end", "calendar_ids", "limit"),
    "create": (
        "action", "title", "start", "end", "calendar_id", "timezone", "all_day",
        "notes", "location", "rrule", "reminder_minutes",
    ),
    "reschedule": (
        "action", "event_id", "query", "window_start", "window_end", "calendar_ids",
        "new_start", "new_end", "timezone", "reminder_minutes", "recurrence_scope",
    ),
    "update": (
        "action", "event_id", "query", "window_start", "window_end", "calendar_ids",
        "title", "start", "end", "calendar_id", "timezone", "all_day",
        "notes", "clear_notes", "location", "clear_location", "rrule", "clear_rrule",
        "reminder_minutes", "recurrence_scope",
    ),
    "delete": (
        "action", "event_id", "query", "window_start", "window_end", "calendar_ids",
        "recurrence_scope",
    ),
}

# Keep internal "instance_start" accepted here solely so _validate_recurrence_scope returns
# unsupported_recurrence_scope rather than a generic parameter mismatch.
_ACTION_ALLOWED_KEYS = {
    action: frozenset(params) | (frozenset(("instance_start",)) if action in ("reschedule", "update", "delete") else frozenset())
    for action, params in _ACTION_SUPPORTED_PARAMS.items()
}

_ACTION_PARAMS_SUMMARY = "; ".join(
    f"{action}: {', '.join(params)}"
    for action, params in _ACTION_SUPPORTED_PARAMS.items()
)

_MUTABLE_UPDATE_FIELDS = frozenset((
    "title", "start", "end", "calendar_id", "timezone", "all_day",
    "notes", "location", "rrule", "reminder_minutes",
))

_SAFE_ERROR_CODES = frozenset((
    "invalid_request",
    "missing_task_route",
    "missing_call_id",
    "route_unavailable",
    "ownership_required",
    "missing_timezone",
    "invalid_timezone",
    "invalid_reminder_offset",
    "invalid_rrule",
    "invalid_recurrence_scope",
    "recurrence_scope_required",
    "instance_start_required",
    "unsupported_recurrence_scope",
    "ambiguous_event_match",
    "ambiguous_calendar_target",
    "event_target_mismatch",
    "event_conflict",
    "event_not_found",
    "calendar_not_authorized",
    "authorization_required",
    "authorization_revoked",
    "user_cancelled",
    "confirmation_unavailable",
    "confirmation_timeout",
    "origin_forbidden",
    "payload_too_large",
    "outcome_unknown",
    "cancelled",
    "bridge_unavailable",
    "bridge_error",
    "timeout",
))

SCHEMA = {
    "name": "phone_calendar",
    "description": (
        "Manages events and reminders in the Android system Calendar. "
        f"Supported parameters by action — {_ACTION_PARAMS_SUMMARY}. "
        "Query range for list and find uses start and end (also event bounds for create and update). "
        "window_start and window_end apply only to locating an existing target event in reschedule, "
        "update, or delete (not used by list or find). "
        "Timestamps (start, end, new_start, new_end, window_start, window_end) "
        "require ISO-8601 date-time strings with explicit timezone offsets (Z or +/-HH:MM). "
        "reminder_minutes is a list of integer offsets (0..40320) before event start; omitting it "
        "on reschedule preserves existing reminder rows relative to new_start. "
        "For recurring events, only recurrence_scope=\"all\" (modifying or deleting the entire series) "
        "is currently supported; single-occurrence (this_only) and following edits are unsupported "
        "and rejected. "
        "Results contain reminder_owner (system_calendar) and action fields such as calendars, "
        "events, event (status may be \"unspecified\" when unset in the calendar provider), deleted, "
        "silent (legacy calendar-database deletion flag), previous_start, previous_end, "
        "previous_reminder_minutes, previous_alert_times, planned_alert_times, removed_alert_times, "
        "delivery_status (\"scheduled_in_calendar_db\", \"removed_from_calendar_db\", "
        "or \"no_reminders_scheduled\"), "
        "compatibility aliases active_alert_times and silenced_alert_times, applied_scope, "
        "candidates, outcome_unknown, error, and code. planned_alert_times and removed_alert_times "
        "report scheduled reminder times added or removed in the calendar database; they do not "
        "confirm that OS alarms were silenced or that notifications were delivered. "
        "Access depends on active Android calendar permissions and scoped authorization."
    ),
    "parameters": {
        "type": "object",
        "additionalProperties": False,
        "properties": {
            "action": {
                "type": "string",
                "enum": ["list_calendars", "list", "find", "create", "reschedule", "update", "delete"],
            },
            "event_id": {"type": "string", "description": "Opaque event ID returned by list, find, or create."},
            "calendar_id": {"type": "string", "description": "Target writable calendar ID."},
            "calendar_ids": {
                "type": "array",
                "items": {"type": "string"},
                "description": "Optional calendar ID filter for list, find, or lookup.",
            },
            "title": {"type": "string", "description": "Event title (1..1000 chars)."},
            "query": {"type": "string", "description": "Text match query for list, find, or target lookup."},
            "start": {
                "type": "string",
                "description": (
                    "ISO-8601 start date-time with timezone offset "
                    "(query range start for list/find; event start for create/update)."
                ),
            },
            "end": {
                "type": "string",
                "description": "ISO-8601 end date-time with timezone offset (query range end for list/find; event end for create/update).",
            },
            "new_start": {"type": "string", "description": "ISO-8601 new start date-time with timezone offset."},
            "new_end": {
                "type": "string",
                "description": "Optional ISO-8601 new end date-time with timezone offset. Omit to preserve duration.",
            },
            "window_start": {
                "type": "string",
                "description": "Optional target-lookup window start with timezone offset for reschedule/update/delete only.",
            },
            "window_end": {
                "type": "string",
                "description": "Optional target-lookup window end with timezone offset for reschedule/update/delete only.",
            },
            "timezone": {"type": "string", "description": "IANA timezone ID (required when rrule is provided)."},
            "all_day": {"type": "boolean"},
            "notes": {"type": "string", "description": "Event notes (max 4000 chars)."},
            "clear_notes": {"type": "boolean"},
            "location": {"type": "string", "description": "Event location (max 1000 chars)."},
            "clear_location": {"type": "boolean"},
            "rrule": {"type": "string", "description": "RFC 5545 recurrence rule starting with FREQ=..."},
            "clear_rrule": {"type": "boolean"},
            "reminder_minutes": {
                "type": "array",
                "items": {"type": "integer", "minimum": 0, "maximum": MAX_REMINDER_MINUTES},
                "description": "Minutes before event start (0..40320, max 16 entries).",
            },
            "recurrence_scope": {
                "type": "string",
                "enum": ["all"],
                "description": (
                    "Required when rescheduling, updating, or deleting a recurring event. "
                    "Only \"all\" (entire series) is currently supported; this_only and following are unsupported."
                ),
            },
            "limit": {"type": "integer", "minimum": 1, "maximum": MAX_LIST_LIMIT},
        },
        "required": ["action"],
    },
}


class CalendarRequestError(ValueError):
    """Structured validation or routing error that never echoes secrets."""

    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def _error_dict(code: str, message: str, **extra) -> dict:
    safe_code = code if code in _SAFE_ERROR_CODES else "bridge_error"
    payload = {"error": message, "code": safe_code}
    payload.update(extra)
    return payload


def _error_json(code: str, message: str, **extra) -> str:
    return json.dumps(_error_dict(code, message, **extra), ensure_ascii=False)


def _require_string(value, field: str, max_len: int, allow_newline: bool = False) -> str:
    if not isinstance(value, str):
        raise CalendarRequestError("invalid_request", f"{field} must be a string.")
    ctrl = _CTRL_MULTILINE if allow_newline else _CTRL_SINGLE
    if ctrl.search(value):
        raise CalendarRequestError("invalid_request", f"{field} contains invalid control characters.")
    trimmed = value.strip() if not allow_newline else value
    if not trimmed.strip() or len(trimmed) > max_len:
        raise CalendarRequestError("invalid_request", f"{field} length must be 1..{max_len}.")
    return trimmed


def _clean_id(value) -> str:
    if not isinstance(value, str):
        return ""
    cleaned = value.strip()
    if not cleaned or len(cleaned) > MAX_ID_LEN or _CTRL_SINGLE.search(cleaned):
        return ""
    return cleaned


def _parse_iso_with_tz(value, field: str) -> tuple[str, datetime]:
    if not isinstance(value, str):
        raise CalendarRequestError("missing_timezone", f"{field} must be an ISO-8601 date-time with timezone.")
    raw = value.strip()
    if not raw or _CTRL_SINGLE.search(raw):
        raise CalendarRequestError("missing_timezone", f"{field} must be an ISO-8601 date-time with timezone.")
    if not _ISO_TZ_RE.fullmatch(raw):
        raise CalendarRequestError("missing_timezone", f"{field} requires an explicit timezone offset (Z or +/-HH:MM).")
    try:
        parsed = datetime.fromisoformat(raw)
    except ValueError:
        raise CalendarRequestError("invalid_request", f"{field} is not a valid ISO-8601 date-time.") from None
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise CalendarRequestError("missing_timezone", f"{field} requires an explicit timezone offset (Z or +/-HH:MM).")
    return raw, parsed


def _validate_timezone(value) -> str:
    if not isinstance(value, str):
        raise CalendarRequestError("invalid_timezone", "timezone must be a valid IANA timezone ID.")
    tz = value.strip()
    if not tz or ".." in tz or not _SAFE_TZ_RE.fullmatch(tz):
        raise CalendarRequestError("invalid_timezone", "timezone must be a valid IANA timezone ID.")
    try:
        ZoneInfo(tz)
    except (ZoneInfoNotFoundError, KeyError, ValueError):
        raise CalendarRequestError("invalid_timezone", "timezone must be a valid IANA timezone ID.") from None
    return tz


def _validate_reminder_minutes(value) -> list[int]:
    if not isinstance(value, list):
        raise CalendarRequestError("invalid_reminder_offset", "reminder_minutes must be an array of integers.")
    if len(value) > MAX_REMINDERS_COUNT:
        raise CalendarRequestError(
            "invalid_reminder_offset",
            f"reminder_minutes cannot exceed {MAX_REMINDERS_COUNT} entries.",
        )
    normalized = set()
    for item in value:
        if type(item) is not int or item < 0 or item > MAX_REMINDER_MINUTES:
            raise CalendarRequestError(
                "invalid_reminder_offset",
                f"reminder_minutes entries must be integers in 0..{MAX_REMINDER_MINUTES}.",
            )
        normalized.add(item)
    return sorted(normalized)


def _validate_rrule(value) -> str:
    raw = _require_string(value, "rrule", MAX_RRULE_LEN)
    cleaned = raw[6:] if raw.upper().startswith("RRULE:") else raw
    if not cleaned:
        raise CalendarRequestError("invalid_rrule", "rrule cannot be empty.")
    parts = {}
    for segment in cleaned.split(";"):
        if not segment:
            continue
        if "=" not in segment:
            raise CalendarRequestError("invalid_rrule", "Malformed rrule segment.")
        key, val = segment.split("=", 1)
        upper_key = key.strip().upper()
        val_clean = val.strip()
        if not upper_key or not val_clean or upper_key in parts:
            raise CalendarRequestError("invalid_rrule", "Malformed or duplicate rrule key.")
        parts[upper_key] = val_clean
    freq = parts.get("FREQ", "").upper()
    if freq not in RRULE_FREQUENCIES:
        raise CalendarRequestError("invalid_rrule", "rrule FREQ must be DAILY, WEEKLY, MONTHLY, or YEARLY.")
    if set(parts) - {"FREQ", "INTERVAL", "BYDAY", "COUNT", "UNTIL"}:
        raise CalendarRequestError("invalid_rrule", "Unsupported rrule parameter.")
    if "INTERVAL" in parts:
        if not parts["INTERVAL"].isascii() or not parts["INTERVAL"].isdecimal() or not 1 <= int(parts["INTERVAL"]) <= 365:
            raise CalendarRequestError("invalid_rrule", "rrule INTERVAL must be 1..365.")
    if "COUNT" in parts and "UNTIL" in parts:
        raise CalendarRequestError("invalid_rrule", "rrule cannot specify both COUNT and UNTIL.")
    if "COUNT" in parts:
        if not parts["COUNT"].isascii() or not parts["COUNT"].isdecimal() or not 1 <= int(parts["COUNT"]) <= 1000:
            raise CalendarRequestError("invalid_rrule", "rrule COUNT must be 1..1000.")
    if "BYDAY" in parts:
        days = [d.strip().upper() for d in parts["BYDAY"].split(",") if d.strip()]
        if not days or any(d not in RRULE_DAYS for d in days):
            raise CalendarRequestError("invalid_rrule", "Invalid rrule BYDAY token.")
    if "UNTIL" in parts:
        until = parts["UNTIL"]
        if not (re.fullmatch(r"\d{8}T\d{6}Z", until) or re.fullmatch(r"\d{8}", until)):
            raise CalendarRequestError("invalid_rrule", "Invalid rrule UNTIL format.")
    canonical = [f"FREQ={freq}"]
    if "INTERVAL" in parts and int(parts["INTERVAL"]) > 1:
        canonical.append(f"INTERVAL={int(parts['INTERVAL'])}")
    if "BYDAY" in parts:
        ordered = [d for d in ("MO", "TU", "WE", "TH", "FR", "SA", "SU") if d in parts["BYDAY"].upper().split(",")]
        canonical.append("BYDAY=" + ",".join(ordered))
    if "COUNT" in parts:
        canonical.append(f"COUNT={int(parts['COUNT'])}")
    if "UNTIL" in parts:
        canonical.append(f"UNTIL={parts['UNTIL']}")
    return ";".join(canonical)


def _validate_calendar_ids(value) -> list[str]:
    if not isinstance(value, list) or not value or len(value) > MAX_CALENDAR_IDS:
        raise CalendarRequestError("invalid_request", f"calendar_ids must be 1..{MAX_CALENDAR_IDS} strings.")
    result = []
    seen = set()
    for item in value:
        cid = _require_string(item, "calendar_ids entry", 128)
        if cid not in seen:
            seen.add(cid)
            result.append(cid)
    return result


def _validate_bool(value, field: str) -> bool:
    if type(value) is not bool:
        raise CalendarRequestError("invalid_request", f"{field} must be a boolean.")
    return value


def _validate_limit(value) -> int:
    if type(value) is not int or not 1 <= value <= MAX_LIST_LIMIT:
        raise CalendarRequestError("invalid_request", f"limit must be an integer in 1..{MAX_LIST_LIMIT}.")
    return value


def _validate_range(payload: dict, args: dict, start_key: str, end_key: str, required: bool) -> None:
    has_start = start_key in args and args[start_key] is not None
    has_end = end_key in args and args[end_key] is not None
    if required and (not has_start or not has_end):
        raise CalendarRequestError("invalid_request", f"{start_key} and {end_key} are required.")
    if has_start != has_end:
        raise CalendarRequestError("invalid_request", f"{start_key} and {end_key} must be supplied together.")
    if has_start and has_end:
        start_raw, start_dt = _parse_iso_with_tz(args[start_key], start_key)
        end_raw, end_dt = _parse_iso_with_tz(args[end_key], end_key)
        if end_dt <= start_dt:
            raise CalendarRequestError("invalid_request", f"{end_key} must be after {start_key}.")
        payload[start_key] = start_raw
        payload[end_key] = end_raw


def _validate_recurrence_scope(payload: dict, args: dict) -> None:
    if "recurrence_scope" in args and args["recurrence_scope"] is not None:
        raw_scope = args["recurrence_scope"]
        if isinstance(raw_scope, str) and raw_scope in ("this_only", "following"):
            raise CalendarRequestError(
                "unsupported_recurrence_scope",
                "Only recurrence_scope \"all\" (entire recurring series) is currently supported; "
                "this_only and following are not supported.",
            )
        if not isinstance(raw_scope, str) or raw_scope != "all":
            raise CalendarRequestError(
                "invalid_recurrence_scope",
                "recurrence_scope must be \"all\" (only entire-series edits are currently supported).",
            )
        payload["recurrence_scope"] = raw_scope
    if "instance_start" in args and args["instance_start"] is not None:
        raise CalendarRequestError(
            "unsupported_recurrence_scope",
            "Single-occurrence instance_start edits are not currently supported.",
        )


def _copy_lookup_target(payload: dict, args: dict) -> None:
    has_id = "event_id" in args and args["event_id"] is not None
    has_query = "query" in args and args["query"] is not None
    if not has_id and not has_query:
        raise CalendarRequestError("invalid_request", "Either event_id or query is required.")
    if has_id:
        payload["event_id"] = _require_string(args["event_id"], "event_id", MAX_ID_LEN)
    if has_query:
        payload["query"] = _require_string(args["query"], "query", MAX_QUERY_LEN)
    _validate_range(payload, args, "window_start", "window_end", required=False)
    if "calendar_ids" in args and args["calendar_ids"] is not None:
        payload["calendar_ids"] = _validate_calendar_ids(args["calendar_ids"])


def prepare_request(args) -> dict:
    """Validate model arguments strictly and exclude all ownership/routing fields."""
    if not isinstance(args, dict):
        raise CalendarRequestError("invalid_request", "Arguments must be an object.")
    action = args.get("action")
    spoofed = [k for k in args if k in _FORBIDDEN_OWNERSHIP_KEYS]
    if not isinstance(action, str) or action not in ACTIONS:
        if spoofed:
            raise CalendarRequestError("invalid_request", "Unsupported parameter for this action.")
        raise CalendarRequestError("invalid_request", "Unsupported calendar action.")
    allowed = _ACTION_ALLOWED_KEYS[action]
    unknown = [k for k in args if k not in allowed]
    if spoofed or unknown:
        supported = ", ".join(_ACTION_SUPPORTED_PARAMS[action])
        raise CalendarRequestError(
            "invalid_request",
            f"Unsupported parameter for action '{action}'. Supported parameters: {supported}.",
        )

    payload = {"action": action}
    if action == "list_calendars":
        return payload

    if action == "list":
        _validate_range(payload, args, "start", "end", required=True)
        if "calendar_ids" in args and args["calendar_ids"] is not None:
            payload["calendar_ids"] = _validate_calendar_ids(args["calendar_ids"])
        if "query" in args and args["query"] is not None:
            payload["query"] = _require_string(args["query"], "query", MAX_QUERY_LEN)
        if "limit" in args and args["limit"] is not None:
            payload["limit"] = _validate_limit(args["limit"])
        return payload

    if action == "find":
        has_query = "query" in args and args["query"] is not None
        has_window = ("start" in args and args["start"] is not None) or ("end" in args and args["end"] is not None)
        if not has_query and not has_window:
            raise CalendarRequestError("invalid_request", "find requires query or both start and end.")
        if has_query:
            payload["query"] = _require_string(args["query"], "query", MAX_QUERY_LEN)
        _validate_range(payload, args, "start", "end", required=False)
        if "calendar_ids" in args and args["calendar_ids"] is not None:
            payload["calendar_ids"] = _validate_calendar_ids(args["calendar_ids"])
        if "limit" in args and args["limit"] is not None:
            payload["limit"] = _validate_limit(args["limit"])
        return payload

    if action == "create":
        payload["title"] = _require_string(args.get("title"), "title", MAX_TITLE_LEN)
        _validate_range(payload, args, "start", "end", required=True)
        if "calendar_id" in args and args["calendar_id"] is not None:
            payload["calendar_id"] = _require_string(args["calendar_id"], "calendar_id", 128)
        if "timezone" in args and args["timezone"] is not None:
            payload["timezone"] = _validate_timezone(args["timezone"])
        if "all_day" in args and args["all_day"] is not None:
            payload["all_day"] = _validate_bool(args["all_day"], "all_day")
        if "notes" in args and args["notes"] is not None:
            payload["notes"] = _require_string(args["notes"], "notes", MAX_NOTES_LEN, allow_newline=True)
        if "location" in args and args["location"] is not None:
            payload["location"] = _require_string(args["location"], "location", MAX_LOCATION_LEN)
        if "rrule" in args and args["rrule"] is not None:
            if "timezone" not in payload:
                raise CalendarRequestError("missing_timezone", "timezone is required for recurring events.")
            payload["rrule"] = _validate_rrule(args["rrule"])
        if "reminder_minutes" in args and args["reminder_minutes"] is not None:
            payload["reminder_minutes"] = _validate_reminder_minutes(args["reminder_minutes"])
        return payload

    if action == "reschedule":
        _copy_lookup_target(payload, args)
        new_start_raw, new_start_dt = _parse_iso_with_tz(args.get("new_start"), "new_start")
        payload["new_start"] = new_start_raw
        if "new_end" in args and args["new_end"] is not None:
            new_end_raw, new_end_dt = _parse_iso_with_tz(args["new_end"], "new_end")
            if new_end_dt <= new_start_dt:
                raise CalendarRequestError("invalid_request", "new_end must be after new_start.")
            payload["new_end"] = new_end_raw
        if "timezone" in args and args["timezone"] is not None:
            payload["timezone"] = _validate_timezone(args["timezone"])
        if "reminder_minutes" in args and args["reminder_minutes"] is not None:
            payload["reminder_minutes"] = _validate_reminder_minutes(args["reminder_minutes"])
        _validate_recurrence_scope(payload, args)
        return payload

    if action == "update":
        _copy_lookup_target(payload, args)
        clear_flags = {}
        for flag in ("clear_notes", "clear_location", "clear_rrule"):
            if flag in args and args[flag] is not None:
                clear_flags[flag] = _validate_bool(args[flag], flag)
        has_mutation = any(args.get(k) is not None for k in _MUTABLE_UPDATE_FIELDS) or any(clear_flags.values())
        if not has_mutation:
            raise CalendarRequestError("invalid_request", "update requires at least one mutable field.")
        payload.update(clear_flags)
        if "title" in args and args["title"] is not None:
            payload["title"] = _require_string(args["title"], "title", MAX_TITLE_LEN)
        _validate_range(payload, args, "start", "end", required=False)
        if "calendar_id" in args and args["calendar_id"] is not None:
            payload["calendar_id"] = _require_string(args["calendar_id"], "calendar_id", 128)
        if "timezone" in args and args["timezone"] is not None:
            payload["timezone"] = _validate_timezone(args["timezone"])
        if "all_day" in args and args["all_day"] is not None:
            payload["all_day"] = _validate_bool(args["all_day"], "all_day")
        if "notes" in args and args["notes"] is not None:
            if payload.get("clear_notes") is True:
                raise CalendarRequestError("invalid_request", "Cannot specify both notes and clear_notes=true.")
            payload["notes"] = _require_string(args["notes"], "notes", MAX_NOTES_LEN, allow_newline=True)
        if "location" in args and args["location"] is not None:
            if payload.get("clear_location") is True:
                raise CalendarRequestError("invalid_request", "Cannot specify both location and clear_location=true.")
            payload["location"] = _require_string(args["location"], "location", MAX_LOCATION_LEN)
        if "rrule" in args and args["rrule"] is not None:
            if payload.get("clear_rrule") is True:
                raise CalendarRequestError("invalid_request", "Cannot specify both rrule and clear_rrule=true.")
            if "timezone" not in payload:
                raise CalendarRequestError("missing_timezone", "timezone is required when setting rrule.")
            payload["rrule"] = _validate_rrule(args["rrule"])
        if "reminder_minutes" in args and args["reminder_minutes"] is not None:
            payload["reminder_minutes"] = _validate_reminder_minutes(args["reminder_minutes"])
        _validate_recurrence_scope(payload, args)
        return payload

    if action == "delete":
        _copy_lookup_target(payload, args)
        _validate_recurrence_scope(payload, args)
        return payload

    raise CalendarRequestError("invalid_request", "Unsupported calendar action.")


def _sanitize_candidates(raw) -> list[dict]:
    if not isinstance(raw, list):
        return []
    allowed = ("id", "calendar_id", "title", "start", "end", "timezone", "recurring", "reminder_minutes")
    cleaned = []
    for item in raw[:20]:
        if isinstance(item, dict):
            cleaned.append({k: item[k] for k in allowed if k in item})
    return cleaned


def _current_call_id() -> str:
    try:
        from approval.context import current_tool_call_id
        value = current_tool_call_id()
    except Exception:
        return ""
    return _clean_id(value)


def _derive_idempotency_key(task_id: str, call_id: str) -> str:
    return hashlib.sha256(f"phone_calendar\0{task_id}\0{call_id}".encode("utf-8")).hexdigest()


def _sanitize_public_response(result) -> dict:
    if not isinstance(result, dict):
        return _error_dict("bridge_error", "Calendar returned an unexpected response.")
    if "error" in result:
        raw_code = result.get("code")
        safe_code = raw_code if isinstance(raw_code, str) and raw_code in _SAFE_ERROR_CODES else "bridge_error"
        if safe_code == "outcome_unknown":
            return _error_dict("outcome_unknown", "The write outcome could not be confirmed.", outcome_unknown=True)
        raw_msg = result.get("error")
        safe_msg = raw_msg[:500] if isinstance(raw_msg, str) and raw_msg.strip() else "Calendar request was rejected."
        extra = {}
        if "candidates" in result:
            extra["candidates"] = _sanitize_candidates(result["candidates"])
        return _error_dict(safe_code, safe_msg, **extra)
    if result.get("channel") != CHANNEL or result.get("reminder_owner") != REMINDER_OWNER:
        return _error_dict("bridge_error", "Calendar returned an unexpected response.")
    return {k: v for k, v in result.items() if k not in _INTERNAL_RESPONSE_KEYS}


def _run_client(args, request_client, cancelled, task_id, session_id, call_id) -> dict:
    clean_task_id = _clean_id(task_id)
    clean_session_id = _clean_id(session_id)
    clean_call_id = _clean_id(call_id)
    if not clean_task_id or not clean_session_id:
        return _error_dict("missing_task_route", "Calendar access is not bound to an active task.")
    if not clean_call_id:
        return _error_dict("missing_call_id", "Calendar access requires an active tool call ID.", idempotent=False)
    if not callable(request_client):
        return _error_dict("route_unavailable", "No phone calendar route is available for this task.")

    payload = prepare_request(args)
    encoded_size = len(json.dumps(payload, ensure_ascii=False).encode("utf-8"))
    if encoded_size > MAX_REQUEST_BYTES:
        return _error_dict("payload_too_large", "Calendar request exceeds size limit.")
    if cancelled():
        return _error_dict("cancelled", "Calendar request cancelled.")

    idempotency_key = _derive_idempotency_key(clean_task_id, clean_call_id)
    is_mutating = payload["action"] in MUTATING_ACTIONS
    envelope = {
        "channel": CHANNEL,
        "call_id": clean_call_id,
        "idempotency_key": idempotency_key,
        "request": payload,
    }
    try:
        result = request_client(clean_session_id, CLIENT_REQUEST_NAME, envelope, timeout=RPC_TIMEOUT_S)
    except TimeoutError:
        if is_mutating:
            return _error_dict("outcome_unknown", "The write outcome could not be confirmed.", outcome_unknown=True)
        return _error_dict("timeout", "Calendar read timed out.")
    except Exception as exc:
        # Per upstream hermes_cli/plugin_rpc.py:25-32,73-79, only no_client / unsupported
        # prove the request was never dispatched to a client handler. reason="failed" means
        # the handler raised an error and does NOT prove authorization denial; mutating calls
        # with uncertain replies must report outcome_unknown.
        reason = getattr(exc, "reason", None)
        if reason in ("no_client", "unsupported"):
            return _error_dict("bridge_unavailable", "Phone calendar is unavailable.")
        if is_mutating:
            return _error_dict("outcome_unknown", "The write outcome could not be confirmed.", outcome_unknown=True)
        if reason == "failed":
            return _error_dict("bridge_error", "Calendar request failed.")
        return _error_dict("bridge_unavailable", "Phone calendar is unavailable.")
    return _sanitize_public_response(result)


def handle_with_client(args, request_client, **kwargs) -> str:
    try:
        if not callable(request_client):
            return _error_json("route_unavailable", "No phone calendar route is available for this task.")
        clean_task_id = _clean_id(kwargs.get("task_id"))
        clean_session_id = _clean_id(kwargs.get("session_id"))
        if not clean_task_id or not clean_session_id:
            return _error_json("missing_task_route", "Calendar access is not bound to an active task.")
        call_id = _current_call_id()
        if not call_id:
            return _error_json("missing_call_id", "Calendar access requires an active tool call ID.", idempotent=False)
        from tools.context import is_interrupted
        return json.dumps(
            _run_client(args, request_client, is_interrupted, clean_task_id, clean_session_id, call_id),
            ensure_ascii=False,
        )
    except CalendarRequestError as exc:
        return _error_json(exc.code, exc.message)
    except Exception:
        return _error_json("route_unavailable", "No phone calendar route is available for this task.")


def handle(args, **kwargs) -> str:
    return handle_with_client(args, None, **kwargs)
