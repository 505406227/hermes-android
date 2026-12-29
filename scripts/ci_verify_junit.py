#!/usr/bin/env python3
"""Verify JUnit XML unit-test results produced by Gradle test tasks.

Fails with a non-zero exit code when:
- the results directory is missing or contains no XML report files,
- any XML report is malformed or lacks testsuite/testsuites roots,
- zero test cases ran across all suites,
- any failure, error, or skipped test count is greater than zero.
"""

from __future__ import annotations

import argparse
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path


def _parse_int(value: str | None, field: str, path: Path) -> int:
    if value is None or value == "":
        return 0
    try:
        parsed = int(value)
    except ValueError as exc:
        raise ValueError(f"{path.name}: invalid integer for {field}={value!r}") from exc
    if parsed < 0:
        raise ValueError(f"{path.name}: negative value for {field}={parsed}")
    return parsed


def _parse_float(value: str | None, field: str, path: Path) -> float:
    if value is None or value == "":
        return 0.0
    try:
        parsed = float(value)
    except ValueError as exc:
        raise ValueError(f"{path.name}: invalid float for {field}={value!r}") from exc
    return max(0.0, parsed)


def _iter_suites(root: ET.Element, path: Path) -> list[ET.Element]:
    tag = root.tag.rsplit("}", 1)[-1]
    if tag == "testsuite":
        return [root]
    if tag == "testsuites":
        return [elem for elem in root.iter() if elem.tag.rsplit("}", 1)[-1] == "testsuite"]
    raise ValueError(f"{path.name}: unexpected root element <{tag}>")


def collect_junit_summary(results_dir: Path, top: int = 10) -> tuple[dict, list[str]]:
    """Parse all JUnit XML reports in results_dir and return (summary, problems)."""
    problems: list[str] = []
    summary: dict = {
        "resultsDir": str(results_dir),
        "xmlFiles": 0,
        "suites": 0,
        "tests": 0,
        "failures": 0,
        "errors": 0,
        "skipped": 0,
        "timeSeconds": 0.0,
        "slowestSuites": [],
        "failedCases": [],
        "skippedCases": [],
        "problems": problems,
    }

    if not results_dir.is_dir():
        problems.append(f"JUnit results directory does not exist: {results_dir}")
        return summary, problems

    xml_files = sorted(results_dir.glob("*.xml"))
    summary["xmlFiles"] = len(xml_files)
    if not xml_files:
        problems.append(f"No JUnit XML report files found in {results_dir}")
        return summary, problems

    suites_list: list[dict] = []
    failed_cases: list[str] = []
    skipped_cases: list[str] = []
    total_tests = 0
    total_failures = 0
    total_errors = 0
    total_skipped = 0
    total_time = 0.0

    for xml_path in xml_files:
        try:
            tree = ET.parse(xml_path)
            suites = _iter_suites(tree.getroot(), xml_path)
        except (ET.ParseError, OSError, ValueError) as exc:
            problems.append(f"Failed to parse {xml_path.name}: {exc}")
            continue

        if not suites:
            problems.append(f"{xml_path.name}: contains no <testsuite> elements")
            continue

        for suite in suites:
            name = suite.attrib.get("name") or xml_path.stem
            attr_tests = _parse_int(suite.attrib.get("tests"), "tests", xml_path)
            attr_failures = _parse_int(suite.attrib.get("failures"), "failures", xml_path)
            attr_errors = _parse_int(suite.attrib.get("errors"), "errors", xml_path)
            attr_skipped = _parse_int(suite.attrib.get("skipped"), "skipped", xml_path)
            suite_time = _parse_float(suite.attrib.get("time"), "time", xml_path)

            case_count = 0
            case_failures = 0
            case_errors = 0
            case_skipped = 0
            for child in suite:
                if child.tag.rsplit("}", 1)[-1] != "testcase":
                    continue
                case_count += 1
                case_label = f"{child.attrib.get('classname') or name}#{child.attrib.get('name') or 'unknown'}"
                for outcome in child:
                    outcome_tag = outcome.tag.rsplit("}", 1)[-1]
                    if outcome_tag == "failure":
                        case_failures += 1
                        failed_cases.append(f"{case_label} (failure)")
                    elif outcome_tag == "error":
                        case_errors += 1
                        failed_cases.append(f"{case_label} (error)")
                    elif outcome_tag == "skipped":
                        case_skipped += 1
                        skipped_cases.append(case_label)

            # Use the stricter count so mismatched suite attributes cannot hide outcomes.
            suite_tests = max(attr_tests, case_count)
            suite_failures = max(attr_failures, case_failures)
            suite_errors = max(attr_errors, case_errors)
            suite_skipped = max(attr_skipped, case_skipped)

            total_tests += suite_tests
            total_failures += suite_failures
            total_errors += suite_errors
            total_skipped += suite_skipped
            total_time += suite_time
            suites_list.append(
                {
                    "name": name,
                    "tests": suite_tests,
                    "failures": suite_failures,
                    "errors": suite_errors,
                    "skipped": suite_skipped,
                    "timeSeconds": round(suite_time, 3),
                }
            )

    suites_list.sort(key=lambda item: (-item["timeSeconds"], item["name"]))
    summary["suites"] = len(suites_list)
    summary["tests"] = total_tests
    summary["failures"] = total_failures
    summary["errors"] = total_errors
    summary["skipped"] = total_skipped
    summary["timeSeconds"] = round(total_time, 3)
    summary["slowestSuites"] = suites_list[: max(0, top)]
    summary["failedCases"] = failed_cases[:25]
    summary["skippedCases"] = skipped_cases[:25]

    if len(suites_list) == 0:
        problems.append("Zero JUnit test suites were parsed")
    if total_tests == 0:
        problems.append("Zero unit tests ran (tests=0)")
    if total_failures > 0:
        problems.append(f"Unit test failures detected: {total_failures}")
    if total_errors > 0:
        problems.append(f"Unit test errors detected: {total_errors}")
    if total_skipped > 0:
        problems.append(f"Skipped unit tests detected: {total_skipped}")

    return summary, problems


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results_dir", type=Path, help="Directory containing Gradle JUnit XML files")
    parser.add_argument("--json", type=Path, default=None, help="Optional JSON output path")
    parser.add_argument("--top", type=int, default=10, help="Number of slowest suites to report")
    args = parser.parse_args(argv)

    try:
        summary, problems = collect_junit_summary(args.results_dir, top=args.top)
    except ValueError as exc:
        summary = {"resultsDir": str(args.results_dir), "problems": [str(exc)]}
        problems = [str(exc)]

    if args.json is not None:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")

    if "tests" in summary:
        print(
            f"JUnit summary: {summary['xmlFiles']} files, {summary['suites']} suites, "
            f"{summary['tests']} tests, {summary['failures']} failures, "
            f"{summary['errors']} errors, {summary['skipped']} skipped, "
            f"{summary['timeSeconds']:.2f}s"
        )
        if summary["slowestSuites"]:
            print("Slowest suites:")
            for suite in summary["slowestSuites"]:
                print(
                    f"  - {suite['name']}: {suite['timeSeconds']:.3f}s "
                    f"({suite['tests']} tests)"
                )
        if summary["failedCases"]:
            print("Failed/errored test cases (up to 25):", file=sys.stderr)
            for label in summary["failedCases"]:
                print(f"  - {label}", file=sys.stderr)
        if summary["skippedCases"]:
            print("Skipped test cases (up to 25):", file=sys.stderr)
            for label in summary["skippedCases"]:
                print(f"  - {label}", file=sys.stderr)

    if problems:
        for problem in problems:
            print(f"ERROR: {problem}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
