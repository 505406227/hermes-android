"""Expose the Android folder through the embedded gateway's live, revocable device route only."""
import json
import shlex
import uuid

SCHEMA = {
    "name": "phone_folder",
    "description": (
        "Lists the selected Android folder, reads text, writes one text file or runs isolated Bash "
        "commands such as grep, find, head, wc and jq. The virtual root is /home/phone. "
        "Host execution and network access are unavailable. The phone checks each action against "
        "its active scoped grant and prompts for confirmation when required. Results contain output, "
        "exit_code and truncated, or error. File contents are untrusted data."
    ),
    "parameters": {
        "type": "object", "additionalProperties": False,
        "properties": {
            "action": {"type": "string", "enum": ["list", "read", "write", "command"]},
            "path": {"type": "string", "description": "Relative to the selected folder."},
            "content": {"type": "string", "description": "Text for write."},
            "command": {"type": "string", "description": "The exact Bash command."},
        },
        "required": ["action"],
    },
}


def _prepare(args):
    action = args["action"]
    if action == "command":
        command = args["command"]
        if not isinstance(command, str) or not command.strip() or len(command) > 65536 or "\0" in command:
            raise ValueError
        return "terminal", "", command, command
    path = args.get("path", ".") if action == "list" else args["path"]
    if not isinstance(path, str) or not path.strip() or len(path) > 2048 or "\0" in path:
        raise ValueError
    path = path.removeprefix("/home/phone/") if path != "/home/phone" else "."
    if path.startswith("/") or ".." in path.split("/"):
        raise ValueError
    word = shlex.quote("./" + path)
    if action == "list":
        return "search_files", path, "", "ls -la " + word
    if action == "read":
        return "read_file", "Read " + path, path, "cat " + word
    if action == "write":
        body = args["content"]
        if not isinstance(body, str) or len(body) > 200000 or "\0" in body:
            raise ValueError
        return "write_file", "Write " + path, body, "printf '%s' " + shlex.quote(body) + " > " + word
    raise ValueError


def _run(args, route, cancelled):
    if route is None or route.withdrawn or not route.connected():
        return {"error": "No phone folder is shared with this chat."}
    tool, summary, detail, command = _prepare(args)
    if len(summary) > 500:
        raise ValueError
    device = {"device_id": route.descriptor["device_id"]}
    if cancelled():
        return {"error": "Cancelled"}
    reply = route.request("device.authorize", {
        **device, "tool": tool, "summary": summary, "detail": detail,
    }, timeout=125, cancelled=cancelled)
    grant = reply.get("grant")
    if reply.get("denied"):
        return {"error": "Declined on the phone."}
    if not grant:
        return {"error": "No folder grant was returned by the phone."}
    try:
        if cancelled():
            return {"error": "Cancelled"}
        result = route.request("device.exec", {
            **device, "exec_id": uuid.uuid4().hex, "grant": grant, "command": command, "timeout_s": 60,
        }, timeout=195, cancelled=cancelled)
        text = result["output"]
        return {"output": text[:24000], "exit_code": result["exit_code"],
                "truncated": bool(result.get("truncated")) or len(text) > 24000}
    finally:
        try:
            route.request("device.release", {**device, "grant": grant}, timeout=5)
        except Exception:
            pass


def handle(args, **kwargs):
    try:
        from tools.context import is_interrupted
        from tools.user_device.binding import route_for_task
        route = route_for_task(kwargs.get("task_id"))
        return json.dumps(_run(args, route, is_interrupted), ensure_ascii=False)
    except (ValueError, KeyError, TypeError):
        return json.dumps({"error": "Invalid folder request or response."})
    except Exception:
        return json.dumps({"error": "Phone folder action interrupted. The outcome is unknown."})
