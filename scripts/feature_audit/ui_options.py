"""Expand finite choices, keep runtime-populated menus explicitly parameterised."""

from __future__ import annotations

import re

from ui_graph import IDENT, brief
from ui_source import norm


ITERATORS = {
    "forEach", "forEachIndexed", "items", "itemsIndexed", "map", "mapIndexed",
    "mapNotNull", "mapIndexedNotNull", "fastForEach", "repeat",
}
COLLECTIONS = {"listOf", "arrayOf", "mutableListOf", "setOf", "sequenceOf", "persistentListOf"}
# The callback is installed on a common renderer. Each data record is a
# separate entry, even where the entries dispatch via the same callback.
CATALOGS = {
    "settingItem": "palette-setting", "systemActionItem": "palette-action",
    "activeRunItem": "palette-run", "CommandPaletteItem": "palette-result",
    "ParityRouteCatalogEntry": "route", "ExternalShortcutBinding": "hardware-shortcut",
    "ConversationAction": "conversation", "DynamicShortcutSpec": "launcher",
    "UpstreamSlashCommandSpec": "upstream-command", "SlashCommandSpec": "command",
    "ProviderCatalogEntry": "provider", "HermesBannerAction": "banner",
    "SwipeAction": "swipe", "ProjectAction": "project", "WidgetShortcut": "widget-link",
    "DiscoveryCue": "discovery", "DiscoveryTourStep": "tour",
    "PausedCronOption": "schedule", "QuickTilePresentation": "quick-setting",
    "TerminalKeyCap": "terminal", "PictureOption": "picture",
    "LauncherShortcut": "launch", "ErrorRecoveryAction": "recovery",
    "WorkgroupMessageAction": "workgroup", "PickerQuotaPage": "model-quota",
    "setOnClickPendingIntent": "widget-binding", "addAction": "system-action",
    "setContentIntent": "notification", "setDeleteIntent": "notification-dismiss",
    "setFullScreenIntent": "notification-fullscreen", "setAction": "intent-action",
    "MessageReactionItem": "reaction", "Choice": "choice",
    "EmptyStateGuide": "empty-guide", "WhatsNewHighlight": "release-guide",
    "WhatsNewRelease": "release", "MenuItem": "menu-definition",
}
LOCALLY_DISPATCHED = {
    "HomePage", "HomeTab", "ParityChatOverlay", "ParityRoute", "HermesWorkspace",
    "ComposerAction", "ExternalShortcutAction", "QuickTileActionMode",
    "CommandPaletteSettingRoute", "CommandPaletteActiveRunAction", "CommandPaletteSystemAction",
    "CommandPaletteTarget", "ErrorRecoveryActionKind", "ToolAction", "GoalAction",
    "ConversationActionId", "TaskAction", "MobileOperationType", "MobileCapability",
    "MobileGrantDuration", "ServerLocalAction", "AppLaunchMode", "SessionBatchAction",
    "TerminalSpecialKey", "ProcessTextPreset", "ShellCommand", "ContextAction",
    "SettingsOrigin", "ReferenceTarget", "ShareChoice", "MenuPressSide",
    "SystemPermissionDestination", "SplitSecondaryPane", "SitePermissionKind",
    "SidebarSwipeStage", "SessionMenu", "MessageAction", "LocalServerAction",
    "PhoneAssistTarget", "NativeRecoveryAction", "ScheduledOperation",
    "OnboardingPermissionPreview", "OnboardingConnectionChoice", "StopGranularityTier",
}
_TOGGLE = {"Switch", "Checkbox", "FilledTonalToggleButton", "IconToggleButton", "toggleable"}
_SELECTION = {"options", "entries", "items", "choices", "labels", "values", "alternatives", "tabs"}


# Display, payload and state definitions are useful evidence, not additional
# independent controls. Their consumers remain part of the event table.
CONTEXT_DATA = {
    "widget-binding", "intent-action", "model-quota", "schedule", "reaction", "recovery",
    "release", "release-guide", "empty-guide", "tour", "discovery", "launch", "workgroup",
    "choice", "project", "picture", "menu-definition",
}


def property_target(index, src, key):
    """Resolve an unambiguous property in scope. No cross-owner name guessing."""
    scope, _, name = key.rpartition(".")
    if not IDENT.fullmatch(name):
        return None
    matches = []
    imports = index.imports[src.path]
    package = index.packages[src.path]
    for item in index.properties.get(name, []):
        owner = item.enclosing
        actual = index.packages[item.src.path]
        if owner and scope != owner.name:
            continue
        if not owner and scope:
            continue
        if package != actual and imports.get(scope or name) != f"{actual}.{scope or name}":
            continue
        matches.append(item)
    local = [item for item in matches if item.src.path == src.path]
    candidates = local or matches
    return candidates[0] if len(candidates) == 1 else None


def enum_variants(index, expression):
    enum = re.match(r"^([A-Za-z_]\w*)\.(?:entries|values\(\))(?:$|\s*\.)", expression)
    if enum and len({path for _, path, _ in index.enums.get(enum[1], [])}) == 1:
        return [f"{enum[1]}.{name}" for name, _, _ in index.enums[enum[1]]]
    if interval := re.fullmatch(r"(\d+)\s*(\.\.|until)\s*(\d+)", expression):
        lo, upper = int(interval[1]), int(interval[3]) + int(interval[2] == "..")
        if 0 < upper - lo < 100:
            return [str(i) for i in range(lo, upper)]
    return []


def variants(index, graph, start, end, before=None, seen=()):
    """Read source data, never infer option sets from a screen name."""
    expression = norm(graph.text(start, end))
    if not expression:
        return []
    values = enum_variants(index, expression)
    if values:
        return values
    nested = graph.within(start, end)
    if nested and nested[0].start == start and nested[0].name in COLLECTIONS:
        return [brief(graph.text(a, b)) for _, a, b in nested[0].params()]
    if IDENT.fullmatch(expression) and expression not in seen:
        earlier = before if before is not None else start
        prop = graph.variable(expression, earlier)
        if prop and prop[5] >= 0 and prop[6] <= earlier:
            return variants(index, graph, prop[5], prop[6], prop[1], seen + (expression,))
    if prop := property_target(index, graph.src, expression):
        name, args = index.lists.get(prop.id, ("", []))
        if name in COLLECTIONS:
            return [brief(prop.src.span(a, b)) for a, b in args]
    return []


def collect_options(index, graph, call):
    choices = []
    for kind, *details in call.guards:
        if kind == "when" and details[1]:
            values = details[1]
            if all(re.fullmatch(r"(\w+)\.\w+", v) for v in values):
                choices.append(dict(source=details[0], values=values, kind="branch"))
        if kind == "for":
            loop = next((row for row in reversed(graph.loops.values()) if row[1] <= call.start < row[2]
                         and brief(row[4]) == details[1] and row[3] == details[0]), None)
            options = variants(index, graph, *loop[5:7]) if loop else enum_variants(index, details[1])
            choices.append(dict(source=details[1], values=options, kind="loop", variable=details[0]))
    if call.name in _TOGGLE:
        choices.append(dict(source="checked", values=["true", "false"], kind="toggle"))
    for name, a, b in call.params():
        if name in _SELECTION:
            choices.append(dict(source=brief(graph.text(a, b)), values=variants(index, graph, a, b), kind="choice"))
    for ancestor in call.ancestors():
        if ancestor.name not in ITERATORS:
            continue
        if ancestor.name in {"items", "itemsIndexed", "repeat"}:
            field = next(ancestor.params(), None)
            if not field:
                continue
            _, a, b = field
        else:
            a, b = graph.receiver_ranges[ancestor.id]
        raw = graph.text(a, b)
        if not raw:
            continue
        choices.append(dict(source=brief(raw), values=variants(index, graph, a, b), kind="loop"))
    return choices


def catalog(call):
    if any(match.composable for match in call.matches):
        return None
    if call.name in CATALOGS:
        return CATALOGS[call.name]
    if call.name == "button" and call.src.path.endswith("/WorkspaceWidgetProvider.kt"):
        return "widget"
    if call.name == "add" and any(
        parent.name == "appendTextContextMenuComponents" for parent in call.ancestors()
    ):
        return "selection-menu"
    return None


def data_label(attrs):
    for key in ("label", "title", "displayName", "command", "shortLabel", "description",
                "action", "route", "text", "subtitle", "name", "key", "id", "reason", "issue", "#0"):
        value = attrs.get(key, "")
        if value and value != "null":
            return value
    return ""


def data_target(attrs):
    for key in ("action", "target", "route", "onClick", "command", "token", "kind",
                "id", "onSelect", "mode", "#2", "#1", "trailing", "#0"):
        if attrs.get(key):
            return attrs[key]
    return ""


def platform_fields(call, graph, category, raw):
    """Recover Android Notification.Action.Builder(icon, title, intent)."""
    fields = dict(raw)
    if category == "system-action":
        if "#2" in fields:
            fields.update(label=fields["#1"], target=fields["#2"])
        for nested in graph.within(call.start, call.end):
            if nested.name not in {"Builder", "AccessibilityAction"}:
                continue
            args = [brief(graph.text(a, b)) for _, a, b in nested.params()]
            if nested.name == "Builder" and len(args) == 3:
                fields.update(label=args[1], target=args[2])
            elif nested.name == "AccessibilityAction" and len(args) == 2:
                fields.update(label=args[1], target=args[0])
    if category == "notification":
        a, b = graph.receiver_ranges[call.id]
        for sibling in graph.within(a, b):
            if sibling.name in {"setContentTitle", "setContentText"}:
                arg = next(sibling.params(), None)
                if arg:
                    key = "title" if sibling.name == "setContentTitle" else "subtitle"
                    fields[key] = brief(graph.text(arg[1], arg[2]))
    return fields
