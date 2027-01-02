package app.hermes.android

import android.content.Context
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
): String = locale.mobileGrantLabels(context).durationSummary(grant, nowWallMs)

internal fun formatOperationSummary(
    operations: Set<MobileOperationType>,
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
): String {
    val labels = locale.mobileGrantLabels(context)
    if (operations.isEmpty()) return labels.noOperationSelected
    return MobileOperationType.entries
        .filter { it in operations }
        .joinToString(" / ") { labels.operationTypeLabel(it) }
}

internal fun operationLabelFor(
    capability: MobileCapability,
    op: MobileOperationType,
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
): String = locale.mobileGrantLabels(context).operationLabelFor(capability, op)

internal fun defaultInitialCalendarSelection(
    calendars: List<MobileCalendarInfo>,
    untitledLabel: String = "",
): Set<String> {
    if (calendars.isEmpty()) return emptySet()
    val hasDuplicateName =
        calendars
            .groupingBy {
                it.title
                    .ifBlank { untitledLabel }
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
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
): String {
    val labels = locale.mobileGrantLabels(context)
    return MobileOperationType.entries
        .filter { it in operations }
        .joinToString(labels.listSeparator) { labels.operationLabelFor(capability, it) }
}

internal fun formatCompactGrantedSummary(
    capability: MobileCapability,
    grant: MobileCapabilityGrant,
    nowWallMs: Long,
    localCalendarHandlerEnabled: Boolean = false,
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
): String {
    val labels = locale.mobileGrantLabels(context)
    if (grant.duration == MobileGrantDuration.DENY) return labels.badgeBlocked
    if (capability.channel() == MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD ||
        grant.hasLegacyUnsupportedOperationsOnly(localCalendarHandlerEnabled)
    ) {
        return labels.legacyRevokeHint
    }
    val mode =
        if (grant.confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE) {
            labels.autoExecuteShort
        } else {
            labels.confirmationModeLabel(MobileConfirmationMode.ALWAYS_ASK)
        }
    val ops =
        formatCompactOperations(
            capability,
            grant.effectiveSupportedOperations(localCalendarHandlerEnabled),
            locale,
            context,
        )
    val durationTag = labels.compactDurationTag(grant, nowWallMs)
    return listOfNotNull(mode, ops.takeIf(String::isNotEmpty), durationTag).joinToString(" · ")
}

internal fun formatScopeSummary(
    capability: MobileCapability,
    scope: MobileDataScope,
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
): String = locale.mobileGrantLabels(context).scopeSummary(capability, scope)

internal fun formatGrantStatusBadge(
    grant: MobileCapabilityGrant?,
    nowWallMs: Long,
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
): String {
    val labels = locale.mobileGrantLabels(context)
    if (grant == null) return labels.notAuthorized
    if (grant.duration == MobileGrantDuration.DENY) return labels.denied
    val duration = formatGrantDurationSummary(grant, nowWallMs, locale, context)
    val mode = labels.confirmationModeLabel(grant.confirmationMode)
    return "$duration · $mode"
}

internal fun formatLedgerStatusLabel(
    context: Context,
    status: MobileExecutionStatus,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String = localizedExecutionStatusLabel(context, status, locale)

internal fun formatLedgerTimestamp(
    wallMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): String = ledgerTimeFormat.withZone(zone).format(Instant.ofEpochMilli(wallMs))

internal fun buildGrantConfirmationDetail(
    context: Context,
    decision: MobileGrantDecision.RequireConfirmation,
    request: MobileActionAccessRequest,
    locale: HermesLocale = HermesLocale.ZH_CN,
): String {
    val cap = localizedCapabilityLabel(context, request.capability, locale)
    val op = locale.mobileGrantLabels(context).operationTypeLabel(request.operation)
    val wrapped =
        if (locale == HermesLocale.ZH_CN || locale == HermesLocale.SYSTEM) {
            "（${request.actionName}）"
        } else {
            " (${request.actionName})"
        }
    return "$cap · $op$wrapped\n${decision.detail}"
}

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
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
): String = locale.mobileGrantLabels(context).capabilityHint(capability, localCalendarHandlerEnabled)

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

private fun revokeFailureMessage(
    error: Throwable,
    locale: HermesLocale = HermesLocale.ZH_CN,
    context: Context,
): String {
    val labels = locale.mobileGrantLabels(context)
    return when (error) {
        is UnreadableMobileGrantStoreException -> labels.revokeCorrupted
        else ->
            error.message?.takeIf(String::isNotBlank)?.let(labels::revokeFailedWithReason)
                ?: labels.revokeFailedFallback
    }
}

private enum class LedgerFilter {
    ALL,
    ACTIVE,
    SUCCEEDED,
    ISSUES,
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
    val locale = LocalHermesLocale.current
    val configuration = LocalConfiguration.current
    val labels =
        remember(context, locale, configuration) {
            locale.mobileGrantLabels(context)
        }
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
    val overviewDistributionChannel = remember(context) { detectStorageDistributionChannel(context) }
    val overviewChannelGuidance =
        remember(overviewDistributionChannel) { storageChannelGuidance(overviewDistributionChannel) }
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
            val persistedMultiRoots =
                if (savedGrant != null &&
                    savedGrant.duration != MobileGrantDuration.DENY &&
                    savedGrant.dataScope.fileAccessTier == FileAccessTier.ALL_FILES
                ) {
                    runCatching {
                        MultiFolderStorageManager(AndroidStorageGrantBackend(context))
                            .listFolders(subject.accountIdentity, subject.botProfile)
                            .filter { rawSiteMatchesOrigin(it.siteKey, subject.normalizedOrigin) }
                            .mapTo(mutableSetOf()) { it.treeUri }
                    }.getOrElse {
                        pickedFolderRoots = emptyList()
                        return
                    }
                } else {
                    emptySet()
                }
            val toRelease =
                stagedFolderRootsToReleaseAfterSave(
                    stagedRoots = staged,
                    savedGrant = savedGrant,
                    store = store,
                    subject = subject,
                    nowWallMs = now,
                    saveAndSyncSucceeded = true,
                    persistedMultiRoots = persistedMultiRoots,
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
                text = labels.storeCorruptedBanner,
                tone = HermesBadgeTone.Warning,
            )
        }

        when (connectorAvailability) {
            SharingAvailability.ReadOnly ->
                SettingsNoticeCard(
                    text = labels.serverReadOnlyBanner,
                    tone = HermesBadgeTone.Neutral,
                )
            SharingAvailability.NotSupported,
            SharingAvailability.Incompatible,
            SharingAvailability.UnverifiedVersion,
            ->
                SettingsNoticeCard(
                    text = labels.serverNoSyncBanner,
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
        val localeConfiguration = LocalConfiguration.current
        val localeResources =
            remember(context, locale, localeConfiguration) {
                context.forHermesLocale(locale).resources
            }
        if (grantedCapabilities.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("mobile-grants-active-section"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SettingsSectionHeader(labels.activeSectionHeader(grantedCapabilities.size))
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
                                val rootsToCheckWrite =
                                    when {
                                        capability != MobileCapability.FILES -> emptySet()
                                        primary.dataScope.fileAccessTier == FileAccessTier.ALL_FILES -> effectiveFolderRoots.toSet()
                                        else -> primary.dataScope.fileRoots
                                    }
                                val nonWritableFolderLabels =
                                    if (rootsToCheckWrite.isNotEmpty()) {
                                        val writableUris =
                                            runCatching {
                                                context.contentResolver.persistedUriPermissions
                                                    .filter { it.isReadPermission && it.isWritePermission }
                                                    .mapTo(mutableSetOf()) { it.uri.toString() }
                                            }.getOrNull()
                                        missingWritableFolderLabels(
                                            rootsToCheckWrite,
                                            writableUris,
                                            localeResources,
                                        )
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
                                    locale = locale,
                                    context = context,
                                    availableFolderRootsCount = effectiveFolderRoots.size,
                                    selectedFolderWritable = selectedWritable,
                                    nonWritableFolderLabels = nonWritableFolderLabels,
                                    allFilesAccessAllowed = overviewChannelGuidance.allFilesAccessAllowed,
                                ).firstOrNull { it.requiredForSelectedConfig && it.state != RuntimePermissionState.GRANTED }
                            } else {
                                null
                            }
                        val statusBadge =
                            when {
                                isDenied -> labels.badgeBlocked to HermesBadgeTone.Danger
                                capability.channel() == MobileCapabilityChannel.UNAVAILABLE_IN_CURRENT_BUILD ||
                                    primary.hasLegacyUnsupportedOperationsOnly(localCalendarHandlerEnabled) ->
                                    labels.badgeLegacy to HermesBadgeTone.Warning
                                requiredMissingItem != null &&
                                    capability == MobileCapability.HEALTH &&
                                    (
                                        requiredMissingItem.state == RuntimePermissionState.UNAVAILABLE ||
                                            requiredMissingItem.action == GrantPermissionActionKind.None ||
                                            requiredMissingItem.action == GrantPermissionActionKind.RefreshHealth
                                    ) ->
                                    requiredMissingItem.statusLabel to HermesBadgeTone.Warning
                                requiredMissingItem != null &&
                                    capability == MobileCapability.FILES &&
                                    requiredMissingItem.action == GrantPermissionActionKind.None ->
                                    requiredMissingItem.statusLabel to HermesBadgeTone.Warning
                                requiredMissingItem != null ->
                                    (
                                        if (capability == MobileCapability.DEVICE_EXECUTION) {
                                            labels.badgeEnableAccessibility
                                        } else {
                                            labels.badgeGrant
                                        }
                                    ) to HermesBadgeTone.Warning
                                primary.confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE ->
                                    labels.badgeEnabled to HermesBadgeTone.Success
                                else -> labels.badgeAskEveryTime to HermesBadgeTone.Primary
                            }
                        val quickOsJump = requiredMissingItem?.takeIf { it.action != GrantPermissionActionKind.None }
                        ProfileSettingsRow(
                            title = stringResource(mobileCapabilityLabelRes(capability)),
                            value =
                                formatCompactGrantedSummary(
                                    capability,
                                    primary,
                                    currentNow,
                                    localCalendarHandlerEnabled,
                                    locale,
                                    context,
                                ),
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
                SettingsSectionHeader(labels.availableSectionHeader)
                SettingsSegmentedGroup {
                    availableCapabilities.forEachIndexed { idx, capability ->
                        ProfileSettingsRow(
                            title = stringResource(mobileCapabilityLabelRes(capability)),
                            value = shortCapabilityHint(capability, localCalendarHandlerEnabled, locale, context),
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
                        changeIssue = revokeFailureMessage(revokeError, locale, context)
                        revision++
                        return@MobileExecutionLedgerSection
                    }
                    if (entry.capability == MobileCapability.FILES) {
                        val remaining = selectEffectiveFilesGrantForSync(store, subject, now)
                        val syncRes = syncPhoneFolderWithFilesGrant(context, subject, remaining)
                        if (syncRes.isFailure) {
                            changeIssue = syncRes.exceptionOrNull()?.message ?: labels.folderSyncFailed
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
                    text = if (confirmRevokeAll) labels.confirmRevokeAll else labels.revokeAllGrants,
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
                                changeIssue = revokeFailureMessage(revokeError, locale, context)
                                revision++
                                return@HermesButton
                            }
                            val syncRes = syncPhoneFolderWithFilesGrant(context, subject, null)
                            if (syncRes.isFailure) {
                                changeIssue = syncRes.exceptionOrNull()?.message ?: labels.folderSyncFailed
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
                    changeIssue = labels.autoRollbackFailed
                } else if (commitState.committedGrantId != null && !rolledBack) {
                    changeIssue = commitState.lastError ?: labels.savedButFolderSyncFailed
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
                    val message = revokeFailureMessage(revokeError, locale, context)
                    commitState = commitState.copy(lastError = message)
                    changeIssue = message
                    revision++
                    return@MobileGrantEditorDialog
                }
                if (capability == MobileCapability.FILES) {
                    val remaining = selectEffectiveFilesGrantForSync(store, subject, now)
                    val syncRes = syncPhoneFolderWithFilesGrant(context, subject, remaining)
                    if (syncRes.isFailure) {
                        changeIssue = syncRes.exceptionOrNull()?.message ?: labels.folderSyncFailed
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
    val locale = LocalHermesLocale.current
    val configuration = LocalConfiguration.current
    val labels =
        remember(context, locale, configuration) {
            locale.mobileGrantLabels(context)
        }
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
            grant.duration == MobileGrantDuration.DENY -> labels.badgeBlocked to HermesBadgeTone.Danger
            grant.hasLegacyUnsupportedOperationsOnly(localCalendarHandlerEnabled = true) ->
                labels.badgeLegacy to HermesBadgeTone.Warning
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.CALENDAR,
                selectedOperations = grant.effectiveSupportedOperations(localCalendarHandlerEnabled = true),
                dataScope = grant.dataScope,
                allowBackground = grant.allowBackground,
                snapshot = permissionController.snapshot,
                locale = locale,
                context = context,
            ).any { it.requiredForSelectedConfig && it.state != RuntimePermissionState.GRANTED } ->
                labels.badgeGrant to HermesBadgeTone.Warning
            grant.confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE ->
                labels.badgeEnabled to HermesBadgeTone.Success
            else -> labels.badgeAskEveryTime to HermesBadgeTone.Primary
        }

    Column(
        modifier = Modifier.fillMaxWidth().testTag("local-calendar-only-grants-section"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SettingsSectionHeader(labels.localCalendarSectionHeader(calendarGrants.size))
        if (storeUnreadable) {
            SettingsNoticeCard(
                text = labels.localCalendarCorrupted,
                tone = HermesBadgeTone.Warning,
            )
        }
        SettingsSegmentedGroup {
            if (calendarGrants.isEmpty()) {
                ProfileSettingsRow(
                    title = stringResource(mobileCapabilityLabelRes(MobileCapability.CALENDAR)),
                    value =
                        shortCapabilityHint(
                            MobileCapability.CALENDAR,
                            localCalendarHandlerEnabled = true,
                            locale = locale,
                            context = context,
                        ),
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
                        title = stringResource(mobileCapabilityLabelRes(MobileCapability.CALENDAR)),
                        value =
                            formatCompactGrantedSummary(
                                MobileCapability.CALENDAR,
                                grant,
                                currentNow,
                                localCalendarHandlerEnabled = true,
                                locale = locale,
                                context = context,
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
                text = labels.revokeAllCalendarGrants,
                style = HermesButtonStyle.Text,
                onClick = {
                    val now = nowWallMs()
                    val revokeErr =
                        runCatching {
                            coordinator.revokeCapability(subject, MobileCapability.CALENDAR, now)
                        }.exceptionOrNull()
                    if (revokeErr != null) {
                        saveError = revokeFailureMessage(revokeErr, locale, context)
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
                    saveError = err.message?.takeIf(String::isNotBlank) ?: labels.saveCalendarFailed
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
                    saveError = revokeFailureMessage(revokeErr, locale, context)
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

@StringRes
internal fun mobileCapabilityLabelRes(capability: MobileCapability): Int =
    when (capability) {
        MobileCapability.CALENDAR -> R.string.parity_mobile_capability_calendar
        MobileCapability.REMINDERS -> R.string.parity_mobile_capability_reminders
        MobileCapability.LOCATION -> R.string.parity_mobile_capability_location
        MobileCapability.CONTACTS -> R.string.parity_mobile_capability_contacts
        MobileCapability.HEALTH -> R.string.parity_mobile_capability_health
        MobileCapability.FILES -> R.string.parity_mobile_capability_files
        MobileCapability.NOTIFICATIONS -> R.string.parity_mobile_capability_notifications
        MobileCapability.DEVICE_EXECUTION -> R.string.parity_mobile_capability_device_execution
    }

internal fun localizedCapabilityLabel(
    context: Context,
    capability: MobileCapability,
    locale: HermesLocale,
): String = context.forHermesLocale(locale).resources.getString(mobileCapabilityLabelRes(capability))

@StringRes
internal fun mobileExecutionStatusLabelRes(status: MobileExecutionStatus): Int =
    when (status) {
        MobileExecutionStatus.QUEUED -> R.string.parity_mobile_status_queued
        MobileExecutionStatus.AWAITING_CONFIRMATION -> R.string.parity_mobile_status_awaiting_confirmation
        MobileExecutionStatus.RUNNING -> R.string.parity_mobile_status_running
        MobileExecutionStatus.SUCCEEDED -> R.string.parity_mobile_status_succeeded
        MobileExecutionStatus.FAILED -> R.string.parity_mobile_status_failed
        MobileExecutionStatus.DENIED -> R.string.parity_mobile_status_denied
        MobileExecutionStatus.CANCELLED_BY_REVOCATION -> R.string.parity_mobile_status_cancelled_by_revocation
        MobileExecutionStatus.CANCELLED_BY_USER -> R.string.parity_mobile_status_cancelled_by_user
        MobileExecutionStatus.TIMED_OUT -> R.string.parity_mobile_status_timed_out
    }

internal fun localizedExecutionStatusLabel(
    context: Context,
    status: MobileExecutionStatus,
    locale: HermesLocale,
): String = context.forHermesLocale(locale).resources.getString(mobileExecutionStatusLabelRes(status))

@StringRes
internal fun mobileOperationLabelRes(operation: String): Int? =
    when (operation.trim().lowercase(Locale.ROOT)) {
        "calendar.events", "phone_calendar.list" -> R.string.parity_mobile_op_view_calendar
        "calendar.create", "phone_calendar.create" -> R.string.parity_mobile_op_create_event
        "phone_calendar.list_calendars" -> R.string.parity_mobile_op_list_calendars
        "phone_calendar.find" -> R.string.parity_mobile_op_find_events
        "phone_calendar.reschedule" -> R.string.parity_mobile_op_reschedule_event
        "phone_calendar.update" -> R.string.parity_mobile_op_update_event
        "phone_calendar.delete" -> R.string.parity_mobile_op_delete_event
        "reminders.list" -> R.string.parity_mobile_op_list_reminders
        "reminders.create" -> R.string.parity_mobile_op_create_reminder
        "reminders.complete" -> R.string.parity_mobile_op_complete_reminder
        "reminders.update" -> R.string.parity_mobile_op_update_reminder
        "alarms.list" -> R.string.parity_mobile_op_list_alarms
        "alarms.create" -> R.string.parity_mobile_op_create_alarm
        "alarms.cancel" -> R.string.parity_mobile_op_cancel_alarm
        "timers.start" -> R.string.parity_mobile_op_start_timer
        "location.current" -> R.string.parity_mobile_op_read_location
        "contacts.search" -> R.string.parity_mobile_op_search_contacts
        "health.summary" -> R.string.parity_mobile_op_read_health
        "health.log" -> R.string.parity_mobile_op_log_health
        else -> null
    }

internal fun localizedMobileOperation(
    context: Context,
    operation: String,
    locale: HermesLocale,
): String {
    val resId =
        mobileOperationLabelRes(operation)
            ?: connectorOperationCapability(operation)?.let(::mobileCapabilityLabelRes)
            ?: R.string.parity_mobile_op_generic
    return context.forHermesLocale(locale).resources.getString(resId)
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
    val capabilityLabel = stringResource(mobileCapabilityLabelRes(latest.capability))
    val statusLabel = stringResource(mobileExecutionStatusLabelRes(latest.status))
    val latestOpRes =
        mobileOperationLabelRes(latest.actionName)
            ?: connectorOperationCapability(latest.actionName)?.let(::mobileCapabilityLabelRes)
            ?: R.string.parity_mobile_op_generic
    val latestOpLabel = stringResource(latestOpRes)
    val openPolicyLabel = stringResource(R.string.parity_mobile_live_banner_open_grants)
    val stopLabel = stringResource(R.string.parity_phone_control_stop)
    val stopDescription =
        stringResource(
            R.string.parity_mobile_live_banner_stop_desc,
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
    val context = LocalContext.current
    val locale = LocalHermesLocale.current
    val configuration = LocalConfiguration.current
    val labels =
        remember(context, locale, configuration) {
            locale.mobileGrantLabels(context)
        }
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
        SettingsSectionHeader(labels.ledgerHeader(displayed.size, filtered.size))
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (option in LedgerFilter.entries) {
                HermesFilterChip(
                    label = labels.ledgerFilterLabel(option.name),
                    selected = filter == option,
                    onClick = { filter = option },
                )
            }
        }
        if (displayed.isEmpty()) {
            Text(
                labels.ledgerEmpty,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        } else {
            SettingsSegmentedGroup {
                displayed.forEachIndexed { idx, entry ->
                    val mode = if (entry.autonomous) labels.autoExecuteShort else labels.confirmExecuteShort
                    val timeText = formatLedgerTimestamp(entry.startedAtWallMs)
                    val statusText = stringResource(mobileExecutionStatusLabelRes(entry.status))
                    val detail =
                        buildString {
                            append("$timeText · $mode · $statusText")
                            if (entry.scopeSummary.isNotBlank()) append(" · ${entry.scopeSummary}")
                            if (entry.summary.isNotBlank()) append("\n${entry.summary}")
                            entry.error?.takeIf { it.isNotBlank() }?.let { append("\n$it") }
                        }
                    val opRes =
                        mobileOperationLabelRes(entry.actionName)
                            ?: connectorOperationCapability(entry.actionName)?.let(::mobileCapabilityLabelRes)
                            ?: R.string.parity_mobile_op_generic
                    val opLabel = stringResource(opRes)
                    val capLabel = stringResource(mobileCapabilityLabelRes(entry.capability))
                    ProfileSettingsRow(
                        title = "$capLabel · $opLabel",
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
                                                contentDescription = labels.ledgerStopDesc(capLabel, opLabel)
                                            },
                                    ) { Text(labels.ledgerStop) }
                                }
                                if (entry.grantId != null || !entry.status.terminal) {
                                    TextButton(
                                        onClick = { onRevokeEntryGrant(entry) },
                                        modifier =
                                            Modifier.semantics {
                                                contentDescription = labels.ledgerRevokeDesc(capLabel, opLabel)
                                            },
                                    ) { Text(labels.ledgerRevoke) }
                                }
                            }
                        },
                    )
                }
            }
            if (hasMore) {
                HermesButton(
                    text = labels.ledgerLoadMore(filtered.size - displayed.size),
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
    val editorContext = LocalContext.current
    val editorLocale = LocalHermesLocale.current
    val editorConfiguration = LocalConfiguration.current
    val labels =
        remember(editorContext, editorLocale, editorConfiguration) {
            editorLocale.mobileGrantLabels(editorContext)
        }
    val unnamedCalendarLabel =
        remember(editorContext, editorLocale, editorConfiguration) {
            editorContext.forHermesLocale(editorLocale).getString(R.string.grants_calendar_unnamed)
        }
    val capDisplayLabel = stringResource(mobileCapabilityLabelRes(capability))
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
                    text = labels.done,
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
                ?: defaultInitialCalendarSelection(resolvedCalendars, unnamedCalendarLabel),
        )
    }
    LaunchedEffect(seed, resolvedCalendars, unnamedCalendarLabel) {
        if (seed?.dataScope?.calendarIds.isNullOrEmpty() &&
            !calendarSelectionTouched &&
            selectedCalendarIds.isEmpty()
        ) {
            val defaults = defaultInitialCalendarSelection(resolvedCalendars, unnamedCalendarLabel)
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
            if (fileTier != FileAccessTier.ALL_FILES) {
                fileTier = FileAccessTier.SPECIFIC_FOLDERS
            }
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
        selectedCalendarIds = defaultInitialCalendarSelection(resolvedCalendars, unnamedCalendarLabel)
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
                    if (fileTier != FileAccessTier.ALL_FILES) {
                        fileTier = FileAccessTier.SPECIFIC_FOLDERS
                    }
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
    val permissionLocale = LocalHermesLocale.current
    val permissionConfiguration = LocalConfiguration.current
    val permissionResources =
        remember(permissionDialogContext, permissionLocale, permissionConfiguration) {
            permissionDialogContext.forHermesLocale(permissionLocale).resources
        }
    val distributionChannel =
        remember(permissionDialogContext, capability) {
            if (capability == MobileCapability.FILES) {
                detectStorageDistributionChannel(permissionDialogContext)
            } else {
                StorageDistributionChannel.UNKNOWN_OR_RESTRICTED
            }
        }
    val channelGuidance = remember(distributionChannel) { storageChannelGuidance(distributionChannel) }
    val rootsToCheckWrite =
        when {
            capability != MobileCapability.FILES -> emptySet()
            fileTier == FileAccessTier.ALL_FILES -> allAvailableFolderRoots.toSet()
            else -> selectedFileRoots
        }
    val nonWritableFolderLabels =
        remember(capability, rootsToCheckWrite, activePermissionSnapshot, permissionResources) {
            if (rootsToCheckWrite.isNotEmpty()) {
                val writableUris =
                    runCatching {
                        permissionDialogContext.contentResolver.persistedUriPermissions
                            .filter { it.isReadPermission && it.isWritePermission }
                            .mapTo(mutableSetOf()) { it.uri.toString() }
                    }.getOrNull()
                missingWritableFolderLabels(rootsToCheckWrite, writableUris, permissionResources)
            } else {
                emptyList()
            }
        }
    val selectedFolderWritable = nonWritableFolderLabels.isEmpty()
    val healthBackground =
        if (capability == MobileCapability.HEALTH) {
            healthBackgroundOption(selectedOps, activePermissionSnapshot, permissionLocale, permissionDialogContext)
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
            permissionDialogContext,
            permissionLocale,
            editorConfiguration,
            capability,
            duration,
            selectedOps,
            workingScope,
            backgroundChecked,
            activePermissionSnapshot,
            allAvailableFolderRoots.size,
            selectedFolderWritable,
            nonWritableFolderLabels,
            channelGuidance.allFilesAccessAllowed,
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
                    context = permissionDialogContext,
                    availableFolderRootsCount = allAvailableFolderRoots.size,
                    selectedFolderWritable = selectedFolderWritable,
                    nonWritableFolderLabels = nonWritableFolderLabels,
                    allFilesAccessAllowed = channelGuidance.allFilesAccessAllowed,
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
                    (fileTier != FileAccessTier.SPECIFIC_FOLDERS || selectedFileRoots.isNotEmpty()) &&
                    (fileTier != FileAccessTier.ALL_FILES || channelGuidance.allFilesAccessAllowed)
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
                text = labels.configureGrantTitle(capDisplayLabel),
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
                        text = labels.unavailableCapabilityNotice,
                        tone = HermesBadgeTone.Warning,
                    )
                } else {
                    when (capAvailability) {
                        CapabilityAvailabilityState.READ_ONLY_V202 ->
                            SettingsNoticeCard(
                                text = labels.serverReadOnlySyncNotice,
                                tone = HermesBadgeTone.Warning,
                            )
                        CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE ->
                            SettingsNoticeCard(
                                text = labels.serverNoSyncSaveLocalNotice,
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
                    Text(labels.durationHeading, style = MaterialTheme.typography.labelLarge)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for (option in selectableDurations) {
                            val enabled = option != MobileGrantDuration.DURING_TASK || canUseDuringTask
                            HermesFilterChip(
                                label = labels.durationLabel(option),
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
                            text = labels.deviceNoOnceNotice,
                            tone = HermesBadgeTone.Warning,
                        )
                    }
                    if (duration == MobileGrantDuration.DURING_TASK && !canUseDuringTask) {
                        SettingsNoticeCard(
                            text = labels.duringTaskUnavailableNotice,
                            tone = HermesBadgeTone.Warning,
                        )
                    }
                    if (duration == MobileGrantDuration.DENY) {
                        SettingsNoticeCard(
                            text = labels.denyAllRequestsNotice(capDisplayLabel),
                            tone = HermesBadgeTone.Warning,
                        )
                    }

                    if (duration == MobileGrantDuration.TIMED_CUSTOM) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (minutes in customDurationPresetsMinutes) {
                                HermesFilterChip(
                                    label = labels.presetMinutesLabel(minutes),
                                    selected = parsedCustomMinutes == minutes,
                                    onClick = { customMinutesText = minutes.toString() },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = customMinutesText,
                            onValueChange = { value -> customMinutesText = value.filter { it.isDigit() } },
                            label = { Text(labels.customDurationLabel) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (duration != MobileGrantDuration.DENY) {
                        Text(labels.confirmationHeading, style = MaterialTheme.typography.labelLarge)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (mode in MobileConfirmationMode.entries) {
                                HermesFilterChip(
                                    label = labels.confirmationModeLabel(mode),
                                    selected = confirmationMode == mode,
                                    onClick = { confirmationMode = mode },
                                )
                            }
                        }

                        Text(labels.allowedOperationsHeading, style = MaterialTheme.typography.labelLarge)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (op in supportedOps) {
                                val checked = op in selectedOps
                                HermesFilterChip(
                                    label = operationLabelFor(capability, op, editorLocale, editorContext),
                                    selected = checked,
                                    onClick = {
                                        selectedOps = if (checked) selectedOps - op else selectedOps + op
                                    },
                                )
                            }
                        }

                        if (seed?.hasLegacyUnsupportedOperationsOnly(localCalendarHandlerEnabled) == true && selectedOps.isEmpty()) {
                            SettingsNoticeCard(
                                text = labels.legacyOpsOnlyNotice,
                                tone = HermesBadgeTone.Warning,
                            )
                        }

                        if (confirmationMode == MobileConfirmationMode.AUTO_IN_SCOPE &&
                            MobileOperationType.DELETE in selectedOps
                        ) {
                            val isReminderCancel = capability == MobileCapability.REMINDERS
                            ProfileSettingSwitch(
                                title =
                                    if (isReminderCancel) {
                                        labels.confirmReminderCancelSeparately
                                    } else {
                                        labels.confirmDeleteSeparately
                                    },
                                checked = deleteAlwaysAskOverride,
                                onCheckedChange = { deleteAlwaysAskOverride = it },
                            )
                            if (!deleteAlwaysAskOverride) {
                                SettingsNoticeCard(
                                    text =
                                        if (isReminderCancel) {
                                            labels.autoReminderCancelNotice
                                        } else {
                                            labels.autoDeleteNotice
                                        },
                                    tone = HermesBadgeTone.Warning,
                                )
                            }
                        }

                        Text(labels.scopeHeading, style = MaterialTheme.typography.labelLarge)
                        when (capability) {
                            MobileCapability.CALENDAR -> {
                                ProfileSettingSwitch(
                                    title = labels.allowAllVisibleCalendars,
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
                                                val baseLabel = labels.calendarTargetLabel(cal, resolvedCalendars)
                                                val chipLabel =
                                                    if (cal.writable) {
                                                        baseLabel
                                                    } else {
                                                        labels.readOnlySuffix(baseLabel)
                                                    }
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
                                            labels.grantCalendarReadFirstHint,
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
                                        text = labels.selectedCalendarsReadOnlyNotice,
                                        tone = HermesBadgeTone.Warning,
                                    )
                                    val firstWritable = resolvedCalendars.firstOrNull { it.writable }
                                    if (firstWritable != null) {
                                        val label = labels.calendarTargetLabel(firstWritable, resolvedCalendars)
                                        HermesButton(
                                            text = labels.switchToWritableCalendar(label),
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
                                            text = labels.noWritableCalendarNotice,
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
                                            label = labels.calendarDetailLabel(level),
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
                                            label = labels.locationPrecisionLabel(precision),
                                            selected = locationPrecision == precision,
                                            onClick = { locationPrecision = precision },
                                        )
                                    }
                                }
                            }
                            MobileCapability.REMINDERS -> {
                                ProfileSettingSwitch(
                                    title = labels.allowRecurringReminders,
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
                                            label = labels.contactFieldLabel(field),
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
                                            labels.healthReadHeader(
                                                selectedHealthRead.size,
                                                ANDROID_HEALTH_CONNECT_METRICS.size,
                                            ),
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
                                            Text(
                                                if (selectedHealthRead.size == ANDROID_HEALTH_CONNECT_METRICS.size) {
                                                    labels.clearAll
                                                } else {
                                                    labels.selectAll
                                                },
                                            )
                                        }
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        for (metric in ANDROID_HEALTH_CONNECT_METRICS.sorted()) {
                                            HermesFilterChip(
                                                label = labels.healthMetricLabel(metric),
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
                                            labels.healthWriteHeader(
                                                selectedHealthWrite.size,
                                                UPSTREAM_HEALTH_WRITE_METRICS.size,
                                            ),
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
                                            Text(
                                                if (selectedHealthWrite.size == UPSTREAM_HEALTH_WRITE_METRICS.size) {
                                                    labels.clearAll
                                                } else {
                                                    labels.selectAll
                                                },
                                            )
                                        }
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        for (metric in UPSTREAM_HEALTH_WRITE_METRICS.sorted()) {
                                            HermesFilterChip(
                                                label = labels.healthMetricLabel(metric),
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
                                val fileTiers =
                                    buildList {
                                        add(FileAccessTier.DENIED)
                                        add(FileAccessTier.SPECIFIC_FOLDERS)
                                        if (channelGuidance.allFilesAccessAllowed ||
                                            seed?.dataScope?.fileAccessTier == FileAccessTier.ALL_FILES ||
                                            fileTier == FileAccessTier.ALL_FILES
                                        ) {
                                            add(FileAccessTier.ALL_FILES)
                                        }
                                    }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    for (tier in fileTiers) {
                                        HermesFilterChip(
                                            label = labels.fileAccessTierLabel(tier),
                                            selected = fileTier == tier,
                                            onClick = { fileTier = tier },
                                        )
                                    }
                                }
                                if (fileTier == FileAccessTier.SPECIFIC_FOLDERS || fileTier == FileAccessTier.ALL_FILES) {
                                    if (fileTier == FileAccessTier.ALL_FILES && !channelGuidance.allFilesAccessAllowed) {
                                        SettingsNoticeCard(
                                            text = channelGuidance.explanation,
                                            tone = HermesBadgeTone.Warning,
                                        )
                                    }
                                    if (allAvailableFolderRoots.isNotEmpty()) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            for (root in allAvailableFolderRoots) {
                                                val baseName = formatSafFolderLabel(root, permissionResources)
                                                val chipLabel =
                                                    if (root in persistedWrites) {
                                                        baseName
                                                    } else {
                                                        labels.readOnlySuffix(baseName)
                                                    }
                                                HermesFilterChip(
                                                    label = chipLabel,
                                                    selected =
                                                        if (fileTier == FileAccessTier.ALL_FILES) {
                                                            true
                                                        } else {
                                                            root in selectedFileRoots
                                                        },
                                                    enabled = fileTier == FileAccessTier.SPECIFIC_FOLDERS,
                                                    onClick = {
                                                        if (fileTier == FileAccessTier.SPECIFIC_FOLDERS) {
                                                            selectedFileRoots =
                                                                if (root in selectedFileRoots) {
                                                                    selectedFileRoots - root
                                                                } else {
                                                                    selectedFileRoots + root
                                                                }
                                                        }
                                                    },
                                                )
                                            }
                                        }
                                    }
                                    HermesButton(
                                        text = labels.addOrChangeFolder,
                                        onClick = {
                                            dispatchPermissionAction(
                                                GrantPermissionItem(
                                                    id = "files.pick_folder",
                                                    title = labels.pickFolderTitle,
                                                    state = RuntimePermissionState.NOT_REQUESTED,
                                                    statusLabel = labels.pickFolderStatus,
                                                    detail = labels.pickFolderDetail,
                                                    actionLabel = labels.addOrChangeFolder,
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
                                        capability == MobileCapability.FILES &&
                                            (fileTier == FileAccessTier.SPECIFIC_FOLDERS || fileTier == FileAccessTier.ALL_FILES),
                                ),
                        )

                        if (bgPolicy.supportsBackground) {
                            val canEnable = healthBackground?.canEnable != false
                            val health = healthBackground != null
                            Text(
                                labels.backgroundHeading,
                                style = MaterialTheme.typography.labelLarge,
                            )
                            GrantPolicyToggleRow(
                                title = labels.allowBackground,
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
                                title = labels.allowScreenLocked,
                                checked = lockToggleEnabled && lockedChecked,
                                enabled = lockToggleEnabled,
                                supporting =
                                    when {
                                        !bgPolicy.supportsScreenLocked -> bgPolicy.lockScreenNote
                                        !canEnable -> ""
                                        !backgroundChecked && health ->
                                            stringResource(R.string.grants_health_require_background_first)
                                        !backgroundChecked -> labels.requireBackgroundFirst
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
                        text = labels.revoke,
                        onClick = onRevoke,
                        style = HermesButtonStyle.Danger,
                        modifier = Modifier.weight(1f),
                    )
                }
                HermesButton(
                    text = labels.cancel,
                    onClick = handleDismiss,
                    style = HermesButtonStyle.Tonal,
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = labels.saveGrant,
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
