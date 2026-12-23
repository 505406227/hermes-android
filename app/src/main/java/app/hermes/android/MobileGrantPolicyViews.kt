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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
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
                    add(if (scope.allReminders) "本应用全部提醒" else "${scope.reminderListIds.size} 个清单")
                    if (scope.allowRecurringReminders) add("含重复")
                }
            parts.joinToString(" · ")
        }
        MobileCapability.LOCATION -> scope.locationPrecision.label
        MobileCapability.CONTACTS ->
            if (scope.contactFields.isEmpty()) {
                "未选字段"
            } else {
                scope.contactFields.sorted().joinToString("、") { contactFieldLabelZh(it) }
            }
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
        MobileCapability.NOTIFICATIONS -> "当前版本未开放"
        MobileCapability.DEVICE_EXECUTION -> "当前版本未开放"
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

private enum class LedgerFilter(
    val label: String,
) {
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
    calendarInfos: List<MobileCalendarInfo> = emptyList(),
    connectorAvailability: SharingAvailability? = null,
    duringTaskSupported: Boolean = false,
    osPermissionSnapshotOverride: MobileGrantOsPermissionSnapshot? = null,
    onPermissionActionOverride: ((GrantPermissionItem) -> Unit)? = null,
) {
    val context = LocalContext.current
    var revision by remember(subject) { mutableIntStateOf(0) }
    var editingTarget by remember(subject) { mutableStateOf<Pair<MobileCapability, MobileCapabilityGrant?>?>(null) }
    var changeIssue by remember(subject) { mutableStateOf<String?>(null) }
    var liveCalendars by remember(subject) { mutableStateOf<List<MobileCalendarInfo>>(emptyList()) }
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

    // Wake once when the soonest TIMED_CUSTOM grant expires so the UI reflects expiry promptly.
    val soonestTimedExpiry =
        remember(activeGrants) {
            activeGrants
                .filter { it.duration == MobileGrantDuration.TIMED_CUSTOM }
                .mapNotNull { it.expiresAtWallMs }
                .minOrNull()
        }
    LaunchedEffect(soonestTimedExpiry, revision) {
        val target = soonestTimedExpiry ?: return@LaunchedEffect
        val remaining = target - nowWallMs()
        if (remaining in 1L..86_400_000L) {
            delay(remaining + 50L)
            if (nowWallMs() >= target) {
                revision++
            }
        }
    }

    val shouldProbeHealth =
        editingTarget?.first == MobileCapability.HEALTH ||
            grantsByCapability[MobileCapability.HEALTH]?.any { it.duration != MobileGrantDuration.DENY } == true
    val permissionController =
        rememberMobileGrantPermissionController(
            probeHealthConnect = shouldProbeHealth,
            snapshotOverride = osPermissionSnapshotOverride,
            onActionOverride = onPermissionActionOverride,
        )

    LaunchedEffect(
        context,
        calendarInfos,
        osPermissionSnapshotOverride,
        permissionController.snapshot.calendarReadGranted,
        permissionController.snapshot.calendarWriteGranted,
    ) {
        if (calendarInfos.isNotEmpty() || osPermissionSnapshotOverride != null) return@LaunchedEffect
        liveCalendars =
            if (permissionController.snapshot.calendarReadGranted) {
                withContext(Dispatchers.IO) {
                    runCatching { AndroidCalendarProviderBackend(context).listCalendars(includeReadOnly = true) }
                        .getOrDefault(emptyList())
                }
            } else {
                emptyList()
            }
    }

    val effectiveCalendars =
        remember(calendarInfos, liveCalendars, availableCalendars) {
            when {
                calendarInfos.isNotEmpty() -> calendarInfos
                liveCalendars.isNotEmpty() -> liveCalendars
                else ->
                    availableCalendars.map { cal ->
                        MobileCalendarInfo(
                            id = cal.id.toString(),
                            providerId = cal.id,
                            title = cal.name,
                            accountName = "",
                            accountType = "",
                            writable = true,
                        )
                    }
            }
        }

    SettingsControlSection("能力授权与自主执行 · ${subject.botProfile}") {
        Text(
            "伙伴：${subject.botProfile} · 服务器：${subject.normalizedOrigin}（仅此账号与本机生效，不与其他伙伴共用）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            "按能力分别配置操作、最小数据范围、有效期与前后台策略；系统许可均在对应能力内按需单项申请，不会启动时批量弹窗。撤权立即停止此伙伴执行且不自动补发；如需暂停接收或永久解绑并收回共享文件夹，请到下方「管理本机配对与手机共享」。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (connectorAvailability) {
            SharingAvailability.ReadOnly ->
                SettingsNoticeCard(
                    text = "当前服务端连接器为 2.0.2（只读模式）：仅支持忙闲日历与位置读取；手机文件等本机通道不受影响，仍可独立使用。",
                    tone = HermesBadgeTone.Neutral,
                )
            SharingAvailability.NotSupported,
            SharingAvailability.Incompatible,
            SharingAvailability.UnverifiedVersion,
            ->
                SettingsNoticeCard(
                    text = "当前服务端未提供兼容的连接器 V2，远端日历、提醒、联系人、健康与位置暂不可用；手机文件等本机通道不受影响，仍保留本机能力。",
                    tone = HermesBadgeTone.Warning,
                )
            else -> Unit
        }
        if (activeGrants.isNotEmpty() || activeRuns.isNotEmpty()) {
            OutlinedButton(
                onClick = {
                    coordinator.revokeSubject(subject, nowWallMs())
                    revision++
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("全部撤销并立即停止能力授权（${activeGrants.size} 项 / ${activeRuns.size} 个运行中）")
            }
            Text(
                "仅清空此 Bot 的能力授权并停止当前执行；保留本机配对，不会自动收回共享文件夹，也不影响其他 Bot。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        MobileCapability.entries.forEachIndexed { idx, capability ->
            val capGrants = grantsByCapability[capability].orEmpty()
            val primary = capGrants.firstOrNull { it.duration == MobileGrantDuration.DENY } ?: capGrants.firstOrNull()
            val capAvailability = resolveCapabilityAvailability(capability, connectorAvailability)
            val osHint =
                if (capAvailability != CapabilityAvailabilityState.NOT_OPEN_IN_BUILD) {
                    summarizeCapabilityOsReadiness(
                        capability = capability,
                        grant = primary,
                        snapshot = permissionController.snapshot,
                        availableFolderRootsCount = availableFolderRoots.size,
                    )
                } else {
                    null
                }
            val summary =
                when {
                    capAvailability == CapabilityAvailabilityState.NOT_OPEN_IN_BUILD ->
                        if (primary == null) {
                            "当前版本未开放 · 无远端协议与本机执行入口"
                        } else {
                            "当前版本未开放 · 已有旧规则（点击可撤销）"
                        }
                    primary == null ->
                        when (capAvailability) {
                            CapabilityAvailabilityState.LOCAL_ONLY_WITHOUT_V2 ->
                                "本机文件通道可用（不依赖连接器 V2）· 未授权"
                            CapabilityAvailabilityState.READ_ONLY_V202 ->
                                "连接器 2.0.2 仅支持只读 · 未授权"
                            CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE ->
                                "服务端不支持连接器 V2 · 未授权"
                            CapabilityAvailabilityState.AVAILABLE ->
                                if (capability == MobileCapability.FILES) {
                                    "本机文件通道 · 未授权 · 触发时按需询问"
                                } else {
                                    "未授权 · 触发时按需询问"
                                }
                            CapabilityAvailabilityState.NOT_OPEN_IN_BUILD -> "当前版本未开放"
                        }
                    else -> {
                        val extras =
                            buildList {
                                if (capAvailability == CapabilityAvailabilityState.LOCAL_ONLY_WITHOUT_V2) {
                                    add("本机通道（不依赖连接器 V2）")
                                } else if (capAvailability == CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE) {
                                    add("服务端不支持连接器 V2")
                                } else if (capAvailability == CapabilityAvailabilityState.READ_ONLY_V202) {
                                    add("连接器 2.0.2 仅只读")
                                }
                                if (capGrants.size > 1) add("${capGrants.size} 条生效规则")
                                add(formatGrantStatusBadge(primary, currentNow))
                                if (primary.duration != MobileGrantDuration.DENY) {
                                    add(formatOperationSummary(primary.allowedOperations))
                                    add(formatScopeSummary(capability, primary.dataScope))
                                    if (primary.allowBackground) add("允许后台")
                                    if (primary.allowBackground && primary.allowScreenLocked) add("允许锁屏")
                                    if (primary.duration == MobileGrantDuration.DURING_TASK &&
                                        capability.supportsConnectorWire()
                                    ) {
                                        add("协议不支持任务期，需调整")
                                    }
                                    if (osHint != null) add(osHint)
                                }
                            }
                        extras.joinToString(" · ")
                    }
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

    changeIssue?.let {
        Column(modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            SettingsNoticeCard(it, tone = HermesBadgeTone.Warning)
        }
    }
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
                changeIssue =
                    try {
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
            calendarInfos = effectiveCalendars,
            connectorAvailability = connectorAvailability,
            duringTaskSupported = duringTaskSupported,
            osPermissionSnapshot = permissionController.snapshot,
            onRequestPermissionAction = permissionController.dispatch,
            permissionNotice = permissionController.lastNotice,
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
            Column(
                Modifier
                    .weight(1f)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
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
                val latestOpLabel = describeMobileOperation(latest.actionName)
                if (active.isNotEmpty()) {
                    TextButton(
                        onClick = { coordinator.stopExecution(latest.entryId, nowWallMs()) },
                        modifier =
                            Modifier.semantics {
                                contentDescription = "停止 ${subject.botProfile} 的${latest.capability.label} $latestOpLabel"
                            },
                    ) {
                        Text("停止")
                    }
                }
                TextButton(
                    onClick = { coordinator.revokeSubject(subject, nowWallMs()) },
                    modifier =
                        Modifier.semantics {
                            contentDescription = "撤销 ${subject.botProfile} 的全部能力授权"
                        },
                ) {
                    Text("撤销授权")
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
                val opLabel = describeMobileOperation(entry.actionName)
                ProfileSettingsRow(
                    title = "${entry.capability.label} · $opLabel",
                    value = detail,
                    iconRes = capabilityIcon(entry.capability),
                    destructive =
                        entry.status == MobileExecutionStatus.CANCELLED_BY_REVOCATION ||
                            entry.status == MobileExecutionStatus.FAILED,
                    showChevron = false,
                    trailing = {
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (!entry.status.terminal) {
                                TextButton(
                                    onClick = { onStopEntry(entry.entryId) },
                                    modifier =
                                        Modifier.semantics {
                                            contentDescription = "停止 ${entry.capability.label} $opLabel"
                                        },
                                ) { Text("停止") }
                            }
                            if (entry.grantId != null || !entry.status.terminal) {
                                TextButton(
                                    onClick = { onRevokeEntryGrant(entry) },
                                    modifier =
                                        Modifier.semantics {
                                            contentDescription = "撤权 ${entry.capability.label} $opLabel"
                                        },
                                ) { Text("撤权") }
                            }
                        }
                    },
                )
            }
        }
    }
}

private val customDurationPresetsMinutes = listOf(15L, 60L, 480L, 1_440L, 10_080L)

@Composable
private fun GrantPolicyToggleRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    supporting: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    if (enabled) {
        ProfileSettingSwitch(
            title = title,
            checked = checked,
            onCheckedChange = onCheckedChange,
            supporting = supporting,
        )
    } else {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = supporting,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = false,
                onCheckedChange = null,
                enabled = false,
            )
        }
    }
}

private fun formatMinimalWirePreview(
    capability: MobileCapability,
    previewGrant: MobileCapabilityGrant?,
    resolvedCalendars: List<MobileCalendarInfo>,
): String {
    if (previewGrant == null) return "请补全有效范围后保存。"
    if (previewGrant.duration == MobileGrantDuration.DENY) {
        return "将拒绝 ${previewGrant.subject.botProfile} 的全部「${capability.label}」请求，并清空旧配置。"
    }
    val channelSummary =
        when (capability.channel()) {
            MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD -> "当前版本未开放"
            MobileCapabilityChannel.LOCAL_FILES_BRIDGE -> "本机文件通道（不发送连接器远端声明）"
            MobileCapabilityChannel.CONNECTOR_V2 -> {
                val calIds = resolvedCalendars.mapTo(linkedSetOf()) { it.id }
                val writableIds =
                    if (resolvedCalendars.isNotEmpty()) {
                        resolvedCalendars.filter { it.writable }.mapTo(linkedSetOf()) { it.id }
                    } else {
                        null
                    }
                val wire =
                    ConnectorWireRegistration.fromActiveGrants(
                        grants = listOf(previewGrant),
                        availableCalendarIds = calIds,
                        writableCalendarIds = writableIds,
                    )
                if (wire.grants.isEmpty()) {
                    "远端连接器声明：无（仅本地策略）"
                } else {
                    val scopeParts =
                        buildList {
                            add("远端声明：${wire.grants.sorted().joinToString("、")}")
                            if (wire.calendarAliases.isNotEmpty()) {
                                val writableCount = wire.calendarAliases.count { it.writable }
                                add("${wire.calendarAliases.size} 个日历（可写 $writableCount）")
                            }
                            if (wire.contactFields.isNotEmpty()) {
                                add("字段：${wire.contactFields.sorted().joinToString("、") { contactFieldLabelZh(it) }}")
                            }
                            if (wire.healthMetrics.isNotEmpty() || wire.healthWriteMetrics.isNotEmpty()) {
                                add("健康读 ${wire.healthMetrics.size} / 写 ${wire.healthWriteMetrics.size}")
                            }
                        }
                    scopeParts.joinToString(" · ")
                }
            }
        }
    val execPolicy =
        when {
            previewGrant.allowBackground && previewGrant.allowScreenLocked -> "后台+锁屏"
            previewGrant.allowBackground -> "后台（仅解锁）"
            else -> "仅前台解锁"
        }
    return "对象：${previewGrant.subject.botProfile} · ${previewGrant.duration.label} · " +
        "${previewGrant.confirmationMode.label} · $execPolicy\n$channelSummary"
}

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
    calendarInfos: List<MobileCalendarInfo> = emptyList(),
    connectorAvailability: SharingAvailability? = null,
    duringTaskSupported: Boolean = false,
    osPermissionSnapshot: MobileGrantOsPermissionSnapshot? = null,
    onRequestPermissionAction: ((GrantPermissionItem) -> Unit)? = null,
    permissionNotice: String? = null,
) {
    val isUnavailableInBuild = capability.channel() == MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD
    val bgPolicy = remember(capability) { backgroundPolicyFor(capability) }
    val supportedOps = remember(capability) { defaultOperationsFor(capability) }
    val resolvedCalendars =
        remember(calendarInfos, availableCalendars) {
            if (calendarInfos.isNotEmpty()) {
                calendarInfos
            } else {
                availableCalendars.map { cal ->
                    MobileCalendarInfo(
                        id = cal.id.toString(),
                        providerId = cal.id,
                        title = cal.name,
                        accountName = "",
                        accountType = "",
                        writable = true,
                    )
                }
            }
        }

    // Never inherit stale operations, data scope, confirmation mode, or background flags from a DENY rule.
    val seed = remember(existing) { existing?.takeUnless { it.duration == MobileGrantDuration.DENY } }

    var duration by remember(existing, capability) {
        mutableStateOf(existing?.duration ?: MobileGrantDuration.PERSISTENT_UNTIL_REVOKED)
    }
    var customMinutesText by remember(seed) {
        val initialMinutes =
            seed?.customDurationMs?.let { (it / 60_000L).coerceAtLeast(1L) } ?: 60L
        mutableStateOf(initialMinutes.toString())
    }
    var confirmationMode by remember(seed, capability) {
        mutableStateOf(seed?.confirmationMode ?: MobileConfirmationMode.ALWAYS_ASK)
    }
    var selectedOps by remember(seed, capability) {
        mutableStateOf(seed?.allowedOperations ?: setOf(MobileOperationType.READ))
    }
    var deleteAlwaysAskOverride by remember(seed, capability) {
        mutableStateOf(
            seed?.operationConfirmationOverrides?.get(MobileOperationType.DELETE) == MobileConfirmationMode.ALWAYS_ASK,
        )
    }
    var allowBackground by remember(seed, bgPolicy) {
        mutableStateOf(bgPolicy.supportsBackground && seed?.allowBackground == true)
    }
    var allowScreenLocked by remember(seed, bgPolicy) {
        mutableStateOf(
            bgPolicy.supportsBackground &&
                bgPolicy.supportsScreenLocked &&
                seed?.allowBackground == true &&
                seed.allowScreenLocked,
        )
    }

    // Capability-specific data scope state (initialized cleanly from seed, never from DENY)
    var allCalendars by remember(seed) { mutableStateOf(seed?.dataScope?.allCalendars == true) }
    var selectedCalendarIds by remember(seed, resolvedCalendars) {
        mutableStateOf(
            seed?.dataScope?.calendarIds?.takeIf { it.isNotEmpty() }
                ?: (resolvedCalendars.firstOrNull { it.writable } ?: resolvedCalendars.firstOrNull())
                    ?.id
                    ?.let(::setOf)
                    .orEmpty(),
        )
    }
    var calendarDetail by remember(seed) {
        mutableStateOf(seed?.dataScope?.calendarDetailLevel ?: CalendarDetailLevel.BUSY_ONLY)
    }
    var locationPrecision by remember(seed) {
        mutableStateOf(
            seed?.dataScope?.locationPrecision?.takeIf { it != LocationScopePrecision.NONE }
                ?: LocationScopePrecision.APPROXIMATE,
        )
    }
    var allowRecurringReminders by remember(seed) {
        mutableStateOf(seed?.dataScope?.allowRecurringReminders == true)
    }
    var selectedContactFields by remember(seed) {
        mutableStateOf(
            seed
                ?.dataScope
                ?.contactFields
                ?.intersect(UPSTREAM_CONTACT_FIELDS)
                ?.takeIf { it.isNotEmpty() }
                ?: setOf("phone", "email"),
        )
    }
    var selectedHealthRead by remember(seed) {
        mutableStateOf(
            seed
                ?.dataScope
                ?.healthReadMetrics
                ?.intersect(ANDROID_HEALTH_CONNECT_METRICS)
                ?.takeIf { it.isNotEmpty() }
                ?: setOf("steps", "workouts", "active_energy", "sleep", "heart_rate"),
        )
    }
    var selectedHealthWrite by remember(seed) {
        mutableStateOf(
            seed
                ?.dataScope
                ?.healthWriteMetrics
                ?.intersect(UPSTREAM_HEALTH_WRITE_METRICS)
                ?.takeIf { it.isNotEmpty() }
                ?: setOf("water", "weight"),
        )
    }
    var fileTier by remember(seed, availableFolderRoots) {
        mutableStateOf(
            seed?.dataScope?.fileAccessTier
                ?: if (availableFolderRoots.isNotEmpty()) FileAccessTier.SPECIFIC_FOLDERS else FileAccessTier.DENIED,
        )
    }
    var selectedFileRoots by remember(seed, availableFolderRoots) {
        mutableStateOf(seed?.dataScope?.fileRoots?.takeIf { it.isNotEmpty() } ?: availableFolderRoots.toSet())
    }
    var allowMultiFileWrite by remember(seed) {
        mutableStateOf(seed?.dataScope?.allowMultiFileWrite == true)
    }

    fun resetAllowDefaults() {
        customMinutesText = "60"
        confirmationMode = MobileConfirmationMode.ALWAYS_ASK
        selectedOps = setOf(MobileOperationType.READ)
        deleteAlwaysAskOverride = false
        allowBackground = false
        allowScreenLocked = false
        allCalendars = false
        selectedCalendarIds =
            (resolvedCalendars.firstOrNull { it.writable } ?: resolvedCalendars.firstOrNull())
                ?.id
                ?.let(::setOf)
                .orEmpty()
        calendarDetail = CalendarDetailLevel.BUSY_ONLY
        locationPrecision = LocationScopePrecision.APPROXIMATE
        allowRecurringReminders = false
        selectedContactFields = setOf("phone", "email")
        selectedHealthRead = setOf("steps", "workouts", "active_energy", "sleep", "heart_rate")
        selectedHealthWrite = setOf("water", "weight")
        fileTier = if (availableFolderRoots.isNotEmpty()) FileAccessTier.SPECIFIC_FOLDERS else FileAccessTier.DENIED
        selectedFileRoots = availableFolderRoots.toSet()
        allowMultiFileWrite = false
    }

    // Fallback in-dialog permission controller only when dialog is mounted standalone without Overview.
    val standalonePermissions =
        if (osPermissionSnapshot == null || onRequestPermissionAction == null) {
            rememberMobileGrantPermissionController(
                probeHealthConnect = capability == MobileCapability.HEALTH && !isUnavailableInBuild,
                snapshotOverride = osPermissionSnapshot,
                onActionOverride = onRequestPermissionAction,
            )
        } else {
            null
        }
    val activePermissionSnapshot = osPermissionSnapshot ?: standalonePermissions?.snapshot ?: MobileGrantOsPermissionSnapshot()
    val dispatchPermissionAction: (GrantPermissionItem) -> Unit =
        onRequestPermissionAction ?: standalonePermissions?.dispatch ?: {}
    val activePermissionNotice = permissionNotice ?: standalonePermissions?.lastNotice

    val parsedCustomMinutes = customMinutesText.trim().toLongOrNull()?.takeIf { it > 0L }
    val resolvedTaskBinding = activeTaskId ?: seed?.boundTaskId
    val canUseDuringTask = supportsDuringTaskDuration(capability, resolvedTaskBinding, duringTaskSupported)

    val workingScope =
        (seed?.dataScope ?: MobileDataScope()).copy(
            calendarIds = selectedCalendarIds,
            allCalendars = allCalendars,
            calendarDetailLevel = calendarDetail,
            locationPrecision = locationPrecision,
            allowRecurringReminders = allowRecurringReminders,
            allowSystemReminders = false,
            contactFields = selectedContactFields,
            healthReadMetrics = selectedHealthRead,
            healthWriteMetrics = selectedHealthWrite,
            fileAccessTier = fileTier,
            fileRoots = selectedFileRoots,
            allowMultiFileWrite = allowMultiFileWrite,
        )

    val permissionItems =
        remember(
            capability,
            duration,
            selectedOps,
            workingScope,
            allowBackground,
            activePermissionSnapshot,
            availableFolderRoots.size,
        ) {
            if (isUnavailableInBuild || duration == MobileGrantDuration.DENY) {
                emptyList()
            } else {
                evaluateCapabilityPermissionItems(
                    capability = capability,
                    selectedOperations = selectedOps,
                    dataScope = workingScope,
                    allowBackground = bgPolicy.supportsBackground && allowBackground,
                    snapshot = activePermissionSnapshot,
                    availableFolderRootsCount = availableFolderRoots.size,
                )
            }
        }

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
            MobileCapability.REMINDERS -> true
            MobileCapability.NOTIFICATIONS,
            MobileCapability.DEVICE_EXECUTION,
            -> false
        }
    val canSave =
        if (isUnavailableInBuild) {
            false
        } else {
            when (duration) {
                MobileGrantDuration.DENY -> true
                MobileGrantDuration.TIMED_CUSTOM -> selectedOps.isNotEmpty() && scopeValid && parsedCustomMinutes != null
                MobileGrantDuration.DURING_TASK -> selectedOps.isNotEmpty() && scopeValid && canUseDuringTask
                else -> selectedOps.isNotEmpty() && scopeValid
            }
        }

    val previewGrant =
        if (!canSave) {
            null
        } else {
            val preservedOverrides =
                seed
                    ?.operationConfirmationOverrides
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
            buildSanitizedEditorGrant(
                grantId = existing?.grantId ?: UUID.randomUUID().toString(),
                subject = subject,
                capability = capability,
                duration = duration,
                selectedOperations = selectedOps,
                dataScope = workingScope,
                confirmationMode = confirmationMode,
                operationConfirmationOverrides = overrides,
                allowBackground = allowBackground,
                allowScreenLocked = allowScreenLocked,
                nowWallMs = nowWallMs,
                customDurationMs = parsedCustomMinutes?.times(60_000L),
                boundTaskId = resolvedTaskBinding,
                boundSessionId = activeSessionId ?: seed?.boundSessionId,
                hostProvidesTaskLifecycle = duringTaskSupported,
            )
        }

    val capAvailability = resolveCapabilityAvailability(capability, connectorAvailability)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("配置「${capability.label}」授权") },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "伙伴：${subject.botProfile} · ${subject.normalizedOrigin}（仅此伙伴生效）",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (isUnavailableInBuild) {
                    val notice =
                        when (capability) {
                            MobileCapability.NOTIFICATIONS ->
                                "连接器 v2.0.4 未定义通知/投递能力授权协议，本机亦无对应执行消费方。推送配对请前往「管理本机配对与手机共享 → 推送配置检查」，通知开关请在 Android 系统通知设置中调整。"
                            else ->
                                "连接器 v2.0.4 未定义设备执行能力授权协议，本机亦无对应自主策略消费方。屏幕辅助与终端请使用各自独立页面管理。"
                        }
                    SettingsNoticeCard(text = notice, tone = HermesBadgeTone.Neutral)
                    if (existing != null) {
                        SettingsNoticeCard(
                            text = "检测到此项保留有旧版规则，不会产生远端能力。请点击下方「撤销」清理。",
                            tone = HermesBadgeTone.Warning,
                        )
                    }
                } else {
                    when (capAvailability) {
                        CapabilityAvailabilityState.LOCAL_ONLY_WITHOUT_V2 ->
                            SettingsNoticeCard(
                                text = "手机文件通过本机独立 WebSocket 通道与共享文件夹运行，不依赖连接器 V2，当前仍可正常配置使用。",
                                tone = HermesBadgeTone.Neutral,
                            )
                        CapabilityAvailabilityState.READ_ONLY_V202 ->
                            SettingsNoticeCard(
                                text = "当前连接器为 2.0.2（只读）：仅支持忙闲日历与位置读取，写入请求在升级服务端前不可用。",
                                tone = HermesBadgeTone.Warning,
                            )
                        CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE ->
                            SettingsNoticeCard(
                                text = "当前服务端未提供兼容的连接器 V2，此处规则仅作本地记录，服务端升级前不会收到远端请求。",
                                tone = HermesBadgeTone.Warning,
                            )
                        else -> Unit
                    }

                    Text("有效期", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (option in MobileGrantDuration.entries) {
                            val enabled = option != MobileGrantDuration.DURING_TASK || canUseDuringTask
                            HermesFilterChip(
                                label = option.label,
                                selected = duration == option,
                                enabled = enabled,
                                onClick = {
                                    if (duration == MobileGrantDuration.DENY && option != MobileGrantDuration.DENY) {
                                        resetAllowDefaults()
                                    }
                                    duration = option
                                    if (option == MobileGrantDuration.DENY) {
                                        allowBackground = false
                                        allowScreenLocked = false
                                    }
                                },
                            )
                        }
                    }
                    if (duration == MobileGrantDuration.DURING_TASK && !canUseDuringTask) {
                        SettingsNoticeCard(
                            text =
                                if (capability.supportsConnectorWire()) {
                                    "原规则选择了「任务期间」，但连接器 v2.0.4 不携带任务标识，无法命中也不会下发。请明确改选「仅本次」「自定义限时」「持续至主动撤销」或点击撤销（不会自动改为永久授权）。"
                                } else {
                                    "当前没有可绑定的活跃任务，请改选其他有效期或点击撤销。"
                                },
                            tone = HermesBadgeTone.Warning,
                        )
                    } else if (!canUseDuringTask && capability.supportsConnectorWire()) {
                        Text(
                            "「任务期间」仅在携带可靠任务标识的通道开放；连接器 v2.0.4 不携带任务标识，暂不支持此选项。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (duration == MobileGrantDuration.DENY) {
                        SettingsNoticeCard(
                            text = "保存后将拒绝此伙伴的全部「${capability.label}」请求，并清空先前勾选的操作、范围与前后台设置；日后重新允许时将从最小默认范围重新配置。",
                            tone = HermesBadgeTone.Warning,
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
                        if (capability == MobileCapability.CALENDAR &&
                            (MobileOperationType.UPDATE in selectedOps || MobileOperationType.DELETE in selectedOps) &&
                            MobileOperationType.CREATE !in selectedOps
                        ) {
                            Text(
                                "连接器 v2.0.4 远端仅开放日历读取与创建；仅勾选修改或删除不会向服务端声明 calendar.write。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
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
                                    supporting = "仅包含系统可见日历；只读日历不会声明为可写",
                                )
                                if (!allCalendars) {
                                    if (resolvedCalendars.isNotEmpty()) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            for (cal in resolvedCalendars) {
                                                val id = cal.id
                                                val chipLabel = if (cal.writable) cal.title else "${cal.title}（只读）"
                                                HermesFilterChip(
                                                    label = chipLabel,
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
                                    } else {
                                        Text(
                                            "尚未读取到设备日历列表；请先在下方按需申请日历读取权限，或开启「允许访问全部可见日历」。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                val targetedCalendars =
                                    if (allCalendars) {
                                        resolvedCalendars
                                    } else {
                                        resolvedCalendars.filter { it.id in selectedCalendarIds }
                                    }
                                if (MobileOperationType.CREATE in selectedOps &&
                                    targetedCalendars.isNotEmpty() &&
                                    targetedCalendars.none { it.writable }
                                ) {
                                    SettingsNoticeCard(
                                        text = "当前所选日历均为只读，无法创建日程；远端将仅声明日历读取能力。",
                                        tone = HermesBadgeTone.Warning,
                                    )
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
                                Text(
                                    "产品与系统说明：提醒事项保存在本应用私有存储中，不同步系统待办；定时闹钟与倒计时通过本应用通知响铃，不修改手机系统时钟，设备重启后未触发闹钟不会自动恢复。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            MobileCapability.CONTACTS -> {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    for (field in UPSTREAM_CONTACT_FIELDS.sorted()) {
                                        HermesFilterChip(
                                            label = contactFieldLabelZh(field),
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
                                Text(
                                    "系统说明：Android Health Connect 不提供 stand_minutes（站立分钟），已自动排除；读写需分别选择指标，且写入通常受系统前台限制。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (MobileOperationType.READ in selectedOps) {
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
                                                label = healthMetricLabelZh(metric),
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
                                                label = healthMetricLabelZh(metric),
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
                                Text(
                                    "本机文件走独立 WebSocket 通道（单共享文件夹、单文件 ≤ 6 MiB、单次改单文件、锁屏即停），不占用连接器 V2 配额；文件夹增删与永久收回请在「管理本机配对与手机共享 → 共享文件夹」操作。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            MobileCapability.NOTIFICATIONS,
                            MobileCapability.DEVICE_EXECUTION,
                            -> Unit
                        }

                        CapabilitySystemPermissionsSection(
                            items = permissionItems,
                            onAction = dispatchPermissionAction,
                            notice = activePermissionNotice,
                        )

                        Text("后台与锁屏策略", style = MaterialTheme.typography.labelLarge)
                        GrantPolicyToggleRow(
                            title = "允许在后台继续执行",
                            checked = bgPolicy.supportsBackground && allowBackground,
                            enabled = bgPolicy.supportsBackground,
                            supporting = bgPolicy.backgroundNote,
                            onCheckedChange = { enabled ->
                                allowBackground = enabled
                                if (!enabled) allowScreenLocked = false
                            },
                        )
                        val lockToggleEnabled =
                            bgPolicy.supportsBackground && bgPolicy.supportsScreenLocked && allowBackground
                        GrantPolicyToggleRow(
                            title = "允许锁屏时继续执行",
                            checked = lockToggleEnabled && allowScreenLocked,
                            enabled = lockToggleEnabled,
                            supporting =
                                when {
                                    !bgPolicy.supportsScreenLocked -> bgPolicy.lockScreenNote
                                    !allowBackground -> "需先开启「允许在后台继续执行」，未开启后台时不可单独允许锁屏执行。"
                                    else -> bgPolicy.lockScreenNote
                                },
                            onCheckedChange = { enabled ->
                                if (lockToggleEnabled) {
                                    allowScreenLocked = enabled
                                }
                            },
                        )
                    }

                    if (previewGrant != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text("生效范围预览", style = MaterialTheme.typography.labelSmall)
                                Text(
                                    formatMinimalWirePreview(capability, previewGrant, resolvedCalendars),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canSave && previewGrant != null,
                onClick = {
                    val saved = previewGrant ?: return@TextButton
                    onSave(saved)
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
