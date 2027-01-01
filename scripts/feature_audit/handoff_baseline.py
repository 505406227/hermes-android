"""Generate and verify the auto-managed baseline section of docs/handoff.md.

- Reads target build/version config strictly from the Git commit object (`git show <sha>:...`),
  never from the mutable working tree.
- Never accepts hand-supplied `--junit-sha` / `--lint-sha` overrides or post-hoc HEAD stamping.
  Build receipts (`hermes-build-receipt-v2`) must be emitted EITHER during the actual clean-repo
  build invocation (`collect-build-receipt --exec ...`, verifying every output file was freshly
  written inside that invocation) OR verified against an authentic build-host output manifest
  (`--build-manifest`). Every receipt binds full 40-hex commit SHA, 64-hex frozen production
  `source_digest`, both APK SHA-256 digests (`app_sha256`, `test_sha256`), lint XML SHA-256, and
  `junit_manifest_sha256`.
- Device reports follow `scripts/remote_validation/lab.py` exact pass rules (full 40-hex SHA,
  required 64-hex frozen production `test_report.source` matching the build receipt / target
  digest — never `sha256(commit_sha)` — required `test_report.apks` pair matching the build
  receipt, API level, package versionCode, `exit_code == 0`, `not timed_out`, `expected > 0`,
  `assumption` outcome handling, and independent `cases[]` re-tallying against `counts`).
- CI runs filter strictly by exact 40-hex `headSha` AND workflow identity. Cancelled runs render
  as `已取消` (never `待完成`); a `completed / success` rerun keeps `pass` with `（同工作流曾失败）`,
  while non-success runs after a prior failure stay `fail`.
- Audit `runs/*.jsonl` match strictly by exact 64-hex `digest`, never fuzzy build/timestamp text.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from collections import Counter
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
SCRIPTS_DIR = SCRIPT_DIR.parent
ROOT = SCRIPTS_DIR.parent
for _p in (str(SCRIPT_DIR), str(SCRIPTS_DIR)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

from ci_verify_junit import collect_junit_summary  # noqa: E402
import matrix_facts  # noqa: E402

START_MARKER = "<!-- AUTO_HANDOFF_BASELINE_START -->"
END_MARKER = "<!-- AUTO_HANDOFF_BASELINE_END -->"
RECEIPT_SCHEMA = "hermes-build-receipt-v2"
HEX40 = re.compile(r"^[0-9a-f]{40}$")
HEX64 = re.compile(r"^[0-9a-f]{64}$")
FAIL_CI_CONCLUSIONS = {"failure", "timed_out", "action_required", "startup_failure", "stale"}
NON_PASS_OUTCOMES = {"fail", "error", "assumption", "assumption_failure", "skip", "skipped", "incomplete"}
COUNT_THRESHOLD_PREFIXES = (
    "Unit test failures detected:",
    "Unit test errors detected:",
    "Skipped unit tests detected:",
)
API_TO_ANDROID = {
    34: "Android 14 (API 34)",
    35: "Android 15 (API 35)",
    36: "Android 16 (API 36)",
}


def _android_label(api_level: str | int) -> str:
    try:
        n = int(api_level)
    except (TypeError, ValueError):
        return f"API {api_level}"
    return API_TO_ANDROID.get(n, f"API {n}")


def _safe_nonneg_int(value: object) -> int | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value if value >= 0 else None
    if isinstance(value, str) and value.isdigit():
        return int(value)
    return None


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def _junit_manifest(junit_dir: Path) -> tuple[str, list[Path]]:
    xml_files = sorted(junit_dir.rglob("TEST-*.xml"))
    if not xml_files:
        raise ValueError(f"No TEST-*.xml files found under {junit_dir}")
    h = hashlib.sha256()
    for p in xml_files:
        rel = p.relative_to(junit_dir).as_posix()
        h.update(f"{rel}:{_sha256_file(p)}\n".encode("utf-8"))
    return h.hexdigest(), xml_files


def _is_hex64(value: object) -> bool:
    return isinstance(value, str) and HEX64.fullmatch(value.strip().lower()) is not None


def _git_head_and_clean(repo: Path) -> str:
    sha = subprocess.check_output(
        ["git", "-C", str(repo), "rev-parse", "HEAD"], text=True, encoding="utf-8"
    ).strip().lower()
    if not HEX40.fullmatch(sha):
        raise ValueError(f"Invalid HEAD SHA: {sha!r}")
    dirty = subprocess.check_output(
        ["git", "-C", str(repo), "status", "--porcelain", "--untracked-files=no"],
        text=True,
        encoding="utf-8",
    ).strip()
    if dirty:
        raise ValueError("Refusing to emit build receipt while tracked repository files are dirty")
    untracked_inputs = subprocess.check_output(
        [
            "git",
            "-C",
            str(repo),
            "ls-files",
            "--others",
            "--exclude-standard",
            "--",
            "app/src",
            "gateway",
            "gradle",
            "build.gradle.kts",
            "settings.gradle.kts",
            "app/build.gradle.kts",
        ],
        text=True,
        encoding="utf-8",
    ).strip()
    if untracked_inputs:
        sample = ", ".join(untracked_inputs.splitlines()[:5])
        raise ValueError(
            f"Refusing to emit build receipt while untracked build input files exist: {sample}"
        )
    return sha


def parse_gradle_versions_text(text: str, source_label: str = "app/build.gradle.kts") -> dict[str, str]:
    out: dict[str, str] = {}
    patterns = {
        "minSdk": r"\bminSdk\s*=\s*(\d+)",
        "targetSdk": r"\btargetSdk\s*=\s*(\d+)",
        "versionCode": r"\bversionCode\s*=\s*(\d+)",
        "versionName": r'\bversionName\s*=\s*"([^"]+)"',
    }
    for key, pat in patterns.items():
        m = re.search(pat, text)
        if not m:
            raise ValueError(f"Missing {key} in {source_label}")
        out[key] = m.group(1)
    return out


def parse_runtime_versions_text(text: str, source_label: str = "gateway/runtime/runtime_payload.py") -> dict[str, str]:
    out: dict[str, str] = {}
    for key, var in (("hermesVersion", "VERSION"), ("connectorVersion", "CONNECTOR_VERSION")):
        m = re.search(rf'^{var}\s*=\s*"([^"]+)"', text, flags=re.MULTILINE)
        if not m:
            raise ValueError(f"Missing {var} in {source_label}")
        out[key] = m.group(1)
    return out


def read_git_blob(root: Path, commit_sha: str, rel_path: str) -> str:
    if not HEX40.fullmatch(commit_sha):
        raise ValueError(f"Expected full 40-hex commit SHA, got {commit_sha!r}")
    res = subprocess.run(
        ["git", "-C", str(root), "show", f"{commit_sha}:{rel_path}"],
        check=True,
        capture_output=True,
        text=True,
        encoding="utf-8",
    )
    return res.stdout


def parse_lint_xml_file(lint_xml: Path) -> dict:
    raw = lint_xml.read_bytes()
    root = ET.fromstring(raw)
    if root.tag != "issues":
        raise ValueError(f"Unexpected lint root tag: {root.tag}")
    cnt = Counter(el.attrib.get("severity", "Unknown") for el in root.findall("issue"))
    return {
        "errors": cnt.get("Error", 0) + cnt.get("Fatal", 0),
        "warnings": cnt.get("Warning", 0),
        "hints": cnt.get("Hint", 0) + cnt.get("Information", 0),
        "xml_sha256": hashlib.sha256(raw).hexdigest(),
    }


def _git_dir(repo: Path) -> Path | None:
    res = subprocess.run(
        ["git", "-C", str(repo), "rev-parse", "--git-dir"],
        check=False,
        capture_output=True,
        text=True,
        encoding="utf-8",
    )
    if res.returncode != 0 or not res.stdout.strip():
        return None
    p = Path(res.stdout.strip())
    return p if p.is_absolute() else (repo / p)


def collect_build_receipt(
    *,
    repo: Path,
    junit_dir: Path,
    lint_xml: Path,
    app_apk: Path,
    test_apk: Path,
    source_digest: str,
    variant: str,
    environment: str,
    exec_cmd: list[str] | None = None,
    build_manifest: Path | None = None,
) -> dict:
    if not _is_hex64(source_digest):
        raise ValueError(f"Expected lowercase 64-hex --source-digest, got {source_digest!r}")
    norm_source = source_digest.strip().lower()
    if bool(exec_cmd) == bool(build_manifest):
        raise ValueError("Refusing post-hoc HEAD stamping: pass exactly one of --exec or --build-manifest")

    sha = _git_head_and_clean(repo)
    git_src = derive_git_source_digest(repo, sha)
    if git_src is not None:
        if norm_source != git_src:
            raise ValueError(
                f"Provided --source-digest {norm_source[:12]} != Git object {git_src[:12]}"
            )
        sys.path.insert(0, str(Path(__file__).resolve().parent))
        from service_inventory import source_hash

        live_src = source_hash(root=repo, revision=None)
        if live_src != norm_source:
            raise ValueError(
                f"Live app/src digest {live_src[:12]} != committed {sha[:8]} digest {norm_source[:12]}"
            )
    versions = parse_gradle_versions_text(
        read_git_blob(repo, sha, "app/build.gradle.kts"), f"{sha[:8]}:app/build.gradle.kts"
    )

    if exec_cmd:
        # Touch a sentinel inside the real git dir (supports linked worktrees where .git is a file)
        # right before running the build command so freshness checks share the repo's filesystem clock.
        gdir = _git_dir(repo)
        with tempfile.NamedTemporaryFile(dir=gdir if (gdir and gdir.is_dir()) else None, delete=False) as tf:
            sentinel = Path(tf.name)
        try:
            sentinel_ns = sentinel.stat().st_mtime_ns
            # Sleep-free freshness guard: keep sentinel mtime_ns; allow files written in same tick (>=).
            proc = subprocess.run(exec_cmd, cwd=repo, check=False)
            if proc.returncode != 0:
                raise RuntimeError(f"Build command exited with {proc.returncode}")
            sha_after = _git_head_and_clean(repo)
            if sha_after != sha:
                raise ValueError(f"HEAD changed during build ({sha[:8]} -> {sha_after[:8]})")

            for label, fpath in (("app_apk", app_apk), ("test_apk", test_apk), ("lint_xml", lint_xml)):
                if not fpath.is_file():
                    raise ValueError(f"Missing build output {label}: {fpath}")
                if fpath.stat().st_mtime_ns < sentinel_ns:
                    raise ValueError(f"Stale {label} (not produced during this build invocation): {fpath}")
            junit_manifest_sha, xml_files = _junit_manifest(junit_dir)
            stale_xml = [p for p in xml_files if p.stat().st_mtime_ns < sentinel_ns]
            if stale_xml:
                raise ValueError(f"Stale JUnit XML not produced during this build invocation: {stale_xml[0]}")
            app_sha = _sha256_file(app_apk)
            test_sha = _sha256_file(test_apk)
            provenance = {
                "mode": "in_build",
                "head_clean": True,
                "sentinel_mtime_ns": sentinel_ns,
                "junit_manifest_sha256": junit_manifest_sha,
            }
        finally:
            try:
                os.unlink(sentinel)
            except OSError:
                pass
    else:
        assert build_manifest is not None
        manifest = json.loads(build_manifest.read_text(encoding="utf-8-sig"))
        if not isinstance(manifest, dict):
            raise ValueError("build_manifest root must be a JSON object")
        if not _exact_sha40(manifest.get("commit_sha"), sha):
            raise ValueError("build_manifest commit_sha does not match clean HEAD")
        if str(manifest.get("source_digest") or "").strip().lower() != norm_source:
            raise ValueError("build_manifest source_digest mismatch")
        app_sha = _sha256_file(app_apk)
        test_sha = _sha256_file(test_apk)
        lint_info = parse_lint_xml_file(lint_xml)
        junit_manifest_sha, _xml_files = _junit_manifest(junit_dir)
        if manifest.get("app_sha256") != app_sha or manifest.get("test_sha256") != test_sha:
            raise ValueError("build_manifest APK SHA-256 mismatch")
        if manifest.get("lint_xml_sha256") != lint_info["xml_sha256"]:
            raise ValueError("build_manifest lint XML SHA-256 mismatch")
        if manifest.get("junit_manifest_sha256") != junit_manifest_sha:
            raise ValueError("build_manifest junit_manifest_sha256 mismatch")
        provenance = {
            "mode": "build_manifest",
            "head_clean": True,
            "manifest_sha256": _sha256_file(build_manifest),
            "junit_manifest_sha256": junit_manifest_sha,
        }

    junit_summary, junit_problems = collect_junit_summary(junit_dir)
    if exec_cmd:
        lint_info = parse_lint_xml_file(lint_xml)
    return {
        "schema": RECEIPT_SCHEMA,
        "commit_sha": sha,
        "source_digest": norm_source,
        "version_code": int(versions["versionCode"]),
        "version_name": versions["versionName"],
        "min_sdk": int(versions["minSdk"]),
        "target_sdk": int(versions["targetSdk"]),
        "variant": variant,
        "environment": environment,
        "apks": {"app_sha256": app_sha, "test_sha256": test_sha},
        "provenance": provenance,
        "junit_summary": junit_summary,
        "junit_problems": junit_problems,
        "lint": lint_info,
    }


def derive_git_source_digest(root: Path, commit_sha: str) -> str | None:
    """Derive production source SHA-256 directly from the target Git commit object.

    Returns None only for synthetic test repos that contain zero selected `app/src` blobs.
    """
    if not HEX40.fullmatch(commit_sha):
        raise ValueError(f"Expected full 40-hex commit SHA, got {commit_sha!r}")
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    from service_inventory import checksum
    from ui_source import files as ui_files

    items = [
        (
            name,
            hashlib.sha256(
                data.decode("utf-8-sig").replace("\r\n", "\n").replace("\r", "\n").encode()
            ).hexdigest(),
        )
        for name, data in ui_files(root=root, revision=commit_sha)
    ]
    if not items:
        return None
    return checksum(items)


def _exact_sha40(candidate: object, target_sha: str) -> bool:
    return (
        isinstance(candidate, str)
        and HEX40.fullmatch(candidate.strip().lower()) is not None
        and candidate.strip().lower() == target_sha.strip().lower()
    )


def summarize_audit_runs(runs: list[tuple[dict, str]], target_source_digest: str | None) -> dict:
    """Summarize historical runs without double-counting multi-ID rows and match strictly by 64-hex digest."""
    if target_source_digest is not None and not _is_hex64(target_source_digest):
        raise ValueError(f"Invalid target source digest (expected 64 hex chars): {target_source_digest!r}")
    norm_digest = target_source_digest.strip().lower() if target_source_digest else None

    all_outcomes = Counter()
    all_avail = Counter()
    all_links = 0
    unique_actions: set[str] = set()
    missing_digest = 0

    matched_rows = 0
    matched_outcomes = Counter()
    matched_avail = Counter()
    matched_links = 0
    matched_unique: set[str] = set()
    matched_non_clean = False

    for row, _where in runs:
        ids = row.get("ids") or []
        all_links += len(ids)
        unique_actions.update(ids)
        res = row["result"]
        all_outcomes[res] += 1
        avail = row.get("availability")
        if avail:
            all_avail[avail] += 1
        dig = row.get("digest")
        if not dig or not _is_hex64(dig):
            missing_digest += 1
            continue
        if norm_digest and str(dig).strip().lower() == norm_digest:
            matched_rows += 1
            matched_links += len(ids)
            matched_unique.update(ids)
            matched_outcomes[res] += 1
            if avail:
                matched_avail[avail] += 1
            if res != "pass" or avail in ("partial", "unavailable", "unknown"):
                matched_non_clean = True

    return {
        "totalRows": len(runs),
        "totalLinks": all_links,
        "uniqueActions": len(unique_actions),
        "missingDigest": missing_digest,
        "allOutcomes": dict(sorted(all_outcomes.items())),
        "allAvailability": dict(sorted(all_avail.items())),
        "targetDigest": norm_digest,
        "matchedRows": matched_rows,
        "matchedLinks": matched_links,
        "matchedUniqueActions": len(matched_unique),
        "matchedOutcomes": dict(sorted(matched_outcomes.items())),
        "matchedAvailability": dict(sorted(matched_avail.items())),
        "matchedNonClean": matched_non_clean,
    }


def _evaluate_junit_data(summary: object, extra_problems: object, short_sha: str, env: str) -> dict:
    if not isinstance(summary, dict):
        return {"status": "invalid", "reason": "JUnit 摘要不是 JSON 对象"}
    suites = _safe_nonneg_int(summary.get("suites"))
    tests = _safe_nonneg_int(summary.get("tests"))
    failures = _safe_nonneg_int(summary.get("failures"))
    errors = _safe_nonneg_int(summary.get("errors"))
    skipped = _safe_nonneg_int(summary.get("skipped"))
    if None in (suites, tests, failures, errors, skipped):
        return {"status": "invalid", "reason": "JUnit 计数字段非合法非负整数"}
    assert suites is not None and tests is not None and failures is not None and errors is not None and skipped is not None

    combined_problems: list[str] = []
    for src in (summary.get("problems"), extra_problems):
        if isinstance(src, list):
            combined_problems.extend(str(x) for x in src if x)
    # Structural/parse errors are distinct from ci_verify_junit's count-threshold messages.
    structural_problems = [p for p in combined_problems if not p.startswith(COUNT_THRESHOLD_PREFIXES)]

    if suites <= 0 or tests <= 0:
        return {"status": "invalid", "reason": "JUnit 报告为空（0 用例）"}
    if failures > 0 or errors > 0:
        return {
            "status": "fail",
            "suites": suites,
            "tests": tests,
            "failures": failures,
            "errors": errors,
            "skipped": skipped,
            "sha": short_sha,
            "environment": env,
            "structuralProblems": structural_problems,
        }
    if skipped > 0:
        return {
            "status": "partial",
            "suites": suites,
            "tests": tests,
            "failures": failures,
            "errors": errors,
            "skipped": skipped,
            "sha": short_sha,
            "environment": env,
            "structuralProblems": structural_problems,
        }
    if structural_problems:
        return {"status": "invalid", "reason": f"JUnit 解析异常：{structural_problems[0]}"}
    return {
        "status": "pass",
        "suites": suites,
        "tests": tests,
        "failures": 0,
        "errors": 0,
        "skipped": 0,
        "sha": short_sha,
        "environment": env,
    }


def evaluate_build_receipt(
    receipt_path: Path | None,
    target_sha: str,
    target_versions: dict[str, str],
    expected_variant: str = "debug",
    expected_source_digest: str | None = None,
) -> tuple[dict, dict, str | None, dict | None]:
    if receipt_path is None:
        msg = "未提供 v2 构建回执（需由构建端绑定干净完整 SHA、源码指纹、双包摘要与同次产出清单）"
        return {"status": "unverified", "reason": msg}, {"status": "unverified", "reason": msg}, None, None
    try:
        receipt = json.loads(receipt_path.read_text(encoding="utf-8-sig"))
    except Exception as exc:
        msg = f"构建回执无法解析：{exc}"
        return {"status": "invalid", "reason": msg}, {"status": "invalid", "reason": msg}, None, None
    if not isinstance(receipt, dict):
        msg = "构建回执根节点不是 JSON 对象"
        return {"status": "invalid", "reason": msg}, {"status": "invalid", "reason": msg}, None, None

    if receipt.get("schema") != RECEIPT_SCHEMA:
        msg = f"构建回执版本不受信任（需要 {RECEIPT_SCHEMA}，禁止事后补盖旧报告）"
        return {"status": "invalid", "reason": msg}, {"status": "invalid", "reason": msg}, None, None

    rec_sha = receipt.get("commit_sha")
    if not _exact_sha40(rec_sha, target_sha):
        msg = f"构建回执 SHA 不匹配或非 40 位（回执={rec_sha or '缺失'}，目标={target_sha[:8]}）"
        return {"status": "mismatch", "reason": msg}, {"status": "mismatch", "reason": msg}, None, None

    rec_src = receipt.get("source_digest")
    if not _is_hex64(rec_src):
        msg = "构建回执缺少合法 64 位 source_digest 源码指纹"
        return {"status": "invalid", "reason": msg}, {"status": "invalid", "reason": msg}, None, None
    norm_src = rec_src.strip().lower()
    if expected_source_digest and norm_src != expected_source_digest.strip().lower():
        msg = f"构建回执 source_digest 不匹配（回执={norm_src[:12]}，目标={expected_source_digest[:12]}）"
        return {"status": "mismatch", "reason": msg}, {"status": "mismatch", "reason": msg}, None, None

    prov = receipt.get("provenance")
    prov_mode = prov.get("mode") if isinstance(prov, dict) else None
    mode_field_ok = (
        (prov_mode == "in_build" and type(prov.get("sentinel_mtime_ns")) is int and prov["sentinel_mtime_ns"] > 0)
        or (prov_mode == "build_manifest" and _is_hex64(prov.get("manifest_sha256")))
    )
    if (
        not isinstance(prov, dict)
        or not mode_field_ok
        or prov.get("head_clean") is not True
        or not _is_hex64(prov.get("junit_manifest_sha256"))
    ):
        msg = "构建回执缺少可信产出证明（provenance.mode/模式字段/head_clean/junit_manifest_sha256）"
        return {"status": "invalid", "reason": msg}, {"status": "invalid", "reason": msg}, None, None

    apks = receipt.get("apks")
    if not isinstance(apks, dict) or not _is_hex64(apks.get("app_sha256")) or not _is_hex64(apks.get("test_sha256")):
        msg = "构建回执缺少合法双包 SHA-256（apks.app_sha256 / apks.test_sha256）"
        return {"status": "invalid", "reason": msg}, {"status": "invalid", "reason": msg}, None, None
    apk_pair = [apks["app_sha256"].strip().lower(), apks["test_sha256"].strip().lower()]

    rec_vc = _safe_nonneg_int(receipt.get("version_code"))
    exp_vc = int(target_versions["versionCode"])
    rec_vn = receipt.get("version_name")
    rec_min = _safe_nonneg_int(receipt.get("min_sdk"))
    rec_tgt = _safe_nonneg_int(receipt.get("target_sdk"))
    if (
        rec_vc != exp_vc
        or rec_vn != target_versions["versionName"]
        or rec_min != int(target_versions["minSdk"])
        or rec_tgt != int(target_versions["targetSdk"])
    ):
        msg = (
            f"构建版本元数据不匹配（回执={rec_vn}/{rec_vc}/sdk {rec_min}-{rec_tgt}，"
            f"目标={target_versions['versionName']}/{exp_vc}/sdk {target_versions['minSdk']}-{target_versions['targetSdk']}）"
        )
        return {"status": "mismatch", "reason": msg}, {"status": "mismatch", "reason": msg}, None, None

    rec_var = receipt.get("variant")
    if not isinstance(rec_var, str) or rec_var != expected_variant:
        msg = f"构建变体不匹配（回执={rec_var}，预期={expected_variant}）"
        return {"status": "mismatch", "reason": msg}, {"status": "mismatch", "reason": msg}, None, None

    env = receipt.get("environment")
    if not isinstance(env, str) or not env.strip():
        msg = "构建回执缺少 environment 字段"
        return {"status": "invalid", "reason": msg}, {"status": "invalid", "reason": msg}, None, None
    env = env.strip()

    junit = _evaluate_junit_data(receipt.get("junit_summary"), receipt.get("junit_problems"), target_sha[:8], env)
    lint_raw = receipt.get("lint")
    if not isinstance(lint_raw, dict):
        lint = {"status": "invalid", "reason": "构建回执缺少 lint 对象"}
    else:
        errs = _safe_nonneg_int(lint_raw.get("errors"))
        warns = _safe_nonneg_int(lint_raw.get("warnings"))
        hints = _safe_nonneg_int(lint_raw.get("hints"))
        xml_sha = lint_raw.get("xml_sha256")
        if None in (errs, warns, hints) or not _is_hex64(xml_sha):
            lint = {"status": "invalid", "reason": "Lint 回执计数或摘要无效"}
        else:
            assert errs is not None and warns is not None and hints is not None
            lint = {
                "status": "fail" if errs > 0 else "pass",
                "errors": errs,
                "warnings": warns,
                "hints": hints,
                "sha": target_sha[:8],
                "environment": env,
            }
    binding = (
        {"source_digest": norm_src, "apks": apk_pair}
        if junit["status"] != "invalid" and lint["status"] != "invalid"
        else None
    )
    return junit, lint, env, binding


def _parse_pkg_version_code(rep: dict) -> int | None:
    pkgs = rep.get("packages")
    if not isinstance(pkgs, list) or not pkgs or not isinstance(pkgs[0], dict):
        return None
    raw = str(pkgs[0].get("versionCode") or "").strip()
    m = re.match(r"^(\d+)(?:\s|$)", raw)
    return int(m.group(1)) if m else None


def evaluate_device_sessions(
    target_sha: str,
    target_versions: dict[str, str],
    device_paths: list[Path],
    expected_api: int | None = None,
    build_binding: dict | None = None,
    expected_source_digest: str | None = None,
) -> list[dict]:
    exp_api = int(target_versions["minSdk"]) if expected_api is None else expected_api
    exp_vc = int(target_versions["versionCode"])
    norm_cli_src = expected_source_digest.strip().lower() if expected_source_digest else None
    results: list[dict] = []

    for path in sorted(device_paths, key=lambda p: p.name):
        try:
            raw = json.loads(path.read_text(encoding="utf-8-sig"))
        except Exception as exc:
            results.append({"file": path.name, "status": "invalid", "reason": f"无法解析：{exc}"})
            continue
        if not isinstance(raw, dict):
            results.append({"file": path.name, "status": "invalid", "reason": "设备报告根节点不是 JSON 对象"})
            continue

        session = str(raw.get("session") or path.stem)
        c_sha = raw.get("commit_sha")
        s_sha = raw.get("source_sha")
        if c_sha is not None and s_sha is not None and str(c_sha).strip().lower() != str(s_sha).strip().lower():
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "invalid",
                    "reason": "设备报告 commit_sha 与 source_sha 互相矛盾",
                }
            )
            continue
        rec_sha = c_sha if c_sha is not None else s_sha

        is_wrapped = "test_report" in raw
        if is_wrapped:
            if not _exact_sha40(rec_sha, target_sha):
                results.append(
                    {
                        "file": path.name,
                        "session": session,
                        "status": "mismatch",
                        "reason": f"设备报告 SHA 非完整 40 位或不匹配（报告={rec_sha or '缺失'}，目标={target_sha[:8]}）",
                    }
                )
                continue
            rep = raw.get("test_report")
            if not isinstance(rep, dict):
                results.append({"file": path.name, "session": session, "status": "invalid", "reason": "缺少 test_report 对象"})
                continue
        else:
            # Accept direct flat lab.py:717 report JSON without forcing a manual wrapper.
            # Ownership is cryptographically bound via build_binding (source_digest + apks pair) below.
            if rec_sha is not None and not _exact_sha40(rec_sha, target_sha):
                results.append(
                    {
                        "file": path.name,
                        "session": session,
                        "status": "mismatch",
                        "reason": f"设备报告 SHA 非完整 40 位或不匹配（报告={rec_sha or '缺失'}，目标={target_sha[:8]}）",
                    }
                )
                continue
            rep = raw

        # Per docs/remote-validation.md:17/32, `test_report.source` is the frozen production source SHA-256
        # (never sha256(commit_sha text)) and MUST be present alongside the tested APK SHA-256 pair.
        rep_source = rep.get("source")
        if not _is_hex64(rep_source):
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "invalid",
                    "reason": "缺少合法 64 位 test_report.source 冻结生产源码指纹",
                }
            )
            continue
        norm_rep_source = rep_source.strip().lower()

        rep_apks = rep.get("apks")
        if not isinstance(rep_apks, list) or len(rep_apks) != 2 or not all(_is_hex64(a) for a in rep_apks):
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "invalid",
                    "reason": "缺少合法双包摘要 test_report.apks（需含 app/test 两项 64 位 SHA-256）",
                }
            )
            continue
        norm_rep_apks = [a.strip().lower() for a in rep_apks]

        if norm_cli_src and norm_rep_source != norm_cli_src:
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "mismatch",
                    "reason": "test_report.source 与指定冻结源码指纹不符",
                }
            )
            continue

        if build_binding is None:
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "unverified",
                    "reason": "缺少同提交 v2 构建回执的源码指纹与双包摘要绑定，无法核实设备报告归属",
                }
            )
            continue

        if norm_rep_source != build_binding["source_digest"]:
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "mismatch",
                    "reason": "test_report.source 与构建回执冻结源码指纹不符",
                }
            )
            continue

        if norm_rep_apks != build_binding["apks"]:
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "mismatch",
                    "reason": "test_report.apks 双包摘要与构建回执不符",
                }
            )
            continue

        rep_api = _safe_nonneg_int(rep.get("api"))
        if rep_api != exp_api:
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "mismatch",
                    "reason": f"API 版本不匹配（报告={rep.get('api')}，预期={exp_api}）",
                }
            )
            continue

        rep_vc = _parse_pkg_version_code(rep)
        if rep_vc != exp_vc:
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "mismatch",
                    "reason": f"被测包构建号不匹配（报告={rep_vc}，预期={exp_vc}）",
                }
            )
            continue

        expected = _safe_nonneg_int(rep.get("expected"))
        counts = rep.get("counts")
        cases = rep.get("cases")
        if expected is None or expected <= 0 or not isinstance(counts, dict) or not isinstance(cases, list):
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "invalid",
                    "reason": "expected/counts/cases 字段缺失或为空",
                }
            )
            continue

        parsed_counts: dict[str, int] = {}
        bad_count = False
        for k, v in counts.items():
            iv = _safe_nonneg_int(v)
            if not isinstance(k, str) or iv is None:
                bad_count = True
                break
            parsed_counts[k] = iv
        if bad_count:
            results.append({"file": path.name, "session": session, "status": "invalid", "reason": "counts 含非法值"})
            continue

        tallied = Counter()
        seen_cases: set[str] = set()
        duplicate_cases: list[str] = []
        bad_case = False
        classes: set[str] = set()
        for item in cases:
            if not isinstance(item, dict) or not isinstance(item.get("case"), str) or not isinstance(item.get("outcome"), str):
                bad_case = True
                break
            case_name = item["case"]
            if case_name in seen_cases:
                duplicate_cases.append(case_name)
            seen_cases.add(case_name)
            tallied[item["outcome"]] += 1
            classes.add(case_name.split("#")[0].split(".")[-1])
        if bad_case:
            results.append({"file": path.name, "session": session, "status": "invalid", "reason": "cases 明细结构非法"})
            continue

        # Enforce lab.py:719 exact pass contract + independent case-to-count reconciliation.
        complete = rep.get("complete") is True
        exit_code = rep.get("exit_code")
        exit_code_ok = type(exit_code) is int and exit_code == 0
        timed_out = bool(rep.get("timed_out"))
        def _safe_list_field(key: str) -> list | None:
            val = rep.get(key)
            if val is None:
                return []
            return val if isinstance(val, list) else None

        missing = _safe_list_field("missing")
        unexpected = _safe_list_field("unexpected")
        unfinished = _safe_list_field("unfinished")
        rep_dups = _safe_list_field("duplicates")
        if None in (missing, unexpected, unfinished, rep_dups):
            results.append({"file": path.name, "session": session, "status": "invalid", "reason": "missing/unexpected/unfinished/duplicates 字段非列表"})
            continue
        assert missing is not None and unexpected is not None and unfinished is not None and rep_dups is not None
        duplicates = list(rep_dups) + duplicate_cases

        unknown_outcomes = sorted((set(parsed_counts) | set(tallied)) - {"pass"} - NON_PASS_OUTCOMES)
        counts_match_cases = dict(sorted(tallied.items())) == dict(sorted(parsed_counts.items()))
        passed = tallied.get("pass", 0)
        failed = tallied.get("fail", 0) + tallied.get("error", 0)
        assumptions = tallied.get("assumption", 0) + tallied.get("assumption_failure", 0)
        skipped = tallied.get("skip", 0) + tallied.get("skipped", 0)
        incomplete = tallied.get("incomplete", 0)

        if (
            not complete
            or not exit_code_ok
            or timed_out
            or missing
            or unexpected
            or unfinished
            or duplicates
            or unknown_outcomes
            or not counts_match_cases
            or len(cases) != expected
            or passed != expected
            or (failed + assumptions + skipped + incomplete) > 0
        ):
            reasons = []
            if not counts_match_cases:
                reasons.append("明细与汇总矛盾")
            if unknown_outcomes:
                reasons.append(f"未知结果 {unknown_outcomes}")
            if duplicate_cases:
                reasons.append(f"重复用例 {len(duplicate_cases)}")
            if timed_out:
                reasons.append("超时")
            if not exit_code_ok:
                reasons.append(f"exit_code={exit_code!r}")
            if not complete or missing or unexpected or unfinished or duplicates or len(cases) != expected:
                reasons.append("选择集不完整")
            results.append(
                {
                    "file": path.name,
                    "session": session,
                    "status": "fail",
                    "api": rep_api,
                    "passed": passed,
                    "failed": failed,
                    "assumptions": assumptions,
                    "skipped": skipped,
                    "expected": expected,
                    "reason": "；".join(reasons) or "未满足 lab.py 全通条件",
                }
            )
            continue

        results.append(
            {
                "file": path.name,
                "session": session,
                "status": "pass",
                "api": rep_api,
                "passed": passed,
                "failed": 0,
                "assumptions": 0,
                "skipped": 0,
                "expected": expected,
                "classes": len(classes),
                "elapsed": rep.get("elapsed"),
            }
        )
    return results


def evaluate_ci_runs(
    target_sha: str,
    ci_json: Path | None = None,
    expected_workflow: str = "Android 14+ CI",
) -> dict:
    if ci_json is None:
        return {"status": "unverified", "reason": "未提供 CI 元数据"}
    try:
        payload = json.loads(ci_json.read_text(encoding="utf-8-sig"))
    except Exception as exc:
        return {"status": "invalid", "reason": f"CI 元数据无法解析：{exc}"}
    items = payload if isinstance(payload, list) else ([payload] if isinstance(payload, dict) else None)
    if items is None:
        return {"status": "invalid", "reason": "CI 元数据根节点非法"}

    by_workflow: dict[str, list[dict]] = {}
    for entry in items:
        if not isinstance(entry, dict):
            return {"status": "invalid", "reason": "CI 元数据含非对象条目"}
        if not _exact_sha40(entry.get("headSha") or entry.get("head_sha"), target_sha):
            continue
        wf = entry.get("workflowName") or entry.get("name")
        if not isinstance(wf, str) or not wf.strip():
            return {"status": "invalid", "reason": "CI 条目缺少工作流名称"}
        run_id = _safe_nonneg_int(entry.get("databaseId") if "databaseId" in entry else entry.get("run_id"))
        if run_id is None or run_id <= 0:
            return {"status": "invalid", "reason": f"CI 条目缺少合法 run ID（{wf}）"}
        st = str(entry.get("status") or "unknown").strip().lower()
        conc = str(entry.get("conclusion") or "").strip().lower() or "pending"
        by_workflow.setdefault(wf.strip(), []).append({"runId": run_id, "status": st, "conclusion": conc})

    if expected_workflow not in by_workflow:
        return {"status": "mismatch", "reason": f"无匹配 {target_sha[:8]} 的 {expected_workflow} 运行记录"}

    wf_runs = sorted(by_workflow[expected_workflow], key=lambda r: r["runId"])
    latest = wf_runs[-1]
    prior_failed = any(r["conclusion"] in FAIL_CI_CONCLUSIONS for r in wf_runs[:-1])
    if latest["status"] == "completed" and latest["conclusion"] == "success":
        overall = "pass"
    elif latest["conclusion"] in FAIL_CI_CONCLUSIONS:
        overall = "fail"
    elif latest["conclusion"] == "cancelled":
        overall = "fail" if prior_failed else "cancelled"
    elif latest["status"] == "completed" and latest["conclusion"] in ("skipped", "neutral"):
        overall = "fail" if prior_failed else "cancelled"
    else:
        overall = "pending"
    return {
        "status": overall,
        "workflow": expected_workflow,
        "runs": wf_runs,
        "priorFailure": prior_failed,
    }


def render_baseline_markdown(
    *,
    target_sha: str,
    versions: dict[str, str],
    runtime_versions: dict[str, str] | None,
    task_count: int,
    fact_count: int,
    incomplete_count: int,
    gap_notes: int,
    runs_without_fact: int,
    runs_summary: dict,
    junit: dict,
    lint: dict,
    devices: list[dict],
    ci: dict,
) -> tuple[str, bool]:
    short = target_sha[:8]
    strict_ok = True

    def fmt_junit() -> str:
        nonlocal strict_ok
        st = junit["status"]
        env_tag = f" / {junit['environment']}" if junit.get("environment") else ""
        if st == "pass":
            return f"通过：{junit['suites']} 套 / {junit['tests']:,} 项，失败 0、错误 0、跳过 0（`{short}`{env_tag}）"
        strict_ok = False
        sp = junit.get("structuralProblems") or []
        sp_note = f"，解析异常 {len(sp)} 项" if sp else ""
        if st == "partial":
            return f"含跳过：{junit['suites']} 套 / {junit['tests']:,} 项，失败 {junit['failures']}、错误 {junit['errors']}、跳过 {junit['skipped']}{sp_note}（`{short}`{env_tag}）"
        if st == "fail":
            return f"失败：{junit['suites']} 套 / {junit['tests']:,} 项，失败 {junit['failures']}、错误 {junit['errors']}、跳过 {junit['skipped']}{sp_note}（`{short}`{env_tag}）"
        return f"待验：{junit['reason']}"

    def fmt_lint() -> str:
        nonlocal strict_ok
        st = lint["status"]
        env_tag = f" / {lint['environment']}" if lint.get("environment") else ""
        if st == "pass":
            return f"通过：0 错、{lint['warnings']} 警告、{lint['hints']} 提示（`{short}`{env_tag}）"
        strict_ok = False
        if st == "fail":
            return f"失败：{lint['errors']} 错、{lint['warnings']} 警告、{lint['hints']} 提示（`{short}`{env_tag}）"
        return f"待验：{lint['reason']}"

    def fmt_devices() -> str:
        nonlocal strict_ok
        if not devices:
            strict_ok = False
            return "待验：未提供匹配目标完整 SHA 的设备报告"
        parts = []
        for d in devices:
            st = d["status"]
            if st == "pass":
                el = f"，{d['elapsed']}s" if d.get("elapsed") is not None else ""
                parts.append(f"`{d['session']}`（{_android_label(d['api'])} / `{short}`）{d['classes']} 类 {d['passed']}/{d['expected']} 通过{el}")
            else:
                strict_ok = False
                if st == "fail":
                    parts.append(
                        f"`{d['session']}` 失败：{d['passed']}/{d['expected']} 通过，失败 {d['failed']}、assumption {d['assumptions']}、跳过 {d['skipped']}（{d['reason']}）"
                    )
                else:
                    parts.append(f"`{d.get('session', d['file'])}` 待验：{d['reason']}")
        return "；".join(parts)

    def fmt_ci() -> str:
        nonlocal strict_ok
        st = ci["status"]
        if st in ("pass", "fail", "cancelled", "pending"):
            latest = ci["runs"][-1]
            rid = latest["runId"]
            wf = ci["workflow"]
            if st == "pass":
                note = "（同工作流曾失败）" if ci.get("priorFailure") else ""
                return f"[{wf} `{short}` run {rid}](https://github.com/505406227/hermes-android/actions/runs/{rid})：`completed / success`{note}"
            strict_ok = False
            prior_note = "同工作流存在先前失败" if ci.get("priorFailure") else ""
            if st == "cancelled":
                note = f"（已取消，{prior_note}）" if prior_note else "（已取消）"
            elif st == "fail" and latest["conclusion"] == "cancelled":
                note = f"（已取消，{prior_note}）" if prior_note else "（已取消）"
            elif st == "pending":
                note = f"（待完成，{prior_note}）" if prior_note else "（待完成）"
            else:
                note = f"（{prior_note}）" if prior_note else ""
            return f"[{wf} `{short}` run {rid}](https://github.com/505406227/hermes-android/actions/runs/{rid})：`{latest['status']} / {latest['conclusion']}`{note}"
        strict_ok = False
        return f"待验：{ci['reason']}"

    if incomplete_count > 0 or runs_without_fact > 0 or runs_summary.get("matchedNonClean"):
        strict_ok = False

    ao = runs_summary["allOutcomes"]
    hist_outcome_str = (
        f"pass {ao.get('pass', 0):,} / fail {ao.get('fail', 0)} / untested {ao.get('untested', 0)} / na {ao.get('na', 0)}"
    )
    if runs_summary["allAvailability"]:
        av = ", ".join(f"{k} {v}" for k, v in sorted(runs_summary["allAvailability"].items()))
        hist_outcome_str += f"（可用性：{av}）"

    if runs_summary["targetDigest"] is None:
        strict_ok = False
        runs_target_str = "待验：未指定目标 64 位源码指纹（不以历史构建号或时间戳模糊匹配）"
    elif runs_summary["matchedRows"] == 0:
        strict_ok = False
        runs_target_str = f"待验：当前源码指纹 `{runs_summary['targetDigest'][:12]}` 无匹配执行记录（0 条）"
    else:
        mo = runs_summary["matchedOutcomes"]
        runs_target_str = (
            f"指纹 `{runs_summary['targetDigest'][:12]}` 匹配 {runs_summary['matchedRows']} 条"
            f"（{runs_summary['matchedUniqueActions']} 唯一动作 / {runs_summary['matchedLinks']} 关联："
            f"pass {mo.get('pass', 0)} / fail {mo.get('fail', 0)} / untested {mo.get('untested', 0)} / na {mo.get('na', 0)}）"
        )

    rt_str = ""
    if runtime_versions:
        rt_str = f"，内置 Hermes `v{runtime_versions['hermesVersion']}` / 连接器 `{runtime_versions['connectorVersion']}`"

    lines = [
        f"**自动基线（取自 Git 对象 `{short}`）：`{versions['versionName']}`（`versionCode={versions['versionCode']}`，`minSdk={versions['minSdk']}`，`targetSdk={versions['targetSdk']}`{rt_str}）。**"
        " 以下由 `scripts/feature_audit/handoff_baseline.py` 确定性生成，勿手工改写；非同提交完整 SHA 的报告不得互相复用。",
        "",
        "| 层次 / 来源 | 当前目标核验结果 |",
        "| --- | --- |",
        f"| JVM 单元测试 | {fmt_junit()} |",
        f"| Lint 静态检查 | {fmt_lint()} |",
        f"| {_android_label(versions['minSdk'])} 模拟器 | {fmt_devices()} |",
        f"| GitHub Actions CI | {fmt_ci()} |",
        f"| `feature-audit` 静态事实（格式检查） | {task_count} 任务 / {fact_count:,} 条事实 / 缺字段 {incomplete_count} / 缺口备注 {gap_notes} / 孤立记录 {runs_without_fact}（不推断运行覆盖） |",
        f"| `feature-audit` 执行记录（严格按 64 位源码指纹） | {runs_target_str}；历史留存 {runs_summary['totalRows']:,} 条（{runs_summary['uniqueActions']:,} 唯一动作 / {runs_summary['totalLinks']:,} 关联，含无指纹 {runs_summary['missingDigest']} 条：{hist_outcome_str}） |",
    ]
    return "\n".join(lines), strict_ok


def replace_auto_block(content: str, block: str) -> str:
    if content.count(START_MARKER) != 1 or content.count(END_MARKER) != 1:
        raise ValueError(f"Expected exactly one {START_MARKER} and one {END_MARKER}")
    s_idx = content.index(START_MARKER) + len(START_MARKER)
    e_idx = content.index(END_MARKER)
    if s_idx > e_idx:
        raise ValueError("Reversed AUTO_HANDOFF_BASELINE markers")
    return content[:s_idx] + "\n" + block + "\n" + content[e_idx:]


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    sub = ap.add_subparsers(dest="cmd")

    p_col = sub.add_parser("collect-build-receipt", help="Emit verified v2 build receipt tied to an actual build invocation or manifest")
    p_col.add_argument("--repo", type=Path, default=ROOT)
    p_col.add_argument("--junit-dir", type=Path, required=True)
    p_col.add_argument("--lint-xml", type=Path, required=True)
    p_col.add_argument("--app-apk", type=Path, required=True)
    p_col.add_argument("--test-apk", type=Path, required=True)
    p_col.add_argument("--source-digest", required=True, help="64-hex frozen production source SHA-256")
    p_col.add_argument("--variant", default="debug")
    p_col.add_argument("--environment", required=True)
    p_col.add_argument("--build-manifest", type=Path, default=None, help="Build-host output manifest JSON")
    p_col.add_argument("--output", type=Path, required=True)
    p_col.add_argument("--exec", dest="exec_cmd", nargs=argparse.REMAINDER, default=None, help="Run the build command after '--exec' and verify fresh outputs")

    ap.add_argument("--root", type=Path, default=ROOT)
    ap.add_argument("--target-sha", help="Full 40-hex target commit SHA (read config strictly from Git object)")
    ap.add_argument("--source-digest", help="Optional 64-hex frozen production source fingerprint")
    ap.add_argument("--build-receipt", type=Path, help="v2 build receipt JSON created by collect-build-receipt")
    ap.add_argument("--expected-variant", default="debug")
    ap.add_argument("--expected-api", type=int, default=None)
    ap.add_argument("--expected-workflow", default="Android 14+ CI")
    ap.add_argument("--device-json", type=Path, action="append", default=[])
    ap.add_argument("--ci-json", type=Path)
    ap.add_argument("--handoff", type=Path, default=None)
    mode = ap.add_mutually_exclusive_group()
    mode.add_argument("--write", action="store_true")
    mode.add_argument("--check", action="store_true")
    ap.add_argument("--strict", action="store_true")
    args = ap.parse_args()

    if args.cmd == "collect-build-receipt":
        rec = collect_build_receipt(
            repo=args.repo.resolve(),
            junit_dir=args.junit_dir.resolve(),
            lint_xml=args.lint_xml.resolve(),
            app_apk=args.app_apk.resolve(),
            test_apk=args.test_apk.resolve(),
            source_digest=args.source_digest,
            variant=args.variant,
            environment=args.environment,
            exec_cmd=args.exec_cmd or None,
            build_manifest=args.build_manifest.resolve() if args.build_manifest else None,
        )
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(rec, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
        return 0

    if not args.target_sha or not HEX40.fullmatch(args.target_sha.strip().lower()):
        raise SystemExit(f"Expected full 40-hex --target-sha, got {args.target_sha!r}")
    target_sha = args.target_sha.strip().lower()
    root = args.root.resolve()

    versions = parse_gradle_versions_text(
        read_git_blob(root, target_sha, "app/build.gradle.kts"), f"{target_sha[:8]}:app/build.gradle.kts"
    )
    runtime_versions = parse_runtime_versions_text(
        read_git_blob(root, target_sha, "gateway/runtime/runtime_payload.py"),
        f"{target_sha[:8]}:gateway/runtime/runtime_payload.py",
    )
    scope = matrix_facts.tasks(root / "docs/feature-coverage.md")
    facts, _sources, runs = matrix_facts.read_facts(root / "docs/feature-audit", scope)
    incomplete_count = sum(bool(matrix_facts.missing(f)) for f in facts.values())
    gap_notes = sum(bool(f.get("gap")) for f in facts.values())
    runs_without_fact = len({k for r, _ in runs for k in r["ids"]} - facts.keys())

    git_source_digest = derive_git_source_digest(root, target_sha)
    if args.source_digest and git_source_digest and args.source_digest.strip().lower() != git_source_digest:
        raise SystemExit(
            f"SOURCE_DIGEST_MISMATCH: --source-digest {args.source_digest[:12]} != Git object {git_source_digest[:12]}"
        )
    expected_source_digest = git_source_digest or args.source_digest

    # Evaluate build receipt FIRST so effective source_digest comes strictly from the Git object
    # (when present) or verified receipt rather than allowing external override.
    junit, lint, _env, build_binding = evaluate_build_receipt(
        args.build_receipt, target_sha, versions, args.expected_variant, expected_source_digest
    )
    effective_source_digest = git_source_digest or (build_binding["source_digest"] if build_binding else args.source_digest)
    runs_summary = summarize_audit_runs(runs, effective_source_digest)
    devices = evaluate_device_sessions(
        target_sha, versions, args.device_json, args.expected_api, build_binding, effective_source_digest
    )
    ci = evaluate_ci_runs(target_sha, args.ci_json, args.expected_workflow)

    block, strict_ok = render_baseline_markdown(
        target_sha=target_sha,
        versions=versions,
        runtime_versions=runtime_versions,
        task_count=len(scope),
        fact_count=len(facts),
        incomplete_count=incomplete_count,
        gap_notes=gap_notes,
        runs_without_fact=runs_without_fact,
        runs_summary=runs_summary,
        junit=junit,
        lint=lint,
        devices=devices,
        ci=ci,
    )

    handoff_path = args.handoff or (root / "docs/handoff.md")
    if args.write:
        original = handoff_path.read_text(encoding="utf-8").replace("\r\n", "\n")
        updated = replace_auto_block(original, block)
        handoff_path.write_text(updated, encoding="utf-8", newline="\n")
    elif args.check:
        original = handoff_path.read_text(encoding="utf-8").replace("\r\n", "\n")
        updated = replace_auto_block(original, block)
        if updated != original:
            print("HANDOFF_BASELINE_DRIFT", file=sys.stderr)
            return 1
    else:
        print(block)

    if args.strict and not strict_ok:
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
