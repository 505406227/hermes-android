package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle

@Stable
internal class ChatDraftTargets(
    val destination: ReferenceTarget?,
    val referenceControls: ConversationReferences,
    val voiceAction: VoiceCaptureAction?,
)

@Composable
internal fun rememberChatDraftTargets(
    target: ActiveChatSessionTarget,
    port: ChatInputTaskPort,
    homeNav: RootHomeNavigationOwner,
    lifecycle: Lifecycle,
    attachmentIntake: AttachmentIntake,
    turnCommands: RootTurnCommands,
): ChatDraftTargets {
    val (destination, referenceControls) =
        rememberBoundConversationReferences(
            target = target,
            port = port,
            navigation = homeNav.navigation,
            sessionNavigation = homeNav.sessionNavigation,
        )
    val voiceAction =
        rememberBoundVoiceInput(
            target = target,
            port = port,
            lifecycle = lifecycle,
            navigation = homeNav.navigation,
            drawerOpen = homeNav.drawer.isOpen,
            attachmentIntake = attachmentIntake,
            turnCommands = turnCommands,
        )
    return remember(destination, referenceControls, voiceAction) {
        ChatDraftTargets(
            destination = destination,
            referenceControls = referenceControls,
            voiceAction = voiceAction,
        )
    }
}

@Composable
internal fun ChatConversationBodyHost(
    chrome: ChatTopBarAndSplitChromeState,
    port: ChatInputTaskPort,
    sessionControlPort: ChatSessionControlPort,
    turnCommands: RootTurnCommands,
    homeNav: RootHomeNavigationOwner,
    readingState: ChatReadingSurfaceState,
    readingSession: RootReadingSession,
    attachmentIntake: AttachmentIntake,
    accountLibrary: AccountLibrary,
    feedController: RootMessageFeedController,
    resultCoordinator: RootResultAndInboxCoordinator,
    approvalJobSelections: ApprovalJobSelectionStore,
    webDraft: WebDraftDelivery?,
    forkAction: DirectForkAction,
    forkContext: String?,
    forkCoordinator: RootForkAndInquiryCoordinator,
    libraryActions: LibraryActions?,
    hasPendingReview: () -> Boolean,
    onRetryHistory: (SessionState) -> Unit,
    openMemberApproval: (HostedGroupMember) -> Unit,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal?) -> Unit,
    onSwitchServer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val target = chrome.target
    val authority = chrome.authority
    val choices = chrome.choices
    val draftTargets = chrome.draftTargets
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
            availableSplitPanes = chrome.availableSplitPanes,
            sidePanel = chrome.sidePanel,
            activeSplitPane = port.wave2.splitState.activePane,
            scheduleNavigation = homeNav.scheduleNavigation,
            onOpenSubagentRequest = chrome.topBarActions.openSubagentRequest,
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
                forkCoordinator = forkCoordinator,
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
                    topBarActions = chrome.topBarActions,
                    sidePanel = chrome.sidePanel,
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
                    openMemberApproval = openMemberApproval,
                    showMeeting = showMeeting,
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
                    forkAction = forkAction,
                    forkCoordinator = forkCoordinator,
                    forkContext = forkContext,
                    authoritativeHistoryCurrent = authority.authoritativeHistoryCurrent,
                    parity = parity,
                ),
            controls =
                buildChatStatusAndControlsSlice(
                    target = target,
                    port = sessionControlPort,
                    choices = choices,
                    authority = authority,
                    sidePanel = chrome.sidePanel,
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
                    libraryActions = libraryActions,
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
