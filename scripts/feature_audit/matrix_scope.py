"""Bidirectional work queues. Do not compute a percentage before the denominator is closed."""

from __future__ import annotations

from collections import Counter, defaultdict
from pathlib import Path

from matrix_facts import DOC, SHA, curated, field_types, insist, valid_id
from matrix_index import digest, joins, ref, short
from matrix_report import support_items, support_name
from matrix_review import LANES

REASONS = {
    "linked": "功能承载", "duplicate": "同义入口", "support": "支持证据", "unused": "无生效路径",
    "unwired": "有效能力断点", "superseded": "已替代", "retired": "明确淘汰",
    "catalog": "动态目录证据", "build": "仅构建", "reference": "仅声明或引用",
}
REQUIRE_FACT = {"linked", "duplicate", "unwired", "superseded"}


def disposition(row, tasks):
    fields = set("key fingerprint reviewer category ids reason".split())
    insist(row.keys() == fields, f"Expected {sorted(fields)}")
    field_types(row, {"ids"})
    insist(SHA.fullmatch(row["fingerprint"]) and row["reviewer"] and row["reason"], "Unproved disposition")
    insist(row["category"] in REASONS and (row["category"] not in REQUIRE_FACT or row["ids"]),
           "Missing disposition or behavior IDs")
    for action in row["ids"]:
        valid_id(action, tasks)


def group_suggestion(suggest):
    families = sorted({key[:2] for key in suggest})
    return " ".join(families) if 0 < len(families) <= 3 else "公共" if not families else "多域"


def service_work(item):
    if item["scope"] in {"documentation", "build"}:
        return "仅构建或说明"
    if item["scope"].startswith("merged-"):
        return "SDK或合并清单"
    if item["scope"] == "pinned-catalog" or item["kind"] in {"model", "preset"}:
        return "目录、选项或资源"
    if item["scope"] in {"connector", "relay", "android-runtime"}:
        return item["scope"]
    if item["scope"] == "pinned-runtime":
        return "锁定上游"
    return "Android服务证据"


def evidence(inv, support, histories):
    for key, row in inv.actions.items():
        yield "入口", key, row, row["event"], row["label"], inv.keys[key]["digest"]
    for key, table, row in support_items(inv):
        src = row if "file" in row else inv.actions[row["anchors"][0]]
        yield table, key, src, row.get("control") or row.get("kind"), support_name(row), support[key][2]
    for key, row in sorted(getattr(inv, "stale_variants", {}).items()):
        yield "stale-variant", "stale-variant/" + key, row, "stale-variant", support_name(row), digest(row)
    for key, row in inv.services.items():
        yield (service_work(row), key, row, row["kind"], f"{row['operation']} {row['endpoint']}", digest(row))
    for stage, earlier in histories.items():
        for key, row in earlier.items():
            yield stage, stage + "/" + key, row, row["event"], row["label"], row["digest"]


def work_queues(inv, tables, book, support, histories, folder=DOC):
    out = tables.csv("pending", "分工 任务建议 来源 证据键 位置 类型 标签或目标 关联行为 待办 复核指纹")
    tasks = tables.csv("tasks", "任务 原任务边界 文件层索引 原有断点或条件 实施记录 已独立复核 当前缺口 复验入口")
    batches = tables.csv("assignments", "分工 文件 来源 总证据 待核数 已关联但待核 已定性")
    seen = set()
    placement = {}
    for row, location in curated(folder / "decisions", inv.tasks, disposition):
        insist(row["key"] not in placement, f"Duplicate disposition {location} {row['key']}")
        placement[row["key"]] = row
    counts, remaining = Counter(), Counter()
    plan = defaultdict(Counter)
    claims = defaultdict(set)
    for k in book.facts:
        claims[k[:4]].add(k)
    for key, task in sorted(inv.tasks.items()):
        tasks(key, task["goal"], task["scope"], task["status"], len(claims[key]), len(claims[key] & book.supported),
              joins(k + " " + book.facts[k]["gap"] for k in sorted(claims[key]) if book.facts[k].get("gap")), task["tests"])
    for kind, key, row, action, label, record in evidence(inv, support, histories):
        insist(key not in seen, f"Duplicate inventory key: {key}")
        seen.add(key)
        counts[kind] += 1
        if kind in histories:
            linked = {claim["id"] for claim in book.prior[kind, key.split("/", 1)[1]] if claim.get("change")}
        else:
            linked = set(book.assigned.get(key, ()))
        # File content as well as entry content guards against stale decisions when
        # a lambda changes without altering its abbreviated handler or display text.
        if kind in histories:
            file_hash = histories[kind][key.split("/", 1)[1]]["sourceDigest"]
        elif row.get("file") in inv.files:
            file_hash = inv.files[row["file"]]["sha256"]
        else:
            file_hash = inv.source_digest
        fingerprint = digest(kind, key, record, file_hash)
        resolution = placement.get(key)
        reason = ""
        if resolution:
            linked.update(resolution["ids"])
            if resolution["fingerprint"] != fingerprint:
                reason = "原证据内容改变"
            elif not linked <= book.facts.keys():
                reason = "缺少已引用行为"
            elif not linked <= book.confirmed:
                reason = "关联行为待独立复核"
            elif resolution["category"] == "unwired":
                reason = "有效能力仍有断点"
        elif kind == "stale-variant":
            reason = "失效变体缺锚点或冲突，需用 decisions 明确承接或退役"
        elif not linked:
            reason = ("对照实际去向或退役依据" if kind in histories else "确认动作、状态作用和结果" if kind == "入口"
                      else "核实绑定、触发和消费" if kind in ("effects", "options", "routes", "behaviors", "unbound")
                      else "核查服务、执行位置及上下游" if key in inv.services else "判断功能关系并保留依据")
        elif not linked <= book.confirmed:
            reason = "关联行为待独立复核"
        suggested = inv.routing.suggest(row)
        group = group_suggestion(suggested)
        if group == "公共" and key in inv.services and row["scope"] != "production":
            group = kind
        location = (short(row["file"]) if row.get("file")
                    else "docs/network/ui-variants.jsonl" if kind == "stale-variant" else "")
        group_count = plan[group, location, kind]
        group_count["all"] += 1
        if reason:
            remaining[kind] += 1
            group_count["remaining"] += 1
            group_count["mapped"] += bool(linked)
            pos = (ref(row) if "line" in row else short(row["file"]) if row.get("file")
                   else joins(row.get("missingAnchors", ())) or row.get("conflict", "docs/network/ui-variants.jsonl"))
            out(group, joins(suggested), kind, key, pos, action,
                label, joins(sorted(linked)), reason, fingerprint)
    for (group, file, kind), amounts in sorted(plan.items()):
        batches(group, file, kind, amounts["all"], amounts["remaining"], amounts["mapped"],
                amounts["all"] - amounts["remaining"])
    return dict(evidence=counts, pending=remaining, staleDecisions=sorted(placement.keys() - seen),
                unmatchedAssignments=sorted(book.assigned.keys() - seen), resolutionDigest=digest(placement))


def closure(inv, book, results, queues, histories, current):
    snapshot = digest(inv.source_digest, inv.manifest_net["inputDigest"], book.snapshots, queues,
                      [r for r, _ in book.runs], sorted(book.supported), results,
                      sorted(digest(row) for group in book.review.values() for row, _ in group),
                      sorted(digest(row) for group in book.validation.values() for row, _ in group))
    reports = defaultdict(list)
    for entry, location in book.lanes:
        if entry["digest"] == inv.source_digest and entry["snapshot"] == snapshot:
            reports[entry["lane"]].append(entry)
    incomplete = [name for name in LANES if not reports[name]
                  or any(row["conclusion"] != "accept" for row in reports[name])]
    blockers = []
    if not current:
        blockers.append("整合对照证据，非当前生产树")
    if not {"previous", "integration"} <= histories.keys():
        blockers.append("缺历史对照")
    if set(incomplete) & set(LANES[:3]):
        blockers.append("独立功能全集未确定")
    if queues["pending"] or queues["unmatchedAssignments"] or queues["staleDecisions"]:
        blockers.append("入口、触发、声明、目录或依赖证据待核")
    if results["missingTaskIndex"] or results["reviewWithoutRecords"] or results["runsWithoutRecords"] or results["validationWithoutRecords"]:
        blockers.append("任务或验收记录尚未对应")
    if not book.confirmed or len(book.confirmed) != len(book.facts):
        blockers.append("功能全集或独立复核未完成")
    total = None if blockers else len(book.confirmed)
    return dict(snapshot=snapshot, pendingChecks=incomplete, blockers=blockers,
                denominator=total,
                networkPercent=100 * results.get("investigatedNetwork", 0) / total if total else None,
                guidancePercent=100 * results.get("investigatedGuidance", 0) / total if total else None)
