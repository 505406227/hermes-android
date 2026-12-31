#!/usr/bin/env python3
"""Record per-phase CI timings and append concise Markdown reports to GITHUB_STEP_SUMMARY."""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from collections import Counter
from html.parser import HTMLParser
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ci_verify_junit import collect_junit_summary

ACTIONABLE_RE = re.compile(r"([0-9]{1,9}) actionable tasks?[:：](.*)")
BUILD_RESULT_RE = re.compile(r"^(BUILD (?:SUCCESSFUL|FAILED|CANCELLED|CANCELED)(?: in .+)?)$")
DURATION_RE = re.compile(r"^(?:(\d+)h)?(?:(\d+)m)?(?:(\d+(?:\.\d+)?)s)?(?:(\d+(?:\.\d+)?)ms)?$")
SUMMARY_PHASES = {
    "Total Build Time",
    "Startup",
    "Settings and buildSrc",
    "Loading Projects",
    "Configuring Projects",
    "Task Execution",
}


def format_duration(seconds: float) -> str:
    if seconds < 60:
        return f"{seconds:.1f}s"
    minutes, rem = divmod(seconds, 60)
    if minutes < 60:
        return f"{int(minutes)}m {rem:04.1f}s"
    hours, minutes = divmod(minutes, 60)
    return f"{int(hours)}h {int(minutes)}m {rem:04.1f}s"


def parse_gradle_duration(text: str) -> float | None:
    cleaned = text.strip().replace(" ", "")
    if not cleaned:
        return None
    match = DURATION_RE.match(cleaned)
    if not match or not any(match.groups()):
        return None
    hours, mins, secs, ms = match.groups()
    total = 0.0
    if hours:
        total += int(hours) * 3600.0
    if mins:
        total += int(mins) * 60.0
    if secs:
        total += float(secs)
    if ms:
        total += float(ms) / 1000.0
    return total


class _TableParser(HTMLParser):
    """Extract plain-text rows from HTML tables in Gradle --profile reports."""

    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.rows: list[list[str]] = []
        self._in_cell = False
        self._current_row: list[str] | None = None
        self._current_cell: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag == "tr":
            self._current_row = []
        elif tag in ("td", "th") and self._current_row is not None:
            self._in_cell = True
            self._current_cell = []

    def handle_data(self, data: str) -> None:
        if self._in_cell:
            self._current_cell.append(data)

    def handle_endtag(self, tag: str) -> None:
        if tag in ("td", "th") and self._in_cell and self._current_row is not None:
            text = " ".join("".join(self._current_cell).split())
            self._current_row.append(text)
            self._in_cell = False
        elif tag == "tr" and self._current_row is not None:
            if any(self._current_row):
                self.rows.append(self._current_row)
            self._current_row = None


def cache_share(footer: str) -> float | None:
    """Gradle can repeat progress lines and prints lifecycle tasks without actions."""
    match = ACTIONABLE_RE.fullmatch(footer)
    if not match:
        return None
    counts = {}
    for part in re.split("[,，]", match[2]):
        field = re.fullmatch(r"([0-9]{1,9}) (executed|from cache|up-to-date)", part.strip())
        if not field or field[2] in counts:
            return None
        counts[field[2]] = int(field[1])
    if sum(counts.values()) != int(match[1]):
        return None
    cached = counts.get("from cache", 0)
    denominator = counts.get("executed", 0) + cached
    return 100.0 * cached / denominator if denominator else None


def parse_gradle_log(log_path: Path) -> dict:
    footer = result = last_task = ""
    with log_path.open("r", encoding="utf-8", errors="replace") as handle:
        for raw_line in handle:
            line = raw_line.strip()
            # Plain Gradle output ends in BUILD ... followed by one aggregate footer.
            if line.startswith("> Task "):
                footer = result = ""
                last_task = line
            elif BUILD_RESULT_RE.fullmatch(line):
                if result or footer:
                    last_task = ""
                result, footer = line, ""
            elif ACTIONABLE_RE.fullmatch(line):
                footer = line
    failed = (result and not result.startswith("BUILD SUCCESSFUL")) or last_task.endswith(" FAILED")
    return {
        "cacheHitRate": None if failed else cache_share(footer),
        "actionableLine": footer,
        "buildResult": result,
        "lastTask": last_task,
    }


def parse_gradle_profile(profile_dir: Path, top_tasks: int = 10) -> dict | None:
    if not profile_dir.is_dir():
        return None
    reports = sorted(profile_dir.glob("profile-*.html"))
    if not reports:
        return None
    latest = reports[-1]
    parser = _TableParser()
    parser.feed(latest.read_text(encoding="utf-8", errors="replace"))

    phases: list[tuple[str, str]] = []
    seen_phases: set[str] = set()
    tasks: list[tuple[str, float, str]] = []

    for row in parser.rows:
        if len(row) >= 2 and row[0] in SUMMARY_PHASES and row[0] not in seen_phases:
            if parse_gradle_duration(row[1]) is not None:
                phases.append((row[0], row[1]))
                seen_phases.add(row[0])
        # Only Task Execution has three cells. Configuration rows also start with a project path.
        if len(row) == 3 and row[0].startswith(":"):
            result = row[2].strip()
            if result.lower() == "(total)":
                continue
            duration = parse_gradle_duration(row[1])
            if duration is not None:
                tasks.append((row[0], duration, result or "EXECUTED"))

    tasks.sort(key=lambda item: (-item[1], item[0]))
    return {
        "file": latest.name,
        "phases": phases,
        "slowestTasks": tasks[:top_tasks],
    }


def parse_lint_xml(lint_xml: Path) -> dict:
    tree = ET.parse(lint_xml)
    root = tree.getroot()
    severities = Counter()
    issue_ids = Counter()
    for issue in root.iter():
        if issue.tag.rsplit("}", 1)[-1] != "issue":
            continue
        severity = (issue.attrib.get("severity") or "unknown").lower()
        severities[severity] += 1
        issue_id = issue.attrib.get("id") or "unknown"
        if severity in ("fatal", "error", "warning"):
            issue_ids[f"{issue_id} ({severity})"] += 1
    return {
        "errors": severities["error"] + severities["fatal"],
        "warnings": severities["warning"],
        "info": severities["information"] + severities["informational"] + severities["hint"],
        "total": sum(severities.values()),
        "topIssues": issue_ids.most_common(5),
    }


def parse_abi_json(abi_json: Path) -> dict:
    data = json.loads(abi_json.read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        return {"raw": str(type(data).__name__)}
    size_bytes = data.get("bytes")
    size_mib = (size_bytes / (1024 * 1024)) if isinstance(size_bytes, (int, float)) else None
    webrtc = data.get("webrtc") if isinstance(data.get("webrtc"), dict) else {}
    return {
        "sizeMiB": size_mib,
        "allElfs": data.get("all"),
        "example4KCount": len(data.get("example4K", [])) if isinstance(data.get("example4K"), list) else None,
        "webrtcArch": webrtc.get("arch"),
        "webrtcOffsets16K": webrtc.get("offsets16K"),
    }


def cmd_run(args: argparse.Namespace) -> int:
    command = list(args.command)
    if command and command[0] == "--":
        command = command[1:]
    if not command:
        print("ERROR: missing command after --", file=sys.stderr)
        return 2

    args.timings.parent.mkdir(parents=True, exist_ok=True)
    log_handle = None
    if args.log is not None:
        args.log.parent.mkdir(parents=True, exist_ok=True)
        log_handle = args.log.open("wb")

    start = time.monotonic()
    rc = 1
    try:
        proc = subprocess.Popen(
            command,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
        )
        assert proc.stdout is not None
        out_stream = getattr(sys.stdout, "buffer", None)
        for chunk in iter(proc.stdout.readline, b""):
            if out_stream is not None:
                out_stream.write(chunk)
                out_stream.flush()
            else:
                sys.stdout.write(chunk.decode("utf-8", errors="replace"))
                sys.stdout.flush()
            if log_handle is not None:
                log_handle.write(chunk)
                log_handle.flush()
        rc = proc.wait()
    except FileNotFoundError as exc:
        print(f"ERROR: command not found: {exc}", file=sys.stderr)
        rc = 127
    finally:
        elapsed = time.monotonic() - start
        if log_handle is not None:
            log_handle.close()
        record = {
            "phase": args.phase,
            "seconds": round(elapsed, 3),
            "returncode": rc,
        }
        with args.timings.open("a", encoding="utf-8") as handle:
            handle.write(json.dumps(record, ensure_ascii=False) + "\n")
    return rc


def build_summary_markdown(args: argparse.Namespace, *, echo_profile: bool = False) -> str:
    lines: list[str] = [f"### {args.title}", ""]

    if args.timings is not None and args.timings.is_file():
        records = []
        for raw in args.timings.read_text(encoding="utf-8", errors="replace").splitlines():
            raw = raw.strip()
            if raw:
                try:
                    records.append(json.loads(raw))
                except json.JSONDecodeError:
                    continue
        if records:
            lines.extend(["| Phase | Status | Duration |", "| --- | --- | --- |"])
            total = 0.0
            for rec in records:
                sec = float(rec.get("seconds", 0.0))
                total += sec
                status = "pass" if rec.get("returncode") == 0 else f"fail ({rec.get('returncode')})"
                lines.append(f"| {rec.get('phase', 'step')} | {status} | {format_duration(sec)} |")
            lines.append(f"| **Total** | | **{format_duration(total)}** |")
            lines.append("")

    if args.gradle_log is not None and args.gradle_log.is_file():
        try:
            gstats = parse_gradle_log(args.gradle_log)
            lines.append("#### Gradle Task & Build Cache Stats")
            if gstats["buildResult"]:
                lines.append(f"- {gstats['buildResult']}")
            if gstats["actionableLine"]:
                lines.append(f"- {gstats['actionableLine']}")
            elif gstats["lastTask"]:
                lines.append(f"- Last task output: `{gstats['lastTask']}`")
            if gstats["cacheHitRate"] is not None:
                lines.append(f"- From cache / (executed + from cache): **{gstats['cacheHitRate']:.1f}%**")
            lines.append("")
        except OSError as exc:
            lines.extend([f"- Could not parse Gradle log: {exc}", ""])

    if args.profile_dir is not None and args.profile_dir.is_dir():
        try:
            profile = parse_gradle_profile(args.profile_dir)
            if profile is not None:
                lines.append(f"#### Gradle Profile (`{profile['file']}`)")
                if profile["phases"]:
                    lines.extend(["| Gradle Phase | Duration |", "| --- | --- |"])
                    for name, duration in profile["phases"]:
                        lines.append(f"| {name} | {duration} |")
                    lines.append("")
                if profile["slowestTasks"]:
                    lines.extend(["| Slowest Task | Duration | Outcome |", "| --- | --- | --- |"])
                    if echo_profile:
                        print("Gradle profile: " + ", ".join(
                            f"{name} {format_duration(duration)} {outcome}"
                            for name, duration, outcome in profile["slowestTasks"]
                        ))
                    for name, duration, outcome in profile["slowestTasks"]:
                        lines.append(f"| `{name}` | {format_duration(duration)} | {outcome} |")
                    lines.append("")
        except OSError as exc:
            lines.extend([f"- Could not parse Gradle profile: {exc}", ""])

    junit_data = None
    if args.junit_json is not None and args.junit_json.is_file():
        try:
            junit_data = json.loads(args.junit_json.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as exc:
            lines.extend([f"- Could not parse JUnit summary JSON: {exc}", ""])
    elif args.junit_dir is not None and args.junit_dir.is_dir() and any(args.junit_dir.glob("*.xml")):
        try:
            junit_data, _ = collect_junit_summary(args.junit_dir, top=5)
        except ValueError as exc:
            lines.extend([f"- Could not parse JUnit XML reports: {exc}", ""])

    if isinstance(junit_data, dict) and "tests" in junit_data:
        lines.append("#### Unit Tests (JUnit)")
        lines.append(
            f"- {junit_data['suites']} suites, {junit_data['tests']} tests, "
            f"{junit_data['failures']} failures, {junit_data['errors']} errors, "
            f"{junit_data['skipped']} skipped ({junit_data['timeSeconds']:.2f}s)"
        )
        slowest = junit_data.get("slowestSuites") or []
        if slowest:
            lines.append("- Slowest suites: " + ", ".join(
                f"`{item['name']}` ({item['timeSeconds']:.2f}s)" for item in slowest[:5]
            ))
        lines.append("")

    if args.lint_xml is not None and args.lint_xml.is_file():
        try:
            lint = parse_lint_xml(args.lint_xml)
            lines.append("#### Android Lint")
            lines.append(
                f"- Errors/Fatal: **{lint['errors']}**, Warnings: **{lint['warnings']}**, "
                f"Info/Hint: {lint['info']}, Total issues: {lint['total']}"
            )
            if lint["topIssues"]:
                lines.append(
                    "- Top issues: "
                    + ", ".join(f"`{issue_id}` x{count}" for issue_id, count in lint["topIssues"])
                )
            lines.append("")
        except (ET.ParseError, OSError) as exc:
            lines.extend([f"- Could not parse lint XML: {exc}", ""])

    if args.abi_json is not None and args.abi_json.is_file():
        try:
            abi = parse_abi_json(args.abi_json)
            lines.append("#### APK ABI Verification")
            parts = []
            if abi.get("sizeMiB") is not None:
                parts.append(f"size={abi['sizeMiB']:.1f} MiB")
            if abi.get("allElfs") is not None:
                parts.append(f"ELFs={abi['allElfs']}")
            if abi.get("example4KCount") is not None:
                parts.append(f"4K-aligned-examples={abi['example4KCount']}")
            if abi.get("webrtcArch") is not None:
                parts.append(f"webrtcArch={abi['webrtcArch']}")
            if abi.get("webrtcOffsets16K") is not None:
                parts.append(f"webrtc16K={abi['webrtcOffsets16K']}")
            lines.append("- " + (", ".join(parts) if parts else f"Recorded `{args.abi_json.name}`"))
            lines.append("")
        except (OSError, json.JSONDecodeError) as exc:
            lines.extend([f"- Could not parse ABI JSON: {exc}", ""])

    return "\n".join(lines).rstrip() + "\n"


def cmd_summarize(args: argparse.Namespace) -> int:
    out_path = args.out
    if out_path is None:
        env_summary = os.environ.get("GITHUB_STEP_SUMMARY", "").strip()
        if env_summary:
            out_path = Path(env_summary)

    markdown = build_summary_markdown(args, echo_profile=args.out is None and out_path is not None)
    if out_path is None:
        sys.stdout.write(markdown)
    else:
        out_path.parent.mkdir(parents=True, exist_ok=True)
        with out_path.open("a", encoding="utf-8") as handle:
            handle.write(markdown + "\n")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="subcommand", required=True)

    run_parser = sub.add_parser("run", help="Run a command, stream output, and record wall-clock timing")
    run_parser.add_argument("--timings", type=Path, required=True)
    run_parser.add_argument("--phase", required=True)
    run_parser.add_argument("--log", type=Path, default=None)
    run_parser.add_argument("command", nargs=argparse.REMAINDER)
    run_parser.set_defaults(func=cmd_run)

    sum_parser = sub.add_parser("summarize", help="Append Markdown summary to GITHUB_STEP_SUMMARY")
    sum_parser.add_argument("--title", required=True)
    sum_parser.add_argument("--timings", type=Path, default=None)
    sum_parser.add_argument("--gradle-log", type=Path, default=None)
    sum_parser.add_argument("--profile-dir", type=Path, default=None)
    sum_parser.add_argument("--lint-xml", type=Path, default=None)
    sum_parser.add_argument("--junit-json", type=Path, default=None)
    sum_parser.add_argument("--junit-dir", type=Path, default=None)
    sum_parser.add_argument("--abi-json", type=Path, default=None)
    sum_parser.add_argument("--out", type=Path, default=None)
    sum_parser.set_defaults(func=cmd_summarize)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
