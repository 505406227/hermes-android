package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow

/** A direct fork copies through the original user row. An edit is a separate, unsent draft. */
internal class QuestionFork(
    val message: ChatMsg,
    val draft: String?,
    val current: () -> Boolean,
    val start: () -> Unit,
)

internal fun SessionState.acceptsForkDraft() =
    !hasComposerDraft &&
        pendingText.isBlank() &&
        nativePending == null &&
        !running &&
        !directoryViewOnly &&
        !previewUnavailable &&
        !placeholderSid &&
        !stale

@Composable
internal fun QuestionForkDialog(
    review: QuestionFork,
    close: () -> Unit,
    onConfirm: () -> Unit = {
        if (review.current()) review.start()
        close()
    },
) {
    val valid = review.current()
    AlertDialog(
        onDismissRequest = close,
        title = { Text("从这次提问创建分支？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (valid) {
                    Text(
                        review.message.timelineDisplayBody(),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text("新分支包含这次提问和之前的对话，不含之后的回复。原会话不变。")
                    if (review.draft != null) {
                        Text("修改的文字另存为新分支草稿，不会发送。")
                        if (review.message.replyTo != null ||
                            review.message.attachmentNames.isNotEmpty() ||
                            review.message.attachmentIds.isNotEmpty() ||
                            review.message.hasHiddenOriginalAttachments
                        ) {
                            Text("草稿不重复添加原提问的附件或引用。")
                        }
                    }
                } else {
                    Text("原会话或连接已变化。请重新选择。")
                }
            }
        },
        dismissButton = { HermesButton("取消", close, style = HermesButtonStyle.Text) },
        confirmButton = {
            HermesButton(
                if (review.draft == null) "创建分支" else "创建分支并存草稿",
                onConfirm,
                enabled = valid,
                maxLines = 2,
            )
        },
    )
}
