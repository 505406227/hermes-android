package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun ScheduledDraftReview(
    slot: ScheduledDraftStore.Slot,
    canReview: Boolean,
    onFinish: () -> Unit,
) {
    var reviewing by remember(slot) { mutableStateOf(false) }
    val form = slot.draft ?: return
    val status = if (slot.partialSave) "已保存，未能定时执行" else "尚未确认创建结果"
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(status, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { reviewing = true }, enabled = canReview) { Text("查看详情") }
    }
    if (reviewing && canReview) {
        AlertDialog(
            title = { Text(status) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("请先在「全部计划」中查看，避免重复创建。")
                    Text("执行 Bot · ${form.target}", modifier = Modifier.padding(top = 16.dp))
                    if (form.pausedInstall != null) Text("请求保存为暂停，请确认任务是否存在、是否已启用。")
                    Text(form.title.ifBlank { taskNameFromPrompt(form.prompt) }, style = MaterialTheme.typography.titleMedium)
                    SelectionContainer { Text(form.prompt, modifier = Modifier.padding(top = 8.dp)) }
                }
            },
            onDismissRequest = { reviewing = false },
            dismissButton = { TextButton(onClick = { reviewing = false }) { Text("返回") } },
            confirmButton = {
                TextButton(onClick = {
                    reviewing = false
                    onFinish()
                }) { Text("已核对") }
            },
        )
    }
}

@Composable
internal fun DiscardScheduledDraft(
    enabled: Boolean,
    onDiscard: () -> Unit,
) {
    var confirm by remember { mutableStateOf(false) }
    TextButton(onClick = { confirm = true }, enabled = enabled) { Text("放弃草稿") }
    if (confirm && enabled) {
        AlertDialog(
            title = { Text("放弃这份计划草稿？") },
            text = { Text("只清除本机草稿，已创建的计划不变。") },
            onDismissRequest = { confirm = false },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    confirm = false
                    onDiscard()
                }) { Text("确认放弃") }
            },
        )
    }
}
