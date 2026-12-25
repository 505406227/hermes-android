package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesShimmerBox
import app.hermes.android.designsystem.LocalHermesSemanticColors

private enum class ReviewChoice { Keep, Delete }

private fun ScheduledDraft.whenAndWhere(): String {
    if (!rawScheduleExpr.isNullOrBlank()) {
        val zone = timezone ?: "服务端默认时区"
        return "$rawScheduleExpr · $zone"
    }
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

@OptIn(ExperimentalLayoutApi::class)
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
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val found = (lookup as? PausedDraftLookup.Matched)?.task
    val isChecking = paused && canReview && !denied && client != null && lookup == null && !slot.followUpFailed && !slot.partialSave
    val status =
        when {
            !canReview || denied -> "请先确认执行 Bot 的访问权限，原记录已保留"
            slot.followUpFailed -> "计划已创建并启用，部分高级选项未保存"
            slot.partialSave -> "已保存，未能定时执行"
            !paused -> "尚未确认创建结果"
            client == null -> "任务列表暂时不可用，原记录已保留"
            found != null -> "已找回任务 · 上次核对为暂停"
            lookup == PausedDraftLookup.TargetChanged -> "目标服务器或 Bot 已变化，请返回原服务核对"
            lookup == PausedDraftLookup.Changed -> "原任务已变化，无法确认仍为暂停"
            lookup == PausedDraftLookup.Unknown -> "未能核实原计划，请先核对，避免重复创建"
            else -> "正在确认暂停任务状态…"
        }
    val statusColor =
        when {
            isChecking -> scheme.onSurfaceVariant
            found != null -> scheme.primary
            slot.followUpFailed -> semantic.warning
            else -> scheme.error
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            status,
            color = statusColor,
            style = MaterialTheme.typography.bodyMedium,
        )
        if (isChecking) {
            HermesShimmerBox(modifier = Modifier.fillMaxWidth(0.55f).height(12.dp))
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextButton(
                onClick = { reviewing = true },
                enabled = canReview && !denied,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("查看详情") }
        }
    }
    if (reviewing && canReview && !denied) {
        val decision = choice
        val job = found?.id ?: slot.savedId
        var showTechnicalDetails by remember(slot) { mutableStateOf(false) }
        val hasTechnicalDetails = slot.installation != null || paused || job != null
        val detailsBody: @Composable () -> Unit = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("执行 Bot · ${form.target}")
                Text(if (paused) "请求保存为暂停" else "请求创建并启用")
                Text(form.whenAndWhere())
                Text("发送到 · ${request?.deliver?.takeUnless(::isLocalCronDeliver) ?: "仅保存到服务器"}")
                Text("模型 · ${listOfNotNull(request?.provider, request?.model).joinToString(" / ").ifBlank { "跟随默认" }}")
                if (form.kind != CronScheduleKind.ONCE) Text("执行次数 · ${request?.repeat?.toString() ?: "不限"}")
                request?.grace?.let { Text("错过时补跑 · $it 分钟") }
                if (form.noAgent) Text("模式 · 纯脚本模式")
                form.script?.takeIf(String::isNotBlank)?.let { Text("脚本 · $it") }
                if (slot.followUpFailed) {
                    Text(
                        "基础计划已在服务端生效，仅高级选项追加保存失败。请打开原任务补充编辑，勿重复创建。",
                        color = scheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (hasTechnicalDetails) {
                    TextButton(
                        onClick = { showTechnicalDetails = !showTechnicalDetails },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text(if (showTechnicalDetails) "收起技术详情" else "技术详情") }
                    if (showTechnicalDetails) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            slot.installation?.let {
                                Text(
                                    text = "安装标识 · ${it.takeLast(6)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                            if (paused) {
                                Text("草稿编号 · $draftId", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                            }
                            job?.let {
                                Text("任务编号 · $it", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                Text(
                    request?.name ?: form.title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (form.prompt.isNotBlank()) {
                    SelectionContainer { Text(form.prompt, modifier = Modifier.padding(top = 2.dp)) }
                }
                when (decision) {
                    null -> {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(top = 4.dp),
                        ) {
                            if (job != null && client != null && (found != null || slot.partialSave)) {
                                HermesButton(
                                    text = "查看任务",
                                    onClick = {
                                        reviewing = false
                                        onOpen(job)
                                    },
                                    style = HermesButtonStyle.Primary,
                                    maxLines = 2,
                                )
                            }
                            if (paused && client != null) {
                                HermesButton(
                                    text = "重新核对原任务",
                                    onClick = { retry++ },
                                    style = HermesButtonStyle.Tonal,
                                    maxLines = 2,
                                )
                            }
                            HermesButton(
                                text = "核对后保留为草稿",
                                onClick = { choice = ReviewChoice.Keep },
                                style = HermesButtonStyle.Tonal,
                                maxLines = 2,
                            )
                            HermesButton(
                                text = "清除本机记录",
                                onClick = { choice = ReviewChoice.Delete },
                                style = HermesButtonStyle.Danger,
                                maxLines = 2,
                            )
                        }
                    }
                    ReviewChoice.Keep ->
                        Text(
                            "请先核对任务列表。保留草稿会结束本次核对，无需重新填写。再次提交将新建一份计划。",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    ReviewChoice.Delete ->
                        Text(
                            "确认只清除这份本机记录和草稿？服务端任务不会改变。",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                }
            }
        }
        if (decision != null) {
            HermesConfirmDialog(
                title = status,
                confirmLabel = if (decision == ReviewChoice.Keep) "已核对，保留草稿" else "确认清除本机记录",
                cancelLabel = "返回",
                destructive = decision == ReviewChoice.Delete,
                onConfirm = {
                    reviewing = false
                    choice = null
                    onFinish(decision == ReviewChoice.Keep)
                },
                onDismiss = { choice = null },
                body = detailsBody,
            )
        } else {
            AlertDialog(
                onDismissRequest = {
                    reviewing = false
                    choice = null
                },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                title = {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                },
                text = detailsBody,
                confirmButton = {
                    HermesButton(
                        text = "返回",
                        onClick = {
                            reviewing = false
                            choice = null
                        },
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ScheduledBlueprintReview(
    submission: PendingBlueprintSubmission,
    ownerLabel: String,
    canReview: Boolean,
    onRefresh: () -> Unit,
    onOpen: ((String) -> Unit)? = null,
    onDismissRecord: () -> Unit,
) {
    var reviewing by remember(submission.id) { mutableStateOf(false) }
    var confirmClear by remember(submission.id) { mutableStateOf(false) }
    val status =
        when {
            !canReview -> "请先确认执行 Bot 的访问权限，模板提交记录已保留"
            submission.partialSave -> "模板计划已保存，未能定时执行"
            else -> "模板「${submission.blueprintTitle}」创建结果未确认，请先核对任务列表"
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(horizontal = 14.dp, vertical = 10.dp)
                .testTag("blueprint-review-banner"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = status,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodyMedium,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            TextButton(
                onClick = onRefresh,
                enabled = canReview,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("只读刷新核对") }
            TextButton(
                onClick = { reviewing = true },
                enabled = canReview,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("查看记录") }
        }
    }
    if (reviewing && canReview) {
        val scheme = MaterialTheme.colorScheme
        var showTechnicalDetails by remember(submission.id) { mutableStateOf(false) }
        val ownerDisplay = if (ownerLabel == submission.profile) ownerLabel else "$ownerLabel（${submission.profile}）"
        val blueprintBody: @Composable () -> Unit = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("执行 Bot · $ownerDisplay")
                Text("模板 · ${submission.blueprintTitle}")
                if (submission.valuesSummary.isNotBlank()) {
                    Text("参数 · ${submission.valuesSummary}")
                }
                TextButton(
                    onClick = { showTechnicalDetails = !showTechnicalDetails },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(if (showTechnicalDetails) "收起技术详情" else "技术详情") }
                if (showTechnicalDetails) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "模板标识 · ${submission.blueprintKey}",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                        submission.savedId?.let {
                            Text("任务编号 · $it", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                        }
                    }
                }
                Text(
                    if (confirmClear) {
                        "确认只清除这份本机核对记录？服务端已创建的计划不会被删除或修改。"
                    } else {
                        "本机已阻止重复提交同一模板，且不会自动重发。请先刷新核对任务列表。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
                if (!confirmClear) {
                    val savedId = submission.savedId
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        if (savedId != null && onOpen != null) {
                            HermesButton(
                                text = "查看任务",
                                onClick = {
                                    reviewing = false
                                    onOpen(savedId)
                                },
                                style = HermesButtonStyle.Primary,
                                maxLines = 2,
                            )
                        }
                        HermesButton(
                            text = "已核对，清除本机记录",
                            onClick = { confirmClear = true },
                            style = HermesButtonStyle.Danger,
                            maxLines = 2,
                        )
                    }
                }
            }
        }
        if (confirmClear) {
            HermesConfirmDialog(
                title = status,
                confirmLabel = "确认清除本机记录",
                cancelLabel = "返回",
                destructive = true,
                onConfirm = {
                    reviewing = false
                    confirmClear = false
                    onDismissRecord()
                },
                onDismiss = { confirmClear = false },
                body = blueprintBody,
            )
        } else {
            AlertDialog(
                onDismissRequest = {
                    reviewing = false
                    confirmClear = false
                },
                containerColor = scheme.surfaceContainerHigh,
                shape = RoundedCornerShape(28.dp),
                title = {
                    Text(
                        text = status,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                },
                text = blueprintBody,
                confirmButton = {
                    HermesButton(
                        text = "返回",
                        onClick = {
                            reviewing = false
                            confirmClear = false
                        },
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PendingActionReconciliationCard(
    action: PendingScheduledAction,
    refreshing: Boolean,
    onRefresh: () -> Unit,
    onAcknowledge: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmUnlock by remember(action.key, action.startedAtMs) { mutableStateOf(false) }
    val headline =
        when {
            action.uncertain -> "上次「${action.operation.action}」结果未确认"
            action.operation == ScheduledOperation.RUN -> "已请求立即执行，正在等待服务端更新记录"
            else -> "正在核对「${action.operation.action}」结果"
        }
    val detail =
        if (action.uncertain) {
            "${action.operation.review}。联网或重开页面不会自动重发，请先只读刷新核对服务端实际状态。"
        } else {
            "为避免重复触发，已暂时锁定再次执行；可刷新查看最新运行记录，或在核对后手动解除。"
        }
    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = 0, count = 1)
                .padding(14.dp)
                .testTag("pending-action-reconciliation"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = headline,
            color = if (action.uncertain) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.titleSmall,
        )
        Text(
            text = detail,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            HermesButton(
                text = if (refreshing) "正在核对…" else "只读刷新核对",
                onClick = onRefresh,
                enabled = !refreshing,
                style = HermesButtonStyle.Tonal,
                maxLines = 3,
                modifier = Modifier.testTag("pending-action-refresh"),
            )
            HermesButton(
                text = "我已核对，解除锁定",
                onClick = { confirmUnlock = true },
                enabled = !refreshing,
                style = HermesButtonStyle.Text,
                maxLines = 3,
                modifier = Modifier.testTag("pending-action-unlock"),
            )
        }
    }
    if (confirmUnlock) {
        HermesConfirmDialog(
            title = "确认已核对服务端状态？",
            confirmLabel = "确认解除",
            cancelLabel = "继续锁定",
            impact = "解除本机锁定不会修改服务端任务，也不会自动重发上次「${action.operation.action}」。确认后才可再次操作此计划。",
            onConfirm = {
                confirmUnlock = false
                onAcknowledge()
            },
            onDismiss = { confirmUnlock = false },
        )
    }
}

@Composable
internal fun DiscardScheduledDraft(
    enabled: Boolean,
    onDiscard: () -> Unit,
) {
    var confirm by remember { mutableStateOf(false) }
    TextButton(
        onClick = { confirm = true },
        enabled = enabled,
        modifier = Modifier.heightIn(min = 48.dp),
    ) { Text("放弃草稿") }
    if (confirm && enabled) {
        HermesConfirmDialog(
            title = "放弃这份计划草稿？",
            confirmLabel = "确认放弃",
            cancelLabel = "取消",
            impact = "只清除本机草稿，已创建的计划不变。",
            destructive = true,
            onConfirm = {
                confirm = false
                onDiscard()
            },
            onDismiss = { confirm = false },
        )
    }
}
