"""Behavior decisions, scope-specific assertions and independent evidence sign-off."""

from __future__ import annotations

from collections import Counter, defaultdict
from pathlib import Path

from matrix_facts import (AVAILABILITY, DOC, LAYERS, NET, SHA, curated, field_types, insist, missing,
                          read_facts, valid_id)
from matrix_validation import (DEGRADED_AVAILABILITY, LIMITED_AVAILABILITY, acceptance, accepted_cases,
                               effective_outcome, run_bucket, run_conflicts, run_key, validation_record)
from matrix_index import FROZEN, digest, joins, ref

# This table holds interaction decisions, never copied UI strings or runtime observations.
# An author has to opt in per operation and separately state the reason and actual copy.
PROMPTS = {
    "direct": ("控件本身说明动作，无首次教学", "随功能显示，不另行推荐", "仅在不能完成时说明原因",
               "无。阅读、判断和输入都可能需要时间", "控件及其状态", "完成操作或离开", "不主动重复"),
    "setup": ("首次满足条件时提供必要下一步", "后续步骤按当前任务出现", "保留未完成的步骤与返回入口",
              "无。首次接触不等于受阻", "当前步骤中的选项或说明", "完成、跳过或离开", "仅未完成时恢复进度"),
    "context": ("无启动教程", "在实际需要时提示", "当前状态尚不能完成目标时说明下一步",
                "无。等待与阅读时不打断", "控件旁的条件或错误反馈", "恢复、关闭或离开", "同一问题不连续提醒"),
    "permission": ("首次需要具体权限时说明对象和影响", "随实际操作申请相应范围", "拒绝或撤权后保留可用路径",
                   "无。不得催促授权", "当前范围及系统授权入口", "按系统实际结果刷新，退出即停止",
                   "用户再次发起时按已有授权判断"),
    "confirm": ("执行前明确目标和后果", "在影响范围已知时展示", "状态未明先核验结果",
                "无。不得催促同意", "就地核对受影响对象", "取消或收到相应回执", "不同对象分别核对，不自动重做"),
    "gesture": ("首次未受阻时保持安静", "仅有明确受阻证据时提示", "保留同义辅助操作",
                "按该控件的失败信号与等待条件判断", "一次局部强调或文字", "新操作、关闭、离开或目标失效", "尊重关闭与已掌握记录"),
    "background": ("后台任务不主动教学", "仅当用户需处理时提供帮助", "结果或失败随原任务呈现",
                   "无。后台等待不视为受阻", "沿用原任务的可见反馈", "执行结束、取消或上下文失效",
                   "同一事件不重复打扰"),
}
GUIDE_FIELDS = "first progressive context idle form end repeat".split()
REVIEW_FIELDS = set("id reviewer fingerprint origin entry network guidance note".split())
AUDIT_FIELDS = set("reviewer digest snapshot lane scope conclusion gaps".split())
REVIEWS = {"accept", "fix", "unknown"}
LANES = ("功能与矩阵", "入口与功能", "外部调用与服务", "服务与策略", "策略与验证")


def guidance(fact):
    defaults = dict(zip(GUIDE_FIELDS, PROMPTS.get(fact.get("help"), ())))
    defaults.update(goal=fact.get("name"), knowledge=fact.get("condition"), trigger=fact.get("condition"),
                    error=fact.get("recover"), adapt=fact.get("degrade"))
    if fact.get("help"):
        defaults["access"] = ("减弱动效时用静态强调。读屏保留等价操作，不抢焦点。"
                              if fact["help"] == "gesture" else
                              "不依赖动效或颜色。读屏可获知目标与结果，不抢焦点。")
    return {**defaults, **fact}


TIER_ORDER = (
    "release",
    "device_real",
    "real_service",
    "emulator_real",
    "device_automated",
    "emulator_automated",
    "service_automated",
    "device_simulated",
    "service_simulated",
    "emulator_simulated",
    "integration",
    "unit",
)
ALL_TIERS = (
    "independentlyVerifiedDeviceReal",
    "independentlyVerifiedRealService",
    "independentlyVerifiedEmulatorReal",
    "independentlyVerifiedEmulatorAutomated",
    "independentlyVerifiedEmulatorSimulated",
    "independentlyVerifiedUnitOrIntegration",
    "verifiedOther",
    "passedNotYetValidated",
    "partialOrLimitedOnly",
    "failedCurrent",
    "untestedCurrent",
    "legacyOrWrongVersionOnly",
    "noRunRecord",
)


def review_record(row, scope):
    insist(row.keys() == REVIEW_FIELDS, f"Review requires {sorted(REVIEW_FIELDS)}")
    field_types(row, set())
    insist(all(v.strip() for v in row.values()), f"Review requires non-empty {sorted(REVIEW_FIELDS)}")
    valid_id(row["id"], scope)
    insist(SHA.fullmatch(row["fingerprint"]), "Review must reference the row fingerprint")
    for key in ("origin", "entry", "network", "guidance"):
        insist(row[key] in REVIEWS, f"Unknown review result in {key}")


def lane_record(row, scope):
    insist(row.keys() == AUDIT_FIELDS, f"Lane evidence requires {sorted(AUDIT_FIELDS)}")
    field_types(row, set())
    insist(all(v.strip() for v in row.values()), f"Lane evidence requires non-empty {sorted(AUDIT_FIELDS)}")
    insist(SHA.fullmatch(row["digest"]) and SHA.fullmatch(row["snapshot"]), "Wrong inventory or report digest")
    insist(row["lane"] in LANES and row["conclusion"] in REVIEWS, "Unknown audit lane or result")


def run_label(run):
    parts = [run["layer"], run["mode"], run["build"], run["result"]]
    if "availability" in run:
        parts.append(AVAILABILITY[run["availability"]])
    parts.append(run["case"])
    if len(run["ids"]) > 1:
        parts.append(f"多ID共用({len(run['ids'])})")
    parts.extend((run["observed"], run["limit"]))
    return " · ".join(parts)


def service_query(rows):
    by_target = defaultdict(set)
    for key, row in rows.items():
        for token in (row["service_id"], row["endpoint"], f"{row['operation']} {row['endpoint']}", row["operation"]):
            by_target[token].add(key)
    return by_target


def inspect_fact(item, scope, support, histories):
    """Resolve symbols and references only against the chosen evidence snapshot."""
    errors, found, hashes = [], [], {}
    for value in item.get("source", []):
        references, error = scope.find_symbol(value)
        if error:
            errors.append(error)
        for key in references:
            record = scope.decls.get(key) or scope.services[key]
            found.append(ref(record))
            hashes[record["file"]] = scope.files[record["file"]]["sha256"]
    bindings = {}
    for key in item.get("anchors", []):
        if key in scope.keys:
            bindings[key] = scope.keys[key]["digest"]
        elif key in support:
            bindings[key] = support[key][2]
        else:
            errors.append(f"缺少当前入口 {key}")
    for key in item.get("evidence", []):
        if key in scope.services:
            record = scope.services[key]
            bindings[key] = digest(record)
            hashes[record["file"]] = scope.files[record["file"]]["sha256"]
        else:
            errors.append(f"缺少服务证据 {key}")
    for stage in ("previous", "integration"):
        evidence = histories.get(stage, {})
        if stage == "integration" and scope.source_digest == FROZEN:
            evidence = scope.keys
        for key in item.get(stage, []):
            if key not in evidence:
                errors.append(f"缺少 {stage} 历史入口 {key}")
            else:
                bindings[stage + "/" + key] = evidence[key]["digest"]
    if item.get("help") == "gesture":
        for name in ("trigger", "idle", "end", "repeat", "access"):
            if not item.get(name):
                errors.append(f"缺少手势规则 {name}")
    # Invalidate when cited files, selected actions, network evidence or guidance decisions change.
    signature = digest(guidance(item), hashes, bindings)
    return found, signature, errors


def pass_keys(rows, proof, *, source=None, include_degraded=False):
    """Per run_key passing set; no cross-digest mixing, static pass, or fail/untested masking."""
    valid, digests = [], set()
    for row in rows:
        if source is not None:
            if row.get("digest") != source:
                continue
        elif "digest" in row:
            digests.add(row["digest"])
        valid.append(row)
    if source is None and len(digests) > 1:
        return set()
    eligible = [
        row for row in valid
        if row.get("layer") in proof and row.get("layer") not in {"compile", "source"} and row.get("mode") != "static"
    ]
    allowed = (None, "available") + (tuple(sorted(DEGRADED_AVAILABILITY)) if include_degraded else ())
    views = {
        run_key(row) for row in eligible
        if row.get("result") == "pass" and row.get("availability") in allowed
    }
    conflicts = run_conflicts(eligible)
    blocked = conflicts["all"] | {
        run_key(row) for row in valid
        if row.get("result") in {"fail", "untested"}
        or (row.get("result") == "pass" and row.get("availability") == "unknown")
        or (not include_degraded and row.get("result") == "pass" and row.get("availability") in DEGRADED_AVAILABILITY)
    }
    return views - blocked


def pass_set(rows, proof, *, source=None):
    """No crossing of builds, modes or digests; no partial or static pass; no pass despite failure."""
    return {rk[4] for rk in pass_keys(rows, proof, source=source)}


class FactBook:
    def __init__(self, inv, folder=DOC):
        self.facts, self.files, self.runs = read_facts(folder, inv.tasks)
        self.review = defaultdict(list)
        self.validation = defaultdict(list)
        for row, path in curated(folder / "validations", inv.tasks, validation_record):
            self.validation[row["id"]].append((row, path))
        self.lanes = list(curated(folder / "checks", inv.tasks, lane_record))
        self.versions = defaultdict(list)
        self.assigned = defaultdict(set)
        self.prior = defaultdict(list)
        self.by_source = {}
        self.supported = set()
        self.confirmed = set()
        self.snapshots = {}
        for key, fact in self.facts.items():
            for entry in [*fact.get("anchors", []), *fact.get("evidence", [])]:
                self.assigned[entry].add(key)
            for source in ("previous", "integration"):
                for item in fact.get(source, []):
                    self.prior[source, item].append(fact)
        for item, path in curated(folder / "reviews", inv.tasks, review_record):
            self.review[item["id"]].append((item, path))
        for item, location in self.runs:
            for key in item["ids"]:
                self.versions[key].append(item)

    def export(self, inv, tables, support, histories):
        verified = tables.csv("acceptance", "功能ID 断言通过的场景 验收指纹 独立验收状态 未通过原因 结论依据 当前验证桶 共享用例ID核查")
        emit = tables.csv("features", "功能ID 任务 功能 入口 条件 源码证据 位置 调用链 网络依赖 服务和API 执行方 依赖程度 可用状态 正常表现 降级表现 恢复方式 网络策略 目标 前置知识 自解释与理由 首次 渐进 情境 停留 触发 形式 真实文案 结束 重复 异常恢复 网络变化 无障碍 验证方式 本版结果 其他版本记录 未通过或未验证原因 缺口 网络调查 引导调查 独立审查 事实来源 复核指纹 验证层级汇总 锚点绑定数")
        issues = tables.csv("questions", "任务 功能ID 证据文件 复核指纹 当前入口 服务证据 引用缺口 未决字段 独立复核缺口")
        service = tables.csv("requirements", "功能ID 服务声明 依赖程度 精确匹配候选数 同一来源候选 选定证据 核查状态")
        runs = tables.csv("runs", "功能ID 版本 代码指纹 适用范围 验证层 类型 环境 用例 结果 实际观察 边界 出处 可用性 验证桶 有效结果 同用例ID数 复用核查")
        reconcile_table = tables.csv("reconciliation", "账本 指标 数量 口径与限制")
        scenario_outcomes = defaultdict(Counter)
        seen_bucket_cases = set()
        seen_current_cases = set()
        current_runs = []
        current_run_count = 0
        wrong_version_run_count = 0
        undigested_run_count = 0
        multi_id_run_count = 0
        expanded_run_links = 0
        for item, path in self.runs:
            item_digest = item.get("digest")
            is_current = item_digest == inv.source_digest
            if is_current:
                current_run_count += 1
                scope_label = "当前"
            elif item_digest:
                wrong_version_run_count += 1
                scope_label = "其他版本"
            else:
                undigested_run_count += 1
                scope_label = "未绑定本版"
            id_count = len(item["ids"])
            if id_count > 1:
                multi_id_run_count += 1
            bucket = run_bucket(item)
            outcome = effective_outcome(item)
            reuse_note = f"多ID共用({id_count})，须核对每项直接断言" if id_count > 1 else ""
            if is_current:
                current_runs.append(item)
                rk = run_key(item)
                seen_current_cases.add(rk)
                if (bucket, outcome, rk) not in seen_bucket_cases:
                    seen_bucket_cases.add((bucket, outcome, rk))
                    scenario_outcomes[bucket][outcome] += 1
            for key in item["ids"]:
                expanded_run_links += 1
                runs(key, item["build"], item_digest, scope_label, item["layer"], item["mode"],
                     item["environment"], item["case"], item["result"], item["observed"],
                     item["limit"], path, item.get("availability", ""), bucket, outcome,
                     id_count, reuse_note)
        counters = Counter()
        tier_counts = Counter()
        seen_tasks = set()
        task_facts = defaultdict(list)
        verified_tasks = Counter()
        service_ids = service_query(inv.services)
        declared, linked_services, linked_endpoints = set(), set(), set()
        evidence_services, evidence_endpoints = set(), set()
        tier_rank = {name: i for i, name in enumerate(TIER_ORDER)}
        for key, row in sorted(self.facts.items()):
            guide = guidance(row)
            found, signature, errors = inspect_fact(row, inv, support, histories)
            self.snapshots[key] = signature
            incomplete = missing(row)
            if row.get("gap"):
                counters["withGaps"] += 1
            anchor_count = len(row.get("anchors", ()))
            if not anchor_count:
                counters["factsWithoutAnchors"] += 1
                if row.get("help") != "background":
                    counters["factsWithoutAnchorsNonBackground"] += 1
            reviewers, rejected = [], []
            decision = {}
            author = Path(self.files[key].split(":", 1)[0]).stem
            author_key = author.strip().casefold()
            for review, path in self.review[key]:
                if review["fingerprint"] != signature:
                    rejected.append(f"{path} 指纹变化")
                elif review["reviewer"].strip().casefold() == author_key:
                    rejected.append(f"{path} 同一作者")
                else:
                    reviewers.append(review)
            for kind in ("origin", "entry", "network", "guidance"):
                decision[kind] = bool(reviewers) and all(r[kind] == "accept" for r in reviewers)
            traced = not incomplete and not errors
            counters["readyForReview"] += traced
            included = bool(found) and not errors and decision["entry"] and decision["origin"]
            if included:
                self.confirmed.add(key)
            approved = traced and included
            own = {f.rsplit("#", 1)[0].rsplit("/", 1)[-1] for f in row.get("source", ())}
            explicit = set(row.get("evidence", ()))
            has_grounding = bool(explicit) or (bool(found) and not errors and bool(row.get("path")) and bool(row.get("source")))
            unselected_exact = []
            descriptive_terms = []
            service_rows = []
            for token in row.get("services", []):
                declared.add(token)
                candidates = service_ids.get(token, set())
                in_path = sorted(n for n in candidates if inv.services[n]["file"].rsplit("/", 1)[-1] in own)
                selected = sorted(candidates & explicit)
                if candidates:
                    if not selected:
                        unselected_exact.append(token)
                    kind_state = "exact_bound" if selected else "exact_unbound"
                else:
                    descriptive_terms.append(token)
                    kind_state = "descriptive"
                service_rows.append((token, len(candidates), joins(in_path), joins(selected), kind_state))
            missing_service_binding = (row.get("net", "unknown") != "none") and (
                not row.get("services")
                or bool(unselected_exact)
                or (bool(descriptive_terms) and not (has_grounding and approved and decision["network"]))
            )
            net_ok = approved and decision["network"] and not missing_service_binding
            guide_ok = approved and decision["guidance"]
            if missing_service_binding:
                counters["factsMissingServiceBinding"] += 1
            if row.get("net", "unknown") != "none":
                counters["declarationsWithoutSelection"] += len(unselected_exact)
                counters["declarationsWithoutLiteralMatch"] += len(descriptive_terms)
            counters["independentScope"] += included
            counters["investigatedNetwork"] += net_ok
            counters["investigatedGuidance"] += guide_ok
            if net_ok:
                if row.get("policies"):
                    for code in row["policies"]:
                        counters["strategy." + code] += 1
                elif row["net"] == "none":
                    counters["strategy.offline"] += 1
                    counters["implicitOfflineWithoutPolicy"] += 1
                else:
                    counters["strategy.uncoded"] += 1
                counters["network." + row["net"]] += 1
            if approved and guide_ok and net_ok and not row.get("gap"):
                self.supported.add(key)
            if key[:4] in inv.tasks:
                seen_tasks.add(key[:4])
                task_facts[key[:4]].append(key)
            if net_ok:
                for ident in explicit:
                    if ident in inv.services:
                        item = inv.services[ident]
                        evidence_services.add(item["service_id"])
                        evidence_endpoints.add((item["service_id"], item["operation"], item["endpoint"]))
            for token, cand_count, in_path_s, selected_s, kind_state in service_rows:
                if net_ok and kind_state == "exact_bound":
                    for ident in service_ids.get(token, set()) & explicit:
                        item = inv.services[ident]
                        linked_services.add(item["service_id"])
                        linked_endpoints.add((item["service_id"], item["operation"], item["endpoint"]))
                if kind_state == "exact_bound":
                    status_text = "独立核实" if net_ok else "待查实际调用及下游"
                elif kind_state == "exact_unbound":
                    status_text = "缺选定证据"
                elif net_ok and has_grounding:
                    status_text = "已独立确认(无字面候选)"
                else:
                    status_text = "待独立确认(无字面候选)"
                service(key, token, row.get("net"), cand_count, in_path_s, selected_s, status_text)
            items = self.versions[key]
            current = [r for r in items if r.get("digest") == inv.source_digest]
            old = [r for r in items if r.get("digest") != inv.source_digest]
            normal_pkeys = pass_keys(current, LAYERS[2:], source=inv.source_digest, include_degraded=False)
            degraded_pkeys = (
                pass_keys(current, LAYERS[2:], source=inv.source_digest, include_degraded=True) - normal_pkeys
            )
            passed = {rk[4] for rk in normal_pkeys}
            passed_rows = [
                r for r in current
                if run_key(r) in normal_pkeys and r.get("layer") in LAYERS[2:]
                and r.get("result") == "pass" and r.get("availability") in (None, "available")
                and r.get("mode") != "static"
            ]
            passed_buckets = sorted({run_bucket(r) for r in passed_rows})
            current_buckets = sorted({f"{run_bucket(r)}:{effective_outcome(r)}" for r in current})
            shared_cases = sorted({f"{r['case']}({len(r['ids'])})" for r in current if len(r["ids"]) > 1})
            if current:
                counters["matchingRuns"] += 1
            counters["hasPassedAssertions"] += bool(passed)
            counters["hasDegradedPassAssertions"] += bool(degraded_pkeys)
            has_fail = any(r.get("result") == "fail" for r in current)
            has_limited = any(r.get("result") == "pass" and r.get("availability") in LIMITED_AVAILABILITY for r in current)
            has_untested = any(r.get("result") == "untested" for r in current)
            if has_limited:
                counters["hasLimitedAvailability"] += 1
            if not incomplete and row.get("gap"):
                incomplete.append("gap")
            validation, cases, pending = acceptance(
                inv.source_digest, signature, author, current, self.validation[key],
                key in self.supported and not row.get("gap"),
                require_digest=True,
            )
            is_verified = not pending
            signed_cases = accepted_cases(validation, author, self.validation[key], cases) if is_verified else set()
            signed_case_buckets = defaultdict(set)
            for r in passed_rows:
                if r["case"] in signed_cases:
                    signed_case_buckets[r["case"]].add(run_bucket(r))
            # For a case name shared across different layers/modes/environments, use its lowest-trust bucket.
            conservative_buckets = [
                max(bs, key=lambda b: tier_rank.get(b, len(TIER_ORDER)))
                for bs in signed_case_buckets.values()
            ]
            highest_tier = (
                min(conservative_buckets, key=lambda b: tier_rank.get(b, len(TIER_ORDER)))
                if conservative_buckets else None
            )
            if is_verified and key[:4] in inv.tasks:
                verified_tasks[key[:4]] += 1
            claim_notes = [
                (f"{v['reviewer']} {v['note']}" if v["fingerprint"] == validation else f"[历史指纹] {v['reviewer']} {v['note']}")
                for v, _ in self.validation[key]
            ]
            counters["historicalValidationClaims"] += sum(
                v["fingerprint"] != validation for v, _ in self.validation[key]
            )
            verified(key, cases, validation, "未通过验收" if pending else "已独立验收", joins(pending),
                     joins(claim_notes), joins(current_buckets), joins(shared_cases))
            counters["independentlyVerified"] += is_verified
            for layer in {r["layer"] for r in passed_rows}:
                counters["assertions." + layer] += 1
            for bucket in passed_buckets:
                counters["assertionsBucket." + bucket] += 1
            if is_verified:
                if highest_tier == "device_real":
                    tier = "independentlyVerifiedDeviceReal"
                elif highest_tier == "real_service":
                    tier = "independentlyVerifiedRealService"
                elif highest_tier == "emulator_real":
                    tier = "independentlyVerifiedEmulatorReal"
                elif highest_tier == "emulator_automated":
                    tier = "independentlyVerifiedEmulatorAutomated"
                elif highest_tier == "emulator_simulated":
                    tier = "independentlyVerifiedEmulatorSimulated"
                elif highest_tier in {"unit", "integration"}:
                    tier = "independentlyVerifiedUnitOrIntegration"
                else:
                    tier = "verifiedOther"
            elif has_fail:
                tier = "failedCurrent"
            elif passed:
                tier = "passedNotYetValidated"
            elif has_limited or degraded_pkeys:
                tier = "partialOrLimitedOnly"
            elif has_untested:
                tier = "untestedCurrent"
            elif old:
                tier = "legacyOrWrongVersionOnly"
            else:
                tier = "noRunRecord"
            tier_counts[tier] += 1
            if has_fail:
                unverified = "存在失败，检查 runs.csv"
                counters["hasFailedAssertions"] += 1
            elif not current:
                unverified = "缺少所选源码版本的执行结果" if items else "未登记逐项断言"
            else:
                unverified = joins(pending)
            question_fields = list(incomplete)
            for tok in unselected_exact:
                question_fields.append(f"service-evidence:{tok}")
            if descriptive_terms and not has_grounding:
                for tok in descriptive_terms:
                    question_fields.append(f"service-grounding:{tok}")
            if not anchor_count:
                question_fields.append("anchors(待补)")
            if question_fields or errors or not all(decision.values()) or rejected:
                issues(key[:4], key, self.files[key], signature, joins(row.get("anchors", ())),
                       joins(row.get("evidence", ())), joins(errors), joins(question_fields),
                       joins(rejected + [label for label, ok in decision.items() if not ok]))
            levels = {"none": "无", "required": "有", "optional": "有", "enhance": "有"}
            avail_text = (
                joins(f"{r['layer']}/{r['mode']} {r['result']} {r['case']} {AVAILABILITY[r['availability']]}"
                      for r in current if "availability" in r)
                or "未知，未从静态行为推断"
            )
            emit(key, key[:4], row.get("name"), row.get("entry"), row.get("condition"),
                 joins(row.get("source", [])), joins(found), row.get("path"),
                 levels.get(row.get("net"), "待查"), joins(row.get("services", [])), row.get("place"),
                 NET[row.get("net", "unknown")], avail_text,
                 row.get("normal"), row.get("degrade"), row.get("recover"), row.get("strategy", row.get("degrade")),
                 guide.get("goal"), guide.get("knowledge"), row.get("why"),
                 *(guide.get(f) for f in "first progressive context idle trigger form text end repeat error adapt access".split()),
                 row.get("check"), joins(run_label(i) for i in current), len(old), unverified, row.get("gap"),
                 "已复核" if net_ok else "缺证据" if missing_service_binding else "待复核" if traced else "待补证",
                 "已复核" if guide_ok else "待复核" if traced else "待补证",
                 joins(r["reviewer"] + " " + r["note"] for r in reviewers), self.files[key], signature,
                 joins(current_buckets), anchor_count)
        ui_keys = set(getattr(inv, "actions", ()))
        svc_keys = set(getattr(inv, "services", ()))
        support_keys = set(support)
        variant_keys = set(getattr(inv, "variants", ()))
        stale_variants = getattr(inv, "stale_variants", {})
        ci_keys = {k for k, v in support.items() if v[0] in {"consumer", "iteration"}}
        known_keys = ui_keys | svc_keys | support_keys
        all_current_conflicts = run_conflicts(current_runs)
        conflict_current_cases = len(all_current_conflicts["all"])
        tasks_all_confirmed = sum(
            bool(task_facts[tid]) and all(fid in self.confirmed and not self.facts[fid].get("gap") for fid in task_facts[tid])
            for tid in inv.tasks
        )
        tasks_all_verified = sum(
            bool(task_facts[tid]) and verified_tasks[tid] == len(task_facts[tid])
            for tid in inv.tasks
        )
        reconciliation = {
            "tasks": {
                "denominator": len(inv.tasks),
                "withAnyFact": len(seen_tasks),
                "withAllActionsConfirmed": tasks_all_confirmed,
                "withAllActionsVerified": tasks_all_verified,
                "missingTasks": len(inv.tasks.keys() - seen_tasks),
                "note": "任务有记录不代表子动作齐备；仅按任务下已登记动作计全确认或全验收",
            },
            "actions": {
                "recorded": len(self.facts),
                "formalDenominator": None,
                "readyForReview": counters["readyForReview"],
                "independentScope": counters["independentScope"],
                "supportedClean": len(self.supported),
                "independentlyVerified": counters["independentlyVerified"],
                "withGap": counters["withGaps"],
                "withoutAnchors": counters["factsWithoutAnchors"],
                "withoutAnchorsNonBackground": counters["factsWithoutAnchorsNonBackground"],
                "missingServiceBinding": counters["factsMissingServiceBinding"],
                "implicitOfflineWithoutPolicy": counters["implicitOfflineWithoutPolicy"],
                "networkBreakdown": {k: counters["network." + k] for k in NET if counters["network." + k]},
                "note": "recorded 仅为已登记动作进度，非正式分母",
            },
            "variants": {
                "formalDenominator": None,
                "variantSourceMode": getattr(inv, "variant_sources", {}).get("mode", "unknown"),
                "variantsFilePresent": getattr(inv, "variant_sources", {}).get("variantsFilePresent", False),
                "activeFromIndex": len(variant_keys),
                "staleFromIndex": len(stale_variants),
                "linkedActiveVariants": len(variant_keys & self.assigned.keys()),
                "confirmedActiveVariants": sum(
                    bool(self.assigned.get(k)) and self.assigned[k] <= self.confirmed for k in variant_keys
                ),
                "note": "活跃树保留基线变体与失效变体，禁止静默丢弃；未闭环前分母保持未知",
            },
            "anchors": {
                "uiActionAnchors": len(ui_keys),
                "uiActionAnchorsLinked": len(ui_keys & self.assigned.keys()),
                "uiActionAnchorsUnlinked": len(ui_keys - self.assigned.keys()),
                "sharedUiActionAnchors": sum(len(self.assigned.get(k, ())) > 1 for k in ui_keys),
                "serviceEvidenceAnchors": len(svc_keys),
                "serviceEvidenceLinked": len(svc_keys & self.assigned.keys()),
                "serviceEvidenceUnlinked": len(svc_keys - self.assigned.keys()),
                "sharedServiceEvidenceAnchors": sum(len(self.assigned.get(k, ())) > 1 for k in svc_keys),
                "consumerAndIterationAnchors": len(ci_keys),
                "consumerAndIterationLinked": len(ci_keys & self.assigned.keys()),
                "literalLinkedServiceKeys": len(linked_services),
                "literalLinkedEndpoints": len(linked_endpoints),
                "evidenceLinkedServiceKeys": len(evidence_services),
                "evidenceLinkedEndpoints": len(evidence_endpoints),
                "unmatchedAssignedKeys": len(self.assigned.keys() - known_keys),
                "note": "锚点与动作多对多；reviewedLinkedServiceKeys 仅计精确字面匹配，evidenceLinkedServiceKeys 计已复核显式 net-* 证据，均不冒充全部外部依赖",
            },
            "scenarios": {
                "formalDenominator": None,
                "rawRunRecords": len(self.runs),
                "currentVersionRunRecords": current_run_count,
                "wrongVersionRunRecords": wrong_version_run_count,
                "undigestedRunRecords": undigested_run_count,
                "expandedIdLinks": expanded_run_links,
                "multiIdRunRecords": multi_id_run_count,
                "uniqueCurrentCases": len(seen_current_cases),
                "conflictCurrentCases": conflict_current_cases,
                "conflictBreakdown": {
                    "fail": len(all_current_conflicts["fail"]),
                    "availability": len(all_current_conflicts["availability"]),
                    "pending": len(all_current_conflicts["pending"]),
                },
                "byBucketOutcome": {b: dict(sorted(c.items())) for b, c in sorted(scenario_outcomes.items())},
                "actionsByVerificationTier": {k: tier_counts[k] for k in ALL_TIERS},
                "note": "区分真设备、模拟器合成、单元、真实服务与未验；单用例多 ID 仅作关联提示",
            },
        }
        for ledger, body in reconciliation.items():
            note = body.get("note", "")
            for metric, value in body.items():
                if metric == "note":
                    continue
                if isinstance(value, dict):
                    for sub, amount in value.items():
                        if isinstance(amount, dict):
                            for leaf, count in amount.items():
                                reconcile_table(ledger, f"{metric}.{sub}.{leaf}", count, note)
                        else:
                            reconcile_table(ledger, f"{metric}.{sub}", amount, note)
                else:
                    reconcile_table(ledger, metric, value, note)
        current_orphans = sorted(
            k for k, rs in self.versions.items()
            if k not in self.facts and any(r.get("digest") == inv.source_digest for r in rs)
        )
        historical_orphans = sorted(
            k for k, rs in self.versions.items()
            if k not in self.facts and not any(r.get("digest") == inv.source_digest for r in rs)
        )
        counters["activeVariants"] = len(variant_keys)
        counters["staleVariants"] = len(stale_variants)
        reconciliation["scenarios"]["currentRunsWithoutRecords"] = len(current_orphans)
        reconciliation["scenarios"]["historicalRunsWithoutRecords"] = len(historical_orphans)
        reconciliation["scenarios"]["historicalValidationClaims"] = counters["historicalValidationClaims"]
        reconcile_table("scenarios", "currentRunsWithoutRecords", len(current_orphans), reconciliation["scenarios"]["note"])
        reconcile_table("scenarios", "historicalRunsWithoutRecords", len(historical_orphans), reconciliation["scenarios"]["note"])
        reconcile_table("scenarios", "historicalValidationClaims", counters["historicalValidationClaims"], reconciliation["scenarios"]["note"])
        return {"records": len(self.facts), "tasksWithRecords": len(seen_tasks),
                "declaredServiceTerms": len(declared), "inventoryServiceKeys": len(inv.catalog),
                "reviewedLinkedServiceKeys": len(linked_services),
                "reviewedLinkedEndpoints": len(linked_endpoints),
                "reviewedEvidenceServiceKeys": len(evidence_services),
                "reviewedEvidenceEndpoints": len(evidence_endpoints),
                "unverifiedOrUnreviewed": len(self.facts) - counters["independentlyVerified"],
                "missingTaskIndex": sorted(inv.tasks.keys() - seen_tasks),
                "runsWithoutRecords": current_orphans,
                "historicalRunsWithoutRecords": historical_orphans,
                "validationWithoutRecords": sorted(self.validation.keys() - self.facts.keys()),
                "reviewWithoutRecords": sorted(self.review.keys() - self.facts.keys()),
                "reconciliation": reconciliation, **counters}
