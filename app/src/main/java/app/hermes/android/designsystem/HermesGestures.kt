package app.hermes.android.designsystem

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Android 14 Predictive Back unwind priority stack (lowest [priority] unwinds first).
 *
 * `Modal/Sheet -> IME -> Floating Popover/Slash/Attach -> In-Chat Search ->
 *  Onboarding Coach Mark -> Inline Rewrite -> Open Drawer ->
 *  Subpage (2-step Setup Step 2 -> Step 1 -> Chat, Login, Settings, Split) -> Exit/Home`
 */
enum class HermesBackLayer(
    val priority: Int,
    val label: String,
) {
    ModalOrSheet(1, "弹窗与底部面板"),
    Ime(2, "系统软键盘"),
    FloatingPopover(3, "浮层与输入面板"),
    InChatSearch(4, "会话内搜索"),
    OnboardingCoachMark(5, "引导提示卡片"),
    InlineRewrite(6, "原地编辑重发"),
    OpenDrawer(7, "左右抽屉"),
    Subpage(8, "二级页面与分屏"),
    ExitOrHome(9, "对话首页"),
}

@Immutable
data class HermesBackLayerRegistration(
    val layer: HermesBackLayer,
    val enabled: Boolean,
    val onUnwind: () -> Boolean,
)

/** Resolves the highest-priority enabled layer in the back stack. */
fun resolveTopBackLayer(entries: List<HermesBackLayerRegistration>): HermesBackLayerRegistration? =
    entries.filter { it.enabled }.minByOrNull { it.layer.priority }

enum class HermesSwipeEdge { Left, Right }

@Immutable
data class HermesPredictiveBackConfig(
    val edgeZone: Dp = 20.dp,
    val verticalTopExclusion: Dp = 26.dp,
    val verticalBottomExclusion: Dp = 20.dp,
    val touchSlop: Dp = 10.dp,
    val horizontalDominanceRatio: Float = 1.15f,
    val inwardMinTravel: Dp = 6.dp,
    val commitDistance: Dp = 52.dp,
    val maxDragDistance: Dp = 96.dp,
    val commitDebounceMillis: Long = 180L,
    val maxScaleReduction: Float = HermesMotionTokens.PredictiveBackMotion.MaxScaleReduction,
    val maxTranslateX: Dp = HermesMotionTokens.PredictiveBackMotion.MaxSurfaceTranslateX,
    val maxCornerRadius: Dp = HermesMotionTokens.PredictiveBackMotion.MaxSurfaceCornerRadius,
) {
    val armProgressThreshold: Float
        get() =
            if (maxDragDistance.value > 0f) {
                (commitDistance.value / maxDragDistance.value).coerceIn(0f, 1f)
            } else {
                0.54f
            }
}

@Stable
class HermesPredictiveBackState {
    var isActive by mutableStateOf(false)
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var swipeEdge by mutableStateOf(HermesSwipeEdge.Left)
        private set
    var touchY by mutableFloatStateOf(0f)
        private set

    fun isArmed(config: HermesPredictiveBackConfig = HermesPredictiveBackConfig()): Boolean =
        isActive && progress >= config.armProgressThreshold

    fun update(event: BackEventCompat) {
        isActive = true
        progress = event.progress.coerceIn(0f, 1f)
        swipeEdge =
            if (event.swipeEdge == BackEventCompat.EDGE_RIGHT) {
                HermesSwipeEdge.Right
            } else {
                HermesSwipeEdge.Left
            }
        touchY = event.touchY
    }

    fun reset() {
        isActive = false
        progress = 0f
    }
}

@Composable
fun rememberHermesPredictiveBackState(): HermesPredictiveBackState = remember { HermesPredictiveBackState() }

/**
 * Priority-ordered Android 14 [PredictiveBackHandler] helper.
 *
 * Updates [state] smoothly while the user drags from a system edge and commits the highest-priority
 * active [HermesBackLayer] on completion. Cancelling the gesture resets [state] without unwinding.
 */
@Composable
fun HermesPredictiveBackHandler(
    entries: List<HermesBackLayerRegistration>,
    state: HermesPredictiveBackState = rememberHermesPredictiveBackState(),
    onRootBack: (() -> Unit)? = null,
) {
    val topEntry = resolveTopBackLayer(entries)
    val latestEntry by rememberUpdatedState(topEntry)
    val latestRootBack by rememberUpdatedState(onRootBack)
    val reducedMotion = rememberHermesReducedMotion()
    val enabled = topEntry != null || onRootBack != null

    PredictiveBackHandler(enabled = enabled) { backEvents ->
        try {
            backEvents.collect { event ->
                if (!reducedMotion) {
                    state.update(event)
                }
            }
            state.reset()
            val handled = latestEntry?.onUnwind?.invoke() == true
            if (!handled) {
                latestRootBack?.invoke()
            }
        } catch (cancelled: CancellationException) {
            state.reset()
            throw cancelled
        }
    }
}

/**
 * Applies Android 14 Material 3 predictive-back surface preview (`scale 1.0 -> 0.945`,
 * horizontal translate `12dp`, dynamic corner rounding `0 -> 18dp`) purely on `graphicsLayer`.
 * Disabled automatically when [reducedMotion] is active.
 */
@Composable
fun Modifier.hermesPredictiveBackSurface(
    state: HermesPredictiveBackState,
    config: HermesPredictiveBackConfig = HermesPredictiveBackConfig(),
    reducedMotion: Boolean = rememberHermesReducedMotion(),
): Modifier {
    if (!state.isActive || reducedMotion) return this
    val density = LocalDensity.current
    val maxTranslatePx = with(density) { config.maxTranslateX.toPx() }
    val p = state.progress.coerceIn(0f, 1f)
    val direction = if (state.swipeEdge == HermesSwipeEdge.Left) 1f else -1f
    val cornerDp = (config.maxCornerRadius.value * p).dp

    return this.graphicsLayer {
        val scale = 1f - config.maxScaleReduction * p
        scaleX = scale
        scaleY = scale
        translationX = direction * maxTranslatePx * p
        if (cornerDp > 0.dp) {
            shape = RoundedCornerShape(cornerDp)
            clip = true
        }
    }
}

/**
 * 10-rule Implicit Scroll Affordance & Peek Charter policy (`docs/design-system/03-motion-gestures-responsive.md`).
 *
 * Guarantees zero visible scrollbars, natural 15%–30% container clipping on horizontal rails,
 * full trailing end-item reachability, no fake truncation/arrows, and subtle edge fade on wide tables.
 */
@Immutable
data class HermesPeekPolicy(
    val minPeekRatio: Float = 0.15f,
    val maxPeekRatio: Float = 0.30f,
    val hideScrollbars: Boolean = true,
    val preserveNativeOverscroll: Boolean = true,
    val forbidEqualWidthSquash: Boolean = true,
    val forbidFakeEllipsisOverflow: Boolean = true,
    val forbidExplicitScrollHints: Boolean = true,
    val trailingEndPadding: Dp = 16.dp,
    val verticalFeedBottomPadding: Dp = 24.dp,
    val wideTableEdgeFadeWidth: Dp = 24.dp,
    val wideTableStickyColMaxWidth: Dp = 122.dp,
    val wideTableLastColumnExtraPadding: Dp = 18.dp,
    val photoTileMinWidth: Dp = 88.dp,
    val photoTileMaxWidth: Dp = 116.dp,
    val themeCardMinWidth: Dp = 96.dp,
    val themeCardMaxWidth: Dp = 124.dp,
    val responsiveTileViewportFraction: Float = 0.275f,
) {
    /** Computes photo rail tile width (`clamp(88dp, 27.5%, 116dp)`) preserving 15%–30% Peek across widths. */
    fun photoTileWidth(viewportWidth: Dp): Dp =
        (viewportWidth * responsiveTileViewportFraction).coerceIn(photoTileMinWidth, photoTileMaxWidth)

    /** Computes theme preset card width (`clamp(96dp, 27.5%, 124dp)`) preserving 15%–30% Peek across widths. */
    fun themeCardWidth(viewportWidth: Dp): Dp =
        (viewportWidth * responsiveTileViewportFraction).coerceIn(themeCardMinWidth, themeCardMaxWidth)

    /** Rule 9: never force clipping when content fits inside the viewport. */
    fun requiresOverflowPeek(
        contentWidth: Dp,
        viewportWidth: Dp,
    ): Boolean = contentWidth > viewportWidth

    /** Rule 10: fade out wide-table trailing edge gradient once scrolled to the end. */
    fun wideTableTrailingFadeAlpha(atScrollEnd: Boolean): Float = if (atScrollEnd) 0f else 1f

    companion object {
        val Default = HermesPeekPolicy()
    }
}

/** Hold-to-talk gesture policy for Floating Bubble voice input. */
@Immutable
data class HermesVoiceHoldConfig(
    val cancelDragThreshold: Dp = 42.dp,
    val minHoldMillis: Long = 350L,
    val silentOnCancel: Boolean = true,
    val silentOnSuccess: Boolean = true,
    val shortHoldToastMessage: String = "语音过短",
)

enum class HermesVoiceHoldPhase { Idle, Recording, CancelArmed }

/**
 * Hold-to-talk gesture modifier:
 * - Press down starts recording.
 * - Dragging upward past [HermesVoiceHoldConfig.cancelDragThreshold] (`42.dp`) arms silent cancel.
 * - Releasing after `< 350 ms` invokes [onShortHold] with `"语音过短"` instead of sending.
 */
@Composable
fun Modifier.hermesVoiceHoldToTalk(
    enabled: Boolean = true,
    config: HermesVoiceHoldConfig = HermesVoiceHoldConfig(),
    onPhaseChanged: (HermesVoiceHoldPhase) -> Unit,
    onSilentCancel: () -> Unit,
    onShortHold: (String) -> Unit,
    onCommitVoice: (durationMillis: Long) -> Unit,
): Modifier {
    if (!enabled) return this
    val latestPhase by rememberUpdatedState(onPhaseChanged)
    val latestCancel by rememberUpdatedState(onSilentCancel)
    val latestShort by rememberUpdatedState(onShortHold)
    val latestCommit by rememberUpdatedState(onCommitVoice)
    val cancelThresholdPx = with(LocalDensity.current) { config.cancelDragThreshold.toPx() }

    return this.pointerInput(enabled, cancelThresholdPx, config.minHoldMillis) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            down.consume()
            val startTime = down.uptimeMillis
            val startY = down.position.y
            var cancelArmed = false
            latestPhase(HermesVoiceHoldPhase.Recording)
            try {
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                    if (!change.pressed) {
                        val elapsed = (change.uptimeMillis - startTime).coerceAtLeast(0L)
                        latestPhase(HermesVoiceHoldPhase.Idle)
                        when {
                            cancelArmed -> latestCancel()
                            elapsed < config.minHoldMillis -> latestShort(config.shortHoldToastMessage)
                            else -> latestCommit(elapsed)
                        }
                        return@awaitEachGesture
                    }
                    val nextCancel = (startY - change.position.y) > cancelThresholdPx
                    if (nextCancel != cancelArmed) {
                        cancelArmed = nextCancel
                        latestPhase(
                            if (cancelArmed) HermesVoiceHoldPhase.CancelArmed else HermesVoiceHoldPhase.Recording,
                        )
                    }
                    change.consume()
                }
            } finally {
                latestPhase(HermesVoiceHoldPhase.Idle)
            }
        }
    }
}

/** Unread badge drag-to-mark-read configuration (`UnreadBadge.kt`). */
@Immutable
data class HermesUnreadDragConfig(
    val commitThreshold: Dp = 52.dp,
    val minTouchTarget: Dp = 48.dp,
    val idleBadgeMinSize: Dp = 21.dp,
    val dotSize: Dp = 12.dp,
    val armedBadgeSize: Dp = 30.dp,
    val armedCheckIconSize: Dp = 18.dp,
    val originDimAlpha: Float = 0.20f,
    val armedScale: Float = 1.14f,
    val hapticOnArm: Boolean = true,
)

/**
 * Reusable drag-to-mark-read modifier for unread counter badges.
 *
 * Tracks 1:1 drag travel in any direction, triggers a single [HapticFeedbackType.LongPress]
 * when Euclidean distance crosses `52.dp`, snaps back to [Offset.Zero] on cancel or sub-threshold
 * release, and exposes a TalkBack custom action (`"标为已读"` / `"全部标为已读"`).
 */
@Composable
fun Modifier.hermesUnreadDragToRead(
    unreadCount: Int,
    config: HermesUnreadDragConfig = HermesUnreadDragConfig(),
    markAll: Boolean = false,
    onDragStateChanged: (offset: Offset, armed: Boolean) -> Unit,
    onCommitRead: () -> Unit,
): Modifier {
    if (unreadCount <= 0) return this
    val haptic = LocalHapticFeedback.current
    val latestDragState by rememberUpdatedState(onDragStateChanged)
    val latestCommit by rememberUpdatedState(onCommitRead)
    val thresholdPx = with(LocalDensity.current) { config.commitThreshold.toPx() }
    val actionLabel = if (markAll) "全部标为已读" else "标为已读"

    return this
        .semantics {
            customActions =
                listOf(
                    CustomAccessibilityAction(actionLabel) {
                        latestCommit()
                        true
                    },
                )
        }.pointerInput(unreadCount, thresholdPx, config.hapticOnArm) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                var armed = false

                fun updatePosition(position: Offset) {
                    val travel = position - down.position
                    val nextArmed = travel.getDistance() >= thresholdPx
                    if (nextArmed && !armed && config.hapticOnArm) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                    armed = nextArmed
                    latestDragState(travel, armed)
                }

                val start =
                    awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                        ?: return@awaitEachGesture
                try {
                    updatePosition(start.position)
                    val released =
                        drag(start.id) { change ->
                            change.consume()
                            updatePosition(change.position)
                        }
                    if (released && armed) {
                        latestCommit()
                    }
                } finally {
                    latestDragState(Offset.Zero, false)
                }
            }
        }
}

enum class HermesDrawerSide { Left, Right }

/** Gesture-native drawer configuration (`ChatSidePanel.kt` + `SplitWorkspaceLayout.kt`). */
@Immutable
data class HermesDrawerSwipeConfig(
    val swipeCommitDistance: Dp = 54.dp,
    val horizontalDominanceRatio: Float = 1.4f,
    val flingVelocityThreshold: Dp = 400.dp,
    val commitWidthFraction: Float = 0.50f,
    val splitEdgeGuard: Dp = 16.dp,
    val portraitWidthFraction: Float = 0.86f,
    val landscapeMaxWidth: Dp = 340.dp,
    val panelMaxWidth: Dp = 420.dp,
    val panelTrailingGap: Dp = 32.dp,
    val scrimMaxAlpha: Float = 0.34f,
    val allowVisibleCloseButton: Boolean = false,
) {
    /** Computes clamped drawer width (`86%` in portrait, `min(86%, 340.dp)` in landscape). */
    fun drawerWidth(
        viewportWidth: Dp,
        isLandscape: Boolean,
    ): Dp {
        val proportional = viewportWidth * portraitWidthFraction
        return if (isLandscape) minOf(proportional, landscapeMaxWidth) else proportional
    }
}

/**
 * Gesture-native edge/feed swipe modifier for zero-`×` Left ("历史") and Right ("当前会话") drawers.
 *
 * - When [openDrawerSide] is `null`, right-ward swipe (`dx > 54.dp`) opens Left drawer and
 *   left-ward swipe (`dx < -54.dp`) opens Right drawer while enforcing `|dx| > |dy| * 1.4`.
 * - When [openDrawerSide] is set, swiping back toward the origin edge (distance `>= 54.dp` or
 *   fling `>= 400.dp/s`) invokes [onCloseDrawer].
 * - Respects [edgeGuard] (`16.dp` in split pane) so system predictive back gestures never collide.
 */
@Composable
fun Modifier.hermesEdgeSwipeDrawer(
    enabled: Boolean = true,
    openLeftEnabled: Boolean = true,
    openRightEnabled: Boolean = true,
    openDrawerSide: HermesDrawerSide? = null,
    edgeGuard: Dp = 0.dp,
    config: HermesDrawerSwipeConfig = HermesDrawerSwipeConfig(),
    onDragProgress: ((side: HermesDrawerSide, progress: Float) -> Unit)? = null,
    onOpenLeft: () -> Unit = {},
    onOpenRight: () -> Unit = {},
    onCloseDrawer: (HermesDrawerSide) -> Unit = {},
): Modifier {
    if (!enabled) return this
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val commitDistancePx = with(density) { config.swipeCommitDistance.toPx() }
    val flingVelocityPx = with(density) { config.flingVelocityThreshold.toPx() }
    val edgeGuardPx = with(density) { edgeGuard.toPx() }

    val latestOpenLeft by rememberUpdatedState(onOpenLeft)
    val latestOpenRight by rememberUpdatedState(onOpenRight)
    val latestClose by rememberUpdatedState(onCloseDrawer)
    val latestProgress by rememberUpdatedState(onDragProgress)

    val a11yModifier =
        Modifier.semantics {
            val actions =
                buildList {
                    if (openDrawerSide != null) {
                        add(
                            CustomAccessibilityAction("关闭侧栏") {
                                latestClose(openDrawerSide)
                                true
                            },
                        )
                    } else {
                        if (openLeftEnabled) {
                            add(
                                CustomAccessibilityAction("打开左侧历史栏") {
                                    latestOpenLeft()
                                    true
                                },
                            )
                        }
                        if (openRightEnabled) {
                            add(
                                CustomAccessibilityAction("查看会话活动与产出") {
                                    latestOpenRight()
                                    true
                                },
                            )
                        }
                    }
                }
            if (actions.isNotEmpty()) customActions = actions
        }

    return this
        .then(a11yModifier)
        .pointerInput(enabled, openLeftEnabled, openRightEnabled, openDrawerSide, rtl, edgeGuardPx) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val widthPx = size.width.toFloat()
                if (edgeGuardPx > 0f &&
                    widthPx > 0f &&
                    (down.position.x <= edgeGuardPx || down.position.x >= widthPx - edgeGuardPx)
                ) {
                    return@awaitEachGesture
                }

                val dirSign = if (rtl) -1f else 1f
                val tracker = VelocityTracker()
                tracker.addPosition(down.uptimeMillis, down.position)
                var totalDx = 0f
                var totalDy = 0f
                var activeSide: HermesDrawerSide? = openDrawerSide

                val start =
                    awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                        val logicalOver = over * dirSign
                        val candidateAllowed =
                            when (openDrawerSide) {
                                HermesDrawerSide.Left -> logicalOver < 0f
                                HermesDrawerSide.Right -> logicalOver > 0f
                                null -> (logicalOver > 0f && openLeftEnabled) || (logicalOver < 0f && openRightEnabled)
                            }
                        if (candidateAllowed) {
                            totalDx = logicalOver
                            totalDy = change.position.y - down.position.y
                            if (abs(totalDx) > abs(totalDy) * config.horizontalDominanceRatio) {
                                activeSide =
                                    openDrawerSide ?: if (logicalOver > 0f) {
                                        HermesDrawerSide.Left
                                    } else {
                                        HermesDrawerSide.Right
                                    }
                                change.consume()
                            }
                        }
                    } ?: return@awaitEachGesture

                val resolvedSide = activeSide ?: return@awaitEachGesture
                tracker.addPosition(start.uptimeMillis, start.position)

                try {
                    val released =
                        horizontalDrag(start.id) { change ->
                            val delta = change.positionChange()
                            totalDx += delta.x * dirSign
                            totalDy += delta.y
                            tracker.addPosition(change.uptimeMillis, change.position)
                            val travel =
                                when {
                                    openDrawerSide == HermesDrawerSide.Left -> (-totalDx).coerceAtLeast(0f)
                                    openDrawerSide == HermesDrawerSide.Right -> totalDx.coerceAtLeast(0f)
                                    resolvedSide == HermesDrawerSide.Left -> totalDx.coerceAtLeast(0f)
                                    else -> (-totalDx).coerceAtLeast(0f)
                                }
                            val referenceSpan = (widthPx * config.portraitWidthFraction).coerceAtLeast(commitDistancePx)
                            latestProgress?.invoke(resolvedSide, (travel / referenceSpan).coerceIn(0f, 1f))
                            change.consume()
                        }

                    val velocityX = tracker.calculateVelocity().x * dirSign
                    if (released && abs(totalDx) > abs(totalDy) * config.horizontalDominanceRatio) {
                        when (openDrawerSide) {
                            HermesDrawerSide.Left -> {
                                if (-totalDx >= commitDistancePx || -velocityX >= flingVelocityPx) {
                                    latestClose(HermesDrawerSide.Left)
                                }
                            }
                            HermesDrawerSide.Right -> {
                                if (totalDx >= commitDistancePx || velocityX >= flingVelocityPx) {
                                    latestClose(HermesDrawerSide.Right)
                                }
                            }
                            null -> {
                                if (resolvedSide == HermesDrawerSide.Left &&
                                    (totalDx >= commitDistancePx || velocityX >= flingVelocityPx)
                                ) {
                                    latestOpenLeft()
                                } else if (resolvedSide == HermesDrawerSide.Right &&
                                    (-totalDx >= commitDistancePx || -velocityX >= flingVelocityPx)
                                ) {
                                    latestOpenRight()
                                }
                            }
                        }
                    }
                } finally {
                    latestProgress?.invoke(resolvedSide, 0f)
                }
            }
        }
}

/** Session row swipe-action and long-press thresholds (`MessageList.kt`). */
@Immutable
data class HermesRowSwipeConfig(
    val revealWidth: Dp = 132.dp,
    val commitRatio: Float = 0.35f,
    val maxCommitThreshold: Dp = 46.dp,
    val longPressMillis: Long = 450L,
    val longPressCancelSlop: Dp = 10.dp,
)

/** Horizontal reveal swipe modifier for session rows in Left Drawer (`archive / delete`). */
@Composable
fun Modifier.hermesSessionRowSwipe(
    enabled: Boolean = true,
    revealed: Boolean,
    config: HermesRowSwipeConfig = HermesRowSwipeConfig(),
    onDragOffsetPx: (Float) -> Unit = {},
    onRevealChange: (Boolean) -> Unit,
): Modifier {
    if (!enabled) return this
    val density = LocalDensity.current
    val revealPx = with(density) { config.revealWidth.toPx() }
    val commitThresholdPx = min(revealPx * config.commitRatio, with(density) { config.maxCommitThreshold.toPx() })
    val latestOffset by rememberUpdatedState(onDragOffsetPx)
    val latestReveal by rememberUpdatedState(onRevealChange)

    return this.pointerInput(enabled, revealed, revealPx) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            var delta = 0f
            val start =
                awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                    if ((over > 0f && !revealed) || (over < 0f && revealed)) {
                        delta = over
                        change.consume()
                    }
                } ?: return@awaitEachGesture

            val base = if (revealed) revealPx else 0f
            latestOffset((base + delta).coerceIn(0f, revealPx))
            try {
                val released =
                    horizontalDrag(start.id) { change ->
                        delta += change.positionChange().x
                        latestOffset((base + delta).coerceIn(0f, revealPx))
                        change.consume()
                    }
                if (released) {
                    val nextRevealed =
                        if (revealed) {
                            delta > -commitThresholdPx
                        } else {
                            delta >= commitThresholdPx
                        }
                    latestReveal(nextRevealed)
                    latestOffset(if (nextRevealed) revealPx else 0f)
                } else {
                    latestOffset(base)
                }
            } catch (cancelled: CancellationException) {
                latestOffset(base)
                throw cancelled
            }
        }
    }
}

enum class HermesBubbleDockSide { Left, Right }

@Immutable
data class HermesBubbleBounds(
    val maxWidth: Dp,
    val maxHeight: Dp,
    val bodyMaxHeight: Dp,
    val minX: Dp,
    val maxX: Dp,
    val minY: Dp,
    val maxY: Dp,
)

/**
 * Floating Session Bubble gesture, viewport clamping (`<= 2/3`), flick-to-tuck,
 * and magnetic bottom dismiss configuration (`docs/design-system/03-motion-gestures-responsive.md`).
 */
@Immutable
data class HermesBubbleGestureConfig(
    val dragTouchSlop: Dp = 8.dp,
    val verticalScrollYieldRatio: Float = 1.15f,
    val maxViewportWidthFraction: Float = 2f / 3f,
    val maxViewportHeightFraction: Float = 2f / 3f,
    val minExpandedWidth: Dp = 140.dp,
    val maxExpandedWidthCap: Dp = 264.dp,
    val minExpandedHeight: Dp = 110.dp,
    val minBodyHeight: Dp = 52.dp,
    val horizontalEdgeMargin: Dp = 10.dp,
    val verticalEdgeMargin: Dp = 12.dp,
    val standbyHandleWidth: Dp = 18.dp,
    val standbyHandleHeight: Dp = 56.dp,
    val flickTuckVelocityDpPerSec: Float = 450f,
    val flickTuckMinDistance: Dp = 30.dp,
    val dismissZoneSize: Dp = 56.dp,
    val dismissZoneCompactSize: Dp = 46.dp,
    val dismissZoneBottomOffset: Dp = 24.dp,
    val dismissZoneCompactBottomOffset: Dp = 10.dp,
    val dismissBottomBandHeight: Dp = 130.dp,
    val dismissHotRadius: Dp = 58.dp,
    val dismissHotScale: Float = 1.15f,
    val showDismissOnlyWhileDragging: Boolean = true,
) {
    /** Enforces live `<= 2/3` host viewport cap and `10.dp` edge margin across 360dp/390dp/430dp/Landscape/Split/IME. */
    fun computeBounds(
        hostWidth: Dp,
        hostHeight: Dp,
        bubbleWidth: Dp,
        bubbleHeight: Dp,
        footerHeight: Dp = 12.dp,
        isStandby: Boolean = false,
    ): HermesBubbleBounds {
        val rawMaxW = (hostWidth * maxViewportWidthFraction).coerceAtLeast(minExpandedWidth)
        val maxW = minOf(maxExpandedWidthCap, rawMaxW)
        val maxH = (hostHeight * maxViewportHeightFraction).coerceAtLeast(minExpandedHeight)
        val bodyMaxH = (maxH - footerHeight).coerceAtLeast(minBodyHeight)
        val effectiveW = if (isStandby) standbyHandleWidth else minOf(bubbleWidth, maxW)
        val effectiveH = if (isStandby) standbyHandleHeight else minOf(bubbleHeight, maxH)
        val minX = if (isStandby) 0.dp else horizontalEdgeMargin
        val maxX =
            if (isStandby) {
                (hostWidth - standbyHandleWidth).coerceAtLeast(0.dp)
            } else {
                (hostWidth - effectiveW - horizontalEdgeMargin).coerceAtLeast(minX)
            }
        val minY = verticalEdgeMargin
        val maxY = (hostHeight - effectiveH - verticalEdgeMargin).coerceAtLeast(minY)
        return HermesBubbleBounds(
            maxWidth = maxW,
            maxHeight = maxH,
            bodyMaxHeight = bodyMaxH,
            minX = minX,
            maxX = maxX,
            minY = minY,
            maxY = maxY,
        )
    }

    /** True when a flick toward the docked edge should tuck directly into the `18×56dp` standby handle. */
    fun shouldFlickTuck(
        dockSide: HermesBubbleDockSide,
        velocityXDpPerSec: Float,
        deltaXDp: Float,
    ): Boolean =
        when (dockSide) {
            HermesBubbleDockSide.Right ->
                velocityXDpPerSec > flickTuckVelocityDpPerSec && deltaXDp > flickTuckMinDistance.value
            HermesBubbleDockSide.Left ->
                velocityXDpPerSec < -flickTuckVelocityDpPerSec && deltaXDp < -flickTuckMinDistance.value
        }

    fun resolveSnapSide(
        bubbleCenterXPx: Float,
        hostWidthPx: Float,
    ): HermesBubbleDockSide =
        if (bubbleCenterXPx < hostWidthPx / 2f) {
            HermesBubbleDockSide.Left
        } else {
            HermesBubbleDockSide.Right
        }

    /** Radial proximity check against the bottom magnetic dismiss zone (`<= 58dp` within bottom `130dp` band). */
    fun isDismissHot(
        pointerPosition: Offset,
        bubbleBottomCenter: Offset,
        dismissCenter: Offset,
        hostBottomY: Float,
        density: Density,
    ): Boolean {
        val bandPx = with(density) { dismissBottomBandHeight.toPx() }
        val radiusPx = with(density) { dismissHotRadius.toPx() }
        if (pointerPosition.y < hostBottomY - bandPx) return false
        val pointerDist = hypot(pointerPosition.x - dismissCenter.x, pointerPosition.y - dismissCenter.y)
        val bottomDist = hypot(bubbleBottomCenter.x - dismissCenter.x, bubbleBottomCenter.y - dismissCenter.y)
        return pointerDist <= radiusPx || bottomDist <= radiusPx
    }
}

/** Reading-position stability parameters (`ChatReadingPosition.kt` + R15 / R19 / U07). */
@Immutable
data class HermesReadingAnchorConfig(
    val bottomFollowThreshold: Dp = 24.dp,
    val maxPersistedSessions: Int = 80,
    val maxPersistedMarksPerSession: Int = 6,
    val maxPersistedPartChars: Int = 128,
)

/** Real-phone responsive breakpoints, font-scaling damping curve, and short-height vertical caps. */
@Immutable
data class HermesResponsiveLayoutPolicy(
    val narrowMaxWidth: Dp = 375.dp,
    val standardMaxWidth: Dp = 411.dp,
    val splitCompactBreakpoint: Dp = 600.dp,
    val splitExpandedBreakpoint: Dp = 840.dp,
    val splitMinAllowedWidth: Dp = 360.dp,
    val shortHeightHardMaxDp: Dp = 450.dp,
    val shortHeightSoftThresholdDp: Dp = 500.dp,
    val fontScaleLargeReflowThreshold: Float = 1.28f,
    val promptDockShortHeightMaxFraction: Float = 0.50f,
    val promptDockPortraitImeMaxFraction: Float = 0.36f,
    val splitDefaultSecondaryRatio: Float = 0.40f,
    val splitMinSecondaryRatio: Float = 0.30f,
    val splitMaxSecondaryRatio: Float = 0.64f,
    val splitMinPaneWidth: Dp = 280.dp,
    val splitCollapsedSummaryBarHeight: Dp = 44.dp,
) {
    /** Dampened heading multiplier (`1.0 / 1.12 / 1.22 / 1.30`). */
    fun headingScaleFor(fontScale: Float): Float =
        when {
            abs(fontScale - 1.00f) < 0.03f -> 1.00f
            abs(fontScale - 1.15f) < 0.03f -> 1.12f
            abs(fontScale - 1.30f) < 0.03f -> 1.22f
            abs(fontScale - 1.45f) < 0.03f -> 1.30f
            else -> (1f + (fontScale - 1f) * 0.68f).coerceIn(0.85f, 1.34f)
        }

    /** Dampened control/chip multiplier (`1.0 / 1.10 / 1.20 / 1.28`). */
    fun controlScaleFor(fontScale: Float): Float =
        when {
            abs(fontScale - 1.00f) < 0.03f -> 1.00f
            abs(fontScale - 1.15f) < 0.03f -> 1.10f
            abs(fontScale - 1.30f) < 0.03f -> 1.20f
            abs(fontScale - 1.45f) < 0.03f -> 1.28f
            else -> (1f + (fontScale - 1f) * 0.62f).coerceIn(0.85f, 1.32f)
        }

    fun isShortHeight(heightDp: Dp): Boolean = heightDp < shortHeightSoftThresholdDp

    fun isUltraShortHeight(heightDp: Dp): Boolean = heightDp <= shortHeightHardMaxDp

    fun shouldReflowLargeFont(fontScale: Float): Boolean = fontScale >= fontScaleLargeReflowThreshold

    fun shouldCollapseSecondaryStripsForIme(
        heightDp: Dp,
        imeVisible: Boolean,
    ): Boolean = heightDp < shortHeightSoftThresholdDp && imeVisible

    companion object {
        val Default = HermesResponsiveLayoutPolicy()
    }
}

/** Layered Android 14 Edge-to-Edge inset roles across Hermes surfaces. */
enum class HermesSafeAreaSurface {
    ChatRoot,
    ChatTopBar,
    ChatComposer,
    GroupRoot,
    BottomSheet,
    MediaGallery,

    /** Pinned footer for the 2-step Setup Wizard (Step 1 connect/model, Step 2 Bot & look -> start). */
    SetupWizardFooter,
    ToastOverlay,
    FloatingBubble,
}

/**
 * Applies Android 14 Edge-to-Edge safe-area insets in canonical layered precedence:
 * `statusBarsPadding()` -> `displayCutout` (horizontal-only or full) ->
 * `WindowInsets.navigationBars.union(WindowInsets.ime)` (so IME cleanly supersedes the gesture nav bar
 * without double bottom padding).
 */
@Composable
fun Modifier.hermesAdaptiveSafeAreaPadding(
    surface: HermesSafeAreaSurface,
    includeTopStatusBar: Boolean? = null,
    includeHorizontalCutout: Boolean? = null,
    includeBottomNavigation: Boolean? = null,
    includeIme: Boolean? = null,
): Modifier {
    val defaultTop =
        when (surface) {
            HermesSafeAreaSurface.ChatTopBar,
            HermesSafeAreaSurface.MediaGallery,
            -> true
            else -> false
        }
    val defaultFullCutout = surface == HermesSafeAreaSurface.MediaGallery
    val defaultHorizontalCutout =
        when (surface) {
            HermesSafeAreaSurface.ChatRoot,
            HermesSafeAreaSurface.GroupRoot,
            HermesSafeAreaSurface.BottomSheet,
            HermesSafeAreaSurface.SetupWizardFooter,
            HermesSafeAreaSurface.ToastOverlay,
            HermesSafeAreaSurface.FloatingBubble,
            -> true
            else -> false
        }
    val defaultBottomNav =
        when (surface) {
            HermesSafeAreaSurface.ChatComposer,
            HermesSafeAreaSurface.BottomSheet,
            HermesSafeAreaSurface.MediaGallery,
            HermesSafeAreaSurface.SetupWizardFooter,
            HermesSafeAreaSurface.ToastOverlay,
            -> true
            else -> false
        }
    val defaultIme =
        when (surface) {
            HermesSafeAreaSurface.ChatComposer,
            HermesSafeAreaSurface.BottomSheet,
            HermesSafeAreaSurface.SetupWizardFooter,
            HermesSafeAreaSurface.ToastOverlay,
            HermesSafeAreaSurface.FloatingBubble,
            -> true
            else -> false
        }

    val applyTop = includeTopStatusBar ?: defaultTop
    val applyHorizontalCutout = includeHorizontalCutout ?: defaultHorizontalCutout
    val applyBottomNav = includeBottomNavigation ?: defaultBottomNav
    val applyIme = includeIme ?: defaultIme

    var result = this
    if (applyTop) {
        result = result.statusBarsPadding()
    }
    if (defaultFullCutout && includeHorizontalCutout == null) {
        result = result.displayCutoutPadding()
    } else if (applyHorizontalCutout) {
        result = result.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
    }
    result =
        when {
            applyBottomNav && applyIme ->
                result.windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
            applyBottomNav -> result.navigationBarsPadding()
            applyIme -> result.imePadding()
            else -> result
        }
    return result
}
