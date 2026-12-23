package app.hermes.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import app.hermes.android.designsystem.LocalHermesSemanticColors

internal enum class SessionMenu { Models, Reasoning, Usage }

internal data class SessionChoiceControls(
    val state: SessionParameterState,
    val menu: SessionMenu?,
    val catalog: ModelCatalogSnapshot?,
    val summary: SessionContextSummary?,
    val busy: Boolean,
    val open: (SessionMenu) -> Unit,
    val dismiss: () -> Unit,
    val selectModel: (String, String) -> Unit,
    val selectEffort: (String) -> Unit,
    val toggleFast: (() -> Unit)? = null,
    val retry: (() -> Unit)? = null,
    val compacting: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val pending: DeferredChoice? = null,
    val checkChoice: (() -> Unit)? = null,
    val confirmation: SessionMutationOutcome.ConfirmationRequired? = null,
    val resetFirstTurn: (() -> Unit)? = null,
    val catalogWatch: ModelCatalogWatch? = null,
    val localLibrary: ModelLibrary? = null,
    val firstTurn: Boolean = false,
    val preferences: SessionModelPreferences? = null,
    val recheck: (() -> Unit)? = null,
) {
    val enabled: Boolean get() = !state.applying && !busy && !compacting && confirmation == null

    fun canShow(target: SessionMenu): Boolean =
        when (target) {
            SessionMenu.Models ->
                state.canSwitchModel &&
                    state.modelIssue == null ||
                    catalog != null &&
                    state.modelIssue in
                    setOf(ControlIssue.Offline, ControlIssue.Restricted, ControlIssue.Unknown, ControlIssue.Checking)
            SessionMenu.Reasoning ->
                state.canSwitchReasoning &&
                    state.reasoningIssue == null &&
                    state.supportedReasoningEfforts.isNotEmpty()
            SessionMenu.Usage -> summary != null
        }

    fun accepts(menu: SessionMenu): Boolean =
        enabled &&
            canShow(menu) &&
            (menu != SessionMenu.Models || state.canSwitchModel && state.modelIssue == null) &&
            (pending == null || pending.review != ChoiceReview.Waiting || pending.menu == menu)
}

internal enum class ChoiceStatusTone { Neutral, Active, Warning, Error }

internal data class ChoiceButtonStatus(
    val label: String,
    val description: String,
    val tone: ChoiceStatusTone = ChoiceStatusTone.Neutral,
)

internal data class ModelButtonPresentation(
    val label: String,
    val providerHint: String?,
    val description: String,
)

internal fun resolveModelButtonPresentation(
    state: SessionParameterState,
    catalog: ModelCatalogSnapshot?,
): ModelButtonPresentation {
    val rawModel = state.model.trim()
    val title = shortModelDisplayName(rawModel).ifBlank { "模型" }
    val label = if (state.serviceTier == "fast") "$title · 极速" else title
    val providerHint =
        if (rawModel.isNotBlank() && state.provider.isNotBlank() && catalog != null) {
            val routes =
                catalog.uniqueRoutes().filter {
                    it.authenticated || it.slug.equals(state.provider, ignoreCase = true)
                }
            val matches =
                routes.filter { route ->
                    rawModel in route.models || route.models.any { shortModelDisplayName(it) == title }
                }
            if (matches.size > 1) {
                val active = routes.singleOrNull { it.slug.equals(state.provider, ignoreCase = true) }
                active?.name?.ifBlank { active.slug } ?: state.provider.trim()
            } else {
                null
            }
        } else {
            null
        }
    val modelText = rawModel.ifBlank { "未知" }
    val description =
        buildString {
            append("选择模型，当前 ")
            if (!providerHint.isNullOrBlank()) {
                append(providerHint)
                append("，")
            }
            append(modelText)
            if (state.serviceTier == "fast") {
                append("，极速")
            }
        }
    return ModelButtonPresentation(label = label, providerHint = providerHint, description = description)
}

internal fun resolveEffortStatus(controls: SessionChoiceControls): ChoiceButtonStatus? {
    val pending = controls.pending?.takeIf { it.menu == SessionMenu.Reasoning }
    return when {
        controls.state.applying -> ChoiceButtonStatus("切换中", "正在切换", ChoiceStatusTone.Active)
        pending != null ->
            when (pending.review) {
                ChoiceReview.Waiting ->
                    ChoiceButtonStatus("待切 · ${reasoningEffortLabel(pending.effort)}", pending.hint, ChoiceStatusTone.Active)
                ChoiceReview.Unverified -> ChoiceButtonStatus("待核对", pending.hint, ChoiceStatusTone.Warning)
                ChoiceReview.Different -> ChoiceButtonStatus("未生效", pending.hint, ChoiceStatusTone.Error)
            }
        controls.compacting -> ChoiceButtonStatus("整理中", "正在整理上下文，暂不可切换", ChoiceStatusTone.Neutral)
        controls.busy -> ChoiceButtonStatus("执行中", "任务执行中，暂不可切换", ChoiceStatusTone.Active)
        else -> null
    }
}

internal fun resolveModelStatus(controls: SessionChoiceControls): ChoiceButtonStatus? {
    val pending = controls.pending?.takeIf { it.menu == SessionMenu.Models }
    return when {
        controls.state.applying -> ChoiceButtonStatus("切换中", "正在切换", ChoiceStatusTone.Active)
        pending != null ->
            when (pending.review) {
                ChoiceReview.Waiting -> ChoiceButtonStatus("待切换", pending.hint, ChoiceStatusTone.Active)
                ChoiceReview.Unverified -> ChoiceButtonStatus("待核对", pending.hint, ChoiceStatusTone.Warning)
                ChoiceReview.Different -> ChoiceButtonStatus("未生效", pending.hint, ChoiceStatusTone.Error)
            }
        controls.compacting -> ChoiceButtonStatus("整理中", "正在整理上下文，暂不可切换", ChoiceStatusTone.Neutral)
        controls.busy -> ChoiceButtonStatus("执行中", "任务执行中，暂不可切换", ChoiceStatusTone.Active)
        else -> null
    }
}

internal class AboveControlPosition(
    private val gap: Int,
    private val insetTop: Int,
    private val keyboardTop: Int = Int.MAX_VALUE,
    private val pinnedSearch: Boolean = false,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = anchorBounds.center.x - popupContentSize.width / 2
        val right = (windowSize.width - popupContentSize.width - gap).coerceAtLeast(gap)
        // Search is an input surface. IME animation, filtering and folding must resize the
        // results below it, never move the text field or the user's current touch target.
        val y =
            if (pinnedSearch) {
                insetTop + gap
            } else {
                minOf(anchorBounds.top, keyboardTop, windowSize.height) - gap - popupContentSize.height
            }
        return IntOffset(x.coerceIn(gap, right), y.coerceAtLeast(insetTop + gap))
    }
}

@Composable
private fun ChoiceAnchor(
    controls: SessionChoiceControls,
    target: SessionMenu,
    modifier: Modifier,
    button: @Composable () -> Unit,
    popup: @Composable (Dp) -> Unit,
) {
    val density = LocalDensity.current
    val gap = with(density) { 8.dp.roundToPx() }
    val status = WindowInsets.statusBars.getTop(density)
    var top by remember { mutableFloatStateOf(0f) }
    Box(
        modifier.onGloballyPositioned { top = it.boundsInWindow().top },
        contentAlignment = Alignment.CenterStart,
    ) {
        button()
        if (target != controls.menu || !controls.canShow(target) || controls.confirmation != null || top <= 0f) return@Box
        // A focusable search popup can open the IME while the anchor itself stays put.
        val window = LocalWindowInfo.current.containerSize
        val searchable = target == SessionMenu.Models
        val keyboardTop = window.height - WindowInsets.ime.getBottom(density)
        val height =
            with(density) {
                val room = (minOf(top.toInt(), keyboardTop) - status - 2 * gap).coerceAtLeast(1).toDp()
                if (searchable) room else room.coerceAtMost(464.dp)
            }
        val available = with(density) { (window.width - 4 * gap).coerceAtLeast(1).toDp() }
        val positionKeyboardTop = if (searchable) Int.MAX_VALUE else keyboardTop
        Popup(
            popupPositionProvider =
                remember(gap, status, positionKeyboardTop, searchable) {
                    AboveControlPosition(gap, status, positionKeyboardTop, pinnedSearch = searchable)
                },
            onDismissRequest = { if (!controls.state.applying) controls.dismiss() },
            properties = PopupProperties(focusable = true),
        ) {
            val frame =
                Modifier
                    .testTag("choice-popup")
                    .widthIn(max = available)
                    .then(if (searchable) Modifier.height(height) else Modifier.heightIn(max = height))
            if (target == SessionMenu.Reasoning) {
                Box(frame) { popup(available) }
            } else {
                val popupShape =
                    androidx.compose.foundation.shape
                        .RoundedCornerShape(20.dp)
                Box(
                    frame
                        .matteTonalSurface(
                            shape = popupShape,
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            elevation = 6.dp,
                        ).clip(popupShape),
                ) { popup(available) }
            }
        }
    }
}

@Composable
internal fun SessionChoiceBar(
    controls: SessionChoiceControls,
    modifier: Modifier = Modifier,
    keyboardOwnerCurrent: () -> Boolean = { true },
) {
    val state = controls.state
    val scheme = MaterialTheme.colorScheme
    var target by remember { mutableStateOf<Pair<String, String>?>(null) }
    var requestedLevel by remember { mutableStateOf<String?>(null) }
    var applying by remember { mutableStateOf(false) }
    // A refused choice stays unavailable in this menu. Opening it again retries with fresh state.
    var unavailableModels by remember(controls.menu) { mutableStateOf(emptySet<Pair<String, String>>()) }
    var unavailableLevels by remember(controls.menu) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(controls.menu, state, controls.error, controls.confirmation, target, requestedLevel) {
        when {
            controls.menu != null && !controls.canShow(controls.menu) -> controls.dismiss()
            controls.menu == null || !controls.error.isNullOrBlank() -> {
                if (controls.menu != null) {
                    target?.let { unavailableModels = unavailableModels + it }
                    requestedLevel?.let { unavailableLevels = unavailableLevels + it }
                }
                applying = false
                target = null
                requestedLevel = null
            }
            state.applying -> applying = true
            shouldAutoDismissModelSheet(target, applying, state, controls.confirmation, controls.error) ||
                requestedLevel != null &&
                (state.reasoningEffort == requestedLevel || applying) -> controls.dismiss()
        }
    }

    BoxWithConstraints(modifier) {
        val extra =
            when {
                !state.canSwitchModel && controls.resetFirstTurn != null -> 94.dp
                controls.recheck != null && (state.modelIssue?.canCheck == true || state.reasoningIssue?.canCheck == true) -> 50.dp
                else -> 0.dp
            }
        // A finite row keeps the weighted model anchor usable even when the
        // reasoning, usage and retry controls would otherwise consume its width.
        val level = reasoningEffortLabel(state.reasoningEffort)
        val effortLabel = "思考 · $level"
        val effortStatus = resolveEffortStatus(controls)
        val modelButton =
            remember(state.provider, state.model, state.serviceTier, controls.catalog) {
                resolveModelButtonPresentation(state, controls.catalog)
            }
        val modelStatus = resolveModelStatus(controls)
        val effortWidth =
            if (controls.canShow(SessionMenu.Reasoning)) {
                val measurer =
                    androidx.compose.ui.text
                        .rememberTextMeasurer()
                val density = LocalDensity.current
                val labelPixels =
                    measurer
                        .measure(
                            effortLabel,
                            MaterialTheme.typography.labelLarge,
                            softWrap = false,
                            maxLines = 1,
                        ).size.width
                val statusPixels =
                    effortStatus?.label?.let {
                        measurer
                            .measure(
                                it,
                                MaterialTheme.typography.labelSmall,
                                softWrap = false,
                                maxLines = 1,
                            ).size.width + with(density) { 10.dp.roundToPx() }
                    } ?: 0
                (with(density) { maxOf(labelPixels, statusPixels).toDp() } + 32.dp).coerceIn(80.dp, 216.dp)
            } else {
                80.dp
            }
        // Leave the full effort label visible next to the model at large font scales.
        // Keep a full model touch target, both outer insets and the gap before the selector.
        val modelSpace = (maxWidth - effortWidth).coerceIn(HandTarget + 8.dp, 102.dp)
        val required = modelSpace + effortWidth + extra + if (controls.summary != null) 50.dp else 0.dp
        Row(
            Modifier
                .horizontalScroll(rememberScrollState())
                .width(maxOf(maxWidth, required))
                .background(scheme.surfaceContainerLow.copy(.8f), CircleShape)
                .padding(horizontal = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            ChoiceAnchor(
                controls,
                SessionMenu.Models,
                Modifier.weight(1f),
                button = {
                    ChoiceButton(
                        tag = "session-model",
                        label = modelButton.label,
                        description = modelButton.description,
                        enabled = !state.applying && controls.canShow(SessionMenu.Models),
                        issue = state.modelIssue,
                        supporting = modelButton.providerHint,
                        status = modelStatus,
                        onClick = { controls.open(SessionMenu.Models) },
                    )
                },
            ) { width ->
                ModelList(controls, width.coerceAtMost(480.dp), unavailableModels, keyboardOwnerCurrent) { provider, model ->
                    if (state.model == model && state.provider.equals(provider, true) && controls.pending?.menu != SessionMenu.Models) {
                        controls.dismiss()
                    } else {
                        target = provider to model
                        applying = false
                        controls.selectModel(provider, model)
                    }
                }
            }
            if (controls.canShow(SessionMenu.Reasoning)) {
                ChoiceAnchor(
                    controls,
                    SessionMenu.Reasoning,
                    Modifier.widthIn(max = effortWidth),
                    button = {
                        ChoiceButton(
                            tag = "session-reasoning",
                            label = effortLabel,
                            description = "思考强度，$level",
                            enabled = !state.applying,
                            status = effortStatus,
                        ) {
                            controls.open(SessionMenu.Reasoning)
                        }
                    },
                ) {
                    val choices = state.supportedReasoningEfforts.let { if (PERSISTENT_EFFORT in it) it else it + PERSISTENT_EFFORT }
                    val pendingReasoning = controls.pending?.takeIf { it.menu == SessionMenu.Reasoning }
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        controls.error?.let {
                            Text(
                                it,
                                Modifier.widthIn(max = 200.dp).background(scheme.surface, MaterialTheme.shapes.medium).padding(8.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.error,
                            )
                        }
                        val statusNotice =
                            when {
                                pendingReasoning != null -> pendingReasoning.hint
                                state.applying -> "正在切换思考强度…"
                                controls.compacting -> "正在整理上下文，暂不可切换"
                                controls.busy -> "任务执行中，暂不可切换"
                                else -> null
                            }
                        statusNotice?.let { noticeText ->
                            Row(
                                Modifier
                                    .widthIn(max = 224.dp)
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(scheme.surface)
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                                    .testTag("reasoning-status-notice"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    noticeText,
                                    Modifier.weight(1f, fill = false),
                                    style = MaterialTheme.typography.labelMedium,
                                    color =
                                        when (pendingReasoning?.review) {
                                            ChoiceReview.Different -> scheme.error
                                            ChoiceReview.Unverified -> LocalHermesSemanticColors.current.warning
                                            else -> scheme.onSurfaceVariant
                                        },
                                )
                                val check = controls.checkChoice
                                if (check != null && pendingReasoning?.review == ChoiceReview.Unverified) {
                                    TextButton(
                                        onClick = check,
                                        modifier = Modifier.heightIn(min = HandTarget).testTag("reasoning-check-choice"),
                                    ) { Text("核对") }
                                }
                            }
                        }
                        for ((index, effort) in choices.withIndex()) {
                            val supported = effort in state.supportedReasoningEfforts
                            val isPendingEffort = pendingReasoning?.effort == effort
                            FloatingChoice(
                                text =
                                    when {
                                        !supported -> "持久 · 不支持"
                                        isPendingEffort && pendingReasoning.review == ChoiceReview.Waiting ->
                                            "${reasoningEffortLabel(effort)} · 待切换"
                                        isPendingEffort && pendingReasoning.review == ChoiceReview.Unverified ->
                                            "${reasoningEffortLabel(effort)} · 待核对"
                                        else -> reasoningEffortLabel(effort)
                                    },
                                checked = state.reasoningEffort == effort,
                                enabled = supported && controls.accepts(SessionMenu.Reasoning) && effort !in unavailableLevels,
                                order = choices.lastIndex - index,
                                modifier = Modifier.testTag("effort-$effort"),
                            ) {
                                if (effort == state.reasoningEffort && controls.pending?.menu != SessionMenu.Reasoning) {
                                    controls.dismiss()
                                } else {
                                    requestedLevel = effort
                                    applying = false
                                    controls.selectEffort(effort)
                                }
                            }
                        }
                    }
                }
            } else {
                Box(Modifier.widthIn(max = 80.dp)) {
                    ChoiceButton(
                        "session-reasoning",
                        "思考",
                        "思考强度",
                        false,
                        issue = state.reasoningIssue ?: ControlIssue.Model,
                    ) {}
                }
            }
            if (!state.canSwitchModel && controls.resetFirstTurn != null) {
                TextButton(
                    enabled = controls.enabled,
                    onClick = controls.resetFirstTurn,
                    modifier = Modifier.widthIn(max = 92.dp).testTag("first-model-reset").semantics { contentDescription = "恢复跟随 Bot" },
                ) { Text("跟随") }
            } else if (controls.recheck != null && (state.modelIssue?.canCheck == true || state.reasoningIssue?.canCheck == true)) {
                HermesIconButton(AppIconName.Refresh, "重新核对可用功能", controls.recheck, compact = true)
            }
            controls.summary?.let { summary ->
                ChoiceAnchor(
                    controls,
                    SessionMenu.Usage,
                    Modifier.size(48.dp),
                    button = {
                        UsageRing(summary) { controls.open(SessionMenu.Usage) }
                    },
                ) { width -> ContextBreakdown(summary, Modifier.width(width.coerceAtMost(304.dp))) }
            }
        }
    }
}

@Composable
private fun ChoiceButton(
    tag: String,
    label: String,
    description: String,
    enabled: Boolean,
    issue: ControlIssue? = null,
    supporting: String? = null,
    status: ChoiceButtonStatus? = null,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val ink = scheme.onSurfaceVariant
    val activeStatus = if (issue == null) status else null
    val statusColor =
        when (activeStatus?.tone) {
            ChoiceStatusTone.Active -> scheme.primary
            ChoiceStatusTone.Warning -> LocalHermesSemanticColors.current.warning
            ChoiceStatusTone.Error -> scheme.error
            ChoiceStatusTone.Neutral, null -> ink
        }
    val secondaryLine =
        listOfNotNull(
            supporting?.takeIf { it.isNotBlank() },
            issue?.label ?: activeStatus?.label,
        ).joinToString(" · ")
    val fullDescription =
        buildString {
            append(description)
            if (issue != null) {
                append("，")
                append(issue.reason)
            } else if (activeStatus != null && activeStatus.description.isNotBlank()) {
                append("，")
                append(activeStatus.description)
            }
        }
    Row(
        Modifier
            .testTag(tag)
            .then(if (tag == "session-model") Modifier.fillMaxWidth() else Modifier.widthIn(min = HandTarget))
            .semantics { contentDescription = fullDescription }
            .heightIn(min = HandTarget)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f, fill = false)) {
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                color = ink,
                maxLines = 1,
                overflow = if (tag == "session-model") TextOverflow.MiddleEllipsis else TextOverflow.Ellipsis,
            )
            if (secondaryLine.isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (activeStatus != null) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(statusColor),
                        )
                    }
                    Text(
                        secondaryLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (activeStatus != null) statusColor else ink,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                }
            }
        }
        if (issue == null) AppIcon(name = AppIconName.ChevronDown, size = 13.dp, tint = ink)
    }
}

@Composable
private fun ModelSearch(
    field: TextFieldState,
    keyboardOwnerCurrent: () -> Boolean,
    scopeLabel: String? = null,
) {
    val edits = remember(field) { KeyboardEditWitness(field) }
    val query = field.text
    val scheme = MaterialTheme.colorScheme
    val placeholder = if (scopeLabel.isNullOrBlank()) "搜索模型或服务商" else "在${scopeLabel}中搜索"
    val searchDescription = if (scopeLabel.isNullOrBlank()) "搜索模型或服务商" else "在${scopeLabel}中搜索模型或服务商"
    Row(
        Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerHigh, CircleShape)
            .heightIn(min = HandTarget)
            .padding(start = 14.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppIcon(AppIconName.Search, size = 20.dp, tint = scheme.onSurfaceVariant)
        BasicTextField(
            state = field,
            inputTransformation = edits,
            lineLimits = TextFieldLineLimits.SingleLine,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary),
            modifier =
                Modifier
                    .weight(1f)
                    .keepKeyboardOrder(edits, keyboardOwnerCurrent)
                    .testTag("model-search")
                    .semantics { contentDescription = searchDescription },
            decorator = { inner ->
                Box(Modifier.fillMaxWidth().heightIn(min = HandTarget), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(
                            placeholder,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
            },
        )
        if (query.isNotEmpty()) {
            IconButton(
                onClick = {
                    edits.invalidate()
                    field.clearText()
                },
                modifier = Modifier.size(HandTarget),
            ) {
                AppIcon(AppIconName.Close, size = 20.dp, tint = scheme.onSurfaceVariant, contentDescription = "清空搜索")
            }
        }
    }
}

private data class ToggleAnchor(
    val filtering: Boolean,
    val slug: String,
    val headerIndex: Int,
    val headerOffset: Int,
    val revealKey: String?,
    val minRevealPx: Int,
    val token: Int,
)

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ModelList(
    controls: SessionChoiceControls,
    width: Dp,
    unavailable: Set<Pair<String, String>>,
    keyboardOwnerCurrent: () -> Boolean,
    onSelect: (String, String) -> Unit,
) {
    val state = controls.state
    if (state.modelIssue !in setOf(ControlIssue.Offline, ControlIssue.Restricted)) {
        WatchOpenModelCatalog(controls.catalogWatch, controls.retry)
    }
    val search = remember { TextFieldState() }
    val term = search.text.toString().trim()
    val library = controls.catalogWatch?.library ?: controls.localLibrary
    val favorites = library?.favorites.orEmpty()
    val recent = controls.preferences?.recent.orEmpty()
    val labels = remember(controls.preferences, recent) { controls.preferences?.labels().orEmpty() }
    var recentOnly by remember(controls.preferences) { mutableStateOf(false) }
    val sort = library?.sort ?: ModelCatalogSort.DEFAULT
    var favoritesOnly by remember(library) { mutableStateOf(false) }
    var collapsed by remember(library) { mutableStateOf(emptySet<String>()) }
    var foldedMatches by remember(term, favoritesOnly, recentOnly) { mutableStateOf(emptySet<String>()) }
    val activeScopeLabel =
        when {
            favoritesOnly -> "收藏"
            recentOnly -> "最近"
            else -> null
        }
    val filtering = term.isNotEmpty() || favoritesOnly || recentOnly
    val folded = if (!filtering) collapsed else foldedMatches
    val providers =
        remember(controls.catalog, term, sort, favoritesOnly, favorites, recentOnly, recent) {
            val entries =
                sortAndFilterModelCatalog(
                    controls.catalog ?: ModelCatalogSnapshot(emptyList()),
                    term,
                    favorites = favorites,
                    sort = sort,
                    favoritesOnly = favoritesOnly,
                    authenticatedOnly = true,
                )
            val visible =
                if (recentOnly) {
                    entries.filter { it.favoriteKey in recent }.sortedBy { recent.indexOf(it.favoriteKey) }
                } else {
                    entries
                }
            visible.groupBy { it.providerSlug }.map { (slug, group) ->
                DesensitizedModelProvider(slug, group.first().providerName, group.map { it.modelId })
            }
        }
    val visibleModelCount = remember(providers) { providers.sumOf { it.models.size } }
    val allTermMatches =
        remember(controls.catalog, term, activeScopeLabel) {
            if (term.isNotEmpty() && activeScopeLabel != null) {
                sortAndFilterModelCatalog(
                    controls.catalog ?: ModelCatalogSnapshot(emptyList()),
                    term,
                    authenticatedOnly = true,
                ).size
            } else {
                0
            }
        }
    val scheme = MaterialTheme.colorScheme
    val browse = rememberLazyListState()
    val matches = rememberLazyListState()
    val list = if (!filtering) browse else matches
    val density = LocalDensity.current
    var browseEnd by remember { mutableStateOf(0.dp) }
    var matchEnd by remember(term, favoritesOnly, recentOnly) { mutableStateOf(0.dp) }
    var lastDisclosure by remember { mutableStateOf<String?>(null) }
    var restoreSection by remember { mutableStateOf<String?>(null) }
    var programmaticScroll by remember { mutableStateOf(false) }
    var anchorToken by remember { mutableIntStateOf(0) }
    var pendingAnchor by remember { mutableStateOf<ToggleAnchor?>(null) }

    // Keep the last disclosure until the user deliberately scrolls elsewhere.
    // The IME may have shrunk the list *before* the first query character arrives.
    LaunchedEffect(browse) {
        androidx.compose.runtime.snapshotFlow { browse.isScrollInProgress }.collect { scrolling ->
            if (scrolling && !programmaticScroll) lastDisclosure = null
        }
    }

    // Apply toggle scroll anchors after the updated items and bottom padding have recomposed,
    // so collapsing holds the header steady and expanding near the bottom always reveals its first model.
    LaunchedEffect(pendingAnchor) {
        val anchor = pendingAnchor ?: return@LaunchedEffect
        if (anchor.filtering != filtering) {
            pendingAnchor = null
            return@LaunchedEffect
        }
        val targetList = if (!anchor.filtering) browse else matches
        targetList.requestScrollToItem(anchor.headerIndex, -anchor.headerOffset)
        if (anchor.revealKey != null) {
            androidx.compose.runtime.withFrameNanos { }
            if (anchor.filtering == filtering) {
                val info = targetList.layoutInfo
                val header = info.visibleItemsInfo.firstOrNull { it.key == "provider/${anchor.slug}" }
                val firstModel = info.visibleItemsInfo.firstOrNull { it.key == anchor.revealKey }
                if (header != null && info.viewportSize.height > 0) {
                    val overflow =
                        if (firstModel != null) {
                            (firstModel.offset + firstModel.size) - info.viewportSize.height
                        } else {
                            (header.offset + header.size + anchor.minRevealPx) - info.viewportSize.height
                        }
                    if (overflow > 0 && header.offset > 0) {
                        val shifted = (header.offset - overflow).coerceAtLeast(0)
                        targetList.requestScrollToItem(header.index, -shifted)
                    }
                }
            }
        }
        pendingAnchor = null
    }

    // A short last section cannot absorb a collapse through normal scrolling. Leave only
    // the space needed to keep its header on the same line. Expanding near the bottom edge
    // shifts just enough to reveal the first model without moving headers that already have room.
    fun toggle(
        slug: String,
        hidden: Boolean,
    ) {
        val next = if (hidden) folded - slug else folded + slug
        val layout = list.layoutInfo
        val header = layout.visibleItemsInfo.firstOrNull { it.key == "provider/$slug" }
        val index = providers.indexOfFirst { it.slug == slug }
        val defaultPillPx = with(density) { (HandTarget + ModelRowGap * 2).roundToPx() }
        val modelRowPx =
            layout.visibleItemsInfo
                .firstOrNull { (it.key as? String)?.startsWith("model/") == true }
                ?.size
                ?.coerceAtLeast(defaultPillPx)
                ?: defaultPillPx
        val firstModel = if (hidden && index >= 0) providers[index].models.firstOrNull() else null
        val revealKey = firstModel?.let { "model/${slug.length}:$slug$it" }
        val maxExpandOffset =
            if (header != null) {
                (layout.viewportSize.height - header.size - modelRowPx).coerceAtLeast(0)
            } else {
                0
            }
        val needsExpandReveal = hidden && header != null && firstModel != null && header.offset > maxExpandOffset
        if (index >= 0 && header != null && (list.canScrollBackward || needsExpandReveal)) {
            val targetOffset =
                if (hidden) {
                    header.offset.coerceIn(0, maxExpandOffset)
                } else {
                    header.offset.coerceAtLeast(0)
                }
            val providersBelow = providers.lastIndex - index
            val itemsBelow = providers.drop(index).sumOf { if (it.slug in next) 0 else it.models.size }
            // A model has padding outside its 48dp touch area. Count each rounded pixel separately.
            val reserved =
                if (list.canScrollBackward) {
                    with(density) {
                        val tab = header.size.coerceAtLeast(HandTarget.roundToPx())
                        (layout.viewportSize.height - targetOffset - header.size - tab * providersBelow - modelRowPx * itemsBelow)
                            .coerceAtLeast(0)
                            .toDp()
                    }
                } else {
                    0.dp
                }
            if (!filtering) {
                browseEnd = reserved
            } else {
                matchEnd = reserved
            }
            anchorToken++
            pendingAnchor =
                ToggleAnchor(
                    filtering = filtering,
                    slug = slug,
                    headerIndex = header.index,
                    headerOffset = targetOffset,
                    revealKey = revealKey,
                    minRevealPx = modelRowPx,
                    token = anchorToken,
                )
        } else {
            if (!filtering) browseEnd = 0.dp else matchEnd = 0.dp
            pendingAnchor = null
        }
        if (!filtering) {
            lastDisclosure = slug
            collapsed = next
        } else {
            foldedMatches = next
        }
    }
    // Reopening anchors the current model once. Search and live catalog changes never reset browsing.
    var positioned by remember { mutableStateOf(false) }
    LaunchedEffect(term, favoritesOnly, recentOnly, sort) { if (filtering) matches.scrollToItem(0) }
    LaunchedEffect(providers, filtering) {
        if (filtering) {
            if (restoreSection == null) {
                val visible = browse.layoutInfo.visibleItemsInfo
                val selectedKey = "provider/${state.provider}"
                restoreSection = lastDisclosure ?: state.provider.takeIf { visible.any { it.key == selectedKey } }
            }
            return@LaunchedEffect
        }
        val restore = restoreSection
        if (restore != null && providers.isNotEmpty()) {
            // LazyListState retains its last layout while the other list is
            // mounted. Wait for the new viewport before testing visibility.
            androidx.compose.runtime.withFrameNanos { }
            restoreSection = null
            // The two lists have independent positions. When returning to the
            // full list a formerly visible bottom section can be behind the IME.
            // Preserve the original pixels if there is still room for one action.
            val info = browse.layoutInfo
            val current = info.visibleItemsInfo.firstOrNull { it.key == "provider/$restore" }
            val room = with(density) { (HandTarget + ModelRowGap * 2).roundToPx() }
            if (current == null ||
                current.offset < 0 ||
                current.offset + current.size + room > info.viewportSize.height
            ) {
                var index = 0
                for (provider in providers) {
                    if (provider.slug == restore) {
                        programmaticScroll = true
                        try {
                            browse.scrollToItem(index)
                        } finally {
                            programmaticScroll = false
                        }
                        break
                    }
                    index += 1 + if (provider.slug in collapsed) 0 else provider.models.size
                }
            }
        }
        if (!positioned && providers.isNotEmpty()) {
            positioned = true
            var index = 0
            for (provider in providers) {
                val selected = provider.models.indexOf(state.model)
                if (provider.slug.equals(state.provider, true) && selected >= 0) {
                    // Include the actual group header when the active model is near its
                    // start. Otherwise stickyHeader can intercept the row just above it.
                    programmaticScroll = true
                    try {
                        browse.scrollToItem(if (selected <= 1) index else index + selected)
                    } finally {
                        programmaticScroll = false
                    }
                    break
                }
                index += 1 + provider.models.size
            }
        }
    }
    Column(Modifier.width(width).padding(horizontal = 10.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { ModelSearch(search, keyboardOwnerCurrent, scopeLabel = activeScopeLabel) }
            controls.catalog?.let { PickerQuotaButton(it, controls.catalogWatch) }
        }
        val stale = state.modelIssue?.let { "上次读取的目录 · ${it.reason}" }
        (controls.error ?: stale ?: library?.notice)?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(it, Modifier.weight(1f).padding(6.dp), style = MaterialTheme.typography.labelMedium, color = scheme.error)
                val check = if (stale != null) controls.recheck else controls.retry
                if (check != null && !controls.loading && (stale != null || controls.error != null)) {
                    HermesIconButton(AppIconName.Refresh, "重新读取模型", check)
                }
            }
        }
        val pendingModel = controls.pending?.takeIf { it.menu == SessionMenu.Models }
        val executionNotice =
            when {
                controls.error != null || stale != null -> null
                pendingModel != null -> pendingModel.hint
                !controls.notice.isNullOrBlank() -> controls.notice
                controls.compacting -> "正在整理上下文，暂不可切换模型"
                controls.busy -> "任务执行中，结束后可切换模型"
                else -> null
            }
        executionNotice?.let { noticeText ->
            Row(
                Modifier.fillMaxWidth().testTag("model-execution-notice"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    noticeText,
                    Modifier.weight(1f).padding(horizontal = 6.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color =
                        when (pendingModel?.review) {
                            ChoiceReview.Different -> scheme.error
                            ChoiceReview.Unverified -> LocalHermesSemanticColors.current.warning
                            else -> scheme.onSurfaceVariant
                        },
                )
                val check = controls.checkChoice
                if (check != null && pendingModel?.review == ChoiceReview.Unverified) {
                    TextButton(
                        onClick = check,
                        modifier = Modifier.heightIn(min = HandTarget).testTag("model-check-choice"),
                    ) { Text("核对") }
                }
            }
        }
        androidx.compose.foundation.layout
            .Spacer(Modifier.height(5.dp))
        val hasToolbarControls =
            library != null ||
                recent.isNotEmpty() ||
                activeScopeLabel != null ||
                controls.resetFirstTurn != null ||
                (controls.toggleFast != null && state.canToggleFast) ||
                !controls.firstTurn
        if (term.isEmpty() && hasToolbarControls) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (library != null || favoritesOnly) {
                    HermesFilterChip(
                        label = "收藏",
                        selected = favoritesOnly,
                        count = favorites.size.takeIf { it > 0 },
                        onClick = {
                            favoritesOnly = !favoritesOnly
                            recentOnly = false
                        },
                    )
                }
                if (recent.isNotEmpty() || recentOnly) {
                    HermesFilterChip(
                        label = "最近",
                        selected = recentOnly,
                        onClick = {
                            recentOnly = !recentOnly
                            favoritesOnly = false
                        },
                    )
                }
                controls.resetFirstTurn?.let { reset ->
                    TextButton(enabled = controls.enabled, onClick = reset, modifier = Modifier.testTag("first-model-reset")) {
                        Text("恢复跟随 Bot")
                    }
                }
                if (controls.toggleFast != null && state.canToggleFast) {
                    HermesFilterChip(
                        label = "极速",
                        selected = state.serviceTier == "fast",
                        enabled = controls.enabled,
                        onClick = controls.toggleFast,
                    )
                }
                if (library != null) ModelSortMenu(sort, true, library::sortBy)
            }
            // The reason is static content. It must never be behind a horizontal chip scroll.
            if (!controls.firstTurn && (controls.toggleFast == null || !state.canToggleFast)) {
                val why = state.fastIssue ?: state.modelIssue ?: if (state.canToggleFast) ControlIssue.Busy else ControlIssue.Model
                Text(
                    text = "极速 · " + why.reason,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp).testTag("model-speed-status"),
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
        } else if (term.isNotEmpty() && activeScopeLabel != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .testTag("model-active-filter"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.testTag("model-scope-active")) {
                    HermesFilterChip(
                        label = "仅看$activeScopeLabel",
                        selected = true,
                        onClick = {
                            favoritesOnly = false
                            recentOnly = false
                        },
                    )
                }
                TextButton(
                    onClick = {
                        favoritesOnly = false
                        recentOnly = false
                    },
                    modifier =
                        Modifier
                            .heightIn(min = HandTarget)
                            .testTag("model-filter-clear")
                            .semantics {
                                contentDescription =
                                    if (allTermMatches > visibleModelCount) {
                                        "清除${activeScopeLabel}筛选，在全部模型中搜索，共 $allTermMatches 项"
                                    } else {
                                        "清除${activeScopeLabel}筛选，在全部模型中搜索"
                                    }
                            },
                ) {
                    Text(if (allTermMatches > visibleModelCount) "搜全部 ($allTermMatches)" else "搜全部")
                }
            }
        }
        if (providers.isEmpty() && controls.loading) {
            Box(Modifier.padding(14.dp)) { ResponseWaitingDots(LocalPalette.current, "读取模型") }
        } else if (providers.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().padding(14.dp).testTag("model-empty-state"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    when {
                        term.isNotEmpty() && activeScopeLabel != null && allTermMatches > 0 ->
                            "${activeScopeLabel}中没有匹配的模型，全部模型中有 $allTermMatches 项"
                        term.isNotEmpty() && activeScopeLabel != null ->
                            "${activeScopeLabel}和全部模型中都没有匹配的模型"
                        term.isNotEmpty() -> "没有匹配的模型"
                        favoritesOnly -> "暂无可用收藏。点模型旁的星标收藏。"
                        recentOnly -> "暂无可用最近模型。"
                        controls.catalog?.let { it.uniqueRoutes().size != it.providers.size } == true -> "服务商 ID 缺失或重复。请核对服务商配置。"
                        else -> "暂无可选模型"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
                if (activeScopeLabel != null) {
                    val searchAll = term.isNotEmpty() && allTermMatches > 0
                    TextButton(
                        onClick = {
                            favoritesOnly = false
                            recentOnly = false
                        },
                        modifier =
                            Modifier
                                .heightIn(min = HandTarget)
                                .testTag(if (searchAll) "model-empty-search-all" else "model-empty-clear-filter"),
                    ) {
                        Text(if (searchAll) "在全部模型中搜索（$allTermMatches）" else "清除筛选，查看全部")
                    }
                }
            }
        } else {
            LazyColumn(
                state = list,
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("model-list"),
                contentPadding = PaddingValues(bottom = if (!filtering) browseEnd else matchEnd),
            ) {
                for (provider in providers) {
                    val slug = provider.slug
                    val hidden = slug in folded
                    stickyHeader(key = "provider/$slug") {
                        val angle by androidx.compose.animation.core.animateFloatAsState(
                            targetValue = if (hidden) -90f else 0f,
                            animationSpec =
                                if (rememberReducedMotion()) {
                                    androidx.compose.animation.core
                                        .snap()
                                } else {
                                    androidx.compose.animation.core
                                        .tween(165)
                                },
                            label = "provider disclosure",
                        )
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(scheme.surface)
                                .clip(CircleShape)
                                .testTag("provider-$slug")
                                .semantics { stateDescription = if (hidden) "已折叠" else "已展开" }
                                .clickable(role = Role.Button, onClickLabel = if (hidden) "展开" else "折叠") {
                                    toggle(slug, hidden)
                                }.heightIn(min = HandTarget)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                provider.name.ifBlank { slug },
                                Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                                color = scheme.primary,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                provider.models.size.toString(),
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.onSurfaceVariant,
                            )
                            AppIcon(
                                AppIconName.ChevronDown,
                                Modifier.rotate(angle),
                                size = 17.dp,
                                tint = scheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (!hidden) {
                        items(provider.models, key = { "model/${slug.length}:$slug$it" }) { model ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                val routeKey = modelFavoriteKey(slug, model)
                                val providerTalkBack = provider.name.ifBlank { slug }
                                OptionPill(
                                    text = model,
                                    detail = labels[routeKey]?.takeUnless { controls.firstTurn },
                                    service = controls.catalogWatch?.signals.message(slug, model),
                                    checked = state.model == model && slug.equals(state.provider, true),
                                    wide = true,
                                    enabled = controls.accepts(SessionMenu.Models) && (slug to model) !in unavailable,
                                    modifier =
                                        Modifier
                                            .weight(1f)
                                            .testTag("model-$slug/$model")
                                            .semantics { contentDescription = "$providerTalkBack / $model" },
                                ) { onSelect(slug, model) }
                                if (library != null) {
                                    ModelStar(slug, model, routeKey in favorites, true) { library.toggle(routeKey) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val ModelRowGap = 2.dp

@Composable
private fun OptionPill(
    text: String,
    checked: Boolean,
    enabled: Boolean,
    modifier: Modifier,
    wide: Boolean = false,
    detail: String? = null,
    service: String? = null,
    select: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier
            .padding(vertical = ModelRowGap)
            .heightIn(min = HandTarget)
            .clip(if (service == null && detail == null) CircleShape else MaterialTheme.shapes.medium)
            .background(if (checked) scheme.primaryContainer else scheme.surfaceContainerHigh.copy(alpha = .45f))
            .semantics { selected = checked }
            .clickable(enabled = enabled, role = Role.RadioButton, onClick = select)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f, fill = wide)) {
            Text(
                text = text,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                color =
                    if (!enabled) {
                        scheme.onSurface.copy(alpha = .38f)
                    } else if (checked) {
                        scheme.onPrimaryContainer
                    } else {
                        scheme.onSurface
                    },
            )
            if (!detail.isNullOrBlank()) {
                Text("已记住 · $detail", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            }
            if (service != null) {
                Text(service, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            }
        }
        if (checked) AppIcon(AppIconName.Check, size = 18.dp, tint = scheme.primary)
    }
}

@Composable
private fun usageColor(summary: SessionContextSummary) =
    when {
        (summary.usageFraction ?: 0.0) >= 0.90 -> MaterialTheme.colorScheme.error
        (summary.usageFraction ?: 0.0) >= 0.75 -> LocalHermesSemanticColors.current.warning
        else -> MaterialTheme.colorScheme.primary
    }

@Composable
private fun UsageRing(
    summary: SessionContextSummary,
    open: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val ink = usageColor(summary)
    val fraction = summary.usageFraction
    val label = summary.usagePercent?.let { "上下文已用${if (summary.estimated) "约" else ""}$it%" } ?: "上下文用量未知"
    Box(
        Modifier
            .size(HandTarget)
            .testTag("session-context")
            .semantics { contentDescription = label }
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = open),
        contentAlignment = Alignment.Center,
    ) {
        if (fraction == null) {
            Text("—", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
        } else {
            Canvas(Modifier.size(18.dp)) {
                val stroke = Stroke(2.8.dp.toPx(), cap = StrokeCap.Round)
                drawCircle(scheme.outlineVariant, style = stroke)
                if (fraction > 0) drawArc(ink, -90f, 360f * fraction.toFloat(), false, style = stroke)
            }
        }
    }
}
