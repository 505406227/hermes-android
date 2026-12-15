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
    original: String,
    val message: ChatMsg? = null,
    val roomEvent: HostedGroupEvent? = null,
    val revision: TranscriptFingerprint? = null,
    val rewind: Boolean = false,
    val laterTurns: Int = 0,
) {
    val editor = TextFieldState(original)
    val hasFiles = message?.let { it.attachmentNames.isNotEmpty() || it.attachmentIds.isNotEmpty() || it.hasHiddenOriginalAttachments } == true ||
        roomEvent?.files?.isNotEmpty() == true

    init {
        require((message == null) != (roomEvent == null))
        require(!rewind || message != null)
    }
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
    submit: (String) -> Boolean,
) {
    val scheme = MaterialTheme.colorScheme
    val focus = remember(draft) { FocusRequester() }
    val text = draft.editor.text.toString()
    var confirming by remember(draft) { mutableStateOf(false) }
    var failed by remember(draft) { mutableStateOf(false) }
    LaunchedEffect(draft) { focus.requestFocus() }
    BackHandler { onCancel() }

    fun send() {
        confirming = false
        if (valid && text.isNotBlank()) failed = !submit(text.trim())
    }
    Column(Modifier.fillMaxWidth().testTag("inline-rewrite").padding(horizontal = 12.dp, vertical = 8.dp)) {
        val label =
            when {
                !valid -> "会话已更新，重写未发送"
                failed -> "暂时无法发送，修改已保留"
                draft.roomEvent != null -> if (draft.hasFiles) "仅重发文字，原群消息和附件保留" else "重写将作为新消息发送，原群记录保留"
                !draft.rewind -> "以新消息发送，原记录保留"
                draft.hasFiles -> "重写消息 · 沿用原附件"
                else -> "重写消息"
            }
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (valid && !failed) scheme.onSurfaceVariant else scheme.error,
            modifier = Modifier.padding(start = 12.dp, bottom = 5.dp),
        )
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
                leading = { HermesIconButton(AppIconName.Close, "取消重写", onClick = onCancel) },
                trailing = {
                    HermesIconButton(
                        AppIconName.Send,
                        "发送重写消息",
                        onClick = { if (draft.rewind) confirming = true else send() },
                        enabled = valid && text.isNotBlank(),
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
                Text("将从服务器移除${detail}的消息，再发送修改后的内容。")
            },
            confirmButton = { TextButton(enabled = valid && text.isNotBlank(), onClick = ::send) { Text("回退并发送") } },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("继续编辑") } },
        )
    }
}
