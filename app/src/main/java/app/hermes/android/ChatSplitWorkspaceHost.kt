package app.hermes.android

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.isActive

@Stable
internal interface ChatSplitWorkspacePort {
    val accountKey: String
    val state: ChatState
    val profiles: BotProfileStore
    val access: RootSessionAccessPolicy
    val botPreferences: BotProfilePreferences
    val chatContracts: Map<String, NativeChatContract>
    val sprint: SprintWorkspaceController
    val wave2: Wave2WorkspaceController
    val taskAccess: TaskAccess
    val groups: HostedGroups
    val accountLibrary: AccountLibrary
    val scheduledDrafts: ScheduledDraftStore
    val cronClientKey: Any

    fun onUnauthorized(authGen: Int)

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
internal data class ChatSplitChromeState(
    val chatHeight: Dp,
    val compactHeight: Boolean,
    val availableSplitPanes: Set<SplitSecondaryPane>,
    val activeSplitPane: SplitSecondaryPane?,
    val sidePanel: ChatPanelMotion?,
    val panelVisible: Boolean,
    val canToggleSplit: Boolean,
    val onToggleSplit: () -> Unit,
    val onCloseSplitOrBackInPane: () -> Unit,
    val openAgentsDestination: (ChatPanelMotion?) -> Unit,
    val openSubagentRequest: (ChatPanelMotion?, SubagentReadingRequest) -> Unit,
)

private data class SplitSubagentFeed(
    val roster: List<SubagentRosterItem>,
    val btwExchanges: List<BtwExchange>,
    val backgroundTasks: List<BackgroundTaskItem>,
    val onDismissBtw: (String) -> Unit,
    val onDismissBackgroundTask: (String) -> Unit,
)

internal fun canAcceptPanelContextCompact(
    target: ActiveChatSessionTarget,
    groups: HostedGroups,
    taskAccess: TaskAccess,
    controlRoute: Long,
    controlTarget: TaskLocation?,
    botPreferences: BotProfilePreferences,
    navigation: MobileNavigation,
    sprint: SprintWorkspaceController,
): Boolean {
    val targetProfile = target.profile
    return targetProfile != null &&
        target.room == null &&
        target.isLockedTargetCurrent(groups) &&
        taskAccess.routeEpoch == controlRoute &&
        target.ownsTask(taskAccess, controlTarget, requireActionable = true) &&
        botPreferences.activeMode != UsageMode.Minimal &&
        navigation.page == HomePage.Chat &&
        navigation.workspace == null &&
        target.canChatNow(targetProfile) &&
        target.session.controlsAvailable(targetProfile) &&
        sprint.compactingSessionKey == null &&
        !target.isDeniedNow()
}

@Composable
private fun SplitSecondaryPaneContent(
    port: ChatSplitWorkspacePort,
    target: ActiveChatSessionTarget,
    pane: SplitSecondaryPane,
    subagentRequest: SubagentReadingRequest?,
    consumeSubagentRequest: () -> Unit,
    closePane: () -> Unit,
    homeNav: RootHomeNavigationOwner,
    authority: ChatSessionAuthoritySnapshot,
    controlTarget: TaskLocation?,
    subagentFeed: SplitSubagentFeed,
    openScheduledInquiry: (ScheduledInquiry, Int, String?) -> Boolean,
) {
    val primaryBot = port.profiles.directory?.defaultProfile
    val verifiedRoutes = port.access.verifiedRoutes
    val authorizedBotPairs = authorizedBotPairs(verifiedRoutes, port.profiles.summaries)
    val scheduleProfile = target.room?.profile ?: target.session.botProfile ?: port.access.nextRoute()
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
                        drawer.targetValue == DrawerValue.Closed &&
                        target.isLockedTargetCurrent(port.groups)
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
                val splitWorktrees = port.sprint.worktrees[session.key].orEmpty()
                val parent = session.sessionId ?: session.key

                fun stillCurrent() =
                    target.isLockedTargetCurrent(port.groups) &&
                        !target.crossesForkNow() &&
                        target.canDisplayProfileNow(profile) &&
                        !target.isDeniedNow() &&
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
                        roster = subagentFeed.roster,
                        worktrees = splitWorktrees,
                        controller = port.sprint,
                        sessionActions = null,
                        btwExchanges = subagentFeed.btwExchanges,
                        onDismissBtw = subagentFeed.onDismissBtw,
                        backgroundTasks = subagentFeed.backgroundTasks,
                        onDismissBackgroundTask = subagentFeed.onDismissBackgroundTask,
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
            LaunchedEffect(port.wave2) { port.wave2.refreshLibraryArtifacts() }
            LibraryArtifactsScreen(
                artifacts = port.accountLibrary.visible,
                actions = homeNav.libraryActions(),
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
internal fun ChatSplitWorkspaceHost(
    chatPrep: RootActiveChatPrep,
    port: ChatSplitWorkspacePort,
    compactActiveSession: (() -> Unit)?,
    homeNav: RootHomeNavigationOwner,
    openScheduledInquiry: (ScheduledInquiry, Int, String?) -> Boolean,
    activity: MainActivity,
    openSidebar: () -> Unit,
    hasPendingReview: () -> Boolean,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.(ChatSplitChromeState) -> Unit,
) {
    val target = chatPrep.target
    val session = target.session
    val navigation = homeNav.navigation
    val scheduleNavigation = homeNav.scheduleNavigation
    val sprint = port.sprint
    val wave2 = port.wave2
    val taskAccess = port.taskAccess
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .imePadding()
            .chatExternalKeyboardShortcuts(
                target = target,
                activity = activity,
                homeNav = homeNav,
                profiles = port.profiles,
                transcriptTools = chatPrep.readingSession.transcriptTools,
                authorizedBots = authorizedBotPairs(port.access.verifiedRoutes, port.profiles.summaries),
                openSidebar = openSidebar,
                hasPendingReview = hasPendingReview,
            ).then(modifier),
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
        val controlRoute = taskAccess.routeEpoch
        val controlTarget = taskAccess.locate(session)
        val roomKey = target.room?.key
        val activeSplitPane = wave2.splitState.activePane
        val canRefreshPanelContext =
            target.isPrivateAuthority &&
                targetProfile != null &&
                session.sessionId != null &&
                !session.placeholderSid
        val onOpenPanel: (() -> Unit)? =
            targetProfile?.takeIf { canRefreshPanelContext }?.let { profile ->
                {
                    if (target.isLockedTargetCurrent(port.groups) &&
                        target.isPrivateAuthority &&
                        !target.crossesForkNow() &&
                        target.canDisplayProfileNow(profile) &&
                        !target.isDeniedNow()
                    ) {
                        sprint.refreshContextSummary(session, profile, target.capturedAuth, port::onUnauthorized)
                    }
                }
            }
        val onCompactContextAccepted: (() -> Boolean)? =
            compactActiveSession?.let { compact ->
                {
                    val accepted =
                        canAcceptPanelContextCompact(
                            target = target,
                            groups = port.groups,
                            taskAccess = taskAccess,
                            controlRoute = controlRoute,
                            controlTarget = controlTarget,
                            botPreferences = port.botPreferences,
                            navigation = navigation,
                            sprint = sprint,
                        )
                    if (accepted) compact()
                    accepted
                }
            }
        val btwExchanges =
            if (target.isPrivateAuthority) sprint.btwExchanges[session.key].orEmpty() else emptyList()
        val backgroundTasks =
            if (target.isPrivateAuthority) wave2.backgroundTasksBySession[session.key].orEmpty() else emptyList()
        val onDismissBtw: (String) -> Unit = { taskId ->
            if (target.isLockedTargetCurrent(port.groups) &&
                target.isPrivateAuthority &&
                target.canDisplayProfileNow(target.profile) &&
                !target.isDeniedNow()
            ) {
                sprint.dismissBtw(session.key, taskId)
            }
        }
        val onDismissBackgroundTask: (String) -> Unit = { taskId ->
            if (target.isLockedTargetCurrent(port.groups) &&
                target.isPrivateAuthority &&
                target.canDisplayProfileNow(target.profile) &&
                !target.isDeniedNow()
            ) {
                wave2.dismissBackgroundTask(session.key, taskId)
            }
        }
        val subagentFeed =
            SplitSubagentFeed(
                roster = splitSubagentRoster,
                btwExchanges = btwExchanges,
                backgroundTasks = backgroundTasks,
                onDismissBtw = onDismissBtw,
                onDismissBackgroundTask = onDismissBackgroundTask,
            )
        val panelOwner = "${target.capturedAuth}:${session.key}:${roomKey.orEmpty()}"
        val panelRequestKey = Triple(session, target.capturedAuth, target.accessRevision)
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
                authority = chatPrep.authority,
                controlTarget = controlTarget,
                subagentFeed = subagentFeed,
                openScheduledInquiry = openScheduledInquiry,
            )
        }
        val openAgentsDestination: (ChatPanelMotion?) -> Unit = { targetPanel ->
            if (target.isLockedTargetCurrent(port.groups) &&
                port.botPreferences.activeMode != UsageMode.Minimal &&
                navigation.workspace == null &&
                scheduleNavigation.canLeavePane()
            ) {
                when {
                    targetPanel?.showTasks() == true -> Unit
                    activeSplitPane != null && SplitSecondaryPane.SUBAGENT in availableSplitPanes ->
                        wave2.selectSplitPane(SplitSecondaryPane.SUBAGENT, availableSplitPanes)
                    else -> homeNav.parity.openRoute(ParityRoute.CommandCenter)
                }
            }
        }
        val openSubagentRequest: (ChatPanelMotion?, SubagentReadingRequest) -> Unit = { targetPanel, request ->
            if (target.isLockedTargetCurrent(port.groups)) {
                if (targetPanel != null) {
                    if (targetPanel.showTasks()) subagentRequest = request
                } else if (activeSplitPane != null &&
                    SplitSecondaryPane.SUBAGENT in availableSplitPanes &&
                    scheduleNavigation.canLeavePane()
                ) {
                    wave2.selectSplitPane(SplitSecondaryPane.SUBAGENT, availableSplitPanes)
                    subagentRequest = request
                }
            }
        }
        val closeSplitOrBackInPane: () -> Unit = {
            if (!scheduleNavigation.backInPane()) wave2.closeSplit()
        }
        val canToggleSplit = splitAvailability.windowAllowed && availableSplitPanes.isNotEmpty()
        val onToggleSplit: () -> Unit = {
            if (target.isAuthCurrent() &&
                scheduleNavigation.canLeavePane() &&
                (
                    wave2.splitState.activePane != null ||
                        (port.botPreferences.activeMode != UsageMode.Minimal && navigation.workspace == null)
                )
            ) {
                wave2.toggleSplit(availableSplitPanes)
            }
        }
        ChatSidePanel(
            scheduleNavigation = scheduleNavigation,
            owner = panelOwner,
            enabled =
                !target.minimal &&
                    target.historyReady &&
                    activeSplitPane == null &&
                    !chatPrep.readingSession.transcriptTools.isOpen &&
                    homeNav.drawer.currentValue == DrawerValue.Closed &&
                    homeNav.drawer.targetValue == DrawerValue.Closed &&
                    navigation.workspace == null,
            panes = availableSplitPanes,
            secondary = renderPane,
            contextSummary = chatPrep.authority.activeContextSummary,
            contextLoading = canRefreshPanelContext && sprint.contextLoading(session.key),
            onOpenPanel = onOpenPanel,
            onCompactContextAccepted = onCompactContextAccepted,
            compactingContext = sprint.compactingSessionKey == session.key,
            onOpenUsageAnalytics = {
                if (target.isLockedTargetCurrent(port.groups) &&
                    port.botPreferences.activeMode != UsageMode.Minimal &&
                    navigation.workspace == null &&
                    scheduleNavigation.canLeavePane()
                ) {
                    homeNav.parity.openRoute(ParityRoute.Analytics)
                }
            },
            btwExchanges = subagentFeed.btwExchanges,
            onDismissBtw = subagentFeed.onDismissBtw,
            backgroundTasks = subagentFeed.backgroundTasks,
            onDismissBackgroundTask = subagentFeed.onDismissBackgroundTask,
        ) { sidePanel, panelVisible ->
            val chatBtwCount = subagentFeed.btwExchanges.size
            val chatBgCount = subagentFeed.backgroundTasks.size
            var seenBtwCount by remember(session.key) { mutableIntStateOf(chatBtwCount) }
            var seenBgCount by remember(session.key) { mutableIntStateOf(chatBgCount) }
            LaunchedEffect(session.key, chatBtwCount, chatBgCount) {
                val added = chatBtwCount > seenBtwCount || chatBgCount > seenBgCount
                seenBtwCount = chatBtwCount
                seenBgCount = chatBgCount
                if (added) sidePanel?.showTasks()
            }
            val splitChrome =
                ChatSplitChromeState(
                    chatHeight = chatHeight,
                    compactHeight = splitAvailability.compactHeight,
                    availableSplitPanes = availableSplitPanes,
                    activeSplitPane = activeSplitPane,
                    sidePanel = sidePanel,
                    panelVisible = panelVisible,
                    canToggleSplit = canToggleSplit,
                    onToggleSplit = onToggleSplit,
                    onCloseSplitOrBackInPane = closeSplitOrBackInPane,
                    openAgentsDestination = openAgentsDestination,
                    openSubagentRequest = openSubagentRequest,
                )
            SplitWorkspaceLayout(
                scheduleNavigation = scheduleNavigation,
                backEnabled =
                    navigation.workspace == null &&
                        !homeNav.drawer.isOpen &&
                        !chatPrep.readingSession.transcriptTools.isOpen &&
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
                        subagentRoster = subagentFeed.roster,
                        routinesUnreadCount =
                            countRoutinesInboxUnread(sprint.routinesSnapshots, port.access.verifiedRoutes.toSet()),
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
                Column(Modifier.fillMaxSize()) {
                    content(splitChrome)
                }
            }
        }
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
    val parsedLive = activeContextSummary?.liveMetrics
    return SessionLiveMetrics(
        model =
            activeParamState?.model?.ifBlank { null }
                ?: activeContextSummary?.model?.ifBlank { null }
                ?: fallbackModel,
        activeProfile = activeChatBotKey,
        reasoningEffort = activeParamState?.reasoningEffort,
        inputTokens = parsedLive?.inputTokens,
        outputTokens = parsedLive?.outputTokens,
        cacheReadTokens = activeContextSummary?.cacheReadTokens ?: parsedLive?.cacheReadTokens,
        reasoningTokens = parsedLive?.reasoningTokens,
        cacheHitRate = parsedLive?.cacheHitRate ?: activeParamState?.promptCacheHitPercent?.let { it / 100.0 },
        estimatedCostUsd = parsedLive?.estimatedCostUsd,
        actualCostUsd = parsedLive?.actualCostUsd,
        contextUsedTokens = activeContextSummary?.knownUsedTokens,
        contextWindowTokens = activeContextSummary?.maxTokens?.takeIf { it > 0 },
        contextEstimated = activeContextSummary?.estimated == true,
        tokensPerSecond = activeContextSummary?.tokensPerSecond ?: parsedLive?.tokensPerSecond,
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
            if (target.hasLockedSessionIdentity() &&
                target.isCurrentUnforked() &&
                target.canDisplayProfileNow(target.profile) &&
                !target.session.previewUnavailable &&
                scheduleNavigation.canLeavePane()
            ) {
                onOpenSubagentRequest(sidePanel, request)
            }
        }
    }
