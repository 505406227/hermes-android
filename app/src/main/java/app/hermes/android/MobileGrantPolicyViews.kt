package app.hermes.android

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

private val ledgerTimeFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")

internal fun formatGrantDurationSummary(
    grant: MobileCapabilityGrant,
    nowWallMs: Long,
): String =
    when {
        grant.isRevoked -> "已撤销"
        grant.isConsumed -> "单次已使用"
        grant.isExpired(nowWallMs) -> "已过期"
        grant.duration == MobileGrantDuration.DENY -> "已拒绝"
        grant.duration == MobileGrantDuration.ONCE -> "仅本次"
        grant.duration == MobileGrantDuration.DURING_TASK -> "当前任务期间"
        grant.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED -> "持续至主动撤销"
        grant.duration == MobileGrantDuration.TIMED_CUSTOM -> {
            val remainingSec = (((grant.expiresAtWallMs ?: nowWallMs) - nowWallMs) / 1_000L).coerceAtLeast(0L)
            when {
                remainingSec >= 86_400L -> "限时 · 剩 ${remainingSec / 86_400L} 天"
                remainingSec >= 3_600L -> "限时 · 剩 ${remainingSec / 3_600L} 小时"
                remainingSec >= 60L -> "限时 · 剩 ${(remainingSec + 59L) / 60L} 分钟"
                else -> "限时 · 剩 $remainingSec 秒"
            }
        }
        else -> grant.duration.label
    }

internal fun formatOperationSummary(operations: Set<MobileOperationType>): String {
    if (operations.isEmpty()) return "未选择操作"
    return MobileOperationType.entries
        .filter { it in operations }
        .joinToString(" / ") { it.label }
}

internal fun formatScopeSummary(
    capability: MobileCapability,
    scope: MobileDataScope,
): String =
    when (capability) {
        MobileCapability.CALENDAR -> {
            val target =
                when {
                    scope.allCalendars -> "全部日历"
                    scope.calendarIds.isEmpty() -> "未选日历"
                    else -> "${scope.calendarIds.size} 个日历"
                }
            val window = scope.calendarMaxWindowDays?.let { "≤${it}天" } ?: "不限跨度"
            "$target · ${scope.calendarDetailLevel.label} · $window"
        }
        MobileCapability.REMINDERS -> {
            val parts =
                buildList {
                    add(if (scope.allReminders) "全部提醒" else "${scope.reminderListIds.size} 个清单")
                    if (scope.allowRecurringReminders) add("含重复")
                    if (scope.allowSystemReminders) add("含系统提醒")
                }
            parts.joinToString(" · ")
        }
        MobileCapability.LOCATION -> scope.locationPrecision.label
        MobileCapability.CONTACTS ->
            if (scope.contactFields.isEmpty()) "未选字段" else scope.contactFields.sorted().joinToString("、")
        MobileCapability.HEALTH ->
            "读 ${scope.healthReadMetrics.size} 项 / 写 ${scope.healthWriteMetrics.size} 项"
        MobileCapability.FILES ->
            when (scope.fileAccessTier) {
                FileAccessTier.DENIED -> "不允许访问"
                FileAccessTier.SPECIFIC_FOLDERS -> {
                    val base = "指定文件夹（${scope.fileRoots.size} 个）"
                    if (scope.allowMultiFileWrite) "$base · 支持批量修改" else base
                }
                FileAccessTier.ALL_FILES ->
                    if (scope.allowMultiFileWrite) "所有文件访问 · 支持批量修改" else "所有文件访问"
            }
        MobileCapability.NOTIFICATIONS -> "按授权状态投递"
        MobileCapability.DEVICE_EXECUTION -> "受控设备操作"
    }

internal fun formatGrantStatusBadge(
    grant: MobileCapabilityGrant?,
    nowWallMs: Long,
): String {
    if (grant == null) return "未授权"
    if (grant.duration == MobileGrantDuration.DENY) return "已拒绝"
    val duration = formatGrantDurationSummary(grant, nowWallMs)
    val mode = grant.confirmationMode.label
    return "$duration · $mode"
}

internal fun formatLedgerStatusLabel(status: MobileExecutionStatus): String = status.label

internal fun formatLedgerTimestamp(
    wallMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): String = ledgerTimeFormat.withZone(zone).format(Instant.ofEpochMilli(wallMs))

internal fun buildGrantConfirmationDetail(
    decision: MobileGrantDecision.RequireConfirmation,
    request: MobileActionAccessRequest,
): String =
    "${request.capability.label} · ${request.operation.label}（${request.actionName}）\n" +
        decision.detail

@DrawableRes
private fun capabilityIcon(capability: MobileCapability): Int =
    when (capability) {
        MobileCapability.CALENDAR -> R.drawable.ic_reply_calendar
        MobileCapability.REMINDERS -> R.drawable.ic_schedule
        MobileCapability.LOCATION -> R.drawable.ic_attach_location
        MobileCapability.CONTACTS -> R.drawable.ic_account
        MobileCapability.HEALTH -> R.drawable.ic_analytics
        MobileCapability.FILES -> R.drawable.ic_attach_file
        MobileCapability.NOTIFICATIONS -> R.drawable.ic_inbox
        MobileCapability.DEVICE_EXECUTION -> R.drawable.ic_terminal
    }

private fun defaultOperationsFor(capability: MobileCapability): List<MobileOperationType> =
    when (capability) {
        MobileCapability.CALENDAR ->
            listOf(
                MobileOperationType.READ,
                MobileOperationType.CREATE,
                MobileOperationType.UPDATE,
                MobileOperationType.DELETE,
            )
        MobileCapability.REMINDERS ->
            listOf(
                MobileOperationType.READ,
                MobileOperationType.CREATE,
                MobileOperationType.UPDATE,
                MobileOperationType.DELETE,
            )
        MobileCapability.LOCATION -> listOf(MobileOperationType.READ)
        MobileCapability.CONTACTS -> listOf(MobileOperationType.READ)
        MobileCapability.HEALTH -> listOf(MobileOperationType.READ, MobileOperationType.CREATE)
        MobileCapability.FILES ->
            listOf(
                MobileOperationType.READ,
                MobileOperationType.CREATE,
                MobileOperationType.UPDATE,
                MobileOperationType.DELETE,
                MobileOperationType.EXECUTE,
            )
        MobileCapability.NOTIFICATIONS -> listOf(MobileOperationType.READ, MobileOperationType.SEND)
        MobileCapability.DEVICE_EXECUTION -> listOf(MobileOperationType.READ, MobileOperationType.EXECUTE)
    }

private enum class LedgerFilter(val label: String) {
    ALL("全部"),
    ACTIVE("进行中"),
    SUCCEEDED("已完成"),
    ISSUES("已拦截与失败"),
}

/**
 * Centralized Settings management panel for V.2 scoped autonomous authorization & live ledger.
 * Strictly isolated to the given MobileGrantSubject (server, account, device, bot).
 */
@Composable
internal fun MobileGrantPolicyOverview(
    subject: MobileGrantSubject,
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator,
    availableCalendars: List<DeviceCalendar> = emptyList(),
    availableFolderRoots: List<String> = emptyList(),
    activeTaskId: String? = null,
    activeSessionId: String? = null,
    nowWallMs: () -> Long = System::currentTimeMillis,
    onPolicyChanged: () -> Unit = {},
) {
    var revision by remember(subject) { mutableIntStateOf(0) }
    var editingTarget by remember(subject) { mutableStateOf<Pair<MobileCapability, MobileCapabilityGrant?>?>(null) }
    var changeIssue by remember(subject) { mutableStateOf<String?>(null) }
    val allLedger by coordinator.ledgerFlow.collectAsState()
    val subjectLedger = remember(allLedger, subject) { allLedger.filter { it.subject.matches(subject) } }
    val activeRuns = remember(subjectLedger) { subjectLedger.filterNot { it.status.terminal } }

    DisposableEffect(store, subject) {
        val handle =
            store.addListener { changed ->
                if (changed == null || changed.matches(subject)) {
                    revision++
                    onPolicyChanged()
                }
            }
        onDispose { handle.close() }
    }

    val currentNow = nowWallMs()
    val activeGrants =
        remember(subject, revision, currentNow) {
            store.activeGrantsFor(subject, currentNow)
        }
    val grantsByCapability =
        remember(activeGrants) {
            activeGrants.groupBy { it.capability }
        }

    SettingsControlSection("能力授权与自主执行 · ${subject.botProfile}") {
        Text(
            "${subject.normalizedOrigin} · 设备 ${subject.deviceId}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            "按能力分别设置数据范围、读写改删操作、确认模式、有效期与后台策略。撤权立即停止所有执行且不自动补发。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (activeGrants.isNotEmpty() || activeRuns.isNotEmpty()) {
            OutlinedButton(
                onClick = {
                    coordinator.revokeSubject(subject, nowWallMs())
                    revision++
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("全部撤销并立即停止（${activeGrants.size} 项授权 / ${activeRuns.size} 个运行中）")
            }
        }
        MobileCapability.entries.forEachIndexed { idx, capability ->
            val capGrants = grantsByCapability[capability].orEmpty()
            val primary = capGrants.firstOrNull { it.duration == MobileGrantDuration.DENY } ?: capGrants.firstOrNull()
            val summary =
                if (primary == null) {
                    "未授权 · 触发时按需询问"
                } else {
                    val extras =
                        buildList {
                            if (capGrants.size > 1) add("${capGrants.size} 条生效规则")
                            add(formatGrantStatusBadge(primary, currentNow))
                            if (primary.duration != MobileGrantDuration.DENY) {
                                add(formatOperationSummary(primary.allowedOperations))
                                add(formatScopeSummary(capability, primary.dataScope))
                                if (primary.allowBackground) add("允许后台")
                                if (primary.allowScreenLocked) add("允许锁屏")
                            }
                        }
                    extras.joinToString(" · ")
                }
            ProfileSettingsRow(
                title = capability.label,
                value = summary,
                iconRes = capabilityIcon(capability),
                index = idx,
                count = MobileCapability.entries.size,
                destructive = primary?.duration == MobileGrantDuration.DENY,
                onClick = { editingTarget = capability to primary },
            )
            if (capGrants.size > 1) {
                capGrants.drop(1).forEach { extraGrant ->
                    val extraValue =
                        "${extraGrant.confirmationMode.label} · " +
                            "${formatOperationSummary(extraGrant.allowedOperations)} · " +
                            formatScopeSummary(capability, extraGrant.dataScope)
                    ProfileSettingsRow(
                        title = "  └ 附加规则 · ${formatGrantDurationSummary(extraGrant, currentNow)}",
                        value = extraValue,
                        destructive = extraGrant.duration == MobileGrantDuration.DENY,
                        onClick = { editingTarget = capability to extraGrant },
                    )
                }
            }
        }
    }

    MobileExecutionLedgerSection(
        entries = subjectLedger,
        onStopEntry = { entryId -> coordinator.stopExecution(entryId, nowWallMs()) },
        onRevokeEntryGrant = { entry ->
            if (entry.grantId != null) {
                coordinator.revokeGrant(subject, entry.grantId, nowWallMs())
            } else {
                coordinator.revokeCapability(subject, entry.capability, nowWallMs())
            }
            revision++
        },
    )

    changeIssue?.let { SettingsNoticeCard(it, tone = HermesBadgeTone.Warning) }
    editingTarget?.let { (capability, targetGrant) ->
        val original = remember(subject, capability, targetGrant) { store.subjectGenerationFor(subject) }
        MobileGrantEditorDialog(
            subject = subject,
            capability = capability,
            existing = targetGrant,
            availableCalendars = availableCalendars,
            availableFolderRoots = availableFolderRoots,
            activeTaskId = activeTaskId,
            activeSessionId = activeSessionId,
            nowWallMs = nowWallMs(),
            onDismiss = { editingTarget = null },
            onSave = { updated ->
                changeIssue = try {
                    coordinator.updateGrant(updated, nowWallMs(), original)
                    null
                } catch (_: Exception) {
                    "未能保存。请核对配对和访问权限，再重新选择。"
                }
                editingTarget = null
                revision++
            },
            onRevoke = {
                if (targetGrant != null) {
                    coordinator.revokeGrant(subject, targetGrant.grantId, nowWallMs())
                } else {
                    coordinator.revokeCapability(subject, capability, nowWallMs())
                }
                editingTarget = null
                revision++
            },
        )
    }
}

/** Compact in-chat live execution banner with immediate Stop and Revoke controls. */
@Composable
internal fun MobileLiveExecutionBanner(
    subject: MobileGrantSubject,
    coordinator: MobileExecutionCoordinator,
    onOpenPolicyManager: () -> Unit = {},
    nowWallMs: () -> Long = System::currentTimeMillis,
) {
    val allEntries by coordinator.ledgerFlow.collectAsState()
    val subjectEntries = remember(allEntries, subject) { allEntries.filter { it.subject.matches(subject) } }
    val active = remember(subjectEntries) { subjectEntries.filterNot { it.status.terminal } }
    val latest = active.firstOrNull() ?: subjectEntries.firstOrNull() ?: return

    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val modeTag = if (latest.autonomous) "范围内自动执行" else "手动确认"
                Text(
                    "${subject.botProfile} · ${latest.capability.label}（${latest.operation.label}）· $modeTag",
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${latest.scopeSummary.ifBlank { latest.actionName }} · ${formatLedgerStatusLabel(latest.status)}" +
                        if (active.size > 1) "（另有 ${active.size - 1} 项进行中）" else "",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                if (active.isNotEmpty()) {
                    TextButton(onClick = { coordinator.stopExecution(latest.entryId, nowWallMs()) }) {
                        Text("停止")
                    }
                }
                TextButton(onClick = { coordinator.revokeSubject(subject, nowWallMs()) }) {
                    Text("撤权")
                }
                TextButton(onClick = onOpenPolicyManager) {
                    Text("授权与记录")
                }
            }
        }
    }
}

/** Live execution ledger showing what ran, scope, timestamp, autonomous/manual mode, and stop/revoke controls. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MobileExecutionLedgerSection(
    entries: List<MobileExecutionLedgerEntry>,
    onStopEntry: (String) -> Unit,
    onRevokeEntryGrant: (MobileExecutionLedgerEntry) -> Unit,
) {
    var filter by remember { mutableStateOf(LedgerFilter.ALL) }
    val filtered =
        remember(entries, filter) {
            when (filter) {
                LedgerFilter.ALL -> entries
                LedgerFilter.ACTIVE -> entries.filterNot { it.status.terminal }
                LedgerFilter.SUCCEEDED -> entries.filter { it.status == MobileExecutionStatus.SUCCEEDED }
                LedgerFilter.ISSUES ->
                    entries.filter {
                        it.status in
                            setOf(
                                MobileExecutionStatus.FAILED,
                                MobileExecutionStatus.DENIED,
                                MobileExecutionStatus.CANCELLED_BY_REVOCATION,
                                MobileExecutionStatus.CANCELLED_BY_USER,
                                MobileExecutionStatus.TIMED_OUT,
                            )
                    }
            }
        }

    SettingsControlSection("实时执行记录（${entries.size}）") {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (option in LedgerFilter.entries) {
                HermesFilterChip(
                    label = option.label,
                    selected = filter == option,
                    onClick = { filter = option },
                )
            }
        }
        if (filtered.isEmpty()) {
            Text(
                "暂无匹配的执行记录。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            for (entry in filtered.take(50)) {
                val mode = if (entry.autonomous) "自动执行" else "确认执行"
                val timeText = formatLedgerTimestamp(entry.startedAtWallMs)
                val detail =
                    buildString {
                        append("$timeText · $mode · ${formatLedgerStatusLabel(entry.status)}")
                        if (entry.scopeSummary.isNotBlank()) append("\n范围：${entry.scopeSummary}")
                        if (entry.summary.isNotBlank()) append("\n结果：${entry.summary}")
                        entry.error?.takeIf { it.isNotBlank() }?.let { append("\n原因：$it") }
                    }
                ProfileSettingsRow(
                    title = "${entry.capability.label} · ${entry.operation.label} (${entry.actionName})",
                    value = detail,
                    iconRes = capabilityIcon(entry.capability),
                    destructive =
                        entry.status == MobileExecutionStatus.CANCELLED_BY_REVOCATION ||
                            entry.status == MobileExecutionStatus.FAILED,
                    showChevron = false,
                    trailing = {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (!entry.status.terminal) {
                                TextButton(onClick = { onStopEntry(entry.entryId) }) { Text("停止") }
                            }
                            if (entry.grantId != null || !entry.status.terminal) {
                                TextButton(onClick = { onRevokeEntryGrant(entry) }) { Text("撤权") }
                            }
                        }
                    },
                )
            }
        }
    }
}

private val customDurationPresetsMinutes = listOf(15L, 60L, 480L, 1_440L, 10_080L)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MobileGrantEditorDialog(
    subject: MobileGrantSubject,
    capability: MobileCapability,
    existing: MobileCapabilityGrant?,
    availableCalendars: List<DeviceCalendar> = emptyList(),
    availableFolderRoots: List<String> = emptyList(),
    activeTaskId: String? = null,
    activeSessionId: String? = null,
    nowWallMs: Long = System.currentTimeMillis(),
    onDismiss: () -> Unit,
    onSave: (MobileCapabilityGrant) -> Unit,
    onRevoke: () -> Unit,
) {
    val supportedOps = remember(capability) { defaultOperationsFor(capability) }
    var duration by remember(existing, capability) {
        mutableStateOf(existing?.duration ?: MobileGrantDuration.PERSISTENT_UNTIL_REVOKED)
    }
    var customMinutesText by remember(existing) {
        val initialMinutes =
            existing?.customDurationMs?.let { (it / 60_000L).coerceAtLeast(1L) } ?: 60L
        mutableStateOf(initialMinutes.toString())
    }
    var confirmationMode by remember(existing, capability) {
        mutableStateOf(existing?.confirmationMode ?: MobileConfirmationMode.ALWAYS_ASK)
    }
    var selectedOps by remember(existing, capability) {
        mutableStateOf(existing?.allowedOperations ?: setOf(MobileOperationType.READ))
    }
    var deleteAlwaysAskOverride by remember(existing, capability) {
        mutableStateOf(existing?.operationConfirmationOverrides?.get(MobileOperationType.DELETE) == MobileConfirmationMode.ALWAYS_ASK)
    }
    var allowBackground by remember(existing) { mutableStateOf(existing?.allowBackground == true) }
    var allowScreenLocked by remember(existing) { mutableStateOf(existing?.allowScreenLocked == true) }

    // Capability-specific data scope state
    var allCalendars by remember(existing) { mutableStateOf(existing?.dataScope?.allCalendars == true) }
    var selectedCalendarIds by remember(existing, availableCalendars) {
        mutableStateOf(
            existing?.dataScope?.calendarIds
                ?: availableCalendars.firstOrNull()?.id?.toString()?.let(::setOf).orEmpty(),
        )
    }
    var calendarDetail by remember(existing) {
        mutableStateOf(existing?.dataScope?.calendarDetailLevel ?: CalendarDetailLevel.FULL_DETAILS)
    }
    var locationPrecision by remember(existing) {
        mutableStateOf(existing?.dataScope?.locationPrecision ?: LocationScopePrecision.APPROXIMATE)
    }
    var allowRecurringReminders by remember(existing) {
        mutableStateOf(existing?.dataScope?.allowRecurringReminders == true)
    }
    var allowSystemReminders by remember(existing) {
        mutableStateOf(existing?.dataScope?.allowSystemReminders == true)
    }
    var selectedContactFields by remember(existing) {
        mutableStateOf(existing?.dataScope?.contactFields ?: setOf("phone", "email"))
    }
    var selectedHealthRead by remember(existing) {
        mutableStateOf(
            existing?.dataScope?.healthReadMetrics
                ?: setOf("steps", "workouts", "active_energy", "sleep", "heart_rate"),
        )
    }
    var selectedHealthWrite by remember(existing) {
        mutableStateOf(existing?.dataScope?.healthWriteMetrics ?: setOf("water", "weight"))
    }
    var fileTier by remember(existing) {
        mutableStateOf(
            existing?.dataScope?.fileAccessTier
                ?: if (availableFolderRoots.isNotEmpty()) FileAccessTier.SPECIFIC_FOLDERS else FileAccessTier.DENIED,
        )
    }
    var selectedFileRoots by remember(existing, availableFolderRoots) {
        mutableStateOf(existing?.dataScope?.fileRoots ?: availableFolderRoots.toSet())
    }
    var allowMultiFileWrite by remember(existing) {
        mutableStateOf(existing?.dataScope?.allowMultiFileWrite == true)
    }

    val parsedCustomMinutes = customMinutesText.trim().toLongOrNull()?.takeIf { it > 0L }
    val resolvedTaskBinding = activeTaskId ?: existing?.boundTaskId
    val scopeValid =
        when (capability) {
            MobileCapability.CALENDAR -> allCalendars || selectedCalendarIds.isNotEmpty()
            MobileCapability.LOCATION -> locationPrecision != LocationScopePrecision.NONE
            MobileCapability.CONTACTS -> selectedContactFields.isNotEmpty()
            MobileCapability.HEALTH ->
                (MobileOperationType.READ !in selectedOps || selectedHealthRead.isNotEmpty()) &&
                    (MobileOperationType.CREATE !in selectedOps || selectedHealthWrite.isNotEmpty())
            MobileCapability.FILES ->
                fileTier != FileAccessTier.DENIED &&
                    (fileTier != FileAccessTier.SPECIFIC_FOLDERS || selectedFileRoots.isNotEmpty())
            MobileCapability.REMINDERS,
            MobileCapability.NOTIFICATIONS,
            MobileCapability.DEVICE_EXECUTION,
            -> true
        }
    val canSave =
        when (duration) {
            MobileGrantDuration.DENY -> true
            MobileGrantDuration.TIMED_CUSTOM -> selectedOps.isNotEmpty() && scopeValid && parsedCustomMinutes != null
            MobileGrantDuration.DURING_TASK -> selectedOps.isNotEmpty() && scopeValid && !resolvedTaskBinding.isNullOrBlank()
            else -> selectedOps.isNotEmpty() && scopeValid
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配置「${capability.label}」授权") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "${subject.normalizedOrigin} · ${subject.botProfile} · 设备 ${subject.deviceId}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Text("有效期", style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (option in MobileGrantDuration.entries) {
                        val enabled = option != MobileGrantDuration.DURING_TASK || !resolvedTaskBinding.isNullOrBlank()
                        HermesFilterChip(
                            label = option.label,
                            selected = duration == option,
                            enabled = enabled,
                            onClick = { duration = option },
                        )
                    }
                }
                if (duration == MobileGrantDuration.DURING_TASK && resolvedTaskBinding.isNullOrBlank()) {
                    Text(
                        "当前没有活跃任务可绑定，请在聊天任务中启用或选择其他有效期。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (duration == MobileGrantDuration.TIMED_CUSTOM) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (minutes in customDurationPresetsMinutes) {
                            val label =
                                when {
                                    minutes >= 1_440L -> "${minutes / 1_440L} 天"
                                    minutes >= 60L -> "${minutes / 60L} 小时"
                                    else -> "$minutes 分钟"
                                }
                            HermesFilterChip(
                                label = label,
                                selected = parsedCustomMinutes == minutes,
                                onClick = { customMinutesText = minutes.toString() },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = customMinutesText,
                        onValueChange = { value -> customMinutesText = value.filter { it.isDigit() } },
                        label = { Text("自定义时长（分钟）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (duration != MobileGrantDuration.DENY) {
                    Text("确认策略", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (mode in MobileConfirmationMode.entries) {
                            HermesFilterChip(
                                label = mode.label,
                                selected = confirmationMode == mode,
                                onClick = { confirmationMode = mode },
                            )
                        }
                    }

                    Text("允许的操作类型", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (op in supportedOps) {
                            val checked = op in selectedOps
                            HermesFilterChip(
                                label = op.label,
                                selected = checked,
                                onClick = {
                                    selectedOps = if (checked) selectedOps - op else selectedOps + op
                                },
                            )
                        }
                    }

                    if (confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE &&
                        MobileOperationType.DELETE in selectedOps
                    ) {
                        ProfileSettingSwitch(
                            title = "删除操作单独要求每次确认",
                            checked = deleteAlwaysAskOverride,
                            onCheckedChange = { deleteAlwaysAskOverride = it },
                            supporting =
                                if (deleteAlwaysAskOverride) {
                                    "读/写范围内自动执行，删除仍逐次确认"
                                } else {
                                    "已明确允许在授权范围内自动删除，执行记录实时可见并可随时撤销"
                                },
                        )
                        if (!deleteAlwaysAskOverride) {
                            SettingsNoticeCard(
                                text = "自动删除已开启：Agent 可在当前授权范围内直接删除目标条目而不再弹窗；可随时点击撤权立即中止。",
                                tone = HermesBadgeTone.Warning,
                            )
                        }
                    }

                    Text("数据范围", style = MaterialTheme.typography.labelLarge)
                    when (capability) {
                        MobileCapability.CALENDAR -> {
                            ProfileSettingSwitch(
                                title = "允许访问全部可见日历",
                                checked = allCalendars,
                                onCheckedChange = { allCalendars = it },
                            )
                            if (!allCalendars && availableCalendars.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    for (cal in availableCalendars) {
                                        val id = cal.id.toString()
                                        HermesFilterChip(
                                            label = cal.name,
                                            selected = id in selectedCalendarIds,
                                            onClick = {
                                                selectedCalendarIds =
                                                    if (id in selectedCalendarIds) {
                                                        selectedCalendarIds - id
                                                    } else {
                                                        selectedCalendarIds + id
                                                    }
                                            },
                                        )
                                    }
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                for (level in CalendarDetailLevel.entries) {
                                    HermesFilterChip(
                                        label = level.label,
                                        selected = calendarDetail == level,
                                        onClick = { calendarDetail = level },
                                    )
                                }
                            }
                        }
                        MobileCapability.LOCATION -> {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                for (precision in listOf(LocationScopePrecision.APPROXIMATE, LocationScopePrecision.PRECISE)) {
                                    HermesFilterChip(
                                        label = precision.label,
                                        selected = locationPrecision == precision,
                                        onClick = { locationPrecision = precision },
                                    )
                                }
                            }
                        }
                        MobileCapability.REMINDERS -> {
                            ProfileSettingSwitch(
                                title = "允许重复提醒与节假日规则",
                                checked = allowRecurringReminders,
                                onCheckedChange = { allowRecurringReminders = it },
                            )
                            ProfileSettingSwitch(
                                title = "允许访问系统提醒",
                                checked = allowSystemReminders,
                                onCheckedChange = { allowSystemReminders = it },
                            )
                        }
                        MobileCapability.CONTACTS -> {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                for (field in UPSTREAM_CONTACT_FIELDS.sorted()) {
                                    HermesFilterChip(
                                        label = field,
                                        selected = field in selectedContactFields,
                                        onClick = {
                                            selectedContactFields =
                                                if (field in selectedContactFields) {
                                                    selectedContactFields - field
                                                } else {
                                                    selectedContactFields + field
                                                }
                                        },
                                    )
                                }
                            }
                        }
                        MobileCapability.HEALTH -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "读取指标（已选 ${selectedHealthRead.size}/${ANDROID_HEALTH_CONNECT_METRICS.size} 项）",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                TextButton(onClick = {
                                    selectedHealthRead =
                                        if (selectedHealthRead.size == ANDROID_HEALTH_CONNECT_METRICS.size) {
                                            emptySet()
                                        } else {
                                            ANDROID_HEALTH_CONNECT_METRICS
                                        }
                                }) {
                                    Text(if (selectedHealthRead.size == ANDROID_HEALTH_CONNECT_METRICS.size) "清空" else "全选")
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                for (metric in ANDROID_HEALTH_CONNECT_METRICS.sorted()) {
                                    HermesFilterChip(
                                        label = metric,
                                        selected = metric in selectedHealthRead,
                                        onClick = {
                                            selectedHealthRead =
                                                if (metric in selectedHealthRead) {
                                                    selectedHealthRead - metric
                                                } else {
                                                    selectedHealthRead + metric
                                                }
                                        },
                                    )
                                }
                            }
                            if (MobileOperationType.CREATE in selectedOps) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "写入指标（已选 ${selectedHealthWrite.size}/${UPSTREAM_HEALTH_WRITE_METRICS.size} 项）",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                    TextButton(onClick = {
                                        selectedHealthWrite =
                                            if (selectedHealthWrite.size == UPSTREAM_HEALTH_WRITE_METRICS.size) {
                                                emptySet()
                                            } else {
                                                UPSTREAM_HEALTH_WRITE_METRICS
                                            }
                                    }) {
                                        Text(if (selectedHealthWrite.size == UPSTREAM_HEALTH_WRITE_METRICS.size) "清空" else "全选")
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    for (metric in UPSTREAM_HEALTH_WRITE_METRICS.sorted()) {
                                        HermesFilterChip(
                                            label = metric,
                                            selected = metric in selectedHealthWrite,
                                            onClick = {
                                                selectedHealthWrite =
                                                    if (metric in selectedHealthWrite) {
                                                        selectedHealthWrite - metric
                                                    } else {
                                                        selectedHealthWrite + metric
                                                    }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        MobileCapability.FILES -> {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                for (tier in FileAccessTier.entries) {
                                    HermesFilterChip(
                                        label = tier.label,
                                        selected = fileTier == tier,
                                        onClick = { fileTier = tier },
                                    )
                                }
                            }
                            if (fileTier == FileAccessTier.SPECIFIC_FOLDERS && availableFolderRoots.isNotEmpty()) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    for (root in availableFolderRoots) {
                                        HermesFilterChip(
                                            label = root.substringAfterLast('/').ifBlank { root },
                                            selected = root in selectedFileRoots,
                                            onClick = {
                                                selectedFileRoots =
                                                    if (root in selectedFileRoots) {
                                                        selectedFileRoots - root
                                                    } else {
                                                        selectedFileRoots + root
                                                    }
                                            },
                                        )
                                    }
                                }
                            }
                            ProfileSettingSwitch(
                                title = "允许单次任务批量修改多个文件",
                                checked = allowMultiFileWrite,
                                onCheckedChange = { allowMultiFileWrite = it },
                            )
                        }
                        MobileCapability.NOTIFICATIONS,
                        MobileCapability.DEVICE_EXECUTION,
                        -> Unit
                    }

                    Text("后台与锁屏策略", style = MaterialTheme.typography.labelLarge)
                    ProfileSettingSwitch(
                        title = "允许在后台继续执行",
                        checked = allowBackground,
                        onCheckedChange = { allowBackground = it },
                        supporting = "切换页面或离开应用后仍按授权范围响应请求",
                    )
                    ProfileSettingSwitch(
                        title = "允许锁屏时继续执行",
                        checked = allowScreenLocked,
                        onCheckedChange = { allowScreenLocked = it },
                        supporting = "系统强制仅限前台的能力仍遵守 Android 限制",
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSave,
                onClick = {
                    val customDurationMs =
                        if (duration == MobileGrantDuration.TIMED_CUSTOM) {
                            requireNotNull(parsedCustomMinutes) * 60_000L
                        } else {
                            null
                        }
                    val expiresAt = customDurationMs?.let { nowWallMs + it }
                    val preservedOverrides =
                        existing?.operationConfirmationOverrides
                            ?.filterKeys { it != MobileOperationType.DELETE && it in selectedOps }
                            .orEmpty()
                    val overrides =
                        if (confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE &&
                            deleteAlwaysAskOverride &&
                            MobileOperationType.DELETE in selectedOps
                        ) {
                            preservedOverrides + (MobileOperationType.DELETE to MobileConfirmationMode.ALWAYS_ASK)
                        } else {
                            preservedOverrides
                        }
                    val baseScope = existing?.dataScope ?: MobileDataScope()
                    val scope =
                        baseScope.copy(
                            calendarIds = selectedCalendarIds,
                            allCalendars = allCalendars,
                            calendarDetailLevel = calendarDetail,
                            locationPrecision = locationPrecision,
                            allowRecurringReminders = allowRecurringReminders,
                            allowSystemReminders = allowSystemReminders,
                            contactFields = selectedContactFields,
                            healthReadMetrics = selectedHealthRead,
                            healthWriteMetrics = selectedHealthWrite,
                            fileAccessTier = fileTier,
                            fileRoots = selectedFileRoots,
                            allowMultiFileWrite = allowMultiFileWrite,
                        )
                    val taskBinding =
                        if (duration == MobileGrantDuration.DURING_TASK) {
                            requireNotNull(resolvedTaskBinding)
                        } else {
                            null
                        }
                    val grant =
                        MobileCapabilityGrant(
                            grantId = existing?.grantId ?: UUID.randomUUID().toString(),
                            subject = subject,
                            capability = capability,
                            allowedOperations = selectedOps,
                            dataScope = scope,
                            confirmationMode = confirmationMode,
                            operationConfirmationOverrides = overrides,
                            duration = duration,
                            allowBackground = if (duration == MobileGrantDuration.DENY) false else allowBackground,
                            allowScreenLocked = if (duration == MobileGrantDuration.DENY) false else allowScreenLocked,
                            createdAtWallMs = nowWallMs,
                            expiresAtWallMs = expiresAt,
                            customDurationMs = customDurationMs,
                            boundTaskId = taskBinding,
                            boundSessionId =
                                if (duration == MobileGrantDuration.DURING_TASK) {
                                    activeSessionId ?: existing?.boundSessionId
                                } else {
                                    null
                                },
                        )
                    onSave(grant)
                },
            ) {
                Text("保存授权")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (existing != null) {
                    TextButton(onClick = onRevoke) { Text("撤销") }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}
