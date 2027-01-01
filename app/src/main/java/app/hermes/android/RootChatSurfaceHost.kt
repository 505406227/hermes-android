package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.DrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

@Composable
internal fun RootChatSurfaceHost(
    runtime: RootAccountRuntime,
    turnRuntime: RootTurnRuntime,
    activity: MainActivity,
    palette: Palette,
    session: SessionState,
    uiAuth: Int,
    activeChatProfile: String?,
    currentRoom: HostedGroupRoom?,
    currentRoomSlot: String?,
    roomProfile: String?,
    showSessionHistory: Boolean,
    showVerifiedHistory: Boolean,
    mixedForkHistory: Boolean,
    toolsEditable: Boolean,
    transcriptAvailable: Boolean,
    scheduleProfile: String?,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    drawer: DrawerState,
    parity: ParityRootState,
    searchState: RootSearchNavigationState,
    searchHost: RootSearchNavigationHost,
    inboxState: RootResultAndInboxState,
    groupWorkgroup: GroupAndWorkgroupState,
    displaySettings: TranscriptDisplaySettings,
    approvalJobSelections: ApprovalJobSelectionStore,
    sharedContent: SharedContentInbox?,
    firstQuestionUi: FirstQuestionPlacementUi,
    attachmentIntake: AttachmentIntake,
    webDraft: WebDraftDelivery?,
    mobileActions: MobileActionChat?,
    libraryActions: LibraryActions,
    choicesState: RootChatChoicesState,
    controlSync: RootChatControlSync,
    timelineReading: TimelineReading,
    linkPreviews: SessionLinkPreviews?,
    transcriptTools: TranscriptToolController,
    resultAccess: RootResultAndInboxAccess,
    resultCoordinator: RootResultAndInboxCoordinator,
    forkAction: DirectForkAction,
    forkContext: String?,
    forkCoordinator: RootForkAndInquiryCoordinator,
    homeNav: RootHomeNavigationOwner,
    sessionNavigation: SessionNavigationCoordinator,
    feedController: RootMessageFeedController,
    handoffHost: RootForegroundHandoffHost,
    openSidebar: () -> Unit,
    hasPendingReview: () -> Boolean,
    localSnapshot: (SessionState) -> UnreadSnapshot,
    revealDestinationChat: () -> Unit,
    revealQuestion: (TimelineLocation?) -> Unit,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal?) -> Unit,
    openMemberApproval: (HostedGroupMember) -> Unit,
    onSwitchServer: () -> Unit,
    pendingGroupBanner: @Composable () -> Unit,
) {
    with(runtime) {
        val netRoute = networkRoute
        val verifiedRoutes = access.verifiedRoutes
        val turnCommands = turnRuntime.commands
        val coldStartRestore = turnRuntime.coldStartRestore

        val keyboardOwner = taskAccess.locate(session)
        val shortcutLocale by rememberUpdatedState(LocalHermesLocale.current)
        val authorizedBotPairs = authorizedBotPairs(verifiedRoutes, profiles.summaries)
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .hermesExternalKeyboardShortcuts(
                    onAction = { action ->
                        handleChatExternalShortcut(
                            action = action,
                            context = activity,
                            shortcutLocale = shortcutLocale,
                            state = state,
                            session = session,
                            uiAuth = uiAuth,
                            minimal = minimal,
                            drawerOpen = drawer.isOpen,
                            hasPendingReview = hasPendingReview(),
                            chatOwnsKeyboard = homeNav.chatOwnsKeyboard(uiAuth, session, hasPendingReview),
                            authorizedBots = authorizedBotPairs,
                            profiles = profiles,
                            parity = parity,
                            taskAccess = taskAccess,
                            navigation = navigation,
                            transcriptTools = transcriptTools,
                            onCloseDrawer = { scope.launch { drawer.close() } },
                            onToggleSidebar = { homeNav.toggleSidebar(openSidebar) },
                            onNewChat = sessionNavigation::newChat,
                            onOpenSettings = { homeNav.navigateTab(HomeTab.Management) },
                            onOpenBotDraft = { target, auth -> sessionNavigation.openBotDraft(target, auth) },
                            inStandardMode = homeNav::inStandardMode,
                        )
                    },
                ),
        ) {
            val chatHeight = maxHeight
            val authority =
                resolveChatSessionAuthority(
                    session = session,
                    activeChatProfile = activeChatProfile,
                    currentRoom = currentRoom,
                    uiAuth = uiAuth,
                    showSessionHistory = showSessionHistory,
                    showVerifiedHistory = showVerifiedHistory,
                    networkOnline = netRoute.networkOnline,
                    networkRestricted = netRoute.networkRestricted,
                    profiles = profiles,
                    chatContracts = chatContracts,
                    capabilitySnapshots = capabilitySnapshots,
                    sprint = sprint,
                    taskAccess = taskAccess,
                    historyLoader = historyLoader,
                    access = access,
                )
            val activeChatRuntimeSummary = authority.activeChatRuntimeSummary
            val isPrivateAuthority = authority.isPrivateAuthority
            val authoritativeHistoryCurrent = authority.authoritativeHistoryCurrent
            val activeParamState = authority.activeParamState
            val activeContextSummary = authority.activeContextSummary
            val chatTarget =
                remember(
                    state,
                    session,
                    uiAuth,
                    activeChatProfile,
                    currentRoom,
                    minimal,
                    showVerifiedHistory,
                    showSessionHistory,
                    isPrivateAuthority,
                    access,
                    historyLoader,
                ) {
                    ActiveChatSessionTarget(
                        state = state,
                        session = session,
                        capturedAuth = uiAuth,
                        profile = activeChatProfile,
                        room = currentRoom,
                        minimal = minimal,
                        showVerifiedHistory = showVerifiedHistory,
                        showSessionHistory = showSessionHistory,
                        isPrivateAuthority = isPrivateAuthority,
                        access = access,
                        crossesForkBoundary = historyLoader::crossesForkBoundary,
                    )
                }
            val splitAvailability =
                rememberSplitWorkspaceAvailability(
                    target = chatTarget,
                    maxWidthDp = maxWidth.value,
                    maxHeightDp = chatHeight.value,
                    chatContracts = chatContracts,
                    wave2 = wave2,
                    handle401 = lifecycle::handle401,
                )
            val availableSplitPanes = splitAvailability.availablePanes
            val splitSubagentRoster =
                visibleSplitSubagentRoster(
                    sprint = sprint,
                    taskAccess = taskAccess,
                    profile = activeChatProfile,
                    session = session,
                )
            val canInviteGroup = session === state.composer && currentRoom?.created != true && !session.groupSending
            val canViewGroup = currentRoom?.created == true
            val openInviteGroup: () -> Unit = {
                showMeeting(
                    WorkgroupOrigin(
                        "manual:$currentRoomSlot",
                        roomProfile,
                        excerpt = session.input,
                        localFiles = session.draftAttachments,
                    ),
                    null,
                )
            }
            val currentGroupManage = groups.manageCapabilitiesIfVisible(currentRoom, access::canDisplayProfile)
            val currentGroupWorking = currentRoom?.let { groups.history(it).working } == true
            val (destination, referenceControls) =
                rememberBoundConversationReferences(
                    target = chatTarget,
                    referenceAccess = referenceAccess,
                    state = state,
                    toolsEditable = toolsEditable,
                    chatContracts = chatContracts,
                    navigation = navigation,
                    taskAccess = taskAccess,
                    sessionNavigation = sessionNavigation,
                    handle401 = lifecycle::handle401,
                )
            val structuredActions =
                buildRootStructuredActions(
                    target = chatTarget,
                    state = state,
                    toolsEditable = toolsEditable,
                    forkContext = forkContext,
                    canInviteGroup = canInviteGroup,
                    canViewGroup = canViewGroup,
                    groupManage = currentGroupManage,
                    destination = destination,
                    referenceControls = referenceControls,
                    transcriptTools = transcriptTools,
                    forkCoordinator = forkCoordinator,
                    groupWorkgroup = groupWorkgroup,
                    taskAccess = taskAccess,
                    openInviteGroup = openInviteGroup,
                )
            val choices =
                rememberRootChatSessionChoicesHost(
                    target = chatTarget,
                    choicesState = choicesState,
                    state = state,
                    authority = authority,
                    activeRuntimeIssue = activeChatProfile?.let { capabilitySnapshots[it]?.runtimeIssue },
                    pendingChoice = controlSync.pendingChoice,
                    networkRevision = netRoute.networkRevision,
                    features = wave2.hermesFeatures(api),
                    sprint = sprint,
                    profiles = profiles,
                    parity = parity,
                    taskAccess = taskAccess,
                    botPreferences = botPreferences,
                    navigation = navigation,
                    historyLoader = historyLoader,
                    directoryPolling = directoryPolling,
                    recheckModelChoices = controlSync.recheckModelChoices,
                    requestExplicitControlAttach = controlSync.requestExplicitControlAttach,
                    handle401 = lifecycle::handle401,
                )
            val sessionChoices = choices.sessionChoices
            val openModelParameters = choices.openModelParameters
            val openContextUsage = choices.openContextUsage
            val compactActiveSession = choices.compactActiveSession
            val reviewSessionControl = choices.reviewSessionControl
            ObserveWave2SessionArtifacts(
                target = chatTarget,
                api = api,
                wave2 = wave2,
                parity = parity,
                taskAccess = taskAccess,
                historyLoader = historyLoader,
            )
            val mentionCandidates = rememberBotMentionCandidates(verifiedRoutes, profiles.summaries, currentRoom)
            val handoffProfile =
                activeChatProfile?.takeIf {
                    !minimal && isPrivateAuthority && session.botProfile == it && !session.sessionId.isNullOrBlank()
                }
            val sendFromComposer: (String) -> Unit = { text ->
                turnCommands.send(session, text, fromEditor = true, rememberInput = true)
            }
            val startVoiceForCurrentSession =
                rememberBoundVoiceInput(
                    target = chatTarget,
                    lifecycle = activity.lifecycle,
                    foregroundReplies = foregroundReplies,
                    state = state,
                    profiles = profiles,
                    wave2 = wave2,
                    navigation = navigation,
                    drawerOpen = drawer.isOpen,
                    attachmentIntake = attachmentIntake,
                    turnCommands = turnCommands,
                    handle401 = lifecycle::handle401,
                )
            val controlTarget = taskAccess.locate(session)
            val visibleChatTitle =
                currentRoom?.name
                    ?: session.visiblePrivateTitle(showVerifiedHistory, LocalResources.current)

            fun currentChatItem(): SessionSidebarItem? =
                resolveCurrentChatSidebarItem(
                    target = chatTarget,
                    state = state,
                    menuRevision = session.accessRevision,
                    routes = access.routes,
                    profiles = profiles,
                    directoryRouter = directoryRouter,
                    taskAccess = taskAccess,
                    editRows = feedController.editRows,
                )
            ChatSplitPanelOwner(
                scheduleNavigation = scheduleNavigation,
                panel =
                    buildChatSidePanelConfig(
                        target = chatTarget,
                        availableSplitPanes = availableSplitPanes,
                        activeContextSummary = activeContextSummary,
                        controlRoute = taskAccess.routeEpoch,
                        controlTarget = controlTarget,
                        compactActiveSession = compactActiveSession,
                        workspaceOpen = navigation.workspace != null,
                        drawer = drawer,
                        transcriptOpen = transcriptTools.isOpen,
                        sprint = sprint,
                        wave2 = wave2,
                        taskAccess = taskAccess,
                        botPreferences = botPreferences,
                        navigation = navigation,
                        onOpenUsageAnalytics = { parity.openRoute(ParityRoute.Analytics) },
                        onOpenCommandCenter = { parity.openRoute(ParityRoute.CommandCenter) },
                        handle401 = lifecycle::handle401,
                    ),
                split =
                    buildSplitLayoutState(
                        accountKey = accountKey,
                        activeChatProfile = activeChatProfile,
                        uiAuth = uiAuth,
                        availableSplitPanes = availableSplitPanes,
                        verifiedRoutes = verifiedRoutes,
                        splitSubagentRoster = splitSubagentRoster,
                        wave2 = wave2,
                        sprint = sprint,
                        accountLibrary = accountLibrary,
                    ),
                backEnabled = navigation.workspace == null && !drawer.isOpen && !transcriptTools.isOpen,
                secondaryPane = { pane, subagentRequest, consumeSubagentRequest, closePane ->
                    SplitSecondaryPaneOwner(
                        target = chatTarget,
                        pane = pane,
                        subagentRequest = subagentRequest,
                        consumeSubagentRequest = consumeSubagentRequest,
                        closePane = closePane,
                        api = api,
                        accountKey = accountKey,
                        state = state,
                        primaryBot = primaryBot,
                        scheduleProfile = scheduleProfile,
                        verifiedRoutes = verifiedRoutes,
                        authorizedBotPairs = authorizedBotPairs,
                        groups = groups,
                        activeParamState = activeParamState,
                        activeContextSummary = activeContextSummary,
                        controlTarget = controlTarget,
                        drawer = drawer,
                        profiles = profiles,
                        sprint = sprint,
                        wave2 = wave2,
                        workspaces = workspaces,
                        scheduledDrafts = scheduledDrafts,
                        accountLibrary = accountLibrary,
                        libraryActions = libraryActions,
                        directoryPolling = directoryPolling,
                        historyLoader = historyLoader,
                        taskAccess = taskAccess,
                        sessionNavigation = sessionNavigation,
                        scheduleNavigation = scheduleNavigation,
                        subagentControlClient = subagentControlClient,
                        canChangeTab = homeNav::canChangeTab,
                        addKanbanQuote = homeNav::addKanbanQuote,
                        openScheduledInquiry = forkCoordinator::openScheduledInquiry,
                        handle401 = lifecycle::handle401,
                    )
                },
            ) { sidePanel, panelVisible, splitActions ->
                ChatTopBarOwner(
                    session = session,
                    uiAuth = uiAuth,
                    roomKey = currentRoom?.key,
                    titleUi =
                        resolveChatTopBarTitleState(
                            target = chatTarget,
                            currentInstanceName = feedController.currentInstanceName,
                            currentGroupWorking = currentGroupWorking,
                            compactHeight = splitAvailability.compactHeight,
                            visibleChatTitle = visibleChatTitle,
                            profiles = profiles,
                            groups = groups,
                            state = state,
                            directoryRouter = directoryRouter,
                            observationCoordinator = observationCoordinator,
                            taskSnapshot = resultAccess.taskSnapshot,
                            taskAccess = taskAccess,
                            onOpenBotQuickPanel = { bot ->
                                parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(bot))
                            },
                        ),
                    rename =
                        ChatRenameActions(
                            currentItem = ::currentChatItem,
                            mutations = feedController.sidebarMutations,
                            avatarGrant = profiles::avatarGrant,
                            canChat = access::canChat,
                            canShowInlineRename = currentRoom == null && showVerifiedHistory,
                        ),
                    overflow =
                        ChatOverflowActions(
                            onNewChat = sessionNavigation::newChat,
                            onDirectory = homeNav::openDirectory,
                            onRecents = openSidebar,
                            onNavigateTab = homeNav::navigateTab,
                            actions = structuredActions,
                            organization = organization,
                            forkChildKeys = feedController.archivedForkChildKeys,
                            displaySettings = displaySettings,
                            parameterState = activeParamState,
                            onOpenModelParameters = openModelParameters,
                            contextSummary = activeContextSummary,
                            onOpenContextUsage = openContextUsage,
                            rememberBubbleAction =
                                buildPrivateChatBubbleActionProvider(
                                    target = chatTarget,
                                    activity = activity,
                                    state = state,
                                    dashboardAccount = dashboardAccount,
                                    botPreferences = botPreferences,
                                    groups = groups,
                                    turnCommands = turnCommands,
                                    resultAccess = resultAccess,
                                    localSnapshot = localSnapshot,
                                    switchTo = sessionNavigation::switchTo,
                                    revealDestinationChat = revealDestinationChat,
                                ),
                            toolsSheetExtras = { dismiss ->
                                ChatSessionToolsExtras(
                                    target = chatTarget,
                                    roomReview = resultAccess.roomResultReview(),
                                    resultEntries = resultAccess.resultEntries,
                                    onShowResult = resultCoordinator::showResultDetails,
                                    privateChatReview = resultAccess.privateChatReview(),
                                    editable = access.canEditTarget(session),
                                    allowOpen = { chatTarget.isCurrent() },
                                    onOpenOverlay = parity::openChatOverlay,
                                    onOpenRoute = parity::openRoute,
                                    dismiss = dismiss,
                                )
                            },
                        ),
                    nav =
                        ChatTopBarNav(
                            openSidebar = openSidebar,
                            openSearch = homeNav::openSearch,
                            onBackToMessages =
                                resolveChatBackToMessagesAction(
                                    splitActive = wave2.splitState.activePane != null,
                                    scheduleNavigation = scheduleNavigation,
                                    closeSplit = wave2::closeSplit,
                                    canReturnFromChat = navigation.canReturnFromChat(minimal),
                                    backToMessages = homeNav::backToMessages,
                                ),
                            searchController = parity.commandPaletteController,
                        ),
                    transcriptTools = transcriptTools,
                    splitToggle =
                        buildSplitToggleState(
                            wave2 = wave2,
                            scheduleNavigation = scheduleNavigation,
                            splitWindowAllowed = splitAvailability.windowAllowed,
                            availableSplitPanes = availableSplitPanes,
                        ),
                    splitActions = splitActions,
                    banner = {
                        FirstQuestionBannerHost(
                            placement = firstQuestionUi.host,
                            sharedContent = sharedContent,
                            visible = firstQuestionUi.inline,
                            direct = firstQuestionUi.direct,
                            shareLocale = firstQuestionUi.shareLocale,
                            accountLabel = firstQuestionUi::shareAccountLabel,
                            session = session,
                            state = state,
                            canPlace = firstQuestionUi::canPlace,
                        )
                    },
                ) { topBarActions ->
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        Column(Modifier.fillMaxSize()) {
                            val weighted = Modifier.weight(1f)
                            MinimalPendingGroupBanner(minimal, chatHeight, session.live != null, pendingGroupBanner)
                            val resumeComposerQueue by rememberUpdatedState<
                                (SessionState, QueuedPrompt) -> Unit,
                            > { target, head ->
                                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                                    turnCommands.dispatchQueued(
                                        s = target,
                                        item = head,
                                    )
                                }
                            }
                            // key 保证切换会话时滚动位置、打字机、跟随状态整套重建
                            SessionDeliveryHost(
                                session = session,
                                room = currentRoom,
                                isDenied =
                                    currentRoom == null &&
                                        !session.placeholderSid &&
                                        session.sessionId != null &&
                                        access.isSessionDenied(session),
                                deniedContent = {
                                    Column(weighted.fillMaxWidth(), verticalArrangement = Arrangement.Center) {
                                        RootConversationRecheckHost(
                                            current = session,
                                            state = state,
                                            api = api,
                                            profiles = profiles,
                                            accountKey = accountKey,
                                            sprint = sprint,
                                            personalAccess = personalAccess,
                                            persistence = persistence,
                                            directoryOwner = directoryOwner,
                                            canListSessions = access::canListSessions,
                                            onUnauthorized = lifecycle::handle401,
                                            onOpenTarget = { target ->
                                                sessionNavigation.openLocalEntry(
                                                    ConversationReads.Entry(target, localSnapshot(target)),
                                                )
                                            },
                                        )
                                    }
                                },
                            ) {
                                val readingGate =
                                    rememberChatReadingGate(
                                        target = chatTarget,
                                        panelVisible = panelVisible,
                                        navigation = navigation,
                                        parity = parity,
                                        multiSelectDeleteMode = navigation.settingsOrigin?.selecting == true,
                                        scheduleNavigation = scheduleNavigation,
                                        inboxState = inboxState,
                                        hasPendingReview = hasPendingReview,
                                        referenceControls = referenceControls,
                                        drawer = drawer,
                                        wave2 = wave2,
                                    )
                                val mayRead = readingGate.mayRead
                                ChatForegroundMobileBanners(
                                    target = chatTarget,
                                    api = api,
                                    dashboardAccount = dashboardAccount,
                                    readingGate = readingGate,
                                    mobileActions = mobileActions,
                                    mobileHandoffs = handoffHost.mobileHandoffs,
                                    feedController = feedController,
                                    resultCoordinator = resultCoordinator,
                                    parity = parity,
                                    state = state,
                                    navigation = navigation,
                                    inboxState = inboxState,
                                    handoffAccountReady = handoffHost::accountReady,
                                    handoffPrivateChat = handoffHost::privateChat,
                                    canShowHandoff = handoffHost::canShow,
                                    recoverHandoff = handoffHost::recover,
                                )
                                val onConversationDisplayed: @Composable (Boolean) -> Unit = { visible ->
                                    BindChatConversationDisplayed(
                                        target = chatTarget,
                                        visible = visible,
                                        readingGate = readingGate,
                                        activity = activity,
                                        api = api,
                                        dashboardAccount = dashboardAccount,
                                        accountKey = accountKey,
                                        resultInbox = resultInbox,
                                        resultAccess = resultAccess,
                                        groups = groups,
                                    )
                                }
                                val sharing =
                                    buildTranscriptSharing(
                                        target = chatTarget,
                                        transcriptAvailable = transcriptAvailable,
                                        mayRead = mayRead,
                                        state = state,
                                        api = api,
                                        groups = groups,
                                        taskAccess = taskAccess,
                                        accountLibrary = accountLibrary,
                                        sprint = sprint,
                                        transcriptTools = transcriptTools,
                                    )
                                val sessionKeys =
                                    resolveActiveChatSessionKeys(
                                        target = chatTarget,
                                        mayRead = mayRead,
                                        directoryRouter = directoryRouter,
                                    )
                                ObserveTimelineProgressiveLoad(
                                    timelineReading = timelineReading,
                                    historySessionId = session.historySessionId,
                                    mayRead = mayRead,
                                    currentRoom = currentRoom,
                                )
                                ParityChatInlineBanners(
                                    parity = parity,
                                    api = api,
                                    dashboardAccount = dashboardAccount,
                                    activeProfile = activeChatProfile ?: primaryBot,
                                    session = session,
                                    commandCenterSnapshot = resultAccess.taskSnapshot,
                                    onRequestStop = { item -> parity.chooseStop(session, item.source.location, item) },
                                    minimal = minimal,
                                    onJumpToCommandCenterItem = { item ->
                                        item.source.result?.let(resultCoordinator::showResultDetails)
                                            ?: resultCoordinator.reviewTask(item)
                                    },
                                )
                                ObserveHistoryErrorRecovery(
                                    historyError = session.historyError,
                                    session = session,
                                    parity = parity,
                                    taskAccess = taskAccess,
                                    api = api,
                                    accountKey = accountKey,
                                )
                                val activeChatLiveMetrics =
                                    resolveActiveChatLiveMetrics(
                                        activeChatProfile = activeChatProfile,
                                        primaryBot = primaryBot,
                                        activeParamState = activeParamState,
                                        activeContextSummary = activeContextSummary,
                                        sprint = sprint,
                                    )
                                val slashHandle =
                                    rememberRootChatSlashAndReplyHost(
                                        target = chatTarget,
                                        authoritativeHistoryCurrent = authoritativeHistoryCurrent,
                                        sessionChoices = sessionChoices,
                                        activeParamState = activeParamState,
                                        privateIssue = authority.privateIssue,
                                        openContextUsage = openContextUsage,
                                        handoffProfile = handoffProfile,
                                        runtimeCapabilities = activeChatRuntimeSummary?.capabilities.orEmpty(),
                                        sprint = sprint,
                                        taskAccess = taskAccess,
                                        parity = parity,
                                        navigation = navigation,
                                        mayReadNow = readingGate.mayReadNow,
                                    )
                                val retainsReplyTarget = slashHandle.retainsReplyTarget
                                val replyVisible = slashHandle.replyVisible
                                val mayReply = slashHandle.mayReply
                                val rewindActions =
                                    rememberRootChatRewindActions(
                                        target = chatTarget,
                                        state = state,
                                        authoritativeHistoryCurrent = authoritativeHistoryCurrent,
                                        expectedHistoryFingerprint = authority.currentHistoryFingerprint,
                                        commandRoute = slashHandle.commandRoute,
                                        stillPendingRewrite = slashHandle.stillPendingRewrite,
                                        sprint = sprint,
                                        taskAccess = taskAccess,
                                        historyLoader = historyLoader,
                                        attachmentStore = attachmentStore,
                                        supportsStructuredReply = { prof ->
                                            chatContracts[prof] == NativeChatContract.SessionAuthority &&
                                                wave2.hermesFeatures(api).structuredReply
                                        },
                                        onApplyLocalRewind = { targetId, newHeadId ->
                                            turnCommands.applyLocalRewind(session, targetId, newHeadId)
                                        },
                                        onSubmitRewoundTurn = { subId, draft, submitFiles, reply ->
                                            turnCommands.submitRewoundTurn(session, subId, draft, submitFiles, reply)
                                        },
                                        handle401 = lifecycle::handle401,
                                    )
                                val readChild =
                                    buildSubagentReader(
                                        target = chatTarget,
                                        availableSplitPanes = availableSplitPanes,
                                        sidePanel = sidePanel,
                                        activeSplitPane = wave2.splitState.activePane,
                                        scheduleNavigation = scheduleNavigation,
                                        onOpenSubagentRequest = topBarActions.openSubagentRequest,
                                    )
                                CompositionLocalProvider(
                                    LocalShelfForkKeys provides feedController.archivedForkChildKeys,
                                    LocalSubagentReader provides readChild,
                                    LocalPromptGuard provides mayReply,
                                    LocalComposerHistory provides access.inputHistoryFor(session),
                                    LocalCapabilityManagementClient provides parity.capabilityClient,
                                    LocalMemoryEditorClient provides parity.memoryClient,
                                    LocalWebPreviewHost provides parity.webPreviewHost,
                                    LocalWebDraft provides webDraft,
                                    LocalAgentDistributionClient provides agentDistributionClient,
                                    LocalBotProfileClient provides botProfileClient,
                                    LocalSubagentControlClient provides subagentControlClient,
                                    LocalAgentQuickPanelActions provides resultCoordinator.agentActions,
                                    LocalApprovalJobSelectionStore provides approvalJobSelections,
                                    LocalApprovalReviewContext provides
                                        ApprovalReviewContext(
                                            botName = activeChatProfile,
                                            botProfile = activeChatProfile,
                                            sessionLabel = session.title?.takeIf(String::isNotBlank),
                                            sessionId = session.sessionId,
                                            accountKey = accountKey,
                                        ),
                                    LocalNativeApprovalWithReason provides { turn, part, choice, reason ->
                                        answerNativeApproval(
                                            scope,
                                            session,
                                            turn,
                                            part,
                                            choice,
                                            reason,
                                            isPresented = replyVisible,
                                            allowed = retainsReplyTarget,
                                        )
                                    },
                                    LocalNativeApprovalWithInclude provides { turn, part, choice, reason, include ->
                                        answerNativeApproval(
                                            scope,
                                            session,
                                            turn,
                                            part,
                                            choice,
                                            reason,
                                            include,
                                            isPresented = replyVisible,
                                            allowed = retainsReplyTarget,
                                        )
                                    },
                                ) {
                                    val recovery = parity.errorRecoveryController.recoveries.ticket(session, taskAccess)
                                    val inlineGoalQueue =
                                        rememberChatInlineGoalQueueOwner(
                                            target = chatTarget,
                                            sprint = sprint,
                                            prefs = prefs,
                                            taskAccess = taskAccess,
                                            observationCoordinator = observationCoordinator,
                                            features = wave2.hermesFeatures(api),
                                            onUnauthorized = lifecycle::handle401,
                                            onInspectDetachedProgress = { coldStartRestore.retryHistory(session) },
                                            onFollowGoalTurn = {
                                                historyLoader.requestSessionHistory(session, force = true)
                                                turnCommands.observeDirectorySession(session)
                                            },
                                            scope = scope,
                                        )
                                    val unavailableRouteRefresh =
                                        rememberUnavailableRouteRefreshForSession(
                                            target = chatTarget,
                                            api = api,
                                            profiles = profiles,
                                            sprint = sprint,
                                            taskAccess = taskAccess,
                                            scope = scope,
                                            retryLast = turnCommands::retryLast,
                                            handle401 = lifecycle::handle401,
                                        )
                                    ChatScreen(
                                        p = palette,
                                        session = session,
                                        access =
                                            buildChatSessionAccess(
                                                target = chatTarget,
                                                hint = state.hint,
                                                mixedForkHistory = mixedForkHistory,
                                                directoryVerified = profiles.directoryVerified,
                                                defaultProfile = profiles.directory?.defaultProfile,
                                                groups = groups,
                                                onDeviceEngine = api.phone != null,
                                                availableHeight = chatHeight,
                                            ),
                                        history =
                                            buildChatHistoryPaging(
                                                target = chatTarget,
                                                loadScope = state.appScope,
                                                historyLoader = historyLoader,
                                                taskAccess = taskAccess,
                                                searchState = searchState,
                                                inboxState = inboxState,
                                                markers = markers,
                                                mayRead = mayRead,
                                                navigation = navigation,
                                                sessionKeys = sessionKeys,
                                                resultEntries = resultAccess.resultEntries,
                                                resultInbox = resultInbox,
                                                displayChoice = displaySettings.choice,
                                                onRetryHistory = coldStartRestore::retryHistory,
                                                onConversationDisplayed = onConversationDisplayed,
                                                messageAttachments = { msg -> sprint.messageAttachmentsFor(session, msg) },
                                            ),
                                        turns =
                                            buildChatTurnActions(
                                                target = chatTarget,
                                                state = state,
                                                api = api,
                                                taskAccess = taskAccess,
                                                sprint = sprint,
                                                parity = parity,
                                                wave2 = wave2,
                                                artifactReconciler = artifactReconciler,
                                                runningInput = botPreferences.runningInput(),
                                                onRefreshUnavailableRoute = unavailableRouteRefresh,
                                                recoveryActions =
                                                    chatRecoveryActionsOrNull(
                                                        target = chatTarget,
                                                        recovery = recovery,
                                                        parity = parity,
                                                        taskAccess = taskAccess,
                                                        navigation = navigation,
                                                        isWorkspaceOpen = { navigation.workspace != null },
                                                        sprint = sprint,
                                                        activeParamState = activeParamState,
                                                        compactActiveSession = compactActiveSession,
                                                        reviewSessionControl = reviewSessionControl,
                                                        onRetryHistory = { coldStartRestore.retryHistory(session) },
                                                        onRetryLast = { turnCommands.retryLast(session) },
                                                        onChangedDirectory = { directoryPolling.changed(it) },
                                                        onSwitchServer = onSwitchServer,
                                                        onOpenBotDraft = { target, auth ->
                                                            sessionNavigation.openBotDraft(target, auth)
                                                        },
                                                    ),
                                                onSend = sendFromComposer,
                                                onStop = { turnCommands.stop(session, it) },
                                                onRetryLastIfActionable = { loc, s, req ->
                                                    turnCommands.retryLastIfActionable(taskAccess, loc, s, req)
                                                },
                                                onInspectInterrupted = { s, turn, manual ->
                                                    turnCommands.inspectInterrupted(s, turn, manual = manual)
                                                },
                                                onRetryHistory = coldStartRestore::retryHistory,
                                                onObserveDirectorySession = turnCommands::observeDirectorySession,
                                                onConnectNative = { s, t, allow ->
                                                    turnCommands.connectNative(
                                                        s,
                                                        t,
                                                        retrySubmission = false,
                                                        allowTakeover = allow,
                                                    )
                                                },
                                                onSettled = { turnCommands.commitTurn(session, it) },
                                                onTogglePart = { row, index ->
                                                    turnCommands.toggleTimelinePart(session, row, index)
                                                },
                                                onApproval = { turn, part, choice ->
                                                    answerNativeApproval(
                                                        scope,
                                                        session,
                                                        turn,
                                                        part,
                                                        choice,
                                                        isPresented = replyVisible,
                                                        allowed = retainsReplyTarget,
                                                    )
                                                },
                                                onClarify = { turn, part, skip ->
                                                    answerNativeClarification(
                                                        scope,
                                                        session,
                                                        turn,
                                                        part,
                                                        skip,
                                                        isPresented = replyVisible,
                                                        allowed = retainsReplyTarget,
                                                    )
                                                },
                                                onRequestSessionHistory = { s, force ->
                                                    historyLoader.requestSessionHistory(s, force = force)
                                                },
                                            ),
                                        composer =
                                            ChatComposerSlice(
                                                queue = session.queue,
                                                queueActions =
                                                    rememberComposerQueueActions(
                                                        state = state,
                                                        session = session,
                                                        historyLoader = historyLoader,
                                                        allowSend = { access.canChat(session.botProfile) },
                                                        onResumeComposer = { head -> resumeComposerQueue(session, head) },
                                                    ),
                                                attachmentIntake = attachmentIntake,
                                                onSendDroppedPhoto = turnCommands::sendDroppedPhoto,
                                                onQuote = { quote ->
                                                    state.current === session &&
                                                        access.canEditTarget(session) &&
                                                        session.appendToDraft(quote)
                                                },
                                                references =
                                                    referenceControls.takeIf {
                                                        currentRoom == null && showVerifiedHistory && toolsEditable
                                                    },
                                                onInsertInquiry = { request ->
                                                    forkCoordinator.insertConfirmedInquiry(request, uiAuth)
                                                },
                                                nativeActions =
                                                    rememberComposerActions(
                                                        sprint,
                                                        taskAccess,
                                                        wave2,
                                                        session,
                                                        state,
                                                        activeChatProfile,
                                                        uiAuth,
                                                        prefs,
                                                        dashboardAccount?.storage?.identity ?: accountKey,
                                                        attachmentStore,
                                                        lifecycle::handle401,
                                                        features = { wave2.hermesFeatures(api) },
                                                        canReview = {
                                                            SLASH_MEDIA_CAPABILITY in
                                                                activeChatRuntimeSummary?.capabilities.orEmpty()
                                                        },
                                                        refreshHistory = {
                                                            historyLoader.requestSessionHistory(session, force = true)
                                                        },
                                                        follow = {
                                                            historyLoader.requestSessionHistory(session, force = true)
                                                            turnCommands.observeDirectorySession(session)
                                                        },
                                                        current = {
                                                            isNativeComposerTargetCurrent(
                                                                state,
                                                                session,
                                                                access::isSessionDenied,
                                                            ) &&
                                                                access.canChat(activeChatProfile) &&
                                                                access.canEditTarget(session) &&
                                                                navigation.page == HomePage.Chat &&
                                                                navigation.workspace == null &&
                                                                !attachmentIntake.isImporting(session) &&
                                                                session.hasVerifiedWritableSource(
                                                                    state.directory,
                                                                    sprint.routinesSnapshots,
                                                                    sprint.archivedEntries.values.flatten(),
                                                                    state.knownForkLinks,
                                                                )
                                                        },
                                                        enabled =
                                                            isPrivateAuthority &&
                                                                !minimal &&
                                                                !session.sessionId.isNullOrBlank(),
                                                        guardTargetDenied = access::isSessionDenied,
                                                    ),
                                                features = wave2.hermesFeaturesForAuthority(api, isPrivateAuthority),
                                                mentionCandidates = mentionCandidates,
                                                onComposerFocusChanged = wave2::onComposerFocusChanged,
                                                keyboardOwnerCurrent = {
                                                    state.logged &&
                                                        state.authGeneration == uiAuth &&
                                                        state.current === session &&
                                                        navigation.page == HomePage.Chat &&
                                                        navigation.workspace == null &&
                                                        access.canEditTarget(session)
                                                },
                                                keyboardSubmissionAllowed = {
                                                    homeNav.chatOwnsKeyboard(uiAuth, session, hasPendingReview) &&
                                                        access.canEditTarget(session) &&
                                                        access.canChat(session.botProfile) &&
                                                        taskAccess.resolve(keyboardOwner, sameTurn = true) === session &&
                                                        !session.stale &&
                                                        currentRoom?.let(groups::canReadRoom) != false
                                                },
                                                onRewriteAsNew =
                                                    buildChatRewriteAsNewAction(
                                                        target = chatTarget,
                                                        mayRead = mayRead,
                                                        toolsEditable = toolsEditable,
                                                        groups = groups,
                                                        chatContracts = chatContracts,
                                                        scope = scope,
                                                        onSendGroup = { target, text, finishEdit ->
                                                            turnRuntime.sendGroup(
                                                                target,
                                                                text,
                                                                emptyList(),
                                                                consumeDraft = false,
                                                                finishEdit = finishEdit,
                                                            )
                                                        },
                                                        onStartRewritten = { target, text, key, rewrittenReply ->
                                                            turnCommands.startNative(
                                                                target,
                                                                text,
                                                                key,
                                                                attachments = emptyList(),
                                                                consumeDraft = false,
                                                                rewrittenReply = rewrittenReply,
                                                            )
                                                        },
                                                    ),
                                            ),
                                        modifier = weighted,
                                        choices =
                                            ChoiceCardActions(
                                                cardPhaseFor = { cardKey -> turnCommands.choicePhaseFor(session, cardKey) },
                                                onChooseOption = { cardKey, card, option, onSettled ->
                                                    turnCommands.chooseCardOptionIfCurrent(
                                                        s = session,
                                                        cardKey = cardKey,
                                                        card = card,
                                                        option = option,
                                                        isCurrent = {
                                                            state.logged &&
                                                                state.authGeneration == uiAuth &&
                                                                state.current === session &&
                                                                currentRoom == null &&
                                                                !access.isSessionDenied(session)
                                                        },
                                                        onSettled = onSettled,
                                                    )
                                                },
                                            ),
                                        voice =
                                            VoiceDictationSlice(
                                                voiceAction = startVoiceForCurrentSession,
                                                voiceState = wave2.voiceState,
                                                onCancelVoiceRecording = wave2::cancelVoiceRecording,
                                                onFinishVoiceRecording = wave2::finishVoiceRecording,
                                                onRetryVoiceTranscribe = wave2::retryVoiceTranscribe,
                                                onDiscardVoiceFailed = wave2::discardVoiceFailed,
                                            ),
                                        slash =
                                            buildChatSlashSlice(
                                                target = chatTarget,
                                                slashHandle = slashHandle,
                                                handoffProfile = handoffProfile,
                                                wave2 = wave2,
                                                parity = parity,
                                                taskAccess = taskAccess,
                                                topBarActions = topBarActions,
                                                sidePanel = sidePanel,
                                                transcriptTools = transcriptTools,
                                                reviewSessionControl = reviewSessionControl,
                                                chatOwnsKeyboard = {
                                                    homeNav.chatOwnsKeyboard(uiAuth, session, hasPendingReview)
                                                },
                                                isImporting = attachmentIntake::isImporting,
                                                onNewChat = sessionNavigation::newChat,
                                                onStartNative = { s, prompt, id, display ->
                                                    turnCommands.startNative(
                                                        s,
                                                        prompt,
                                                        id,
                                                        attachments = emptyList(),
                                                        consumeDraft = false,
                                                        displayText = display,
                                                    )
                                                },
                                                handle401 = lifecycle::handle401,
                                            ),
                                        rewind =
                                            buildChatRewindSlice(
                                                target = chatTarget,
                                                authoritativeHistoryCurrent = authoritativeHistoryCurrent,
                                                pendingRewrite = slashHandle.pendingRewrite,
                                                rewindActions = rewindActions,
                                                regeneratingSessionKey = sprint.regeneratingSessionKey,
                                            ),
                                        group =
                                            buildChatGroupSlice(
                                                target = chatTarget,
                                                transcriptAvailable = transcriptAvailable,
                                                p = palette,
                                                groups = groups,
                                                workgroupStore = workgroupStore,
                                                attachmentStore = attachmentStore,
                                                markers = markers,
                                                mayRead = mayRead,
                                                sharing = sharing,
                                                state = state,
                                                accountLibrary = accountLibrary,
                                                inboxState = inboxState,
                                                profiles = profiles,
                                                primaryBot = primaryBot,
                                                openGroup = sessionNavigation::openGroup,
                                                openMemberApproval = openMemberApproval,
                                                sendGroup = { s, text, files, consume ->
                                                    turnRuntime.sendGroup(s, text, files, consume).let { }
                                                },
                                                showMeeting = showMeeting,
                                                handle401 = lifecycle::handle401,
                                            ),
                                        transcript =
                                            ChatTranscriptToolsSlice(
                                                transcriptRequest = transcriptTools.request,
                                                sharing = sharing,
                                                onCloseTranscriptTool = transcriptTools::close,
                                                timelineRemoteEntries = timelineReading.index?.entries.orEmpty(),
                                                timelineBookmarkedIds = timelineReading.bookmarks,
                                                questionsOnlyReadingMode =
                                                    timelineReading.navigator.questionsOnlyReadingMode,
                                                onExitQuestionsOnly = {
                                                    timelineReading.navigator.questionsOnlyReadingMode = false
                                                },
                                                onOpenTimelineSheet = {
                                                    parity.commandPaletteController.open(
                                                        initialQuestionFilter = TopSearchQuestionFilter.QuestionsOnly,
                                                    )
                                                },
                                                onTimelineJumpToNode = { node ->
                                                    revealQuestion(timelineReading.locate(node))
                                                },
                                                onReplyJump = { location ->
                                                    handleChatReplyJump(
                                                        target = chatTarget,
                                                        location = location,
                                                        timelineReading = timelineReading,
                                                        inboxState = inboxState,
                                                    )
                                                },
                                            ),
                                        branching =
                                            buildChatBranchSlice(
                                                forkAction = forkAction,
                                                forkCoordinator = forkCoordinator,
                                                forkContext = forkContext,
                                                authoritativeHistoryCurrent = authoritativeHistoryCurrent,
                                                parity = parity,
                                            ),
                                        controls =
                                            ChatStatusAndControlsSlice(
                                                sidePanel = sidePanel,
                                                contextSummary = activeContextSummary,
                                                onOpenContextUsage = openContextUsage,
                                                sessionChoices = sessionChoices,
                                                onOpenModelParameters = openModelParameters,
                                                statusBarConfig = parity.activeChatStatusBarConfig,
                                                liveMetrics = activeChatLiveMetrics,
                                                onOpenAnalytics = { parity.openRoute(ParityRoute.Analytics) },
                                                compactingContext = sprint.compactingSessionKey == session.key,
                                            ),
                                        liveTasks =
                                            rememberChatInlineTasksSlice(
                                                target = chatTarget,
                                                sprint = sprint,
                                                wave2 = wave2,
                                                taskAccess = taskAccess,
                                                canChangeTab = homeNav::canChangeTab,
                                                openBotDraft = { target, auth ->
                                                    sessionNavigation.openBotDraft(target, auth)
                                                },
                                                handle401 = lifecycle::handle401,
                                            ),
                                        reactions =
                                            buildChatReactionsSlice(
                                                target = chatTarget,
                                                wave2 = wave2,
                                                taskAccess = taskAccess,
                                                handle401 = lifecycle::handle401,
                                            ),
                                        queueControls =
                                            ChatQueueControlsSlice(
                                                serverQueue =
                                                    inlineGoalQueue.serverQueueControls(
                                                        unconfirmed =
                                                            isPrivateAuthority &&
                                                                sprint.serverQueueUnconfirmed[session.key] == true,
                                                        resuming = sprint.serverQueueResuming[session.key] == true,
                                                        error = sprint.serverQueueError[session.key],
                                                    ),
                                                detachedHold = inlineGoalQueue.detachedHoldControls(),
                                                goalStrip = inlineGoalQueue.goalStripControls(),
                                            ),
                                        accounts =
                                            ChatSurfaceAccountsSlice(
                                                toolAccount =
                                                    dashboardAccount.takeIf {
                                                        state.logged &&
                                                            uiAuth == state.authGeneration &&
                                                            showVerifiedHistory &&
                                                            currentRoom == null &&
                                                            session.hostedRoomKey == null &&
                                                            !access.isSessionDenied(session)
                                                    },
                                                phoneAssistAccount =
                                                    dashboardAccount.takeIf {
                                                        mayRead &&
                                                            currentRoom == null &&
                                                            access.canChat(session.botProfile) &&
                                                            state.current === session
                                                    },
                                                libraryActions = libraryActions,
                                                linkPreviews = linkPreviews,
                                            ),
                                    )
                                }
                            }
                            RootChatModelConfirmationHost(
                                activeChatProfile = activeChatProfile,
                                choices = choices,
                                session = session,
                                sprint = sprint,
                                uiAuth = uiAuth,
                                handle401 = lifecycle::handle401,
                            )
                            RootContextUsageDialogHost(sprint, session, activeContextSummary, minimal)
                        }
                        RootTopSearchDropdownHost(
                            controller = parity.commandPaletteController,
                            searchState = searchState,
                            searchHost = searchHost,
                            navigation = navigation,
                            state = state,
                            session = session,
                            profiles = profiles,
                            taskAccess = taskAccess,
                            minimal = minimal,
                            scheduleNavigation = scheduleNavigation,
                            scope = scope,
                            drawer = drawer,
                            timelineReading = timelineReading,
                            revealQuestion = revealQuestion,
                        )
                    }
                }
            }
        }
    }
}
