package app.hermes.android

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier

internal fun buildGuardedRetryHistoryAction(
    target: ActiveChatSessionTarget,
    taskAccess: TaskAccess,
    onRetryHistory: (SessionState) -> Unit,
): (SessionState) -> Unit {
    val location = taskAccess.locate(target.session)
    val capturedStoredSessionId = target.session.storedSessionId
    return { candidate ->
        if (candidate === target.session) {
            val sameTask =
                target.session.storedSessionId == capturedStoredSessionId &&
                    target.ownsTask(taskAccess, location, requireActionable = false)
            val revokedScrub =
                location != null &&
                    target.isAuthCurrent() &&
                    target.session.botProfile == location.owner.profile &&
                    target.session.sessionId == location.sessionId &&
                    target.session.storedSessionId == capturedStoredSessionId &&
                    target.session.historySessionId == location.historySessionId &&
                    !target.canDisplayProfileNow(target.session.botProfile)
            if (sameTask || revokedScrub) {
                onRetryHistory(target.session)
            }
        }
    }
}

@Stable
internal class ChatInputSession(
    val chatPrep: RootActiveChatPrep,
    val choices: RootChatChoicesHandle,
    val draftTargets: ChatDraftTargets,
    val bubbleAction: (() -> Unit)?,
    private val structuredActionsProvider: () -> List<ConversationAction>,
    internal val port: ChatInputTaskPort,
    internal val sessionControlPort: ChatSessionControlPort,
    internal val turnCommands: RootTurnCommands,
    internal val homeNav: RootHomeNavigationOwner,
    internal val feedController: RootMessageFeedController,
    internal val resultCoordinator: RootResultAndInboxCoordinator,
    internal val forkHost: RootForkHost,
    internal val groupOwner: RootGroupWorkgroupOwner,
    internal val hasPendingReview: () -> Boolean,
    internal val onSwitchServer: () -> Unit,
) {
    val structuredActions: List<ConversationAction>
        get() = structuredActionsProvider()

    @Composable
    fun ColumnScope.ConversationBody(
        splitChrome: ChatSplitChromeState,
        openTitleRenameOrNotice: (ComposerCommand, () -> Boolean) -> Unit,
        readingState: ChatReadingSurfaceState,
        modifier: Modifier = Modifier.weight(1f),
    ) {
        ChatConversationBodyHost(
            chatPrep = chatPrep,
            chatInput = this@ChatInputSession,
            splitChrome = splitChrome,
            openTitleRenameOrNotice = openTitleRenameOrNotice,
            readingState = readingState,
            modifier = modifier,
        )
    }
}

@Composable
internal fun rememberChatInputSession(
    chatPrep: RootActiveChatPrep,
    port: ChatInputTaskPort,
    sessionControlPort: ChatSessionControlPort,
    activity: MainActivity,
    turnCommands: RootTurnCommands,
    homeNav: RootHomeNavigationOwner,
    feedController: RootMessageFeedController,
    resultHost: RootResultAndInboxHost,
    forkHost: RootForkHost,
    groupOwner: RootGroupWorkgroupOwner,
    hasPendingReview: () -> Boolean,
    onSwitchServer: () -> Unit,
): ChatInputSession {
    val activeTarget = chatPrep.target
    val choices =
        rememberRootChatSessionChoicesHost(
            chatPrep = chatPrep,
            port = sessionControlPort,
            homeNav = homeNav,
        )
    val draftTargets =
        rememberChatDraftTargets(
            target = activeTarget,
            port = port,
            homeNav = homeNav,
            lifecycle = activity.lifecycle,
            turnCommands = turnCommands,
        )
    val bubbleAction =
        rememberChatBubbleAction(
            target = activeTarget,
            port = port,
            activity = activity,
            turnCommands = turnCommands,
            homeNav = homeNav,
            reads = resultHost.access.reads,
            localSnapshot = feedController.localSnapshot,
        )
    val structuredActions =
        buildRootStructuredActions(
            target = activeTarget,
            state = port.state,
            groups = port.groups,
            roomProfile = chatPrep.fallbackBotProfile,
            forkContext = forkHost.forkContext,
            destination = draftTargets.destination,
            referenceControls = draftTargets.referenceControls,
            transcriptTools = chatPrep.readingSession.transcriptTools,
            forkCoordinator = forkHost.coordinator,
            groupWorkgroup = groupOwner.groupState,
            taskAccess = port.taskAccess,
            showMeeting = groupOwner.showMeeting,
        )
    val latestStructuredActions by rememberUpdatedState(structuredActions)
    return remember(
        chatPrep,
        choices,
        draftTargets,
        bubbleAction,
        port,
        sessionControlPort,
        turnCommands,
        homeNav,
        feedController,
        resultHost.coordinator,
        forkHost,
        groupOwner,
        hasPendingReview,
        onSwitchServer,
    ) {
        ChatInputSession(
            chatPrep = chatPrep,
            choices = choices,
            draftTargets = draftTargets,
            bubbleAction = bubbleAction,
            structuredActionsProvider = { latestStructuredActions },
            port = port,
            sessionControlPort = sessionControlPort,
            turnCommands = turnCommands,
            homeNav = homeNav,
            feedController = feedController,
            resultCoordinator = resultHost.coordinator,
            forkHost = forkHost,
            groupOwner = groupOwner,
            hasPendingReview = hasPendingReview,
            onSwitchServer = onSwitchServer,
        )
    }
}

@Composable
internal fun ColumnScope.ChatConversationBodyHost(
    chatPrep: RootActiveChatPrep,
    chatInput: ChatInputSession,
    splitChrome: ChatSplitChromeState,
    openTitleRenameOrNotice: (ComposerCommand, () -> Boolean) -> Unit,
    readingState: ChatReadingSurfaceState,
    modifier: Modifier = Modifier.weight(1f),
) {
    val choices = chatInput.choices
    val draftTargets = chatInput.draftTargets
    val port = chatInput.port
    val sessionControlPort = chatInput.sessionControlPort
    val turnCommands = chatInput.turnCommands
    val homeNav = chatInput.homeNav
    val accountLibrary = homeNav.accountLibrary
    val feedController = chatInput.feedController
    val resultCoordinator = chatInput.resultCoordinator
    val forkHost = chatInput.forkHost
    val groupOwner = chatInput.groupOwner
    val hasPendingReview = chatInput.hasPendingReview
    val onSwitchServer = chatInput.onSwitchServer
    val target = chatPrep.target
    val authority = chatPrep.authority
    val readingSession = chatPrep.readingSession
    val webDraft = chatPrep.webDraft
    val attachmentIntake = port.attachmentIntake
    val approvalJobSelections =
        LocalApprovalJobSelectionStore.current
            ?: remember(port.accountKey, port.state.authGeneration) { ApprovalJobSelectionStore() }
    val session = target.session
    val onRetryHistory: (SessionState) -> Unit =
        remember(
            target,
            port.taskAccess,
            chatPrep.retryHistory,
            session.sessionId,
            session.storedSessionId,
            session.historySessionId,
        ) {
            buildGuardedRetryHistoryAction(
                target = target,
                taskAccess = port.taskAccess,
                onRetryHistory = chatPrep.retryHistory,
            )
        }
    val parity = homeNav.parity
    ObserveWave2SessionArtifacts(target, port, parity)
    val mentionCandidates =
        rememberBotMentionCandidates(
            sessionControlPort.access.verifiedRoutes,
            port.profiles.summaries,
            target.room,
        )
    val slashHandle =
        rememberRootChatSlashAndReplyHost(
            target = target,
            authoritativeHistoryCurrent = authority.authoritativeHistoryCurrent,
            sessionChoices = choices.sessionChoices,
            activeParamState = authority.activeParamState,
            privateIssue = authority.privateIssue,
            openContextUsage = choices.openContextUsage,
            runtimeCapabilities = authority.activeChatRuntimeSummary?.capabilities.orEmpty(),
            sprint = port.sprint,
            taskAccess = port.taskAccess,
            parity = parity,
            navigation = homeNav.navigation,
            mayReadNow = readingState.readingGate.mayReadNow,
        )
    val rewindActions =
        buildRootChatRewindActions(
            target = target,
            port = port,
            turnCommands = turnCommands,
            authoritativeHistoryCurrent = authority.authoritativeHistoryCurrent,
            expectedHistoryFingerprint = authority.currentHistoryFingerprint,
            commandRoute = slashHandle.commandRoute,
            stillPendingRewrite = slashHandle.stillPendingRewrite,
        )
    val readChild =
        buildSubagentReader(
            target = target,
            availableSplitPanes = splitChrome.availableSplitPanes,
            sidePanel = splitChrome.sidePanel,
            activeSplitPane = splitChrome.activeSplitPane,
            scheduleNavigation = homeNav.scheduleNavigation,
            onOpenSubagentRequest = splitChrome.openSubagentRequest,
        )
    ProvideChatSurfaceLocals(
        target = target,
        port = port,
        parity = parity,
        feedController = feedController,
        resultCoordinator = resultCoordinator,
        approvalJobSelections = approvalJobSelections,
        webDraft = webDraft,
        readChild = readChild,
        slashHandle = slashHandle,
    ) {
        val recovery = parity.errorRecoveryController.recoveries.ticket(session, port.taskAccess)
        val recoveryActions: (@Composable (() -> Unit) -> Unit)? =
            if (recovery == null || target.room != null) {
                null
            } else {
                { focus ->
                    RootChatRecoveryActionsHost(
                        target = target,
                        recovery = recovery,
                        focus = focus,
                        port = port,
                        turnCommands = turnCommands,
                        onRetryHistory = { onRetryHistory(session) },
                        parity = parity,
                        navigation = homeNav.navigation,
                        sessionNavigation = homeNav.sessionNavigation,
                        activeParamState = authority.activeParamState,
                        compactActiveSession = choices.compactActiveSession,
                        reviewSessionControl = choices.reviewSessionControl,
                        onSwitchServer = onSwitchServer,
                    )
                }
            }
        val palette = LocalPalette.current
        val inlineGoalQueue =
            rememberChatInlineGoalQueueOwner(
                target = target,
                port = port,
                features = port.wave2.hermesFeatures(port.api),
                onInspectDetachedProgress = { onRetryHistory(session) },
                onFollowGoalTurn = {
                    port.historyLoader.requestSessionHistory(session, force = true)
                    turnCommands.observeDirectorySession(session)
                },
            )
        val unavailableRouteRefresh =
            rememberUnavailableRouteRefreshForSession(
                target = target,
                port = port,
                turnCommands = turnCommands,
            )
        val composer =
            rememberChatComposerSlice(
                target = target,
                port = port,
                turnCommands = turnCommands,
                homeNav = homeNav,
                attachmentIntake = attachmentIntake,
                draftTargets = draftTargets,
                forkCoordinator = forkHost.coordinator,
                activeChatRuntimeSummary = authority.activeChatRuntimeSummary,
                mentionCandidates = mentionCandidates,
                mayRead = readingState.mayRead,
                hasPendingReview = hasPendingReview,
            )
        val liveMetrics =
            resolveActiveChatLiveMetrics(
                activeChatProfile = target.profile,
                primaryBot = port.profiles.directory?.defaultProfile,
                activeParamState = authority.activeParamState,
                activeContextSummary = authority.activeContextSummary,
                sprint = port.sprint,
            )
        ChatScreen(
            p = palette,
            session = session,
            access = readingState.sessionAccess,
            history = readingState.historyPaging,
            turns =
                buildChatTurnActions(
                    target = target,
                    port = port,
                    turnCommands = turnCommands,
                    parity = parity,
                    slashHandle = slashHandle,
                    onRetryHistory = onRetryHistory,
                    onRefreshUnavailableRoute = unavailableRouteRefresh,
                    recoveryActions = recoveryActions,
                ),
            composer = composer,
            modifier = modifier,
            choices = buildChatChoiceCardActions(target, turnCommands, port.groups),
            voice =
                VoiceDictationSlice(
                    voiceAction = draftTargets.voiceAction,
                    voiceState = port.wave2.voiceState,
                    onCancelVoiceRecording = port.wave2::cancelVoiceRecording,
                    onFinishVoiceRecording = port.wave2::finishVoiceRecording,
                    onUpdateVoiceSlideToCancel = port.wave2::updateVoiceSlideToCancel,
                    onRetryVoiceTranscribe = port.wave2::retryVoiceTranscribe,
                    onDiscardVoiceFailed = port.wave2::discardVoiceFailed,
                ),
            slash =
                buildChatSlashSlice(
                    target = target,
                    port = port,
                    turnCommands = turnCommands,
                    homeNav = homeNav,
                    slashHandle = slashHandle,
                    openAgentsDestination = splitChrome.openAgentsDestination,
                    openTitleRenameOrNotice = openTitleRenameOrNotice,
                    sidePanel = splitChrome.sidePanel,
                    transcriptTools = readingSession.transcriptTools,
                    reviewSessionControl = choices.reviewSessionControl,
                    hasPendingReview = hasPendingReview,
                    isImporting = attachmentIntake::isImporting,
                ),
            rewind =
                buildChatRewindSlice(
                    target = target,
                    authoritativeHistoryCurrent = authority.authoritativeHistoryCurrent,
                    pendingRewrite = slashHandle.pendingRewrite,
                    rewindActions = rewindActions,
                    regeneratingSessionKey = port.sprint.regeneratingSessionKey,
                ),
            group =
                buildChatGroupSlice(
                    target = target,
                    port = port,
                    turnCommands = turnCommands,
                    palette = palette,
                    mayRead = readingState.mayRead,
                    sharing = readingState.sharing,
                    accountLibrary = accountLibrary,
                    inboxState = homeNav.inboxState,
                    sessionNavigation = homeNav.sessionNavigation,
                    openMemberApproval = groupOwner.openMemberApproval,
                    showMeeting = groupOwner.showMeeting,
                ),
            transcript =
                buildChatTranscriptToolsSlice(
                    target = target,
                    transcriptTools = readingSession.transcriptTools,
                    sharing = readingState.sharing,
                    timelineReading = readingSession.timelineReading,
                    inboxState = homeNav.inboxState,
                    parity = parity,
                ),
            branching =
                buildChatBranchSlice(
                    forkAction = forkHost.forkAction,
                    forkCoordinator = forkHost.coordinator,
                    forkContext = forkHost.forkContext,
                    authoritativeHistoryCurrent = authority.authoritativeHistoryCurrent,
                    parity = parity,
                ),
            controls =
                buildChatStatusAndControlsSlice(
                    target = target,
                    port = sessionControlPort,
                    choices = choices,
                    authority = authority,
                    sidePanel = splitChrome.sidePanel,
                    parity = parity,
                    liveMetrics = liveMetrics,
                ),
            liveTasks = rememberChatInlineTasksSlice(target, port, homeNav),
            reactions =
                buildChatReactionsSlice(
                    target = target,
                    wave2 = port.wave2,
                    taskAccess = port.taskAccess,
                    handle401 = port::onUnauthorized,
                ),
            queueControls = inlineGoalQueue.queueControlsSlice(),
            accounts =
                buildChatSurfaceAccountsSlice(
                    target = target,
                    dashboardAccount = port.dashboardAccount,
                    mayRead = readingState.mayRead,
                    groups = port.groups,
                    libraryActions = homeNav.libraryActions(),
                    linkPreviews = readingSession.linkPreviews,
                ),
        )
    }
    ChatSessionChoicesOverlaysHost(
        target = target,
        port = sessionControlPort,
        choices = choices,
        authority = authority,
    )
}
