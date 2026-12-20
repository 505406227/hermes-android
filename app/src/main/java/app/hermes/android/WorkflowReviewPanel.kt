package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

@Composable
internal fun WorkflowReviewPanel(
    actions: NativeComposerActions,
    request: WorkflowReview?,
    cancel: () -> Unit,
    start: (suspend (WorkflowReview) -> Boolean)?,
) {
    val owner = actions.owner
    val ui = actions.session.workflow
    val raw = remember(owner, ui.revision) { owner.workflowRaw() }
    val record = remember(raw) { WorkflowReview.decode(raw) }
    var review by remember(owner, raw) { mutableStateOf(false) }
    var discard by remember(owner, raw) { mutableStateOf(false) }
    if (ui.openGoal && owner.allowed()) {
        GoalControlDialog(owner, actions.supported, actions.followReplacement) {
            ui.openGoal = false
        }
    }
    if (ui.writing) Text("正在核对指令…")
    if (request != null && !ui.writing) {
        val action =
            when {
                request.resume -> "将恢复目标。收到继续提示后，仍需单独确认发送。"
                request.name == "refine" -> SideDestination.Refine.effect
                request.name == "goal" -> "这条指令可能改变当前目标或执行条件。若生成新消息，会另行确认。"
                else -> "将执行这条指令。若生成新消息，会另行确认。"
            }
        AlertDialog(
            onDismissRequest = cancel,
            title = { Text("确认在 ${owner.profile} 执行指令？") },
            text = {
                Text("$action\n\n${request.input}", Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                TextButton(onClick = {
                    cancel()
                    actions.executeShortcut(request)
                }) { Text("执行指令") }
            },
            dismissButton = { TextButton(onClick = cancel) { Text("取消") } },
        )
    }
    if (raw == null || ui.writing || !owner.allowed()) return
    val label =
        when {
            record == null -> "上次指令记录不完整，请核对原会话"
            record.attempted -> "指令或提示的提交结果未确认，不会自动重发"
            record.copyOnly -> "无法核实目标轮次，提示仅供复制"
            else -> "指令生成了新消息，尚未发送"
        }
    FlowRow {
        Text(label)
        TextButton(onClick = { review = true }) { Text("核对指令") }
    }
    if (review) {
        AlertDialog(
            onDismissRequest = { review = false },
            title = { Text("核对指令 · ${owner.profile}") },
            text = {
                SelectionContainer {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(label)
                        record?.let {
                            Text(it.input)
                            if (it.prompt.isNotBlank()) {
                                Text("生成内容会单独发送，不会带上输入框中的附件或引用。")
                                Text(it.prompt)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (record != null && !record.copyOnly && !record.attempted && start != null) {
                    TextButton(onClick = {
                        review = false
                        actions.confirmGenerated(record, start)
                    }) { Text("发送生成内容") }
                }
            },
            dismissButton = {
                TextButton(onClick = { discard = true }) { Text("清除记录") }
                TextButton(onClick = { review = false }) { Text("返回") }
            },
        )
    }
    if (discard) {
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text("已核对原会话？") },
            text = { Text("只清除本机记录。服务器上可能已有操作，请勿重复执行。") },
            confirmButton = {
                TextButton(onClick = {
                    if (owner.allowed()) owner.saveWorkflow(raw, null)
                    discard = false
                }) { Text("已核对并清除") }
            },
            dismissButton = { TextButton(onClick = { discard = false }) { Text("保留") } },
        )
    }
}
