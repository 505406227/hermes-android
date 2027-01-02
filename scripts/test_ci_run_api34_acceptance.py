from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr
from io import StringIO
from pathlib import Path
from unittest import mock

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import ci_run_api34_acceptance as runner  # noqa: E402
from ci_verify_api34_acceptance import (  # noqa: E402
    CORE_METHODS,
    PHASE_1_DIR,
    PHASE_1_METHOD,
    PHASE_2_DIR,
    PHASE_2_METHOD,
    PHASE_3_DIR,
)

SHA_A = "a" * 40
SHA_B = "b" * 40


def _make_repo(tmp: str, version_code: int = 61) -> Path:
    repo = Path(tmp)
    (repo / "app").mkdir(parents=True, exist_ok=True)
    (repo / "app/build.gradle.kts").write_text(
        f'android {{\n    defaultConfig {{\n        versionCode = {version_code}\n'
        f'        versionName = "1.2.3"\n    }}\n}}\n',
        encoding="utf-8",
        newline="\n",
    )
    return repo


def _completed(cmd: list[str], returncode: int = 0, stdout: str = "", stderr: str = "") -> subprocess.CompletedProcess[str]:
    return subprocess.CompletedProcess(args=cmd, returncode=returncode, stdout=stdout, stderr=stderr)


class CiRunApi34AcceptanceTest(unittest.TestCase):
    def test_validate_head_sha_accepts_case_insensitive_match(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            with mock.patch.object(
                runner.subprocess,
                "run",
                return_value=_completed(["git"], stdout=f"{SHA_A}\n"),
            ) as mock_run:
                actual = runner.validate_head_sha(repo, SHA_A.upper())
            self.assertEqual(SHA_A, actual)
            mock_run.assert_called_once()

    def test_validate_head_sha_rejects_mismatch_invalid_and_git_error(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            for bad in (None, "", "   ", "deadbeef", "g" * 40):
                with self.assertRaises(ValueError):
                    runner.validate_head_sha(repo, bad)

            with mock.patch.object(runner.subprocess, "run", return_value=_completed(["git"], stdout=f"{SHA_B}\n")):
                with self.assertRaises(ValueError) as ctx:
                    runner.validate_head_sha(repo, SHA_A)
                self.assertIn("does not match", str(ctx.exception))

            with mock.patch.object(
                runner.subprocess,
                "run",
                return_value=_completed(["git"], returncode=128, stderr="not a git repo"),
            ):
                with self.assertRaises(ValueError) as ctx:
                    runner.validate_head_sha(repo, SHA_A)
                self.assertIn("git rev-parse HEAD failed", str(ctx.exception))

            with mock.patch.object(runner.subprocess, "run", return_value=_completed(["git"], stdout="not-a-sha\n")):
                with self.assertRaises(ValueError):
                    runner.validate_head_sha(repo, SHA_A)

    def test_parse_target_version_code_dynamic_and_strict(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            gradle = Path(tmp) / "build.gradle.kts"
            gradle.write_text("    versionCode = 70\n", encoding="utf-8", newline="\n")
            self.assertEqual(70, runner.parse_target_version_code(gradle))

            gradle.write_text("    versionCode = 1\n", encoding="utf-8", newline="\n")
            with self.assertRaises(ValueError):
                runner.parse_target_version_code(gradle)

            gradle.write_text("    versionCode = 54\n    versionCode = 55\n", encoding="utf-8", newline="\n")
            with self.assertRaises(ValueError):
                runner.parse_target_version_code(gradle)

            gradle.write_text("    versionName = \"1.1.2\"\n", encoding="utf-8", newline="\n")
            with self.assertRaises(ValueError):
                runner.parse_target_version_code(gradle)

    def test_verify_installed_base_version_exact_token(self) -> None:
        self.assertTrue(runner.verify_installed_base_version(0, "    versionCode=53 minSdk=34 targetSdk=36\n", 53))
        self.assertTrue(runner.verify_installed_base_version(0, "versionCode=53", 53))
        self.assertFalse(runner.verify_installed_base_version(0, "    versionCode=530 minSdk=34\n", 53))
        self.assertFalse(runner.verify_installed_base_version(0, "    versionCode=153 minSdk=34\n", 53))
        self.assertFalse(runner.verify_installed_base_version(0, "    versionCode=54 minSdk=34\n", 53))
        self.assertFalse(runner.verify_installed_base_version(1, "    versionCode=53 minSdk=34\n", 53))

    def test_full_three_phase_happy_path_uses_dynamic_versions_and_copies_reports(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = _make_repo(tmp, version_code=61)
            stale_junit = repo / "build/ci-reports/api34-junit/stale.xml"
            stale_junit.parent.mkdir(parents=True, exist_ok=True)
            stale_junit.write_text("<stale/>", encoding="utf-8", newline="\n")
            stale_html = repo / "build/ci-reports/api34-html/stale.html"
            stale_html.parent.mkdir(parents=True, exist_ok=True)
            stale_html.write_text("stale", encoding="utf-8", newline="\n")
            stale_log = repo / "build/ci-reports/gradle-api34-old.log"
            stale_log.write_text("old", encoding="utf-8", newline="\n")
            stale_connected = repo / "app/build/outputs/androidTest-results/connected/old.xml"
            stale_connected.parent.mkdir(parents=True, exist_ok=True)
            stale_connected.write_text("<old/>", encoding="utf-8", newline="\n")

            calls: list[tuple[list[str], dict]] = []

            def fake_run(cmd: list[str], **kwargs: object) -> subprocess.CompletedProcess[str]:
                calls.append((cmd, kwargs))
                if cmd[0] == "git":
                    return _completed(cmd, stdout=f"{SHA_A}\n")
                if cmd[:2] == ["adb", "shell"] and "dumpsys" in cmd:
                    return _completed(cmd, stdout="    versionCode=60 minSdk=34 targetSdk=36\n")
                if cmd[:2] == ["adb", "shell"] and "force-stop" in cmd:
                    return _completed(cmd, stdout="")
                log_arg = cmd[cmd.index("--log") + 1]
                phase_tag = Path(log_arg).stem
                self.assertFalse((repo / "app/build/outputs/androidTest-results/connected").exists())
                self.assertFalse((repo / "app/build/reports/androidTests/connected").exists())
                junit_out = repo / "app/build/outputs/androidTest-results/connected/TEST-out.xml"
                junit_out.parent.mkdir(parents=True, exist_ok=True)
                junit_out.write_text(f"<suite>{phase_tag}</suite>\n", encoding="utf-8", newline="\n")
                html_out = repo / "app/build/reports/androidTests/connected/index.html"
                html_out.parent.mkdir(parents=True, exist_ok=True)
                html_out.write_text(f"<html>{phase_tag}</html>\n", encoding="utf-8", newline="\n")
                (repo / log_arg).write_text(f"log:{phase_tag}\n", encoding="utf-8", newline="\n")
                return _completed(cmd, returncode=0)

            with mock.patch.object(runner.subprocess, "run", side_effect=fake_run):
                rc = runner.run_acceptance(repo, SHA_A)

            self.assertEqual(0, rc)
            self.assertFalse(stale_junit.exists())
            self.assertFalse(stale_html.exists())
            self.assertFalse(stale_log.exists())
            self.assertEqual(6, len(calls))

            for _, kwargs in calls:
                self.assertNotIn("shell", kwargs)
            self.assertEqual(["git", "-C", str(repo), "rev-parse", "HEAD"], calls[0][0])
            for _, kwargs in calls[1:]:
                self.assertEqual(repo, kwargs["cwd"])

            p1_cmd = calls[1][0]
            self.assertIn("-PdebugUpgradeBaseVersionCode=60", p1_cmd)
            self.assertIn("-PincludeOverwriteUpgradeDrill=true", p1_cmd)
            self.assertIn("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true", p1_cmd)
            self.assertIn("-Pandroid.testInstrumentationRunnerArguments.expectedTargetVersionCode=61", p1_cmd)
            self.assertIn(f"-Pandroid.testInstrumentationRunnerArguments.class={PHASE_1_METHOD}", p1_cmd)

            dumpsys_cmd, dumpsys_kwargs = calls[2]
            self.assertEqual(["adb", "shell", "dumpsys", "package", "app.hermes.android.debug"], dumpsys_cmd)
            self.assertTrue(dumpsys_kwargs["capture_output"])
            self.assertTrue(dumpsys_kwargs["text"])

            force_stop_cmd = calls[3][0]
            self.assertEqual(["adb", "shell", "am", "force-stop", "app.hermes.android.debug"], force_stop_cmd)

            p2_cmd = calls[4][0]
            self.assertIn("-PincludeOverwriteUpgradeDrill=true", p2_cmd)
            self.assertFalse(any(arg.startswith("-PdebugUpgradeBaseVersionCode=") for arg in p2_cmd))
            self.assertFalse(
                any(arg.startswith("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=") for arg in p2_cmd)
            )
            self.assertIn(f"-Pandroid.testInstrumentationRunnerArguments.class={PHASE_2_METHOD}", p2_cmd)

            p3_cmd = calls[5][0]
            self.assertNotIn("-PincludeOverwriteUpgradeDrill=true", p3_cmd)
            self.assertFalse(any(arg.startswith("-PdebugUpgradeBaseVersionCode=") for arg in p3_cmd))
            self.assertIn(f"-Pandroid.testInstrumentationRunnerArguments.class={','.join(CORE_METHODS)}", p3_cmd)

            self.assertIn(
                "gradle-api34-p1",
                (repo / f"build/ci-reports/api34-junit/{PHASE_1_DIR}/TEST-out.xml").read_text(encoding="utf-8"),
            )
            self.assertIn(
                "gradle-api34-p2",
                (repo / f"build/ci-reports/api34-junit/{PHASE_2_DIR}/TEST-out.xml").read_text(encoding="utf-8"),
            )
            self.assertIn(
                "gradle-api34-p3",
                (repo / f"build/ci-reports/api34-junit/{PHASE_3_DIR}/TEST-out.xml").read_text(encoding="utf-8"),
            )
            self.assertTrue((repo / f"build/ci-reports/api34-html/{PHASE_2_DIR}/index.html").is_file())
            self.assertEqual(
                "log:gradle-api34-p1\nlog:gradle-api34-p2\nlog:gradle-api34-p3\n",
                (repo / "build/ci-reports/gradle-api34.log").read_text(encoding="utf-8"),
            )

    def test_phase1_failure_skips_phase2_and_runs_phase3(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = _make_repo(tmp, version_code=54)
            calls: list[list[str]] = []

            def fake_run(cmd: list[str], **kwargs: object) -> subprocess.CompletedProcess[str]:
                calls.append(cmd)
                if cmd[0] == "git":
                    return _completed(cmd, stdout=f"{SHA_A}\n")
                log_arg = cmd[cmd.index("--log") + 1]
                (repo / log_arg).write_text(f"{log_arg}\n", encoding="utf-8", newline="\n")
                junit_out = repo / "app/build/outputs/androidTest-results/connected/TEST-out.xml"
                junit_out.parent.mkdir(parents=True, exist_ok=True)
                junit_out.write_text("<suite/>\n", encoding="utf-8", newline="\n")
                return _completed(cmd, returncode=1 if "p1" in log_arg else 0)

            with mock.patch.object(runner.subprocess, "run", side_effect=fake_run):
                rc = runner.run_acceptance(repo, SHA_A)

            self.assertEqual(1, rc)
            self.assertEqual(3, len(calls))  # git, phase1, phase3
            self.assertFalse(any(cmd[0] == "adb" for cmd in calls))
            self.assertTrue((repo / f"build/ci-reports/api34-junit/{PHASE_1_DIR}/TEST-out.xml").is_file())
            self.assertFalse((repo / f"build/ci-reports/api34-junit/{PHASE_2_DIR}").exists())
            self.assertTrue((repo / f"build/ci-reports/api34-junit/{PHASE_3_DIR}/TEST-out.xml").is_file())

    def test_dumpsys_mismatch_skips_phase2_and_returns_1(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = _make_repo(tmp, version_code=54)
            stderr = StringIO()
            calls: list[list[str]] = []

            def fake_run(cmd: list[str], **kwargs: object) -> subprocess.CompletedProcess[str]:
                calls.append(cmd)
                if cmd[0] == "git":
                    return _completed(cmd, stdout=f"{SHA_A}\n")
                if "dumpsys" in cmd:
                    return _completed(cmd, stdout="    versionCode=530 minSdk=34\n")
                return _completed(cmd, returncode=0)

            with mock.patch.object(runner.subprocess, "run", side_effect=fake_run), redirect_stderr(stderr):
                rc = runner.run_acceptance(repo, SHA_A)

            self.assertEqual(1, rc)
            self.assertIn("versionCode=53", stderr.getvalue())
            self.assertEqual(4, len(calls))  # git, phase1, dumpsys, phase3
            self.assertFalse(any("force-stop" in cmd for cmd in calls))

    def test_force_stop_failure_skips_phase2_and_returns_1(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = _make_repo(tmp, version_code=54)
            stderr = StringIO()
            calls: list[list[str]] = []

            def fake_run(cmd: list[str], **kwargs: object) -> subprocess.CompletedProcess[str]:
                calls.append(cmd)
                if cmd[0] == "git":
                    return _completed(cmd, stdout=f"{SHA_A}\n")
                if "dumpsys" in cmd:
                    return _completed(cmd, stdout="    versionCode=53 minSdk=34\n")
                if "force-stop" in cmd:
                    return _completed(cmd, returncode=1, stderr="device offline")
                return _completed(cmd, returncode=0)

            with mock.patch.object(runner.subprocess, "run", side_effect=fake_run), redirect_stderr(stderr):
                rc = runner.run_acceptance(repo, SHA_A)

            self.assertEqual(1, rc)
            self.assertIn("force-stop", stderr.getvalue())
            self.assertEqual(5, len(calls))  # git, phase1, dumpsys, force-stop, phase3

    def test_phase2_and_phase3_failures_return_nonzero(self) -> None:
        for fail_tag in ("p2", "p3"):
            with self.subTest(fail_tag=fail_tag), tempfile.TemporaryDirectory() as tmp:
                repo = _make_repo(tmp, version_code=54)

                def fake_run(cmd: list[str], **kwargs: object) -> subprocess.CompletedProcess[str]:
                    if cmd[0] == "git":
                        return _completed(cmd, stdout=f"{SHA_A}\n")
                    if "dumpsys" in cmd:
                        return _completed(cmd, stdout="    versionCode=53 minSdk=34\n")
                    if "force-stop" in cmd:
                        return _completed(cmd, returncode=0)
                    log_arg = cmd[cmd.index("--log") + 1]
                    return _completed(cmd, returncode=1 if fail_tag in log_arg else 0)

                with mock.patch.object(runner.subprocess, "run", side_effect=fake_run):
                    self.assertEqual(1, runner.run_acceptance(repo, SHA_A))

    def test_main_exits_1_on_head_mismatch_without_invoking_adb_or_gradle(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = _make_repo(tmp, version_code=54)
            stderr = StringIO()
            with mock.patch.object(
                runner.subprocess,
                "run",
                return_value=_completed(["git"], stdout=f"{SHA_B}\n"),
            ) as mock_run, redirect_stderr(stderr):
                rc = runner.main(["--head-sha", SHA_A, "--repo", str(repo)])
            self.assertEqual(1, rc)
            self.assertIn("does not match", stderr.getvalue())
            self.assertEqual(1, mock_run.call_count)


if __name__ == "__main__":
    unittest.main()
