package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.hermesEdgeSwipeDrawer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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
        animation = scope.launch {
            val duration = (100f + 130f * distance / widthPx).roundToInt()
            animate(revealed, target, animationSpec = tween(duration, easing = FastOutSlowInEasing)) { position, _ ->
                revealed = position
            }
            if (show && revealed >= widthPx) guidance?.mastered()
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
        when {
            !released || !startedClosed || open -> guidance?.cancel()
            peak < widthPx * .5f && revealed >= widthPx * .28f &&
                revealed >= peak * .9f && abs(velocityPx) < thresholdPx -> guidance?.missed()
            else -> guidance?.cancel()
        }
        settle(open)
    }
}

@Composable
private fun Modifier.panelDrag(motion: ChatPanelMotion, opening: Boolean): Modifier =
    hermesEdgeSwipeDrawer(motion, opening, motion::begin, motion::dragBy, motion::finish)

@Composable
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
        val target = if (available) rememberGuidanceTarget(GuidanceCue.Activity, owner to widthPx) else null
        val supportsTasks = SplitSecondaryPane.SUBAGENT in pageOrder
        val motion = remember(owner, widthPx, reduced, available, scheduleNavigation, target, supportsTasks) {
            ChatPanelMotion(scope, widthPx, reduced, scheduleNavigation::canLeavePane, target,
                selectTasks = if (supportsTasks) { { chosen = SplitSecondaryPane.SUBAGENT } } else null,
            ) {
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
        if (!covering && target != null && target.stage != GuidanceStage.Quiet) {
            Box(
                Modifier.align(Alignment.CenterEnd).width(4.dp).height(64.dp)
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
                            onClickLabel = "收起会话活动",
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
                                options = pageOrder.map { it.label },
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
