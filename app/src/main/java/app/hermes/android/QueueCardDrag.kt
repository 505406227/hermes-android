package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal data class HeldQueueCard(
    val entry: QueuedPrompt,
    val number: Int,
    val turn: LiveTurn?,
    val canSteer: Boolean,
    val grab: Offset,
)

internal enum class QueueDrop { Sort, Composer, Steer }

/** The pointer stays in root coordinates while list items exchange places underneath it. */
internal class QueueCardDrag(
    private val scope: CoroutineScope,
    private val hold: (Boolean) -> Unit,
    private val showComposer: (Boolean) -> Unit,
    private val vibrate: () -> Unit,
) {
    var card by mutableStateOf<HeldQueueCard?>(null)
        private set
    var point by mutableStateOf(Offset.Zero)
        private set
    var target by mutableStateOf(QueueDrop.Sort)
        private set
    private var insideComposer = false
    private var hover: Job? = null

    fun lift(
        held: HeldQueueCard,
        finger: Offset,
    ) {
        if (card != null) return
        card = held
        point = finger
        hold(true)
        vibrate()
    }

    fun track(
        finger: Offset,
        composer: Rect,
        top: Float,
        steerDistance: Float,
        allowSteer: Boolean,
    ) {
        if (card == null) return
        point = finger
        val inside = composer.contains(finger)
        if (inside != insideComposer) {
            insideComposer = inside
            hover?.cancel()
            if (inside) {
                hover =
                    scope.launch {
                        delay(100)
                        target = QueueDrop.Composer
                        showComposer(true)
                    }
            } else {
                if (target == QueueDrop.Composer) showComposer(false)
                target = QueueDrop.Sort
            }
        }
        if (inside) {
            if (target == QueueDrop.Steer) target = QueueDrop.Sort
            return
        }
        val threshold = if (target == QueueDrop.Steer) steerDistance * 0.625f else steerDistance
        val next =
            if (allowSteer &&
                finger.y <= top - threshold
            ) {
                QueueDrop.Steer
            } else {
                QueueDrop.Sort
            }
        if (next == QueueDrop.Steer && target != next) vibrate()
        target = next
    }

    fun finish(
        released: Boolean,
        onDrop: (HeldQueueCard, QueueDrop) -> Unit,
    ) {
        val held = card ?: return
        val destination = target
        hover?.cancel()
        hover = null
        insideComposer = false
        card = null
        target = QueueDrop.Sort
        if (destination == QueueDrop.Composer) showComposer(false)
        try {
            if (released) onDrop(held, destination)
        } finally {
            hold(false)
        }
    }
}
