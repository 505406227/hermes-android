"""Profile expressions seen after upstream model discovery and restart."""
import hashlib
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
                self.assertEqual(saved["custom_providers"][0]["name"], "Cloud")
                self.assertEqual(saved["custom_providers"][0]["models"], {"remote:1214": {}, "remote:1017": {}})
                self.assertEqual(saved["custom_providers"][1]["provider_key"], "phone-" + "1"*32)
                self.assertEqual(saved["custom_providers"][1]["api_key"], entry["grant"])
                self.assertEqual(saved["custom_providers"][2]["name"], "备用")
                self.assertEqual(saved["platform_toolsets"]["cli"], ["todo"])
                self.assertNotIn("plugins", saved)
            # App-owned phone-* entries keep discovered models when base_url and api_mode match.
            saved["custom_providers"][1]["models"] = {"remote:1214": {}, "remote:1017": {}}
            with cfg.open("w", encoding="utf8") as out:
                boot.profile_yaml().dump(saved, out)
            rotated = {**entry, "grant": "d"*64}
            boot.configure({**rotated, "profiles": [rotated, {**entry, "port": 42567, "id": "2"*32, "label": "备用"}]})
            after = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(after["custom_providers"][1]["api_key"], "d"*64)
            self.assertEqual(after["custom_providers"][1]["models"], {"remote:1214": {}, "remote:1017": {}})

    def test_login_and_api_use_their_own_transport(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            entry = dict(port=42680, grant="b"*64, model="remote:1214", id="2"*32, label="Cloud")
            cfg = Path(folder) / "config.yaml"
            boot.configure(dict(**entry, profiles=[entry]))
            for provider in ("nous", "xai-oauth", "openai-codex", "minimax-oauth"):
                boot.configure({**entry, "login": provider, "model": "abc", "profiles": [entry], "apply_model": True})
                saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                self.assertEqual(saved["model"], {"provider": provider, "default": "abc"})
                self.assertEqual(saved["custom_providers"][0]["api_key"], entry["grant"])
                # Subsequent cold start preserves the selected OAuth model.
                boot.configure({**entry, "profiles": [entry]})
                self.assertEqual(boot.profile_yaml().load(cfg.read_text(encoding="utf8"))["model"],
                                 {"provider": provider, "default": "abc"})
            boot.configure(dict(**entry, login="nous", profiles=[]))
            self.assertEqual(boot.profile_yaml().load(cfg.read_text(encoding="utf8"))["custom_providers"], [])
            with self.assertRaises(ValueError):
                boot.configure(dict(**entry, login="unknown"))
            boot.configure(dict(**entry, profiles=[entry], apply_model=True))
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
                    boot.configure({**entry, "profiles": [entry], "apply_model": True})
                    saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                    self.assertEqual(saved["model"]["api_mode"], mode)
                    self.assertEqual(saved["custom_providers"][0]["api_mode"], mode)
            # Omitted or blank api_mode defaults safely to chat_completions.
            boot.configure({**base, "api_mode": "", "profiles": [base], "apply_model": True})
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(saved["model"]["api_mode"], "chat_completions")
            self.assertEqual(saved["custom_providers"][0]["api_mode"], "chat_completions")
            for bad in ("bedrock_converse", "invalid", 123):
                with self.subTest(bad_api_mode=bad):
                    with self.assertRaises(ValueError):
                        boot.configure({**base, "api_mode": bad})
                    with self.assertRaises(ValueError):
                        boot.service_profiles(dict(profiles=[{**base, "api_mode": bad}]))

    def test_first_init_enables_default_plugins_toolsets_and_skills(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            entry = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="Provider A")
            boot.configure({**entry, "profiles": [entry]})
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(
                saved["plugins"]["enabled"],
                ["phone_documents", "phone_calendar", "phone_weekly_reminder", "hermes-mobile-app-connector"],
            )
            for item in ("phone_documents", "phone_calendar", "phone_weekly_reminder", "skills", "computer_use"):
                self.assertIn(item, saved["platform_toolsets"]["cli"])
            self.assertEqual(saved["skills"]["external_dirs"], ["/app/skills"])
            self.assertEqual(saved["model"]["default"], "model-a")
            self.assertEqual(saved["custom_providers"][0]["provider_key"], "phone-" + "1"*32)
            self.assertEqual(saved["gateway"], {"managed_workers": False, "multiplex_profiles": True})
            self.assertEqual(saved["webapp"], {"enabled": False})

    def test_cold_start_preserves_disabled_skills_plugins_and_toolsets(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            existing = {
                "platform_toolsets": {"cli": ["todo", "memory"]},
                "skills": {"external_dirs": [], "disabled": ["pdf"]},
                "plugins": {"enabled": [], "disabled": ["hermes-mobile-app-connector", "phone_documents"]},
                "model": {"provider": "openrouter", "default": "anthropic/claude-sonnet-4.6"},
                "gateway": {"managed_workers": True, "custom_flag": "keep"},
                "webapp": {"enabled": True, "port_hint": 9000},
            }
            cfg.write_text(json.dumps(existing), encoding="utf8")
            entry = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="Provider A")
            boot.configure({**entry, "profiles": [entry], "apply_model": False})
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(saved["platform_toolsets"]["cli"], ["todo", "memory"])
            self.assertEqual(saved["skills"], {"external_dirs": [], "disabled": ["pdf"]})
            self.assertEqual(saved["plugins"], {"enabled": [], "disabled": ["hermes-mobile-app-connector", "phone_documents"]})
            self.assertEqual(saved["model"], {"provider": "openrouter", "default": "anthropic/claude-sonnet-4.6"})
            self.assertEqual(saved["gateway"], {"managed_workers": False, "multiplex_profiles": True, "custom_flag": "keep"})
            self.assertEqual(saved["webapp"], {"enabled": False, "port_hint": 9000})

    def test_disabled_plugin_is_remembered_even_without_an_enabled_list(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            settings = dict(port=42680, grant="a"*64, model="model-a")
            cfg.write_text(json.dumps({"plugins": {"disabled": ["phone_weekly_reminder"]}}), encoding="utf8")
            boot.configure(settings)
            cfg.write_text(json.dumps({"plugins": {"enabled": ["phone_documents"]}}), encoding="utf8")
            boot.configure(settings)
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(saved["plugins"]["enabled"], ["phone_documents", "phone_calendar"])

    def test_weekly_tool_picker_survives_missing_or_older_seed_ledger(self):
        weekly = "phone_weekly_reminder"
        plugins = ["phone_documents", "phone_calendar", "hermes-mobile-app-connector"]
        settings = dict(port=42680, grant="a"*64, model="model-a")
        # The native picker records known plugin keys separately from the CLI selection.
        for choice, known, cli, include in (
            ("off", {"cli": [weekly]}, ["todo"], False),
            ("empty", {"cli": [weekly]}, [], False),
            ("selected", {"cli": [weekly]}, ["todo", weekly], True),
            ("new", {"cli": ["phone_calendar"]}, ["todo"], True),
            ("other_platform", {"telegram": [weekly]}, ["todo"], True),
        ):
            for previous in (None, ["phone_calendar"]):
                with self.subTest(choice=choice, previous=previous), tempfile.TemporaryDirectory() as folder, \
                        patch.object(boot, "HOME", Path(folder)), patch.object(boot.time, "tzset", create=True), \
                        patch.dict(os.environ):
                    cfg = Path(folder) / "config.yaml"
                    ledger = Path(folder) / boot.OWNERSHIP_FILE
                    cfg.write_text(json.dumps({
                        "plugins": {"enabled": plugins}, "known_plugin_toolsets": known,
                        "platform_toolsets": {"cli": cli, "telegram": ["todo"]},
                    }), encoding="utf8")
                    if previous is not None:
                        ledger.write_text(json.dumps({"providers": {}, "seeded_plugins": previous}), encoding="utf8")
                    expected = cli + ([weekly] if include and weekly not in cli else [])
                    for _ in range(2):
                        boot.configure(settings)
                        saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                        self.assertEqual(saved["plugins"]["enabled"], plugins + ([weekly] if include else []))
                        self.assertEqual(saved["platform_toolsets"], {"cli": expected, "telegram": ["todo"]})
                        self.assertEqual(saved["known_plugin_toolsets"], known)
                        self.assertIn(weekly, json.loads(ledger.read_text(encoding="utf8"))["seeded_plugins"])

    def test_known_calendar_and_weekly_toolset_opt_outs_are_independent(self):
        calendar, weekly = boot.PHONE_TOOL_PLUGINS
        for known, expected in (([calendar], [weekly]), ([weekly], [calendar]), ([calendar, weekly], [])):
            with self.subTest(known=known):
                cfg = {"plugins": {"enabled": ["phone_documents"]},
                       "known_plugin_toolsets": {"cli": known},
                       "platform_toolsets": {"cli": []}}
                confirmed, pending = boot._seed_phone_plugins_on_upgrade(cfg, set())
                self.assertEqual(confirmed, set(known))
                self.assertEqual(pending, set(expected))
                self.assertEqual(cfg["platform_toolsets"]["cli"], expected)
                self.assertEqual(cfg["plugins"]["enabled"], ["phone_documents", *expected])

    def test_weekly_reminder_upgrade_respects_prior_seeds_and_independent_choices(self):
        weekly = "phone_weekly_reminder"
        settings = dict(port=42680, grant="a"*64, model="model-a")
        for mode in ("upgrade", "disabled", "toolset_removed", "removed_after_crash"):
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as folder, \
                    patch.object(boot, "HOME", Path(folder)), patch.object(boot.time, "tzset", create=True), \
                    patch.dict(os.environ):
                cfg = Path(folder) / "config.yaml"
                ledger = Path(folder) / boot.OWNERSHIP_FILE
                ledger.write_text(json.dumps({"providers": {}, "seeded_plugins": ["phone_calendar", "third_party"]}))
                enabled = ["phone_documents", "third_party"]
                tools = ["todo", "third_party"]
                original = {"platform_toolsets": {"cli": tools, "telegram": ["todo"]},
                            "plugins": {"enabled": enabled, "disabled": ["unrelated"]}}
                if mode == "disabled":
                    original["plugins"]["disabled"].append(weekly)
                if mode == "toolset_removed":
                    enabled.append(weekly)
                cfg.write_text(json.dumps(original), encoding="utf8")
                if mode == "removed_after_crash":
                    with self._fail_save_on_call(2), self.assertRaises(OSError):
                        boot.configure(settings)
                    pending = json.loads(ledger.read_text(encoding="utf8"))
                    self.assertEqual(pending["pending_seeded"]["plugins"], [weekly])
                else:
                    boot.configure(settings)
                saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                if mode in ("upgrade", "removed_after_crash"):
                    self.assertEqual(saved["plugins"]["enabled"], enabled + [weekly])
                    self.assertEqual(saved["platform_toolsets"]["cli"], tools + [weekly])
                    saved["plugins"]["enabled"].remove(weekly)
                    saved["platform_toolsets"]["cli"].remove(weekly)
                    cfg.write_text(json.dumps(saved), encoding="utf8")
                for _ in range(2):
                    boot.configure(settings)
                    restarted = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                    self.assertEqual(restarted["plugins"], original["plugins"])
                    self.assertEqual(restarted["platform_toolsets"], original["platform_toolsets"])
                final = json.loads(ledger.read_text(encoding="utf8"))
                self.assertEqual(final["seeded_plugins"], ["phone_calendar", weekly, "third_party"])
                self.assertNotIn("pending_seeded", final)

    def test_upgrade_seeds_phone_calendar_once_and_preserves_user_disabled_plugins(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            ledger = Path(folder) / boot.OWNERSHIP_FILE
            entry = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="Provider A")

            # Upgrade from pre-phone_calendar default config enables phone_calendar once.
            existing = {
                "platform_toolsets": {"cli": ["todo", "memory", "session_search", "phone_documents", "skills", "computer_use"]},
                "plugins": {"enabled": ["phone_documents", "hermes-mobile-app-connector"]},
            }
            cfg.write_text(json.dumps(existing), encoding="utf8")
            boot.configure({**entry, "profiles": [entry], "apply_model": False})
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(
                saved["plugins"]["enabled"],
                ["phone_documents", "hermes-mobile-app-connector", "phone_calendar", "phone_weekly_reminder"],
            )
            self.assertIn("phone_calendar", saved["platform_toolsets"]["cli"])

            # Subsequent removal by user is respected and never re-added.
            saved["plugins"]["enabled"].remove("phone_calendar")
            saved["platform_toolsets"]["cli"].remove("phone_calendar")
            cfg.write_text(json.dumps(saved), encoding="utf8")
            boot.configure({**entry, "profiles": [entry], "apply_model": False})
            restarted = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertNotIn("phone_calendar", restarted["plugins"]["enabled"])
            self.assertNotIn("phone_calendar", restarted["platform_toolsets"]["cli"])

            # Upgrade where user explicitly disabled phone_calendar stays disabled.
            ledger.unlink(missing_ok=True)
            explicit_off = {
                "platform_toolsets": {"cli": ["todo", "memory", "phone_documents"]},
                "plugins": {"enabled": ["phone_documents", "hermes-mobile-app-connector"], "disabled": ["phone_calendar"]},
            }
            cfg.write_text(json.dumps(explicit_off), encoding="utf8")
            boot.configure({**entry, "profiles": [entry], "apply_model": False})
            saved_off = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(
                saved_off["plugins"]["enabled"], ["phone_documents", "hermes-mobile-app-connector", "phone_weekly_reminder"]
            )
            self.assertEqual(saved_off["plugins"]["disabled"], ["phone_calendar"])
            self.assertNotIn("phone_calendar", saved_off["platform_toolsets"]["cli"])

            # Upgrade where user disabled phone_documents but kept connector keeps phone_documents disabled.
            ledger.unlink(missing_ok=True)
            docs_off = {
                "platform_toolsets": {"cli": ["todo", "memory"]},
                "plugins": {"enabled": ["hermes-mobile-app-connector"], "disabled": ["phone_documents"]},
            }
            cfg.write_text(json.dumps(docs_off), encoding="utf8")
            boot.configure({**entry, "profiles": [entry], "apply_model": False})
            saved_docs_off = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(saved_docs_off["plugins"]["disabled"], ["phone_documents"])
            self.assertEqual(
                saved_docs_off["plugins"]["enabled"], ["hermes-mobile-app-connector", "phone_calendar", "phone_weekly_reminder"]
            )
            self.assertIn("phone_calendar", saved_docs_off["platform_toolsets"]["cli"])

            # Corrupt ledger fails closed (never auto-seeds phone_calendar on either boot 1 or boot 2).
            ledger.write_text("{corrupt", encoding="utf8")
            corrupt_cfg = {
                "platform_toolsets": {"cli": ["todo", "memory", "phone_documents"]},
                "plugins": {"enabled": ["phone_documents", "hermes-mobile-app-connector"]},
            }
            cfg.write_text(json.dumps(corrupt_cfg), encoding="utf8")
            boot.configure({**entry, "profiles": [entry], "apply_model": False})
            saved_corrupt = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertNotIn("phone_calendar", saved_corrupt["plugins"]["enabled"])
            self.assertNotIn("phone_calendar", saved_corrupt["platform_toolsets"]["cli"])
            boot.configure({**entry, "profiles": [entry], "apply_model": False})
            saved_corrupt_2 = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertNotIn("phone_calendar", saved_corrupt_2["plugins"]["enabled"])
            self.assertNotIn("phone_weekly_reminder", saved_corrupt_2["plugins"]["enabled"])
            self.assertNotIn("phone_weekly_reminder", saved_corrupt_2["platform_toolsets"]["cli"])

            # Already in plugins.enabled without toolset entry must not re-append to platform_toolsets.cli.
            ledger.unlink(missing_ok=True)
            no_toolset = {
                "platform_toolsets": {"cli": ["todo", "memory", "phone_documents"]},
                "plugins": {"enabled": ["phone_documents", "phone_calendar", "hermes-mobile-app-connector"]},
            }
            cfg.write_text(json.dumps(no_toolset), encoding="utf8")
            boot.configure({**entry, "profiles": [entry], "apply_model": False})
            saved_no_toolset = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertNotIn("phone_calendar", saved_no_toolset["platform_toolsets"]["cli"])

            # Non-list plugins.disabled fails closed without enabling phone_calendar.
            ledger.unlink(missing_ok=True)
            bad_disabled = {
                "platform_toolsets": {"cli": ["todo", "memory", "phone_documents"]},
                "plugins": {"enabled": ["phone_documents", "hermes-mobile-app-connector"], "disabled": {"phone_calendar": True}},
            }
            cfg.write_text(json.dumps(bad_disabled), encoding="utf8")
            boot.configure({**entry, "profiles": [entry], "apply_model": False})
            saved_bad_disabled = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertNotIn("phone_calendar", saved_bad_disabled["plugins"]["enabled"])
            self.assertNotIn("phone_calendar", saved_bad_disabled["platform_toolsets"]["cli"])
            self.assertNotIn("phone_weekly_reminder", saved_bad_disabled["plugins"]["enabled"])

    def test_cold_start_preserves_selected_app_provider_b_and_refreshes_transport(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            ledger = Path(folder) / boot.OWNERSHIP_FILE
            a = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="A")
            b = dict(port=42681, grant="b"*64, model="model-b", id="2"*32, label="B", api_mode="anthropic_messages")
            for selected, prior_ledger in (
                (
                    {"provider": "phone-" + "2"*32, "base_url": "http://127.0.0.1:42999/v1",
                     "api_key": "0"*64, "default": "claude-custom"},
                    {"version": 1, "providers": {
                        "phone-" + "2"*32: {"api_key": "0"*64, "base_url": "http://127.0.0.1:42999/v1"},
                    }},
                ),
                # Port reuse (42680 is A's port) must still match B by api_key before base_url.
                (
                    {"provider": "custom", "base_url": "http://127.0.0.1:42680/v1",
                     "api_key": "b"*64, "default": "claude-custom"},
                    None,
                ),
            ):
                with self.subTest(provider=selected["provider"]):
                    if prior_ledger is None:
                        ledger.unlink(missing_ok=True)
                    else:
                        ledger.write_text(json.dumps(prior_ledger), encoding="utf8")
                    cfg.write_text(json.dumps({"model": selected}), encoding="utf8")
                    boot.configure({**a, "profiles": [a, b], "apply_model": False})
                    saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                    self.assertEqual(saved["model"]["provider"], selected["provider"])
                    self.assertEqual(saved["model"]["default"], "claude-custom")
                    self.assertEqual(saved["model"]["base_url"], "http://127.0.0.1:42681/v1")
                    self.assertEqual(saved["model"]["api_key"], "b"*64)
                    self.assertEqual(saved["model"]["api_mode"], "anthropic_messages")

    def test_cold_start_preserves_user_localhost_custom_and_string_shorthand_models(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            a = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="A")
            for user_model in (
                {"provider": "custom", "base_url": "http://127.0.0.1:11434/v1", "api_key": "ollama", "default": "llama3.3"},
                {"provider": "custom", "base_url": "http://127.0.0.1:8080/v1", "default": "local-gguf"},
                {"provider": "custom", "base_url": "http://127.0.0.1:42680/v1", "api_key": "e"*64, "default": "vllm-own"},
                {"provider": "phone-lab", "base_url": "http://127.0.0.1:11434/v1", "api_key": "lab-key", "default": "qwen3"},
                {"provider": "mobile-550e8400-e29b-41d4-a716-446655440000",
                 "base_url": "https://example.com/v1", "api_key": "mob-key", "default": "m1"},
                "openrouter/anthropic/claude-sonnet-4.6",
            ):
                with self.subTest(model=user_model):
                    cfg.write_text(json.dumps({"model": user_model}), encoding="utf8")
                    boot.configure({**a, "profiles": [a], "apply_model": False})
                    self.assertEqual(boot.profile_yaml().load(cfg.read_text(encoding="utf8"))["model"], user_model)
            # Blank string shorthand or explicit apply_model=True replaces with initial_model.
            cfg.write_text(json.dumps({"model": "   "}), encoding="utf8")
            boot.configure({**a, "profiles": [a], "apply_model": False})
            self.assertEqual(boot.profile_yaml().load(cfg.read_text(encoding="utf8"))["model"]["default"], "model-a")
            cfg.write_text(json.dumps({"model": "openrouter/anthropic/claude-sonnet-4.6"}), encoding="utf8")
            boot.configure({**a, "profiles": [a], "apply_model": True})
            self.assertEqual(boot.profile_yaml().load(cfg.read_text(encoding="utf8"))["model"]["default"], "model-a")

    def test_cold_start_preserves_phone_lab_11434_mobile_uuid_and_never_resurrects_deleted_app_account(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            user_entries = [
                {"provider_key": "phone-lab", "base_url": "http://127.0.0.1:11434/v1", "api_key": "lab-key", "enabled": False},
                {"provider_key": "local-ollama", "base_url": "http://127.0.0.1:11434/v1", "api_key": "ollama"},
                {"provider_key": "mobile-550e8400-e29b-41d4-a716-446655440000",
                 "base_url": "https://example.com/v1", "api_key": "mob-key", "enabled": False},
                {"provider_key": "phone-" + "8"*32, "base_url": "https://selfhost.example/v1", "api_key": "user-key"},
            ]
            cfg.write_text(json.dumps({
                "custom_providers": user_entries,
                "plugins": {"enabled": [], "disabled": ["hermes-mobile-app-connector"]},
                "skills": {"external_dirs": [], "disabled": ["pdf"]},
                "model": {"provider": "phone-lab", "base_url": "http://127.0.0.1:11434/v1",
                          "api_key": "lab-key", "default": "qwen3"},
            }), encoding="utf8")
            a = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="A")
            b = dict(port=42681, grant="b"*64, model="model-b", id="2"*32, label="B")
            # Start once with A and B so ownership ledger records both actual app-written entries.
            boot.configure({**a, "profiles": [a, b], "apply_model": False})
            first = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(first["custom_providers"][:4], user_entries)
            self.assertEqual([p["provider_key"] for p in first["custom_providers"][4:]], ["phone-" + "1"*32, "phone-" + "2"*32])
            self.assertEqual(first["plugins"]["disabled"], ["hermes-mobile-app-connector"])
            self.assertEqual(first["skills"]["disabled"], ["pdf"])
            # Delete app account B; subsequent cold starts must remove B and never resurrect it.
            for _ in range(2):
                boot.configure({**a, "profiles": [a], "apply_model": False})
                after = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                self.assertEqual(after["custom_providers"][:4], user_entries)
                self.assertEqual([p["provider_key"] for p in after["custom_providers"][4:]], ["phone-" + "1"*32])
                self.assertEqual(after["model"]["provider"], "phone-lab")
                self.assertEqual(after["plugins"]["disabled"], ["hermes-mobile-app-connector"])
                self.assertEqual(after["skills"]["disabled"], ["pdf"])

    def test_cold_start_reconciles_custom_providers_and_replaces_orphaned_app_model(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            ledger = Path(folder) / boot.OWNERSHIP_FILE
            user_provider = {"provider_key": "my-openrouter", "base_url": "https://openrouter.ai/api/v1", "name": "Mine"}
            stale_key = "phone-" + "9"*32
            stale_app = {"provider_key": stale_key, "base_url": "http://127.0.0.1:49999/v1", "api_key": "9"*64}
            a = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="A")
            for orphan_model in (
                {"provider": stale_key, "base_url": "http://127.0.0.1:49999/v1", "api_key": "9"*64, "default": "gone-model"},
                {"provider": "custom", "base_url": "http://127.0.0.1:49999/v1", "api_key": "9"*64, "default": "gone-custom"},
            ):
                with self.subTest(orphan=orphan_model["provider"]):
                    ledger.write_text(json.dumps({
                        "version": 1,
                        "providers": {stale_key: {"api_key": "9"*64, "base_url": "http://127.0.0.1:49999/v1"}},
                    }), encoding="utf8")
                    existing = {"custom_providers": [user_provider, stale_app], "model": orphan_model}
                    cfg.write_text(json.dumps(existing), encoding="utf8")
                    boot.configure({**a, "profiles": [a], "apply_model": False})
                    saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                    self.assertEqual([p["provider_key"] for p in saved["custom_providers"]], ["my-openrouter", "phone-" + "1"*32])
                    self.assertEqual(saved["model"]["default"], "model-a")
                    self.assertEqual(saved["model"]["base_url"], "http://127.0.0.1:42680/v1")

    def test_deleted_app_account_never_reroutes_to_reused_port_account_b(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            ledger = Path(folder) / boot.OWNERSHIP_FILE
            deleted_key = "phone-" + "a"*32
            b = dict(port=42680, grant="b"*64, model="model-b", id="b"*32, label="B", api_mode="anthropic_messages")
            c = dict(port=42681, grant="c"*64, model="model-c", id="c"*32, label="C")
            for orphan_model in (
                {"provider": deleted_key, "base_url": "http://127.0.0.1:42680/v1",
                 "api_key": "a"*64, "default": "model-a-secret"},
                {"provider": "custom", "base_url": "http://127.0.0.1:42680/v1",
                 "api_key": "a"*64, "default": "model-a-secret"},
            ):
                with self.subTest(provider=orphan_model["provider"]):
                    ledger.write_text(json.dumps({
                        "version": 1,
                        "providers": {
                            deleted_key: {"api_key": "a"*64, "base_url": "http://127.0.0.1:42680/v1"},
                            "phone-" + "b"*32: {"api_key": "b"*64, "base_url": "http://127.0.0.1:42680/v1"},
                            "phone-" + "c"*32: {"api_key": "c"*64, "base_url": "http://127.0.0.1:42681/v1"},
                        },
                    }), encoding="utf8")
                    cfg.write_text(json.dumps({"model": orphan_model}), encoding="utf8")
                    # initial_model is C (port 42681), while B reuses deleted A's port 42680.
                    boot.configure({**c, "profiles": [c, b], "apply_model": False})
                    saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                    self.assertEqual(saved["model"]["default"], "model-c")
                    self.assertEqual(saved["model"]["api_key"], "c"*64)
                    self.assertEqual(saved["model"]["base_url"], "http://127.0.0.1:42681/v1")
                    self.assertNotEqual(saved["model"]["api_key"], "b"*64)
                    self.assertNotEqual(saved["model"]["default"], "model-a-secret")

    def test_ledgerless_upgrade_reconciles_reconfigured_and_deleted_b_with_phone_lab(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            ledger = Path(folder) / boot.OWNERSHIP_FILE
            user_entries = [
                {"provider_key": "phone-lab", "base_url": "http://127.0.0.1:11434/v1", "api_key": "lab-key", "enabled": False},
                {"provider_key": "mobile-550e8400-e29b-41d4-a716-446655440000",
                 "base_url": "https://example.com/v1", "api_key": "mob-key"},
                # Same 32-hex shape without discover_models/loopback/64-hex grant stays user-owned.
                {"provider_key": "phone-" + "8"*32, "base_url": "https://selfhost.example/v1", "api_key": "user-key"},
            ]
            legacy_a = dict(
                name="A", provider_key="phone-" + "1"*32, base_url="http://127.0.0.1:42680/v1",
                api_key="1"*64, model="model-a", api_mode="chat_completions", discover_models=True,
            )
            legacy_b = dict(
                name="B", provider_key="phone-" + "2"*32, base_url="http://127.0.0.1:42681/v1",
                api_key="2"*64, model="model-b", api_mode="chat_completions", discover_models=True,
            )
            # Case 1: reconfigure B (new grant & port) before first post-upgrade boot (no ledger yet).
            ledger.unlink(missing_ok=True)
            cfg.write_text(json.dumps({
                "custom_providers": [*user_entries, legacy_a, legacy_b],
                "model": {"provider": "phone-" + "2"*32, "base_url": "http://127.0.0.1:42681/v1",
                          "api_key": "2"*64, "default": "model-b-custom"},
            }), encoding="utf8")
            a = dict(port=42680, grant="1"*64, model="model-a", id="1"*32, label="A")
            b_reconf = dict(port=42691, grant="b"*64, model="model-b", id="2"*32, label="B", api_mode="anthropic_messages")
            boot.configure({**a, "profiles": [a, b_reconf], "apply_model": False})
            upgraded = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(upgraded["custom_providers"][:3], user_entries)
            keys = [p["provider_key"] for p in upgraded["custom_providers"][3:]]
            self.assertEqual(keys, ["phone-" + "1"*32, "phone-" + "2"*32])
            self.assertEqual(upgraded["custom_providers"][4]["api_key"], "b"*64)
            self.assertEqual(upgraded["custom_providers"][4]["base_url"], "http://127.0.0.1:42691/v1")
            self.assertEqual(upgraded["model"]["provider"], "phone-" + "2"*32)
            self.assertEqual(upgraded["model"]["default"], "model-b-custom")
            self.assertEqual(upgraded["model"]["api_key"], "b"*64)
            self.assertTrue(ledger.is_file())

            # Case 2: delete non-default B before first post-upgrade boot (no ledger yet).
            ledger.unlink(missing_ok=True)
            cfg.write_text(json.dumps({
                "custom_providers": [*user_entries, legacy_a, legacy_b],
                "model": {"provider": "phone-lab", "base_url": "http://127.0.0.1:11434/v1",
                          "api_key": "lab-key", "default": "qwen3"},
            }), encoding="utf8")
            boot.configure({**a, "profiles": [a], "apply_model": False})
            after_del = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(after_del["custom_providers"][:3], user_entries)
            self.assertEqual([p["provider_key"] for p in after_del["custom_providers"][3:]], ["phone-" + "1"*32])
            self.assertEqual(after_del["model"]["provider"], "phone-lab")
            self.assertTrue(ledger.is_file())

            # Case 3: delete non-default B when model pointed at legacy B -> falls back to A, keeps user entries.
            ledger.unlink(missing_ok=True)
            cfg.write_text(json.dumps({
                "custom_providers": [*user_entries, legacy_a, legacy_b],
                "model": {"provider": "phone-" + "2"*32, "base_url": "http://127.0.0.1:42681/v1",
                          "api_key": "2"*64, "default": "model-b-custom"},
            }), encoding="utf8")
            boot.configure({**a, "profiles": [a], "apply_model": False})
            after_orphan = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(after_orphan["custom_providers"][:3], user_entries)
            self.assertEqual([p["provider_key"] for p in after_orphan["custom_providers"][3:]], ["phone-" + "1"*32])
            self.assertEqual(after_orphan["model"]["default"], "model-a")
            self.assertEqual(after_orphan["model"]["api_key"], "1"*64)

    def test_apply_model_true_switches_model_without_reenabling_disabled_skills(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            existing = {
                "platform_toolsets": {"cli": ["todo"]},
                "skills": {"external_dirs": [], "disabled": ["pdf"]},
                "plugins": {"enabled": [], "disabled": ["hermes-mobile-app-connector"]},
                "custom_providers": [{"provider_key": "user-custom", "base_url": "https://example.com/v1"}],
                "model": {"provider": "openrouter", "default": "old-model"},
            }
            cfg.write_text(json.dumps(existing), encoding="utf8")
            entry = dict(port=42680, grant="a"*64, model="new-model", id="1"*32, label="A")
            boot.configure({**entry, "profiles": [entry], "apply_model": True})
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(saved["model"]["default"], "new-model")
            self.assertEqual(saved["platform_toolsets"]["cli"], ["todo"])
            self.assertEqual(saved["skills"], {"external_dirs": [], "disabled": ["pdf"]})
            self.assertEqual(saved["plugins"], {"enabled": [], "disabled": ["hermes-mobile-app-connector"]})
            self.assertEqual(saved["custom_providers"][0]["provider_key"], "user-custom")

    def test_cold_start_with_empty_profiles_falls_back_orphaned_app_model(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            stale_key = "phone-" + "9"*32
            (Path(folder) / boot.OWNERSHIP_FILE).write_text(json.dumps({
                "version": 1,
                "providers": {stale_key: {"api_key": "9"*64, "base_url": "http://127.0.0.1:49999/v1"}},
            }), encoding="utf8")
            cfg.write_text(json.dumps({
                "model": {"provider": stale_key, "api_key": "9"*64, "default": "stale"},
            }), encoding="utf8")
            entry = dict(port=42680, grant="a"*64, model="nous-model", id="1"*32, label="A", login="nous", profiles=[])
            boot.configure(entry)
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(saved["model"], {"default": "nous-model", "provider": "nous"})
            self.assertEqual(saved["custom_providers"], [])

    def _fail_replace_for(self, target_name, message="simulated crash"):
        real_replace = Path.replace

        def guarded_replace(self_path, target):
            if Path(target).name == target_name:
                raise OSError(message)
            return real_replace(self_path, target)

        return patch.object(Path, "replace", guarded_replace)

    def _fail_save_on_call(self, call_number, message="simulated finalize crash"):
        real_save = boot._save_managed_providers
        calls = {"count": 0}

        def guarded_save(*args, **kwargs):
            calls["count"] += 1
            if calls["count"] == call_number:
                raise OSError(message)
            return real_save(*args, **kwargs)

        return patch.object(boot, "_save_managed_providers", side_effect=guarded_save)

    def test_two_phase_normal_lifecycle_reconfigure_delete_preserve_user_and_finalize_ledger(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            ledger = Path(folder) / boot.OWNERSHIP_FILE
            a = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="A")
            b0 = dict(port=42681, grant="b"*64, model="model-b", id="2"*32, label="B")
            b1 = dict(port=42691, grant="c"*64, model="model-b", id="2"*32, label="B", api_mode="anthropic_messages")
            user_entries = [
                {"provider_key": "phone-lab", "base_url": "http://127.0.0.1:11434/v1", "api_key": "lab-key"},
                {"provider_key": "phone-" + "2"*32, "base_url": "https://user.example/v1", "api_key": "user-own-key"},
                {"provider_key": "phone-" + "8"*32, "base_url": "https://selfhost.example/v1", "api_key": "user-key"},
            ]
            cfg.write_text(json.dumps({
                "custom_providers": user_entries,
                "platform_toolsets": {"cli": ["todo", "phone_documents"]},
                "plugins": {"enabled": ["phone_documents", "hermes-mobile-app-connector"]},
            }), encoding="utf8")

            # Initial upgrade seeds phone_calendar and records A + B0 in a finalized v1 ledger.
            boot.configure({**a, "profiles": [a, b0], "apply_model": False})
            saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(saved["custom_providers"][:3], user_entries)
            self.assertEqual([p["provider_key"] for p in saved["custom_providers"][3:]], ["phone-" + "1"*32, "phone-" + "2"*32])
            self.assertIn("phone_calendar", saved["plugins"]["enabled"])
            raw_ledger = json.loads(ledger.read_text(encoding="utf8"))
            self.assertEqual(raw_ledger["version"], 1)
            self.assertEqual(raw_ledger["seeded_plugins"], ["phone_calendar", "phone_weekly_reminder"])
            self.assertNotIn("retained_providers", raw_ledger)
            self.assertNotIn("pending_seeded", raw_ledger)

            # Reconfigure B (new api_key and base_url) keeps user entries (including same provider_key user entry).
            boot.configure({**a, "profiles": [a, b1], "apply_model": False})
            reconf = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(reconf["custom_providers"][:3], user_entries)
            b_matches = [p for p in reconf["custom_providers"] if p["provider_key"] == "phone-" + "2"*32]
            self.assertEqual(len(b_matches), 2)
            self.assertEqual(b_matches[0]["api_key"], "user-own-key")
            self.assertEqual(b_matches[1]["api_key"], "c"*64)
            self.assertEqual(b_matches[1]["base_url"], "http://127.0.0.1:42691/v1")
            reconf_ledger = json.loads(ledger.read_text(encoding="utf8"))
            self.assertNotIn("retained_providers", reconf_ledger)
            self.assertNotIn("pending_seeded", reconf_ledger)

            # Delete B removes only the app-managed B entry; user entry with same provider_key stays.
            boot.configure({**a, "profiles": [a], "apply_model": False})
            deleted = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(deleted["custom_providers"][:3], user_entries)
            self.assertEqual([p["provider_key"] for p in deleted["custom_providers"][3:]], ["phone-" + "1"*32])
            deleted_ledger = json.loads(ledger.read_text(encoding="utf8"))
            self.assertEqual(list(deleted_ledger["providers"].keys()), ["phone-" + "1"*32])
            self.assertNotIn("retained_providers", deleted_ledger)
            self.assertNotIn("pending_seeded", deleted_ledger)

            # Explicit phone_calendar disable on a fresh upgrade stays disabled and finalizes cleanly.
            ledger.unlink()
            cfg.write_text(json.dumps({
                "plugins": {"enabled": ["phone_documents"], "disabled": ["phone_calendar"]},
                "platform_toolsets": {"cli": ["todo", "phone_documents"]},
            }), encoding="utf8")
            boot.configure({**a, "profiles": [a], "apply_model": False})
            disabled = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertNotIn("phone_calendar", disabled["plugins"]["enabled"])
            self.assertEqual(disabled["plugins"]["disabled"], ["phone_calendar"])
            disabled_ledger = json.loads(ledger.read_text(encoding="utf8"))
            self.assertEqual(disabled_ledger["seeded_plugins"], ["phone_calendar", "phone_weekly_reminder"])
            self.assertNotIn("pending_seeded", disabled_ledger)

    def test_crash_after_step_a_preserves_old_b_ownership_and_retries_phone_calendar_seed(self):
        a = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="A")
        b0 = dict(port=42681, grant="b"*64, model="model-b", id="2"*32, label="B")
        b1 = dict(port=42691, grant="d"*64, model="model-b", id="2"*32, label="B", api_mode="anthropic_messages")
        c_reused = dict(port=42681, grant="c"*64, model="model-c", id="3"*32, label="C")
        user_u = {"provider_key": "phone-" + "8"*32, "base_url": "https://user.example/v1", "api_key": "user-key"}
        key_b = "phone-" + "2"*32

        # (a) Delete B (model points at deleted B or custom with B's key while C reuses B's port) + upgrade seed.
        for orphan_model in (
            {"provider": key_b, "base_url": "http://127.0.0.1:42681/v1", "api_key": "b"*64, "default": "b-secret"},
            {"provider": "custom", "base_url": "http://127.0.0.1:42681/v1", "api_key": "b"*64, "default": "b-secret"},
        ):
            with self.subTest(case="delete_b", model_provider=orphan_model["provider"]):
                with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                        patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
                    cfg = Path(folder) / "config.yaml"
                    ledger = Path(folder) / boot.OWNERSHIP_FILE
                    initial_cfg = {
                        "custom_providers": [
                            user_u,
                            {"name": "A", "provider_key": "phone-" + "1"*32, "base_url": "http://127.0.0.1:42680/v1",
                             "api_key": "a"*64, "model": "model-a", "api_mode": "chat_completions", "discover_models": True},
                            {"name": "B", "provider_key": key_b, "base_url": "http://127.0.0.1:42681/v1",
                             "api_key": "b"*64, "model": "model-b", "api_mode": "chat_completions", "discover_models": True},
                        ],
                        "platform_toolsets": {"cli": ["todo", "phone_documents"]},
                        "plugins": {"enabled": ["phone_documents", "hermes-mobile-app-connector"]},
                        "model": orphan_model,
                    }
                    raw_before = json.dumps(initial_cfg).encode("utf8")
                    pre_sha = hashlib.sha256(raw_before).hexdigest()
                    cfg.write_bytes(raw_before)
                    ledger.write_text(json.dumps({
                        "version": 1,
                        "providers": {
                            "phone-" + "1"*32: {"api_key": "a"*64, "base_url": "http://127.0.0.1:42680/v1"},
                            key_b: {"api_key": "b"*64, "base_url": "http://127.0.0.1:42681/v1"},
                        },
                    }), encoding="utf8")

                    with self._fail_replace_for("config.yaml"):
                        with self.assertRaises(OSError):
                            boot.configure({**a, "profiles": [a, c_reused], "apply_model": False})

                    self.assertEqual(cfg.read_bytes(), raw_before)
                    step_a = json.loads(ledger.read_text(encoding="utf8"))
                    self.assertNotIn("seeded_plugins", step_a)
                    self.assertEqual(step_a["pending_seeded"]["plugins"], ["phone_calendar", "phone_weekly_reminder"])
                    self.assertEqual(step_a["pending_seeded"]["pre_config_sha256"], pre_sha)
                    self.assertNotEqual(step_a["pending_seeded"]["target_config_sha256"], pre_sha)
                    self.assertEqual(step_a["retained_providers"], {
                        key_b: [{"api_key": "b"*64, "base_url": "http://127.0.0.1:42681/v1"}],
                    })

                    # Restart recovers: old B is gone, user U preserved, model falls back to A (not C), phone_calendar seeded.
                    boot.configure({**a, "profiles": [a, c_reused], "apply_model": False})
                    recovered = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                    self.assertEqual(recovered["custom_providers"][0], user_u)
                    self.assertEqual([p["provider_key"] for p in recovered["custom_providers"][1:]],
                                     ["phone-" + "1"*32, "phone-" + "3"*32])
                    self.assertEqual(recovered["model"]["default"], "model-a")
                    self.assertEqual(recovered["model"]["api_key"], "a"*64)
                    self.assertIn("phone_calendar", recovered["plugins"]["enabled"])
                    self.assertIn("phone_calendar", recovered["platform_toolsets"]["cli"])
                    final_ledger = json.loads(ledger.read_text(encoding="utf8"))
                    self.assertEqual(final_ledger["seeded_plugins"], ["phone_calendar", "phone_weekly_reminder"])
                    self.assertNotIn("retained_providers", final_ledger)
                    self.assertNotIn("pending_seeded", final_ledger)

        # (b) Reconfigure B crashes after Step A / before Step B.
        with self.subTest(case="reconfigure_b"):
            with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                    patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
                cfg = Path(folder) / "config.yaml"
                ledger = Path(folder) / boot.OWNERSHIP_FILE
                cfg.write_text(json.dumps({
                    "custom_providers": [
                        user_u,
                        {"name": "B", "provider_key": key_b, "base_url": "http://127.0.0.1:42681/v1",
                         "api_key": "b"*64, "model": "model-b", "api_mode": "chat_completions", "discover_models": True},
                    ],
                    "platform_toolsets": {"cli": ["todo", "phone_documents"]},
                    "plugins": {"enabled": ["phone_documents"]},
                    "model": {"provider": key_b, "base_url": "http://127.0.0.1:42681/v1",
                              "api_key": "b"*64, "default": "b-custom"},
                }), encoding="utf8")
                ledger.write_text(json.dumps({
                    "version": 1,
                    "providers": {key_b: {"api_key": "b"*64, "base_url": "http://127.0.0.1:42681/v1"}},
                }), encoding="utf8")
                with self._fail_replace_for("config.yaml"):
                    with self.assertRaises(OSError):
                        boot.configure({**a, "profiles": [a, b1], "apply_model": False})
                boot.configure({**a, "profiles": [a, b1], "apply_model": False})
                saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                self.assertEqual(saved["custom_providers"][0], user_u)
                self.assertEqual([p["provider_key"] for p in saved["custom_providers"][1:]],
                                 ["phone-" + "1"*32, key_b])
                self.assertEqual(saved["custom_providers"][2]["api_key"], "d"*64)
                self.assertEqual(saved["model"]["provider"], key_b)
                self.assertEqual(saved["model"]["api_key"], "d"*64)
                self.assertEqual(saved["model"]["base_url"], "http://127.0.0.1:42691/v1")
                self.assertEqual(saved["model"]["api_mode"], "anthropic_messages")
                self.assertIn("phone_calendar", saved["plugins"]["enabled"])
                final_ledger = json.loads(ledger.read_text(encoding="utf8"))
                self.assertNotIn("retained_providers", final_ledger)
                self.assertNotIn("pending_seeded", final_ledger)

        # (c) Ledgerless (allow_legacy) upgrade crashes after Step A / before Step B.
        with self.subTest(case="allow_legacy"):
            with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                    patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
                cfg = Path(folder) / "config.yaml"
                ledger = Path(folder) / boot.OWNERSHIP_FILE
                cfg.write_text(json.dumps({
                    "custom_providers": [
                        user_u,
                        {"name": "A", "provider_key": "phone-" + "1"*32, "base_url": "http://127.0.0.1:42680/v1",
                         "api_key": "a"*64, "model": "model-a", "api_mode": "chat_completions", "discover_models": True},
                        {"name": "B", "provider_key": key_b, "base_url": "http://127.0.0.1:42681/v1",
                         "api_key": "b"*64, "model": "model-b", "api_mode": "chat_completions", "discover_models": True},
                    ],
                    "platform_toolsets": {"cli": ["todo", "phone_documents"]},
                    "plugins": {"enabled": ["phone_documents"]},
                    "model": {"provider": key_b, "base_url": "http://127.0.0.1:42681/v1",
                              "api_key": "b"*64, "default": "b-legacy"},
                }), encoding="utf8")
                with self._fail_replace_for("config.yaml"):
                    with self.assertRaises(OSError):
                        boot.configure({**a, "profiles": [a], "apply_model": False})
                self.assertTrue(ledger.exists())
                step_a = json.loads(ledger.read_text(encoding="utf8"))
                self.assertEqual(step_a["retained_providers"], {
                    key_b: [{"api_key": "b"*64, "base_url": "http://127.0.0.1:42681/v1"}],
                })
                boot.configure({**a, "profiles": [a], "apply_model": False})
                saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                self.assertEqual(saved["custom_providers"][0], user_u)
                self.assertEqual([p["provider_key"] for p in saved["custom_providers"][1:]], ["phone-" + "1"*32])
                self.assertEqual(saved["model"]["default"], "model-a")
                self.assertIn("phone_calendar", saved["plugins"]["enabled"])
                self.assertNotIn("retained_providers", json.loads(ledger.read_text(encoding="utf8")))

        # (d) first_init crashes after Step A / before Step B.
        with self.subTest(case="first_init_crash_step_a"):
            with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                    patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
                cfg = Path(folder) / "config.yaml"
                ledger = Path(folder) / boot.OWNERSHIP_FILE
                with self._fail_replace_for("config.yaml"):
                    with self.assertRaises(OSError):
                        boot.configure({**a, "profiles": [a, b0]})
                self.assertFalse(cfg.exists())
                step_a = json.loads(ledger.read_text(encoding="utf8"))
                self.assertIsNone(step_a["pending_seeded"]["pre_config_sha256"])
                self.assertEqual(step_a["pending_seeded"]["plugins"], ["phone_calendar", "phone_weekly_reminder"])
                self.assertNotIn("seeded_plugins", step_a)
                boot.configure({**a, "profiles": [a, b0]})
                saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                self.assertIn("phone_calendar", saved["plugins"]["enabled"])
                final_ledger = json.loads(ledger.read_text(encoding="utf8"))
                self.assertEqual(final_ledger["seeded_plugins"], ["phone_calendar", "phone_weekly_reminder"])
                self.assertNotIn("pending_seeded", final_ledger)

    def test_crash_after_step_b_respects_manual_plugin_removal_and_finalizes_ledger(self):
        a = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="A")
        user_u = {"provider_key": "phone-" + "8"*32, "base_url": "https://user.example/v1", "api_key": "user-key"}
        key_b = "phone-" + "2"*32

        for mode in ("unchanged", "removed", "disabled", "first_init_removed", "manual_edit_other"):
            with self.subTest(mode=mode):
                with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                        patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
                    cfg = Path(folder) / "config.yaml"
                    ledger = Path(folder) / boot.OWNERSHIP_FILE
                    if mode != "first_init_removed":
                        cfg.write_text(json.dumps({
                            "custom_providers": [
                                user_u,
                                {"name": "B", "provider_key": key_b, "base_url": "http://127.0.0.1:42681/v1",
                                 "api_key": "b"*64, "model": "model-b", "api_mode": "chat_completions", "discover_models": True},
                            ],
                            "platform_toolsets": {"cli": ["todo", "phone_documents"]},
                            "plugins": {"enabled": ["phone_documents", "hermes-mobile-app-connector"]},
                        }), encoding="utf8")
                        ledger.write_text(json.dumps({
                            "version": 1,
                            "providers": {key_b: {"api_key": "b"*64, "base_url": "http://127.0.0.1:42681/v1"}},
                        }), encoding="utf8")

                    if mode == "manual_edit_other":
                        # Step B failed, then user manually edited config.yaml to a third hash H2.
                        with self._fail_replace_for("config.yaml"):
                            with self.assertRaises(OSError):
                                boot.configure({**a, "profiles": [a], "apply_model": False})
                        edited = json.loads(cfg.read_text(encoding="utf8"))
                        edited["agent"] = {"max_turns": 20}
                        cfg.write_text(json.dumps(edited), encoding="utf8")
                    else:
                        # Step B succeeded, Step C failed.
                        with self._fail_save_on_call(2):
                            with self.assertRaises(OSError):
                                boot.configure({**a, "profiles": [a], "apply_model": False})
                        step_a = json.loads(ledger.read_text(encoding="utf8"))
                        self.assertIn("pending_seeded", step_a)
                        self.assertEqual(
                            step_a["pending_seeded"]["target_config_sha256"],
                            hashlib.sha256(cfg.read_bytes()).hexdigest(),
                        )
                        if mode in ("removed", "first_init_removed"):
                            after_b = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                            after_b["plugins"]["enabled"].remove("phone_calendar")
                            after_b["platform_toolsets"]["cli"].remove("phone_calendar")
                            with cfg.open("w", encoding="utf8") as out:
                                boot.profile_yaml().dump(after_b, out)
                        elif mode == "disabled":
                            after_b = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                            after_b["plugins"]["enabled"].remove("phone_calendar")
                            after_b["plugins"]["disabled"] = ["phone_calendar"]
                            after_b["platform_toolsets"]["cli"].remove("phone_calendar")
                            with cfg.open("w", encoding="utf8") as out:
                                boot.profile_yaml().dump(after_b, out)

                    boot.configure({**a, "profiles": [a], "apply_model": False})
                    recovered = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                    if mode != "first_init_removed":
                        self.assertEqual(recovered["custom_providers"][0], user_u)
                        self.assertEqual([p["provider_key"] for p in recovered["custom_providers"][1:]],
                                         ["phone-" + "1"*32])
                    if mode == "unchanged":
                        self.assertEqual(recovered["plugins"]["enabled"].count("phone_calendar"), 1)
                        self.assertEqual(recovered["platform_toolsets"]["cli"].count("phone_calendar"), 1)
                    else:
                        self.assertNotIn("phone_calendar", recovered["plugins"]["enabled"])
                        self.assertNotIn("phone_calendar", recovered["platform_toolsets"]["cli"])
                        if mode == "disabled":
                            self.assertEqual(recovered["plugins"]["disabled"], ["phone_calendar"])
                    final_ledger = json.loads(ledger.read_text(encoding="utf8"))
                    self.assertEqual(final_ledger["seeded_plugins"], ["phone_calendar", "phone_weekly_reminder"])
                    self.assertNotIn("retained_providers", final_ledger)
                    self.assertNotIn("pending_seeded", final_ledger)

    def test_multi_crash_chain_retains_all_prior_app_keys_until_step_c_succeeds(self):
        a = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="A")
        b1 = dict(port=42682, grant="1"*64, model="model-b", id="2"*32, label="B")
        b2 = dict(port=42683, grant="2"*64, model="model-b", id="2"*32, label="B", api_mode="anthropic_messages")
        key_b = "phone-" + "2"*32
        user_same_pk = {"provider_key": key_b, "base_url": "https://user.example/v1", "api_key": "user-own-key"}

        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            ledger = Path(folder) / boot.OWNERSHIP_FILE
            cfg.write_text(json.dumps({
                "custom_providers": [
                    user_same_pk,
                    {"name": "A", "provider_key": "phone-" + "1"*32, "base_url": "http://127.0.0.1:42680/v1",
                     "api_key": "a"*64, "model": "model-a", "api_mode": "chat_completions", "discover_models": True},
                    {"name": "B", "provider_key": key_b, "base_url": "http://127.0.0.1:42681/v1",
                     "api_key": "0"*64, "model": "model-b", "api_mode": "chat_completions", "discover_models": True},
                ],
                "model": {"provider": key_b, "base_url": "http://127.0.0.1:42681/v1",
                          "api_key": "0"*64, "default": "b-old"},
            }), encoding="utf8")
            ledger.write_text(json.dumps({
                "version": 1,
                "providers": {
                    "phone-" + "1"*32: {"api_key": "a"*64, "base_url": "http://127.0.0.1:42680/v1"},
                    key_b: {"api_key": "0"*64, "base_url": "http://127.0.0.1:42681/v1"},
                },
            }), encoding="utf8")

            # Crash 1: B0 -> B1.
            with self._fail_replace_for("config.yaml"):
                with self.assertRaises(OSError):
                    boot.configure({**a, "profiles": [a, b1], "apply_model": False})
            snap1 = json.loads(ledger.read_text(encoding="utf8"))
            self.assertEqual(snap1["providers"][key_b]["api_key"], "1"*64)
            self.assertEqual([r["api_key"] for r in snap1["retained_providers"][key_b]], ["0"*64])

            # Crash 2: B1 -> B2 (both B0 and B1 must stay retained).
            with self._fail_replace_for("config.yaml"):
                with self.assertRaises(OSError):
                    boot.configure({**a, "profiles": [a, b2], "apply_model": False})
            snap2 = json.loads(ledger.read_text(encoding="utf8"))
            self.assertEqual(snap2["providers"][key_b]["api_key"], "2"*64)
            self.assertEqual([r["api_key"] for r in snap2["retained_providers"][key_b]], ["0"*64, "1"*64])

            # Crash 3: delete B (B0, B1, and B2 must all stay retained; user_same_pk never retained).
            with self._fail_replace_for("config.yaml"):
                with self.assertRaises(OSError):
                    boot.configure({**a, "profiles": [a], "apply_model": False})
            snap3 = json.loads(ledger.read_text(encoding="utf8"))
            self.assertNotIn(key_b, snap3["providers"])
            self.assertEqual([r["api_key"] for r in snap3["retained_providers"][key_b]], ["0"*64, "1"*64, "2"*64])

            # Recovery boot succeeds: old B0 deleted, user_same_pk preserved, model falls back to A, ledger finalized.
            boot.configure({**a, "profiles": [a], "apply_model": False})
            final_cfg = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(final_cfg["custom_providers"][0], user_same_pk)
            self.assertEqual([p["provider_key"] for p in final_cfg["custom_providers"][1:]], ["phone-" + "1"*32])
            self.assertEqual(final_cfg["model"]["default"], "model-a")
            self.assertEqual(final_cfg["model"]["api_key"], "a"*64)
            final_ledger = json.loads(ledger.read_text(encoding="utf8"))
            self.assertEqual(list(final_ledger["providers"].keys()), ["phone-" + "1"*32])
            self.assertNotIn("retained_providers", final_ledger)
            self.assertNotIn("pending_seeded", final_ledger)

        # Also verify model pointing at intermediate B1 updates cleanly when B2 succeeds.
        with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
            cfg = Path(folder) / "config.yaml"
            ledger = Path(folder) / boot.OWNERSHIP_FILE
            cfg.write_text(json.dumps({
                "custom_providers": [user_same_pk],
                "model": {"provider": key_b, "base_url": "http://127.0.0.1:42682/v1",
                          "api_key": "1"*64, "default": "b-mid"},
            }), encoding="utf8")
            ledger.write_text(json.dumps({
                "version": 1,
                "providers": {key_b: {"api_key": "2"*64, "base_url": "http://127.0.0.1:42683/v1"}},
                "retained_providers": {key_b: [
                    {"api_key": "0"*64, "base_url": "http://127.0.0.1:42681/v1"},
                    {"api_key": "1"*64, "base_url": "http://127.0.0.1:42682/v1"},
                ]},
            }), encoding="utf8")
            boot.configure({**a, "profiles": [a, b2], "apply_model": False})
            recovered = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
            self.assertEqual(recovered["model"]["provider"], key_b)
            self.assertEqual(recovered["model"]["api_key"], "2"*64)
            self.assertEqual(recovered["model"]["base_url"], "http://127.0.0.1:42683/v1")
            self.assertEqual(recovered["model"]["api_mode"], "anthropic_messages")
            self.assertEqual(recovered["custom_providers"][0], user_same_pk)

    def test_corrupt_pending_seeded_and_step_a_failure_fail_safe(self):
        a = dict(port=42680, grant="a"*64, model="model-a", id="1"*32, label="A")
        valid_hex = "a" * 64
        malformed_pending_values = (
            None,
            "bad",
            [],
            {},
            {"plugins": "phone_calendar", "pre_config_sha256": valid_hex, "target_config_sha256": valid_hex},
            {"plugins": [], "pre_config_sha256": valid_hex, "target_config_sha256": valid_hex},
            {"plugins": [123], "pre_config_sha256": valid_hex, "target_config_sha256": valid_hex},
            {"plugins": ["phone_calendar"], "target_config_sha256": valid_hex},
            {"plugins": ["phone_calendar"], "pre_config_sha256": "not-hex", "target_config_sha256": valid_hex},
            {"plugins": ["phone_calendar"], "pre_config_sha256": "A" * 64, "target_config_sha256": valid_hex},
            {"plugins": ["phone_calendar"], "pre_config_sha256": valid_hex},
            {"plugins": ["phone_calendar"], "pre_config_sha256": valid_hex, "target_config_sha256": None},
        )
        for bad_pending in malformed_pending_values:
            with self.subTest(pending_seeded=bad_pending):
                with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                        patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
                    cfg = Path(folder) / "config.yaml"
                    ledger = Path(folder) / boot.OWNERSHIP_FILE
                    cfg.write_text(json.dumps({
                        "platform_toolsets": {"cli": ["todo", "phone_documents"]},
                        "plugins": {"enabled": ["phone_documents", "hermes-mobile-app-connector"]},
                    }), encoding="utf8")
                    ledger.write_text(json.dumps({
                        "version": 1,
                        "providers": {"phone-" + "1"*32: {"api_key": "a"*64, "base_url": "http://127.0.0.1:42680/v1"}},
                        "pending_seeded": bad_pending,
                    }), encoding="utf8")
                    for _ in range(2):
                        boot.configure({**a, "profiles": [a], "apply_model": False})
                        saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                        self.assertNotIn("phone_calendar", saved["plugins"]["enabled"])
                        self.assertNotIn("phone_calendar", saved["platform_toolsets"]["cli"])
                        self.assertNotIn("phone_weekly_reminder", saved["plugins"]["enabled"])

        # Corrupt JSON ledger followed by Step B crash still suppresses phone_calendar on next boot.
        with self.subTest(case="corrupt_ledger_then_step_b_crash"):
            with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                    patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
                cfg = Path(folder) / "config.yaml"
                ledger = Path(folder) / boot.OWNERSHIP_FILE
                cfg.write_text(json.dumps({
                    "platform_toolsets": {"cli": ["todo", "phone_documents"]},
                    "plugins": {"enabled": ["phone_documents"]},
                }), encoding="utf8")
                ledger.write_text("{corrupt", encoding="utf8")
                with self._fail_replace_for("config.yaml"):
                    with self.assertRaises(OSError):
                        boot.configure({**a, "profiles": [a], "apply_model": False})
                step_a = json.loads(ledger.read_text(encoding="utf8"))
                self.assertEqual(step_a["seeded_plugins"], ["phone_calendar", "phone_weekly_reminder"])
                self.assertNotIn("pending_seeded", step_a)
                boot.configure({**a, "profiles": [a], "apply_model": False})
                saved = boot.profile_yaml().load(cfg.read_text(encoding="utf8"))
                self.assertNotIn("phone_calendar", saved["plugins"]["enabled"])

        # Failure in Step A leaves both OWNERSHIP_FILE and config.yaml untouched.
        with self.subTest(case="step_a_failure"):
            with tempfile.TemporaryDirectory() as folder, patch.object(boot, "HOME", Path(folder)), \
                    patch.object(boot.time, "tzset", create=True), patch.dict(os.environ):
                cfg = Path(folder) / "config.yaml"
                ledger = Path(folder) / boot.OWNERSHIP_FILE
                raw_cfg = json.dumps({"plugins": {"enabled": ["phone_documents"]}}).encode("utf8")
                raw_ledger = json.dumps({"version": 1, "providers": {}}).encode("utf8")
                cfg.write_bytes(raw_cfg)
                ledger.write_bytes(raw_ledger)
                with self._fail_replace_for(boot.OWNERSHIP_FILE):
                    with self.assertRaises(OSError):
                        boot.configure({**a, "profiles": [a], "apply_model": False})
                self.assertEqual(cfg.read_bytes(), raw_cfg)
                self.assertEqual(ledger.read_bytes(), raw_ledger)

    def test_atomic_write_bytes_fsyncs_cleans_partial_and_enforces_posix_guards(self):
        with tempfile.TemporaryDirectory() as folder:
            target = Path(folder) / "config.yaml"
            partial = target.with_suffix(".partial")

            # Real filesystem write calls os.fsync before replacing target.
            real_fsync = os.fsync
            fsynced = []
            with patch.object(boot.os, "fsync", side_effect=lambda fd: (fsynced.append(fd), real_fsync(fd))):
                boot._atomic_write_bytes(target, b"ok: true\n")
            self.assertEqual(len(fsynced), 1 if os.name == "nt" else 2)
            self.assertEqual(target.read_bytes(), b"ok: true\n")
            self.assertFalse(partial.exists())

            # Write/fsync failure removes the .partial file and preserves the original target.
            with patch.object(boot.os, "fsync", side_effect=OSError("disk full")):
                with self.assertRaises(OSError):
                    boot._atomic_write_bytes(target, b"bad: true\n")
            self.assertEqual(target.read_bytes(), b"ok: true\n")
            self.assertFalse(partial.exists())

            # Simulated POSIX call sequence verifies O_NOFOLLOW, 0o600 mode/fchmod, file fsync, replace, dir fsync.
            events = []
            stream = Mock()
            stream.fileno.return_value = 11
            stream.__enter__ = Mock(return_value=stream)
            stream.__exit__ = Mock(return_value=False)
            stream.write.side_effect = lambda data: events.append(("write", data))
            stream.flush.side_effect = lambda: events.append(("flush",))

            def fake_open(path, flags, mode=None):
                events.append(("open", path, flags, mode))
                return 11 if path == partial else 22

            with patch.object(boot.os, "name", "posix"), \
                    patch.object(boot.os, "O_NOFOLLOW", 0x20000, create=True), \
                    patch.object(boot.os, "O_DIRECTORY", 0x10000, create=True), \
                    patch.object(boot.os, "open", side_effect=fake_open), \
                    patch.object(boot.os, "fchmod", side_effect=lambda fd, mode: events.append(("fchmod", fd, mode)), create=True), \
                    patch.object(boot.os, "fdopen", side_effect=lambda fd, mode: (events.append(("fdopen", fd, mode)), stream)[1]), \
                    patch.object(boot.os, "fsync", side_effect=lambda fd: events.append(("fsync", fd))), \
                    patch.object(boot.os, "close", side_effect=lambda fd: events.append(("close", fd))), \
                    patch.object(Path, "replace", side_effect=lambda dst: events.append(("replace", dst))):
                boot._atomic_write_bytes(target, b"secret: 1\n")

            self.assertEqual(events[0][0:2], ("open", partial))
            self.assertTrue(events[0][2] & 0x20000)
            self.assertEqual(events[0][3], 0o600)
            self.assertEqual(events[1:], [
                ("fchmod", 11, 0o600),
                ("fdopen", 11, "wb"),
                ("write", b"secret: 1\n"),
                ("flush",),
                ("fsync", 11),
                ("replace", target),
                ("open", target.parent, os.O_RDONLY | 0x10000, None),
                ("fsync", 22),
                ("close", 22),
            ])

            # Pre-existing .partial is not unlinked if os.open itself fails (e.g. O_NOFOLLOW ELOOP).
            partial.write_bytes(b"preexisting")
            with patch.object(boot.os, "name", "posix"), \
                    patch.object(boot.os, "open", side_effect=OSError("symlink")):
                with self.assertRaises(OSError):
                    boot._atomic_write_bytes(target, b"secret: 2\n")
            self.assertTrue(partial.exists())
            partial.unlink()


if __name__ == "__main__":
    unittest.main()
