"""The phone receives a challenge and model IDs, never the credential exchange."""
import sys
import threading
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import phone_accounts as accounts


class DeviceAccounts(unittest.TestCase):
    def setUp(self):
        async def start(provider):
            self.session.update(provider=provider, profile=None, status=self.status, model="B")
            self.sessions["session"] = self.session
            return dict(session_id="session", expires_in=600, user_code="USER-CODE", device_code="internal",
                        verification_url="https://portal.nousresearch.com/device", refresh_token="private")

        self.sessions = {}
        self.session = {}
        self.status = "approved"
        self.shown = []
        oauth = SimpleNamespace(_start_device_code_flow=start, _oauth_sessions=self.sessions,
                                _oauth_sessions_lock=threading.Lock(), _drop_oauth_session=self.sessions.pop)
        self.removed = []
        self.models = SimpleNamespace(curated_models_for_provider=lambda provider: [
            ("A", "ignored"), ("B", "ignored"), ("A", "repeat"), ("not valid", "")],
            pick_silent_default_model=lambda ids, provider: ids[0] if ids else "",
            static_catalog=lambda provider: ["default"])
        modules = {
            "hermes_cli.web_routers": SimpleNamespace(oauth=oauth),
            "hermes_cli.models": self.models,
            "hermes_cli.auth": SimpleNamespace(clear_provider_auth=self.removed.append),
        }
        self.enterContext(patch.dict(sys.modules, modules))

    def request(self, action="login", provider="nous", cancel=False):
        return accounts.execute(dict(provider=provider, action=action), self.shown.append, lambda: cancel)

    def test_each_approved_account_returns_only_model_ids_and_selected_model(self):
        self.assertEqual(accounts.PROVIDERS, {"openai-codex", "nous", "minimax-oauth", "xai-oauth"})
        for provider in accounts.PROVIDERS:
            self.assertEqual(self.request(provider=provider), dict(status="approved", model="B", models=["A", "B"]))
            self.assertEqual(self.shown[-1], dict(status="code", code="USER-CODE", expires=600,
                                                  link="https://portal.nousresearch.com/device"))
            self.assertFalse(self.sessions)

    def test_cancel_and_failure_do_not_create_profiles(self):
        self.status = "pending"
        self.assertEqual(self.request(cancel=True), {"status": "cancelled"})
        self.assertTrue(self.session["cancelled"])
        for state in ("expired", "denied", "error", "cancelled"):
            self.status = state
            self.assertEqual(self.request(), {"status": state})
            self.assertFalse(self.sessions)
        self.assertFalse(self.removed)

    def test_nous_expiry_requires_the_structured_timeout_reason(self):
        self.status = "error"
        self.session["reason"] = "timeout"
        self.assertEqual(self.request(), {"status": "expired"})
        for provider in accounts.PROVIDERS - {"nous"}:
            with self.subTest(provider=provider):
                self.assertEqual(self.request(provider=provider), {"status": "error"})

        self.session["error_message"] = "expired_token access_denied timeout"
        self.session["reason"] = "failed"
        self.assertEqual(self.request(), {"status": "error"})
        self.session.pop("reason")
        self.assertEqual(self.request(), {"status": "error"})
        self.session["reason"] = "timeout"
        self.status = "denied"
        self.assertEqual(self.request(), {"status": "denied"})
        self.assertFalse(self.sessions)

    def test_refresh_falls_back_to_the_native_provider_catalog(self):
        self.models.curated_models_for_provider = lambda p: (_ for _ in ()).throw(OSError())
        self.assertEqual(self.request("models"), dict(status="models", model="default", models=["default"]))
        self.assertFalse(self.shown)

    def test_only_named_provider_can_be_removed(self):
        for invalid in ("", "custom", "qwen-oauth", "https://example.org"):
            with self.assertRaises(ValueError):
                self.request("forget", invalid)
        with self.assertRaises(ValueError):
            self.request("shell")
        self.assertEqual(self.request("forget", "openai-codex"), {"status": "removed"})
        self.assertEqual(self.removed, ["openai-codex"])


if __name__ == "__main__":
    unittest.main()
