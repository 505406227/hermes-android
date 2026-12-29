package app.hermes.android

import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type

/**
 * Blocks Copy/Cut context-menu entries and hardware key chords while [active] is true,
 * keeping Paste, SelectAll, Autofill, and normal editing keys working.
 */
internal fun Modifier.blockSecretCopyCut(active: Boolean = true): Modifier {
    if (!active) return this
    return this
        .filterTextContextMenuComponents {
            it.key != TextContextMenuKeys.CopyKey && it.key != TextContextMenuKeys.CutKey
        }.onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val key = event.key
            when {
                key == Key.Copy || key == Key.Cut -> true
                (event.isCtrlPressed || event.isMetaPressed) &&
                    (key == Key.C || key == Key.X || key == Key.Insert || key == Key.NumPadInsert) -> true
                event.isShiftPressed && key == Key.Delete -> true
                else -> false
            }
        }
}

internal fun sanitizeSingleLineSecretInput(value: String): String = value.replace("\r", "").replace("\n", "")
