from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
from pathlib import Path
from unittest import mock

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import ci_verify_api34_acceptance as verifier  # noqa: E402

PHASE1 = "app.hermes.android.OverwriteUpgradePhase1DeviceTest#seedPreUpgradeDataAndRecordBaseline"
PHASE2 = (
    "app.hermes.android.OverwriteUpgradePhase2DeviceTest#"
    "overwriteUpgradePreservesInstallTimeSigningDataAcrossNewPidColdStart"
)
LOGIN = (
    "app.hermes.android.ColdStartUpgradeDeviceTest#"
    "signedInPasswordLoginPersistsKeystoreHistoryAndDraftAcrossColdStartWithZeroResend"
)
SEND_RECEIVE = (
    "app.hermes.android.EmbeddedGatewayDeviceTest#packagedGatewayCanSubmitAndReadBackOneTurn"
)
DRAFTS = (
    "app.hermes.android.OfflineDraftContinuityDeviceTest#"
    "twoUnsentDraftsKeepTheirFilesAcrossSwitchesAndDiskReload"
)
NOTIFICATIONS = (
    "app.hermes.android.PromptNotificationStatesDeviceTest#"
    "grantedOptedInBackgroundPostsSecretSingleUseNotificationAndClearsCleanly"
)
RECONNECT = (
    "app.hermes.android.AutonomousLongTask300sDeviceTest#"
    "disconnectRetainsCheckpointAndReconnectsReadOnlyWithoutAutoResend"
)
ABOUT = "app.hermes.android.InstallationTest#aboutLinksOpenOnlyTheSelectedPublicDestination"
LOCAL_BUILD = "app.hermes.android.InstallationTest#localBuildKeepsItsOwnLauncherAndFileProvider"

ALL_METHODS = (
    PHASE1,
    PHASE2,
    LOGIN,
    SEND_RECEIVE,
    DRAFTS,
    NOTIFICATIONS,
    RECONNECT,
    ABOUT,
    LOCAL_BUILD,
)


def _split_case(case_id: str) -> tuple[str, str]:
    cls, method = case_id.split("#", 1)
    return cls, method


def _write_suite(
    path: Path,
    cases: list[tuple[str, float, str | None]],
    *,
    suite_name: str = "connected.api34",
    failures: int | None = None,
    errors: int | None = None,
    skipped: int | None = None,
    tests: int | None = None,
) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    case_lines: list[str] = []
    auto_failures = 0
    auto_errors = 0
    auto_skipped = 0
    total_time = 0.0
    for case_id, duration, outcome in cases:
        cls, method = _split_case(case_id)
        total_time += duration
        if outcome == "failure":
            auto_failures += 1
            case_lines.append(
                f'  <testcase name="{method}" classname="{cls}" time="{duration:.3f}">'
                '<failure message="assertion failed">trace</failure></testcase>'
            )
        elif outcome == "error":
            auto_errors += 1
            case_lines.append(
                f'  <testcase name="{method}" classname="{cls}" time="{duration:.3f}">'
                '<error message="boom">trace</error></testcase>'
            )
        elif outcome == "skipped":
            auto_skipped += 1
            case_lines.append(
                f'  <testcase name="{method}" classname="{cls}" time="{duration:.3f}">'
                '<skipped message="assumed false"/></testcase>'
            )
        else:
            case_lines.append(
                f'  <testcase name="{method}" classname="{cls}" time="{duration:.3f}" />'
            )

    xml = "\n".join(
        [
            '<?xml version="1.0" encoding="UTF-8"?>',
            (
                f'<testsuite name="{suite_name}" '
                f'tests="{len(cases) if tests is None else tests}" '
                f'failures="{auto_failures if failures is None else failures}" '
                f'errors="{auto_errors if errors is None else errors}" '
                f'skipped="{auto_skipped if skipped is None else skipped}" '
                f'time="{total_time:.3f}">'
            ),
            *case_lines,
            "</testsuite>",
            "",
        ]
    )
    path.write_text(xml, encoding="utf-8", newline="\n")


def _write_passing_layout(root: Path) -> None:
    _write_suite(
        root / "01-upgrade-phase1/TEST-phase1.xml",
        [(PHASE1, 1.25, None)],
        suite_name="phase1",
    )
    _write_suite(
        root / "02-upgrade-phase2/TEST-phase2.xml",
        [(PHASE2, 2.50, None)],
        suite_name="phase2",
    )
    _write_suite(
        root / "03-core-acceptance/TEST-core.xml",
        [
            (LOGIN, 3.10, None),
            (SEND_RECEIVE, 18.40, None),
            (DRAFTS, 4.20, None),
            (NOTIFICATIONS, 2.05, None),
            (RECONNECT, 1.90, None),
            (ABOUT, 0.80, None),
            (LOCAL_BUILD, 0.60, None),
        ],
        suite_name="core",
    )


class CiVerifyApi34AcceptanceTest(unittest.TestCase):
    def test_all_required_methods_pass_across_three_subdirectories(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            json_path = Path(tmp) / "out/report.json"
            summary_path = Path(tmp) / "out/summary.md"
            stdout = StringIO()
            stderr = StringIO()
            run_url = "https://github.com/505406227/hermes-android/actions/runs/123456"
            head_sha = "abcdef1234567890abcdef1234567890abcdef12"

            with redirect_stdout(stdout), redirect_stderr(stderr):
                code = verifier.main(
                    [
                        "--junit-dir",
                        str(root),
                        "--head-sha",
                        head_sha,
                        "--run-url",
                        run_url,
                        "--json",
                        str(json_path),
                        "--summary",
                        str(summary_path),
                    ]
                )

            self.assertEqual(0, code, stderr.getvalue())
            self.assertEqual("", stderr.getvalue())
            report = json.loads(json_path.read_text(encoding="utf-8"))
            self.assertTrue(report["passed"])
            self.assertEqual(3, report["xmlFiles"])
            self.assertEqual(len(ALL_METHODS), report["requiredCount"])
            self.assertEqual(len(ALL_METHODS), report["passedRequiredCount"])
            self.assertEqual(head_sha, report["headSha"])
            self.assertEqual(run_url, report["runUrl"])
            self.assertEqual([], report["problems"])

            markdown = summary_path.read_text(encoding="utf-8")
            self.assertIn(head_sha, markdown)
            self.assertIn(run_url, markdown)
            for scenario_name in (
                "覆盖安装与冷启动",
                "登录与连接",
                "消息发送与接收",
                "草稿恢复",
                "审批与通知",
                "断线重连",
                "安装基线（保留）",
            ):
                self.assertIn(scenario_name, markdown)

    def test_missing_method_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(
                root / "03-core-acceptance/TEST-core.xml",
                [
                    (LOGIN, 3.10, None),
                    (SEND_RECEIVE, 18.40, None),
                    (DRAFTS, 4.20, None),
                    (NOTIFICATIONS, 2.05, None),
                    (ABOUT, 0.80, None),
                    (LOCAL_BUILD, 0.60, None),
                ],
            )
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertEqual([RECONNECT], summary["missingMethods"])
            self.assertTrue(any("Missing required method" in p for p in problems))

    def test_duplicate_method_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(
                root / "03-core-acceptance/TEST-extra.xml",
                [(LOGIN, 1.0, None)],
            )
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertEqual([{"method": LOGIN, "count": 2}], summary["duplicateMethods"])
            self.assertTrue(any("Duplicate method" in p for p in problems))

    def test_unexpected_method_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            extra = "app.hermes.android.SomeOtherTest#extraCase"
            _write_suite(root / "03-core-acceptance/TEST-extra.xml", [(extra, 0.5, None)])
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertEqual([extra], summary["unexpectedMethods"])
            self.assertTrue(any("Unexpected method" in p for p in problems))

    def test_skipped_child_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(root / "01-upgrade-phase1/TEST-phase1.xml", [(PHASE1, 0.1, "skipped")])
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertEqual(1, summary["skipped"])
            self.assertTrue(any(PHASE1 in item for item in summary["skippedCases"]))
            self.assertTrue(any("Skipped testcase" in p for p in problems))

    def test_suite_level_skipped_without_child_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(
                root / "02-upgrade-phase2/TEST-phase2.xml",
                [(PHASE2, 1.0, None)],
                skipped=1,
            )
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertEqual(1, summary["skipped"])
            self.assertTrue(any("skipped=1" in p for p in problems))

    def test_non_finite_float_time_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            bad = root / "01-upgrade-phase1/TEST-phase1.xml"
            bad.write_text(
                '<?xml version="1.0" encoding="utf-8"?>'
                '<testsuite name="s" tests="1" failures="0" errors="0" skipped="0" time="nan">'
                f'<testcase classname="{PHASE1.split("#")[0]}" name="{PHASE1.split("#")[1]}" time="nan"/>'
                "</testsuite>\n",
                encoding="utf-8",
            )
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertTrue(any("non-finite" in p for p in problems))

    def test_failure_child_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(root / "01-upgrade-phase1/TEST-phase1.xml", [(PHASE1, 0.4, "failure")])
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertEqual(1, summary["failures"])
            self.assertTrue(any(PHASE1 in item for item in summary["failedCases"]))
            self.assertTrue(any("Failed testcase" in p for p in problems))

    def test_error_child_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(root / "02-upgrade-phase2/TEST-phase2.xml", [(PHASE2, 0.4, "error")])
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertEqual(1, summary["errors"])
            self.assertTrue(any(PHASE2 in item for item in summary["erroredCases"]))
            self.assertTrue(any("Errored testcase" in p for p in problems))

    def test_suite_level_failures_without_child_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(
                root / "01-upgrade-phase1/TEST-phase1.xml",
                [(PHASE1, 1.0, None)],
                failures=1,
            )
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertEqual(1, summary["failures"])
            self.assertTrue(any("failures=1" in p for p in problems))

    def test_missing_dir_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            missing = Path(tmp) / "does-not-exist"
            summary, problems = verifier.verify_api34_acceptance(missing, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertTrue(any("does not exist" in p for p in problems))

    def test_empty_dir_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            empty = Path(tmp) / "empty"
            empty.mkdir()
            summary, problems = verifier.verify_api34_acceptance(empty, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertTrue(any("No JUnit XML" in p for p in problems))

    def test_malformed_xml_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            bad = root / "03-core-acceptance/TEST-broken.xml"
            bad.write_text("<testsuite><testcase>", encoding="utf-8", newline="\n")
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertTrue(any("Failed to parse" in p for p in problems))

    def test_zero_testsuite_xml_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            root.mkdir()
            (root / "TEST-empty.xml").write_text(
                '<?xml version="1.0" encoding="UTF-8"?><testsuites></testsuites>\n',
                encoding="utf-8",
                newline="\n",
            )
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertTrue(any("zero <testsuite>" in p for p in problems))

    def test_wrong_phase_placement_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(
                root / "01-upgrade-phase1/TEST-phase1.xml",
                [(PHASE2, 1.0, None)],
            )
            _write_suite(
                root / "02-upgrade-phase2/TEST-phase2.xml",
                [(PHASE1, 1.0, None)],
            )
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertEqual(2, len(summary["wrongPhaseCases"]))
            self.assertTrue(any("Wrong-phase method" in p for p in problems))

    def test_xml_outside_phase_subdirs_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(root / "TEST-stray.xml", [(PHASE1, 0.5, None)])
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertTrue(any("must live under one of" in p for p in problems))

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(root / "04-extra/TEST-stray.xml", [(PHASE1, 0.5, None)])
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertTrue(any("04-extra/TEST-stray.xml" in p for p in problems))

    def test_bidirectional_tests_count_mismatch_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(
                root / "01-upgrade-phase1/TEST-phase1.xml",
                [(PHASE1, 1.0, None)],
                tests=2,
            )
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertTrue(any("tests=2" in p and "contains 1" in p for p in problems))

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            _write_suite(
                root / "03-core-acceptance/TEST-core.xml",
                [
                    (LOGIN, 3.10, None),
                    (SEND_RECEIVE, 18.40, None),
                    (DRAFTS, 4.20, None),
                    (NOTIFICATIONS, 2.05, None),
                    (RECONNECT, 1.90, None),
                    (ABOUT, 0.80, None),
                    (LOCAL_BUILD, 0.60, None),
                ],
                tests=6,
            )
            summary, problems = verifier.verify_api34_acceptance(root, head_sha="deadbeef")
            self.assertFalse(summary["passed"])
            self.assertTrue(any("tests=6" in p and "contains 7" in p for p in problems))

    def test_verify_checkout_head_match_mismatch_and_errors(self) -> None:
        head_a = "a" * 40
        head_b = "b" * 40
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)

            with mock.patch.object(
                verifier.subprocess,
                "run",
                return_value=subprocess.CompletedProcess(["git"], 0, stdout=f"{head_a}\n", stderr=""),
            ):
                stdout = StringIO()
                stderr = StringIO()
                with redirect_stdout(stdout), redirect_stderr(stderr):
                    code = verifier.main(
                        ["--junit-dir", str(root), "--head-sha", head_a.upper(), "--verify-checkout-head"]
                    )
                self.assertEqual(0, code, stderr.getvalue())

            with mock.patch.object(
                verifier.subprocess,
                "run",
                return_value=subprocess.CompletedProcess(["git"], 0, stdout=f"{head_b}\n", stderr=""),
            ):
                summary, problems = verifier.verify_api34_acceptance(
                    root, head_sha=head_a, verify_checkout_head=True
                )
                self.assertFalse(summary["passed"])
                self.assertTrue(any("does not match" in p for p in problems))

            with mock.patch.object(
                verifier.subprocess,
                "run",
                return_value=subprocess.CompletedProcess(["git"], 128, stdout="", stderr="fatal"),
            ):
                summary, problems = verifier.verify_api34_acceptance(
                    root, head_sha=head_a, verify_checkout_head=True
                )
                self.assertFalse(summary["passed"])
                self.assertTrue(any("git rev-parse HEAD failed" in p for p in problems))

            summary, problems = verifier.verify_api34_acceptance(
                root, head_sha="deadbeef", verify_checkout_head=True
            )
            self.assertFalse(summary["passed"])
            self.assertTrue(any("Invalid --head-sha" in p for p in problems))

    def test_summary_flag_without_path_writes_github_step_summary_or_stdout(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "junit"
            _write_passing_layout(root)
            step_summary = Path(tmp) / "step_summary.md"
            with mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": str(step_summary)}):
                stdout = StringIO()
                with redirect_stdout(stdout):
                    code = verifier.main(
                        ["--junit-dir", str(root), "--head-sha", "cafebabe", "--summary"]
                    )
            self.assertEqual(0, code)
            self.assertIn("cafebabe", step_summary.read_text(encoding="utf-8"))

            with mock.patch.dict(os.environ, {}, clear=False):
                os.environ.pop("GITHUB_STEP_SUMMARY", None)
                stdout = StringIO()
                with redirect_stdout(stdout):
                    code = verifier.main(
                        ["--junit-dir", str(root), "--head-sha", "feedface", "--summary"]
                    )
            self.assertEqual(0, code)
            self.assertIn("feedface", stdout.getvalue())
            self.assertIn("覆盖安装与冷启动", stdout.getvalue())


if __name__ == "__main__":
    unittest.main()
