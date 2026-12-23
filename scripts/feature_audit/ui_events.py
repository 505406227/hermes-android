"""Build interaction evidence without treating every Composable as an action."""

from __future__ import annotations

from collections import Counter, defaultdict
from dataclasses import dataclass, field
import itertools

from ui_graph import Call, FileGraph, Index, brief
from ui_options import CONTEXT_DATA, LOCALLY_DISPATCHED, catalog, collect_options, data_label, data_target, platform_fields
from ui_platform import collect, resolve_text
from ui_source import digest, norm
from ui_context import (bind_fields, catalog_fields, conditional_labels, fields_for, hints, parameter_defaults,
                        read_label, resolves)
from ui_contracts import (
    BEHAVIORS, CLICK, COPY, DIALOG, EFFECTS, FIELDS, LABEL_PARAM, META, OVERRIDE,
    POINTER, SURFACE, TOGGLE, copy_fields, dedup, event_slots, handler, is_surface,
    label_of, owner_meta, parent_ui, typed_slots,
)


@dataclass(slots=True)
class Site:
    call: Call
    fields: dict
    handlers: dict
    options: list
    parent_ui: str | None
    values: dict
    resolved: dict = field(default_factory=dict)
    text_states: dict = field(default_factory=dict)


class Inventory:
    def __init__(self, index: Index, out):
        self.index = index
        self.out = out
        self.incoming = defaultdict(list)
        self.sinks = []
        self.ids = Counter()
        self.actions = []
        self.copy = defaultdict(list)
        self.sink_counts = Counter()
        self.bound = []
        self.references = defaultdict(list)
        self.defaults = set()
        self.counts = defaultdict(list)
        self.excluded = defaultdict(list)
        self.sources = {}
        for name in ("actions", "bindings", "copies", "options", "routes", "effects",
                     "exclusions", "templates", "hints", "behaviors", "flow", "page-links", "unbound",
                     "components", "extensions", "views", "resources", "collisions", "controls"):
            out.stream(name)

    def action(self, **record):
        for key in ("end", "declaration", "parent", "call"):
            record.setdefault(key, None)
        for key in ("trace", "conditions", "options", "calls", "writes", "review", "targets"):
            record.setdefault(key, [])
        for key in ("target", "label"):
            record.setdefault(key, "")
        record.setdefault("semantics", {})
        record.setdefault("option", [])
        record.setdefault("callbackPath", [])
        # Avoid coupling an entry's key to translated copy or physical lines.
        # Finite options use their value; string-only options lack an independent key.
        basis = [record[k] for k in ("file", "owner", "control", "event")]
        basis += [str(record.get("variant", "")), str(record.get("option", "")),
                  *record["trace"], *record.get("callbackPath", [])]
        if not record["trace"]:
            basis += [record["label"], record["target"]]
        key = digest(*(norm(x) for x in basis))
        self.ids[key] += 1
        if self.ids[key] > 1:
            self.out.write("collisions", dict(key=key, sequence=self.ids[key],
                                             file=record["file"], line=record["line"], basis=basis))
            record["review"].append("duplicate-anchor")
        record["id"] = f"ui-{key}-{self.ids[key]}"
        self.actions.append(record)
        if record["trace"] and record["callbackPath"]:
            self.counts[(record["trace"][0], record["callbackPath"][0])].append(record["id"])

    def register_copy(self, call, attrs):
        fields = {k: v for k, v in attrs.items() if k in COPY or k == "display"}
        if not fields:
            return
        item = dict(**owner_meta(call), fields=fields, conditions=call.guards, parent=parent_ui(call))
        self.out.write("copies", item)
        if call.owner:
            self.copy[call.owner.id].append((call.line, call.id))

    def scan(self, graph: FileGraph):
        src = graph.src
        if not src.packed:
            self.sources[src.path] = src
            collect(src, self.out, self.action)
            return
        imports = self.index.imports[src.path]
        for hint in hints(graph):
            self.out.write("hints", hint)
        for call in graph.calls:
            if call.kind != "C":
                for match in call.matches:
                    if match.composable:
                        self.references[match.id].append(call.id)
                        self.out.write("page-links", dict(**owner_meta(call), page=match.id,
                                                          reference=True, conditions=call.guards))
                continue
            attrs = copy_fields(call, graph)
            leads = event_slots(call, graph, imports)
            slots = list(typed_slots(call))
            category = catalog(call)
            name = call.name
            self.register_copy(call, attrs)
            if name in BEHAVIORS:
                self.out.write("behaviors", dict(**owner_meta(call), parent=parent_ui(call), conditions=call.guards,
                    parameters={key: brief(graph.text(a, b)) for key, a, b in call.params() if key != "trailing"}))
            if name in EFFECTS:
                for key, a, b in call.params():
                    if key == "#0" and name in {"LaunchedEffect", "DisposableEffect", "repeatOnLifecycle", "produceState"}:
                        # Dependency keys, minimum lifecycle state and initial values do not run a callback.
                        continue
                    if key in {"trailing", "effect", "block", "producer", "onEvent", "content", "action",
                               "listener", "#0"} and graph.text(a, b).strip() not in {"null", ""}:
                        self.out.write("effects", dict(**owner_meta(call), conditions=call.guards,
                                                        handler=handler(graph, call, key, a, b)))
            if not leads and name in (CLICK | FIELDS | TOGGLE | POINTER | DIALOG):
                self.out.write("exclusions", dict(**owner_meta(call),
                    reason="noninteractive-overload-or-missing-contract", slots=[k for k, _, _ in call.params()]))
            if not (leads or slots or category or is_surface(call)):
                continue
            site = Site(call, attrs, {}, collect_options(self.index, graph, call),
                        parent_ui(call), {key: brief(graph.text(a, b)) for key, a, b in call.params()})
            for match in call.matches:
                self.incoming[match.id].append(site)
                if match.composable:
                    self.out.write("page-links", dict(**owner_meta(call), page=match.id, parent=site.parent_ui,
                        conditions=call.guards, parameters=site.values, choices=site.options, resolution=call.resolution))
            if leads:
                site.fields = fields_for(call, graph, attrs)
                self.sink_counts[call.owner.id if call.owner else None] += len(leads)
            if leads or is_surface(call):
                defaults = parameter_defaults(call, site.values)
                site.values.update(defaults)
                site.resolved = resolves(self.index, graph, call, site.fields)
                site.text_states = conditional_labels(graph, call, site.fields)
            for key, a, b in [*leads, *slots]:
                if key in site.handlers:
                    continue
                event = handler(graph, call, key, a, b)
                site.handlers[key] = event
                self.bound.append((site, key))
                self.out.write("bindings", dict(**owner_meta(call), parent=site.parent_ui,
                                                conditions=call.guards, **{"handler": event}))
            if category:
                self.collect_catalog(site, category, graph)
            for key, _, _ in leads:
                self.sinks.append((site, key))

        # Dispatch arms are separate evidence from the controls that trigger them.
        for branch in graph.branches:
            _, start, end, subject, values, body = branch
            owner = graph.scopes.get(start)
            for key in values or ["else"]:
                self.out.write("routes", dict(
                    file=src.path, line=src.at(start), end=src.at(end - 1), value=brief(key),
                    owner=owner.owner if owner else "<file>", declaration=owner.id if owner else None,
                    subject=brief(subject), calls=[c.id for c in graph.within(body, end)],
                    writes=[r[3] for r in graph.mutations(body, end)],
                ))

    def collect_catalog(self, site, category, graph):
        call = site.call
        attrs = platform_fields(call, graph, category, site.values)
        attrs, label = catalog_fields(self.index, attrs, data_label(attrs))
        definition = dict(**owner_meta(call), kind=category, label=label,
                          target=data_target(attrs), fields=attrs, choices=site.options, conditions=call.guards)
        self.out.write("options", definition)
        if category in CONTEXT_DATA:
            self.out.write("templates", dict(**owner_meta(call), reason="context-or-payload", category=category))
            return
        if category == "palette-result" and call.owner and call.owner.name in {"settingItem", "systemActionItem", "activeRunItem"}:
            self.out.write("templates", dict(**owner_meta(call), reason="expanded-palette-factory"))
            return
        semantic = {k: v for k, v in attrs.items() if k in META or k in {
            "aliases", "id", "kind", "chord", "command", "action", "route", "availability", "group", "category", "mode",
        }}
        choices = [v for item in site.options if item["kind"] == "loop" for v in item["values"]]
        for value in choices or [None]:
            self.action(**owner_meta(call), parent=site.parent_ui, event=category, status="catalog",
                        conditions=call.guards, label=label, target=data_target(attrs),
                        calls=dedup(c for v in site.handlers.values() for c in v["calls"]),
                        writes=dedup(w for v in site.handlers.values() for w in v["writes"]),
                        targets=dedup(t for v in site.handlers.values() for t in v["targets"]),
                        semantics=semantic, options=site.options, option=value,
                        trace=[call.id], review=["verify-renderer-and-dispatch"])

    def forward(self, declaration, slot):
        for caller in self.incoming.get(declaration, []):
            if slot not in caller.handlers:
                # Preserve inactive defaults separately from live callers. A
                # non-null no-op may still render an inert interactive control.
                param = self.index.all[declaration].params[slot]
                owner = self.index.all[declaration]
                raw = owner.src.span(*param[2:4])
                if not raw:
                    continue
                marker = (caller.call.id, slot)
                if marker not in self.defaults:
                    record = dict(**owner_meta(caller.call), event=slot, default=brief(raw),
                                  defaultOwner=declaration, defaultLine=owner.src.at(param[2]))
                    if raw == "null":
                        self.out.write("exclusions", dict(**record, reason="callback-not-supplied"))
                    else:
                        self.out.write("templates", dict(**record, reason="inspect-default-callback"))
                    self.defaults.add(marker)
                if raw == "null":
                    continue
                state = "empty" if norm(raw) in {"{}", "{ }", "{ Unit }", "{Unit}"} else "default-handler"
                caller.handlers[slot] = dict(event=slot, summary=brief(raw), state=state, slots=[],
                                             calls=[], writes=[], targets=[], defaultOwner=declaration)
                self.out.write("bindings", dict(**owner_meta(caller.call), parent=caller.parent_ui,
                    conditions=caller.call.guards, handler=caller.handlers[slot]))
            yield caller, slot

    def write_flow(self):
        for site, event in self.bound:
            current = site.handlers[event]
            edges = []
            for declaration, slot in current["slots"]:
                callers = list(self.forward(declaration, slot))
                for caller, arg in callers:
                    item = caller.handlers[arg]
                    edges.append(dict(parameter=slot, declaration=declaration, call=caller.call.id,
                                      event=arg, state=item["state"]))
                if not callers:
                    reason = "omitted" if self.incoming.get(declaration) else "no-static-caller"
                    edges.append(dict(parameter=slot, declaration=declaration, state=reason))
            self.out.write("flow", dict(call=site.call.id, event=event, state=current["state"], next=edges))

    def paths(self, site, event, seen=()):
        """One action per activation. Keep fan-out in flow, never merge callers."""
        active = site.handlers[event]
        node = (site.call.id, event)
        chain = [(site, event)]
        if node in seen:
            yield chain, "recursive-callback"
            return
        slots = [r for r in active["slots"] if r not in active.get("arguments", [])]
        if not slots:
            yield chain, "operation" if active["slots"] else active["state"]
            return
        if len(slots) > 1:
            main = [(decl, slot) for decl, slot in slots
                    if slot not in {"onDismiss", "dismiss", "onDismissRequest", "onClose",
                                    "onBack", "onUnauthorized", "onCancel", "onError", "onHint"}]
            if len(main) != 1:
                yield chain, "multi-handler"
                return
            slots = main
        declaration, slot = slots[0]
        candidates = list(self.forward(declaration, slot))
        if not candidates:
            yield chain, "omitted-by-callers" if self.incoming.get(declaration) else "caller-not-proven"
            return
        for caller, name in candidates:
            for branch, reason in self.paths(caller, name, seen + (node,)):
                yield chain + branch, reason

    @staticmethod
    def anchor(path):
        """Find where application-specific content replaces the control template."""
        selected = 0
        for i, (site, _) in enumerate(path[:-1]):
            fn = site.call.owner
            if fn and fn.name.endswith(("TopBar", "Toolbar", "TopAppBar", "BackButton", "UpButton")):
                selected = i + 1
                continue
            if not fn or SURFACE.search(fn.name):
                break
            text = label_of(site.fields)
            if text and not LABEL_PARAM.match(text) and text not in fn.params:
                break
            selected = i + 1
        return selected

    def emit_path(self, path, status):
        if not path:
            return
        site, event = path[0]
        if status == "null" and len(path) == 1:
            self.excluded[(site.call.id, event)].append("null-handler")
            self.out.write("exclusions", dict(**owner_meta(site.call), event=event,
                                             reason=status, trace=[s.call.id for s, _ in path]))
            return
        index = self.anchor(path)
        anchor, entry = path[index]
        call = anchor.call
        conditions, options, trail = [], [], []
        semantics, bindings = bind_fields(path, index)
        host = next((s.call.owner for s, _ in path[index:] if s.call.owner and SURFACE.search(s.call.owner.name)),
                    call.owner)
        for i, (element, name) in enumerate(path):
            trail.append(element.call.id)
            conditions.extend(element.call.guards)
            if i <= index:
                options += [opt for opt in element.options if opt not in options]
        # Preserve the actual back-button description separately from the page title.
        if entry in {"onBack", "onBackClick"} and semantics.get("contentDescription"):
            label = semantics["contentDescription"]
        else:
            label = label_of(anchor.fields) or label_of(semantics)
        if label in {ref["variable"] for ref in bindings.values()}:
            label = next((ref["expression"] for ref in bindings.values() if ref["variable"] == label), label)
        if label and LABEL_PARAM.match(label):
            for parent, _ in path[index + 1:]:
                if label in parent.values:
                    label = parent.values[label]
                    break
        actions = [element.handlers[name] for element, name in path]
        writes = dedup(w for element in actions for w in element["writes"])
        calls = dedup(cid for element in actions for cid in element["calls"])
        targets = dedup(name for element in actions for name in element["targets"])
        terminal = actions[-1]
        target = terminal["summary"]
        aliases = [a["alias"] for a in actions if a.get("alias")]
        text_states = {k: v for element, _ in path[:index + 1] for k, v in element.text_states.items()}
        reasons = []
        if status in {"recursive-callback", "caller-not-proven", "empty", "multi-handler", "default-handler",
                      "null", "omitted-by-callers"}:
            reasons.append(status)
            if status in {"empty", "null", "omitted-by-callers"}:
                for candidate in reversed(actions):
                    refs = {slot for _, slot in candidate["slots"]}
                    if candidate["writes"] or any(t not in refs and t != "invoke" for t in candidate["targets"]):
                        target = candidate["summary"]
                        status = "inspect-optional-callback"
                        break
        if any(value.get("arguments") for value in actions):
            reasons.append("callback-as-argument")
        if any(len(value["slots"]) > 1 for value in actions) and "multi-handler" not in reasons:
            reasons.append("additional-callbacks")
        if "rowLabel" in semantics:
            reasons.append("verify-adjacent-label")
        if not label:
            reasons.append("inspect-parent-label")
        if any(opt["kind"] in {"loop", "choice"} and not opt["values"] for opt in options):
            reasons.append("runtime-list")
        if not calls and not writes and status == "expression":
            reasons.append("inspect-state-or-reference")
        # A method declared without any call site can be a legitimate framework
        # callback, a Compose slot, or dormant code. The index must not hide it.
        if call.owner and call.owner.composable and not self.incoming.get(call.owner.id):
            reasons.append("verify-component-entry")
        groups = []
        for choice in options:
            if choice["values"] and choice["values"] not in groups:
                groups.append(choice["values"])
        for variant in itertools.product(*groups):
            shown, label_source = read_label(self.index, label, options, variant)
            self.action(**owner_meta(call), parent=anchor.parent_ui, event=event,
                        label=shown, labelSource=label_source, expression=label, variables=bindings,
                        labelStates=text_states, aliases=aliases,
                        page=host.id if host else None, pageOwner=host.owner if host else None,
                        target=target, targets=targets, conditions=conditions,
                        semantics=semantics, trace=trail, calls=calls, writes=writes,
                        options=options, option=list(variant), status=status,
                        primitive=site.call.name, binding=entry,
                        callbackPath=[s.handlers[k]["event"] for s, k in path], review=list(reasons))

    def finish(self):
        from ui_platform import resources
        self.write_flow()
        self.strings = resources(self.sources.values())
        for key, records in sorted(self.strings.items()):
            self.out.write("resources", dict(name=key, values=records))
        for symbol in self.index.all.values():
            if symbol.composable and not self.incoming.get(symbol.id):
                reason = ("function-reference" if self.references.get(symbol.id) else
                          "preview" if any("Preview" in key for key in symbol.annotations) else
                          "no-static-caller")
                self.out.write("unbound", dict(**symbol.record(), reason=reason,
                    references=self.references.get(symbol.id, []), events=self.sink_counts[symbol.id]))
            if symbol.kind == "function" and symbol.row[9] and OVERRIDE.fullmatch(symbol.name):
                self.out.write("effects", dict(**symbol.record(), trigger="override"))
            if symbol.kind == "constant" or (symbol.kind in {"class", "object"} and any(
                typ in LOCALLY_DISPATCHED for typ in symbol.row[6]
            )):
                self.out.write("options", dict(**symbol.record(), category="declaration",
                                                definition=brief(symbol.src.span(*symbol.row[1:3]))))
        for site, event in self.sinks:
            traced = False
            for path, status in self.paths(site, event):
                if len(path) > 1:
                    traced = True
                self.emit_path(path, status)
            if traced:
                self.out.write("templates", dict(**owner_meta(site.call), event=event,
                                                reason="instantiated-through-callback"))
        for record in self.actions:
            declaration = record["declaration"]
            record.setdefault("page", declaration)
            record.setdefault("pageOwner", record["owner"])
            record.setdefault("labelSource", "definition" if record["status"] == "catalog" else "platform")
            record.setdefault("variables", {})
            record.setdefault("aliases", [])
            record.setdefault("labelStates", {})
            # Copy near an interaction is evidence for review, not an assertion
            # that a message at that location describes that particular control.
            record["copyRefs"] = dedup(cid for line, cid in self.copy.get(declaration, [])
                                      if record["line"] <= line <= (record["end"] or record["line"]))
            raw = " ".join([record["label"], *record["semantics"].values()])
            record["resources"] = resolve_text(raw, self.strings)
            self.out.write("actions", record)
        for site, event in self.sinks:
            node = (site.call.id, event)
            if not self.counts[node] and not self.excluded[node]:
                raise RuntimeError(f"Unaccounted control {site.call.id} {event}")
            self.out.write("controls", dict(**owner_meta(site.call), event=event, parent=site.parent_ui,
                fields=site.fields, ids=self.counts[node], exclusions=self.excluded[node]))
