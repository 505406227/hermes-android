package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesDesign
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.hermesEdgeSwipeDrawer
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Increments every time the Right Drawer transitions open so hosted panes can silently refresh. */
internal val LocalSidePanelOpenEpoch = compositionLocalOf { 0 }

/** The logical end edge in either layout direction. Only the settling motion uses animation; the pointer
 * updates the position synchronously. The transcript stays mounted during a drag. */
internal class ChatPanelMotion(
    private val scope: CoroutineScope,
    val widthPx: Float,
    private val reduceMotion: Boolean,
    private val canClose: () -> Boolean = { true },
    private val guidance: GuidanceTarget? = null,
    private val selectTasks: (() -> Unit)? = null,
    private val onReveal: () -> Unit,
) {
    var revealed by mutableFloatStateOf(0f)
        private set
    private var animation: Job? = null
    private var committed by mutableStateOf(false)
    private var startedClosed = false
    private var peak = 0f
    val covering by derivedStateOf { committed || revealed > 0f }

    fun reset() {
        animation?.cancel()
        committed = false
        revealed = 0f
    }

    fun begin() {
        animation?.cancel()
        startedClosed = !covering
        peak = revealed
        if (startedClosed) onReveal()
    }

    fun dragBy(dx: Float) {
        if (dx > 0f && !canClose()) return
        revealed = (revealed - dx).coerceIn(0f, widthPx)
        peak = maxOf(peak, revealed)
    }

    fun showTasks(): Boolean {
        val select = selectTasks ?: return false
        if (!canClose()) return false
        select()
        settle(true)
        return true
    }

    fun settle(open: Boolean) {
        animation?.cancel()
        val show = open || !canClose()
        if (show && !covering) onReveal()
        committed = show
        val target = if (show) widthPx else 0f
        val distance = abs(target - revealed)
        if (reduceMotion || distance < 1f) {
            revealed = target
            if (show) guidance?.mastered()
            return
        }
        animation =
            scope.launch {
                val duration = (100f + 130f * distance / widthPx).roundToInt()
                animate(revealed, target, animationSpec = tween(duration, easing = FastOutSlowInEasing)) { position, _ ->
                    revealed = position
                }
                if (show && revealed >= widthPx) guidance?.mastered()
            }
    }

    fun finish(
        released: Boolean,
        velocityPx: Float,
        thresholdPx: Float,
    ) {
        val openThreshold = if (startedClosed) widthPx * 0.28f else widthPx * 0.72f
        val open =
            when {
                !released -> committed
                revealed <= 0f -> false
                revealed >= widthPx -> true
                abs(velocityPx) >= thresholdPx -> velocityPx < 0f
                else -> revealed >= openThreshold
            }
        when {
            !released || !startedClosed || open -> guidance?.cancel()
            peak < widthPx * 0.28f &&
                revealed >= widthPx * 0.16f &&
                revealed >= peak * 0.9f &&
                abs(velocityPx) < thresholdPx -> guidance?.missed()
            else -> guidance?.cancel()
        }
        settle(open)
    }
}

@Composable
private fun Modifier.panelDrag(
    motion: ChatPanelMotion,
    opening: Boolean,
): Modifier = hermesEdgeSwipeDrawer(motion, opening, motion::begin, motion::dragBy, motion::finish)

@Composable
internal fun Modifier.openChatSidePanel(motion: ChatPanelMotion?): Modifier {
    if (motion == null) return this
    return semantics {
        customActions =
            listOf(
                CustomAccessibilityAction("查看会话活动与产出") {
                    motion.settle(true)
                    true
                },
            )
    }.panelDrag(motion, opening = true)
}

@Composable
internal fun ChatSidePanel(
    owner: String,
    enabled: Boolean,
    panes: Set<SplitSecondaryPane>,
    secondary: @Composable (SplitSecondaryPane, () -> Unit) -> Unit,
    scheduleNavigation: ScheduleNavigation = remember { ScheduleNavigation() },
    contextSummary: SessionContextSummary? = null,
    onCompactContext: (() -> Unit)? = null,
    compactingContext: Boolean = false,
    onOpenUsageAnalytics: (() -> Unit)? = null,
    btwExchanges: List<BtwExchange> = emptyList(),
    onDismissBtw: ((String) -> Unit)? = null,
    backgroundTasks: List<BackgroundTaskItem> = emptyList(),
    onDismissBackgroundTask: ((String) -> Unit)? = null,
    initialCompactConfirmArmed: Boolean = false,
    content: @Composable (motion: ChatPanelMotion?, covering: Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val reduced = rememberReducedMotion()
    val pageOrder = listOf(SplitSecondaryPane.SUBAGENT, SplitSecondaryPane.LIBRARY, SplitSecondaryPane.CRON).filter { it in panes }
    var chosen by remember(owner) { mutableStateOf<SplitSecondaryPane?>(null) }
    val active = chosen?.takeIf { it in pageOrder } ?: pageOrder.firstOrNull()
    val available = enabled && active != null
    var openEpoch by remember(owner) { mutableIntStateOf(0) }
    var confirmCompact by remember(owner, initialCompactConfirmArmed) { mutableStateOf(initialCompactConfirmArmed) }
    var panelRootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var compactButtonWindowBounds by remember { mutableStateOf<Rect?>(null) }

    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val drawerMaxHeight = maxHeight
        val panelWidth = minOf(HermesDesign.windowProfile.metrics.drawerWidth, maxWidth - 32.dp).coerceAtLeast(1.dp)
        val widthPx = with(LocalDensity.current) { panelWidth.roundToPx().coerceAtLeast(1).toFloat() }
        val target = if (available) rememberGuidanceTarget(GuidanceCue.Activity, owner to widthPx) else null
        val supportsTasks = SplitSecondaryPane.SUBAGENT in pageOrder
        val motion =
            remember(owner, widthPx, reduced, available, scheduleNavigation, target, supportsTasks) {
                ChatPanelMotion(
                    scope,
                    widthPx,
                    reduced,
                    scheduleNavigation::canLeavePane,
                    target,
                    selectTasks =
                        if (supportsTasks) {
                            { chosen = SplitSecondaryPane.SUBAGENT }
                        } else {
                            null
                        },
                ) {
                    keyboard?.hide()
                    focus.clearFocus(force = true)
                }
            }
        DisposableEffect(motion) { onDispose { motion.reset() } }
        val covering = available && motion.covering
        var wasCovering by remember(owner) { mutableStateOf(false) }
        LaunchedEffect(covering) {
            if (covering) {
                openEpoch++
            } else if (wasCovering) {
                confirmCompact = false
            }
            wasCovering = covering
        }
        LaunchedEffect(confirmCompact, compactingContext, covering) {
            if (covering && confirmCompact && !compactingContext) {
                delay(4_000L)
                confirmCompact = false
            }
        }
        val close: () -> Unit = {
            confirmCompact = false
            motion.settle(false)
        }
        Box(if (covering) Modifier.clearAndSetSemantics {} else Modifier) {
            CompositionLocalProvider(LocalPaneBackEnabled provides (LocalPaneBackEnabled.current && !covering)) {
                content(motion.takeIf { available }, covering)
            }
        }
        if (!covering && target != null && target.stage != GuidanceStage.Quiet) {
            Box(
                Modifier
                    .align(Alignment.CenterEnd)
                    .width(4.dp)
                    .height(64.dp)
                    .background(guidanceAccent(target), RoundedCornerShape(2.dp)),
            ) {
                GuidanceHint(target)
            }
        }
        if (covering) {
            DisposableEffect(scheduleNavigation) {
                scheduleNavigation.sidePanelOpen = true
                onDispose { scheduleNavigation.sidePanelOpen = false }
            }
            BackHandler {
                confirmCompact = false
                if (!scheduleNavigation.backInPane()) close()
            }
            // Track the closing gesture in the fixed viewport, not on the moving sheet.
            Box(Modifier.matchParentSize().panelDrag(motion, opening = false)) {
                Box(
                    Modifier
                        .matchParentSize()
                        .graphicsLayer { alpha = .32f * motion.revealed / widthPx }
                        .background(MaterialTheme.colorScheme.scrim)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = "收起会话活动",
                            onClick = close,
                        ),
                )
                Surface(
                    modifier =
                        Modifier
                            .align(Alignment.CenterEnd)
                            .offset { IntOffset((widthPx - motion.revealed).roundToInt(), 0) }
                            .width(panelWidth)
                            .fillMaxHeight()
                            .testTag("chat-side-panel")
                            .semantics {
                                paneTitle = "会话活动"
                                dismiss {
                                    if (scheduleNavigation.canLeavePane()) {
                                        close()
                                        true
                                    } else {
                                        false
                                    }
                                }
                            },
                    shape = RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .readingWallpaper(HermesWallpaperArea.Workbench)
                            .onGloballyPositioned { panelRootCoords = it }
                            .pointerInput(confirmCompact) {
                                if (!confirmCompact) return@pointerInput
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                    val rootPos = panelRootCoords?.takeIf { it.isAttached }?.localToWindow(down.position)
                                    val insideCompact = rootPos != null && compactButtonWindowBounds?.contains(rootPos) == true
                                    if (!insideCompact) {
                                        confirmCompact = false
                                    }
                                }
                            },
                    ) {
                        Text(
                            text = "当前会话",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp)
                                    .semantics { heading() },
                        )
                        if (contextSummary != null) {
                            ChatSidePanelContextCard(
                                summary = contextSummary,
                                compacting = compactingContext,
                                confirmCompact = confirmCompact,
                                onConfirmCompactChange = { confirmCompact = it },
                                onCompactButtonBounds = { compactButtonWindowBounds = it },
                                onCompact =
                                    onCompactContext?.let { compact ->
                                        {
                                            confirmCompact = false
                                            compact()
                                            close()
                                        }
                                    },
                                onOpenUsageAnalytics =
                                    onOpenUsageAnalytics?.let { openAnalytics ->
                                        {
                                            confirmCompact = false
                                            close()
                                            openAnalytics()
                                        }
                                    },
                                modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 6.dp),
                            )
                        }
                        val showWorkspaceCards =
                            (btwExchanges.isNotEmpty() || backgroundTasks.isNotEmpty()) &&
                                (active == SplitSecondaryPane.SUBAGENT || SplitSecondaryPane.SUBAGENT !in pageOrder)
                        if (showWorkspaceCards) {
                            val p = LocalPalette.current
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = (drawerMaxHeight * 0.42f).coerceAtLeast(180.dp))
                                        .verticalScroll(rememberScrollState())
                                        .padding(horizontal = 14.dp, vertical = 4.dp)
                                        .testTag("side-panel-workspace-cards"),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                btwExchanges.forEach { exchange ->
                                    BtwExchangeCard(
                                        p = p,
                                        exchange = exchange,
                                        onDismiss = { onDismissBtw?.invoke(exchange.cardId) },
                                    )
                                }
                                backgroundTasks.forEach { bg ->
                                    BackgroundTaskResultCard(
                                        p = p,
                                        item = bg,
                                        onDismiss = { onDismissBackgroundTask?.invoke(bg.taskId) },
                                    )
                                }
                            }
                        }
                        Box(Modifier.weight(1f)) {
                            CompositionLocalProvider(
                                LocalPaneBackEnabled provides true,
                                LocalSidePanelOpenEpoch provides openEpoch,
                            ) {
                                key(owner, active) { secondary(active, close) }
                            }
                        }
                        if (pageOrder.size > 1) {
                            HorizontalDivider(
                                thickness = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                            )
                            HermesSegmentedControl(
                                options = pageOrder.map { it.label },
                                selectedIndex = pageOrder.indexOf(active),
                                onSelect = {
                                    confirmCompact = false
                                    if (scheduleNavigation.canLeavePane()) chosen = pageOrder[it]
                                },
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Always-expanded compact 4-color context breakdown card inside the Right Drawer.
 * Tapping the card body jumps directly to Usage Analytics; the "压缩上下文" button uses
 * an in-place two-stage red danger confirmation ("确定压缩？") with zero modal dialogs.
 */
@Composable
private fun ChatSidePanelContextCard(
    summary: SessionContextSummary,
    compacting: Boolean,
    confirmCompact: Boolean,
    onConfirmCompactChange: (Boolean) -> Unit,
    onCompactButtonBounds: (Rect) -> Unit,
    onCompact: (() -> Unit)?,
    onOpenUsageAnalytics: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val haptics = LocalHapticFeedback.current
    val slices = listOf(colors.primary, semantic.success, colors.tertiary, colors.secondary)

    fun fmt(tokens: Long) = String.format(Locale.US, "%,d", tokens.coerceAtLeast(0))
    val usedLabel =
        when {
            !summary.usageKnown -> "—"
            summary.estimated -> "约 ${fmt(summary.usedTokens)}"
            else -> fmt(summary.usedTokens)
        }
    val maxLabel = summary.maxTokens.takeIf { it > 0 }?.let(::fmt) ?: "—"
    val percent = summary.percent.coerceIn(0, 100)
    val percentTone =
        when {
            !summary.usageKnown -> HermesBadgeTone.Neutral
            percent >= 90 -> HermesBadgeTone.Danger
            percent >= 75 -> HermesBadgeTone.Warning
            else -> HermesBadgeTone.Neutral
        }
    val cardShape = RoundedCornerShape(16.dp)
    val layout = computeContextBarLayout(summary)
    val visibleCategories = summary.categories.withIndex().filter { it.value.tokens >= 0 }
    val footerMeta =
        buildList {
            summary.cacheReadTokens?.takeIf { it > 0 }?.let { add("缓存 ${fmt(it)}") }
            summary.tokensPerSecond?.takeIf { it.isFinite() && it > 0 }?.let {
                add(String.format(Locale.US, "%.1f tok/s", it))
            }
        }.joinToString(" · ")

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(cardShape)
                .matteTonalSurface(
                    shape = cardShape,
                    containerColor = colors.surfaceContainerLow,
                    elevation = 0.dp,
                ).then(
                    if (onOpenUsageAnalytics != null) {
                        Modifier.clickable(
                            role = Role.Button,
                            onClickLabel = "查看用量统计",
                            onClick = onOpenUsageAnalytics,
                        )
                    } else {
                        Modifier
                    },
                ).padding(horizontal = 12.dp, vertical = 10.dp)
                .testTag("side-panel-context-card"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = "上下文用量",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (summary.usageKnown) {
                        Text(
                            text = "$percent%",
                            style = MaterialTheme.typography.labelLarge.tabular(),
                            fontWeight = FontWeight.SemiBold,
                            color =
                                when (percentTone) {
                                    HermesBadgeTone.Danger -> semantic.danger
                                    HermesBadgeTone.Warning -> semantic.warning
                                    else -> colors.primary
                                },
                            maxLines = 1,
                        )
                    }
                    if (onOpenUsageAnalytics != null) {
                        AppIcon(
                            name = AppIconName.ChevronRight,
                            size = 14.dp,
                            tint = colors.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    text = "$usedLabel / $maxLabel",
                    style = MaterialTheme.typography.bodySmall.tabular(),
                    fontWeight = FontWeight.Medium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onCompact != null) {
                val armed = confirmCompact && !compacting
                HermesButton(
                    text =
                        when {
                            compacting -> "压缩中…"
                            armed -> "确定压缩？"
                            else -> "压缩上下文"
                        },
                    onClick = {
                        if (armed) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            onCompact()
                        } else {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onConfirmCompactChange(true)
                        }
                    },
                    style = if (armed) HermesButtonStyle.Danger else HermesButtonStyle.Tonal,
                    enabled = !compacting,
                    modifier =
                        Modifier
                            .onGloballyPositioned { onCompactButtonBounds(it.boundsInWindow()) }
                            .testTag("side-panel-compact"),
                )
            }
        }
        if (layout.segments.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(colors.surfaceContainerHighest),
            ) {
                layout.segments.forEach { seg ->
                    Box(
                        Modifier
                            .weight(seg.weight.coerceAtLeast(0.004f))
                            .height(6.dp)
                            .background(slices[seg.colorIndex % slices.size]),
                    )
                }
                if (layout.remainingWeight > 0f) {
                    Spacer(Modifier.weight(layout.remainingWeight))
                }
            }
        }
        if (visibleCategories.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                visibleCategories.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        pair.forEach { (index, category) ->
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .background(slices[index % slices.size], CircleShape),
                                )
                                Text(
                                    text = category.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = fmt(category.tokens),
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    color = colors.onSurface,
                                    maxLines = 1,
                                )
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
        if (footerMeta.isNotEmpty()) {
            Text(
                text = footerMeta,
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
