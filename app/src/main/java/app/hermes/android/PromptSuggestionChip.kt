package app.hermes.android

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow

@Composable
internal fun PromptSuggestionChip(
    actions: NativeComposerActions,
    editorFocus: FocusRequester,
) {
    val session = actions.session
    val candidate = session.suggestion ?: return
    val text = candidate.text ?: return

    fun allowed() =
        actions.owner.allowed() &&
            actions.state.current === session &&
            session.suggestion === candidate &&
            session.acceptsSuggestion() &&
            candidate.valid(text)
    if (!allowed()) return

    fun dismiss() {
        if (session.suggestion === candidate) session.suggestion = null
        candidate.close()
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            onClick = {
                if (allowed() && session.fillSuggestion(candidate, text)) {
                    dismiss()
                    editorFocus.requestFocus()
                }
            },
            modifier =
                Modifier
                    .weight(1f)
                    .testTag("prompt-suggestion")
                    .semantics { contentDescription = "将下一句建议填入草稿，$text" },
        ) {
            Text(
                "建议 · $text",
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(onClick = ::dismiss) { Text("隐藏") }
    }
}
