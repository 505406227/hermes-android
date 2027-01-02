package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier

@Composable
internal fun ChatConversationBodyHost(
    chatPrep: RootActiveChatPrep,
    choices: RootChatChoicesHandle,
    draftTargets: ChatDraftTargets,
    splitChrome: ChatSplitChromeState,
    openTitleRenameOrNotice: (ComposerCommand, () -> Boolean) -> Unit,
    port: ChatInputTaskPort,
    sessionControlPort: ChatSessionControlPort,
    turnCommands: RootTurnCommands,
    homeNav: RootHomeNavigationOwner,
    readingState: ChatReadingSurfaceState,
    accountLibrary: AccountLibrary,
    feedController: RootMessageFeedController,
    resultCoordinator: RootResultAndInboxCoordinator,
    forkHost: RootForkHost,
    groupOwner: RootGroupWorkgroupOwner,
    hasPendingReview: () -> Boolean,
    onSwitchServer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val target = chatPrep.target
    val authority = chatPrep.authority
    val readingSession = chatPrep.readingSession
    val webDraft = chatPrep.webDraft
    val attachmentIntake = port.attachmentIntake
    val approvalJobSelections =
        LocalApprovalJobSelectionStore.current
            ?: remember(port.accountKey, port.state.authGeneration) { ApprovalJobSelectionStore() }
    val onRetryHistory: (SessionState) -> Unit = readingState.retryHistory
    val session = target.session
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
                        onRetryHistory = { readingState.retryHistory(session) },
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
                onInspectDetachedProgress = { readingState.retryHistory(session) },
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
