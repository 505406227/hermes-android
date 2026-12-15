package app.hermes.android

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import sh.calvin.reorderable.DragGestureDetector
import kotlin.math.abs

internal enum class QueueDeckMode { Stack, Peek, List }

internal class QueueDeckTouch(
    val rowHeight: Float,
    val allowOpening: Boolean,
    val allowClosing: Boolean,
    val bounds: LayoutCoordinates?,
    val onPointer: (Offset) -> Unit,
    val draggingCard: () -> Boolean,
    val resize: (Float) -> Unit,
    val settle: () -> Unit,
)

@Composable
internal fun Modifier.queueDeckGestures(touch: QueueDeckTouch): Modifier {
    val current = rememberUpdatedState(touch)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val initial = current.value
            val layout = initial.bounds ?: return@awaitEachGesture
            if (!layout.isAttached) return@awaitEachGesture
            val origin = layout.localToRoot(down.position)
            val head = down.position.y in 0f..initial.rowHeight
            val initialHeight = layout.size.height.toFloat()
            var resizing = false
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                val active = current.value
                val coordinates = active.bounds ?: break
                if (!coordinates.isAttached) break
                val finger = coordinates.localToRoot(change.position)
                if (active.draggingCard()) {
                    active.onPointer(finger)
                } else if (head) {
                    val dy = origin.y - finger.y
                    if (!resizing &&
                        change.pressed &&
                        change.uptimeMillis - down.uptimeMillis <
                        viewConfiguration.longPressTimeoutMillis
                    ) {
                        val vertical = abs(dy) > abs(finger.x - origin.x)
                        resizing = vertical &&
                            (
                                (initial.allowOpening && dy > viewConfiguration.touchSlop) ||
                                    (initial.allowClosing && dy < -viewConfiguration.touchSlop)
                            )
                    }
                    if (resizing) {
                        change.consume()
                        active.resize(initialHeight + dy)
                    }
                }
            } while (change.pressed)
            if (resizing) current.value.settle()
        }
    }
}

/** The library shares its stop callback between UP and cancellation. Only a real UP commits an outside drop. */
@Composable
internal fun rememberQueueDragDetector(
    lift: (Offset) -> Unit,
    finish: (Boolean) -> Unit,
): DragGestureDetector {
    val latestLift = rememberUpdatedState(lift)
    val latestFinish = rememberUpdatedState(finish)
    return remember {
        DragGestureDetector { start, end, cancel, move ->
            detectDragGesturesAfterLongPress(
                onDragStart = { at ->
                    start(at)
                    latestLift.value(at)
                },
                onDragEnd = {
                    latestFinish.value(true)
                    end()
                },
                onDragCancel = {
                    latestFinish.value(false)
                    cancel()
                },
                onDrag = move,
            )
        }
    }
}
