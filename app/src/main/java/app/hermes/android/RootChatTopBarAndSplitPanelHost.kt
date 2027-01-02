package app.hermes.android

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.isActive

@Stable
internal interface ChatSplitTopBarPort : ChatSessionControlPort {
    val accountKey: String
    val dashboardAccount: DashboardAccount?
    val groups: HostedGroups
    val wave2: Wave2WorkspaceController
    val organization: SessionOrganization
    val accountLibrary: AccountLibrary
    val scheduledDrafts: ScheduledDraftStore
    val cronClientKey: Any

    fun hermesFeatures(): HermesFeatures

    fun directoryIdentityIndex(): SessionIdentityIndex

    fun displayStatus(
        session: SessionState,
        activity: NativeSessionActivity?,
    ): SessionDisplayStatus

    suspend fun loadHistoryPage(
        sid: String,
        offset: Int,
        pagination: SessionState? = null,
        stillCurrent: () -> Boolean = { true },
    ): HistoryPage?

    fun refreshLibraryDirectory()

    fun workspaceCacheFor(profile: String?): WorkspaceReadCache

    fun createCronClient(
        profile: String,
        authorizedRoomDeliveries: () -> Set<String>,
    ): ScheduledTaskClient

    suspend fun loadMultiBotCron(
        excludeProfile: String,
        authorizedBots: List<Pair<String, String>>,
        force: Boolean,
        onAvailable: (String, List<MultiBotCronJobItem>) -> Unit,
    ): Result<MultiBotCronOverviewResult>
}

@Stable
internal class ChatTopBarAndSplitChromeState(
    val target: ActiveChatSessionTarget,
    val authority: ChatSessionAuthoritySnapshot,
    val choices: RootChatChoicesHandle,
    val draftTargets: ChatDraftTargets,
    val chatHeight: Dp,
    val availableSplitPanes: Set<SplitSecondaryPane>,
    val sidePanel: ChatPanelMotion?,
    val panelVisible: Boolean,
    val topBarActions: RootChatTopBarActions,
)

internal class RootChatTopBarActions(
    val currentChatItem: () -> SessionSidebarItem?,
    val openTitleRename: (ComposerCommand, () -> Boolean) -> Boolean,
    val openTitleRenameOrNotice: (ComposerCommand, () -> Boolean) -> Unit,
    val openAgentsDestination: (ChatPanelMotion?) -> Unit,
    val openSubagentRequest: (ChatPanelMotion?, SubagentReadingRequest) -> Unit,
)

internal class ChatTitleState(
    val visibleTitle: String,
    val instanceName: String,
    val minimal: Boolean,
    val showPrivateBotIdentity: Boolean,
    val activeChatProfile: String?,
    val avatarBitmap: Bitmap?,
    val privateWorking: Boolean,
    val botLabel: String?,
    val executionStatus: SessionDisplayStatus?,
    val otherSessionsAttention: Boolean,
    val compactHeight: Boolean,
    val onOpenBotQuickPanel: ((String) -> Unit)?,
)

@Composable
private fun SplitSecondaryPaneContent(
    port: ChatSplitTopBarPort,
    target: ActiveChatSessionTarget,
    pane: SplitSecondaryPane,
    subagentRequest: SubagentReadingRequest?,
    consumeSubagentRequest: () -> Unit,
    closePane: () -> Unit,
    homeNav: RootHomeNavigationOwner,
    scheduleProfile: String?,
    authorizedBotPairs: List<Pair<String, String>>,
    authority: ChatSessionAuthoritySnapshot,
    controlTarget: TaskLocation?,
    libraryActions: LibraryActions,
    openScheduledInquiry: (ScheduledInquiry, Int, String?) -> Boolean,
) {
    val primaryBot = port.profiles.directory?.defaultProfile
    val verifiedRoutes = port.access.verifiedRoutes
    when (pane) {
        SplitSecondaryPane.KANBAN -> {
            val paneScope = rememberCoroutineScope()
            val visible by rememberUpdatedState(LocalPaneBackEnabled.current)
            val drawer = homeNav.drawer
            ParityKanbanSplitPane(
                wave2 = port.wave2,
                uiAuth = target.capturedAuth,
                authorizedBots = authorizedBotPairs,
                isSplitSecondary = true,
                onBack = closePane,
                onQuoteToChat = { quote ->
                    if (paneScope.isActive &&
                        visible &&
                        drawer.currentValue == DrawerValue.Closed &&
                        drawer.targetValue == DrawerValue.Closed
                    ) {
                        homeNav.addKanbanQuote(
                            null,
                            target.session,
                            quote,
                            target.ownsTask(port.taskAccess, controlTarget, requireActionable = false),
                        )
                    }
                },
                onUnauthorized = port::onUnauthorized,
            )
        }
        SplitSecondaryPane.ANALYTICS -> {
            val analyticsProfile = target.profile ?: primaryBot
            val splitMetrics =
                resolveActiveChatLiveMetrics(
                    activeChatProfile = target.profile,
                    primaryBot = primaryBot,
                    activeParamState = authority.activeParamState,
                    activeContextSummary = authority.activeContextSummary,
                    sprint = port.sprint,
                    includeCatalogFallback = false,
                    defaultProfileFallback = null,
                )
            ParityAnalyticsSplitPane(
                wave2 = port.wave2,
                profile = analyticsProfile,
                uiAuth = target.capturedAuth,
                online = port.profiles.directoryVerified,
                isSplitPane = true,
                onBack = closePane,
                onUnauthorized = port::onUnauthorized,
                accountKey = port.accountKey,
                authorizedBots = authorizedBotPairs,
                liveMetrics = splitMetrics,
            )
        }
        SplitSecondaryPane.ROUTINES_INBOX ->
            ParityRoutinesInboxSplitPane(
                sprint = port.sprint,
                authorizedBots = authorizedBotPairs,
                avatars = port.profiles.avatars,
                uiAuth = target.capturedAuth,
                online = port.profiles.directoryVerified,
                isSplitSecondary = true,
                onBack = closePane,
                onContinueInChat = homeNav.sessionNavigation::continueRoutineInChat,
                onUnauthorized = port::onUnauthorized,
            )
        SplitSecondaryPane.SUBAGENT ->
            if (target.room == null &&
                target.showVerifiedHistory &&
                !target.session.previewUnavailable &&
                target.profile != null &&
                !target.isDeniedNow()
            ) {
                val session = target.session
                val profile = target.profile
                val splitSubagentRoster = visibleSplitSubagentRoster(port.sprint, port.taskAccess, profile, session)
                val splitWorktrees = port.sprint.worktrees[session.key].orEmpty()
                val parent = session.sessionId ?: session.key

                fun stillCurrent() =
                    target.isCurrentUnforked() &&
                        target.canDisplayProfileNow(profile) &&
                        parent == (session.sessionId ?: session.key) &&
                        !session.previewUnavailable
                CompositionLocalProvider(
                    LocalTeammateTargetOpener provides { wait ->
                        openTeammateTarget(
                            wait = wait,
                            expectedAuth = target.capturedAuth,
                            currentAuth = { target.capturedAuth },
                            isLogged = target::isAuthCurrent,
                            canChangeTab = homeNav::canChangeTab,
                            canDisplayProfile = { target.canDisplayProfileNow(it) },
                            openBotDraft = { bot, auth ->
                                homeNav.sessionNavigation.openBotDraft(bot, auth)
                            },
                        )
                    },
                ) {
                    SubagentHistoryPane(
                        request = subagentRequest,
                        consumeRequest = consumeSubagentRequest,
                        session = session,
                        access = port.taskAccess,
                        profile = profile,
                        roster = splitSubagentRoster,
                        worktrees = splitWorktrees,
                        controller = port.sprint,
                        sessionActions = null,
                        btwExchanges =
                            if (target.isPrivateAuthority) {
                                port.sprint.btwExchanges[session.key].orEmpty()
                            } else {
                                emptyList()
                            },
                        onDismissBtw = { taskId -> port.sprint.dismissBtw(session.key, taskId) },
                        backgroundTasks =
                            if (target.isPrivateAuthority) {
                                port.wave2.backgroundTasksBySession[session.key].orEmpty()
                            } else {
                                emptyList()
                            },
                        onDismissBackgroundTask = { taskId ->
                            port.wave2.dismissBackgroundTask(session.key, taskId)
                        },
                        load = { part ->
                            if (stillCurrent() &&
                                part.childSessionId?.let { !port.taskAccess.sessionHidden(profile, it) } == true
                            ) {
                                port.sprint.loadSubagentThread(
                                    profile,
                                    parent,
                                    part,
                                    target.capturedAuth,
                                    port::onUnauthorized,
                                )
                            }
                        },
                        page = { sid, offset ->
                            if (stillCurrent()) {
                                port
                                    .loadHistoryPage(
                                        profileSessionKey(profile, sid),
                                        offset,
                                        pagination = session,
                                        stillCurrent = ::stillCurrent,
                                    )?.takeIf { stillCurrent() }
                            } else {
                                null
                            }
                        },
                    )
                }
            }
        SplitSecondaryPane.CRON ->
            (scheduleProfile ?: primaryBot)?.let { cronProfile ->
                val hostedGroupCronTargets =
                    port.groups.authorizedCronTargets { target.canDisplayProfileNow(it) }
                val authorizedCronRoomWires =
                    hostedGroupCronTargets.mapTo(mutableSetOf()) { it.wireTarget }
                val splitCronClient =
                    remember(port.cronClientKey, verifiedRoutes, cronProfile, authorizedCronRoomWires) {
                        port.createCronClient(cronProfile) { authorizedCronRoomWires }
                    }
                ScheduledTasksScreen(
                    scheduleNavigation = homeNav.scheduleNavigation,
                    client = splitCronClient,
                    onBack = closePane,
                    onUnauthorized = { port.onUnauthorized(target.capturedAuth) },
                    cache = port.workspaceCacheFor(cronProfile),
                    drafts = port.scheduledDrafts,
                    executionBot = cronProfile,
                    onInquiry = { openScheduledInquiry(it, target.capturedAuth, null) },
                    cacheForProfile = { port.workspaceCacheFor(it) },
                    avatars = port.profiles.avatars,
                    authorizedBots = authorizedBotPairs,
                    onLoadMultiBotJobs =
                        if (authorizedBotPairs.size >= 2) {
                            { force, publish ->
                                port.loadMultiBotCron(
                                    excludeProfile = cronProfile,
                                    authorizedBots = authorizedBotPairs,
                                    force = force,
                                    onAvailable = publish,
                                )
                            }
                        } else {
                            null
                        },
                    clientForProfile = { owner ->
                        port.createCronClient(owner) { authorizedCronRoomWires }
                    },
                    hostedGroupTargets = hostedGroupCronTargets,
                    onLoadCatalog = { owner ->
                        port.sprint.loadModelCatalog(
                            owner,
                            target.capturedAuth,
                            force = true,
                            onUnauthorized = port::onUnauthorized,
                        )
                    },
                    catalogForProfile = { owner -> port.sprint.modelCatalogFor(owner) },
                    isSplitSecondary = true,
                )
            }
        SplitSecondaryPane.LIBRARY -> {
            LaunchedEffect(Unit) { port.wave2.refreshLibraryArtifacts() }
            LibraryArtifactsScreen(
                artifacts = port.accountLibrary.visible,
                actions = libraryActions,
                isSplitPane = true,
                refreshing = port.state.directory.manualRefreshing,
                onRefresh = {
                    port.wave2.refreshLibraryArtifacts()
                    port.refreshLibraryDirectory()
                },
                onBack = closePane,
            )
        }
    }
}

@Composable
internal fun ChatTopBarAndSplitChrome(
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
    controlSync: RootChatControlSync,
    port: ChatSplitTopBarPort,
    inputTask: ChatInputTaskPort,
    historyLoader: SessionHistoryLoader,
    activity: MainActivity,
    homeNav: RootHomeNavigationOwner,
    attachmentIntake: AttachmentIntake,
    turnCommands: RootTurnCommands,
    displaySettings: TranscriptDisplaySettings,
    transcriptTools: TranscriptToolController,
    forkContext: String?,
    forkCoordinator: RootForkAndInquiryCoordinator,
    groupWorkgroup: GroupAndWorkgroupState,
    firstQuestionUi: FirstQuestionPlacementUi,
    sharedContent: SharedContentInbox?,
    searchHost: RootSearchNavigationHost,
    timelineReading: TimelineReading,
    feedController: RootMessageFeedController,
    resultAccess: RootResultAndInboxAccess,
    resultCoordinator: RootResultAndInboxCoordinator,
    libraryActions: LibraryActions,
    openSidebar: () -> Unit,
    hasPendingReview: () -> Boolean,
    localSnapshot: (SessionState) -> UnreadSnapshot,
    revealQuestion: (TimelineLocation?) -> Unit,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal?) -> Unit,
    content: @Composable ColumnScope.(ChatTopBarAndSplitChromeState) -> Unit,
) {
    val parity = homeNav.parity
    val navigation = homeNav.navigation
    val scheduleNavigation = homeNav.scheduleNavigation
    val drawer = homeNav.drawer
    val sessionNavigation = homeNav.sessionNavigation
    val authority =
        resolveChatSessionAuthority(
            port = port,
            session = session,
            currentRoom = currentRoom,
            uiAuth = uiAuth,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            activeChatProfile = activeChatProfile,
        )
    val target =
        rememberActiveChatSessionTarget(
            state = port.state,
            session = session,
            capturedAuth = uiAuth,
            profile = activeChatProfile,
            room = currentRoom,
            minimal = port.botPreferences.activeMode == UsageMode.Minimal,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            isPrivateAuthority = authority.isPrivateAuthority,
            access = port.access,
            historyLoader = historyLoader,
            roomSlot = currentRoomSlot,
            toolsEditable = toolsEditable,
            transcriptAvailable = transcriptAvailable,
        )
    val choices =
        rememberRootChatSessionChoicesHost(
            target = target,
            port = port,
            controlSync = controlSync,
            authority = authority,
            parity = parity,
            navigation = navigation,
        )
    val draftTargets =
        rememberChatDraftTargets(
            target = target,
            port = inputTask,
            homeNav = homeNav,
            lifecycle = activity.lifecycle,
            attachmentIntake = attachmentIntake,
            turnCommands = turnCommands,
        )
    val structuredActions =
        buildRootStructuredActions(
            target = target,
            state = port.state,
            groups = port.groups,
            currentRoomSlot = currentRoomSlot,
            roomProfile = roomProfile,
            toolsEditable = toolsEditable,
            forkContext = forkContext,
            destination = draftTargets.destination,
            referenceControls = draftTargets.referenceControls,
            transcriptTools = transcriptTools,
            forkCoordinator = forkCoordinator,
            groupWorkgroup = groupWorkgroup,
            taskAccess = port.taskAccess,
            showMeeting = showMeeting,
        )
    val sprint = port.sprint
    val wave2 = port.wave2
    val taskAccess = port.taskAccess
    val verifiedRoutes = port.access.verifiedRoutes
    val authorizedBotPairs = authorizedBotPairs(verifiedRoutes, port.profiles.summaries)
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .imePadding()
            .chatExternalKeyboardShortcuts(
                target = target,
                activity = activity,
                homeNav = homeNav,
                port = inputTask,
                transcriptTools = transcriptTools,
                authorizedBots = authorizedBotPairs,
                openSidebar = openSidebar,
                hasPendingReview = hasPendingReview,
            ),
    ) {
        val chatHeight = maxHeight
        val splitAvailability =
            rememberSplitWorkspaceAvailability(
                target = target,
                port = port,
                maxWidthDp = maxWidth.value,
                maxHeightDp = chatHeight.value,
            )
        val availableSplitPanes = splitAvailability.availablePanes
        val targetProfile = target.profile
        val splitSubagentRoster =
            visibleSplitSubagentRoster(sprint, taskAccess, targetProfile, session)
        val currentGroupWorking = target.room?.let { port.groups.history(it).working } == true
        val controlRoute = taskAccess.routeEpoch
        val controlTarget = taskAccess.locate(session)
        val visibleChatTitle =
            target.room?.name
                ?: session.visiblePrivateTitle(target.showVerifiedHistory, LocalResources.current)
        val menuRevision = session.accessRevision
        val roomKey = target.room?.key
        val activeSplitPane = wave2.splitState.activePane
        val canRefreshPanelContext =
            target.isPrivateAuthority &&
                targetProfile != null &&
                session.sessionId != null &&
                !session.placeholderSid
        val onOpenPanel: (() -> Unit)? =
            targetProfile?.takeIf { canRefreshPanelContext }?.let { profile ->
                { sprint.refreshContextSummary(session, profile, target.capturedAuth, port::onUnauthorized) }
            }
        val onCompactContextAccepted: (() -> Boolean)? =
            choices.compactActiveSession?.let { compact ->
                {
                    val accepted =
                        targetProfile != null &&
                            target.isCurrent() &&
                            taskAccess.routeEpoch == controlRoute &&
                            target.ownsTask(taskAccess, controlTarget, requireActionable = true) &&
                            port.botPreferences.activeMode != UsageMode.Minimal &&
                            navigation.page == HomePage.Chat &&
                            target.canChatNow(targetProfile) &&
                            session.controlsAvailable(targetProfile) &&
                            sprint.compactingSessionKey == null &&
                            !target.isDeniedNow()
                    if (accepted) compact()
                    accepted
                }
            }
        val btwExchanges =
            if (target.isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList()
        val backgroundTasks =
            if (target.isPrivateAuthority) wave2.backgroundTasksBySession[session.key].orEmpty() else emptyList()
        val panelOwner = "${target.capturedAuth}:${session.key}:${roomKey.orEmpty()}"
        val panelRequestKey = Triple(session, target.capturedAuth, menuRevision)
        var subagentRequest by remember(panelOwner, panelRequestKey) {
            mutableStateOf<SubagentReadingRequest?>(null)
        }
        val renderPane: @Composable (SplitSecondaryPane, () -> Unit) -> Unit = { pane, closePane ->
            SplitSecondaryPaneContent(
                port = port,
                target = target,
                pane = pane,
                subagentRequest = subagentRequest,
                consumeSubagentRequest = { subagentRequest = null },
                closePane = closePane,
                homeNav = homeNav,
                scheduleProfile = scheduleProfile,
                authorizedBotPairs = authorizedBotPairs,
                authority = authority,
                controlTarget = controlTarget,
                libraryActions = libraryActions,
                openScheduledInquiry = forkCoordinator::openScheduledInquiry,
            )
        }
        val openAgentsDestination: (ChatPanelMotion?) -> Unit = { targetPanel ->
            when {
                targetPanel?.showTasks() == true -> Unit
                activeSplitPane != null && SplitSecondaryPane.SUBAGENT in availableSplitPanes ->
                    wave2.selectSplitPane(SplitSecondaryPane.SUBAGENT, availableSplitPanes)
                else -> parity.openRoute(ParityRoute.CommandCenter)
            }
        }
        val openSubagentRequest: (ChatPanelMotion?, SubagentReadingRequest) -> Unit = { targetPanel, request ->
            if (targetPanel != null) {
                if (targetPanel.showTasks()) subagentRequest = request
            } else if (activeSplitPane != null) {
                wave2.selectSplitPane(SplitSecondaryPane.SUBAGENT, availableSplitPanes)
                subagentRequest = request
            }
        }

        fun currentChatItem(): SessionSidebarItem? =
            resolveCurrentChatSidebarItem(
                target = target,
                port = port,
                menuRevision = menuRevision,
                editRows = feedController.editRows,
            )
        ChatSidePanel(
            scheduleNavigation = scheduleNavigation,
            owner = panelOwner,
            enabled =
                !target.minimal &&
                    target.historyReady &&
                    activeSplitPane == null &&
                    !transcriptTools.isOpen &&
                    drawer.currentValue == DrawerValue.Closed &&
                    drawer.targetValue == DrawerValue.Closed &&
                    navigation.workspace == null,
            panes = availableSplitPanes,
            secondary = renderPane,
            contextSummary = authority.activeContextSummary,
            contextLoading = canRefreshPanelContext && sprint.contextLoading(session.key),
            onOpenPanel = onOpenPanel,
            onCompactContextAccepted = onCompactContextAccepted,
            compactingContext = sprint.compactingSessionKey == session.key,
            onOpenUsageAnalytics = { parity.openRoute(ParityRoute.Analytics) },
            btwExchanges = btwExchanges,
            onDismissBtw = { taskId -> sprint.dismissBtw(session.key, taskId) },
            backgroundTasks = backgroundTasks,
            onDismissBackgroundTask = { taskId -> wave2.dismissBackgroundTask(session.key, taskId) },
        ) { sidePanel, panelVisible ->
            val chatBtwCount = btwExchanges.size
            val chatBgCount = backgroundTasks.size
            var seenBtwCount by remember(session.key) { mutableIntStateOf(chatBtwCount) }
            var seenBgCount by remember(session.key) { mutableIntStateOf(chatBgCount) }
            LaunchedEffect(session.key, chatBtwCount, chatBgCount) {
                val added = chatBtwCount > seenBtwCount || chatBgCount > seenBgCount
                seenBtwCount = chatBtwCount
                seenBgCount = chatBgCount
                if (added) sidePanel?.showTasks()
            }
            SplitWorkspaceLayout(
                scheduleNavigation = scheduleNavigation,
                backEnabled =
                    navigation.workspace == null &&
                        !drawer.isOpen &&
                        !transcriptTools.isOpen &&
                        !panelVisible,
                activePane = activeSplitPane,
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
                        libraryCount = port.accountLibrary.visible.size,
                        analyticsPeriodDays =
                            wave2.usage.selectedDays(wave2.analyticsOwner(targetProfile, target.capturedAuth)),
                    )
                },
                secondaryContent = { pane -> renderPane(pane, wave2::closeSplit) },
                accountKey = port.accountKey,
                manualExpandedOverride = wave2.splitState.manualExpandedOverride,
                onManualExpandedOverrideChange = wave2::updateSplitManualExpandedOverride,
            ) {
                val renameMutations = feedController.sidebarMutations
                var renaming by remember(session, uiAuth, menuRevision) {
                    mutableStateOf<ChatTitleRequest?>(null)
                }
                renaming?.let { request ->
                    val item = request.current(currentChatItem())
                    SessionEditDialog(
                        ChatEdit.Rename,
                        item,
                        request.target.physical,
                        renameMutations,
                        resolveSidebarRowActionPolicy(item, false, renameMutations, null),
                        initialTitle = request.argument,
                        onSaved = request::clearCommand,
                        recheck = { review ->
                            if (renaming !== request || !port.access.canChat(session.botProfile)) {
                                null
                            } else {
                                request.current(currentChatItem())?.takeIf { current ->
                                    review.allows(
                                        current,
                                        resolveSidebarRowActionPolicy(current, false, renameMutations, null),
                                    )
                                }
                            }
                        },
                    ) { renaming = null }
                }
                val titleUi =
                    resolveChatTopBarTitleState(
                        target = target,
                        port = port,
                        currentInstanceName = feedController.currentInstanceName,
                        currentGroupWorking = currentGroupWorking,
                        compactHeight = splitAvailability.compactHeight,
                        visibleChatTitle = visibleChatTitle,
                        taskSnapshot = resultAccess.taskSnapshot,
                        onOpenBotQuickPanel = { bot ->
                            parity.openChatOverlay(ParityChatOverlay.AgentQuickPanel(bot))
                        },
                    )
                val closeSplitOrBackInPane: () -> Unit = {
                    if (!scheduleNavigation.backInPane()) wave2.closeSplit()
                }
                val onBackToMessages: (() -> Unit)? =
                    when {
                        activeSplitPane != null -> closeSplitOrBackInPane
                        navigation.canReturnFromChat(target.minimal) -> homeNav::backToMessages
                        else -> null
                    }
                val canToggleSplit = splitAvailability.windowAllowed && availableSplitPanes.isNotEmpty()
                val onToggleSplit: () -> Unit = {
                    if (scheduleNavigation.canLeavePane()) wave2.toggleSplit(availableSplitPanes)
                }
                val dashboardAccount = port.dashboardAccount
                Column(Modifier.fillMaxSize()) {
                    FirstQuestionBannerHost(
                        placement = firstQuestionUi.host,
                        sharedContent = sharedContent,
                        visible = firstQuestionUi.inline,
                        direct = firstQuestionUi.direct,
                        shareLocale = firstQuestionUi.shareLocale,
                        accountLabel = firstQuestionUi::shareAccountLabel,
                        session = session,
                        state = port.state,
                        canPlace = firstQuestionUi::canPlace,
                    )
                    if (!transcriptTools.isShareActive) {
                        val renameItem = currentChatItem()
                        val renamePolicy =
                            resolveSidebarRowActionPolicy(renameItem, false, renameMutations, null)
                        val renameKey = renameItem?.let(::resolveSidebarPhysicalSessionId)
                        val renameTitleAction: (suspend (String) -> Result<Unit>)? =
                            if (target.room == null &&
                                target.showVerifiedHistory &&
                                renameItem != null &&
                                renameKey != null &&
                                renamePolicy.canRename &&
                                renameMutations.onRename != null
                            ) {
                                { newTitle ->
                                    saveChatTitle(renameItem, currentChatItem(), renameMutations, newTitle)
                                }
                            } else {
                                null
                            }
                        TopBar(
                            title = titleUi.visibleTitle,
                            instance = titleUi.instanceName,
                            minimal = titleUi.minimal,
                            onSearch = homeNav::openSearch,
                            searchController = parity.commandPaletteController,
                            renameSessionKey =
                                listOf(
                                    session,
                                    uiAuth,
                                    menuRevision,
                                    renameKey,
                                    renameKey?.first?.let(port.profiles::avatarGrant),
                                ),
                            renamePause = renamePolicy.shelfIssue.renamePause(),
                            renameTitle = renameItem?.title,
                            retainRename = {
                                val owner = ChatMenuTarget(renameItem, renameMutations.retainEdit)
                                val retained = { owner.accepts(currentChatItem()) }
                                retained
                            },
                            onRenameTitle = renameTitleAction,
                            botIdentity = {
                                val bot = titleUi.activeChatProfile
                                val openPanel = titleUi.onOpenBotQuickPanel
                                if (titleUi.showPrivateBotIdentity && bot != null && openPanel != null) {
                                    AgentAvatarLongPressTarget(
                                        profileId = bot,
                                        size = 34.dp,
                                        onClick = { openPanel(bot) },
                                        onLongPress = { openPanel(bot) },
                                        modifier = Modifier.size(48.dp).testTag("chat-bot-avatar"),
                                        contentDescription =
                                            LocalHermesLocale.current
                                                .mobileGrantLabels
                                                .openPartnerQuickActions,
                                        bitmap = titleUi.avatarBitmap,
                                        working = titleUi.privateWorking,
                                    )
                                }
                            },
                            botLabel = titleUi.botLabel,
                            execution = titleUi.executionStatus,
                            otherSessionsAttention = titleUi.otherSessionsAttention,
                            onOpenSidebar = openSidebar,
                            onBackToMessages = onBackToMessages,
                            splitOpen = activeSplitPane != null,
                            onToggleSplit = onToggleSplit.takeIf { canToggleSplit },
                            overflow = { showSplitInMenu ->
                                if (titleUi.minimal) {
                                    MinimalConversationMenu(
                                        sessionNavigation::newChat,
                                        homeNav::navigateTab,
                                        homeNav::openDirectory,
                                    )
                                } else {
                                    key(
                                        uiAuth,
                                        session.key,
                                        roomKey,
                                        menuRevision,
                                        titleUi.activeChatProfile,
                                    ) {
                                        val bubbleAction =
                                            if (target.room == null && dashboardAccount != null) {
                                                rememberBubbleAction(
                                                    activity,
                                                    port.state,
                                                    session,
                                                    preference = port.botPreferences::runningInput,
                                                    allowed = { s ->
                                                        target.isAuthCurrent() &&
                                                            activity.dashboard.account === dashboardAccount &&
                                                            target.canChatNow(s.botProfile) &&
                                                            target.canEditTargetNow(s) &&
                                                            !target.isDeniedNow(s) &&
                                                            s.projectStart == null &&
                                                            s.pendingInquiry == null &&
                                                            target.roomSlotOf(s)?.let(port.groups::roomForDraft) == null
                                                    },
                                                    send = { s, text ->
                                                        deliverBubbleText(
                                                            s,
                                                            text,
                                                            port.botPreferences.runningInput(),
                                                            steer = { turn, card ->
                                                                steerPrompt(port.state, s, turn, text, card) {
                                                                    target.isAuthCurrent() &&
                                                                        target.canChatNow(s.botProfile) &&
                                                                        !target.isDeniedNow(s)
                                                                }
                                                            },
                                                        ) { message ->
                                                            turnCommands.sendPlainText(
                                                                s,
                                                                message,
                                                                Api.newIdempotencyKey(),
                                                            )
                                                        }
                                                    },
                                                    visit = { s ->
                                                        val snapshot = localSnapshot(s)
                                                        sessionNavigation.switchTo(s.key)
                                                        homeNav.revealDestinationChat()
                                                        if (port.state.current === s) {
                                                            resultAccess.reads.entering(s, snapshot)
                                                        }
                                                    },
                                                )
                                            } else {
                                                null
                                            }
                                        ChatOverflowMenu(
                                            onNewChat = sessionNavigation::newChat,
                                            onDirectory = homeNav::openDirectory,
                                            onRecents = openSidebar,
                                            splitOpen = activeSplitPane != null,
                                            onToggleSplit =
                                                if (showSplitInMenu && canToggleSplit) {
                                                    onToggleSplit
                                                } else {
                                                    null
                                                },
                                            bubbleOpen = SessionBubbleHost.current?.session === session,
                                            onBubble = bubbleAction,
                                            actions = structuredActions,
                                            target = ::currentChatItem,
                                            organization = port.organization,
                                            mutations = renameMutations,
                                            forkChildKeys = feedController.archivedForkChildKeys,
                                        ) { tools, dismiss ->
                                            SessionToolsSheet(
                                                title = titleUi.visibleTitle,
                                                settings = displaySettings,
                                                actions = tools,
                                                onDismiss = dismiss,
                                                parameterState = authority.activeParamState,
                                                onOpenModelParameters = choices.openModelParameters,
                                                contextSummary = authority.activeContextSummary,
                                                onOpenContextUsage = choices.openContextUsage,
                                            ) {
                                                val roomReview = resultAccess.roomResultReview()
                                                if (roomReview != null) {
                                                    RoomResultTool(roomReview, resultAccess.resultEntries) { result ->
                                                        resultCoordinator.showResultDetails(result, dismiss)
                                                    }
                                                }
                                                val editable = port.access.canEditTarget(session)
                                                ConversationTools(
                                                    profile =
                                                        targetProfile?.takeIf {
                                                            target.historyReady && target.canDisplayProfileNow(it)
                                                        },
                                                    review = resultAccess.privateChatReview(),
                                                    editable = editable,
                                                    canUseQueue = target.room == null && editable,
                                                    openOverlay = { targetOverlay ->
                                                        dismiss()
                                                        if (target.isCurrent()) parity.openChatOverlay(targetOverlay)
                                                    },
                                                    openPage = { targetRoute ->
                                                        dismiss()
                                                        if (target.isCurrent()) parity.openRoute(targetRoute)
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                            compactHeight = titleUi.compactHeight,
                        )
                    }

                    fun openTitleRename(
                        request: ComposerCommand,
                        sameEditor: () -> Boolean,
                    ): Boolean {
                        renaming =
                            ChatTitleRequest.open(
                                request,
                                currentChatItem(),
                                renameMutations,
                                sameEditor,
                            )
                        return renaming != null
                    }
                    val topBarActions =
                        RootChatTopBarActions(
                            currentChatItem = ::currentChatItem,
                            openTitleRename = ::openTitleRename,
                            openTitleRenameOrNotice = { request, sameEditor ->
                                if (!openTitleRename(request, sameEditor)) {
                                    session.queueNotice = "请先刷新对话列表，核对当前会话。"
                                }
                            },
                            openAgentsDestination = openAgentsDestination,
                            openSubagentRequest = openSubagentRequest,
                        )
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        Column(Modifier.fillMaxSize()) {
                            content(
                                ChatTopBarAndSplitChromeState(
                                    target = target,
                                    authority = authority,
                                    choices = choices,
                                    draftTargets = draftTargets,
                                    chatHeight = chatHeight,
                                    availableSplitPanes = availableSplitPanes,
                                    sidePanel = sidePanel,
                                    panelVisible = panelVisible,
                                    topBarActions = topBarActions,
                                ),
                            )
                        }
                        RootTopSearchDropdownHost(
                            controller = parity.commandPaletteController,
                            searchState = homeNav.searchState,
                            searchHost = searchHost,
                            navigation = navigation,
                            state = port.state,
                            session = port.state.current,
                            profiles = port.profiles,
                            taskAccess = taskAccess,
                            minimal = target.minimal,
                            scheduleNavigation = scheduleNavigation,
                            scope = port.scope,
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

internal fun resolveCurrentChatSidebarItem(
    target: ActiveChatSessionTarget,
    port: ChatSplitTopBarPort,
    menuRevision: Long,
    editRows: SessionEditRows,
): SessionSidebarItem? {
    val session = target.session
    val state = port.state
    val profiles = port.profiles
    val routes = port.access.routes
    return if (!target.isAuthCurrent() ||
        profiles.loginExpired ||
        profiles.directoryDenied ||
        !session.matchesChatMenu(state.current, menuRevision) ||
        session.botProfile?.let(profiles::avatarGrant) == null ||
        target.isDeniedNow() ||
        !target.canListSessionsNow(session.botProfile) ||
        target.room != null ||
        !target.showVerifiedHistory ||
        session.botProfile !in routes
    ) {
        null
    } else {
        sessionSidebarItems(
            state,
            onLocal = {},
            onRemote = {},
            forkLinks = state.knownForkLinks,
            canDisplayProfile = { target.canListSessionsNow(it) },
            index = port.directoryIdentityIndex(),
        ).singleOrNull { it.selected }
            ?.takeIf {
                it.targetsHistory(session) &&
                    it.allowsSessionAccess(session.botProfile, port.taskAccess::sessionHidden)
            }?.withCurrentChatStatus(editRows)
    }
}

internal fun resolveChatTopBarTitleState(
    target: ActiveChatSessionTarget,
    port: ChatSplitTopBarPort,
    currentInstanceName: String,
    currentGroupWorking: Boolean,
    compactHeight: Boolean,
    visibleChatTitle: String,
    taskSnapshot: CommandCenterSnapshot,
    onOpenBotQuickPanel: ((String) -> Unit)?,
): ChatTitleState {
    val session = target.session
    val currentRoom = target.room
    val activeChatProfile = target.profile
    val profiles = port.profiles
    val groups = port.groups
    val privateStatus =
        if (currentRoom == null && target.showVerifiedHistory && !session.previewUnavailable) {
            val activityStatus =
                activeChatProfile?.takeIf { target.canDisplayProfileNow(it) }?.let {
                    port
                        .directoryIdentityIndex()
                        .sessionActivity(session, port.state.directory.activities)
                }
            port.displayStatus(session, activityStatus)
        } else {
            SessionDisplayStatus.Idle
        }
    val otherSessionsAttention =
        !target.minimal &&
            taskSnapshot.items.any { item ->
                item.needsAttention &&
                    port.taskAccess.resolve(item.source.location, sameTurn = true) !== session
            }
    val identityBot =
        if (!target.minimal &&
            currentRoom == null &&
            target.showVerifiedHistory &&
            !session.previewUnavailable
        ) {
            activeChatProfile?.takeIf { target.canDisplayProfileNow(it) }
        } else {
            null
        }
    val botLabel =
        if (target.showSessionHistory &&
            (currentRoom == null || groups.canReadRoom(currentRoom))
        ) {
            (currentRoom?.profile ?: activeChatProfile)
                ?.takeIf { target.canDisplayProfileNow(it) }
                ?.let { bot ->
                    profiles.summaries[bot]?.label?.takeIf(String::isNotBlank) ?: bot
                }
        } else {
            null
        }
    val executionStatus =
        when {
            !target.showSessionHistory -> null
            currentRoom == null -> privateStatus
            !groups.canReadRoom(currentRoom) -> null
            groups.history(currentRoom).actions.any { it.kind == "approval" } ->
                SessionDisplayStatus.NeedsConfirmation
            currentGroupWorking -> SessionDisplayStatus.Thinking
            else -> null
        }
    return ChatTitleState(
        visibleTitle = visibleChatTitle,
        instanceName = currentInstanceName,
        minimal = target.minimal,
        showPrivateBotIdentity = identityBot != null,
        activeChatProfile = identityBot ?: activeChatProfile,
        avatarBitmap = identityBot?.let(profiles.avatars::get),
        privateWorking = privateStatus == SessionDisplayStatus.Thinking,
        botLabel = botLabel,
        executionStatus = executionStatus,
        otherSessionsAttention = otherSessionsAttention,
        compactHeight = compactHeight,
        onOpenBotQuickPanel = onOpenBotQuickPanel,
    )
}

internal fun handleChatReplyJump(
    target: ActiveChatSessionTarget,
    location: TimelineLocation,
    timelineReading: TimelineReading,
    inboxState: RootResultAndInboxState,
) {
    if (target.canReadHistoryNow() &&
        location.belongsTo(target.session)
    ) {
        if (location.reply?.message?.author != "user") {
            timelineReading.navigator.questionsOnlyReadingMode = false
        }
        inboxState.requestLocation(location)
    }
}

internal fun visibleSplitSubagentRoster(
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    profile: String?,
    session: SessionState,
): List<SubagentRosterItem> {
    if (profile == null) return emptyList()
    val ids = setOfNotNull(session.sessionId, session.historySessionId, session.storedSessionId)
    if (ids.isEmpty()) return emptyList()
    return sprint.subagentRosters[profile]
        .orEmpty()
        .filter { it.sessionId in ids }
        .filterNot { item ->
            taskAccess.sessionHidden(profile, item.sessionId) ||
                taskAccess.sessionHidden(profile, item.subagentId)
        }
}

internal fun shouldShowMinimalPendingGroupBanner(
    minimal: Boolean,
    chatHeightDp: Float,
    hasLiveTurn: Boolean,
): Boolean = minimal && (chatHeightDp >= 390f || chatHeightDp >= 260f && !hasLiveTurn)

@Composable
internal fun MinimalPendingGroupBanner(
    minimal: Boolean,
    chatHeight: Dp,
    hasLiveTurn: Boolean,
    pendingGroupBanner: @Composable () -> Unit,
) {
    if (shouldShowMinimalPendingGroupBanner(minimal, chatHeight.value, hasLiveTurn)) {
        pendingGroupBanner()
    }
}

internal fun resolveActiveChatLiveMetrics(
    activeChatProfile: String?,
    primaryBot: String?,
    activeParamState: SessionParameterState?,
    activeContextSummary: SessionContextSummary?,
    sprint: SprintWorkspaceController,
    includeCatalogFallback: Boolean = true,
    defaultProfileFallback: String? = "default",
): SessionLiveMetrics {
    val activeChatBotKey = activeChatProfile ?: primaryBot ?: defaultProfileFallback
    val fallbackModel =
        if (includeCatalogFallback && activeChatBotKey != null) {
            sprint.modelCatalogFor(activeChatBotKey)?.currentModel?.ifBlank { null }
        } else {
            null
        }
    return SessionLiveMetrics(
        model =
            activeParamState?.model?.ifBlank { null }
                ?: activeContextSummary?.model?.ifBlank { null }
                ?: fallbackModel,
        activeProfile = activeChatBotKey,
        reasoningEffort = activeParamState?.reasoningEffort,
        cacheReadTokens = activeContextSummary?.cacheReadTokens,
        cacheHitRate = activeParamState?.promptCacheHitPercent?.let { it / 100.0 },
        contextUsedTokens = activeContextSummary?.knownUsedTokens,
        contextWindowTokens = activeContextSummary?.maxTokens?.takeIf { it > 0 },
        contextEstimated = activeContextSummary?.estimated == true,
        tokensPerSecond = activeContextSummary?.tokensPerSecond,
    )
}

internal fun buildSubagentReader(
    target: ActiveChatSessionTarget,
    availableSplitPanes: Set<SplitSecondaryPane>,
    sidePanel: ChatPanelMotion?,
    activeSplitPane: SplitSecondaryPane?,
    scheduleNavigation: ScheduleNavigation,
    onOpenSubagentRequest: (ChatPanelMotion?, SubagentReadingRequest) -> Unit,
): ((SubagentReadingRequest) -> Unit)? =
    if (SplitSecondaryPane.SUBAGENT !in availableSplitPanes ||
        sidePanel == null &&
        activeSplitPane == null ||
        target.room != null ||
        !target.showVerifiedHistory ||
        target.minimal
    ) {
        null
    } else {
        { request ->
            if (target.isCurrentUnforked() &&
                target.canDisplayProfileNow(target.profile) &&
                !target.session.previewUnavailable &&
                scheduleNavigation.canLeavePane()
            ) {
                onOpenSubagentRequest(sidePanel, request)
            }
        }
    }
