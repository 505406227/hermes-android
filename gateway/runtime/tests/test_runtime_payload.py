import hashlib
import io
import json
import sys
import tarfile
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import runtime_payload
import verify_abi
from runtime_payload import (
    CONNECTOR_DASHBOARD_API,
    CONNECTOR_DASHBOARD_MANIFEST,
    CONNECTOR_INIT,
    CONNECTOR_LICENSE,
    CONNECTOR_MANIFEST,
    CONNECTOR_NAME,
    CONNECTOR_PRIVACY,
    CONNECTOR_VERSION,
    REV,
    STAMP,
    VERSION,
    mobile_files,
    verify,
)


class RuntimePayloadTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.archive = Path(directory.name) / "runtime.tar.gz"
        self.stamp = dict(commit=REV, baseVersion=VERSION, displayVersion=VERSION, dirty=False,
                          updateMechanism="external")
        self.connector_manifest = b"name: hermes-mobile-app-connector\nkind: platform\nversion: \"2.0.4\"\n"
        self.connector_privacy = b"# synthetic privacy\n"
        self.connector_dashboard_manifest = json.dumps({
            "name": CONNECTOR_NAME,
            "version": CONNECTOR_VERSION,
            "api": "plugin_api.py",
        }).encode("utf-8")
        self.connector_dashboard_api = b"# dashboard api\n"
        self.files = [
            (STAMP, json.dumps(self.stamp).encode()),
            ("app/hermes_cli/main.py", b"# cli"),
            ("app/hermes_sdk/__init__.py", b"# sdk"),
            ("app/hermes_secret_port/__init__.py", b"# package"),
            ("deps/anthropic/__init__.py", b"# anthropic"),
            ("deps/docstring_parser/__init__.py", b"# docstring_parser"),
            (CONNECTOR_MANIFEST, self.connector_manifest),
            (CONNECTOR_INIT, b"# connector"),
            (CONNECTOR_PRIVACY, self.connector_privacy),
            (CONNECTOR_DASHBOARD_MANIFEST, self.connector_dashboard_manifest),
            (CONNECTOR_DASHBOARD_API, self.connector_dashboard_api),
            (CONNECTOR_LICENSE, b"MIT License\n"),
            *((name, source.read_bytes()) for name, source, _ in mobile_files()),
        ]
        self.enterContext(
            patch.object(runtime_payload, "CONNECTOR_MANIFEST_SHA256",
                         hashlib.sha256(self.connector_manifest).hexdigest())
        )
        self.enterContext(
            patch.object(runtime_payload, "CONNECTOR_PRIVACY_SHA256",
                         hashlib.sha256(self.connector_privacy).hexdigest())
        )
        self.enterContext(
            patch.object(runtime_payload, "CONNECTOR_DASHBOARD_MANIFEST_SHA256",
                         hashlib.sha256(self.connector_dashboard_manifest).hexdigest())
        )
        self.enterContext(
            patch.object(runtime_payload, "CONNECTOR_DASHBOARD_API_SHA256",
                         hashlib.sha256(self.connector_dashboard_api).hexdigest())
        )

    def pack(self, rows):
        with tarfile.open(self.archive, "w:gz") as runtime:
            for name, data in rows:
                entry = tarfile.TarInfo("./" + name)
                entry.size = len(data)
                runtime.addfile(entry, io.BytesIO(data))

    def scan_guest(self, files, *, check_payload=True):
        archive = io.BytesIO()
        with tarfile.open(fileobj=archive, mode="w:gz") as runtime:
            for name, data in [*files, ("app/LICENSE", b"MIT"), ("deps/_quickjs.abi3.so", b"stub"),
                               ("usr/local/bin/python3.14", b"stub")]:
                entry = tarfile.TarInfo(name)
                entry.size = len(data)
                if name == "runtime/boot.py":
                    entry.mode = 0o755
                runtime.addfile(entry, io.BytesIO(data))
        archive.seek(0)
        with tarfile.open(fileobj=archive, mode="r|gz", stream=True) as runtime:
            verify_abi.scan_tar(runtime, [], check_payload=check_payload)

    def test_release_checks_executable_mobile_files_and_metadata_in_one_stream(self):
        with patch.object(verify_abi, "examine") as examine:
            self.scan_guest(self.files)
        boot = dict(self.files)["runtime/boot.py"]
        examine.assert_any_call("", "runtime/boot.py", boot[:65536], [])
        stale = [(k, b"old" if k == "runtime/boot.py" else v) for k, v in self.files]
        self.scan_guest(stale, check_payload=False)
        with self.assertRaisesRegex(ValueError, "Stale mobile gateway file: runtime/boot.py"):
            self.scan_guest(stale)

    def test_release_keeps_stricter_payload_limits_and_abi_requirements(self):
        stamp = json.dumps(self.stamp).encode().ljust(16385)
        oversized = [(STAMP, stamp), *self.files[1:]]
        self.scan_guest(oversized, check_payload=False)
        for files, error in (
            (oversized, "Oversized install stamp"),
            (self.files[:-1], "Missing mobile gateway files"),
            ([*self.files, ("./runtime/boot.py", b"duplicate")], "Unexpected mobile gateway entry"),
            ([*self.files, self.files[-1]], "invalid guest entry"),
            ([(k, b"" if k == CONNECTOR_LICENSE else v) for k, v in self.files], "Unexpected upstream entry"),
            ([(k, b"bad" if k == CONNECTOR_MANIFEST else v) for k, v in self.files], "Expected .* manifest"),
            ([(k, v) for k, v in self.files if k != CONNECTOR_LICENSE], "missing guest files"),
        ):
            with self.subTest(error=error), self.assertRaisesRegex(ValueError, error):
                self.scan_guest(files)

    def test_accepts_current_payload_across_checkout_line_endings(self):
        pinned = {CONNECTOR_MANIFEST, CONNECTOR_PRIVACY, CONNECTOR_DASHBOARD_MANIFEST, CONNECTOR_DASHBOARD_API}
        self.pack([
            (name, data if name in pinned else data.replace(b"\r\n", b"\n").replace(b"\n", b"\r\n"))
            for name, data in self.files
        ])
        verify(self.archive)

    def test_rejects_stale_boot_even_when_the_upstream_version_matches(self):
        self.pack([(name, b"# stale" if name == "runtime/boot.py" else data) for name, data in self.files])
        with self.assertRaisesRegex(ValueError, "Stale.*boot.py"):
            verify(self.archive)

    def test_rejects_wrong_commit_version_or_updater_with_fresh_mobile_files(self):
        for key, value in (("commit", "0" * 40), ("baseVersion", "1.0.8"),
                           ("displayVersion", "1.0.8"), ("updateMechanism", "git"), ("dirty", True), ("dirty", 0)):
            with self.subTest(key=key):
                self.pack([(STAMP, json.dumps({**self.stamp, key: value}).encode()), *self.files[1:]])
                with self.assertRaisesRegex(ValueError, "Expected Hermes"):
                    verify(self.archive)

    def test_requires_upstream_modules_anthropic_connector_and_one_install_stamp(self):
        for i in range(12):
            with self.subTest(missing=self.files[i][0]):
                self.pack(self.files[:i] + self.files[i + 1:])
                with self.assertRaisesRegex(ValueError, "Missing"):
                    verify(self.archive)
        self.pack(self.files + [self.files[0]])
        with self.assertRaisesRegex(ValueError, "Unexpected"):
            verify(self.archive)

    def test_rejects_tampered_connector_files(self):
        for target, pattern in (
            (CONNECTOR_MANIFEST, "Expected hermes-mobile-app-connector.*manifest"),
            (CONNECTOR_PRIVACY, "Expected hermes-mobile-app-connector.*privacy"),
            (CONNECTOR_DASHBOARD_MANIFEST, "Expected hermes-mobile-app-connector.*dashboard manifest"),
            (CONNECTOR_DASHBOARD_API, "Expected hermes-mobile-app-connector.*dashboard API"),
        ):
            with self.subTest(target=target):
                self.pack([
                    (name, b"tampered" if name == target else data)
                    for name, data in self.files
                ])
                with self.assertRaisesRegex(ValueError, pattern):
                    verify(self.archive)

    def test_android_release_tracks_embedded_version(self):
        gradle = Path(__file__).resolve().parents[3] / "app/build.gradle.kts"
        self.assertIn(f'versionName = "{VERSION}"', gradle.read_text(encoding="utf8"))

    def test_rejects_missing_or_duplicate_plugin_files(self):
        self.pack(self.files[:-1])
        with self.assertRaisesRegex(ValueError, "Missing"):
            verify(self.archive)
        self.pack(self.files + [self.files[-1]])
        with self.assertRaisesRegex(ValueError, "Unexpected"):
            verify(self.archive)

    def test_mobile_files_and_source_archive_include_phone_calendar(self):
        import source_archive

        expected_plugin = {"__init__.py", "plugin.yaml", "events.py"}
        runtime_paths = {path for path, _, _ in mobile_files()}
        archive_paths = {path for path, _ in source_archive.local_sources()}
        for name in expected_plugin:
            self.assertIn(f"app/plugins/phone_calendar/{name}", runtime_paths)
            self.assertIn(f"gateway/runtime/phone_calendar/{name}", archive_paths)

    def test_weekly_reminder_bundled_and_prebuilt_inputs_verified(self):
        import source_archive

        gradle = (Path(__file__).resolve().parents[3] / "app/build.gradle.kts").read_text(encoding="utf8")
        self.assertIn('"phone_weekly_reminder/*.py"', gradle)
        self.assertIn('"phone_weekly_reminder/plugin.yaml"', gradle)
        sources = dict(source_archive.local_sources())
        files = dict(self.files)
        for name in ("__init__.py", "plugin.yaml"):
            with self.subTest(name=name):
                target = f"app/plugins/phone_weekly_reminder/{name}"
                source = sources[f"gateway/runtime/phone_weekly_reminder/{name}"]
                self.assertEqual(files[target], source.read_bytes())
                self.pack([(key, value) for key, value in self.files if key != target])
                with self.assertRaisesRegex(ValueError, "Missing"):
                    verify(self.archive)
                stale = [(key, b"obsolete" if key == target else value) for key, value in self.files]
                self.pack(stale)
                with self.assertRaisesRegex(ValueError, "Stale mobile gateway file"):
                    verify(self.archive)
                with self.assertRaisesRegex(ValueError, "Stale mobile gateway file"):
                    self.scan_guest(stale)
