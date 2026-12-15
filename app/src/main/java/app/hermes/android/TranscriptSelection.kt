package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

internal fun quotedPassage(text: String): String = text.lineSequence().joinToString("\n") { "> $it" } + "\n\n"

internal val LocalGroupSchedulePrompt = staticCompositionLocalOf<((String) -> Unit)?> { null }
internal val LocalSaveTaskTemplate = staticCompositionLocalOf<((String) -> Unit)?> { null }

/** The selection belongs to this container. No clipboard read or temporary clipboard write is needed. */
@Composable
internal fun TranscriptSelection(
    actionLabel: String,
    onSelected: ((String) -> Boolean)?,
    content: @Composable () -> Unit,
) {
    val state = rememberSelectionState()
    val applySelection by rememberUpdatedState(onSelected)
    SelectionContainer(
        state = state,
        modifier =
            Modifier.appendTextContextMenuComponents {
                if (applySelection != null && state.selectedTexts.any { it.text.isNotBlank() }) {
                    item(key = actionLabel, label = actionLabel) {
                        val selected = state.selectedTexts.joinToString("\n") { it.text }
                        if (selected.isNotBlank() && applySelection?.invoke(selected) == true) {
                            state.clear()
                            close()
                        }
                    }
                }
            },
        content = content,
    )
}

@Composable
internal fun UserPromptMenu(
    text: String,
    onSchedule: (String) -> Unit,
) = UserPromptMenu(text, onSchedule, LocalSaveTaskTemplate.current)

@Composable
internal fun UserPromptMenu(
    text: String,
    onSchedule: (String) -> Unit,
    saveTemplate: ((String) -> Unit)?,
    onKeep: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(
            onClick = { open = true },
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_more_horiz),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(4.dp))
            Text("更多", color = scheme.onSurfaceVariant, style = typography.labelMedium)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = scheme.surfaceContainerHigh) {
            DropdownMenuItem(
                leadingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_schedule),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = scheme.onSurfaceVariant,
                    )
                },
                text = { Text("设为定时任务", color = scheme.onSurface, style = typography.bodyMedium) },
                onClick = {
                    open = false
                    onSchedule(text)
                },
            )
            if (onShare != null) {
                DropdownMenuItem(
                    text = { Text("分享这轮") },
                    onClick = {
                        open = false
                        onShare()
                    },
                )
            }
            if (onKeep != null) {
                DropdownMenuItem(
                    text = { Text("保留到产出物", color = scheme.onSurface, style = typography.bodyMedium) },
                    onClick = {
                        open = false
                        onKeep()
                    },
                )
            }
            if (saveTemplate != null) {
                DropdownMenuItem(
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_template),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = scheme.onSurfaceVariant,
                        )
                    },
                    text = { Text("保存为任务模板", color = scheme.onSurface, style = typography.bodyMedium) },
                    onClick = {
                        open = false
                        saveTemplate(text)
                    },
                )
            }
        }
    }
}

@Composable
internal fun TranscriptItemMenu(
    open: Boolean,
    keep: (() -> Unit)?,
    share: (() -> Unit)?,
    dismiss: () -> Unit,
) {
    DisableSelection {
        DropdownMenu(expanded = open, onDismissRequest = dismiss) {
            if (share != null) {
                DropdownMenuItem(text = { Text("分享这轮") }, onClick = {
                    dismiss()
                    share()
                })
            }
            if (keep != null) {
                DropdownMenuItem(text = { Text("保留到产出物") }, onClick = {
                    dismiss()
                    keep()
                })
            }
        }
    }
}
