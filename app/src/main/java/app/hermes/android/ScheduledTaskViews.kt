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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.tabular
import kotlinx.coroutines.launch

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

internal fun formatCronDeliverLabel(
    deliver: String?,
    rooms: List<CronRoomDeliveryOption> = emptyList(),
): String {
    val clean = normalizeCronDeliverSelection(deliver)
    if (isLocalCronDeliver(clean)) return "仅保存到服务器"
    val target = clean.orEmpty()
    if (target.startsWith("room:", ignoreCase = true)) {
        val matched = rooms.firstOrNull { it.wireTarget == target }
        if (matched != null) return "群聊 · ${matched.roomName}（${matched.hostProfile}）"
        val host = target.substringAfter('@', missingDelimiterValue = "")
        return if (host.isNotBlank()) "托管群聊（归属 $host）" else "托管群聊"
    }
    return target
}

private enum class ScheduledListFilter(
    val label: String,
) {
    ALL("全部"),
    ACTIVE("已启用"),
    PAUSED("已暂停"),
    OTHER("异常/结束"),
}

private fun ScheduledTask.matchesFilter(filter: ScheduledListFilter): Boolean =
    when (filter) {
        ScheduledListFilter.ALL -> true
        ScheduledListFilter.ACTIVE -> scheduleEnabled || isRunning
        ScheduledListFilter.PAUSED -> paused || (!enabled && !terminal && !isRunning)
        ScheduledListFilter.OTHER -> terminal || state == "failed" || state == "error"
    }

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun ScheduledTaskList(
    rows: List<ScheduledTaskRowItem>,
    loaded: Boolean,
    onOpen: (ScheduledTask, String?) -> Unit,
    modifier: Modifier = Modifier,
    hostedGroupTargets: List<CronRoomDeliveryOption> = emptyList(),
) {
    val scheme = MaterialTheme.colorScheme
    var filterName by rememberSaveable { mutableStateOf(ScheduledListFilter.ALL.name) }
    val filter = ScheduledListFilter.valueOf(filterName)
    val pausedCount = rows.count { it.task.matchesFilter(ScheduledListFilter.PAUSED) }
    val activeCount = rows.count { it.task.matchesFilter(ScheduledListFilter.ACTIVE) }
    val otherCount = rows.count { it.task.matchesFilter(ScheduledListFilter.OTHER) }
    val showFilters = rows.isNotEmpty() && listOf(activeCount, pausedCount, otherCount).count { it > 0 } > 1
    val visibleRows = remember(rows, filter) { rows.filter { it.task.matchesFilter(filter) } }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
    ) {
        if (showFilters) {
            item(key = "filters") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HermesFilterChip("全部 (${rows.size})", filter == ScheduledListFilter.ALL, enabled = true, onClick = {
                        filterName =
                            ScheduledListFilter.ALL.name
                    })
                    if (activeCount > 0) {
                        HermesFilterChip("已启用 ($activeCount)", filter == ScheduledListFilter.ACTIVE, enabled = true, onClick = {
                            filterName =
                                ScheduledListFilter.ACTIVE.name
                        })
                    }
                    if (pausedCount > 0) {
                        HermesFilterChip("已暂停 ($pausedCount)", filter == ScheduledListFilter.PAUSED, enabled = true, onClick = {
                            filterName =
                                ScheduledListFilter.PAUSED.name
                        })
                    }
                    if (otherCount > 0) {
                        HermesFilterChip("异常/结束 ($otherCount)", filter == ScheduledListFilter.OTHER, enabled = true, onClick = {
                            filterName =
                                ScheduledListFilter.OTHER.name
                        })
                    }
                }
            }
        }
        if (visibleRows.isEmpty() && !loaded) {
            item(key = "shimmer") {
                HermesShimmerList(
                    count = 4,
                    lines = 2,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        if (visibleRows.isEmpty() && loaded) {
            item(key = "empty") {
                WorkbenchEmpty(
                    if (rows.isEmpty()) "还没有定时任务" else "此分类下暂无计划",
                    schedule = true,
                    modifier = Modifier.fillParentMaxSize(),
                )
            }
        }
        for ((ownerProfile, group) in visibleRows.groupBy { it.ownerProfile }) {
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
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = job.name,
                            color = scheme.onSurface,
                            style = MaterialTheme.typography.titleMediumEmphasized,
                            maxLines = 3,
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
                            text = "下次 ${taskDeviceTime(job.next, job.timezone)}",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall.tabular(),
                        )
                    }
                    if (!isLocalCronDeliver(job.deliver)) {
                        Text(
                            text = "投递 ${formatCronDeliverLabel(job.deliver, hostedGroupTargets)}",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    val issue = job.lastError.ifBlank { job.deliveryError }
                    if (issue.isNotBlank()) {
                        Text(
                            text = "最近异常：$issue",
                            color = scheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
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
    onTriggerConfirmed: ((allowPausedTrigger: Boolean) -> Unit)? = null,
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
    hostedGroupTargets: List<CronRoomDeliveryOption> = emptyList(),
    pendingAction: PendingScheduledAction? = null,
    onRefreshPendingAction: (() -> Unit)? = null,
    onAcknowledgePendingAction: (() -> Unit)? = null,
    history: ScheduledHistoryRead? = null,
    historyLoading: Boolean = false,
    historyError: String = "",
    onRefreshHistory: (() -> Unit)? = null,
    onLoadRunReply: (suspend (ScheduledRun) -> Result<String?>)? = null,
    onInquireRun: ((ScheduledRun) -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var confirmRun by remember(job.id, job.paused, job.scheduleEnabled) { mutableStateOf(false) }
    var confirmResume by remember(job, ownerBotProfile, enabled, allowItemWrites) { mutableStateOf(false) }
    var confirmDelete by remember(job.id) { mutableStateOf(false) }
    var confirmCancelRunId by remember(job.id) { mutableStateOf<String?>(null) }
    val expandedReplies = remember(job.id, ownerBotProfile) { mutableStateMapOf<String, String>() }
    val loadingReplies = remember(job.id, ownerBotProfile) { mutableStateMapOf<String, Boolean>() }
    val replyErrors = remember(job.id, ownerBotProfile) { mutableStateMapOf<String, String>() }
    val resolvedOwnerLabel = ownerBotLabel?.takeIf(String::isNotBlank) ?: ownerBotProfile
    val deliverLabel = formatCronDeliverLabel(job.deliver, hostedGroupTargets)
    val writeLockedByPending = pendingAction != null
    val effectiveWriteEnabled = enabled && !writeLockedByPending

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
                    maxLines = 3,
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
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = job.name,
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
                    text = "下次执行  ${taskDeviceTime(job.next, job.timezone)}",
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
                                if (isLocalCronDeliver(deliver)) {
                                    "仅保存到服务器"
                                } else {
                                    "投递 ${formatCronDeliverLabel(deliver, hostedGroupTargets)}"
                                },
                            )
                        }
                    job.failureDeliver?.takeIf(String::isNotBlank)?.let { add("失败投递 ${formatCronDeliverLabel(it, hostedGroupTargets)}") }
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
                    job.attachToSession?.let { add("附加到会话：${if (it) "是" else "否"}") }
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

        if (pendingAction != null && onRefreshPendingAction != null && onAcknowledgePendingAction != null) {
            PendingActionReconciliationCard(
                action = pendingAction,
                refreshing = !enabled,
                onRefresh = onRefreshPendingAction,
                onAcknowledge = onAcknowledgePendingAction,
            )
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
                    supporting =
                        when {
                            job.paused -> "当前已暂停，不会按计划执行；开启后将恢复周期调度"
                            !job.scheduleEnabled -> "当前未启用，开启后将按计划执行"
                            else -> "按计划自动执行，关闭后将暂停调度"
                        },
                    checked = job.scheduleEnabled,
                    onCheckedChange = { requested ->
                        if (requested != job.scheduleEnabled) {
                            if (requested) confirmResume = true else onAction(TaskAction.PAUSE)
                        }
                    },
                    enabled = effectiveWriteEnabled,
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
                if (canCancelRun && onCancelRun != null && job.canCancelLiveExecution) {
                    HermesButton(
                        text = "取消本次运行",
                        onClick = { confirmCancelRunId = job.liveExecutionId },
                        style = HermesButtonStyle.Danger,
                        enabled = effectiveWriteEnabled,
                        leadingIcon = AppIconName.Stop,
                        maxLines = 3,
                    )
                }
                HermesButton(
                    text = "编辑",
                    onClick = onEdit,
                    style = HermesButtonStyle.Tonal,
                    enabled = effectiveWriteEnabled,
                    leadingIcon = AppIconName.Edit,
                    maxLines = 3,
                )
                if (!job.terminal) {
                    val triggerLabel =
                        when {
                            waiting -> "等待执行"
                            job.scheduleEnabled -> "立即执行"
                            else -> "启用并立即执行"
                        }
                    HermesButton(
                        text = triggerLabel,
                        onClick = {
                            if (job.scheduleEnabled) {
                                onTriggerConfirmed?.invoke(false) ?: onAction(TaskAction.TRIGGER)
                            } else {
                                confirmRun = true
                            }
                        },
                        style = HermesButtonStyle.Primary,
                        enabled = effectiveWriteEnabled && !waiting && !job.isRunning,
                        maxLines = 3,
                        modifier = Modifier.testTag("scheduled-trigger-button"),
                    )
                }
                if (onDelete != null) {
                    HermesButton(
                        text = "删除任务",
                        onClick = { confirmDelete = true },
                        style = HermesButtonStyle.Danger,
                        enabled = effectiveWriteEnabled,
                        leadingIcon = AppIconName.Trash,
                        maxLines = 3,
                    )
                }
            }
        }

        val last = listOf(taskDeviceTime(job.last, job.timezone), taskResultStatus(job.lastStatus)).filter(String::isNotBlank)
        if (last.isNotEmpty() || job.lastError.isNotBlank() || job.deliveryError.isNotBlank()) {
            SettingsSectionHeader("最近一次执行")
            Column(
                modifier = Modifier.fillMaxWidth().hermesSegmentedCard(index = 0, count = 1).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (last.isNotEmpty()) {
                    Text(
                        text = last.joinToString(" · "),
                        color = scheme.onSurface,
                        style = MaterialTheme.typography.bodyMedium.tabular(),
                    )
                }
                if (job.lastError.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = "执行错误：${job.lastError}",
                            color = scheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (job.deliveryError.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = "投递错误：${job.deliveryError}",
                            color = scheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }

        if (history != null || historyLoading || historyError.isNotBlank()) {
            val displayRuns = remember(history, ownerBotProfile) { history?.displayRuns(ownerBotProfile).orEmpty() }
            val withheld = history?.withheld == true || history?.rows?.any { it.profile != ownerBotProfile } == true
            SettingsSectionHeader(if (displayRuns.isNotEmpty()) "运行历史（${displayRuns.size}）" else "运行历史")
            when {
                historyError.isNotBlank() ->
                    SettingsNoticeCard(text = historyError, tone = HermesBadgeTone.Danger)
                historyLoading && displayRuns.isEmpty() ->
                    HermesShimmerList(count = 3, lines = 2)
                displayRuns.isEmpty() && withheld ->
                    SettingsNoticeCard(text = "无法核实记录所属的 Bot，已隐藏。", tone = HermesBadgeTone.Neutral)
                displayRuns.isEmpty() && history?.rows == null ->
                    SettingsNoticeCard(text = "服务端暂未提供运行历史", tone = HermesBadgeTone.Neutral)
                displayRuns.isEmpty() ->
                    SettingsNoticeCard(text = "暂无运行历史记录", tone = HermesBadgeTone.Neutral)
                else -> {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(HermesSegmentedGap),
                        modifier = Modifier.testTag("scheduled-run-history"),
                    ) {
                        displayRuns.forEachIndexed { index, run ->
                            val (statusLabel, statusTone) = timelineDocumentRunLabel(run)
                            val runReplyText = expandedReplies[run.key]
                            val runReplyLoading = loadingReplies[run.key] == true
                            val runReplyError = replyErrors[run.key]
                            Column(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .hermesSegmentedCard(index = index, count = displayRuns.size)
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    HermesTonalBadge(text = statusLabel, tone = statusTone, tabular = false)
                                    if (run.started.isNotBlank()) {
                                        Text(
                                            text = taskDeviceTime(run.started, job.timezone),
                                            color = scheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.labelSmall.tabular(),
                                        )
                                    }
                                }
                                if (run.title.isNotBlank()) {
                                    Text(
                                        text = run.title,
                                        color = scheme.onSurface,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                                if (run.preview.isNotBlank() && run.preview != run.title) {
                                    SelectionContainer {
                                        Text(
                                            text = run.preview,
                                            color = scheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                                if (!run.document && run.profile == ownerBotProfile) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        if (onLoadRunReply != null) {
                                            TextButton(
                                                onClick = {
                                                    if (runReplyText != null) {
                                                        expandedReplies.remove(run.key)
                                                        replyErrors.remove(run.key)
                                                    } else if (!runReplyLoading) {
                                                        loadingReplies[run.key] = true
                                                        replyErrors.remove(run.key)
                                                        scope.launch {
                                                            try {
                                                                val res = onLoadRunReply(run)
                                                                res.fold(
                                                                    onSuccess = { body ->
                                                                        expandedReplies[run.key] = body?.ifBlank { null } ?: "本次执行未生成助手正文。"
                                                                    },
                                                                    onFailure = { err ->
                                                                        replyErrors[run.key] =
                                                                            err.message?.takeIf(String::isNotBlank) ?: "无法读取执行输出，请稍后重试"
                                                                    },
                                                                )
                                                            } finally {
                                                                loadingReplies.remove(run.key)
                                                            }
                                                        }
                                                    }
                                                },
                                                enabled = !runReplyLoading,
                                                modifier = Modifier.heightIn(min = 48.dp),
                                            ) {
                                                Text(
                                                    when {
                                                        runReplyLoading -> "读取中…"
                                                        runReplyText != null -> "收起输出"
                                                        else -> "查看输出"
                                                    },
                                                )
                                            }
                                        }
                                        if (!run.active && run.confirmedSession && onInquireRun != null) {
                                            TextButton(
                                                onClick = { onInquireRun(run) },
                                                modifier = Modifier.heightIn(min = 48.dp),
                                            ) { Text("到会话问询") }
                                        }
                                    }
                                }
                                if (!runReplyError.isNullOrBlank()) {
                                    Text(text = runReplyError, color = scheme.error, style = MaterialTheme.typography.bodySmall)
                                }
                                if (!runReplyText.isNullOrBlank()) {
                                    SelectionContainer {
                                        Text(
                                            text = runReplyText,
                                            color = scheme.onSurface,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (withheld) {
                        Text(
                            text = "部分记录无法核实所属 Bot，已隐藏。",
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }

        val notepadText = job.notepad?.trim().orEmpty()
        if (notepadText.isNotEmpty()) {
            SettingsSectionHeader("任务便笺")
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
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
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
                                    text = taskDeviceTime(incident.startedAt, job.timezone),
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
                                text = "恢复于 ${taskDeviceTime(incident.resolvedAt, job.timezone)}",
                                color = scheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelSmall.tabular(),
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmRun && allowItemWrites && !job.terminal && !writeLockedByPending) {
        val isRecurring = job.schedule.kind != "once"
        val stackVertically = LocalDensity.current.fontScale >= 1.5f
        val ownerDisplay =
            if (resolvedOwnerLabel == ownerBotProfile) resolvedOwnerLabel else "$resolvedOwnerLabel（$ownerBotProfile）"
        AlertDialog(
            onDismissRequest = { confirmRun = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(28.dp),
            title = {
                Text(
                    if (isRecurring) "永久启用并立即执行？" else "启用并立即执行？",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
            },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        if (isRecurring) {
                            "当前 Hermes 服务端不支持对暂停计划单独试跑一次。确认后将永久恢复「${job.name}」的后续周期调度，并立即执行一次；若任务已在运行，服务端将拒绝重复触发。"
                        } else {
                            "确认后将启用「${job.name}」并立即执行一次。"
                        },
                        color = scheme.onSurfaceVariant,
                    )
                    Text(
                        "执行 Bot：$ownerDisplay",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    Text(
                        "执行计划：${job.schedule.label(timezone = job.timezone)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    Text("投递目标：$deliverLabel", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    val contentSummary = job.prompt.ifBlank { job.script.orEmpty() }.take(240)
                    if (contentSummary.isNotBlank()) {
                        Text(contentSummary, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                if (stackVertically) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HermesButton(
                            text = "启用并立即执行",
                            onClick = {
                                confirmRun = false
                                onTriggerConfirmed?.invoke(true) ?: onAction(TaskAction.TRIGGER)
                            },
                            style = HermesButtonStyle.Primary,
                            maxLines = Int.MAX_VALUE,
                            centerWrappedLabel = true,
                            modifier = Modifier.fillMaxWidth().testTag("scheduled-confirm-run-button"),
                        )
                        HermesButton(
                            text = "取消",
                            onClick = { confirmRun = false },
                            style = HermesButtonStyle.Tonal,
                            maxLines = Int.MAX_VALUE,
                            centerWrappedLabel = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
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
                            text = "启用并立即执行",
                            onClick = {
                                confirmRun = false
                                onTriggerConfirmed?.invoke(true) ?: onAction(TaskAction.TRIGGER)
                            },
                            style = HermesButtonStyle.Primary,
                            maxLines = 2,
                            centerWrappedLabel = true,
                            modifier = Modifier.weight(1f).testTag("scheduled-confirm-run-button"),
                        )
                    }
                }
            },
        )
    }

    if (confirmResume && allowItemWrites && effectiveWriteEnabled && !job.scheduleEnabled) {
        HermesConfirmDialog(
            title = "启用定时任务？",
            confirmLabel = "确认启用",
            onConfirm = {
                confirmResume = false
                onAction(TaskAction.RESUME)
            },
            onDismiss = { confirmResume = false },
            body = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("$resolvedOwnerLabel 将按计划执行「${job.name}」。")
                    Text(
                        "执行计划：${job.schedule.label(timezone = job.timezone)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                    )
                    Text("投递目标：$deliverLabel", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    val contentSummary = job.prompt.ifBlank { job.script.orEmpty() }.take(240)
                    if (contentSummary.isNotBlank()) {
                        Text(contentSummary, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
        )
    }

    if (confirmDelete && allowItemWrites && onDelete != null && !writeLockedByPending) {
        HermesConfirmDialog(
            title = "删除定时任务",
            confirmLabel = "确认删除",
            impact = "删除「${job.name}」后不能恢复。已经开始的任务可能继续运行。",
            destructive = true,
            onConfirm = {
                confirmDelete = false
                onDelete(job)
            },
            onDismiss = { confirmDelete = false },
        )
    }

    val lockedCancelRunId = confirmCancelRunId
    if (lockedCancelRunId != null && canCancelRun && onCancelRun != null && !writeLockedByPending) {
        val runStillMatches = job.liveExecutionId == lockedCancelRunId
        HermesConfirmDialog(
            title = "取消本次运行？",
            confirmLabel = if (runStillMatches) "发送取消请求" else "知道了",
            cancelLabel = "继续运行",
            impact =
                if (runStillMatches) {
                    "将请求停止此任务当前正在进行的一次运行。以后的计划不变。若期间切换为新运行，请刷新后再核对。"
                } else {
                    "运行记录已变化，当前确认已失效，未发送取消请求。"
                },
            destructive = runStillMatches,
            onConfirm = {
                confirmCancelRunId = null
                if (runStillMatches) {
                    onCancelRun(job.copy(liveExecutionId = lockedCancelRunId))
                }
            },
            onDismiss = { confirmCancelRunId = null },
        )
    }
}
