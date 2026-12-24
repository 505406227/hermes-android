package app.hermes.android

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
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

private fun formatCompactOperations(operations: Set<MobileOperationType>): String =
    MobileOperationType.entries
        .filter { it in operations }
        .joinToString("、") { it.label }

internal fun formatCompactGrantedSummary(
    capability: MobileCapability,
    grant: MobileCapabilityGrant,
    nowWallMs: Long,
): String {
    if (grant.duration == MobileGrantDuration.DENY) return "已禁止"
    if (capability.channel() == MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD) {
        return "旧规则 · 点此撤销"
    }
    val mode = if (grant.confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE) "自动执行" else "每次确认"
    val ops = formatCompactOperations(grant.allowedOperations)
    val durationTag =
        when (grant.duration) {
            MobileGrantDuration.ONCE -> "仅本次"
            MobileGrantDuration.DURING_TASK -> "任务期间"
            MobileGrantDuration.TIMED_CUSTOM -> {
                val remainingSec = (((grant.expiresAtWallMs ?: nowWallMs) - nowWallMs) / 1_000L).coerceAtLeast(0L)
                when {
                    remainingSec >= 86_400L -> "剩 ${remainingSec / 86_400L} 天"
                    remainingSec >= 3_600L -> "剩 ${remainingSec / 3_600L} 小时"
                    remainingSec >= 60L -> "剩 ${(remainingSec + 59L) / 60L} 分钟"
                    else -> "剩 $remainingSec 秒"
                }
            }
            else -> null
        }
    return listOfNotNull(mode, ops.takeIf(String::isNotEmpty), durationTag).joinToString(" · ")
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
                    if (scope.allowMultiFileWrite) "$base · 批量修改" else base
                }
                FileAccessTier.ALL_FILES ->
                    if (scope.allowMultiFileWrite) "所有文件 · 批量修改" else "所有文件"
            }
        MobileCapability.DEVICE_EXECUTION -> {
            val parts =
                buildList {
                    when {
                        scope.screenReadAll -> add("全部应用")
                        scope.screenAllowedApps.isNotEmpty() -> add("${scope.screenAllowedApps.size} 个应用")
                    }
                    if (scope.allowSelfAppControl) add("含本应用")
                    if (scope.allowSystemUiControl) add("含系统界面")
                }
            parts.ifEmpty { listOf("未选范围") }.joinToString(" · ")
        }
        MobileCapability.NOTIFICATIONS -> "未开放"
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
        MobileCapability.FILES -> R.drawable.ic_terminal
        MobileCapability.DEVICE_EXECUTION -> R.drawable.ic_phone_assist_page
        MobileCapability.NOTIFICATIONS -> R.drawable.ic_inbox
    }

private fun shortCapabilityHint(capability: MobileCapability): String =
    when (capability) {
        MobileCapability.CALENDAR -> "查看与新建日程"
        MobileCapability.REMINDERS -> "提醒事项与倒计时"
        MobileCapability.LOCATION -> "城市或精确位置"
        MobileCapability.CONTACTS -> "按字段查找联系人"
        MobileCapability.HEALTH -> "步数、睡眠与体征"
        MobileCapability.FILES -> "共享文件夹与命令执行"
        MobileCapability.DEVICE_EXECUTION -> "查看屏幕与操作应用"
        MobileCapability.NOTIFICATIONS -> ""
    }

private val visibleCapabilitiesOrder =
    listOf(
        MobileCapability.CALENDAR,
        MobileCapability.REMINDERS,
        MobileCapability.LOCATION,
        MobileCapability.CONTACTS,
        MobileCapability.HEALTH,
        MobileCapability.FILES,
        MobileCapability.DEVICE_EXECUTION,
    )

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
        MobileCapability.DEVICE_EXECUTION -> listOf(MobileOperationType.READ, MobileOperationType.EXECUTE)
        MobileCapability.NOTIFICATIONS -> listOf(MobileOperationType.READ, MobileOperationType.SEND)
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
 * Centralized Settings management panel for scoped autonomous authorization & live ledger.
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
    botDisplayName: String? = null,
) {
    // Anti-self-escalation guard: block automated self-app reads/clicks while grant editor is open.
    SelfAppControlGuard.ProtectScreen()

    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    var revision by remember(subject) { mutableIntStateOf(0) }
    var editingTarget by remember(subject) { mutableStateOf<Pair<MobileCapability, MobileCapabilityGrant?>?>(null) }
    var changeIssue by remember(subject) { mutableStateOf<String?>(null) }
    var liveCalendars by remember(subject) { mutableStateOf<List<MobileCalendarInfo>>(emptyList()) }
    var confirmRevokeAll by remember(subject) { mutableStateOf(false) }
    val allLedger by coordinator.ledgerFlow.collectAsState()
    val subjectLedger = remember(allLedger, subject) { allLedger.filter { it.subject.matches(subject) } }
    val activeRuns = remember(subjectLedger) { subjectLedger.filterNot { it.status.terminal } }

    LaunchedEffect(confirmRevokeAll) {
        if (confirmRevokeAll) {
            delay(4_000L)
            confirmRevokeAll = false
        }
    }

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

    val grantedCapabilities =
        remember(grantsByCapability) {
            buildList {
                visibleCapabilitiesOrder.forEach { cap ->
                    if (!grantsByCapability[cap].isNullOrEmpty()) add(cap)
                }
                // Preserve access to revoke legacy unavailable rules if any exist on disk.
                if (!grantsByCapability[MobileCapability.NOTIFICATIONS].isNullOrEmpty()) {
                    add(MobileCapability.NOTIFICATIONS)
                }
            }
        }
    val availableCapabilities =
        remember(grantsByCapability) {
            visibleCapabilitiesOrder.filter { cap -> grantsByCapability[cap].isNullOrEmpty() }
        }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val partnerLabel =
            botDisplayName?.trim()?.takeIf(String::isNotEmpty)
                ?: subject.botProfile.takeUnless { it.equals("default", ignoreCase = true) }
        if (partnerLabel != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppIcon(AppIconName.Robot, size = 18.dp, tint = scheme.primary)
                Text(
                    text = partnerLabel,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        when (connectorAvailability) {
            SharingAvailability.ReadOnly ->
                SettingsNoticeCard(
                    text = "当前服务端仅支持只读日历与位置；手机文件与屏幕操控不受影响。",
                    tone = HermesBadgeTone.Neutral,
                )
            SharingAvailability.NotSupported,
            SharingAvailability.Incompatible,
            SharingAvailability.UnverifiedVersion,
            ->
                SettingsNoticeCard(
                    text = "当前服务端未开启连接器 V2；手机文件与屏幕操控仍可独立使用。",
                    tone = HermesBadgeTone.Warning,
                )
            else -> Unit
        }

        // Card 1: 已授权（N）
        if (grantedCapabilities.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("mobile-grants-active-section"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SettingsSectionHeader("已授权（${grantedCapabilities.size}）")
                SettingsSegmentedGroup {
                    grantedCapabilities.forEachIndexed { idx, capability ->
                        val capGrants = grantsByCapability[capability].orEmpty()
                        val primary = capGrants.firstOrNull { it.duration == MobileGrantDuration.DENY } ?: capGrants.first()
                        val isDenied = primary.duration == MobileGrantDuration.DENY
                        val requiredMissingItem =
                            if (!isDenied && capability.channel() != MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD) {
                                evaluateCapabilityPermissionItems(
                                    capability = capability,
                                    selectedOperations = primary.allowedOperations,
                                    dataScope = primary.dataScope,
                                    allowBackground = primary.allowBackground,
                                    snapshot = permissionController.snapshot,
                                    availableFolderRootsCount = availableFolderRoots.size,
                                ).firstOrNull { it.requiredForSelectedConfig && it.state != RuntimePermissionState.GRANTED }
                            } else {
                                null
                            }
                        val statusBadge =
                            when {
                                isDenied -> "已禁止" to HermesBadgeTone.Danger
                                capability.channel() == MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD ->
                                    "旧规则" to HermesBadgeTone.Warning
                                requiredMissingItem != null ->
                                    (if (capability == MobileCapability.DEVICE_EXECUTION) "开启无障碍" else "去授权") to
                                        HermesBadgeTone.Warning
                                primary.confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE ->
                                    "已开启" to HermesBadgeTone.Success
                                else -> "按需确认" to HermesBadgeTone.Primary
                            }
                        val quickOsJump = requiredMissingItem?.takeIf { it.action != GrantPermissionActionKind.None }
                        ProfileSettingsRow(
                            title = capability.label,
                            value = formatCompactGrantedSummary(capability, primary, currentNow),
                            iconRes = capabilityIcon(capability),
                            index = idx,
                            count = grantedCapabilities.size,
                            destructive = isDenied,
                            trailing = {
                                if (quickOsJump != null) {
                                    Box(
                                        modifier =
                                            Modifier
                                                .heightIn(min = HandTarget)
                                                .clickable(role = Role.Button) {
                                                    permissionController.dispatch(quickOsJump)
                                                },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        HermesTonalBadge(
                                            text = statusBadge.first,
                                            tone = statusBadge.second,
                                            tabular = false,
                                        )
                                    }
                                } else {
                                    HermesTonalBadge(
                                        text = statusBadge.first,
                                        tone = statusBadge.second,
                                        tabular = false,
                                    )
                                }
                            },
                            modifier = Modifier.testTag("mobile-grant-row-${capability.wireKey}"),
                            onClick = {
                                confirmRevokeAll = false
                                editingTarget = capability to primary
                            },
                        )
                    }
                }
            }
        }

        // Card 2: 可授权能力
        if (availableCapabilities.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("mobile-grants-available-section"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SettingsSectionHeader("可授权能力")
                SettingsSegmentedGroup {
                    availableCapabilities.forEachIndexed { idx, capability ->
                        ProfileSettingsRow(
                            title = capability.label,
                            value = shortCapabilityHint(capability),
                            iconRes = capabilityIcon(capability),
                            index = idx,
                            count = availableCapabilities.size,
                            modifier = Modifier.testTag("mobile-grant-row-${capability.wireKey}"),
                            onClick = {
                                confirmRevokeAll = false
                                editingTarget = capability to null
                            },
                        )
                    }
                }
            }
        }

        if (subjectLedger.isNotEmpty()) {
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
        }

        changeIssue?.let {
            Column(modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                SettingsNoticeCard(it, tone = HermesBadgeTone.Warning)
            }
        }

        // Bottom destructive action with two-stage in-place confirmation
        if (activeGrants.isNotEmpty() || activeRuns.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                HermesButton(
                    text = if (confirmRevokeAll) "确定撤销全部？" else "撤销全部授权",
                    onClick = {
                        if (confirmRevokeAll) {
                            confirmRevokeAll = false
                            coordinator.revokeSubject(subject, nowWallMs())
                            revision++
                        } else {
                            confirmRevokeAll = true
                        }
                    },
                    style = HermesButtonStyle.Danger,
                    modifier = Modifier.fillMaxWidth().testTag("mobile-grants-revoke-all"),
                )
            }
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
                        "未能保存，请核对配对和访问权限后重试。"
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

/** Compact 1-line in-chat live execution pill with immediate Stop control. */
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
    val latest = active.firstOrNull() ?: return
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    val latestOpLabel = describeMobileOperation(latest.actionName)

    Surface(
        color = scheme.surfaceContainerHigh,
        shape = shape,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clip(shape)
                    .clickable(role = Role.Button, onClickLabel = "查看授权与记录", onClick = onOpenPolicyManager)
                    .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(7.dp).background(scheme.primary, CircleShape))
            Text(
                text = "${latest.capability.label} · ${formatLedgerStatusLabel(latest.status)}",
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier =
                    Modifier
                        .weight(1f)
                        .semantics { liveRegion = LiveRegionMode.Polite },
            )
            TextButton(
                onClick = { coordinator.stopExecution(latest.entryId, nowWallMs()) },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier =
                    Modifier
                        .heightIn(min = HandTarget)
                        .semantics {
                            contentDescription = "停止 ${subject.botProfile} 的${latest.capability.label} $latestOpLabel"
                        },
            ) {
                Text("停止", maxLines = 1)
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

    SettingsControlSection("执行记录（${entries.size}）") {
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
                "暂无匹配记录。",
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
                        if (entry.scopeSummary.isNotBlank()) append(" · ${entry.scopeSummary}")
                        if (entry.summary.isNotBlank()) append("\n${entry.summary}")
                        entry.error?.takeIf { it.isNotBlank() }?.let { append("\n$it") }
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
                if (supporting.isNotBlank()) {
                    Text(
                        text = supporting,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Switch(
                checked = false,
                onCheckedChange = null,
                enabled = false,
            )
        }
    }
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
    // Anti-self-escalation guard: protect capability grant editor from automated self-app UI clicks.
    SelfAppControlGuard.ProtectScreen()

    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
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

    // Screen & UI control scope (DEVICE_EXECUTION)
    var screenReadAll by remember(seed) {
        mutableStateOf(seed?.dataScope?.screenReadAll ?: true)
    }
    var screenAllowedApps by remember(seed) {
        mutableStateOf(seed?.dataScope?.screenAllowedApps.orEmpty())
    }
    var allowSelfAppControl by remember(seed) {
        mutableStateOf(seed?.dataScope?.allowSelfAppControl == true)
    }
    var allowSystemUiControl by remember(seed) {
        mutableStateOf(seed?.dataScope?.allowSystemUiControl == true)
    }
    var screenAllowTextInput by remember(seed) {
        mutableStateOf(seed?.dataScope?.screenAllowTextInput ?: true)
    }
    var installedApps by remember(capability) { mutableStateOf<List<PhoneAssistTarget>>(emptyList()) }
    LaunchedEffect(capability, screenReadAll, allowSelfAppControl, allowSystemUiControl) {
        if (capability == MobileCapability.DEVICE_EXECUTION && !screenReadAll) {
            installedApps =
                withContext(Dispatchers.IO) {
                    runCatching {
                        phoneAssistTargets(
                            context = context,
                            allowSelfApp = allowSelfAppControl,
                            allowSystemUi = allowSystemUiControl,
                        )
                    }.getOrDefault(emptyList())
                }
        }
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
        screenReadAll = true
        screenAllowedApps = emptySet()
        allowSelfAppControl = false
        allowSystemUiControl = false
        screenAllowTextInput = true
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
            screenReadAll = screenReadAll,
            screenControlAll = screenReadAll && MobileOperationType.EXECUTE in selectedOps,
            screenAllowedApps = if (screenReadAll) emptySet() else screenAllowedApps,
            allowSelfAppControl = allowSelfAppControl,
            allowSystemUiControl = allowSystemUiControl,
            screenAllowTextInput = screenAllowTextInput,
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
            MobileCapability.DEVICE_EXECUTION ->
                screenReadAll || screenAllowedApps.isNotEmpty() || allowSelfAppControl || allowSystemUiControl
            MobileCapability.REMINDERS -> true
            MobileCapability.NOTIFICATIONS -> false
        }
    val canSave =
        if (isUnavailableInBuild) {
            false
        } else if (capability == MobileCapability.DEVICE_EXECUTION && duration == MobileGrantDuration.ONCE) {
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
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                text = "配置「${capability.label}」授权",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (isUnavailableInBuild) {
                    SettingsNoticeCard(
                        text = "当前版本暂未开放此能力。如有旧规则，请点击下方「撤销」清理。",
                        tone = HermesBadgeTone.Warning,
                    )
                } else {
                    when (capAvailability) {
                        CapabilityAvailabilityState.READ_ONLY_V202 ->
                            SettingsNoticeCard(
                                text = "当前服务器仅支持只读连接器，写入将在升级后生效。",
                                tone = HermesBadgeTone.Warning,
                            )
                        CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE ->
                            SettingsNoticeCard(
                                text = "当前服务端未开启连接器 V2，此处规则将先保存在本机。",
                                tone = HermesBadgeTone.Warning,
                            )
                        else -> Unit
                    }

                    val selectableDurations =
                        remember(capability) {
                            if (capability == MobileCapability.DEVICE_EXECUTION) {
                                MobileGrantDuration.entries.filterNot { it == MobileGrantDuration.ONCE }
                            } else {
                                MobileGrantDuration.entries
                            }
                        }
                    Text("有效期", style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (option in selectableDurations) {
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
                    if (capability == MobileCapability.DEVICE_EXECUTION && duration == MobileGrantDuration.ONCE) {
                        SettingsNoticeCard(
                            text = "屏幕与界面操控不支持「仅本次」，请改选任务期间、限时或持续至主动撤销。",
                            tone = HermesBadgeTone.Warning,
                        )
                    }
                    if (duration == MobileGrantDuration.DURING_TASK && !canUseDuringTask) {
                        SettingsNoticeCard(
                            text = "原规则选择了「任务期间」，当前通道不支持任务绑定，请改选其他有效期（不会自动改为永久授权）。",
                            tone = HermesBadgeTone.Warning,
                        )
                    }
                    if (duration == MobileGrantDuration.DENY) {
                        SettingsNoticeCard(
                            text = "保存后将拒绝此伙伴的全部「${capability.label}」请求。",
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
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (duration != MobileGrantDuration.DENY) {
                        Text("确认方式", style = MaterialTheme.typography.labelLarge)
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

                        Text("允许的操作", style = MaterialTheme.typography.labelLarge)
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
                                title = "删除操作单独确认",
                                checked = deleteAlwaysAskOverride,
                                onCheckedChange = { deleteAlwaysAskOverride = it },
                            )
                            if (!deleteAlwaysAskOverride) {
                                SettingsNoticeCard(
                                    text = "已开启自动删除：范围内删除将直接执行，随时可撤权停止。",
                                    tone = HermesBadgeTone.Warning,
                                )
                            }
                        }

                        Text("作用范围", style = MaterialTheme.typography.labelLarge)
                        when (capability) {
                            MobileCapability.CALENDAR -> {
                                ProfileSettingSwitch(
                                    title = "允许访问全部可见日历",
                                    checked = allCalendars,
                                    onCheckedChange = { allCalendars = it },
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
                                            "请先在下方授予日历读取权限，或开启「全部可见日历」。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = scheme.onSurfaceVariant,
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
                                        text = "当前所选日历均为只读，无法创建日程。",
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
                                    title = "允许重复提醒",
                                    checked = allowRecurringReminders,
                                    onCheckedChange = { allowRecurringReminders = it },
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
                                if (MobileOperationType.READ in selectedOps) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            "读取指标（${selectedHealthRead.size}/${ANDROID_HEALTH_CONNECT_METRICS.size}）",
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
                                            "写入指标（${selectedHealthWrite.size}/${UPSTREAM_HEALTH_WRITE_METRICS.size}）",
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
                                    title = "允许单次任务批量修改文件",
                                    checked = allowMultiFileWrite,
                                    onCheckedChange = { allowMultiFileWrite = it },
                                )
                            }
                            MobileCapability.DEVICE_EXECUTION -> {
                                SettingsChoiceLine(
                                    items = listOf(true, false),
                                    current = screenReadAll,
                                    title = { if (it) "全部应用" else "指定应用" },
                                ) { screenReadAll = it }
                                if (!screenReadAll) {
                                    if (installedApps.isNotEmpty()) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            for (app in installedApps.take(24)) {
                                                val chosen = app.pkg in screenAllowedApps
                                                HermesFilterChip(
                                                    label = app.label,
                                                    selected = chosen,
                                                    onClick = {
                                                        screenAllowedApps =
                                                            if (chosen) {
                                                                screenAllowedApps - app.pkg
                                                            } else {
                                                                screenAllowedApps + app.pkg
                                                            }
                                                    },
                                                )
                                            }
                                        }
                                    } else {
                                        Text(
                                            "未发现可选应用，请切换为「全部应用」或开启下方本应用/系统范围。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = scheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Column(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(scheme.surfaceContainer)
                                            .padding(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    ProfileSettingSwitch(
                                        title = "允许操控本应用自身界面",
                                        checked = allowSelfAppControl,
                                        onCheckedChange = { allowSelfAppControl = it },
                                        supporting = "授权管理页始终受保护，不可自动修改权限",
                                    )
                                    HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.4f))
                                    ProfileSettingSwitch(
                                        title = "允许查看与操作桌面及系统设置",
                                        checked = allowSystemUiControl,
                                        onCheckedChange = { allowSystemUiControl = it },
                                        supporting = "系统权限弹窗与安装器始终受保护",
                                    )
                                    if (MobileOperationType.EXECUTE in selectedOps) {
                                        HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.4f))
                                        ProfileSettingSwitch(
                                            title = "允许输入文字",
                                            checked = screenAllowTextInput,
                                            onCheckedChange = { screenAllowTextInput = it },
                                        )
                                    }
                                }
                            }
                            MobileCapability.NOTIFICATIONS -> Unit
                        }

                        CapabilitySystemPermissionsSection(
                            items = permissionItems,
                            onAction = dispatchPermissionAction,
                            notice = activePermissionNotice,
                        )

                        if (bgPolicy.supportsBackground) {
                            Text("后台与锁屏", style = MaterialTheme.typography.labelLarge)
                            GrantPolicyToggleRow(
                                title = "允许在后台继续执行",
                                checked = allowBackground,
                                enabled = true,
                                supporting = "",
                                onCheckedChange = { enabled ->
                                    allowBackground = enabled
                                    if (!enabled) allowScreenLocked = false
                                },
                            )
                            val lockToggleEnabled = bgPolicy.supportsScreenLocked && allowBackground
                            GrantPolicyToggleRow(
                                title = "允许锁屏时继续执行",
                                checked = lockToggleEnabled && allowScreenLocked,
                                enabled = lockToggleEnabled,
                                supporting =
                                    when {
                                        !bgPolicy.supportsScreenLocked -> bgPolicy.lockScreenNote
                                        !allowBackground -> "需先开启「允许在后台继续执行」"
                                        else -> ""
                                    },
                                onCheckedChange = { enabled ->
                                    if (lockToggleEnabled) {
                                        allowScreenLocked = enabled
                                    }
                                },
                            )
                        } else if (capability == MobileCapability.LOCATION && bgPolicy.backgroundNote.isNotBlank()) {
                            Text(
                                text = bgPolicy.backgroundNote,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (existing != null) {
                    HermesButton(
                        text = "撤销",
                        onClick = onRevoke,
                        style = HermesButtonStyle.Danger,
                        modifier = Modifier.weight(1f),
                    )
                }
                HermesButton(
                    text = "取消",
                    onClick = onDismiss,
                    style = HermesButtonStyle.Tonal,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = "保存授权",
                    onClick = {
                        val saved = previewGrant ?: return@HermesButton
                        onSave(saved)
                    },
                    style = HermesButtonStyle.Primary,
                    enabled = canSave && previewGrant != null,
                    modifier = Modifier.weight(1.2f),
                )
            }
        },
    )
}
