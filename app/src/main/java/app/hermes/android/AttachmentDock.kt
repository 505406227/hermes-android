package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesMotionTokens
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

private enum class DockMode { Closed, Photos, ReturningToKeyboard }

internal fun SessionState.canOpenAttachmentPanel(): Boolean {
    if (directoryViewOnly) return false
    val turn = live ?: return true
    return turn.native != null ||
        (
            turn.finished &&
                turn.parts.none {
                    it is Part.Approval && it.resolved == null || it is Part.Clarify && it.resolved == null
                }
        )
}

internal class AttachmentDock(
    val open: Boolean,
    val visible: Boolean,
    val extraHeight: Dp,
    val size: Modifier,
    val toggle: () -> Unit,
    val close: () -> Unit,
    val edit: () -> Unit,
)

@Composable
internal fun rememberAttachmentDock(
    sessionKey: String,
    enabled: Boolean,
): AttachmentDock {
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val fallback = (configuration.screenHeightDp * .34f).dp.coerceIn(104.dp, 232.dp)
    val keyboardInsets = WindowInsets.ime.exclude(WindowInsets.navigationBars)
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    var mode by remember(sessionKey) { mutableStateOf(DockMode.Closed) }
    var slot by remember(sessionKey, configuration.orientation, density.density) { mutableStateOf(fallback) }
    var exchanging by remember(sessionKey) { mutableStateOf(false) }
    val imeHeight = with(density) { keyboardInsets.getBottom(this).toDp() }
    val active = enabled && mode != DockMode.Closed
    // The parent already consumes the IME. Reserve only the remaining height so both surfaces
    // share the same bottom edge throughout the keyboard's animation.
    val animatedReserve by animateDpAsState(
        if (active) slot else 0.dp,
        if (exchanging && active) snap() else HermesMotionTokens.spatialFastSpec(),
        label = "附件面板高度",
    )
    val reserve = if (exchanging && active) slot else animatedReserve

    fun close() {
        exchanging = false
        mode = DockMode.Closed
    }
    LaunchedEffect(enabled) { if (!enabled) close() }
    BackHandler(enabled = LocalPaneBackEnabled.current && enabled && mode == DockMode.Photos) { close() }
    LaunchedEffect(mode) {
        if (mode == DockMode.ReturningToKeyboard) {
            // Hardware keyboards may never report a bottom inset.
            withTimeoutOrNull(450) {
                snapshotFlow { with(density) { keyboardInsets.getBottom(this).toDp() } }.first { it >= slot - 1.dp }
            }
            close()
        }
    }
    return AttachmentDock(
        open = enabled && mode == DockMode.Photos,
        visible = active || reserve > 0.dp,
        extraHeight = (reserve - imeHeight).coerceAtLeast(0.dp),
        size =
            Modifier.layout { measurable, constraints ->
                // Window insets update before layout, sometimes after composition has already run.
                // Read here, in the same phase as the parent's imePadding.
                val ime = keyboardInsets.getBottom(this)
                val remaining = (reserve.roundToPx() - ime).coerceIn(0, constraints.maxHeight)
                // Keep the controls laid out at their final size while revealing them. A short
                // window or expanded queue can leave less space even with the keyboard closed.
                val capacity = constraints.maxHeight.toLong() + ime
                val content = minOf(slot.roundToPx().toLong(), capacity).toInt()
                val placeable = measurable.measure(constraints.copy(minHeight = content, maxHeight = content))
                layout(placeable.width, remaining) { placeable.placeRelative(0, 0) }
            },
        toggle = {
            if (mode == DockMode.Photos) {
                close()
            } else {
                exchanging = imeHeight > 0.dp
                slot = if (exchanging) imeHeight else fallback
                mode = DockMode.Photos
                focus.clearFocus()
                keyboard?.hide()
            }
        },
        close = ::close,
        edit = {
            if (mode == DockMode.Photos) {
                exchanging = true
                mode = DockMode.ReturningToKeyboard
            }
        },
    )
}
