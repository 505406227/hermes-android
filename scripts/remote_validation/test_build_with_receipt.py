#!/usr/bin/env python3
"""Unit tests for scripts/remote_validation/build_with_receipt.py."""

from __future__ import annotations

import importlib.util
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "remote_validation" / "build_with_receipt.py"


def _load_module():
    spec = importlib.util.spec_from_file_location("build_with_receipt", SCRIPT)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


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

            mod._clear_leaf_outputs(junit_dir, lint_xml, app_apk, test_apk)

            self.assertFalse(xml_file.exists())
            self.assertFalse(lint_xml.exists())
            self.assertFalse(app_apk.exists())
            self.assertFalse(test_apk.exists())
            self.assertTrue(keep_file.exists())

    def test_dry_run_prints_collect_build_receipt_command(self) -> None:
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

    def test_main_rejects_dirty_repo_without_clearing_outputs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.email", "t@example.invalid"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.name", "Test"], cwd=repo, check=True)
            tracked = repo / "file.txt"
            tracked.write_text("v1\n", encoding="utf-8")
            subprocess.run(["git", "add", "file.txt"], cwd=repo, check=True)
            subprocess.run(["git", "commit", "-q", "-m", "init"], cwd=repo, check=True)
            tracked.write_text("v2\n", encoding="utf-8")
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
