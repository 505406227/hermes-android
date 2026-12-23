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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal val QueueDecision.label: String
    get() =
        when {
            row == null -> "恢复服务器队列"
            resolving -> "核对并结束本轮"
            row.status == "started" -> "中断本轮"
            else -> "撤回排队消息"
        }

@Composable
internal fun QueueConfirmation(
    decision: QueueDecision,
    owner: String,
    onSubmit: (QueueDecision) -> Unit,
    onCancel: () -> Unit,
) {
    val row = decision.row
    val generation = row?.identity?.generation
    val affected =
        when {
            row == null -> decision.queue.rows
            generation == null -> listOf(row)
            else -> decision.queue.rows.filter { it.identity?.generation == generation }
        }
    AlertDialog(
        modifier = Modifier.testTag("queue.server.confirm"),
        onDismissRequest = onCancel,
        title = { Text("${decision.label}？") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(owner, style = MaterialTheme.typography.labelLarge)
                Text(
                    when {
                        row == null -> "服务器可继续处理后续消息。手机上的暂停不会解除。"
                        decision.resolving -> "本轮结果尚未确认。服务器会保留已收到的结果，否则标记为中断。后续消息可能开始执行。"
                        row.status == "started" -> "将中断这一轮的全部消息。已执行的操作不会撤销。后续消息可能开始执行。"
                        else -> "如果这条消息刚开始执行，服务器会中断它所在的整轮。已执行的操作不会撤销。"
                    },
                )
                affected.forEach { Text(it.text.ifBlank { "附件消息" }) }
                if (row == null && decision.queue.hidden.isNotEmpty()) Text("队列中还包含不可显示的后台项目。")
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.testTag("queue.server.submit"), onClick = { onSubmit(decision) }) {
                Text(if (decision.resolving) "已核对，结束本轮" else decision.label)
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}
