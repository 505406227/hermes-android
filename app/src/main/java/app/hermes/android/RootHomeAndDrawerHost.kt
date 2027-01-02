package app.hermes.android

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import app.hermes.android.designsystem.HermesDesign
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
internal fun RootDirectoryWorkspaceHost(
    tab: HomeTab,
    services: ServiceAvailability,
    profiles: BotProfileStore,
    artifacts: List<SafeLibraryArtifact>,
    feedController: RootMessageFeedController,
    homeNav: RootHomeNavigationOwner,
    inboxItems: List<InboxItem>,
    mobileHandoffs: List<ForegroundHandoffItem>,
    results: List<TaskResult>,
    activityPreview: RootActivityTaskPreviewOwner,
    onOpenResult: (TaskResult) -> Unit,
) {
    WorkspaceDirectory(
        tab = tab,
        instance = feedController.currentInstanceName,
        services = services,
        profiles = profiles,
        directory = feedController.directory,
        inbox = inboxItems,
        mobileHandoffs = mobileHandoffs,
        onOpenMobileHandoff = activityPreview::openMobileHandoff,
        running = feedController.runningRows,
        results = results,
        deliveries = feedController.deliveriesCount,
        artifacts = artifacts,
        bots = feedController.botFilterOptions,
        onSearch = homeNav::openSearch,
        onOpenModule = { homeNav.parity.openRoute(it) },
        onOpenResult = onOpenResult,
        onOpenPrompt = { activityPreview.previewTask(it) },
        onOpenRun = activityPreview::previewRun,
        onPreviewPrompt = { activityPreview.previewTask(it.target) },
        onPreviewRun = activityPreview::previewRun,
        onOpenSchedule = { owner -> homeNav.openAuthorizedSchedule(owner, feedController.uiAuth) },
        onOpenLibrary = { artifact -> homeNav.openAuthorizedLibrary(artifact, feedController.uiAuth) },
        onOpenProjects = homeNav.navigation::openProjects,
        checkingProfiles = feedController.checkingProfiles,
        onRetryDirectory = feedController.retryProfilesDirectory,
        onBack = homeNav.navigation::closeWorkspace,
    )
}

@Composable
internal fun RootHomeAndDrawerHost(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    botCreator: DashboardBotCreator,
    homeState: SaveableStateHolder,
    feedController: RootMessageFeedController,
    homeNav: RootHomeNavigationOwner,
    handoffHost: RootForegroundHandoffHost,
    directoryFilters: SessionDirectoryFilterState,
    searchHost: RootSearchNavigationHost,
    resultHost: RootResultAndInboxHost,
    transcriptTools: TranscriptToolController,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal?) -> Unit,
    content: @Composable (openSidebar: () -> Unit) -> Unit,
) {
    val palette = LocalPalette.current
    val state = identity.state
    val api = identity.api
    val accountKey = identity.accountKey
    val botPreferences = identity.botPreferences
    val usageMode = botPreferences.activeMode
    val profiles = workspace.profiles
    val access = workspace.access
    val sprint = workspace.sprint
    val taskAccess = workspace.taskAccess
    val workspaces = workspace.workspaces
    val organization = directory.organization
    val markers = directory.markers
    val localSearch = directory.localSearch
    val groups = collaboration.groups
    val groupRoomRefresh = collaboration.groupRoomRefresh
    val accountLibrary = collaboration.accountLibrary
    val navigation = homeNav.navigation
    val uiAuth = feedController.uiAuth
    val mobileHandoffs = handoffHost.mobileHandoffs
    val batchAccess = feedController.batchAccess
    val resultAccess = resultHost.access
    val resultCoordinator = resultHost.coordinator
    val inboxItems = resultHost.inboxItems
    val pendingGroupBanner = resultHost.pendingGroupBanner
    val projectAccess =
        createRootProjectSessionAccess(
            api = api,
            state = state,
            profiles = profiles,
            sprint = sprint,
            access = access,
            wave2 = workspace.wave2,
            onDirectoryChanged = directory.directoryOwner.directoryPolling::changed,
            uiAuth = uiAuth,
        )
    val catalog =
        rememberInboxProjects(
            api.nativeGateway,
            profiles,
            access.verifiedRoutes,
            projectAccess,
            required =
                navigation.page == HomePage.Projects ||
                    navigation.projectFilter != null ||
                    homeNav.drawer.isOpen,
            onUnauthorized = { workspace.lifecycle.handle401(uiAuth) },
        )
    DisposableEffect(homeNav.searchState, catalog) {
        homeNav.searchState.bindProjectCatalog(catalog)
        onDispose { homeNav.searchState.clearProjectCatalog(catalog) }
    }
    val minimal = usageMode == UsageMode.Minimal
    val minimalBlocked =
        minimal &&
            (
                feedController.currentRoom != null ||
                    state.current.hostedRoomKey != null ||
                    isExternalChannelSource(state.current.sourceChannel)
            )
    val wideRecents =
        supportsPersistentRecents(
            HermesDesign.windowProfile.metrics.viewportWidthDp,
            minimal,
            navigation.workspace != null ||
                navigation.settingsOrigin?.selecting == true ||
                transcriptTools.isOpen ||
                workspace.wave2.splitState.activePane != null,
        )
    LaunchedEffect(
        homeNav.navigation.page,
        homeNav.navigation.workspace,
        directory.directoryOwner.directoryPolling,
    ) {
        val listVisible = navigation.page == HomePage.Messages || navigation.page == HomePage.History
        val activityVisible = (navigation.workspace as? HermesWorkspace.Directory)?.tab == HomeTab.Activity
        directory.directoryOwner.directoryPolling.drawer(
            listVisible && navigation.workspace == null || activityVisible || homeNav.drawer.isOpen,
        )
    }
    if (navigation.page != HomePage.Chat) {
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        val handoffCoordinator = handoffHost.coordinator
        val activeWorkspace = navigation.workspace
        // Expiration must not replace a row under the user's finger with an unrelated Bot's conversation.
        val historyScope = handoffCoordinator.history?.takeIf { navigation.page == HomePage.History }
        val historyFilter =
            historyScope?.let { target ->
                mobileHandoffs.firstOrNull {
                    it.subject.matches(target.subject) && it.sessionEpoch == target.sessionEpoch
                }
            }
        val filterVisible =
            historyScope != null &&
                (historyFilter != null || rememberHandoffVisibility(resultCoordinator.resultLock))
        val filterAllowed =
            historyScope != null &&
                filterVisible &&
                handoffHost.accountReady() &&
                handoffHost.canShow(historyScope.subject.botProfile)
        val visibleRows =
            when {
                historyScope == null -> feedController.feed
                filterAllowed -> historyScope.privateRows(feedController.feed)
                else -> emptyList()
            }
        val home =
            MessageHomeActions(
                fetchingRooms = groupRoomRefresh.fetchingRooms,
                newPrivate = { homeNav.sessionNavigation.openBotDraft(it, uiAuth) },
                newGroup = { room ->
                    if (canOpenOrCreateGroup(room, profiles, groups)) {
                        groups.bind(room.key, room)
                        if (homeNav.sessionNavigation.openGroup(room)) {
                            homeNav.revealDestinationChat()
                        }
                    }
                },
                newStage = { host, proposal ->
                    showMeeting(WorkgroupOrigin("inbox:" + UUID.randomUUID(), host), proposal)
                },
                refresh = {
                    feedController.refreshDirectoryAndHealth()
                    groupRoomRefresh.refreshAll(
                        verifiedRoutes = access.verifiedRoutes,
                        isLogged = { state.logged },
                        currentAuth = { state.authGeneration },
                        canDisplayProfile = access::canDisplayProfile,
                        onUnauthorized = feedController.onUnauthorized,
                    )
                    if (!profiles.directoryVerified || profiles.directoryError.isNotBlank()) {
                        scope.launch {
                            try {
                                profiles.refresh(access.nextRoute())
                                if (state.authGeneration == uiAuth) feedController.pullDirectory()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                if (failure is ApiException && failure.httpCode == 401) {
                                    feedController.onUnauthorized(uiAuth)
                                }
                            }
                        }
                    }
                },
                loadArchived = feedController.loadArchivedIfNeeded,
                settings = { navigation.workspace = HermesWorkspace.Settings(access.nextRoute()) },
                partners = homeNav::openBotsManagement,
                directory = homeNav::openDirectory,
                sites = feedController.switcher,
                pending = pendingGroupBanner,
                recheck = {
                    RootConversationRecheckHost(
                        state = state,
                        api = api,
                        profiles = profiles,
                        accountKey = accountKey,
                        sprint = sprint,
                        personalAccess = workspace.personalAccess,
                        persistence = workspace.persistence,
                        directoryOwner = directory.directoryOwner,
                        canListSessions = access::canListSessions,
                        onUnauthorized = feedController.onUnauthorized,
                        onOpenTarget = { target ->
                            homeNav.sessionNavigation.openLocalEntry(
                                ConversationReads.Entry(target, feedController.localSnapshot(target)),
                            )
                        },
                    )
                    if (activeWorkspace == null && historyScope != null && historyFilter == null) {
                        if (filterVisible) {
                            val label =
                                if (filterAllowed) {
                                    historyScope.botLabel(feedController.botFilterOptions)
                                } else {
                                    null
                                }
                            HandoffHistoryFilter(label) {
                                handoffCoordinator.clearHistory()
                            }
                        }
                    } else if (activeWorkspace == null) {
                        for (item in listOfNotNull(historyFilter).ifEmpty { mobileHandoffs }) {
                            ForegroundHandoffBanner(
                                item,
                                item.botLabel(feedController.botFilterOptions),
                                historyFilter = historyFilter != null,
                                openDraft =
                                    if (historyFilter != null && visibleRows.isEmpty()) {
                                        {
                                            handoffCoordinator.navigate(
                                                item.subject,
                                                item.sessionEpoch,
                                                item,
                                                openDraft = true,
                                            )
                                        }
                                    } else {
                                        null
                                    },
                            ) {
                                if (historyFilter != null) {
                                    handoffCoordinator.clearHistory()
                                } else {
                                    handoffCoordinator.navigate(
                                        item.subject,
                                        item.sessionEpoch,
                                        item,
                                    )
                                }
                            }
                        }
                    }
                },
            )
        val route = navigation.page
        val pageKey =
            if (historyScope != null) {
                "handoff:${historyScope.subject.storageKey()}"
            } else {
                "home:$accountKey:${route.name}"
            }
        if (historyScope != null ||
            route == HomePage.CreateBot ||
            route == HomePage.CreateGroup ||
            route == HomePage.Templates
        ) {
            DisposableEffect(pageKey) { onDispose { homeState.removeState(pageKey) } }
        }
        homeState.SaveableStateProvider(pageKey) {
            MobileHome(
                navigation,
                usageMode,
                state,
                groups,
                profiles,
                botPreferences,
                botCreator,
                collaboration.groupPresets,
                organization,
                markers,
                visibleRows,
                feedController.sidebarMutations,
                feedController.conversations,
                home,
                covered = activeWorkspace != null,
                peerCoordinator = collaboration.groupPeers,
                onBackFromArchive = {
                    val destination = navigation.returnToSettings()
                    if (destination == null) {
                        navigation.page = HomePage.Messages
                    } else {
                        navigation.workspace = destination
                    }
                },
                catalog = catalog,
                gateway = api.nativeGateway,
                onUnauthorized = { feedController.onUnauthorized(uiAuth) },
                onSearch = { homeNav.searchState.openOrdinarySearch(navigation) },
                creationModels = workspace.lifecycle::creationModels,
                search = {
                    MessageSearchScreen(
                        profiles,
                        feedController.feed,
                        localSearch,
                        accountLibrary.visible,
                        workspaces,
                        MessageSearchActions(
                            conversation = feedController.openMessage,
                            bot = { profile ->
                                if (access.canDisplayProfile(profile)) {
                                    navigation.workspace =
                                        HermesWorkspace.Settings(profile, openBot = true)
                                }
                            },
                            attachment = { item ->
                                val detail = accountLibrary.detailFor(item, taskAccess)
                                if (detail != null) {
                                    navigation.workspace = detail
                                } else {
                                    Toast
                                        .makeText(
                                            ctx,
                                            "成果或访问权限已变化。请重新选择。",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                }
                            },
                            scheduled = { owner, id ->
                                if (access.canDisplayProfile(owner) &&
                                    !workspaces.forProfile(owner).cannotReadJob(id)
                                ) {
                                    navigation.workspace =
                                        HermesWorkspace.Schedule(sourceProfile = owner, taskId = id)
                                }
                            },
                            local = searchHost::openSearchResult,
                            remote = searchHost::openRemoteSearchResult,
                            search = searchHost.sessionQuery,
                            canListSessions = access::canListSessions,
                            denied = taskAccess::sessionHidden,
                        ),
                        initialSearch = homeNav.searchState.requestedHistorySearch,
                        onInitialSearch = homeNav.searchState::consumeHistorySearch,
                        onBack = {
                            val prior = homeNav.searchState.takeHistorySearchOrigin(navigation)
                            if (prior != null && taskAccess.active && prior.host === navigation) {
                                navigation.page = prior.page
                                navigation.workspace = prior.workspace
                                navigation.managementPage.value = prior.managementPage
                                homeNav.parity.commandPaletteController.resumeResults()
                            } else {
                                navigation.page = HomePage.Messages
                            }
                        },
                        earlierMessageSearch = searchHost.earlierMessageSearchHost,
                    )
                },
                projects = {
                    MobileProjectsScreen(
                        api.nativeGateway,
                        profiles,
                        catalog,
                        feedController.feed,
                        access = projectAccess,
                        onStart = { opening ->
                            val owner = opening.project.profile
                            if (state.logged &&
                                state.authGeneration == uiAuth &&
                                access.canChat(owner) &&
                                access.canListSessions(owner) &&
                                !sprint.isDirectoryDenied(owner) &&
                                opening.authentication == api.nativeGateway.authenticationGeneration &&
                                opening.grant == runCatching { profiles.profileGrant(owner) }.getOrNull()
                            ) {
                                state.openProjectDraft(opening)
                                homeNav.revealDestinationChat()
                            } else {
                                state.hint = "此 Bot 暂时不可对话，请刷新名单"
                            }
                        },
                        onOpen = { row, project ->
                            feedController.openMessage(row)
                            val opened = state.current
                            val id = opened.historySessionId
                            if (navigation.page == HomePage.Chat &&
                                opened.botProfile == project.profile &&
                                id != null &&
                                profileSessionKey(project.profile, id) in row.item.sessionIds
                            ) {
                                opened.referenceTarget =
                                    if (project.kind == ProjectKind.Saved && !project.archived) {
                                        ReferenceTarget(project.profile, project.id, id)
                                    } else {
                                        null
                                    }
                            }
                        },
                        onUnauthorized = { feedController.onUnauthorized(uiAuth) },
                        scheduleNavigation = homeNav.scheduleNavigation,
                        directed = navigation.requestedProject,
                        onDirected = { request, outcome ->
                            if (navigation.consumeRequestedProject(request)) {
                                when (outcome) {
                                    DirectedProjectOutcome.Stale ->
                                        state.hint = "项目已变化。请重新搜索。"
                                    DirectedProjectOutcome.BlockedInFlight ->
                                        state.hint = "正在保存项目资料，请稍后切换。"
                                    DirectedProjectOutcome.BlockedPending ->
                                        state.hint = "请先重新核对或返回项目列表确认保存结果。"
                                    DirectedProjectOutcome.Accepted,
                                    DirectedProjectOutcome.Dismissed,
                                    -> Unit
                                }
                            }
                        },
                        onBack = navigation::closeProjects,
                    )
                },
            )
        }
    } else if (minimalBlocked) {
        HiddenDestination(
            back = { navigation.page = HomePage.History },
            standard = { homeNav.changeMode(UsageMode.Standard, keepDestination = true) },
        )
    } else {
        val primaryBot = profiles.directory?.defaultProfile
        val libraryRoute = access.nextRoute().takeIf(access::canDisplayProfile)
        val multiSelectDeleteMode = navigation.settingsOrigin?.selecting == true
        val sidebarProjectItems =
            buildDrawerProjectItems(
                entries = catalog.entries,
                summaries = profiles.summaries,
                taskAccess = taskAccess,
                navigation = navigation,
            )
        SessionDrawer(
            scheduleNavigation = homeNav.scheduleNavigation,
            projectItems = sidebarProjectItems,
            projectsLoading = catalog.loading,
            projectsError = catalog.failures.takeIf { it > 0 }?.let { "部分项目暂时无法加载" },
            onRefreshProjects = catalog::refresh,
            onManageProjects = navigation::openProjects,
            recentList =
                if (wideRecents) {
                    {
                        homeState.SaveableStateProvider("recents:$accountKey") {
                            ConversationPane(
                                profiles = profiles,
                                organization = organization,
                                markers = markers,
                                mutations = feedController.sidebarMutations,
                                actions = feedController.conversations,
                                rows = feedController.feed,
                                active = homeNav.drawer.isClosed && navigation.overlay == null,
                                onNew = homeNav.sessionNavigation::newChat,
                                showAll = { homeNav.navigateTab(HomeTab.Conversations) },
                            )
                        }
                    }
                } else {
                    null
                },
            destinations =
                DrawerDestinations(
                    total = feedController.totals,
                    rows = buildDrawerUnreadRows(feedController.feed, markers),
                    prepareMark = resultAccess.reads::prepareMark,
                    select = homeNav::navigateTab,
                    minimal = minimal,
                    onOpenProjects = navigation::openProjects,
                    onOpenSchedule = { homeNav.openScheduleOrActivity(primaryBot, uiAuth) },
                    onOpenKanban = { homeNav.openKanbanOrActivity(primaryBot) },
                    pendingActivityCount =
                        drawerPendingActivityCount(
                            inboxCount = inboxItems.size,
                            unreadResultCount = resultCoordinator.drawerCounts.unreadResultCount,
                            mobileHandoffs = mobileHandoffs,
                        ),
                ),
            minimalHistory =
                if (minimal) {
                    { navigation.page = HomePage.History }
                } else {
                    null
                },
            palette = palette,
            state = state,
            onLocal = feedController.openLocal,
            onRemote = feedController.openDirect,
            onNewChat = homeNav.sessionNavigation::newChat,
            onRefresh = feedController.refreshDirectoryAndHealth,
            onOpenChanged = { open ->
                if (open) {
                    homeNav.leaveFork()
                    feedController.refreshServerHealth(false)
                } else {
                    homeNav.leaveSelection()
                }
                feedController.setDrawerDirectoryOpen(open)
            },
            onVisibleSessionsChanged = feedController.updateVisibleSessions,
            coveredByWorkspace = navigation.workspace is HermesWorkspace.SidebarPage,
            drawer = homeNav.drawer,
            localSearch = localSearch,
            onSearchHit = searchHost::openSearchResult,
            organization = organization,
            shelfVisible = resultCoordinator::shelfVisible,
            canDisplayProfile = access::canListSessions,
            drawerCounts = resultCoordinator.drawerCounts,
            onOpenResults = { homeNav.inboxState.openResultsHistory() },
            onOpenBranchesLibrary =
                if (access.canDisplayProfile(libraryRoute)) {
                    { navigation.workspace = HermesWorkspace.Plans(ParallelRoute.Library, libraryRoute) }
                } else {
                    null
                },
            serverName = feedController.currentInstanceName,
            serverHealth = feedController.currentServerHealth,
            currentServerOriginKey = feedController.currentServerOriginKey,
            serverHealthCheck = feedController.currentServerHealthCheck,
            savedServers = feedController.savedSidebarServers,
            onQuickSwitchServer = feedController.switcher.select,
            onOpenServerSettings = feedController.switcher.manage,
            multiSelectDeleteMode = multiSelectDeleteMode,
            onExitMultiSelectDelete = homeNav::leaveSelection,
            onBulkDeleteSessions = { selectedItems, closed ->
                SessionBatchScreen(batchAccess, fromDrawer = selectedItems, onClose = closed)
            },
            pendingApprovalSessionKeys = feedController.pendingApprovalSessionKeys,
            botFilterOptions = feedController.botFilterOptions,
            selectedBotFilter = directoryFilters.selectedBotFilter,
            onSelectBotFilter = directoryFilters::selectBotFilter,
            supportsExternalChannelsToggle = feedController.supportsExternalChannelsToggle,
            includeExternalChannels = directoryFilters.includeExternalChannels,
            onToggleExternalChannels = directoryFilters::updateIncludeExternalChannels,
            remoteSearch = searchHost.sessionQuery,
            earlierMessageSearch = searchHost.earlierMessageSearchHost,
            isOffline = feedController.isOffline,
            onRemoteSearchHit = searchHost::openRemoteSearchResult,
            supportsCloudArchive = feedController.supportsCloudArchive,
            cloudArchivedItems = feedController.cloudArchivedItems,
            identityIndex = feedController.archivedIndex,
            denied = taskAccess::sessionHidden,
            cloudArchivedLoading = feedController.cloudArchivedLoading,
            onLoadArchivedSessions = feedController.loadArchivedIfNeeded,
            mutations = feedController.sidebarMutations,
            forkLinks = feedController.forkLinks,
            extraItems =
                buildDrawerGroupItems(
                    groups = groups,
                    currentRoom = feedController.currentRoom,
                    canDisplayProfile = access::canDisplayProfile,
                    openRoom = feedController.openRoom,
                ),
            externalSelection = feedController.currentRoom?.created == true,
            footer = { open, close ->
                BotProfileFooter(
                    profiles,
                    botPreferences.activeProfile,
                    open,
                    onSelect = {
                        botPreferences.select(it)
                        val route = access.nextRoute()
                        state.nextBot = route
                        if (state.current === state.composer) {
                            state.newChatFor(
                                route,
                                bindInitial = groups.roomForDraft(state.composer.composerSlot) == null,
                            )
                        }
                        close()
                    },
                    onOpenSettings = {
                        close()
                        navigation.workspace =
                            HermesWorkspace.Settings(botPreferences.activeProfile ?: primaryBot)
                    },
                )
            },
            content = content,
        )
    }
}
