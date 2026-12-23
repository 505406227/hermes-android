package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** An interjection belongs to this execution. It never consumes the conversation draft or starts a turn. */
internal fun TaskAccess.interjectionIssue(
    target: TaskLocation?,
    session: SessionState,
    route: Long,
    staged: Boolean = false,
): String? {
    if (target == null || actionable(target) !== session || !maySubmit(target) || session.hostedRoomKey != null) {
        return "任务或权限已变化。请回到原会话。"
    }
    if (route != routeEpoch) return "网络已变化。请重新核对本轮任务。"
    val turn = session.live ?: return "本轮已结束。"
    val stream = turn.native ?: return "本轮暂不支持插话。"
    val connection = stream.connection ?: return "尚未连接。请先核对任务状态。"
    return when {
        turn.finished -> "本轮已结束。"
        connection.contract != NativeChatContract.SessionAuthority -> "当前服务不支持本轮插话。"
        stream.inputQueued -> "消息仍在排队。请等待本轮开始。"
        session.feedback.pendingStop() != null || stream.stopping -> "正在核对停止结果。"
        turn.promptParts.any(Part::pendingQuestionOrApproval) -> "请先处理本轮待答复的请求。"
        !staged && (stream.steering || session.queue.steering != null) -> "请先核对上一次插话。"
        !canReachTarget(target, "session.steer") -> "无法连接本轮任务。请检查当前服务。"
        StopRecord.capture(session, turn)?.verifiedExecution(session, turn, connection) == null ->
            "尚未确认正在执行的任务。请先核对记录。"
        else -> null
    }
}

@Composable
internal fun TaskInterjectionHost(
    request: ParityChatOverlay.Interject,
    access: TaskAccess,
    state: ChatState,
    writable: (SessionState) -> Boolean,
    dismiss: () -> Unit,
) {
    val target = request.target
    val session = access.resolve(target)
    if (session == null || state.current !== session) {
        LaunchedEffect(request) { dismiss() }
        return
    }
    val network by DeviceNetwork.state.collectAsState()

    fun issue(staged: Boolean = false): String? =
        if (!writable(session) || state.current !== session) {
            "当前会话不可操作。"
        } else if (network.epoch != request.route) {
            "网络已变化。请重新核对本轮任务。"
        } else {
            access.interjectionIssue(target, session, request.route, staged)
        }

    key(request) {
        TaskInterjectionEditor(
            owner = listOf(target.owner.server, target.owner.profile, session.displayTitle).joinToString(" · "),
            issue = issue(),
            dismiss = dismiss,
            onSend = send@{ text ->
                val turn = session.live ?: return@send false
                if (issue() != null || text.isBlank()) return@send false
                var staged = false
                steerPrompt(
                    state,
                    session,
                    turn,
                    text,
                    separateDraft = true,
                    onStaged = { staged = true },
                    allowSend = { issue(staged = true) == null },
                )
                staged
            },
        )
    }
}

@Composable
internal fun TaskInterjectionEditor(
    owner: String,
    issue: String?,
    dismiss: () -> Unit,
    onSend: (String) -> Boolean,
) {
    var text by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var accepted by remember { mutableStateOf(false) }
    val ready = !accepted && issue == null && text.isNotBlank()
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("向本轮插话") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(owner, style = MaterialTheme.typography.labelLarge)
                Text("本轮有运行中的目标时，插话会暂停目标。", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        failed = false
                    },
                    label = { Text("补充内容") },
                    modifier = Modifier.fillMaxWidth().testTag("task.steer.text"),
                    readOnly = issue != null || accepted,
                    maxLines = 5,
                )
                if (issue != null) {
                    Text(issue)
                } else if (failed) {
                    Text("未能提交。请核对原任务和手机存储。")
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("task.steer.send"),
                enabled = ready,
                onClick = {
                    if (!accepted && ready) {
                        accepted = onSend(text.trim())
                        failed = !accepted
                        if (accepted) dismiss()
                    }
                },
            ) { Text("发送插话") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}
