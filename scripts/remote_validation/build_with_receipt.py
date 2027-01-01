#!/usr/bin/env python3
"""Run a cached remote debug build and emit an authentic hermes-build-receipt-v2.

Wraps the existing `scripts/feature_audit/handoff_baseline.py collect-build-receipt`
with `--exec` so every selected validation build seals its same-run JUnit, Lint,
and APK SHA-256 evidence before any APK cleanup occurs. Never stamps a past HEAD
and never forces a clean full rebuild (clears only the leaf report/APK outputs
so Gradle restores compiled classes/DEX from its build cache and refreshes mtimes).
"""

from __future__ import annotations

import argparse
import json
import os
import shlex
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_TASKS = (
    ":app:ktlintCheck",
    ":app:reviewKtlintBaseline",
    ":app:lintReportDebug",
    "--rerun",
    ":app:lintDebug",
    ":app:packageDebug",
    "--rerun",
    ":app:assembleDebug",
    ":app:packageDebugAndroidTest",
    "--rerun",
    ":app:assembleDebugAndroidTest",
    ":app:testDebugUnitTest",
    "--rerun",
)
ROOT_CLASS = (
    "app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes/"
    "app/hermes/android/MainActivityKt.class"
)


def _compute_source_digest(repo: Path, revision: str, *, check_live: bool = True) -> str:
    sys.path.insert(0, str(ROOT / "scripts" / "feature_audit"))
    from service_inventory import source_hash

    committed = source_hash(root=repo, revision=revision)
    if check_live:
        live = source_hash(root=repo, revision=None)
        if live != committed:
            raise ValueError(
                f"Refusing to emit build receipt: live app/src digest {live[:12]} "
                f"differs from committed {revision[:8]} digest {committed[:12]} (untracked source?)"
            )
    return committed


def _verify_clean_head(repo: Path) -> str:
    sys.path.insert(0, str(ROOT / "scripts" / "feature_audit"))
    from handoff_baseline import _git_head_and_clean

    return _git_head_and_clean(repo)


def _root_last_insn_offset(repo: Path) -> int | None:
    cls = repo / ROOT_CLASS
    if not cls.is_file():
        return None
    try:
        out = subprocess.check_output(["javap", "-v", str(cls)], text=True)
    except (FileNotFoundError, subprocess.CalledProcessError):
        return None
    idx = out.find("public static final void Root(")
    if idx == -1:
        return None
    last_off: int | None = None
    for line in out[idx:].splitlines():
        stripped = line.strip()
        if stripped.startswith(("Exception table:", "LineNumberTable:", "LocalVariableTable:")):
            break
        head, sep, _rest = stripped.partition(":")
        if sep and head.isdigit():
            last_off = int(head)
    return last_off


def _print_summary(repo: Path, receipt_path: Path) -> None:
    rec = json.loads(receipt_path.read_text(encoding="utf-8"))
    js = rec["junit_summary"]
    li = rec["lint"]
    print(f"RECEIPT_PATH={receipt_path}")
    print(f"COMMIT_SHA={rec['commit_sha']}")
    print(f"SOURCE_DIGEST={rec['source_digest']}")
    print(
        f"JUNIT suites={js['suites']} tests={js['tests']} "
        f"failures={js['failures']} errors={js['errors']} skipped={js['skipped']}"
    )
    print(f"LINT errors={li['errors']} warnings={li['warnings']} hints={li['hints']}")
    print(f"ROOT_LAST_INSN_OFFSET={_root_last_insn_offset(repo)}")
    print(f"APP_APK_SHA256={rec['apks']['app_sha256']}")
    print(f"TEST_APK_SHA256={rec['apks']['test_sha256']}")
    if rec.get("junit_problems"):
        print(f"JUNIT_PROBLEMS={rec['junit_problems']}", file=sys.stderr)


def _verify_apk_zip_integrity(apk_path: Path) -> None:
    if not apk_path.is_file():
        raise ValueError(f"Missing APK for integrity check: {apk_path}")
    try:
        with zipfile.ZipFile(apk_path, "r") as zf:
            names = set(zf.namelist())
    except (zipfile.BadZipFile, OSError) as exc:
        raise ValueError(f"Corrupt or unreadable APK {apk_path.name}: {exc}") from exc
    required = ("AndroidManifest.xml", "classes.dex")
    missing = [name for name in required if name not in names]
    if missing:
        raise ValueError(f"Incomplete APK {apk_path.name}: missing {', '.join(missing)}")


def _publish_verified_receipt(
    staged_receipt: Path,
    receipt_path: Path,
    app_apk: Path,
    test_apk: Path,
) -> None:
    try:
        _verify_apk_zip_integrity(app_apk)
        _verify_apk_zip_integrity(test_apk)
        if not staged_receipt.is_file():
            raise ValueError(f"Missing staged receipt: {staged_receipt}")
        receipt_path.parent.mkdir(parents=True, exist_ok=True)
        os.replace(staged_receipt, receipt_path)
    except Exception:
        if staged_receipt.is_file():
            staged_receipt.unlink()
        raise


def _clear_leaf_outputs(
    junit_dir: Path,
    lint_xml: Path,
    app_apk: Path,
    test_apk: Path,
    repo: Path | None = None,
) -> None:
    for path in (lint_xml, app_apk, test_apk):
        if path.is_file():
            path.unlink()
    if junit_dir.is_dir():
        for xml_file in junit_dir.rglob("TEST-*.xml"):
            xml_file.unlink()
        if not any(junit_dir.iterdir()):
            shutil.rmtree(junit_dir, ignore_errors=True)
    if repo is not None:
        for rel in (
            "app/build/intermediates/incremental/packageDebug",
            "app/build/intermediates/incremental/packageDebugAndroidTest",
        ):
            inc_dir = repo / rel
            if inc_dir.is_dir():
                shutil.rmtree(inc_dir, ignore_errors=True)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--repo", type=Path, default=ROOT)
    ap.add_argument("--python", required=True, help="Isolated CPython path passed as -Ppython")
    ap.add_argument("--gateway-abi", default="x86_64")
    ap.add_argument("--gateway-runtime", default="build/hermes-x86_64")
    ap.add_argument("--environment", default="remote-api34-kvm-host")
    ap.add_argument("--variant", choices=("debug",), default="debug")
    ap.add_argument("--heap", default="-Xmx8g")
    ap.add_argument("--output", type=Path, default=None, help="Output receipt JSON path")
    ap.add_argument("--dry-run", action="store_true", help="Print command without running Gradle")
    args = ap.parse_args()

    repo = args.repo.resolve()
    junit_dir = repo / "app/build/test-results/testDebugUnitTest"
    lint_xml = repo / "app/build/reports/lint-results-debug.xml"
    app_apk = repo / "app/build/outputs/apk/debug/app-debug.apk"
    test_apk = repo / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"

    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip().lower()
    if not args.dry_run:
        sha = _verify_clean_head(repo)
    source_digest = _compute_source_digest(repo, sha, check_live=not args.dry_run)
    receipt_path = args.output or (repo / "build/receipts" / f"{sha[:8]}-v2.json")
    staged_receipt = receipt_path.with_name(f".{receipt_path.name}.tmp")
    collect_output = receipt_path if args.dry_run else staged_receipt

    gradle_cmd = [
        str(repo / "gradlew"),
        *DEFAULT_TASKS,
        f"-PgatewayAbi={args.gateway_abi}",
        f"-PgatewayRuntime={args.gateway_runtime}",
        f"-Ppython={args.python}",
        "--parallel",
        "--build-cache",
        f"-Dorg.gradle.jvmargs={args.heap}",
        "--console=plain",
    ]
    collect_cmd = [
        sys.executable,
        str(repo / "scripts/feature_audit/handoff_baseline.py"),
        "collect-build-receipt",
        "--repo",
        str(repo),
        "--junit-dir",
        str(junit_dir),
        "--lint-xml",
        str(lint_xml),
        "--app-apk",
        str(app_apk),
        "--test-apk",
        str(test_apk),
        "--source-digest",
        source_digest,
        "--variant",
        args.variant,
        "--environment",
        args.environment,
        "--output",
        str(collect_output),
        "--exec",
        *gradle_cmd,
    ]

    if args.dry_run:
        print(f"HEAD={sha}")
        print(f"SOURCE_DIGEST={source_digest}")
        print(f"RECEIPT_PATH={receipt_path}")
        print("EXEC_CMD=" + shlex.join(collect_cmd))
        return 0

    _clear_leaf_outputs(junit_dir, lint_xml, app_apk, test_apk, repo=repo)
    staged_receipt.parent.mkdir(parents=True, exist_ok=True)
    staged_receipt.unlink(missing_ok=True)
    try:
        proc = subprocess.run(collect_cmd, cwd=repo, env=os.environ.copy(), check=False)
        if proc.returncode != 0:
            staged_receipt.unlink(missing_ok=True)
            return proc.returncode
        _publish_verified_receipt(staged_receipt, receipt_path, app_apk, test_apk)
    except BaseException:
        staged_receipt.unlink(missing_ok=True)
        raise
    _print_summary(repo, receipt_path)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
