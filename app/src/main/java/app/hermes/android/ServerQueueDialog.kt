package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ServerQueueDialog(owner: SessionActionOwner, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val key = owner.key("queue")
    var draft by remember(owner) { mutableStateOf(ServerQueueEdit.decode(owner.prefs.getString(key, null))) }
    var snapshot by remember(owner) { mutableStateOf<ServerQueue?>(null) }
    var busy by remember(owner) { mutableStateOf(false) }
    var confirmed by remember(owner) { mutableStateOf<QueueChange?>(null) }
    var discard by remember(owner) { mutableStateOf(false) }
    var notice by remember(owner) { mutableStateOf<String?>(null) }

    fun save(edit: ServerQueueEdit?) {
        owner.prefs.edit().putString(key, edit?.encode()).apply()
        draft = edit
    }

    fun refresh(change: QueueChange? = null) {
        if (busy || !owner.allowed()) return
        busy = true
        notice = null
        scope.launch {
            var submitted = false
            try {
                val result = owner.attached(write = change != null) { connection, attached ->
                    val fresh = attached.serverQueue() ?: return@attached false
                    snapshot = fresh
                    if (change == null) {
                        val previous = draft
                        if (previous?.attempted == true && fresh.rows.any { it.inputId == previous.submissionId }) {
                            save(null)
                            notice = "服务器已接收上次修改"
                        }
                        return@attached true
                    }
                    if (!fresh.accepts(change) || change.edit != null && change.edit != draft) {
                        notice = "原消息或正在执行的任务有变化，未提交操作"
                        return@attached true
                    }
                    change.edit?.let { edit ->
                        val pending = edit.copy(attempted = true)
                        if (!owner.prefs.edit().putString(key, pending.encode()).commit()) {
                            notice = "无法保存修改草稿，尚未提交"
                            return@attached true
                        }
                        draft = pending
                    }
                    val reply = connection.call(change.method, change.params()) {
                        owner.verify()
                        submitted = true
                    }
                    owner.verify()
                    if (!change.acknowledged(reply)) {
                        notice = "结果未确认，请刷新队列并核对原消息"
                    } else {
                        if (change.edit != null) save(null)
                        snapshot = fresh.copy(rows = fresh.rows.filterNot { it.id == change.row.id })
                        notice = if (change.edit != null) "已修改并放到队尾" else "已转入执行中的任务，实际采用情况请看结果"
                    }
                    true
                }
                if (result != true) notice = "当前服务未提供服务器队列"
                if (submitted && owner.allowed()) {
                    // A read after the ACK must never retry a write, even when the refresh fails.
                    val refreshed = owner.attached { _, attached -> attached.serverQueue() }
                    if (owner.allowed() && refreshed != null) snapshot = refreshed
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                notice = notice?.let { "$it。队列暂未更新" } ?: owner.errorMessage(error, submitted)
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(owner) { refresh() }
    val queue = snapshot
    val edit = draft
    val editing = queue?.rows?.singleOrNull { it.id == edit?.admissionId && it.canEdit }
    val action = confirmed
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text("服务器队列") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val local = owner.session.queue.entries.size
                Text("仅在手机 $local 条" + if (queue?.held == true) " · 服务器已暂停后续消息" else "")
                if (busy) Text("正在核对…")
                notice?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                if (edit != null) {
                    Text(if (edit.attempted) "上次修改结果待核对，重试将沿用原编号" else "修改草稿")
                    OutlinedTextField(
                        value = edit.text,
                        onValueChange = { save(edit.copy(text = it)) },
                        readOnly = busy || edit.attempted || editing == null,
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 6,
                    )
                    if (queue != null && editing == null) Text("原消息已离开队列或暂不可改，草稿仍可复制")
                    FlowRow {
                        TextButton(enabled = !busy, onClick = { discard = true }) { Text("丢弃草稿") }
                        TextButton(
                            enabled = !busy && editing != null && edit.text.isNotBlank() && edit.text != editing.text,
                            onClick = {
                                if (queue != null && editing != null) {
                                    confirmed = QueueChange(queue.sessionId, queue.epoch, editing, queue.running, edit)
                                }
                            },
                        ) { Text(if (edit.attempted) "重试同一修改" else "修改并移至队尾") }
                    }
                }
                if (queue != null && queue.rows.isEmpty()) Text("服务器暂无待处理消息")
                for (row in queue?.rows.orEmpty()) {
                    HorizontalDivider()
                    Text(row.label, style = MaterialTheme.typography.labelLarge)
                    SelectionContainer { Text(row.text.ifBlank { "附件消息" }) }
                    if (row.status == "queued") {
                        FlowRow {
                            TextButton(
                                enabled = !busy && row.canEdit && edit == null,
                                onClick = { save(ServerQueueEdit(row.id, row.text, Api.newIdempotencyKey())) },
                            ) { Text("修改") }
                            TextButton(
                                enabled = !busy && row.canSteer && edit?.admissionId != row.id,
                                onClick = {
                                    if (queue != null) confirmed = QueueChange(queue.sessionId, queue.epoch, row, queue.running, null)
                                },
                            ) { Text("转为插话") }
                        }
                        if (!row.canEdit && !row.canSteer) Text("当前服务未允许操作此消息")
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss, enabled = !busy) { Text("关闭") } },
        dismissButton = { TextButton(onClick = { refresh() }, enabled = !busy) { Text("刷新") } },
    )
    if (action != null || discard) {
        AlertDialog(
            onDismissRequest = { confirmed = null; discard = false },
            title = {
                Text(when {
                    discard -> "丢弃本机修改草稿？"
                    action?.edit != null -> "用新文字替换并排到队尾？"
                    else -> "把这条排队消息转为插话？"
                })
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (discard) Text("不会撤销已送到服务器的操作。")
                    else if (action != null) {
                        Text(action.edit?.text ?: action.row.text)
                        if (action.edit == null) Text("将交给服务器当前正在执行的任务，可能暂停会话目标。")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (discard) save(null) else if (action != null && confirmed == action) refresh(action)
                    confirmed = null
                    discard = false
                }) { Text("确认") }
            },
            dismissButton = {
                TextButton(onClick = { confirmed = null; discard = false }) { Text("取消") }
            },
        )
    }
}
