package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties

@Composable
internal fun UnreadBadge(
    unread: UnreadSnapshot,
    tag: String,
    clear: (UnreadSnapshot) -> Unit,
    modifier: Modifier = Modifier,
    all: Boolean = false,
    dot: Boolean = false,
) {
    if (unread.count <= 0) return
    var travel by remember(tag) { mutableStateOf(Offset.Zero) }
    var armed by remember(tag) { mutableStateOf(false) }
    val feedback = LocalHapticFeedback.current
    val snapshot by rememberUpdatedState(unread)
    val acknowledge by rememberUpdatedState(clear)
    val label = if (all) "全部标为已读" else "标为已读"
    Box(
        modifier
            .size(HandTarget)
            .testTag(tag)
            .clearAndSetSemantics {
                stateDescription = if (dot) "已标为未读" else "${unread.count} 项未读"
                customActions = listOf(CustomAccessibilityAction(label) { clear(unread); true })
            }
            .pointerInput(tag) {
                val threshold = 52.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val captured = snapshot
                    fun move(position: Offset) {
                        travel = position - down.position
                        val next = travel.getDistance() >= threshold
                        if (next && !armed) feedback.performHapticFeedback(HapticFeedbackType.LongPress)
                        armed = next
                    }
                    val start = awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                        ?: return@awaitEachGesture
                    try {
                        move(start.position)
                        val released = drag(start.id) { change ->
                            change.consume()
                            move(change.position)
                        }
                        if (released && armed) acknowledge(captured)
                    } finally {
                        travel = Offset.Zero
                        armed = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (travel == Offset.Zero) {
            Counter(unread.count, dot, false)
        } else {
            Popup(
                alignment = Alignment.Center,
                offset = travel.round(),
                properties = PopupProperties(focusable = false, clippingEnabled = false),
            ) {
                Counter(unread.count, dot && !armed, armed)
            }
        }
    }
}

@Composable
private fun Counter(count: Int, dot: Boolean, armed: Boolean) {
    val colors = MaterialTheme.colorScheme
    val size = when {
        armed -> Modifier.size(30.dp)
        dot -> Modifier.size(12.dp)
        else -> Modifier.widthIn(min = 21.dp).heightIn(min = 21.dp)
    }
    Box(
        size.background(if (armed) colors.primary else colors.error, CircleShape)
            .border(1.5.dp, colors.surface, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        if (armed) {
            Icon(painterResource(R.drawable.ic_check), "松开标为已读", Modifier.size(18.dp), tint = colors.onPrimary)
        } else if (!dot) {
            Text(
                if (count > 99) "99+" else count.toString(),
                Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                style = MaterialTheme.typography.labelSmall,
                fontSize = 11.sp,
                maxLines = 1,
                fontWeight = FontWeight.Bold,
                color = colors.onError,
            )
        }
    }
}
