package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

internal const val SPLIT_COMPACT_BREAKPOINT_DP = 600f
internal const val SPLIT_EXPANDED_BREAKPOINT_DP = 840f
internal const val SPLIT_FLOATING_HIDE_WIDTH_DP = 360f
internal const val SPLIT_COMPACT_HEIGHT_MAX_DP = 450f
internal const val SPLIT_DEFAULT_RATIO = 0.40f
internal const val SPLIT_MIN_RATIO = 0.30f
internal const val SPLIT_MAX_RATIO = 0.64f
internal const val SPLIT_EDGE_GUARD_DP = 16f
internal const val SPLIT_MIN_PANE_WIDTH_DP = 280f
internal const val SPLIT_SUMMARY_BAR_HEIGHT_DP = 44f
private const val SPLIT_SWIPE_THRESHOLD_DP = 48f
private const val SPLIT_PAGE_ANIM_MS = 200

internal fun resolveWindowWidthTier(widthDp: Float): WindowWidthTier =
    when {
        widthDp < SPLIT_COMPACT_BREAKPOINT_DP -> WindowWidthTier.COMPACT
        widthDp < SPLIT_EXPANDED_BREAKPOINT_DP -> WindowWidthTier.MEDIUM
        else -> WindowWidthTier.EXPANDED
    }

internal fun canShowSplitMode(widthDp: Float): Boolean = widthDp >= SPLIT_FLOATING_HIDE_WIDTH_DP

internal fun isShortLandscapeWindow(heightDp: Float): Boolean = heightDp <= SPLIT_COMPACT_HEIGHT_MAX_DP

internal fun clampSplitSecondaryRatio(
    ratio: Float,
    tier: WindowWidthTier,
    totalAxisDp: Float,
): Float {
    val safeRatio = if (ratio.isFinite()) ratio else SPLIT_DEFAULT_RATIO
    if (tier == WindowWidthTier.COMPACT) {
        return safeRatio.coerceIn(SPLIT_MIN_RATIO, SPLIT_MAX_RATIO)
    }
    if (!totalAxisDp.isFinite() || totalAxisDp <= 0f) {
        return safeRatio.coerceIn(SPLIT_MIN_RATIO, SPLIT_MAX_RATIO)
    }
    if (totalAxisDp < SPLIT_MIN_PANE_WIDTH_DP * 2f) {
        return 0.5f
    }
    val minForWidth = (SPLIT_MIN_PANE_WIDTH_DP / totalAxisDp).coerceAtLeast(SPLIT_MIN_RATIO)
    val maxForWidth = (1f - SPLIT_MIN_PANE_WIDTH_DP / totalAxisDp).coerceAtMost(SPLIT_MAX_RATIO)
    if (minForWidth > maxForWidth) return 0.5f
    return safeRatio.coerceIn(minForWidth, maxForWidth)
}

internal fun orderedAvailableSplitPanes(available: Set<SplitSecondaryPane>): List<SplitSecondaryPane> =
    SplitSecondaryPane.entries.filter { it in available }

internal fun stepSplitSecondaryPane(
    current: SplitSecondaryPane,
    ordered: List<SplitSecondaryPane>,
    delta: Int,
): SplitSecondaryPane {
    if (ordered.isEmpty()) return current
    val index = ordered.indexOf(current).let { if (it < 0) 0 else it }
    if (ordered.size == 1 || delta == 0) return ordered[index]
    val nextIndex = Math.floorMod(index + delta, ordered.size)
    return ordered[nextIndex]
}

internal fun isWithinSplitEdgeGuard(
    startXpx: Float,
    containerWidthPx: Float,
    edgeGuardPx: Float,
): Boolean {
    if (containerWidthPx <= 0f || edgeGuardPx <= 0f) return false
    return startXpx <= edgeGuardPx || startXpx >= (containerWidthPx - edgeGuardPx)
}

internal fun shouldCollapseSecondaryPaneToSummary(
    tier: WindowWidthTier,
    splitOpen: Boolean,
    composerFocused: Boolean,
    imeVisible: Boolean,
    manualExpandedOverride: Boolean,
): Boolean = tier == WindowWidthTier.COMPACT && splitOpen && (composerFocused || imeVisible) && !manualExpandedOverride

/**
 * Tracks IME edge transitions so showing IME (`false -> true`) clears any prior manual expansion,
 * while dismissing IME (`true -> false`) exits auto-collapse even if [BasicTextField] keeps focus.
 */
internal fun nextManualExpandedOverrideForImeEdge(
    previousImeVisible: Boolean,
    currentImeVisible: Boolean,
    composerFocused: Boolean,
    currentManualExpandedOverride: Boolean,
): Boolean =
    when {
        !previousImeVisible && currentImeVisible -> false
        previousImeVisible && !currentImeVisible -> composerFocused
        !composerFocused && !currentImeVisible -> false
        else -> currentManualExpandedOverride
    }

internal fun resolveSplitSwipeSlopPx(
    touchSlopPx: Float,
    minSlopPx: Float,
): Float = maxOf(touchSlopPx, minSlopPx)

internal fun splitPaneIcon(pane: SplitSecondaryPane): AppIconName =
    when (pane) {
        SplitSecondaryPane.KANBAN -> AppIconName.Kanban
        SplitSecondaryPane.SUBAGENT -> AppIconName.Sparkle
        SplitSecondaryPane.CRON -> AppIconName.Cron
        SplitSecondaryPane.ROUTINES_INBOX -> AppIconName.Inbox
        SplitSecondaryPane.LIBRARY -> AppIconName.Library
        SplitSecondaryPane.ANALYTICS -> AppIconName.Analytics
    }

@Immutable
internal data class SplitWorkspaceState(
    val accountKey: String = "",
    val activePane: SplitSecondaryPane? = null,
    val secondaryRatio: Float = SPLIT_DEFAULT_RATIO,
    val composerFocused: Boolean = false,
    val manualExpandedOverride: Boolean = false,
) {
    val isOpen: Boolean get() = activePane != null

    fun toggle(
        availablePanes: Set<SplitSecondaryPane>,
        preferredPane: SplitSecondaryPane? = null,
    ): SplitWorkspaceState {
        if (activePane != null) {
            return copy(activePane = null, manualExpandedOverride = false)
        }
        val ordered = orderedAvailableSplitPanes(availablePanes)
        val first = preferredPane?.takeIf { it in ordered } ?: ordered.firstOrNull() ?: return this
        return copy(activePane = first, manualExpandedOverride = false)
    }

    fun close(): SplitWorkspaceState = copy(activePane = null, manualExpandedOverride = false)

    fun selectPane(
        pane: SplitSecondaryPane,
        availablePanes: Set<SplitSecondaryPane>,
    ): SplitWorkspaceState {
        val ordered = orderedAvailableSplitPanes(availablePanes)
        val target = pane.takeIf { it in ordered } ?: ordered.firstOrNull() ?: return copy(activePane = null)
        return copy(activePane = target)
    }

    fun stepPane(
        delta: Int,
        availablePanes: Set<SplitSecondaryPane>,
    ): SplitWorkspaceState {
        val current = activePane ?: return this
        val ordered = orderedAvailableSplitPanes(availablePanes)
        if (ordered.isEmpty()) return copy(activePane = null)
        return copy(activePane = stepSplitSecondaryPane(current, ordered, delta))
    }

    fun withRatio(
        ratio: Float,
        tier: WindowWidthTier,
        totalAxisDp: Float,
    ): SplitWorkspaceState = copy(secondaryRatio = clampSplitSecondaryRatio(ratio, tier, totalAxisDp))

    fun resetRatio(): SplitWorkspaceState = copy(secondaryRatio = SPLIT_DEFAULT_RATIO)

    fun withComposerFocus(focused: Boolean): SplitWorkspaceState =
        if (focused) {
            copy(composerFocused = true, manualExpandedOverride = false)
        } else {
            copy(composerFocused = false, manualExpandedOverride = false)
        }

    fun expandFromSummary(): SplitWorkspaceState = copy(manualExpandedOverride = true)

    fun resetForAccountChange(newAccountKey: String): SplitWorkspaceState =
        SplitWorkspaceState(
            accountKey = newAccountKey,
            activePane = null,
            secondaryRatio = SPLIT_DEFAULT_RATIO,
            composerFocused = false,
            manualExpandedOverride = false,
        )
}

@Immutable
internal data class SplitLayoutMetrics(
    val tier: WindowWidthTier,
    val splitAllowed: Boolean,
    val compactHeight: Boolean,
    val effectiveSplitOpen: Boolean,
    val secondaryCollapsedToSummary: Boolean,
)

/**
 * 极简自适应分屏容器：
 * - Compact (<600dp)：默认单栏；开启分屏固定 上副 40% / 下聊 60%（无副窗顶栏、无关闭/全屏/互换按钮）
 * - Medium / Expanded (>=600dp)：左聊右副双栏，横屏吃透 `displayCutoutPadding()`，最小栏宽 >=280dp
 * - 副窗内左右滑轮换 6 面板（离左右物理边缘 16dp 内不响应，避免撞 ColorOS 侧滑返回），底部圆点指示当前页
 * - 主副中间 1dp 细分隔线 + 居中短抓手，支持拖动调比（30%..64%），双击复位 40% + 轻震动
 * - Compact 聚焦输入框/IME 弹起时上方副窗自动折成 44dp 实时摘要条（点击展开）
 */
@Composable
internal fun SplitWorkspaceLayout(
    activePane: SplitSecondaryPane?,
    availablePanes: Set<SplitSecondaryPane> = SplitSecondaryPane.entries.toSet(),
    secondaryRatio: Float = SPLIT_DEFAULT_RATIO,
    composerFocused: Boolean = false,
    blockDismissWhileWriting: Boolean = false,
    onSelectPane: (SplitSecondaryPane) -> Unit,
    onRatioChange: (Float) -> Unit = {},
    onResetRatio: () -> Unit = { onRatioChange(SPLIT_DEFAULT_RATIO) },
    onCloseSplit: () -> Unit,
    onSecondaryBack: () -> Boolean = { false },
    scheduleNavigation: ScheduleNavigation = remember { ScheduleNavigation() },
    backEnabled: Boolean = true,
    secondarySummaryText: (SplitSecondaryPane) -> String = { it.label },
    modifier: Modifier = Modifier,
    secondaryContent: @Composable (SplitSecondaryPane) -> Unit,
    primaryContent: @Composable (SplitLayoutMetrics) -> Unit,
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeVisible = imeBottomPx > 0
    val orderedPanes = remember(availablePanes) { orderedAvailableSplitPanes(availablePanes) }
    val resolvedPane =
        remember(activePane, orderedPanes) {
            when {
                activePane == null -> null
                orderedPanes.isEmpty() -> null
                activePane in orderedPanes -> activePane
                else -> orderedPanes.first()
            }
        }

    var manualExpandedOverride by remember { mutableStateOf(false) }
    var prevImeVisible by remember { mutableStateOf(imeVisible) }
    LaunchedEffect(composerFocused, imeVisible) {
        manualExpandedOverride =
            nextManualExpandedOverrideForImeEdge(
                previousImeVisible = prevImeVisible,
                currentImeVisible = imeVisible,
                composerFocused = composerFocused,
                currentManualExpandedOverride = manualExpandedOverride,
            )
        prevImeVisible = imeVisible
    }
    LaunchedEffect(activePane == null) {
        if (activePane == null) {
            manualExpandedOverride = false
        }
    }

    var localRatio by remember { mutableFloatStateOf(secondaryRatio) }
    LaunchedEffect(secondaryRatio) {
        localRatio = secondaryRatio
    }

    var swipeDirection by remember { mutableIntStateOf(1) }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val widthDp = maxWidth.value
        val heightDp = maxHeight.value
        val tier = resolveWindowWidthTier(widthDp)
        val splitAllowed = canShowSplitMode(widthDp)
        val compactHeight = isShortLandscapeWindow(heightDp)
        val effectivePane = if (splitAllowed) resolvedPane else null
        val effectiveSplitOpen = effectivePane != null
        val collapsedToSummary = !blockDismissWhileWriting && scheduleNavigation.canLeavePane() &&
            shouldCollapseSecondaryPaneToSummary(
                tier = tier,
                splitOpen = effectiveSplitOpen,
                composerFocused = composerFocused,
                imeVisible = imeVisible,
                manualExpandedOverride = manualExpandedOverride,
            )

        BackHandler(enabled = effectiveSplitOpen && backEnabled) {
            if (!blockDismissWhileWriting && !scheduleNavigation.backInPane() && !onSecondaryBack()) {
                onCloseSplit()
            }
        }

        val metrics =
            SplitLayoutMetrics(
                tier = tier,
                splitAllowed = splitAllowed,
                compactHeight = compactHeight,
                effectiveSplitOpen = effectiveSplitOpen,
                secondaryCollapsedToSummary = collapsedToSummary,
            )

        if (!effectiveSplitOpen || effectivePane == null) {
            Box(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
            ) {
                primaryContent(metrics)
            }
            return@BoxWithConstraints
        }

        val currentPane by rememberUpdatedState(effectivePane)
        val currentOrdered by rememberUpdatedState(orderedPanes)
        val currentOnSelect by rememberUpdatedState<(SplitSecondaryPane) -> Unit> { next ->
            if (backEnabled && !blockDismissWhileWriting && scheduleNavigation.canLeavePane()) {
                onSelectPane(next)
            }
        }
        val guardedContent: @Composable (SplitSecondaryPane) -> Unit = { pane ->
            CompositionLocalProvider(LocalPaneBackEnabled provides (backEnabled && pane == currentPane)) {
                secondaryContent(pane)
            }
        }

        if (tier == WindowWidthTier.COMPACT) {
            val dividerHeightDp = 20f
            val totalAxisDp = (heightDp - dividerHeightDp).coerceAtLeast(1f)
            val clampedRatio = clampSplitSecondaryRatio(localRatio, WindowWidthTier.COMPACT, totalAxisDp)

            Column(modifier = Modifier.fillMaxSize()) {
                if (collapsedToSummary) {
                    SplitCollapsedSummaryBar(
                        pane = effectivePane,
                        summary = secondarySummaryText(effectivePane),
                        onExpand = { manualExpandedOverride = true },
                    )
                } else {
                    val secondaryHeight = (totalAxisDp * clampedRatio).dp
                    SplitSecondaryCarouselContainer(
                        pane = effectivePane,
                        orderedPanes = orderedPanes,
                        swipeDirection = swipeDirection,
                        onStepPane = { delta ->
                            swipeDirection = if (delta >= 0) 1 else -1
                            currentOnSelect(stepSplitSecondaryPane(currentPane, currentOrdered, delta))
                        },
                        onSelectPane = { target ->
                            val oldIdx = currentOrdered.indexOf(currentPane)
                            val newIdx = currentOrdered.indexOf(target)
                            swipeDirection = if (newIdx >= oldIdx) 1 else -1
                            currentOnSelect(target)
                        },
                        modifier = Modifier.fillMaxWidth().height(secondaryHeight),
                        content = guardedContent,
                    )
                    SplitDividerHandle(
                        horizontal = true,
                        onDragDeltaPx = { deltaPx ->
                            val deltaDp = with(density) { deltaPx.toDp().value }
                            val baseRatio = clampSplitSecondaryRatio(localRatio, WindowWidthTier.COMPACT, totalAxisDp)
                            val updated =
                                clampSplitSecondaryRatio(
                                    ratio = baseRatio + deltaDp / totalAxisDp,
                                    tier = WindowWidthTier.COMPACT,
                                    totalAxisDp = totalAxisDp,
                                )
                            localRatio = updated
                            onRatioChange(updated)
                        },
                        onDoubleTapReset = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            localRatio = SPLIT_DEFAULT_RATIO
                            onResetRatio()
                        },
                    )
                }
                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    primaryContent(metrics)
                }
            }
        } else {
            // Medium / Expanded (>= 600dp): 左主聊 / 右副窗，横屏严格避让前摄挖孔
            BoxWithConstraints(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
            ) {
                val dividerWidthDp = 16f
                val availableAxisDp = (maxWidth.value - dividerWidthDp).coerceAtLeast(1f)
                val clampedRatio = clampSplitSecondaryRatio(localRatio, tier, availableAxisDp)
                val secondaryWidth = (availableAxisDp * clampedRatio).dp

                Row(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        primaryContent(metrics)
                    }
                    SplitDividerHandle(
                        horizontal = false,
                        onDragDeltaPx = { deltaPx ->
                            val deltaDp = with(density) { deltaPx.toDp().value }
                            val baseRatio = clampSplitSecondaryRatio(localRatio, tier, availableAxisDp)
                            val updated =
                                clampSplitSecondaryRatio(
                                    ratio = baseRatio - deltaDp / availableAxisDp,
                                    tier = tier,
                                    totalAxisDp = availableAxisDp,
                                )
                            localRatio = updated
                            onRatioChange(updated)
                        },
                        onDoubleTapReset = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            val reset = clampSplitSecondaryRatio(SPLIT_DEFAULT_RATIO, tier, availableAxisDp)
                            localRatio = reset
                            onResetRatio()
                        },
                    )
                    SplitSecondaryCarouselContainer(
                        pane = effectivePane,
                        orderedPanes = orderedPanes,
                        swipeDirection = swipeDirection,
                        onStepPane = { delta ->
                            swipeDirection = if (delta >= 0) 1 else -1
                            currentOnSelect(stepSplitSecondaryPane(currentPane, currentOrdered, delta))
                        },
                        onSelectPane = { target ->
                            val oldIdx = currentOrdered.indexOf(currentPane)
                            val newIdx = currentOrdered.indexOf(target)
                            swipeDirection = if (newIdx >= oldIdx) 1 else -1
                            currentOnSelect(target)
                        },
                        modifier = Modifier.width(secondaryWidth).fillMaxHeight(),
                        content = guardedContent,
                    )
                }
            }
        }
    }
}

@Composable
private fun SplitCollapsedSummaryBar(
    pane: SplitSecondaryPane,
    summary: String,
    onExpand: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(SPLIT_SUMMARY_BAR_HEIGHT_DP.dp)
                .background(scheme.surfaceContainerLow)
                .clickable(role = Role.Button, onClickLabel = "展开分屏副窗", onClick = onExpand)
                .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppIcon(
            name = splitPaneIcon(pane),
            size = 18.dp,
            tint = actionAccent,
        )
        Text(
            text = summary.ifBlank { pane.label },
            color = scheme.onSurface,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        AppIcon(
            name = AppIconName.ChevronDown,
            size = 16.dp,
            tint = scheme.onSurfaceVariant,
        )
    }
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(scheme.outlineVariant.copy(alpha = 0.7f)),
    )
}

@Composable
private fun SplitSecondaryCarouselContainer(
    pane: SplitSecondaryPane,
    orderedPanes: List<SplitSecondaryPane>,
    swipeDirection: Int,
    onStepPane: (Int) -> Unit,
    onSelectPane: (SplitSecondaryPane) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (SplitSecondaryPane) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val actionAccent = LocalActionAccent.current
    val density = LocalDensity.current
    val reducedMotion = rememberReducedMotion()
    val edgeGuardPx = with(density) { SPLIT_EDGE_GUARD_DP.dp.toPx() }
    val swipeThresholdPx = with(density) { SPLIT_SWIPE_THRESHOLD_DP.dp.toPx() }
    val minSwipeSlopPx = with(density) { 16.dp.toPx() }
    val currentOnStep by rememberUpdatedState(onStepPane)
    val pageIndex = orderedPanes.indexOf(pane).coerceAtLeast(0)
    val canSwipe = orderedPanes.size > 1

    val swipeModifier =
        if (canSwipe) {
            Modifier.pointerInput(edgeGuardPx, swipeThresholdPx, minSwipeSlopPx) {
                val commitSlopPx = resolveSplitSwipeSlopPx(viewConfiguration.touchSlop, minSwipeSlopPx)
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val containerWidth = size.width.toFloat()
                    if (isWithinSplitEdgeGuard(down.position.x, containerWidth, edgeGuardPx)) {
                        return@awaitEachGesture
                    }
                    var totalDx = 0f
                    var totalDy = 0f
                    var committedHorizontal = false
                    var yieldedToChild = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (!yieldedToChild && committedHorizontal && abs(totalDx) >= swipeThresholdPx) {
                                currentOnStep(if (totalDx < 0f) 1 else -1)
                            }
                            break
                        }
                        if (!committedHorizontal && change.isConsumed) {
                            yieldedToChild = true
                            break
                        }
                        val delta = change.positionChange()
                        totalDx += delta.x
                        totalDy += delta.y
                        if (!committedHorizontal &&
                            !change.isConsumed &&
                            abs(totalDx) > commitSlopPx &&
                            abs(totalDx) > abs(totalDy) * 1.4f
                        ) {
                            committedHorizontal = true
                        }
                        if (committedHorizontal) {
                            change.consume()
                        }
                    }
                }
            }
        } else {
            Modifier
        }

    Column(
        modifier =
            modifier
                .background(scheme.surfaceContainerLowest)
                .then(swipeModifier)
                .semantics {
                    contentDescription = "副面板：第 ${pageIndex + 1}/${orderedPanes.size.coerceAtLeast(1)} 页，${pane.label}"
                    if (canSwipe) {
                        customActions =
                            listOf(
                                CustomAccessibilityAction("上一面板") {
                                    onStepPane(-1)
                                    true
                                },
                                CustomAccessibilityAction("下一面板") {
                                    onStepPane(1)
                                    true
                                },
                            )
                    }
                },
    ) {
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            AnimatedContent(
                targetState = pane,
                transitionSpec = {
                    if (reducedMotion) {
                        fadeIn(snap()) togetherWith fadeOut(snap())
                    } else {
                        val slideOffset: (Int) -> Int = { fullWidth ->
                            val distance = (fullWidth / 5).coerceAtLeast(24)
                            if (swipeDirection >= 0) distance else -distance
                        }
                        (
                            slideInHorizontally(tween(SPLIT_PAGE_ANIM_MS), initialOffsetX = slideOffset) +
                                fadeIn(tween(SPLIT_PAGE_ANIM_MS))
                        ) togetherWith (
                            slideOutHorizontally(tween(SPLIT_PAGE_ANIM_MS), targetOffsetX = { -slideOffset(it) }) +
                                fadeOut(tween(SPLIT_PAGE_ANIM_MS))
                        )
                    }
                },
                label = "splitSecondaryPaneCarousel",
            ) { targetPane ->
                Box(modifier = Modifier.fillMaxSize()) {
                    content(targetPane)
                }
            }
        }

        if (orderedPanes.size > 1) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                orderedPanes.forEach { item ->
                    val active = item == pane
                    val dotWidth by animateDpAsState(
                        targetValue = if (active) 14.dp else 5.dp,
                        animationSpec = if (reducedMotion) snap() else tween(160),
                        label = "splitDotWidth",
                    )
                    Box(
                        modifier =
                            Modifier
                                .size(width = dotWidth, height = 5.dp)
                                .clip(CircleShape)
                                .background(
                                    if (active) actionAccent else scheme.outlineVariant,
                                    CircleShape,
                                ).clickable(
                                    role = Role.Tab,
                                    onClickLabel = "切换到${item.label}",
                                ) { onSelectPane(item) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SplitDividerHandle(
    horizontal: Boolean,
    onDragDeltaPx: (Float) -> Unit,
    onDoubleTapReset: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val currentDrag by rememberUpdatedState(onDragDeltaPx)
    val currentReset by rememberUpdatedState(onDoubleTapReset)

    val containerModifier =
        if (horizontal) {
            Modifier.fillMaxWidth().height(20.dp)
        } else {
            Modifier.fillMaxHeight().width(16.dp)
        }

    Box(
        modifier =
            containerModifier
                .background(scheme.surface)
                .pointerInput(horizontal) {
                    detectTapGestures(onDoubleTap = { currentReset() })
                }.pointerInput(horizontal) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        currentDrag(if (horizontal) dragAmount.y else dragAmount.x)
                    }
                }.semantics {
                    contentDescription = "分屏分隔线，拖动调整比例，双击复位至 40%"
                    customActions =
                        listOf(
                            CustomAccessibilityAction("复位分屏比例") {
                                currentReset()
                                true
                            },
                        )
                },
        contentAlignment = Alignment.Center,
    ) {
        if (horizontal) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(scheme.outlineVariant.copy(alpha = 0.7f)),
            )
            Box(
                modifier =
                    Modifier
                        .size(width = 32.dp, height = 3.dp)
                        .clip(CircleShape)
                        .background(scheme.onSurfaceVariant.copy(alpha = 0.42f), CircleShape),
            )
        } else {
            Box(
                modifier =
                    Modifier
                        .fillMaxHeight()
                        .width(1.dp)
                        .background(scheme.outlineVariant.copy(alpha = 0.7f)),
            )
            Box(
                modifier =
                    Modifier
                        .size(width = 3.dp, height = 32.dp)
                        .clip(CircleShape)
                        .background(scheme.onSurfaceVariant.copy(alpha = 0.42f), CircleShape),
            )
        }
    }
}
