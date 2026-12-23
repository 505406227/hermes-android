package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun ReplacementPanel(
    actions: NativeComposerActions,
    record: ReplacementRecord?,
    enabled: Boolean,
) {
    val session = actions.session
    val owner = actions.owner
    val tracker = session.replacement
    val working = tracker.writing || tracker.reading
    var confirm by remember(owner) { mutableStateOf<ReplacementReview?>(null) }
    var closing by remember(owner, record?.submissionId) { mutableStateOf(false) }
    val route = actions.access.routeEpoch
    var open by remember(owner, record, route) { mutableStateOf<TaskLocation?>(null) }

    fun canOpen(location: TaskLocation): Boolean =
        !working &&
            owner.allowed() &&
            session.live == null &&
            session.nativePending == null &&
            session.runJob?.isActive != true &&
            actions.state.current === session &&
            record != null &&
            record.newId != null &&
            !record.next.terminal &&
            tracker.read(owner) == record &&
            route == actions.access.routeEpoch &&
            actions.access.maySubmit(location) &&
            actions.access.canReachTarget(location, "session.resume")

    fun close() {
        if (!working &&
            owner.allowed() &&
            tracker.read(owner) == record &&
            tracker.save(owner, null)
        ) {
            tracker.hint = null
            closing = false
        }
    }

    if (tracker.writing) {
        Text("正在核对原任务并保存新消息…", style = MaterialTheme.typography.labelMedium)
    } else if (record != null || tracker.hasRecord(owner)) {
        Column {
            if (record == null) {
                Text("上次替代操作的记录不完整，请核对会话")
            } else {
                Text(
                    "新消息 · ${record.next.label}    原任务 · ${record.old.label}",
                    style = MaterialTheme.typography.labelLarge,
                )
                tracker.hint?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
            FlowRow {
                if (record != null) {
                    TextButton(enabled = !working, onClick = {
                        actions.checkReplacement()
                        if (session.live == null) actions.refreshHistory()
                    }) { Text(if (tracker.reading) "核对中…" else "核对结果") }
                    if (record.newId != null && !record.next.terminal && session.live == null) {
                        TextButton(enabled = !working, onClick = {
                            val location = actions.access.locate(session)
                            if (location != null && canOpen(location)) {
                                open = location
                            } else {
                                tracker.hint = "暂时无法接管。请检查连接或核对原任务。"
                            }
                        }) { Text("接管会话") }
                    }
                }
                TextButton(enabled = !working, onClick = {
                    if (record == null || record.unresolved) closing = true else close()
                }) { Text("收起记录") }
            }
        }
    } else if (session.live?.finished == false &&
        session.input.canReplaceTurn() &&
        session.draftAttachments.isEmpty() &&
        !session.queue.hasSources &&
        session.queue.entries.isEmpty() &&
        !session.queue.paused
    ) {
        val target = RunningTarget.capture(session)
        val native = session.live?.native
        val reason =
            actions.supported.replacementIssue(
                permitted = owner.allowed(),
                connected = native?.connection != null,
                available =
                    enabled &&
                        !working &&
                        target != null &&
                        session.queue.steering == null &&
                        native?.queueHeld == false &&
                        !native.replayIncomplete &&
                        session.sideImageDispatch == null &&
                        !session.preparingPhonePrompt,
            )
        TextButton(
            enabled = reason == null && target != null,
            onClick = {
                val captured = ReplacementReview.capture(actions)
                if (target != null && captured?.request?.target == target) {
                    confirm = captured
                } else {
                    session.queueNotice = "原任务已变化，未提交"
                }
            },
        ) { Text("停下这次，改做这条") }
        if (reason != null) Text(reason, style = MaterialTheme.typography.bodySmall)
    }

    open?.let { location ->
        val valid = canOpen(location)
        AlertDialog(
            onDismissRequest = { open = null },
            title = { Text("接管当前会话？") },
            text = {
                Text(
                    if (valid) {
                        "打开原会话可能恢复等待中的任务并清除通知。不会重发替代消息。"
                    } else {
                        "会话或权限已变化。请返回核对。"
                    },
                )
            },
            confirmButton = {
                TextButton(enabled = valid, onClick = {
                    if (open === location && canOpen(location)) {
                        open = null
                        actions.followReplacement()
                    }
                }) { Text("接管会话") }
            },
            dismissButton = { TextButton(onClick = { open = null }) { Text("返回") } },
        )
    }
    confirm?.let { review ->
        val valid = !working && review.current(actions)
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("停下这次，改做这条？") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("原任务", style = MaterialTheme.typography.titleSmall)
                    review.turn.native
                        ?.userMessage
                        ?.plainText
                        ?.takeIf {
                            it.isNotBlank()
                        }?.let { Text(it.take(240)) }
                    Text("新消息", style = MaterialTheme.typography.titleSmall)
                    Text(review.request.input.trim())
                    Text("打开原会话可能恢复任务并清除通知。服务器先保存新消息，再尝试停止指定任务。新任务可能产生费用，其他排队消息保持原顺序。")
                    if (!valid) Text("原任务、会话或草稿已变化，不能提交。", color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(enabled = valid, onClick = {
                    confirm = null
                    actions.replaceCurrent(review)
                }) { Text("确认替代") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
    }
    if (closing) {
        AlertDialog(
            onDismissRequest = { closing = false },
            title = { Text("已核对原会话？") },
            text = { Text("还有结果未确认。收起后只清除本机核对记录，服务器任务不受影响。请勿重复发送。") },
            confirmButton = { TextButton(onClick = ::close) { Text("已核对并收起") } },
            dismissButton = { TextButton(onClick = { closing = false }) { Text("继续保留") } },
        )
    }
}
