package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive

internal class RootChatTopBarActions(
    val currentChatItem: () -> SessionSidebarItem?,
    val openTitleRename: (ComposerCommand, () -> Boolean) -> Boolean,
    val openTitleRenameOrNotice: (ComposerCommand, () -> Boolean) -> Unit,
    val openAgentsDestination: (ChatPanelMotion?) -> Unit,
    val openSubagentRequest: (ChatPanelMotion?, SubagentReadingRequest) -> Unit,
)

@Composable
internal fun RootChatTopBarAndSplitPanelHost(
    activity: MainActivity,
    api: Api,
    accountKey: String,
    dashboardAccount: DashboardAccount?,
    state: ChatState,
    session: SessionState,
    uiAuth: Int,
    minimal: Boolean,
    isPrivateAuthority: Boolean,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean,
    activeChatProfile: String?,
    primaryBot: String?,
    scheduleProfile: String?,
    currentInstanceName: String,
    currentGroupWorking: Boolean,
    routes: List<String>,
    verifiedRoutes: List<String>,
    authorizedBotPairs: List<Pair<String, String>>,
    hostedGroupCronTargets: List<CronRoomDeliveryOption>,
    authorizedCronRoomWires: Set<String>,
    splitSubagentRoster: List<SubagentRosterItem>,
    splitWorktrees: List<SafeWorktreeItem>,
    splitWindowAllowed: Boolean,
    availableSplitPanes: Set<SplitSecondaryPane>,
    splitCompactHeight: Boolean,
    activeParamState: SessionParameterState?,
    activeContextSummary: SessionContextSummary?,
    openModelParameters: (() -> Unit)?,
    openContextUsage: (() -> Unit)?,
    compactActiveSession: (() -> Unit)?,
    inlineQuestion: Boolean,
    directQuestion: Boolean,
    firstQuestion: SharedContentBatch?,
    sharedContent: SharedContentInbox?,
    shareLocale: HermesLocale,
    shareAccountLabel: () -> String,
    canPlaceQuestion: (SessionState) -> Boolean,
    onChooseQuestion: () -> Unit,
    transcriptRequest: TranscriptRequest?,
    workspaceOpen: Boolean,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    drawer: DrawerState,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    parity: ParityRootState,
    groups: HostedGroups,
    workspaces: WorkspaceReadStores,
    scheduledDrafts: ScheduledDraftStore,
    accountLibrary: AccountLibrary,
    libraryActions: LibraryActions,
    directoryRouter: DirectorySessionRouter,
    directoryPolling: DirectoryPolling,
    historyLoader: SessionHistoryLoader,
    observationCoordinator: SessionObservationCoordinator,
    taskAccess: TaskAccess,
    resultAccess: RootResultAndInboxAccess,
    resultCoordinator: RootResultAndInboxCoordinator,
    sessionNavigation: SessionNavigationCoordinator,
    botPreferences: BotProfilePreferences,
    organization: SessionOrganization,
    displaySettings: TranscriptDisplaySettings,
    editRows: SessionEditRows,
    sidebarMutations: SidebarMutationCallbacks,
    structuredActions: List<ConversationAction>,
    archivedForkChildKeys: Set<String>,
    subagentControlClient: SubagentControlClient,
    canDisplayProfile: (String?) -> Boolean,
    canListSessions: (String?) -> Boolean,
    canChat: (String?) -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    canChangeTab: () -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    roomSlot: (SessionState) -> String?,
    addKanbanQuote: (NavigationOverlay.Page?, SessionState, String, Boolean) -> Boolean,
    openScheduledInquiry: (ScheduledInquiry, Int, String?) -> Boolean,
    openSidebar: () -> Unit,
    openSearch: () -> Unit,
    openDirectory: () -> Unit,
    newChat: () -> Unit,
    navigateTab: (HomeTab) -> Unit,
    backToMessages: () -> Unit,
    switchTo: (String) -> Unit,
    localSnapshot: (SessionState) -> UnreadSnapshot,
    revealDestinationChat: () -> Unit,
    startBubbleMessage: suspend (SessionState, String, String) -> Boolean,
    handle401: (Int) -> Unit,
    content: @Composable ColumnScope.(ChatPanelMotion?, Boolean, RootChatTopBarActions) -> Unit,
) {
    val controlRoute = taskAccess.routeEpoch
    val controlTarget = taskAccess.locate(session)
    var subagentRequest by remember(session, uiAuth, session.accessRevision) {
        mutableStateOf<SubagentReadingRequest?>(null)
    }
    val panelContent: @Composable (SplitSecondaryPane, () -> Unit) -> Unit = { pane, closePane ->
        RootChatSplitPaneContent(
            pane = pane,
            closePane = closePane,
            api = api,
            accountKey = accountKey,
            state = state,
            session = session,
            uiAuth = uiAuth,
            isPrivateAuthority = isPrivateAuthority,
            currentRoom = currentRoom,
            showVerifiedHistory = showVerifiedHistory,
            activeChatProfile = activeChatProfile,
            primaryBot = primaryBot,
            scheduleProfile = scheduleProfile,
            verifiedRoutes = verifiedRoutes,
            authorizedBotPairs = authorizedBotPairs,
            hostedGroupCronTargets = hostedGroupCronTargets,
            authorizedCronRoomWires = authorizedCronRoomWires,
            splitSubagentRoster = splitSubagentRoster,
            splitWorktrees = splitWorktrees,
            activeParamState = activeParamState,
            activeContextSummary = activeContextSummary,
            controlTarget = controlTarget,
            subagentRequest = subagentRequest,
            consumeSubagentRequest = { subagentRequest = null },
            drawer = drawer,
            profiles = profiles,
            sprint = sprint,
            wave2 = wave2,
            groups = groups,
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
            canDisplayProfile = canDisplayProfile,
            canChangeTab = canChangeTab,
            isSessionDenied = isSessionDenied,
            addKanbanQuote = addKanbanQuote,
            openScheduledInquiry = openScheduledInquiry,
            handle401 = handle401,
        )
    }
    val canRefreshPanelContext =
        isPrivateAuthority && activeChatProfile != null && session.sessionId != null && !session.placeholderSid
    val panelContextLoading = canRefreshPanelContext && sprint.contextLoading(session.key)
    ChatSidePanel(
        scheduleNavigation = scheduleNavigation,
        owner = "$uiAuth:${session.key}:${currentRoom?.key.orEmpty()}",
        enabled =
            !minimal &&
                (if (currentRoom == null) showVerifiedHistory else showSessionHistory) &&
                wave2.splitState.activePane == null &&
                transcriptRequest == null &&
                drawer.currentValue == DrawerValue.Closed &&
                drawer.targetValue == DrawerValue.Closed &&
                !workspaceOpen,
        panes = availableSplitPanes,
        secondary = panelContent,
        contextSummary = activeContextSummary,
        contextLoading = panelContextLoading,
        onOpenPanel =
            if (canRefreshPanelContext && activeChatProfile != null) {
                {
                    sprint.refreshContextSummary(session, activeChatProfile, uiAuth, handle401)
                }
            } else {
                null
            },
        onCompactContextAccepted =
            compactActiveSession?.let { compact ->
                {
                    val accepted =
                        activeChatProfile != null &&
                            state.current === session &&
                            state.logged &&
                            state.authGeneration == uiAuth &&
                            taskAccess.routeEpoch == controlRoute &&
                            taskAccess.actionable(controlTarget) === session &&
                            botPreferences.activeMode != UsageMode.Minimal &&
                            navigation.page == HomePage.Chat &&
                            canChat(activeChatProfile) &&
                            session.controlsAvailable(activeChatProfile) &&
                            sprint.compactingSessionKey == null &&
                            !isSessionDenied(session)
                    if (accepted) compact()
                    accepted
                }
            },
        compactingContext = sprint.compactingSessionKey == session.key,
        onOpenUsageAnalytics = { parity.openRoute(ParityRoute.Analytics) },
        btwExchanges =
            if (isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList(),
        onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
        backgroundTasks =
            if (isPrivateAuthority) wave2.backgroundTasksBySession[session.key].orEmpty() else emptyList(),
        onDismissBackgroundTask = { taskId -> wave2.dismissBackgroundTask(session.key, taskId) },
    ) { sidePanel, panelVisible ->
        SplitWorkspaceLayout(
            scheduleNavigation = scheduleNavigation,
            backEnabled = !workspaceOpen && !drawer.isOpen && !panelVisible && transcriptRequest == null,
            activePane = wave2.splitState.activePane,
            availablePanes = availableSplitPanes,
            secondaryRatio = wave2.splitState.secondaryRatio,
            composerFocused = wave2.splitState.composerFocused,
            onSelectPane = { pane -> wave2.selectSplitPane(pane, availableSplitPanes) },
            onRatioChange = wave2::updateSplitRatio,
            onResetRatio = wave2::resetSplitRatio,
            onCloseSplit = wave2::closeSplit,
            secondarySummaryText = { pane ->
                formatSplitPaneCollapsedSummary(
                    pane = pane,
                    kanbanSnapshot = wave2.kanbanSnapshot,
                    subagentRoster = splitSubagentRoster,
                    routinesUnreadCount =
                        countRoutinesInboxUnread(sprint.routinesSnapshots, verifiedRoutes.toSet()),
                    libraryCount = accountLibrary.visible.size,
                    analyticsPeriodDays =
                        wave2.usage.selectedDays(wave2.analyticsOwner(activeChatProfile, uiAuth)),
                )
            },
            secondaryContent = { pane -> panelContent(pane, wave2::closeSplit) },
            accountKey = accountKey,
            manualExpandedOverride = wave2.splitState.manualExpandedOverride,
            onManualExpandedOverrideChange = wave2::updateSplitManualExpandedOverride,
        ) {
            Column(Modifier.fillMaxSize()) {
                if (inlineQuestion && firstQuestion != null && sharedContent != null) {
                    ReadyQuestion(
                        question = firstQuestion,
                        destination =
                            if (directQuestion) {
                                shareLocale.questionDestination(shareAccountLabel(), session.botProfile)
                            } else {
                                ShareText.SAVED.localized(shareLocale)
                            },
                        add =
                            if (!directQuestion) {
                                null
                            } else {
                                {
                                    if (canPlaceQuestion(session)) {
                                        sharedContent.place(
                                            firstQuestion,
                                            state,
                                            session,
                                            canEdit = canPlaceQuestion,
                                        )
                                    }
                                }
                            },
                        choose = onChooseQuestion,
                        remove = { sharedContent.removeFirstQuestion(firstQuestion) },
                    )
                }
                val privateStatus =
                    if (currentRoom == null && showVerifiedHistory && !session.previewUnavailable) {
                        val activityStatus =
                            activeChatProfile?.takeIf(canDisplayProfile)?.let {
                                directoryRouter
                                    .identityIndex()
                                    .sessionActivity(session, state.directory.activities)
                            }
                        observationCoordinator.displayStatus(session, activityStatus)
                    } else {
                        SessionDisplayStatus.Idle
                    }
                val otherSessionsAttention =
                    !minimal &&
                        resultAccess.taskSnapshot.items.any { item ->
                            item.needsAttention &&
                                taskAccess.resolve(item.source.location, sameTurn = true) !== session
                        }
                val menuRevision = session.accessRevision

                fun currentChatItem(): SessionSidebarItem? =
                    if (!state.logged ||
                        state.authGeneration != uiAuth ||
                        profiles.loginExpired ||
                        profiles.directoryDenied ||
                        !session.matchesChatMenu(state.current, menuRevision) ||
                        session.botProfile?.let(profiles::avatarGrant) == null ||
                        isSessionDenied(session) ||
                        !canListSessions(session.botProfile) ||
                        currentRoom != null ||
                        !showVerifiedHistory ||
                        session.botProfile !in routes
                    ) {
                        null
                    } else {
                        sessionSidebarItems(
                            state,
                            onLocal = {},
                            onRemote = {},
                            forkLinks = state.knownForkLinks,
                            canDisplayProfile = canListSessions,
                            index = directoryRouter.identityIndex(),
                        ).singleOrNull { it.selected }
                            ?.takeIf {
                                it.targetsHistory(session) &&
                                    it.allowsSessionAccess(session.botProfile, taskAccess::sessionHidden)
                            }?.withCurrentChatStatus(editRows)
                    }
                var renaming by remember(session, uiAuth, session.accessRevision) {
                    mutableStateOf<ChatTitleRequest?>(null)
                }
                renaming?.let { request ->
                    val item = request.current(currentChatItem())
                    SessionEditDialog(
                        ChatEdit.Rename,
                        item,
                        request.target.physical,
                        sidebarMutations,
                        resolveSidebarRowActionPolicy(item, false, sidebarMutations, null),
                        initialTitle = request.argument,
                        onSaved = request::clearCommand,
                        recheck = { review ->
                            if (renaming !== request || !canChat(session.botProfile)) {
                                null
                            } else {
                                request.current(currentChatItem())?.takeIf { current ->
                                    review.allows(
                                        current,
                                        resolveSidebarRowActionPolicy(current, false, sidebarMutations, null),
                                    )
                                }
                            }
                        },
                    ) { renaming = null }
                }
                if (transcriptRequest?.tool != TranscriptTool.Share) {
                    val renameItem = currentChatItem()
                    val renamePolicy = resolveSidebarRowActionPolicy(renameItem, false, sidebarMutations, null)
                    val renameKey = renameItem?.let(::resolveSidebarPhysicalSessionId)
                    val renameTitleAction: (suspend (String) -> Result<Unit>)? =
                        if (currentRoom == null &&
                            showVerifiedHistory &&
                            renameItem != null &&
                            renameKey != null &&
                            renamePolicy.canRename &&
                            sidebarMutations.onRename != null
                        ) {
                            { newTitle ->
                                saveChatTitle(renameItem, currentChatItem(), sidebarMutations, newTitle)
                            }
                        } else {
                            null
                        }
                    val visibleChatTitle =
                        currentRoom?.name
                            ?: session.visiblePrivateTitle(showVerifiedHistory, LocalResources.current)
                    TopBar(
                        title = visibleChatTitle,
                        instance = currentInstanceName,
                        minimal = minimal,
                        onSearch = openSearch,
                        searchController = parity.commandPaletteController,
                        renameSessionKey =
                            listOf(
                                session,
                                uiAuth,
                                menuRevision,
                                renameKey,
                                renameKey?.first?.let(profiles::avatarGrant),
                            ),
                        renamePause = renamePolicy.shelfIssue.renamePause(),
                        renameTitle = renameItem?.title,
                        retainRename = {
                            val owner = ChatMenuTarget(renameItem, sidebarMutations.retainEdit)
                            val retained = { owner.accepts(currentChatItem()) }
                            retained
                        },
                        onRenameTitle = renameTitleAction,
                        botIdentity = {
                            if (!minimal &&
                                currentRoom == null &&
                                showVerifiedHistory &&
                                !session.previewUnavailable
                            ) {
                                activeChatProfile?.takeIf(canDisplayProfile)?.let { bot ->
                                    AgentAvatarLongPressTarget(
                                        profileId = bot,
                                        size = 34.dp,
                                        onClick = {
                                            parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(bot))
                                        },
                                        onLongPress = {
                                            parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(bot))
                                        },
                                        modifier = Modifier.size(48.dp).testTag("chat-bot-avatar"),
                                        contentDescription =
                                            LocalHermesLocale.current
                                                .mobileGrantLabels
                                                .openPartnerQuickActions,
                                        bitmap = profiles.avatars[bot],
                                        working = privateStatus == SessionDisplayStatus.Thinking,
                                    )
                                }
                            }
                        },
                        botLabel =
                            if (showSessionHistory &&
                                (currentRoom == null || groups.canReadRoom(currentRoom))
                            ) {
                                (currentRoom?.profile ?: activeChatProfile)
                                    ?.takeIf(canDisplayProfile)
                                    ?.let { bot ->
                                        profiles.summaries[bot]?.label?.takeIf(String::isNotBlank) ?: bot
                                    }
                            } else {
                                null
                            },
                        execution =
                            when {
                                !showSessionHistory -> null
                                currentRoom == null -> privateStatus
                                !groups.canReadRoom(currentRoom) -> null
                                groups.history(currentRoom).actions.any { it.kind == "approval" } ->
                                    SessionDisplayStatus.NeedsConfirmation
                                currentGroupWorking -> SessionDisplayStatus.Thinking
                                else -> null
                            },
                        otherSessionsAttention = otherSessionsAttention,
                        onOpenSidebar = openSidebar,
                        onBackToMessages =
                            when {
                                wave2.splitState.activePane != null -> (
                                    {
                                        if (!scheduleNavigation.backInPane()) wave2.closeSplit()
                                    }
                                )
                                navigation.canReturnFromChat(minimal) -> backToMessages
                                else -> null
                            },
                        splitOpen = wave2.splitState.activePane != null,
                        onToggleSplit =
                            if (splitWindowAllowed && availableSplitPanes.isNotEmpty()) {
                                {
                                    if (scheduleNavigation.canLeavePane()) {
                                        wave2.toggleSplit(availableSplitPanes)
                                    }
                                }
                            } else {
                                null
                            },
                        overflow = { showSplitInMenu ->
                            if (minimal) {
                                MinimalConversationMenu(newChat, navigateTab, openDirectory)
                            } else {
                                key(
                                    uiAuth,
                                    session.key,
                                    currentRoom?.key,
                                    session.accessRevision,
                                    activeChatProfile,
                                ) {
                                    ChatOverflowMenu(
                                        onNewChat = newChat,
                                        onDirectory = openDirectory,
                                        onRecents = openSidebar,
                                        splitOpen = wave2.splitState.activePane != null,
                                        onToggleSplit =
                                            if (showSplitInMenu &&
                                                splitWindowAllowed &&
                                                availableSplitPanes.isNotEmpty()
                                            ) {
                                                {
                                                    if (scheduleNavigation.canLeavePane()) {
                                                        wave2.toggleSplit(availableSplitPanes)
                                                    }
                                                }
                                            } else {
                                                null
                                            },
                                        bubbleOpen = SessionBubbleHost.current?.session === session,
                                        onBubble =
                                            if (currentRoom != null || dashboardAccount == null) {
                                                null
                                            } else {
                                                rememberBubbleAction(
                                                    activity,
                                                    state,
                                                    session,
                                                    preference = botPreferences::runningInput,
                                                    allowed = { s ->
                                                        state.logged &&
                                                            state.authGeneration == uiAuth &&
                                                            activity.dashboard.account === dashboardAccount &&
                                                            canChat(s.botProfile) &&
                                                            canEditTarget(s) &&
                                                            !isSessionDenied(s) &&
                                                            s.projectStart == null &&
                                                            s.pendingInquiry == null &&
                                                            roomSlot(s)?.let(groups::roomForDraft) == null
                                                    },
                                                    send = { s, text ->
                                                        deliverBubbleText(
                                                            s,
                                                            text,
                                                            botPreferences.runningInput(),
                                                            steer = { turn, card ->
                                                                steerPrompt(state, s, turn, text, card) {
                                                                    state.logged &&
                                                                        state.authGeneration == uiAuth &&
                                                                        canChat(s.botProfile) &&
                                                                        !isSessionDenied(s)
                                                                }
                                                            },
                                                        ) { message ->
                                                            startBubbleMessage(
                                                                s,
                                                                message,
                                                                Api.newIdempotencyKey(),
                                                            )
                                                        }
                                                    },
                                                    visit = { s ->
                                                        val snapshot = localSnapshot(s)
                                                        switchTo(s.key)
                                                        revealDestinationChat()
                                                        if (state.current === s) {
                                                            resultAccess.reads.entering(s, snapshot)
                                                        }
                                                    },
                                                )
                                            },
                                        actions = structuredActions,
                                        target = ::currentChatItem,
                                        organization = organization,
                                        mutations = sidebarMutations,
                                        forkChildKeys = archivedForkChildKeys,
                                    ) { tools, dismiss ->
                                        SessionToolsSheet(
                                            title = visibleChatTitle,
                                            settings = displaySettings,
                                            actions = tools,
                                            onDismiss = dismiss,
                                            parameterState = activeParamState,
                                            onOpenModelParameters = openModelParameters,
                                            contextSummary = activeContextSummary,
                                            onOpenContextUsage = openContextUsage,
                                        ) {
                                            val roomReview = resultAccess.roomResultReview()
                                            if (roomReview != null) {
                                                RoomResultTool(
                                                    roomReview,
                                                    resultAccess.resultEntries,
                                                ) { result ->
                                                    resultCoordinator.showResultDetails(
                                                        result,
                                                        onAccepted = dismiss,
                                                    )
                                                }
                                            }
                                            ConversationTools(
                                                profile =
                                                    activeChatProfile?.takeIf {
                                                        val verified =
                                                            if (currentRoom == null) {
                                                                showVerifiedHistory
                                                            } else {
                                                                showSessionHistory
                                                            }
                                                        verified && canDisplayProfile(it)
                                                    },
                                                review = resultAccess.privateChatReview(),
                                                editable = canEditTarget(session),
                                                canUseQueue = currentRoom == null && canEditTarget(session),
                                                openOverlay = { target ->
                                                    dismiss()
                                                    if (state.logged &&
                                                        state.authGeneration == uiAuth &&
                                                        state.current === session
                                                    ) {
                                                        parity.openChatOverlay(target)
                                                    }
                                                },
                                                openPage = { target ->
                                                    dismiss()
                                                    if (state.logged &&
                                                        state.authGeneration == uiAuth &&
                                                        state.current === session
                                                    ) {
                                                        parity.openRoute(target)
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        compactHeight = splitCompactHeight,
                    )
                }
                val chatBtwCount =
                    if (isPrivateAuthority) sprint.btwExchanges[session.key]?.size ?: 0 else 0
                val chatBgCount =
                    if (isPrivateAuthority) wave2.backgroundTasksBySession[session.key]?.size ?: 0 else 0
                var seenBtwCount by remember(session.key) { mutableIntStateOf(chatBtwCount) }
                var seenBgCount by remember(session.key) { mutableIntStateOf(chatBgCount) }
                LaunchedEffect(session.key, chatBtwCount, chatBgCount) {
                    val added = chatBtwCount > seenBtwCount || chatBgCount > seenBgCount
                    seenBtwCount = chatBtwCount
                    seenBgCount = chatBgCount
                    if (added) sidePanel?.showTasks()
                }

                fun openTitleRename(
                    request: ComposerCommand,
                    sameEditor: () -> Boolean,
                ): Boolean {
                    renaming =
                        ChatTitleRequest.open(
                            request,
                            currentChatItem(),
                            sidebarMutations,
                            sameEditor,
                        )
                    return renaming != null
                }
                val actions =
                    RootChatTopBarActions(
                        currentChatItem = ::currentChatItem,
                        openTitleRename = ::openTitleRename,
                        openTitleRenameOrNotice = { request, sameEditor ->
                            if (!openTitleRename(request, sameEditor)) {
                                session.queueNotice = "请先刷新对话列表，核对当前会话。"
                            }
                        },
                        openAgentsDestination = { targetPanel ->
                            when {
                                targetPanel?.showTasks() == true -> Unit
                                wave2.splitState.activePane != null &&
                                    SplitSecondaryPane.SUBAGENT in availableSplitPanes ->
                                    wave2.selectSplitPane(
                                        SplitSecondaryPane.SUBAGENT,
                                        availableSplitPanes,
                                    )
                                else -> parity.openRoute(ParityRoute.CommandCenter)
                            }
                        },
                        openSubagentRequest = { targetPanel, request ->
                            if (targetPanel != null) {
                                if (targetPanel.showTasks()) subagentRequest = request
                            } else if (wave2.splitState.activePane != null) {
                                wave2.selectSplitPane(SplitSecondaryPane.SUBAGENT, availableSplitPanes)
                                subagentRequest = request
                            }
                        },
                    )
                content(sidePanel, panelVisible, actions)
            }
        }
    }
}

@Composable
private fun RootChatSplitPaneContent(
    pane: SplitSecondaryPane,
    closePane: () -> Unit,
    api: Api,
    accountKey: String,
    state: ChatState,
    session: SessionState,
    uiAuth: Int,
    isPrivateAuthority: Boolean,
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    activeChatProfile: String?,
    primaryBot: String?,
    scheduleProfile: String?,
    verifiedRoutes: List<String>,
    authorizedBotPairs: List<Pair<String, String>>,
    hostedGroupCronTargets: List<CronRoomDeliveryOption>,
    authorizedCronRoomWires: Set<String>,
    splitSubagentRoster: List<SubagentRosterItem>,
    splitWorktrees: List<SafeWorktreeItem>,
    activeParamState: SessionParameterState?,
    activeContextSummary: SessionContextSummary?,
    controlTarget: TaskLocation?,
    subagentRequest: SubagentReadingRequest?,
    consumeSubagentRequest: () -> Unit,
    drawer: DrawerState,
    profiles: BotProfileStore,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    groups: HostedGroups,
    workspaces: WorkspaceReadStores,
    scheduledDrafts: ScheduledDraftStore,
    accountLibrary: AccountLibrary,
    libraryActions: LibraryActions,
    directoryPolling: DirectoryPolling,
    historyLoader: SessionHistoryLoader,
    taskAccess: TaskAccess,
    sessionNavigation: SessionNavigationCoordinator,
    scheduleNavigation: ScheduleNavigation,
    subagentControlClient: SubagentControlClient,
    canDisplayProfile: (String?) -> Boolean,
    canChangeTab: () -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    addKanbanQuote: (NavigationOverlay.Page?, SessionState, String, Boolean) -> Boolean,
    openScheduledInquiry: (ScheduledInquiry, Int, String?) -> Boolean,
    handle401: (Int) -> Unit,
) {
    when (pane) {
        SplitSecondaryPane.KANBAN -> {
            val paneScope = rememberCoroutineScope()
            val visible by rememberUpdatedState(LocalPaneBackEnabled.current)
            ParityKanbanSplitPane(
                wave2 = wave2,
                uiAuth = uiAuth,
                authorizedBots = authorizedBotPairs,
                isSplitSecondary = true,
                onBack = closePane,
                onQuoteToChat = { quote ->
                    if (paneScope.isActive &&
                        visible &&
                        drawer.currentValue == DrawerValue.Closed &&
                        drawer.targetValue == DrawerValue.Closed
                    ) {
                        addKanbanQuote(null, session, quote, taskAccess.resolve(controlTarget) === session)
                    }
                },
                onUnauthorized = handle401,
            )
        }
        SplitSecondaryPane.ANALYTICS -> {
            val splitMetrics =
                SessionLiveMetrics(
                    model =
                        activeParamState?.model?.ifBlank { null }
                            ?: activeContextSummary?.model?.ifBlank { null },
                    activeProfile = activeChatProfile ?: primaryBot,
                    reasoningEffort = activeParamState?.reasoningEffort,
                    cacheReadTokens = activeContextSummary?.cacheReadTokens,
                    cacheHitRate = activeParamState?.promptCacheHitPercent?.let { it / 100.0 },
                    contextUsedTokens = activeContextSummary?.knownUsedTokens,
                    contextWindowTokens = activeContextSummary?.maxTokens?.takeIf { it > 0 },
                    contextEstimated = activeContextSummary?.estimated == true,
                    tokensPerSecond = activeContextSummary?.tokensPerSecond,
                )
            ParityAnalyticsSplitPane(
                wave2 = wave2,
                profile = activeChatProfile ?: primaryBot,
                uiAuth = uiAuth,
                online = profiles.directoryVerified,
                isSplitPane = true,
                onBack = closePane,
                onUnauthorized = handle401,
                accountKey = accountKey,
                authorizedBots = authorizedBotPairs,
                liveMetrics = splitMetrics,
            )
        }
        SplitSecondaryPane.ROUTINES_INBOX ->
            ParityRoutinesInboxSplitPane(
                sprint = sprint,
                authorizedBots = authorizedBotPairs,
                avatars = profiles.avatars,
                uiAuth = uiAuth,
                online = profiles.directoryVerified,
                isSplitSecondary = true,
                onBack = closePane,
                onContinueInChat = sessionNavigation::continueRoutineInChat,
                onUnauthorized = handle401,
            )
        SplitSecondaryPane.SUBAGENT -> {
            if (currentRoom == null &&
                showVerifiedHistory &&
                !session.previewUnavailable &&
                activeChatProfile != null &&
                !isSessionDenied(session)
            ) {
                val profile = activeChatProfile
                val parent = session.sessionId ?: session.key

                fun stillCurrent() =
                    state.authGeneration == uiAuth &&
                        state.logged &&
                        state.current === session &&
                        canDisplayProfile(profile) &&
                        !isSessionDenied(session) &&
                        !historyLoader.crossesForkBoundary(session) &&
                        parent == (session.sessionId ?: session.key) &&
                        !session.previewUnavailable
                CompositionLocalProvider(
                    LocalSubagentControlClient provides subagentControlClient,
                    LocalTeammateTargetOpener provides { wait ->
                        openTeammateTarget(
                            wait = wait,
                            expectedAuth = uiAuth,
                            currentAuth = { state.authGeneration },
                            isLogged = { state.logged },
                            canChangeTab = canChangeTab,
                            canDisplayProfile = canDisplayProfile,
                            openBotDraft = { target, auth ->
                                sessionNavigation.openBotDraft(target, auth)
                            },
                        )
                    },
                ) {
                    SubagentHistoryPane(
                        request = subagentRequest,
                        consumeRequest = consumeSubagentRequest,
                        session = session,
                        access = taskAccess,
                        profile = profile,
                        roster = splitSubagentRoster,
                        worktrees = splitWorktrees,
                        controller = sprint,
                        sessionActions = null,
                        btwExchanges =
                            if (isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList(),
                        onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
                        backgroundTasks =
                            if (isPrivateAuthority) {
                                wave2.backgroundTasksBySession[session.key].orEmpty()
                            } else {
                                emptyList()
                            },
                        onDismissBackgroundTask = { taskId ->
                            wave2.dismissBackgroundTask(session.key, taskId)
                        },
                        load = { part ->
                            if (stillCurrent() &&
                                part.childSessionId?.let { !taskAccess.sessionHidden(profile, it) } == true
                            ) {
                                sprint.loadSubagentThread(profile, parent, part, uiAuth, handle401)
                            }
                        },
                        page = { sid, offset ->
                            if (stillCurrent()) {
                                historyLoader
                                    .loadHistoryPage(
                                        profileSessionKey(profile, sid),
                                        offset,
                                        pagination = session,
                                        stillCurrent = ::stillCurrent,
                                    ).takeIf { stillCurrent() }
                            } else {
                                null
                            }
                        },
                    )
                }
            }
        }
        SplitSecondaryPane.CRON -> {
            val splitCronProfile = scheduleProfile ?: primaryBot
            if (splitCronProfile != null) {
                val splitCronClient =
                    remember(api, verifiedRoutes, splitCronProfile, authorizedCronRoomWires) {
                        api.scheduledTasks(
                            profile = splitCronProfile,
                            grant = { profiles.profileGrant(splitCronProfile) },
                            authorizedRoomDeliveries = { authorizedCronRoomWires },
                        )
                    }
                ScheduledTasksScreen(
                    scheduleNavigation = scheduleNavigation,
                    client = splitCronClient,
                    onBack = closePane,
                    onUnauthorized = { handle401(uiAuth) },
                    cache = workspaces.forProfile(splitCronProfile),
                    drafts = scheduledDrafts,
                    executionBot = splitCronProfile,
                    onInquiry = { openScheduledInquiry(it, uiAuth, null) },
                    cacheForProfile = workspaces::forProfile,
                    avatars = profiles.avatars,
                    authorizedBots = authorizedBotPairs,
                    onLoadMultiBotJobs =
                        if (authorizedBotPairs.size >= 2) {
                            { force, publish ->
                                try {
                                    val res =
                                        loadMultiBotCronOverview(
                                            origin = api.origin,
                                            client = api.authenticatedHttpClient,
                                            authorizedBots =
                                                authorizedBotPairs.filterNot {
                                                    it.first == splitCronProfile
                                                },
                                            cacheForProfile = workspaces::forProfile,
                                            force = force,
                                            onAvailable = publish,
                                        )
                                    Result.success(res)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: ApiException) {
                                    Result.failure(error)
                                } catch (error: Exception) {
                                    Result.failure(error)
                                }
                            }
                        } else {
                            null
                        },
                    clientForProfile = { owner ->
                        api.scheduledTasks(
                            profile = owner,
                            grant = { profiles.profileGrant(owner) },
                            authorizedRoomDeliveries = { authorizedCronRoomWires },
                        )
                    },
                    hostedGroupTargets = hostedGroupCronTargets,
                    onLoadCatalog = { owner ->
                        sprint.loadModelCatalog(owner, uiAuth, force = true, onUnauthorized = handle401)
                    },
                    catalogForProfile = { owner -> sprint.modelCatalogFor(owner) },
                    isSplitSecondary = true,
                )
            }
        }
        SplitSecondaryPane.LIBRARY -> {
            LaunchedEffect(Unit) { wave2.refreshLibraryArtifacts() }
            LibraryArtifactsScreen(
                artifacts = accountLibrary.visible,
                actions = libraryActions,
                isSplitPane = true,
                refreshing = state.directory.manualRefreshing,
                onRefresh = {
                    wave2.refreshLibraryArtifacts()
                    directoryPolling.pull()
                },
                onBack = closePane,
            )
        }
    }
}
