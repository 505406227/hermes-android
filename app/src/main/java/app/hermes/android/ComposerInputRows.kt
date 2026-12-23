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
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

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
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        content = {
            Box { editor() }
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = leading,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
                content = trailing,
            )
            // The chooser must never compete with the attachment or stop button
            // for a tap. Place it on a separate line when the keyboard allows.
            Box { choices?.invoke() }
        },
    ) { slots, constraints ->
        val free = constraints.copy(minWidth = 0, minHeight = 0)
        val end = slots[2].measure(free)
        val remaining = (free.maxWidth - end.width - 4.dp.roundToPx()).coerceAtLeast(0)
        val leadLimit = if (inline) (remaining - 88.dp.roundToPx()).coerceAtLeast(0) else remaining
        val start = slots[1].measure(free.copy(maxWidth = leadLimit))
        val gap = 4.dp.roundToPx()
        val available = (remaining - start.width - gap).coerceAtLeast(0)
        val stack = !inline && choices != null && available < 232.dp.roundToPx() && free.maxHeight >= 172.dp.roundToPx()
        val controls = slots[3].measure(free.copy(maxWidth = if (stack) free.maxWidth else available))
        val controlsHeight = if (stack) controls.height + gap else 0
        val bar = maxOf(start.height, end.height, if (stack) 0 else controls.height)
        val pad = if (inline) 3.dp.roundToPx() else 0
        val bottom = if (inline) pad else 4.dp.roundToPx()
        val field =
            slots[0].measure(
                if (inline) {
                    free.copy(maxWidth = remaining - start.width)
                } else {
                    free.copy(maxHeight = (free.maxHeight - bar - controlsHeight - pad - bottom).coerceAtLeast(0))
                },
            )
        val body = if (inline) maxOf(bar, field.height) else bar + field.height + controlsHeight
        val height = constraints.constrainHeight(body + pad + bottom)
        val mid = if (inline) height / 2 else field.height + controlsHeight + pad + bar / 2
        layout(free.maxWidth, height) {
            field.placeRelative(if (inline) start.width else 0, if (inline) mid - field.height / 2 else 0)
            if (stack) {
                controls.placeRelative(0, field.height + pad)
            } else {
                controls.placeRelative(start.width + gap, mid - controls.height / 2)
            }
            start.placeRelative(0, mid - start.height / 2)
            end.placeRelative(free.maxWidth - end.width, mid - end.height / 2)
        }
    }
}
