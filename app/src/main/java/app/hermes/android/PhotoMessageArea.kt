package app.hermes.android

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag

@Composable
internal fun Modifier.photoMessageArea(
    drag: ComposerPhotoDrag,
    dock: AttachmentDock,
): Modifier {
    val measured = onGloballyPositioned { drag.messageBounds = it.boundsInRoot() }.testTag("photo-message-area")
    if (!dock.open) return measured
    val close by rememberUpdatedState(dock.close)
    // A child control, a fling, or a text-selection gesture keeps ownership of its own input.
    return measured.pointerInput(drag) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            do {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val pointer = event.changes.singleOrNull() ?: return@awaitEachGesture
                if (pointer.id != down.id ||
                    pointer.isConsumed ||
                    (pointer.position - down.position).getDistance() > viewConfiguration.touchSlop ||
                    pointer.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis ||
                    pointer.position.x < 0f ||
                    pointer.position.x >= size.width ||
                    pointer.position.y < 0f ||
                    pointer.position.y >= size.height
                ) {
                    return@awaitEachGesture
                }
                if (!pointer.pressed) {
                    close()
                    return@awaitEachGesture
                }
            } while (true)
        }
    }
}
