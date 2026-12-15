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
        },
    ) { slots, constraints ->
        val free = constraints.copy(minWidth = 0, minHeight = 0)
        val end = slots[2].measure(free)
        val remaining = (free.maxWidth - end.width - 4.dp.roundToPx()).coerceAtLeast(0)
        val leadLimit = if (inline) (remaining - 88.dp.roundToPx()).coerceAtLeast(0) else remaining
        val start = slots[1].measure(free.copy(maxWidth = leadLimit))
        val bar = maxOf(start.height, end.height)
        val pad = if (inline) 4.dp.roundToPx() else 2.dp.roundToPx()
        val bottom = if (inline) pad else 8.dp.roundToPx()
        val field =
            slots[0].measure(
                if (inline) {
                    free.copy(maxWidth = remaining - start.width)
                } else {
                    free.copy(maxHeight = (free.maxHeight - bar - pad - bottom).coerceAtLeast(0))
                },
            )
        val body = if (inline) maxOf(bar, field.height) else bar + field.height
        val height = constraints.constrainHeight(body + pad + bottom)
        val mid = if (inline) height / 2 else field.height + pad + bar / 2
        layout(free.maxWidth, height) {
            field.placeRelative(if (inline) start.width else 0, if (inline) mid - field.height / 2 else 0)
            start.placeRelative(0, mid - start.height / 2)
            end.placeRelative(free.maxWidth - end.width, mid - end.height / 2)
        }
    }
}
