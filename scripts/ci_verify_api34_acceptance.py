#!/usr/bin/env python3
"""Verify API 34 connected-device JUnit XML acceptance results strictly.

Recursively scans ``--junit-dir`` for JUnit XML reports produced by Gradle
connected test runs (e.g. ``01-upgrade-phase1/``, ``02-upgrade-phase2/``,
``03-core-acceptance/``) and enforces that:
- the directory exists and contains at least one valid JUnit XML report,
- every XML report is well-formed and contains at least one ``<testsuite>``,
- every required acceptance method executes exactly once inside its expected
  phase subdirectory (no missing, duplicate, unexpected, or misplaced methods),
- zero XML reports sit outside the expected phase subdirectories,
- zero ``<failure>``, ``<error>``, or ``<skipped>`` elements occur,
- every ``<testsuite>`` ``tests`` attribute matches its actual ``<testcase>``
  count in both directions, and
- no ``<testsuite>`` reports ``failures``, ``errors``, or ``skipped`` > 0
  even when child ``<testcase>`` tags omit outcome elements.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from collections import Counter
from dataclasses import dataclass
from pathlib import Path

PHASE_1_DIR = "01-upgrade-phase1"
PHASE_2_DIR = "02-upgrade-phase2"
PHASE_3_DIR = "03-core-acceptance"

PHASE_1_METHOD = (
    "app.hermes.android.OverwriteUpgradePhase1DeviceTest#seedPreUpgradeDataAndRecordBaseline"
)
PHASE_2_METHOD = (
    "app.hermes.android.OverwriteUpgradePhase2DeviceTest#"
    "overwriteUpgradePreservesInstallTimeSigningDataAcrossNewPidColdStart"
)
CORE_METHODS: tuple[str, ...] = (
    "app.hermes.android.InstallationTest#aboutLinksOpenOnlyTheSelectedPublicDestination",
    "app.hermes.android.InstallationTest#localBuildKeepsItsOwnLauncherAndFileProvider",
    (
        "app.hermes.android.ColdStartUpgradeDeviceTest#"
        "signedInPasswordLoginPersistsKeystoreHistoryAndDraftAcrossColdStartWithZeroResend"
    ),
    "app.hermes.android.EmbeddedGatewayDeviceTest#packagedGatewayCanSubmitAndReadBackOneTurn",
    (
        "app.hermes.android.OfflineDraftContinuityDeviceTest#"
        "twoUnsentDraftsKeepTheirFilesAcrossSwitchesAndDiskReload"
    ),
    (
        "app.hermes.android.PromptNotificationStatesDeviceTest#"
        "grantedOptedInBackgroundPostsSecretSingleUseNotificationAndClearsCleanly"
    ),
    (
        "app.hermes.android.AutonomousLongTask300sDeviceTest#"
        "disconnectRetainsCheckpointAndReconnectsReadOnlyWithoutAutoResend"
    ),
)

PHASE_METHODS: dict[str, tuple[str, ...]] = {
    PHASE_1_DIR: (PHASE_1_METHOD,),
    PHASE_2_DIR: (PHASE_2_METHOD,),
    PHASE_3_DIR: CORE_METHODS,
}
METHOD_EXPECTED_PHASE: dict[str, str] = {
    method: phase for phase, methods in PHASE_METHODS.items() for method in methods
}

SHA40_RE = re.compile(r"^[0-9a-fA-F]{40}$")

REQUIRED_SCENARIOS: tuple[tuple[str, tuple[str, ...]], ...] = (
    (
        "覆盖安装与冷启动",
        (PHASE_1_METHOD, PHASE_2_METHOD),
    ),
    (
        "登录与连接",
        (CORE_METHODS[2],),
    ),
    (
        "消息发送与接收",
        (CORE_METHODS[3],),
    ),
    (
        "草稿恢复",
        (CORE_METHODS[4],),
    ),
    (
        "审批与通知",
        (CORE_METHODS[5],),
    ),
    (
        "断线重连",
        (CORE_METHODS[6],),
    ),
    (
        "安装基线（保留）",
        (CORE_METHODS[0], CORE_METHODS[1]),
    ),
)

REQUIRED_METHODS: tuple[str, ...] = tuple(
    method for _, methods in REQUIRED_SCENARIOS for method in methods
)
REQUIRED_METHOD_SET: frozenset[str] = frozenset(REQUIRED_METHODS)


@dataclass(frozen=True)
class CaseRecord:
    case_id: str
    status: str  # "passed" | "failed" | "error" | "skipped"
    time_seconds: float
    source: str
    detail: str = ""


def _local_tag(elem: ET.Element) -> str:
    return elem.tag.rsplit("}", 1)[-1]


def _parse_int(value: str | None, field: str, label: str) -> int:
    if value is None or value == "":
        return 0
    try:
        parsed = int(value)
    except ValueError as exc:
        raise ValueError(f"{label}: invalid integer for {field}={value!r}") from exc
    if parsed < 0:
        raise ValueError(f"{label}: negative value for {field}={parsed}")
    return parsed


def _parse_float(value: str | None, field: str, label: str) -> float:
    if value is None or value == "":
        return 0.0
    try:
        parsed = float(value)
    except ValueError as exc:
        raise ValueError(f"{label}: invalid float for {field}={value!r}") from exc
    if not math.isfinite(parsed) or parsed < 0:
        raise ValueError(f"{label}: invalid non-finite or negative value for {field}={value!r}")
    return parsed


def _iter_suites(root: ET.Element, label: str) -> list[ET.Element]:
    tag = _local_tag(root)
    if tag == "testsuite":
        return [root]
    if tag == "testsuites":
        return [elem for elem in root.iter() if _local_tag(elem) == "testsuite"]
    raise ValueError(f"{label}: unexpected root element <{tag}>")


def _default_head_sha() -> str:
    env_sha = os.environ.get("GITHUB_SHA", "").strip()
    if env_sha:
        return env_sha
    try:
        output = subprocess.check_output(
            ["git", "rev-parse", "HEAD"],
            text=True,
            encoding="utf-8",
            stderr=subprocess.DEVNULL,
        ).strip()
        if output:
            return output
    except (OSError, subprocess.SubprocessError):
        pass
    return "unknown"


def _check_checkout_head(expected_sha: str, repo: Path | None = None) -> str | None:
    if not SHA40_RE.fullmatch(expected_sha):
        return (
            f"Invalid --head-sha for checkout verification: {expected_sha!r} "
            "(expected 40-char hex SHA)"
        )
    cmd = ["git"]
    if repo is not None:
        cmd.extend(["-C", str(repo)])
    cmd.extend(["rev-parse", "HEAD"])
    try:
        proc = subprocess.run(
            cmd,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
    except OSError as exc:
        return f"Failed to execute git rev-parse HEAD: {exc}"
    if proc.returncode != 0:
        detail = proc.stderr.strip() or f"exit code {proc.returncode}"
        return f"git rev-parse HEAD failed: {detail}"
    actual = proc.stdout.strip()
    if not SHA40_RE.fullmatch(actual):
        return f"git rev-parse HEAD returned invalid SHA: {actual!r}"
    if actual.lower() != expected_sha.lower():
        return f"Checkout HEAD {actual} does not match expected head SHA {expected_sha}"
    return None


def _case_outcome(testcase: ET.Element) -> tuple[str, str]:
    statuses: set[str] = set()
    details: list[str] = []
    for child in testcase:
        tag = _local_tag(child)
        if tag in {"failure", "error", "skipped"}:
            statuses.add(tag)
            message = (child.attrib.get("message") or "").strip()
            if message:
                details.append(f"{tag}: {message}")
    if "error" in statuses:
        return "error", "; ".join(details)
    if "failure" in statuses:
        return "failed", "; ".join(details)
    if "skipped" in statuses:
        return "skipped", "; ".join(details)
    return "passed", ""


def verify_api34_acceptance(
    junit_dir: Path,
    head_sha: str | None = None,
    run_url: str | None = None,
    verify_checkout_head: bool = False,
) -> tuple[dict, list[str]]:
    """Parse JUnit XML reports recursively and verify the strict API 34 acceptance contract."""
    resolved_sha = (head_sha or "").strip() or _default_head_sha()
    resolved_url = (run_url or "").strip() or None
    problems: list[str] = []
    records: list[CaseRecord] = []
    records_by_id: dict[str, list[CaseRecord]] = {}

    total_suites = 0
    total_failures = 0
    total_errors = 0
    total_skipped = 0
    total_time = 0.0
    xml_files: list[Path] = []
    failed_cases: list[str] = []
    errored_cases: list[str] = []
    skipped_cases: list[str] = []
    wrong_phase_cases: list[str] = []
    suite_errors: list[str] = []

    if verify_checkout_head:
        head_problem = _check_checkout_head(resolved_sha)
        if head_problem is not None:
            problems.append(head_problem)

    if not junit_dir.is_dir():
        problems.append(f"JUnit directory does not exist: {junit_dir}")
    else:
        xml_files = sorted(path for path in junit_dir.rglob("*.xml") if path.is_file())
        if not xml_files:
            problems.append(f"No JUnit XML files found under {junit_dir}")

    for xml_path in xml_files:
        rel_path_obj = xml_path.relative_to(junit_dir)
        rel_path = rel_path_obj.as_posix()
        rel_parts = rel_path_obj.parts
        phase = rel_parts[0] if len(rel_parts) >= 2 and rel_parts[0] in PHASE_METHODS else None
        if phase is None:
            msg = f"{rel_path}: XML report must live under one of {', '.join(PHASE_METHODS)}"
            suite_errors.append(msg)
            problems.append(msg)
        try:
            tree = ET.parse(xml_path)
            suites = _iter_suites(tree.getroot(), rel_path)
        except (ET.ParseError, OSError, ValueError) as exc:
            msg = f"Failed to parse {rel_path}: {exc}"
            suite_errors.append(msg)
            problems.append(msg)
            continue

        if not suites:
            msg = f"{rel_path}: contains zero <testsuite> elements"
            suite_errors.append(msg)
            problems.append(msg)
            continue

        for suite in suites:
            total_suites += 1
            suite_name = suite.attrib.get("name") or xml_path.stem
            try:
                attr_tests = _parse_int(suite.attrib.get("tests"), "tests", rel_path)
                attr_failures = _parse_int(suite.attrib.get("failures"), "failures", rel_path)
                attr_errors = _parse_int(suite.attrib.get("errors"), "errors", rel_path)
                attr_skipped = _parse_int(suite.attrib.get("skipped"), "skipped", rel_path)
                suite_time = _parse_float(suite.attrib.get("time"), "time", rel_path)
            except ValueError as exc:
                msg = str(exc)
                suite_errors.append(msg)
                problems.append(msg)
                continue

            suite_case_failures = 0
            suite_case_errors = 0
            suite_case_skipped = 0
            suite_case_count = 0

            for child in suite:
                if _local_tag(child) != "testcase":
                    continue
                suite_case_count += 1
                classname = (child.attrib.get("classname") or suite_name).strip()
                method = (child.attrib.get("name") or "").strip()
                case_id = f"{classname}#{method}"
                try:
                    case_time = _parse_float(child.attrib.get("time"), "time", rel_path)
                except ValueError as exc:
                    msg = f"{rel_path} ({case_id}): {exc}"
                    suite_errors.append(msg)
                    problems.append(msg)
                    case_time = 0.0
                expected_phase = METHOD_EXPECTED_PHASE.get(case_id)
                if phase is not None and expected_phase is not None and phase != expected_phase:
                    wrong_phase_cases.append(
                        f"{case_id} [{rel_path}] (expected {expected_phase}, found {phase})"
                    )
                status, detail = _case_outcome(child)
                if status == "failed":
                    suite_case_failures += 1
                    failed_cases.append(f"{case_id} [{rel_path}]")
                elif status == "error":
                    suite_case_errors += 1
                    errored_cases.append(f"{case_id} [{rel_path}]")
                elif status == "skipped":
                    suite_case_skipped += 1
                    skipped_cases.append(f"{case_id} [{rel_path}]")

                record = CaseRecord(
                    case_id=case_id,
                    status=status,
                    time_seconds=case_time,
                    source=rel_path,
                    detail=detail,
                )
                records.append(record)
                records_by_id.setdefault(case_id, []).append(record)

            eff_failures = max(attr_failures, suite_case_failures)
            eff_errors = max(attr_errors, suite_case_errors)
            eff_skipped = max(attr_skipped, suite_case_skipped)
            total_failures += eff_failures
            total_errors += eff_errors
            total_skipped += eff_skipped
            total_time += suite_time

            if attr_failures > 0 and attr_failures > suite_case_failures:
                msg = (
                    f"{rel_path}: testsuite '{suite_name}' reports failures={attr_failures} "
                    f"with only {suite_case_failures} <failure> testcase element(s)"
                )
                suite_errors.append(msg)
                problems.append(msg)
            if attr_errors > 0 and attr_errors > suite_case_errors:
                msg = (
                    f"{rel_path}: testsuite '{suite_name}' reports errors={attr_errors} "
                    f"with only {suite_case_errors} <error> testcase element(s)"
                )
                suite_errors.append(msg)
                problems.append(msg)
            if attr_skipped > 0 and attr_skipped > suite_case_skipped:
                msg = (
                    f"{rel_path}: testsuite '{suite_name}' reports skipped={attr_skipped} "
                    f"with only {suite_case_skipped} <skipped> testcase element(s)"
                )
                suite_errors.append(msg)
                problems.append(msg)
            if attr_tests != suite_case_count:
                msg = (
                    f"{rel_path}: testsuite '{suite_name}' reports tests={attr_tests} "
                    f"but contains {suite_case_count} <testcase> element(s)"
                )
                suite_errors.append(msg)
                problems.append(msg)

    counts = Counter(record.case_id for record in records)
    missing_methods = [method for method in REQUIRED_METHODS if counts[method] == 0]
    duplicate_methods = sorted(method for method, count in counts.items() if count > 1)
    unexpected_methods = sorted(method for method in counts if method not in REQUIRED_METHOD_SET)

    if junit_dir.is_dir() and xml_files and total_suites == 0:
        problems.append("Zero <testsuite> elements were parsed across discovered XML files")
    if junit_dir.is_dir() and xml_files and not records:
        problems.append("Zero <testcase> elements were parsed across discovered XML files")
    if missing_methods:
        problems.append(f"Missing required method(s) ({len(missing_methods)}): {', '.join(missing_methods)}")
    if duplicate_methods:
        dup_desc = ", ".join(f"{method} (x{counts[method]})" for method in duplicate_methods)
        problems.append(f"Duplicate method execution(s) ({len(duplicate_methods)}): {dup_desc}")
    if unexpected_methods:
        problems.append(f"Unexpected method(s) ({len(unexpected_methods)}): {', '.join(unexpected_methods)}")
    if wrong_phase_cases:
        problems.append(f"Wrong-phase method(s) ({len(wrong_phase_cases)}): {', '.join(wrong_phase_cases)}")
    if failed_cases:
        problems.append(f"Failed testcase(s) ({len(failed_cases)}): {', '.join(failed_cases)}")
    if errored_cases:
        problems.append(f"Errored testcase(s) ({len(errored_cases)}): {', '.join(errored_cases)}")
    if skipped_cases:
        problems.append(f"Skipped testcase(s) ({len(skipped_cases)}): {', '.join(skipped_cases)}")
    if total_failures > 0 and not failed_cases:
        problems.append(f"Suite-level failures detected: {total_failures}")
    if total_errors > 0 and not errored_cases:
        problems.append(f"Suite-level errors detected: {total_errors}")
    if total_skipped > 0 and not skipped_cases:
        problems.append(f"Suite-level skipped count detected: {total_skipped}")

    scenarios_out: list[dict] = []
    passed_required = 0
    for scenario_name, methods in REQUIRED_SCENARIOS:
        method_rows: list[dict] = []
        for method in methods:
            hits = records_by_id.get(method, [])
            if not hits:
                status = "missing"
                duration = 0.0
                sources: list[str] = []
            else:
                duration = round(sum(item.time_seconds for item in hits), 3)
                sources = [item.source for item in hits]
                statuses = {item.status for item in hits}
                if "error" in statuses:
                    base_status = "error"
                elif "failed" in statuses:
                    base_status = "failed"
                elif "skipped" in statuses:
                    base_status = "skipped"
                else:
                    base_status = "passed"
                if len(hits) > 1:
                    status = f"duplicate ({base_status})"
                else:
                    status = base_status
                    if base_status == "passed":
                        passed_required += 1
            method_rows.append(
                {
                    "method": method,
                    "status": status,
                    "count": len(hits),
                    "timeSeconds": duration,
                    "sources": sources,
                }
            )
        scenarios_out.append({"scenario": scenario_name, "methods": method_rows})

    summary = {
        "junitDir": str(junit_dir),
        "headSha": resolved_sha,
        "runUrl": resolved_url,
        "passed": len(problems) == 0,
        "xmlFiles": len(xml_files),
        "suites": total_suites,
        "testCases": len(records),
        "requiredCount": len(REQUIRED_METHODS),
        "passedRequiredCount": passed_required,
        "failures": total_failures,
        "errors": total_errors,
        "skipped": total_skipped,
        "timeSeconds": round(total_time, 3),
        "scenarios": scenarios_out,
        "missingMethods": missing_methods,
        "duplicateMethods": [
            {"method": method, "count": counts[method]} for method in duplicate_methods
        ],
        "unexpectedMethods": unexpected_methods,
        "wrongPhaseCases": wrong_phase_cases,
        "failedCases": failed_cases,
        "erroredCases": errored_cases,
        "skippedCases": skipped_cases,
        "suiteErrors": suite_errors,
        "problems": problems,
    }
    return summary, problems


def render_markdown_summary(summary: dict) -> str:
    """Render a concise Markdown summary table for API 34 acceptance results."""
    verdict = "PASS" if summary["passed"] else "FAIL"
    lines = [
        f"### API 34 Connected Acceptance Summary ({verdict})",
        "",
        f"- Head SHA: `{summary['headSha']}`",
    ]
    if summary.get("runUrl"):
        lines.append(f"- Run URL: {summary['runUrl']}")
    lines.extend(
        [
            f"- Required methods passed: {summary['passedRequiredCount']}/{summary['requiredCount']}",
            (
                f"- Totals: {summary['xmlFiles']} XML files, {summary['suites']} suites, "
                f"{summary['testCases']} test cases, {summary['failures']} failures, "
                f"{summary['errors']} errors, {summary['skipped']} skipped, "
                f"{summary['timeSeconds']:.2f}s"
            ),
            "",
            "| Scenario | Method | Status | Duration (s) | Source |",
            "| --- | --- | --- | ---: | --- |",
        ]
    )
    for scenario in summary["scenarios"]:
        scenario_name = scenario["scenario"]
        for entry in scenario["methods"]:
            source = ", ".join(entry["sources"]) if entry["sources"] else "-"
            lines.append(
                f"| {scenario_name} | `{entry['method']}` | {entry['status'].upper()} | "
                f"{entry['timeSeconds']:.3f} | {source} |"
            )

    diagnostics: list[tuple[str, list[str]]] = [
        ("Missing methods", summary["missingMethods"]),
        (
            "Duplicate methods",
            [f"{item['method']} (x{item['count']})" for item in summary["duplicateMethods"]],
        ),
        ("Unexpected methods", summary["unexpectedMethods"]),
        ("Wrong-phase methods", summary["wrongPhaseCases"]),
        ("Failed cases", summary["failedCases"]),
        ("Errored cases", summary["erroredCases"]),
        ("Skipped cases", summary["skippedCases"]),
        ("Suite/XML errors", summary["suiteErrors"]),
    ]
    active_diag = [(label, items) for label, items in diagnostics if items]
    if active_diag:
        lines.extend(["", "#### Diagnostics", ""])
        for label, items in active_diag:
            lines.append(f"- **{label}**: {', '.join(f'`{item}`' for item in items)}")

    return "\n".join(lines) + "\n"


def _write_summary(markdown: str, target: str | None) -> None:
    if target is None:
        return
    if target:
        out_path = Path(target)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(markdown, encoding="utf-8", newline="\n")
        return
    step_summary = os.environ.get("GITHUB_STEP_SUMMARY", "").strip()
    if step_summary:
        out_path = Path(step_summary)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        with out_path.open("a", encoding="utf-8", newline="\n") as handle:
            handle.write(markdown)
    else:
        sys.stdout.write(markdown)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--junit-dir",
        type=Path,
        required=True,
        help="Root directory containing Gradle connected-test JUnit XML reports",
    )
    parser.add_argument(
        "--head-sha",
        default=None,
        help="Commit SHA under test (defaults to GITHUB_SHA or git rev-parse HEAD)",
    )
    parser.add_argument(
        "--verify-checkout-head",
        action="store_true",
        help="Verify git rev-parse HEAD matches --head-sha",
    )
    parser.add_argument(
        "--run-url",
        default=None,
        help="Optional direct CI run URL included in the summary",
    )
    parser.add_argument(
        "--json",
        type=Path,
        default=None,
        help="Optional JSON report output path",
    )
    parser.add_argument(
        "--summary",
        nargs="?",
        const="",
        default=None,
        metavar="PATH",
        help="Optional Markdown summary output path (omit PATH for GITHUB_STEP_SUMMARY or stdout)",
    )
    args = parser.parse_args(argv)

    summary, problems = verify_api34_acceptance(
        junit_dir=args.junit_dir,
        head_sha=args.head_sha,
        run_url=args.run_url,
        verify_checkout_head=args.verify_checkout_head,
    )
    markdown = render_markdown_summary(summary)

    if args.json is not None:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(summary, indent=2, ensure_ascii=False) + "\n", encoding="utf-8", newline="\n")

    _write_summary(markdown, args.summary)

    if args.summary is None or (args.summary == "" and os.environ.get("GITHUB_STEP_SUMMARY", "").strip()):
        print(
            f"API 34 acceptance: {'PASS' if not problems else 'FAIL'} "
            f"({summary['passedRequiredCount']}/{summary['requiredCount']} required methods, "
            f"{summary['xmlFiles']} XML files, {summary['timeSeconds']:.2f}s)"
        )

    if problems:
        for problem in problems:
            print(f"ERROR: {problem}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
