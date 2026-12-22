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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal val PARITY_WATCHED_SYSTEM_PERMISSION_REQUESTS: List<SystemPermissionRequest> =
    listOf(
        SystemPermissionRequest(SystemPermissionDestination.APP_NOTIFICATIONS),
        SystemPermissionRequest(SystemPermissionDestination.EXACT_ALARM),
        SystemPermissionRequest(SystemPermissionDestination.ALL_FILES_ACCESS),
        SystemPermissionRequest(SystemPermissionDestination.OVERLAY),
        SystemPermissionRequest(SystemPermissionDestination.ACCESSIBILITY),
        SystemPermissionRequest(SystemPermissionDestination.UNKNOWN_APP_SOURCES),
        SystemPermissionRequest(SystemPermissionDestination.HEALTH_CONNECT_PERMISSIONS),
    )

internal suspend fun triggerDueParityRetries(
    controller: ErrorRecoveryController,
    context: RetryContextSnapshot,
    isTurnRunning: () -> Boolean,
    executeRetry: suspend () -> Unit,
    onExecutedOnce: suspend () -> Unit = { controller.dismissError() },
    taskId: String? = null,
    nowMs: Long = System.currentTimeMillis(),
): List<RetryExecutionOutcome> {
    val preflight = RetryAfterPreflightGuard { isTurnRunning() }
    val executor =
        RetryAfterExecutor {
            try {
                executeRetry()
                Result.success(Unit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
        }
    val outcomes =
        if (taskId != null) {
            listOf(
                controller.scheduler.triggerDueTask(
                    taskId = taskId,
                    context = context,
                    preflightGuard = preflight,
                    executor = executor,
                    nowMs = nowMs,
                ),
            )
        } else {
            controller.scheduler.triggerAllDue(
                context = context,
                preflightGuard = preflight,
                executor = executor,
                nowMs = nowMs,
            )
        }
    if (outcomes.any { it is RetryExecutionOutcome.ExecutedOnce }) {
        onExecutedOnce()
    }
    return outcomes
}

internal const val ACTION_HEALTH_CONNECT_SHOW_PERMISSIONS_RATIONALE =
    "androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE"
internal const val ACTION_HEALTH_CONNECT_VIEW_PERMISSION_USAGE =
    "android.intent.action.VIEW_PERMISSION_USAGE"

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

    data object HealthConnectPermissionsRationale : ParityInboundAction
}

internal fun parityAccountHash(accountIdentity: String?): String? {
    val clean = accountIdentity?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return externalHandoffAccountHash(clean)
}

internal fun isHealthConnectPermissionsRationaleAction(action: String?): Boolean =
    action == ACTION_HEALTH_CONNECT_SHOW_PERMISSIONS_RATIONALE ||
        action == ACTION_HEALTH_CONNECT_VIEW_PERMISSION_USAGE

internal fun extractParityInboundAction(
    intent: Intent?,
    expectedAccountHash: String?,
): ParityInboundAction? {
    if (intent == null) return null
    if (isHealthConnectPermissionsRationaleAction(intent.action)) {
        return ParityInboundAction.HealthConnectPermissionsRationale
    }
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
        ParityInboundAction.HealthConnectPermissionsRationale -> false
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
        CommandPaletteSystemAction.SWITCH_SERVER -> ParityRoute.GatewayConnections
        CommandPaletteSystemAction.OPEN_MODEL_PICKER -> ParityRoute.ModelAdvanced
        CommandPaletteSystemAction.OPEN_PLAN_AND_QUOTA -> ParityRoute.AccountPlan
        CommandPaletteSystemAction.OPEN_USAGE_STATS -> ParityRoute.Analytics
        CommandPaletteSystemAction.OPEN_INBOX -> ParityRoute.RoutinesInbox
        CommandPaletteSystemAction.OPEN_COMMAND_CENTER -> ParityRoute.CommandCenter
        CommandPaletteSystemAction.NEW_CHAT,
        CommandPaletteSystemAction.IMPORT_AGENT,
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
    val timelineNavigator: ConversationTimelineNavigator,
    val keepAwakeController: KeepAwakeController,
    val agentProgressProjector: AgentProgressProjector,
    val agentProgressPublisher: AgentProgressNotificationPublisher,
    val unreadSyncController: SessionUnreadSyncController,
    val chatStatusBarConfigStore: ChatStatusBarConfigStore,
) {
    var activeRoute by mutableStateOf<ParityRoute?>(null)
    var settingsHubOpen by mutableStateOf(false)
    var activeChatOverlay by mutableStateOf<ParityChatOverlay?>(null)
    var pendingConfirmation by mutableStateOf<ParityInboundAction?>(null)
    var activeSpotlightCue by mutableStateOf<DiscoveryCue?>(null)
    var showFourTierStop by mutableStateOf(false)
    var showWhatsNew by mutableStateOf(false)
    var activeChatStatusBarConfig by mutableStateOf(chatStatusBarConfigStore.load())
    var onboardingAutoChecked by mutableStateOf(false)
    var onCommandPaletteTarget: ((CommandPaletteTarget, CommandPaletteItem) -> Unit)? = null

    fun triggerDiscoveryCueForScene(scene: FeatureScene) {
        if (activeSpotlightCue != null) return
        val cue = onboardingStore.nextCueForScene(scene) ?: return
        activeSpotlightCue = cue
    }

    fun openRoute(route: ParityRoute) {
        settingsHubOpen = false
        activeChatOverlay = null
        activeRoute = route
        when (route) {
            ParityRoute.Plugins,
            ParityRoute.SkillCurator,
            -> triggerDiscoveryCueForScene(FeatureScene.CAPABILITIES_CENTER)
            ParityRoute.StarMap -> triggerDiscoveryCueForScene(FeatureScene.MEMORY_STAR_MAP)
            ParityRoute.MobileGrants -> triggerDiscoveryCueForScene(FeatureScene.MOBILE_ACTIONS_GRANTS)
            ParityRoute.GitReview,
            ParityRoute.Terminal,
            -> triggerDiscoveryCueForScene(FeatureScene.GIT_REVIEW_TERMINAL)
            ParityRoute.ThemeGallery -> triggerDiscoveryCueForScene(FeatureScene.THEME_GALLERY)
            else -> Unit
        }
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
        showWhatsNew = false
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
        val errorRecoveryController =
            ErrorRecoveryController(
                RetryAfterScheduler(
                    store = retryStore,
                    backend = WorkManagerRetryAfterBackend(appCtx),
                ),
            )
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
        val timelineNavigator = ConversationTimelineNavigator()
        val keepAwakeController = KeepAwakeController(AndroidPhoneKeepAwakeBackend(appCtx))
        val agentProgressProjector = AgentProgressProjector()
        val agentProgressPublisher = AgentProgressNotificationPublisher(appCtx)
        val unreadSyncGateway =
            SessionBatchHttpClient(
                base = api.origin,
                client = api.authenticatedHttpClient,
                identity = { api.identity },
                generation = { api.nativeGateway.authenticationGeneration },
            )
        val unreadSyncController = SessionUnreadSyncController(unreadSyncGateway)
        val chatStatusBarConfigStore =
            ChatStatusBarConfigStore(
                prefs = appCtx.accountPreferences("chat_status_bar", accountKey),
                scopeKey = accountKey,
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
            timelineNavigator = timelineNavigator,
            keepAwakeController = keepAwakeController,
            agentProgressProjector = agentProgressProjector,
            agentProgressPublisher = agentProgressPublisher,
            unreadSyncController = unreadSyncController,
            chatStatusBarConfigStore = chatStatusBarConfigStore,
        ).also { stateRef = it }
    }
}

internal fun buildParityQueueControlTransport(
    api: Api,
    profile: String,
): QueueControlTransport =
    object : QueueControlTransport {
        private val rpc = buildGatewayRpcCaller(api, profile)

        override suspend fun resumeServerQueue(request: QueueResumeRequest): JSONObject =
            rpc.call(request.method, request.params()) {}

        override suspend fun cancelServerRow(request: QueueCancelRequest): JSONObject =
            rpc.call(request.method, request.params()) {}

        override suspend fun resolveUnknownRow(request: QueueResolveUnknownRequest): JSONObject =
            rpc.call(request.method, request.params()) {}

        override suspend fun changeServerRow(change: QueueChange): JSONObject =
            rpc.call(change.method, change.params()) {}

        override suspend fun executeStopStep(step: StopRpcStep): JSONObject =
            rpc.call(step.method, step.params) {}
    }

internal fun dispatchParityErrorRecoveryAction(
    action: ErrorRecoveryAction,
    armedTask: ArmedRetryTask?,
    onDismiss: () -> Unit,
    onRetryInPlace: () -> Unit,
    onArmRetryAfter: () -> Unit,
    onCancelArmedRetry: (String) -> Unit,
    onRestoreDraft: () -> Unit,
    onInspectPartialResults: () -> Unit,
    onCompactContext: () -> Unit,
    onOpenRoute: (ParityRoute) -> Unit,
    onReconnectServer: () -> Unit,
    onSwitchServer: () -> Unit,
    onNewChat: () -> Unit,
) {
    when (action.kind) {
        ErrorRecoveryActionKind.RETRY_IN_PLACE -> {
            onDismiss()
            onRetryInPlace()
        }
        ErrorRecoveryActionKind.ARM_RETRY_AFTER -> onArmRetryAfter()
        ErrorRecoveryActionKind.CANCEL_ARMED_RETRY -> armedTask?.taskId?.let(onCancelArmedRetry)
        ErrorRecoveryActionKind.RECOVER_DRAFT -> {
            onRestoreDraft()
            onDismiss()
        }
        ErrorRecoveryActionKind.INSPECT_PARTIAL_RESULTS -> {
            onInspectPartialResults()
            onDismiss()
        }
        ErrorRecoveryActionKind.COMPACT_CONTEXT -> {
            onCompactContext()
            onDismiss()
        }
        ErrorRecoveryActionKind.SWITCH_MODEL -> onOpenRoute(ParityRoute.ModelAdvanced)
        ErrorRecoveryActionKind.SWITCH_PROVIDER,
        ErrorRecoveryActionKind.OPEN_ENDPOINT_SETTINGS,
        -> onOpenRoute(ParityRoute.Providers)
        ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA -> onOpenRoute(ParityRoute.AccountPlan)
        ErrorRecoveryActionKind.OPEN_LOGS -> onOpenRoute(ParityRoute.LogsViewer)
        ErrorRecoveryActionKind.RUN_DOCTOR,
        ErrorRecoveryActionKind.RESTART_LOCAL_RUNTIME,
        -> onOpenRoute(ParityRoute.SystemDiagnostics)
        ErrorRecoveryActionKind.FREE_STORAGE -> onOpenRoute(ParityRoute.AutoArchive)
        ErrorRecoveryActionKind.OPEN_PERMISSIONS_OR_GRANTS -> onOpenRoute(ParityRoute.MobileGrants)
        ErrorRecoveryActionKind.RECONNECT -> {
            onDismiss()
            onReconnectServer()
        }
        ErrorRecoveryActionKind.RELOGIN -> onSwitchServer()
        ErrorRecoveryActionKind.START_NEW_CHAT -> {
            onDismiss()
            onNewChat()
        }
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
    workgroupRooms: List<HostedGroupRoom> = emptyList(),
    projects: List<ProjectListing> = emptyList(),
    capabilitySnapshots: Map<String, ProfileCapabilitySnapshot> = emptyMap(),
    libraryArtifacts: List<SafeLibraryArtifact> = emptyList(),
    slashCapabilities: SlashCommandCapabilities? = null,
    currentModelLabel: String? = null,
    activeGoal: SessionGoalSnapshot? = null,
    activeSubagents: List<ActiveStopSubagent> = emptyList(),
    activeProcesses: List<ActiveStopProcess> = emptyList(),
    serverQueue: ServerQueue? = null,
    onInsertDraft: (String) -> Unit,
    onSendSlashCommand: (String) -> Unit,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onStopCurrentTurn: () -> Unit,
    onJumpToTimelineRow: (Long?) -> Unit,
    onRestoreReadingPosition: (ChatReadingPosition) -> Unit = {},
    onLoadEarlierHistory: () -> Unit = {},
    onSearchInConversation: (String) -> Unit = {},
    onExecuteInlineEdit: (ChatMsg, String) -> Unit = { _, text -> onInsertDraft(text) },
    onExecuteBranchFromMessage: (ChatMsg, String?) -> Unit = { _, text -> if (!text.isNullOrBlank()) onInsertDraft(text) },
    onAttachImageUris: (List<Uri>) -> Unit = {},
    onPauseLocalQueue: () -> Unit,
    onResumeQueue: () -> Unit,
    onRunSingleLocalQueued: (String) -> Unit,
    onRemoveLocalQueued: (String) -> Unit,
    onRetryLastError: () -> Unit = {},
    onRestoreRecoveredDraft: () -> Unit = {},
    onInspectPartialResults: () -> Unit = {},
    onCompactContext: () -> Unit = {},
    onOpenAgentManagement: (profile: String?) -> Unit = {},
    onExportSession: () -> Unit = {},
    onReconnectServer: () -> Unit = {},
    onCheckUpdates: () -> Unit = {},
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
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    // Re-probe Android 14+ special & notification permissions automatically on return from OS Settings.
    // On revocation, immediately stop dependent foreground/notification actions and NEVER auto-replay on re-grant.
    val permissionRouter =
        rememberSystemPermissionRouter(
            watchedRequests = PARITY_WATCHED_SYSTEM_PERMISSION_REQUESTS,
            onReturnOutcome = { outcome ->
                val notice =
                    when (outcome) {
                        is SystemPermissionReturnOutcome.GrantedNow ->
                            "已开启「${outcome.destination.titleZh}」"
                        is SystemPermissionReturnOutcome.RevokedNow -> {
                            if (outcome.destination == SystemPermissionDestination.APP_NOTIFICATIONS) {
                                parity.agentProgressPublisher.dismiss()
                            }
                            "已关闭「${outcome.destination.titleZh}」，相关动作已停止"
                        }
                        is SystemPermissionReturnOutcome.StillDenied ->
                            "「${outcome.destination.titleZh}」仍未授权"
                        is SystemPermissionReturnOutcome.UnchangedGranted,
                        is SystemPermissionReturnOutcome.CompletedReturn,
                        -> null
                    }
                if (notice != null) {
                    Toast.makeText(context, notice, Toast.LENGTH_SHORT).show()
                }
            },
        )
    val permissionStatuses by permissionRouter.statuses.collectAsState()
    val notificationsDenied =
        permissionStatuses[SystemPermissionDestination.APP_NOTIFICATIONS] == SystemPermissionStatus.DENIED
    LaunchedEffect(notificationsDenied) {
        if (notificationsDenied) {
            parity.agentProgressPublisher.dismiss()
        }
    }

    // Reconcile directory unread state & clear optimistic unread guard when viewing an active remote session.
    val unreadOwnerKey = remember(accountKey, activeProfile) { "$accountKey:$activeProfile" }
    LaunchedEffect(unreadOwnerKey, directorySessions) {
        val refreshTick = parity.unreadSyncController.nextRefreshTick()
        val rows = directorySessions.associate { it.sessionId to false }
        parity.unreadSyncController.confirmFromListPage(unreadOwnerKey, rows, refreshTick)
    }
    val openedRemoteSid = session.sessionId?.takeIf(String::isNotBlank).orEmpty()
    LaunchedEffect(unreadOwnerKey, openedRemoteSid, online) {
        if (openedRemoteSid.isEmpty() || !online) return@LaunchedEffect
        if (parity.unreadSyncController.effectiveUnread(unreadOwnerKey, openedRemoteSid, serverUnread = false)) {
            parity.unreadSyncController.setUnread(
                ownerKey = unreadOwnerKey,
                profile = activeProfile,
                sessionId = openedRemoteSid,
                unread = false,
                currentServerUnread = true,
            )
        }
    }
    DisposableEffect(unreadOwnerKey) {
        onDispose { parity.unreadSyncController.clearScope(unreadOwnerKey) }
    }

    SideEffect {
        parity.onCommandPaletteTarget = { target, _ ->
            dispatchParityCommandPaletteTarget(
                target = target,
                parity = parity,
                activeProfile = activeProfile,
                onNewChat = onNewChat,
                onSelectBot = onSelectBot,
                onOpenSession = onOpenSession,
                onOpenAgentManagement = onOpenAgentManagement,
                onExportSession = onExportSession,
                onReconnectServer = onReconnectServer,
                onCheckUpdates = onCheckUpdates,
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

    // Keep-Awake & Agent Live Progress notifications bound strictly to active runs & account scope.
    val currentTurnRunning = session.live != null && session.live?.finished == false
    val activeRunKey = session.live?.startedAt?.toString() ?: session.sessionId ?: session.key
    LaunchedEffect(currentTurnRunning, activeRunKey, commandCenterSnapshot.counts.activeRuns) {
        if (currentTurnRunning || commandCenterSnapshot.counts.activeRuns > 0) {
            parity.keepAwakeController.onRunStarted(activeRunKey)
        } else {
            parity.keepAwakeController.onRunStopped(null)
        }
        val originStr = api.origin.toString().trimEnd('/')
        val localRuns =
            buildList {
                if (currentTurnRunning) {
                    val toolCalls = session.live?.parts?.count { it is Part.Tool } ?: 0
                    val needsAttention =
                        session.live?.hasOpenApproval == true || session.live?.hasOpenClarification == true
                    val stage =
                        when {
                            needsAttention -> AgentLiveStage.WAITING
                            toolCalls > 0 -> AgentLiveStage.TOOL
                            else -> AgentLiveStage.WRITING
                        }
                    add(
                        LocalAgentRunProgress(
                            serverOrigin = originStr,
                            accountId = accountKey,
                            profileKey = activeProfile,
                            agentDisplayName = activeProfileLabel,
                            sessionKey = session.sessionId ?: session.key,
                            stage = stage,
                            toolCalls = toolCalls,
                            attentionNeeded = needsAttention,
                            attentionLabel = if (needsAttention) "待确认" else null,
                            stoppable = true,
                        ),
                    )
                }
            }
        val allowed = authorizedBots.mapTo(mutableSetOf()) { it.first }
        val spec =
            parity.agentProgressProjector.project(
                localRuns = localRuns,
                allowedProfiles = allowed,
                activeServerOrigin = originStr,
                activeAccountId = accountKey,
            )
        parity.agentProgressPublisher.publish(spec)
    }

    DisposableEffect(accountKey) {
        onDispose {
            parity.serverRequestRouter.clearForAccountBoundary()
            parity.keepAwakeController.onRunStopped(null)
            parity.agentProgressPublisher.dismiss()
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

    // First-launch onboarding auto-trigger + remote reconciliation + upgrade-only What's New sheet.
    LaunchedEffect(accountKey, online, activeProfile) {
        if (online) {
            val capturedRev = parity.onboardingStore.state.value.localRevision
            runCatching {
                val rpc = buildGatewayRpcCaller(api, activeProfile)
                val onboardingClient =
                    OnboardingRpcClient(
                        OnboardingGatewayTransport { method, params -> rpc.call(method, params) {} },
                    )
                val remote = onboardingClient.fetchState(sessionless = true)
                parity.onboardingStore.reconcileRemote(remote, capturedRev)
            }
        }
        if (!parity.onboardingAutoChecked) {
            parity.onboardingAutoChecked = true
            val snap = parity.onboardingStore.state.value
            if (snap.shouldShowInitialFlow && parity.activeRoute == null) {
                parity.openRoute(ParityRoute.OnboardingReplay)
            } else if (parity.onboardingStore.shouldShowWhatsNew(FeatureDiscoveryCatalog.latestWhatsNew.versionCode)) {
                parity.showWhatsNew = true
            } else {
                parity.triggerDiscoveryCueForScene(FeatureScene.CHAT_FIRST_OPEN)
            }
        }
    }
    LaunchedEffect(session.displayHistory.size) {
        if (session.displayHistory.size >= 12) {
            parity.triggerDiscoveryCueForScene(FeatureScene.TIMELINE_FIRST_LONG_CHAT)
        }
    }
    LaunchedEffect(parity.commandPaletteController.visible) {
        if (parity.commandPaletteController.visible) {
            parity.triggerDiscoveryCueForScene(FeatureScene.COMMAND_PALETTE)
        }
    }

    // Lazily enrich live Command Palette domains (scheduled tasks, plugins, toolsets) when palette opens.
    var liveScheduledTasks by remember(accountKey, activeProfile) { mutableStateOf<List<ScheduledTask>>(emptyList()) }
    var livePlugins by remember(accountKey, activeProfile) { mutableStateOf<List<HubAgentPlugin>>(emptyList()) }
    var liveToolsets by remember(accountKey, activeProfile) { mutableStateOf<List<ToolsetItem>>(emptyList()) }
    LaunchedEffect(parity.commandPaletteController.visible, accountKey, activeProfile, online) {
        if (!parity.commandPaletteController.visible || !online) return@LaunchedEffect
        runCatching { api.scheduledTasks(activeProfile).list() }.onSuccess { liveScheduledTasks = it }
        runCatching { parity.capabilityClient.getPluginsHub(activeProfile).plugins }.onSuccess { livePlugins = it }
        runCatching { parity.capabilityClient.listToolsets(activeProfile) }.onSuccess { liveToolsets = it }
    }

    // Keep Command Palette 17-domain data snapshot in sync with live sessions/messages/bots/capabilities.
    LaunchedEffect(
        accountKey,
        activeProfile,
        session.sessionId,
        session.displayHistory.size,
        directorySessions,
        authorizedBots,
        workgroupRooms,
        projects,
        capabilitySnapshots,
        libraryArtifacts,
        liveScheduledTasks,
        livePlugins,
        liveToolsets,
        sprint.modelCatalogs[activeProfile],
        currentModelLabel,
        parity.errorRecoveryController.activeReport,
        online,
    ) {
        val originStr = api.origin.toString().trimEnd('/')
        val scopeMeta =
            CommandPaletteScope(
                serverOrigin = originStr,
                accountId = accountKey,
                profileId = activeProfile,
                sessionId = session.sessionId,
            )
        val profileLabels = authorizedBots.toMap()
        val allowedProfileSet = authorizedBots.mapTo(mutableSetOf()) { it.first }
        val agents =
            authorizedBots.map { (prof, label) ->
                val summary = profiles.summaries[prof]
                val catalog = sprint.modelCatalogs[prof]
                CommandPaletteAgentEntry(
                    profileId = prof,
                    displayName = label,
                    description = summary?.title.orEmpty(),
                    currentModel = catalog?.currentModel?.takeIf(String::isNotBlank),
                    isCurrent = prof == activeProfile,
                )
            }
        val sessions =
            directorySessions
                .filter { entry ->
                    val owner = entry.sessionId.sessionProfile() ?: activeProfile
                    owner in allowedProfileSet
                }.take(80)
                .map { entry ->
                    val owner = entry.sessionId.sessionProfile() ?: activeProfile
                    CommandPaletteSessionEntry(
                        sessionId = entry.sessionId,
                        title = entry.title.ifBlank { entry.sessionId },
                        profileId = owner,
                        profileLabel = profileLabels[owner] ?: owner,
                        updatedAtMs = entry.lastActiveAt * 1000L,
                        pinned = entry.pinned,
                        archived = entry.archived,
                    )
                }
        val activeSid = session.sessionId ?: session.key
        val messages =
            session.displayHistory
                .takeLast(40)
                .mapIndexedNotNull { idx, msg ->
                    val text = msg.plainText.trim()
                    if (text.isEmpty()) return@mapIndexedNotNull null
                    CommandPaletteMessageEntry(
                        messageId = msg.serverId?.toString() ?: "local-$idx",
                        sessionId = activeSid,
                        sessionTitle = session.displayTitle.ifBlank { "当前会话" },
                        snippet = text.take(120),
                        role = msg.role,
                        profileId = session.botProfile ?: activeProfile,
                        sentAtMs = msg.sentAt,
                    )
                }
        val workgroups =
            workgroupRooms.map { room ->
                CommandPaletteWorkgroupEntry(
                    workgroupId = room.key,
                    name = room.name,
                    membersSummary = "${room.members.size} 位成员",
                    updatedAtMs = room.updatedAt,
                )
            }
        val projectEntries =
            projects.map { listing ->
                CommandPaletteProjectEntry(
                    projectId = listing.project.id,
                    name = listing.project.name,
                    pathOrSummary = listing.project.directories.firstOrNull() ?: listing.project.description,
                    sharedBotCount = listing.project.record?.agents?.size ?: 1,
                )
            }
        val trackedArtifacts = parity.artifactTracker.allTrackedArtifacts()
        val artifactEntries =
            (
                libraryArtifacts.take(40).map { item ->
                    CommandPaletteArtifactEntry(
                        artifactId = item.id,
                        title = item.title,
                        kindLabel = item.kind.name,
                        profileId = item.profile,
                        updatedAtMs = item.timestampMs,
                    )
                } +
                    trackedArtifacts.take(30).map { tracked ->
                        CommandPaletteArtifactEntry(
                            artifactId = tracked.slug,
                            title = tracked.title,
                            kindLabel = tracked.kind.name,
                            profileId = tracked.profile,
                            updatedAtMs = tracked.updatedAtMs,
                        )
                    }
            ).distinctBy { it.artifactId }
        val fileEntries =
            trackedArtifacts.take(40).mapNotNull { tracked ->
                val path = tracked.path?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                CommandPaletteFileEntry(
                    path = path,
                    displayName = tracked.title,
                    locationSummary = path,
                    sessionId = tracked.sessionId,
                    profileId = tracked.profile,
                )
            }
        val capSnap = capabilitySnapshots[activeProfile]
        val skillEntries =
            capSnap?.skills.orEmpty().map { sk ->
                CommandPaletteSkillEntry(
                    skillId = sk.name,
                    name = sk.name,
                    description = sk.description,
                    enabled = sk.enabled,
                    profileId = activeProfile,
                )
            }
        val toolEntries =
            buildList {
                liveToolsets.forEach { ts ->
                    add(
                        CommandPaletteToolEntry(
                            toolName = ts.name,
                            displayName = ts.label.ifBlank { ts.name },
                            description = ts.description,
                            toolsetOrServer = ts.platformLabel.ifBlank { ts.platform },
                            profileId = activeProfile,
                        ),
                    )
                }
                capSnap?.mcpServers.orEmpty().forEach { mcp ->
                    add(
                        CommandPaletteToolEntry(
                            toolName = "mcp:${mcp.name}",
                            displayName = mcp.name,
                            description = if (mcp.enabled) "MCP 已启用" else "MCP 未启用",
                            toolsetOrServer = "MCP",
                            profileId = activeProfile,
                        ),
                    )
                }
            }
        val pluginEntries =
            livePlugins.map { pl ->
                CommandPalettePluginEntry(
                    pluginId = pl.name,
                    name = pl.name,
                    description = pl.description,
                    enabled = !pl.userHidden && pl.runtimeStatus != "disabled",
                    profileId = activeProfile,
                )
            }
        val catalog = sprint.modelCatalogs[activeProfile]
        val providerEntries =
            catalog?.providers.orEmpty().map { prov ->
                CommandPaletteProviderEntry(
                    slug = prov.slug,
                    name = prov.name,
                    authenticated = prov.authenticated,
                    modelCount = prov.models.size,
                )
            }
        val modelEntries =
            catalog?.let { cat ->
                cat.providers.flatMap { prov ->
                    prov.models.take(25).map { modelId ->
                        CommandPaletteModelEntry(
                            modelId = modelId,
                            displayName = modelId,
                            providerSlug = prov.slug,
                            providerName = prov.name,
                            isCurrent = modelId == cat.currentModel && prov.slug == cat.currentProvider,
                            authenticated = prov.authenticated,
                        )
                    }
                }
            }.orEmpty()
        val scheduledEntries =
            liveScheduledTasks.map { task ->
                CommandPaletteScheduledTaskEntry(
                    taskId = task.id,
                    name = task.name,
                    scheduleSummary = task.schedule.display.ifBlank { task.schedule.value.ifBlank { task.next } },
                    ownerProfileId = task.profile ?: activeProfile,
                    paused = !task.enabled || task.state.equals("paused", ignoreCase = true),
                )
            }
        val activeRun =
            CommandPaletteActiveRunSnapshot(
                isRunning = currentTurnRunning,
                runId = session.live?.startedAt?.toString(),
                sessionId = session.sessionId,
                queuedCount = session.queue.entries.size,
                activeSubagentCount = activeSubagents.size,
                pendingApprovalCount = commandCenterSnapshot.counts.pendingApprovals,
                pendingClarificationCount = commandCenterSnapshot.counts.pendingClarifications,
                hasActiveError = parity.errorRecoveryController.activeReport != null,
                statusSummary = if (currentTurnRunning) "回复进行中" else "",
            )
        parity.commandPaletteController.updateSnapshot(
            CommandPaletteDataSourceSnapshot(
                scope = scopeMeta,
                connected = online,
                currentModelLabel = currentModelLabel ?: catalog?.currentModel?.takeIf(String::isNotBlank),
                defaultModelLabel = catalog?.currentModel?.takeIf(String::isNotBlank),
                activeSessionId = session.sessionId,
                activeProfileId = activeProfile,
                sessions = sessions,
                messages = messages,
                agents = agents,
                workgroups = workgroups,
                projects = projectEntries,
                artifacts = artifactEntries,
                files = fileEntries,
                skills = skillEntries,
                tools = toolEntries,
                plugins = pluginEntries,
                models = modelEntries,
                providers = providerEntries,
                scheduledTasks = scheduledEntries,
                activeRun = activeRun,
                slashCapabilities = slashCapabilities ?: SlashCommandCapabilities(sessionAuthority = true),
            ),
        )
    }

    // Dispatch inbound deep links, launcher shortcuts, quick tiles, Health Connect rationale, and handoffs.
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

    // 4. Structured Error Recovery Host (with real Retry / Arm / Cancel / Draft / Partial / Compact actions)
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
    val latestRetryScope by rememberUpdatedState(retryScope)
    val latestOnRetryLastError by rememberUpdatedState(onRetryLastError)
    val latestTurnRunning by rememberUpdatedState(currentTurnRunning)

    fun buildLiveRetryContext(): RetryContextSnapshot =
        RetryContextSnapshot(
            activeServerOrigin = latestRetryScope.serverOrigin,
            activeAccountId = latestRetryScope.accountId,
            activeBotProfile = latestRetryScope.botProfile,
            activeSessionId = latestRetryScope.sessionId,
            currentAuthEpoch = latestRetryScope.authEpoch,
        )

    LaunchedEffect(accountKey, parity.errorRecoveryController) {
        parity.errorRecoveryController.scheduler.restoreAfterProcessRestart(buildLiveRetryContext())
    }
    DisposableEffect(accountKey, parity.errorRecoveryController) {
        val delegate =
            object : RetryAfterBackgroundRuntime.Delegate {
                override suspend fun onBackgroundRetryWake(
                    context: Context,
                    taskId: String,
                ) {
                    triggerDueParityRetries(
                        controller = parity.errorRecoveryController,
                        context = buildLiveRetryContext(),
                        isTurnRunning = { latestTurnRunning },
                        executeRetry = { withContext(Dispatchers.Main.immediate) { latestOnRetryLastError() } },
                        onExecutedOnce = {
                            withContext(Dispatchers.Main.immediate) {
                                parity.errorRecoveryController.dismissError()
                            }
                        },
                        taskId = taskId,
                    )
                }
            }
        RetryAfterBackgroundRuntime.delegate = delegate
        onDispose {
            if (RetryAfterBackgroundRuntime.delegate === delegate) {
                RetryAfterBackgroundRuntime.delegate = null
            }
        }
    }
    val armedRetryTasks by parity.errorRecoveryController.scheduler.tasks.collectAsState()
    val nextArmedRetry =
        armedRetryTasks
            .filter {
                it.status == ArmedRetryStatus.ARMED &&
                    it.scope.sessionScopeKey == retryScope.sessionScopeKey
            }.minByOrNull { it.retryAtEpochMs }
    val nextArmedTaskId = nextArmedRetry?.taskId.orEmpty()
    val nextArmedRetryAtMs = nextArmedRetry?.retryAtEpochMs ?: 0L
    LaunchedEffect(nextArmedTaskId, nextArmedRetryAtMs, retryScope) {
        if (nextArmedTaskId.isEmpty() || nextArmedRetryAtMs <= 0L) return@LaunchedEffect
        val waitMs = (nextArmedRetryAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (waitMs > 0L) delay(waitMs)
        triggerDueParityRetries(
            controller = parity.errorRecoveryController,
            context = buildLiveRetryContext(),
            isTurnRunning = { latestTurnRunning },
            executeRetry = { withContext(Dispatchers.Main.immediate) { latestOnRetryLastError() } },
            onExecutedOnce = {
                withContext(Dispatchers.Main.immediate) {
                    parity.errorRecoveryController.dismissError()
                }
            },
            taskId = nextArmedTaskId,
        )
    }
    DisposableEffect(lifecycle, retryScope) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    val snapshot = buildLiveRetryContext()
                    parity.errorRecoveryController.onScreenReturned(snapshot)
                    scope.launch {
                        triggerDueParityRetries(
                            controller = parity.errorRecoveryController,
                            context = snapshot,
                            isTurnRunning = { latestTurnRunning },
                            executeRetry = { withContext(Dispatchers.Main.immediate) { latestOnRetryLastError() } },
                            onExecutedOnce = {
                                withContext(Dispatchers.Main.immediate) {
                                    parity.errorRecoveryController.dismissError()
                                }
                            },
                        )
                    }
                }
            }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val turnOrRequestId = session.live?.startedAt?.toString() ?: session.key
    ErrorRecoveryHost(
        controller = parity.errorRecoveryController,
        scope = retryScope,
        turnOrRequestId = turnOrRequestId,
        payloadText = session.input,
        actionHandler =
            object : ErrorRecoveryActionHandler {
                override fun onAction(
                    action: ErrorRecoveryAction,
                    report: StructuredErrorReport,
                    armedTask: ArmedRetryTask?,
                ) {
                    dispatchParityErrorRecoveryAction(
                        action = action,
                        armedTask = armedTask,
                        onDismiss = parity.errorRecoveryController::dismissError,
                        onRetryInPlace = onRetryLastError,
                        onArmRetryAfter = {
                            val outcome =
                                parity.errorRecoveryController.armRetryOnce(
                                    scope = retryScope,
                                    turnOrRequestId = turnOrRequestId,
                                    payloadText = session.input,
                                )
                            val feedback =
                                when (outcome) {
                                    is ArmRetryOutcome.Armed -> "已预约恢复后自动重试一次"
                                    is ArmRetryOutcome.Rejected -> outcome.detail
                                }
                            Toast.makeText(context, feedback, Toast.LENGTH_SHORT).show()
                        },
                        onCancelArmedRetry = { taskId ->
                            parity.errorRecoveryController.cancelArmedRetry(taskId)
                            Toast.makeText(context, "已取消预约重试", Toast.LENGTH_SHORT).show()
                        },
                        onRestoreDraft = onRestoreRecoveredDraft,
                        onInspectPartialResults = onInspectPartialResults,
                        onCompactContext = onCompactContext,
                        onOpenRoute = parity::openRoute,
                        onReconnectServer = onReconnectServer,
                        onSwitchServer = onSwitchServer,
                        onNewChat = onNewChat,
                    )
                }
            },
    )

    // 5. Progressive Feature Discovery Spotlight Overlay & Upgrade What's New Sheet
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
    if (parity.showWhatsNew) {
        WhatsNewSheet(
            release = FeatureDiscoveryCatalog.latestWhatsNew,
            onDismiss = {
                parity.showWhatsNew = false
                parity.onboardingStore.markWhatsNewSeen(FeatureDiscoveryCatalog.latestWhatsNew.versionCode)
            },
            onTryThemes = {
                parity.showWhatsNew = false
                parity.onboardingStore.markWhatsNewSeen(FeatureDiscoveryCatalog.latestWhatsNew.versionCode)
                parity.openRoute(ParityRoute.ThemeGallery)
            },
        )
    }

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

    // 7. Four-Tier Granular Stop Sheet (Current Turn, Entire Goal, Background Process, Specific Subagent)
    if (parity.showFourTierStop) {
        val sid = session.sessionId ?: session.key
        var liveActiveGoal by remember(sid, activeProfile, activeGoal) { mutableStateOf(activeGoal) }
        LaunchedEffect(sid, activeProfile, uiAuth) {
            val remoteSid = session.sessionId?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
            val profileEpoch = sprint.captureProfileEpoch(activeProfile)
            val sessionEpoch = sprint.captureSessionEpoch(session.key)
            runCatching {
                sprint.withAttachedAuthoritySession(
                    session = session,
                    profile = activeProfile,
                    allowSessionControl = false,
                    authGen = uiAuth,
                    epoch = profileEpoch,
                    sessionEpoch = sessionEpoch,
                ) { handle ->
                    val reply = handle.connection.call("session.control.read", JSONObject().put("session_id", remoteSid))
                    reply.sessionGoal(handle.attached.snapshot.nativeText("replay_epoch"))
                }
            }.getOrNull()?.let { fetched -> liveActiveGoal = fetched }
        }
        val targets =
            remember(sid, currentTurnRunning, session.live?.native?.generation, liveActiveGoal, activeProcesses, activeSubagents) {
                val built =
                    buildGranularStopTargets(
                        sessionId = sid,
                        turnRunning = currentTurnRunning,
                        executionGeneration = session.live?.native?.generation,
                        holdQueueOnTurnStop = true,
                        activeGoal = liveActiveGoal,
                        activeProcesses = activeProcesses,
                        activeSubagents = activeSubagents,
                    )
                built.ifEmpty {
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
            }
        val stopTransport = remember(api, activeProfile) { buildParityQueueControlTransport(api, activeProfile) }
        FourTierStopSheet(
            targets = targets,
            onConfirmStop = { target ->
                parity.showFourTierStop = false
                if (target.tier == StopGranularityTier.CURRENT_TURN) {
                    onStopCurrentTurn()
                    Toast.makeText(context, "已请求停止：${target.title}", Toast.LENGTH_SHORT).show()
                } else {
                    if (target.tier == StopGranularityTier.ENTIRE_GOAL_OR_TASK && currentTurnRunning) {
                        onStopCurrentTurn()
                    }
                    scope.launch {
                        var failedMsg: String? = null
                        for (step in target.steps) {
                            runCatching { stopTransport.executeStopStep(step) }
                                .onFailure { err -> failedMsg = err.message ?: "停止指令未获服务端确认" }
                            if (failedMsg != null) break
                        }
                        val toastText = failedMsg ?: "已执行：${target.title}"
                        Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
                    }
                }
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
            serverQueue = serverQueue,
            uiAuth = uiAuth,
            onInsertDraft = onInsertDraft,
            onJumpToTimelineRow = onJumpToTimelineRow,
            onRestoreReadingPosition = onRestoreReadingPosition,
            onLoadEarlierHistory = onLoadEarlierHistory,
            onSearchInConversation = onSearchInConversation,
            onExecuteInlineEdit = onExecuteInlineEdit,
            onExecuteBranchFromMessage = onExecuteBranchFromMessage,
            onAttachImageUris = onAttachImageUris,
            onPauseLocalQueue = onPauseLocalQueue,
            onResumeQueue = onResumeQueue,
            onRunSingleLocalQueued = onRunSingleLocalQueued,
            onRemoveLocalQueued = onRemoveLocalQueued,
            onOpenRoute = { route -> parity.openRoute(route) },
            onOpenAgentManagement = onOpenAgentManagement,
            onOpenScheduledTasks = onOpenScheduledTasks,
            onOpenSettings = onOpenSettings,
            onOpenSession = onOpenSession,
            onNewChat = onNewChat,
            onDismiss = { parity.activeChatOverlay = null },
        )
    }

    // 9. Chapter 5 Settings Hub Dialog (with Onboarding Replay & What's New controls)
    if (parity.settingsHubOpen) {
        WorkspaceDialog(onClose = { parity.settingsHubOpen = false }) {
            ParitySettingsHubScreen(
                onOpenRoute = { parity.openRoute(it) },
                onOpenCommandPalette = {
                    parity.settingsHubOpen = false
                    parity.commandPaletteController.open()
                },
                onBack = { parity.settingsHubOpen = false },
                onReplayOnboarding = {
                    parity.onboardingStore.replayOnboarding()
                    parity.openRoute(ParityRoute.OnboardingReplay)
                },
                onReplayDiscoveryTips = {
                    parity.onboardingStore.replayAllDiscovery()
                    Toast.makeText(context, "已重置所有场景功能提示", Toast.LENGTH_SHORT).show()
                },
                onOpenWhatsNew = {
                    parity.settingsHubOpen = false
                    parity.showWhatsNew = true
                },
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
            onDismiss = {
                parity.activeRoute = null
                parity.activeChatStatusBarConfig = parity.chatStatusBarConfigStore.load()
            },
            onNavigateRoute = { next -> parity.openRoute(next) },
            onInsertDraft = onInsertDraft,
            onSendSlashCommand = onSendSlashCommand,
            onOpenSession = onOpenSession,
            onRequestStop = { parity.showFourTierStop = true },
            onContinueRoutineInChat = onContinueRoutineInChat,
            onSwitchServer = onSwitchServer,
            onSignOut = onSignOut,
            onUnauthorized = onUnauthorized,
            artifactTracker = parity.artifactTracker,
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
        ParityInboundAction.HealthConnectPermissionsRationale -> {
            parity.openRoute(ParityRoute.MobileGrants)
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
    serverQueue: ServerQueue?,
    uiAuth: Int,
    onInsertDraft: (String) -> Unit,
    onJumpToTimelineRow: (Long?) -> Unit,
    onRestoreReadingPosition: (ChatReadingPosition) -> Unit,
    onLoadEarlierHistory: () -> Unit,
    onSearchInConversation: (String) -> Unit,
    onExecuteInlineEdit: (ChatMsg, String) -> Unit,
    onExecuteBranchFromMessage: (ChatMsg, String?) -> Unit,
    onAttachImageUris: (List<Uri>) -> Unit,
    onPauseLocalQueue: () -> Unit,
    onResumeQueue: () -> Unit,
    onRunSingleLocalQueued: (String) -> Unit,
    onRemoveLocalQueued: (String) -> Unit,
    onOpenRoute: (ParityRoute) -> Unit,
    onOpenAgentManagement: (String?) -> Unit,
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
            val nodes =
                remember(session.displayHistory.size, bookmarkedIds) {
                    deriveLoadedTimelineNodes(session.displayHistory, bookmarkedIds)
                }
            ConversationTimelineSheet(
                nodes = nodes,
                activeIndex = (nodes.size - 1).coerceAtLeast(0),
                questionsOnlyReadingMode = parity.timelineNavigator.questionsOnlyReadingMode,
                canReturnToPreviousPosition = parity.timelineNavigator.canReturnToPreviousPosition,
                hasMoreTimelineHistory = !session.noMore,
                loadingTimelineHistory = session.loadingMore,
                onJumpToNode = { node ->
                    val plan =
                        parity.timelineNavigator.planJump(
                            sessionKey = session.key,
                            node = node,
                            remoteEntries = emptyList(),
                            hasMoreEarlierHistory = !session.noMore,
                            currentReadingPosition = session.readingPosition,
                        )
                    when (plan) {
                        is TimelineJumpPlan.RevealLoaded -> {
                            onJumpToTimelineRow(plan.location.rowId)
                            if (plan.shouldLoadEarlierHistory) onLoadEarlierHistory()
                        }
                        is TimelineJumpPlan.LoadAndRevealRemote -> {
                            onLoadEarlierHistory()
                            onJumpToTimelineRow(plan.aroundRowId)
                        }
                    }
                    onDismiss()
                },
                onReturnToPreviousPosition = {
                    parity.timelineNavigator.returnReadingPosition?.let(onRestoreReadingPosition)
                    onDismiss()
                },
                onToggleQuestionsOnly = { enabled ->
                    parity.timelineNavigator.questionsOnlyReadingMode = enabled
                },
                onToggleBookmark = { node ->
                    bookmarkedIds = bookmarkStore.toggle(bookmarkScope, node.id)
                },
                onBranchFromNode = { node ->
                    val targetMsg =
                        node.localMessageIndex?.let { session.displayHistory.getOrNull(it) }
                            ?: node.serverRowId?.let { rid -> session.displayHistory.firstOrNull { it.serverId == rid } }
                    if (targetMsg != null) {
                        onDismiss()
                        onExecuteBranchFromMessage(targetMsg, null)
                    } else {
                        Toast.makeText(context, "请先加载该条历史消息后再创建分支", Toast.LENGTH_SHORT).show()
                    }
                },
                onSearchInConversation = { query ->
                    onSearchInConversation(query)
                    onDismiss()
                },
                onLoadMoreTimelineHistory = onLoadEarlierHistory,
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
                            onExecuteInlineEdit(overlay.message, edited)
                            onDismiss()
                        },
                        onBranchInstead = { edited ->
                            onExecuteBranchFromMessage(overlay.message, edited)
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
            val batchOwnerKey = remember(accountKey, activeProfile) { "$accountKey:$activeProfile" }
            val batchController =
                remember(api, accountKey, activeProfile, parity.unreadSyncController) {
                    val gateway =
                        SessionBatchHttpClient(
                            base = api.origin,
                            client = api.authenticatedHttpClient,
                            identity = { api.identity },
                            generation = { api.nativeGateway.authenticationGeneration },
                        )
                    SessionBatchController(
                        gateway = gateway,
                        unreadSync = parity.unreadSyncController,
                    ).apply {
                        bindScope(batchOwnerKey)
                        enterSelection(session.sessionId)
                    }
                }
            val unreadRevision = parity.unreadSyncController.revision
            val snapshots =
                remember(directorySessions, activeProfile, batchOwnerKey, unreadRevision) {
                    directorySessions.map { item ->
                        SessionFlagsSnapshot(
                            sessionId = item.sessionId,
                            profile = activeProfile,
                            archived = item.archived,
                            pinned = item.pinned,
                            unread =
                                parity.unreadSyncController.effectiveUnread(
                                    ownerKey = batchOwnerKey,
                                    sessionId = item.sessionId,
                                    serverUnread = false,
                                ),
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
            val queueTransport = remember(api, activeProfile) { buildParityQueueControlTransport(api, activeProfile) }
            val queueController =
                remember(accountKey, activeProfile, api, queueTransport) {
                    val store =
                        BusyInputModeStore(
                            SharedPrefsBusyModeStorage(context.accountPreferences("busy_input_mode", accountKey)),
                        )
                    val modeGateway =
                        GatewayBusyInputModeClient { method, params ->
                            buildGatewayRpcCaller(api, activeProfile).call(method, params) {}
                        }
                    QueueExecutionController(
                        modeStore = store,
                        modeGateway = modeGateway,
                        queueTransport = queueTransport,
                        profile = activeProfile,
                    )
                }
            var liveServerQueue by remember(session.sessionId, activeProfile, serverQueue) { mutableStateOf(serverQueue) }
            LaunchedEffect(session.sessionId, activeProfile, uiAuth) {
                val remoteSid = session.sessionId?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
                val profileEpoch = sprint.captureProfileEpoch(activeProfile)
                val sessionEpoch = sprint.captureSessionEpoch(session.key)
                runCatching {
                    sprint.withAttachedAuthoritySession(
                        session = session,
                        profile = activeProfile,
                        allowSessionControl = false,
                        authGen = uiAuth,
                        epoch = profileEpoch,
                        sessionEpoch = sessionEpoch,
                    ) { handle ->
                        handle.attached.serverQueue()
                    }
                }.getOrNull()?.let { fetched -> liveServerQueue = fetched }
            }
            LaunchedEffect(queueController) { queueController.refreshBusyMode() }
            LaunchedEffect(queueController, liveServerQueue) { queueController.syncServerQueueState(liveServerQueue) }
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
                    serverHeld = liveServerQueue?.held == true || sprint.serverQueueHeld[session.key] == true,
                    hasLostUnknownRows = liveServerQueue?.hasLostUnknownRows == true,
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
                        serverQueue = liveServerQueue,
                        localEntries = localEntries,
                        onPauseLocal = onPauseLocalQueue,
                        onResumeQueue = {
                            val currentSq = liveServerQueue
                            val sid = session.sessionId
                            if (currentSq != null && currentSq.held && !sid.isNullOrBlank()) {
                                scope.launch {
                                    if (queueController.resumeQueue(sid, currentSq)) {
                                        onResumeQueue()
                                    }
                                }
                            } else {
                                onResumeQueue()
                            }
                        },
                        onRunSingleLocalNow = { entry -> onRunSingleLocalQueued(entry.id) },
                        onRemoveLocal = { entry -> onRemoveLocalQueued(entry.id) },
                        onSteerServerRow =
                            liveServerQueue?.let { sq ->
                                { row ->
                                    scope.launch {
                                        val change = QueueChange(sq.sessionId, sq.epoch, row, sq.running, edit = null)
                                        if (sq.accepts(change)) {
                                            runCatching { queueTransport.changeServerRow(change) }
                                        }
                                    }
                                }
                            },
                        onCancelServerRow =
                            liveServerQueue?.let { sq ->
                                { row -> scope.launch { queueController.cancelServerRow(sq, row.id) } }
                            },
                        onDiscardLostRow =
                            liveServerQueue?.let { sq ->
                                { row -> scope.launch { queueController.discardLostUnknownRow(sq, row.id) } }
                            },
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
                                onViewHistory = {
                                    onOpenRoute(
                                        ParityRoute.WorkspaceFiles(
                                            initialPath = artifact.path,
                                            initialHistoryArtifactSlug = artifact.slug,
                                        ),
                                    )
                                },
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
                                    val parsed = uris.mapNotNull { raw -> runCatching { Uri.parse(raw) }.getOrNull() }
                                    if (parsed.isNotEmpty()) {
                                        onAttachImageUris(parsed)
                                        Toast.makeText(context, "已导入 ${parsed.size} 张剪贴板图片到草稿", Toast.LENGTH_SHORT).show()
                                    }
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
                onOpenExportImport = {
                    onDismiss()
                    onOpenAgentManagement(overlay.profile)
                },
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
    onOpenAgentManagement: (profile: String?) -> Unit = {},
    onExportSession: () -> Unit = {},
    onReconnectServer: () -> Unit = {},
    onCheckUpdates: () -> Unit = {},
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
                target.action == CommandPaletteSystemAction.IMPORT_AGENT ||
                    target.action == CommandPaletteSystemAction.EXPORT_AGENT ->
                    onOpenAgentManagement(target.profileId ?: activeProfile)
                target.action == CommandPaletteSystemAction.EXPORT_SESSION -> onExportSession()
                target.action == CommandPaletteSystemAction.RECONNECT_SERVER -> onReconnectServer()
                target.action == CommandPaletteSystemAction.CHECK_UPDATES -> onCheckUpdates()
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
