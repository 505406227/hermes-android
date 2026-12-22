import importlib.util
import json
import shlex
import unittest
from pathlib import Path
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("folder", Path(__file__).parents[1] / "phone_documents/folder.py")
folder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(folder)


class Route:
    descriptor = {"device_id": "lab-phone"}
    withdrawn = False

    def __init__(self, allow=True, fail=False):
        self.allow = allow
        self.fail = fail
        self.calls = []

    def connected(self):
        return True

    def request(self, event, params, **kwargs):
        self.calls.append((event, params))
        if event == "device.authorize":
            return {"grant": "one-call"} if self.allow else {"denied": True}
        if event == "device.exec":
            if self.fail:
                raise ConnectionError
            return {"output": "result", "exit_code": 0}
        return {}


class PhoneFolderTest(unittest.TestCase):
    def test_denial_and_missing_grant_are_distinct_and_neither_executes(self):
        for answer, expected in [
            ({"denied": True, "grant": "ignored"}, "Declined on the phone."),
            ({}, "No folder grant was returned by the phone."),
        ]:
            route = Route()
            with patch.object(route, "request", return_value=answer) as request:
                result = folder._run({"action": "write", "path": "notes.txt", "content": "notes"},
                                     route, lambda: False)
                self.assertEqual(json.loads(json.dumps(result)), {"error": expected})
                self.assertEqual(request.call_count, 1)
                self.assertEqual(request.call_args.args[0], "device.authorize")

    @patch("subprocess.Popen", side_effect=AssertionError("must never open a host process"))
    def test_missing_route_deny_and_interruption_never_fall_back(self, _):
        for route in [None, Route(allow=False), Route()]:
            cancel = route is not None and route.allow
            result = folder._run({"action": "command", "command": "pwd"}, route, lambda: cancel)
            self.assertIn("error", result)
            if route:
                self.assertNotIn("device.exec", [c[0] for c in route.calls])
        route = Route()
        route.withdrawn = True
        self.assertIn("error", folder._run({"action": "list"}, route, lambda: False))
        self.assertEqual(route.calls, [])

    def test_single_grant_and_release_on_cancel_failure_and_success(self):
        for case in ["cancel", "disconnect", "success"]:
            route = Route(fail=case == "disconnect")
            args = {"action": "read", "path": "/home/phone/目录/my file.txt"}
            def run():
                return folder._run(args, route, lambda: bool(route.calls) and case == "cancel")
            if case == "disconnect":
                self.assertRaises(ConnectionError, run)
            elif case == "success":
                self.assertEqual(run()["output"], "result")
            else:
                self.assertIn("error", run())
            self.assertEqual(route.calls[0][0], "device.authorize")
            self.assertEqual(route.calls[0][1]["tool"], "read_file")
            self.assertEqual(route.calls[-1][0], "device.release")
            self.assertEqual(len(route.calls), 2 if case == "cancel" else 3)
            for _, args in route.calls[1:]:
                self.assertEqual(args["device_id"], "lab-phone")
                self.assertEqual(args["grant"], "one-call")

    def test_operation_prefix_is_not_part_of_the_filename(self):
        for action, title in [("read", "Read "), ("write", "Write ")]:
            name = title + "notes.txt"
            route = Route()
            folder._run({"action": action, "path": name, "content": "body"}, route, lambda: False)
            approval = route.calls[0][1]
            self.assertEqual(approval["summary"], title + name)
            if action == "read":
                self.assertEqual(approval["detail"], name)
            self.assertIn("./" + name, shlex.split(route.calls[1][1]["command"]))

    def test_paths_and_quoting(self):
        for path in ["../a", "/private/x", "b/../x", "/home/phone/../x", "a\0b", " "]:
            self.assertRaises(ValueError, folder._prepare, {"action": "read", "path": path})
        path = "-file $(echo hello)'1"
        body = "x\n'$(printf overwritten)'"
        tool, _, _, command = folder._prepare({"action": "write", "path": path, "content": body})
        self.assertEqual(tool, "write_file")
        self.assertEqual(shlex.split(command), ["printf", "%s", body, ">", "./" + path])
        self.assertEqual(json.loads(json.dumps(folder.SCHEMA))["name"], "phone_folder")

    def test_schema_description_reflects_scoped_authorization_factually(self):
        description = json.loads(json.dumps(folder.SCHEMA))["description"]
        lowered = description.lower()
        self.assertNotIn("requires confirmation for writes", lowered)
        self.assertIn("active scoped grant", lowered)
        self.assertIn("confirmation when required", lowered)
        for token in ("/home/phone", "output", "exit_code", "truncated", "error", "untrusted data"):
            self.assertIn(token, description)
        for directive in ("you should", "you must", "ask the user", "always confirm", "before writing"):
            self.assertNotIn(directive, lowered)
