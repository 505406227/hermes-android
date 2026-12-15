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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ScheduledTaskList(
    rows: List<ScheduledTaskRowItem>,
    loaded: Boolean,
    onOpen: (ScheduledTask, String?) -> Unit,
    modifier: Modifier = Modifier,
    avatars: Map<String, Bitmap> = emptyMap(),
) {
    val scheme = MaterialTheme.colorScheme
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
    ) {
        if (rows.isEmpty() && loaded) {
            item(key = "empty") {
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = 0, count = 1)
                            .padding(horizontal = 20.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    EmptyStateArt(size = 112.dp)
                    Text(
                        text = "还没有定时任务",
                        color = scheme.onSurfaceVariant,
                        fontSize = 13.sp,
                    )
                }
            }
        }
        itemsIndexed(rows, key = { _, row -> row.compositeKey }) { index, row ->
            val job = row.task
            val ownerProfile = row.ownerProfile?.takeIf(String::isNotBlank)
            val ownerLabel = row.ownerLabel?.takeIf(String::isNotBlank) ?: ownerProfile
            Column(
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = index, count = rows.size)
                    .clickable { onOpen(job, ownerProfile) }
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (ownerProfile != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        BotAvatar(botKey = ownerProfile, bitmap = avatars[ownerProfile], size = 18.dp)
                        Text(
                            text = ownerLabel.orEmpty(),
                            color = scheme.onSurfaceVariant,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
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
                    text = job.schedule.label(),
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

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ScheduledTaskDetail(
    client: ScheduledTaskClient,
    job: ScheduledTask,
    enabled: Boolean,
    waiting: Boolean,
    onEdit: () -> Unit,
    onAction: (TaskAction) -> Unit,
    onDelete: ((ScheduledTask) -> Unit)? = null,
    canCancelRun: Boolean = false,
    onCancelRun: ((ScheduledTask) -> Unit)? = null,
    allowItemWrites: Boolean = false,
    ownerBotProfile: String? = null,
    ownerBotLabel: String? = null,
    isSplitSecondary: Boolean = false,
    onBackToList: (() -> Unit)? = null,
    avatars: Map<String, Bitmap> = emptyMap(),
) {
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    var confirmRun by remember(job.id) { mutableStateOf(false) }
    var confirmDelete by remember(job.id) { mutableStateOf(false) }
    var confirmCancel by remember(job.id) { mutableStateOf(false) }
    val resolvedOwnerProfile = ownerBotProfile ?: job.profile ?: client.profile
    val resolvedOwnerLabel = ownerBotLabel?.takeIf(String::isNotBlank) ?: resolvedOwnerProfile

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
        if (allowItemWrites) {
            SettingsNoticeCard(
                text = CRON_ADMIN_MODE_ACTIVE_NOTICE,
                tone = HermesBadgeTone.Neutral,
                iconRes = R.drawable.ic_info,
            )
        } else {
            Text(
                text = CRON_ITEM_WRITE_RESTRICTED_NOTICE,
                color = scheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 10.dp),
            )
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
                BotAvatar(botKey = resolvedOwnerProfile, bitmap = avatars[resolvedOwnerProfile], size = 20.dp)
                Text(
                    text = "所属 Bot · $resolvedOwnerLabel",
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
                text = job.schedule.label(),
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
                    job.timezone
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { add("时区 $it") }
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
                }.joinToString(" · ")
            if (metaLine.isNotEmpty()) {
                Text(
                    text = metaLine,
                    color = scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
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
                        if (requested != job.scheduleEnabled) onAction(if (requested) TaskAction.RESUME else TaskAction.PAUSE)
                    },
                    enabled = enabled,
                )
            }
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
                        text = if (waiting) "等待执行记录" else "立即执行",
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

        SettingsSectionHeader("最近一次执行")
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .hermesSegmentedCard(index = 0, count = 1)
                    .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (job.last.isBlank() && job.lastStatus.isBlank()) {
                Text("尚无执行状态", color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            } else {
                Text(
                    text = listOf(taskTimestamp(job.last), taskResultStatus(job.lastStatus)).filter(String::isNotBlank).joinToString(" · "),
                    color = scheme.onSurface,
                    style = MaterialTheme.typography.bodyMedium.tabular(),
                )
            }
        }
    }

    if (confirmRun && allowItemWrites && !job.terminal) {
        AlertDialog(
            onDismissRequest = { confirmRun = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("执行并恢复此任务？", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = { Text("Hermes 会启用「${job.name}」，并立即尝试执行一次。") },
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

    if (confirmDelete && allowItemWrites && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = { Text("删除定时任务", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "确认删除「${job.name}」吗？删除后将停止后续调度，已开始的执行可能继续，且无法一键恢复。",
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
            title = { Text("取消正在进行的执行？", fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "本次运行会被中断，任务本身的后续定时计划不受影响。",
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
