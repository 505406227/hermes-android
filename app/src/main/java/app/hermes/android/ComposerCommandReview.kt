package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Bind the question and recovery action shown in the dialog, never a newly arrived "last" row. */
internal class ComposerRetry(
    val draft: ComposerCommandDraft,
) {
    private val session = draft.session
    private val turn = session.live
    private val native = turn?.native
    private val admission = native?.admissionId
    val recovery = native?.recoveryAction
    val question = if (turn != null) native?.userMessage else findLastRewindableUserMessage(session.messages)
    val answer =
        session.messages
            .lastOrNull { it.role == "assistant" }
            ?.takeIf { turn == null && question != null && findPrecedingUserForRegenerate(session.messages, it) === question }
    val asNew = turn == null && draft.files.isNotEmpty()

    fun issue(): String? =
        when {
            !draft.current() -> "任务或草稿已变化。请重新选择。"
            turn != null &&
                (
                    turn.finished ||
                        native == null ||
                        native !== turn.native ||
                        admission != native.admissionId ||
                        recovery == null ||
                        recovery != native.recoveryAction ||
                        native.held != null
                ) ->
                "请先核对当前任务。"
            turn != null && draft.files.isNotEmpty() -> "重试使用原消息的附件。请先移除草稿中的附件。"
            draft.queue.hasSources -> "重试使用原问题。请先移除草稿中的引用。"
            turn != null -> null
            !draft.sameHistory() || question == null -> "请先刷新对话，核对最后一个问题。"
            draft.queue.entries.isNotEmpty() || draft.queue.steering != null -> "请先处理排队消息和插话。"
            asNew && (question.plainText.isBlank() || !session.canSubmitInDirectory()) -> "请先核对原问题或新建消息。"
            asNew && question.replyTo != null -> "原问题包含回复。请从原问题选择编辑，核对引用和附件。"
            else -> null
        }

    val action: String get() =
        when (recovery) {
            NativeRecoveryAction.Reconnect -> "核对结果"
            NativeRecoveryAction.BeforeAdmission, NativeRecoveryAction.RetryMessage -> "重试原消息"
            null -> if (asNew) "作为新消息发送" else "重新生成"
        }

    fun retryRequest(): RetryLastRequest? {
        val lockedTurn = turn ?: return null
        val lockedNative = native ?: return null
        val action = recovery ?: return null
        return when (action) {
            NativeRecoveryAction.Reconnect -> RetryLastRequest.inspectOnly(lockedTurn, lockedNative, action)
            NativeRecoveryAction.BeforeAdmission, NativeRecoveryAction.RetryMessage ->
                RetryLastRequest.confirmReplay(lockedTurn, lockedNative, action)
        }
    }

    val effect: String get() =
        when (recovery) {
            NativeRecoveryAction.Reconnect -> "重新连接并查询本轮结果。不会重发原消息或改写记录。"
            NativeRecoveryAction.BeforeAdmission -> "再次提交原消息。保留已有记录。模型和工具可能产生费用。"
            NativeRecoveryAction.RetryMessage -> "Hermes 可能已收到原消息。再次提交可能重复执行工具或扣费。已有记录会保留。"
            null ->
                if (asNew) {
                    "保留已有记录。将上次问题的文字与当前草稿的附件一起发送，不附原文件。可能产生费用。"
                } else {
                    "回退到上次提问前，重新发送原问题和原附件。之后的记录将被替换。工具可能重复执行，模型和工具可能产生费用。"
                }
        }
}

@Composable
internal fun ComposerRetryDialog(
    review: ComposerRetry,
    confirm: () -> Unit,
    dismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(review.action + "？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(review.draft.session.displayTitle, style = MaterialTheme.typography.labelLarge)
                review.question?.let { row ->
                    if (row.plainText.isNotBlank()) Text(row.plainText, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    if (!review.asNew) row.attachmentNames.forEach { Text(it) }
                }
                if (review.asNew) review.draft.files.forEach { Text(it.name) }
                Text(review.effect)
            }
        },
        confirmButton = { TextButton(onClick = confirm) { Text(review.action) } },
        dismissButton = { TextButton(onClick = dismiss) { Text("返回核对") } },
    )
}

@Composable
internal fun ComposerStatusDialog(
    session: SessionState,
    params: SessionParameterState?,
    serverQueueHeld: Boolean,
    serverQueueCount: Int,
    dismiss: () -> Unit,
) {
    val turn = session.live
    val phase =
        when {
            turn == null || turn.finished -> "没有正在执行的任务"
            turn.hasOpenApproval -> "等待审批"
            turn.hasOpenClarification -> "等待答复"
            turn.native?.recoveryAction != null -> "待核对执行结果"
            turn.native?.inputQueued == true -> "等待执行"
            turn.native?.stopping == true -> "正在停止"
            else -> "本轮尚未结束"
        }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("会话状态") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(session.displayTitle, style = MaterialTheme.typography.titleMedium)
                session.botProfile?.let { Text("Bot · $it") }
                params?.model?.takeIf { it.isNotBlank() }?.let { Text("模型 · $it") }
                Text(phase)
                Text("手机待发 " + session.queue.entries.size + if (session.queue.paused) " · 已暂停" else "")
                if (serverQueueHeld || serverQueueCount > 0) {
                    Text("服务端待发 " + serverQueueCount + if (serverQueueHeld) " · 已暂停" else "")
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } },
    )
}
