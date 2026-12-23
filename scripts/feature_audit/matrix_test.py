"""Small in-memory checks. Run with python -B scripts/feature_audit/matrix_test.py."""

from collections import defaultdict
import hashlib
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from matrix_controls import key_for, route_callbacks, uses
from matrix_facts import fact_record, missing, run_record, unique_keys
from matrix_index import FROZEN, Inventory, partition_variants
from matrix_report import display, make_support
from matrix_review import FactBook, LANES, inspect_fact, pass_keys, pass_set, review_record
from matrix_scope import closure, disposition, work_queues
from matrix_trace import conditional, identifiers, matches_arity, override_table, written
from matrix_validation import acceptance, accepted_cases, effective_outcome, run_bucket, run_conflicts, run_key, validation_record


class EvidenceTest(unittest.TestCase):
    tasks = {"RD01": {}}

    def setUp(self):
        self.row = {
            "ids": ["RD01.example"], "layer": "emulator", "mode": "simulated", "result": "pass",
            "case": "restore", "build": "test", "environment": "API 34", "observed": "ok", "limit": "local",
        }

    def test_nonlocal_and_path(self):
        with self.assertRaises(ValueError):
            fact_record({"id": "RD01.example", "net": "none", "services": ["service"]}, self.tasks)
        with self.assertRaises(ValueError):
            fact_record({"id": "RD01.example", "source": ["../Secret.kt#secret"]}, self.tasks)
        with self.assertRaises(ValueError):
            unique_keys([("id", "one"), ("id", "two")])
        self.assertIn("change", missing({"previous": ["ui-test"]}))
        self.assertIn("net", missing({}))

    def test_static_cannot_assert_runtime(self):
        run_record(self.row, self.tasks)
        with self.assertRaises(ValueError):
            run_record(dict(self.row, layer="source"), self.tasks)
        with self.assertRaises(ValueError):
            run_record(dict(self.row, layer="compile", availability="available"), self.tasks)
        with self.assertRaises(ValueError):
            run_record(dict(self.row, mode="static"), self.tasks)
        self.assertFalse(pass_set([self.row, dict(self.row, result="fail")], ["emulator"]))

    def test_verification_signature_includes_outcomes(self):
        def check(rows, claims=(), reviewer="owner"):
            return acceptance("code", "fact", reviewer, rows, claims, True)
        key, cases, gaps = check([self.row])
        self.assertTrue(gaps)
        claim = dict(id="RD01.example", reviewer="independent", fingerprint=key,
                     verdict="accept", cases=cases, note="checked")
        validation_record(claim, self.tasks)
        claims = [(claim, "test:1")]
        self.assertFalse(check([self.row], claims)[2])
        self.assertTrue(check([self.row], claims, "independent")[2])
        self.assertTrue(check([dict(self.row, layer="unit")], claims)[2])
        self.assertTrue(check([dict(self.row, result="fail")], claims)[2])
        with self.assertRaises(ValueError):
            validation_record(dict(claim, cases=[]), self.tasks)

    def test_history_must_exist(self):
        index = SimpleNamespace(keys={"ui-1": {"digest": "a"}}, source_digest=FROZEN)
        row = dict(integration=["ui-1"])
        _, key, gaps = inspect_fact(row, index, {}, {})
        self.assertFalse(gaps)
        index.source_digest = "different"
        self.assertTrue(inspect_fact(row, index, {}, {})[2])
        self.assertNotEqual(key, inspect_fact(row, index, {}, {"integration": {"ui-1": {"digest": "b"}}})[1])

    def test_overloads(self):
        index = SimpleNamespace(files={"F.kt": {}}, symbols={("F.kt", "value"): ["p", "f"]}, api={},
                                decls={"p": dict(owner="C.value", kind="property"),
                                       "f": dict(owner="C.value", kind="function")})
        self.assertTrue(Inventory.find_symbol(index, "F.kt#value")[1])
        self.assertEqual(Inventory.find_symbol(index, "F.kt#C.value()"), (["f"], ""))

    def test_dispatch_traces(self):
        decl = dict(params={"first": ["String", "", False], "last": ["String", '""', False]})
        self.assertTrue(matches_arity(decl, dict(args=[["first", 1, 1]])))
        self.assertFalse(matches_arity(decl, dict(args=[])))
        self.assertFalse(matches_arity(decl, dict(args=[["other", 1, 1]])))
        pool = {"iface": dict(kind="class", name="Client"), "impl": dict(kind="class", name="Real", extends=["Client"]),
                "read": dict(kind="function", parent="iface", name="refresh"),
                "real": dict(kind="function", parent="impl", name="refresh", override=True)}
        self.assertEqual(override_table(pool)["read"][0].target, "real")

    def test_state_links_respect_conditions(self):
        self.assertEqual(written("model?.visible = true"), ("model.visible", "true"))
        self.assertEqual(identifiers('ready && status?.ok && title == "hidden"'), {"ready", "status.ok", "title"})
        self.assertFalse(list(conditional([["unless", "ready"]], "ready", "true")))
        self.assertFalse(list(conditional([["if", "ready2"]], "ready", "true")))
        self.assertEqual(list(conditional([["if", "!ready"]], "ready", "false")), ["guard"])

    def test_forwarding_tracks_instances_and_cycles(self):
        leaf = dict(call="a", declaration="p", parameters={"refresh": "onRefresh"})
        site = dict(call="b", declaration="q", parameters={"onRefresh": "{ go() }"})
        self.assertEqual(list(route_callbacks(leaf, {"p": [site]}, "refresh"))[0][2], ("a", "b"))
        recursive = dict(leaf, parameters={"refresh": "refresh"})
        self.assertIn("递归", list(route_callbacks(recursive, {"p": [recursive]}, "refresh"))[0][3])
        self.assertIn("默认", list(route_callbacks(leaf, {}, "omitted"))[0][3])

    def test_unexpanded_consumer_and_options_are_preserved(self):
        link = dict(page="p", call="1", choices=[], control="Row", parameters={})
        action = dict(file="F.kt", line=1, owner="row", declaration="p", page="p", call="inner", control="Box",
                      trace=["inner"], options=[dict(source="rows", values=[])], option=[], conditions=[], target="click")
        index = SimpleNamespace(table=lambda name: [link], actions={"ui-1": action})
        entries = list(uses(index))
        self.assertEqual([k for k, _ in entries], ["iteration", "consumer"])
        self.assertEqual(entries[1][1]["possible"], ["ui-1"])
        old = key_for(*entries[0])
        self.assertEqual(old, key_for("iteration", dict(entries[0][1], line=42)))
        self.assertNotEqual(old, key_for("iteration", dict(entries[0][1], slot=2)))

    def test_no_denominator_without_independence(self):
        book = SimpleNamespace(snapshots={}, runs=[], confirmed={"a"}, supported={"a"}, facts={"a": {}},
                               review={}, validation={}, lanes=[])
        inv = SimpleNamespace(source_digest="code", manifest_net=dict(inputDigest="input"))
        results = dict(missingTaskIndex=[], reviewWithoutRecords=[], runsWithoutRecords=[],
                       validationWithoutRecords=[], investigatedNetwork=1, investigatedGuidance=1)
        queues = dict(pending={}, unmatchedAssignments=[], staleDecisions=[])
        histories = dict(previous={}, integration={})
        def status():
            return closure(inv, book, results, queues, histories, True)
        before = status()
        self.assertIsNone(before["denominator"])
        book.lanes = [(dict(digest="code", lane=name, snapshot=before["snapshot"], conclusion="accept"), "file")
                      for name in LANES]
        self.assertEqual(status()["networkPercent"], 100)
        queues["pending"] = {"source": 1}
        self.assertIsNone(status()["networkPercent"])

    def test_disposition_and_csv(self):
        with self.assertRaises(ValueError):
            disposition(dict(key="k", fingerprint="a"*64, reviewer="a", category="linked",
                             ids=[], reason="test"), self.tasks)
        self.assertTrue(display(" =SUM(A1)").startswith("'"))
        self.assertTrue(display("@text").startswith("'"))
        self.assertEqual(display("普通文本"), "普通文本")

    def test_acceptance_blocks_partial_wrong_digest_and_conflicts(self):
        partial = dict(self.row, availability="partial")
        _, cases, gaps = acceptance("code", "fact", "owner", [partial], [], True)
        self.assertEqual(cases, ["restore"])
        self.assertTrue(any("缺少正常可用路径" in g for g in gaps))
        _, cases, gaps = acceptance("code", "fact", "owner", [dict(self.row, availability="unavailable")], [], True)
        self.assertEqual(cases, ["restore"])
        self.assertTrue(any("缺少正常可用路径" in g for g in gaps))
        _, cases, gaps = acceptance("code", "fact", "owner", [dict(self.row, availability="unknown")], [], True)
        self.assertEqual(cases, [])
        self.assertTrue(any("未知" in g for g in gaps))
        normal_and_degraded = [
            dict(self.row, case="online_ok", mode="real", availability="available"),
            dict(self.row, case="offline_degrade", mode="simulated", availability="partial"),
        ]
        key_nd, cases_nd, gaps_nd = acceptance("code", "fact", "owner", normal_and_degraded, [], True)
        self.assertEqual(cases_nd, ["offline_degrade", "online_ok"])
        self.assertTrue(all("降级" not in g for g in gaps_nd))
        nd_claim = (dict(id="RD01.example", reviewer="bob", fingerprint=key_nd,
                         verdict="accept", cases=cases_nd, note="normal+degrade"), "r:nd")
        self.assertFalse(acceptance("code", "fact", "owner", normal_and_degraded, [nd_claim], True)[2])
        _, cases, gaps = acceptance("code", "fact", "owner", [dict(self.row, layer="source", mode="static")], [], True)
        self.assertEqual(cases, [])
        self.assertTrue(gaps)
        compile_fail = [self.row, dict(self.row, layer="compile", mode="automated", result="fail")]
        _, _, gaps = acceptance("code", "fact", "owner", compile_fail, [], True)
        self.assertTrue(any("构建或静态检查失败" in g for g in gaps))
        conflict = [dict(self.row, result="fail"), dict(self.row, result="pass")]
        _, cases, gaps = acceptance("code", "fact", "owner", conflict, [], True)
        self.assertEqual(cases, [])
        self.assertTrue(any("冲突" in g for g in gaps))
        other_rk_untested = [dict(self.row, mode="real"), dict(self.row, mode="simulated", result="untested")]
        _, cases, gaps = acceptance("code", "fact", "owner", other_rk_untested, [], True)
        self.assertEqual(cases, ["restore"])
        self.assertTrue(any("未执行" in g for g in gaps))
        wrong = dict(self.row, digest="0" * 64)
        _, cases, gaps = acceptance("code", "fact", "owner", [wrong], [], True)
        self.assertEqual(cases, [])
        self.assertTrue(any("代码指纹" in g for g in gaps))
        _, cases, gaps = acceptance("code", "fact", "owner", [self.row], [], True, require_digest=True)
        self.assertEqual(cases, [])
        self.assertTrue(any("代码指纹" in g for g in gaps))
        key_cur, cases_cur, _ = acceptance("code", "fact", "owner", [self.row], [], True)
        stale_claim = (dict(id="RD01.example", reviewer="bob", fingerprint="9" * 64,
                            verdict="accept", cases=cases_cur, note="old"), "r:old")
        valid_claim = (dict(id="RD01.example", reviewer="carol", fingerprint=key_cur,
                            verdict="accept", cases=cases_cur, note="new"), "r:new")
        self.assertTrue(acceptance("code", "fact", "owner", [self.row], [stale_claim], True)[2])
        self.assertFalse(acceptance("code", "fact", "owner", [self.row], [stale_claim, valid_claim], True)[2])
        self.assertTrue(acceptance("code", "fact", "Alice", [self.row], [
            (dict(id="RD01.example", reviewer=" alice ", fingerprint=key_cur,
                  verdict="accept", cases=["restore"], note="self"), "r:1"),
        ], True)[2])

    def test_pass_set_rejects_partial_static_and_cross_digest(self):
        self.assertFalse(pass_set([dict(self.row, availability="partial")], ["emulator"]))
        self.assertFalse(pass_set([dict(self.row, layer="source", mode="static")], ["source", "emulator"]))
        self.assertFalse(pass_set([self.row, dict(self.row, result="untested")], ["emulator"]))
        self.assertFalse(pass_set([dict(self.row, digest="a" * 64), dict(self.row, digest="b" * 64)], ["emulator"]))
        self.assertFalse(pass_set([self.row], ["emulator"], source="a" * 64))
        self.assertEqual(
            pass_set([dict(self.row, digest="a" * 64, result="fail"), dict(self.row, digest="b" * 64)], ["emulator"], source="b" * 64),
            {"restore"},
        )
        same_case_compile = [dict(self.row, layer="compile", mode="automated"), self.row]
        self.assertEqual(pass_keys(same_case_compile, ["emulator", "compile"]), {run_key(self.row)})
        real_and_partial = [
            dict(self.row, mode="real", availability="available"),
            dict(self.row, mode="simulated", availability="partial"),
        ]
        self.assertEqual(pass_keys(real_and_partial, ["emulator"]), {run_key(real_and_partial[0])})

    def test_run_buckets_and_outcomes_stay_distinct(self):
        self.assertEqual(run_bucket(dict(self.row, layer="device", mode="real")), "device_real")
        self.assertEqual(run_bucket(dict(self.row, layer="emulator", mode="real")), "emulator_real")
        self.assertEqual(run_bucket(dict(self.row, layer="emulator", mode="automated")), "emulator_automated")
        self.assertEqual(run_bucket(dict(self.row, layer="emulator", mode="simulated")), "emulator_simulated")
        self.assertEqual(run_bucket(dict(self.row, layer="hermes", mode="real")), "real_service")
        self.assertEqual(run_bucket(dict(self.row, layer="model", mode="automated")), "service_automated")
        self.assertEqual(run_bucket(dict(self.row, layer="model", mode="simulated")), "service_simulated")
        self.assertEqual(run_bucket(dict(self.row, layer="unit", mode="automated")), "unit")
        self.assertEqual(run_bucket(dict(self.row, layer="source", mode="static")), "source_static")
        self.assertEqual(effective_outcome(dict(self.row, availability="partial")), "partial")
        self.assertEqual(effective_outcome(dict(self.row, result="fail", availability="partial")), "fail")
        self.assertEqual(effective_outcome(dict(self.row, availability="available")), "pass")

    def test_active_tree_variants_are_preserved_and_stale_flagged(self):
        loaded = {
            "v-ok": dict(id="v-ok", anchors=["ui-1"], option="opt", target="t", evidence="ev"),
            "v-stale": dict(id="v-stale", anchors=["ui-1", "ui-gone"], option="opt2", target="t2", evidence="ev2"),
            "ui-1": dict(id="ui-1", anchors=["ui-1"], option="opt3", target="t3", evidence="ev3"),
        }
        active, stale = partition_variants(loaded, {"ui-1"}, {"net-1"})
        self.assertEqual(set(active), {"v-ok"})
        self.assertEqual(stale["v-stale"]["missingAnchors"], ["ui-gone"])
        self.assertEqual(stale["ui-1"]["conflict"], "id-collision")
        captured = {}

        class FakeTables:
            def csv(self, name, header):
                rows = captured[name] = []
                return lambda *cols: rows.append(cols)

        inv = SimpleNamespace(
            source_digest="active",
            variants=active,
            stale_variants=stale,
            variant_sources=dict(mode="active-carried", variantsFilePresent=True, reviewsFilePresent=False),
            actions={"ui-1": dict(file="app/src/A.kt", line=10, owner="A", trace=[], page=None)},
            services={},
            reviews={},
            routing=SimpleNamespace(suggest=lambda row: ("RD01",)),
            table=lambda name: [],
        )
        graph = SimpleNamespace(uncertain_keys=set(), calls={}, edges={})
        make_support(inv, graph, FakeTables(), {})
        self.assertEqual({row[0] for row in captured["variants"]}, {"v-ok", "v-stale", "ui-1"})
        self.assertTrue(any("非冻结基线" in row[11] for row in captured["supplement"] if row[0] == "v-ok"))

    def test_factbook_reconciliation_and_unbound_service(self):
        digest_now = "c" * 64
        captured = {}

        class FakeTables:
            def csv(self, name, header):
                rows = captured[name] = []
                return lambda *cols: rows.append(cols)

        def base_fact(fid, net, services, anchors=()):
            return dict(
                id=fid, name=fid, entry="e", source=["A.kt#f"], path="p", condition="c",
                place="手机", net=net, services=services, normal="n", degrade="d", recover="r",
                help="direct", text="t", why="w", check="k", anchors=list(anchors),
            )

        local = base_fact("RD01.local", "none", [])
        remote = base_fact("RD01.remote", "required", ["api.example"], anchors=["ui-1"])
        desc = base_fact("RD01.desc", "optional", ["系统文件选择器（可能联网）"], anchors=["ui-1"])
        book = FactBook.__new__(FactBook)
        book.facts = {"RD01.local": local, "RD01.remote": remote, "RD01.desc": desc}
        book.files = {
            "RD01.local": "facts/alice.jsonl:1",
            "RD01.remote": "facts/alice.jsonl:2",
            "RD01.desc": "facts/alice.jsonl:3",
        }
        book.review = defaultdict(list)
        book.validation = defaultdict(list)
        book.lanes = []
        book.assigned = defaultdict(set, {"ui-1": {"RD01.remote", "RD01.desc"}})
        book.prior = defaultdict(list)
        book.supported = set()
        book.confirmed = set()
        book.snapshots = {}
        shared_run = dict(
            ids=["RD01.local", "RD01.remote"], layer="emulator", mode="simulated", digest=digest_now,
            build="b1", environment="API 34", case="both", result="pass", observed="ok", limit="sim",
        )
        partial_run = dict(
            ids=["RD01.local"], layer="emulator", mode="real", digest=digest_now,
            build="b1", environment="API 34", case="only_open", result="pass", availability="partial",
            observed="handoff", limit="partial",
        )
        old_orphan = dict(
            ids=["RD01.retired"], layer="emulator", mode="real", digest="1" * 64,
            build="b0", environment="API 34", case="legacy", result="pass", observed="old", limit="old",
        )
        book.runs = [(shared_run, "runs/r.jsonl:1"), (partial_run, "runs/r.jsonl:2"), (old_orphan, "runs/r.jsonl:3")]
        book.versions = defaultdict(list, {
            "RD01.local": [shared_run, partial_run],
            "RD01.remote": [shared_run],
            "RD01.retired": [old_orphan],
        })
        inv = SimpleNamespace(
            source_digest=digest_now,
            tasks={"RD01": dict(goal="g")},
            keys={"ui-1": dict(digest="k1")},
            actions={"ui-1": dict(file="app/src/A.kt", line=1, owner="A")},
            services={"net-1": dict(file="app/src/A.kt", line=2, owner="f", service_id="api.example",
                                    operation="GET", endpoint="/v1")},
            catalog={"api.example": {}},
            decls={"d1": dict(file="app/src/A.kt", line=1, owner="A.f")},
            files={"app/src/A.kt": dict(sha256="f" * 64)},
            variants={},
            stale_variants={},
            variant_sources=dict(mode="active-carried", variantsFilePresent=False, reviewsFilePresent=False),
            find_symbol=lambda spec: (["d1"], ""),
        )
        book.export(inv, FakeTables(), {}, {})
        _, remote_sig, _ = inspect_fact(remote, inv, {}, {})
        _, local_sig, _ = inspect_fact(local, inv, {}, {})
        _, desc_sig, _ = inspect_fact(desc, inv, {}, {})
        book.review["RD01.remote"] = [(dict(
            id="RD01.remote", reviewer="bob", fingerprint=remote_sig,
            origin="accept", entry="accept", network="accept", guidance="accept", note="ok",
        ), "reviews/bob.jsonl:1")]
        book.review["RD01.local"] = [(dict(
            id="RD01.local", reviewer="bob", fingerprint=local_sig,
            origin="accept", entry="accept", network="accept", guidance="accept", note="ok",
        ), "reviews/bob.jsonl:2")]
        book.review["RD01.desc"] = [(dict(
            id="RD01.desc", reviewer="bob", fingerprint=desc_sig,
            origin="accept", entry="accept", network="accept", guidance="accept", note="ok",
        ), "reviews/bob.jsonl:3")]
        book.confirmed = set()
        book.supported = set()
        captured.clear()
        results = book.export(inv, FakeTables(), {}, {})
        self.assertEqual(results["factsMissingServiceBinding"], 1)
        self.assertEqual(results["investigatedNetwork"], 2)
        self.assertEqual(results["implicitOfflineWithoutPolicy"], 1)
        self.assertEqual(results["declarationsWithoutLiteralMatch"], 1)
        self.assertEqual(results["runsWithoutRecords"], [])
        self.assertEqual(results["historicalRunsWithoutRecords"], ["RD01.retired"])
        req_status = {r[0]: r[6] for r in captured["requirements"]}
        self.assertEqual(req_status["RD01.remote"], "缺选定证据")
        self.assertEqual(req_status["RD01.desc"], "已独立确认(无字面候选)")
        rec = results["reconciliation"]
        self.assertIsNone(rec["actions"]["formalDenominator"])
        self.assertIsNone(rec["variants"]["formalDenominator"])
        self.assertIsNone(rec["scenarios"]["formalDenominator"])
        self.assertEqual(rec["actions"]["withoutAnchors"], 1)
        self.assertEqual(rec["scenarios"]["multiIdRunRecords"], 1)
        self.assertEqual(rec["scenarios"]["expandedIdLinks"], 4)
        self.assertEqual(rec["scenarios"]["uniqueCurrentCases"], 2)
        self.assertEqual(rec["scenarios"]["historicalRunsWithoutRecords"], 1)
        self.assertEqual(sum(rec["scenarios"]["actionsByVerificationTier"].values()), 3)
        self.assertEqual(rec["tasks"]["withAnyFact"], 1)
        self.assertEqual(rec["tasks"]["withAllActionsConfirmed"], 1)
        self.assertEqual(rec["tasks"]["withAllActionsVerified"], 0)
        with self.assertRaises(ValueError):
            review_record(dict(
                id="RD01.local", reviewer="   ", fingerprint="a" * 64,
                origin="accept", entry="accept", network="accept", guidance="accept", note="ok",
            ), self.tasks)

    def test_stale_variant_blocks_until_decided(self):
        captured = {}

        class FakeTables:
            def csv(self, name, header):
                rows = captured[name] = []
                return lambda *cols: rows.append(cols)

        stale = {"v-gone": dict(id="v-gone", anchors=["ui-gone"], missingAnchors=["ui-gone"],
                                option="opt", target="t", evidence="ev")}
        inv = SimpleNamespace(
            source_digest="code",
            manifest_net=dict(inputDigest="input"),
            tasks={"RD01": dict(goal="g", scope="s", status="可达", tests="t")},
            actions={},
            keys={},
            services={},
            files={},
            variants={},
            stale_variants=stale,
            routing=SimpleNamespace(suggest=lambda row: ()),
            table=lambda name: [],
        )
        book = SimpleNamespace(
            facts={"RD01.a": {}}, snapshots={}, runs=[], confirmed={"RD01.a"}, supported={"RD01.a"},
            assigned={}, prior={}, review={}, validation={}, lanes=[],
        )
        with tempfile.TemporaryDirectory() as tmp:
            doc = Path(tmp)
            (doc / "decisions").mkdir()
            queues = work_queues(inv, FakeTables(), book, {}, {}, folder=doc)
            self.assertEqual(queues["pending"]["stale-variant"], 1)
            results = dict(missingTaskIndex=[], reviewWithoutRecords=[], runsWithoutRecords=[],
                           validationWithoutRecords=[], investigatedNetwork=1, investigatedGuidance=1)
            self.assertIsNone(closure(inv, book, results, queues, dict(previous={}, integration={}), True)["denominator"])
            fp = captured["pending"][0][9]
            (doc / "decisions/d.jsonl").write_text(json.dumps(dict(
                key="stale-variant/v-gone", fingerprint=fp, reviewer="bob", category="retired",
                ids=[], reason="removed",
            ), ensure_ascii=False) + "\n", encoding="utf-8")
            captured.clear()
            queues_done = work_queues(inv, FakeTables(), book, {}, {}, folder=doc)
            self.assertFalse(queues_done["pending"])
            snap = closure(inv, book, results, queues_done, dict(previous={}, integration={}), True)["snapshot"]
            book.lanes = [(dict(digest="code", lane=name, snapshot=snap, conclusion="accept"), "c:1") for name in LANES]
            self.assertEqual(closure(inv, book, results, queues_done, dict(previous={}, integration={}), True)["networkPercent"], 100)

    def test_verified_tier_uses_only_signed_conservative_cases(self):
        digest_now = "d" * 64
        captured = {}

        class FakeTables:
            def csv(self, name, header):
                rows = captured[name] = []
                return lambda *cols: rows.append(cols)

        fact = dict(
            id="RD01.tap", name="tap", entry="e", source=["A.kt#f"], path="p", condition="c",
            place="手机", net="none", services=[], policies=["offline"], normal="n", degrade="d",
            recover="r", help="direct", text="t", why="w", check="k", anchors=["ui-1"],
        )
        inv = SimpleNamespace(
            source_digest=digest_now,
            tasks={"RD01": dict(goal="g")},
            keys={"ui-1": dict(digest="k1")},
            actions={"ui-1": dict(file="app/src/A.kt", line=1, owner="A")},
            services={},
            catalog={},
            decls={"d1": dict(file="app/src/A.kt", line=1, owner="A.f")},
            files={"app/src/A.kt": dict(sha256="f" * 64)},
            variants={},
            stale_variants={},
            variant_sources=dict(mode="active-carried", variantsFilePresent=False, reviewsFilePresent=False),
            find_symbol=lambda spec: (["d1"], ""),
        )
        _, sig, _ = inspect_fact(fact, inv, {}, {})
        rev = [(dict(id="RD01.tap", reviewer="bob", fingerprint=sig,
                     origin="accept", entry="accept", network="accept", guidance="accept", note="ok"), "r:1")]

        def run_case(runs, signed):
            book = FactBook.__new__(FactBook)
            book.facts = {"RD01.tap": fact}
            book.files = {"RD01.tap": "facts/alice.jsonl:1"}
            book.review = defaultdict(list, {"RD01.tap": rev})
            book.validation = defaultdict(list)
            book.lanes = []
            book.assigned = defaultdict(set, {"ui-1": {"RD01.tap"}})
            book.prior = defaultdict(list)
            book.supported = set()
            book.confirmed = set()
            book.snapshots = {}
            book.runs = [(r, f"runs/r.jsonl:{i}") for i, r in enumerate(runs, 1)]
            book.versions = defaultdict(list, {"RD01.tap": list(runs)})
            vkey, _, _ = acceptance(digest_now, sig, "alice", runs, [], True, require_digest=True)
            book.validation["RD01.tap"] = [(dict(
                id="RD01.tap", reviewer="carol", fingerprint=vkey, verdict="accept",
                cases=signed, note="checked",
            ), "v:1")]
            captured.clear()
            return book.export(inv, FakeTables(), {}, {})

        sim_tap = dict(self.row, digest=digest_now, ids=["RD01.tap"], case="tap", layer="emulator", mode="simulated")
        dev_distinct = dict(self.row, digest=digest_now, ids=["RD01.tap"], case="distinct", layer="device", mode="real")
        res1 = run_case([sim_tap, dev_distinct], ["tap"])
        tiers1 = res1["reconciliation"]["scenarios"]["actionsByVerificationTier"]
        self.assertEqual(tiers1["independentlyVerifiedEmulatorSimulated"], 1)
        self.assertEqual(tiers1["independentlyVerifiedDeviceReal"], 0)
        self.assertEqual(accepted_cases(
            acceptance(digest_now, sig, "alice", [sim_tap, dev_distinct], [], True, require_digest=True)[0],
            "alice",
            [(dict(id="RD01.tap", reviewer="carol",
                   fingerprint=acceptance(digest_now, sig, "alice", [sim_tap, dev_distinct], [], True, require_digest=True)[0],
                   verdict="accept", cases=["tap"], note="checked"), "v:1")],
            ["tap", "distinct"],
        ), {"tap"})
        dev_tap = dict(self.row, digest=digest_now, ids=["RD01.tap"], case="tap", layer="device", mode="real")
        res2 = run_case([sim_tap, dev_tap], ["tap"])
        tiers2 = res2["reconciliation"]["scenarios"]["actionsByVerificationTier"]
        self.assertEqual(tiers2["independentlyVerifiedEmulatorSimulated"], 1)
        self.assertEqual(tiers2["independentlyVerifiedDeviceReal"], 0)
        res3 = run_case([sim_tap, dev_distinct], ["tap", "distinct"])
        self.assertEqual(res3["reconciliation"]["scenarios"]["actionsByVerificationTier"]["independentlyVerifiedDeviceReal"], 1)
        degraded_only = dict(self.row, digest=digest_now, ids=["RD01.tap"], case="fallback", layer="device",
                             mode="real", availability="partial")
        res4 = run_case([sim_tap, degraded_only], ["fallback"])
        self.assertEqual(res4["independentlyVerified"], 0)
        self.assertTrue(any("正常可用场景" in row[4] for row in captured["acceptance"]))

    def test_same_run_key_partial_unavailable_conflict_unified(self):
        digest_now = "e" * 64
        captured = {}

        class FakeTables:
            def csv(self, name, header):
                rows = captured[name] = []
                return lambda *cols: rows.append(cols)

        normal = dict(self.row, digest=digest_now, ids=["RD01.c"], case="online", layer="emulator",
                      mode="real", availability="available")
        deg_p = dict(self.row, digest=digest_now, ids=["RD01.c"], case="offline", layer="emulator",
                     mode="simulated", availability="partial")
        deg_u = dict(self.row, digest=digest_now, ids=["RD01.c"], case="offline", layer="emulator",
                     mode="simulated", availability="unavailable")
        self.assertTrue(run_conflicts([deg_p, deg_u])["availability"])
        self.assertFalse(run_conflicts([deg_p, dict(deg_u, case="offline_unavail")])["all"])
        fact = dict(
            id="RD01.c", name="c", entry="e", source=["A.kt#f"], path="p", condition="c",
            place="手机", net="none", services=[], policies=["offline"], normal="n", degrade="d",
            recover="r", help="direct", text="t", why="w", check="k", anchors=["ui-1"],
        )
        inv = SimpleNamespace(
            source_digest=digest_now, tasks={"RD01": dict(goal="g")}, keys={"ui-1": dict(digest="k1")},
            actions={"ui-1": dict(file="app/src/A.kt", line=1, owner="A")}, services={}, catalog={},
            decls={"d1": dict(file="app/src/A.kt", line=1, owner="A.f")},
            files={"app/src/A.kt": dict(sha256="f" * 64)}, variants={}, stale_variants={},
            variant_sources=dict(mode="active-carried", variantsFilePresent=False, reviewsFilePresent=False),
            find_symbol=lambda spec: (["d1"], ""),
        )
        _, sig, _ = inspect_fact(fact, inv, {}, {})
        rev = [(dict(id="RD01.c", reviewer="bob", fingerprint=sig,
                     origin="accept", entry="accept", network="accept", guidance="accept", note="ok"), "r:1")]
        runs = [normal, deg_p, deg_u]
        vkey, cases, gaps = acceptance(digest_now, sig, "alice", runs, [], True, require_digest=True)
        self.assertTrue(any("可用性冲突" in g for g in gaps))
        book = FactBook.__new__(FactBook)
        book.facts = {"RD01.c": fact}
        book.files = {"RD01.c": "facts/alice.jsonl:1"}
        book.review = defaultdict(list, {"RD01.c": rev})
        book.validation = defaultdict(list, {"RD01.c": [(dict(
            id="RD01.c", reviewer="carol", fingerprint=vkey, verdict="accept", cases=cases, note="ok",
        ), "v:1")]})
        book.lanes = []
        book.assigned = defaultdict(set, {"ui-1": {"RD01.c"}})
        book.prior = defaultdict(list)
        book.supported = set()
        book.confirmed = set()
        book.snapshots = {}
        book.runs = [(r, f"runs/r.jsonl:{i}") for i, r in enumerate(runs, 1)]
        book.versions = defaultdict(list, {"RD01.c": list(runs)})
        res = book.export(inv, FakeTables(), {}, {})
        self.assertEqual(res["reconciliation"]["scenarios"]["conflictCurrentCases"], 1)
        self.assertEqual(res["independentlyVerified"], 0)
        distinct_runs = [normal, deg_p, dict(deg_u, case="offline_unavail")]
        vkey2, cases2, _ = acceptance(digest_now, sig, "alice", distinct_runs, [], True, require_digest=True)
        self.assertFalse(acceptance(digest_now, sig, "alice", distinct_runs, [(dict(
            id="RD01.c", reviewer="carol", fingerprint=vkey2, verdict="accept", cases=cases2, note="ok",
        ), "v:2")], True, require_digest=True)[2])

    def test_descriptive_service_with_evidence_counts_separately(self):
        digest_now = "b" * 64
        captured = {}

        class FakeTables:
            def csv(self, name, header):
                rows = captured[name] = []
                return lambda *cols: rows.append(cols)

        fact = dict(
            id="RD01.ws", name="ws", entry="e", source=["A.kt#f"], path="p", condition="c",
            place="手机", net="required", services=["NativeGatewaySocket (WS JSON-RPC setup_beat)"],
            evidence=["net-1"], policies=["normal"], normal="n", degrade="d", recover="r",
            help="direct", text="t", why="w", check="k", anchors=["ui-1"],
        )
        inv = SimpleNamespace(
            source_digest=digest_now, tasks={"RD01": dict(goal="g")}, keys={"ui-1": dict(digest="k1")},
            actions={"ui-1": dict(file="app/src/A.kt", line=1, owner="A")},
            services={"net-1": dict(file="app/src/A.kt", line=2, owner="f", service_id="gateway.ws",
                                    operation="WS", endpoint="/ws")},
            catalog={"gateway.ws": {}},
            decls={"d1": dict(file="app/src/A.kt", line=1, owner="A.f")},
            files={"app/src/A.kt": dict(sha256="f" * 64)}, variants={}, stale_variants={},
            variant_sources=dict(mode="active-carried", variantsFilePresent=False, reviewsFilePresent=False),
            find_symbol=lambda spec: (["d1"], ""),
        )
        _, sig, _ = inspect_fact(fact, inv, {}, {})
        book = FactBook.__new__(FactBook)
        book.facts = {"RD01.ws": fact}
        book.files = {"RD01.ws": "facts/alice.jsonl:1"}
        book.review = defaultdict(list, {"RD01.ws": [(dict(
            id="RD01.ws", reviewer="bob", fingerprint=sig,
            origin="accept", entry="accept", network="accept", guidance="accept", note="ok",
        ), "r:1")]})
        book.validation = defaultdict(list)
        book.lanes = []
        book.assigned = defaultdict(set, {"ui-1": {"RD01.ws"}, "net-1": {"RD01.ws"}})
        book.prior = defaultdict(list)
        book.supported = set()
        book.confirmed = set()
        book.snapshots = {}
        book.runs = []
        book.versions = defaultdict(list)
        res = book.export(inv, FakeTables(), {}, {})
        self.assertEqual(res["reconciliation"]["actions"]["missingServiceBinding"], 0)
        self.assertEqual(res["reviewedLinkedServiceKeys"], 0)
        self.assertEqual(res["reviewedEvidenceServiceKeys"], 1)
        self.assertEqual(res["reviewedEvidenceEndpoints"], 1)
        self.assertEqual(res["reconciliation"]["anchors"]["evidenceLinkedServiceKeys"], 1)
        self.assertEqual(captured["requirements"][0][6], "已独立确认(无字面候选)")

    def test_find_symbol_resolves_kotlin_extension_receivers(self):
        path = "app/src/main/java/app/hermes/android/ChatGuidance.kt"
        decls = {
            "s1": dict(owner="app.hermes.android.ChatGuidanceKt.allowsGuidance", kind="function", receiver="SessionState"),
            "s2": dict(owner="app.hermes.android.ChatGuidanceKt.allowsGuidance", kind="function", receiver="ParityRootState"),
            "s3": dict(owner="app.hermes.android.ChatGuidanceKt.dup", kind="function", receiver="Foo"),
            "s4": dict(owner="app.hermes.android.ChatGuidanceKt.dup", kind="function", receiver="Foo"),
            "s5": dict(owner="app.hermes.android.Bar.mix", kind="function", receiver=""),
            "s6": dict(owner="app.hermes.android.ChatGuidanceKt.mix", kind="function", receiver="Bar"),
        }
        index = SimpleNamespace(
            files={path: {}},
            by_file={"ChatGuidance.kt": {path}},
            symbols={
                (path, "allowsGuidance"): ["s1", "s2"],
                (path, "dup"): ["s3", "s4"],
                (path, "mix"): ["s5", "s6"],
            },
            api={},
            decls=decls,
        )
        self.assertEqual(Inventory.find_symbol(index, "ChatGuidance.kt#SessionState.allowsGuidance"), (["s1"], ""))
        self.assertEqual(Inventory.find_symbol(index, "ChatGuidance.kt#ParityRootState.allowsGuidance"), (["s2"], ""))
        self.assertEqual(Inventory.find_symbol(index, "ChatGuidance.kt#SessionState.allowsGuidance()"), (["s1"], ""))
        self.assertTrue(Inventory.find_symbol(index, "ChatGuidance.kt#allowsGuidance")[1])
        self.assertTrue(Inventory.find_symbol(index, "ChatGuidance.kt#Foo.dup")[1])
        self.assertTrue(Inventory.find_symbol(index, "ChatGuidance.kt#Bar.mix")[1])
        self.assertEqual(Inventory.find_symbol(index, "ChatGuidance.kt#State.allowsGuidance")[0], [])

    def test_find_symbol_pinned_runtime_python_declarations(self):
        rev = "a" * 40
        rel = "gateway/sample_mod.py"
        file = "upstream/" + rel
        mod = "gateway.sample_mod"
        source = (
            "\ufeffCONST = 1\r\n"
            "def helper():\r\n"
            "    def inner():\r\n"
            "        return 1\r\n"
            "    return inner\r\n"
            "async def list_items():\r\n"
            "    return []\r\n"
            "class Params:\r\n"
            "    pass\r\n"
            "class Alpha:\r\n"
            "    def run(self):\r\n"
            "        pass\r\n"
            "class Beta:\r\n"
            "    async def run(self):\r\n"
            "        pass\r\n"
            "def dup():\r\n"
            "    pass\r\n"
            "def dup():\r\n"
            "    pass\r\n"
            "if CONST:\r\n"
            "    def cond_dup():\r\n"
            "        pass\r\n"
            "else:\r\n"
            "    def cond_dup():\r\n"
            "        pass\r\n"
            "class Clash:\r\n"
            "    def same(self):\r\n"
            "        pass\r\n"
            "    def same(self):\r\n"
            "        pass\r\n"
            "def Clash():\r\n"
            "    pass\r\n"
        )
        raw = source.encode("utf-8")
        sha = hashlib.sha256(source.removeprefix("\ufeff").replace("\r\n", "\n").encode("utf-8")).hexdigest()

        def make_index(entry=None, manifest=None, api=None, services=None):
            files = {file: entry if entry is not None else dict(sha256=sha, scope="pinned-runtime")}
            idx = SimpleNamespace(
                source_digest="d" * 64,
                manifest_net=manifest if manifest is not None else dict(upstream=rev, upstream_version="1.0.0"),
                files=files,
                by_file={"sample_mod.py": {file}},
                symbols={},
                api=dict(api or {}),
                services=dict(services or {}),
                decls={},
                keys={},
                _pinned_py_cache={},
            )
            idx.find_symbol = lambda spec: Inventory.find_symbol(idx, spec)
            return idx

        with patch("matrix_index.service_sources.blobs", return_value=[(rel, raw)]) as blobs_mock:
            index = make_index()
            async_ids, err = index.find_symbol(f"{file}#{mod}.list_items")
            self.assertEqual(err, "")
            self.assertEqual(len(async_ids), 1)
            decl_id = async_ids[0]
            self.assertEqual(index.find_symbol(f"{file}#{mod}.list_items()"), ([decl_id], ""))
            self.assertEqual(index.decls[decl_id]["kind"], "function")
            self.assertEqual(index.decls[decl_id]["line"], 6)
            self.assertEqual(index.services, {})
            self.assertEqual(index.api, {})

            helper_ids, err = index.find_symbol(f"{file}#{mod}.helper")
            self.assertEqual(err, "")
            self.assertEqual(index.decls[helper_ids[0]]["kind"], "function")
            inner_ids, err = index.find_symbol(f"{file}#{mod}.helper.inner")
            self.assertEqual(err, "")
            self.assertEqual(index.decls[inner_ids[0]]["line"], 3)
            self.assertEqual(index.find_symbol(f"{file}#{mod}.inner")[0], [])

            cls_ids, err = index.find_symbol(f"{file}#{mod}.Params")
            self.assertEqual(err, "")
            self.assertEqual(index.decls[cls_ids[0]]["kind"], "class")
            self.assertEqual(index.find_symbol(f"{file}#{mod}.Params()")[0], [])

            a_ids, err = index.find_symbol(f"{file}#{mod}.Alpha.run")
            b_ids, err_b = index.find_symbol(f"{file}#{mod}.Beta.run")
            self.assertEqual((err, err_b), ("", ""))
            self.assertNotEqual(a_ids[0], b_ids[0])
            self.assertNotEqual(index.decls[a_ids[0]]["line"], index.decls[b_ids[0]]["line"])
            self.assertEqual(index.find_symbol(f"{file}#{mod}.run")[0], [])

            self.assertTrue(index.find_symbol(f"{file}#{mod}.dup")[1])
            self.assertTrue(index.find_symbol(f"{file}#{mod}.cond_dup")[1])
            self.assertTrue(index.find_symbol(f"{file}#{mod}.Clash")[1])
            self.assertTrue(index.find_symbol(f"{file}#{mod}.Clash.same")[1])
            self.assertEqual(index.find_symbol(f"{file}#{mod}.CONST")[0], [])
            self.assertEqual(index.find_symbol(f"{file}#{mod}.missing")[0], [])
            self.assertEqual(index.find_symbol(f"{file}#other.mod.list_items")[0], [])
            self.assertEqual(index.find_symbol(f"{file}#list_items")[0], [])
            self.assertEqual(index.find_symbol(f"{file}#{mod}.Wrong.run")[0], [])
            self.assertEqual(index.find_symbol(file)[0], [])
            self.assertEqual(index.find_symbol(f"{file}#")[0], [])
            self.assertEqual(index.find_symbol(f"{file}#a#b")[0], [])

            self.assertEqual(blobs_mock.call_count, 1)
            found, _, fact_errors = inspect_fact(
                dict(source=[f"{file}#{mod}.list_items"], evidence=[decl_id]), index, {}, {},
            )
            self.assertEqual(found, [f"{file}:6#{mod}.list_items"])
            self.assertTrue(any("缺少服务证据" in msg and decl_id in msg for msg in fact_errors))

        short_index = make_index(
            api={(file, f"{mod}.list_items"): {"net-1"}},
            services={"net-1": dict(file=file, line=6, owner=f"{mod}.list_items")},
        )
        with patch("matrix_index.service_sources.blobs", return_value=[(rel, raw)]) as blobs_mock:
            self.assertTrue(short_index.find_symbol(f"sample_mod.py#{mod}.list_items")[1])
            self.assertTrue(short_index.find_symbol("sample_mod.py#list_items")[1])
            self.assertTrue(short_index.find_symbol(f"{rel}#{mod}.list_items")[1])
            self.assertTrue(short_index.find_symbol(f"upstream/sample_mod.py#sample_mod.list_items")[1])
            self.assertTrue(short_index.find_symbol(f"upstream/gateway/../gateway/sample_mod.py#{mod}.list_items")[1])
            self.assertEqual(blobs_mock.call_count, 0)

        api_guard = {(file, f"{mod}.list_items"): {"net-1"}}
        with patch("matrix_index.service_sources.blobs", side_effect=RuntimeError("Missing Git blob")):
            missing_idx = make_index(api=api_guard)
            self.assertTrue(missing_idx.find_symbol(f"{file}#{mod}.list_items")[1])
        with patch("matrix_index.service_sources.blobs", return_value=[(rel, b"def list_items():\n    pass\n")]):
            bad_sha_idx = make_index(api=api_guard)
            self.assertTrue(bad_sha_idx.find_symbol(f"{file}#{mod}.list_items")[1])
        with patch("matrix_index.service_sources.blobs", return_value=[(rel, raw)]) as blobs_mock:
            bad_scope_idx = make_index(entry=dict(sha256=sha, scope="android-runtime"), api=api_guard)
            self.assertTrue(bad_scope_idx.find_symbol(f"{file}#{mod}.list_items")[1])
            bad_hash_fmt = make_index(entry=dict(sha256="BAD", scope="pinned-runtime"), api=api_guard)
            self.assertTrue(bad_hash_fmt.find_symbol(f"{file}#{mod}.list_items")[1])
            bad_lock_idx = make_index(manifest=dict(upstream="short", upstream_version="1.0.0"), api=api_guard)
            self.assertTrue(bad_lock_idx.find_symbol(f"{file}#{mod}.list_items")[1])
            self.assertEqual(blobs_mock.call_count, 0)

    def test_find_symbol_kotlin_declaration_id_disambiguates_overloads(self):
        reg_path = "app/src/main/java/app/hermes/android/MobileConnectorClient.kt"
        cron_path = "app/src/main/java/app/hermes/android/ScheduledTaskClient.kt"
        other_path = "app/src/main/java/app/hermes/android/Other.kt"
        dup_a = "app/src/main/java/app/hermes/android/a/Dup.kt"
        dup_b = "app/src/main/java/app/hermes/android/b/Dup.kt"
        py_path = "gateway/runtime/helper.py"
        up_py = "upstream/gateway/sample.py"
        decls = {
            "s-reg1": dict(file=reg_path, line=10, owner="app.hermes.android.MobileConnectorClient.register",
                           kind="function", name="register"),
            "s-reg2": dict(file=reg_path, line=20, owner="app.hermes.android.MobileConnectorClient.register",
                           kind="function", name="register"),
            "s-regprop": dict(file=reg_path, line=30, owner="app.hermes.android.MobileConnectorClient.register",
                              kind="property", name="register"),
            "s-otherfn": dict(file=reg_path, line=40, owner="app.hermes.android.MobileConnectorClient.other",
                              kind="function", name="other"),
            "s-exta": dict(file=reg_path, line=50, owner="app.hermes.android.MobileConnectorClientKt.ext",
                           kind="function", name="ext", receiver="Foo"),
            "s-extb": dict(file=reg_path, line=60, owner="app.hermes.android.MobileConnectorClientKt.ext",
                           kind="function", name="ext", receiver="Bar"),
            "s-cre1": dict(file=cron_path, line=12, owner="app.hermes.android.ScheduledTaskClient.create",
                           kind="function", name="create"),
            "s-cre1-2": dict(file=cron_path, line=24, owner="app.hermes.android.ScheduledTaskClient.create",
                             kind="function", name="create"),
            "s-cross": dict(file=other_path, line=5, owner="app.hermes.android.MobileConnectorClient.register",
                            kind="function", name="register"),
            "s-dup1": dict(file=dup_a, line=1, owner="app.hermes.android.Dup.fn", kind="function", name="fn"),
            "s-py": dict(file=py_path, line=1, owner="helper.fn", kind="function", name="fn"),
        }
        services = {"net-1": dict(file=reg_path, line=10, owner="MobileConnectorClient.register")}
        index = SimpleNamespace(
            source_digest="d" * 64,
            files={
                reg_path: dict(sha256="1" * 64, scope="production"),
                cron_path: dict(sha256="2" * 64, scope="production"),
                other_path: dict(sha256="3" * 64, scope="production"),
                dup_a: dict(sha256="4" * 64, scope="production"),
                dup_b: dict(sha256="5" * 64, scope="production"),
                py_path: dict(sha256="6" * 64, scope="android-runtime"),
                up_py: dict(sha256="7" * 64, scope="pinned-runtime"),
                "layout.xml": dict(sha256="8" * 64, scope="production"),
            },
            by_file={
                "MobileConnectorClient.kt": {reg_path},
                "ScheduledTaskClient.kt": {cron_path},
                "Other.kt": {other_path},
                "Dup.kt": {dup_a, dup_b},
                "helper.py": {py_path},
                "layout.xml": {"layout.xml"},
            },
            symbols={
                (reg_path, "register"): ["s-reg1", "s-reg2", "s-regprop"],
                (reg_path, "other"): ["s-otherfn"],
                (reg_path, "ext"): ["s-exta", "s-extb"],
                (cron_path, "create"): ["s-cre1", "s-cre1-2"],
                (other_path, "register"): ["s-cross"],
                (dup_a, "fn"): ["s-dup1"],
                (py_path, "fn"): ["s-py"],
            },
            api={
                (reg_path, "MobileConnectorClient.apiOnly"): {"s-api1", "net-1"},
                (reg_path, "MobileConnectorClient.register"): {"net-1"},
            },
            services=services,
            decls=decls,
            keys={},
        )
        index.find_symbol = lambda spec: Inventory.find_symbol(index, spec)

        # Ambiguity remains when no declaration ID is supplied.
        reg_ids, reg_err = index.find_symbol("MobileConnectorClient.kt#MobileConnectorClient.register")
        self.assertEqual(reg_ids, ["s-reg1", "s-reg2", "s-regprop"])
        self.assertTrue(reg_err)
        cre_ids, cre_err = index.find_symbol("ScheduledTaskClient.kt#ScheduledTaskClient.create")
        self.assertEqual(cre_ids, ["s-cre1", "s-cre1-2"])
        self.assertTrue(cre_err)

        for spec, expected in (
            ("MobileConnectorClient.kt#MobileConnectorClient.register@s-reg1", "s-reg1"),
            ("MobileConnectorClient.kt#MobileConnectorClient.register@s-reg2", "s-reg2"),
            ("MobileConnectorClient.kt#MobileConnectorClient.register()@s-reg1", "s-reg1"),
            (f"{reg_path}#MobileConnectorClient.register@s-reg2", "s-reg2"),
            ("MobileConnectorClient.kt#Foo.ext@s-exta", "s-exta"),
            ("ScheduledTaskClient.kt#ScheduledTaskClient.create@s-cre1-2", "s-cre1-2"),
        ):
            with self.subTest(valid=spec):
                self.assertEqual(index.find_symbol(spec), ([expected], ""))

        with patch("matrix_index.service_sources.blobs") as blobs_mock:
            for spec in (
                "MobileConnectorClient.kt#MobileConnectorClient.register@s-otherfn",
                "MobileConnectorClient.kt#Foo.ext@s-extb",
                "MobileConnectorClient.kt#MobileConnectorClient.register()@s-regprop",
                "MobileConnectorClient.kt#MobileConnectorClient.register@s-missing",
                "MobileConnectorClient.kt#MobileConnectorClient.register@s-cross",
                "MobileConnectorClient.kt#MobileConnectorClient.register@",
                "MobileConnectorClient.kt#MobileConnectorClient.register@s-",
                "MobileConnectorClient.kt#MobileConnectorClient.register@net-1",
                "MobileConnectorClient.kt#MobileConnectorClient.register@s-reg1@s-reg2",
                "MobileConnectorClient.kt#MobileConnectorClient.register@s-reg1()",
                "MobileConnectorClient.kt#@s-reg1",
                "MobileConnectorClient.kt#MobileConnectorClient.apiOnly@s-api1",
                "MobileConnectorClient.kt#MobileConnectorClient.apiOnly@s-reg1",
                "Dup.kt#Dup.fn@s-dup1",
                "helper.py#helper.fn@s-py",
                f"{up_py}#gateway.sample.fn@s-py",
                "layout.xml#view@s-reg1",
            ):
                with self.subTest(invalid=spec):
                    ids, err = index.find_symbol(spec)
                    self.assertEqual(ids, [])
                    self.assertTrue(err)
            self.assertEqual(blobs_mock.call_count, 0)

        found, _, fact_errors = inspect_fact(
            dict(source=["MobileConnectorClient.kt#MobileConnectorClient.register@s-reg1"], evidence=["s-reg1"]),
            index, {}, {},
        )
        self.assertEqual(found, ["MobileConnectorClient.kt:10#MobileConnectorClient.register"])
        self.assertTrue(any("缺少服务证据" in msg and "s-reg1" in msg for msg in fact_errors))
        self.assertEqual(set(index.services), {"net-1"})


if __name__ == "__main__":
    unittest.main()
