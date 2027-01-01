package app.hermes.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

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
    isTurnRunning: (ArmedRetryTask) -> Boolean,
    executeRetry: suspend (ArmedRetryTask) -> Unit,
    onExecutedOnce: suspend (ArmedRetryTask) -> Unit = { controller.acknowledge(it) },
    taskId: String? = null,
    nowMs: Long = System.currentTimeMillis(),
): List<RetryExecutionOutcome> {
    val preflight = RetryAfterPreflightGuard { isTurnRunning(it) }
    val executor =
        RetryAfterExecutor {
            try {
                executeRetry(it)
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
    outcomes.filterIsInstance<RetryExecutionOutcome.ExecutedOnce>().forEach { onExecutedOnce(it.task) }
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
                "插件「${link.name}」${link.repo?.let { " · $it" }.orEmpty()}。请在插件中心核对来源后再安装。"
        is HermesDeepLink.SkillInstall ->
            "确认打开技能安装？" to
                "技能「${link.name}」。请核对来源后再安装。"
        is HermesDeepLink.BlueprintInstantiate ->
            "确认打开定时任务模板？" to
                "模板「${link.blueprintName}」。请核对设置后再创建任务。"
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
        CommandPaletteSettingRoute.APPEARANCE_AND_THEME,
        // Local layout selection is dispatched directly to the preset page before this fallback.
        CommandPaletteSettingRoute.INTERFACE_PRESET,
        -> ParityRoute.ThemeGallery
        CommandPaletteSettingRoute.VOICE_AND_SPEECH -> ParityRoute.LiveVoice
        CommandPaletteSettingRoute.PHONE_AND_CONNECTOR,
        CommandPaletteSettingRoute.NOTIFICATIONS_AND_RELAY,
        -> ParityRoute.MobileGrants
        CommandPaletteSettingRoute.SESSION_MAINTENANCE_AND_AUTO_ARCHIVE -> ParityRoute.AutoArchive
        // Local storage usage page is dispatched directly before this fallback.
        CommandPaletteSettingRoute.STORAGE_USAGE -> ParityRoute.SystemDiagnostics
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
        CommandPaletteSettingRoute.USAGE_GUIDE -> ParityRoute.OnboardingReplay
    }

internal fun mapCommandPaletteSystemAction(action: CommandPaletteSystemAction): ParityRoute? =
    when (action) {
        CommandPaletteSystemAction.EXPORT_MEMORY -> ParityRoute.StarMap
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

    data object BranchSwitcher : ParityChatOverlay

    data object SessionBatch : ParityChatOverlay

    data object QueueAndStop : ParityChatOverlay

    data class Interject(
        val target: TaskLocation,
        val route: Long,
    ) : ParityChatOverlay

    data object ArtifactDiscovery : ParityChatOverlay

    data object SmartPasteAndRichMedia : ParityChatOverlay

    data class AgentQuickPanel(
        val profile: String,
        val owner: TaskOwner? = null,
        val modelOwner: SessionModelOwner? = null,
    ) : ParityChatOverlay
}

/** Keep the actual library detail, including its Resources parent, for Back. */
internal fun MobileNavigation.showLinkedConversation() {
    val library = workspace as? HermesWorkspace.Library
    leaveDetailForChat()
    libraryReturn = library
}

internal fun NavigationOverlay.Page.targetsDraft(
    navigation: MobileNavigation,
    editor: TaskLocation?,
    session: SessionState,
    access: TaskAccess,
    boundProfile: String,
): Boolean {
    if (navigation.overlay !== this || editor == null || access.resolve(editor) !== session) return false
    if (profile != null && editor.owner.profile != boundProfile) return false
    val file = focus as? RouteFocus.File ?: return true
    return file.artifact.scope.ownedBy(editor.owner) &&
        file.artifact.sessionId == (editor.historySessionId ?: editor.sessionId)
}

@StringRes
private fun SessionState.preparedDraftIssue(
    current: SessionState,
    canEdit: (SessionState) -> Boolean,
): Int? =
    when {
        this !== current || stale -> R.string.parity_draft_chat_changed
        !canEdit(this) -> R.string.parity_guide_dest_read_only
        replacement.writing || workflow.writing || sideImageDispatch != null || queue.steering?.keptDraft == true ->
            R.string.parity_guide_dest_busy
        else -> null
    }

/** A split quote stays beside the visible chat. A full board may need to uncover it. */
internal fun MobileNavigation.appendKanbanQuote(
    origin: NavigationOverlay.Page?,
    target: SessionState,
    current: SessionState,
    text: String,
    original: Boolean,
    canEdit: (SessionState) -> Boolean,
    canLeave: () -> Boolean,
    revealChat: () -> Unit,
    notify: (Int) -> Unit,
): Boolean {
    if (text.isBlank() || overlay !== origin) return false
    val leave = workspace != null || page != HomePage.Chat
    if (origin == null && leave || origin != null && origin.route != ParityRoute.Kanban) return false

    fun reject(
        @StringRes reason: Int,
    ): Boolean {
        notify(reason)
        return false
    }
    if (!original) return reject(R.string.parity_draft_chat_changed)
    target.preparedDraftIssue(current, canEdit)?.let { return reject(it) }
    if (target.pendingDraftEdit) return reject(R.string.parity_guide_pending_edit)
    if (leave && !canLeave()) return reject(R.string.parity_setup_schedule_busy)
    if (!target.appendToDraft(text, reportQueueIssue = false)) return reject(R.string.parity_draft_save_failed)
    if (leave && overlay === origin) revealChat()
    return true
}

/** The route has already checked its captured owner and session. Persist the append
 * before revealing the composer. Input history and other overlays own their own return path. */
internal fun MobileNavigation.appendPreparedDraft(
    target: SessionState,
    current: SessionState,
    text: String,
    canEdit: (SessionState) -> Boolean,
    revealChat: () -> Unit,
): Boolean {
    if (target.preparedDraftIssue(current, canEdit) != null) return false
    val file = (overlay as? NavigationOverlay.Page)?.route is ParityRoute.WorkspaceFiles
    if (!target.appendToDraft(text)) return false
    // The file controller dismisses its own overlay once. Only leave an underlying
    // workspace if it would cover the new draft, preserving an existing chat's Back path.
    if (file && (workspace != null || page != HomePage.Chat)) revealChat()
    return true
}

@Stable
internal class ParityRootState(
    val navigation: MobileNavigation,
    val serverRequestRouter: ServerRequestRouter,
    val webPreviewHost: WebPreviewHostController,
    val commandPaletteController: CommandPaletteController,
    val errorRecoveryController: ErrorRecoveryController,
    val onboardingStore: OnboardingStore,
    val mobileGrantStore: MobileGrantStore,
    val mobileCoordinator: MobileExecutionCoordinator,
    val richEmbedConsentStore: RichEmbedConsentStore,
    val richEmbedMetadataClient: RichEmbedMetadataClient,
    val transcriptPlaybackMemory: TranscriptPlaybackMemory,
    val artifactTracker: ArtifactDiscoveryTracker,
    val capabilityClient: CapabilityManagementClient,
    val memoryClient: MemoryEditorClient,
    val keepAwakeController: KeepAwakeController,
    val agentProgressProjector: AgentProgressProjector,
    val agentProgressPublisher: AgentProgressNotificationPublisher,
    val chatStatusBarConfigStore: ChatStatusBarConfigStore,
) {
    var ownerForBot: (String) -> TaskOwner? = { null }
    var defaultPage: (ParityRoute) -> NavigationOverlay.Page = { NavigationOverlay.Page(it) }

    var activeRoute: ParityRoute?
        get() = (navigation.overlay as? NavigationOverlay.Page)?.route
        set(value) {
            if (value != null || activeRoute != null) navigation.overlay = value?.let(defaultPage)
        }
    var directoryOpen: Boolean
        get() = navigation.overlay == NavigationOverlay.Directory || navigation.overlay == NavigationOverlay.Shortcuts
        set(value) {
            if (value || directoryOpen) navigation.overlay = if (value) NavigationOverlay.Directory else null
        }
    var activeChatOverlay: ParityChatOverlay?
        get() = (navigation.overlay as? NavigationOverlay.Conversation)?.action
        set(value) {
            if (value != null || activeChatOverlay != null) navigation.overlay = value?.let { NavigationOverlay.Conversation(it) }
        }
    var review by mutableStateOf<TemporaryTaskReview?>(null)
    var stopRequest by mutableStateOf<TaskStopRequest?>(null)
    val showFourTierStop get() = stopRequest != null

    fun chooseStop(
        origin: SessionState,
        location: TaskLocation?,
        item: CommandCenterItem? = null,
    ) {
        if (stopRequest == null) stopRequest = TaskStopRequest(navigation.captureOrigin(origin), location, item)
    }

    var activeChatStatusBarConfig by mutableStateOf(chatStatusBarConfigStore.load())
    var sessionModelCommands by mutableStateOf<SessionModelCommands?>(null)
    var chatCommands by mutableStateOf<SlashCommandCapabilities?>(null)
    var onCommandPaletteTarget: ((CommandPaletteTarget, CommandPaletteItem) -> Unit)? = null

    fun openRoute(
        route: ParityRoute,
        focus: RouteFocus? = null,
    ) {
        val base = defaultPage(route)
        navigation.overlay =
            if (focus != null) {
                NavigationOverlay.Page(base.route, base.owner, focus, base.profile, base.awaitingRoster)
            } else {
                base
            }
    }

    fun openForBot(
        route: ParityRoute,
        owner: TaskOwner,
        focus: RouteFocus? = null,
    ): Boolean {
        if (ownerForBot(owner.profile) != owner) return false
        navigation.overlay = NavigationOverlay.Page(route, owner, focus)
        return true
    }

    fun openDirectory() {
        directoryOpen = true
    }

    fun openKeyboardHelp() {
        navigation.overlay = NavigationOverlay.Shortcuts
    }

    fun openChatOverlay(overlay: ParityChatOverlay) {
        activeChatOverlay =
            if (overlay is ParityChatOverlay.AgentQuickPanel && overlay.owner == null) {
                overlay.copy(owner = ownerForBot(overlay.profile), modelOwner = sessionModelCommands?.owner)
            } else {
                overlay
            }
    }

    fun closeAll() {
        navigation.closeOverlays()
        stopRequest = null
        review = null
        commandPaletteController.close()
    }
}

@Composable
internal fun rememberParityRootState(
    context: Context,
    api: Api,
    accountKey: String,
    navigation: MobileNavigation,
): ParityRootState {
    val appCtx = context.applicationContext
    return remember(api, api.services, accountKey, navigation) {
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
                context = appCtx,
                onDispatchTarget = { target, item -> stateRef.onCommandPaletteTarget?.invoke(target, item) },
            )
        val retryStore = SharedPreferencesRetryAfterTaskStore(appCtx.accountPreferences("retry_after_tasks", accountKey))
        val errorRecoveryController =
            ErrorRecoveryController(
                RetryAfterScheduler(
                    store = retryStore,
                    backend = WorkManagerRetryAfterBackend(appCtx),
                    policy =
                        RetryLifecyclePolicy(
                            restartPolicy = RetryRestartPolicy.INVALIDATE_ON_RESTART,
                            maxOverdueWindowMs = 30_000L,
                        ),
                ),
            )
        val onboardingStore = OnboardingStore(appCtx.accountPreferences("onboarding_v1", accountKey), scopeKey = accountKey)
        val mobileGrantStore = MobileGrantStore.forContext(appCtx)
        val mobileCoordinator = MobileExecutionCoordinator(mobileGrantStore)
        val consentStore = RichEmbedConsentStore()
        val metadataClient =
            RichEmbedMetadataClient(
                consentStore,
                services = api.services,
                resources = { appCtx.currentHermesResources() },
            )
        val playbackMemory = TranscriptPlaybackMemory()
        val artifactTracker = ArtifactDiscoveryTracker(appCtx, accountKey)
        val capabilityClient =
            CapabilityManagementClient(
                origin = api.origin,
                client = api.authenticatedHttpClient,
                identity = { api.identity },
                rpcCaller =
                    guardedCapabilityRpcCaller { prof, method, params, beforeSend ->
                        validateCapabilityProfile(prof)
                        beforeSend()
                        api.nativeGateway.callParityTool(
                            profile = prof,
                            method = method,
                            params = params,
                            beforeSend = beforeSend,
                        )
                    },
                access =
                    parityCapabilityAccess(
                        api = api,
                        ownerForBot = { prof -> stateRef.ownerForBot(prof) },
                        activePage = { navigation.overlay as? NavigationOverlay.Page },
                    ),
            )
        val memoryClient =
            MemoryEditorClient(
                origin = api.origin,
                client = api.authenticatedHttpClient,
                identity = { api.identity },
            )
        val keepAwakeController = KeepAwakeController(AndroidPhoneKeepAwakeBackend(appCtx))
        val agentProgressProjector = AgentProgressProjector()
        val agentProgressPublisher = AgentProgressNotificationPublisher(appCtx)
        val chatStatusBarConfigStore =
            ChatStatusBarConfigStore(
                prefs = appCtx.accountPreferences("chat_status_bar", accountKey),
                scopeKey = accountKey,
            )
        ParityRootState(
            navigation = navigation,
            serverRequestRouter = serverRequestRouter,
            webPreviewHost = webPreviewHost,
            commandPaletteController = paletteController,
            errorRecoveryController = errorRecoveryController,
            onboardingStore = onboardingStore,
            mobileGrantStore = mobileGrantStore,
            mobileCoordinator = mobileCoordinator,
            richEmbedConsentStore = consentStore,
            richEmbedMetadataClient = metadataClient,
            transcriptPlaybackMemory = playbackMemory,
            artifactTracker = artifactTracker,
            capabilityClient = capabilityClient,
            memoryClient = memoryClient,
            keepAwakeController = keepAwakeController,
            agentProgressProjector = agentProgressProjector,
            agentProgressPublisher = agentProgressPublisher,
            chatStatusBarConfigStore = chatStatusBarConfigStore,
        ).also { stateRef = it }
    }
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
    onSessionModel: () -> Unit,
    onOpenStorage: () -> Unit = {},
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
        ErrorRecoveryActionKind.SWITCH_MODEL -> onSessionModel()
        ErrorRecoveryActionKind.SWITCH_PROVIDER,
        ErrorRecoveryActionKind.OPEN_ENDPOINT_SETTINGS,
        -> onOpenRoute(ParityRoute.Providers)
        ErrorRecoveryActionKind.OPEN_PLAN_AND_QUOTA -> onOpenRoute(ParityRoute.AccountPlan)
        ErrorRecoveryActionKind.OPEN_LOGS -> onOpenRoute(ParityRoute.LogsViewer)
        ErrorRecoveryActionKind.RUN_DOCTOR,
        ErrorRecoveryActionKind.RESTART_LOCAL_RUNTIME,
        -> onOpenRoute(ParityRoute.SystemDiagnostics)
        ErrorRecoveryActionKind.FREE_STORAGE -> onOpenStorage()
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
    onRequestStop: () -> Unit,
    authorizedBots: List<Pair<String, String>>,
    onNewChat: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleSidebar: () -> Unit,
    onSelectBot: (String) -> Unit,
    onTranscriptTool: (TranscriptTool) -> Boolean,
    onAdjacent: (Int) -> Unit,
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
                    parity.directoryOpen ||
                    parity.activeChatOverlay != null
            if (parity.stopRequest != null) {
                parity.stopRequest = null
            } else if (parity.review != null) {
                parity.review = null
            } else if (anySurfaceOpen) {
                parity.closeAll()
            } else {
                onRequestStop()
            }
            true
        }
        ExternalShortcutAction.SearchInConversation -> onTranscriptTool(TranscriptTool.Search)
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
            parity.openKeyboardHelp()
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
        ExternalShortcutAction.PreviousConversation, ExternalShortcutAction.NextConversation -> {
            onAdjacent(if (action == ExternalShortcutAction.PreviousConversation) -1 else 1)
            true
        }
        // Only the focused editor can own a hardware send.
        ExternalShortcutAction.SendMessage -> false
    }

/**
 * Lightweight, progressive-disclosure chat inline surface hosting:
 * - `MobileLiveExecutionBanner` (only visible while a mobile capability is actively running)
 * Global cross-session status stays in global surfaces (Left Drawer & ongoing notification),
 * never floating over the active chat message list.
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
    onRequestStop: (CommandCenterItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val registrationRevision by MobileRegistration.revision.collectAsState()
    val subject =
        remember(api.origin, dashboardAccount, activeProfile, registrationRevision) {
            resolveActiveMobileGrantSubject(context, api, dashboardAccount, activeProfile)
        }
    if (subject == null) return
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        MobileLiveExecutionBanner(
            subject = subject,
            coordinator = parity.mobileCoordinator,
            onOpenPolicyManager = { parity.openRoute(ParityRoute.MobileGrants) },
        )
    }
}

internal fun MobileNavigation.openDirectoryTab(
    destination: HomeTab,
    accountKey: String,
    uiAuth: Int,
    onNavigate: (HomeTab) -> Unit,
): Boolean {
    if (owner != accountKey || generation != uiAuth || overlay != NavigationOverlay.Directory) return false
    // Only selectTab can dismiss the directory. A rejected change keeps the query and the current page.
    onNavigate(destination)
    return overlay == null && tab == destination
}

internal fun MobileNavigation.openDirectorySetting(
    localPage: String,
    accountKey: String,
    uiAuth: Int,
    onNavigate: (HomeTab) -> Unit,
) {
    if (LOCAL_SETTINGS_SEARCH_ENTRIES.none { it.localPage == localPage }) return
    if (openDirectoryTab(HomeTab.Management, accountKey, uiAuth, onNavigate) && workspace is HermesWorkspace.Settings) {
        managementPage.value = localPage
    }
}

@Composable
internal fun ParityRootOverlaysHost(
    parity: ParityRootState,
    agentActions: AgentQuickPanelNavigationActions,
    api: Api,
    accountKey: String,
    dashboardAccount: DashboardAccount?,
    activeAccountIdentity: String?,
    activeProfile: String,
    activeProfileLabel: String,
    authorizedBots: List<Pair<String, String>>,
    avatars: Map<String, Bitmap>,
    session: SessionState,
    inputHistory: ComposerHistory?,
    addKanbanQuote: (NavigationOverlay.Page?, SessionState, String, Boolean) -> Boolean,
    addPreparedText: (SessionState, String) -> Boolean,
    profiles: BotProfileStore,
    templates: TaskTemplateStore,
    templateRouting: TemplateRouting,
    attachments: ComposerAttachmentStore,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    localeManager: AppLocaleManager,
    themeLibrary: ThemeLibrary,
    themePreferences: HermesThemePreferences,
    directorySessions: List<DirectorySession>,
    batchAccess: SessionBatchAccess,
    commandCenterSnapshot: CommandCenterSnapshot,
    uiAuth: Int,
    online: Boolean,
    workgroupRooms: List<HostedGroupRoom> = emptyList(),
    projects: List<ProjectListing> = emptyList(),
    capabilitySnapshots: Map<String, ProfileCapabilitySnapshot> = emptyMap(),
    libraryArtifacts: List<SafeLibraryArtifact> = emptyList(),
    workspaces: WorkspaceReadStores,
    onRefreshPalette: (String, Boolean) -> Unit,
    onSearchHistory: (String) -> Boolean,
    onOpenManagementPage: (String, TaskOwner?) -> Unit,
    onOpenPaletteRecord: (PaletteProof, TaskOwner) -> String?,
    onPaletteDraft: (TaskOwner, Boolean) -> String?,
    onInsertQuickCommand: (TaskLocation, CommandPaletteTarget.RunQuickCommand) -> String?,
    currentModelLabel: String? = null,
    taskAccess: TaskAccess,
    taskTools: SubagentControlClient,
    onTaskAction: (CommandCenterAction) -> Unit,
    webDraft: WebDraftDelivery?,
    onUseExample: (ExampleDestination, String) -> Int?,
    onOpenSession: (profile: String, sessionId: String) -> Unit,
    onStopTurn: (TaskLocation) -> TaskReceipt,
    timelineReading: TimelineReading,
    onJumpToTimelineRow: (TimelineLocation?) -> Unit,
    onSearchInConversation: (String) -> Unit = {},
    onExecuteBranchFromMessage: (ChatMsg) -> Unit,
    onPaste: (SessionState) -> Boolean,
    queueScreen: @Composable (dismiss: () -> Unit) -> Unit,
    interjectionScreen: @Composable (ParityChatOverlay.Interject, () -> Unit) -> Unit,
    onRunScheduled: suspend (RecoveryTicket, ArmedRetryTask) -> Result<Unit>,
    onExportSession: () -> Unit = {},
    onReconnectServer: () -> Unit = {},
    onCheckUpdates: () -> Unit = {},
    onOpenScheduledTasks: (profile: String?) -> Unit,
    onOpenLibrary: (profile: String?) -> Unit,
    canChangeTab: () -> Boolean,
    onNavigate: (HomeTab) -> Unit,
    onSelectBot: (String) -> Unit,
    onContinueRoutineInChat: RoutineContinuation,
    onSwitchServer: () -> Unit,
    onSignOut: () -> Unit,
    onUnauthorized: (Int) -> Unit,
    localAgentRuns: List<LocalAgentRunProgress>,
    suppressCommandPaletteOverlay: Boolean = false,
) {
    val context = LocalContext.current
    val p = LocalPalette.current
    val scope = rememberCoroutineScope()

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
    fun pageOwner(profile: String): TaskOwner? =
        if (!taskAccess.active || sprint.isDirectoryDenied(profile)) null else taskOwner(api, uiAuth, profile, profiles, sprint)

    fun pendingRoster() = profiles.directory == null && !profiles.directoryDenied && !profiles.loginExpired && taskAccess.active

    SideEffect {
        parity.ownerForBot = ::pageOwner
        parity.defaultPage = { route -> route.boundPage(session.botProfile ?: activeProfile, pendingRoster(), ::pageOwner) }
        parity.onCommandPaletteTarget = dispatch@{ target, item ->
            val audience = item.scope.audience
            val currentProfile = item.scope.profileId ?: activeProfile
            val owner = audience?.owners?.get(currentProfile)
            if (audience == null ||
                !taskAccess.active ||
                audience.login != uiAuth ||
                audience.authentication != api.nativeGateway.authenticationGeneration ||
                item.scope.accountId != accountKey ||
                item.scope.normalizedServerOrigin != api.origin.toString().trimEnd('/') ||
                pageOwner(currentProfile) != owner ||
                audience.origin != null &&
                (taskAccess.resolve(audience.origin) !== session || session.historyEpoch != audience.originHistory)
            ) {
                parity.commandPaletteController.reject("内容或权限已变化。请重新搜索。")
                return@dispatch
            }
            dispatchParityCommandPaletteTarget(
                item = item,
                owner = owner,
                onRecord = onOpenPaletteRecord,
                onQuick = onInsertQuickCommand,
                onManagementPage = onOpenManagementPage,
                target = target,
                parity = parity,
                activeProfile = activeProfile,
                onSessionModel = { selection ->
                    val commands = parity.sessionModelCommands
                    val issue =
                        if (commands == null ||
                            item.scope.accountId != accountKey ||
                            item.scope.normalizedServerOrigin != api.origin.toString().trimEnd('/') ||
                            item.scope.profileId != activeProfile ||
                            item.scope.sessionId != session.sessionId
                        ) {
                            "先打开要切换模型的对话。"
                        } else {
                            commands.execute(item.scope, selection)
                        }
                    if (issue != null) parity.commandPaletteController.reject(issue)
                },
                onRunAction = { selection ->
                    val location = selection.location
                    if (taskAccess.actionable(location) !== session ||
                        location == null ||
                        selection.sessionId != location.sessionId ||
                        selection.runId != location.startedAt?.toString()
                    ) {
                        parity.commandPaletteController.reject("原任务已变化。请重新选择。")
                    } else {
                        when (selection.action) {
                            CommandPaletteActiveRunAction.STOP_CURRENT_TURN -> {
                                val receipt = onStopTurn(location)
                                Toast.makeText(context, receipt.message, Toast.LENGTH_SHORT).show()
                            }
                            CommandPaletteActiveRunAction.STOP_ENTIRE_TASK -> parity.chooseStop(session, location)
                            CommandPaletteActiveRunAction.STEER_ACTIVE_RUN ->
                                parity.openChatOverlay(
                                    ParityChatOverlay.Interject(location, taskAccess.routeEpoch),
                                )
                            CommandPaletteActiveRunAction.OPEN_QUEUE -> parity.openChatOverlay(ParityChatOverlay.QueueAndStop)
                            CommandPaletteActiveRunAction.INSPECT_ERROR_RECOVERY -> {
                                val ticket = selection.recovery
                                val controller = parity.errorRecoveryController
                                val card = controller.visibleCard
                                if (ticket != null &&
                                    card != null &&
                                    card.first === ticket &&
                                    controller.recoveries.ticket(session, taskAccess) === ticket
                                ) {
                                    scope.launch {
                                        if (controller.visibleCard === card &&
                                            taskAccess.resolve(location, true) === session &&
                                            parity.navigation.page == HomePage.Chat &&
                                            parity.navigation.workspace == null
                                        ) {
                                            card.second.bringIntoView()
                                        }
                                    }
                                } else {
                                    parity.commandPaletteController.reject("原错误已变化。请重新查看。")
                                }
                            }
                            CommandPaletteActiveRunAction.INSPECT_SUBAGENTS,
                            CommandPaletteActiveRunAction.REVIEW_PENDING_APPROVAL,
                            CommandPaletteActiveRunAction.REVIEW_PENDING_CLARIFICATION,
                            -> {
                                val reviewed = selection.reviewed
                                val row =
                                    commandCenterSnapshot.items.singleOrNull {
                                        it.source == reviewed && it.source.prompt === reviewed?.prompt && !it.expired
                                    }
                                val parent = taskAccess.resolve(reviewed?.location, sameTurn = true)
                                when {
                                    row == null || parent == null || reviewed == null ->
                                        parity.commandPaletteController.reject("原任务已变化。请刷新后查看。")
                                    selection.action == CommandPaletteActiveRunAction.INSPECT_SUBAGENTS && row.activeSubagentCount > 0 ->
                                        onTaskAction(CommandCenterAction.JumpToSource(row))
                                    row.canApproveOrRespond && reviewed.pendingCard(parent) != null ->
                                        onTaskAction(CommandCenterAction.ApproveOrRespond(row))
                                    else -> Toast.makeText(context, "原请求已处理或已失效。", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                },
                onDraft = onPaletteDraft,
                onExportSession = onExportSession,
                onReconnectServer = onReconnectServer,
                onCheckUpdates = onCheckUpdates,
                onOpenScheduledTasks = onOpenScheduledTasks,
                onOpenLibrary = onOpenLibrary,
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

    // Keep-Awake & Agent Live Progress notifications bound strictly to all authorized active runs & account scope.
    val activeRunCount = commandCenterSnapshot.counts.activeRuns
    val activeServerOrigin = normalizeProgressOrigin(api.origin.toString())
    val allowedProgressProfiles =
        filterAuthorizedProgressProfiles(
            profiles = authorizedBots.map { it.first },
            isDirectoryDenied = { prof ->
                !canDisplayBotProfile(
                    prof,
                    profiles.directory,
                    profiles.directoryVerified,
                    profiles.directoryDenied,
                ) ||
                    sprint.isDirectoryDenied(prof)
            },
        )
    var trackedKeepAwakeKeys by remember(accountKey) { mutableStateOf(emptySet<String>()) }
    val progressLocale = LocalHermesLocale.current
    LaunchedEffect(
        localAgentRuns,
        activeRunCount,
        allowedProgressProfiles,
        accountKey,
        activeServerOrigin,
        progressLocale,
    ) {
        val desiredKeepAwakeKeys =
            buildSet {
                localAgentRuns.forEach { run ->
                    add("${run.profileKey}\u0000${run.sessionKey}\u0000${run.runKey.orEmpty()}")
                }
                if (isEmpty() && activeRunCount > 0) {
                    add(ACTIVE_RUN_AGGREGATE_KEEP_AWAKE_KEY)
                }
            }
        (trackedKeepAwakeKeys - desiredKeepAwakeKeys).forEach { runKey ->
            parity.keepAwakeController.onRunStopped(runKey)
        }
        (desiredKeepAwakeKeys - trackedKeepAwakeKeys).forEach { runKey ->
            parity.keepAwakeController.onRunStarted(runKey)
        }
        if (desiredKeepAwakeKeys.isEmpty()) {
            parity.keepAwakeController.onRunStopped(null)
        }
        trackedKeepAwakeKeys = desiredKeepAwakeKeys
        val spec =
            parity.agentProgressProjector.project(
                localRuns = localAgentRuns,
                allowedProfiles = allowedProgressProfiles,
                activeServerOrigin = activeServerOrigin,
                activeAccountId = accountKey,
                reportedTotalActiveRunCount = activeRunCount,
                locale = progressLocale,
            )
        val jumpIntent =
            spec?.let {
                AgentProgressJumpIntent.createPendingIntent(context, it.jumpTarget)
            }
        parity.agentProgressPublisher.publish(
            spec = spec,
            jumpIntent = jumpIntent,
            stopIntent = null,
        )
    }

    DisposableEffect(accountKey) {
        onDispose {
            trackedKeepAwakeKeys = emptySet()
            parity.serverRequestRouter.clearForAccountBoundary()
            parity.keepAwakeController.onRunStopped(null)
            parity.agentProgressPublisher.dismiss()
            NotificationQuickReplySupport.clearOnAccountChange(context)
        }
    }

    // Never send a search term for indexing. An explicit refresh updates the current Bot.
    val searching = parity.commandPaletteController.visible
    val roster =
        profiles.directory
            ?.profiles
            .orEmpty()
            .mapNotNull(::pageOwner)
            .associateBy { it.profile }
    val activeOwner = roster[activeProfile]
    val histories = if (searching) taskAccess.paletteHistories() else emptyList()
    val currentCommandIssue =
        when {
            parity.chatCommands == null -> "先打开可编辑的私聊。"
            session.input.isNotEmpty() || session.draftAttachments.isNotEmpty() -> "先处理当前草稿，再填入命令。"
            else -> null
        }
    var refresh by remember(activeOwner) { mutableStateOf(0) }
    var refreshing by remember(activeOwner) { mutableStateOf(false) }
    var issue by remember(activeOwner) { mutableStateOf<String?>(null) }
    var livePlugins by remember(activeOwner) { mutableStateOf<List<HubAgentPlugin>>(emptyList()) }
    var liveToolsets by remember(activeOwner) { mutableStateOf<List<ToolsetItem>>(emptyList()) }
    val savedJobs =
        if (searching) {
            roster.keys.flatMap { profile ->
                key(profile) {
                    val cache = workspaces.forProfile(profile)
                    val revision by cache.accessRevision.collectAsState()
                    remember(cache, revision, refresh, refreshing) {
                        cache
                            .cachedJobs()
                            .orEmpty()
                            .filter {
                                (it.profile == null || it.profile == profile) && !cache.cannotReadJob(it.id)
                            }.map { profile to it }
                    }
                }
            }
        } else {
            emptyList()
        }
    LaunchedEffect(activeOwner, refresh) {
        if (activeOwner == null || refresh == 0 || !online) return@LaunchedEffect
        refreshing = true
        issue = null
        var failed = false

        suspend fun read(action: suspend () -> Unit) {
            if (pageOwner(activeProfile) != activeOwner || !profiles.directoryVerified) return
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (problem: Exception) {
                failed = true
                if ((problem as? ApiException)?.httpCode == 401 && pageOwner(activeProfile) == activeOwner) {
                    onUnauthorized(uiAuth)
                }
            }
        }
        try {
            read { api.scheduledTasks(activeProfile).jobs(workspaces.forProfile(activeProfile), true) }
            read {
                val data = parity.capabilityClient.getPluginsHub(activeProfile).plugins
                if (pageOwner(activeProfile) == activeOwner) livePlugins = data
            }
            read {
                val data = parity.capabilityClient.listToolsets(activeProfile)
                if (pageOwner(activeProfile) == activeOwner) liveToolsets = data
            }
            if (failed) issue = "部分目录未更新。可再次刷新。"
        } finally {
            refreshing = false
        }
    }

    // Keep command confirmations attached to the exact reviewed execution, even on a reused session ID.
    val runLocation = taskAccess.locate(session)
    val runItem =
        commandCenterSnapshot.items.singleOrNull {
            runLocation != null && it.source.location == runLocation && it.source.runId != null
        }
    val pendingCards =
        commandCenterSnapshot.items.filter { item ->
            !item.expired &&
                item.canApproveOrRespond &&
                item.source.pendingCard(taskAccess.resolve(item.source.location, sameTurn = true)) != null
        }
    val approvals = pendingCards.filter { it.category == CommandCenterCategory.APPROVAL }
    val questions = pendingCards.filter { it.category == CommandCenterCategory.CLARIFICATION }

    fun firstSource(items: List<CommandCenterItem>) =
        (items.firstOrNull { it.source.location == runLocation } ?: items.firstOrNull())?.source
    val errorTicket =
        parity.errorRecoveryController.visibleCard?.first?.takeIf {
            parity.navigation.page == HomePage.Chat &&
                parity.navigation.workspace == null &&
                parity.errorRecoveryController.recoveries.ticket(session, taskAccess) === it
        }
    val currentTurnRunning = session.live != null && session.live?.finished == false
    val canStopRun = session.live?.let(session::canRequestStop) == true
    val supportsHold = sprint.serverQueueSupportsHold[session.key] == true
    val steerIssue =
        if (currentTurnRunning && parity.commandPaletteController.visible) {
            taskAccess.interjectionIssue(runLocation, session, taskAccess.routeEpoch)
        } else {
            null
        }
    val modelOwner = parity.sessionModelCommands?.owner
    val catalogForProfile =
        sprint.modelCatalogFor(activeProfile)?.takeIf {
            authorizedBots.any { (id, _) -> id == activeProfile }
        }
    val choices = sprint.sessionParameters[session.key]
    val draft = session.queue.firstTurn?.takeIf { session.sessionId == null && it.profile == activeProfile }
    val chosenProvider =
        if (session.sessionId == null) draft?.provider ?: catalogForProfile?.currentProvider else choices?.provider
    val chosenModel =
        if (session.sessionId == null) draft?.model ?: catalogForProfile?.currentModel else choices?.model
    val modelIssue =
        when {
            modelOwner == null -> "先打开可切换模型的对话。"
            choices?.modelIssue != null -> choices.modelIssue.reason
            else -> sprint.modelCatalogIssues[activeProfile]?.reason
        }
    val modelFavorites = sprint.modelLibrary(activeProfile, uiAuth)?.favorites.orEmpty()
    val modelEntries =
        remember(catalogForProfile, chosenProvider, chosenModel, modelFavorites) {
            catalogForProfile?.paletteModels(chosenProvider.orEmpty(), chosenModel.orEmpty(), modelFavorites).orEmpty()
        }
    val paletteLocale = LocalHermesLocale.current
    LaunchedEffect(
        accountKey,
        paletteLocale,
        activeProfile,
        session.sessionId,
        modelOwner,
        modelIssue,
        modelEntries,
        runLocation,
        canStopRun,
        supportsHold,
        steerIssue,
        session.displayTitle,
        session.queue.entries.size,
        commandCenterSnapshot.counts,
        histories,
        searching,
        roster,
        uiAuth,
        session.historyEpoch,
        currentCommandIssue,
        parity.chatCommands,
        directorySessions,
        authorizedBots,
        workgroupRooms,
        projects,
        capabilitySnapshots.toMap(),
        libraryArtifacts,
        parity.artifactTracker.revision,
        savedJobs,
        livePlugins,
        liveToolsets,
        sprint.modelCatalogFor(activeProfile),
        currentModelLabel,
        runItem,
        approvals,
        questions,
        errorTicket,
        online,
    ) {
        val originStr = api.origin.toString().trimEnd('/')
        val scopeMeta =
            CommandPaletteScope(
                serverOrigin = originStr,
                accountId = accountKey,
                profileId = activeProfile,
                sessionId = session.sessionId,
                modelOwner = modelOwner,
                audience = PaletteAudience(uiAuth, api.nativeGateway.authenticationGeneration, roster, runLocation, session.historyEpoch),
            )
        if (!searching) {
            parity.commandPaletteController.updateSnapshot(CommandPaletteDataSourceSnapshot(scope = scopeMeta, locale = paletteLocale))
            return@LaunchedEffect
        }
        val profileLabels = roster.keys.associateWith { profiles.summaries[it]?.label?.ifBlank { null } ?: it }
        val allowedProfileSet = roster.keys
        val agents =
            profileLabels.map { (prof, label) ->
                val summary = profiles.summaries[prof]
                val catalog = sprint.modelCatalogFor(prof)
                CommandPaletteAgentEntry(
                    profileId = prof,
                    displayName = label,
                    description = summary?.title.orEmpty(),
                    currentModel = catalog?.currentModel?.takeIf(String::isNotBlank),
                    isCurrent = prof == activeProfile,
                )
            }
        val byLogical = histories.groupBy { it.location.owner.profile to it.location.sessionId }
        val byPhysical = histories.groupBy { it.location.owner.profile to it.location.historySessionId }
        val sessions =
            directorySessions
                .mapNotNull { entry ->
                    val profile = entry.sessionId.sessionProfile() ?: return@mapNotNull null
                    if (profile !in allowedProfileSet ||
                        entry.allKnownKeys().any {
                            sprint.isPhysicalSessionDenied(profile, it.rawSessionId())
                        }
                    ) {
                        return@mapNotNull null
                    }
                    val logical = byLogical[profile to entry.sessionId.rawSessionId()].orEmpty()
                    val physical = byPhysical[profile to entry.storedSessionId.rawSessionId()].orEmpty()
                    val history = logical.singleOrNull() ?: physical.singleOrNull()
                    if (logical.any { it !== history } || physical.any { it !== history }) return@mapNotNull null
                    val selection = taskAccess.captureDirectoryPermission(roster.getValue(profile), entry.allKnownKeys())
                    entry.paletteSession(profileLabels[profile], history, selection)
                }.toMutableList()
        val indexed = sessions.mapTo(mutableSetOf()) { it.profileId to it.sessionId }
        histories.forEach { history ->
            val profile = history.location.owner.profile
            val sid = history.location.sessionId ?: return@forEach
            if (indexed.add(profile to sid)) {
                sessions +=
                    CommandPaletteSessionEntry(
                        sid,
                        history.title,
                        profileId = profile,
                        profileLabel = profileLabels[profile],
                        proof = PaletteProof.Session(null, history),
                    )
            }
        }
        val messages =
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                histories.flatMap { it.messagesForSearch() }
            }
        val workgroups =
            workgroupRooms.map { room ->
                CommandPaletteWorkgroupEntry(
                    workgroupId = room.key,
                    name = room.name,
                    membersSummary = "${room.profile} · ${room.members.size} 位成员",
                    proof = PaletteProof.Group(room),
                    updatedAtMs = room.updatedAt,
                )
            }
        val projectEntries =
            projects.map { listing ->
                CommandPaletteProjectEntry(
                    projectId = listing.project.id,
                    proof = PaletteProof.Project(listing),
                    name = listing.project.name,
                    pathOrSummary = listing.project.directories.firstOrNull() ?: listing.project.description,
                    sharedBotCount =
                        listing.project.record
                            ?.agents
                            ?.size ?: 1,
                )
            }
        val trackedArtifacts =
            parity.artifactTracker.allTrackedArtifacts(allowed = { source ->
                val issuer = roster[source.profile]
                issuer != null && source.ownedBy(issuer) && taskAccess.retains(issuer, source.sessionId)
            })
        val artifactEntries =
            (
                libraryArtifacts.mapNotNull { item ->
                    val address = roster[item.profile] ?: return@mapNotNull null
                    val permit = taskAccess.captureDirectoryPermission(address, setOf(item.sessionId))
                    CommandPaletteArtifactEntry(
                        artifactId = item.id,
                        proof = PaletteProof.Artifact(item, permit),
                        title = item.title,
                        kindLabel = item.kind.name,
                        profileId = item.profile,
                        updatedAtMs = item.timestampMs,
                    )
                } +
                    trackedArtifacts.map { tracked ->
                        CommandPaletteArtifactEntry(
                            artifactId = phoneTextDigest(tracked.key),
                            proof =
                                PaletteProof.Tracked(
                                    tracked,
                                    permission =
                                        taskAccess.captureDirectoryPermission(
                                            roster.getValue(tracked.profile),
                                            setOf(tracked.sessionId),
                                        ),
                                ),
                            title = tracked.title,
                            kindLabel = if (tracked.path == null) tracked.kind.label else "${tracked.area.label} · ${tracked.kind.label}",
                            profileId = tracked.profile,
                            updatedAtMs = tracked.updatedAtMs,
                        )
                    }
            )
        val fileEntries =
            trackedArtifacts.mapNotNull { tracked ->
                val path = tracked.path?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                CommandPaletteFileEntry(
                    path = path,
                    displayName = tracked.title,
                    proof =
                        PaletteProof.Tracked(
                            tracked,
                            openFile = true,
                            permission = taskAccess.captureDirectoryPermission(roster.getValue(tracked.profile), setOf(tracked.sessionId)),
                        ),
                    locationSummary = "${tracked.profile} · ${tracked.area.label} · $path",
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
                            description = (listOf(ts.description) + ts.tools).filter(String::isNotBlank).joinToString(" · "),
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
        val catalog = catalogForProfile
        val providerEntries =
            catalog
                ?.uniqueRoutes()
                .orEmpty()
                .map { prov ->
                    CommandPaletteProviderEntry(
                        slug = prov.slug,
                        name = prov.name,
                        authenticated = prov.authenticated,
                        modelCount = prov.models.size,
                    )
                }.withLocalProviderCatalog()
        val scheduledEntries =
            savedJobs.map { (profile, task) ->
                CommandPaletteScheduledTaskEntry(
                    taskId = task.id,
                    name = task.name,
                    scheduleSummary = task.schedule.display.ifBlank { task.schedule.value.ifBlank { task.next } },
                    ownerProfileId = profile,
                    proof = PaletteProof.Schedule(task),
                    paused = !task.enabled || task.state.equals("paused", ignoreCase = true),
                )
            }
        val activeRun =
            CommandPaletteActiveRunSnapshot(
                isRunning = currentTurnRunning,
                location = runLocation,
                runId = session.live?.startedAt?.toString(),
                sessionId = session.sessionId,
                queuedCount = session.queue.entries.size,
                activeSubagentCount = runItem?.activeSubagentCount ?: 0,
                childRun = runItem?.source,
                pendingApprovalCount = approvals.size,
                approval = firstSource(approvals),
                pendingClarificationCount = questions.size,
                clarification = firstSource(questions),
                hasActiveError = errorTicket != null,
                recovery = errorTicket,
                statusSummary =
                    if (currentTurnRunning) {
                        listOf(originStr, activeProfile, session.displayTitle).joinToString(" · ")
                    } else {
                        ""
                    },
                stopUnavailable = if (canStopRun) null else "请先核对原任务和停止状态。",
                stopImpact =
                    if (supportsHold) {
                        "服务器也会暂停后续消息及关联目标。"
                    } else {
                        "服务器上的后续消息可能继续执行。"
                    },
                steerUnavailable = steerIssue,
            )
        parity.commandPaletteController.updateSnapshot(
            CommandPaletteDataSourceSnapshot(
                scope = scopeMeta,
                locale = paletteLocale,
                connected = online,
                currentModelLabel = chosenModel?.takeIf { it.isNotBlank() },
                modelIssue = modelIssue,
                modelScopeLabel =
                    if (session.sessionId == null) "$activeProfile 的新对话" else "$activeProfile · ${session.displayTitle}",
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
                slashCapabilities = parity.chatCommands ?: SlashCommandCapabilities(),
                commandIssue = currentCommandIssue,
            ),
        )
    }

    // 1. Server-initiated WebSocket reverse-request dialogs (sudo, secret, vault.*, setup_beat, etc.)
    ServerRequestDialogHost(
        router = parity.serverRequestRouter,
        activeAccountIdentity = activeAccountIdentity,
        authorizedProfiles = authorizedBots.mapTo(mutableSetOf()) { it.first },
    )

    // 2. Top-anchored expanding search overlay (Ctrl/Cmd+K or header trigger outside Chat inline host)
    val paletteTimelineEntries = timelineReading.index?.entries.orEmpty()
    val paletteTimelineVisible = if (timelineReading.current()) session.displayHistory else emptyList()
    val paletteTimelineBookmarks = timelineReading.bookmarks
    val paletteTimelineNodes =
        remember(paletteTimelineVisible, paletteTimelineBookmarks, paletteTimelineEntries) {
            if (paletteTimelineVisible.isEmpty() && paletteTimelineEntries.isEmpty()) {
                emptyList()
            } else {
                mergeTimelineWithServerIndex(
                    deriveLoadedTimelineNodes(paletteTimelineVisible, paletteTimelineBookmarks),
                    paletteTimelineEntries,
                    paletteTimelineBookmarks,
                )
            }
        }
    if (!suppressCommandPaletteOverlay) {
        CommandPaletteSheet(
            controller = parity.commandPaletteController,
            onSearchHistory = onSearchHistory,
            scopeLabel =
                when {
                    refreshing -> "正在刷新目录…"
                    issue != null -> issue
                    !online -> "仅查本机已载入的对话和功能。连接后可刷新。"
                    else -> "查本机已载入的对话和功能。计划和扩展按 $activeProfileLabel 刷新。"
                },
            onRefresh =
                if (!online || activeOwner == null || refreshing) {
                    null
                } else {
                    {
                        if (searching && !refreshing && pageOwner(activeProfile) == activeOwner && profiles.directoryVerified) {
                            refreshing = true
                            onRefreshPalette(activeProfile, true)
                            refresh++
                        }
                    }
                },
            timelineNodes = paletteTimelineNodes,
            questionsOnlyReadingMode = timelineReading.navigator.questionsOnlyReadingMode,
            onToggleQuestionsOnly = { enabled ->
                if (timelineReading.current()) timelineReading.navigator.questionsOnlyReadingMode = enabled
            },
            onJumpToTimelineNode = { node ->
                parity.commandPaletteController.close()
                onJumpToTimelineRow(timelineReading.locate(node))
            },
            onToggleTimelineBookmark = timelineReading::toggle,
        )
    }

    // 3. Multi-tab Web Preview & Live Element Comment Workspace Dialog
    val previewSource = session.previewSession(activeProfile)
    val previewProvenance =
        remember(api.origin, accountKey, activeProfile, activeProfileLabel, previewSource) {
            WebPreviewProvenance(
                serverId = api.origin.toString().trimEnd('/'),
                accountKey = accountKey,
                botProfile = activeProfile,
                sessionId = previewSource,
                sourceLabel = activeProfileLabel,
            )
        }
    androidx.compose.runtime.CompositionLocalProvider(LocalWebDraft provides webDraft) {
        WebPreviewWorkspaceDialog(
            controller = parity.webPreviewHost,
            p = p,
            provenance = previewProvenance,
        )
    }

    // The job follows its original target. Its recovery UI lives inside that chat transcript.
    ScheduledRecoveryHost(parity.errorRecoveryController, taskAccess, session, onRunScheduled)

    parity.stopRequest?.let { request ->
        TargetStopSheet(
            request,
            taskAccess,
            sprint,
            taskTools,
            onStopTurn,
            onDismiss = { if (parity.stopRequest === request) parity.stopRequest = null },
        )
    }

    // 8. Chat Tool Overlays (Timeline, Input History, Inline Edit, Branch, Batch, Queue, Artifacts, Media, Agent Panel)
    parity.activeChatOverlay?.let { overlay ->
        ParityChatOverlayHost(
            overlay = overlay,
            taskAccess = taskAccess,
            libraryIndex = wave2.libraryIndex,
            parity = parity,
            api = api,
            accountKey = accountKey,
            activeProfile = activeProfile,
            agentActions = agentActions,
            session = session,
            inputHistory = inputHistory,
            addPreparedText = addPreparedText,
            sprint = sprint,
            directorySessions = directorySessions,
            batchAccess = batchAccess,
            uiAuth = uiAuth,
            timelineReading = timelineReading,
            onJumpToTimelineRow = onJumpToTimelineRow,
            onSearchInConversation = onSearchInConversation,
            onExecuteBranchFromMessage = onExecuteBranchFromMessage,
            onPaste = onPaste,
            queueScreen = queueScreen,
            interjectionScreen = interjectionScreen,
            onOpenSession = onOpenSession,
            onDismiss = { if (parity.activeChatOverlay === overlay) parity.activeChatOverlay = null },
        )
    }

    // Help is an ordinary destination. It never opens itself on login or upgrade.
    if (parity.directoryOpen) {
        WorkspaceDialog(onClose = { parity.directoryOpen = false }) {
            WorkspaceIndex(
                keyboardHelp = parity.navigation.overlay == NavigationOverlay.Shortcuts,
                canChangeTab = canChangeTab(),
                onNavigate = { parity.navigation.openDirectoryTab(it, accountKey, uiAuth, onNavigate) },
                onOpenRoute = { parity.openRoute(it) },
                onOpenCommandPalette = {
                    parity.directoryOpen = false
                    parity.commandPaletteController.open()
                },
                onBack = { parity.directoryOpen = false },
                onOpenLocal = { localPage ->
                    parity.navigation.openDirectorySetting(localPage, accountKey, uiAuth, onNavigate)
                },
            )
        }
    }

    // 10. Full-Screen Parity Module Route Host
    val visiblePage = parity.navigation.overlay as? NavigationOverlay.Page
    val opening = parity.navigation.guideOpening
    val helpAnchor = parity.navigation.guideAnchor
    val guideDestination =
        rememberGuideDestination(
            helpAnchor,
            session,
            uiAuth,
            activeProfile,
            if (opening != null &&
                opening === visiblePage &&
                profiles.directoryVerified &&
                authorizedBots.any { it.first == activeProfile }
            ) {
                profiles.avatarGrant(activeProfile)
            } else {
                null
            },
        )
    val helpState =
        key(helpAnchor) {
            androidx.compose.runtime.saveable
                .rememberSaveableStateHolder()
        }
    visiblePage?.let { page ->
        val route = page.route
        val isCurrentPage = { parity.navigation.overlay === page }

        fun closePage() {
            if (!isCurrentPage()) return
            val returning = opening != null && route != ParityRoute.OnboardingReplay
            parity.navigation.navigateGuide(page) {
                parity.activeRoute = if (returning) ParityRoute.OnboardingReplay else null
            }
            parity.activeChatStatusBarConfig = parity.chatStatusBarConfigStore.load()
        }
        BoundRoutePage(
            page,
            activeProfile,
            ::pageOwner,
            pendingRoster(),
            onDismiss = ::closePage,
            visitKey = if (route == ParityRoute.OnboardingReplay && helpAnchor != null) helpAnchor else page,
        ) { boundProfile ->
            val routeEditor = remember(page) { taskAccess.locate(session) }

            fun addToOriginal(text: String): Boolean {
                val original = page.targetsDraft(parity.navigation, routeEditor, session, taskAccess, boundProfile)
                if (route == ParityRoute.Kanban) return addKanbanQuote(page, session, text, original)
                if (original && addPreparedText(session, text)) return true
                Toast.makeText(context, "未能保存草稿。请先打开原对话。", Toast.LENGTH_SHORT).show()
                return false
            }
            ParityRouteHost(
                route = route,
                routeFocus = page.focus,
                isCurrentPage = isCurrentPage,
                capabilitySnapshot = capabilitySnapshots[boundProfile] ?: ProfileCapabilitySnapshot(),
                reloadCapabilities = { onRefreshPalette(boundProfile, false) },
                api = api,
                accountKey = accountKey,
                dashboardAccount = dashboardAccount,
                activeProfile = boundProfile,
                activeProfileLabel = profiles.summaries[boundProfile]?.label?.ifBlank { null } ?: boundProfile,
                authorizedBots = authorizedBots,
                avatars = avatars,
                session = session,
                profiles = profiles,
                templates = templates,
                templateRouting = templateRouting,
                attachments = attachments,
                sprint = sprint,
                wave2 = wave2,
                capabilityClient = parity.capabilityClient,
                memoryClient = parity.memoryClient,
                localeManager = localeManager,
                themeLibrary = themeLibrary,
                themePreferences = themePreferences,
                onboardingStore = parity.onboardingStore,
                helpState = helpState,
                guideDestination = guideDestination,
                onUseExample = onUseExample,
                onManageBot = { profile ->
                    parity.navigation.showGuideSettings(page, taskAccess.owner(profile))
                },
                mobileGrantStore = parity.mobileGrantStore,
                mobileCoordinator = parity.mobileCoordinator,
                commandCenterSnapshot = commandCenterSnapshot,
                directorySessions = directorySessions,
                uiAuth = uiAuth,
                online = online,
                onDismiss = ::closePage,
                onSelectBot = onSelectBot,
                onNavigateRoute = { next, focus ->
                    val navigate: () -> Unit = {
                        if (page.owner != null) parity.openForBot(next, page.owner, focus) else parity.openRoute(next, focus)
                    }
                    if (route == ParityRoute.OnboardingReplay) {
                        parity.navigation.navigateGuide(page, navigate)
                    } else if (isCurrentPage()) {
                        navigate()
                    }
                },
                onInsertDraft = ::addToOriginal,
                onSendSlashCommand = ::addToOriginal,
                onOpenSession = onOpenSession,
                onReview = onTaskAction,
                taskAccess = taskAccess,
                onRequestStop = { item ->
                    val source = item.source
                    val location = source.location ?: source.sessionId?.let { taskAccess.locate(source.profile, it) }
                    parity.chooseStop(session, location, item)
                },
                onContinueRoutineInChat = onContinueRoutineInChat,
                onSwitchServer = onSwitchServer,
                onSignOut = onSignOut,
                onUnauthorized = onUnauthorized,
                onOpenStorageUsage = {
                    if (isCurrentPage()) {
                        closePage()
                        onOpenManagementPage(STORAGE_USAGE_PAGE, null)
                    }
                },
                artifactTracker = parity.artifactTracker,
            )
        }
    }
}

@Composable
private fun ParityChatOverlayHost(
    overlay: ParityChatOverlay,
    taskAccess: TaskAccess,
    libraryIndex: LibraryArtifactIndex,
    parity: ParityRootState,
    api: Api,
    accountKey: String,
    activeProfile: String,
    agentActions: AgentQuickPanelNavigationActions,
    session: SessionState,
    inputHistory: ComposerHistory?,
    addPreparedText: (SessionState, String) -> Boolean,
    sprint: SprintWorkspaceController,
    directorySessions: List<DirectorySession>,
    batchAccess: SessionBatchAccess,
    uiAuth: Int,
    timelineReading: TimelineReading,
    onJumpToTimelineRow: (TimelineLocation?) -> Unit,
    onSearchInConversation: (String) -> Unit,
    onExecuteBranchFromMessage: (ChatMsg) -> Unit,
    onPaste: (SessionState) -> Boolean,
    queueScreen: @Composable (dismiss: () -> Unit) -> Unit,
    interjectionScreen: @Composable (ParityChatOverlay.Interject, () -> Unit) -> Unit,
    onOpenSession: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val p = LocalPalette.current
    val scope = rememberCoroutineScope()

    when (overlay) {
        ParityChatOverlay.Timeline ->
            SessionQuestionTimeline(
                session,
                timelineReading,
                reveal = onJumpToTimelineRow,
                branch = onExecuteBranchFromMessage,
                search = onSearchInConversation,
                dismiss = onDismiss,
            )
        ParityChatOverlay.InputHistory -> {
            val original = remember { session }
            val slot = remember { session.composerSlot }
            val revision = remember { session.accessRevision }
            val sameTarget = session === original && session.composerSlot == slot && session.accessRevision == revision
            CrossDeviceInputHistorySheet(
                history = inputHistory?.takeIf { sameTarget && it.profile == session.botProfile },
                onSelectEntry = { entry ->
                    original.composerSlot == slot &&
                        original.accessRevision == revision &&
                        original.botProfile == inputHistory?.profile &&
                        addPreparedText(original, entry)
                },
                onDismiss = onDismiss,
            )
        }
        ParityChatOverlay.BranchSwitcher -> {
            val original = remember { timelineReading }
            val profile = session.botProfile
            val sid = session.historySessionId
            val sources = directorySessions + sprint.archivedEntries.values.flatten()
            val originalTargets =
                remember {
                    sources
                        .mapNotNull { row ->
                            val owner = profile?.let(batchAccess.owner) ?: return@mapNotNull null
                            val target = BatchTarget.from(row, owner) ?: return@mapNotNull null
                            val stillAllowed = batchAccess.capture(target, emptySet())
                            target.id to { stillAllowed() && batchAccess.retains(target, emptySet()) }
                        }.toMap()
                }

            fun current() = original === timelineReading && original.current()
            val group =
                if (profile != null && sid != null && current()) {
                    val metas =
                        sources.mapNotNull { row ->
                            row.branchMeta(profile)?.takeIf { originalTargets[it.sessionId]?.invoke() == true }
                        }
                    resolveSiblingBranches(sid, metas)?.takeIf { it.canSwitch }
                } else {
                    null
                }
            if (group != null) {
                SiblingBranchSwitcherSheet(
                    group = group,
                    onSelectBranch = { branch ->
                        if (current() && branch.profile == profile && originalTargets[branch.sessionId]?.invoke() == true) {
                            if (branch.sessionId != sid) onOpenSession(branch.profile, branch.sessionId)
                        } else {
                            session.queueNotice = "分支已变化。请重新选择。"
                        }
                    },
                    onDismiss = onDismiss,
                )
            } else {
                LaunchedEffect(Unit) {
                    Toast.makeText(context, "没有可切换的分支。请刷新对话列表。", Toast.LENGTH_SHORT).show()
                    onDismiss()
                }
            }
        }
        ParityChatOverlay.SessionBatch ->
            SessionBatchScreen(
                access = batchAccess,
                directory = directorySessions + sprint.archivedEntries.values.flatten(),
            ) { onDismiss() }
        ParityChatOverlay.QueueAndStop -> queueScreen(onDismiss)
        is ParityChatOverlay.Interject -> interjectionScreen(overlay, onDismiss)
        ParityChatOverlay.ArtifactDiscovery ->
            ConversationDiscoveries(api, parity, taskAccess, session, libraryIndex, onDismiss)
        ParityChatOverlay.SmartPasteAndRichMedia -> {
            val originalOwner = remember { taskAccess.locate(session) }
            val historyEpoch = remember { session.historyEpoch }

            fun ownsHistory() = session.historyEpoch == historyEpoch && taskAccess.resolve(originalOwner) === session
            val mediaProfile = originalOwner?.owner?.profile
            val access = remember { mediaProfile?.let { api.nativeGateway.phoneProfileAccess(it) } }
            var permitted by remember { mutableStateOf(access?.current == true) }
            DisposableEffect(access) {
                val detach =
                    access?.onRevoked {
                        parity.richEmbedMetadataClient.clearGrantCache(access)
                        scope.launch { permitted = false }
                    }
                onDispose { detach?.dispose() }
            }
            val granted = permitted && ownsHistory()
            val history = if (granted) session.displayHistory else emptyList()
            var page by remember { mutableStateOf(0) }
            val end = (history.size - page * 10).coerceIn(0, history.size)
            val start = (end - 10).coerceAtLeast(0)
            val recent = history.subList(start, end).map { it.plainText }
            val descriptors =
                remember(recent) {
                    recent
                        .flatMap { RichEmbedUrlClassifier.extractFromMarkdown(it, maxItems = 8) }
                        .distinctBy { mediaReference(it.canonicalUrl) }
                }
            val mediaItems =
                remember(recent) {
                    recent
                        .flatMap(::transcriptMedia)
                        .distinctBy { it.id }
                        .map { media -> media.copy(id = mediaReference("$mediaProfile/${session.key}/${media.id}")) }
                }
            WorkspaceDialog(onClose = onDismiss) {
                ProfileSettingsLayout("智能粘贴与富媒体预览", onDismiss) {
                    val original = remember { session }
                    val slot = remember { session.composerSlot }
                    val revision = remember { session.accessRevision }
                    TextButton(
                        enabled = original === session && original.composerSlot == slot && original.accessRevision == revision,
                        onClick = {
                            if (original.composerSlot == slot && original.accessRevision == revision && onPaste(original)) onDismiss()
                        },
                    ) { Text("从剪贴板粘贴文字或图片") }
                    if (granted && history.isNotEmpty()) {
                        val range = if (end == 0) "消息已变化。请返回最新一组。" else "第 ${start + 1}–$end 条消息"
                        Text(range)
                        if (page > 0) TextButton(onClick = { page-- }) { Text("查看后 10 条") }
                        if (mediaItems.isEmpty() && descriptors.isEmpty()) Text("这组消息没有可预览的媒体。")
                    }
                    if (granted) {
                        val consent = parity.richEmbedConsentStore
                        ProfileSettingSwitch(
                            title = "外链预览",
                            checked = consent.modeFor(accountKey) != RichEmbedPrivacyMode.OFF,
                            onCheckedChange = { enabled ->
                                if (!ownsHistory() || access?.current != true) return@ProfileSettingSwitch
                                consent.setMode(accountKey, if (enabled) RichEmbedPrivacyMode.ASK else RichEmbedPrivacyMode.OFF)
                                if (!enabled) {
                                    consent.clearAllowed(accountKey)
                                    parity.richEmbedMetadataClient.clearAccountCache(accountKey)
                                }
                            },
                            supporting = "关闭后停止播放并清除本次登录的预览授权。",
                        )
                    }
                    if (granted && access != null && mediaProfile != null) {
                        mediaItems.forEach { media ->
                            key(api.services, session.key, media.id, parity.richEmbedConsentStore.revision(accountKey)) {
                                TranscriptMediaCard(
                                    p = p,
                                    item = media,
                                    accountKey = accountKey,
                                    playbackMemory = parity.transcriptPlaybackMemory,
                                    consentStore = parity.richEmbedConsentStore,
                                    metadataClient = parity.richEmbedMetadataClient,
                                    profile = mediaProfile,
                                    grant = access,
                                )
                            }
                        }
                    }
                    if (granted && access != null) {
                        descriptors.forEach { descriptor ->
                            key(api.services, session.key, access, mediaReference(descriptor.canonicalUrl)) {
                                RichUrlEmbedCard(
                                    p = p,
                                    descriptor = descriptor,
                                    accountKey = accountKey,
                                    grant = access,
                                    consentStore = parity.richEmbedConsentStore,
                                    metadataClient = parity.richEmbedMetadataClient,
                                    onOpenUrl = { url ->
                                        if (!ownsHistory() || !access.current) return@RichUrlEmbedCard
                                        runCatching {
                                            val uri = Uri.parse(url)
                                            if (uri.scheme.equals("https", ignoreCase = true)) {
                                                context.startActivity(
                                                    Intent(Intent.ACTION_VIEW, uri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) },
                                                )
                                            }
                                        }.onFailure {
                                            Toast.makeText(context, "无法打开链接。请检查浏览器。", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                )
                            }
                        }
                    }
                    if (granted && start > 0) TextButton(onClick = { page++ }) { Text("查看前 10 条") }
                }
            }
        }
        is ParityChatOverlay.AgentQuickPanel -> {
            val target = overlay.owner?.takeIf { it.profile == overlay.profile }
            val scope = overlay.modelOwner?.takeIf { session.botProfile == target?.profile }
            AgentQuickPanelSheet(
                owner = target,
                actions =
                    agentActions.copy(
                        onSessionModel =
                            if (scope == null) {
                                null
                            } else {
                                { actor ->
                                    val commands = parity.sessionModelCommands
                                    if (commands == null || session.botProfile != actor.profile || commands.owner !== scope) {
                                        "对话已变化。请重新打开。"
                                    } else {
                                        commands.execute(CommandPaletteScope(modelOwner = scope), null)
                                    }
                                }
                            },
                    ),
                onDismiss = onDismiss,
            )
        }
    }
}

internal fun dispatchParityCommandPaletteTarget(
    item: CommandPaletteItem,
    owner: TaskOwner?,
    onRecord: (PaletteProof, TaskOwner) -> String?,
    onQuick: (TaskLocation, CommandPaletteTarget.RunQuickCommand) -> String?,
    onManagementPage: (String, TaskOwner?) -> Unit,
    target: CommandPaletteTarget,
    parity: ParityRootState,
    onRunAction: (CommandPaletteTarget.RunActiveRunAction) -> Unit,
    onSessionModel: (CommandPaletteTarget.SelectModel?) -> Unit,
    activeProfile: String,
    onDraft: (TaskOwner, Boolean) -> String?,
    onExportSession: () -> Unit = {},
    onReconnectServer: () -> Unit = {},
    onCheckUpdates: () -> Unit = {},
    onOpenScheduledTasks: (profile: String?) -> Unit,
    onOpenLibrary: (profile: String?) -> Unit,
) {
    fun stale() = parity.commandPaletteController.reject("内容或权限已变化。请重新搜索。")

    fun open(
        route: ParityRoute,
        focus: RouteFocus? = null,
    ) {
        if (route == ParityRoute.OnboardingReplay) {
            // Same local guide as the directory. Bot-specific controls check their own grants.
            parity.openRoute(route)
        } else if (route == ParityRoute.ThemeGallery || route == ParityRoute.GatewayConnections) {
            parity.navigation.overlay = NavigationOverlay.Page(route, focus = focus)
        } else if (owner == null || !parity.openForBot(route, owner, focus)) {
            stale()
        }
    }
    when (target) {
        is CommandPaletteTarget.OpenSettingsSection -> onManagementPage(target.section.page, null)
        is CommandPaletteTarget.OpenSetting ->
            when (target.route) {
                CommandPaletteSettingRoute.CURRENT_MODEL -> onSessionModel(null)
                CommandPaletteSettingRoute.ABOUT_AND_UPDATES -> onManagementPage("about", null)
                CommandPaletteSettingRoute.INTERFACE_PRESET -> onManagementPage("preset", null)
                CommandPaletteSettingRoute.STORAGE_USAGE -> onManagementPage(STORAGE_USAGE_PAGE, null)
                CommandPaletteSettingRoute.VOICE_AND_SPEECH ->
                    if (owner != null) onManagementPage("voice", owner) else stale()
                CommandPaletteSettingRoute.NOTIFICATIONS_AND_RELAY ->
                    if (owner != null) onManagementPage("conversations", owner) else stale()
                CommandPaletteSettingRoute.CAPABILITIES_SKILLS -> open(ParityRoute.Plugins, RouteFocus.Skills)
                CommandPaletteSettingRoute.CAPABILITIES_MCP -> open(ParityRoute.Plugins, RouteFocus.Mcp)
                CommandPaletteSettingRoute.CAPABILITIES_PLUGINS -> open(ParityRoute.Plugins, RouteFocus.Plugins)
                CommandPaletteSettingRoute.DEFAULT_MODEL ->
                    if (owner != null) onManagementPage("bot", owner) else stale()
                CommandPaletteSettingRoute.AGENT_MANAGEMENT ->
                    if (owner != null) onManagementPage("bots", owner) else stale()
                else -> open(mapCommandPaletteSettingRoute(target.route), target.route.focus())
            }
        is CommandPaletteTarget.RunSystemAction -> {
            val mapped = mapCommandPaletteSystemAction(target.action)
            when {
                target.action == CommandPaletteSystemAction.OPEN_MODEL_PICKER -> onSessionModel(null)
                mapped != null -> open(mapped, target.action.focus())
                target.action == CommandPaletteSystemAction.NEW_CHAT ->
                    if (owner != null && owner.profile == activeProfile) {
                        onDraft(owner, false)?.let(parity.commandPaletteController::reject)
                    } else {
                        stale()
                    }
                target.action == CommandPaletteSystemAction.IMPORT_AGENT ||
                    target.action == CommandPaletteSystemAction.EXPORT_AGENT ->
                    open(ParityRoute.BotDistribution(importing = target.action == CommandPaletteSystemAction.IMPORT_AGENT))
                target.action == CommandPaletteSystemAction.EXPORT_SESSION -> onExportSession()
                target.action == CommandPaletteSystemAction.RECONNECT_SERVER -> onReconnectServer()
                target.action == CommandPaletteSystemAction.CHECK_UPDATES -> onCheckUpdates()
                target.action == CommandPaletteSystemAction.OPEN_ARTIFACTS_LIBRARY -> onOpenLibrary(target.profileId ?: activeProfile)
                target.action == CommandPaletteSystemAction.OPEN_SCHEDULED_TASKS -> onOpenScheduledTasks(target.profileId ?: activeProfile)
                else -> Unit
            }
        }
        is CommandPaletteTarget.OpenSession,
        is CommandPaletteTarget.JumpToMessage,
        is CommandPaletteTarget.OpenScheduledTask,
        is CommandPaletteTarget.OpenWorkgroup,
        is CommandPaletteTarget.OpenProject,
        is CommandPaletteTarget.OpenFile,
        is CommandPaletteTarget.OpenArtifact,
        -> {
            val proof = item.proof
            if (proof == null || owner == null) stale() else onRecord(proof, owner)?.let(parity.commandPaletteController::reject)
        }
        is CommandPaletteTarget.SelectAgent ->
            if (owner != null && owner.profile == target.profileId) {
                onDraft(owner, true)?.let(parity.commandPaletteController::reject)
            } else {
                stale()
            }
        is CommandPaletteTarget.OpenSkill -> open(ParityRoute.Plugins, RouteFocus.Skill(target.skillId))
        is CommandPaletteTarget.OpenTool -> open(ParityRoute.Plugins, RouteFocus.Tool(target.toolName, target.toolsetOrServer))
        is CommandPaletteTarget.OpenPlugin -> open(ParityRoute.Plugins, RouteFocus.Plugin(target.pluginId))
        is CommandPaletteTarget.OpenProvider -> open(ParityRoute.Providers, RouteFocus.Provider(target.providerSlug))
        is CommandPaletteTarget.SelectModel -> onSessionModel(target)
        is CommandPaletteTarget.RunQuickCommand -> {
            val origin = item.scope.audience?.origin
            if (origin == null) stale() else onQuick(origin, target)?.let(parity.commandPaletteController::reject)
        }
        is CommandPaletteTarget.RunActiveRunAction -> onRunAction(target)
    }
}
