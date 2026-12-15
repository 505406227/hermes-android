package app.hermes.android

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

internal class MeetingAddition(
    val original: String,
    val result: String,
)

@Composable
internal fun MeetingDraftReview(
    draft: String,
    onDismiss: () -> Unit,
    onInsert: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("核对会议草稿") },
        text = {
            SelectionContainer {
                Text(draft, modifier = Modifier.verticalScroll(rememberScrollState()))
            }
        },
        confirmButton = { TextButton(onClick = onInsert) { Text("加入草稿") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
