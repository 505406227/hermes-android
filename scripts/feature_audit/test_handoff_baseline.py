"""Comprehensive negative, provenance, real-collector, and idempotency tests for handoff_baseline.py."""

from __future__ import annotations

import hashlib
import json
import subprocess
import sys
import tempfile
import time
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
SRC_FP_A = "a" * 64
SRC_FP_B = "b" * 64
APP_SHA = "1" * 64
TEST_SHA = "2" * 64
JUNIT_MAN_SHA = "3" * 64
VER_54 = {"versionName": "1.1.2", "versionCode": "54", "minSdk": "34", "targetSdk": "36"}


def _make_receipt(
    sha: str = SHA_B,
    source_digest: str = SRC_FP_B,
    version_code: int = 54,
    variant: str = "debug",
    env: str = "independent-build-host",
    apks=None,
    provenance=None,
    schema: str = hb.RECEIPT_SCHEMA,
    junit_summary=None,
    junit_problems=None,
    lint=None,
) -> dict:
    return {
        "schema": schema,
        "commit_sha": sha,
        "source_digest": source_digest,
        "version_code": version_code,
        "version_name": "1.1.2",
        "min_sdk": 34,
        "target_sdk": 36,
        "variant": variant,
        "environment": env,
        "apks": apks if apks is not None else {"app_sha256": APP_SHA, "test_sha256": TEST_SHA},
        "provenance": provenance
        if provenance is not None
        else {"mode": "in_build", "head_clean": True, "sentinel_mtime_ns": 1700000000000000000, "junit_manifest_sha256": JUNIT_MAN_SHA},
        "junit_summary": junit_summary or {"suites": 412, "tests": 4062, "failures": 0, "errors": 0, "skipped": 0, "problems": []},
        "junit_problems": junit_problems or [],
        "lint": lint or {"errors": 0, "warnings": 257, "hints": 30, "xml_sha256": "d" * 64},
    }


def _make_device_json(
    sha: str = SHA_B,
    source: str | None = SRC_FP_B,
    apks=None,
    api: int = 34,
    version_code: str = "54 minSdk=34 targetSdk=36",
    expected: int = 1,
    counts=None,
    cases=None,
    complete: bool = True,
    exit_code: int = 0,
    timed_out=None,
) -> dict:
    rep: dict = {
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
    }
    if source is not None:
        rep["source"] = source
    if apks is not None:
        rep["apks"] = apks
    else:
        rep["apks"] = [APP_SHA, TEST_SHA]
    return {"source_sha": sha, "session": "deadbeef", "test_report": rep}


def _binding(source_digest: str = SRC_FP_B, app_sha: str = APP_SHA, test_sha: str = TEST_SHA) -> dict:
    return {"source_digest": source_digest, "apks": [app_sha, test_sha]}


def _init_git_repo(repo: Path) -> str:
    subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
    subprocess.run(["git", "config", "user.email", "t@example.invalid"], cwd=repo, check=True)
    subprocess.run(["git", "config", "user.name", "T"], cwd=repo, check=True)
    (repo / "app").mkdir()
    (repo / "app/build.gradle.kts").write_text(
        'minSdk = 34\ntargetSdk = 36\nversionCode = 54\nversionName = "1.1.2"\n', encoding="utf-8"
    )
    (repo / "README.md").write_text("clean\n", encoding="utf-8")
    subprocess.run(["git", "add", "app/build.gradle.kts", "README.md"], cwd=repo, check=True)
    subprocess.run(["git", "commit", "-q", "-m", "c1"], cwd=repo, check=True)
    return subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()


class HandoffBaselineTest(unittest.TestCase):
    def test_merged_task_catalog_strict_6_columns_and_150_unique_tasks(self) -> None:
        loaded = matrix_facts.tasks()
        self.assertEqual(len(loaded), 150)
        for sample in ("AC01", "WB02", "WB04", "PH04", "OP12", "RD07", "AG05", "LK03"):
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

        fake_runs = [
            ({"ids": ["AC01.open"], "layer": "unit", "mode": "automated", "build": "1.0.8-debug (47)", "result": "pass"}, "r:1"),
            ({"ids": ["AC01.open"], "layer": "unit", "mode": "automated", "build": "1.1.2-debug (54)", "digest": SRC_FP_B, "result": "pass"}, "r:2"),
            ({"ids": ["AC01.open"], "layer": "unit", "mode": "automated", "build": "1.1.2-debug (54)", "digest": SRC_FP_A, "result": "fail"}, "r:3"),
        ]
        sa = hb.summarize_audit_runs(fake_runs, target_source_digest=SRC_FP_A)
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

    def test_collect_build_receipt_blocks_posthoc_stale_outputs_and_dirty_repo(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            repo = Path(td)
            sha = _init_git_repo(repo)
            out = repo / "build_out"
            jdir = out / "junit"
            jdir.mkdir(parents=True)
            junit_xml = jdir / "TEST-App.xml"
            junit_xml.write_text('<testsuite name="T" tests="1" failures="0" errors="0" skipped="0" time="0.1"><testcase name="a" classname="T" time="0.01"/></testsuite>', encoding="utf-8")
            lint_xml = out / "lint.xml"
            lint_xml.write_text('<issues format="6"/>', encoding="utf-8")
            app_apk = out / "app.apk"
            app_apk.write_bytes(b"app")
            test_apk = out / "test.apk"
            test_apk.write_bytes(b"test")

            # 1) Refuses post-hoc call with neither --exec nor --build-manifest.
            with self.assertRaises(ValueError):
                hb.collect_build_receipt(
                    repo=repo, junit_dir=jdir, lint_xml=lint_xml, app_apk=app_apk, test_apk=test_apk,
                    source_digest=SRC_FP_B, variant="debug", environment="host",
                )

            # 2) Refuses stale outputs untouched by --exec.
            time.sleep(0.05)
            with self.assertRaises(ValueError):
                hb.collect_build_receipt(
                    repo=repo, junit_dir=jdir, lint_xml=lint_xml, app_apk=app_apk, test_apk=test_apk,
                    source_digest=SRC_FP_B, variant="debug", environment="host",
                    exec_cmd=[sys.executable, "-c", "pass"],
                )

            # 3) Refuses dirty unrelated tracked file (not just build.gradle.kts).
            (repo / "README.md").write_text("dirty\n", encoding="utf-8")
            with self.assertRaises(ValueError):
                hb.collect_build_receipt(
                    repo=repo, junit_dir=jdir, lint_xml=lint_xml, app_apk=app_apk, test_apk=test_apk,
                    source_digest=SRC_FP_B, variant="debug", environment="host",
                    exec_cmd=[sys.executable, "-c", "pass"],
                )
            (repo / "README.md").write_text("clean\n", encoding="utf-8")

            # 4) Refuses stale JUnit XML even if APKs & lint are freshly rewritten.
            stale_writer = (
                "import pathlib; "
                f"pathlib.Path({str(lint_xml)!r}).write_text('<issues format=\"6\"/>', encoding='utf-8'); "
                f"pathlib.Path({str(app_apk)!r}).write_bytes(b'app-half'); "
                f"pathlib.Path({str(test_apk)!r}).write_bytes(b'test-half')"
            )
            with self.assertRaises(ValueError):
                hb.collect_build_receipt(
                    repo=repo, junit_dir=jdir, lint_xml=lint_xml, app_apk=app_apk, test_apk=test_apk,
                    source_digest=SRC_FP_B, variant="debug", environment="host",
                    exec_cmd=[sys.executable, "-c", stale_writer],
                )

            # 5) Succeeds when --exec genuinely writes fresh outputs on clean HEAD.
            writer = (
                "import pathlib; "
                f"pathlib.Path({str(junit_xml)!r}).write_text('<testsuite name=\"T\" tests=\"1\" failures=\"0\" errors=\"0\" skipped=\"0\" time=\"0.1\"><testcase name=\"a\" classname=\"T\" time=\"0.01\"/></testsuite>', encoding='utf-8'); "
                f"pathlib.Path({str(lint_xml)!r}).write_text('<issues format=\"6\"/>', encoding='utf-8'); "
                f"pathlib.Path({str(app_apk)!r}).write_bytes(b'app-fresh'); "
                f"pathlib.Path({str(test_apk)!r}).write_bytes(b'test-fresh')"
            )
            rec = hb.collect_build_receipt(
                repo=repo, junit_dir=jdir, lint_xml=lint_xml, app_apk=app_apk, test_apk=test_apk,
                source_digest=SRC_FP_B, variant="debug", environment="host",
                exec_cmd=[sys.executable, "-c", writer],
            )
            self.assertEqual(rec["schema"], hb.RECEIPT_SCHEMA)
            self.assertEqual(rec["commit_sha"], sha)
            self.assertEqual(rec["provenance"]["mode"], "in_build")
            self.assertEqual(rec["apks"]["app_sha256"], hashlib.sha256(b"app-fresh").hexdigest())

            # 6) Refuses --exec if HEAD changes during build.
            time.sleep(0.05)
            head_mover = (
                "import pathlib, subprocess; "
                f"pathlib.Path({str(repo / 'README.md')!r}).write_text('moved\\n', encoding='utf-8'); "
                "subprocess.run(['git', 'add', 'README.md'], check=True); "
                "subprocess.run(['git', 'commit', '-q', '-m', 'c2'], check=True); "
                f"pathlib.Path({str(junit_xml)!r}).write_text('<testsuite name=\"T\" tests=\"1\" failures=\"0\" errors=\"0\" skipped=\"0\" time=\"0.1\"><testcase name=\"a\" classname=\"T\" time=\"0.01\"/></testsuite>', encoding='utf-8'); "
                f"pathlib.Path({str(lint_xml)!r}).write_text('<issues format=\"6\"/>', encoding='utf-8'); "
                f"pathlib.Path({str(app_apk)!r}).write_bytes(b'app-moved'); "
                f"pathlib.Path({str(test_apk)!r}).write_bytes(b'test-moved')"
            )
            with self.assertRaises(ValueError):
                hb.collect_build_receipt(
                    repo=repo, junit_dir=jdir, lint_xml=lint_xml, app_apk=app_apk, test_apk=test_apk,
                    source_digest=SRC_FP_B, variant="debug", environment="host",
                    exec_cmd=[sys.executable, "-c", head_mover],
                )

    def test_collect_build_receipt_build_manifest_mode_and_mismatches(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            repo = Path(td)
            sha = _init_git_repo(repo)
            out = repo / "out"
            jdir = out / "junit"
            jdir.mkdir(parents=True)
            jxml = jdir / "TEST-App.xml"
            jxml.write_text('<testsuite name="T" tests="1" failures="0" errors="0" skipped="0" time="0.1"><testcase name="a" classname="T" time="0.01"/></testsuite>', encoding="utf-8")
            lxml = out / "lint.xml"
            lxml.write_text('<issues format="6"/>', encoding="utf-8")
            app_apk = out / "app.apk"
            app_apk.write_bytes(b"app-m")
            test_apk = out / "test.apk"
            test_apk.write_bytes(b"test-m")
            jman, _ = hb._junit_manifest(jdir)
            base_manifest = {
                "commit_sha": sha,
                "source_digest": SRC_FP_B,
                "app_sha256": hashlib.sha256(b"app-m").hexdigest(),
                "test_sha256": hashlib.sha256(b"test-m").hexdigest(),
                "lint_xml_sha256": hb._sha256_file(lxml),
                "junit_manifest_sha256": jman,
            }
            mpath = out / "manifest.json"
            mpath.write_text(json.dumps(base_manifest), encoding="utf-8")
            rec = hb.collect_build_receipt(
                repo=repo, junit_dir=jdir, lint_xml=lxml, app_apk=app_apk, test_apk=test_apk,
                source_digest=SRC_FP_B, variant="debug", environment="host", build_manifest=mpath,
            )
            self.assertEqual(rec["provenance"]["mode"], "build_manifest")
            rpath = out / "receipt.json"
            rpath.write_text(json.dumps(rec), encoding="utf-8")
            j, l, _e, b = hb.evaluate_build_receipt(rpath, sha, VER_54)
            self.assertEqual(j["status"], "pass")
            self.assertEqual(l["status"], "pass")
            self.assertIsNotNone(b)

            # Reject mismatched commit, source, app APK, lint XML, and junit manifest.
            for field, bad_val in (
                ("commit_sha", SHA_A),
                ("source_digest", SRC_FP_A),
                ("app_sha256", "9" * 64),
                ("lint_xml_sha256", "8" * 64),
                ("junit_manifest_sha256", "7" * 64),
            ):
                bad = dict(base_manifest, **{field: bad_val})
                mpath.write_text(json.dumps(bad), encoding="utf-8")
                with self.assertRaises(ValueError, msg=f"manifest mismatch on {field}"):
                    hb.collect_build_receipt(
                        repo=repo, junit_dir=jdir, lint_xml=lxml, app_apk=app_apk, test_apk=test_apk,
                        source_digest=SRC_FP_B, variant="debug", environment="host", build_manifest=mpath,
                    )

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
            junit, _lint, _env, binding = hb.evaluate_build_receipt(rec_path, SHA_B, VER_54)
            self.assertEqual(junit["status"], "fail")
            self.assertEqual(junit["failures"], 1)
            self.assertEqual(junit["skipped"], 1)
            self.assertIsNotNone(binding)

            (d / "TEST-fail.xml").write_text(
                '<testsuite name="T" tests="2" failures="0" errors="0" skipped="1" time="0.1">'
                '<testcase name="a" classname="T" time="0.01"/>'
                '<testcase name="c" classname="T" time="0.0"><skipped/></testcase>'
                "</testsuite>",
                encoding="utf-8",
            )
            summary2, problems2 = collect_junit_summary(d)
            rec_path.write_text(json.dumps(_make_receipt(junit_summary=summary2, junit_problems=problems2)), encoding="utf-8")
            junit2, _lint2, _env2, _binding2 = hb.evaluate_build_receipt(rec_path, SHA_B, VER_54)
            self.assertEqual(junit2["status"], "partial")
            self.assertEqual(junit2["skipped"], 1)

    def test_build_receipt_rejects_v1_wrong_sha_source_apks_or_provenance(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "r.json"
            for bad_rec in (
                _make_receipt(schema="hermes-build-receipt-v1"),
                _make_receipt(sha=SHA_A),
                _make_receipt(sha=SHA_B[:8]),
                _make_receipt(source_digest="not-hex"),
                _make_receipt(apks={"app_sha256": "bad", "test_sha256": TEST_SHA}),
                _make_receipt(provenance={"mode": "post_hoc", "head_clean": True, "junit_manifest_sha256": JUNIT_MAN_SHA}),
                _make_receipt(provenance={"mode": "in_build", "head_clean": False, "sentinel_mtime_ns": 1, "junit_manifest_sha256": JUNIT_MAN_SHA}),
                _make_receipt(provenance={"mode": "in_build", "head_clean": True, "junit_manifest_sha256": JUNIT_MAN_SHA}),
                _make_receipt(provenance={"mode": "build_manifest", "head_clean": True, "junit_manifest_sha256": JUNIT_MAN_SHA}),
                _make_receipt(version_code=47),
                {**_make_receipt(), "version_name": "9.9.9"},
                {**_make_receipt(), "min_sdk": 35},
                {**_make_receipt(), "target_sdk": 35},
                _make_receipt(variant="release"),
                _make_receipt(env=""),
                _make_receipt(junit_summary={"suites": "bad", "tests": 1, "failures": 0, "errors": 0, "skipped": 0}),
            ):
                p.write_text(json.dumps(bad_rec), encoding="utf-8")
                j, _l, _e, b = hb.evaluate_build_receipt(p, SHA_B, VER_54)
                self.assertIn(j["status"], ("mismatch", "invalid"))
                self.assertIsNone(b)

    def test_device_session_requires_real_frozen_source_fingerprint_and_apk_pair(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            sha_text_fp = hashlib.sha256(SHA_B.encode("utf-8")).hexdigest()
            cases = {
                "omitted_source": _make_device_json(source=None),
                "sha256_of_commit_text_rejected": _make_device_json(source=sha_text_fp),
                "wrong_source_fp": _make_device_json(source=SRC_FP_A),
                "wrong_apk_pair": _make_device_json(apks=["9" * 64, TEST_SHA]),
                "missing_apk_pair": {**(_make_device_json()), "test_report": {k: v for k, v in _make_device_json()["test_report"].items() if k != "apks"}},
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
                "non_iterable_duplicates": {**(_make_device_json()), "test_report": {**_make_device_json()["test_report"], "duplicates": True}},
                "conflicting_sha_keys": {**(_make_device_json()), "commit_sha": SHA_A},
                "non_dict_root": ["oops"],
            }
            for name, payload in cases.items():
                p = Path(td) / f"{name}.json"
                p.write_text(json.dumps(payload), encoding="utf-8")
                res = hb.evaluate_device_sessions(SHA_B, VER_54, [p], build_binding=_binding())[0]
                self.assertNotEqual(res["status"], "pass", f"{name} must not pass: {res}")

            good_p = Path(td) / "good.json"
            good_p.write_text(json.dumps(_make_device_json()), encoding="utf-8")
            # Without a matching v2 build receipt binding -> unverified (never pass).
            res_unbound = hb.evaluate_device_sessions(SHA_B, VER_54, [good_p], build_binding=None)[0]
            self.assertEqual(res_unbound["status"], "unverified")
            # With matching v2 build receipt binding -> pass.
            res_ok = hb.evaluate_device_sessions(SHA_B, VER_54, [good_p], build_binding=_binding())[0]
            self.assertEqual(res_ok["status"], "pass")

            # Direct flat lab.py:717 report (no test_report wrapper, no outer commit_sha) binds via receipt.
            flat_rep = dict(_make_device_json()["test_report"], session="hav-flat1234")
            flat_p = Path(td) / "flat_lab.json"
            flat_p.write_text(json.dumps(flat_rep), encoding="utf-8")
            self.assertEqual(
                hb.evaluate_device_sessions(SHA_B, VER_54, [flat_p], build_binding=None)[0]["status"],
                "unverified",
            )
            self.assertEqual(
                hb.evaluate_device_sessions(SHA_B, VER_54, [flat_p], build_binding=_binding(source_digest=SRC_FP_A))[0]["status"],
                "mismatch",
            )
            self.assertEqual(
                hb.evaluate_device_sessions(SHA_B, VER_54, [flat_p], build_binding=_binding())[0]["status"],
                "pass",
            )

    def test_strict_rejects_missing_or_zero_matched_runs_and_omitted_cli_digest_cannot_hide_fail(self) -> None:
        base_kwargs = dict(
            target_sha=SHA_B,
            versions=VER_54,
            runtime_versions=None,
            task_count=150,
            fact_count=5095,
            incomplete_count=0,
            gap_notes=0,
            runs_without_fact=0,
            junit={"status": "pass", "suites": 1, "tests": 1, "failures": 0, "errors": 0, "skipped": 0, "sha": SHA_B[:8]},
            lint={"status": "pass", "errors": 0, "warnings": 0, "hints": 0, "sha": SHA_B[:8]},
            devices=[{"session": "s", "status": "pass", "api": 34, "passed": 1, "expected": 1, "classes": 1}],
            ci={"status": "pass", "workflow": "Android 14+ CI", "runs": [{"runId": 1, "status": "completed", "conclusion": "success"}]},
        )
        # Missing targetDigest -> strict_ok False
        _md1, ok1 = hb.render_baseline_markdown(
            **base_kwargs,
            runs_summary={"totalRows": 1, "totalLinks": 1, "uniqueActions": 1, "missingDigest": 0, "allOutcomes": {"pass": 1}, "allAvailability": {}, "targetDigest": None, "matchedRows": 0, "matchedNonClean": False},
        )
        self.assertFalse(ok1)
        # Zero matchedRows -> strict_ok False
        _md2, ok2 = hb.render_baseline_markdown(
            **base_kwargs,
            runs_summary={"totalRows": 1, "totalLinks": 1, "uniqueActions": 1, "missingDigest": 0, "allOutcomes": {"pass": 1}, "allAvailability": {}, "targetDigest": SRC_FP_B, "matchedRows": 0, "matchedNonClean": False},
        )
        self.assertFalse(ok2)

        # #1717 end-to-end via CLI: omitting --source-digest while receipt carries SRC_FP_A MUST still catch runs fail -> exit 2!
        with tempfile.TemporaryDirectory() as td:
            repo = Path(td)
            sha = _init_git_repo(repo)
            (repo / "gateway/runtime").mkdir(parents=True)
            (repo / "gateway/runtime/runtime_payload.py").write_text(
                'VERSION = "1.1.2"\nCONNECTOR_VERSION = "2.0.4"\n', encoding="utf-8"
            )
            (repo / "docs/feature-audit/facts").mkdir(parents=True)
            (repo / "docs/feature-audit/runs").mkdir(parents=True)
            (repo / "docs/feature-coverage.md").write_text(
                "<!-- TASK_CATALOG_START -->\n| AC01 | 可达 | 手机 | g | s | t |\n<!-- TASK_CATALOG_END -->\n",
                encoding="utf-8",
            )
            (repo / "docs/feature-audit/facts/f.jsonl").write_text(
                json.dumps({"id": "AC01.open", "name": "n", "entry": "e", "path": "p", "condition": "c", "place": "手机", "net": "none", "services": [], "normal": "n", "degrade": "d", "recover": "r", "help": "direct", "text": "t", "why": "w", "check": "k"}) + "\n",
                encoding="utf-8",
            )
            (repo / "docs/feature-audit/runs/r.jsonl").write_text(
                json.dumps({"ids": ["AC01.open"], "layer": "unit", "mode": "automated", "build": "1.1.2-debug (54)", "digest": SRC_FP_A, "environment": "e", "case": "c", "result": "fail", "observed": "o", "limit": "l"}) + "\n",
                encoding="utf-8",
            )
            subprocess.run(["git", "add", "."], cwd=repo, check=True)
            subprocess.run(["git", "commit", "-q", "-m", "c2"], cwd=repo, check=True)
            sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()
            rec_p = repo / "rec.json"
            rec_p.write_text(json.dumps(_make_receipt(sha=sha, source_digest=SRC_FP_A)), encoding="utf-8")
            dev_p = repo / "flat.json"
            dev_p.write_text(json.dumps(dict(_make_device_json(sha=sha, source=SRC_FP_A)["test_report"], session="s1")), encoding="utf-8")
            ci_p = repo / "ci.json"
            ci_p.write_text(json.dumps([{"headSha": sha, "workflowName": "Android 14+ CI", "databaseId": 1, "status": "completed", "conclusion": "success"}]), encoding="utf-8")
            proc = subprocess.run(
                [
                    sys.executable,
                    str(HERE / "handoff_baseline.py"),
                    "--root", str(repo),
                    "--target-sha", sha,
                    "--build-receipt", str(rec_p),
                    "--device-json", str(dev_p),
                    "--ci-json", str(ci_p),
                    "--strict",
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
            )
            self.assertEqual(proc.returncode, 2, proc.stdout + proc.stderr)
            self.assertIn("fail 1", proc.stdout)

    def test_ci_runs_filters_by_workflow_and_renders_cancelled_accurately(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            p = Path(td) / "ci.json"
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

            # Standalone completed/cancelled -> "cancelled" (renders 已取消, NOT 待完成).
            p.write_text(
                json.dumps([{"headSha": SHA_B, "workflowName": "Android 14+ CI", "databaseId": 105, "status": "completed", "conclusion": "cancelled"}]),
                encoding="utf-8",
            )
            ci_cancelled = hb.evaluate_ci_runs(SHA_B, p)
            self.assertEqual(ci_cancelled["status"], "cancelled")
            md, strict_ok = hb.render_baseline_markdown(
                target_sha=SHA_B,
                versions=VER_54,
                runtime_versions=None,
                task_count=150,
                fact_count=5095,
                incomplete_count=0,
                gap_notes=460,
                runs_without_fact=0,
                runs_summary={"totalRows": 1, "totalLinks": 1, "uniqueActions": 1, "missingDigest": 0, "allOutcomes": {"pass": 1}, "allAvailability": {}, "targetDigest": None, "matchedRows": 0, "matchedNonClean": False},
                junit={"status": "unverified", "reason": "none"},
                lint={"status": "unverified", "reason": "none"},
                devices=[],
                ci=ci_cancelled,
            )
            self.assertFalse(strict_ok)
            self.assertIn("Android 14 (API 34) 模拟器", md)
            self.assertNotIn("Android 34", md)
            self.assertIn("（已取消）", md)
            self.assertNotIn("（待完成）", md)

            # Same workflow failure -> cancelled MUST stay fail!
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

            # Missing databaseId -> invalid.
            p.write_text(json.dumps([{"headSha": SHA_B, "workflowName": "Android 14+ CI", "status": "completed", "conclusion": "success"}]), encoding="utf-8")
            self.assertEqual(hb.evaluate_ci_runs(SHA_B, p)["status"], "invalid")

            # startup_failure -> fail.
            p.write_text(json.dumps([{"headSha": SHA_B, "workflowName": "Android 14+ CI", "databaseId": 300, "status": "completed", "conclusion": "startup_failure"}]), encoding="utf-8")
            self.assertEqual(hb.evaluate_ci_runs(SHA_B, p)["status"], "fail")

            # Same workflow failure -> success keeps status pass and notes priorFailure (#1772).
            p.write_text(
                json.dumps(
                    [
                        {"headSha": SHA_B, "workflowName": "Android 14+ CI", "databaseId": 400, "status": "completed", "conclusion": "failure"},
                        {"headSha": SHA_B, "workflowName": "Android 14+ CI", "databaseId": 401, "status": "completed", "conclusion": "success"},
                    ]
                ),
                encoding="utf-8",
            )
            ci_recovered = hb.evaluate_ci_runs(SHA_B, p)
            self.assertEqual(ci_recovered["status"], "pass")
            self.assertTrue(ci_recovered["priorFailure"])
            md_rec, _ok = hb.render_baseline_markdown(
                target_sha=SHA_B,
                versions=VER_54,
                runtime_versions=None,
                task_count=150,
                fact_count=5095,
                incomplete_count=0,
                gap_notes=460,
                runs_without_fact=0,
                runs_summary={"totalRows": 1, "totalLinks": 1, "uniqueActions": 1, "missingDigest": 0, "allOutcomes": {"pass": 1}, "allAvailability": {}, "targetDigest": None, "matchedRows": 0, "matchedNonClean": False},
                junit={"status": "unverified", "reason": "none"},
                lint={"status": "unverified", "reason": "none"},
                devices=[],
                ci=ci_recovered,
            )
            self.assertIn("`completed / success`（同工作流曾失败）", md_rec)

    def test_git_object_source_digest_cannot_be_overridden(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            repo = Path(td)
            _init_git_repo(repo)
            (repo / "gateway/runtime").mkdir(parents=True, exist_ok=True)
            (repo / "gateway/runtime/runtime_payload.py").write_text(
                'VERSION = "1.1.2"\nCONNECTOR_VERSION = "2.0.4"\n', encoding="utf-8"
            )
            (repo / "docs/feature-audit/facts").mkdir(parents=True, exist_ok=True)
            (repo / "docs/feature-audit/runs").mkdir(parents=True, exist_ok=True)
            (repo / "docs/feature-coverage.md").write_text(
                "<!-- TASK_CATALOG_START -->\n| AC01 | 可达 | 手机 | g | s | t |\n<!-- TASK_CATALOG_END -->\n",
                encoding="utf-8",
            )
            src = repo / "app/src/main/java/Sample.kt"
            src.parent.mkdir(parents=True, exist_ok=True)
            src.write_text("class Sample\n", encoding="utf-8")
            subprocess.run(["git", "add", "."], cwd=repo, check=True)
            subprocess.run(["git", "commit", "-q", "-m", "add-src"], cwd=repo, check=True)
            sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=repo, text=True).strip()
            expected = hb.derive_git_source_digest(repo, sha)
            self.assertIsNotNone(expected)
            assert expected is not None
            wrong = "0" * 64 if expected != "0" * 64 else "1" * 64
            proc = subprocess.run(
                [
                    sys.executable,
                    str(HERE / "handoff_baseline.py"),
                    "--root", str(repo),
                    "--target-sha", sha,
                    "--source-digest", wrong,
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("SOURCE_DIGEST_MISMATCH", proc.stderr)

            # Even without --source-digest, a v2 receipt carrying a wrong source_digest is rejected.
            bad_rec = repo / "bad_rec.json"
            bad_rec.write_text(json.dumps(_make_receipt(sha=sha, source_digest=wrong)), encoding="utf-8")
            proc_rec = subprocess.run(
                [
                    sys.executable,
                    str(HERE / "handoff_baseline.py"),
                    "--root", str(repo),
                    "--target-sha", sha,
                    "--build-receipt", str(bad_rec),
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
            )
            self.assertEqual(proc_rec.returncode, 0, proc_rec.stderr)
            self.assertIn("source_digest 不匹配", proc_rec.stdout)

    def test_reads_config_from_git_object_not_working_tree(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            repo = Path(td)
            sha = _init_git_repo(repo)
            (repo / "app/build.gradle.kts").write_text(
                'minSdk = 34\ntargetSdk = 36\nversionCode = 77\nversionName = "7.7.7"\n', encoding="utf-8"
            )
            parsed = hb.parse_gradle_versions_text(hb.read_git_blob(repo, sha, "app/build.gradle.kts"))
            self.assertEqual(parsed["versionCode"], "54")
            self.assertEqual(parsed["versionName"], "1.1.2")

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
            runs_summary={"totalRows": 2, "totalLinks": 3, "uniqueActions": 2, "missingDigest": 0, "allOutcomes": {"pass": 1, "fail": 1}, "allAvailability": {"partial": 1}, "targetDigest": SRC_FP_B, "matchedRows": 0, "matchedNonClean": False},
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
