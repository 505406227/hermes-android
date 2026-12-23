"""Local, re-generable CSV evidence views. No real endpoint traffic or credential dumps."""

from __future__ import annotations

from collections import Counter, defaultdict
from contextlib import contextmanager, ExitStack
import csv
import json
from pathlib import Path
import re

from matrix_index import BASE, FROZEN, ROOT, digest, joins, ref, short, symbol
from matrix_facts import insist
from matrix_trace import edge_path
from matrix_controls import key_for, uses


def display(value):
    if value is None:
        return ""
    if isinstance(value, (dict, list, tuple)):
        value = json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")) if value else ""
    text = str(value)
    # Local output may be opened in a spreadsheet. Don't execute source fragments.
    return "'" + text if text.lstrip().startswith(("=", "+", "-", "@", "＝", "＋", "－", "＠")) else text


def generated(folder):
    root = ROOT.resolve() / "build" / "feature-audit"
    insist(folder.resolve().parent == root and re.fullmatch(r"matrix[-\w]*", folder.name)
           and folder.resolve().name == folder.name, f"Output must be build/feature-audit/matrix*: {folder}")
    folder.mkdir(parents=True, exist_ok=True)
    insist(folder.resolve().parent == root and not folder.is_symlink(), f"Linked output {folder}")
    return folder


@contextmanager
def output(folder, name):
    dest = folder / name
    tmp = dest.with_suffix(".partial")
    insist(not dest.is_symlink() and not tmp.is_symlink()
           and not (tmp.exists() and tmp.stat().st_nlink != 1), f"Linked output {name}")
    with tmp.open("w", encoding="utf-8-sig" if name.endswith(".csv") else "utf-8", newline="") as stream:
        yield stream
    tmp.replace(dest)


class Tables:
    def __init__(self, folder, stack):
        self.folder = generated(folder)
        self.stack = stack
        self.counts = {}

    def csv(self, name, header):
        names = header.split()
        insist(name not in self.counts and len(set(names)) == len(names), name)
        writer = csv.writer(self.stack.enter_context(output(self.folder, name + ".csv")), lineterminator="\n")
        writer.writerow(names)
        self.counts[name] = 0

        def emit(*items):
            insist(len(items) == len(names), f"{name}: expected {len(names)} fields, got {len(items)}")
            writer.writerow([display(x) for x in items])
            self.counts[name] += 1

        return emit


def support_items(inv):
    """One key per source occurrence, even for options sharing a template."""
    seen = Counter()
    for table in ("unbound", "effects", "options", "routes", "behaviors", "exclusions",
                  "templates", "components", "views", "extensions", "pages"):
        for row in inv.table(table):
            hint = (row.get("call") or row.get("id") or row.get("declaration") or row["file"])
            key = digest(table, hint, row.get("subject"), row.get("value"), row.get("owner"),
                         row.get("control"), row.get("kind"), row.get("reason"))[:16]
            seen[table, key] += 1
            yield f"{table}-{key}-{seen[table, key]}", table, row
    for kind, row in uses(inv):
        yield key_for(kind, row), kind, row
    for entry in inv.variants.values():
        yield entry["id"], "variant", entry


def support_name(row):
    if "id" in row and "anchors" in row:
        return row["option"]
    if row.get("value"):
        return f"{row.get('subject')} → {row['value']}"
    return row.get("definition") or row.get("label") or row.get("name") or row.get("target") or ""


def hint(row):
    if row.get("category") == "declaration":
        return "枚举或声明，追到具体操作"
    if row.get("trigger") == "override":
        return "回调，核对注册方和触发条件"
    if row.get("reason"):
        return row["reason"]
    return row.get("kind", "")


def count_groups(inv, tables):
    own = defaultdict(Counter)
    for table, amount in inv.manifest["counts"].items():
        if table in ("flow", "collisions", "resources"):
            continue
        count = 0
        for row in inv.table(table):
            if "file" in row:
                own[row["file"]][table] += 1
            count += 1
        insist(count == amount, f"Lost {table} during audit")
    for row in inv.services.values():
        own[row["file"]]["network"] += 1
    out = tables.csv("files", "责任建议 文件 作用域 SHA256 页面 入口 回调 选项 异步 行为 分支 未接线 排除 文案 提示 调用 服务证据")
    for file, evidence in sorted(inv.files.items()):
        row = own[file]
        out(joins(inv.routing.suggest({"file": file})), short(file), evidence["scope"], evidence["sha256"],
            *(row[c] for c in ("pages", "actions", "bindings", "options", "effects", "behaviors", "routes",
                               "unbound", "exclusions", "copies", "hints", "calls", "network")))


def make_entries(inv, graph, tables, assigned):
    out = tables.csv("entries", "入口证据 责任建议 功能ID 入口文件 行号 所在声明 传入页面 事件 控件 文案 文案类型 选项 判定条件 可用条件 绑定路径 处理器 状态写入 直接服务候选 延伸候选 自动候选 路径疑点")
    paths = tables.csv("leads", "入口证据 来源 服务证据 类别 服务键 操作 端点 发起方 下游 影响 代码位置 首条候选路径 需核实")
    states = tables.csv("state-links", "入口证据 回调 调用事件 写入 关联方式 候选读者 读取位置 关联声明 条件")
    unbound = tables.csv("dispatch", "调用位置 调用ID 需核查 候选声明")
    counts = Counter()
    reverse = defaultdict(set)
    for key, entry in inv.actions.items():
        seeds = inv.links[key]
        candidates = {t for m in seeds["candidates"] for t in m["evidence"]}
        joined = dict(graph.witnesses(graph.seeds(entry)))
        extra = joined.keys() - candidates
        flags = list(entry["review"])
        call_path = [f"{cid}.{evt}" for cid, evt in zip(entry["trace"], entry["callbackPath"])]
        included = set(joined) | candidates
        counts["direct"] += bool(candidates)
        counts["extendedOnly"] += bool(extra and not candidates)
        counts["noLead"] += not included
        counts["hasStateWrites"] += bool(entry["writes"])
        if not included:
            flags.append("无静态连接，不能推断本地")
        if entry["writes"]:
            flags.append("续查消费状态和实际副作用")
        if entry["status"] in {"catalog", "intent", "web-command", "web-listener"}:
            flags.append("验证实际分派")
        for service in sorted(included):
            reverse[service].add(key)
            row = inv.services[service]
            if service in joined:
                path = edge_path(joined[service])
            else:
                path = " → ".join(next(m["path"] for m in seeds["candidates"] if service in m["evidence"]))
            paths(key, "首轮" if service in candidates else "延伸", service, row["evidence_class"],
                  row["service_id"], row["operation"], row["endpoint"], row["executor"], row.get("downstream"),
                  row["effect"], ref(row), path, row["qualification"])
        state_count = 0
        for (cid, event), write, candidate, kind in graph.state(entry):
            states(key, cid, event, write, kind, candidate["control"], ref(candidate), candidate["call"],
                   candidate.get("conditions"))
            state_count += 1
        if state_count:
            counts["stateReaders"] += 1
        out(key, joins(inv.routing.suggest(entry)), joins(sorted(assigned.get(key, ()))),
            short(entry["file"]), entry["line"], symbol(entry["owner"]), symbol(entry["pageOwner"]),
            entry["event"], entry["control"], entry["label"], entry["labelSource"], entry["option"],
            entry["conditions"], entry["semantics"].get("enabled"), joins(call_path), entry["target"],
            entry["writes"], len(candidates), len(extra), entry["status"], joins(flags))
    for did, choices in graph.unresolved.items():
        for cid, why, targets in choices:
            unbound(ref(inv.decls[did]) if did else "", cid, why, joins(targets))
    counts["unreadableEffectKeys"] = len(graph.uncertain_keys)
    return counts, reverse


def make_support(inv, graph, tables, assigned):
    out = tables.csv("supplement", "证据键 来源 责任建议 功能ID 源码 声明 调用 触发者 选项或条件 目标 处理器 核实点 旧判定")
    effects = tables.csv("effects", "证据键 触发点 服务证据 服务键 动作 候选路径")
    variants_table = tables.csv("variants", "变体ID 状态 来源基线 锚点 缺失锚点 冲突 选项 目标 证据 旧锚点 已关联行为 核查说明")
    support = {}
    for key, source, row in support_items(inv):
        reference = row if "file" in row else inv.actions[row["anchors"][0]]
        handle = row.get("handler", {})
        reason = hint(row)
        if source == "variant" and inv.source_digest != FROZEN:
            reason = joins((reason, "非冻结基线，需核对当前锚点与分支"))
        if row.get("call") in graph.uncertain_keys:
            reason = joins((reason, "仅有条件或回调摘要，需查原触发键"))
        out(key, source, joins(inv.routing.suggest(reference)), joins(sorted(assigned.get(key, ()))),
            ref(reference) if "line" in reference else reference["file"], row.get("declaration") or row.get("id"),
            row.get("call"), row.get("control") or row.get("trigger"), support_name(row),
            row.get("target") or row.get("condition") or row.get("conditions"), handle.get("summary"),
            reason, inv.reviews.get(row.get("id"), {}).get("evidence") or row.get("evidence"))
        insist(key not in support, key)
        support[key] = (source, reference["file"], digest(row))
        if source == "effects":
            calls = handle.get("calls", []) if handle else graph.calls.get(row.get("id"), ())
            seeds = ((edge,) for cid in calls for edge in graph.edges.get(cid, ()))
            for target, path in graph.witnesses(seeds):
                service = inv.services[target]
                effects(key, ref(reference), target, service["service_id"], service["operation"], edge_path(path))
    mode = getattr(inv, "variant_sources", {}).get("mode", "frozen" if inv.source_digest == FROZEN else "active-carried")
    for key, row in sorted(getattr(inv, "variants", {}).items()):
        state = "冻结基线" if inv.source_digest == FROZEN else "活跃树沿用(待复核)"
        note = "整合基线变体" if inv.source_digest == FROZEN else "沿用基线变体，锚点仍在，需按当前源码复核分支"
        variants_table(key, state, mode, joins(row.get("anchors", ())), "", "",
                       row.get("option"), row.get("target"), row.get("evidence"),
                       joins(row.get("previous", ())), joins(sorted(assigned.get(key, ()))), note)
    for key, row in sorted(getattr(inv, "stale_variants", {}).items()):
        variants_table(key, "失效(缺锚点或冲突)", mode, joins(row.get("anchors", ())),
                       joins(row.get("missingAnchors", ())), row.get("conflict", ""),
                       row.get("option"), row.get("target"), row.get("evidence"),
                       joins(row.get("previous", ())), joins(sorted(assigned.get(key, ()))),
                       f"禁止静默丢弃；在 decisions 以 stale-variant/{key} 记录承接或退役")
    return support


def make_services(inv, tables, reverse, assigned):
    out = tables.csv("services", "服务证据 责任建议 功能ID 类别 作用域 代码位置 调用ID 目标 服务键 操作 端点 传输 发起方 下游 属性 依赖程度 条件 处理器 业务限制 条件错误 策略 策略要求 入口候选数 核实点")
    catalog = tables.csv("catalog", "证据键 类别 对象 来源 服务键 端点 固定版本 执行者 条件 安装状态 限制")
    for key, row in inv.services.items():
        policy = row["policy"]
        out(key, joins(inv.routing.suggest(row)), joins(sorted(assigned.get(key, ()))),
            row["kind"] + "/" + row["evidence_class"], row["scope"], ref(row),
            row.get("call_id"), row["target"], row["service_id"], row["operation"], row["endpoint"],
            row["transport"], row["executor"], row.get("downstream"), row["effect"], row["requirement"],
            row.get("condition"), row.get("handlers"), row.get("binding_limits"), row.get("conditional_errors"),
            policy, inv.policies[policy]["decision"], len(reverse.get(key, ())), row["qualification"])
        if row["kind"] in {"catalog", "model", "preset", "registration", "resource", "tool", "retired"}:
            catalog(key, row["kind"], row.get("plugin") or row.get("name") or row["operation"],
                    ref(row), row["service_id"], row["endpoint"], row.get("pin"), row["executor"],
                    row.get("condition"), row.get("install_status", "未从静态来源确认"), row["qualification"])


def make_history(inv, tables, histories, claims):
    out = tables.csv("history", "来源版本 证据键 对照 旧位置 旧事件 旧文案 旧选项 同键位置 近似匹配的入口键 行为ID 承接或退役理由")
    counts = {}
    for source, earlier in histories.items():
        stats = counts[source] = Counter()
        for other in inv.compare(earlier):
            key, before, after = other["id"], other["before"], other["after"]
            stats[other["change"]] += 1
            candidates = [m["id"] for m in other["candidates"]]
            records = claims.get((source, key), [])
            out(source, key, other["change"], ref(before) if before else "", before and before["event"],
                before and before["label"], before and before.get("option"), ref(after) if after else "",
                joins(candidates), joins(r["id"] for r in records),
                joins(r.get("change") for r in records) or ("须核实实际承接" if before else "查新增动作"))
    return counts
