package app.hermes.android

import androidx.annotation.DrawableRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Capture the side only. Never consume a press, compete with scrolling, or open a menu ourselves. */
internal class MenuPressSide {
    var onRight = false
        private set

    fun recordDown(
        x: Float,
        width: Int,
    ) {
        onRight = x > width / 2f
    }
}

internal fun Modifier.trackMenuPress(
    side: MenuPressSide,
    enabled: Boolean = true,
): Modifier {
    if (!enabled) return this
    return pointerInput(side) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            side.recordDown(down.position.x, size.width)
        }
    }
}

/** Use a narrow anchor on the pressed side without affecting the row measurement. */
@Composable
internal fun BoxScope.PressedActionMenu(
    side: MenuPressSide,
    close: () -> Unit,
    actions: @Composable ColumnScope.() -> Unit,
) {
    Box(
        Modifier.matchParentSize().padding(horizontal = 10.dp),
        contentAlignment =
            if (side.onRight ==
                (LocalLayoutDirection.current == LayoutDirection.Ltr)
            ) {
                Alignment.CenterEnd
            } else {
                Alignment.CenterStart
            },
    ) {
        Box(Modifier.fillMaxHeight().width(1.dp)) {
            ContextActionMenu(true, close, actions)
        }
    }
}

@Composable
internal fun ContextActionMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    actions: @Composable ColumnScope.() -> Unit,
) {
    // A new opening starts at the first action. Keep the previous offset during the exit animation.
    val last = remember { arrayOfNulls<ScrollState>(1) }
    val scroll =
        if (expanded) {
            val opening = remember { ScrollState(0) }
            SideEffect { last[0] = opening }
            opening
        } else {
            last[0] ?: return
        }
    DropdownMenu(
        expanded = expanded,
        scrollState = scroll,
        onDismissRequest = onDismissRequest,
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.widthIn(min = 196.dp, max = 272.dp).testTag("context-actions"),
        content = actions,
    )
}

@Composable
internal fun ContextActionItem(
    label: String,
    @DrawableRes icon: Int,
    destructive: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val ink =
        when {
            !enabled -> scheme.onSurface.copy(alpha = .38f)
            destructive -> scheme.error
            else -> scheme.onSurface
        }
    val align = if (LocalLayoutDirection.current == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left
    DropdownMenuItem(
        modifier = Modifier.heightIn(min = HandTarget),
        text = {
            Text(
                label,
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodyLarge,
                color = ink,
                textAlign = align,
            )
        },
        leadingIcon = {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = if (enabled && !destructive) scheme.primary else ink,
            )
        },
        enabled = enabled,
        onClick = onClick,
    )
}
