#!/usr/bin/env python3
"""Run the 3-phase Android 14 (API 34) emulator acceptance sequence cleanly.

Invoked as a single line inside ``reactivecircus/android-emulator-runner@v2``
to avoid multiline shell quoting and ``SIGPIPE`` issues while deriving the
base/target ``versionCode`` dynamically from ``app/build.gradle.kts``.
"""

from __future__ import annotations

import argparse
import re
import shutil
import subprocess
import sys
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from ci_verify_api34_acceptance import (  # noqa: E402
    CORE_METHODS,
    PHASE_1_DIR,
    PHASE_1_METHOD,
    PHASE_2_DIR,
    PHASE_2_METHOD,
    PHASE_3_DIR,
    SHA40_RE,
)

APP_PACKAGE = "app.hermes.android.debug"
VERSION_CODE_RE = re.compile(r"^\s*versionCode\s*=\s*(\d+)\s*$", re.MULTILINE)
TIMINGS_REL = "build/ci-reports/timings-api34.jsonl"
JUNIT_ROOT_REL = Path("build/ci-reports/api34-junit")
HTML_ROOT_REL = Path("build/ci-reports/api34-html")
REPORTS_DIR_REL = Path("build/ci-reports")
CONNECTED_JUNIT_REL = Path("app/build/outputs/androidTest-results/connected")
CONNECTED_HTML_REL = Path("app/build/reports/androidTests/connected")
GRADLE_FILE_REL = Path("app/build.gradle.kts")


def validate_head_sha(repo: Path, expected_sha: str | None) -> str:
    """Fail immediately unless expected_sha is a 40-char hex SHA matching HEAD."""
    candidate = (expected_sha or "").strip()
    if not SHA40_RE.fullmatch(candidate):
        raise ValueError(f"Missing or invalid --head-sha: {expected_sha!r} (expected 40-char hex SHA)")
    proc = subprocess.run(
        ["git", "-C", str(repo), "rev-parse", "HEAD"],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    if proc.returncode != 0:
        detail = proc.stderr.strip() or f"exit code {proc.returncode}"
        raise ValueError(f"git rev-parse HEAD failed: {detail}")
    actual = proc.stdout.strip()
    if not SHA40_RE.fullmatch(actual):
        raise ValueError(f"git rev-parse HEAD returned invalid SHA: {actual!r}")
    if actual.lower() != candidate.lower():
        raise ValueError(f"Checkout HEAD {actual} does not match --head-sha {candidate}")
    return actual


def parse_target_version_code(gradle_file: Path) -> int:
    """Parse the single defaultConfig versionCode from app/build.gradle.kts."""
    text = gradle_file.read_text(encoding="utf-8")
    matches = VERSION_CODE_RE.findall(text)
    if len(matches) != 1:
        raise ValueError(f"Expected exactly 1 versionCode entry in {gradle_file}, found {len(matches)}")
    target = int(matches[0])
    if target < 2:
        raise ValueError(f"Target versionCode must be >= 2 for overwrite-upgrade drill, got {target}")
    return target


def verify_installed_base_version(dumpsys_rc: int, dumpsys_stdout: str, base_version_code: int) -> bool:
    """Verify dumpsys succeeded and reports the exact base versionCode token."""
    if dumpsys_rc != 0:
        return False
    return re.search(rf"(?:^|\s)versionCode={base_version_code}(?:\s|$)", dumpsys_stdout) is not None


def _remove_path(path: Path) -> None:
    if path.is_symlink() or path.is_file():
        path.unlink()
    elif path.is_dir():
        shutil.rmtree(path)


def clear_stale_reports(repo: Path) -> None:
    """Clear previous API 34 report directories and logs before a fresh run."""
    reports_dir = repo / REPORTS_DIR_REL
    reports_dir.mkdir(parents=True, exist_ok=True)
    _remove_path(repo / JUNIT_ROOT_REL)
    _remove_path(repo / HTML_ROOT_REL)
    for log_file in sorted(reports_dir.glob("gradle-api34*.log")):
        _remove_path(log_file)
    (repo / JUNIT_ROOT_REL).mkdir(parents=True, exist_ok=True)
    (repo / HTML_ROOT_REL).mkdir(parents=True, exist_ok=True)


def clear_connected_dirs(repo: Path) -> None:
    """Clear Gradle connected test output directories before each phase."""
    _remove_path(repo / CONNECTED_JUNIT_REL)
    _remove_path(repo / CONNECTED_HTML_REL)


def copy_phase_reports(repo: Path, phase: str) -> None:
    """Copy raw connected JUnit XML and HTML reports into the phase folder."""
    junit_src = repo / CONNECTED_JUNIT_REL
    if junit_src.is_dir():
        junit_dst = repo / JUNIT_ROOT_REL / phase
        junit_dst.mkdir(parents=True, exist_ok=True)
        shutil.copytree(junit_src, junit_dst, dirs_exist_ok=True)
    html_src = repo / CONNECTED_HTML_REL
    if html_src.is_dir():
        html_dst = repo / HTML_ROOT_REL / phase
        html_dst.mkdir(parents=True, exist_ok=True)
        shutil.copytree(html_src, html_dst, dirs_exist_ok=True)


def build_phase_command(
    *,
    phase_label: str,
    log_rel: str,
    gradle_args: list[str],
    python_exe: str | None = None,
) -> list[str]:
    return [
        python_exe or sys.executable,
        "-B",
        "scripts/ci_step_summary.py",
        "run",
        "--timings",
        TIMINGS_REL,
        "--phase",
        phase_label,
        "--log",
        log_rel,
        "--",
        "./gradlew",
        ":app:connectedDebugAndroidTest",
        *gradle_args,
        "--no-daemon",
        "--build-cache",
        "--profile",
        "--console=plain",
    ]


def _concatenate_phase_logs(repo: Path) -> None:
    reports_dir = repo / REPORTS_DIR_REL
    phase_logs = sorted(reports_dir.glob("gradle-api34-p*.log"))
    if not phase_logs:
        return
    combined = reports_dir / "gradle-api34.log"
    with combined.open("wb") as out:
        for log_path in phase_logs:
            out.write(log_path.read_bytes())


def run_acceptance(repo: Path, head_sha: str | None) -> int:
    """Execute Phases 1, 2, and 3 and return 0 only if every step succeeded."""
    validate_head_sha(repo, head_sha)
    target_version_code = parse_target_version_code(repo / GRADLE_FILE_REL)
    base_version_code = target_version_code - 1

    clear_stale_reports(repo)
    overall_rc = 0

    clear_connected_dirs(repo)
    phase1_cmd = build_phase_command(
        phase_label=f"connectedDebugAndroidTest ({PHASE_1_DIR}: versionCode={base_version_code})",
        log_rel="build/ci-reports/gradle-api34-p1.log",
        gradle_args=[
            "-PgatewayAbi=x86_64",
            f"-PdebugUpgradeBaseVersionCode={base_version_code}",
            "-PincludeOverwriteUpgradeDrill=true",
            "-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true",
            f"-Pandroid.testInstrumentationRunnerArguments.expectedTargetVersionCode={target_version_code}",
            f"-Pandroid.testInstrumentationRunnerArguments.class={PHASE_1_METHOD}",
        ],
    )
    p1_rc = subprocess.run(phase1_cmd, cwd=repo, check=False).returncode
    copy_phase_reports(repo, PHASE_1_DIR)
    if p1_rc != 0:
        overall_rc = 1
    else:
        dumpsys = subprocess.run(
            ["adb", "shell", "dumpsys", "package", APP_PACKAGE],
            cwd=repo,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
        if not verify_installed_base_version(dumpsys.returncode, dumpsys.stdout, base_version_code):
            print(
                f"::error::Phase 1 did not leave versionCode={base_version_code} installed "
                f"for overwrite upgrade! (dumpsys rc={dumpsys.returncode})",
                file=sys.stderr,
            )
            overall_rc = 1
        else:
            force_stop = subprocess.run(
                ["adb", "shell", "am", "force-stop", APP_PACKAGE],
                cwd=repo,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                check=False,
            )
            if force_stop.returncode != 0:
                detail = (force_stop.stderr or force_stop.stdout).strip()
                print(
                    f"::error::Failed to force-stop {APP_PACKAGE} after Phase 1 "
                    f"(rc={force_stop.returncode}): {detail}",
                    file=sys.stderr,
                )
                overall_rc = 1
            else:
                clear_connected_dirs(repo)
                phase2_cmd = build_phase_command(
                    phase_label=(
                        f"connectedDebugAndroidTest ({PHASE_2_DIR}: "
                        f"overwrite {base_version_code}->{target_version_code})"
                    ),
                    log_rel="build/ci-reports/gradle-api34-p2.log",
                    gradle_args=[
                        "-PgatewayAbi=x86_64",
                        "-PincludeOverwriteUpgradeDrill=true",
                        f"-Pandroid.testInstrumentationRunnerArguments.class={PHASE_2_METHOD}",
                    ],
                )
                p2_rc = subprocess.run(phase2_cmd, cwd=repo, check=False).returncode
                copy_phase_reports(repo, PHASE_2_DIR)
                if p2_rc != 0:
                    overall_rc = 1

    clear_connected_dirs(repo)
    phase3_cmd = build_phase_command(
        phase_label=f"connectedDebugAndroidTest ({PHASE_3_DIR}: 5 scenarios + InstallationTest)",
        log_rel="build/ci-reports/gradle-api34-p3.log",
        gradle_args=[
            "-PgatewayAbi=x86_64",
            f"-Pandroid.testInstrumentationRunnerArguments.class={','.join(CORE_METHODS)}",
        ],
    )
    p3_rc = subprocess.run(phase3_cmd, cwd=repo, check=False).returncode
    copy_phase_reports(repo, PHASE_3_DIR)
    if p3_rc != 0:
        overall_rc = 1

    _concatenate_phase_logs(repo)
    return overall_rc


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--head-sha",
        required=True,
        help="Expected 40-char commit SHA matching git rev-parse HEAD",
    )
    parser.add_argument(
        "--repo",
        type=Path,
        default=Path("."),
        help="Repository root directory (defaults to current working directory)",
    )
    args = parser.parse_args(argv)
    try:
        return run_acceptance(args.repo.resolve(), args.head_sha)
    except (OSError, ValueError) as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
