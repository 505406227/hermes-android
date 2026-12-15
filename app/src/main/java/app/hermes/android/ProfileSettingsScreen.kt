package app.hermes.android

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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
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
)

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
    connectionStatus: String?,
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
            health =
                if (!connectionStatus.isNullOrBlank()) {
                    ServerHealthSnapshot(
                        originKey = address,
                        state =
                            when {
                                "未连接" in connectionStatus || "无法" in connectionStatus || "失败" in connectionStatus ->
                                    ServerHealthState.UNREACHABLE
                                "连接中" in connectionStatus || "重连" in connectionStatus ->
                                    ServerHealthState.CHECKING
                                "已连接" in connectionStatus -> ServerHealthState.HEALTHY
                                else -> ServerHealthState.UNKNOWN
                            },
                    )
                } else {
                    null
                },
            isCurrent = true,
            signedIn = account != null,
            accountLabel = account?.primaryLabel ?: if (account != null) "已登录账号" else null,
            accountSubLabel = subLabel?.takeIf(String::isNotBlank),
        ),
    )
}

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
    onSelectedProfileChange: ((String?) -> Unit)? = null,
    serverAddress: String? = null,
    connectionStatus: String? = null,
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
    onRefreshCloudMachines: (() -> Unit)? = null,
    onAddCloudMachineServer: ((DashboardServer) -> Unit)? = null,
    voiceOwner: String? = null,
    serverTtsSupported: Boolean = false,
    onOpenListeningQueue: (() -> Unit)? = null,
    listeningQueueCount: Int = 0,
    onStartMultiSelectDelete: (() -> Unit)? = null,
    onCountEmptySessions: (suspend () -> Result<Int>)? = null,
    onDeleteEmptySessions: (suspend () -> Result<Int>)? = null,
    openBot: Boolean = false,
    usageMode: UsageMode = UsageMode.Standard,
    onUsageMode: ((UsageMode) -> Unit)? = null,
    bottom: (@Composable () -> Unit)? = null,
    onOpenAnalytics: (() -> Unit)? = null,
    onOpenArchive: (() -> Unit)? = null,
    storage: StorageAccess? = null,
    onMessageBot: ((String) -> Unit)? = null,
    creationModels: ((String) -> BotCreationCatalog)? = null,
) {
    val haptics = LocalHapticFeedback.current
    val reducedMotion = rememberReducedMotion()
    val expandEnter = if (reducedMotion) EnterTransition.None else fadeIn(tween(160)) + expandVertically(tween(160))
    val expandExit = if (reducedMotion) ExitTransition.None else fadeOut(tween(140)) + shrinkVertically(tween(140))
    val openServers = initialExpandedSection == ConsolidatedSettingsSection.SERVER_ACCOUNT
    var page by rememberSaveable(preferences, openBot, initialExpandedSection, serverToLogin) {
        mutableStateOf(
            when {
                openBot -> "bot"
                openServers -> "servers"
                initialExpandedSection == ConsolidatedSettingsSection.VOICE_AND_LISTENING -> "voice"
                else -> ""
            },
        )
    }
    var selectedProfile by rememberSaveable(preferences) { mutableStateOf(profile) }
    var fromManagement by rememberSaveable(preferences) { mutableStateOf(false) }
    var initialDefault by rememberSaveable(preferences) { mutableStateOf(store.directory?.defaultProfile) }

    val serverEntries =
        remember(savedServers, serverAddress, connectionStatus, accountInfo) {
            resolveConsolidatedServerEntries(savedServers, serverAddress, connectionStatus, accountInfo)
        }
    var expandedServerKey by rememberSaveable(preferences, initialExpandedSection, serverToLogin) {
        mutableStateOf(serverToLogin ?: serverEntries.singleOrNull { it.isCurrent }?.originKey)
    }
    var useServer by remember(preferences, serverToLogin) { mutableStateOf(serverToLogin) }
    var editingServer by remember { mutableStateOf<SettingsServerEntry?>(null) }
    var signingOut by remember { mutableStateOf<SettingsServerEntry?>(null) }
    var cloudExpanded by rememberSaveable(preferences) { mutableStateOf(false) }
    var capabilitiesExpanded by rememberSaveable(preferences, initialExpandedSection) {
        mutableStateOf(initialExpandedSection == ConsolidatedSettingsSection.BOT_AND_CAPABILITIES)
    }
    var showAddServerDialog by remember { mutableStateOf(false) }
    var pendingRemoveServer by remember { mutableStateOf<SettingsServerEntry?>(null) }
    var showEmptyCleanupDialog by remember { mutableStateOf(false) }
    var emptyCleanupDoneText by remember { mutableStateOf<String?>(null) }

    val primary = store.directory?.defaultProfile
    LaunchedEffect(primary) { if (initialDefault == null) initialDefault = primary }
    val activeProfile = selectedProfile ?: initialDefault
    LaunchedEffect(activeProfile) { onSelectedProfileChange?.invoke(activeProfile) }
    val activeProfileLabel = activeProfile?.let { store.summaries[it]?.label ?: it } ?: "当前 Bot"
    val sameProfile =
        activeProfile != null &&
            activeProfile == snapshotProfile &&
            canDisplayBotProfile(activeProfile, store.directory, store.directoryVerified, store.directoryDenied)
    val currentSnapshot = capabilitySnapshot.takeIf { sameProfile }
    val showCapabilities = onRefreshCapabilities != null || currentSnapshot != null

    val showDetails = page == "bot" || page.isEmpty() && capabilitiesExpanded
    LaunchedEffect(showDetails, activeProfile, store.directoryVerified) {
        if (showDetails &&
            activeProfile != null &&
            store.directoryVerified &&
            !store.loginExpired &&
            !store.directoryDenied &&
            activeProfile in store.directory?.profiles.orEmpty() &&
            currentSnapshot?.skillsLoading != true &&
            currentSnapshot?.mcpLoading != true &&
            currentSnapshot?.memoryLoading != true
        ) {
            onRefreshCapabilities?.invoke(activeProfile, false)
        }
    }

    when (page) {
        "voice" -> ProfileVoiceSettings(voiceOwner, store, serverTtsSupported) { page = "" }
        "storage" -> {
            if (storage != null) {
                key(storage.owner) { DataAndStorage(storage) { page = "" } }
            } else {
                LaunchedEffect(Unit) { page = "" }
            }
        }
        "about" -> {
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
                        { page = "storage" }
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
                            value = if (mode == usageMode) "当前模式" else "",
                            index = index,
                            count = UsageMode.entries.size,
                            showChevron = false,
                        ) {
                            page = ""
                            if (mode != usageMode) onUsageMode?.invoke(mode)
                        }
                    }
                }
                Text("极简模式直接进入私聊，保留草稿和历史会话。切换模式不会更改审批或工具权限。")
            }
        "appearance" ->
            ProfileSettingsAppearance(
                onBack = { page = "" },
                preferences = themePreferences,
            )
        "bots" ->
            BotManagementScreen(
                store = store,
                preferences = preferences,
                creator = botCreator,
                creationModels = creationModels,
                onBack = { page = "" },
                onSelect = {
                    selectedProfile = it
                    fromManagement = true
                    onSelectedProfileChange?.invoke(it)
                    page = "bot"
                },
            )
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
                    onRefreshCapabilities =
                        if (activeProfile != null && onRefreshCapabilities != null && store.directoryVerified) {
                            { onRefreshCapabilities(activeProfile, true) }
                        } else {
                            null
                        },
                    onMessage = onMessageBot,
                )
            }
        "phone" ->
            ProfileSettingsPrompts(
                preferences = preferences,
                chatContract = chatContract.takeIf { sameProfile },
                profile = activeProfile,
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
            ProfileSettingsLayout("服务器与账号", back) {
                SettingsSegmentedGroup {
                    serverNotice?.let { SettingsNoticeCard(text = it, tone = HermesBadgeTone.Secondary) }
                    val showCloudRow = shouldShowCloudDiscoveryRow(cloudMachines)
                    val totalServerCards = serverEntries.size + 1 + if (showCloudRow) 1 else 0
                    val addRowIndex = serverEntries.size
                    serverEntries.forEachIndexed { idx, entry ->
                        key(entry.originKey) {
                            val expanded = expandedServerKey == entry.originKey
                            SettingsServerExpandableCard(
                                entry = entry,
                                connectionStatusFallback = if (entry.isCurrent) connectionStatus else null,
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
                                onCheck = onCheckServer?.let { check -> { check(entry.originKey) } },
                                onSignOutCurrent = { signingOut = entry },
                                useAfterLogin = useServer == entry.originKey,
                                onRequestRemove = { pendingRemoveServer = entry },
                            )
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
                            subtitle = "仅支持 HTTPS 根地址，保留各服务器隔离记录",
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
                                    if (cloudMachines.machines.isNotEmpty()) {
                                        "发现 ${cloudMachines.machines.size} 台云端节点"
                                    } else {
                                        "查看在线云端节点，不唤醒休眠机"
                                    },
                                icon = AppIconName.Cloud,
                                trailingContent = {
                                    AppIcon(
                                        name = AppIconName.ChevronDown,
                                        size = 16.dp,
                                        tint = scheme.onSurfaceVariant,
                                        modifier = Modifier.hermesChevron(open = cloudExpanded, closedDegrees = 0f, openDegrees = 180f),
                                    )
                                },
                                onClick = { cloudExpanded = !cloudExpanded },
                            )
                            AnimatedVisibility(
                                visible = cloudExpanded,
                                enter = expandEnter,
                                exit = expandExit,
                            ) {
                                CloudMachinesReadOnlyInlinePanel(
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
                        title = "认领旧版本机数据",
                        value = "将旧版保留的记录归入当前账号",
                        index = 0,
                        count = 1,
                        onClick = onClaimLegacy,
                    )
                }
                if (serverEntries.any { it.isCurrent } && shouldShowBottomSignOutRow(serverEntries, expandedServerKey)) {
                    ProfileSettingsRow(
                        title = "退出此服务器",
                        value = "清除此服务器在本设备上的登录凭据，保留你的草稿、阅读位置和队列。",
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
            val scheme = MaterialTheme.colorScheme
            val appearanceSummary = themePreferences?.summary() ?: LocalHermesAppearance.current.summary()
            val capabilitiesSummary =
                buildList {
                    currentSnapshot
                        ?.runtimeSummary
                        ?.model
                        ?.takeIf { it.isNotBlank() }
                        ?.let(::add)
                    if (currentSnapshot?.skills != null) add("Skills")
                    if (currentSnapshot?.mcpServers != null) add("MCP")
                    if (currentSnapshot?.memorySummary != null) add("Memory")
                }.joinToString(" · ").ifEmpty { "技能目录、MCP 摘要与记忆元数据" }

            ProfileSettingsLayout("设置", onBack, bottom = bottom) {
                val current = serverEntries.firstOrNull { it.isCurrent }
                val address = current?.address ?: serverAddress
                val identity = current?.accountLabel?.takeUnless { it.isBlank() }
                ProfileSettingsRow(
                    title = ConsolidatedSettingsSection.SERVER_ACCOUNT.title,
                    value = listOfNotNull(current?.nickname, address, identity).distinct().joinToString(" · "),
                    onClick = {
                        if (serverEntries.size == 1) expandedServerKey = current?.originKey
                        page = "servers"
                    },
                )
                if (usageMode == UsageMode.Minimal) {
                    ProfileSettingsRow("使用模式", usageMode.label) { page = "mode" }
                    return@ProfileSettingsLayout
                }

                // =========================================================================
                // 2. Bot 管理、资料和能力
                // =========================================================================
                SettingsSectionHeader(ConsolidatedSettingsSection.BOT_AND_CAPABILITIES.title)
                SettingsSegmentedGroup {
                    HermesListRow(
                        title = "Bot 管理",
                        modifier = Modifier.hermesSegmentedCard(0, 1),
                        subtitle = "全部 Bot、全局审批设置与创建",
                        icon = AppIconName.Settings,
                        trailingContent = { AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant) },
                        onClick = { page = "bots" },
                    )
                }
                SettingsSegmentedGroup {
                    val botSectionCount = if (showCapabilities) 2 else 1
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 0, count = botSectionCount)
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        HermesListRow(
                            title = "Bot 资料",
                            subtitle = "$activeProfileLabel · 名字、简介、人设、模型、默认审批与头像",
                            leadingContent = {
                                BotAvatar(
                                    botKey = activeProfile?.takeIf { store.avatarGrant(it) != null },
                                    size = 28.dp,
                                    bitmap = activeProfile?.let(store.avatars::get),
                                )
                            },
                            trailingContent = {
                                AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant)
                            },
                            onClick = {
                                fromManagement = false
                                page = "bot"
                            },
                        )
                    }
                    if (showCapabilities) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = 1, count = botSectionCount)
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                        ) {
                            HermesListRow(
                                title = "运行摘要与能力",
                                subtitle = capabilitiesSummary,
                                icon = AppIconName.Tool,
                                trailingContent = {
                                    AppIcon(
                                        name = AppIconName.ChevronDown,
                                        size = 16.dp,
                                        tint = scheme.onSurfaceVariant,
                                        modifier =
                                            Modifier.hermesChevron(
                                                open = capabilitiesExpanded,
                                                closedDegrees = 0f,
                                                openDegrees = 180f,
                                            ),
                                    )
                                },
                                onClick = { capabilitiesExpanded = !capabilitiesExpanded },
                            )
                            AnimatedVisibility(
                                visible = capabilitiesExpanded,
                                enter = expandEnter,
                                exit = expandExit,
                            ) {
                                Box(modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp)) {
                                    BotCapabilitiesInlineContent(
                                        profileLabel = activeProfileLabel,
                                        snapshot = currentSnapshot ?: ProfileCapabilitySnapshot(),
                                        targetProfile = activeProfile,
                                        defaultProfile = primary,
                                        onRefresh =
                                            if (activeProfile != null && onRefreshCapabilities != null) {
                                                { onRefreshCapabilities(activeProfile, true) }
                                            } else {
                                                null
                                            },
                                    )
                                }
                            }
                        }
                    }
                }

                // =========================================================================
                // 4. 外观与主题
                // =========================================================================
                SettingsSectionHeader(ConsolidatedSettingsSection.APPEARANCE.title)
                if (onUsageMode != null) {
                    ProfileSettingsRow("使用模式", usageMode.label) { page = "mode" }
                }
                SettingsSegmentedGroup {
                    ProfileSettingsRow(
                        title = "外观与主题",
                        value = appearanceSummary,
                        iconRes = R.drawable.ic_palette,
                        index = 0,
                        count = 1,
                    ) { page = "appearance" }
                }

                SettingsSectionHeader(ConsolidatedSettingsSection.VOICE_AND_LISTENING.title)
                SettingsSegmentedGroup {
                    val voiceRows = if (onOpenListeningQueue != null) 2 else 1
                    ProfileSettingsRow("语音偏好", index = 0, count = voiceRows) { page = "voice" }
                    if (onOpenListeningQueue != null) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .hermesSegmentedCard(index = 1, count = voiceRows)
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                        ) {
                            HermesListRow(
                                title = "收听队列",
                                subtitle = if (listeningQueueCount > 0) "队列中有 $listeningQueueCount 条待朗读" else "管理朗读播放顺序与暂停",
                                icon = AppIconName.Mic,
                                trailingContent = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (listeningQueueCount > 0) {
                                            HermesCountBadge(count = listeningQueueCount)
                                        }
                                        AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant)
                                    }
                                },
                                onClick = onOpenListeningQueue,
                            )
                        }
                    }
                }

                // =========================================================================
                // 6. 手机体验（系统提示词 + 自动化）
                // =========================================================================
                SettingsSectionHeader(ConsolidatedSettingsSection.PHONE_EXPERIENCE.title)
                SettingsSegmentedGroup {
                    ProfileSettingsRow(
                        title = "系统提示词",
                        value = "$activeProfileLabel · 区块、条件与发送预览",
                        iconRes = R.drawable.ic_edit,
                        index = 0,
                        count = 2,
                    ) { page = "phone" }
                    ProfileSettingsRow(
                        title = "自动化",
                        value = "共享日历忙闲、读取其他 App 页面、填入回复",
                        iconRes = R.drawable.ic_phone_assist_page,
                        index = 1,
                        count = 2,
                    ) { page = "assist" }
                }

                // =========================================================================
                // 由服务端维护归档状态。
                // =========================================================================
                SettingsSectionHeader(ConsolidatedSettingsSection.SESSION_MAINTENANCE.title)
                SettingsSegmentedGroup {
                    val options = RunningInput.entries
                    options.forEachIndexed { index, value ->
                        val current = preferences.runningInput() == value
                        HermesListRow(
                            title = value.label,
                            subtitle =
                                if (value == RunningInput.Queue) {
                                    "当前回复完成后按顺序发送"
                                } else {
                                    "运行中发送新文字时插话，附件或不支持时排队"
                                },
                            selected = current,
                            modifier = Modifier.hermesSegmentedCard(index, options.size),
                            trailingContent = {
                                if (current) AppIcon(AppIconName.Check, size = 18.dp, tint = scheme.primary)
                            },
                            onClick = { preferences.setRunningInput(value) },
                        )
                    }
                }
                if (!emptyCleanupDoneText.isNullOrBlank()) {
                    SettingsNoticeCard(text = emptyCleanupDoneText.orEmpty(), tone = HermesBadgeTone.Success)
                }
                SettingsSegmentedGroup {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 0, count = 2)
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        HermesListRow(
                            title = "多选批量删除",
                            subtitle = "返回侧边栏勾选多条会话并批量删除（默认跳过置顶）",
                            icon = AppIconName.Trash,
                            enabled = onStartMultiSelectDelete != null,
                            trailingContent = {
                                AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant)
                            },
                            onClick = { onStartMultiSelectDelete?.invoke() },
                        )
                    }
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .hermesSegmentedCard(index = 1, count = 2)
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        HermesListRow(
                            title = "清理空会话",
                            subtitle = "先统计无消息空会话数量，再确认清理",
                            icon = AppIconName.Archive,
                            enabled = onCountEmptySessions != null,
                            trailingContent = {
                                AppIcon(AppIconName.ChevronRight, size = 16.dp, tint = scheme.onSurfaceVariant)
                            },
                            onClick = { showEmptyCleanupDialog = true },
                        )
                    }
                }
                if (onOpenArchive != null) ProfileSettingsRow("已归档", onClick = onOpenArchive)
                if (onOpenAnalytics != null) ProfileSettingsRow("用量统计", onClick = onOpenAnalytics)
                SettingsSectionHeader("应用")
                SettingsSegmentedGroup {
                    if (storage != null) ProfileSettingsRow("数据与存储", index = 0, count = 2) { page = "storage" }
                    ProfileSettingsRow("关于 Hermes", index = if (storage != null) 1 else 0, count = if (storage != null) 2 else 1) {
                        page = "about"
                    }
                }
            }

            if (showEmptyCleanupDialog) {
                EmptySessionsCleanupDialog(
                    onCountEmpty = onCountEmptySessions,
                    onDeleteEmpty = onDeleteEmptySessions,
                    onDismiss = { showEmptyCleanupDialog = false },
                    onCompleted = { count ->
                        emptyCleanupDoneText = "已清理 $count 条空会话"
                    },
                )
            }
        }
    }
}

@Composable
private fun SettingsServerExpandableCard(
    entry: SettingsServerEntry,
    connectionStatusFallback: String?,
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
    onCheck: (() -> Unit)?,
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
    var passwordPhase by remember(entry.originKey, entry.signedIn) {
        mutableStateOf(if (entry.signedIn) InlineLoginButtonPhase.SIGNED_IN else InlineLoginButtonPhase.IDLE)
    }
    var authError by remember(entry.originKey) { mutableStateOf<String?>(null) }
    var username by remember(entry.originKey) { mutableStateOf("") }
    var passwordInput by remember(entry.originKey) { mutableStateOf("") }
    var showPassword by remember(entry.originKey) { mutableStateOf(false) }

    val statusDotColor =
        when (entry.health?.state) {
            ServerHealthState.HEALTHY -> semantic.success
            ServerHealthState.UNKNOWN, ServerHealthState.CHECKING, ServerHealthState.GATEWAY_STOPPED -> semantic.warning
            ServerHealthState.UNREACHABLE -> semantic.danger
            null -> if (entry.isCurrent) semantic.success else scheme.onSurfaceVariant
        }
    val statusSummary =
        connectionStatusFallback?.takeIf(String::isNotBlank)
            ?: formatSidebarServerHealthSubtitle(entry.health)

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .hermesSegmentedCard(index = index, count = totalCount)
                .padding(horizontal = 4.dp, vertical = 2.dp),
    ) {
        HermesListRow(
            title = entry.nickname ?: entry.address.ifBlank { entry.name },
            modifier = Modifier.serverOptions(entry, onToggleExpand),
            subtitle =
                if (expanded) {
                    entry.address.takeIf { entry.nickname != null }
                } else {
                    listOfNotNull(
                        entry.address.takeIf { entry.nickname != null },
                        if (!entry.isCurrent && !entry.signedIn) "需登录" else statusSummary,
                        entry.accountLabel?.takeIf(String::isNotBlank),
                        entry.accountSubLabel?.takeIf(String::isNotBlank),
                    ).joinToString(" · ")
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val versionOrStatus =
                        entry.health
                            ?.version
                            ?.takeIf(String::isNotBlank)
                            ?.let { "版本 $it" }
                            ?: "状态 $statusSummary"
                    Text(
                        text = versionOrStatus,
                        style = MaterialTheme.typography.bodySmall.tabular(),
                        color = scheme.onSurfaceVariant,
                    )
                    entry.health?.latencyMs?.let { ms ->
                        Text(
                            text = "延迟 ${ms}ms",
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = scheme.onSurfaceVariant,
                        )
                    }
                }
                if (entry.signedIn && !entry.accountLabel.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.accountLabel,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = scheme.onSurface,
                            )
                            if (!entry.accountSubLabel.isNullOrBlank()) {
                                Text(
                                    text = entry.accountSubLabel,
                                    fontSize = 11.sp,
                                    color = scheme.onSurfaceVariant,
                                )
                            }
                        }
                        HermesTonalBadge(text = "已登录", tone = HermesBadgeTone.Success, tabular = false)
                    }
                }

                if (!entry.isCurrent && entry.signedIn) {
                    HermesButton(
                        text = "切换服务器",
                        onClick = onSwitchToServer,
                        style = HermesButtonStyle.Primary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (!entry.signedIn && onStartNousLogin == null && (passwordProvider == null || onPasswordLogin == null)) {
                    Text(
                        text = if (entry.discoveryPending) "正在获取登录方式…" else entry.discoveryError ?: "此站没有可用的手机登录方式。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (!entry.discoveryPending && onRetryDiscovery != null) {
                        HermesButton(text = "重新检测", style = HermesButtonStyle.Text, onClick = onRetryDiscovery)
                    }
                }

                if (!entry.signedIn && (onStartNousLogin != null || (passwordProvider != null && onPasswordLogin != null))) {
                    if (passwordProvider != null && onStartNousLogin != null && onPasswordLogin != null) {
                        HermesSegmentedControl(
                            options = listOf("Nous 登录", "密码登录"),
                            selectedIndex = authSegmentIndex,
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
                                                authError = err.message?.takeIf(String::isNotBlank) ?: "登录失败"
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
                                nousPhase = InlineLoginButtonPhase.SIGNING_IN
                                authError = null
                                scope.launch {
                                    val res = onStartNousLogin(entry.originKey)
                                    res
                                        .onSuccess {
                                            nousPhase = InlineLoginButtonPhase.SIGNED_IN
                                            if (stillChoosing) onSwitchToServer()
                                        }.onFailure { err ->
                                            nousPhase = InlineLoginButtonPhase.FAILED
                                            authError = err.message?.takeIf(String::isNotBlank) ?: "登录失败"
                                        }
                                }
                            },
                            style = HermesButtonStyle.Primary,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (!authError.isNullOrBlank()) {
                        SettingsNoticeCard(text = authError.orEmpty(), tone = HermesBadgeTone.Danger)
                    }
                }

                if (onRename != null || onCheck != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (onRename != null) {
                            HermesButton(text = "本机备注", onClick = onRename, style = HermesButtonStyle.Text)
                        }
                        if (onCheck != null) {
                            HermesButton(text = "检测连接", onClick = onCheck, style = HermesButtonStyle.Text)
                        }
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
private fun CloudMachinesReadOnlyInlinePanel(
    snapshot: CloudMachinesSnapshot,
    onRefresh: (() -> Unit)?,
    onAddMachine: ((DashboardServer) -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "只读云端节点列表（不唤醒休眠机）",
                fontSize = 11.sp,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (onRefresh != null) {
                HermesIconButton(
                    icon = AppIconName.Refresh,
                    contentDescription = "刷新云端机器",
                    compact = true,
                    enabled = !snapshot.loading,
                    onClick = onRefresh,
                )
            }
        }
        if (!snapshot.error.isNullOrBlank()) {
            SettingsNoticeCard(text = snapshot.error, tone = HermesBadgeTone.Danger)
        }
        val grouped = snapshot.machines.groupBy { it.account }
        for (account in snapshot.accounts) {
            if (account !in grouped) {
                Text("${account.label} · ${account.notice ?: "暂无机器"}", fontSize = 12.sp, color = scheme.onSurfaceVariant)
            }
        }
        when {
            snapshot.loading && snapshot.machines.isEmpty() -> {
                Text("正在查询云端节点…", fontSize = 12.sp, color = scheme.onSurfaceVariant)
            }
            snapshot.machines.isEmpty() && (snapshot.error != null || snapshot.accounts.isNotEmpty()) -> Unit
            snapshot.machines.isEmpty() -> {
                Text("当前账号下暂未发现其他 Hermes Cloud 节点。", fontSize = 12.sp, color = scheme.onSurfaceVariant)
            }
            else -> {
                snapshot.machines.forEachIndexed { index, machine ->
                    val account = machine.account
                    if (account != null && snapshot.machines.getOrNull(index - 1)?.account != account) {
                        Text(listOfNotNull(account.label, account.notice).joinToString(" · "), style = MaterialTheme.typography.labelLarge)
                    }
                    val validServer = remember(machine) { resolveCloudMachineActionableServer(machine) }
                    val statusLabel =
                        when {
                            machine.missing -> "目录已缺失"
                            machine.isSelf -> "当前节点"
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
