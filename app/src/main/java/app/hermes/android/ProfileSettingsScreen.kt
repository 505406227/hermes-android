package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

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
        val saved = withContext(Dispatchers.IO) {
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

@Immutable
internal data class AgentQuickPanelNavigationActions(
    val onNewChat: ((String) -> Unit)? = null,
    val onSwitchModel: ((String) -> Unit)? = null,
    val onOpenTasks: ((String) -> Unit)? = null,
    val onOpenMemory: ((String) -> Unit)? = null,
    val onOpenCapabilities: ((String) -> Unit)? = null,
    val onOpenStats: ((String) -> Unit)? = null,
    val onOpenSettings: ((String) -> Unit)? = null,
)

internal val LocalAgentDistributionClient =
    staticCompositionLocalOf<AgentDistributionClient?> { null }

internal val LocalBotProfileClient =
    staticCompositionLocalOf<BotProfileClient?> { null }

internal val LocalAgentQuickPanelActions =
    staticCompositionLocalOf<AgentQuickPanelNavigationActions?> { null }

internal class PendingAgentArchiveExport(
    val fileName: String,
    val mimeType: String,
    val bytes: ByteArray,
)

@Immutable
internal data class ResolvedBotManagementCallbacks(
    val onNewChat: ((String) -> Unit)?,
    val onSwitchModel: ((String) -> Unit)?,
    val onOpenTasks: ((String) -> Unit)?,
    val onOpenMemory: ((String) -> Unit)?,
    val onOpenCapabilities: ((String) -> Unit)?,
    val onOpenStats: ((String) -> Unit)?,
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
): Result<Int> =
    runCatching {
        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(bytes)
            out.flush()
        } ?: error("无法打开所选目标文件")
        bytes.size
    }

internal fun resolveBotManagementCallbacks(
    quickActions: AgentQuickPanelNavigationActions?,
    explicitOnOpenTasks: ((String) -> Unit)? = null,
    explicitOnOpenMemory: ((String) -> Unit)? = null,
    explicitOnOpenStats: ((String) -> Unit)? = null,
    explicitOnSaveExportedArchive: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)? = null,
    defaultOnNewChat: ((String) -> Unit)? = null,
    defaultOnSwitchModel: ((String) -> Unit)? = null,
    defaultOnOpenMemory: ((String) -> Unit)? = null,
    defaultOnOpenCapabilities: ((String) -> Unit)? = null,
    defaultOnOpenStats: ((String) -> Unit)? = null,
    defaultOnSaveExportedArchive: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)? = null,
): ResolvedBotManagementCallbacks =
    ResolvedBotManagementCallbacks(
        onNewChat = quickActions?.onNewChat ?: defaultOnNewChat,
        onSwitchModel = quickActions?.onSwitchModel ?: defaultOnSwitchModel,
        onOpenTasks = explicitOnOpenTasks ?: quickActions?.onOpenTasks,
        onOpenMemory = explicitOnOpenMemory ?: quickActions?.onOpenMemory ?: defaultOnOpenMemory,
        onOpenCapabilities = quickActions?.onOpenCapabilities ?: defaultOnOpenCapabilities,
        onOpenStats = explicitOnOpenStats ?: quickActions?.onOpenStats ?: defaultOnOpenStats,
        onSaveExportedArchive = explicitOnSaveExportedArchive ?: defaultOnSaveExportedArchive,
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
    bottom: (@Composable () -> Unit)? = null,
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
    onSaveExportedArchive: ((fileName: String, mimeType: String, bytes: ByteArray) -> Unit)? = null,
    onOpenAgentTasks: ((String) -> Unit)? = null,
    onOpenAgentMemory: ((String) -> Unit)? = null,
    onOpenAgentStats: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val exportScope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val localMemoryClient = LocalMemoryEditorClient.current
    val phoneApi = LocalPhoneApi.current?.takeIf { it.phone?.identity != null }
    val quickPanelActions = LocalAgentQuickPanelActions.current
    var pendingArchiveExport by remember { mutableStateOf<PendingAgentArchiveExport?>(null) }
    val saveArchiveLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
            val pending = pendingArchiveExport
            pendingArchiveExport = null
            if (pending == null || uri == null) return@rememberLauncherForActivityResult
            exportScope.launch {
                val result =
                    try {
                        withContext(Dispatchers.IO) {
                            saveAgentArchiveBytesToUri(context, uri, pending.bytes)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    }
                result
                    .onSuccess { written ->
                        Toast
                            .makeText(
                                context,
                                "已保存 ${pending.fileName}（$written 字节）",
                                Toast.LENGTH_SHORT,
                            ).show()
                    }.onFailure { err ->
                        Toast
                            .makeText(
                                context,
                                "保存归档失败：${err.message ?: "无法写入文件"}",
                                Toast.LENGTH_SHORT,
                            ).show()
                    }
            }
        }
    LaunchedEffect(store.loginExpired, store.directoryDenied) {
        if (store.loginExpired || store.directoryDenied) {
            pendingArchiveExport = null
        }
    }
    val reducedMotion = rememberReducedMotion()
    val expandEnter = if (reducedMotion) EnterTransition.None else fadeIn(tween(160)) + expandVertically(tween(160))
    val expandExit = if (reducedMotion) ExitTransition.None else fadeOut(tween(140)) + shrinkVertically(tween(140))
    val openServers = initialExpandedSection == ConsolidatedSettingsSection.SERVER_ACCOUNT
    var page by rememberSaveable(preferences, openBot, initialExpandedSection, serverToLogin) {
        mutableStateOf(
            when {
                openBot || initialExpandedSection == ConsolidatedSettingsSection.PROFILE ||
                    initialExpandedSection == ConsolidatedSettingsSection.MANAGED_PROFILE -> "bot"
                openServers -> "servers"
                initialExpandedSection == ConsolidatedSettingsSection.SESSION_MAINTENANCE -> "conversations"
                initialExpandedSection == ConsolidatedSettingsSection.BOT_AND_CAPABILITIES -> "capabilities"
                initialExpandedSection == ConsolidatedSettingsSection.VOICE_AND_LISTENING -> "voice"
                else -> ""
            },
        )
    }
    var selectedProfile by rememberSaveable(preferences) { mutableStateOf(profile) }
    var fromManagement by rememberSaveable(preferences) {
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
    var pendingRemoveServer by remember { mutableStateOf<SettingsServerEntry?>(null) }

    val primary = store.directory?.defaultProfile
    LaunchedEffect(primary) { if (initialDefault == null) initialDefault = primary }
    val activeProfile = selectedProfile ?: initialDefault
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

    val usageOwner = analyticsOwner?.takeIf {
        activeProfile == it.profile && !store.loginExpired && !store.directoryDenied && usage?.available(it) == true
    }
    // Only the settings home and its usage page need these reports. Populating the
    // three windows here means the day selector is a local operation, even mid-read.
    val prepareUsage = usageOwner != null && (page.isEmpty() || page == "usage")
    val usageRevision = if (prepareUsage && usageOwner != null && usage != null) {
        remember(usage, usageOwner) { usage.accessRevision(usageOwner) }.collectAsState().value
    } else null
    LaunchedEffect(prepareUsage, usageOwner, usage, store.directoryVerified, usageRevision) {
        if (prepareUsage && usageOwner != null) {
            usage?.prepare(usageOwner, online = store.directoryVerified, onUnauthorized = onUnauthorized)
        }
    }
    val showDetails = page == "capabilities"
    val readAgain: (() -> Unit)? =
        if (activeProfile != null && store.directoryVerified && !store.loginExpired && !store.directoryDenied &&
            activeProfile in store.directory?.profiles.orEmpty() && onRefreshCapabilities != null
        ) {
            { onRefreshCapabilities(activeProfile, true) }
        } else {
            null
        }
    val refreshSkills: (() -> Unit)? = if (activeProfile != null && readAgain != null && onSkillsChanged != null) {
        { onSkillsChanged(activeProfile) }
    } else readAgain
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
                    SettingsProgress()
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
        "storage", "about-storage" -> {
            val parent = if (page == "about-storage") "about" else ""
            if (storage != null) {
                key(storage.owner) { DataAndStorage(storage) { page = parent } }
            } else {
                LaunchedEffect(Unit) { page = parent }
            }
        }
        "about" -> childStates.SaveableStateProvider("about") {
            val current = savedServers.firstOrNull { it.isCurrent }
            AboutHermes(
                onBack = { page = "" },
                server = current,
                check =
                    if (current != null && onCheckServer != null) {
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
        "mode" ->
            ProfileSettingsLayout("使用模式", { page = "" }) {
                SettingsSegmentedGroup {
                    UsageMode.entries.forEachIndexed { index, mode ->
                        ProfileSettingsRow(
                            title = mode.label,
                            trailing = {
                                if (mode == usageMode) AppIcon(AppIconName.Check, tint = MaterialTheme.colorScheme.primary, contentDescription = "当前模式")
                            },
                            value = if (mode == UsageMode.Minimal) "直接进入私聊" else "",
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
            )
        "bots" -> childStates.SaveableStateProvider("bots") {
            val managementCallbacks =
                resolveBotManagementCallbacks(
                    quickActions = quickPanelActions,
                    explicitOnOpenTasks = onOpenAgentTasks,
                    explicitOnOpenMemory = onOpenAgentMemory,
                    explicitOnOpenStats = onOpenAgentStats,
                    explicitOnSaveExportedArchive = onSaveExportedArchive,
                    defaultOnNewChat = onMessageBot?.let { open -> { target -> open(target, true) } },
                    defaultOnSwitchModel = { target ->
                        selectedProfile = target
                        fromManagement = true
                        onSelectedProfileChange?.invoke(target)
                        page = "bot"
                    },
                    defaultOnOpenMemory =
                        if (localMemoryClient != null ||
                            (phoneApi != null && "default" in store.directory?.profiles.orEmpty())
                        ) {
                            { target ->
                                selectedProfile = target
                                fromManagement = true
                                onSelectedProfileChange?.invoke(target)
                                page = "memory"
                            }
                        } else {
                            null
                        },
                    defaultOnOpenCapabilities =
                        if (showCapabilities) {
                            { target ->
                                selectedProfile = target
                                fromManagement = true
                                onSelectedProfileChange?.invoke(target)
                                onRefreshCapabilities?.invoke(target, false)
                                page = "capabilities"
                            }
                        } else {
                            null
                        },
                    defaultOnOpenStats =
                        if (usage != null &&
                            analyticsOwner != null &&
                            !store.loginExpired &&
                            !store.directoryDenied
                        ) {
                            { target ->
                                if (onSelectedProfileChange != null || target == analyticsOwner.profile) {
                                    selectedProfile = target
                                    fromManagement = true
                                    onSelectedProfileChange?.invoke(target)
                                    page = "usage"
                                }
                            }
                        } else {
                            null
                        },
                    defaultOnSaveExportedArchive = { rawFileName, mimeType, bytes ->
                        val safeName = sanitizeExportArchiveFileName(rawFileName, mimeType)
                        pendingArchiveExport = PendingAgentArchiveExport(safeName, mimeType, bytes)
                        try {
                            saveArchiveLauncher.launch(safeName)
                        } catch (_: ActivityNotFoundException) {
                            pendingArchiveExport = null
                            Toast
                                .makeText(context, "当前设备未找到可用的文件保存应用", Toast.LENGTH_SHORT)
                                .show()
                        }
                    },
                )
            BotManagementScreen(
                store = store,
                preferences = preferences,
                creator = botCreator,
                creationModels = creationModels,
                distributionClient = distributionClient,
                profileClient = profileClient,
                onNewChat = managementCallbacks.onNewChat,
                onSwitchModel = managementCallbacks.onSwitchModel,
                onOpenTasks = managementCallbacks.onOpenTasks,
                onOpenMemory = managementCallbacks.onOpenMemory,
                onOpenCapabilities = managementCallbacks.onOpenCapabilities,
                onOpenStats = managementCallbacks.onOpenStats,
                onSaveExportedArchive = managementCallbacks.onSaveExportedArchive,
                onBack = { page = "" },
                onSelect = {
                    selectedProfile = it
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
                    profile = activeProfile,
                    onBack = { if (openBot) onBack() else page = if (fromManagement) "bots" else "" },
                    onChanged = onProfileChanged,
                    onSelectProfile = {
                        val next = it ?: primary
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
            if (activeProfile == null || !showCapabilities || store.loginExpired ||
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
                    )
                }
            }
        }
        "conversations" -> {
            ProfileSettingsLayout("消息与会话", { page = "" }) {
                SettingsSectionHeader("回复时发送新消息")
                SettingsChoiceLine(RunningInput.entries, preferences.runningInput(), { it.label }, select = preferences::setRunningInput)
                ResultReminderSettings(
                    activeProfile,
                    store.directory?.profiles.orEmpty().filter {
                        canDisplayBotProfile(it, store.directory, store.directoryVerified, store.directoryDenied)
                    },
                )
                val actions = listOfNotNull(
                    onOpenListeningQueue?.takeIf { listeningQueueCount > 0 }?.let { Triple("收听队列", R.drawable.ic_listening, it) },
                    onStartMultiSelectDelete?.let { Triple("多选批量删除", R.drawable.ic_delete, it) },
                    cleanup?.takeIf { onCountEmptySessions != null && onDeleteEmptySessions != null }?.let { Triple("清理空会话", R.drawable.ic_comment, { showEmptyCleanupDialog = true }) },
                )
                if (actions.isNotEmpty()) SettingsSegmentedGroup {
                    actions.forEachIndexed { index, (label, icon, select) ->
                        ProfileSettingsRow(
                            title = label, iconRes = icon, index = index, count = actions.size,
                            showChevron = false, onClick = select,
                        )
                    }
                }
            }
            if (showEmptyCleanupDialog && cleanup != null && onCountEmptySessions != null && onDeleteEmptySessions != null) {
                EmptySessionsCleanupDialog(
                    target = cleanup,
                    onCountEmpty = onCountEmptySessions,
                    onDeleteEmpty = onDeleteEmptySessions,
                    onDismiss = { showEmptyCleanupDialog = false },
                )
            }
        }
        "phone" ->
            ProfileSettingsPrompts(
                preferences = preferences,
                chatContract = chatContract.takeIf { sameProfile },
                profile = activeProfile,
                owner = voiceOwner,
                onBack = { page = "" },
            )
        "assist" -> ProfileSettingsAssistance(activeProfile) { page = "" }
        "servers" -> {
            val scheme = MaterialTheme.colorScheme
            val back = {
                if (openServers) {
                    onBack()
                } else {
                    page = ""
                }
                Unit
            }
            val showCloudRow = shouldShowCloudDiscoveryRow(cloudMachines) ||
                (!cloudDiscoveryChecked && onOpenCloudMachines != null)
            LaunchedEffect(Unit) { onOpenServers?.invoke() }
            LaunchedEffect(cloudExpanded, showCloudRow) {
                if (cloudExpanded && showCloudRow) onOpenCloudMachines?.invoke()
            }
            val expandedEntry = serverEntries.singleOrNull { it.originKey == expandedServerKey }
            LaunchedEffect(expandedServerKey, expandedEntry?.signedIn, expandedEntry?.checkingLogin) {
                if (expandedEntry != null && !expandedEntry.checkingLogin && !expandedEntry.signedIn &&
                    expandedEntry.originKey != phoneOrigin.toString()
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
                                subtitle = cloudMachines.machines.size.takeIf { it > 0 && !cloudExpanded }?.let { "$it 台" },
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
            }

            if (showAddServerDialog) {
                AddHttpsServerDialog(
                    onAdd = { server ->
                        if (onAddServer != null) {
                            onAddServer(server)
                        } else {
                            onAddCloudMachineServer?.invoke(server)
                            Result.success(Unit)
                        }
                    },
                    onDismiss = { showAddServerDialog = false },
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
                AlertDialog(
                    onDismissRequest = { pendingRemoveServer = null },
                    containerColor = scheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(28.dp),
                    title = {
                        Text(
                            text = "移除这台服务器？",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    },
                    text = {
                        Text(
                            text = serverRemovalExplanation(target.address),
                            color = scheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    confirmButton = {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            HermesButton(
                                text = "取消",
                                onClick = { pendingRemoveServer = null },
                                style = HermesButtonStyle.Tonal,
                                modifier = Modifier.weight(1f),
                            )
                            HermesButton(
                                text = "确认移除",
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    val key = target.originKey
                                    pendingRemoveServer = null
                                    if (expandedServerKey == key) expandedServerKey = null
                                    onRemoveServer?.invoke(key)
                                },
                                style = HermesButtonStyle.Danger,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    },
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
            ProfileSettingsLayout("设置", onBack, bottom = bottom, scrollState = homeScroll) {
                val current = serverEntries.firstOrNull { it.isCurrent }
                SettingsHomeRow(
                    title = current?.shortName() ?: serverAddress?.removePrefix("https://") ?: "服务器与账号",
                    icon = R.drawable.ic_server,
                    status = { ServerConnection(current?.health) },
                    onClick = { page = "servers" },
                )
                rememberAppUpdates()?.let { AppUpdateEntry(it, home = true) }
                if (usageMode == UsageMode.Minimal) {
                    SettingsHomeRow("使用模式", R.drawable.ic_panels_vertical, value = usageMode.label) { page = "mode" }
                    return@ProfileSettingsLayout
                }

                SettingsSectionHeader("Bot")
                SettingsSegmentedGroup {
                    val count = if (showCapabilities) 3 else 2
                    SettingsHomeRow("Bot 管理", R.drawable.ic_robot, 0, count) {
                        fromManagement = false
                        page = "bots"
                    }
                    SettingsHomeRow("Bot 资料", R.drawable.ic_account, 1, count, value = activeProfileLabel) {
                        fromManagement = false
                        page = "bot"
                    }
                    if (showCapabilities) {
                        SettingsHomeRow("Bot 能力", R.drawable.ic_tool, 2, count) {
                            fromManagement = false
                            page = "capabilities"
                        }
                    }
                }

                SettingsSectionHeader("偏好")
                SettingsSegmentedGroup {
                    val first = if (onUsageMode == null) 0 else 1
                    val count = 5 + first
                    if (onUsageMode != null) {
                        SettingsHomeRow("使用模式", R.drawable.ic_panels_vertical, 0, count, value = usageMode.label) { page = "mode" }
                    }
                    SettingsHomeRow("外观与主题", R.drawable.ic_palette, first, count) { page = "appearance" }
                    SettingsHomeRow("消息与会话", R.drawable.ic_comment, first + 1, count, value = preferences.runningInput().label) {
                        page = "conversations"
                    }
                    SettingsHomeRow("语音偏好", R.drawable.ic_mic, first + 2, count) { page = "voice" }
                    SettingsHomeRow("系统提示词", R.drawable.ic_brain, first + 3, count) { page = "phone" }
                    SettingsHomeRow("自动化", R.drawable.ic_bolt, first + 4, count) { page = "assist" }
                }
                val sessionRows =
                    listOfNotNull(
                        onOpenArchive?.let { Triple("已归档", R.drawable.ic_archive, it) },
                        usageOwner?.let {
                            Triple(
                                "用量统计",
                                R.drawable.ic_analytics,
                                {
                                    fromManagement = false
                                    page = "usage"
                                },
                            )
                        },
                    )
                if (sessionRows.isNotEmpty()) {
                    SettingsSectionHeader("会话")
                    SettingsSegmentedGroup {
                        sessionRows.forEachIndexed { index, (label, icon, select) ->
                            SettingsHomeRow(label, icon, index, sessionRows.size, onClick = select)
                        }
                    }
                }
                SettingsSectionHeader("应用")
                SettingsSegmentedGroup {
                    val count = if (storage != null) 2 else 1
                    if (storage != null) SettingsHomeRow("数据与存储", R.drawable.ic_attach_file, 0, count) { page = "storage" }
                    SettingsHomeRow("关于 Hermes", R.drawable.ic_info, count - 1, count) { page = "about" }
                }
            }
        }
    }
}

internal fun SettingsServerEntry.shortName(): String =
    nickname ?: address.removePrefix("https://").trimEnd('/').ifBlank { name }

internal fun serverConnectionText(health: ServerHealthSnapshot?): String =
    when (health?.state) {
        ServerHealthState.HEALTHY -> "在线"
        ServerHealthState.GATEWAY_STOPPED -> "服务暂停"
        ServerHealthState.UNREACHABLE -> "离线"
        ServerHealthState.UNKNOWN -> "状态未知"
        ServerHealthState.CHECKING, null -> "连接中"
    }

@Composable
private fun ServerConnection(health: ServerHealthSnapshot?) {
    val colors = LocalHermesSemanticColors.current
    val tint =
        when (health?.state) {
            ServerHealthState.HEALTHY -> colors.success
            ServerHealthState.UNREACHABLE -> colors.danger
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(tint))
        Text(serverConnectionText(health), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SettingsServerExpandableCard(
    entry: SettingsServerEntry,

    expanded: Boolean,
    index: Int,
    totalCount: Int,
    canRemove: Boolean,
    onToggleExpand: () -> Unit,
    onSwitchToServer: () -> Unit,
    onStartNousLogin: (suspend (String) -> Result<Unit>)?,
    onRetryDiscovery: (() -> Unit)?,
    onPasswordLogin: (suspend (String, String, String, CharArray) -> Result<Unit>)?,
    onSignOutCurrent: () -> Unit,
    onRename: (() -> Unit)?,

    useAfterLogin: Boolean,
    onRequestRemove: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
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
    var nousLogin by remember(entry.originKey) { mutableStateOf<Job?>(null) }
    LaunchedEffect(entry.originKey, expanded) {
        if (!expanded) nousLogin?.cancel()
    }
    var passwordPhase by remember(entry.originKey, entry.signedIn) {
        mutableStateOf(if (entry.signedIn) InlineLoginButtonPhase.SIGNED_IN else InlineLoginButtonPhase.IDLE)
    }
    var authError by remember(entry.originKey, entry.signedIn) { mutableStateOf<String?>(null) }
    var username by remember(entry.originKey) { mutableStateOf("") }
    var passwordInput by remember(entry.originKey) { mutableStateOf("") }
    var showPassword by remember(entry.originKey) { mutableStateOf(false) }

    val statusDotColor =
        when (entry.health?.state) {
            ServerHealthState.HEALTHY -> semantic.success
            ServerHealthState.UNKNOWN, ServerHealthState.CHECKING, ServerHealthState.GATEWAY_STOPPED -> semantic.warning
            ServerHealthState.UNREACHABLE -> semantic.danger
            null -> scheme.onSurfaceVariant
        }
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
                    entry.checkingLogin -> serverConnectionText(entry.health)
                    !entry.signedIn -> "需登录"
                    expanded && entry.nickname != null -> entry.address
                    else -> serverConnectionText(entry.health)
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
                if (!entry.isCurrent && entry.signedIn) {
                    HermesButton(
                        text = "切换服务器",
                        onClick = onSwitchToServer,
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (!entry.checkingLogin && !entry.signedIn && onStartNousLogin == null && (passwordProvider == null || onPasswordLogin == null)) {
                    if (entry.discoveryPending && entry.discoveryError == null) {
                        SettingsProgress()
                    } else {
                        Text(
                            text = if (entry.discoveryError == null) "此服务器不支持手机登录" else "无法连接，请检查服务器地址和网络",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (onRetryDiscovery != null) {
                            HermesButton(text = "重试", style = HermesButtonStyle.Text, onClick = onRetryDiscovery)
                        }
                    }
                }

                if (!entry.checkingLogin && !entry.signedIn && (onStartNousLogin != null || (passwordProvider != null && onPasswordLogin != null))) {
                    if (passwordProvider != null && onStartNousLogin != null && onPasswordLogin != null) {
                        HermesSegmentedControl(
                            options = listOf("Nous 登录", "密码登录"),
                            selectedIndex = authSegmentIndex,
                            enabled = nousLogin == null && passwordPhase != InlineLoginButtonPhase.SIGNING_IN,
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
                        val busy = passwordPhase == InlineLoginButtonPhase.SIGNING_IN
                        OutlinedTextField(
                            value = username,
                            onValueChange = {
                                username = it
                                authError = null
                            },
                            enabled = !busy,
                            singleLine = true,
                            label = { Text("账号") },
                            modifier = Modifier.fillMaxWidth(),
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
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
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
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(16.dp),
                        )
                        HermesButton(
                            text = inlineLoginButtonLabel(passwordPhase, "密码登录"),
                            onClick = {
                                val chars = passwordInput.toCharArray()
                                passwordInput = ""
                                passwordPhase = InlineLoginButtonPhase.SIGNING_IN
                                authError = null
                                scope.launch {
                                    try {
                                        val res = onPasswordLogin(entry.originKey, passwordProvider.name, username.trim(), chars)
                                        res
                                            .onSuccess {
                                                passwordPhase = InlineLoginButtonPhase.SIGNED_IN
                                                if (stillChoosing) onSwitchToServer()
                                            }.onFailure { err ->
                                                passwordPhase = InlineLoginButtonPhase.FAILED
                                                authError = (err as? ApiException)?.message?.takeIf(String::isNotBlank) ?: "登录失败，请重试"
                                            }
                                    } finally {
                                        chars.fill('\u0000')
                                    }
                                }
                            },
                            style = HermesButtonStyle.Primary,
                            enabled = !busy && username.isNotBlank() && passwordInput.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else if (onStartNousLogin != null) {
                        val busy = nousPhase == InlineLoginButtonPhase.SIGNING_IN
                        HermesButton(
                            text = inlineLoginButtonLabel(nousPhase, "Nous 登录"),
                            onClick = {
                                if (nousLogin != null) return@HermesButton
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
                                            if (nousLogin === coroutineContext[Job]) {
                                                nousLogin = null
                                                if (nousPhase == InlineLoginButtonPhase.SIGNING_IN) nousPhase = InlineLoginButtonPhase.IDLE
                                            }
                                        }
                                    }
                                nousLogin = attempt
                                attempt.start()
                            },
                            style = HermesButtonStyle.Primary,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (busy) {
                            HermesButton(
                                text = "取消登录",
                                onClick = { nousLogin?.cancel() },
                                style = HermesButtonStyle.Text,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    if (!authError.isNullOrBlank()) {
                        SettingsNoticeCard(text = authError.orEmpty(), tone = HermesBadgeTone.Danger)
                    }
                }

                if (onRename != null) {
                    HermesButton(text = "本机备注", onClick = onRename, style = HermesButtonStyle.Text)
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
            SettingsProgress()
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
                            else -> "状态未知"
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
