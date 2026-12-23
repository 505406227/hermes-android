package app.hermes.android

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.hermesChevron
import app.hermes.android.designsystem.tabular
import java.util.Locale

/** Only measurements emitted by this task. Missing usage is not a zero-cost claim. */
internal fun AgentActivity.measurements(): List<String> =
    buildList {
        val part = task
        if (part != null && part.taskCount > 0 && part.taskIndex in 0 until part.taskCount) {
            add("委派任务 ${part.taskIndex + 1}/${part.taskCount}")
        }
        (part?.model ?: roster?.model)?.takeIf(String::isNotBlank)?.let { add("模型 " + sanitizeFreeTextHostPaths(it)) }
        roster?.worktreeBranch?.takeIf(String::isNotBlank)?.let { add("工作分支 " + sanitizeWorktreeBranch(it)) }
        val duration = part?.durationSeconds?.takeIf { it.isFinite() && it > 0 } ?: roster?.elapsedMs?.takeIf { it > 0 }?.div(1000.0)
        if (duration != null) add("耗时 " + String.format(Locale.US, "%.1f", duration) + " 秒")
        if (part == null) return@buildList
        if (part.currentTool.isNotBlank()) add((if (active) "当前工具 " else "最近工具 ") + sanitizeFreeTextHostPaths(part.currentTool))
        if (part.toolCount > 0) add("工具调用 ${part.toolCount} 次")
        if (part.apiCalls > 0) add("模型调用 ${part.apiCalls} 次")
        if (part.inputTokens > 0) add("输入 ${part.inputTokens} token")
        if (part.outputTokens > 0) add("输出 ${part.outputTokens} token")
        if (part.reasoningTokens > 0) add("思考 ${part.reasoningTokens} token")
        if (part.costUsd.isFinite() && part.costUsd > 0) {
            add("费用 " + String.format(Locale.US, "%.4f", part.costUsd) + " 美元")
        }
    }

@Composable
internal fun SubagentExecutionDetails(activity: AgentActivity) {
    val type = MaterialTheme.typography
    val color = MaterialTheme.colorScheme
    val record = activity.task
    Text(sanitizeFreeTextHostPaths(activity.title), style = type.titleMedium)
    for (detail in activity.measurements()) {
        Text(detail, style = type.bodyMedium.tabular(), color = color.onSurfaceVariant)
    }
    if (record == null) return
    // Only the public subagent.thinking payload is rendered, never inferred text or a parent turn.
    if (record.reasoning.isNotBlank()) {
        val setting = LocalTranscriptDisplay.current
        var open by remember(activity.id, setting.revision) { mutableStateOf<Boolean?>(null) }
        val segment =
            Part.Reasoning(
                0,
                sanitizeFreeTextHostPaths(record.reasoning),
                0L,
                done = true,
                userExpanded = open,
                displayRevision = setting.revision,
            )
        ReasoningBlock(LocalPalette.current, listOf(segment), onToggle = { open = !setting.expanded(segment) })
    }
    val read = record.filesRead.mapNotNull(::sanitizeApprovalPath).distinct()
    val written = record.filesWritten.mapNotNull(::sanitizeApprovalPath).distinct()
    if (read.isEmpty() && written.isEmpty()) return
    var expanded by remember(activity.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("subagent-files")
                .clickable(role = Role.Button, onClickLabel = if (expanded) "收起文件清单" else "展开文件清单") {
                    expanded = !expanded
                }.padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("读取 ${read.size} 个文件 · 写入 ${written.size} 个文件", Modifier.weight(1f), style = type.titleSmall)
            AppIcon(AppIconName.ChevronRight, size = 18.dp, tint = color.onSurfaceVariant, modifier = Modifier.hermesChevron(expanded))
        }
        if (expanded) {
            for ((label, files) in listOf("读取文件" to read, "写入文件" to written)) {
                if (files.isEmpty()) continue
                Text(label, style = type.labelMedium, color = color.onSurfaceVariant)
                SelectionContainer { Text(files.joinToString("\n"), style = type.bodySmall) }
            }
        }
    }
}
