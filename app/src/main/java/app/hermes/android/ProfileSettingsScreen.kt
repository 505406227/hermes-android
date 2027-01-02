package app.hermes.android

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermes.android.designsystem.HermesSegmentedControl
import app.hermes.android.designsystem.HermesShimmerCard
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.hermesChevron
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun HermesWorkspace.Settings.startPage(): String =
    when {
        openBot ||
            initialSection == ConsolidatedSettingsSection.PROFILE ||
            initialSection == ConsolidatedSettingsSection.MANAGED_PROFILE -> "bot"
        initialSection == ConsolidatedSettingsSection.SERVER_ACCOUNT -> "servers"
        initialSection == ConsolidatedSettingsSection.SESSION_MAINTENANCE -> "conversations"
        initialSection == ConsolidatedSettingsSection.BOT_AND_CAPABILITIES -> "capabilities"
        initialSection == ConsolidatedSettingsSection.VOICE_AND_LISTENING -> "voice"
        initialSection == ConsolidatedSettingsSection.APPEARANCE -> "appearance"
        initialSection == ConsolidatedSettingsSection.PHONE_EXPERIENCE -> "assist"
        else -> ""
    }

internal enum class ConsolidatedSettingsSection(
    val title: String,
) {
    SERVER_ACCOUNT("服务器与账号"),
    BOT_AND_CAPABILITIES("Bot 与能力"),
    PROFILE("Bot 资料"),
    MANAGED_PROFILE("Bot 管理"),
    APPEARANCE("外观与主题"),
    VOICE_AND_LISTENING("语音与朗读"),
    PHONE_EXPERIENCE("手机体验"),
    SESSION_MAINTENANCE("会话整理"),
}

@Immutable
internal data class SettingsServerEntry(
    val originKey: String,
    val name: String,
    val address: String,
    val health: ServerHealthSnapshot? = null,
    val isCurrent: Boolean = false,
    val signedIn: Boolean = false,
    val accountLabel: String? = null,
    val accountSubLabel: String? = null,
    val authProviders: List<DashboardAuthProviderOption> = emptyList(),
    val discoveryPending: Boolean = false,
    val discoveryError: String? = null,
    val lastProvider: String? = null,
    val checkingLogin: Boolean = false,
    val healthCheck: ServerCheck = ServerCheck(),
    val discoveryChecked: Boolean = false,
    val isLocal: Boolean = false,
    val loginCheck: ServerCheck = ServerCheck(),
)

// Never decrypt a saved credential while drawing a row. Store only presence, scoped
// to the current account, saved origins and credential revision.
@Composable
internal fun rememberServerLogins(
    dashboard: DashboardSessions,
    active: String,
    auth: Int,
    visible: Boolean,
): Set<String>? {
    val servers = dashboard.servers
    val revision = dashboard.credentialRevision
    var present by remember(dashboard, active, auth, revision, servers) { mutableStateOf<Set<String>?>(null) }
    LaunchedEffect(dashboard, active, auth, revision, servers, visible) {
        if (!visible || present != null) return@LaunchedEffect
        val other = servers.filter { it.originKey != active }
        val saved =
            withContext(Dispatchers.IO) {
                other.filter { dashboard.savedServerCredentialUserId(it) != null }.mapTo(mutableSetOf()) { it.originKey }
            }
        if (revision == dashboard.credentialRevision && servers == dashboard.servers) {
            present = saved + active
        }
    }
    return present
}

internal enum class InlineLoginButtonPhase {
    IDLE,
    SIGNING_IN,
    SIGNED_IN,
    FAILED,
}

internal fun inlineLoginButtonLabel(
    phase: InlineLoginButtonPhase,
    defaultLabel: String,
): String =
    when (phase) {
        InlineLoginButtonPhase.IDLE -> defaultLabel
        InlineLoginButtonPhase.SIGNING_IN -> "登录中…"
        InlineLoginButtonPhase.SIGNED_IN -> "已登录"
        InlineLoginButtonPhase.FAILED -> "重试登录"
    }

internal fun resolveCloudMachineActionableServer(machine: CloudMachineItem): DashboardServer? {
    if (machine.asleep || machine.isSelf || machine.missing || machine.disconnected || machine.account?.canConnect == false) return null
    if (!machine.status.equals("running", ignoreCase = true)) return null
    val rawUrl = machine.dashboardUrl?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return (parseDashboardServer(rawUrl) as? DashboardServerInput.Valid)?.server
}

internal fun resolvePasswordAuthProvider(providers: List<DashboardAuthProviderOption>): DashboardAuthProviderOption? =
    providers.firstOrNull {
        it.supportsPassword &&
            it.name !in setOf("nous", "session-token", "current") &&
            nativeProfileName.matches(it.name)
    }

internal fun shouldShowCloudDiscoveryRow(cloudMachines: CloudMachinesSnapshot): Boolean =
    cloudMachines.supported || cloudMachines.machines.isNotEmpty()

internal fun shouldShowBottomSignOutRow(
    serverEntries: List<SettingsServerEntry>,
    expandedServerKey: String?,
): Boolean {
    if (serverEntries.isEmpty() || expandedServerKey == null) return true
    val expandedIsCurrent = serverEntries.any { it.originKey == expandedServerKey && it.isCurrent }
    return !expandedIsCurrent
}

internal fun resolveConsolidatedServerEntries(
    savedServers: List<SettingsServerEntry>,
    serverAddress: String?,
    connectionStatus: ServerHealthState?,
    accountInfo: AuthAccountInfo?,
): List<SettingsServerEntry> {
    if (savedServers.isNotEmpty()) return savedServers
    val address = serverAddress?.trim()?.takeIf(String::isNotEmpty) ?: return emptyList()
    val account = accountInfo?.takeIf { it.authenticated }
    val subLabel =
        account?.let {
            listOfNotNull(it.email, it.subject)
                .filter { value -> value.isNotBlank() && value != it.primaryLabel }
                .distinct()
                .joinToString(" · ")
        }
    return listOf(
        SettingsServerEntry(
            originKey = address,
            name = address.removePrefix("https://"),
            address = address,
            health = connectionStatus?.let { ServerHealthSnapshot(originKey = address, state = it) },
            isCurrent = true,
            signedIn = account != null,
            accountLabel = account?.primaryLabel ?: if (account != null) "已登录账号" else null,
            accountSubLabel = subLabel?.takeIf(String::isNotBlank),
        ),
    )
}

internal val LocalAgentDistributionClient =
    staticCompositionLocalOf<AgentDistributionClient?> { null }

internal val LocalBotProfileClient =
    staticCompositionLocalOf<BotProfileClient?> { null }

internal val LocalAgentQuickPanelActions =
    staticCompositionLocalOf<AgentQuickPanelNavigationActions?> { null }

internal typealias AgentArchiveSink = (fileName: String, mimeType: String, bytes: ByteArray) -> Unit

internal fun resolveArchiveSink(
    explicit: AgentArchiveSink?,
    standard: AgentArchiveSink?,
): AgentArchiveSink? = explicit ?: standard

@Immutable
internal data class ResolvedBotManagementCallbacks(
    val actions: AgentQuickPanelNavigationActions,
    val onSaveExportedArchive: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)?,
)

internal fun sanitizeExportArchiveFileName(
    rawFileName: String,
    mimeType: String = "application/gzip",
): String {
    val isYaml = mimeType.contains("yaml", ignoreCase = true)
    val defaultSuffix = if (isYaml) ".yaml" else ".tar.gz"
    val fallback = if (isYaml) "distribution.yaml" else "agent-export.tar.gz"
    val leaf =
        rawFileName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
    val cleaned =
        buildString {
            for (ch in leaf) {
                when {
                    ch.code < 0x20 || ch == '\u007f' -> Unit
                    ch in "<>:\"|?*" -> append('-')
                    ch.isWhitespace() -> append('-')
                    else -> append(ch)
                }
            }
        }.replace("..", ".")
            .trimStart('.', '-')
            .trimEnd('-')
    if (cleaned.isEmpty()) return fallback
    val lower = cleaned.lowercase()
    val hasAllowedExt =
        if (isYaml) {
            lower.endsWith(".yaml") || lower.endsWith(".yml")
        } else {
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") || lower.endsWith(".gz")
        }
    val withExt = if (hasAllowedExt) cleaned else "$cleaned$defaultSuffix"
    if (withExt.length <= 96) return withExt
    val suffix =
        when {
            lower.endsWith(".tar.gz") -> ".tar.gz"
            lower.endsWith(".yaml") -> ".yaml"
            lower.endsWith(".yml") -> ".yml"
            lower.endsWith(".tgz") -> ".tgz"
            lower.endsWith(".gz") -> ".gz"
            else -> defaultSuffix
        }
    val stem = withExt.removeSuffix(suffix).take((96 - suffix.length).coerceAtLeast(1)).trimEnd('-', '.')
    return (stem.ifEmpty { "agent-export" }) + suffix
}

internal fun saveAgentArchiveBytesToUri(
    context: Context,
    uri: Uri,
    bytes: ByteArray,
    allowed: DeliveryPermission = { true },
): Result<Int> =
    runCatching {
        check(allowed() && uri.scheme == "content")
        context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
            var offset = 0
            while (offset < bytes.size) {
                check(allowed())
                val count = minOf(32 * 1024, bytes.size - offset)
                out.write(bytes, offset, count)
                offset += count
            }
            out.flush()
        } ?: error("无法打开所选目标文件")
        check(allowed())
        bytes.size
    }

internal fun resolveBotManagementCallbacks(
    quickActions: AgentQuickPanelNavigationActions?,
    explicitOnOpenTasks: AgentPanelAction? = null,
    explicitOnOpenMemory: AgentPanelAction? = null,
    explicitOnOpenStats: AgentPanelAction? = null,
    explicitOnSaveExportedArchive: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)? = null,
    defaultOnNewChat: AgentPanelAction? = null,
    defaultOnSwitchModel: AgentPanelAction? = null,
    defaultOnOpenMemory: AgentPanelAction? = null,
    defaultOnOpenCapabilities: AgentPanelAction? = null,
    defaultOnOpenStats: AgentPanelAction? = null,
    defaultOnSaveExportedArchive: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)? = null,
): ResolvedBotManagementCallbacks =
    ResolvedBotManagementCallbacks(
        actions =
            (quickActions ?: AgentQuickPanelNavigationActions()).copy(
                onNewChat = quickActions?.onNewChat ?: defaultOnNewChat,
                onSwitchModel = quickActions?.onSwitchModel ?: defaultOnSwitchModel,
                onOpenTasks = explicitOnOpenTasks ?: quickActions?.onOpenTasks,
                onOpenMemory = explicitOnOpenMemory ?: quickActions?.onOpenMemory ?: defaultOnOpenMemory,
                onOpenCapabilities = quickActions?.onOpenCapabilities ?: defaultOnOpenCapabilities,
                onOpenStats = explicitOnOpenStats ?: quickActions?.onOpenStats ?: defaultOnOpenStats,
            ),
        onSaveExportedArchive = resolveArchiveSink(explicitOnSaveExportedArchive, defaultOnSaveExportedArchive),
    )

@Composable
internal fun ProfileSettingsScreen(
    store: BotProfileStore,
    profile: String?,
    preferences: BotProfilePreferences,
    onBack: () -> Unit,
    onSignOut: () -> Unit,
    onProfileChanged: () -> Unit = {},
    themePreferences: HermesThemePreferences? = LocalHermesThemePreferences.current,
    accountInfo: AuthAccountInfo? = null,
    chatContract: NativeChatContract? = null,
    snapshotProfile: String? = null,
    capabilitySnapshot: ProfileCapabilitySnapshot? = null,
    onRefreshCapabilities: ((profile: String, manual: Boolean) -> Unit)? = null,
    onSkillsChanged: ((String) -> Unit)? = null,
    onSelectedProfileChange: ((String?) -> Unit)? = null,
    serverAddress: String? = null,
    connectionStatus: ServerHealthState? = null,
    onSwitchServer: (() -> Unit)? = null,
    onClaimLegacy: (() -> Unit)? = null,
    modelCatalog: ModelCatalogSnapshot? = null,
    modelCatalogLoading: Boolean = false,
    modelCatalogError: String? = null,
    modelCatalogWatch: ModelCatalogWatch? = null,
    onReloadModelCatalog: ((String) -> Unit)? = null,
    initialExpandedSection: ConsolidatedSettingsSection? = null,
    serverToLogin: String? = null,
    onRenameServer: ((String, String) -> Boolean)? = null,
    onSignOutSaved: ((String) -> Unit)? = null,
    onCheckServer: ((String) -> Unit)? = null,
    onOpenServers: (() -> Unit)? = null,
    onDiscoverLogin: ((String) -> Unit)? = null,
    savedServers: List<SettingsServerEntry> = emptyList(),
    onSelectSavedServer: ((String) -> Unit)? = null,
    serverNotice: String? = null,
    botCreator: DashboardBotCreator? = null,
    onRetryDiscovery: ((String) -> Unit)? = null,
    onAddServer: (suspend (DashboardServer) -> Result<Unit>)? = null,
    onRemoveServer: ((String) -> Unit)? = null,
    onStartNousLogin: (suspend (String) -> Result<Unit>)? = null,
    onPasswordLogin: (suspend (originKey: String, provider: String, username: String, password: CharArray) -> Result<Unit>)? = null,
    cloudMachines: CloudMachinesSnapshot = CloudMachinesSnapshot(),
    cloudDiscoveryChecked: Boolean = true,
    onOpenCloudMachines: (() -> Unit)? = null,
    onRefreshCloudMachines: (() -> Unit)? = null,
    onAddCloudMachineServer: ((DashboardServer) -> Unit)? = null,
    voiceOwner: String? = null,
    serverTtsSupported: Boolean = false,
    onOpenListeningQueue: (() -> Unit)? = null,
    listeningQueueCount: Int = 0,
    onStartMultiSelectDelete: (() -> Unit)? = null,
    cleanupTarget: EmptySessionTarget? = null,
    onCountEmptySessions: (suspend (EmptySessionTarget) -> Result<Int>)? = null,
    onDeleteEmptySessions: (suspend (EmptySessionTarget, Int) -> Result<Int>)? = null,
    openBot: Boolean = false,
    usageMode: UsageMode = UsageMode.Standard,
    onUsageMode: ((UsageMode) -> Unit)? = null,
    managementPage: MutableState<String>? = null,
    onOpenModule: ((ParityRoute) -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
    analyticsOwner: AnalyticsOwner? = null,
    usage: AnalyticsReads? = null,
    onUnauthorized: (Int) -> Unit = {},
    onOpenArchive: (() -> Unit)? = null,
    homeScroll: ScrollState = rememberScrollState(),
    storage: StorageAccess? = null,
    onMessageBot: ((String, Boolean) -> Unit)? = null,
    creationModels: ((String) -> BotCreationCatalog)? = null,
    distributionClient: AgentDistributionClient? = LocalAgentDistributionClient.current,
    profileClient: BotProfileClient? = LocalBotProfileClient.current,
    onOpenAgentTasks: AgentPanelAction? = null,
    onOpenAgentMemory: AgentPanelAction? = null,
    initialBotField: BotProfileField? = null,
    onOpenAgentStats: AgentPanelAction? = null,
    phoneControlProfile: String? = null,
    phoneControlSlot: (@Composable (index: Int, count: Int) -> Unit)? = null,
    keepAwakeController: KeepAwakeController? = null,
    keepAwakePolicyStore: KeepAwakePolicyStore? = null,
    isLocalPhoneServer: Boolean = false,
) {
    val haptics = LocalHapticFeedback.current
    val localMemoryClient = LocalMemoryEditorClient.current
    val phoneApi = LocalPhoneApi.current?.takeIf { it.phone?.identity != null }
    val quickPanelActions = LocalAgentQuickPanelActions.current
    val reducedMotion = rememberReducedMotion()
    val expandEnter = if (reducedMotion) EnterTransition.None else fadeIn(tween(160)) + expandVertically(tween(160))
    val expandExit = if (reducedMotion) ExitTransition.None else fadeOut(tween(140)) + shrinkVertically(tween(140))
    val openServers = initialExpandedSection == ConsolidatedSettingsSection.SERVER_ACCOUNT
    val destination: MutableState<String> =
        managementPage ?: rememberSaveable(preferences, openBot, initialExpandedSection, serverToLogin) {
            mutableStateOf(HermesWorkspace.Settings(profile, initialExpandedSection, openBot).startPage())
        }
    var page by destination
    var selectedProfile by rememberSaveable(preferences, profile, initialBotField) { mutableStateOf(profile) }
    var selectedField by rememberSaveable(preferences, profile, initialBotField) { mutableStateOf(initialBotField) }
    var fromManagement by rememberSaveable(preferences, profile, initialBotField) {
        mutableStateOf(initialExpandedSection == ConsolidatedSettingsSection.MANAGED_PROFILE)
    }
    var initialDefault by rememberSaveable(preferences) { mutableStateOf(store.directory?.defaultProfile) }

    val serverEntries =
        remember(savedServers, serverAddress, connectionStatus, accountInfo) {
            resolveConsolidatedServerEntries(savedServers, serverAddress, connectionStatus, accountInfo)
        }
    var expandedServerKey by rememberSaveable(preferences, initialExpandedSection, serverToLogin) {
        mutableStateOf(serverToLogin)
    }
    var useServer by remember(preferences, serverToLogin) { mutableStateOf(serverToLogin) }
    var editingServer by remember { mutableStateOf<SettingsServerEntry?>(null) }
    var signingOut by remember { mutableStateOf<SettingsServerEntry?>(null) }
    var cloudExpanded by rememberSaveable(preferences) { mutableStateOf(false) }
    val childStates = rememberSaveableStateHolder()
    var showAddServerDialog by remember { mutableStateOf(false) }
    var suggestedHttps by remember { mutableStateOf("") }
    var pendingRemoveServer by remember { mutableStateOf<SettingsServerEntry?>(null) }

    val primary = store.directory?.defaultProfile
    LaunchedEffect(primary) { if (initialDefault == null) initialDefault = primary }
    val activeProfile = selectedProfile ?: initialDefault
    // The first roster may fill in both a missing profile and its initial grant. Bind that
    // first profile to the existing overview, then reset navigation on actual changes.
    var firstOverviewProfile by rememberSaveable(preferences, store) { mutableStateOf(activeProfile) }
    LaunchedEffect(activeProfile) {
        if (firstOverviewProfile == null) firstOverviewProfile = activeProfile
    }
    val profileKey = if (firstOverviewProfile == null || firstOverviewProfile == activeProfile) null else activeProfile.orEmpty()
    val overviewGrant = activeProfile?.let(store::avatarGrant)
    val profileRemoved = store.directory != null && activeProfile != null && overviewGrant == null
    val overview =
        key(
            storage?.grant?.scope ?: voiceOwner ?: preferences,
            profileKey,
            overviewGrant ?: 0L,
            profileRemoved,
            store.loginExpired,
            store.directoryDenied,
        ) {
            rememberSettingsOverviewPosition(usageMode, store)
        }
    val requestedSection = SettingsSectionLink.entries.firstOrNull { it.page == page }
    val inSection = overview.group.value != null || overview.section != null
    if (requestedSection != null || page.isEmpty() || page == "settings-detail") {
        // Keep root-only guidance off nested pages, including when coming back from a child.
        LaunchedEffect(page, inSection, overview.section) {
            when {
                requestedSection != null && page == requestedSection.page -> {
                    overview.group.value = null
                    overview.section = requestedSection.takeIf { usageMode != UsageMode.Minimal }
                    page = if (overview.section == null) "" else "settings-detail"
                }
                page.isEmpty() && inSection -> page = "settings-detail"
                page == "settings-detail" && !inSection -> page = ""
            }
        }
    }
    val cleanup = cleanupTarget?.takeIf { it.profile == activeProfile && store.directoryVerified && !store.directoryDenied }
    var showEmptyCleanupDialog by remember(cleanup) { mutableStateOf(false) }
    LaunchedEffect(activeProfile) { onSelectedProfileChange?.invoke(activeProfile) }
    val activeProfileLabel = activeProfile?.let { store.summaries[it]?.label ?: it } ?: "当前 Bot"
    val sameProfile =
        activeProfile != null &&
            activeProfile == snapshotProfile &&
            canDisplayBotProfile(activeProfile, store.directory, store.directoryVerified, store.directoryDenied)
    val currentSnapshot = capabilitySnapshot.takeIf { sameProfile && !store.loginExpired }
    val showCapabilities = onRefreshCapabilities != null || currentSnapshot != null

    val usageOwner =
        analyticsOwner?.takeIf {
            activeProfile == it.profile && !store.loginExpired && !store.directoryDenied && usage?.available(it) == true
        }
    // Only the settings home and its usage page need these reports. Populating the
    // three windows here means the day selector is a local operation, even mid-read.
    val prepareUsage = usageOwner != null && (page.isEmpty() || page == "usage")
    val usageRevision =
        if (prepareUsage && usageOwner != null && usage != null) {
            remember(usage, usageOwner) { usage.accessRevision(usageOwner) }.collectAsState().value
        } else {
            null
        }
    LaunchedEffect(prepareUsage, usageOwner, usage, store.directoryVerified, usageRevision) {
        if (prepareUsage && usageOwner != null) {
            usage?.prepare(usageOwner, online = store.directoryVerified, onUnauthorized = onUnauthorized)
        }
    }
    val showDetails = page == "capabilities"
    val readAgain: (() -> Unit)? =
        if (activeProfile != null &&
            store.directoryVerified &&
            !store.loginExpired &&
            !store.directoryDenied &&
            activeProfile in store.directory?.profiles.orEmpty() &&
            onRefreshCapabilities != null
        ) {
            { onRefreshCapabilities(activeProfile, true) }
        } else {
            null
        }
    val refreshSkills: (() -> Unit)? =
        if (activeProfile != null && readAgain != null && onSkillsChanged != null) {
            { onSkillsChanged(activeProfile) }
        } else {
            readAgain
        }
    LaunchedEffect(showDetails, activeProfile, store.directoryVerified) {
        if (showDetails &&
            activeProfile != null &&
            store.directoryVerified &&
            !store.loginExpired &&
            !store.directoryDenied &&
            activeProfile in store.directory?.profiles.orEmpty()
        ) {
            onRefreshCapabilities?.invoke(activeProfile, false)
        }
    }

    when (page) {
        "usage" -> {
            val usageBack = { page = if (fromManagement) "bots" else "" }
            val awaitingProfileSync =
                onSelectedProfileChange != null &&
                    analyticsOwner != null &&
                    usage != null &&
                    !store.loginExpired &&
                    !store.directoryDenied &&
                    activeProfile != null &&
                    analyticsOwner.profile != activeProfile
            if (awaitingProfileSync) {
                ProfileSettingsLayout("用量统计", usageBack) {
                    HermesShimmerList(count = 4, lines = 2)
                }
            } else if (usageOwner == null || usage == null) {
                LaunchedEffect(Unit) { usageBack() }
            } else {
                val days = usage.selectedDays(usageOwner)
                childStates.SaveableStateProvider("usage:${usageOwner.profile}:${usageOwner.grant}:${usageOwner.auth}") {
                    AnalyticsScreen(
                        snapshot = usage.forOwner(usageOwner),
                        onSelectPeriodDays = { usage.select(usageOwner, it) },
                        onRefresh = {
                            usage.prepare(usageOwner, online = store.directoryVerified, forceDays = days, onUnauthorized = onUnauthorized)
                        },
                        onBack = usageBack,
                    )
                }
            }
        }
        "voice" -> ProfileVoiceSettings(voiceOwner, store, serverTtsSupported) { page = "" }
        "storage", "about-storage", STORAGE_USAGE_PAGE, STORAGE_LEGACY_PAGE -> {
            val parent = if (page == "about-storage") "about" else ""
            val initialSection =
                when (page) {
                    STORAGE_USAGE_PAGE -> StorageSection.STORAGE_USAGE
                    STORAGE_LEGACY_PAGE -> StorageSection.LEGACY_RECORDS
                    else -> null
                }
            if (storage != null) {
                key(storage.owner) { DataAndStorage(storage, initialSection = initialSection) { page = parent } }
            } else {
                LaunchedEffect(Unit) { page = parent }
            }
        }
        "about" ->
            childStates.SaveableStateProvider("about") {
                val current = savedServers.firstOrNull { it.isCurrent }
                AboutHermes(
                    onBack = { page = "" },
                    server = current,
                    check =
                        if (current != null && !current.isLocal && onCheckServer != null) {
                            { onCheckServer(current.originKey) }
                        } else {
                            null
                        },
                    onStorage =
                        if (storage != null) {
                            { page = "about-storage" }
                        } else {
                            null
                        },
                )
            }
        "preset" ->
            ProfileSettingsLayout(stringResource(R.string.parity_preset_layout), { page = "" }) {
                InterfacePresetOptions { page = "" }
            }
        "mode" ->
            ProfileSettingsLayout(stringResource(R.string.parity_setup_mode), { page = "" }) {
                SettingsSegmentedGroup {
                    UsageMode.entries.forEachIndexed { index, mode ->
                        ProfileSettingsRow(
                            title = mode.localizedTitle(),
                            trailing = {
                                if (mode ==
                                    usageMode
                                ) {
                                    AppIcon(
                                        AppIconName.Check,
                                        tint = MaterialTheme.colorScheme.primary,
                                        contentDescription = stringResource(R.string.parity_setup_mode_selected),
                                    )
                                }
                            },
                            value =
                                if (mode == UsageMode.Minimal) {
                                    stringResource(R.string.parity_setup_minimal_hint)
                                } else {
                                    ""
                                },
                            index = index,
                            count = UsageMode.entries.size,
                            showChevron = false,
                        ) {
                            page = ""
                            if (mode != usageMode) onUsageMode?.invoke(mode)
                        }
                    }
                }
            }
        "appearance" ->
            ProfileSettingsAppearance(
                onBack = { page = "" },
                preferences = themePreferences,
                onOpenStorageUsage = { page = STORAGE_USAGE_PAGE },
            )
        "bots" ->
            childStates.SaveableStateProvider("bots") {
                val managementCallbacks =
                    resolveBotManagementCallbacks(
                        quickActions = quickPanelActions,
                        explicitOnOpenTasks = onOpenAgentTasks,
                        explicitOnOpenMemory = onOpenAgentMemory,
                        explicitOnOpenStats = onOpenAgentStats,
                        defaultOnNewChat =
                            onMessageBot?.let { open ->
                                { actor ->
                                    open(actor.profile, true)
                                    null
                                }
                            },
                        defaultOnSwitchModel = { actor ->
                            selectedProfile = actor.profile
                            selectedField = BotProfileField.Model
                            fromManagement = true
                            onSelectedProfileChange?.invoke(actor.profile)
                            page = "bot"
                            null
                        },
                        defaultOnOpenMemory =
                            if (localMemoryClient != null || phoneApi != null) {
                                { actor ->
                                    if (localMemoryClient == null && actor.profile != "default") {
                                        "此 Bot 暂时无法读取记忆。"
                                    } else {
                                        selectedProfile = actor.profile
                                        fromManagement = true
                                        onSelectedProfileChange?.invoke(actor.profile)
                                        page = "memory"
                                        null
                                    }
                                }
                            } else {
                                null
                            },
                        defaultOnOpenCapabilities =
                            if (showCapabilities) {
                                { actor ->
                                    selectedProfile = actor.profile
                                    fromManagement = true
                                    onSelectedProfileChange?.invoke(actor.profile)
                                    onRefreshCapabilities?.invoke(actor.profile, false)
                                    page = "capabilities"
                                    null
                                }
                            } else {
                                null
                            },
                        defaultOnOpenStats =
                            if (usage != null && analyticsOwner != null && !store.loginExpired && !store.directoryDenied) {
                                { actor ->
                                    if (onSelectedProfileChange == null && actor.profile != analyticsOwner.profile) {
                                        CHANGED_ROUTE_OWNER
                                    } else {
                                        selectedProfile = actor.profile
                                        fromManagement = true
                                        onSelectedProfileChange?.invoke(actor.profile)
                                        page = "usage"
                                        null
                                    }
                                }
                            } else {
                                null
                            },
                    )
                BotManagementScreen(
                    store = store,
                    preferences = preferences,
                    creator = botCreator,
                    creationModels = creationModels,
                    distributionClient = distributionClient,
                    profileClient = profileClient,
                    actions = managementCallbacks.actions,
                    onBack = { page = "" },
                    onSelect = {
                        selectedProfile = it
                        selectedField = null
                        fromManagement = true
                        onSelectedProfileChange?.invoke(it)
                        page = "bot"
                    },
                )
            }
        "memory" -> {
            val memoryBack = { page = if (fromManagement) "bots" else "" }
            val pageMemoryClient =
                remember(localMemoryClient, phoneApi, activeProfile) {
                    localMemoryClient ?: phoneApi?.takeIf { activeProfile == "default" }?.capabilities?.memoryEditor()
                }
            BackHandler(onBack = memoryBack)
            if (activeProfile == null ||
                pageMemoryClient == null ||
                store.loginExpired ||
                !canDisplayBotProfile(activeProfile, store.directory, store.directoryVerified, store.directoryDenied)
            ) {
                ProfileSettingsLayout("记忆与用户画像", memoryBack) {
                    Text("当前 Bot 的记忆暂不可用", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                childStates.SaveableStateProvider("memory:$activeProfile:${store.avatarGrant(activeProfile)}") {
                    MemoryEditorScreen(
                        profile = activeProfile,
                        client = pageMemoryClient,
                        onOpenStarMap = { page = "starmap" },
                        onBack = memoryBack,
                    )
                }
            }
        }
        "starmap" -> {
            val pageMemoryClient =
                remember(localMemoryClient, phoneApi, activeProfile) {
                    localMemoryClient ?: phoneApi?.takeIf { activeProfile == "default" }?.capabilities?.memoryEditor()
                }
            if (activeProfile == null ||
                pageMemoryClient == null ||
                store.loginExpired ||
                !canDisplayBotProfile(activeProfile, store.directory, store.directoryVerified, store.directoryDenied)
            ) {
                LaunchedEffect(Unit) { page = if (fromManagement) "bots" else "" }
            } else {
                StarMapScreen(
                    profile = activeProfile,
                    label = activeProfileLabel,
                    client = pageMemoryClient,
                    onBack = { page = "memory" },
                )
            }
        }
        "bot" ->
            key(selectedProfile) {
                ProfileSettingsBot(
                    store = store,
                    initialField = selectedField,
                    profile = activeProfile,
                    isCurrentPage = { page == "bot" && (selectedProfile ?: initialDefault) == activeProfile },
                    onBack = { if (openBot) onBack() else page = if (fromManagement) "bots" else "" },
                    onChanged = onProfileChanged,
                    onSelectProfile = {
                        val next = it ?: primary
                        selectedField = null
                        selectedProfile = next
                        onSelectedProfileChange?.invoke(next)
                    },
                    modelCatalog = modelCatalog.takeIf { sameProfile },
                    modelCatalogLoading = modelCatalogLoading && sameProfile,
                    modelCatalogError = modelCatalogError.takeIf { sameProfile },
                    modelCatalogWatch = modelCatalogWatch.takeIf { sameProfile },
                    onReloadModelCatalog = onReloadModelCatalog,
                    capabilities = if (showCapabilities) currentSnapshot ?: ProfileCapabilitySnapshot() else null,
                    onRefreshCapabilities = readAgain,
                    onSkillsChanged = refreshSkills,
                    onShowCapabilities = { activeProfile?.let { onRefreshCapabilities?.invoke(it, false) } },
                    onMessage = onMessageBot?.let { open -> { name -> open(name, fromManagement) } },
                )
            }
        "capabilities" -> {
            val capabilitiesBack = { page = if (fromManagement) "bots" else "" }
            if (activeProfile == null ||
                !showCapabilities ||
                store.loginExpired ||
                !canDisplayBotProfile(activeProfile, store.directory, store.directoryVerified, store.directoryDenied)
            ) {
                ProfileSettingsLayout("Bot 能力", capabilitiesBack) {
                    Text("当前 Bot 暂不可用", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                childStates.SaveableStateProvider("capabilities:$activeProfile:${store.avatarGrant(activeProfile)}") {
                    BotProfileCapabilities(
                        store = store,
                        onSkillsChanged = refreshSkills,
                        profile = activeProfile,
                        label = activeProfileLabel,
                        snapshot = currentSnapshot ?: ProfileCapabilitySnapshot(),
                        onRefresh = readAgain,
                        onBack = capabilitiesBack,
                        isCurrentPage = { page == "capabilities" && (selectedProfile ?: initialDefault) == activeProfile },
                    )
                }
            }
        }
        "conversations" -> {
            ProfileSettingsLayout("消息与会话", { page = "" }) {
                SettingsControlSection("回复时发送新消息") {
                    SettingsChoiceLine(
                        items = RunningInput.entries,
                        current = preferences.runningInput(),
                        title = { it.label },
                        select = preferences::setRunningInput,
                    )
                }
                ResultReminderSettings(
                    profile = activeProfile,
                    profiles =
                        store.directory?.profiles.orEmpty().filter {
                            canDisplayBotProfile(it, store.directory, store.directoryVerified, store.directoryDenied)
                        },
                    keepAwakeController = keepAwakeController,
                    keepAwakePolicyStore = keepAwakePolicyStore,
                    isLocalPhoneServer = isLocalPhoneServer,
                )
                val actions =
                    listOfNotNull(
                        onOpenListeningQueue?.takeIf { listeningQueueCount > 0 }?.let { Triple("收听队列", R.drawable.ic_listening, it) },
                        onStartMultiSelectDelete?.let { Triple("多选批量删除", R.drawable.ic_delete, it) },
                        cleanup?.takeIf { onCountEmptySessions != null && onDeleteEmptySessions != null }?.let {
                            Triple("清理空会话", R.drawable.ic_comment, {
                                showEmptyCleanupDialog =
                                    true
                            })
                        },
                    )
                if (actions.isNotEmpty()) {
                    SettingsSegmentedGroup {
                        actions.forEachIndexed { index, (label, icon, select) ->
                            ProfileSettingsRow(
                                title = label,
                                iconRes = icon,
                                index = index,
                                count = actions.size,
                                showChevron = false,
                                onClick = select,
                            )
                        }
                    }
                }
            }
            if (showEmptyCleanupDialog && cleanup != null && onCountEmptySessions != null && onDeleteEmptySessions != null) {
                EmptySessionsCleanupDialog(
                    target = cleanup,
                    botLabel = activeProfileLabel,
                    onCountEmpty = onCountEmptySessions,
                    onDeleteEmpty = onDeleteEmptySessions,
                    onDismiss = { showEmptyCleanupDialog = false },
                )
            }
        }
        "phone" ->
            ProvidePromptFileAccess(storage) {
                ProfileSettingsPrompts(
                    preferences = preferences,
                    chatContract = chatContract.takeIf { sameProfile },
                    profile = activeProfile,
                    owner = voiceOwner ?: storage?.owner,
                    onBack = { page = "" },
                )
            }
        "assist" -> ProfileSettingsAssistance(activeProfile) { page = "" }
        "servers" -> {
            SelfAppControlGuard.ProtectScreen()
            val scheme = MaterialTheme.colorScheme
            val back = {
                if (openServers) {
                    onBack()
                } else {
                    page = ""
                }
                Unit
            }
            val showCloudRow =
                shouldShowCloudDiscoveryRow(cloudMachines) ||
                    (!cloudDiscoveryChecked && onOpenCloudMachines != null)
            LaunchedEffect(Unit) { onOpenServers?.invoke() }
            LaunchedEffect(cloudExpanded, showCloudRow) {
                if (cloudExpanded && showCloudRow) onOpenCloudMachines?.invoke()
            }
            val expandedEntry = serverEntries.singleOrNull { it.originKey == expandedServerKey }
            LaunchedEffect(expandedServerKey, expandedEntry?.signedIn, expandedEntry?.checkingLogin) {
                if (expandedEntry != null &&
                    !expandedEntry.checkingLogin &&
                    !expandedEntry.signedIn &&
                    !expandedEntry.isLocal &&
                    !expandedEntry.address.startsWith("http://")
                ) {
                    onDiscoverLogin?.invoke(expandedEntry.originKey)
                }
            }
            ProfileSettingsLayout(
                "服务器与账号",
                back,
                refreshing = cloudExpanded && cloudMachines.loading && cloudMachines.machines.isNotEmpty(),
                onRefresh = onRefreshCloudMachines?.takeIf { showCloudRow && cloudExpanded },
            ) {
                MobileReminderCancellationReview(DashboardSessions.currentAccount(), includeExit = true)
                SettingsSegmentedGroup {
                    serverNotice?.let { SettingsNoticeCard(text = it, tone = HermesBadgeTone.Warning) }
                    val totalServerCards = serverEntries.size + 1 + if (showCloudRow) 1 else 0
                    val addRowIndex = serverEntries.size
                    serverEntries.forEachIndexed { idx, entry ->
                        key(entry.originKey) {
                            if (entry.originKey == phoneOrigin.toString()) {
                                PhoneServerRow(entry, idx, totalServerCards) { onSelectSavedServer?.invoke(entry.originKey) }
                            } else {
                                val expanded = expandedServerKey == entry.originKey
                                SettingsServerExpandableCard(
                                    entry = entry,
                                    expanded = expanded,
                                    index = idx,
                                    totalCount = totalServerCards,
                                    canRemove = onRemoveServer != null,
                                    onToggleExpand = {
                                        expandedServerKey = if (expanded) null else entry.originKey
                                        useServer = expandedServerKey?.takeUnless { entry.signedIn }
                                    },
                                    onSwitchToServer = { onSelectSavedServer?.invoke(entry.originKey) },
                                    onCheck = onCheckServer?.let { check -> { check(entry.originKey) } },
                                    useHttps = {
                                        suggestedHttps = entry.address.replaceFirst("http://", "https://")
                                        showAddServerDialog = true
                                    },
                                    onStartNousLogin = onStartNousLogin?.takeIf { entry.authProviders.any { it.name == "nous" } },
                                    onRetryDiscovery = onRetryDiscovery?.let { retry -> { retry(entry.originKey) } },
                                    onPasswordLogin = onPasswordLogin,
                                    onRename =
                                        if (onRenameServer == null) {
                                            null
                                        } else {
                                            { editingServer = entry }
                                        },
                                    onSignOutCurrent = { signingOut = entry },
                                    useAfterLogin = useServer == entry.originKey,
                                    onRequestRemove = { pendingRemoveServer = entry },
                                )
                            }
                        }
                    }
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = addRowIndex, count = totalServerCards)
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        HermesListRow(
                            title = if (onAddServer != null) "添加服务器" else "切换或添加服务器",
                            icon = AppIconName.Add,
                            trailingContent = {
                                AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant)
                            },
                            onClick = {
                                if (onAddServer != null) {
                                    showAddServerDialog = true
                                } else if (onSwitchServer != null) {
                                    onSwitchServer()
                                } else {
                                    showAddServerDialog = true
                                }
                            },
                        )
                    }
                    if (showCloudRow) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = addRowIndex + 1, count = totalServerCards)
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                        ) {
                            HermesListRow(
                                title = "Hermes Cloud",
                                subtitle =
                                    cloudMachines.machines.size
                                        .takeIf { it > 0 && !cloudExpanded }
                                        ?.let { "$it 台" },
                                icon = AppIconName.Cloud,
                                trailingContent = {
                                    AppIcon(
                                        name = AppIconName.ChevronDown,
                                        size = 16.dp,
                                        tint = scheme.onSurfaceVariant,
                                        modifier = Modifier.hermesChevron(open = cloudExpanded, closedDegrees = 0f, openDegrees = 180f),
                                    )
                                },
                                onClick = {
                                    cloudExpanded = !cloudExpanded
                                },
                            )
                            AnimatedVisibility(
                                visible = cloudExpanded,
                                enter = expandEnter,
                                exit = expandExit,
                            ) {
                                CloudMachinesPanel(
                                    snapshot = cloudMachines,
                                    onRefresh = onRefreshCloudMachines,
                                    onAddMachine = onAddCloudMachineServer,
                                )
                            }
                        }
                    }
                }
                if (onClaimLegacy != null) {
                    ProfileSettingsRow(
                        title = "合并旧版数据",
                        iconRes = R.drawable.ic_download,
                        index = 0,
                        count = 1,
                        onClick = onClaimLegacy,
                    )
                }
                if (serverEntries.any { it.isCurrent } && shouldShowBottomSignOutRow(serverEntries, expandedServerKey)) {
                    ProfileSettingsRow(
                        title = "退出此服务器",
                        iconRes = R.drawable.ic_logout,
                        index = 0,
                        count = 1,
                        destructive = true,
                        onClick = { signingOut = serverEntries.singleOrNull { it.isCurrent } },
                    )
                }
                if (onOpenModule != null) {
                    SettingsSectionHeader("更多连接与账号")
                    SettingsSegmentedGroup {
                        ProfileSettingsRow(
                            title = "Nous 账号与套餐（可选）",
                            iconRes = R.drawable.ic_account,
                            index = 0,
                            count = 2,
                            onClick = { onOpenModule(ParityRoute.AccountPlan) },
                        )
                        ProfileSettingsRow(
                            title = "远程连接与 SSH",
                            iconRes = R.drawable.ic_cloud,
                            index = 1,
                            count = 2,
                            onClick = { onOpenModule(ParityRoute.GatewayConnections) },
                        )
                    }
                }
            }

            if (showAddServerDialog) {
                AddHttpsServerDialog(
                    initialAddress = suggestedHttps,
                    onAdd = { server ->
                        if (onAddServer != null) {
                            onAddServer(server)
                        } else {
                            onAddCloudMachineServer?.invoke(server)
                            Result.success(Unit)
                        }
                    },
                    onDismiss = {
                        showAddServerDialog = false
                        suggestedHttps = ""
                    },
                    onUse = { target ->
                        expandedServerKey = target.originKey
                        useServer = target.originKey
                        if (serverEntries.any { it.originKey == target.originKey && it.signedIn && !it.isCurrent }) {
                            onSelectSavedServer?.invoke(target.originKey)
                        }
                    },
                )
            }

            pendingRemoveServer?.let { target ->
                SettingsConfirmDialog(
                    title = "移除这台服务器？",
                    impact = "将从列表移除 ${target.shortName()} 并清除本机登录状态，不会删除服务器上的对话。",
                    confirmLabel = "确认移除",
                    destructive = true,
                    onConfirm = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        val key = target.originKey
                        pendingRemoveServer = null
                        if (expandedServerKey == key) expandedServerKey = null
                        onRemoveServer?.invoke(key)
                    },
                    onDismiss = { pendingRemoveServer = null },
                )
            }

            if (onRenameServer != null) {
                editingServer?.let { target ->
                    ServerNoteDialog(target, onRenameServer) { editingServer = null }
                }
            }
            signingOut?.let { target ->
                ServerSignOutDialog(
                    server = target,
                    confirm = {
                        signingOut = null
                        if (target.isCurrent) onSignOut() else onSignOutSaved?.invoke(target.originKey)
                    },
                    close = { signingOut = null },
                )
            }
        }
        else -> {
            val current = serverEntries.firstOrNull { it.isCurrent }
            val currentModel =
                activeProfile
                    ?.let { store.details[it]?.model }
                    ?.takeIf(String::isNotBlank)
                    ?: modelCatalog?.currentModel?.takeIf(String::isNotBlank)
                    ?: ""
            val activeTheme = themePreferences?.config ?: LocalHermesAppearance.current
            ManagementOverview(
                position = overview,
                server =
                    current?.shortName()
                        ?: serverAddress?.removePrefix("https://")
                        ?: stringResource(R.string.parity_setup_accounts),
                profile = activeProfileLabel,
                mode = usageMode,
                scroll = homeScroll,
                showCapabilities = showCapabilities,
                showUsage = usageOwner != null,
                showStorage = storage != null,
                changeMode = onUsageMode != null,
                status = { ServerConnection(current) },
                onOpenLocal = {
                    fromManagement = false
                    page = it
                },
                onBack = onBack,
                onOpenArchive = onOpenArchive,
                onSearch = onSearch,
                onOpenModule = onOpenModule,
                modelSummary = currentModel,
                appearanceSummary = activeTheme.settingsAppearance(LocalResources.current, LocalHermesLocale.current),
                phoneControlProfile = phoneControlProfile ?: activeProfile,
                phoneControlSlot = phoneControlSlot,
            )
        }
    }
}

internal fun SettingsServerEntry.shortName(): String = nickname ?: address.removePrefix("https://").trimEnd('/').ifBlank { name }

@Composable
internal fun ServerConnection(entry: SettingsServerEntry?) {
    val status = entry?.connectionStatus(LocalResources.current)
    val tint = status?.dotColor() ?: MaterialTheme.colorScheme.onSurfaceVariant
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(tint))
        Text(
            status?.text ?: stringResource(R.string.parity_site_none),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsServerExpandableCard(
    entry: SettingsServerEntry,
    expanded: Boolean,
    index: Int,
    totalCount: Int,
    canRemove: Boolean,
    onToggleExpand: () -> Unit,
    onSwitchToServer: () -> Unit,
    onCheck: (() -> Unit)?,
    useHttps: () -> Unit,
    onStartNousLogin: (suspend (String) -> Result<Unit>)?,
    onRetryDiscovery: (() -> Unit)?,
    onPasswordLogin: (suspend (String, String, String, CharArray) -> Result<Unit>)?,
    onSignOutCurrent: () -> Unit,
    onRename: (() -> Unit)?,
    useAfterLogin: Boolean,
    onRequestRemove: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val stillChoosing by rememberUpdatedState(expanded && useAfterLogin)
    val reducedMotion = rememberReducedMotion()
    val passwordProvider = remember(entry.authProviders) { resolvePasswordAuthProvider(entry.authProviders) }
    var authSegmentIndex by remember(entry.originKey, passwordProvider, entry.lastProvider) {
        mutableIntStateOf(if (passwordProvider != null && entry.lastProvider == passwordProvider.name) 1 else 0)
    }
    var nousPhase by remember(entry.originKey, entry.signedIn) {
        mutableStateOf(if (entry.signedIn) InlineLoginButtonPhase.SIGNED_IN else InlineLoginButtonPhase.IDLE)
    }
    var loginJob by remember(entry.originKey) { mutableStateOf<Job?>(null) }
    var passwordPhase by remember(entry.originKey, entry.signedIn) {
        mutableStateOf(if (entry.signedIn) InlineLoginButtonPhase.SIGNED_IN else InlineLoginButtonPhase.IDLE)
    }
    var authError by remember(entry.originKey, entry.signedIn) { mutableStateOf<String?>(null) }
    var username by remember(entry.originKey) { mutableStateOf("") }
    var passwordInput by remember(entry.originKey) { mutableStateOf("") }
    var showPassword by remember(entry.originKey) { mutableStateOf(false) }

    val cleartext = entry.address.startsWith("http://")
    val retry = rememberServerRetryHint(entry.healthCheck.retryAtMs.takeIf { expanded })
    val loginRetry = rememberServerRetryHint(entry.loginCheck.retryAtMs.takeIf { expanded })
    ProtectSetupSecrets(passwordInput.isNotEmpty())
    LaunchedEffect(entry.originKey, expanded) {
        if (!expanded) {
            loginJob?.cancel()
            username = ""
            passwordInput = ""
            showPassword = false
            authError = null
        }
    }
    val status = entry.connectionStatus(LocalResources.current)
    val statusDotColor = status.dotColor()
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = index, count = totalCount)
                .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        HermesListRow(
            title = entry.shortName(),
            modifier = Modifier.serverOptions(entry, onToggleExpand),
            subtitle =
                when {
                    cleartext -> stringResource(R.string.parity_site_plaintext, status.text)
                    entry.checkingLogin -> stringResource(R.string.parity_site_login_check)
                    !entry.signedIn -> stringResource(R.string.parity_site_sign_in, status.text)
                    else -> status.text
                },
            selected = entry.isCurrent && !expanded,
            leadingContent = {
                Box(
                    modifier =
                        Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(statusDotColor, CircleShape),
                )
            },
            trailingContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (entry.isCurrent) {
                        HermesTonalBadge(text = "当前", tone = HermesBadgeTone.Primary, tabular = false)
                    }
                    androidx.compose.material3.IconButton(onClick = onToggleExpand) {
                        AppIcon(
                            name = AppIconName.ChevronDown,
                            size = 16.dp,
                            contentDescription = if (expanded) "收起服务器选项" else "管理服务器",
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.hermesChevron(open = expanded, closedDegrees = 0f, openDegrees = 180f),
                        )
                    }
                }
            },
            onClick = if (!entry.isCurrent && entry.signedIn) onSwitchToServer else onToggleExpand,
        )

        AnimatedVisibility(
            visible = expanded,
            enter = if (reducedMotion) EnterTransition.None else fadeIn(tween(160)) + expandVertically(tween(160)),
            exit = if (reducedMotion) ExitTransition.None else fadeOut(tween(140)) + shrinkVertically(tween(140)),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HorizontalDivider(color = scheme.outlineVariant.copy(alpha = 0.5f))
                Text(entry.address, style = MaterialTheme.typography.bodyMedium)
                if (entry.healthCheck.issue != null) {
                    Text(
                        connectionProblem(LocalResources.current, entry.healthCheck.issue),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (onCheck != null || onRename != null) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (onCheck != null) {
                            HermesButton(
                                text = retry ?: if (entry.healthCheck.checking) "检查中" else "检查连接",
                                onClick = onCheck,
                                enabled = retry == null && !entry.healthCheck.checking,
                                style = HermesButtonStyle.Tonal,
                            )
                        }
                        if (onRename != null) {
                            HermesButton(
                                text = "本机备注",
                                onClick = onRename,
                                style = HermesButtonStyle.Text,
                            )
                        }
                    }
                }
                if (cleartext) {
                    Text(HTTPS_LOGIN_REQUIRED, style = MaterialTheme.typography.bodyMedium)
                    HermesButton(text = "改用 HTTPS", onClick = useHttps, style = HermesButtonStyle.Tonal)
                }
                if (!entry.isCurrent && entry.signedIn) {
                    HermesButton(
                        text = "切换服务器",
                        onClick = onSwitchToServer,
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (!cleartext &&
                    !entry.checkingLogin &&
                    !entry.signedIn &&
                    onStartNousLogin == null &&
                    (passwordProvider == null || onPasswordLogin == null)
                ) {
                    if (entry.discoveryPending && entry.discoveryError == null) {
                        HermesShimmerCard(lines = 2)
                    } else {
                        Text(
                            text = entry.discoveryError ?: if (entry.discoveryChecked) "此服务器不支持手机登录" else "暂未读取登录方式",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (onRetryDiscovery != null) {
                            HermesButton(
                                text = loginRetry ?: "重试",
                                style = HermesButtonStyle.Text,
                                onClick = onRetryDiscovery,
                                enabled = loginRetry == null,
                            )
                        }
                    }
                }

                if (!cleartext &&
                    !entry.checkingLogin &&
                    !entry.signedIn &&
                    (onStartNousLogin != null || (passwordProvider != null && onPasswordLogin != null))
                ) {
                    if (entry.discoveryPending) {
                        Text("正在更新登录方式", style = MaterialTheme.typography.bodySmall)
                    } else if (entry.loginCheck.issue != null) {
                        Text("显示上次的登录方式。" + connectionProblem(LocalResources.current, entry.loginCheck.issue))
                        if (onRetryDiscovery != null) {
                            HermesButton(
                                text = loginRetry ?: "重试",
                                style = HermesButtonStyle.Text,
                                onClick = onRetryDiscovery,
                                enabled = loginRetry == null,
                            )
                        }
                    }
                    if (passwordProvider != null && onStartNousLogin != null && onPasswordLogin != null) {
                        HermesSegmentedControl(
                            options = listOf("Nous 登录", "密码登录"),
                            selectedIndex = authSegmentIndex,
                            enabled = loginJob == null && passwordPhase != InlineLoginButtonPhase.SIGNING_IN,
                            onSelect = {
                                authSegmentIndex = it
                                passwordInput = ""
                                showPassword = false
                                authError = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    val showPasswordForm =
                        passwordProvider != null &&
                            onPasswordLogin != null &&
                            (authSegmentIndex == 1 || onStartNousLogin == null)

                    if (showPasswordForm) {
                        val busy = loginJob != null || passwordPhase == InlineLoginButtonPhase.SIGNING_IN
                        OutlinedTextField(
                            value = username,
                            onValueChange = {
                                username = it
                                authError = null
                            },
                            enabled = !busy,
                            singleLine = true,
                            label = { Text("账号") },
                            modifier = Modifier.fillMaxWidth().testTag("site-signin-user"),
                            shape = RoundedCornerShape(16.dp),
                        )
                        OutlinedTextField(
                            value = passwordInput,
                            onValueChange = {
                                passwordInput = it
                                authError = null
                            },
                            enabled = !busy,
                            singleLine = true,
                            label = { Text("密码") },
                            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            trailingIcon = {
                                HermesButton(
                                    text = if (showPassword) "隐藏" else "显示",
                                    onClick = { showPassword = !showPassword },
                                    style = HermesButtonStyle.Text,
                                    enabled = !busy,
                                    modifier =
                                        Modifier.semantics {
                                            stateDescription = if (showPassword) "密码可见" else "密码已隐藏"
                                        },
                                )
                            },
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .testTag("site-signin-password")
                                    .then(if (!showPassword) Modifier.semantics { password() } else Modifier)
                                    .blockSecretCopyCut(active = !showPassword),
                            shape = RoundedCornerShape(16.dp),
                        )
                        HermesButton(
                            text = inlineLoginButtonLabel(passwordPhase, "密码登录"),
                            onClick = {
                                if (loginJob != null) return@HermesButton
                                val chars = passwordInput.toCharArray()
                                val user = username.trim()
                                passwordInput = ""
                                showPassword = false
                                passwordPhase = InlineLoginButtonPhase.SIGNING_IN
                                authError = null
                                val attempt =
                                    scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                                        try {
                                            val res = onPasswordLogin(entry.originKey, passwordProvider.name, user, chars)
                                            ensureActive()
                                            res
                                                .onSuccess {
                                                    passwordPhase = InlineLoginButtonPhase.SIGNED_IN
                                                    if (stillChoosing) onSwitchToServer()
                                                }.onFailure { err ->
                                                    passwordPhase = InlineLoginButtonPhase.FAILED
                                                    authError = (err as? ApiException)?.message?.takeIf(String::isNotBlank) ?: "登录失败，请重试"
                                                }
                                        } finally {
                                            if (loginJob === coroutineContext[Job]) {
                                                loginJob = null
                                                if (passwordPhase ==
                                                    InlineLoginButtonPhase.SIGNING_IN
                                                ) {
                                                    passwordPhase = InlineLoginButtonPhase.IDLE
                                                }
                                            }
                                        }
                                    }
                                attempt.invokeOnCompletion { chars.fill('\u0000') }
                                loginJob = attempt
                                attempt.start()
                            },
                            style = HermesButtonStyle.Primary,
                            enabled = !busy && username.isNotBlank() && passwordInput.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (busy) {
                            HermesButton(
                                text = "取消登录",
                                onClick = { loginJob?.cancel() },
                                style = HermesButtonStyle.Text,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    } else if (onStartNousLogin != null) {
                        val busy = loginJob != null || nousPhase == InlineLoginButtonPhase.SIGNING_IN
                        HermesButton(
                            text = inlineLoginButtonLabel(nousPhase, "Nous 登录"),
                            onClick = {
                                if (loginJob != null) return@HermesButton
                                nousPhase = InlineLoginButtonPhase.SIGNING_IN
                                authError = null
                                val attempt =
                                    scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                                        try {
                                            val res = onStartNousLogin(entry.originKey)
                                            ensureActive()
                                            res
                                                .onSuccess {
                                                    nousPhase = InlineLoginButtonPhase.SIGNED_IN
                                                    if (stillChoosing) onSwitchToServer()
                                                }.onFailure { err ->
                                                    nousPhase = InlineLoginButtonPhase.FAILED
                                                    authError = (err as? ApiException)?.message?.takeIf(String::isNotBlank) ?: "登录失败，请重试"
                                                }
                                        } finally {
                                            if (loginJob === coroutineContext[Job]) {
                                                loginJob = null
                                                if (nousPhase == InlineLoginButtonPhase.SIGNING_IN) nousPhase = InlineLoginButtonPhase.IDLE
                                            }
                                        }
                                    }
                                loginJob = attempt
                                attempt.start()
                            },
                            style = HermesButtonStyle.Primary,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (busy) {
                            HermesButton(
                                text = "取消登录",
                                onClick = { loginJob?.cancel() },
                                style = HermesButtonStyle.Text,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    if (!authError.isNullOrBlank()) {
                        SettingsNoticeCard(text = authError.orEmpty(), tone = HermesBadgeTone.Danger)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (entry.isCurrent || entry.signedIn) {
                        HermesButton(
                            text = "退出此服务器",
                            onClick = onSignOutCurrent,
                            style = HermesButtonStyle.Tonal,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (canRemove) {
                        HermesButton(
                            text = "移除服务器",
                            onClick = onRequestRemove,
                            style = HermesButtonStyle.Danger,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudMachinesPanel(
    snapshot: CloudMachinesSnapshot,
    onRefresh: (() -> Unit)?,
    onAddMachine: ((DashboardServer) -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (snapshot.machines.isEmpty() && !snapshot.loading && snapshot.error != null) {
            Text("暂时无法获取云端服务器", color = scheme.onSurfaceVariant)
            if (onRefresh != null) HermesButton(text = "重试", style = HermesButtonStyle.Text, onClick = onRefresh)
            return@Column
        }
        if (snapshot.machines.isEmpty() && snapshot.loading) {
            HermesShimmerList(count = 2, lines = 2)
            return@Column
        }
        val grouped = snapshot.machines.groupBy { it.account }
        for (account in snapshot.accounts) {
            if (account !in grouped) {
                Text("${account.label} · ${if (account.canConnect) "暂无服务器" else "不可用"}", fontSize = 12.sp, color = scheme.onSurfaceVariant)
            }
        }
        when {
            snapshot.machines.isEmpty() && snapshot.accounts.isNotEmpty() -> Unit
            snapshot.machines.isEmpty() -> {
                Text("暂无云端服务器", fontSize = 12.sp, color = scheme.onSurfaceVariant)
            }
            else -> {
                snapshot.machines.forEachIndexed { index, machine ->
                    val account = machine.account
                    if (account != null && snapshot.machines.getOrNull(index - 1)?.account != account) {
                        Text(account.label, style = MaterialTheme.typography.labelLarge)
                    }
                    val validServer = remember(machine) { resolveCloudMachineActionableServer(machine) }
                    val statusLabel =
                        when {
                            machine.missing || account?.canConnect == false -> "不可用"
                            machine.isSelf -> "当前"
                            machine.disconnected -> "已断开"
                            machine.asleep -> "休眠中"
                            machine.status.equals("running", ignoreCase = true) -> "运行中"
                            else -> "暂未确认"
                        }
                    val tone =
                        when {
                            machine.isSelf -> HermesBadgeTone.Primary
                            validServer == null -> HermesBadgeTone.Neutral
                            else -> HermesBadgeTone.Success
                        }
                    Row(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(scheme.surfaceContainer, RoundedCornerShape(14.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = machine.name.ifBlank { machine.id },
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = scheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                HermesTonalBadge(text = statusLabel, tone = tone, tabular = false)
                            }
                            validServer?.origin?.host?.let { host ->
                                Text(
                                    text = host,
                                    fontSize = 11.sp,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (validServer != null && onAddMachine != null) {
                            HermesButton(
                                text = "加入",
                                onClick = { onAddMachine(validServer) },
                                style = HermesButtonStyle.Tonal,
                            )
                        }
                    }
                }
            }
        }
    }
}
