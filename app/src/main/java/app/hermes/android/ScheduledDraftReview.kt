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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

private enum class ReviewChoice { Keep, Delete }

private fun ScheduledDraft.whenAndWhere(): String {
    val clock = time.withSecond(0).withNano(0)
    val clockText =
        when (kind) {
            CronScheduleKind.ONCE -> "$date $clock"
            CronScheduleKind.INTERVAL -> "每 $interval ${unit.label}"
            CronScheduleKind.MONTHLY -> "每月 $day 日 $clock"
            CronScheduleKind.DAILY -> "每天 $clock"
            CronScheduleKind.WEEKLY -> weekdays.sorted().joinToString("、") { weekDayNames[it % 7] } + " $clock"
        }
    val zone = timezone ?: if (kind == CronScheduleKind.ONCE) phoneZone else null
    return "$clockText · ${zone ?: "服务端默认时区"}"
}

@Composable
internal fun ScheduledDraftReview(
    slot: ScheduledDraftStore.Slot,
    client: ScheduledTaskClient?,
    revision: Int,
    canReview: Boolean,
    onUnauthorized: () -> Unit,
    onOpen: (String) -> Unit,
    onFinish: (Boolean) -> Unit,
) {
    val form = slot.draft ?: return
    val request = slot.request
    val draftId = slot.draftId
    var reviewing by remember(slot) { mutableStateOf(false) }
    var choice by remember(slot) { mutableStateOf<ReviewChoice?>(null) }
    var retry by remember(slot) { mutableIntStateOf(0) }
    var lookup by remember(slot, client, revision, canReview, retry) { mutableStateOf<PausedDraftLookup?>(null) }
    var denied by remember(slot, client, revision, canReview, retry) { mutableStateOf(false) }
    val paused = form.pausedInstall != null && !slot.partialSave
    LaunchedEffect(slot, client, revision, canReview, retry) {
        if (client == null || !paused || !canReview) return@LaunchedEffect
        try {
            val result = client.recoverPaused(slot)
            if (slot.stillPending(draftId)) lookup = result
        } catch (error: ApiException) {
            if (error.httpCode == 401) onUnauthorized()
            denied = error.httpCode in setOf(401, 403)
            lookup = PausedDraftLookup.Unknown
        }
    }
    val found = (lookup as? PausedDraftLookup.Matched)?.task
    val status =
        when {
            !canReview || denied -> "请先确认执行 Bot 的访问权限，原记录已保留"
            slot.partialSave -> "已保存，未能定时执行"
            !paused -> "尚未确认创建结果"
            client == null -> "任务列表暂时不可用，原记录已保留"
            found != null -> "已找回任务 · 上次核对为暂停"
            lookup == PausedDraftLookup.TargetChanged -> "目标服务器或 Bot 已变化，请返回原服务核对"
            lookup == PausedDraftLookup.Changed -> "原任务已变化，无法确认仍为暂停"
            lookup == PausedDraftLookup.Unknown -> "未能核实原计划，请先核对，避免重复创建"
            else -> "正在核对暂停任务…"
        }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            status,
            modifier = Modifier.weight(1f),
            color =
                if (found ==
                    null
                ) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.primary
                },
        )
        TextButton(onClick = { reviewing = true }, enabled = canReview && !denied) { Text("查看详情") }
    }
    if (reviewing && canReview && !denied) {
        val decision = choice
        AlertDialog(
            title = { Text(status) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("执行 Bot · ${form.target}")
                    slot.installation?.let { Text("目标安装尾号 · ${it.takeLast(6)}") }
                    Text(if (paused) "请求保存为暂停" else "请求创建并启用")
                    Text(form.whenAndWhere())
                    Text("发送到 · ${request?.deliver?.takeUnless(::isLocalCronDeliver) ?: "仅保存到服务器"}")
                    Text("模型 · ${listOfNotNull(request?.provider, request?.model).joinToString(" / ").ifBlank { "跟随默认" }}")
                    if (form.kind != CronScheduleKind.ONCE) Text("执行次数 · ${request?.repeat?.toString() ?: "不限"}")
                    request?.grace?.let { Text("错过时补跑 · $it 分钟") }
                    if (paused) Text("草稿编号 · $draftId")
                    val job = found?.id ?: slot.savedId
                    job?.let { Text("任务编号 · $it") }
                    Text(
                        request?.name ?: form.title,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    SelectionContainer { Text(form.prompt, modifier = Modifier.padding(top = 8.dp)) }
                    when (decision) {
                        null -> {
                            if (job != null && client != null && (found != null || slot.partialSave)) {
                                TextButton(onClick = {
                                    reviewing = false
                                    onOpen(job)
                                }) { Text("查看任务") }
                            }
                            if (paused && client != null) {
                                TextButton(onClick = { retry++ }) { Text("重新核对原任务") }
                            }
                            TextButton(onClick = { choice = ReviewChoice.Keep }) { Text("核对后保留为草稿") }
                            TextButton(onClick = { choice = ReviewChoice.Delete }) { Text("清除本机记录") }
                        }
                        ReviewChoice.Keep -> Text("请先核对任务列表。保留草稿会结束本次核对，无需重新填写。再次提交将新建一份计划。")
                        ReviewChoice.Delete -> Text("确认只清除这份本机记录和草稿？服务端任务不会改变。")
                    }
                }
            },
            onDismissRequest = {
                reviewing = false
                choice = null
            },
            dismissButton = {
                TextButton(onClick = { if (decision == null) reviewing = false else choice = null }) { Text("返回") }
            },
            confirmButton = {
                if (decision != null) {
                    TextButton(onClick = {
                        reviewing = false
                        choice = null
                        onFinish(decision == ReviewChoice.Keep)
                    }) { Text(if (decision == ReviewChoice.Keep) "已核对，保留草稿" else "确认清除本机记录") }
                }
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
