package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** One physical right edge. Only the settling motion uses animation; the pointer
 * updates the position synchronously. The transcript stays mounted during a drag. */
internal class ChatPanelMotion(
    private val scope: CoroutineScope,
    val widthPx: Float,
    private val reduceMotion: Boolean,
    private val canClose: () -> Boolean = { true },
    private val onReveal: () -> Unit,
) {
    var revealed by mutableFloatStateOf(0f)
        private set
    private var animation: Job? = null
    private var committed by mutableStateOf(false)
    val covering by derivedStateOf { committed || revealed > 0f }

    fun reset() {
        animation?.cancel()
        committed = false
        revealed = 0f
    }

    fun begin() {
        animation?.cancel()
        if (!covering) onReveal()
    }

    fun dragBy(dx: Float) {
        if (dx > 0f && !canClose()) return
        revealed = (revealed - dx).coerceIn(0f, widthPx)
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
            return
        }
        animation = scope.launch {
            val duration = (100f + 130f * distance / widthPx).roundToInt()
            animate(revealed, target, animationSpec = tween(duration, easing = FastOutSlowInEasing)) { position, _ ->
                revealed = position
            }
        }
    }

    fun finish(released: Boolean, velocityPx: Float, thresholdPx: Float) {
        val open = when {
            !released -> committed
            revealed <= 0f -> false
            revealed >= widthPx -> true
            abs(velocityPx) >= thresholdPx -> velocityPx < 0f
            else -> revealed >= widthPx * .5f
        }
        settle(open)
    }
}

private fun Modifier.panelDrag(motion: ChatPanelMotion, opening: Boolean): Modifier =
    pointerInput(motion, opening) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val tracker = VelocityTracker()
            tracker.addPosition(down.uptimeMillis, down.position)
            val start =
                awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                    if ((!opening || over < 0) &&
                        change.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis
                    ) {
                        change.consume()
                        motion.begin()
                        motion.dragBy(over)
                    }
                } ?: return@awaitEachGesture
            tracker.addPosition(start.uptimeMillis, start.position)
            var released = false
            try {
                released = horizontalDrag(start.id) { change ->
                    motion.dragBy(change.positionChange().x)
                    tracker.addPosition(change.uptimeMillis, change.position)
                    change.consume()
                }
            } finally {
                // A pause before lifting must not turn an old fast move into a fling.
                val up = currentEvent.changes.firstOrNull { it.id == start.id }
                if (up != null) tracker.addPosition(up.uptimeMillis, up.position)
                motion.finish(released, tracker.calculateVelocity().x, 400.dp.toPx())
            }
        }
    }

internal fun Modifier.openChatSidePanel(motion: ChatPanelMotion?): Modifier {
    if (motion == null) return this
    return semantics {
        customActions = listOf(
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
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val panelWidth = minOf(420.dp, maxWidth - 32.dp).coerceAtLeast(1.dp)
        val widthPx = with(LocalDensity.current) { panelWidth.roundToPx().coerceAtLeast(1).toFloat() }
        val motion = remember(owner, widthPx, reduced, available, scheduleNavigation) {
            ChatPanelMotion(scope, widthPx, reduced, scheduleNavigation::canLeavePane) {
                keyboard?.hide()
                focus.clearFocus(force = true)
            }
        }
        DisposableEffect(motion) { onDispose { motion.reset() } }
        val covering = available && motion.covering
        val close: () -> Unit = { motion.settle(false) }
        Box(if (covering) Modifier.clearAndSetSemantics {} else Modifier) {
            CompositionLocalProvider(LocalPaneBackEnabled provides (LocalPaneBackEnabled.current && !covering)) {
                content(motion.takeIf { available }, covering)
            }
        }
        if (covering) {
            DisposableEffect(scheduleNavigation) {
                scheduleNavigation.sidePanelOpen = true
                onDispose { scheduleNavigation.sidePanelOpen = false }
            }
            BackHandler { if (!scheduleNavigation.backInPane()) close() }
            // Track the closing gesture in the fixed viewport, not on the moving sheet.
            Box(Modifier.matchParentSize().panelDrag(motion, opening = false)) {
                Box(
                    Modifier.matchParentSize()
                        .graphicsLayer { alpha = .32f * motion.revealed / widthPx }
                        .background(MaterialTheme.colorScheme.scrim)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = "收起右侧栏",
                            onClick = close,
                        ),
                )
                Surface(
                    modifier = Modifier.align(Alignment.CenterEnd)
                        .offset { IntOffset((widthPx - motion.revealed).roundToInt(), 0) }
                        .width(panelWidth).fillMaxHeight()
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
                    shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Column {
                        Box(Modifier.weight(1f)) {
                            CompositionLocalProvider(LocalPaneBackEnabled provides true) {
                                key(owner, active) { secondary(active, close) }
                            }
                        }
                        if (pageOrder.size > 1) {
                            HermesSegmentedControl(
                                options = pageOrder.map { if (it == SplitSecondaryPane.SUBAGENT) "子代理" else it.label },
                                selectedIndex = pageOrder.indexOf(active),
                                onSelect = { if (scheduleNavigation.canLeavePane()) chosen = pageOrder[it] },
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
