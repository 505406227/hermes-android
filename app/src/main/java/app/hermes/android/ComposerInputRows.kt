package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

internal enum class ComposerLayoutVariant {
    UnifiedTwoRow,
    CompactWithFooterStrip,
    MinimalWithSheet,
}

internal fun shouldStackComposerChoices(
    inline: Boolean,
    hasChoices: Boolean,
    availableWidthPx: Int,
    minInlineWidthPx: Int,
    hasBoundedHeight: Boolean,
    remainingHeightPx: Int,
    minStackRoomPx: Int,
): Boolean =
    !inline &&
        hasChoices &&
        availableWidthPx < minInlineWidthPx &&
        (!hasBoundedHeight || remainingHeightPx >= minStackRoomPx)

/** The editor stays in one composition slot as the IME changes the available height. */
@Composable
internal fun ComposerInputRows(
    inline: Boolean,
    editor: @Composable () -> Unit,
    leading: @Composable RowScope.() -> Unit,
    trailing: @Composable RowScope.() -> Unit,
    choices: (@Composable () -> Unit)? = null,
) {
    Layout(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
        content = {
            Box { editor() }
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = leading,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = trailing,
            )
            // Keep model/reasoning triggers on the unified Row 2 on normal phones so there is
            // zero 3rd-row void between '+' and send. Stack only when extreme font scale narrows space.
            Box { if (!inline) choices?.invoke() }
        },
    ) { slots, constraints ->
        val free = constraints.copy(minWidth = 0, minHeight = 0)
        val gap = 4.dp.roundToPx()
        val end = slots[2].measure(free)
        val remaining = (free.maxWidth - end.width - gap).coerceAtLeast(0)
        val leadLimit = if (inline) (remaining - 88.dp.roundToPx()).coerceAtLeast(0) else remaining
        val start = slots[1].measure(free.copy(maxWidth = leadLimit))
        val available = (remaining - start.width - gap).coerceAtLeast(0)
        val actionBar = maxOf(start.height, end.height)
        val pad = if (inline) 3.dp.roundToPx() else 0
        val bottom = if (inline) pad else 0
        val hasChoices = !inline && choices != null
        // Keep Row 2 unified on portrait phones (360dp / 390dp / 412dp at 1.0x-1.3x).
        // Stack onto its own row only when narrow + large accessibility font scale leaves too little room.
        val minInlineWidth = (156.dp * fontScale.coerceAtLeast(1f)).roundToPx()
        val minStackRoom = maxOf(48.dp.roundToPx(), (36.dp * fontScale.coerceAtMost(1.5f)).roundToPx())
        val prelimFieldFloor = if (free.hasBoundedHeight) 30.dp.roundToPx() else 0
        val prelimRemainingHeight =
            if (free.hasBoundedHeight) free.maxHeight - actionBar - pad - bottom - prelimFieldFloor else Int.MAX_VALUE
        val stack =
            shouldStackComposerChoices(
                inline = inline,
                hasChoices = hasChoices,
                availableWidthPx = available,
                minInlineWidthPx = minInlineWidth,
                hasBoundedHeight = free.hasBoundedHeight,
                remainingHeightPx = prelimRemainingHeight,
                minStackRoomPx = minStackRoom,
            )
        val controls: Placeable
        val field: Placeable
        val controlsHeight: Int
        if (stack) {
            val controlsMaxHeight =
                if (free.hasBoundedHeight) {
                    (free.maxHeight - actionBar - pad - bottom - prelimFieldFloor).coerceAtLeast(0)
                } else {
                    Constraints.Infinity
                }
            controls =
                slots[3].measure(
                    free.copy(
                        maxWidth = free.maxWidth,
                        maxHeight = controlsMaxHeight,
                    ),
                )
            controlsHeight = controls.height
            field =
                slots[0].measure(
                    if (free.hasBoundedHeight) {
                        free.copy(maxHeight = (free.maxHeight - actionBar - controlsHeight - pad - bottom).coerceAtLeast(0))
                    } else {
                        free
                    },
                )
        } else {
            field =
                slots[0].measure(
                    if (inline) {
                        free.copy(maxWidth = (remaining - start.width - gap).coerceAtLeast(0))
                    } else if (free.hasBoundedHeight) {
                        free.copy(maxHeight = (free.maxHeight - actionBar - pad - bottom).coerceAtLeast(0))
                    } else {
                        free
                    },
                )
            controls =
                if (!hasChoices) {
                    slots[3].measure(free.copy(maxWidth = 0, maxHeight = 0))
                } else {
                    val controlsMaxHeight =
                        if (free.hasBoundedHeight) {
                            (free.maxHeight - field.height - pad - bottom).coerceAtLeast(0)
                        } else {
                            Constraints.Infinity
                        }
                    slots[3].measure(
                        free.copy(
                            maxWidth = available,
                            maxHeight = controlsMaxHeight,
                        ),
                    )
                }
            controlsHeight = 0
        }
        val bar = if (stack) actionBar else maxOf(actionBar, controls.height)
        val body = if (inline) maxOf(bar, field.height) else bar + field.height + controlsHeight
        val height = constraints.constrainHeight(body + pad + bottom)
        val mid =
            if (inline) {
                if (field.height > bar) height - bottom - bar / 2 else height / 2
            } else {
                field.height + controlsHeight + pad + bar / 2
            }
        layout(free.maxWidth, height) {
            val fieldY = if (inline) ((height - field.height) / 2).coerceAtLeast(pad) else 0
            field.placeRelative(if (inline) start.width + gap else 0, fieldY)
            if (hasChoices) {
                if (stack) {
                    controls.placeRelative(0, field.height + pad)
                } else {
                    controls.placeRelative(start.width + gap, mid - controls.height / 2)
                }
            }
            start.placeRelative(0, mid - start.height / 2)
            end.placeRelative(free.maxWidth - end.width, mid - end.height / 2)
        }
    }
}
