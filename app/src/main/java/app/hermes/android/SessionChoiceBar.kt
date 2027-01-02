package app.hermes.android

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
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
import app.hermes.android.designsystem.HermesMotionTokens
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesShimmerPill
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.tabular

internal enum class ChoiceBarStyle {
    InlineMatte,
    FooterTextOnly,
}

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
    val hydrating: Boolean = false,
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
    emptyModelLabel: String = "",
): ModelButtonPresentation {
    val rawModel = state.model.trim()
    val title = shortModelDisplayName(rawModel).ifBlank { emptyModelLabel }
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

internal fun resolveEffortStatus(
    controls: SessionChoiceControls,
    effortLabel: (String?) -> String,
): ChoiceButtonStatus? {
    val pending = controls.pending?.takeIf { it.menu == SessionMenu.Reasoning }
    return when {
        controls.state.applying -> ChoiceButtonStatus("切换中", "正在切换", ChoiceStatusTone.Active)
        pending != null ->
            when (pending.review) {
                ChoiceReview.Waiting ->
                    ChoiceButtonStatus(
                        "待切 · ${effortLabel(pending.effort)}",
                        pending.hint(effortLabel),
                        ChoiceStatusTone.Active,
                    )
                ChoiceReview.Unverified ->
                    ChoiceButtonStatus("未确认", pending.hint(effortLabel), ChoiceStatusTone.Warning)
                ChoiceReview.Different ->
                    ChoiceButtonStatus("未生效", pending.hint(effortLabel), ChoiceStatusTone.Error)
            }
        controls.compacting -> ChoiceButtonStatus("整理中", "正在整理上下文，暂不可切换", ChoiceStatusTone.Neutral)
        else -> null
    }
}

internal fun resolveModelStatus(controls: SessionChoiceControls): ChoiceButtonStatus? {
    val pending = controls.pending?.takeIf { it.menu == SessionMenu.Models }
    return when {
        controls.state.applying -> ChoiceButtonStatus("切换中", "正在切换", ChoiceStatusTone.Active)
        pending != null ->
            when (pending.review) {
                ChoiceReview.Waiting -> ChoiceButtonStatus("待切换", pending.hint { it }, ChoiceStatusTone.Active)
                ChoiceReview.Unverified -> ChoiceButtonStatus("未确认", pending.hint { it }, ChoiceStatusTone.Warning)
                ChoiceReview.Different -> ChoiceButtonStatus("未生效", pending.hint { it }, ChoiceStatusTone.Error)
            }
        controls.compacting -> ChoiceButtonStatus("整理中", "正在整理上下文，暂不可切换", ChoiceStatusTone.Neutral)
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
            val popupShape = RoundedCornerShape(20.dp)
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

@Composable
internal fun SessionChoiceBar(
    controls: SessionChoiceControls,
    modifier: Modifier = Modifier,
    keyboardOwnerCurrent: () -> Boolean = { true },
    style: ChoiceBarStyle = ChoiceBarStyle.InlineMatte,
) {
    val state = controls.state
    val scheme = MaterialTheme.colorScheme
    val borderless = style == ChoiceBarStyle.FooterTextOnly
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
        val density = LocalDensity.current
        val cramped = maxWidth < 210.dp || density.fontScale >= 1.4f
        val labelStyle = MaterialTheme.typography.labelMedium
        val chromePadding =
            when {
                borderless -> 28.dp
                cramped -> 32.dp
                else -> 36.dp
            }
        val measurer = rememberTextMeasurer()
        val locale = LocalHermesLocale.current
        val baseContext = LocalContext.current
        val configuration = LocalConfiguration.current
        val resources = remember(baseContext, locale, configuration) { baseContext.forHermesLocale(locale).resources }
        val rawEffort = state.reasoningEffort?.trim().orEmpty()
        val level =
            if (rawEffort.isEmpty()) {
                resources.getString(R.string.approval_choice_effort_default)
            } else {
                reasoningEffortLabel(rawEffort, resources, locale)
            }
        val effortLabel = resources.getString(R.string.approval_choice_thinking_label, level)
        val effortStatus = resolveEffortStatus(controls) { reasoningEffortLabel(it, resources, locale) }
        val emptyModelLabel = resources.getString(R.string.parity_tools_no_model)
        val modelButton =
            remember(state.provider, state.model, state.serviceTier, controls.catalog, emptyModelLabel) {
                resolveModelButtonPresentation(state, controls.catalog, emptyModelLabel)
            }
        val modelStatus = resolveModelStatus(controls)
        val effortWidth =
            if (controls.canShow(SessionMenu.Reasoning)) {
                val labelPixels =
                    measurer
                        .measure(
                            effortLabel,
                            labelStyle,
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
                (with(density) { maxOf(labelPixels, statusPixels).toDp() } + chromePadding).coerceAtLeast(HandTarget)
            } else {
                HandTarget
            }
        val modelWidth =
            if (cramped && (controls.canShow(SessionMenu.Models) || state.model.isNotBlank())) {
                val labelPixels =
                    measurer
                        .measure(
                            modelButton.label,
                            labelStyle,
                            softWrap = false,
                            maxLines = 1,
                        ).size.width
                val natural = with(density) { labelPixels.toDp() } + chromePadding
                val upper =
                    (maxWidth - effortWidth - 14.dp)
                        .coerceIn(HandTarget + 8.dp, if (maxWidth < 210.dp) 104.dp else 196.dp)
                natural.coerceIn(HandTarget + 8.dp, upper)
            } else {
                84.dp
            }
        val showModelShimmer =
            state.model.isBlank() &&
                controls.catalog == null &&
                state.modelIssue !in
                setOf(
                    ControlIssue.Offline,
                    ControlIssue.Restricted,
                    ControlIssue.Unknown,
                    ControlIssue.Denied,
                    ControlIssue.Unsupported,
                    ControlIssue.Missing,
                    ControlIssue.NewSession,
                    ControlIssue.Busy,
                ) &&
                (
                    controls.hydrating ||
                        state.modelIssue == ControlIssue.Checking
                )
        val showReasoningShimmer =
            showModelShimmer &&
                state.supportedReasoningEfforts.isEmpty() &&
                state.reasoningIssue !in
                setOf(
                    ControlIssue.Offline,
                    ControlIssue.Restricted,
                    ControlIssue.Denied,
                    ControlIssue.Unsupported,
                    ControlIssue.Model,
                    ControlIssue.Missing,
                )
        val showReasoningPill =
            controls.canShow(SessionMenu.Reasoning) ||
                (
                    state.reasoningIssue != null &&
                        state.reasoningIssue != ControlIssue.Model &&
                        state.reasoningIssue != ControlIssue.Unsupported &&
                        state.reasoningIssue != ControlIssue.Checking &&
                        state.reasoningIssue != ControlIssue.Unknown
                )

        @Composable
        fun ModelAnchorSlot(slotModifier: Modifier) {
            if (showModelShimmer) {
                Box(
                    modifier =
                        slotModifier
                            .heightIn(min = if (borderless) 38.dp else HandTarget)
                            .testTag("session-model-shimmer"),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    HermesShimmerPill(
                        width = if (cramped) 88.dp else 108.dp,
                        height = if (borderless) 28.dp else 32.dp,
                    )
                }
                return
            }
            ChoiceAnchor(
                controls,
                SessionMenu.Models,
                slotModifier,
                button = {
                    ChoiceButton(
                        tag = "session-model",
                        label = modelButton.label,
                        description = modelButton.description,
                        enabled = !state.applying && controls.canShow(SessionMenu.Models),
                        issue = state.modelIssue,
                        supporting = modelButton.providerHint,
                        status = modelStatus,
                        compact = cramped,
                        borderless = borderless,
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
        }

        @Composable
        fun ReasoningAndAuxSlots() {
            if (controls.canShow(SessionMenu.Reasoning)) {
                ChoiceAnchor(
                    controls,
                    SessionMenu.Reasoning,
                    Modifier.widthIn(min = HandTarget, max = effortWidth),
                    button = {
                        ChoiceButton(
                            tag = "session-reasoning",
                            label = effortLabel,
                            description = "思考强度，$level",
                            enabled = !state.applying,
                            status = effortStatus,
                            compact = cramped,
                            borderless = borderless,
                        ) {
                            controls.open(SessionMenu.Reasoning)
                        }
                    },
                ) {
                    val choices = state.supportedReasoningEfforts
                    val pendingReasoning = controls.pending?.takeIf { it.menu == SessionMenu.Reasoning }
                    Column(
                        Modifier
                            .widthIn(min = 148.dp, max = 240.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        horizontalAlignment = Alignment.Start,
                    ) {
                        controls.error?.let {
                            Text(
                                it,
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(scheme.surfaceContainerLow)
                                    .padding(8.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.error,
                            )
                        }
                        val statusNotice =
                            when {
                                pendingReasoning != null ->
                                    pendingReasoning.hint { reasoningEffortLabel(it, resources, locale) }
                                state.applying -> "正在切换思考强度…"
                                controls.compacting -> "正在整理上下文，暂不可切换"
                                controls.busy -> "任务执行中，暂不可切换"
                                else -> null
                            }
                        statusNotice?.let { noticeText ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(scheme.surfaceContainerLow)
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
                                    ) { Text("刷新") }
                                }
                            }
                        }
                        for ((index, effort) in choices.withIndex()) {
                            val isPendingEffort = pendingReasoning?.effort == effort
                            FloatingChoice(
                                text =
                                    when {
                                        isPendingEffort && pendingReasoning.review == ChoiceReview.Waiting ->
                                            "${reasoningEffortLabel(effort)} · 待切换"
                                        isPendingEffort && pendingReasoning.review == ChoiceReview.Unverified ->
                                            "${reasoningEffortLabel(effort)} · 未确认"
                                        else -> reasoningEffortLabel(effort)
                                    },
                                checked = state.reasoningEffort == effort,
                                enabled = controls.accepts(SessionMenu.Reasoning) && effort !in unavailableLevels,
                                order = choices.lastIndex - index,
                                flat = true,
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
            } else if (showReasoningShimmer) {
                Box(
                    modifier = Modifier.heightIn(min = if (borderless) 38.dp else HandTarget),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    HermesShimmerPill(
                        width = if (cramped) 68.dp else 86.dp,
                        height = if (borderless) 28.dp else 32.dp,
                    )
                }
            } else if (showReasoningPill) {
                Box(Modifier.widthIn(min = HandTarget, max = 128.dp)) {
                    ChoiceButton(
                        tag = "session-reasoning",
                        label = resources.getString(R.string.chat_misc_reasoning_title),
                        description = resources.getString(R.string.chat_misc_reasoning_effort_description),
                        enabled = false,
                        issue = state.reasoningIssue,
                        borderless = borderless,
                    ) {}
                }
            }
            if (!state.canSwitchModel && controls.resetFirstTurn != null) {
                TextButton(
                    enabled = controls.enabled,
                    onClick = controls.resetFirstTurn,
                    modifier = Modifier.widthIn(max = 92.dp).testTag("first-model-reset").semantics { contentDescription = "恢复跟随 Bot" },
                ) { Text("跟随") }
            }
            if (controls.recheck != null &&
                (
                    state.modelIssue?.canCheck == true ||
                        state.reasoningIssue?.canCheck == true
                )
            ) {
                HermesIconButton(AppIconName.Refresh, "刷新", controls.recheck, compact = true)
            }
        }

        @Composable
        fun UsageAnchorSlot() {
            controls.summary?.let { summary ->
                ChoiceAnchor(
                    controls,
                    SessionMenu.Usage,
                    if (borderless) Modifier.heightIn(min = 38.dp) else Modifier.widthIn(min = 38.dp).heightIn(min = HandTarget),
                    button = {
                        UsageRing(summary = summary, borderless = borderless) { controls.open(SessionMenu.Usage) }
                    },
                ) { width -> ContextBreakdown(summary, Modifier.width(width.coerceAtMost(304.dp))) }
            }
        }

        if (cramped) {
            Row(
                Modifier
                    .horizontalScroll(rememberScrollState())
                    .widthIn(min = maxWidth)
                    .padding(horizontal = if (borderless) 2.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (borderless) 8.dp else 4.dp),
            ) {
                ModelAnchorSlot(Modifier.widthIn(min = HandTarget + 4.dp, max = modelWidth))
                ReasoningAndAuxSlots()
                UsageAnchorSlot()
            }
        } else {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = if (borderless) 4.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (borderless) 8.dp else 4.dp),
            ) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(if (borderless) 10.dp else 4.dp),
                ) {
                    ModelAnchorSlot(Modifier.weight(1f, fill = false).widthIn(min = 64.dp))
                    ReasoningAndAuxSlots()
                }
                UsageAnchorSlot()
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
    compact: Boolean = false,
    borderless: Boolean = false,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.surface.luminance() < 0.5f
    // Pure matte tonal fill (zero white mask on light surfaces; elevated matte on dark).
    val pillFill =
        when {
            borderless -> Color.Transparent
            isDark -> scheme.surfaceContainerHighest
            else -> scheme.surfaceContainerLow
        }
    val ink = scheme.onSurfaceVariant
    val visibleIssue =
        issue?.takeUnless {
            (tag == "session-model" && it == ControlIssue.Unsupported) ||
                it == ControlIssue.Checking
        }
    val visibleIssueLabel = visibleIssue?.let { stringResource(it.labelRes) }
    val issueReason = issue?.let { stringResource(it.reasonRes) }
    val activeStatus = if (visibleIssue == null) status else null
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
            visibleIssueLabel ?: activeStatus?.label,
        ).joinToString(" · ")
    val fullDescription =
        buildString {
            append(description)
            if (issueReason != null) {
                append("，")
                append(issueReason)
            } else if (activeStatus != null && activeStatus.description.isNotBlank()) {
                append("，")
                append(activeStatus.description)
            }
        }
    val pillShape = RoundedCornerShape(12.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val reduced = rememberReducedMotion()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = if (reduced) snap() else HermesMotionTokens.spatialFastSpec(),
        label = "choicePress",
    )
    Box(
        modifier =
            Modifier
                .testTag(tag)
                .widthIn(min = HandTarget)
                .heightIn(min = if (borderless) 38.dp else HandTarget)
                .semantics { contentDescription = fullDescription }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier
                .graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                }.clip(pillShape)
                .background(pillFill, pillShape)
                .then(
                    if (borderless) {
                        Modifier
                    } else {
                        Modifier.border(0.5.dp, scheme.outlineVariant.copy(alpha = 0.5f), pillShape)
                    },
                ).indication(interactionSource, LocalIndication.current)
                .heightIn(min = if (borderless) 28.dp else 32.dp)
                .padding(
                    horizontal =
                        when {
                            borderless -> 4.dp
                            compact -> 7.dp
                            else -> 8.dp
                        },
                    vertical = 3.dp,
                ),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f, fill = false)) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    color =
                        when {
                            borderless && enabled -> scheme.onSurfaceVariant
                            enabled || issue == null -> scheme.onSurface
                            else -> ink
                        },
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
                                    .size(5.dp)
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
            if (enabled) AppIcon(name = AppIconName.ChevronDown, size = 12.dp, tint = ink)
        }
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
    val isDark = scheme.surface.luminance() < 0.5f
    val searchShape = RoundedCornerShape(14.dp)
    val searchFill = if (isDark) scheme.surfaceContainerHighest else scheme.surfaceContainerLowest
    val placeholder = if (scopeLabel.isNullOrBlank()) "搜索模型或服务商" else "在${scopeLabel}中搜索"
    val searchDescription = if (scopeLabel.isNullOrBlank()) "搜索模型或服务商" else "在${scopeLabel}中搜索模型或服务商"
    Row(
        Modifier
            .fillMaxWidth()
            .clip(searchShape)
            .background(searchFill, searchShape)
            .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.65f), searchShape)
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
    if (state.modelIssue !in setOf(ControlIssue.Offline, ControlIssue.Restricted, ControlIssue.Unknown)) {
        WatchOpenModelCatalog(controls.catalogWatch, controls.retry)
    }
    val search = remember { TextFieldState() }
    val term = search.text.toString().trim()
    val library = controls.catalogWatch?.library ?: controls.localLibrary
    val favorites = library?.favorites.orEmpty()
    val recent = controls.preferences?.recent.orEmpty()
    val locale = LocalHermesLocale.current
    val resources = LocalResources.current
    val labels =
        remember(controls.preferences, recent, resources, locale) {
            controls.preferences?.labels(resources, locale).orEmpty()
        }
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
        val stale =
            state.modelIssue
                ?.takeIf {
                    it in setOf(ControlIssue.Offline, ControlIssue.Restricted, ControlIssue.Unknown, ControlIssue.Denied)
                }?.let {
                    stringResource(it.reasonRes)
                }
        (controls.error ?: stale ?: library?.notice)?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(it, Modifier.weight(1f).padding(6.dp), style = MaterialTheme.typography.labelMedium, color = scheme.error)
                val check = if (stale != null) controls.recheck else controls.retry
                if (check != null && !controls.loading && (stale != null || controls.error != null)) {
                    HermesIconButton(AppIconName.Refresh, "刷新模型", check)
                }
            }
        }
        val pendingModel = controls.pending?.takeIf { it.menu == SessionMenu.Models }
        val executionNotice =
            when {
                controls.error != null || stale != null -> null
                pendingModel != null -> pendingModel.hint { reasoningEffortLabel(it, resources, locale) }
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
                    ) { Text("刷新") }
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
                (controls.toggleFast != null && state.canToggleFast)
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
            HermesShimmerList(
                count = 5,
                lines = 2,
                showLeadingCircle = false,
                modifier = Modifier.padding(vertical = 8.dp),
            )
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
                                .background(scheme.surfaceContainerHigh)
                                .clip(RoundedCornerShape(12.dp))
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
    val pillShape = RoundedCornerShape(14.dp)
    Row(
        modifier
            .padding(vertical = ModelRowGap)
            .heightIn(min = HandTarget)
            .clip(pillShape)
            .background(if (checked) scheme.primaryContainer else Color.Transparent, pillShape)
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
private fun UsageRing(
    summary: SessionContextSummary,
    borderless: Boolean = false,
    open: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.surface.luminance() < 0.5f
    val containerFill =
        when {
            borderless -> Color.Transparent
            isDark -> scheme.surfaceContainerHighest
            else -> scheme.surfaceContainerLow
        }
    val trackColor = if (isDark) scheme.onSurfaceVariant.copy(alpha = 0.28f) else scheme.outlineVariant
    val ringShape = RoundedCornerShape(12.dp)
    val locale = LocalHermesLocale.current
    val resources = LocalResources.current
    val fraction = summary.usageFraction
    val ink =
        when {
            fraction == null -> scheme.onSurfaceVariant
            fraction >= 0.90 -> scheme.error
            fraction >= 0.75 -> LocalHermesSemanticColors.current.warning
            else -> scheme.primary
        }
    val chinese = locale == HermesLocale.ZH_CN || locale == HermesLocale.SYSTEM
    val label =
        when {
            chinese && summary.knownUsedTokens == null -> stringResource(R.string.parity_tools_usage_unknown)
            chinese && fraction != null -> "上下文已用${if (summary.estimated) "约" else ""}${summary.usagePercent}%"
            else -> "${stringResource(R.string.parity_tools_context)} · ${summary.toolsUsageLabel(resources, locale)}"
        }
    val capacity =
        if (chinese && summary.knownUsedTokens == null && summary.maxTokens > 0) {
            stringResource(R.string.parity_tools_capacity, formatTokenCount(summary.maxTokens))
        } else {
            null
        }

    @Composable
    fun Ring() {
        if (fraction == null) {
            Text("—", style = MaterialTheme.typography.labelMedium, color = ink)
        } else {
            Canvas(Modifier.size(if (borderless) 15.dp else 16.dp)) {
                val stroke = Stroke((if (borderless) 2.4.dp else 2.5.dp).toPx(), cap = StrokeCap.Round)
                drawCircle(trackColor, style = stroke)
                if (fraction > 0) drawArc(ink, -90f, 360f * fraction.toFloat(), false, style = stroke)
            }
        }
    }

    val interactionSource = remember { MutableInteractionSource() }
    Box(
        Modifier
            .widthIn(min = 38.dp)
            .heightIn(min = if (borderless) 38.dp else HandTarget)
            .testTag("session-context")
            .semantics {
                contentDescription = label
                if (capacity != null) stateDescription = capacity
            }.clickable(interactionSource = interactionSource, indication = null, role = Role.Button, onClick = open),
        contentAlignment = Alignment.Center,
    ) {
        if (borderless) {
            Row(
                modifier =
                    Modifier
                        .clip(ringShape)
                        .indication(interactionSource, LocalIndication.current)
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Ring()
                summary.contextPercentLabel(locale)?.let { percentage ->
                    Text(
                        percentage,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = if (fraction != null && fraction >= 0.75) ink else scheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        } else {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(ringShape)
                    .background(containerFill, ringShape)
                    .border(0.5.dp, scheme.outlineVariant.copy(alpha = 0.5f), ringShape)
                    .indication(interactionSource, LocalIndication.current),
                contentAlignment = Alignment.Center,
            ) {
                Ring()
            }
        }
    }
}

/** Compact inline model/tune trigger for [ComposerLayoutVariant.MinimalWithSheet]. */
@Composable
internal fun MinimalComposerTuneButton(
    controls: SessionChoiceControls,
    onOpenSheet: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val isDark = scheme.surface.luminance() < 0.5f
    val pillFill = if (isDark) scheme.surfaceContainerHighest else scheme.surfaceContainerLow
    val emptyModelLabel = stringResource(R.string.parity_tools_no_model)
    val presentation =
        remember(
            controls.state.provider,
            controls.state.model,
            controls.state.serviceTier,
            controls.catalog,
            emptyModelLabel,
        ) {
            resolveModelButtonPresentation(controls.state, controls.catalog, emptyModelLabel)
        }
    val pillShape = RoundedCornerShape(14.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val reduced = rememberReducedMotion()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = if (reduced) snap() else HermesMotionTokens.spatialFastSpec(),
        label = "minimalTunePress",
    )
    Box(
        modifier =
            modifier
                .heightIn(min = HandTarget)
                .testTag("composer-tune-trigger")
                .semantics { contentDescription = "模型与思考参数，当前 ${presentation.label}" }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = !controls.state.applying,
                    role = Role.Button,
                    onClick = onOpenSheet,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier =
                Modifier
                    .graphicsLayer {
                        scaleX = pressScale
                        scaleY = pressScale
                    }.widthIn(max = 104.dp)
                    .heightIn(min = 34.dp)
                    .clip(pillShape)
                    .background(pillFill, pillShape)
                    .border(0.5.dp, scheme.outlineVariant.copy(alpha = 0.5f), pillShape)
                    .indication(interactionSource, LocalIndication.current)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AppIcon(name = AppIconName.Sparkle, size = 14.dp, tint = scheme.primary)
            Text(
                text = presentation.label,
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            AppIcon(name = AppIconName.ChevronDown, size = 12.dp, tint = scheme.onSurfaceVariant)
        }
    }
}

/** Clean bottom parameter sheet opened by [ComposerLayoutVariant.MinimalWithSheet]. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun ComposerParameterBottomSheet(
    controls: SessionChoiceControls,
    keyboardOwnerCurrent: () -> Boolean = { true },
    onDismiss: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var browsingModels by remember { mutableStateOf(false) }
    val state = controls.state
    val emptyModelLabel = stringResource(R.string.parity_tools_no_model)
    val modelButton =
        remember(state.provider, state.model, state.serviceTier, controls.catalog, emptyModelLabel) {
            resolveModelButtonPresentation(state, controls.catalog, emptyModelLabel)
        }
    ModalBottomSheet(
        onDismissRequest = { if (!state.applying) onDismiss() },
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = scheme.surfaceContainerHigh,
        contentColor = scheme.onSurface,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 18.dp)
                    .testTag("composer-parameter-sheet"),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (browsingModels) {
                    HermesIconButton(
                        icon = AppIconName.Back,
                        contentDescription = "返回参数概览",
                        compact = true,
                        onClick = { browsingModels = false },
                    )
                }
                Text(
                    text = if (browsingModels) "选择模型" else "模型与参数",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }

            if (browsingModels) {
                BoxWithConstraints(Modifier.fillMaxWidth().height(400.dp)) {
                    ModelList(
                        controls = controls,
                        width = maxWidth,
                        unavailable = emptySet(),
                        keyboardOwnerCurrent = keyboardOwnerCurrent,
                    ) { provider, model ->
                        controls.selectModel(provider, model)
                        browsingModels = false
                    }
                }
            } else {
                // Model row
                val rowShape = RoundedCornerShape(16.dp)
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(rowShape)
                            .background(scheme.surfaceContainerLow, rowShape)
                            .clickable(
                                enabled = !state.applying && controls.canShow(SessionMenu.Models),
                                role = Role.Button,
                            ) { browsingModels = true }
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                            .testTag("session-model"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AppIcon(name = AppIconName.Sparkle, size = 18.dp, tint = scheme.primary)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("模型", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                        Text(
                            text = modelButton.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                    }
                    if (controls.canShow(SessionMenu.Models)) {
                        AppIcon(name = AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant)
                    }
                }

                // Reasoning effort chips
                if (controls.canShow(SessionMenu.Reasoning) && state.supportedReasoningEfforts.isNotEmpty()) {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(rowShape)
                                .background(scheme.surfaceContainerLow, rowShape)
                                .padding(horizontal = 14.dp, vertical = 10.dp)
                                .testTag("session-reasoning"),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("思考强度", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            state.supportedReasoningEfforts.forEach { effort ->
                                HermesFilterChip(
                                    label = reasoningEffortLabel(effort),
                                    selected = state.reasoningEffort == effort,
                                    enabled = controls.accepts(SessionMenu.Reasoning),
                                    onClick = { controls.selectEffort(effort) },
                                    modifier = Modifier.testTag("effort-$effort"),
                                )
                            }
                        }
                    }
                }

                if (controls.toggleFast != null && state.canToggleFast) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HermesFilterChip(
                            label = "极速模式",
                            selected = state.serviceTier == "fast",
                            enabled = controls.enabled,
                            onClick = controls.toggleFast,
                        )
                    }
                }

                controls.summary?.let { summary ->
                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.45f))
                    ContextBreakdown(summary, Modifier.fillMaxWidth().testTag("session-context"))
                }
            }
        }
    }
}
