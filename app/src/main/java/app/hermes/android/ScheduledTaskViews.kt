package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.tabular

internal val ScheduledTask.scheduleEnabled: Boolean get() = enabled && !paused && !terminal

@Immutable
internal data class ScheduledTaskRowItem(
    val task: ScheduledTask,
    val ownerProfile: String? = null,
    val ownerLabel: String? = null,
) {
    val compositeKey: String
        get() =
            ownerProfile
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?.let { "$it:${task.id}" }
                ?: task.id
}

internal fun buildScheduledTaskRowItems(
    allBotsOverview: Boolean,
    singleBotJobs: List<ScheduledTask>,
    multiBotJobs: List<MultiBotCronJobItem>,
): List<ScheduledTaskRowItem> =
    if (allBotsOverview) {
        sortMultiBotCronJobs(multiBotJobs).map { item ->
            ScheduledTaskRowItem(
                task = item.task,
                ownerProfile = item.ownerProfile,
                ownerLabel = item.ownerLabel,
            )
        }
    } else {
        singleBotJobs.map { task ->
            ScheduledTaskRowItem(task = task)
        }
    }

private fun ScheduledTask.badgeTone(): HermesBadgeTone =
    when {
        isRunning -> HermesBadgeTone.Waiting
        paused -> HermesBadgeTone.Warning
        state == "completed" -> HermesBadgeTone.Success
        state == "failed" || state == "error" -> HermesBadgeTone.Danger
        !enabled -> HermesBadgeTone.Neutral
        else -> HermesBadgeTone.Success
    }

@Composable
internal fun ScheduledBotHeading(label: String) {
    Text(
        label,
        Modifier.fillMaxWidth().padding(start = 8.dp, top = 12.dp, bottom = 5.dp).semantics { heading() },
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ScheduledTaskList(
    rows: List<ScheduledTaskRowItem>,
    loaded: Boolean,
    onOpen: (ScheduledTask, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
    ) {
        if (rows.isEmpty() && loaded) {
            item(key = "empty") {
                WorkbenchEmpty("还没有定时任务", schedule = true, modifier = Modifier.fillParentMaxSize())
            }
        }
        for ((ownerProfile, group) in rows.groupBy { it.ownerProfile }) {
            if (ownerProfile != null) {
                item(key = "bot:$ownerProfile") {
                    ScheduledBotHeading(group.first().ownerLabel?.takeIf(String::isNotBlank) ?: ownerProfile)
                }
            }
            itemsIndexed(group, key = { _, row -> row.compositeKey }) { index, row ->
                val job = row.task
                Column(
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index = index, count = group.size)
                        .clickable { onOpen(job, ownerProfile) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = job.name,
                            modifier = Modifier.weight(1f),
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.titleMediumEmphasized,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        HermesTonalBadge(
                            text = job.stateLabel,
                            tone = job.badgeTone(),
                            tabular = false,
                        )
                    }
                    Text(
                        text = job.schedule.label(timezone = job.timezone),
                        color = scheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (job.scheduleEnabled && job.next.isNotBlank()) {
                        Text(
                            text = "下次 ${taskTimestamp(job.next)}",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall.tabular(),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ScheduledTaskDetail(
    job: ScheduledTask,
    enabled: Boolean,
    waiting: Boolean,
    onEdit: () -> Unit,
    onAction: (TaskAction) -> Unit,
    onDelete: ((ScheduledTask) -> Unit)? = null,
    canCancelRun: Boolean = false,
    onCancelRun: ((ScheduledTask) -> Unit)? = null,
    allowItemWrites: Boolean = true,
    ownerBotProfile: String,
    ownerBotLabel: String? = null,
    isSplitSecondary: Boolean = false,
    onBackToList: (() -> Unit)? = null,
    avatars: Map<String, Bitmap> = emptyMap(),
    pausedClient: ScheduledTaskClient? = null,
    onEnablePaused: ((CronActivationReview) -> Unit)? = null,
    onUnauthorized: () -> Unit = {},
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    var confirmRun by remember(job.id) { mutableStateOf(false) }
    var confirmResume by remember(job, ownerBotProfile, enabled, allowItemWrites) { mutableStateOf(false) }
    var confirmDelete by remember(job.id) { mutableStateOf(false) }
    var confirmCancel by remember(job.id) { mutableStateOf(false) }
    val resolvedOwnerLabel = ownerBotLabel?.takeIf(String::isNotBlank) ?: ownerBotProfile

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (isSplitSecondary && onBackToList != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Start,
            ) {
                HermesButton(
                    text = "返回列表",
                    onClick = onBackToList,
                    style = HermesButtonStyle.Text,
                    leadingIcon = AppIconName.Back,
                )
            }
        }
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1)
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BotAvatar(botKey = ownerBotProfile, bitmap = avatars[ownerBotProfile], size = 20.dp)
                Text(
                    text = resolvedOwnerLabel,
                    color = scheme.onSurfaceVariant,
                    fontSize = 12.sp,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = job.name,
                    modifier = Modifier.weight(1f),
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.headlineSmallEmphasized,
                )
                HermesTonalBadge(text = job.stateLabel, tone = job.badgeTone(), tabular = false)
            }
            Text(
                text = job.schedule.label(timezone = job.timezone),
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (job.scheduleEnabled && job.next.isNotBlank()) {
                Text(
                    text = "下次执行  ${taskTimestamp(job.next)}",
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium.tabular(),
                )
            }
            val metaLine =
                buildList {
                    job.deliver
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { deliver ->
                            add(
                                when {
                                    isLocalCronDeliver(deliver) -> "仅保存到服务器"
                                    deliver.startsWith("room:") -> "投递 托管群聊"
                                    else -> "投递 $deliver"
                                },
                            )
                        }
                    job.failureDeliver?.takeIf(String::isNotBlank)?.let { add("失败投递 $it") }
                    job.jitterSeconds?.takeIf { it > 0 }?.let { add("抖动 ${it}s") }
                    job.reasoningEffort?.takeIf(String::isNotBlank)?.let { add("思考 ${reasoningEffortLabel(it)}") }
                    if (job.noAgent) add("纯脚本模式")
                    if (job.skills.isNotEmpty()) add("技能 ${job.skills.joinToString(",")}")
                    job.originSummary?.takeIf(String::isNotBlank)?.let { add("来源 $it") }
                }.joinToString(" · ")
            if (metaLine.isNotEmpty()) {
                Text(
                    text = metaLine,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            val techDetails =
                buildList {
                    job.script?.takeIf(String::isNotBlank)?.let { add("脚本：$it") }
                    job.monitorScript?.takeIf(String::isNotBlank)?.let { add("监控脚本：$it") }
                    job.monitorUrl?.takeIf(String::isNotBlank)?.let { add("监控 URL：$it") }
                    job.workdir?.takeIf(String::isNotBlank)?.let { add("工作目录：$it") }
                    job.contextFrom.takeIf(List<String>::isNotEmpty)?.let { add("上下文来源：${it.joinToString(", ")}") }
                    job.enabledToolsets?.let { add("工具集：${if (it.isEmpty()) "无工具" else it.joinToString(", ")}") }
                    job.attachToSession?.takeIf(String::isNotBlank)?.let { add("关联会话：$it") }
                }
            if (techDetails.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    techDetails.forEach { line ->
                        Text(
                            text = line,
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        if (allowItemWrites && (!job.terminal || job.canResumeError)) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .hermesSegmentedCard(index = 0, count = 1)
                        .padding(horizontal = 14.dp, vertical = 4.dp),
            ) {
                ProfileSettingSwitch(
                    title = "启用定时任务",
                    checked = job.scheduleEnabled,
                    onCheckedChange = { requested ->
                        if (requested != job.scheduleEnabled) {
                            if (requested) confirmResume = true else onAction(TaskAction.PAUSE)
                        }
                    },
                    enabled = enabled,
                )
            }
        }

        if (!allowItemWrites && job.paused) {
            PausedCronSwitch(job, pausedClient, resolvedOwnerLabel, enabled, onEnablePaused, onUnauthorized)
        }
        if (job.prompt.isNotBlank()) {
            SelectionContainer {
                Text(
                    text = job.prompt,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = 0, count = 1)
                            .padding(16.dp),
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        if (allowItemWrites) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (canCancelRun && onCancelRun != null && job.isRunning) {
                    HermesButton(
                        text = "取消本次运行",
                        onClick = { confirmCancel = true },
                        style = HermesButtonStyle.Danger,
                        enabled = enabled,
                        leadingIcon = AppIconName.Stop,
                    )
                }
                HermesButton(
                    text = "编辑",
                    onClick = onEdit,
                    style = HermesButtonStyle.Tonal,
                    enabled = enabled,
                    leadingIcon = AppIconName.Edit,
                )
                if (!job.terminal) {
                    HermesButton(
                        text = if (waiting) "等待执行" else "立即执行",
                        onClick = { if (job.scheduleEnabled) onAction(TaskAction.TRIGGER) else confirmRun = true },
                        style = HermesButtonStyle.Primary,
                        enabled = enabled && !waiting,
                    )
                }
                if (onDelete != null) {
                    HermesButton(
                        text = "删除任务",
                        onClick = { confirmDelete = true },
                        style = HermesButtonStyle.Danger,
                        enabled = enabled,
                        leadingIcon = AppIconName.Trash,
                    )
                }
            }
        }

        val last = listOf(taskTimestamp(job.last), taskResultStatus(job.lastStatus)).filter(String::isNotBlank)
        if (last.isNotEmpty()) {
            SettingsSectionHeader("最近一次执行")
            Text(
                text = last.joinToString(" · "),
                modifier = Modifier.fillMaxWidth().hermesSegmentedCard(index = 0, count = 1).padding(16.dp),
                color = scheme.onSurface,
                style = MaterialTheme.typography.bodyMedium.tabular(),
            )
        }

        val notepadText = job.notepad?.trim().orEmpty()
        if (notepadText.isNotEmpty()) {
            SettingsSectionHeader("任务便笺（Notepad）")
            SelectionContainer {
                Text(
                    text = notepadText,
                    modifier = Modifier.fillMaxWidth().hermesSegmentedCard(index = 0, count = 1).padding(16.dp),
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        if (job.incidents.isNotEmpty()) {
            SettingsSectionHeader("异常记录（${job.incidents.size}）")
            Column(verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap)) {
                job.incidents.forEachIndexed { index, incident ->
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = index, count = job.incidents.size)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val badgeText =
                                incident.status.ifBlank { if (incident.resolvedAt.isNotBlank()) "已恢复" else "异常" }
                            HermesTonalBadge(
                                text = badgeText,
                                tone = if (incident.resolvedAt.isNotBlank()) HermesBadgeTone.Success else HermesBadgeTone.Danger,
                                tabular = false,
                            )
                            if (incident.count > 1) {
                                Text(
                                    text = "×${incident.count}",
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                )
                            }
                            if (incident.startedAt.isNotBlank()) {
                                Text(
                                    text = taskTimestamp(incident.startedAt),
                                    color = scheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                )
                            }
                        }
                        if (incident.message.isNotBlank()) {
                            Text(
                                text = incident.message,
                                color = scheme.onSurface,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        if (incident.resolvedAt.isNotBlank()) {
                            Text(
                                text = "恢复于 ${taskTimestamp(incident.resolvedAt)}",
                                color = scheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelSmall.tabular(),
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmRun && allowItemWrites && !job.terminal) {
        AlertDialog(
            onDismissRequest = { confirmRun = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("执行并恢复此任务？", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = { Text("将启用「${job.name}」并立即执行一次。") },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "取消",
                        onClick = { confirmRun = false },
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = "执行并恢复",
                        onClick = {
                            confirmRun = false
                            onAction(TaskAction.TRIGGER)
                        },
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.weight(1f),
                    )
                }
            },
        )
    }

    if (confirmResume && allowItemWrites && enabled && !job.scheduleEnabled) {
        AlertDialog(
            onDismissRequest = { confirmResume = false },
            title = { Text("启用定时任务？") },
            text = {
                Text("$resolvedOwnerLabel 将按计划执行「${job.name}」。\n${job.schedule.label(timezone = job.timezone)}\n${job.prompt.take(240)}")
            },
            dismissButton = {
                HermesButton(text = "取消", style = HermesButtonStyle.Tonal, onClick = { confirmResume = false })
            },
            confirmButton = {
                HermesButton(text = "确认启用", onClick = {
                    confirmResume = false
                    onAction(TaskAction.RESUME)
                })
            },
        )
    }

    if (confirmDelete && allowItemWrites && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("删除定时任务", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "删除「${job.name}」后不能恢复。已经开始的任务可能继续运行。",
                    color = scheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "取消",
                        onClick = { confirmDelete = false },
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = "确认删除",
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            confirmDelete = false
                            onDelete(job)
                        },
                        style = HermesButtonStyle.Danger,
                        modifier = Modifier.weight(1f),
                    )
                }
            },
        )
    }

    if (confirmCancel && canCancelRun && onCancelRun != null) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("取消本次运行？", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "之后仍会按计划执行。",
                    color = scheme.onSurfaceVariant,
                )
            },
            confirmButton = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HermesButton(
                        text = "继续运行",
                        onClick = { confirmCancel = false },
                        style = HermesButtonStyle.Tonal,
                        modifier = Modifier.weight(1f),
                    )
                    HermesButton(
                        text = "确认取消",
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            confirmCancel = false
                            onCancelRun(job)
                        },
                        style = HermesButtonStyle.Danger,
                        modifier = Modifier.weight(1f),
                    )
                }
            },
        )
    }
}
