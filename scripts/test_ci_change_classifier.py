"""Unit tests for ci_change_classifier.py (shallow-clone safe; no repo git history dependency)."""

from __future__ import annotations

import io
import pathlib
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from unittest import mock

ROOT = pathlib.Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "scripts"))
import ci_change_classifier as clf  # noqa: E402


def _git(repo: pathlib.Path, *args: str) -> str:
    return subprocess.check_output(["git", *args], cwd=repo, text=True, encoding="utf-8").strip()


class CiChangeClassifierTest(unittest.TestCase):
    BASE_SHA = "1" * 40

    def test_real_historical_positive_readme_skips_lint_keeps_notice_tests(self) -> None:
        # Mirrors b9b24715 (#1732)
        res = clf.classify_paths(["README.md"], event_name="push", before_sha=self.BASE_SHA)
        self.assertFalse(res["run_android_full"])
        self.assertTrue(res["run_notice_tests"])
        self.assertEqual("allowlisted:docs", res["reason"])
        self.assertNotIn("run_matrix_tests", res)

    def test_real_historical_positive_spec_and_audit_skips_lint_and_runs_python_matrix(self) -> None:
        # Mirrors f76cdbc5 (#1732)
        f76_files = [
            "AGENTS.md",
            "docs/antigravity-neon-swarm.md",
            "docs/architecture/module-boundaries.md",
            "docs/design-system/04-conflict-audit-and-resolutions.md",
            "docs/design-system/plain-language.md",
            "docs/desktop-feature-parity.md",
            "docs/feature-audit/README.md",
            "docs/feature-coverage.md",
            "docs/handoff.md",
            "docs/network/ui-inventory.md",
            "docs/product-capabilities.md",
            "scripts/feature_audit/handoff_baseline.py",
            "scripts/feature_audit/matrix_facts.py",
            "scripts/feature_audit/test_handoff_baseline.py",
        ]
        res_f76 = clf.classify_paths(f76_files, event_name="push", before_sha=self.BASE_SHA)
        self.assertFalse(res_f76["run_android_full"])
        self.assertTrue(res_f76["run_notice_tests"])
        self.assertEqual("allowlisted:docs+spec_audit", res_f76["reason"])
        self.assertNotIn("run_matrix_tests", res_f76)

        # Mirrors 826a0280 (#1732); matrix checks run unconditionally in python-tests (#1737).
        res_826 = clf.classify_paths(
            [
                "docs/feature-coverage.md",
                "docs/handoff.md",
                "scripts/feature_audit/handoff_baseline.py",
                "scripts/feature_audit/test_handoff_baseline.py",
            ],
            event_name="push",
            before_sha=self.BASE_SHA,
        )
        self.assertFalse(res_826["run_android_full"])
        self.assertFalse(res_826["run_notice_tests"])
        self.assertEqual("allowlisted:spec_audit", res_826["reason"])
        self.assertNotIn("run_matrix_tests", res_826)

    def test_real_historical_negative_mixed_push_and_workflow_run_full_ci(self) -> None:
        # Mirrors 0793e04c..31cfe9b3 (#1732)
        mixed = clf.classify_paths(
            [
                "README.md",
                "app/src/main/java/app/hermes/android/BotSkillDirectory.kt",
                "app/src/main/java/app/hermes/android/InlineRewrite.kt",
                "app/src/main/java/app/hermes/android/KeyboardReentry.kt",
                "app/src/test/java/app/hermes/android/KeyboardReentryTest.kt",
                "docs/handoff.md",
                "docs/media/calendar-conflict.mp4",
                "docs/media/calendar-conflict.webp",
            ],
            event_name="push",
            before_sha=self.BASE_SHA,
        )
        self.assertTrue(mixed["run_android_full"])

        # Mirrors b2160a5f (#1732)
        wf = clf.classify_paths(
            [
                ".github/workflows/android-ci.yml",
                "CONTRIBUTING.md",
                "README.md",
                "RELEASE_NOTES.md",
                "docs/android.md",
                "docs/feature-coverage.md",
                "docs/handoff.md",
                "docs/product-capabilities.md",
                "docs/project-history.md",
            ],
            event_name="push",
            before_sha=self.BASE_SHA,
        )
        self.assertTrue(wf["run_android_full"])

    def test_fail_closed_for_pr_dispatch_forced_missing_sha_empty_and_sensitive(self) -> None:
        for event in ("pull_request", "workflow_dispatch"):
            self.assertTrue(clf.classify_paths(["README.md"], event_name=event, before_sha=self.BASE_SHA)["run_android_full"])
        self.assertTrue(clf.classify_paths(["README.md"], event_name="push", before_sha=None)["run_android_full"])
        self.assertTrue(clf.classify_paths(["README.md"], event_name="push", before_sha=clf.ZERO_SHA)["run_android_full"])
        self.assertTrue(clf.classify_paths(["README.md"], event_name="push", before_sha=self.BASE_SHA, forced=True)["run_android_full"])
        self.assertTrue(clf.classify_paths([], event_name="push", before_sha=self.BASE_SHA)["run_android_full"])
        for sensitive in (
            "THIRD_PARTY_NOTICES.md",
            "LICENSE",
            "app/src/main/res/values/strings.xml",
            "app/lint.xml",
            ".github/workflows/android-ci.yml",
            ".python-version",
            "scripts/ui_copy_audit.py",
            "scripts/feature_audit/ui_test.py",
            "scripts/feature_audit/service_test.py",
            "scripts/feature_audit/matrix.py",
            "scripts/feature_audit/future_script.py",
            "scripts/feature_audit/extra.json",
            "scripts/feature_audit/notes.md",
            "gateway/runtime/prepare.py",
            "docs/unknown-note.md",
            "docs/media/not-media.txt",
            "docs\\compatibility.md",
            "docs/design-system/a.MD",
            " README.md",
            "README.md\nrun_android_full=false",
            "../README.md",
        ):
            res = clf.classify_paths([sensitive], event_name="push", before_sha=self.BASE_SHA)
            self.assertTrue(res["run_android_full"], f"{sensitive!r} must fail closed to full CI")

    def test_media_change_keeps_notice_tests(self) -> None:
        res = clf.classify_paths(["docs/media/calendar-conflict.mp4"], event_name="push", before_sha=self.BASE_SHA)
        self.assertFalse(res["run_android_full"])
        self.assertTrue(res["run_notice_tests"])
        self.assertEqual("allowlisted:media", res["reason"])
        self.assertNotIn("run_matrix_tests", res)

    def test_facts_and_runs_strict_allowlist(self) -> None:
        for allowed in (
            "docs/feature-audit/facts/activation.jsonl",
            "docs/feature-audit/runs/activation.jsonl",
            "docs/feature-audit/facts/common-copy.jsonl",
            "docs/feature-audit/runs/composer.jsonl",
        ):
            res = clf.classify_paths([allowed], event_name="push", before_sha=self.BASE_SHA)
            self.assertFalse(res["run_android_full"], f"{allowed!r} should be allowlisted")
            self.assertFalse(res["run_notice_tests"], f"{allowed!r} should not trigger notice tests")
            self.assertEqual("allowlisted:spec_audit", res["reason"])

        combined_docs = clf.classify_paths(
            ["docs/feature-audit/facts/activation.jsonl", "docs/feature-audit/runs/composer.jsonl", "README.md"],
            event_name="push",
            before_sha=self.BASE_SHA,
        )
        self.assertFalse(combined_docs["run_android_full"])
        self.assertTrue(combined_docs["run_notice_tests"])
        self.assertEqual("allowlisted:docs+spec_audit", combined_docs["reason"])

        for mixed in (
            ["docs/feature-audit/facts/activation.jsonl", "app/src/main/java/app/hermes/android/MainActivity.kt"],
            ["docs/feature-audit/runs/composer.jsonl", ".github/workflows/android-ci.yml"],
            ["docs/feature-audit/facts/activation.jsonl", "scripts/ci_change_classifier.py"],
        ):
            res = clf.classify_paths(mixed, event_name="push", before_sha=self.BASE_SHA)
            self.assertTrue(res["run_android_full"], f"{mixed!r} must fail closed to full CI")

        for event in ("pull_request", "workflow_dispatch"):
            res = clf.classify_paths(
                ["docs/feature-audit/facts/activation.jsonl"],
                event_name=event,
                before_sha=self.BASE_SHA,
            )
            self.assertTrue(res["run_android_full"])
        self.assertTrue(
            clf.classify_paths(
                ["docs/feature-audit/facts/activation.jsonl"],
                event_name="push",
                before_sha=self.BASE_SHA,
                forced=True,
            )["run_android_full"]
        )
        self.assertTrue(
            clf.classify_paths(
                ["docs/feature-audit/runs/composer.jsonl"],
                event_name="push",
                before_sha=clf.ZERO_SHA,
            )["run_android_full"]
        )
        self.assertTrue(
            clf.classify_paths(
                ["docs/feature-audit/runs/composer.jsonl"],
                event_name="push",
                before_sha=None,
            )["run_android_full"]
        )

        for rejected in (
            "docs/feature-audit/facts/sample.json",
            "docs/feature-audit/facts/notes.md",
            "docs/feature-audit/runs/2027-01-01.json",
            "docs/feature-audit/runs/summary.md",
            "docs/feature-audit/facts/nested/item.jsonl",
            "docs/feature-audit/facts/nested/item.json",
            "docs/feature-audit/runs/sub/report.jsonl",
            "docs/feature-audit/runs/sub/report.md",
            "docs/feature-audit/facts/script.py",
            "docs/feature-audit/runs/run.sh",
            "docs/feature-audit/facts/upper.JSON",
            "docs/feature-audit/facts/upper.JSONL",
            "docs/feature-audit/runs/upper.MD",
            "docs/feature-audit/facts/notes.txt",
            "docs/feature-audit/facts/payload.json.sh",
            "docs/feature-audit/runs/payload.jsonl.sh",
            "docs/feature-audit/facts/.json",
            "docs/feature-audit/facts/.jsonl",
            "docs/feature-audit/runs/.md",
            "docs/feature-audit/facts/.hidden.json",
            "docs/feature-audit/facts/.hidden.jsonl",
            "docs/feature-audit/runs/.hidden/report.jsonl",
            "docs/feature-audit/facts/../README.md",
            "docs/feature-audit/runs/sub/../report.jsonl",
            "docs/feature-audit/facts/./activation.jsonl",
            "docs/feature-audit/facts//activation.jsonl",
            "docs/feature-audit/facts/",
            "docs/feature-audit/facts/a\\b.jsonl",
            "docs/feature-audit/facts/bad\ufffd.jsonl",
            "docs/feature-audit/facts/activation.jsonl\nrun_android_full=false",
            " docs/feature-audit/facts/activation.jsonl",
            "docs/feature-audit/other/activation.jsonl",
            "docs/feature-audit/facts-extra/activation.jsonl",
            "docs/feature-audit/runs-extra/composer.jsonl",
        ):
            res = clf.classify_paths([rejected], event_name="push", before_sha=self.BASE_SHA)
            self.assertTrue(res["run_android_full"], f"{rejected!r} must fail closed to full CI")

        # Direct helper check (defense-in-depth).
        self.assertFalse(clf._is_spec_or_audit("docs/feature-audit/facts/../a.jsonl"))
        self.assertFalse(clf._is_spec_or_audit("docs/feature-audit/facts/nested/a.jsonl"))
        self.assertFalse(clf._is_spec_or_audit("docs/feature-audit/facts/.secret.jsonl"))
        self.assertFalse(clf._is_spec_or_audit("docs/feature-audit/facts/bad\ufffd.jsonl"))
        self.assertFalse(clf._is_spec_or_audit("docs/feature-audit/facts/ok.json"))
        self.assertFalse(clf._is_spec_or_audit("docs/feature-audit/runs/ok.md"))
        self.assertTrue(clf._is_spec_or_audit("docs/feature-audit/facts/ok.jsonl"))
        self.assertTrue(clf._is_spec_or_audit("docs/feature-audit/runs/ok.jsonl"))

    def test_git_changed_paths_allows_regular_and_rejects_symlink_or_exec_in_facts_runs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = pathlib.Path(tmp)
            _git(repo, "init", "-b", "main")
            _git(repo, "config", "user.email", "test@example.com")
            _git(repo, "config", "user.name", "Test")
            base_file = repo / "README.md"
            base_file.write_text("base\n", encoding="utf-8")
            _git(repo, "add", "README.md")
            _git(repo, "commit", "-m", "base")
            c1 = _git(repo, "rev-parse", "HEAD")

            # Regular 100644 top-level JSONL file is allowed.
            fact = repo / "docs/feature-audit/facts/sample.jsonl"
            fact.parent.mkdir(parents=True)
            fact.write_text("{}\n", encoding="utf-8")
            _git(repo, "add", "docs/feature-audit/facts/sample.jsonl")
            _git(repo, "commit", "-m", "add regular jsonl")
            c2 = _git(repo, "rev-parse", "HEAD")
            changed_ok = clf.git_changed_paths(repo, c1, c2)
            self.assertEqual(["docs/feature-audit/facts/sample.jsonl"], changed_ok)
            self.assertFalse(clf.classify_paths(changed_ok, event_name="push", before_sha=c1)["run_android_full"])

            # Symlink (mode 120000) staged directly into git index (works without OS symlink privileges).
            target_blob = (
                subprocess.check_output(
                    ["git", "hash-object", "-w", "--stdin"],
                    input=b"../../../app/build.gradle.kts",
                    cwd=repo,
                )
                .decode("ascii")
                .strip()
            )
            _git(repo, "update-index", "--add", "--cacheinfo", f"120000,{target_blob},docs/feature-audit/facts/link.jsonl")
            _git(repo, "commit", "-m", "add symlink")
            c3 = _git(repo, "rev-parse", "HEAD")
            with self.assertRaises(ValueError):
                clf.git_changed_paths(repo, c2, c3)

            # Deleting a symlink must also fail closed (old_mode == 120000).
            _git(repo, "rm", "--cached", "docs/feature-audit/facts/link.jsonl")
            _git(repo, "commit", "-m", "remove symlink")
            c4 = _git(repo, "rev-parse", "HEAD")
            with self.assertRaises(ValueError):
                clf.git_changed_paths(repo, c3, c4)

            # Executable file (mode 100755) under runs/ must fail closed.
            exec_blob = subprocess.check_output(
                ["git", "hash-object", "-w", "--stdin"],
                input=b"#!/bin/sh\necho hi\n",
                cwd=repo,
            ).decode("ascii").strip()
            _git(repo, "update-index", "--add", "--cacheinfo", f"100755,{exec_blob},docs/feature-audit/runs/run.jsonl")
            _git(repo, "commit", "-m", "add executable jsonl")
            c5 = _git(repo, "rev-parse", "HEAD")
            with self.assertRaises(ValueError):
                clf.git_changed_paths(repo, c4, c5)

    def test_main_github_output_contract_and_non_utf8_bytes_fail_closed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_file = pathlib.Path(tmp) / "github_output"
            stdout = io.StringIO()
            with (
                mock.patch.object(clf, "git_changed_paths", return_value=["README.md"]),
                mock.patch.object(
                    sys,
                    "argv",
                    [
                        "ci_change_classifier.py",
                        "--event",
                        "push",
                        "--before",
                        self.BASE_SHA,
                        "--head",
                        "2" * 40,
                        "--github-output",
                        str(out_file),
                    ],
                ),
                redirect_stdout(stdout),
            ):
                rc = clf.main()
            self.assertEqual(0, rc)
            lines = out_file.read_text(encoding="utf-8").splitlines()
            keys = [line.split("=", 1)[0] for line in lines]
            self.assertEqual(["run_android_full", "run_notice_tests", "reason"], keys)
            self.assertEqual(
                ["run_android_full=false", "run_notice_tests=true", "reason=allowlisted:docs"],
                lines,
            )

            # Raw non-UTF-8 bytes must decode via errors="replace" and fail closed without UnicodeEncodeError.
            out_bad = pathlib.Path(tmp) / "github_output_bad"
            stdout_bad = io.StringIO()
            with (
                mock.patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0)),
                mock.patch.object(subprocess, "check_output", return_value=b"bad\x80file.txt\x00"),
                mock.patch.object(
                    sys,
                    "argv",
                    [
                        "ci_change_classifier.py",
                        "--event",
                        "push",
                        "--before",
                        self.BASE_SHA,
                        "--head",
                        "2" * 40,
                        "--github-output",
                        str(out_bad),
                    ],
                ),
                redirect_stdout(stdout_bad),
            ):
                rc_bad = clf.main()
            self.assertEqual(0, rc_bad)
            bad_lines = out_bad.read_text(encoding="utf-8").splitlines()
            self.assertEqual("run_android_full=true", bad_lines[0])
            self.assertEqual("run_notice_tests=false", bad_lines[1])
            self.assertTrue(bad_lines[2].startswith("reason=requires_full_ci:bad\ufffdfile.txt"))

    def test_git_changed_paths_detects_renames_and_rejects_non_ancestor(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = pathlib.Path(tmp)
            _git(repo, "init", "-b", "main")
            _git(repo, "config", "user.email", "test@example.com")
            _git(repo, "config", "user.name", "Test")
            src = repo / "app/Foo.kt"
            src.parent.mkdir(parents=True)
            src.write_text("class Foo\n" * 20, encoding="utf-8")
            _git(repo, "add", "app/Foo.kt")
            _git(repo, "commit", "-m", "initial")
            c1 = _git(repo, "rev-parse", "HEAD")

            # Rename non-allowlisted file into allowlisted destination -> source MUST remain visible!
            dst = repo / "docs/design-system/moved.md"
            dst.parent.mkdir(parents=True)
            _git(repo, "mv", "app/Foo.kt", "docs/design-system/moved.md")
            _git(repo, "commit", "-m", "rename into docs")
            c2 = _git(repo, "rev-parse", "HEAD")

            changed = clf.git_changed_paths(repo, c1, c2)
            self.assertIn("app/Foo.kt", changed)
            self.assertIn("docs/design-system/moved.md", changed)
            self.assertTrue(clf.classify_paths(changed, event_name="push", before_sha=c1)["run_android_full"])

            # Non-ancestor (reachable force-push) MUST fail closed via ValueError.
            _git(repo, "checkout", "-q", "-b", "alt", c1)
            (repo / "README.md").write_text("alt\n", encoding="utf-8")
            _git(repo, "add", "README.md")
            _git(repo, "commit", "-m", "alt commit")
            c3 = _git(repo, "rev-parse", "HEAD")
            with self.assertRaises(ValueError):
                clf.git_changed_paths(repo, c2, c3)


if __name__ == "__main__":
    unittest.main()
