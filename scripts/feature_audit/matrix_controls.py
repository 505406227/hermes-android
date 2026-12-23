"""Enumerate the callers hidden behind shared event handlers and data templates."""

from __future__ import annotations

from collections import defaultdict

from matrix_index import digest, joins, ref
from matrix_trace import edge_path


def uses(inv):
    """Keep physical instances distinct. No inference that all template paths fire."""
    incoming = defaultdict(list)
    for link in inv.table("page-links"):
        if not link.get("reference"):
            incoming[link["page"]].append(link)
    traced = defaultdict(set)
    by_page = defaultdict(set)
    for key, action in inv.actions.items():
        for call in action["trace"]:
            traced[call].add(key)
        if action["page"]:
            by_page[action["page"]].add(key)
        for pos, choice in enumerate(action.get("options", [])):
            yield "iteration", dict(
                file=action["file"], line=action["line"], owner=action["owner"],
                declaration=action["declaration"], call=action["call"], control=action["control"],
                subject=key, value=choice["source"], slot=pos, page=action["page"],
                choices=[choice], options=action["option"], conditions=action["conditions"],
                target=action["target"], traced=[key], possible=[], parameters={},
                reason="查实际枚举项与分支" if choice["values"] else "追列表提供方、动态对象、授权及空状态",
            )
    for page, instances in incoming.items():
        for link in instances:
            direct = traced[link["call"]]
            possible = by_page[page] - direct
            refresh = link["control"] in {"RefreshableContent", "ProfileSettingsLayout"}
            if not (link["choices"] or possible or refresh):
                continue
            if refresh:
                reason = "查是否传入非空刷新操作、正在读时和手动重读的行为"
            elif possible:
                reason = "查组件内部事件参数和条件，模板事件不直接等于实际动作"
            else:
                reason = "核对每个实际数据项，区分选项、循环对象和分支"
            yield "consumer", dict(
                link, traced=sorted(direct), possible=sorted(possible), reason=reason,
                target=link["parameters"].get("onRefresh"), options=[],
            )


def key_for(kind, row):
    return kind + "-" + digest(row["call"], row.get("page"), row.get("subject"),
                                row.get("slot"), row.get("value"))[:16]


def route_callbacks(link, incoming, event, seen=()):
    """Follow only exact argument forwarding. Retain references and cycle cutoffs."""
    if link["call"] in seen:
        yield link, event, seen, "递归转发，核对实际对象"
        return
    route = (*seen, link["call"])
    expr = link["parameters"].get(event)
    if expr is None or expr == "null":
        yield link, event, route, "省略参数，查实际默认值" if expr is None else "显式 null"
        return
    matches = [site for site in incoming.get(link["declaration"], ()) if expr in site["parameters"]]
    if matches:
        for site in matches:
            yield from route_callbacks(site, incoming, expr, route)
    else:
        yield link, event, route, "核验实例、条件及最终作用"


def export_controls(inv, graph, tables, assigned):
    out = tables.csv("consumers", "证据键 来源 分工建议 触发位置 组件 调用ID 直接追踪的入口 组件内另需核实的入口 选择来源 标号或当前值 条件 实参 绑定事件 已关联行为 待确认")
    refresh = tables.csv("refresh", "证据键 分工建议 最内层调用 刷新位置 调用ID 路径 分派参数 实参 刷新中 实例条件 下拉手势 读屏动作 状态写入 服务线索 已关联行为 待确认")
    edges = tables.csv("consumer-services", "证据键 调用ID 形参 参数内容 服务证据 服务键 端点 最短候选路径")
    incoming = defaultdict(list)
    for links in graph.page_links.values():
        for link in links:
            incoming[link["page"]].append(link)
    base = defaultdict(set)
    for key, action in inv.actions.items():
        if (action.get("pageOwner") or "").endswith(".RefreshableContent"):
            base[action["event"]].add(key)
    for kind, row in uses(inv):
        key = key_for(kind, row)
        call = row["call"]
        assigned_ids = joins(sorted(assigned.get(key, ())))
        events = [p for p in row["parameters"] if (call, p) in graph.handlers]
        out(key, kind, joins(inv.routing.suggest(row)), ref(row), row["control"], call,
            joins(row["traced"]), joins(row["possible"]), row["choices"], row["options"],
            row["conditions"], row["parameters"], events, assigned_ids, row["reason"])
        if kind != "consumer":
            continue
        for event in events:
            handler = graph.handlers[call, event][1]
            seeds = ((edge,) for child in handler["calls"] for edge in graph.edges.get(child, ()))
            for target, path in graph.witnesses(seeds):
                service = inv.services[target]
                edges(key, call, event, handler["summary"], target, service["service_id"],
                      service["endpoint"], edge_path(path))
        if row["control"] not in ("RefreshableContent", "ProfileSettingsLayout"):
            continue
        if row["control"] == "RefreshableContent" and row["owner"].endswith(".ProfileSettingsLayout"):
            # This shared pass-through is represented separately for all callers, including defaults.
            continue
        for link, event, path, why in route_callbacks(row, incoming, "onRefresh"):
            params = link["parameters"]
            handler = graph.handlers.get((link["call"], event), (None, {}))[1]
            seeds = ((edge,) for child in handler.get("calls", ()) for edge in graph.edges.get(child, ()))
            services = [target for target, _ in graph.witnesses(seeds)]
            why = ("未传入，核对声明默认值 " + str(inv.decls[row["page"]].get("params", {}).get("onRefresh"))
                   if params.get(event) is None else why)
            refresh(key, joins(inv.routing.suggest(row)), ref(row), ref(link), link["call"], joins(path),
                    event, params.get(event), params.get("refreshing", row["parameters"].get("refreshing")),
                    link["conditions"], joins(sorted(base["onRefresh"])), joins(sorted(base["accessibility"])),
                    handler.get("writes"), joins(services), assigned_ids, why)
