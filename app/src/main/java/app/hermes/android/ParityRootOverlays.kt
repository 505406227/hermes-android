package app.hermes.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import okio.ByteString.Companion.encodeUtf8

internal sealed interface ParityInboundAction {
    data class DeepLink(
        val link: HermesDeepLink,
    ) : ParityInboundAction

    data class LauncherShortcut(
        val parsed: ParsedLauncherShortcut,
    ) : ParityInboundAction

    data class QuickTile(
        val mode: QuickTileActionMode,
    ) : ParityInboundAction

    data class ExternalHandoff(
        val handoff: ParsedExternalHandoff,
    ) : ParityInboundAction
}

internal fun parityAccountHash(accountIdentity: String?): String? {
    val clean = accountIdentity?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return clean.encodeUtf8().sha256().hex().take(24)
}

internal fun extractParityInboundAction(
    intent: Intent?,
    expectedAccountHash: String?,
): ParityInboundAction? {
    if (intent == null) return null
    parseExternalHandoffIntent(intent, expectedAccountHash)?.let {
        return ParityInboundAction.ExternalHandoff(it)
    }
    parseHermesDeepLinkIntent(intent)?.let {
        return ParityInboundAction.DeepLink(it)
    }
    parseLauncherShortcutIntent(intent, expectedAccountHash)?.let {
        return ParityInboundAction.LauncherShortcut(it)
    }
    parseQuickTileLaunchMode(intent)?.let {
        return ParityInboundAction.QuickTile(it)
    }
    return null
}

/**
 * Security gate: external install / blueprint instantiation deep links MUST always present an
 * explicit user confirmation dialog before navigating to or triggering side-effecting surfaces.
 */
internal fun requiresParityConfirmation(action: ParityInboundAction): Boolean =
    when (action) {
        is ParityInboundAction.DeepLink -> action.link.requiresUserConfirmation
        is ParityInboundAction.LauncherShortcut -> false
        is ParityInboundAction.QuickTile -> false
        is ParityInboundAction.ExternalHandoff -> false
    }

internal fun parityConfirmationSummary(action: ParityInboundAction): Pair<String, String>? {
    val link = (action as? ParityInboundAction.DeepLink)?.link ?: return null
    return when (link) {
        is HermesDeepLink.PluginInstall ->
            "确认打开插件安装？" to
                "外部链接请求安装插件「${link.name}」${link.repo?.let { "（仓库：$it）" }.orEmpty()}。确认后将打开插件中心由你核对后再安装。"
        is HermesDeepLink.SkillInstall ->
            "确认打开技能安装？" to
                "外部链接请求安装技能「${link.name}」${link.profile?.let { "（目标 Bot：$it）" }.orEmpty()}。确认后将打开技能策展页由你审核后再安装。"
        is HermesDeepLink.BlueprintInstantiate ->
            "确认打开定时任务模板？" to
                "外部链接请求实例化蓝图「${link.blueprintName}」${link.profile?.let { "（目标 Bot：$it）" }.orEmpty()}。不会自动创建任务，需你手动确认保存。"
        else -> null
    }
}

internal fun mapCommandPaletteSettingRoute(route: CommandPaletteSettingRoute): ParityRoute =
    when (route) {
        CommandPaletteSettingRoute.ACCOUNT_AND_PLAN,
        CommandPaletteSettingRoute.BALANCE_AND_QUOTA,
        -> ParityRoute.AccountPlan
        CommandPaletteSettingRoute.USAGE_AND_STATS -> ParityRoute.Analytics
        CommandPaletteSettingRoute.SERVERS_AND_CONNECTIONS -> ParityRoute.GatewayConnections
        CommandPaletteSettingRoute.AGENT_MANAGEMENT -> ParityRoute.CommandCenter
        CommandPaletteSettingRoute.CURRENT_MODEL,
        CommandPaletteSettingRoute.DEFAULT_MODEL,
        CommandPaletteSettingRoute.SUBAGENT_MODELS,
        CommandPaletteSettingRoute.AUXILIARY_MODELS,
        -> ParityRoute.ModelAdvanced
        CommandPaletteSettingRoute.PROVIDERS -> ParityRoute.Providers
        CommandPaletteSettingRoute.MEMORY_AND_KNOWLEDGE -> ParityRoute.MemoryEditor
        CommandPaletteSettingRoute.CAPABILITIES_SKILLS -> ParityRoute.SkillCurator
        CommandPaletteSettingRoute.CAPABILITIES_MCP,
        CommandPaletteSettingRoute.CAPABILITIES_TOOLS,
        CommandPaletteSettingRoute.CAPABILITIES_PLUGINS,
        -> ParityRoute.Plugins
        CommandPaletteSettingRoute.MESSAGING_CHANNELS -> ParityRoute.MessagingChannels
        CommandPaletteSettingRoute.APPEARANCE_AND_THEME -> ParityRoute.ThemeGallery
        CommandPaletteSettingRoute.VOICE_AND_SPEECH -> ParityRoute.LiveVoice
        CommandPaletteSettingRoute.PHONE_AND_CONNECTOR,
        CommandPaletteSettingRoute.NOTIFICATIONS_AND_RELAY,
        -> ParityRoute.MobileGrants
        CommandPaletteSettingRoute.SESSION_MAINTENANCE_AND_AUTO_ARCHIVE -> ParityRoute.AutoArchive
        CommandPaletteSettingRoute.DEVELOPER_GIT_WORKTREE -> ParityRoute.GitReview
        CommandPaletteSettingRoute.DEVELOPER_TERMINAL -> ParityRoute.Terminal
        CommandPaletteSettingRoute.DEVELOPER_WEBHOOKS -> ParityRoute.VaultAndConfig(VaultConfigTab.WEBHOOKS)
        CommandPaletteSettingRoute.SYSTEM_STATUS,
        CommandPaletteSettingRoute.SYSTEM_DOCTOR,
        CommandPaletteSettingRoute.SYSTEM_SECURITY_AUDIT,
        CommandPaletteSettingRoute.SYSTEM_BACKUP_AND_EXPORT,
        CommandPaletteSettingRoute.SYSTEM_DEBUG_SHARE,
        CommandPaletteSettingRoute.ABOUT_AND_UPDATES,
        -> ParityRoute.SystemDiagnostics
        CommandPaletteSettingRoute.SYSTEM_LOGS -> ParityRoute.LogsViewer
    }

internal fun mapCommandPaletteSystemAction(action: CommandPaletteSystemAction): ParityRoute? =
    when (action) {
        CommandPaletteSystemAction.EXPORT_MEMORY -> ParityRoute.MemoryEditor
        CommandPaletteSystemAction.EXPORT_THEME,
        CommandPaletteSystemAction.IMPORT_THEME,
        -> ParityRoute.ThemeGallery
        CommandPaletteSystemAction.CREATE_BACKUP,
        CommandPaletteSystemAction.RESTORE_BACKUP,
        CommandPaletteSystemAction.RUN_DOCTOR,
        CommandPaletteSystemAction.RUN_SECURITY_AUDIT,
        CommandPaletteSystemAction.OPEN_DEBUG_SHARE,
        CommandPaletteSystemAction.RESTART_HERMES,
        -> ParityRoute.SystemDiagnostics
        CommandPaletteSystemAction.OPEN_LOGS -> ParityRoute.LogsViewer
        CommandPaletteSystemAction.IMPORT_AGENT -> ParityRoute.ForeignSessionImport
        CommandPaletteSystemAction.SWITCH_SERVER -> ParityRoute.GatewayConnections
        CommandPaletteSystemAction.OPEN_MODEL_PICKER -> ParityRoute.ModelAdvanced
        CommandPaletteSystemAction.OPEN_PLAN_AND_QUOTA -> ParityRoute.AccountPlan
        CommandPaletteSystemAction.OPEN_USAGE_STATS -> ParityRoute.Analytics
        CommandPaletteSystemAction.OPEN_INBOX -> ParityRoute.RoutinesInbox
        CommandPaletteSystemAction.OPEN_COMMAND_CENTER -> ParityRoute.CommandCenter
        CommandPaletteSystemAction.NEW_CHAT,
        CommandPaletteSystemAction.EXPORT_SESSION,
        CommandPaletteSystemAction.EXPORT_AGENT,
        CommandPaletteSystemAction.RECONNECT_SERVER,
        CommandPaletteSystemAction.OPEN_ARTIFACTS_LIBRARY,
        CommandPaletteSystemAction.OPEN_SCHEDULED_TASKS,
        CommandPaletteSystemAction.CHECK_UPDATES,
        -> null
    }

internal sealed interface ParityChatOverlay {
    data object Timeline : ParityChatOverlay

    data object InputHistory : ParityChatOverlay

    data class InlineEdit(
        val message: ChatMsg,
    ) : ParityChatOverlay

    data object BranchSwitcher : ParityChatOverlay

    data object SessionBatch : ParityChatOverlay

    data object QueueAndStop : ParityChatOverlay

    data object ArtifactDiscovery : ParityChatOverlay

    data object SmartPasteAndRichMedia : ParityChatOverlay

    data class AgentQuickPanel(
        val profile: String,
    ) : ParityChatOverlay
}

@Stable
internal class ParityRootState(
    val serverRequestRouter: ServerRequestRouter,
    val webPreviewHost: WebPreviewHostController,
    val commandPaletteController: CommandPaletteController,
    val errorRecoveryController: ErrorRecoveryController,
    val onboardingStore: OnboardingStore,
    val mobileGrantStore: MobileGrantStore,
    val mobileCoordinator: MobileExecutionCoordinator,
    val smartPasteController: SmartPasteController,
    val richEmbedConsentStore: RichEmbedConsentStore,
    val richEmbedMetadataClient: RichEmbedMetadataClient,
    val transcriptPlaybackMemory: TranscriptPlaybackMemory,
    val artifactTracker: ArtifactDiscoveryTracker,
    val capabilityClient: CapabilityManagementClient,
    val memoryClient: MemoryEditorClient,
) {
    var activeRoute by mutableStateOf<ParityRoute?>(null)
    var settingsHubOpen by mutableStateOf(false)
    var activeChatOverlay by mutableStateOf<ParityChatOverlay?>(null)
    var pendingConfirmation by mutableStateOf<ParityInboundAction?>(null)
    var activeSpotlightCue by mutableStateOf<DiscoveryCue?>(null)
    var showFourTierStop by mutableStateOf(false)
    var onCommandPaletteTarget: ((CommandPaletteTarget, CommandPaletteItem) -> Unit)? = null

    fun openRoute(route: ParityRoute) {
        settingsHubOpen = false
        activeChatOverlay = null
        activeRoute = route
    }

    fun openHub() {
        activeRoute = null
        activeChatOverlay = null
        settingsHubOpen = true
    }

    fun openChatOverlay(overlay: ParityChatOverlay) {
        activeRoute = null
        settingsHubOpen = false
        activeChatOverlay = overlay
    }

    fun closeAll() {
        activeRoute = null
        settingsHubOpen = false
        activeChatOverlay = null
        showFourTierStop = false
        commandPaletteController.close()
    }
}

@Composable
internal fun rememberParityRootState(
    context: Context,
    api: Api,
    accountKey: String,
): ParityRootState {
    val appCtx = context.applicationContext
    return remember(api, accountKey) {
        lateinit var stateRef: ParityRootState
        val serverRequestRouter = ServerRequestRouter()
        val webPreviewHost = WebPreviewHostController()
        val usageTracker =
            CommandPaletteUsageTracker(
                SharedPreferencesCommandPaletteUsageStore(appCtx.accountPreferences("command_palette_usage", accountKey)),
            )
        val paletteController =
            CommandPaletteController(
                usageTracker = usageTracker,
                onDispatchTarget = { target, item -> stateRef.onCommandPaletteTarget?.invoke(target, item) },
            )
        val retryStore = SharedPreferencesRetryAfterTaskStore(appCtx.accountPreferences("retry_after_tasks", accountKey))
        val errorRecoveryController = ErrorRecoveryController(RetryAfterScheduler(retryStore))
        val onboardingStore = OnboardingStore(appCtx.accountPreferences("onboarding_v1", accountKey), scopeKey = accountKey)
        val mobileGrantStore = MobileGrantStore.forContext(appCtx)
        val mobileCoordinator = MobileExecutionCoordinator(mobileGrantStore)
        val smartPaste = SmartPasteController()
        val consentStore = RichEmbedConsentStore()
        val metadataClient = RichEmbedMetadataClient(consentStore)
        val playbackMemory = TranscriptPlaybackMemory()
        val artifactTracker = ArtifactDiscoveryTracker(appCtx, accountKey)
        val capabilityClient =
            CapabilityManagementClient(
                origin = api.origin,
                client = api.authenticatedHttpClient,
                identity = { api.identity },
                rpcCaller =
                    CapabilityRpcCaller { prof, method, params ->
                        buildGatewayRpcCaller(api, prof).call(method, params) {}
                    },
            )
        val memoryClient =
            MemoryEditorClient(
                origin = api.origin,
                client = api.authenticatedHttpClient,
                identity = { api.identity },
            )
        ParityRootState(
            serverRequestRouter = serverRequestRouter,
            webPreviewHost = webPreviewHost,
            commandPaletteController = paletteController,
            errorRecoveryController = errorRecoveryController,
            onboardingStore = onboardingStore,
            mobileGrantStore = mobileGrantStore,
            mobileCoordinator = mobileCoordinator,
            smartPasteController = smartPaste,
            richEmbedConsentStore = consentStore,
            richEmbedMetadataClient = metadataClient,
            transcriptPlaybackMemory = playbackMemory,
            artifactTracker = artifactTracker,
            capabilityClient = capabilityClient,
            memoryClient = memoryClient,
        ).also { stateRef = it }
    }
}

internal fun handleParityExternalShortcut(
    action: ExternalShortcutAction,
    parity: ParityRootState,
    authorizedBots: List<Pair<String, String>>,
    onNewChat: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleSidebar: () -> Unit,
    onSelectBot: (String) -> Unit,
    onOpenTimelineSearch: () -> Unit,
): Boolean =
    when (action) {
        ExternalShortcutAction.OpenCommandPalette -> {
            parity.commandPaletteController.open()
            true
        }
        ExternalShortcutAction.NewChat -> {
            onNewChat()
            true
        }
        ExternalShortcutAction.DismissOrStop -> {
            val anySurfaceOpen =
                parity.commandPaletteController.visible ||
                    parity.activeRoute != null ||
                    parity.settingsHubOpen ||
                    parity.activeChatOverlay != null
            if (anySurfaceOpen) {
                parity.closeAll()
            } else {
                parity.showFourTierStop = true
            }
            true
        }
        ExternalShortcutAction.SearchInConversation -> {
            onOpenTimelineSearch()
            true
        }
        ExternalShortcutAction.ToggleSidebar -> {
            onToggleSidebar()
            true
        }
        ExternalShortcutAction.OpenWorkspaceFiles -> {
            parity.openRoute(ParityRoute.WorkspaceFiles())
            true
        }
        ExternalShortcutAction.OpenLiveVoice -> {
            parity.openRoute(ParityRoute.LiveVoice)
            true
        }
        ExternalShortcutAction.OpenSettings -> {
            onOpenSettings()
            true
        }
        ExternalShortcutAction.ToggleShortcutCheatsheet -> {
            parity.openHub()
            true
        }
        is ExternalShortcutAction.SwitchBotIndex -> {
            val target = authorizedBots.getOrNull(action.index)?.first
            if (target != null) {
                onSelectBot(target)
                true
            } else {
                false
            }
        }
        ExternalShortcutAction.SendMessage,
        ExternalShortcutAction.PreviousConversation,
        ExternalShortcutAction.NextConversation,
        -> false
    }

/**
 * Lightweight, progressive-disclosure chat header/inline surface hosting:
 * - `GlobalRunCapsule` (only visible when background/multi-agent runs or approvals exist)
 * - `MobileLiveExecutionBanner` (only visible while a mobile capability is actively running)
 * - `CollapsedPasteTray` (only visible when long pasted blocks are attached)
 * - Compact 1-row quick tools strip (`⌘K`, 时间线, 实时语音, 队列/停止, 智能体, 模板, 产物, 粘贴/媒体)
 */
@Composable
internal fun ParityChatInlineBanners(
    parity: ParityRootState,
    api: Api,
    dashboardAccount: DashboardAccount?,
    activeProfile: String?,
    session: SessionState,
    commandCenterSnapshot: CommandCenterSnapshot,
    minimal: Boolean,
    onJumpToCommandCenterItem: (CommandCenterItem) -> Unit,
    onInsertDraft: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (minimal) return
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val p = LocalPalette.current
    val capsuleState = remember(commandCenterSnapshot) { deriveGlobalRunCapsuleState(commandCenterSnapshot) }
    val pastes = parity.smartPasteController.pastesFor(session.key)
    val subject =
        remember(api.origin, dashboardAccount, activeProfile) {
            resolveEnrolledMobileGrantSubject(context, api, dashboardAccount, activeProfile)
        }

    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (capsuleState.visible) {
            GlobalRunCapsule(
                state = capsuleState,
                onJumpToItem = onJumpToCommandCenterItem,
                onOpenCommandCenter = { parity.openRoute(ParityRoute.CommandCenter) },
                onStopItem = { parity.showFourTierStop = true },
            )
        }
        if (subject != null) {
            MobileLiveExecutionBanner(
                subject = subject,
                coordinator = parity.mobileCoordinator,
                onOpenPolicyManager = { parity.openRoute(ParityRoute.MobileGrants) },
            )
        }
        if (pastes.isNotEmpty()) {
            CollapsedPasteTray(
                p = p,
                pastes = pastes,
                onToggleExpand = { id -> parity.smartPasteController.togglePreviewExpanded(session.key, id) },
                onConvertToInline = { id ->
                    parity.smartPasteController.convertToInlineText(session.key, id, onInsertDraft)
                },
                onRemove = { id -> parity.smartPasteController.removePaste(session.key, id) },
            )
        }
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = false,
                onClick = { parity.commandPaletteController.open() },
                label = { Text("⌘K", color = scheme.onSurface) },
                modifier = Modifier.testTag("chat-command-palette-trigger"),
            )
            FilterChip(
                selected = false,
                onClick = { parity.openChatOverlay(ParityChatOverlay.Timeline) },
                label = { Text("时间线") },
            )
            FilterChip(
                selected = false,
                onClick = { parity.openRoute(ParityRoute.LiveVoice) },
                label = { Text("实时语音") },
            )
            FilterChip(
                selected = false,
                onClick = { parity.openChatOverlay(ParityChatOverlay.QueueAndStop) },
                label = { Text("队列/停止") },
            )
            FilterChip(
                selected = false,
                onClick = { parity.openChatOverlay(ParityChatOverlay.InputHistory) },
                label = { Text("输入历史") },
            )
            FilterChip(
                selected = false,
                onClick = { parity.openRoute(ParityRoute.TaskTemplates) },
                label = { Text("模板") },
            )
            FilterChip(
                selected = false,
                onClick = { parity.openChatOverlay(ParityChatOverlay.ArtifactDiscovery) },
                label = { Text("本会话产物") },
            )
            FilterChip(
                selected = false,
                onClick = { parity.openChatOverlay(ParityChatOverlay.SmartPasteAndRichMedia) },
                label = { Text("粘贴/媒体") },
            )
            FilterChip(
                selected = false,
                onClick = { parity.openChatOverlay(ParityChatOverlay.SessionBatch) },
                label = { Text("批量管理") },
            )
            if (activeProfile != null) {
                FilterChip(
                    selected = false,
                    onClick = { parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(activeProfile)) },
                    label = { Text("智能体") },
                )
            }
        }
    }
}

@Composable
internal fun ParityRootOverlaysHost(
    parity: ParityRootState,
    api: Api,
    accountKey: String,
    dashboardAccount: DashboardAccount?,
    activeAccountIdentity: String?,
    activeProfile: String,
    activeProfileLabel: String,
    authorizedBots: List<Pair<String, String>>,
    avatars: Map<String, Bitmap>,
    session: SessionState,
    profiles: BotProfileStore,
    templates: TaskTemplateStore,
    attachments: ComposerAttachmentStore,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    localeManager: AppLocaleManager,
    themeV2Store: ThemeV2Store,
    themePreferences: HermesThemePreferences,
    directorySessions: List<DirectorySession>,
    commandCenterSnapshot: CommandCenterSnapshot,
    pendingInboundAction: ParityInboundAction?,
    onConsumeInboundAction: () -> Unit,
    uiAuth: Int,
    online: Boolean,
    onInsertDraft: (String) -> Unit,
    onSendSlashCommand: (String) -> Unit,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onStopCurrentTurn: () -> Unit,
    onJumpToTimelineRow: (Long?) -> Unit,
    onPauseLocalQueue: () -> Unit,
    onResumeQueue: () -> Unit,
    onRunSingleLocalQueued: (String) -> Unit,
    onRemoveLocalQueued: (String) -> Unit,
    onOpenScheduledTasks: (profile: String?) -> Unit,
    onOpenLibrary: (profile: String?) -> Unit,
    onOpenSettings: (profile: String?) -> Unit,
    onSelectBot: (String) -> Unit,
    onNewChat: () -> Unit,
    onContinueRoutineInChat: (profile: String, sessionId: String, reply: String) -> Unit,
    onSwitchServer: () -> Unit,
    onSignOut: () -> Unit,
    onUnauthorized: (Int) -> Unit,
) {
    val context = LocalContext.current
    val p = LocalPalette.current
    SideEffect {
        parity.onCommandPaletteTarget = { target, _ ->
            dispatchParityCommandPaletteTarget(
                target = target,
                parity = parity,
                activeProfile = activeProfile,
                onNewChat = onNewChat,
                onSelectBot = onSelectBot,
                onOpenSession = onOpenSession,
                onOpenScheduledTasks = onOpenScheduledTasks,
                onOpenLibrary = onOpenLibrary,
                onInsertDraft = onInsertDraft,
            )
        }
    }

    // Sync launcher dynamic shortcuts & quick tile status cleanly with account boundary cleanup.
    val accountHash = remember(activeAccountIdentity, accountKey) { parityAccountHash(activeAccountIdentity ?: accountKey) }
    LaunchedEffect(accountHash, authorizedBots) {
        val topBots = authorizedBots.take(4).map { (prof, label) -> LauncherShortcutBot(prof, label) }
        SystemIntegrationShortcuts.publish(context, accountHash, topBots)
    }
    LaunchedEffect(commandCenterSnapshot.counts.activeRuns) {
        HermesQuickTilePrefs.updateRuntimeStatus(
            context = context,
            signedIn = true,
            activeRunCount = commandCenterSnapshot.counts.activeRuns,
        )
    }
    DisposableEffect(accountKey) {
        onDispose {
            parity.serverRequestRouter.clearForAccountBoundary()
            NotificationQuickReplySupport.clearOnAccountChange(context)
        }
    }
    LaunchedEffect(authorizedBots) {
        val allowed = authorizedBots.mapTo(mutableSetOf()) { it.first }
        parity.serverRequestRouter.pendingRequests.value
            .map { it.profile }
            .distinct()
            .filterNot { it in allowed }
            .forEach { parity.serverRequestRouter.revokeProfile(it) }
    }

    // Keep Command Palette data snapshot in sync with live sessions/bots/artifacts.
    LaunchedEffect(accountKey, activeProfile, session.sessionId, authorizedBots, online) {
        val scopeMeta =
            CommandPaletteScope(
                serverOrigin = api.origin.toString().trimEnd('/'),
                accountId = accountKey,
                profileId = activeProfile,
                sessionId = session.sessionId,
            )
        val agents =
            authorizedBots.map { (prof, label) ->
                CommandPaletteAgentEntry(
                    profileId = prof,
                    displayName = label,
                    isCurrent = prof == activeProfile,
                )
            }
        val activeRun =
            CommandPaletteActiveRunSnapshot(
                isRunning = session.live != null && session.live?.finished == false,
                sessionId = session.sessionId,
                queuedCount = session.queue.entries.size,
                pendingApprovalCount = commandCenterSnapshot.counts.pendingApprovals,
                pendingClarificationCount = commandCenterSnapshot.counts.pendingClarifications,
            )
        parity.commandPaletteController.updateSnapshot(
            CommandPaletteDataSourceSnapshot(
                scope = scopeMeta,
                connected = online,
                agents = agents,
                activeRun = activeRun,
            ),
        )
    }

    // Dispatch inbound deep links, launcher shortcuts, quick tiles, and external text handoffs.
    LaunchedEffect(pendingInboundAction, authorizedBots) {
        val action = pendingInboundAction ?: return@LaunchedEffect
        onConsumeInboundAction()
        if (requiresParityConfirmation(action)) {
            parity.pendingConfirmation = action
        } else {
            executeConfirmedParityInboundAction(
                action = action,
                parity = parity,
                authorizedProfiles = authorizedBots.mapTo(mutableSetOf()) { it.first },
                onInsertDraft = onInsertDraft,
                onSelectBot = onSelectBot,
                onOpenSession = onOpenSession,
                onOpenScheduledTasks = onOpenScheduledTasks,
                onNewChat = onNewChat,
                onShowMessage = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() },
            )
        }
    }

    // 1. Server-initiated WebSocket reverse-request dialogs (sudo, secret, vault.*, setup_beat, etc.)
    ServerRequestDialogHost(
        router = parity.serverRequestRouter,
        activeAccountIdentity = activeAccountIdentity,
    )

    // 2. Unified Command Palette Sheet (Ctrl/Cmd+K or header trigger)
    CommandPaletteSheet(controller = parity.commandPaletteController)

    // 3. Multi-tab Web Preview & Live Element Comment Workspace Dialog
    val previewProvenance =
        remember(api.origin, accountKey, activeProfile, session.sessionId, session.key) {
            WebPreviewProvenance(
                serverId = api.origin.toString().trimEnd('/'),
                accountKey = accountKey,
                botProfile = activeProfile,
                sessionId = session.sessionId ?: session.key,
                sourceLabel = activeProfileLabel,
            )
        }
    WebPreviewWorkspaceDialog(
        controller = parity.webPreviewHost,
        p = p,
        provenance = previewProvenance,
        onHandoffAccepted = { payload ->
            onInsertDraft(payload.promptText)
        },
    )

    // 4. Structured Error Recovery Host
    val retryScope =
        remember(api.origin, accountKey, activeProfile, session.sessionId, uiAuth) {
            RetryExecutionScope(
                serverOrigin = api.origin.toString().trimEnd('/'),
                accountId = accountKey,
                botProfile = activeProfile,
                sessionId = session.sessionId ?: session.key,
                authEpoch = uiAuth.toLong(),
            )
        }
    ErrorRecoveryHost(
        controller = parity.errorRecoveryController,
        scope = retryScope,
        turnOrRequestId = session.live?.startedAt?.toString() ?: session.key,
        payloadText = session.input,
        actionHandler =
            object : ErrorRecoveryActionHandler {
                override fun onAction(
                    action: ErrorRecoveryAction,
                    report: StructuredErrorReport,
                    armedTask: ArmedRetryTask?,
                ) {
                    when (action.kind) {
                        ErrorRecoveryActionKind.SWITCH_MODEL,
                        ErrorRecoveryActionKind.SWITCH_PROVIDER,
                        -> parity.openRoute(ParityRoute.Providers)
                        ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA -> parity.openRoute(ParityRoute.AccountPlan)
                        ErrorRecoveryActionKind.OPEN_LOGS -> parity.openRoute(ParityRoute.LogsViewer)
                        ErrorRecoveryActionKind.RUN_DOCTOR -> parity.openRoute(ParityRoute.SystemDiagnostics)
                        ErrorRecoveryActionKind.RECONNECT,
                        ErrorRecoveryActionKind.RELOGIN,
                        -> onSwitchServer()
                        else -> parity.errorRecoveryController.dismissError()
                    }
                }
            },
    )

    // 5. Progressive Feature Discovery Spotlight Overlay
    FeatureSpotlightOverlay(
        cue = parity.activeSpotlightCue,
        onAcknowledge = { cue ->
            parity.onboardingStore.markCueSeen(cue.id)
            parity.activeSpotlightCue = null
        },
        onDismissForever = { cue ->
            parity.onboardingStore.dismissCue(cue.id)
            parity.activeSpotlightCue = null
        },
    )

    // 6. Mandatory Confirmation Dialog for Plugin/Skill Install & Blueprint Deep Links
    parity.pendingConfirmation?.let { pendingAction ->
        val summary = parityConfirmationSummary(pendingAction)
        if (summary != null) {
            AlertDialog(
                onDismissRequest = { parity.pendingConfirmation = null },
                title = { Text(summary.first) },
                text = { Text(summary.second) },
                dismissButton = {
                    TextButton(onClick = { parity.pendingConfirmation = null }) { Text("取消") }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            parity.pendingConfirmation = null
                            executeConfirmedParityInboundAction(
                                action = pendingAction,
                                parity = parity,
                                authorizedProfiles = authorizedBots.mapTo(mutableSetOf()) { it.first },
                                onInsertDraft = onInsertDraft,
                                onSelectBot = onSelectBot,
                                onOpenSession = onOpenSession,
                                onOpenScheduledTasks = onOpenScheduledTasks,
                                onNewChat = onNewChat,
                                onShowMessage = { msg -> Toast.makeText(context, msg, Toast.LENGTH_SHORT).show() },
                            )
                        },
                    ) { Text("确认继续") }
                },
            )
        }
    }

    // 7. Four-Tier Granular Stop Sheet
    if (parity.showFourTierStop) {
        val targets =
            remember(session.sessionId, session.live) {
                val sid = session.sessionId ?: session.key
                listOf(
                    GranularStopTarget(
                        id = "stop-turn:$sid",
                        tier = StopGranularityTier.CURRENT_TURN,
                        title = StopGranularityTier.CURRENT_TURN.title,
                        subtitle = StopGranularityTier.CURRENT_TURN.scopeNote,
                        sessionId = sid,
                        steps = emptyList(),
                    ),
                )
            }
        FourTierStopSheet(
            targets = targets,
            onConfirmStop = { target ->
                parity.showFourTierStop = false
                onStopCurrentTurn()
                Toast.makeText(context, "已请求停止：${target.title}", Toast.LENGTH_SHORT).show()
            },
            onDismiss = { parity.showFourTierStop = false },
        )
    }

    // 8. Chat Tool Overlays (Timeline, Input History, Inline Edit, Branch, Batch, Queue, Artifacts, Media, Agent Panel)
    parity.activeChatOverlay?.let { overlay ->
        ParityChatOverlayHost(
            overlay = overlay,
            parity = parity,
            api = api,
            accountKey = accountKey,
            activeProfile = activeProfile,
            activeProfileLabel = activeProfileLabel,
            avatars = avatars,
            session = session,
            sprint = sprint,
            directorySessions = directorySessions,
            onInsertDraft = onInsertDraft,
            onJumpToTimelineRow = onJumpToTimelineRow,
            onPauseLocalQueue = onPauseLocalQueue,
            onResumeQueue = onResumeQueue,
            onRunSingleLocalQueued = onRunSingleLocalQueued,
            onRemoveLocalQueued = onRemoveLocalQueued,
            onOpenRoute = { route -> parity.openRoute(route) },
            onOpenScheduledTasks = onOpenScheduledTasks,
            onOpenSettings = onOpenSettings,
            onOpenSession = onOpenSession,
            onNewChat = onNewChat,
            onDismiss = { parity.activeChatOverlay = null },
        )
    }

    // 9. Chapter 5 Settings Hub Dialog
    if (parity.settingsHubOpen) {
        WorkspaceDialog(onClose = { parity.settingsHubOpen = false }) {
            ParitySettingsHubScreen(
                onOpenRoute = { parity.openRoute(it) },
                onOpenCommandPalette = {
                    parity.settingsHubOpen = false
                    parity.commandPaletteController.open()
                },
                onBack = { parity.settingsHubOpen = false },
            )
        }
    }

    // 10. Full-Screen Parity Module Route Host
    parity.activeRoute?.let { route ->
        ParityRouteHost(
            route = route,
            api = api,
            accountKey = accountKey,
            dashboardAccount = dashboardAccount,
            activeProfile = activeProfile,
            activeProfileLabel = activeProfileLabel,
            authorizedBots = authorizedBots,
            avatars = avatars,
            session = session,
            profiles = profiles,
            templates = templates,
            attachments = attachments,
            sprint = sprint,
            wave2 = wave2,
            capabilityClient = parity.capabilityClient,
            memoryClient = parity.memoryClient,
            localeManager = localeManager,
            themeV2Store = themeV2Store,
            themePreferences = themePreferences,
            onboardingStore = parity.onboardingStore,
            mobileGrantStore = parity.mobileGrantStore,
            mobileCoordinator = parity.mobileCoordinator,
            commandCenterSnapshot = commandCenterSnapshot,
            directorySessions = directorySessions,
            uiAuth = uiAuth,
            online = online,
            onDismiss = { parity.activeRoute = null },
            onNavigateRoute = { next -> parity.openRoute(next) },
            onInsertDraft = onInsertDraft,
            onSendSlashCommand = onSendSlashCommand,
            onOpenSession = onOpenSession,
            onRequestStop = { parity.showFourTierStop = true },
            onContinueRoutineInChat = onContinueRoutineInChat,
            onSwitchServer = onSwitchServer,
            onSignOut = onSignOut,
            onUnauthorized = onUnauthorized,
        )
    }
}

private fun executeConfirmedParityInboundAction(
    action: ParityInboundAction,
    parity: ParityRootState,
    authorizedProfiles: Set<String>,
    onInsertDraft: (String) -> Unit,
    onSelectBot: (String) -> Unit,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onOpenScheduledTasks: (profile: String?) -> Unit,
    onNewChat: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    when (action) {
        is ParityInboundAction.DeepLink -> {
            when (val link = action.link) {
                is HermesDeepLink.Launch -> {
                    val targetProfile = link.profile?.takeIf { it in authorizedProfiles }
                    if (targetProfile != null) onSelectBot(targetProfile)
                    if (!link.sessionId.isNullOrBlank() && targetProfile != null) {
                        onOpenSession(targetProfile, link.sessionId)
                    } else if (link.mode == HermesLaunchTargetMode.NEW_CHAT) {
                        onNewChat()
                    }
                    link.prompt?.let(onInsertDraft)
                    when (link.mode) {
                        HermesLaunchTargetMode.VOICE -> parity.openRoute(ParityRoute.LiveVoice)
                        HermesLaunchTargetMode.COMMAND_CENTER -> parity.openRoute(ParityRoute.CommandCenter)
                        HermesLaunchTargetMode.FILES -> parity.openRoute(ParityRoute.WorkspaceFiles())
                        else -> Unit
                    }
                }
                is HermesDeepLink.PluginInstall -> parity.openRoute(ParityRoute.Plugins)
                is HermesDeepLink.SkillInstall -> {
                    link.profile?.takeIf { it in authorizedProfiles }?.let(onSelectBot)
                    parity.openRoute(ParityRoute.SkillCurator)
                }
                is HermesDeepLink.BlueprintInstantiate -> {
                    val target = link.profile?.takeIf { it in authorizedProfiles }
                    onOpenScheduledTasks(target)
                }
                is HermesDeepLink.ConnectionsDone -> {
                    parity.openRoute(ParityRoute.HostedConnectors)
                }
                is HermesDeepLink.Unsupported -> onShowMessage(link.reason)
            }
        }
        is ParityInboundAction.LauncherShortcut -> {
            when (action.parsed.kind) {
                LauncherShortcutKind.NEW_CHAT -> onNewChat()
                LauncherShortcutKind.VOICE_INPUT -> parity.openRoute(ParityRoute.LiveVoice)
                LauncherShortcutKind.OPEN_BOT -> {
                    action.parsed.botProfile?.takeIf { it in authorizedProfiles }?.let(onSelectBot)
                }
            }
        }
        is ParityInboundAction.QuickTile -> {
            when (action.mode) {
                QuickTileActionMode.NEW_CHAT -> onNewChat()
                QuickTileActionMode.LIVE_VOICE -> parity.openRoute(ParityRoute.LiveVoice)
                QuickTileActionMode.COMMAND_CENTER -> parity.openRoute(ParityRoute.CommandCenter)
                QuickTileActionMode.LAST_CHAT -> Unit
            }
        }
        is ParityInboundAction.ExternalHandoff -> {
            if (action.handoff.profile in authorizedProfiles) {
                onSelectBot(action.handoff.profile)
            }
            if (action.handoff.prompt.isNotBlank()) {
                onInsertDraft(action.handoff.prompt)
            }
        }
    }
}

@Composable
private fun ParityChatOverlayHost(
    overlay: ParityChatOverlay,
    parity: ParityRootState,
    api: Api,
    accountKey: String,
    activeProfile: String,
    activeProfileLabel: String,
    avatars: Map<String, Bitmap>,
    session: SessionState,
    sprint: SprintWorkspaceController,
    directorySessions: List<DirectorySession>,
    onInsertDraft: (String) -> Unit,
    onJumpToTimelineRow: (Long?) -> Unit,
    onPauseLocalQueue: () -> Unit,
    onResumeQueue: () -> Unit,
    onRunSingleLocalQueued: (String) -> Unit,
    onRemoveLocalQueued: (String) -> Unit,
    onOpenRoute: (ParityRoute) -> Unit,
    onOpenScheduledTasks: (String?) -> Unit,
    onOpenSettings: (String?) -> Unit,
    onOpenSession: (String, String) -> Unit,
    onNewChat: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val p = LocalPalette.current
    val scope = rememberCoroutineScope()

    when (overlay) {
        ParityChatOverlay.Timeline -> {
            val bookmarkStore =
                remember(accountKey) {
                    ConversationTimelineBookmarkStore(context, accountKey)
                }
            val sid = session.sessionId ?: session.key
            val bookmarkScope =
                remember(accountKey, activeProfile, sid) {
                    TimelineBookmarkScope(
                        accountKey = accountKey,
                        profile = activeProfile,
                        sessionKey = sid,
                    )
                }
            var bookmarkedIds by remember(bookmarkScope) { mutableStateOf(bookmarkStore.bookmarksFor(bookmarkScope)) }
            var questionsOnly by remember(sid) { mutableStateOf(false) }
            val nodes =
                remember(session.displayHistory.size, bookmarkedIds) {
                    deriveLoadedTimelineNodes(session.displayHistory, bookmarkedIds)
                }
            ConversationTimelineSheet(
                nodes = nodes,
                activeIndex = (nodes.size - 1).coerceAtLeast(0),
                questionsOnlyReadingMode = questionsOnly,
                canReturnToPreviousPosition = false,
                onJumpToNode = { node ->
                    onJumpToTimelineRow(node.serverRowId)
                    onDismiss()
                },
                onReturnToPreviousPosition = { onDismiss() },
                onToggleQuestionsOnly = { questionsOnly = it },
                onToggleBookmark = { node ->
                    bookmarkedIds = bookmarkStore.toggle(bookmarkScope, node.id)
                },
                onDismiss = onDismiss,
            )
        }
        ParityChatOverlay.InputHistory -> {
            val historyScope =
                remember(accountKey, api.origin, activeProfile) {
                    InputHistoryScope(
                        accountKey = accountKey,
                        originKey = api.origin.toString().trimEnd('/'),
                        profile = activeProfile,
                    )
                }
            val controller =
                remember(historyScope, api) {
                    val store = CrossDeviceInputHistoryStore(context, accountKey)
                    val client =
                        CrossDeviceInputHistoryClient(
                            PromptHistoryRpcCaller { method, params ->
                                buildGatewayRpcCaller(api, activeProfile).call(method, params) {}
                            },
                        )
                    CrossDeviceInputHistoryController(historyScope, store, client)
                }
            LaunchedEffect(controller) { controller.refresh() }
            CrossDeviceInputHistorySheet(
                entries = controller.entries,
                syncedRemote = controller.syncedRemote,
                loading = controller.loading,
                onSelectEntry = { entry ->
                    onInsertDraft(entry)
                    onDismiss()
                },
                onRefresh = { scope.launch { controller.refresh(force = true) } },
                onClearLocal = { controller.clearLocalHistory() },
                onDismiss = onDismiss,
            )
        }
        is ParityChatOverlay.InlineEdit -> {
            val targetIdx =
                session.displayHistory.indexOfFirst {
                    it === overlay.message || (it.serverId != null && it.serverId == overlay.message.serverId)
                }
            val subsequentTurns = if (targetIdx >= 0) (session.displayHistory.size - 1 - targetIdx).coerceAtLeast(0) else 0
            WorkspaceDialog(onClose = onDismiss) {
                ProfileSettingsLayout("原地修改消息", onDismiss) {
                    InlineMessageEditCard(
                        initialText = overlay.message.plainText,
                        subsequentTurnCount = subsequentTurns,
                        onSubmitInPlace = { edited ->
                            onInsertDraft(edited)
                            onDismiss()
                        },
                        onBranchInstead = { edited ->
                            onInsertDraft(edited)
                            onDismiss()
                        },
                        onCancel = onDismiss,
                    )
                }
            }
        }
        ParityChatOverlay.BranchSwitcher -> {
            val currentSid = session.sessionId ?: session.key
            val metas =
                remember(directorySessions, activeProfile) {
                    directorySessions.map { item ->
                        SessionBranchMeta(
                            sessionId = item.sessionId,
                            profile = activeProfile,
                            title = item.title,
                            lineageRootId = item.lineageRootId,
                            lastActiveSec = item.lastActiveAt,
                        )
                    }
                }
            val group = remember(metas, currentSid) { resolveSiblingBranches(currentSid, metas) }
            if (group != null) {
                SiblingBranchSwitcherSheet(
                    group = group,
                    onSelectBranch = { branch ->
                        onDismiss()
                        onOpenSession(activeProfile, branch.sessionId)
                    },
                    onDismiss = onDismiss,
                )
            } else {
                LaunchedEffect(Unit) {
                    Toast.makeText(context, "当前会话暂无平级分支", Toast.LENGTH_SHORT).show()
                    onDismiss()
                }
            }
        }
        ParityChatOverlay.SessionBatch -> {
            val batchController =
                remember(api, accountKey, activeProfile) {
                    val gateway =
                        SessionBatchHttpClient(
                            base = api.origin,
                            client = api.authenticatedHttpClient,
                            identity = { api.identity },
                            generation = { api.nativeGateway.authenticationGeneration },
                        )
                    SessionBatchController(gateway).apply {
                        bindScope("$accountKey:$activeProfile")
                        enterSelection(session.sessionId)
                    }
                }
            val snapshots =
                remember(directorySessions, activeProfile) {
                    directorySessions.map { item ->
                        SessionFlagsSnapshot(
                            sessionId = item.sessionId,
                            profile = activeProfile,
                            archived = item.archived,
                            pinned = item.pinned,
                            unread = false,
                        )
                    }
                }
            WorkspaceDialog(onClose = onDismiss) {
                ProfileSettingsLayout("会话批量管理", onDismiss) {
                    SessionBatchActionBar(
                        uiState = batchController.state,
                        selectedSnapshots = snapshots.filter { it.sessionId in batchController.state.selectedIds },
                        totalVisibleCount = snapshots.size,
                        onSelectAll = { batchController.selectAll(snapshots.map { it.sessionId }) },
                        onExitSelection = {
                            batchController.exitSelection()
                            onDismiss()
                        },
                        onExecuteAction = { action, keepPinned ->
                            scope.launch {
                                batchController.execute(
                                    action = action,
                                    targets = snapshots,
                                    profile = activeProfile,
                                    keepPinnedOnDelete = keepPinned,
                                )
                            }
                        },
                        onUndo = { scope.launch { batchController.undoLast() } },
                        onDismissBanner = { batchController.dismissBanner() },
                    )
                }
            }
        }
        ParityChatOverlay.QueueAndStop -> {
            val queueController =
                remember(accountKey, activeProfile, api) {
                    val store =
                        BusyInputModeStore(
                            SharedPrefsBusyModeStorage(context.accountPreferences("busy_input_mode", accountKey)),
                        )
                    val modeGateway =
                        GatewayBusyInputModeClient { method, params ->
                            buildGatewayRpcCaller(api, activeProfile).call(method, params) {}
                        }
                    QueueExecutionController(store, modeGateway, queueTransport = null, profile = activeProfile)
                }
            LaunchedEffect(queueController) { queueController.refreshBusyMode() }
            val localEntries =
                session.queue.entries.map { entry ->
                    LocalQueuedEntry(
                        id = entry.id,
                        text = entry.text,
                        attachmentCount = entry.attachments.size,
                        hasQuoteReply = entry.reply != null,
                    )
                }
            val effectiveQueueState =
                queueController.state.copy(
                    localPaused = session.queue.paused,
                    serverHeld = sprint.serverQueueHeld[session.key] == true,
                )
            WorkspaceDialog(onClose = onDismiss) {
                ProfileSettingsLayout("发送队列与停止控制", onDismiss) {
                    BusyInputModePickerRow(
                        selected = effectiveQueueState.busyInputMode,
                        enabled = !effectiveQueueState.busyModeSyncing,
                        onSelect = { mode -> scope.launch { queueController.updateBusyMode(mode) } },
                    )
                    QueueExecutionPanel(
                        uiState = effectiveQueueState,
                        serverQueue = null,
                        localEntries = localEntries,
                        onPauseLocal = onPauseLocalQueue,
                        onResumeQueue = onResumeQueue,
                        onRunSingleLocalNow = { entry -> onRunSingleLocalQueued(entry.id) },
                        onRemoveLocal = { entry -> onRemoveLocalQueued(entry.id) },
                    )
                }
            }
        }
        ParityChatOverlay.ArtifactDiscovery -> {
            val sid = session.sessionId ?: session.key
            var items by remember(sid) { mutableStateOf(parity.artifactTracker.artifactsForSession(sid)) }
            LaunchedEffect(sid, session.displayHistory.size) {
                session.displayHistory.takeLast(12).forEach { msg ->
                    val toolParts = msg.parts.filterIsInstance<Part.Tool>()
                    parity.artifactTracker.recordMessage(
                        serverOrigin = api.origin.toString().trimEnd('/'),
                        serverLabel = if (api.phone != null) "本机" else api.origin.host,
                        profile = activeProfile,
                        sessionId = sid,
                        markdown = msg.plainText,
                        toolParts = toolParts,
                        messageId = msg.serverId,
                    )
                }
                items = parity.artifactTracker.artifactsForSession(sid)
            }
            WorkspaceDialog(onClose = onDismiss) {
                ProfileSettingsLayout("本会话产物发现", onDismiss) {
                    if (items.isEmpty()) {
                        SettingsNoticeCard(text = "当前会话暂未发现可追踪的产物文件或链接。", tone = HermesBadgeTone.Neutral)
                    } else {
                        items.forEach { artifact ->
                            ArtifactDiscoveryCard(
                                artifact = artifact,
                                onOpen = { onOpenRoute(ParityRoute.WorkspaceFiles(artifact.path)) },
                                onViewHistory = { onOpenRoute(ParityRoute.WorkspaceFiles()) },
                                onDismiss = {
                                    parity.artifactTracker.dismiss(sid, artifact.slug)
                                    items = parity.artifactTracker.artifactsForSession(sid)
                                },
                            )
                        }
                    }
                }
            }
        }
        ParityChatOverlay.SmartPasteAndRichMedia -> {
            val descriptors =
                remember(session.displayHistory.size) {
                    session.displayHistory
                        .takeLast(10)
                        .flatMap { RichEmbedUrlClassifier.extractFromMarkdown(it.plainText) }
                        .distinctBy { it.canonicalUrl }
                        .take(8)
                }
            val mediaItems =
                remember(session.displayHistory.size) {
                    session.displayHistory
                        .takeLast(10)
                        .flatMap { msg ->
                            val urls = RichEmbedUrlClassifier.extractFromMarkdown(msg.plainText)
                            urls.mapNotNull { d ->
                                val lower = d.canonicalUrl.lowercase()
                                when {
                                    lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".m4a") ->
                                        TranscriptMediaItem(
                                            id = d.canonicalUrl,
                                            kind = TranscriptMediaKind.AUDIO,
                                            title = d.canonicalUrl.substringAfterLast('/'),
                                            sourceUri = d.canonicalUrl,
                                            mimeType = "audio/mpeg",
                                            isRemote = true,
                                        )
                                    lower.endsWith(".mp4") || lower.endsWith(".webm") ->
                                        TranscriptMediaItem(
                                            id = d.canonicalUrl,
                                            kind = TranscriptMediaKind.VIDEO,
                                            title = d.canonicalUrl.substringAfterLast('/'),
                                            sourceUri = d.canonicalUrl,
                                            mimeType = "video/mp4",
                                            isRemote = true,
                                        )
                                    else -> null
                                }
                            }
                        }.distinctBy { it.id }
                        .take(6)
                }
            WorkspaceDialog(onClose = onDismiss) {
                ProfileSettingsLayout("智能粘贴与富媒体预览", onDismiss) {
                    TextButton(
                        onClick = {
                            val payload = inspectSystemClipboard(context)
                            parity.smartPasteController.handleClipboardPayload(
                                sessionKey = session.key,
                                payload = payload,
                                onInsertInline = onInsertDraft,
                                onAttachImageUris = { uris ->
                                    Toast.makeText(context, "已识别 ${uris.size} 张剪贴板图片", Toast.LENGTH_SHORT).show()
                                },
                            )
                            val notice = parity.smartPasteController.noticeFor(session.key)
                            if (!notice.isNullOrBlank()) {
                                Toast.makeText(context, notice, Toast.LENGTH_SHORT).show()
                            } else if (payload is ClipboardPastePayload.Empty) {
                                Toast.makeText(context, "剪贴板暂无可导入内容", Toast.LENGTH_SHORT).show()
                            }
                        },
                    ) { Text("从剪贴板智能粘贴") }
                    val pastes = parity.smartPasteController.pastesFor(session.key)
                    if (pastes.isNotEmpty()) {
                        CollapsedPasteTray(
                            p = p,
                            pastes = pastes,
                            onToggleExpand = { parity.smartPasteController.togglePreviewExpanded(session.key, it) },
                            onConvertToInline = { id ->
                                parity.smartPasteController.convertToInlineText(session.key, id, onInsertDraft)
                            },
                            onRemove = { parity.smartPasteController.removePaste(session.key, it) },
                        )
                    }
                    mediaItems.forEach { media ->
                        if (media.kind == TranscriptMediaKind.AUDIO) {
                            TranscriptAudioCard(
                                p = p,
                                item = media,
                                accountKey = accountKey,
                                playbackMemory = parity.transcriptPlaybackMemory,
                                consentStore = parity.richEmbedConsentStore,
                            )
                        } else {
                            TranscriptVideoCard(
                                p = p,
                                item = media,
                                accountKey = accountKey,
                                playbackMemory = parity.transcriptPlaybackMemory,
                                consentStore = parity.richEmbedConsentStore,
                            )
                        }
                    }
                    descriptors.forEach { descriptor ->
                        RichUrlEmbedCard(
                            p = p,
                            descriptor = descriptor,
                            accountKey = accountKey,
                            consentStore = parity.richEmbedConsentStore,
                            metadataClient = parity.richEmbedMetadataClient,
                            onOpenUrl = { url ->
                                runCatching {
                                    val uri = Uri.parse(url)
                                    if (uri.scheme.equals("https", ignoreCase = true)) {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, uri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
        is ParityChatOverlay.AgentQuickPanel -> {
            val isWorking = session.live != null && session.live?.finished == false
            val model =
                AgentQuickPanelModel(
                    profileId = overlay.profile,
                    displayName = activeProfileLabel,
                    status = if (isWorking) AgentQuickStatus.WORKING else AgentQuickStatus.IDLE,
                )
            AgentQuickPanelSheet(
                model = model,
                onDismiss = onDismiss,
                avatarBitmap = avatars[overlay.profile],
                onNewChat = {
                    onDismiss()
                    onNewChat()
                },
                onSwitchModel = { onOpenRoute(ParityRoute.ModelAdvanced) },
                onOpenTasks = {
                    onDismiss()
                    onOpenScheduledTasks(overlay.profile)
                },
                onOpenMemory = { onOpenRoute(ParityRoute.MemoryEditor) },
                onOpenCapabilities = { onOpenRoute(ParityRoute.Plugins) },
                onOpenStats = { onOpenRoute(ParityRoute.Analytics) },
                onOpenExportImport = { onOpenRoute(ParityRoute.ForeignSessionImport) },
                onOpenSettings = {
                    onDismiss()
                    onOpenSettings(overlay.profile)
                },
            )
        }
    }
}

internal fun buildParityCommandCenterSnapshot(
    serverOrigin: String,
    serverLabel: String,
    activeProfile: String,
    allowedProfiles: Set<String>,
    session: SessionState,
    directorySessions: List<DirectorySession>,
): CommandCenterSnapshot {
    val activeRuns =
        buildList {
            if (session.live != null && session.live?.finished == false) {
                add(
                    CommandCenterRunInput(
                        runId = session.live?.startedAt?.toString() ?: session.key,
                        profile = session.botProfile ?: activeProfile,
                        sessionId = session.sessionId ?: session.key,
                        stage = CommandCenterStage.STREAMING,
                        title = session.displayTitle.ifBlank { "当前会话" },
                        updatedAtEpochMs = session.live?.startedAt ?: System.currentTimeMillis(),
                    ),
                )
            }
            directorySessions
                .filter { it.running && it.sessionId != session.sessionId }
                .take(12)
                .forEach { entry ->
                    add(
                        CommandCenterRunInput(
                            runId = "dir:${entry.sessionId}",
                            profile = entry.sessionId.sessionProfile() ?: activeProfile,
                            sessionId = entry.sessionId,
                            stage = CommandCenterStage.STREAMING,
                            title = entry.title.ifBlank { entry.sessionId },
                            updatedAtEpochMs = entry.startedAt * 1000L,
                        ),
                    )
                }
        }
    val slice =
        CommandCenterServerSlice(
            serverId = serverOrigin,
            serverLabel = serverLabel,
            allowedProfiles = allowedProfiles.ifEmpty { setOf(activeProfile) },
            runs = activeRuns,
        )
    return CommandCenterAggregator.aggregate(listOf(slice))
}

internal fun dispatchParityCommandPaletteTarget(
    target: CommandPaletteTarget,
    parity: ParityRootState,
    activeProfile: String,
    onNewChat: () -> Unit,
    onSelectBot: (String) -> Unit,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onOpenScheduledTasks: (profile: String?) -> Unit,
    onOpenLibrary: (profile: String?) -> Unit,
    onInsertDraft: (String) -> Unit,
) {
    when (target) {
        is CommandPaletteTarget.OpenSetting -> parity.openRoute(mapCommandPaletteSettingRoute(target.route))
        is CommandPaletteTarget.RunSystemAction -> {
            val mapped = mapCommandPaletteSystemAction(target.action)
            when {
                mapped != null -> parity.openRoute(mapped)
                target.action == CommandPaletteSystemAction.NEW_CHAT -> onNewChat()
                target.action == CommandPaletteSystemAction.OPEN_ARTIFACTS_LIBRARY -> onOpenLibrary(target.profileId ?: activeProfile)
                target.action == CommandPaletteSystemAction.OPEN_SCHEDULED_TASKS -> onOpenScheduledTasks(target.profileId ?: activeProfile)
                else -> Unit
            }
        }
        is CommandPaletteTarget.OpenSession -> onOpenSession(target.profileId ?: activeProfile, target.sessionId)
        is CommandPaletteTarget.JumpToMessage -> onOpenSession(target.profileId ?: activeProfile, target.sessionId)
        is CommandPaletteTarget.SelectAgent -> onSelectBot(target.profileId)
        is CommandPaletteTarget.OpenFile -> parity.openRoute(ParityRoute.WorkspaceFiles(target.path))
        is CommandPaletteTarget.OpenSkill -> parity.openRoute(ParityRoute.SkillCurator)
        is CommandPaletteTarget.OpenTool,
        is CommandPaletteTarget.OpenPlugin,
        -> parity.openRoute(ParityRoute.Plugins)
        is CommandPaletteTarget.OpenProvider -> parity.openRoute(ParityRoute.Providers)
        is CommandPaletteTarget.SelectModel -> parity.openRoute(ParityRoute.ModelAdvanced)
        is CommandPaletteTarget.OpenScheduledTask -> onOpenScheduledTasks(target.ownerProfileId ?: activeProfile)
        is CommandPaletteTarget.OpenArtifact -> onOpenLibrary(target.profileId ?: activeProfile)
        is CommandPaletteTarget.RunQuickCommand -> onInsertDraft(target.command)
        is CommandPaletteTarget.RunActiveRunAction -> {
            when (target.action) {
                CommandPaletteActiveRunAction.STOP_CURRENT_TURN,
                CommandPaletteActiveRunAction.STOP_ENTIRE_TASK,
                -> parity.showFourTierStop = true
                CommandPaletteActiveRunAction.OPEN_QUEUE -> parity.openChatOverlay(ParityChatOverlay.QueueAndStop)
                CommandPaletteActiveRunAction.INSPECT_ERROR_RECOVERY -> parity.openRoute(ParityRoute.SystemDiagnostics)
                else -> parity.openRoute(ParityRoute.CommandCenter)
            }
        }
        is CommandPaletteTarget.OpenWorkgroup,
        is CommandPaletteTarget.OpenProject,
        -> parity.openRoute(ParityRoute.CommandCenter)
    }
}
