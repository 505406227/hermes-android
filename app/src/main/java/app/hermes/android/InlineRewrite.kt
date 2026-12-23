package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** The edit buffer is isolated from the real draft, queued prompts, files and references. */
internal class InlineRewrite(
    val original: String,
    val message: ChatMsg? = null,
    val roomEvent: HostedGroupEvent? = null,
    val revision: TranscriptFingerprint? = null,
    val rewind: Boolean = false,
    val laterTurns: Int = 0,
    val originalReply: DraftReply? = if (message?.replyTo == null) null else invalidDraftReply,
) {
    val editor = TextFieldState(original)
    var submitting by mutableStateOf(false)
    var failed by mutableStateOf(false)
    val hasFiles =
        message?.let { it.attachmentNames.isNotEmpty() || it.attachmentIds.isNotEmpty() || it.hasHiddenOriginalAttachments } == true ||
            roomEvent?.files?.isNotEmpty() == true

    init {
        require((message == null) != (roomEvent == null))
        require(!rewind || message != null)
    }
}

/** Back closes the editor, but a different unsent text belongs to its own draft slot. */
internal fun SessionState.leaveRewrite(edit: InlineRewrite): Boolean {
    if (rewrite !== edit || edit.submitting) return false
    val text = edit.editor.text.toString()
    if (text.isBlank() || text == edit.original) {
        finishRewrite(edit, handedOff = true)
    } else {
        if (!saveRewrite(edit, sync = true)) {
            queueNotice = "未能保存修改。请复制文字后再关闭。"
            return false
        }
        rewrite = null
    }
    return true
}

internal data class GroupRewriteActions(
    val before: Long? = null,
    val edit: ((HostedGroupEvent) -> Unit)? = null,
)

internal val LocalGroupRewrite = staticCompositionLocalOf { GroupRewriteActions() }

@Composable
internal fun InlineRewriteComposer(
    draft: InlineRewrite,
    valid: Boolean,
    onCancel: () -> Unit,
    onFocusChanged: ((Boolean) -> Unit)?,
    branch: ((String) -> Unit)? = null,
    submit: (String) -> Boolean,
) {
    val scheme = MaterialTheme.colorScheme
    val focus = remember(draft) { FocusRequester() }
    val text = draft.editor.text.toString()
    var confirming by remember(draft) { mutableStateOf(false) }
    LaunchedEffect(draft) { focus.requestFocus() }
    BackHandler(enabled = LocalPaneBackEnabled.current && !draft.submitting) { onCancel() }

    fun send() {
        confirming = false
        if (valid && !draft.submitting && text.isNotBlank()) draft.failed = !submit(text)
    }
    Column(Modifier.fillMaxWidth().testTag("inline-rewrite").padding(horizontal = 12.dp, vertical = 8.dp)) {
        if (!draft.rewind) {
            Text(
                if (draft.hasFiles) "将另发文字。原消息和附件不变。" else "将作为新消息发送。原消息不变。",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(start = 12.dp, bottom = 5.dp),
            )
        }
        draft.originalReply?.let {
            Text(
                "原消息引用 · ${it.excerpt}",
                maxLines = 2,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(start = 12.dp, bottom = 5.dp),
            )
        }
        if (draft.submitting || !valid || draft.failed) {
            Text(
                when {
                    draft.submitting -> "正在核对，修改已保留"
                    !valid -> "会话已更新，修改已保留"
                    else -> "未能发送，修改已保留"
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (draft.submitting) scheme.onSurfaceVariant else scheme.error,
                modifier = Modifier.padding(start = 12.dp, bottom = 5.dp),
            )
        }
        if (branch != null) {
            HermesButton(
                "在新分支中另存修改",
                { branch(text) },
                style = HermesButtonStyle.Text,
                leadingIcon = AppIconName.Branch,
                enabled = valid && !draft.submitting && text.isNotBlank(),
                maxLines = 2,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .background(scheme.surfaceContainerHigh, RoundedCornerShape(24.dp))
                .testTag("composer-surface"),
        ) {
            ComposerInputRows(
                inline = true,
                editor = {
                    BasicTextField(
                        state = draft.editor,
                        readOnly = draft.submitting,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 10.dp, horizontal = 4.dp)
                                .focusRequester(focus)
                                .onFocusChanged { onFocusChanged?.invoke(it.isFocused) }
                                .testTag("composer-text"),
                        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface),
                        cursorBrush = SolidColor(scheme.primary),
                    )
                },
                leading = { HermesIconButton(AppIconName.Close, "取消重写", onClick = onCancel, enabled = !draft.submitting) },
                trailing = {
                    HermesIconButton(
                        AppIconName.Send,
                        if (draft.rewind) "发送修改" else "作为新消息发送",
                        onClick = { if (draft.rewind) confirming = true else send() },
                        enabled = valid && !draft.submitting && text.isNotBlank(),
                    )
                },
            )
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("回退并重新发送？") },
            text = {
                val detail = if (draft.laterTurns == 0) "本轮" else "本轮和后续 ${draft.laterTurns} 轮"
                Text(
                    "将从服务器移除${detail}的消息，再发送修改后的内容。已执行的工具操作不会撤销。" +
                        if (draft.hasFiles) "无法带回原附件时不会回退。" else "",
                )
            },
            confirmButton = { TextButton(enabled = valid && text.isNotBlank(), onClick = ::send) { Text("回退并发送") } },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("继续编辑") } },
        )
    }
}
