"""Comprehensive negative, real-collector, and idempotency tests for handoff_baseline.py."""

from __future__ import annotations

import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPTS_DIR = HERE.parent
for _p in (str(HERE), str(SCRIPTS_DIR)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

from ci_verify_junit import collect_junit_summary  # noqa: E402
import handoff_baseline as hb  # noqa: E402
import matrix_facts  # noqa: E402

SHA_A = "2fdb07d4" + "0" * 32
SHA_B = "e041ea2b" + "1" * 32
DIG_A = "a" * 64
DIG_B = "b" * 64
VER_54 = {"versionName": "1.1.2", "versionCode": "54", "minSdk": "34", "targetSdk": "36"}


def _make_receipt(sha: str = SHA_B, version_code: int = 54, variant: str = "debug", env: str = "independent-build-host", junit_summary=None, junit_problems=None, lint=None) -> dict:
    return {
        "schema": "hermes-build-receipt-v1",
        "commit_sha": sha,
        "version_code": version_code,
        "version_name": "1.1.2",
        "min_sdk": 34,
        "target_sdk": 36,
        "variant": variant,
        "environment": env,
        "junit_summary": junit_summary or {"suites": 412, "tests": 4062, "failures": 0, "errors": 0, "skipped": 0, "problems": []},
        "junit_problems": junit_problems or [],
        "lint": lint or {"errors": 0, "warnings": 257, "hints": 30, "xml_sha256": "d" * 64},
    }


def _make_device_json(sha: str = SHA_B, api: int = 34, version_code: str = "54 minSdk=34 targetSdk=36", expected: int = 1, counts=None, cases=None, complete: bool = True, exit_code: int = 0, timed_out=None) -> dict:
    return {
        "source_sha": sha,
        "session": "deadbeef",
        "test_report": {
            "source": hashlib.sha256(sha.encode("utf-8")).hexdigest(),
            "api": api,
            "packages": [{"versionCode": version_code}],
            "expected": expected,
            "counts": counts if counts is not None else {"pass": 1},
            "cases": cases if cases is not None else [{"case": "app.T#a", "outcome": "pass"}],
            "complete": complete,
            "missing": [],
            "unexpected": [],
            "unfinished": [],
            "duplicates": [],
            "exit_code": exit_code,
            "timed_out": timed_out,
        },
    }


class HandoffBaselineTest(unittest.TestCase):
    def test_merged_task_catalog_strict_6_columns_and_150_unique_tasks(self) -> None:
        loaded = matrix_facts.tasks()
        self.assertEqual(len(loaded), 150)
        for sample in ("AC01", "WB02", "WB04", "PH04", "OP12", "LK03"):
            self.assertIn(sample, loaded)
            self.assertEqual(set(loaded[sample].keys()), {"status", "place", "goal", "scope", "tests"})

        with tempfile.TemporaryDirectory() as td:
            extra_col = Path(td) / "extra.md"
            extra_col.write_text(
                "<!-- TASK_CATALOG_START -->\n| AC01 | a | b | c | d | e | f |\n<!-- TASK_CATALOG_END -->\n",
                encoding="utf-8",
            )
            with self.assertRaises(ValueError):
                matrix_facts.tasks(extra_col)

            stray = Path(td) / "stray.md"
            stray.write_text(
                "| AC01 | a | b | c | d | e |\n<!-- TASK_CATALOG_START -->\n| AC02 | a | b | c | d | e |\n<!-- TASK_CATALOG_END -->\n",
                encoding="utf-8",
            )
            with self.assertRaises(ValueError):
                matrix_facts.tasks(stray)

    def test_live_runs_unique_actions_and_matched_failure_sets_strict_false(self) -> None:
        scope = matrix_facts.tasks()
        _facts, _src, runs = matrix_facts.read_facts(matrix_facts.DOC, scope)
        s = hb.summarize_audit_runs(runs, target_source_digest="c" * 64)
        self.assertEqual(s["totalRows"], 2165)
        self.assertEqual(s["totalLinks"], 4873)
        self.assertEqual(s["uniqueActions"], 1068)
        self.assertEqual(s["allOutcomes"].get("fail"), 93)
        self.assertEqual(s["allOutcomes"].get("untested"), 5)
        self.assertEqual(s["missingDigest"], 1)
        self.assertEqual(s["matchedRows"], 0)

        # Matched failing row MUST make strict_ok False!
        fake_runs = [
            ({"ids": ["AC01.open"], "layer": "unit", "mode": "automated", "build": "1.0.8-debug (47) · 2026-12-22T20:49:54.443Z", "result": "pass"}, "r:1"),
            ({"ids": ["AC01.open"], "layer": "unit", "mode": "automated", "build": "1.1.2-debug (54)", "digest": DIG_B, "result": "pass"}, "r:2"),
            ({"ids": ["AC01.open"], "layer": "unit", "mode": "automated", "build": "1.1.2-debug (54)", "digest": DIG_A, "result": "fail"}, "r:3"),
        ]
        sa = hb.summarize_audit_runs(fake_runs, target_source_digest=DIG_A)
        self.assertEqual(sa["matchedRows"], 1)
        self.assertTrue(sa["matchedNonClean"])
        _md, strict_ok = hb.render_baseline_markdown(
            target_sha=SHA_A,
            versions=VER_54,
            runtime_versions=None,
            task_count=150,
            fact_count=5095,
            incomplete_count=0,
            gap_notes=460,
            runs_without_fact=0,
            runs_summary=sa,
            junit={"status": "pass", "suites": 1, "tests": 1, "failures": 0, "errors": 0, "skipped": 0, "sha": SHA_A[:8]},
            lint={"status": "pass", "errors": 0, "warnings": 0, "hints": 0, "sha": SHA_A[:8]},
            devices=[{"session": "s", "status": "pass", "api": 34, "passed": 1, "expected": 1, "classes": 1}],
            ci={"status": "pass", "workflow": "Android 14+ CI", "runs": [{"runId": 1, "status": "completed", "conclusion": "success"}]},
        )
        self.assertFalse(strict_ok)

    def test_real_collect_junit_summary_preserves_fail_and_skip_despite_problems(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            d = Path(td)
            (d / "TEST-fail.xml").write_text(
                '<testsuite name="T" tests="3" failures="1" errors="0" skipped="1" time="0.1">'
                '<testcase name="a" classname="T" time="0.01"/>'
                '<testcase name="b" classname="T" time="0.01"><failure message="boom"/></testcase>'
                '<testcase name="c" classname="T" time="0.0"><skipped/></testcase>'
                "</testsuite>",
                encoding="utf-8",
            )
            summary, problems = collect_junit_summary(d)
            self.assertTrue(problems)
            rec_path = d / "receipt.json"
            rec_path.write_text(json.dumps(_make_receipt(junit_summary=summary, junit_problems=problems)), encoding="utf-8")
            junit, _lint, _env = hb.evaluate_build_receipt(rec_path, SHA_B, VER_54)
            self.assertEqual(junit["status"], "fail")
            self.assertEqual(junit["failures"], 1)
            self.assertEqual(junit["skipped"], 1)

            (d / "TEST-fail.xml").write_text(
                '<testsuite name="T" tests="2" failures="0" errors="0" skipped="1" time="0.1">'
                '<testcase name="a" classname="T" time="0.01"/>'
                '<testcase name="c" classname="T" time="0.0"><skipped/></testcase>'
                "</testsuite>",
                encoding="utf-8",
            )
            summary2, problems2 = collect_junit_summary(d)
            rec_path.write_text(json.dumps(_make_receipt(junit_summary=summary2, junit_problems=problems2)), encoding="utf-8")
            junit2, _lint2, _env2 = hb.evaluate_build_receipt(rec_path, SHA_B, VER_54)
            self.assertEqual(junit2["status"], "partial")
            self.assertEqual(junit2["skipped"], 1)

    def test_build_receipt_rejects_wrong_sha_build_variant_or_missing_env(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "r.json"
            for bad_rec in (
                _make_receipt(sha=SHA_A),
                _make_receipt(sha=SHA_B[:8]),
                _make_receipt(version_code=47),
                _make_receipt(variant="release"),
                _make_receipt(env=""),
                _make_receipt(junit_summary={"suites": "bad", "tests": 1, "failures": 0, "errors": 0, "skipped": 0}),
            ):
                p.write_text(json.dumps(bad_rec), encoding="utf-8")
                j, _l, _e = hb.evaluate_build_receipt(p, SHA_B, VER_54)
                self.assertIn(j["status"], ("mismatch", "invalid"))

    def test_device_session_enforces_lab_contract_assumption_and_case_tally(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            cases = {
                "short_sha": _make_device_json(sha=SHA_B[:8]),
                "api_35": _make_device_json(api=35),
                "build_47": _make_device_json(version_code="47 minSdk=34 targetSdk=36"),
                "contradiction": _make_device_json(expected=1, counts={"pass": 1}, cases=[{"case": "T#a", "outcome": "fail"}]),
                "assumption_only": _make_device_json(expected=1, counts={"assumption": 1}, cases=[{"case": "T#a", "outcome": "assumption"}]),
                "pass_plus_assumption": _make_device_json(expected=2, counts={"pass": 1, "assumption": 1}, cases=[{"case": "T#a", "outcome": "pass"}, {"case": "T#b", "outcome": "assumption"}]),
                "timed_out": _make_device_json(timed_out=True),
                "exit_code_1": _make_device_json(exit_code=1),
                "exit_code_bool_false": _make_device_json(exit_code=False),
                "duplicate_cases": _make_device_json(expected=2, counts={"pass": 2}, cases=[{"case": "T#a", "outcome": "pass"}, {"case": "T#a", "outcome": "pass"}]),
                "unknown_outcome": _make_device_json(expected=1, counts={"pass": 0}, cases=[{"case": "T#a", "outcome": "unknown"}]),
                "non_dict_root": ["oops"],
            }
            for name, payload in cases.items():
                p = Path(td) / f"{name}.json"
                p.write_text(json.dumps(payload), encoding="utf-8")
                res = hb.evaluate_device_sessions(SHA_B, VER_54, [p])[0]
                self.assertNotEqual(res["status"], "pass", f"{name} must not pass: {res}")

            good_p = Path(td) / "good.json"
            good_p.write_text(json.dumps(_make_device_json()), encoding="utf-8")
            good_res = hb.evaluate_device_sessions(SHA_B, VER_54, [good_p])[0]
            self.assertEqual(good_res["status"], "pass")

    def test_ci_runs_filters_by_workflow_and_handles_prior_failure_and_malformed(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "ci.json"
            # Different green workflow with larger ID MUST NOT mask Android 14+ CI failure!
            p.write_text(
                json.dumps(
                    [
                        {"headSha": SHA_B, "workflowName": "Android 14+ CI", "databaseId": 100, "status": "completed", "conclusion": "failure"},
                        {"headSha": SHA_B, "workflowName": "Docs Check", "databaseId": 200, "status": "completed", "conclusion": "success"},
                    ]
                ),
                encoding="utf-8",
            )
            self.assertEqual(hb.evaluate_ci_runs(SHA_B, p)["status"], "fail")

            # Same workflow failure -> cancelled MUST NOT downgrade to pending!
            p.write_text(
                json.dumps(
                    [
                        {"headSha": SHA_B, "workflowName": "Android 14+ CI", "databaseId": 100, "status": "completed", "conclusion": "failure"},
                        {"headSha": SHA_B, "workflowName": "Android 14+ CI", "databaseId": 101, "status": "completed", "conclusion": "cancelled"},
                    ]
                ),
                encoding="utf-8",
            )
            self.assertEqual(hb.evaluate_ci_runs(SHA_B, p)["status"], "fail")

            # Missing databaseId MUST return invalid (never render runs/None).
            p.write_text(json.dumps([{"headSha": SHA_B, "workflowName": "Android 14+ CI", "status": "completed", "conclusion": "success"}]), encoding="utf-8")
            self.assertEqual(hb.evaluate_ci_runs(SHA_B, p)["status"], "invalid")

            # startup_failure maps to fail.
            p.write_text(json.dumps([{"headSha": SHA_B, "workflowName": "Android 14+ CI", "databaseId": 300, "status": "completed", "conclusion": "startup_failure"}]), encoding="utf-8")
            self.assertEqual(hb.evaluate_ci_runs(SHA_B, p)["status"], "fail")

    def test_reads_config_from_git_object_not_working_tree(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            repo = Path(td)
            subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.email", "t@example.invalid"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.name", "T"], cwd=repo, check=True)
            (repo / "app").mkdir()
            gradle = repo / "app/build.gradle.kts"
            gradle.write_text('minSdk = 34\ntargetSdk = 36\nversionCode = 99\nversionName = "9.9.9"\n', encoding="utf-8")
            subprocess.run(["git", "add", "app/build.gradle.kts"], cwd=repo, check=True)
            subprocess.run(["git", "commit", "-q", "-m", "c1"], cwd=repo, check=True)
            sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()
            # Dirty working tree with different versionCode!
            gradle.write_text('minSdk = 34\ntargetSdk = 36\nversionCode = 77\nversionName = "7.7.7"\n', encoding="utf-8")
            parsed = hb.parse_gradle_versions_text(hb.read_git_blob(repo, sha, "app/build.gradle.kts"))
            self.assertEqual(parsed["versionCode"], "99")
            self.assertEqual(parsed["versionName"], "9.9.9")

    def test_2x_idempotency_preserves_manual_prose_and_anchors(self) -> None:
        block, strict_ok = hb.render_baseline_markdown(
            target_sha=SHA_B,
            versions={"versionName": "9.9.9", "versionCode": "99", "minSdk": "34", "targetSdk": "36"},
            runtime_versions={"hermesVersion": "1.1.2", "connectorVersion": "2.0.4"},
            task_count=150,
            fact_count=5095,
            incomplete_count=0,
            gap_notes=460,
            runs_without_fact=0,
            runs_summary={"totalRows": 2, "totalLinks": 3, "uniqueActions": 2, "missingDigest": 0, "allOutcomes": {"pass": 1, "fail": 1}, "allAvailability": {"partial": 1}, "targetDigest": DIG_B, "matchedRows": 0, "matchedNonClean": False},
            junit={"status": "pass", "suites": 3, "tests": 7, "failures": 0, "errors": 0, "skipped": 0, "sha": SHA_B[:8], "environment": "independent-build-host"},
            lint={"status": "pass", "errors": 0, "warnings": 0, "hints": 0, "sha": SHA_B[:8], "environment": "independent-build-host"},
            devices=[],
            ci={"status": "unverified", "reason": "none"},
        )
        self.assertFalse(strict_ok)
        self.assertIn("versionCode=99", block)
        self.assertIn("3 套 / 7 项", block)
        doc = f"# H\n\n## 正式工作区与整合基线\n\n### 当前状态\n\n{hb.START_MARKER}\nold\n{hb.END_MARKER}\n\n手工保留：构建 53。\n"
        once = hb.replace_auto_block(doc, block)
        twice = hb.replace_auto_block(once, block)
        self.assertEqual(once, twice)
        self.assertIn("手工保留：构建 53。", twice)


if __name__ == "__main__":
    unittest.main()
