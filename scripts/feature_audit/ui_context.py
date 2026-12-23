"""Attach UI copy and injected state to the call and source that supplied them."""

from __future__ import annotations

import re

from ui_contracts import LABELS, META, TOGGLE, copy_fields, label_of, visible
from ui_graph import IDENT, brief
from ui_options import property_target


HINT_FIELD = re.compile(
    r"(?:error|message|notice|toast|feedback|warning|summary|subtitle|detail|tooltip|status|caption|label|hint|"
    r"problem|reason|failure|explanation|banner|issue|description|report|placeholder|snackbar|prompt|title|help)\w*$", re.I)
TOUCH_ROWS = {"Row", "ListItem", "FlowRow", "Surface", "Text", "BasicText", "Card", "Image"}
MODIFIERS = {"clickable", "selectable", "toggleable", "combinedClickable", "pointerInput", "triStateToggleable"}
SYSTEM = {"rememberLauncherForActivityResult", "registerForActivityResult", "BackHandler", "PredictiveBackHandler",
          "setOnTouchListener", "KeyboardActions", "onPreviewKeyEvent"}
OPTION_FIELDS = {"label", "title", "name", "titleZh", "description", "displayName", "shortLabel", "text"}


def hints(graph):
    """Preserve expressions and their exact source range, including resets."""
    for row in (*graph.props, *graph.writes):
        kind, start, end, field, _, a, b = row[:7]
        if not HINT_FIELD.search(field or "") or a < 0:
            continue
        owner = graph.scopes.get(start)
        yield dict(file=graph.src.path, line=graph.src.at(start), end=graph.src.at(end - 1),
                   owner=owner.owner if owner else "<file>", declaration=owner.id if owner else None,
                   field=field, expression=brief(graph.text(a, b)), startOffset=a, endOffset=b,
                   kind="initializer" if kind == "D" else "assignment",
                   calls=[c.id for c in graph.within(a, b)])


def fields_for(call, graph, attrs):
    own = visible(call, graph, attrs)
    if call.name in MODIFIERS:
        outer = next((x for x in call.ancestors() if x.name in TOUCH_ROWS | {"Box", "Column"}), None)
        if outer:
            outer_labels = visible(outer, graph, copy_fields(outer, graph))
            own = {**outer_labels, **own}
    if call.name in TOGGLE | {"RadioButton", "Slider", "RangeSlider"} and not label_of(own):
        row = next((x for x in call.ancestors() if x.name in TOUCH_ROWS), None)
        if row:
            labels = visible(row, graph, copy_fields(row, graph))
            if value := label_of(labels):
                own["rowLabel"] = value
    if call.name in SYSTEM:
        contract = next((graph.text(a, b) for key, a, b in call.params()
                         if key in ("contract", "#0") and "Result" in call.name), None)
        if contract:
            own["contract"] = brief(contract)
    return own


def parameter_defaults(call, fields):
    if len(call.matches) != 1:
        return {}
    decl = call.matches[0]
    return {
        key: brief(decl.src.span(a, b))
        for key, (_, typ, a, b, _) in decl.params.items()
        if a >= 0 and key not in fields and "->" not in typ
    }


def conditional_labels(graph, call, fields):
    """Show every literal/conditional variant without converting text states into fake controls."""
    states = {}
    for key, value in fields.items():
        if key not in LABELS and key not in {"display", "supportingText"}:
            continue
        options = [r for r in graph.if_expr.get(value, []) if call.start <= r[1] < call.end]
        if len(options) == 1:
            _, start, end, left, right, yes, no = options[0]
            before = graph.text(yes, no).rstrip().removesuffix("else").rstrip()
            states[key] = dict(condition=brief(graph.text(left, right)), yes=brief(before),
                               no=brief(graph.text(no, end)), file=graph.src.path, line=graph.src.at(start))
    return states


def resolves(index, graph, call, fields):
    found = {}
    for key, raw in fields.items():
        if not IDENT.fullmatch(raw):
            continue
        row = graph.variable(raw, call.start)
        src = graph.src
        if row is None:
            if call.owner and raw in call.owner.params:
                continue
            target = property_target(index, src, raw)
            if not target:
                continue
            row, src = target.row, target.src
        if row[5] >= 0:
            found[key] = dict(variable=raw, file=src.path, line=src.at(row[1]),
                              expression=brief(src.span(*row[5:7])))
    return found


def enum_label(index, raw, option=None):
    values = index.enum_values.get(option or raw)
    if not values and not option:
        obj, _, field = raw.rpartition(".")
        values = index.enum_values.get(obj)
        if values and len(values) == 1 and field in OPTION_FIELDS:
            return values[0].get(field)
    if not values or len(values) != 1:
        return None
    return next((values[0][key] for key in ("label", "titleZh", "title", "displayName", "name", "text")
                 if key in values[0]), None)


def catalog_fields(index, attrs, label):
    fields = dict(attrs)
    for key in ("route", "action", "kind", "id"):
        raw = attrs.get(key, "")
        values = index.enum_values.get(raw)
        if values and len(values) == 1:
            for name, expression in values[0].items():
                if name in META:
                    fields.setdefault(name, expression)
    actual = enum_label(index, label) or label
    return fields, actual


def bind_fields(path, upper):
    """Keep the primitive role and trace bare parameters through component arguments."""
    semantics, bindings = {}, {}
    for n, (element, _) in enumerate(path[:upper + 1]):
        values = element.fields
        for key, raw in values.items():
            if raw in ("null", '""') and semantics.get(key):
                continue
            value = raw
            source = element.resolved.get(key)
            if source and ("R.string." in source["expression"] or source["expression"].startswith('"')):
                value = source["expression"]
            for parent, _ in path[n + 1:]:
                if value not in parent.values:
                    break
                value = parent.values[value]
            semantics[key] = value
            if source:
                bindings[key] = source
    return semantics, bindings


def read_label(index, raw, options, variant):
    if known := enum_label(index, raw):
        return known, "enum"
    for option in reversed(variant):
        source = next((o for o in options if option in o["values"]), None)
        if not source or source["kind"] == "toggle":
            continue
        if (raw in {"label", "text", "title", "option", "value", "it", "entry", "item"}
                or re.fullmatch(r"(?:\{\s*)?\w+\.(?:label|title|text|titleZh|displayName|name)(?:\s*})?", raw)):
            if resolved := enum_label(index, raw, option):
                return resolved, "option-enum"
            if option.startswith('"') and option.endswith('"'):
                return option, "option-literal"
    if not raw:
        return "", "no-visible-label-proven"
    if "R.string." in raw or "@string/" in raw:
        return raw, "resource"
    return raw, "literal" if raw.startswith('"') and raw.endswith('"') else "expression"
