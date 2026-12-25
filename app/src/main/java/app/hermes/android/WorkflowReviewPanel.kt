package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkflowReviewPanel(
    actions: NativeComposerActions,
    request: WorkflowReview?,
    cancel: () -> Unit,
    start: (suspend (WorkflowReview) -> Boolean)?,
) {
    val owner = actions.owner
    val ui = actions.session.workflow
    val scheme = MaterialTheme.colorScheme
    val raw = remember(owner, ui.revision) { owner.workflowRaw() }
    val record = remember(raw) { WorkflowReview.decode(raw) }
    var review by remember(owner, raw) { mutableStateOf(false) }
    var discard by remember(owner, raw) { mutableStateOf(false) }
    if (ui.openGoal && owner.allowed()) {
        GoalControlDialog(owner, actions.supported, actions.followReplacement) {
            ui.openGoal = false
        }
    }
    if (ui.writing) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(scheme.surfaceContainerLow, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
        ) {
            Text(
                text = "正在确认指令…",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    if (request != null && !ui.writing) {
        val action =
            when {
                request.resume -> "将恢复目标。收到继续提示后，仍需单独确认发送。"
                request.name == "refine" -> SideDestination.Refine.effect
                request.name == "goal" -> "这条指令可能改变当前目标或执行条件。若生成新消息，会另行确认。"
                else -> "将执行这条指令。若生成新消息，会另行确认。"
            }
        HermesConfirmDialog(
            title = "确认在 ${owner.profile} 执行指令？",
            confirmLabel = "执行指令",
            cancelLabel = "取消",
            onConfirm = {
                cancel()
                actions.executeShortcut(request)
            },
            onDismiss = cancel,
            body = {
                Text(
                    "$action\n\n${request.input}",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                )
            },
        )
    }
    if (raw == null || ui.writing || !owner.allowed()) return
    val label =
        when {
            record == null -> "上次指令记录不完整，请查看原会话"
            record.attempted -> "指令结果未确认，不会自动重发"
            record.copyOnly -> "无法确认目标轮次，提示仅供复制"
            else -> "指令生成了新消息，尚未发送"
        }
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(bottom = 6.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(scheme.surfaceContainerLow, RoundedCornerShape(14.dp))
                .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        HermesButton(
            text = "查看",
            style = HermesButtonStyle.Text,
            onClick = { review = true },
        )
    }
    if (review) {
        val stackVertically = LocalDensity.current.fontScale >= 1.5f
        val canSendGenerated = record != null && !record.copyOnly && !record.attempted && start != null
        AlertDialog(
            onDismissRequest = { review = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = scheme.surfaceContainerHigh,
            title = {
                Text(
                    "查看指令 · ${owner.profile}",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
            },
            text = {
                SelectionContainer {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(label, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                        record?.let {
                            Text(it.input, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
                            if (it.prompt.isNotBlank()) {
                                Text(
                                    "生成内容会单独发送，不会带上输入框中的附件或引用。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                                Text(it.prompt, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurface)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (stackVertically) {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (canSendGenerated && record != null && start != null) {
                            HermesButton(
                                text = "发送生成内容",
                                style = HermesButtonStyle.Primary,
                                onClick = {
                                    review = false
                                    actions.confirmGenerated(record, start)
                                },
                                modifier = Modifier.fillMaxWidth(),
                                maxLines = Int.MAX_VALUE,
                                centerWrappedLabel = true,
                            )
                        }
                        HermesButton(
                            text = "清除记录",
                            style = HermesButtonStyle.Danger,
                            onClick = { discard = true },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = Int.MAX_VALUE,
                            centerWrappedLabel = true,
                        )
                        HermesButton(
                            text = "返回",
                            style = HermesButtonStyle.Tonal,
                            onClick = { review = false },
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = Int.MAX_VALUE,
                            centerWrappedLabel = true,
                        )
                    }
                } else {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        HermesButton(
                            text = "清除记录",
                            style = HermesButtonStyle.Tonal,
                            destructive = true,
                            onClick = { discard = true },
                        )
                        HermesButton(
                            text = "返回",
                            style = HermesButtonStyle.Tonal,
                            onClick = { review = false },
                        )
                        if (canSendGenerated && record != null && start != null) {
                            HermesButton(
                                text = "发送生成内容",
                                style = HermesButtonStyle.Primary,
                                onClick = {
                                    review = false
                                    actions.confirmGenerated(record, start)
                                },
                            )
                        }
                    }
                }
            },
        )
    }
    if (discard) {
        HermesConfirmDialog(
            title = "已查看原会话？",
            impact = "只清除本机记录。服务器上可能已有操作，请勿重复执行。",
            confirmLabel = "确认清除",
            cancelLabel = "保留",
            destructive = true,
            onConfirm = {
                if (owner.allowed()) owner.saveWorkflow(raw, null)
                discard = false
            },
            onDismiss = { discard = false },
        )
    }
}
