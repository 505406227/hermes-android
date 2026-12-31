"""Release staging checks with synthetic sources, APK metadata and certificates."""

import hashlib
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / "scripts"))
import release_assets as release
from release_assets import source_archive


class SourceArchiveTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.cache = self.root / "cache"
        self.archive = self.root / "sources.zip"
        self.previous = self.root / "previous.zip"
        self.local = self.root / "script.py"
        self.local.write_bytes(b"current script")
        self.name = "public/archive.tar.gz"
        self.data = b"public component"
        spec = {"length": len(self.data), "sha256": hashlib.sha256(self.data).hexdigest()}
        lock = self.root / "sources.json"
        lock.write_text(json.dumps({self.name: spec}))
        self.enterContext(patch.object(source_archive, "SOURCES", lock))
        self.enterContext(patch.object(source_archive, "local_sources", return_value=[("script.py", self.local)]))
        self.enterContext(patch("urllib.request.urlopen", side_effect=AssertionError("network request")))

    def packed(self, previous):
        with zipfile.ZipFile(self.previous, "w") as z:
            z.writestr(self.name, previous)
            z.writestr("script.py", b"retired script")
            z.writestr("../outside", b"do not extract")
        source_archive.package(self.cache, self.archive, offline=True, previous=self.previous)

    def test_reuse_verifies_components_only_and_is_reproducible(self):
        self.packed(self.data)
        source_archive.verify(self.archive)
        self.assertFalse(self.cache.exists())
        with zipfile.ZipFile(self.archive) as z:
            self.assertEqual(z.namelist(), [self.name, "script.py"])
            self.assertEqual(z.read("script.py"), b"current script")
        again = self.root / "again.zip"
        source_archive.package(self.cache, again, offline=True, previous=self.previous)
        self.assertEqual(self.archive.read_bytes(), again.read_bytes())
        with self.assertRaises(FileExistsError):
            source_archive.package(self.cache, again, offline=True)

    def test_bad_prior_digest_and_missing_offline_input_fail(self):
        with self.assertRaisesRegex(ValueError, "digest mismatch"):
            self.packed(b"changed bytes")
        with self.assertRaises(FileNotFoundError):
            source_archive.package(self.cache, self.root / "missing.zip", offline=True)

    def test_rejects_stale_sources_and_extra_files(self):
        self.packed(self.data)
        self.local.write_bytes(b"new script")
        with self.assertRaisesRegex(ValueError, "stale local source"):
            source_archive.verify(self.archive)
        with zipfile.ZipFile(self.archive, "a") as z:
            z.writestr("other", b"unexpected")
        with self.assertRaisesRegex(ValueError, "unexpected"):
            source_archive.verify(self.archive)


class ReleaseIdentityTest(unittest.TestCase):
    def test_release_requests_the_full_isolated_guest_check_without_a_temporary_copy(self):
        apk = io.BytesIO()
        with zipfile.ZipFile(apk, "w") as z:
            z.writestr("META-INF/version-control-info.textproto", b"metadata")
        with patch.object(release.subprocess, "check_output", return_value=""), \
                patch.object(release, "verify_identity") as identity, \
                patch.object(release.subprocess, "run") as run, \
                patch.object(tempfile, "TemporaryDirectory", side_effect=AssertionError("temporary copy")):
            release.verify_apk(apk, {}, Path("tools"), "revision")
        identity.assert_called_once_with({}, "", "", "metadata", "revision")
        run.assert_called_once_with(
            [sys.executable, "-I", "-B", release.RUNTIME / "verify_abi.py", apk, "--check-payload"], check=True,
        )

    def test_match_current_package_sdk_abi_signer_and_commit(self):
        cfg = release.release_config()
        revision = "a" * 40
        badging = (
            "package: name='{applicationId}' versionCode='{versionCode}' versionName='{versionName}'\n"
            "minSdkVersion:'{minSdk}'\ntargetSdkVersion:'{targetSdk}'\nnative-code: 'arm64-v8a'\n"
        ).format(**cfg)
        signing = "Number of signers: 1\nV2 Signer: certificate SHA-256 digest: {certificate}\n".format(**cfg)
        vcs = f'revision: "{revision}"\n'
        release.verify_identity(cfg, badging, signing, vcs, revision)
        for badge, sig, head in (
            (badging.replace(cfg["applicationId"], cfg["applicationId"] + ".debug"), signing, revision),
            (badging + "application-debuggable\n", signing, revision),
            (badging.replace("versionCode='", "versionCode='0"), signing, revision),
            (badging.replace("targetSdkVersion:", "other:"), signing, revision),
            (badging.replace("arm64-v8a", "x86_64"), signing, revision),
            (badging, signing.replace(cfg["certificate"], "0" * 64), revision),
            (badging, signing.replace("signers: 1", "signers: 2"), revision),
            (badging, signing, "b" * 40),
        ):
            with self.subTest(badge=badge, sig=sig, head=head), self.assertRaises(ValueError):
                release.verify_identity(cfg, badge, sig, vcs, head)

    def test_fails_before_verifying_a_changed_apk_or_extra_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            stage = Path(tmp)
            apk = stage / "test-arm64.apk"
            archive = stage / "test-sources.zip"
            apk.write_bytes(b"apk")
            archive.write_bytes(b"sources")
            (stage / "SHA256SUMS.txt").write_bytes(release.checksums(apk, archive))
            apk.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "checksums"):
                release.verify(stage, "test", {}, None, "unused")
            (stage / "extra").write_text("unexpected")
            with self.assertRaisesRegex(ValueError, "exactly"):
                release.verify(stage, "test", {}, None, "unused")
