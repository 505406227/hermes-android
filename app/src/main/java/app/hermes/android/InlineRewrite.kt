package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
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
    val keyboardEdits = KeyboardEditWitness(editor)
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
    val isDark = scheme.surface.luminance() < 0.5f
    val cardShape = RoundedCornerShape(22.dp)
    val messageScale = LocalHermesAppearance.current.readingSize.factor
    val bodyStyle = MaterialTheme.typography.bodyMedium
    val inputStyle =
        bodyStyle.copy(
            color = scheme.onSurface,
            fontSize = bodyStyle.fontSize * messageScale,
            lineHeight = bodyStyle.lineHeight * messageScale,
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
        )
    val focus = remember(draft) { FocusRequester() }
    val text = draft.editor.text.toString()
    var confirming by remember(draft) { mutableStateOf(false) }
    var waitingInputNotice by remember(draft, text) { mutableStateOf(false) }
    val composerLabels = LocalHermesLocale.current.composerLabels
    LaunchedEffect(draft) { focus.requestFocus() }
    BackHandler(enabled = LocalPaneBackEnabled.current && !draft.submitting) { onCancel() }

    fun holdUnsettledInput(): Boolean {
        if (draft.keyboardEdits.awaitingInput) {
            waitingInputNotice = true
            return true
        }
        waitingInputNotice = false
        return false
    }

    fun send() {
        if (holdUnsettledInput()) {
            confirming = false
            return
        }
        confirming = false
        if (valid && !draft.submitting && text.isNotBlank()) draft.failed = !submit(text)
    }
    val showUpdating = waitingInputNotice
    val hasHeaderInfo =
        !draft.rewind ||
            draft.originalReply != null ||
            draft.submitting ||
            !valid ||
            draft.failed ||
            showUpdating
    Column(Modifier.fillMaxWidth().testTag("inline-rewrite").padding(vertical = 6.dp)) {
        if (hasHeaderInfo) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .background(scheme.surfaceContainerLow, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!draft.rewind) {
                    Text(
                        if (draft.hasFiles) "将另发文字。原消息和附件不变。" else "将作为新消息发送。原消息不变。",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                draft.originalReply?.let {
                    Text(
                        "原消息引用 · ${it.excerpt}",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                    )
                }
                if (draft.submitting || !valid || draft.failed || showUpdating) {
                    Text(
                        when {
                            showUpdating -> composerLabels.notice(ComposerBlock.TextUpdating)
                            draft.submitting -> "正在核对，修改已保留"
                            !valid -> "会话已更新，修改已保留"
                            else -> "未能发送，修改已保留"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = if (draft.submitting || showUpdating) scheme.onSurfaceVariant else scheme.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (branch != null) {
            HermesButton(
                "在新分支中另存修改",
                {
                    if (!holdUnsettledInput()) branch(text)
                },
                style = HermesButtonStyle.Text,
                leadingIcon = AppIconName.Branch,
                enabled = valid && !draft.submitting && text.isNotBlank(),
                maxLines = 2,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    shadowElevation = if (isDark) 0f else 1.dp.toPx()
                    shape = cardShape
                    clip = true
                }.background(scheme.surfaceContainerHigh, cardShape)
                .border(0.75.dp, scheme.outlineVariant.copy(alpha = 0.45f), cardShape)
                .testTag("composer-surface"),
        ) {
            ComposerInputRows(
                inline = true,
                editor = {
                    BasicTextField(
                        state = draft.editor,
                        inputTransformation = draft.keyboardEdits,
                        readOnly = draft.submitting,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .padding(vertical = 10.dp, horizontal = 4.dp)
                                .focusRequester(focus)
                                .onFocusChanged { onFocusChanged?.invoke(it.isFocused) }
                                .keepKeyboardOrder(
                                    draft.keyboardEdits,
                                    allowed = { !draft.submitting },
                                    multiline = true,
                                )
                                .testTag("composer-text"),
                        lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 5),
                        textStyle = inputStyle,
                        cursorBrush = SolidColor(scheme.primary),
                    )
                },
                leading = { HermesIconButton(AppIconName.Close, "取消重写", onClick = onCancel, enabled = !draft.submitting) },
                trailing = {
                    HermesSendFab(
                        onClick = {
                            if (holdUnsettledInput()) return@HermesSendFab
                            if (draft.rewind) confirming = true else send()
                        },
                        enabled = valid && !draft.submitting && text.isNotBlank(),
                        contentDescription = if (draft.rewind) "发送修改" else "作为新消息发送",
                    )
                },
            )
        }
    }
    if (confirming) {
        val detail = if (draft.laterTurns == 0) "本轮" else "本轮和后续 ${draft.laterTurns} 轮"
        HermesConfirmDialog(
            title = "回退并重新发送？",
            impact =
                "将从服务器移除${detail}的消息，再发送修改后的内容。已执行的工具操作不会撤销。" +
                    if (draft.hasFiles) "无法带回原附件时不会回退。" else "",
            confirmLabel = "回退并发送",
            cancelLabel = "继续编辑",
            destructive = true,
            confirmEnabled = valid && text.isNotBlank(),
            onConfirm = ::send,
            onDismiss = { confirming = false },
        )
    }
}
