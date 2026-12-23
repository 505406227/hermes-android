"""Profile expressions seen after upstream model discovery and restart."""
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

if os.name == "nt":
    sys.modules.setdefault("fcntl", type(sys)("fcntl"))
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import boot


class ConfigTests(unittest.TestCase):
    def test_new_profile_inherits_hermes_turn_budget(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            settings = dict(port=42680, grant="a"*64, model="remote:1214")
            for login in (None, "nous"):
                boot.configure(dict(settings, login=login))
                saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                self.assertNotIn("max_turns", saved.get("agent", {}))
                self.assertNotIn("max_turns", saved)

    def test_existing_turn_budget_is_a_user_setting(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            settings = dict(port=42680, grant="a"*64, model="remote:1214")
            for agent in ({}, {"max_turns": 12}, {"max_turns": 15}, {"max_turns": None}, {"max_turns": "unlimited"}):
                with self.subTest(agent=agent):
                    cfg.write_text(json.dumps({"agent": agent}), encoding="utf8")
                    boot.configure(settings)
                    saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                    self.assertEqual(saved["agent"], agent)
                    self.assertNotIn("max_turns", saved)

    def test_reopen_model_directory_written_by_hermes(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            cfg.write_text('{"custom_providers": [{"name": "Cloud", models: {remote:1214: {}, remote:1017: {}}}], '
                           '"platform_toolsets": {"cli": ["todo"]}, "agent": {"max_turns": 15}}', encoding="utf8")
            entry = dict(port=42680, grant="a"*64, model="remote:1214", id="1"*32, label="Cloud")
            settings = {**entry, "export_owner": "f"*64, "profiles": [entry, {**entry, "port": 42567, "id": "2"*32, "label": "备用"}]}
            for _ in range(2):
                boot.configure(settings)
                self.assertEqual(os.environ["PHONE_EXPORT_OWNER"], "f"*64)
                self.assertNotIn("f"*64, cfg.read_text(encoding="utf8"))
                saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                self.assertEqual(saved["agent"]["max_turns"], 15)
                self.assertEqual(saved["model"]["default"], "remote:1214")
                self.assertEqual(saved["custom_providers"][1]["name"], "备用")
                self.assertEqual(saved["custom_providers"][0]["api_key"], entry["grant"])
                self.assertIn("todo", saved["platform_toolsets"]["cli"])
                self.assertEqual(saved["platform_toolsets"]["cli"].count("computer_use"), 1)
                self.assertEqual(saved["plugins"]["enabled"].count("phone_documents"), 1)

    def test_login_and_api_use_their_own_transport(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            entry = dict(port=42680, grant="b"*64, model="remote:1214", id="2"*32, label="Cloud")
            cfg = Path(folder) / "config.yaml"
            boot.configure(dict(**entry, profiles=[entry]))
            for provider in ("nous", "xai-oauth", "openai-codex", "minimax-oauth"):
                boot.configure({**entry, "login": provider, "model": "abc", "profiles": [entry]})
                saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                self.assertEqual(saved["model"], {"provider": provider, "default": "abc"})
                self.assertEqual(saved["custom_providers"][0]["api_key"], entry["grant"])
            boot.configure(dict(**entry, login="nous", profiles=[]))
            self.assertEqual(boot.profile_yaml().load(cfg.read_text(encoding="utf8"))["custom_providers"], [])
            with self.assertRaises(ValueError):
                boot.configure(dict(**entry, login="unknown"))
            boot.configure(dict(**entry, profiles=[entry]))
            self.assertEqual(boot.profile_yaml().load(cfg.read_text(encoding="utf8"))["model"]["provider"], "custom")

    def connect_with(self, *responses, clock=None):
        gateway = Mock(pid=4422)
        gateway.poll.return_value = None
        state = Mock()
        state.read_text.return_value = '{"pid":4422,"gateway_state":"running"}'
        clients = [Mock(stdout=io.BytesIO(json.dumps(reply).encode() + b"\n")) for reply in responses]
        clock = [] if clock is None else clock
        with patch.object(boot, "STATE", state), patch.object(boot.sp, "Popen", side_effect=clients), \
                patch.object(boot.time, "monotonic", side_effect=lambda: sum(clock)), \
                patch.object(boot.time, "sleep", side_effect=clock.append), patch.object(boot, "stop") as stop:
            result = boot.connect(gateway, None)
            self.assertEqual(stop.call_count, len(clients) - 1)
            return result

    def test_slow_phone_can_finish_starting(self):
        first = {"type": "error", "error": {"code": "inaccessible", "reason_code": "control_timeout"}}
        ready = {"type": "hello", "protocol": 1,
                 "endpoint": {"api_origin": "http://127.0.0.1:52013", "profile_id": str(boot.HOME)}}
        self.assertEqual(self.connect_with(first, ready)[1], 52013)

    def test_running_gateway_can_still_be_warming_its_first_turn(self):
        busy = {"type": "error", "error": {"code": "starting"}}
        ready = {"type": "hello", "protocol": 1,
                 "endpoint": {"api_origin": "http://127.0.0.1:52013", "profile_id": str(boot.HOME)}}
        delays = []
        self.assertEqual(self.connect_with(*([busy] * 8), ready, clock=delays)[1], 52013)
        self.assertGreaterEqual(sum(delays), 26)
        self.assertLessEqual(max(delays), 4)

    def test_discovery_never_retries_forever(self):
        busy = {"type": "error", "error": {"code": "inaccessible", "reason_code": "control_timeout"}}
        delays = []
        with self.assertRaisesRegex(RuntimeError, "timed out"):
            self.connect_with(*([busy] * 30), clock=delays)
        self.assertGreater(sum(delays), 20)
        self.assertLessEqual(sum(delays), 45)

    def test_untrusted_broker_is_never_retried(self):
        for reason in ("invalid_control_peer", "profile_mismatch", "access_denied"):
            with self.assertRaisesRegex(RuntimeError, "broker"):
                self.connect_with({"type": "error", "error": {"code": "inaccessible", "reason_code": reason}})

    def test_refusal_does_not_discard_next_request_or_retry_denied_access(self):
        broker = Mock(stdin=io.BytesIO())
        broker.stdout.readline.side_effect = [
            b'{"id":2,"ok":false,"error":{"code":"ticket_unavailable","message":"refused"}}',
            b'{"id":4,"ok":true,"ticket":"fresh-only"}',
        ]
        self.assertIsNone(boot.ticket(broker, 1, "interactive"))
        self.assertEqual(boot.ticket(broker, 2, "native-http"), "fresh-only")
        self.assertEqual([json.loads(line)["purpose"] for line in broker.stdin.getvalue().splitlines()],
                         ["interactive", "native-http"])

    def test_timeout_retries_only_the_ticket_once(self):
        broker = Mock(stdin=io.BytesIO())
        broker.stdout.readline.side_effect = [
            json.dumps(dict(id=i, ok=False, error=dict(code="ticket_unavailable",
                       message="gateway refused the ticket: TimeoutError"))) for i in (2, 3)
        ] + [b'{"id":4,"ok":true,"ticket":"next"}']
        self.assertIsNone(boot.ticket(broker, 1, "native-http"))
        self.assertEqual(boot.ticket(broker, 2, "interactive"), "next")
        self.assertEqual([json.loads(line)["id"] for line in broker.stdin.getvalue().splitlines()], [2, 3, 4])

    def test_invalid_or_mismatched_replies_do_not_produce_grants(self):
        for answer in (dict(id=1, ok=True, ticket="old"), dict(id=2, ok=True, ticket="x\nextra"),
                       dict(id=2, ok=True, ticket=""), dict(id=2, ok="yes", ticket="wrong_type")):
            broker = Mock(stdin=io.BytesIO())
            broker.stdout.readline.return_value = json.dumps(answer)
            with self.assertRaises(ValueError):
                boot.ticket(broker, 1, "interactive")
            self.assertEqual(broker.stdout.readline.call_count, 1)

    def test_non_loopback_not_configurable(self):
        entry = dict(id="1"*32, label="Run", grant="b"*64, port=70000, model="one")
        with self.assertRaises(ValueError):
            boot.service_profiles(dict(profiles=[entry]))

    def test_fresh_local_config_keeps_tool_search_and_title_upgrade_native(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            settings = dict(port=42680, grant="a"*64, model="remote:1214")
            boot.configure(settings)
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertNotIn("tools", saved)
            self.assertNotIn("auxiliary", saved)

    def test_existing_tool_search_and_title_generation_settings_are_preserved(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            existing = {
                "tools": {"tool_search": {"enabled": "on"}},
                "auxiliary": {"title_generation": {"model_upgrade_enabled": True, "model": "fast-title"}},
            }
            cfg.write_text(json.dumps(existing), encoding="utf8")
            boot.configure(dict(port=42680, grant="a"*64, model="remote:1214"))
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(saved["tools"]["tool_search"]["enabled"], "on")
            self.assertTrue(saved["auxiliary"]["title_generation"]["model_upgrade_enabled"])
            self.assertEqual(saved["auxiliary"]["title_generation"]["model"], "fast-title")

    def test_api_mode_supports_all_three_transports_and_rejects_invalid_values(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            base = dict(port=42680, grant="c"*64, model="claude-sonnet-4-6", id="3"*32, label="Provider")
            for mode in ("chat_completions", "anthropic_messages", "codex_responses"):
                with self.subTest(api_mode=mode):
                    entry = {**base, "api_mode": mode}
                    boot.configure({**entry, "profiles": [entry]})
                    saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                    self.assertEqual(saved["model"]["api_mode"], mode)
                    self.assertEqual(saved["custom_providers"][0]["api_mode"], mode)
            # Omitted or blank api_mode defaults safely to chat_completions.
            boot.configure({**base, "api_mode": "", "profiles": [base]})
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(saved["model"]["api_mode"], "chat_completions")
            self.assertEqual(saved["custom_providers"][0]["api_mode"], "chat_completions")
            for bad in ("bedrock_converse", "invalid", 123):
                with self.subTest(bad_api_mode=bad):
                    with self.assertRaises(ValueError):
                        boot.configure({**base, "api_mode": bad})
                    with self.assertRaises(ValueError):
                        boot.service_profiles(dict(profiles=[{**base, "api_mode": bad}]))


if __name__ == "__main__":
    unittest.main()
