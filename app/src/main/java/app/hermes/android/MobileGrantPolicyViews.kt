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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import java.util.Locale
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

internal fun operationLabelFor(
    capability: MobileCapability,
    op: MobileOperationType,
): String =
    if (capability == MobileCapability.REMINDERS && op == MobileOperationType.DELETE) {
        "取消应用闹钟或倒计时"
    } else {
        op.label
    }

internal fun defaultInitialCalendarSelection(calendars: List<MobileCalendarInfo>): Set<String> {
    if (calendars.isEmpty()) return emptySet()
    val hasDuplicateName =
        calendars
            .groupingBy {
                it.title
                    .ifBlank { "未命名日历" }
                    .trim()
                    .lowercase()
            }.eachCount()
            .any { it.value > 1 }
    if (hasDuplicateName) return emptySet()
    val preferred =
        reliableSinglePrimaryCalendar(calendars.filter { it.writable })
            ?: calendars.firstOrNull { it.writable }
            ?: calendars.firstOrNull()
    return preferred?.id?.let(::setOf).orEmpty()
}

private fun formatCompactOperations(
    capability: MobileCapability,
    operations: Set<MobileOperationType>,
): String =
    MobileOperationType.entries
        .filter { it in operations }
        .joinToString("、") { operationLabelFor(capability, it) }

internal fun formatCompactGrantedSummary(
    capability: MobileCapability,
    grant: MobileCapabilityGrant,
    nowWallMs: Long,
    localCalendarHandlerEnabled: Boolean = false,
): String {
    if (grant.duration == MobileGrantDuration.DENY) return "已禁止"
    if (capability.channel() == MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD ||
        grant.hasLegacyUnsupportedOperationsOnly(localCalendarHandlerEnabled)
    ) {
        return "旧规则 · 点此撤销"
    }
    val mode = if (grant.confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE) "自动执行" else "每次确认"
    val ops = formatCompactOperations(capability, grant.effectiveSupportedOperations(localCalendarHandlerEnabled))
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
                FileAccessTier.SPECIFIC_FOLDERS -> "指定文件夹（${scope.fileRoots.size} 个）"
                FileAccessTier.ALL_FILES -> "所有文件"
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

private fun shortCapabilityHint(
    capability: MobileCapability,
    localCalendarHandlerEnabled: Boolean = false,
): String =
    when (capability) {
        MobileCapability.CALENDAR -> if (localCalendarHandlerEnabled) "查看、新建、修改与删除日程" else "查看与新建日程"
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
    )

private fun defaultOperationsFor(
    capability: MobileCapability,
    localCalendarHandlerEnabled: Boolean = false,
): List<MobileOperationType> = supportedOperationsFor(capability, localCalendarHandlerEnabled)

private fun revokeFailureMessage(error: Throwable): String =
    when (error) {
        is UnreadableMobileGrantStoreException ->
            "手机授权记录已损坏，未能持久化撤销；本机进行中的请求已尝试停止，请前往「手机共享」页手动重置并重新配对。"
        else ->
            error.message?.takeIf(String::isNotBlank)?.let { "撤销未完成：$it" }
                ?: "撤销未完成，请检查存储状态后重试。"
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
    localCalendarHandlerEnabled: Boolean = false,
) {
    // Anti-self-escalation guard: block automated self-app reads/clicks while grant editor is open.
    SelfAppControlGuard.ProtectScreen()

    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    var revision by remember(subject) { mutableIntStateOf(0) }
    var editingTarget by remember(subject) { mutableStateOf<Pair<MobileCapability, MobileCapabilityGrant?>?>(null) }
    var pickedFolderRoots by remember(subject) { mutableStateOf<List<String>>(emptyList()) }
    var changeIssue by remember(subject) { mutableStateOf<String?>(null) }
    var liveCalendars by remember(subject) { mutableStateOf<List<MobileCalendarInfo>>(emptyList()) }
    var confirmRevokeAll by remember(subject) { mutableStateOf(false) }
    val allLedger by coordinator.ledgerFlow.collectAsState()
    val subjectLedger = remember(allLedger, subject) { allLedger.filter { it.subject.matches(subject) } }
    val activeRuns = remember(subjectLedger) { subjectLedger.filterNot { it.status.terminal } }
    val effectiveFolderRoots =
        remember(availableFolderRoots, pickedFolderRoots) {
            (availableFolderRoots + pickedFolderRoots).distinct()
        }
    val allScreenSubjects =
        remember(context, subject) {
            val activeAccount = DashboardSessions.get(context).account
            buildList {
                add(subject)
                if (activeAccount != null && activeAccount.storage.identity == subject.accountIdentity) {
                    addAll(
                        resolveAllScreenControlGrantSubjects(
                            context = context,
                            api = activeAccount.api,
                            dashboardAccount = activeAccount,
                            profile = subject.botProfile,
                        ),
                    )
                }
            }.distinctBy { it.storageKey() }
        }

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
    val storeUnreadable = remember(subject, revision) { store.isUnreadable(subject) }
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
            editor = editingTarget,
            snapshotOverride = osPermissionSnapshotOverride,
            onActionOverride = onPermissionActionOverride,
            folderOwner = subject.accountIdentity,
            folderProfile = subject.botProfile,
            folderSiteKey = subject.normalizedOrigin,
            persistOnPick = false,
            onFolderPicked = { pickedUri ->
                pickedFolderRoots = (pickedFolderRoots + pickedUri).distinct()
            },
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

    fun clearAndReleaseStagedFolderRoots(
        now: Long,
        savedGrant: MobileCapabilityGrant? = null,
    ) {
        val staged = pickedFolderRoots
        if (staged.isNotEmpty()) {
            val toRelease =
                stagedFolderRootsToReleaseAfterSave(
                    stagedRoots = staged,
                    savedGrant = savedGrant,
                    store = store,
                    subject = subject,
                    nowWallMs = now,
                    saveAndSyncSucceeded = true,
                )
            val folders = PhoneFolders(context)
            toRelease.forEach { uriStr ->
                runCatching { folders.releaseUnused(android.net.Uri.parse(uriStr)) }
            }
            pickedFolderRoots = emptyList()
        }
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

        if (storeUnreadable) {
            SettingsNoticeCard(
                text = "当前 Bot 的手机授权记录已损坏，所有授权已自动停用。请前往「手机共享」页手动重置并重新配对（权限将从空开始）。",
                tone = HermesBadgeTone.Warning,
            )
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
                    text = "当前服务端未开启手机同步服务；手机文件与屏幕操控仍可独立使用。",
                    tone = HermesBadgeTone.Warning,
                )
            else -> Unit
        }

        // Unified zero-extra-window inline switch for screen & UI control (synced across V2 + local subject).
        if (!storeUnreadable) {
            SettingsSegmentedGroup {
                InlinePhoneControlSwitchRow(
                    profile = subject.botProfile,
                    profileLabel = botDisplayName,
                    store = store,
                    coordinator = coordinator,
                    primarySubjectOverride = subject,
                    allSubjectsOverride = allScreenSubjects,
                    index = 0,
                    count = 1,
                    leadingIcon = app.hermes.android.designsystem.HermesIcon.Pointer,
                    onPolicyChanged = {
                        revision++
                        onPolicyChanged()
                    },
                )
            }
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
                            if (!isDenied &&
                                capability.channel() != MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD &&
                                !primary.hasLegacyUnsupportedOperationsOnly(localCalendarHandlerEnabled)
                            ) {
                                val nonWritableFolderLabels =
                                    if (capability == MobileCapability.FILES && primary.dataScope.fileRoots.isNotEmpty()) {
                                        val writableUris =
                                            runCatching {
                                                context.contentResolver.persistedUriPermissions
                                                    .filter { it.isReadPermission && it.isWritePermission }
                                                    .mapTo(mutableSetOf()) { it.uri.toString() }
                                            }.getOrNull()
                                        missingWritableFolderLabels(primary.dataScope.fileRoots, writableUris)
                                    } else {
                                        emptyList()
                                    }
                                val selectedWritable = nonWritableFolderLabels.isEmpty()
                                evaluateCapabilityPermissionItems(
                                    capability = capability,
                                    selectedOperations = primary.effectiveSupportedOperations(localCalendarHandlerEnabled),
                                    dataScope = primary.dataScope,
                                    allowBackground = primary.allowBackground,
                                    snapshot = permissionController.snapshot,
                                    locale = LocalHermesLocale.current,
                                    availableFolderRootsCount = effectiveFolderRoots.size,
                                    selectedFolderWritable = selectedWritable,
                                    nonWritableFolderLabels = nonWritableFolderLabels,
                                ).firstOrNull { it.requiredForSelectedConfig && it.state != RuntimePermissionState.GRANTED }
                            } else {
                                null
                            }
                        val statusBadge =
                            when {
                                isDenied -> "已禁止" to HermesBadgeTone.Danger
                                capability.channel() == MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD ||
                                    primary.hasLegacyUnsupportedOperationsOnly(localCalendarHandlerEnabled) ->
                                    "旧规则" to HermesBadgeTone.Warning
                                requiredMissingItem != null &&
                                    capability == MobileCapability.HEALTH &&
                                    (
                                        requiredMissingItem.state == RuntimePermissionState.UNAVAILABLE ||
                                            requiredMissingItem.action == GrantPermissionActionKind.None ||
                                            requiredMissingItem.action == GrantPermissionActionKind.RefreshHealth
                                    ) ->
                                    requiredMissingItem.statusLabel to HermesBadgeTone.Warning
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
                            value = formatCompactGrantedSummary(capability, primary, currentNow, localCalendarHandlerEnabled),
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
                        if (editingTarget == null && quickOsJump != null) {
                            permissionController.lastNotice?.messageFor(listOf(quickOsJump))?.let { message ->
                                SettingsNoticeCard(message, tone = HermesBadgeTone.Warning)
                            }
                        }
                    }
                }
            }
        }

        // Card 2: 可授权能力
        if (!storeUnreadable && availableCapabilities.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("mobile-grants-available-section"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SettingsSectionHeader("可授权能力")
                SettingsSegmentedGroup {
                    availableCapabilities.forEachIndexed { idx, capability ->
                        ProfileSettingsRow(
                            title = capability.label,
                            value = shortCapabilityHint(capability, localCalendarHandlerEnabled),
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
                    val now = nowWallMs()
                    val revokeError =
                        runCatching {
                            if (entry.grantId != null) {
                                coordinator.revokeGrant(subject, entry.grantId, now)
                            } else {
                                coordinator.revokeCapability(subject, entry.capability, now)
                            }
                        }.exceptionOrNull()
                    if (revokeError != null) {
                        changeIssue = revokeFailureMessage(revokeError)
                        revision++
                        return@MobileExecutionLedgerSection
                    }
                    if (entry.capability == MobileCapability.FILES) {
                        val remaining = selectEffectiveFilesGrantForSync(store, subject, now)
                        val syncRes = syncPhoneFolderWithFilesGrant(context, subject, remaining)
                        if (syncRes.isFailure) {
                            changeIssue = syncRes.exceptionOrNull()?.message ?: "共享文件夹状态同步失败，请重新核对。"
                        }
                        clearAndReleaseStagedFolderRoots(now, remaining)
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
                            val now = nowWallMs()
                            val revokeError =
                                runCatching {
                                    coordinator.revokeSubject(subject, now)
                                    if (localCalendarHandlerEnabled) {
                                        revokeLocalCalendarFallbackGrants(store, coordinator, subject, now)
                                    }
                                }.exceptionOrNull()
                            if (revokeError != null) {
                                changeIssue = revokeFailureMessage(revokeError)
                                revision++
                                return@HermesButton
                            }
                            val syncRes = syncPhoneFolderWithFilesGrant(context, subject, null)
                            if (syncRes.isFailure) {
                                changeIssue = syncRes.exceptionOrNull()?.message ?: "共享文件夹状态同步失败，请重新核对。"
                            }
                            clearAndReleaseStagedFolderRoots(now, savedGrant = null)
                            revision++
                            onPolicyChanged()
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
        if (capability == MobileCapability.DEVICE_EXECUTION) {
            editingTarget = null
            return@let
        }
        var commitState by remember(subject, capability, targetGrant) {
            mutableStateOf(GrantEditorCommitState(expectedGeneration = store.subjectGenerationFor(subject)))
        }
        MobileGrantEditorDialog(
            subject = subject,
            capability = capability,
            existing = targetGrant,
            availableCalendars = availableCalendars,
            availableFolderRoots = effectiveFolderRoots,
            activeTaskId = activeTaskId,
            activeSessionId = activeSessionId,
            nowWallMs = nowWallMs(),
            localCalendarHandlerEnabled = localCalendarHandlerEnabled,
            onDismiss = {
                val now = nowWallMs()
                val rollbackResult = runCatching { rollbackUnmodifiedFirstTimeGrant(store, coordinator, subject, commitState, now) }
                val rolledBack = rollbackResult.getOrDefault(false)
                if (rollbackResult.isFailure) {
                    changeIssue = "未能自动撤回刚才保存的授权规则，请前往能力列表核对或撤销。"
                } else if (commitState.committedGrantId != null && !rolledBack) {
                    changeIssue = commitState.lastError ?: "授权规则已保存，但文件夹同步失败，请前往能力列表核对或重试。"
                } else if (rolledBack) {
                    val preIds = commitState.preExistingMultiIds
                    if (capability == MobileCapability.FILES && preIds != null) {
                        val multi = MultiFolderStorageManager(AndroidStorageGrantBackend(context))
                        val folders = PhoneFolders(context)
                        cleanupNewlyAddedMultiEntriesOnRollback(
                            multi = multi,
                            store = store,
                            owner = subject.accountIdentity,
                            profile = subject.botProfile,
                            serverOrigin = subject.normalizedOrigin,
                            preExistingIds = preIds,
                            nowWallMs = now,
                            releaseUnusedUri = { uriStr ->
                                runCatching { folders.releaseUnused(android.net.Uri.parse(uriStr)) }
                            },
                        )
                    }
                    changeIssue = null
                    revision++
                    onPolicyChanged()
                }
                clearAndReleaseStagedFolderRoots(now, savedGrant = null)
                commitState = GrantEditorCommitState()
                editingTarget = null
            },
            onSave = { updated ->
                val staged = pickedFolderRoots
                val now = nowWallMs()
                val outcome =
                    commitGrantSaveWithSync(
                        store = store,
                        coordinator = coordinator,
                        subject = subject,
                        capability = capability,
                        updated = updated,
                        priorState = commitState,
                        hadExistingGrant = targetGrant != null,
                        nowWallMs = now,
                        snapshotMultiIds = {
                            MultiFolderStorageManager(AndroidStorageGrantBackend(context))
                                .listFolders(subject.accountIdentity, subject.botProfile)
                                .filter { rawSiteMatchesOrigin(it.siteKey, subject.normalizedOrigin) }
                                .mapTo(mutableSetOf()) { it.id }
                        },
                        syncFolder = { effective ->
                            syncPhoneFolderWithFilesGrant(
                                context = context,
                                subject = subject,
                                grant = effective,
                                regrantedWritableRoots = staged.toSet(),
                            )
                        },
                    )
                commitState = outcome.state
                if (!outcome.succeeded) {
                    changeIssue = outcome.state.lastError
                    if (outcome.grantSaved) {
                        revision++
                        onPolicyChanged()
                    }
                } else {
                    clearAndReleaseStagedFolderRoots(now, outcome.state.committedGrantSnapshot ?: updated)
                    changeIssue = null
                    commitState = GrantEditorCommitState()
                    editingTarget = null
                    revision++
                    onPolicyChanged()
                }
            },
            onRevoke = {
                val now = nowWallMs()
                val revokeId = commitState.committedGrantId ?: targetGrant?.grantId
                val revokeError =
                    runCatching {
                        if (revokeId != null) {
                            coordinator.revokeGrant(subject, revokeId, now)
                        } else {
                            coordinator.revokeCapability(subject, capability, now)
                        }
                        if (localCalendarHandlerEnabled && capability == MobileCapability.CALENDAR) {
                            revokeLocalCalendarFallbackGrants(store, coordinator, subject, now)
                        }
                    }.exceptionOrNull()
                if (revokeError != null) {
                    val message = revokeFailureMessage(revokeError)
                    commitState = commitState.copy(lastError = message)
                    changeIssue = message
                    revision++
                    return@MobileGrantEditorDialog
                }
                if (capability == MobileCapability.FILES) {
                    val remaining = selectEffectiveFilesGrantForSync(store, subject, now)
                    val syncRes = syncPhoneFolderWithFilesGrant(context, subject, remaining)
                    if (syncRes.isFailure) {
                        changeIssue = syncRes.exceptionOrNull()?.message ?: "共享文件夹状态同步失败，请重新核对。"
                    }
                    clearAndReleaseStagedFolderRoots(now, remaining)
                }
                commitState = GrantEditorCommitState()
                editingTarget = null
                revision++
                onPolicyChanged()
            },
            calendarInfos = effectiveCalendars,
            connectorAvailability = connectorAvailability,
            duringTaskSupported = duringTaskSupported,
            osPermissionSnapshot = permissionController.snapshot,
            onRequestPermissionAction = permissionController.dispatch,
            permissionNotice = permissionController.lastNotice,
            onFolderPicked = { pickedUri ->
                pickedFolderRoots = (pickedFolderRoots + pickedUri).distinct()
            },
            saveError = commitState.lastError,
        )
    }
}

/**
 * Calendar-only grant section for unpaired on-device users (`api.phone != null`).
 *
 * Strictly scoped to the deterministic local-calendar subject so existing unpaired
 * `InlinePhoneControlSwitchRow`, file access, and `MobileSharingPanel` UX remain untouched and
 * no other capabilities are exposed before pairing (#1297).
 */
@Composable
internal fun LocalCalendarOnlyGrantsSection(
    subject: MobileGrantSubject,
    store: MobileGrantStore,
    coordinator: MobileExecutionCoordinator,
    availableCalendars: List<DeviceCalendar> = emptyList(),
    activeTaskId: String? = null,
    activeSessionId: String? = null,
    nowWallMs: () -> Long = System::currentTimeMillis,
    onPolicyChanged: () -> Unit = {},
) {
    SelfAppControlGuard.ProtectScreen()

    val context = LocalContext.current
    var revision by remember(subject) { mutableIntStateOf(0) }
    var editing by remember(subject) { mutableStateOf(false) }
    var editingGrant by remember(subject) { mutableStateOf<MobileCapabilityGrant?>(null) }
    var saveError by remember(subject) { mutableStateOf<String?>(null) }
    var liveCalendars by remember(subject) { mutableStateOf<List<MobileCalendarInfo>>(emptyList()) }

    DisposableEffect(store, subject) {
        val sub =
            store.addListener { changed ->
                if (changed == null || changed.matches(subject)) {
                    revision++
                }
            }
        onDispose { sub.close() }
    }

    val currentNow = nowWallMs()
    val storeUnreadable = remember(subject, revision) { store.isUnreadable(subject) }
    val calendarGrants =
        remember(subject, revision, currentNow) {
            store
                .activeGrantsFor(subject, currentNow)
                .filter { it.capability == MobileCapability.CALENDAR }
                .sortedByDescending { it.duration == MobileGrantDuration.DENY }
        }
    val permissionController =
        rememberMobileGrantPermissionController(
            probeHealthConnect = false,
            editor = if (editing) MobileCapability.CALENDAR to editingGrant else null,
            folderOwner = subject.accountIdentity,
            folderProfile = subject.botProfile,
            folderSiteKey = subject.normalizedOrigin,
            persistOnPick = false,
        )

    LaunchedEffect(context, permissionController.snapshot.calendarReadGranted) {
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
        remember(liveCalendars, availableCalendars) {
            if (liveCalendars.isNotEmpty()) {
                liveCalendars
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

    fun statusBadgeFor(grant: MobileCapabilityGrant): Pair<String, HermesBadgeTone> =
        when {
            grant.duration == MobileGrantDuration.DENY -> "已禁止" to HermesBadgeTone.Danger
            grant.hasLegacyUnsupportedOperationsOnly(localCalendarHandlerEnabled = true) ->
                "旧规则" to HermesBadgeTone.Warning
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.CALENDAR,
                selectedOperations = grant.effectiveSupportedOperations(localCalendarHandlerEnabled = true),
                dataScope = grant.dataScope,
                allowBackground = grant.allowBackground,
                snapshot = permissionController.snapshot,
            ).any { it.requiredForSelectedConfig && it.state != RuntimePermissionState.GRANTED } ->
                "去授权" to HermesBadgeTone.Warning
            grant.confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE -> "已开启" to HermesBadgeTone.Success
            else -> "按需确认" to HermesBadgeTone.Primary
        }

    Column(
        modifier = Modifier.fillMaxWidth().testTag("local-calendar-only-grants-section"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SettingsSectionHeader(
            if (calendarGrants.size > 1) "本机日历授权（${calendarGrants.size}）" else "本机日历授权",
        )
        if (storeUnreadable) {
            SettingsNoticeCard(
                text = "本机日历授权记录已损坏，当前已停用修改。请前往「手机共享」页手动重置后再重新授权。",
                tone = HermesBadgeTone.Warning,
            )
        }
        SettingsSegmentedGroup {
            if (calendarGrants.isEmpty()) {
                ProfileSettingsRow(
                    title = MobileCapability.CALENDAR.label,
                    value = shortCapabilityHint(MobileCapability.CALENDAR, localCalendarHandlerEnabled = true),
                    iconRes = capabilityIcon(MobileCapability.CALENDAR),
                    index = 0,
                    count = 1,
                    modifier = Modifier.testTag("local-calendar-only-grant-row"),
                    onClick = {
                        if (!storeUnreadable) {
                            saveError = null
                            editingGrant = null
                            editing = true
                        }
                    },
                )
            } else {
                calendarGrants.forEachIndexed { idx, grant ->
                    val (label, tone) = statusBadgeFor(grant)
                    ProfileSettingsRow(
                        title = MobileCapability.CALENDAR.label,
                        value =
                            formatCompactGrantedSummary(
                                MobileCapability.CALENDAR,
                                grant,
                                currentNow,
                                localCalendarHandlerEnabled = true,
                            ),
                        iconRes = capabilityIcon(MobileCapability.CALENDAR),
                        index = idx,
                        count = calendarGrants.size,
                        destructive = grant.duration == MobileGrantDuration.DENY,
                        trailing = {
                            HermesTonalBadge(
                                text = label,
                                tone = tone,
                                tabular = false,
                            )
                        },
                        modifier =
                            Modifier.testTag(
                                if (idx == 0) {
                                    "local-calendar-only-grant-row"
                                } else {
                                    "local-calendar-only-grant-row-${grant.grantId}"
                                },
                            ),
                        onClick = {
                            if (!storeUnreadable) {
                                saveError = null
                                editingGrant = grant
                                editing = true
                            }
                        },
                    )
                }
            }
        }
        if (calendarGrants.size > 1 && !storeUnreadable) {
            HermesButton(
                text = "撤销全部日历授权",
                style = HermesButtonStyle.Text,
                onClick = {
                    val now = nowWallMs()
                    val revokeErr =
                        runCatching {
                            coordinator.revokeCapability(subject, MobileCapability.CALENDAR, now)
                        }.exceptionOrNull()
                    if (revokeErr != null) {
                        saveError = revokeFailureMessage(revokeErr)
                    } else {
                        saveError = null
                        editingGrant = null
                        editing = false
                        revision++
                        onPolicyChanged()
                    }
                },
            )
        }
        saveError?.let { msg ->
            SettingsNoticeCard(msg, tone = HermesBadgeTone.Warning)
        }
    }

    if (editing) {
        MobileGrantEditorDialog(
            subject = subject,
            capability = MobileCapability.CALENDAR,
            existing = editingGrant,
            availableCalendars = availableCalendars,
            calendarInfos = effectiveCalendars,
            activeTaskId = activeTaskId,
            activeSessionId = activeSessionId,
            nowWallMs = nowWallMs(),
            localCalendarHandlerEnabled = true,
            osPermissionSnapshot = permissionController.snapshot,
            onRequestPermissionAction = permissionController.dispatch,
            permissionNotice = permissionController.lastNotice,
            saveError = saveError,
            onDismiss = {
                saveError = null
                editingGrant = null
                editing = false
            },
            onSave = { updated ->
                val now = nowWallMs()
                val res =
                    runCatching {
                        coordinator.updateGrant(updated, now)
                    }
                val err = res.exceptionOrNull()
                if (err != null) {
                    saveError = err.message?.takeIf(String::isNotBlank) ?: "保存日历授权失败，请重试。"
                } else {
                    saveError = null
                    editingGrant = null
                    editing = false
                    revision++
                    onPolicyChanged()
                }
            },
            onRevoke = {
                val now = nowWallMs()
                val revokeId = editingGrant?.grantId
                val revokeErr =
                    runCatching {
                        if (revokeId != null) {
                            coordinator.revokeGrant(subject, revokeId, now)
                        } else {
                            coordinator.revokeCapability(subject, MobileCapability.CALENDAR, now)
                        }
                    }.exceptionOrNull()
                if (revokeErr != null) {
                    saveError = revokeFailureMessage(revokeErr)
                } else {
                    saveError = null
                    editingGrant = null
                    editing = false
                    revision++
                    onPolicyChanged()
                }
            },
        )
    }
}

internal fun mobileCapabilityLabelKey(capability: MobileCapability): AppStringKey =
    when (capability) {
        MobileCapability.CALENDAR -> AppStringKey.MOBILE_CAPABILITY_CALENDAR
        MobileCapability.REMINDERS -> AppStringKey.MOBILE_CAPABILITY_REMINDERS
        MobileCapability.LOCATION -> AppStringKey.MOBILE_CAPABILITY_LOCATION
        MobileCapability.CONTACTS -> AppStringKey.MOBILE_CAPABILITY_CONTACTS
        MobileCapability.HEALTH -> AppStringKey.MOBILE_CAPABILITY_HEALTH
        MobileCapability.FILES -> AppStringKey.MOBILE_CAPABILITY_FILES
        MobileCapability.NOTIFICATIONS -> AppStringKey.MOBILE_CAPABILITY_NOTIFICATIONS
        MobileCapability.DEVICE_EXECUTION -> AppStringKey.MOBILE_CAPABILITY_DEVICE_EXECUTION
    }

internal fun localizedCapabilityLabel(
    capability: MobileCapability,
    locale: HermesLocale,
): String = AppStrings.resolve(locale, mobileCapabilityLabelKey(capability))

internal fun mobileExecutionStatusLabelKey(status: MobileExecutionStatus): AppStringKey =
    when (status) {
        MobileExecutionStatus.QUEUED -> AppStringKey.MOBILE_STATUS_QUEUED
        MobileExecutionStatus.AWAITING_CONFIRMATION -> AppStringKey.MOBILE_STATUS_AWAITING_CONFIRMATION
        MobileExecutionStatus.RUNNING -> AppStringKey.MOBILE_STATUS_RUNNING
        MobileExecutionStatus.SUCCEEDED -> AppStringKey.MOBILE_STATUS_SUCCEEDED
        MobileExecutionStatus.FAILED -> AppStringKey.MOBILE_STATUS_FAILED
        MobileExecutionStatus.DENIED -> AppStringKey.MOBILE_STATUS_DENIED
        MobileExecutionStatus.CANCELLED_BY_REVOCATION -> AppStringKey.MOBILE_STATUS_CANCELLED_BY_REVOCATION
        MobileExecutionStatus.CANCELLED_BY_USER -> AppStringKey.MOBILE_STATUS_CANCELLED_BY_USER
        MobileExecutionStatus.TIMED_OUT -> AppStringKey.MOBILE_STATUS_TIMED_OUT
    }

internal fun localizedExecutionStatusLabel(
    status: MobileExecutionStatus,
    locale: HermesLocale,
): String = AppStrings.resolve(locale, mobileExecutionStatusLabelKey(status))

internal fun mobileOperationLabelKey(operation: String): AppStringKey? =
    when (operation.trim().lowercase(Locale.ROOT)) {
        "calendar.events", "phone_calendar.list" -> AppStringKey.MOBILE_OP_VIEW_CALENDAR
        "calendar.create", "phone_calendar.create" -> AppStringKey.MOBILE_OP_CREATE_EVENT
        "phone_calendar.list_calendars" -> AppStringKey.MOBILE_OP_LIST_CALENDARS
        "phone_calendar.find" -> AppStringKey.MOBILE_OP_FIND_EVENTS
        "phone_calendar.reschedule" -> AppStringKey.MOBILE_OP_RESCHEDULE_EVENT
        "phone_calendar.update" -> AppStringKey.MOBILE_OP_UPDATE_EVENT
        "phone_calendar.delete" -> AppStringKey.MOBILE_OP_DELETE_EVENT
        "reminders.list" -> AppStringKey.MOBILE_OP_LIST_REMINDERS
        "reminders.create" -> AppStringKey.MOBILE_OP_CREATE_REMINDER
        "reminders.complete" -> AppStringKey.MOBILE_OP_COMPLETE_REMINDER
        "reminders.update" -> AppStringKey.MOBILE_OP_UPDATE_REMINDER
        "alarms.list" -> AppStringKey.MOBILE_OP_LIST_ALARMS
        "alarms.create" -> AppStringKey.MOBILE_OP_CREATE_ALARM
        "alarms.cancel" -> AppStringKey.MOBILE_OP_CANCEL_ALARM
        "timers.start" -> AppStringKey.MOBILE_OP_START_TIMER
        "location.current" -> AppStringKey.MOBILE_OP_READ_LOCATION
        "contacts.search" -> AppStringKey.MOBILE_OP_SEARCH_CONTACTS
        "health.summary" -> AppStringKey.MOBILE_OP_READ_HEALTH
        "health.log" -> AppStringKey.MOBILE_OP_LOG_HEALTH
        else -> null
    }

internal fun localizedMobileOperation(
    operation: String,
    locale: HermesLocale,
): String {
    val key =
        mobileOperationLabelKey(operation)
            ?: connectorOperationCapability(operation)?.let(::mobileCapabilityLabelKey)
            ?: AppStringKey.MOBILE_OP_GENERIC
    return AppStrings.resolve(locale, key)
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
    val capabilityLabel = hermesString(mobileCapabilityLabelKey(latest.capability))
    val statusLabel = hermesString(mobileExecutionStatusLabelKey(latest.status))
    val latestOpKey =
        mobileOperationLabelKey(latest.actionName)
            ?: connectorOperationCapability(latest.actionName)?.let(::mobileCapabilityLabelKey)
            ?: AppStringKey.MOBILE_OP_GENERIC
    val latestOpLabel = hermesString(latestOpKey)
    val openPolicyLabel = hermesString(AppStringKey.MOBILE_LIVE_BANNER_OPEN_GRANTS)
    val stopLabel = hermesString(AppStringKey.PHONE_CONTROL_STOP)
    val stopDescription =
        hermesString(
            AppStringKey.MOBILE_LIVE_BANNER_STOP_DESC,
            subject.botProfile,
            capabilityLabel,
            latestOpLabel,
        )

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
                    .clickable(role = Role.Button, onClickLabel = openPolicyLabel, onClick = onOpenPolicyManager)
                    .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(7.dp).background(scheme.primary, CircleShape))
            Text(
                text = "$capabilityLabel · $statusLabel",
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
                            contentDescription = stopDescription
                        },
            ) {
                Text(stopLabel, maxLines = 1)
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

    var visibleLimit by remember(filter) { mutableIntStateOf(50) }
    val displayed =
        remember(filtered, visibleLimit) {
            val active = filtered.filter { !it.status.terminal }
            val finished = filtered.filter { it.status.terminal }
            val remainingFinished = (visibleLimit - active.size).coerceAtLeast(0)
            active + finished.take(remainingFinished)
        }
    val hasMore = displayed.size < filtered.size
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SettingsSectionHeader(
            if (hasMore) {
                "执行记录（显示 ${displayed.size} / ${filtered.size}）"
            } else {
                "执行记录（${filtered.size}）"
            },
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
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
        if (displayed.isEmpty()) {
            Text(
                "暂无匹配记录。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        } else {
            SettingsSegmentedGroup {
                displayed.forEachIndexed { idx, entry ->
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
                        index = idx,
                        count = displayed.size,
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
            if (hasMore) {
                HermesButton(
                    text = "显示更多（剩余 ${filtered.size - displayed.size} 条）",
                    onClick = { visibleLimit += 50 },
                    style = HermesButtonStyle.Tonal,
                    modifier = Modifier.fillMaxWidth().testTag("mobile-ledger-load-more"),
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
                colors = hermesSwitchColors(LocalPalette.current),
            )
        }
    }
}

/**
 * Grant editor bottom sheet.
 * Standalone callers own syncing and releasing any newly picked `localPickedRoots` after `onSave`.
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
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
    permissionNotice: GrantPermissionNotice? = null,
    onFolderPicked: ((String) -> Unit)? = null,
    saveError: String? = null,
    localCalendarHandlerEnabled: Boolean = false,
) {
    // Anti-self-escalation guard: protect capability grant editor from automated self-app UI clicks.
    SelfAppControlGuard.ProtectScreen()

    val scheme = MaterialTheme.colorScheme
    if (capability == MobileCapability.DEVICE_EXECUTION) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            containerColor = scheme.surfaceContainer,
            dragHandle = { HermesBottomSheetHandle() },
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .imePadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                InlinePhoneControlSwitchRow(
                    profile = subject.botProfile,
                    primarySubjectOverride = subject,
                    allSubjectsOverride = listOf(subject),
                    onPolicyChanged = {},
                )
                HermesButton(
                    text = "完成",
                    onClick = onDismiss,
                    style = HermesButtonStyle.Tonal,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        return
    }
    val isUnavailableInBuild = capability.channel() == MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD
    val bgPolicy = remember(capability) { backgroundPolicyFor(capability) }
    val supportedOps =
        remember(capability, localCalendarHandlerEnabled) {
            defaultOperationsFor(capability, localCalendarHandlerEnabled)
        }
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
    var selectedOps by remember(seed, capability, localCalendarHandlerEnabled) {
        mutableStateOf(seed?.effectiveSupportedOperations(localCalendarHandlerEnabled) ?: setOf(MobileOperationType.READ))
    }
    var deleteAlwaysAskOverride by remember(seed, capability, localCalendarHandlerEnabled) {
        mutableStateOf(
            MobileOperationType.DELETE in supportedOps &&
                seed?.operationConfirmationOverrides?.get(MobileOperationType.DELETE) == MobileConfirmationMode.ALWAYS_ASK,
        )
    }
    var backgroundChoice by remember(seed, bgPolicy) { mutableStateOf<Boolean?>(null) }
    var lockedChoice by remember(seed, bgPolicy) { mutableStateOf<Boolean?>(null) }

    // Capability-specific data scope state (initialized cleanly from seed, never from DENY)
    var allCalendars by remember(seed) { mutableStateOf(seed?.dataScope?.allCalendars == true) }
    var calendarSelectionTouched by remember(seed) { mutableStateOf(false) }
    var selectedCalendarIds by remember(seed) {
        mutableStateOf(
            seed?.dataScope?.calendarIds?.takeIf { it.isNotEmpty() }
                ?: defaultInitialCalendarSelection(resolvedCalendars),
        )
    }
    LaunchedEffect(seed, resolvedCalendars) {
        if (seed?.dataScope?.calendarIds.isNullOrEmpty() &&
            !calendarSelectionTouched &&
            selectedCalendarIds.isEmpty()
        ) {
            val defaults = defaultInitialCalendarSelection(resolvedCalendars)
            if (defaults.isNotEmpty()) selectedCalendarIds = defaults
        }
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
    var localPickedRoots by remember(existing, capability) { mutableStateOf<List<String>>(emptyList()) }
    val allAvailableFolderRoots =
        remember(availableFolderRoots, localPickedRoots) {
            (availableFolderRoots + localPickedRoots).distinct()
        }
    var seenFolderRoots by remember(seed) { mutableStateOf(availableFolderRoots.toSet()) }
    var fileTier by remember(seed) {
        mutableStateOf(
            seed?.dataScope?.fileAccessTier
                ?: if (availableFolderRoots.isNotEmpty()) FileAccessTier.SPECIFIC_FOLDERS else FileAccessTier.DENIED,
        )
    }
    var selectedFileRoots by remember(seed) {
        mutableStateOf(seed?.dataScope?.fileRoots?.takeIf { it.isNotEmpty() } ?: availableFolderRoots.toSet())
    }
    LaunchedEffect(availableFolderRoots) {
        val added = availableFolderRoots.filterNot { it in seenFolderRoots }
        if (added.isNotEmpty()) {
            seenFolderRoots = seenFolderRoots + added
            selectedFileRoots = selectedFileRoots + added
            fileTier = FileAccessTier.SPECIFIC_FOLDERS
        }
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

    fun resetAllowDefaults() {
        customMinutesText = "60"
        confirmationMode = MobileConfirmationMode.ALWAYS_ASK
        selectedOps = setOf(MobileOperationType.READ)
        deleteAlwaysAskOverride = false
        backgroundChoice = false
        lockedChoice = false
        allCalendars = false
        calendarSelectionTouched = false
        selectedCalendarIds = defaultInitialCalendarSelection(resolvedCalendars)
        calendarDetail = CalendarDetailLevel.BUSY_ONLY
        locationPrecision = LocationScopePrecision.APPROXIMATE
        allowRecurringReminders = false
        selectedContactFields = setOf("phone", "email")
        selectedHealthRead = setOf("steps", "workouts", "active_energy", "sleep", "heart_rate")
        selectedHealthWrite = setOf("water", "weight")
        fileTier = if (availableFolderRoots.isNotEmpty()) FileAccessTier.SPECIFIC_FOLDERS else FileAccessTier.DENIED
        selectedFileRoots = availableFolderRoots.toSet()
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
                editor = capability to existing,
                snapshotOverride = osPermissionSnapshot,
                onActionOverride = onRequestPermissionAction,
                folderOwner = subject.accountIdentity,
                folderProfile = subject.botProfile,
                folderSiteKey = subject.normalizedOrigin,
                persistOnPick = false,
                onFolderPicked = { pickedUri ->
                    localPickedRoots = (localPickedRoots + pickedUri).distinct()
                    selectedFileRoots = selectedFileRoots + pickedUri
                    fileTier = FileAccessTier.SPECIFIC_FOLDERS
                    onFolderPicked?.invoke(pickedUri)
                },
            )
        } else {
            null
        }
    val permissionSnapshot = osPermissionSnapshot ?: standalonePermissions?.snapshot ?: MobileGrantOsPermissionSnapshot()
    val activePermissionSnapshot =
        if (capability == MobileCapability.HEALTH &&
            !isUnavailableInBuild &&
            duration != MobileGrantDuration.DENY &&
            MobileOperationType.READ in selectedOps
        ) {
            rememberHealthSourceSnapshot(permissionSnapshot, selectedHealthRead)
        } else {
            permissionSnapshot
        }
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
            allowMultiFileWrite = false,
            screenReadAll = screenReadAll,
            screenControlAll = screenReadAll && MobileOperationType.EXECUTE in selectedOps,
            screenAllowedApps = if (screenReadAll) emptySet() else screenAllowedApps,
            allowSelfAppControl = allowSelfAppControl,
            allowSystemUiControl = allowSystemUiControl,
            screenAllowTextInput = screenAllowTextInput,
        )

    val permissionDialogContext = LocalContext.current
    val releaseLocalPickedRoots = {
        if (localPickedRoots.isNotEmpty()) {
            val folders = PhoneFolders(permissionDialogContext)
            localPickedRoots.forEach { uriStr ->
                runCatching { folders.releaseUnused(android.net.Uri.parse(uriStr)) }
            }
            localPickedRoots = emptyList()
        }
    }
    val handleDismiss = {
        releaseLocalPickedRoots()
        onDismiss()
    }
    val nonWritableFolderLabels =
        remember(capability, selectedFileRoots, activePermissionSnapshot) {
            if (capability == MobileCapability.FILES && selectedFileRoots.isNotEmpty()) {
                val writableUris =
                    runCatching {
                        permissionDialogContext.contentResolver.persistedUriPermissions
                            .filter { it.isReadPermission && it.isWritePermission }
                            .mapTo(mutableSetOf()) { it.uri.toString() }
                    }.getOrNull()
                missingWritableFolderLabels(selectedFileRoots, writableUris)
            } else {
                emptyList()
            }
        }
    val selectedFolderWritable = nonWritableFolderLabels.isEmpty()
    val permissionLocale = LocalHermesLocale.current
    val healthBackground =
        if (capability == MobileCapability.HEALTH) {
            healthBackgroundOption(selectedOps, activePermissionSnapshot, permissionLocale)
        } else {
            null
        }
    val originalScope = seed?.allowedOperations?.containsAll(selectedOps) == true
    val background = healthBackground?.choice(backgroundChoice, originalScope) ?: backgroundChoice
    val locked = healthBackground?.choice(lockedChoice, originalScope) ?: lockedChoice
    // Keep the preview and switches in sync immediately. A later permission refresh must not restore a discarded choice.
    if (background != backgroundChoice || locked != lockedChoice) {
        SideEffect {
            backgroundChoice = background
            lockedChoice = locked
        }
    }
    val backgroundChecked = bgPolicy.supportsBackground && (background ?: (seed?.allowBackground == true))
    val lockedChecked = backgroundChecked && bgPolicy.supportsScreenLocked && (locked ?: (seed?.allowScreenLocked == true))
    val permissionItems =
        remember(
            permissionLocale,
            capability,
            duration,
            selectedOps,
            workingScope,
            backgroundChecked,
            activePermissionSnapshot,
            allAvailableFolderRoots.size,
            selectedFolderWritable,
            nonWritableFolderLabels,
        ) {
            if (isUnavailableInBuild || duration == MobileGrantDuration.DENY) {
                emptyList()
            } else {
                evaluateCapabilityPermissionItems(
                    capability = capability,
                    selectedOperations = selectedOps,
                    dataScope = workingScope,
                    allowBackground = bgPolicy.supportsBackground && backgroundChecked,
                    snapshot = activePermissionSnapshot,
                    locale = permissionLocale,
                    availableFolderRootsCount = allAvailableFolderRoots.size,
                    selectedFolderWritable = selectedFolderWritable,
                    nonWritableFolderLabels = nonWritableFolderLabels,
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

    val stableGrantId = remember(subject, capability, existing?.grantId) { existing?.grantId ?: UUID.randomUUID().toString() }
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
                grantId = stableGrantId,
                subject = subject,
                capability = capability,
                duration = duration,
                selectedOperations = selectedOps,
                dataScope = workingScope,
                confirmationMode = confirmationMode,
                operationConfirmationOverrides = overrides,
                allowBackground = backgroundChecked,
                allowScreenLocked = lockedChecked,
                nowWallMs = nowWallMs,
                customDurationMs = parsedCustomMinutes?.times(60_000L),
                boundTaskId = resolvedTaskBinding,
                boundSessionId = activeSessionId ?: seed?.boundSessionId,
                hostProvidesTaskLifecycle = duringTaskSupported,
                localCalendarHandlerEnabled = localCalendarHandlerEnabled,
            )
        }

    val capAvailability = resolveCapabilityAvailability(capability, connectorAvailability)
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = handleDismiss,
        sheetState = sheetState,
        containerColor = scheme.surfaceContainer,
        dragHandle = { HermesBottomSheetHandle() },
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f)
                    .navigationBarsPadding()
                    .imePadding(),
        ) {
            Text(
                text = "配置「${capability.label}」授权",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
            )
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (!saveError.isNullOrBlank()) {
                    SettingsNoticeCard(text = saveError, tone = HermesBadgeTone.Warning)
                }
                if (isUnavailableInBuild) {
                    SettingsNoticeCard(
                        text = "当前版本暂未开放此能力。如有旧规则，请点击下方「撤销」清理。",
                        tone = HermesBadgeTone.Warning,
                    )
                } else {
                    when (capAvailability) {
                        CapabilityAvailabilityState.READ_ONLY_V202 ->
                            SettingsNoticeCard(
                                text = "当前服务器仅支持只读手机同步，写入将在升级后生效。",
                                tone = HermesBadgeTone.Warning,
                            )
                        CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE ->
                            SettingsNoticeCard(
                                text = "当前服务端未开启手机同步服务，此处规则将先保存在本机。",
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
                                        backgroundChoice = false
                                        lockedChoice = false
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
                                    label = operationLabelFor(capability, op),
                                    selected = checked,
                                    onClick = {
                                        selectedOps = if (checked) selectedOps - op else selectedOps + op
                                    },
                                )
                            }
                        }

                        if (seed?.hasLegacyUnsupportedOperationsOnly(localCalendarHandlerEnabled) == true && selectedOps.isEmpty()) {
                            SettingsNoticeCard(
                                text = "当前规则仅包含已移除的旧操作，不会继续接收请求；可重新勾选操作或点击下方「撤销」。",
                                tone = HermesBadgeTone.Warning,
                            )
                        }

                        if (confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE &&
                            MobileOperationType.DELETE in selectedOps
                        ) {
                            val isReminderCancel = capability == MobileCapability.REMINDERS
                            ProfileSettingSwitch(
                                title = if (isReminderCancel) "取消应用闹钟或倒计时单独确认" else "删除操作单独确认",
                                checked = deleteAlwaysAskOverride,
                                onCheckedChange = { deleteAlwaysAskOverride = it },
                            )
                            if (!deleteAlwaysAskOverride) {
                                SettingsNoticeCard(
                                    text =
                                        if (isReminderCancel) {
                                            "已开启自动取消应用闹钟或倒计时：范围内取消将直接执行，随时可撤权停止。"
                                        } else {
                                            "已开启自动删除：范围内删除将直接执行，随时可撤权停止。"
                                        },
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
                                                val baseLabel = formatCalendarTargetDisplayLabelZh(cal, resolvedCalendars)
                                                val chipLabel = if (cal.writable) baseLabel else "$baseLabel（只读）"
                                                HermesFilterChip(
                                                    label = chipLabel,
                                                    selected = id in selectedCalendarIds,
                                                    onClick = {
                                                        calendarSelectionTouched = true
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
                                    val firstWritable = resolvedCalendars.firstOrNull { it.writable }
                                    if (firstWritable != null) {
                                        val label = formatCalendarTargetDisplayLabelZh(firstWritable, resolvedCalendars)
                                        HermesButton(
                                            text = "改选可写日历「$label」",
                                            onClick = {
                                                calendarSelectionTouched = true
                                                allCalendars = false
                                                selectedCalendarIds = setOf(firstWritable.id)
                                            },
                                            style = HermesButtonStyle.Tonal,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    } else {
                                        SettingsNoticeCard(
                                            text = "当前设备没有可写日历；可仅保留「读取」权限，或在系统日历中添加可写账号后返回。",
                                            tone = HermesBadgeTone.Neutral,
                                        )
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
                                val dialogContext = LocalContext.current
                                val persistedWrites =
                                    remember(activePermissionSnapshot, allAvailableFolderRoots) {
                                        runCatching {
                                            dialogContext.contentResolver.persistedUriPermissions
                                                .filter { it.isReadPermission && it.isWritePermission }
                                                .mapTo(mutableSetOf()) { it.uri.toString() }
                                        }.getOrDefault(emptySet())
                                    }
                                val fileTiers = listOf(FileAccessTier.DENIED, FileAccessTier.SPECIFIC_FOLDERS)
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    for (tier in fileTiers) {
                                        HermesFilterChip(
                                            label = tier.label,
                                            selected = fileTier == tier,
                                            onClick = { fileTier = tier },
                                        )
                                    }
                                }
                                if (fileTier == FileAccessTier.SPECIFIC_FOLDERS) {
                                    if (allAvailableFolderRoots.isNotEmpty()) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            for (root in allAvailableFolderRoots) {
                                                val baseName = formatSafFolderLabel(root)
                                                val chipLabel = if (root in persistedWrites) baseName else "$baseName（只读）"
                                                HermesFilterChip(
                                                    label = chipLabel,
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
                                    HermesButton(
                                        text = "添加 / 更换共享文件夹",
                                        onClick = {
                                            dispatchPermissionAction(
                                                GrantPermissionItem(
                                                    id = "files.pick_folder",
                                                    title = "指定共享文件夹",
                                                    state = RuntimePermissionState.NOT_REQUESTED,
                                                    statusLabel = "选择目录",
                                                    detail = "选择要共享给此 Bot 的外部文件夹。",
                                                    actionLabel = "添加 / 更换共享文件夹",
                                                    action = GrantPermissionActionKind.PickSharedFolder,
                                                ),
                                            )
                                        },
                                        style = HermesButtonStyle.Tonal,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                            MobileCapability.DEVICE_EXECUTION -> Unit
                            MobileCapability.NOTIFICATIONS -> Unit
                        }

                        CapabilitySystemPermissionsSection(
                            items = permissionItems,
                            onAction = dispatchPermissionAction,
                            notice =
                                activePermissionNotice?.messageFor(
                                    permissionItems,
                                    folderPickerVisible =
                                        capability == MobileCapability.FILES && fileTier == FileAccessTier.SPECIFIC_FOLDERS,
                                ),
                        )

                        if (bgPolicy.supportsBackground) {
                            val canEnable = healthBackground?.canEnable != false
                            val health = healthBackground != null
                            val text = permissionLocale::healthText
                            Text(
                                if (health) text("后台与锁屏", "Background and lock screen", "الخلفية وشاشة القفل") else "后台与锁屏",
                                style = MaterialTheme.typography.labelLarge,
                            )
                            GrantPolicyToggleRow(
                                title =
                                    if (health) {
                                        text("允许在后台继续执行", "Allow in the background", "السماح بالعمل في الخلفية")
                                    } else {
                                        "允许在后台继续执行"
                                    },
                                checked = backgroundChecked,
                                enabled = canEnable || backgroundChecked,
                                supporting = healthBackground?.detail.orEmpty(),
                                onCheckedChange = { enabled ->
                                    backgroundChoice = enabled
                                    if (!enabled) lockedChoice = false
                                },
                            )
                            val lockToggleEnabled = bgPolicy.supportsScreenLocked && backgroundChecked && (canEnable || lockedChecked)
                            GrantPolicyToggleRow(
                                title =
                                    if (health) {
                                        text("允许锁屏时继续执行", "Allow while locked", "السماح عند قفل الشاشة")
                                    } else {
                                        "允许锁屏时继续执行"
                                    },
                                checked = lockToggleEnabled && lockedChecked,
                                enabled = lockToggleEnabled,
                                supporting =
                                    when {
                                        !bgPolicy.supportsScreenLocked -> bgPolicy.lockScreenNote
                                        !canEnable -> ""
                                        !backgroundChecked && health ->
                                            text("请先允许后台执行。", "Allow background use first.", "اسمح بالعمل في الخلفية أولًا.")
                                        !backgroundChecked -> "需先开启「允许在后台继续执行」"
                                        else -> ""
                                    },
                                onCheckedChange = { enabled ->
                                    if (lockToggleEnabled) {
                                        lockedChoice = enabled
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
            HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.35f))
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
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
                    onClick = handleDismiss,
                    style = HermesButtonStyle.Tonal,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = "保存授权",
                    onClick = {
                        val saved = previewGrant ?: return@HermesButton
                        onSave(saved)
                        localPickedRoots = emptyList()
                    },
                    style = HermesButtonStyle.Primary,
                    enabled = canSave && previewGrant != null,
                    modifier = Modifier.weight(1.2f),
                )
            }
        }
    }
}
