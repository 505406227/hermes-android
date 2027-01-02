#!/usr/bin/env python3
"""Conservative, allowlist-only GitHub Actions push-diff classifier (#1721/#1732).

Fails closed (`run_android_full=true`) on:
- non-push events (`pull_request`, `workflow_dispatch`, etc.)
- forced pushes (`GITHUB_FORCED=true` or non-ancestor `before..head`)
- missing, `None`, zero, non-40-hex, or unreachable `before` commit SHA
- empty diff or any git error
- any path outside the explicit allowlists below (no suffix wildcards!)
- rename bypasses (always runs `git diff --no-renames -z --name-only`)

When every changed path in the full push range is strictly allowlisted:
- skips unrelated `android-lint`, `android-style`, and full `android-tests-and-apk`
- enables `run_notice_tests=true` if README, compatibility, linked docs, or `docs/media/` changed
  (so `ThirdPartyNoticesTest` and `DashboardChecklistTest` still execute!)
- `matrix_facts.py` and `matrix_test.py` run unconditionally inside `python-tests` (#1737)
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import re
import subprocess

ZERO_SHA = "0" * 40
HEX40_RE = re.compile(r"^[0-9a-f]{40}$")

# Exact doc files whose changes may affect ThirdPartyNoticesTest / DashboardChecklistTest / links.
NOTICE_DOC_FILES = frozenset(
    {
        "README.md",
        "CONTRIBUTING.md",
        "RELEASE_NOTES.md",
        "AGENTS.md",
        "GEMINI.md",
        "docs/compatibility.md",
        "docs/product-capabilities.md",
        "docs/project-history.md",
        "docs/android.md",
        "docs/local-gateway.md",
        "docs/mobile-task-acceptance.md",
        "docs/technology-capabilities.md",
        "docs/technology-evolution.md",
        "docs/technology-inventory.md",
        "docs/desktop-feature-parity.md",
        "docs/antigravity-neon-swarm.md",
        "docs/product-philosophy.md",
    }
)

# Explicit doc subdirectories where only lowercase `.md` prose is allowlisted.
NOTICE_DOC_PREFIXES = (
    "docs/design-system/",
    "docs/architecture/",
    "docs/network/",
)

# Spec and feature-audit files strictly covered by python-tests (#1738).
# Every other path under scripts/feature_audit/ fails closed to full CI.
# Note: pure docs/handoff.md pushes are filtered by workflow paths-ignore; it remains
# listed here so multi-file docs/audit pushes that include docs/handoff.md still narrow safely.
SPEC_AUDIT_FILES = frozenset(
    {
        "docs/feature-coverage.md",
        "docs/handoff.md",
        "docs/feature-audit/README.md",
        "scripts/feature_audit/handoff_baseline.py",
        "scripts/feature_audit/test_handoff_baseline.py",
        "scripts/feature_audit/matrix_controls.py",
        "scripts/feature_audit/matrix_facts.py",
        "scripts/feature_audit/matrix_index.py",
        "scripts/feature_audit/matrix_report.py",
        "scripts/feature_audit/matrix_review.py",
        "scripts/feature_audit/matrix_scope.py",
        "scripts/feature_audit/matrix_test.py",
        "scripts/feature_audit/matrix_trace.py",
        "scripts/feature_audit/matrix_validation.py",
    }
)

SPEC_AUDIT_PREFIXES = (
    "docs/feature-audit/facts/",
    "docs/feature-audit/runs/",
)
# matrix_facts.curated() reads only top-level *.jsonl under facts/ and runs/.
SPEC_AUDIT_EXT = ".jsonl"

MEDIA_PREFIX = "docs/media/"
MEDIA_EXTS = (".png", ".webp", ".jpg", ".jpeg", ".gif", ".mp4")


def _is_notice_doc(path: str) -> bool:
    if path in NOTICE_DOC_FILES:
        return True
    if any(path.startswith(prefix) for prefix in NOTICE_DOC_PREFIXES) and path.endswith(".md"):
        return True
    return False


def _is_spec_or_audit(path: str) -> bool:
    if path in SPEC_AUDIT_FILES:
        return True
    for prefix in SPEC_AUDIT_PREFIXES:
        if path.startswith(prefix):
            if not _is_safe_relative(path) or "\ufffd" in path:
                return False
            rel = path[len(prefix) :]
            if not rel or "/" in rel or rel.startswith("."):
                return False
            return rel.endswith(SPEC_AUDIT_EXT)
    return False


def _is_media(path: str) -> bool:
    return path.startswith(MEDIA_PREFIX) and path.lower().endswith(MEDIA_EXTS)


def _is_safe_relative(path: str) -> bool:
    if not path or "\\" in path or path.startswith("/") or "\n" in path or "\r" in path or "\0" in path:
        return False
    if path != path.strip() or ".." in path.split("/"):
        return False
    return True


def _sanitize_output_value(value: str) -> str:
    return re.sub(r"[\r\n\0]+", " ", value).strip()


def classify_paths(
    paths: list[str],
    event_name: str = "push",
    before_sha: str | None = None,
    forced: bool = False,
) -> dict[str, object]:
    def full(reason: str) -> dict[str, object]:
        return {
            "run_android_full": True,
            "run_notice_tests": False,
            "reason": _sanitize_output_value(reason),
        }

    if event_name != "push":
        return full(f"event={event_name}")
    if forced:
        return full("forced_push")
    if before_sha is None or not HEX40_RE.fullmatch(before_sha) or before_sha == ZERO_SHA:
        return full("missing_or_zero_base_sha")

    if not paths:
        return full("empty_diff")

    need_notice = False
    categories: set[str] = set()
    for path in paths:
        if not _is_safe_relative(path):
            return full(f"unsafe_path:{path}")
        if _is_spec_or_audit(path):
            categories.add("spec_audit")
        elif _is_notice_doc(path):
            need_notice = True
            categories.add("docs")
        elif _is_media(path):
            # README.md links docs/media/* (checked by ThirdPartyNoticesTest), so keep notice tests on any media change/deletion.
            need_notice = True
            categories.add("media")
        else:
            # Strict fail-closed: workflows, code, resources, notices, licenses, build inputs, unknown paths.
            return full(f"requires_full_ci:{path}")

    return {
        "run_android_full": False,
        "run_notice_tests": need_notice,
        "reason": "allowlisted:" + "+".join(sorted(categories)),
    }


def git_changed_paths(repo: pathlib.Path, before_sha: str, head_sha: str) -> list[str]:
    if not HEX40_RE.fullmatch(before_sha) or before_sha == ZERO_SHA:
        raise ValueError("invalid before_sha")
    if not HEX40_RE.fullmatch(head_sha) or head_sha == ZERO_SHA:
        raise ValueError("invalid head_sha")
    subprocess.run(
        ["git", "cat-file", "-e", f"{before_sha}^{{commit}}"],
        cwd=repo,
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    anc = subprocess.run(
        ["git", "merge-base", "--is-ancestor", before_sha, head_sha],
        cwd=repo,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    if anc.returncode != 0:
        raise ValueError("non_ancestor_push")
    raw = subprocess.check_output(
        ["git", "diff", "--no-renames", "-z", "--name-only", f"{before_sha}..{head_sha}"],
        cwd=repo,
    )
    paths = [entry.decode("utf-8", errors="replace") for entry in raw.split(b"\0") if entry]
    if any(path.startswith(SPEC_AUDIT_PREFIXES) for path in paths):
        raw_meta = subprocess.check_output(
            ["git", "diff", "--no-renames", "-z", "--raw", f"{before_sha}..{head_sha}"],
            cwd=repo,
        )
        tokens = [entry.decode("utf-8", errors="replace") for entry in raw_meta.split(b"\0") if entry]
        if len(tokens) % 2 != 0:
            raise ValueError("malformed_git_diff_raw")
        for idx in range(0, len(tokens), 2):
            meta, entry_path = tokens[idx], tokens[idx + 1]
            if not entry_path.startswith(SPEC_AUDIT_PREFIXES):
                continue
            if not meta.startswith(":"):
                raise ValueError("malformed_git_diff_raw")
            parts = meta[1:].split()
            if len(parts) != 5:
                raise ValueError("malformed_git_diff_raw")
            old_mode, new_mode = parts[0], parts[1]
            if old_mode not in ("000000", "100644") or new_mode not in ("000000", "100644"):
                raise ValueError(f"non_regular_spec_audit_entry:{entry_path}")
    return paths


def main() -> int:
    parser = argparse.ArgumentParser(description="Classify GitHub Actions push diff safely.")
    parser.add_argument("--repo", type=pathlib.Path, default=pathlib.Path("."))
    parser.add_argument("--event", default=os.environ.get("GITHUB_EVENT_NAME", "push"))
    parser.add_argument("--before", default=os.environ.get("GITHUB_BEFORE", ""))
    parser.add_argument("--head", default=os.environ.get("GITHUB_SHA", ""))
    parser.add_argument("--forced", default=os.environ.get("GITHUB_FORCED", "false"))
    parser.add_argument("--github-output", type=pathlib.Path)
    args = parser.parse_args()

    is_forced = str(args.forced).strip().lower() == "true"
    if args.event != "push":
        result = classify_paths([], event_name=args.event)
    elif is_forced:
        result = classify_paths([], event_name="push", before_sha=args.before.strip(), forced=True)
    else:
        try:
            paths = git_changed_paths(args.repo, args.before.strip(), args.head.strip())
            result = classify_paths(paths, event_name="push", before_sha=args.before.strip(), forced=False)
        except (OSError, subprocess.SubprocessError, ValueError) as exc:
            result = {
                "run_android_full": True,
                "run_notice_tests": False,
                "reason": _sanitize_output_value(f"diff_unavailable:{type(exc).__name__}"),
            }

    print(json.dumps(result, ensure_ascii=False))
    if args.github_output:
        with args.github_output.open("a", encoding="utf-8", newline="\n") as fh:
            fh.write(f"run_android_full={'true' if result['run_android_full'] else 'false'}\n")
            fh.write(f"run_notice_tests={'true' if result['run_notice_tests'] else 'false'}\n")
            fh.write(f"reason={_sanitize_output_value(str(result['reason']))}\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
