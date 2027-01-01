package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

internal fun buildChatSlashCapabilities(
    isInGroupRoom: Boolean,
    showVerifiedHistory: Boolean,
    isPrivateAuthority: Boolean,
    authoritativeHistoryCurrent: Boolean,
    session: SessionState,
    params: SessionParameterState?,
    activeParamState: SessionParameterState?,
    privateIssue: ControlIssue?,
    contextAvailable: Boolean,
    handoffProfile: String?,
    runtimeCapabilities: Collection<String>,
    interjectionIssue: String?,
): SlashCommandCapabilities? {
    if (isInGroupRoom || !showVerifiedHistory) return null
    return buildSlashCommandCapabilities(
        isPrivateSession = true,
        isReadOnly = session.directoryViewOnly,
        isSessionAuthority = isPrivateAuthority,
        hasSessionId = session.sessionId != null,
        isStreaming = session.live?.finished == false,
        params = params,
        routeIssue = privateIssue,
        contextAvailable = contextAvailable,
        contextIssue = activeParamState?.contextIssue,
        hasRewindableUserMessage =
            authoritativeHistoryCurrent &&
                findLastRewindableUserMessage(session.messages) != null,
        canBackground = true,
        canMoa = true,
        supportedWorkflowCommands = WAVE2_SAFE_WORKFLOW_DISPATCH_NAMES,
        canLoadHandoff = handoffProfile != null,
    ).copy(
        canRetryInFlight =
            session.live?.finished == false &&
                session.live?.native?.recoveryAction != null,
        canDiscardWaiting =
            session.queue.clearableCount > 0 &&
                session.queue.steering == null,
        canReviewAttachments = SLASH_MEDIA_CAPABILITY in runtimeCapabilities,
        canSteerRunning = interjectionIssue == null,
        steerIssue = interjectionIssue,
    )
}

internal class RootChatSlashAndReplyHandle(
    val reviewedTask: TaskLocation?,
    val commandRoute: Long,
    val pendingRewrite: PendingRewindRecovery?,
    val stillPendingRewrite: () -> Boolean,
    val chatSlashCaps: SlashCommandCapabilities?,
    val retainsReplyTarget: () -> Boolean,
    val replyVisible: () -> Boolean,
    val mayReply: () -> Boolean,
    val chooseCommandStop: (String) -> Unit,
)

@Composable
internal fun rememberRootChatSlashAndReplyHost(
    session: SessionState,
    state: ChatState,
    uiAuth: Int,
    isInGroupRoom: Boolean,
    showVerifiedHistory: Boolean,
    isPrivateAuthority: Boolean,
    authoritativeHistoryCurrent: Boolean,
    sessionChoices: SessionChoiceControls?,
    activeParamState: SessionParameterState?,
    privateIssue: ControlIssue?,
    openContextUsage: (() -> Unit)?,
    handoffProfile: String?,
    runtimeCapabilities: Collection<String>,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    parity: ParityRootState,
    navigation: MobileNavigation,
    mayReadNow: () -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    canChat: (String?) -> Boolean,
): RootChatSlashAndReplyHandle {
    val reviewedTask = taskAccess.locate(session)
    val commandRoute = taskAccess.routeEpoch
    val pendingRewrite = if (isPrivateAuthority) sprint.pendingRecoveryFor(session) else null

    fun stillPendingRewrite(): Boolean {
        val current =
            pendingRewrite != null &&
                state.current === session &&
                state.logged &&
                state.authGeneration == uiAuth &&
                canEditTarget(session) &&
                taskAccess.routeEpoch == commandRoute &&
                canChat(session.botProfile) &&
                sprint.pendingRecoveryFor(session) == pendingRewrite
        if (!current && state.current === session && canEditTarget(session)) {
            session.queueNotice = "恢复记录或连接已变化。请重新核对。"
        }
        return current
    }

    val interjectionIssue =
        if (session.live?.finished == false) {
            taskAccess.interjectionIssue(reviewedTask, session, commandRoute)
        } else {
            "请在任务执行时插话。"
        }
    val chatSlashCaps =
        buildChatSlashCapabilities(
            isInGroupRoom = isInGroupRoom,
            showVerifiedHistory = showVerifiedHistory,
            isPrivateAuthority = isPrivateAuthority,
            authoritativeHistoryCurrent = authoritativeHistoryCurrent,
            session = session,
            params = sessionChoices?.state ?: activeParamState,
            activeParamState = activeParamState,
            privateIssue = privateIssue,
            contextAvailable = openContextUsage != null,
            handoffProfile = handoffProfile,
            runtimeCapabilities = runtimeCapabilities,
            interjectionIssue = interjectionIssue,
        )
    DisposableEffect(parity, session, chatSlashCaps) {
        parity.chatCommands = chatSlashCaps
        onDispose { if (parity.chatCommands === chatSlashCaps) parity.chatCommands = null }
    }
    val retainsReplyTarget = {
        taskAccess.actionable(reviewedTask) === session && state.authGeneration == uiAuth
    }
    val replyVisible =
        rememberPromptPresentation(session) {
            state.current === session && navigation.page == HomePage.Chat && mayReadNow()
        }
    val mayReply = { retainsReplyTarget() && replyVisible() }
    val chooseCommandStop: (String) -> Unit = { stopCommandInput ->
        if (mayReply() &&
            session.input == stopCommandInput &&
            session.live?.let(session::canRequestStop) == true
        ) {
            if (extractSlashOverlayQuery(stopCommandInput.trim()) != null) session.input = ""
            parity.chooseStop(session, reviewedTask)
        } else if (state.current === session && taskAccess.resolve(reviewedTask) === session) {
            session.queueNotice = "任务或输入已变化。请重新选择。"
        }
    }
    return RootChatSlashAndReplyHandle(
        reviewedTask = reviewedTask,
        commandRoute = commandRoute,
        pendingRewrite = pendingRewrite,
        stillPendingRewrite = ::stillPendingRewrite,
        chatSlashCaps = chatSlashCaps,
        retainsReplyTarget = retainsReplyTarget,
        replyVisible = replyVisible,
        mayReply = mayReply,
        chooseCommandStop = chooseCommandStop,
    )
}

internal class RootChatRewindActions(
    val onEditResend: ((ChatMsg, String, (Boolean) -> Unit) -> Unit)?,
    val onUndoLastTurn: (() -> Unit)?,
    val onRegenerateLast: ((ChatMsg) -> Unit)?,
    val onRestorePendingRewind: (() -> Unit)?,
    val onCheckPendingRewindProgress: (() -> Unit)?,
    val onBringBackPendingRewindDraft: ((DraftReplacement) -> Boolean)?,
    val onDismissPendingRewind: () -> Unit,
)

@Composable
internal fun rememberRootChatRewindActions(
    session: SessionState,
    state: ChatState,
    activeChatProfile: String?,
    uiAuth: Int,
    authoritativeHistoryCurrent: Boolean,
    isPrivateAuthority: Boolean,
    expectedHistoryFingerprint: TranscriptFingerprint?,
    commandRoute: Long,
    stillPendingRewrite: () -> Boolean,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    historyLoader: SessionHistoryLoader,
    attachmentStore: ComposerAttachmentStore,
    canChat: (String?) -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    supportsStructuredReply: (String) -> Boolean,
    onApplyLocalRewind: (targetMessageId: Long, newHeadId: Long?) -> Unit,
    onSubmitRewoundTurn: suspend (String, String, List<ComposerAttachment>, DraftReply?) -> Unit,
    handle401: (Int) -> Unit,
): RootChatRewindActions {
    val canRewindAuthoritative = authoritativeHistoryCurrent && activeChatProfile != null
    val canActOnPendingRewind = isPrivateAuthority && activeChatProfile != null && session.sessionId != null
    val profile = activeChatProfile
    val retainSelection: () -> Boolean = {
        profile != null && state.current === session && canChat(profile)
    }
    val retainedPending: () -> Boolean = {
        state.current === session &&
            state.logged &&
            uiAuth == state.authGeneration &&
            canEditTarget(session) &&
            commandRoute == taskAccess.routeEpoch &&
            canChat(session.botProfile)
    }
    val onReloadHistory: () -> Unit = {
        historyLoader.requestSessionHistory(session, force = true)
    }
    val supportsReply: () -> Boolean = {
        profile != null &&
            uiAuth == state.authGeneration &&
            state.logged &&
            supportsStructuredReply(profile)
    }
    val onHint: (String) -> Unit = { message ->
        session.feedback.report(SessionIssue.Rewrite, message)
    }
    val resolveAttachments: (ChatMsg) -> Pair<List<ComposerAttachment>, Boolean> = { verified ->
        sprint.resolveRewindAttachments(session.key, verified, attachmentStore)
    }
    return RootChatRewindActions(
        onEditResend =
            if (canRewindAuthoritative && profile != null) {
                { targetMsg, newText, finishEdit ->
                    sprint.editResend(
                        retainSelection = retainSelection,
                        session = session,
                        profile = profile,
                        targetMsg = targetMsg,
                        newText = newText,
                        finishEdit = finishEdit,
                        authGen = uiAuth,
                        onRewindConfirmed = onApplyLocalRewind,
                        onReloadHistory = onReloadHistory,
                        supportsReply = supportsReply,
                        onSubmitRewound = onSubmitRewoundTurn,
                        onHint = onHint,
                        onUnauthorized = handle401,
                        expectedHistoryFingerprint = expectedHistoryFingerprint,
                        resolveAttachments = resolveAttachments,
                    )
                }
            } else {
                null
            },
        onUndoLastTurn =
            if (canRewindAuthoritative && profile != null) {
                {
                    sprint.undoLastTurn(
                        retainSelection = retainSelection,
                        store = state.drafts,
                        resolveAttachments = resolveAttachments,
                        supportsReply = supportsReply,
                        session = session,
                        profile = profile,
                        authGen = uiAuth,
                        onRewindConfirmed = onApplyLocalRewind,
                        onReloadHistory = onReloadHistory,
                        onHint = onHint,
                        onUnauthorized = handle401,
                        expectedHistoryFingerprint = expectedHistoryFingerprint,
                    )
                }
            } else {
                null
            },
        onRegenerateLast =
            if (canRewindAuthoritative && profile != null) {
                { assistantMsg ->
                    sprint.regenerateLast(
                        retainSelection = retainSelection,
                        session = session,
                        profile = profile,
                        assistantMsg = assistantMsg,
                        authGen = uiAuth,
                        onRewindConfirmed = onApplyLocalRewind,
                        onReloadHistory = onReloadHistory,
                        supportsReply = supportsReply,
                        onSubmitRewound = onSubmitRewoundTurn,
                        onHint = onHint,
                        onUnauthorized = handle401,
                        resolveAttachments = resolveAttachments,
                        expectedHistoryFingerprint = expectedHistoryFingerprint,
                    )
                }
            } else {
                null
            },
        onRestorePendingRewind =
            if (canActOnPendingRewind && profile != null) {
                resume@{
                    if (!stillPendingRewrite()) return@resume
                    sprint.restorePendingRecovery(
                        session = session,
                        profile = profile,
                        authGen = uiAuth,
                        retained = retainedPending,
                        onRewindConfirmed = onApplyLocalRewind,
                        onReloadHistory = onReloadHistory,
                        supportsReply = supportsReply,
                        onSubmitRewound = onSubmitRewoundTurn,
                        onHint = onHint,
                        onUnauthorized = handle401,
                        resolveAttachmentsByIds = { savedIds ->
                            sprint.resolveRewindAttachmentsByIds(
                                session,
                                savedIds,
                                attachmentStore,
                            )
                        },
                    )
                }
            } else {
                null
            },
        onCheckPendingRewindProgress =
            if (canActOnPendingRewind && profile != null) {
                resume@{
                    if (!stillPendingRewrite()) return@resume
                    sprint.checkPendingRecoveryProgress(
                        session = session,
                        profile = profile,
                        authGen = uiAuth,
                        retained = retainedPending,
                        onReloadHistory = onReloadHistory,
                        onHint = onHint,
                        onUnauthorized = handle401,
                    )
                }
            } else {
                null
            },
        onBringBackPendingRewindDraft =
            if (isPrivateAuthority) {
                { approved ->
                    stillPendingRewrite() &&
                        sprint.bringBackPendingRecoveryDraft(
                            session,
                            attachmentStore,
                            approved,
                        ) { session.queueNotice = it }
                }
            } else {
                null
            },
        onDismissPendingRewind = {
            if (stillPendingRewrite()) {
                sprint.dismissPendingRecovery(session)
            }
        },
    )
}

internal fun buildUnavailableRouteRefreshForSession(
    session: SessionState,
    state: ChatState,
    api: Api,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    directoryRouter: DirectorySessionRouter,
    taskAccess: TaskAccess,
    inFlight: AtomicBoolean,
    scope: CoroutineScope,
    canDisplayProfile: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    retryLast: (SessionState, Boolean) -> Boolean,
    handle401: (Int) -> Unit,
): (() -> Unit)? {
    val profile =
        session.botProfile
            ?.takeIf {
                it in profiles.chatUnavailable &&
                    state.logged &&
                    !isSessionDenied(session) &&
                    !session.directoryViewOnly
            } ?: return null
    val auth = state.authGeneration
    val gateway = api.nativeGateway.withProfile(profile)
    val gatewayAuth = gateway.authenticationGeneration
    val ownerAccount = api.taskAccountKey()
    val grant = profiles.avatarGrant(profile)
    val epoch = sprint.captureSessionEpoch(session.key)
    val capturedTurn = session.live
    val capturedNative = capturedTurn?.native
    val capturedAction = capturedNative?.recoveryAction
    if (grant == null ||
        capturedTurn == null ||
        capturedNative == null ||
        capturedAction == null
    ) {
        return null
    }
    val sameTurn = {
        val idx = directoryRouter.identityIndex()
        val curAuth =
            api.nativeGateway
                .withProfile(profile)
                .authenticationGeneration
        state.logged &&
            state.authGeneration == auth &&
            curAuth == gatewayAuth &&
            api.taskAccountKey() == ownerAccount &&
            state.sessions[session.key] === session &&
            session.live === capturedTurn &&
            !capturedTurn.finished &&
            session.botProfile == profile &&
            canDisplayProfile(profile) &&
            !isSessionDenied(session) &&
            !idx.crossesForkBoundary(session) &&
            sprint.isSessionEpochCurrent(session.key, epoch) &&
            !session.directoryViewOnly
    }
    return buildUnavailableRouteRefreshAction(
        profile = profile,
        native = capturedNative,
        recoveryAction = capturedAction,
        inFlight = inFlight,
        scope = scope,
        stillOwns = {
            sameTurn() && profiles.avatarGrant(profile) == grant
        },
        isPermissionDeniedSince = {
            sameTurn() && profiles.wasPermissionDeniedSince(profile, grant)
        },
        refreshProfile = { profiles.reload(it) },
        clearUnavailable = { profiles.retryChat(it) },
        onInspect = {
            val loc = taskAccess.locate(session)
            val pendingRisk =
                session.observedNative != null ||
                    session.nativePending?.hasSubmissionRisk == true
            taskAccess.actionable(loc) === session &&
                pendingRisk &&
                retryLast(session, false)
        },
        onUnauthorized = { handle401(auth) },
        formatError = { botProfileFeedback(it) },
    )
}

@Composable
internal fun rememberUnavailableRouteRefreshForSession(
    session: SessionState,
    state: ChatState,
    api: Api,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    directoryRouter: DirectorySessionRouter,
    taskAccess: TaskAccess,
    scope: CoroutineScope,
    canDisplayProfile: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    retryLast: (SessionState, Boolean) -> Boolean,
    handle401: (Int) -> Unit,
): (() -> Unit)? {
    val routeRefreshInFlight =
        remember(session, session.live, api, state.authGeneration) {
            AtomicBoolean(false)
        }
    return buildUnavailableRouteRefreshForSession(
        session = session,
        state = state,
        api = api,
        profiles = profiles,
        sprint = sprint,
        directoryRouter = directoryRouter,
        taskAccess = taskAccess,
        inFlight = routeRefreshInFlight,
        scope = scope,
        canDisplayProfile = canDisplayProfile,
        isSessionDenied = isSessionDenied,
        retryLast = retryLast,
        handle401 = handle401,
    )
}

@Composable
internal fun RootChatRecoveryActionsHost(
    recovery: RecoveryTicket,
    focus: () -> Unit,
    session: SessionState,
    state: ChatState,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    isWorkspaceOpen: () -> Boolean,
    sprint: SprintWorkspaceController,
    activeParamState: SessionParameterState?,
    compactActiveSession: (() -> Unit)?,
    reviewSessionControl: (SlashCommandId, ComposerCommand?) -> Unit,
    canChat: (String?) -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    onRetryHistory: () -> Unit,
    onRetryLast: () -> Unit,
    onChangedDirectory: (String) -> Unit,
    onSwitchServer: () -> Unit,
    onOpenBotDraft: (String, Int) -> Unit,
) {
    val modelCommands = parity.sessionModelCommands
    ErrorRecoveryHost(
        controller = parity.errorRecoveryController,
        ticket = recovery,
        access = taskAccess,
        stillVisible = {
            state.current === session &&
                navigation.page == HomePage.Chat &&
                !isWorkspaceOpen() &&
                parity.errorRecoveryController.recoveries.ticket(session, taskAccess) === recovery
        },
        onRetryInPlace = {
            when (recovery.kind) {
                RecoveryKind.History -> onRetryHistory()
                RecoveryKind.Submission -> onRetryLast()
                RecoveryKind.Terminal -> Unit
            }
        },
        onRestoreDraft = {
            if (session.queue.entries.isNotEmpty()) {
                parity.openChatOverlay(ParityChatOverlay.QueueAndStop)
            } else if (session.live == null && canEditTarget(session)) {
                focus()
            } else {
                session.queueNotice = "原消息保留在对话中。停止当前轮可取回未发送的原稿。"
            }
        },
        onInspectPartialResults = onRetryHistory,
        onCompactContext = {
            val profile = recovery.target.owner.profile
            if (compactActiveSession != null &&
                canChat(profile) &&
                session.live == null &&
                session.controlsAvailable(profile) &&
                sprint.compactingSessionKey == null &&
                activeParamState?.applying != true
            ) {
                if (taskAccess.resolve(recovery.target) === session &&
                    session.botProfile == profile
                ) {
                    reviewSessionControl(SlashCommandId.Compact, null)
                } else {
                    session.queueNotice = "任务已变化。请核对会话。"
                }
            } else {
                session.queueNotice = "当前无法压缩。请刷新会话记录，或新建对话。"
            }
        },
        onOpenRoute = { route ->
            parity.openForBot(route, recovery.target.owner)
        },
        onSessionModel = {
            if (modelCommands == null ||
                parity.sessionModelCommands !== modelCommands ||
                state.current !== session ||
                taskAccess.resolve(recovery.target) !== session
            ) {
                "对话或权限已变。请重新选择模型。"
            } else {
                modelCommands.execute(
                    CommandPaletteScope(modelOwner = modelCommands.owner),
                    null,
                )
            }
        },
        onReconnectServer = {
            onRetryHistory()
            onChangedDirectory(recovery.target.owner.profile)
        },
        onSwitchServer = onSwitchServer,
        onNewChat = {
            onOpenBotDraft(
                recovery.target.owner.profile,
                recovery.target.owner.login,
            )
        },
    )
}

internal fun buildChatRewriteAsNewAction(
    mayRead: Boolean,
    toolsEditable: Boolean,
    session: SessionState,
    state: ChatState,
    uiAuth: Int,
    currentRoom: HostedGroupRoom?,
    groups: HostedGroups,
    activeChatProfile: String?,
    chatContracts: Map<String, NativeChatContract>,
    scope: CoroutineScope,
    roomSlot: (SessionState) -> String?,
    canChat: (String?) -> Boolean,
    onSendGroup: (SessionState, String, (Boolean) -> Unit) -> Boolean,
    onStartRewritten: suspend (SessionState, String, String, DraftReply?) -> Boolean,
): ((String, (Boolean) -> Unit) -> Boolean)? =
    when {
        !mayRead || !toolsEditable || session.queue.hasSources -> null
        currentRoom != null &&
            groups.pending(currentRoom) == null &&
            groups.followUp(currentRoom) == null -> (
            { text, finishEdit ->
                state.logged &&
                    uiAuth == state.authGeneration &&
                    state.current === session &&
                    groups.canReadRoom(currentRoom) &&
                    roomSlot(session)?.let(groups::roomForDraft)?.key == currentRoom.key &&
                    groups.pending(currentRoom) == null &&
                    groups.followUp(currentRoom) == null &&
                    onSendGroup(session, text, finishEdit)
            }
        )
        currentRoom == null &&
            activeChatProfile != null &&
            chatContracts[activeChatProfile] == NativeChatContract.PlainDesktop -> (
            { text, finishEdit ->
                val ok =
                    state.logged &&
                        uiAuth == state.authGeneration &&
                        state.current === session &&
                        canChat(session.botProfile) &&
                        session.canSubmitInDirectory() &&
                        session.live == null &&
                        session.nativePending == null &&
                        session.queue.entries.isEmpty()
                if (ok) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        var handedOff = false
                        try {
                            handedOff =
                                onStartRewritten(
                                    session,
                                    text,
                                    Api.newIdempotencyKey(),
                                    session.rewriteReply,
                                )
                        } finally {
                            finishEdit(handedOff)
                        }
                    }
                }
                ok
            }
        )
        else -> null
    }

@Composable
internal fun ObserveTimelineProgressiveLoad(
    timelineReading: TimelineReading,
    historySessionId: String?,
    mayRead: Boolean,
    currentRoom: HostedGroupRoom?,
) {
    LaunchedEffect(timelineReading, historySessionId, mayRead, currentRoom) {
        if (mayRead && currentRoom == null && !historySessionId.isNullOrBlank()) {
            timelineReading.loadAllProgressively()
        }
    }
}

@Composable
internal fun ObserveHistoryErrorRecovery(
    historyError: String?,
    session: SessionState,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    api: Api,
    accountKey: String,
) {
    LaunchedEffect(historyError, session.key) {
        val errText = historyError?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
        parity.errorRecoveryController.recoveries.record(
            taskAccess,
            session,
            ErrorSignal(
                rawMessage = errText,
                partialState = ErrorPartialExecutionState(draftPreserved = false),
                serverOrigin = api.origin.toString().trimEnd('/'),
                accountId = accountKey,
                botProfile = session.botProfile,
                sessionId = session.sessionId ?: session.key,
            ),
            RecoveryKind.History,
        )
    }
}

internal fun chatRecoveryActionsOrNull(
    recovery: RecoveryTicket?,
    currentRoom: HostedGroupRoom?,
    session: SessionState,
    state: ChatState,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    isWorkspaceOpen: () -> Boolean,
    sprint: SprintWorkspaceController,
    activeParamState: SessionParameterState?,
    compactActiveSession: (() -> Unit)?,
    reviewSessionControl: (SlashCommandId, ComposerCommand?) -> Unit,
    canChat: (String?) -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    onRetryHistory: () -> Unit,
    onRetryLast: () -> Unit,
    onChangedDirectory: (String) -> Unit,
    onSwitchServer: () -> Unit,
    onOpenBotDraft: (String, Int) -> Unit,
): (@Composable (() -> Unit) -> Unit)? =
    if (recovery == null || currentRoom != null) {
        null
    } else {
        { focus ->
            RootChatRecoveryActionsHost(
                recovery = recovery,
                focus = focus,
                session = session,
                state = state,
                parity = parity,
                taskAccess = taskAccess,
                navigation = navigation,
                isWorkspaceOpen = isWorkspaceOpen,
                sprint = sprint,
                activeParamState = activeParamState,
                compactActiveSession = compactActiveSession,
                reviewSessionControl = reviewSessionControl,
                canChat = canChat,
                canEditTarget = canEditTarget,
                onRetryHistory = onRetryHistory,
                onRetryLast = onRetryLast,
                onChangedDirectory = onChangedDirectory,
                onSwitchServer = onSwitchServer,
                onOpenBotDraft = onOpenBotDraft,
            )
        }
    }

internal fun isSlashCommandAllowed(
    minimal: Boolean,
    chatOwnsKeyboard: Boolean,
    canEditTarget: Boolean,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean,
    canChat: Boolean,
    isImporting: Boolean,
    taskAccess: TaskAccess,
    commandRoute: Long,
    reviewedTask: TaskLocation?,
    session: SessionState,
): Boolean =
    !minimal &&
        chatOwnsKeyboard &&
        canEditTarget &&
        (
            if (currentRoom == null) {
                showVerifiedHistory
            } else {
                showSessionHistory
            }
        ) &&
        canChat &&
        !isImporting &&
        taskAccess.routeEpoch == commandRoute &&
        (
            taskAccess.actionable(reviewedTask) === session ||
                reviewedTask == null &&
                session.sessionId == null
        )

internal fun dispatchChatSlashCommand(
    request: ComposerCommand,
    session: SessionState,
    minimal: Boolean,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    reviewedTask: TaskLocation?,
    topBarActions: RootChatTopBarActions,
    sidePanel: ChatPanelMotion?,
    transcriptTools: TranscriptToolController,
    chooseCommandStop: (String) -> Unit,
    reviewSessionControl: (SlashCommandId, ComposerCommand?) -> Unit,
    chatOwnsKeyboard: () -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    isImporting: (SessionState) -> Boolean,
    onNewChat: () -> Unit,
) {
    val issue = request.issue()

    fun unavailable() {
        session.queueNotice = "当前会话暂不支持这项操作。原稿已保留。"
    }
    if (issue != null) {
        session.queueNotice = issue
    } else {
        when (request.id) {
            SlashCommandId.New -> request.open { onNewChat() }
            SlashCommandId.Stop -> chooseCommandStop(request.draft.input)
            SlashCommandId.Compact, SlashCommandId.Fast ->
                reviewSessionControl(request.id, request)
            SlashCommandId.Journey ->
                request.open {
                    parity.openRoute(ParityRoute.StarMap)
                }
            SlashCommandId.Agents ->
                request.open {
                    topBarActions.openAgentsDestination(sidePanel)
                }
            SlashCommandId.Title -> {
                topBarActions.openTitleRenameOrNotice(request) {
                    !minimal &&
                        chatOwnsKeyboard() &&
                        canEditTarget(session) &&
                        !isImporting(session) &&
                        taskAccess.actionable(reviewedTask) === session
                }
            }
            SlashCommandId.Save ->
                transcriptTools.openShareFromCommand(request, ::unavailable)
            SlashCommandId.Rollback ->
                request.open {
                    parity.openRoute(
                        ParityRoute.VaultAndConfig(VaultConfigTab.CHECKPOINTS),
                    )
                }
            SlashCommandId.Palette ->
                request.open {
                    parity.commandPaletteController.open()
                }
            else -> unavailable()
        }
    }
}

internal fun buildConfirmWorkflowTurnAction(
    isPrivateAuthority: Boolean,
    session: SessionState,
    state: ChatState,
    uiAuth: Int,
    activeChatProfile: String?,
    isSessionDenied: (SessionState) -> Boolean,
    crossesForkBoundary: (SessionState) -> Boolean,
    onStartNative: suspend (SessionState, String, String, String) -> Boolean,
): (suspend (WorkflowReview) -> Boolean)? =
    if (isPrivateAuthority && session.sessionId != null) {
        { review ->
            state.logged &&
                state.current === session &&
                state.authGeneration == uiAuth &&
                session.botProfile == activeChatProfile &&
                !isSessionDenied(session) &&
                !crossesForkBoundary(session) &&
                onStartNative(
                    session,
                    review.prompt,
                    review.id,
                    review.display,
                )
        }
    } else {
        null
    }

internal fun buildLoadHandoffAction(
    handoffProfile: String?,
    wave2: Wave2WorkspaceController,
    session: SessionState,
    uiAuth: Int,
    handle401: (Int) -> Unit,
): (suspend (ComposerCommand) -> List<String>)? =
    if (handoffProfile != null) {
        { request ->
            wave2.loadHandoffPlatforms(
                session,
                handoffProfile,
                uiAuth,
                request.draft::current,
                handle401,
            )
        }
    } else {
        null
    }

internal fun buildConfirmHandoffAction(
    handoffProfile: String?,
    wave2: Wave2WorkspaceController,
    session: SessionState,
    uiAuth: Int,
    handle401: (Int) -> Unit,
): ((String, Set<String>, ComposerCommand, () -> Unit) -> Unit)? =
    if (handoffProfile != null) {
        { platform, configured, request, queued ->
            wave2.confirmHandoff(
                session,
                handoffProfile,
                platform,
                uiAuth,
                handle401,
                configured = configured,
                allowed = request.draft::current,
                onSuccess = {
                    if (request.draft.current()) {
                        session.queueNotice = "转交请求已受理。请在接收平台核对结果。"
                        queued()
                    }
                },
            )
        }
    } else {
        null
    }
