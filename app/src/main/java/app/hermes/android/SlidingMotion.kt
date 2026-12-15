package app.hermes.android

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/** One coordinate, in tab widths. A gesture owns the highlight until release, even between two pages. */
@Stable
internal class SlidingMotion(
    initial: Int,
    private val scope: CoroutineScope,
    private val reduced: State<Boolean>,
    private val external: State<(() -> Float)?>,
) : State<Float> {
    private var coordinate by mutableFloatStateOf(initial.toFloat())
    private var local by mutableStateOf(false)
    var held by mutableStateOf(false)
        private set
    private var target by androidx.compose.runtime.mutableIntStateOf(initial)
    private var animation: Job? = null

    override val value: Float
        get() = when {
            local -> coordinate
            reduced.value -> target.toFloat()
            else -> external.value?.invoke() ?: coordinate
        }

    fun select(index: Int) {
        if (held) return
        if (external.value != null) {
            target = index
            return
        }
        if (target != index || reduced.value) settle(index)
    }

    fun follow(x: Float) {
        if (!held) {
            animation?.cancel()
            held = true
        }
        coordinate = x
        local = true
    }

    fun settle(index: Int, velocity: Float = 0f) {
        animation?.cancel()
        held = false
        target = index
        val end = index.toFloat()
        val start = value
        if (reduced.value || abs(end - start) < .001f && external.value == null) {
            coordinate = end
            local = false
            return
        }
        coordinate = start
        local = true
        animation = scope.launch {
            if (abs(end - start) >= .001f) {
                animate(
                    start, end,
                    initialVelocity = velocity.coerceIn(-6f, 6f),
                    animationSpec = spring(dampingRatio = .85f, stiffness = 515f, visibilityThreshold = .002f),
                ) { x, _ -> coordinate = x }
            }
            coordinate = end
            if (external.value != null) {
                val startTime = androidx.compose.runtime.withFrameMillis { it }
                while (abs((external.value?.invoke() ?: end) - end) > .01f &&
                    androidx.compose.runtime.withFrameMillis { it } - startTime < 290
                ) {
                    // Wait only for the source already animating to the same destination.
                }
            }
            local = false
        }
    }

    fun releaseToSource() {
        if (!held && external.value != null) {
            animation?.cancel()
            local = false
        }
    }
}

@Composable
internal fun rememberSlidingMotion(
    selected: Int,
    position: (() -> Float)? = null,
): SlidingMotion {
    val scope = rememberCoroutineScope()
    val reduced = rememberUpdatedState(rememberReducedMotion())
    val source = rememberUpdatedState(position)
    val motion = remember { SlidingMotion(selected, scope, reduced, source) }
    LaunchedEffect(selected, reduced.value) { motion.select(selected) }
    return motion
}

/** Only horizontal drags claim the strip. Taps, talkback and the unread badge keep their own targets. */
@Composable
internal fun Modifier.slideSelection(
    motion: SlidingMotion,
    count: Int,
    selected: Int,
    enabled: Boolean = true,
    onSelect: (Int) -> Unit,
): Modifier {
    val current by rememberUpdatedState(selected)
    val choose by rememberUpdatedState(onSelect)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    if (!enabled || count <= 1) return this
    return pointerInput(motion, count, rtl) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val cell = size.width.toFloat() / count
            if (cell <= 0f) return@awaitEachGesture
            val direction = if (rtl) -1f else 1f
            fun logical(x: Float): Float = (if (rtl) size.width - x else x) / cell - .5f
            val touch = logical(down.position.x)
            val start = motion.value
            val grip = if (abs(touch - start) <= .5f) touch - start else 0f
            val velocity = VelocityTracker()
            velocity.addPosition(down.uptimeMillis, down.position)
            val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { event, _ -> event.consume() }
                ?: return@awaitEachGesture
            val last = count - 1
            fun move(x: Float) = motion.follow((logical(x) - grip).coerceIn(0f, last.toFloat()))
            var finished = false
            try {
                velocity.addPosition(drag.uptimeMillis, drag.position)
                move(drag.position.x)
                val released = horizontalDrag(drag.id) { change ->
                    velocity.addPosition(change.uptimeMillis, change.position)
                    move(change.position.x)
                    change.consume()
                }
                val up = currentEvent.changes.firstOrNull { it.id == drag.id }
                if (up != null) velocity.addPosition(up.uptimeMillis, up.position)
                val speed = direction * velocity.calculateVelocity().x / cell
                val travel = (speed * .045f).coerceIn(-.22f, .22f)
                val target = if (released) (motion.value + travel).roundToInt().coerceIn(0, last) else current
                motion.settle(target, if (released) speed else 0f)
                finished = true
                if (released && target != current) choose(target)
            } finally {
                if (!finished) motion.settle(current)
            }
        }
    }
}
