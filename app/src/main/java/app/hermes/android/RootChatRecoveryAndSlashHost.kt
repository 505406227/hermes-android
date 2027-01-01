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
    target: ActiveChatSessionTarget,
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
): RootChatSlashAndReplyHandle {
    val session = target.session
    val reviewedTask = taskAccess.locate(session)
    val commandRoute = taskAccess.routeEpoch
    val pendingRewrite = if (target.isPrivateAuthority) sprint.pendingRecoveryFor(session) else null

    fun stillPendingRewrite(): Boolean {
        val current =
            pendingRewrite != null &&
                target.canWriteNow() &&
                taskAccess.routeEpoch == commandRoute &&
                sprint.pendingRecoveryFor(session) == pendingRewrite
        if (!current && target.isCurrent() && target.canEditTargetNow(session)) {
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
            isInGroupRoom = target.room != null,
            showVerifiedHistory = target.showVerifiedHistory,
            isPrivateAuthority = target.isPrivateAuthority,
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
        target.ownsTask(taskAccess, reviewedTask, requireActionable = true) && target.isAuthCurrent()
    }
    val replyVisible =
        rememberPromptPresentation(session) {
            target.isCurrent() && navigation.page == HomePage.Chat && mayReadNow()
        }
    val mayReply = { retainsReplyTarget() && replyVisible() }
    val chooseCommandStop: (String) -> Unit = { stopCommandInput ->
        if (mayReply() &&
            session.input == stopCommandInput &&
            session.live?.let(session::canRequestStop) == true
        ) {
            if (extractSlashOverlayQuery(stopCommandInput.trim()) != null) session.input = ""
            parity.chooseStop(session, reviewedTask)
        } else if (target.isCurrent() &&
            target.ownsTask(taskAccess, reviewedTask, requireActionable = false)
        ) {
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

internal fun buildRootChatRewindActions(
    target: ActiveChatSessionTarget,
    state: ChatState,
    authoritativeHistoryCurrent: Boolean,
    expectedHistoryFingerprint: TranscriptFingerprint?,
    commandRoute: Long,
    stillPendingRewrite: () -> Boolean,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    onReloadHistory: () -> Unit,
    attachmentStore: ComposerAttachmentStore,
    supportsStructuredReply: (String) -> Boolean,
    onApplyLocalRewind: (targetMessageId: Long, newHeadId: Long?) -> Unit,
    onSubmitRewoundTurn: suspend (String, String, List<ComposerAttachment>, DraftReply?) -> Unit,
    handle401: (Int) -> Unit,
): RootChatRewindActions {
    val session = target.session
    val authProfile = target.profile?.takeIf { authoritativeHistoryCurrent }
    val pendingProfile = target.profile?.takeIf { target.isPrivateAuthority && session.sessionId != null }
    val retainSelection: () -> Boolean = {
        val profile = target.profile
        profile != null && target.isCurrent() && target.canChatNow(profile)
    }
    val retainedPending: () -> Boolean = {
        target.canWriteNow() && commandRoute == taskAccess.routeEpoch
    }
    val supportsReply: () -> Boolean = {
        val profile = target.profile
        profile != null && target.isAuthCurrent() && supportsStructuredReply(profile)
    }
    val onHint: (String) -> Unit = { message ->
        session.feedback.report(SessionIssue.Rewrite, message)
    }
    val resolveAttachments: (ChatMsg) -> Pair<List<ComposerAttachment>, Boolean> = { verified ->
        sprint.resolveRewindAttachments(session.key, verified, attachmentStore)
    }
    return RootChatRewindActions(
        onEditResend =
            authProfile?.let { profile ->
                { targetMsg, newText, finishEdit ->
                    sprint.editResend(
                        retainSelection = retainSelection,
                        session = session,
                        profile = profile,
                        targetMsg = targetMsg,
                        newText = newText,
                        finishEdit = finishEdit,
                        authGen = target.capturedAuth,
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
            },
        onUndoLastTurn =
            authProfile?.let { profile ->
                {
                    sprint.undoLastTurn(
                        retainSelection = retainSelection,
                        store = state.drafts,
                        resolveAttachments = resolveAttachments,
                        supportsReply = supportsReply,
                        session = session,
                        profile = profile,
                        authGen = target.capturedAuth,
                        onRewindConfirmed = onApplyLocalRewind,
                        onReloadHistory = onReloadHistory,
                        onHint = onHint,
                        onUnauthorized = handle401,
                        expectedHistoryFingerprint = expectedHistoryFingerprint,
                    )
                }
            },
        onRegenerateLast =
            authProfile?.let { profile ->
                { assistantMsg ->
                    sprint.regenerateLast(
                        retainSelection = retainSelection,
                        session = session,
                        profile = profile,
                        assistantMsg = assistantMsg,
                        authGen = target.capturedAuth,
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
            },
        onRestorePendingRewind =
            pendingProfile?.let { profile ->
                resume@{
                    if (!stillPendingRewrite()) return@resume
                    sprint.restorePendingRecovery(
                        session = session,
                        profile = profile,
                        authGen = target.capturedAuth,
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
            },
        onCheckPendingRewindProgress =
            pendingProfile?.let { profile ->
                resume@{
                    if (!stillPendingRewrite()) return@resume
                    sprint.checkPendingRecoveryProgress(
                        session = session,
                        profile = profile,
                        authGen = target.capturedAuth,
                        retained = retainedPending,
                        onReloadHistory = onReloadHistory,
                        onHint = onHint,
                        onUnauthorized = handle401,
                    )
                }
            },
        onBringBackPendingRewindDraft =
            if (target.isPrivateAuthority) {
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

@Composable
internal fun rememberRootChatRewindActions(
    target: ActiveChatSessionTarget,
    state: ChatState,
    authoritativeHistoryCurrent: Boolean,
    expectedHistoryFingerprint: TranscriptFingerprint?,
    commandRoute: Long,
    stillPendingRewrite: () -> Boolean,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    historyLoader: SessionHistoryLoader,
    attachmentStore: ComposerAttachmentStore,
    supportsStructuredReply: (String) -> Boolean,
    onApplyLocalRewind: (targetMessageId: Long, newHeadId: Long?) -> Unit,
    onSubmitRewoundTurn: suspend (String, String, List<ComposerAttachment>, DraftReply?) -> Unit,
    handle401: (Int) -> Unit,
): RootChatRewindActions =
    buildRootChatRewindActions(
        target = target,
        state = state,
        authoritativeHistoryCurrent = authoritativeHistoryCurrent,
        expectedHistoryFingerprint = expectedHistoryFingerprint,
        commandRoute = commandRoute,
        stillPendingRewrite = stillPendingRewrite,
        sprint = sprint,
        taskAccess = taskAccess,
        onReloadHistory = { historyLoader.requestSessionHistory(target.session, force = true) },
        attachmentStore = attachmentStore,
        supportsStructuredReply = supportsStructuredReply,
        onApplyLocalRewind = onApplyLocalRewind,
        onSubmitRewoundTurn = onSubmitRewoundTurn,
        handle401 = handle401,
    )

internal fun buildUnavailableRouteRefreshForSession(
    target: ActiveChatSessionTarget,
    api: Api,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    inFlight: AtomicBoolean,
    scope: CoroutineScope,
    retryLast: (SessionState, Boolean) -> Boolean,
    handle401: (Int) -> Unit,
): (() -> Unit)? {
    val session = target.session
    val profile =
        session.botProfile
            ?.takeIf {
                it in profiles.chatUnavailable &&
                    target.isAuthCurrent() &&
                    !target.isDeniedNow() &&
                    !session.directoryViewOnly
            } ?: return null
    val auth = target.capturedAuth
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
        val curAuth =
            api.nativeGateway
                .withProfile(profile)
                .authenticationGeneration
        target.isTracked() &&
            curAuth == gatewayAuth &&
            api.taskAccountKey() == ownerAccount &&
            session.live === capturedTurn &&
            !capturedTurn.finished &&
            session.botProfile == profile &&
            target.canDisplayProfileNow(profile) &&
            !target.isDeniedNow() &&
            !target.crossesForkNow() &&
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
            target.ownsTask(taskAccess, loc, requireActionable = true) &&
                pendingRisk &&
                retryLast(session, false)
        },
        onUnauthorized = { handle401(auth) },
        formatError = { botProfileFeedback(it) },
    )
}

@Composable
internal fun rememberUnavailableRouteRefreshForSession(
    target: ActiveChatSessionTarget,
    api: Api,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    scope: CoroutineScope,
    retryLast: (SessionState, Boolean) -> Boolean,
    handle401: (Int) -> Unit,
): (() -> Unit)? {
    val routeRefreshInFlight =
        remember(target.session, target.session.live, api, target.capturedAuth) {
            AtomicBoolean(false)
        }
    return buildUnavailableRouteRefreshForSession(
        target = target,
        api = api,
        profiles = profiles,
        sprint = sprint,
        taskAccess = taskAccess,
        inFlight = routeRefreshInFlight,
        scope = scope,
        retryLast = retryLast,
        handle401 = handle401,
    )
}

@Composable
internal fun RootChatRecoveryActionsHost(
    target: ActiveChatSessionTarget,
    recovery: RecoveryTicket,
    focus: () -> Unit,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    isWorkspaceOpen: () -> Boolean,
    sprint: SprintWorkspaceController,
    activeParamState: SessionParameterState?,
    compactActiveSession: (() -> Unit)?,
    reviewSessionControl: (SlashCommandId, ComposerCommand?) -> Unit,
    onRetryHistory: () -> Unit,
    onRetryLast: () -> Unit,
    onChangedDirectory: (String) -> Unit,
    onSwitchServer: () -> Unit,
    onOpenBotDraft: (String, Int) -> Unit,
) {
    val session = target.session
    val modelCommands = parity.sessionModelCommands
    ErrorRecoveryHost(
        controller = parity.errorRecoveryController,
        ticket = recovery,
        access = taskAccess,
        stillVisible = {
            target.isCurrent() &&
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
            } else if (session.live == null && target.canEditTargetNow(session)) {
                focus()
            } else {
                session.queueNotice = "原消息保留在对话中。停止当前轮可取回未发送的原稿。"
            }
        },
        onInspectPartialResults = onRetryHistory,
        onCompactContext = {
            val profile = recovery.target.owner.profile
            if (compactActiveSession != null &&
                target.canChatNow(profile) &&
                session.live == null &&
                session.controlsAvailable(profile) &&
                sprint.compactingSessionKey == null &&
                activeParamState?.applying != true
            ) {
                if (target.ownsTask(taskAccess, recovery.target, requireActionable = false) &&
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
                !target.isCurrent() ||
                !target.ownsTask(taskAccess, recovery.target, requireActionable = false)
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
    target: ActiveChatSessionTarget,
    mayRead: Boolean,
    toolsEditable: Boolean,
    groups: HostedGroups,
    chatContracts: Map<String, NativeChatContract>,
    scope: CoroutineScope,
    onSendGroup: (SessionState, String, (Boolean) -> Unit) -> Boolean,
    onStartRewritten: suspend (SessionState, String, String, DraftReply?) -> Boolean,
): ((String, (Boolean) -> Unit) -> Boolean)? {
    val session = target.session
    val currentRoom = target.room
    val activeChatProfile = target.profile
    return when {
        !mayRead || !toolsEditable || session.queue.hasSources -> null
        currentRoom != null &&
            groups.pending(currentRoom) == null &&
            groups.followUp(currentRoom) == null -> (
            { text, finishEdit ->
                target.isCurrent() &&
                    target.canReadRoomNow(groups, currentRoom) &&
                    target.roomSlotOf(session)?.let(groups::roomForDraft)?.key == currentRoom.key &&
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
                    target.isCurrent() &&
                        target.canChatNow(session.botProfile) &&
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
    target: ActiveChatSessionTarget,
    recovery: RecoveryTicket?,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
    isWorkspaceOpen: () -> Boolean,
    sprint: SprintWorkspaceController,
    activeParamState: SessionParameterState?,
    compactActiveSession: (() -> Unit)?,
    reviewSessionControl: (SlashCommandId, ComposerCommand?) -> Unit,
    onRetryHistory: () -> Unit,
    onRetryLast: () -> Unit,
    onChangedDirectory: (String) -> Unit,
    onSwitchServer: () -> Unit,
    onOpenBotDraft: (String, Int) -> Unit,
): (@Composable (() -> Unit) -> Unit)? =
    if (recovery == null || target.room != null) {
        null
    } else {
        { focus ->
            RootChatRecoveryActionsHost(
                target = target,
                recovery = recovery,
                focus = focus,
                parity = parity,
                taskAccess = taskAccess,
                navigation = navigation,
                isWorkspaceOpen = isWorkspaceOpen,
                sprint = sprint,
                activeParamState = activeParamState,
                compactActiveSession = compactActiveSession,
                reviewSessionControl = reviewSessionControl,
                onRetryHistory = onRetryHistory,
                onRetryLast = onRetryLast,
                onChangedDirectory = onChangedDirectory,
                onSwitchServer = onSwitchServer,
                onOpenBotDraft = onOpenBotDraft,
            )
        }
    }

internal fun isSlashCommandAllowed(
    target: ActiveChatSessionTarget,
    chatOwnsKeyboard: Boolean,
    isImporting: Boolean,
    taskAccess: TaskAccess,
    commandRoute: Long,
    reviewedTask: TaskLocation?,
): Boolean =
    !target.minimal &&
        chatOwnsKeyboard &&
        target.canEditTargetNow(target.session) &&
        target.historyReady &&
        target.canChatNow(target.session.botProfile) &&
        !isImporting &&
        taskAccess.routeEpoch == commandRoute &&
        (
            target.ownsTask(taskAccess, reviewedTask, requireActionable = true) ||
                reviewedTask == null &&
                target.session.sessionId == null
        )

internal fun dispatchChatSlashCommand(
    target: ActiveChatSessionTarget,
    request: ComposerCommand,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    reviewedTask: TaskLocation?,
    topBarActions: RootChatTopBarActions,
    sidePanel: ChatPanelMotion?,
    transcriptTools: TranscriptToolController,
    chooseCommandStop: (String) -> Unit,
    reviewSessionControl: (SlashCommandId, ComposerCommand?) -> Unit,
    chatOwnsKeyboard: () -> Boolean,
    isImporting: (SessionState) -> Boolean,
    onNewChat: () -> Unit,
) {
    val session = target.session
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
                    !target.minimal &&
                        chatOwnsKeyboard() &&
                        target.canEditTargetNow(session) &&
                        !isImporting(session) &&
                        target.ownsTask(taskAccess, reviewedTask, requireActionable = true)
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
    target: ActiveChatSessionTarget,
    onStartNative: suspend (SessionState, String, String, String) -> Boolean,
): (suspend (WorkflowReview) -> Boolean)? =
    if (target.isPrivateAuthority && target.session.sessionId != null) {
        { review ->
            target.isCurrentForProfile(target.profile) &&
                onStartNative(
                    target.session,
                    review.prompt,
                    review.id,
                    review.display,
                )
        }
    } else {
        null
    }

internal fun buildChatSlashSlice(
    target: ActiveChatSessionTarget,
    slashHandle: RootChatSlashAndReplyHandle,
    handoffProfile: String?,
    wave2: Wave2WorkspaceController,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    topBarActions: RootChatTopBarActions,
    sidePanel: ChatPanelMotion?,
    transcriptTools: TranscriptToolController,
    reviewSessionControl: (SlashCommandId, ComposerCommand?) -> Unit,
    chatOwnsKeyboard: () -> Boolean,
    isImporting: (SessionState) -> Boolean,
    onNewChat: () -> Unit,
    onStartNative: suspend (SessionState, String, String, String) -> Boolean,
    handle401: (Int) -> Unit,
): ChatSlashSlice {
    val session = target.session
    return ChatSlashSlice(
        slashCapabilities = slashHandle.chatSlashCaps,
        commandAllowed = {
            isSlashCommandAllowed(
                target = target,
                chatOwnsKeyboard = chatOwnsKeyboard(),
                isImporting = isImporting(session),
                taskAccess = taskAccess,
                commandRoute = slashHandle.commandRoute,
                reviewedTask = slashHandle.reviewedTask,
            )
        },
        onSlashCommand = { request ->
            dispatchChatSlashCommand(
                target = target,
                request = request,
                parity = parity,
                taskAccess = taskAccess,
                reviewedTask = slashHandle.reviewedTask,
                topBarActions = topBarActions,
                sidePanel = sidePanel,
                transcriptTools = transcriptTools,
                chooseCommandStop = slashHandle.chooseCommandStop,
                reviewSessionControl = reviewSessionControl,
                chatOwnsKeyboard = chatOwnsKeyboard,
                isImporting = isImporting,
                onNewChat = onNewChat,
            )
        },
        onConfirmWorkflowTurn =
            buildConfirmWorkflowTurnAction(
                target = target,
                onStartNative = onStartNative,
            ),
        onLoadHandoff =
            buildLoadHandoffAction(
                handoffProfile = handoffProfile,
                wave2 = wave2,
                session = session,
                uiAuth = target.capturedAuth,
                handle401 = handle401,
            ),
        handoffBusy = wave2.handoffBusyBySession[session.key] == true,
        handoffError = wave2.handoffErrorBySession[session.key],
        onConfirmHandoff =
            buildConfirmHandoffAction(
                handoffProfile = handoffProfile,
                wave2 = wave2,
                session = session,
                uiAuth = target.capturedAuth,
                handle401 = handle401,
            ),
    )
}

internal fun buildChatRewindSlice(
    target: ActiveChatSessionTarget,
    authoritativeHistoryCurrent: Boolean,
    pendingRewrite: PendingRewindRecovery?,
    rewindActions: RootChatRewindActions,
    regeneratingSessionKey: String?,
): ChatRewindSlice {
    val session = target.session
    val idle = session.live?.finished != false
    return ChatRewindSlice(
        canEditResend = authoritativeHistoryCurrent && idle,
        onEditResend = rewindActions.onEditResend,
        onUndoLastTurn = rewindActions.onUndoLastTurn,
        canRegenerateLast =
            authoritativeHistoryCurrent &&
                idle &&
                findLastRewindableUserMessage(session.messages) != null,
        regenerateBusy = regeneratingSessionKey == session.key,
        onRegenerateLast = rewindActions.onRegenerateLast,
        pendingRewindRecovery = pendingRewrite,
        onRestorePendingRewind = rewindActions.onRestorePendingRewind,
        onCheckPendingRewindProgress = rewindActions.onCheckPendingRewindProgress,
        onBringBackPendingRewindDraft = rewindActions.onBringBackPendingRewindDraft,
        onDismissPendingRewind = rewindActions.onDismissPendingRewind,
    )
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
