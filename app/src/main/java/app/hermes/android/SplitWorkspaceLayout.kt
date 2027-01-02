package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesDesign
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val SPLIT_COMPACT_BREAKPOINT_DP = 600f
internal const val SPLIT_EXPANDED_BREAKPOINT_DP = 840f
internal const val SPLIT_FLOATING_HIDE_WIDTH_DP = 360f
internal const val SPLIT_COMPACT_HEIGHT_MAX_DP = 450f
internal const val SPLIT_DEFAULT_RATIO = 0.40f
internal const val SPLIT_MIN_RATIO = 0.30f
internal const val SPLIT_MAX_RATIO = 0.64f
internal const val SPLIT_EDGE_GUARD_DP = 16f
internal const val SPLIT_MIN_PANE_WIDTH_DP = 280f
internal const val SPLIT_SUMMARY_BAR_HEIGHT_DP = 48f
internal const val SPLIT_DIVIDER_DP = 48f
private const val SPLIT_RATIO_STEP = 0.05f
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

@Immutable
internal data class SplitWorkspaceAvailability(
    val compactHeight: Boolean,
    val windowAllowed: Boolean,
    val isSessionAuthorityActive: Boolean,
    val availablePanes: Set<SplitSecondaryPane>,
)

@Composable
internal fun rememberSplitWorkspaceAvailability(
    target: ActiveChatSessionTarget,
    port: ChatSplitWorkspacePort,
    maxWidthDp: Float,
    maxHeightDp: Float,
): SplitWorkspaceAvailability {
    val wave2 = port.wave2
    val chatContracts = port.chatContracts
    val handle401 = port::onUnauthorized
    val session = target.session
    val activeChatProfile = target.profile
    val uiAuth = target.capturedAuth
    val compactHeight = isShortLandscapeWindow(maxHeightDp)
    val windowAllowed = !target.minimal && canShowSplitMode(maxWidthDp)
    val isSessionAuthorityActive =
        activeChatProfile != null &&
            target.canChatNow(activeChatProfile) &&
            isPrivateAuthorityContract(chatContracts[activeChatProfile])
    LaunchedEffect(uiAuth, activeChatProfile, isSessionAuthorityActive) {
        wave2.probeWorkspaceCapabilities(
            profile = activeChatProfile,
            authGen = uiAuth,
            isSessionAuthority = isSessionAuthorityActive,
            onUnauthorized = handle401,
        )
    }
    val subagentAvailable =
        target.room == null &&
            target.showVerifiedHistory &&
            !session.previewUnavailable &&
            (
                isSessionAuthorityActive ||
                    session.retainedSubagents.isNotEmpty() ||
                    session.displayHistory.any { msg ->
                        msg.parts.any { it is Part.Subagent || it is Part.DelegationNotice } ||
                            msg.role == "user" &&
                            msg.plainText.hasDelegationBatchHeader()
                    }
            )
    val availablePanes =
        wave2.availableSplitPanes(
            subagentAvailable = subagentAvailable,
            profile = activeChatProfile,
            authGen = uiAuth,
            isSessionAuthority = isSessionAuthorityActive,
        )
    val activePane = wave2.splitState.activePane
    val minimal = target.minimal
    LaunchedEffect(minimal, activePane) {
        if (minimal && activePane != null) {
            wave2.closeSplit()
        }
    }
    LaunchedEffect(availablePanes) {
        val currentPane = wave2.splitState.activePane
        if (currentPane != null && currentPane !in availablePanes) {
            val fallback = orderedAvailableSplitPanes(availablePanes).firstOrNull()
            if (fallback != null) {
                wave2.selectSplitPane(fallback, availablePanes)
            } else {
                wave2.closeSplit()
            }
        }
    }
    return SplitWorkspaceAvailability(
        compactHeight = compactHeight,
        windowAllowed = windowAllowed,
        isSessionAuthorityActive = isSessionAuthorityActive,
        availablePanes = availablePanes,
    )
}

internal fun HostedGroups.authorizedCronTargets(canDisplayProfile: (String?) -> Boolean): List<CronRoomDeliveryOption> =
    rooms
        .filter { it.created && canDisplayProfile(it.profile) && canReadRoom(it) }
        .map { room ->
            CronRoomDeliveryOption(
                roomId = room.id,
                hostProfile = room.profile,
                roomName = room.name,
            )
        }

internal fun clampSplitSecondaryRatio(
    ratio: Float,
    tier: WindowWidthTier,
    totalAxisDp: Float,
    minPaneWidth: Float = SPLIT_MIN_PANE_WIDTH_DP,
): Float {
    val safeRatio = if (ratio.isFinite()) ratio else SPLIT_DEFAULT_RATIO
    if (tier == WindowWidthTier.COMPACT) {
        return safeRatio.coerceIn(SPLIT_MIN_RATIO, SPLIT_MAX_RATIO)
    }
    if (!totalAxisDp.isFinite() || totalAxisDp <= 0f) {
        return safeRatio.coerceIn(SPLIT_MIN_RATIO, SPLIT_MAX_RATIO)
    }
    if (totalAxisDp < minPaneWidth * 2f) {
        return 0.5f
    }
    val minForWidth = (minPaneWidth / totalAxisDp).coerceAtLeast(SPLIT_MIN_RATIO)
    val maxForWidth = (1f - minPaneWidth / totalAxisDp).coerceAtMost(SPLIT_MAX_RATIO)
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

    fun withManualExpandedOverride(expanded: Boolean): SplitWorkspaceState = copy(manualExpandedOverride = expanded)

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

/** A positive offset increases the secondary pane. The secondary pane is above or at logical end. */
internal fun splitResizeDelta(
    delta: Float,
    horizontal: Boolean,
    direction: LayoutDirection,
): Float = if (horizontal || direction == LayoutDirection.Rtl) delta else -delta

internal fun minimumSplitPaneWidth(fontScale: Float): Float = SPLIT_MIN_PANE_WIDTH_DP + 56f * (fontScale - 1f).coerceIn(0f, 1f)

internal fun splitLayoutTier(
    widthDp: Float,
    fontScale: Float,
): WindowWidthTier =
    if (widthDp < SPLIT_DIVIDER_DP + 2f * minimumSplitPaneWidth(fontScale)) {
        WindowWidthTier.COMPACT
    } else {
        resolveWindowWidthTier(widthDp)
    }

internal fun splitSwipeStep(
    dx: Float,
    direction: LayoutDirection,
): Int = if ((dx < 0f) == (direction == LayoutDirection.Ltr)) 1 else -1

/** Reserve the entire hit target inside layout. Never place a gesture layer over either pane. */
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
    accountKey: String = "",
    manualExpandedOverride: Boolean? = null,
    onManualExpandedOverrideChange: ((Boolean) -> Unit)? = null,
    secondaryContent: @Composable (SplitSecondaryPane) -> Unit,
    primaryContent: @Composable (SplitLayoutMetrics) -> Unit,
) {
    val density = LocalDensity.current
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

    var fallbackOverride by remember(accountKey) { mutableStateOf(false) }
    val effectiveManualExpandedOverride = manualExpandedOverride ?: fallbackOverride
    val latestOverrideChange by rememberUpdatedState(onManualExpandedOverrideChange)

    fun setManualExpandedOverride(next: Boolean) {
        if (latestOverrideChange != null) {
            latestOverrideChange?.invoke(next)
        } else {
            fallbackOverride = next
        }
    }
    var prevImeVisible by remember(accountKey) { mutableStateOf(imeVisible) }
    LaunchedEffect(accountKey, composerFocused, imeVisible) {
        val next =
            nextManualExpandedOverrideForImeEdge(
                previousImeVisible = prevImeVisible,
                currentImeVisible = imeVisible,
                composerFocused = composerFocused,
                currentManualExpandedOverride = effectiveManualExpandedOverride,
            )
        if (next != effectiveManualExpandedOverride) {
            setManualExpandedOverride(next)
        }
        prevImeVisible = imeVisible
    }
    LaunchedEffect(accountKey, activePane == null) {
        if (activePane == null && effectiveManualExpandedOverride) {
            setManualExpandedOverride(false)
        }
    }

    var localRatio by remember { mutableFloatStateOf(secondaryRatio) }
    LaunchedEffect(secondaryRatio) {
        localRatio = secondaryRatio
    }

    var swipeDirection by remember { mutableIntStateOf(1) }

    val latestPrimary by rememberUpdatedState(primaryContent)
    val latestSecondary by rememberUpdatedState(secondaryContent)
    val primarySlot =
        remember {
            movableContentOf<SplitLayoutMetrics> { slotMetrics ->
                latestPrimary(slotMetrics)
            }
        }
    val paneStateHolder = key(accountKey) { rememberSaveableStateHolder() }
    val secondarySlots =
        remember(accountKey) {
            SplitSecondaryPane.entries.associateWith { pane ->
                movableContentOf<Boolean> { paneBackEnabled ->
                    paneStateHolder.SaveableStateProvider(pane.name) {
                        CompositionLocalProvider(LocalPaneBackEnabled provides paneBackEnabled) {
                            latestSecondary(pane)
                        }
                    }
                }
            }
        }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
    ) {
        val widthDp = maxWidth.value
        val heightDp = maxHeight.value
        val tier = splitLayoutTier(widthDp, density.fontScale)
        val minimumWidth = minimumSplitPaneWidth(density.fontScale)
        val splitAllowed = canShowSplitMode(widthDp)
        val compactHeight = isShortLandscapeWindow(heightDp)
        val effectivePane = if (splitAllowed) resolvedPane else null
        val effectiveSplitOpen = effectivePane != null
        val collapsedToSummary =
            !blockDismissWhileWriting &&
                scheduleNavigation.canLeavePane() &&
                shouldCollapseSecondaryPaneToSummary(
                    tier = tier,
                    splitOpen = effectiveSplitOpen,
                    composerFocused = composerFocused || compactHeight,
                    imeVisible = imeVisible,
                    manualExpandedOverride = effectiveManualExpandedOverride,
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

        if (effectivePane == null) {
            Box(Modifier.fillMaxSize()) {
                primarySlot(metrics)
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
        val paneBackAllowed = backEnabled && !collapsedToSummary
        val guardedContent: @Composable (SplitSecondaryPane) -> Unit = { pane ->
            secondarySlots.getValue(pane)(paneBackAllowed && pane == currentPane)
        }

        if (tier == WindowWidthTier.COMPACT) {
            val totalAxisDp = (heightDp - SPLIT_DIVIDER_DP).coerceAtLeast(1f)
            val clampedRatio = clampSplitSecondaryRatio(localRatio, WindowWidthTier.COMPACT, totalAxisDp)
            val secondaryHeight = (totalAxisDp * clampedRatio).dp
            val secondaryHeightPx = with(density) { secondaryHeight.roundToPx().coerceAtLeast(1) }

            Column(modifier = Modifier.fillMaxSize()) {
                if (collapsedToSummary) {
                    SplitCollapsedSummaryBar(
                        pane = effectivePane,
                        summary = secondarySummaryText(effectivePane),
                        onExpand = { setManualExpandedOverride(true) },
                    )
                }
                val secondaryModifier =
                    if (collapsedToSummary) {
                        Modifier
                            .fillMaxWidth()
                            .layout { measurable, constraints ->
                                // Measure at full secondary height so LazyListState/ScrollState never collapse to 0,
                                // emit 0px height and do NOT place so it renders nothing and intercepts zero touches.
                                measurable.measure(
                                    constraints.copy(
                                        minHeight = secondaryHeightPx,
                                        maxHeight = secondaryHeightPx,
                                    ),
                                )
                                layout(constraints.maxWidth, 0) {}
                            }.clearAndSetSemantics {}
                            .focusProperties { canFocus = false }
                    } else {
                        Modifier.fillMaxWidth().height(secondaryHeight)
                    }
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
                    modifier = secondaryModifier,
                    content = guardedContent,
                )
                if (!collapsedToSummary) {
                    SplitDividerHandle(
                        horizontal = true,
                        ratio = clampedRatio,
                        totalAxisDp = totalAxisDp,
                        tier = tier,
                        onRatioChange = {
                            localRatio = it
                            onRatioChange(it)
                        },
                        onReset = {
                            localRatio = SPLIT_DEFAULT_RATIO
                            onResetRatio()
                        },
                    )
                }
                Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                    primarySlot(metrics)
                }
            }
        } else {
            // The main pane is at logical start. Respect display cutouts before dividing the width.
            Box(Modifier.fillMaxSize()) {
                val availableAxisDp = (widthDp - SPLIT_DIVIDER_DP).coerceAtLeast(1f)
                val clampedRatio = clampSplitSecondaryRatio(localRatio, tier, availableAxisDp, minimumWidth)
                val secondaryWidth = (availableAxisDp * clampedRatio).dp

                Row(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        primarySlot(metrics)
                    }
                    SplitDividerHandle(
                        horizontal = false,
                        ratio = clampedRatio,
                        totalAxisDp = availableAxisDp,
                        tier = tier,
                        onRatioChange = {
                            localRatio = it
                            onRatioChange(it)
                        },
                        onReset = {
                            localRatio = SPLIT_DEFAULT_RATIO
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
                .heightIn(min = SPLIT_SUMMARY_BAR_HEIGHT_DP.dp)
                .background(scheme.surfaceContainerLow)
                .testTag("split-summary-bar")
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
    val density = LocalDensity.current
    val reducedMotion = rememberReducedMotion()
    val edgeGuardPx = with(density) { SPLIT_EDGE_GUARD_DP.dp.toPx() }
    val swipeThresholdPx = with(density) { SPLIT_SWIPE_THRESHOLD_DP.dp.toPx() }
    val minSwipeSlopPx = with(density) { 16.dp.toPx() }
    val currentOnStep by rememberUpdatedState(onStepPane)
    val pageIndex = orderedPanes.indexOf(pane).coerceAtLeast(0)
    val canSwipe = orderedPanes.size > 1
    val direction = LocalLayoutDirection.current

    val swipeModifier =
        if (canSwipe) {
            Modifier.pointerInput(direction, edgeGuardPx, swipeThresholdPx, minSwipeSlopPx) {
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
                                currentOnStep(splitSwipeStep(totalDx, direction))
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
                .background(scheme.surface)
                .testTag("split-secondary")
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
                            if ((swipeDirection >= 0) == (direction == LayoutDirection.Ltr)) distance else -distance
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
            val tabs = rememberLazyListState(initialFirstVisibleItemIndex = pageIndex)
            LaunchedEffect(pageIndex) {
                if (reducedMotion) tabs.scrollToItem(pageIndex) else tabs.animateScrollToItem(pageIndex)
            }
            LazyRow(
                modifier = Modifier.fillMaxWidth().testTag("split-panel-tabs"),
                state = tabs,
                horizontalArrangement = Arrangement.spacedBy(HermesDesign.dimens.spacing.sm),
                contentPadding = PaddingValues(start = HermesDesign.dimens.spacing.md, end = 28.dp),
            ) {
                items(orderedPanes, key = { it.name }) { item ->
                    HermesFilterChip(
                        label = item.label,
                        selected = item == pane,
                        onClick = { onSelectPane(item) },
                        leadingContent = { AppIcon(splitPaneIcon(item), size = 16.dp) },
                    )
                }
            }
        }
    }
}

@Composable
private fun SplitDividerHandle(
    horizontal: Boolean,
    ratio: Float,
    totalAxisDp: Float,
    tier: WindowWidthTier,
    onRatioChange: (Float) -> Unit,
    onReset: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val direction = LocalLayoutDirection.current
    val haptic = LocalHapticFeedback.current
    val minimumWidth = minimumSplitPaneWidth(LocalDensity.current.fontScale)
    val bounds =
        clampSplitSecondaryRatio(0f, tier, totalAxisDp, minimumWidth)..clampSplitSecondaryRatio(1f, tier, totalAxisDp, minimumWidth)
    val adjustable = bounds.start < bounds.endInclusive
    val value = "副窗占 ${(ratio * 100).roundToInt()}%"
    var editing by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val reset by rememberUpdatedState<() -> Unit> {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onReset()
    }

    fun resize(target: Float): Boolean {
        if (!target.isFinite() || !adjustable) return false
        val next = target.coerceIn(bounds)
        if (next == ratio) return false
        onRatioChange(next)
        return true
    }

    // The local accumulator preserves input even if several motion events arrive before the next frame.
    val currentRatio by rememberUpdatedState(ratio)
    val change by rememberUpdatedState(onRatioChange)
    val containerModifier =
        if (horizontal) {
            Modifier.fillMaxWidth().height(SPLIT_DIVIDER_DP.dp)
        } else {
            Modifier.fillMaxHeight().width(SPLIT_DIVIDER_DP.dp)
        }
    Box(
        modifier =
            containerModifier
                .testTag("split-divider")
                .background(scheme.surface)
                .pointerInput(horizontal, direction) {
                    detectTapGestures(onDoubleTap = { reset() })
                }.pointerInput(horizontal, direction, totalAxisDp, tier, minimumWidth) {
                    var position = currentRatio
                    detectDragGestures(onDragStart = { position = currentRatio }) { event, drag ->
                        event.consume()
                        val distance = splitResizeDelta(if (horizontal) drag.y else drag.x, horizontal, direction)
                        val next = (position + distance.toDp().value / totalAxisDp).coerceIn(bounds)
                        if (next != position) {
                            position = next
                            change(next)
                        }
                    }
                }.onFocusChanged { focused = it.isFocused }
                .onKeyEvent { key ->
                    if (key.type != KeyEventType.KeyDown) return@onKeyEvent false
                    val delta =
                        when (key.key) {
                            Key.DirectionLeft -> if (!horizontal) -1f else return@onKeyEvent false
                            Key.DirectionRight -> if (!horizontal) 1f else return@onKeyEvent false
                            Key.DirectionUp -> if (horizontal) -1f else return@onKeyEvent false
                            Key.DirectionDown -> if (horizontal) 1f else return@onKeyEvent false
                            Key.Enter, Key.NumPadEnter, Key.Spacebar, Key.DirectionCenter -> {
                                editing = true
                                return@onKeyEvent true
                            }
                            else -> return@onKeyEvent false
                        }
                    resize(ratio + splitResizeDelta(delta, horizontal, direction) * SPLIT_RATIO_STEP)
                }.focusable()
                .semantics {
                    contentDescription = "分屏分隔线，拖动调整，双击恢复默认比例"
                    stateDescription = value
                    progressBarRangeInfo = ProgressBarRangeInfo(ratio, bounds)
                    if (adjustable) setProgress { resize(it) }
                    onClick("调整分屏比例") {
                        editing = true
                        true
                    }
                    customActions =
                        listOf(
                            CustomAccessibilityAction("复位分屏比例") {
                                reset()
                                true
                            },
                        )
                },
        contentAlignment = Alignment.Center,
    ) {
        // Continue each pane's background up to the hairline instead of painting a separate gutter.
        val secondarySide =
            if (horizontal) {
                Modifier.align(Alignment.TopCenter).fillMaxWidth().height((SPLIT_DIVIDER_DP / 2).dp)
            } else {
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().width((SPLIT_DIVIDER_DP / 2).dp)
            }
        Box(secondarySide.background(scheme.surface))
        val handleColor = if (focused) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.6f)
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
                        .background(handleColor, CircleShape),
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
                        .background(handleColor, CircleShape),
            )
        }
    }

    if (editing) {
        AlertDialog(
            onDismissRequest = { editing = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = {
                Text(
                    "调整分屏比例",
                    style = MaterialTheme.typography.titleMedium,
                    color = scheme.onSurface,
                )
            },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(value, color = scheme.onSurface)
                    if (!adjustable) {
                        Text("窗口较窄，两个区域保持等宽。", color = scheme.onSurfaceVariant)
                    }
                    HermesButton(
                        text = "放大副窗",
                        onClick = { resize(ratio + SPLIT_RATIO_STEP) },
                        enabled = ratio < bounds.endInclusive,
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    )
                    HermesButton(
                        text = "缩小副窗",
                        onClick = { resize(ratio - SPLIT_RATIO_STEP) },
                        enabled = ratio > bounds.start,
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    )
                    HermesButton(
                        text = "恢复默认比例",
                        onClick = { reset() },
                        style = HermesButtonStyle.Text,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    )
                }
            },
            confirmButton = {
                HermesButton(
                    text = "完成",
                    onClick = { editing = false },
                    style = HermesButtonStyle.Primary,
                )
            },
        )
    }
}
