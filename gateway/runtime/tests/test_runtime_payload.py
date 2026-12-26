import io
import json
import sys
import tarfile
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from runtime_payload import REV, STAMP, VERSION, mobile_files, verify


class RuntimePayloadTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.archive = Path(directory.name) / "runtime.tar.gz"
        self.stamp = dict(commit=REV, baseVersion=VERSION, displayVersion=VERSION, dirty=False,
                          updateMechanism="external")
        self.files = [
            (STAMP, json.dumps(self.stamp).encode()),
            ("app/hermes_cli/main.py", b"# cli"),
            ("app/hermes_sdk/__init__.py", b"# sdk"),
            ("app/hermes_secret_port/__init__.py", b"# package"),
            *((name, source.read_bytes()) for name, source, _ in mobile_files()),
        ]

    def pack(self, rows):
        with tarfile.open(self.archive, "w:gz") as runtime:
            for name, data in rows:
                entry = tarfile.TarInfo("./" + name)
                entry.size = len(data)
                runtime.addfile(entry, io.BytesIO(data))

    def test_accepts_current_payload_across_checkout_line_endings(self):
        self.pack([(name, data.replace(b"\r\n", b"\n").replace(b"\n", b"\r\n")) for name, data in self.files])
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

    def test_requires_upstream_modules_and_one_install_stamp(self):
        for i in range(4):
            self.pack(self.files[:i] + self.files[i + 1:])
            with self.assertRaisesRegex(ValueError, "Missing"):
                verify(self.archive)
        self.pack(self.files + [self.files[0]])
        with self.assertRaisesRegex(ValueError, "Unexpected"):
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
