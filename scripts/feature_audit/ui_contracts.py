"""Kotlin UI event contracts, lexical callback references and displayed content."""

from __future__ import annotations

import re

from ui_graph import brief
from ui_source import norm


# Primitive event contracts. Higher-order application components are followed
# through their real call arguments, including positional and trailing lambdas.
CLICK = set("""
Button IconButton TextButton ElevatedButton OutlinedButton FilledTonalButton
FilledIconButton OutlinedIconButton FilledTonalIconButton FilterChip SuggestionChip
AssistChip InputChip RadioButton Tab LeadingIconTab FloatingActionButton
ExtendedFloatingActionButton DropdownMenuItem SegmentedButton SegmentedListItem
NavigationBarItem NavigationRailItem NavigationDrawerItem Card
""".split())
TOGGLE = {"Checkbox", "Switch", "FilledTonalToggleButton", "IconToggleButton", "TriStateCheckbox"}
FIELDS = {"BasicTextField", "TextField", "OutlinedTextField", "OutlinedSecureTextField", "SecureTextField"}
POINTER = {"pointerInput", "awaitEachGesture", "drag", "horizontalDrag", "verticalDrag", "detectTransformGestures",
           "rememberTransformableState", "rememberScrollableState", "draggableHandle", "DragGestureDetector",
           "detectVerticalDragGestures", "detectHorizontalDragGestures", "detectTapGestures", "detectDragGestures",
           "detectDragGesturesAfterLongPress", "onPointerEvent", "pointerInteropFilter"}
CUSTOM = {"setOnClickListener", "setOnLongClickListener", "setOnTouchListener", "onKeyEvent",
          "onPreviewKeyEvent", "onFocusChanged", "onFocusEvent", "onRotaryScrollEvent",
          "rememberLauncherForActivityResult", "registerForActivityResult", "appendTextContextMenuComponents",
          "LinkInteractionListener", "setOnEditorActionListener"}
DIALOG = {"AlertDialog", "Dialog", "BasicAlertDialog", "DropdownMenu", "ModalBottomSheet", "Popup"}
BEHAVIORS = {"HorizontalPager", "VerticalPager", "ModalNavigationDrawer", "ModalDrawerSheet",
             "SelectionContainer", "DisableSelection", "verticalScroll", "horizontalScroll", "nestedScroll",
             "LazyColumn", "LazyRow", "LazyVerticalGrid", "AndroidView", "WebView", "TextFieldState",
             "rememberTextFieldState", "rememberPagerState", "rememberDrawerState", "rememberModalBottomSheetState",
             "DialogProperties", "ModalBottomSheetProperties", "awaitPointerEvent", "awaitPointerEventScope",
             "awaitTouchSlopOrCancellation", "awaitHorizontalTouchSlopOrCancellation", "LinkAnnotation", "Url",
             "SliderState", "KeyboardOptions", "focusProperties", "semantics", "clearAndSetSemantics"}
EFFECTS = {"LaunchedEffect", "DisposableEffect", "SideEffect", "LifecycleEventObserver", "repeatOnLifecycle",
           "rememberCoroutineScope", "produceState", "snapshotFlow", "addOnNewIntentListener",
           "registerReceiver", "registerDefaultNetworkCallback", "setContent", "onEach", "collectLatest",
           "setRecognitionListener", "setOnAudioFocusChangeListener", "setOnUtteranceProgressListener",
           "setOnErrorListener", "OnSharedPreferenceChangeListener", "setOnPreparedListener",
           "setOnCompletionListener", "setOnSeekCompleteListener", "OnRoutingChangedListener",
           "registerAccessibilityButtonCallback", "TouchExplorationStateChangeListener"}
OVERRIDE = re.compile(r"^(?:on[A-Z].*|doWork|startWork|handleIntent|provideGlance|performAction|run|accept|invoke|openFile|query|insert|update|delete|deliverResult|dispatchKeyEvent|dispatchTouchEvent)$")
LABELS = ("contentDescription", "onClickLabel", "onLongClickLabel", "label", "title", "text",
          "description", "accessibilityLabel", "tooltip", "subtitle", "hint", "placeholder", "titleZh", "actionLabel", "primaryActionLabel", "rowLabel")
COPY = {*LABELS, "supporting", "supportingText", "helperText", "heading", "message", "error",
        "errorText", "stateDescription", "paneTitle", "testTag", "disabledReason", "emptyMessage",
        "accessibilityDescription", "summary", "previewContentDescription", "body", "primaryLabel",
        "skipLabel", "dismissLabel", "fallback", "reason", "issue", "secondaryActionLabel", "headline", "titleZh", "titleEn", "englishTitle", "shortLabel", "longLabel"}
META = COPY | {"selected", "enabled", "visible", "readOnly", "checked", "active", "expanded",
               "destructive", "isError", "role", "isSelected", "disabled", "available", "loading"}
DISPLAY = {"Text": "#0", "BasicText": "#0", "Icon": "#1", "Image": "#1", "makeText": "#1",
           "showSnackbar": "#0", "testTag": "#0", "setTextViewText": "#1",
           "setContentDescription": "#1", "setContentTitle": "#0", "setContentText": "#0",
           "showToast": "#0", "getString": "#0", "stringResource": "#0",
           "CustomAccessibilityAction": "#0", "Snackbar": "#0"}
EVENT_NAME = re.compile(r"^on[A-Z]\w+$")
SURFACE = re.compile(r"(?:Screen|Route|Sheet|Panel|Dialog|Fragment|Activity|Drawer|Page|Sidebar|Overlay|Workspace|Scaffold|View|Pane|Settings|Wizard|Composer|Menu|Host)$")
NO_ACTION = {"", "null", "{}", "{ }", "{ Unit }", "{Unit}", "{ false }", "{ true }"}
CALLBACK_BODY = re.compile(r"\{(?:\s*[^{};]*\s+->)?\s*(?:Unit|false|true)?\s*}")
LABEL_PARAM = re.compile(r"^(?:this\.)?(?:label|text|title|description|item|model|entry|option|action|name|contentDescription|hint|caption|summary)\b")


def event_slots(call, graph, imports):
    """Yield (event, actual start, actual end); return explicit nulls as evidence."""
    name = imports.get(call.name, call.name).rsplit(".", 1)[-1]
    slots = {key: (a, b) for key, a, b in call.params()}
    found = {}

    def include(event, *aliases):
        for label in (event, *aliases):
            if label in slots:
                found[event] = slots[label]
                return

    if name in CLICK or name == "Surface":
        include("onClick", "#0" if name in {"Button", "TextButton", "IconButton", "OutlinedButton",
                                            "FilledTonalButton", "FilledIconButton"} else "")
    elif name in {"clickable", "combinedClickable", "selectable", "triStateToggleable"}:
        include("onClick", "trailing")
        include("onDoubleClick")
        include("onLongClick")
    elif name in TOGGLE:
        include("onCheckedChange", "#1", "trailing")
    elif name == "toggleable":
        include("onValueChange", "trailing")
    elif name in FIELDS:
        include("onValueChange", "#1")
        include("onKeyboardAction")
        if "onValueChange" not in found:
            include("inputState", "state", "#0", "value")
    elif name in {"Slider", "RangeSlider", "SliderState"}:
        include("onValueChange", "#1")
        include("onValueChangeFinished")
        if not found and name != "SliderState":
            include("inputState", "state", "#0")
    elif name in DIALOG:
        include("onDismissRequest", "#1" if name == "DropdownMenu" else "#0" if name != "Popup" else "")
    elif name in {"TimePickerDialog", "DatePickerDialog"}:
        options = [r for r in call.params() if graph.text(r[1], r[2]).strip().startswith("{")]
        if options:
            found["onPick"] = options[0][1:]
    elif name in {"BackHandler", "PredictiveBackHandler"}:
        include("onBack", "trailing")
    elif name in {"PullToRefreshBox", "pullToRefresh"}:
        include("onRefresh", "#1")
    elif name in {"KeyboardActions", "KeyboardActionHandler"}:
        for key in slots:
            if EVENT_NAME.fullmatch(key):
                include(key)
        include("keyboard", "trailing")
    elif name in POINTER | CUSTOM:
        for key in slots:
            if EVENT_NAME.fullmatch(key):
                include(key)
        include({"detectTapGestures": "onTap", "detectDragGestures": "onDrag",
                 "rememberLauncherForActivityResult": "onResult",
                 "registerForActivityResult": "onResult"}.get(name, name), "trailing", "block", "listener")
    elif name in {"CustomAccessibilityAction", "AccessibilityAction"}:
        include("accessibility", "action", "trailing", "#1")
    elif name in {"onClick", "onLongClick", "onClickLabel", "dismiss", "expand", "collapse", "scrollBy",
                  "scrollToIndex", "setProgress", "requestFocus", "setText", "copyText", "pasteText"}:
        if "semantics" in imports.get(call.name, "") or any(
            p.name in {"semantics", "clearAndSetSemantics"} for p in call.ancestors()
        ):
            include(name, "action", "trailing")
    elif not call.matches:
        for key in ("onClick", "onValueChange", "onCheckedChange", "onDismissRequest",
                    "onLongClick", "onDoubleClick", "onTap"):
            include(key)
    return [(name, a, b) for name, (a, b) in found.items()]


def expression(graph, a, b):
    raw = graph.text(a, b)
    if raw.startswith("{"):
        for nested in graph.within(a, b):
            if nested.name in {"Text", "BasicText"}:
                text = next((graph.text(left, right) for name, left, right in nested.params() if name in {"text", "#0"}), None)
                if text is not None:
                    return brief(text)
    return brief(raw)


def copy_fields(call, graph):
    values = {}
    for key, a, b in call.params():
        if key in META:
            values[key] = expression(graph, a, b)
        if DISPLAY.get(call.name) == key:
            field = ("contentDescription" if call.name in {"Icon", "Image", "setContentDescription"}
                     else "testTag" if call.name == "testTag" else "display")
            values[field] = expression(graph, a, b)
    return values


def visible(call, graph, attrs):
    """Collect only the current element's readable mode and direct slot labels."""
    values = dict(attrs)
    children = graph.within(call.start, call.end)
    for nested in children:
        if nested is call:
            continue
        if any(p is not call and p.start >= call.start and p.name in CLICK | FIELDS | TOGGLE | DIALOG
               for p in nested.ancestors()):
            continue
        if nested.name in {"Text", "BasicText", "Icon", "Image", "AppIcon", "HermesIconGlyph", "testTag"}:
            for key, value in copy_fields(nested, graph).items():
                if key not in {"text", "display", "contentDescription", "testTag"}:
                    continue
                if value not in {"", "null"}:
                    values.setdefault(key, value)
        if nested.name in {"semantics", "clearAndSetSemantics"}:
            for _, _, _, key, _, a, b in graph.mutations(nested.start, nested.end):
                key = key.split(".")[-1]
                if key in META:
                    values.setdefault(key, brief(graph.text(a, b)))
    return values


def handler(graph, call, key, a, b):
    raw = graph.text(a, b)
    calls = graph.within(a, b)
    writes = graph.mutations(a, b)
    changes = [brief(row[3] + " " + row[4] + " " + graph.text(row[5], row[6])) for row in writes]
    params, argument_refs = [], []
    if call.owner:
        for _, start, end, name in graph.callback_refs(a, b):
            # "item.onClick" typically invokes a field on the item. A bare
            # "onClick?.let { ... }" is an actual reference to the parameter.
            prefix = graph.src.text[max(0, start - 6):start]
            if prefix.endswith(".") and not prefix.endswith("this."):
                continue
            source = call.owner.callback(name)
            if source and "@Composable" not in source.params[name][1]:
                ref = (source.id, name)
                if raw.strip() != name and any(
                    left == start and right == end for child in calls for _, left, right in child.params()
                ):
                    argument_refs.append(ref)
                else:
                    params.append(ref)
    slot_refs = list(dict.fromkeys(params + argument_refs))
    argument_refs = [r for r in dedup(argument_refs) if r not in params]
    alias = None
    if not calls and not writes and not slot_refs:
        prop = graph.variable(raw.strip(), a)
        if prop and prop[5] >= 0:
            alias = dict(file=graph.src.path, line=graph.src.at(prop[1]), name=raw.strip(),
                         value=brief(graph.text(*prop[5:7])),
                         calls=[child.id for child in graph.within(*prop[5:7])])
    stripped = norm(raw)
    state = ("null" if stripped == "null" else
             "empty" if stripped in NO_ACTION or CALLBACK_BODY.fullmatch(stripped) else
             "callback" if slot_refs else
             "operation" if calls else "state" if changes else "expression")
    targets = [child.display for child in calls]
    return dict(event=key, line=graph.src.at(a), end=graph.src.at(b - 1), summary=brief(raw),
                startOffset=a, endOffset=b,
                state=state, slots=slot_refs, arguments=argument_refs, alias=alias,
                calls=[child.id for child in calls], targets=targets, writes=changes)


def typed_slots(call):
    for key, a, b in call.params():
        if a < 0:
            continue
        typed = next((m.params[key][1] for m in call.matches if key in m.params), "")
        if "@Composable" in typed:
            continue
        if "->" in typed or "Function" in typed or (not typed and (
            EVENT_NAME.fullmatch(key) and key not in META and not key.endswith("Label")
            and not call.name.endswith("ColorScheme")
        )):
            yield key, a, b


def owner_meta(call):
    return dict(file=call.src.path, line=call.line, end=call.src.at(call.end - 1),
                owner=call.signature, declaration=call.owner.id if call.owner else None,
                control=call.name, call=call.id)


def parent_ui(call):
    return next((p.id for p in call.ancestors() if any(m.composable for m in p.matches) or
                 p.name in DIALOG | {"Row", "Column", "Box", "Scaffold", "LazyColumn", "item", "items", "itemsIndexed"}), None)


def is_surface(call):
    return any(m.composable or m.receiver == "Modifier" for m in call.matches)


def label_of(values):
    return next((values[k] for k in (*LABELS, "display", "testTag", "stateDescription", "paneTitle")
                 if values.get(k) not in (None, "", "null", '""')), "")


def dedup(items):
    return list(dict.fromkeys(items))
