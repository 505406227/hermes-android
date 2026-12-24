package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesEmptyStateArt
import app.hermes.android.designsystem.HermesSegmentedControl

/**
 * Cross-server, cross-agent, cross-session Command Center & Unified Inbox screen (Section J).
 * Aggregates active execution stages, progress, subagents, background processes, pending approvals,
 * clarifications, completed/failed/interrupted runs, scheduled results, and delivery errors.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CommandCenterScreen(
    snapshot: CommandCenterSnapshot,
    onBack: () -> Unit,
    onAction: (CommandCenterAction) -> Unit,
    refreshing: Boolean = false,
    onRefresh: (() -> Unit)? = null,
    initialFilter: CommandCenterFilter = CommandCenterFilter.ALL,
    title: String = "指挥中心",
    initialServerId: String? = null,
    initialProfile: String? = null,
    receipt: String? = null,
    onUndo: (() -> Unit)? = null,
) {
    var filterName by rememberSaveable { mutableStateOf(initialFilter.name) }
    var groupByName by rememberSaveable { mutableStateOf(CommandCenterGroupBy.PRIORITY.name) }
    var selectedServerId by rememberSaveable { mutableStateOf(initialServerId.orEmpty()) }
    var selectedProfile by rememberSaveable { mutableStateOf(initialProfile.orEmpty()) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var pendingStop by remember { mutableStateOf<CommandCenterItem?>(null) }

    val activeFilter = CommandCenterFilter.entries.firstOrNull { it.name == filterName } ?: CommandCenterFilter.ALL
    val activeGroupBy = CommandCenterGroupBy.entries.firstOrNull { it.name == groupByName } ?: CommandCenterGroupBy.PRIORITY

    val filtered =
        remember(snapshot, activeFilter, selectedServerId, selectedProfile, searchQuery) {
            CommandCenterAggregator.filterItems(
                snapshot = snapshot,
                filter = activeFilter,
                serverId = selectedServerId.takeIf(String::isNotBlank),
                profile = selectedProfile.takeIf(String::isNotBlank),
                query = searchQuery,
            )
        }
    val grouped =
        remember(filtered, activeGroupBy) {
            CommandCenterAggregator.groupItems(filtered, activeGroupBy)
        }

    Column(
        modifier =
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .testTag("command-center-screen"),
    ) {
        HermesPageTopBar(
            title = title,
            onBack = onBack,
            action = {
                if (onRefresh != null) {
                    HermesIconButton(AppIconName.Refresh, "刷新指挥中心", onClick = onRefresh)
                }
            },
        )
        if (receipt != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(receipt, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                if (onUndo != null) HermesButton("撤销", onUndo, style = HermesButtonStyle.Text)
            }
        }
        RefreshableContent(
            refreshing = refreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "summary-strip") {
                    Spacer(Modifier.height(4.dp))
                    CommandCenterSummaryHeader(counts = snapshot.counts)
                }

                if (snapshot.errorsByServer.isNotEmpty()) {
                    item(key = "server-errors") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            snapshot.errorsByServer.forEach { (serverId, err) ->
                                val label = snapshot.servers.firstOrNull { it.first == serverId }?.second ?: serverId
                                SettingsNoticeCard("$label：$err", tone = HermesBadgeTone.Warning)
                            }
                        }
                    }
                }

                item(key = "search-and-filters") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            label = { Text("搜索任务、Agent、服务器或错误") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CommandCenterFilter.entries.forEach { filter ->
                                val count =
                                    when (filter) {
                                        CommandCenterFilter.ALL -> snapshot.items.size
                                        CommandCenterFilter.ACTIVE -> snapshot.counts.totalActive
                                        CommandCenterFilter.ATTENTION -> snapshot.counts.totalAttention
                                        CommandCenterFilter.SCHEDULED -> snapshot.counts.unreadScheduled
                                        CommandCenterFilter.COMPLETED -> null
                                        CommandCenterFilter.FAILURES -> snapshot.counts.failedRuns + snapshot.counts.deliveryErrors
                                    }?.takeIf { it > 0 }
                                HermesFilterChip(
                                    label = filter.label,
                                    selected = filter == activeFilter,
                                    count = count,
                                    onClick = { filterName = filter.name },
                                )
                            }
                        }
                        if (snapshot.servers.size > 1) {
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                HermesFilterChip(
                                    label = "全部服务器",
                                    selected = selectedServerId.isBlank(),
                                    onClick = { selectedServerId = "" },
                                )
                                snapshot.servers.forEach { (sid, label) ->
                                    HermesFilterChip(
                                        label = label,
                                        selected = selectedServerId == sid,
                                        onClick = { selectedServerId = if (selectedServerId == sid) "" else sid },
                                    )
                                }
                            }
                        }
                        if (snapshot.agents.size > 1) {
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                HermesFilterChip(
                                    label = "全部 Agent",
                                    selected = selectedProfile.isBlank(),
                                    onClick = { selectedProfile = "" },
                                )
                                snapshot.agents.forEach { (pid, label) ->
                                    HermesFilterChip(
                                        label = label,
                                        selected = selectedProfile == pid,
                                        onClick = { selectedProfile = if (selectedProfile == pid) "" else pid },
                                    )
                                }
                            }
                        }
                        HermesSegmentedControl(
                            options = CommandCenterGroupBy.entries.map { it.label },
                            selectedIndex = CommandCenterGroupBy.entries.indexOf(activeGroupBy),
                            onSelect = { idx -> groupByName = CommandCenterGroupBy.entries[idx].name },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                if (filtered.isEmpty()) {
                    item(key = "empty") {
                        when {
                            refreshing ->
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    SettingsProgress()
                                    Text(
                                        text = "正在读取任务…",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            snapshot.errorsByServer.isNotEmpty() ->
                                SettingsNoticeCard(
                                    text = "部分任务未能加载。请检查连接后刷新。",
                                    modifier = Modifier.padding(vertical = 12.dp),
                                    tone = HermesBadgeTone.Danger,
                                )
                            else ->
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 32.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    HermesEmptyStateArt(size = 96.dp)
                                    Text(
                                        text =
                                            if (searchQuery.isNotBlank()) {
                                                "没有匹配的任务记录"
                                            } else {
                                                "当前筛选下暂无「${activeFilter.label}」项目"
                                            },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                        }
                    }
                } else {
                    grouped.forEach { (sectionTitle, sectionItems) ->
                        item(key = "header-" + sectionItems.first().id) {
                            SettingsSectionHeader("$sectionTitle · ${sectionItems.size}")
                        }
                        items(sectionItems, key = { it.id }) { item ->
                            CommandCenterItemCard(
                                item = item,
                                onAction = { action ->
                                    when (action) {
                                        is CommandCenterAction.StopTask -> {
                                            if (action.item.category == CommandCenterCategory.ACTIVE_RUN) {
                                                onAction(action)
                                            } else {
                                                pendingStop = action.item
                                            }
                                        }
                                        else -> onAction(action)
                                    }
                                },
                            )
                        }
                    }
                }

                item(key = "bottom-space") {
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }

    pendingStop?.takeIf { target -> snapshot.items.any { it.id == target.id && it.source == target.source && it.canStop } }?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingStop = null },
            title = { Text("停止这项任务？") },
            text = { Text("${target.source.breadcrumb}\n${target.title}") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingStop = null
                        onAction(CommandCenterAction.StopTask(target))
                    },
                ) { Text("确认停止") }
            },
            dismissButton = { TextButton(onClick = { pendingStop = null }) { Text("取消") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CommandCenterSummaryHeader(counts: CommandCenterCounts) {
    FlowRow(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HermesTonalBadge(
            text = "运行中 ${counts.totalActive}",
            tone = if (counts.totalActive > 0) HermesBadgeTone.Primary else HermesBadgeTone.Neutral,
        )
        HermesTonalBadge(
            text = "待处理 ${counts.totalAttention}",
            tone = if (counts.totalAttention > 0) HermesBadgeTone.Warning else HermesBadgeTone.Neutral,
        )
        if (counts.activeSubagents > 0) {
            HermesTonalBadge(text = "子代理 ${counts.activeSubagents}", tone = HermesBadgeTone.Secondary)
        }
        if (counts.backgroundProcesses > 0) {
            HermesTonalBadge(text = "后台进程 ${counts.backgroundProcesses}", tone = HermesBadgeTone.Secondary)
        }
        if (counts.unreadScheduled > 0) {
            HermesTonalBadge(text = "未读定时 ${counts.unreadScheduled}", tone = HermesBadgeTone.Tertiary)
        }
        if (counts.failedRuns + counts.deliveryErrors > 0) {
            HermesTonalBadge(text = "异常 ${counts.failedRuns + counts.deliveryErrors}", tone = HermesBadgeTone.Danger)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CommandCenterItemCard(
    item: CommandCenterItem,
    onAction: (CommandCenterAction) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(if (item.needsAttention) scheme.surfaceContainerHigh else scheme.surfaceContainerLow)
                .padding(14.dp)
                .testTag("command-center-item-${item.id}"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BotAvatar(
                botKey = item.source.profile,
                size = 30.dp,
                working = item.isActive,
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = item.source.breadcrumb,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HermesTonalBadge(
                text = if (item.expired) "已过期" else item.stage.label,
                tone = if (item.expired) HermesBadgeTone.Neutral else item.stage.tone,
                tabular = false,
            )
        }

        if (item.subtitle.isNotBlank() || item.detail.isNotBlank()) {
            Text(
                text = listOf(item.subtitle, item.detail).filter(String::isNotBlank).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }

        item.progressFraction?.let { progress ->
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)),
            )
        }

        if (item.subagentCount > 0 || item.backgroundProcessCount > 0 || item.artifactCount > 0 || item.unread) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (item.unread) HermesTonalBadge(text = "未读", tone = HermesBadgeTone.Primary, tabular = false)
                if (item.subagentCount > 0) {
                    HermesTonalBadge(
                        text =
                            if (item.activeSubagentCount >
                                0
                            ) {
                                "子代理 ${item.activeSubagentCount}/${item.subagentCount}"
                            } else {
                                "子代理 ${item.subagentCount}"
                            },
                        tone = HermesBadgeTone.Secondary,
                    )
                }
                if (item.backgroundProcessCount > 0) {
                    HermesTonalBadge(text = "后台进程 ${item.backgroundProcessCount}", tone = HermesBadgeTone.Secondary)
                }
                if (item.artifactCount > 0) {
                    HermesTonalBadge(text = "成果 ${item.artifactCount}", tone = HermesBadgeTone.Tertiary)
                }
            }
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (item.canApproveOrRespond && !item.expired) {
                HermesButton(
                    text = if (item.category == CommandCenterCategory.APPROVAL) "去审批" else "去回答",
                    style = HermesButtonStyle.Primary,
                    onClick = { onAction(CommandCenterAction.ApproveOrRespond(item)) },
                )
            }
            if (item.canJumpToSource) {
                HermesButton(
                    text = if (item.source.owner?.peerRevision != null) "查看原站" else "查看详情",
                    style = HermesButtonStyle.Tonal,
                    onClick = { onAction(CommandCenterAction.JumpToSource(item)) },
                )
            }
            if (item.canContinue) {
                HermesButton(
                    text = "进入对话",
                    style = HermesButtonStyle.Text,
                    onClick = { onAction(CommandCenterAction.ContinueTask(item)) },
                )
            }
            if (item.canModify) {
                HermesButton(
                    text = "在对话中处理",
                    style = HermesButtonStyle.Text,
                    onClick = { onAction(CommandCenterAction.ModifyTask(item)) },
                )
            }
            if (item.canOpenArtifacts) {
                HermesButton(
                    text = "成果",
                    style = HermesButtonStyle.Text,
                    onClick = { onAction(CommandCenterAction.OpenArtifacts(item)) },
                )
            }
            if (item.canMarkRead) {
                HermesButton(
                    text = if (item.unread) "标为已读" else "标为未读",
                    style = HermesButtonStyle.Text,
                    onClick = { onAction(CommandCenterAction.MarkRead(item, item.unread)) },
                )
            }
            if (item.canStop) {
                HermesButton(
                    text = "停止",
                    style = HermesButtonStyle.Danger,
                    onClick = { onAction(CommandCenterAction.StopTask(item)) },
                )
            }
        }
    }
}
