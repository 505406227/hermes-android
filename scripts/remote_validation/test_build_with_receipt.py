#!/usr/bin/env python3
"""Unit tests for scripts/remote_validation/build_with_receipt.py."""

from __future__ import annotations

import importlib.util
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "remote_validation" / "build_with_receipt.py"


def _load_module():
    spec = importlib.util.spec_from_file_location("build_with_receipt", SCRIPT)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def _init_repo(repo: Path) -> str:
    subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
    subprocess.run(["git", "config", "user.email", "t@example.invalid"], cwd=repo, check=True)
    subprocess.run(["git", "config", "user.name", "Test"], cwd=repo, check=True)
    src_dir = repo / "app/src/main/java"
    src_dir.mkdir(parents=True, exist_ok=True)
    (src_dir / "A.kt").write_text("class A\n", encoding="utf-8")
    subprocess.run(["git", "add", "."], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-q", "-m", "init"], cwd=repo, check=True)
    return subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()


class BuildWithReceiptTest(unittest.TestCase):
    def test_clear_leaf_outputs_removes_only_target_artifacts(self) -> None:
        mod = _load_module()
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            junit_dir = base / "junit"
            junit_dir.mkdir()
            xml_file = junit_dir / "TEST-Sample.xml"
            keep_file = junit_dir / "keep.bin"
            lint_xml = base / "lint-results-debug.xml"
            app_apk = base / "app-debug.apk"
            test_apk = base / "app-debug-androidTest.apk"
            for f in (xml_file, keep_file, lint_xml, app_apk, test_apk):
                f.write_text("x", encoding="utf-8")
            pkg_inc = base / "app/build/intermediates/incremental/packageDebug"
            pkg_test_inc = base / "app/build/intermediates/incremental/packageDebugAndroidTest"
            pkg_inc.mkdir(parents=True)
            pkg_test_inc.mkdir(parents=True)
            (pkg_inc / "state").write_text("s", encoding="utf-8")
            (pkg_test_inc / "state").write_text("s", encoding="utf-8")

            mod._clear_leaf_outputs(junit_dir, lint_xml, app_apk, test_apk, repo=base)

            self.assertFalse(xml_file.exists())
            self.assertFalse(lint_xml.exists())
            self.assertFalse(app_apk.exists())
            self.assertFalse(test_apk.exists())
            self.assertFalse(pkg_inc.exists())
            self.assertFalse(pkg_test_inc.exists())
            self.assertTrue(keep_file.exists())

    def test_verify_apk_zip_integrity(self) -> None:
        mod = _load_module()
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            partial = base / "partial.apk"
            with zipfile.ZipFile(partial, "w") as zf:
                zf.writestr("classes5.dex", b"dex")
            with self.assertRaisesRegex(ValueError, "AndroidManifest.xml"):
                mod._verify_apk_zip_integrity(partial)

            no_dex = base / "nodex.apk"
            with zipfile.ZipFile(no_dex, "w") as zf:
                zf.writestr("AndroidManifest.xml", b"xml")
            with self.assertRaisesRegex(ValueError, "classes.dex"):
                mod._verify_apk_zip_integrity(no_dex)

            complete = base / "complete.apk"
            with zipfile.ZipFile(complete, "w") as zf:
                zf.writestr("AndroidManifest.xml", b"xml")
                zf.writestr("classes.dex", b"dex")
            mod._verify_apk_zip_integrity(complete)

            truncated = base / "truncated.apk"
            truncated.write_bytes(complete.read_bytes()[:20])
            with self.assertRaisesRegex(ValueError, "Corrupt or unreadable APK"):
                mod._verify_apk_zip_integrity(truncated)

    def test_publish_verified_receipt_stages_and_cleans_on_corrupt_apk(self) -> None:
        mod = _load_module()
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            complete = base / "complete.apk"
            with zipfile.ZipFile(complete, "w") as zf:
                zf.writestr("AndroidManifest.xml", b"xml")
                zf.writestr("classes.dex", b"dex")
            corrupt = base / "corrupt.apk"
            corrupt.write_bytes(b"PK\x03\x04truncated")
            staged = base / ".receipt.json.tmp"
            target = base / "receipt.json"

            staged.write_text('{"schema":"bad"}', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "Corrupt or unreadable APK"):
                mod._publish_verified_receipt(staged, target, corrupt, complete)
            self.assertFalse(staged.exists())
            self.assertFalse(target.exists())

            target.write_text('{"schema":"prior-good"}', encoding="utf-8")
            staged.write_text('{"schema":"bad"}', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "Corrupt or unreadable APK"):
                mod._publish_verified_receipt(staged, target, complete, corrupt)
            self.assertFalse(staged.exists())
            self.assertEqual('{"schema":"prior-good"}', target.read_text(encoding="utf-8"))

            staged.write_text('{"schema":"new-good"}', encoding="utf-8")
            mod._publish_verified_receipt(staged, target, complete, complete)
            self.assertFalse(staged.exists())
            self.assertEqual('{"schema":"new-good"}', target.read_text(encoding="utf-8"))

    def test_dry_run_prints_collect_build_receipt_and_test_rerun(self) -> None:
        proc = subprocess.run(
            [sys.executable, str(SCRIPT), "--repo", str(ROOT), "--python", sys.executable, "--dry-run"],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        out = proc.stdout
        self.assertIn("HEAD=", out)
        self.assertIn("SOURCE_DIGEST=", out)
        self.assertIn("RECEIPT_PATH=", out)
        self.assertIn("collect-build-receipt", out)
        self.assertIn("--exec", out)
        self.assertIn(":app:lintReportDebug --rerun", out)
        self.assertIn(":app:packageDebug --rerun", out)
        self.assertIn(":app:packageDebugAndroidTest --rerun", out)
        self.assertIn(":app:testDebugUnitTest --rerun", out)

    def test_main_rejects_dirty_repo_without_clearing_outputs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            _init_repo(repo)
            tracked = repo / "app/src/main/java/A.kt"
            tracked.write_text("class A {}\n", encoding="utf-8")
            sentinel_apk = repo / "app/build/outputs/apk/debug/app-debug.apk"
            sentinel_apk.parent.mkdir(parents=True, exist_ok=True)
            sentinel_apk.write_text("apk", encoding="utf-8")

            proc = subprocess.run(
                [sys.executable, str(SCRIPT), "--repo", str(repo), "--python", sys.executable],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(0, proc.returncode)
            self.assertIn(
                "Refusing to emit build receipt while tracked repository files are dirty",
                proc.stderr,
            )
            self.assertTrue(sentinel_apk.exists())

    def test_main_rejects_untracked_unit_test_and_main_source_without_clearing(self) -> None:
        mod = _load_module()
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            sha = _init_repo(repo)
            sentinel_apk = repo / "app/build/outputs/apk/debug/app-debug.apk"
            sentinel_apk.parent.mkdir(parents=True, exist_ok=True)
            sentinel_apk.write_text("apk", encoding="utf-8")

            # Untracked unit test file must fail _git_head_and_clean / main().
            extra_test = repo / "app/src/test/java/ExtraTest.kt"
            extra_test.parent.mkdir(parents=True, exist_ok=True)
            extra_test.write_text("class ExtraTest\n", encoding="utf-8")
            proc = subprocess.run(
                [sys.executable, str(SCRIPT), "--repo", str(repo), "--python", sys.executable],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(0, proc.returncode)
            self.assertIn("untracked build input files exist", proc.stderr)
            self.assertTrue(sentinel_apk.exists())
            extra_test.unlink()

            # Untracked production source must fail both _compute_source_digest and main().
            untracked_src = repo / "app/src/main/java/Untracked.kt"
            untracked_src.write_text("class Untracked\n", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "untracked source"):
                mod._compute_source_digest(repo, sha)
            proc2 = subprocess.run(
                [sys.executable, str(SCRIPT), "--repo", str(repo), "--python", sys.executable],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(0, proc2.returncode)
            self.assertIn("untracked build input files exist", proc2.stderr)
            self.assertTrue(sentinel_apk.exists())

    def test_rejects_non_debug_variant(self) -> None:
        proc = subprocess.run(
            [
                sys.executable,
                str(SCRIPT),
                "--repo",
                str(ROOT),
                "--python",
                sys.executable,
                "--variant",
                "release",
                "--dry-run",
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertNotEqual(0, proc.returncode)


if __name__ == "__main__":
    unittest.main()
