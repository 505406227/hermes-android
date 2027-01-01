package app.hermes.android

import android.widget.Toast
import androidx.compose.material3.DrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Cohesive owner for the computed message feed, unread snapshot, conversation mutations,
 * server switcher, and navigation callbacks shared across home, directory, drawer, and chat.
 */
@Stable
internal class RootMessageFeedController(
    val botFilterOptions: List<SidebarBotFilterOption>,
    val archivedIndex: SessionIdentityIndex,
    val cloudArchivedItems: List<SessionSidebarItem>,
    val shelves: ShelfActions,
    val editRows: SessionEditRows,
    val sidebarMutations: SidebarMutationCallbacks,
    val currentServerOriginKey: String,
    val savedSidebarServers: List<SidebarServerQuickOption>,
    val currentInstanceName: String,
    val switcher: ServerSwitcher,
    val pendingApprovalSessionKeys: Set<String>,
    val runningQualifiedIds: Set<String>,
    val feed: List<MessageFeedRow>,
    val totals: UnreadSnapshot,
    val conversations: HomeConversationActions,
    val openLocal: (String) -> Unit,
    val openDirect: (DirectorySession) -> Unit,
    val openRoom: (HostedGroupRoom) -> Boolean,
    val openMessage: (MessageFeedRow) -> Unit,
) {
    val archivedForkChildKeys: Set<String>
        get() = archivedIndex.forkChildKeys
}

@Composable
internal fun rememberRootMessageFeed(
    state: ChatState,
    api: Api,
    dashboard: DashboardSessions,
    profiles: BotProfileStore,
    groups: HostedGroups,
    sprint: SprintWorkspaceController,
    wave2: Wave2WorkspaceController,
    organization: SessionOrganization,
    markers: MessageReadState,
    archives: ArchiveChanges,
    taskAccess: TaskAccess,
    batchAccess: SessionBatchAccess,
    directoryOwner: SessionDirectoryObservationOwner,
    searchHost: RootSearchNavigationHost,
    resultAccess: RootResultAndInboxAccess,
    sessionNavigation: SessionNavigationCoordinator,
    turnCommands: RootTurnCommands,
    groupWorkgroup: GroupAndWorkgroupState,
    navigation: MobileNavigation,
    accountSwitch: RootAccountSwitchCoordinator,
    inboxItems: List<InboxItem>,
    inboxState: RootResultAndInboxState,
    currentRoom: HostedGroupRoom?,
    verifiedRoutes: List<String>,
    forkLinks: List<SessionForkLink>,
    networkOnline: Boolean,
    networkRestricted: Boolean,
    needsFeed: Boolean,
    canDisplayProfile: (String?) -> Boolean,
    canListSessions: (String?) -> Boolean,
    isSessionDenied: (SessionState) -> Boolean,
    localSnapshot: (SessionState) -> UnreadSnapshot,
    entryMatchesCurrent: (DirectorySession) -> Boolean,
    revealDestinationChat: () -> Unit,
    onOpenServerSettings: () -> Unit,
    onUnauthorized: (Int) -> Unit,
): RootMessageFeedController {
    val uiAuth = state.authGeneration
    val directoryRouter = directoryOwner.directoryRouter
    val directoryPolling = directoryOwner.directoryPolling
    val botFilterOptions =
        verifiedRoutes.map { profile ->
            SidebarBotFilterOption(
                profile = profile,
                label = profiles.summaries[profile]?.label?.takeIf { it.isNotBlank() } ?: profile,
                avatar = profiles.avatars[profile],
            )
        }
    val allCloudArchived =
        sprint.archivedEntries.values
            .flatten()
            .filter { canListSessions(it.sessionId.sessionProfile()) }
    val archivedIndex = SessionIdentityIndex.from(state.directory, allCloudArchived, forkLinks)
    val archivedForkChildKeys = archivedIndex.forkChildKeys
    val archiveReview = archivedIndex.archiveReviewKeys(state.directory, allCloudArchived)
    val cloudArchivedItems =
        archivedIndex
            .mergedArchivedEntries(allCloudArchived)
            .map { entry ->
                val routed = archivedIndex.normalizedForRouting(entry)
                val local = archivedIndex.findLocalSession(routed, state.sessions.values)
                val routingIds =
                    routed.routingKeys(archivedForkChildKeys, archivedIndex.forkParentsByChild)
                val review = archiveReview[archivedIndex.canonicalKey(entry)]
                val accessIds =
                    entry.branchAccessKeys(
                        routed,
                        archivedForkChildKeys,
                        archivedIndex.forkParentsByChild,
                    ) + review?.access.orEmpty()
                val deletionIds = entry.allKnownKeys() + review?.deletion.orEmpty()
                val typedStatus = local?.displayStatus() ?: SessionDisplayStatus.ReadOnly
                SessionSidebarItem(
                    key = sidebarSessionKey(archivedIndex.stableSidebarId(routed), local),
                    title = routed.title,
                    status = typedStatus.label,
                    selected = currentRoom?.created != true && local?.key == state.currentKey,
                    lastActiveAt = routed.lastActiveAt,
                    onSelect = {
                        val bot = routed.sessionId.sessionProfile()
                        if (state.authGeneration == uiAuth &&
                            canListSessions(bot) &&
                            accessIds.none {
                                it.sessionProfile() != bot || taskAccess.sessionHidden(bot, it)
                            }
                        ) {
                            val snapshot =
                                resultAccess.reads.snapshot(
                                    local,
                                    routed,
                                    resultAccess::canPresentResult,
                                )
                            sessionNavigation.selectDirectorySession(
                                routed,
                                skipObserve = true,
                                archived = true,
                            )
                            revealDestinationChat()
                            if (entryMatchesCurrent(routed)) {
                                resultAccess.reads.entering(state.current, snapshot)
                            }
                        }
                    },
                    directoryEntry = routed,
                    sessionIds = routingIds,
                    reviewAliases = accessIds - routingIds,
                    deletionAliases = deletionIds - accessIds,
                    localHistoryKey = local?.sidebarHistoryKey(),
                    profileName = routed.sessionId.sessionProfile(),
                    sourceChannel = routed.source,
                    cloudPinned = routed.pinned,
                    cloudArchived = true,
                    hasLocalDraft = local?.hasComposerDraft == true,
                    displayStatus = typedStatus,
                    isFork = archivedIndex.isFork(routed),
                )
            }

    val shelves =
        ShelfActions(
            archives,
            organization,
            sprint,
            uiAuth,
            profiles::avatarGrant,
            directoryIssue = {
                when {
                    profiles.directoryDenied || profiles.loginExpired -> ControlIssue.Denied
                    networkRestricted -> ControlIssue.Restricted
                    !networkOnline -> ControlIssue.Offline
                    profiles.directoryVerified -> null
                    else -> ControlIssue.Unknown
                }
            },
            allowed = { target ->
                state.logged &&
                    state.authGeneration == uiAuth &&
                    canDisplayProfile(target.profile) &&
                    (
                        !target.group ||
                            groups.rooms.any {
                                it.key == target.id &&
                                    it.profile == target.profile &&
                                    groups.canReadRoom(it)
                            }
                    )
            },
            changed = { profile -> directoryPolling.changed(profile) },
            onUnauthorized = onUnauthorized,
        )
    val titleServices = api.services
    val renameRoute = titleServices.captureTitleRoute()
    val editRows =
        SessionEditRows(state, sprint.archivedEntries, cloudArchivedItems) { profile ->
            state.logged &&
                state.authGeneration == uiAuth &&
                !profiles.loginExpired &&
                !profiles.directoryDenied &&
                canListSessions(profile) &&
                profiles.avatarGrant(profile) != null
        }
    val sidebarMutations =
        SidebarMutationCallbacks(
            currentRow = editRows::current,
            onRename = { item, newTitle ->
                sprint.renameRemoteSession(
                    item = item,
                    newTitle = newTitle,
                    authGen = uiAuth,
                    retained = api.captureTitleAccess(item.resolvedProfileName(), profiles),
                    writable = {
                        profiles.directoryVerified &&
                            !profiles.directoryDenied &&
                            !profiles.loginExpired &&
                            api.services === titleServices &&
                            renameRoute()
                    },
                    onUpdated = { profile, physicalId, updatedTitle ->
                        state.confirmChatTitle(
                            profile,
                            physicalId,
                            updatedTitle,
                            sprint.archivedEntries,
                        )
                        searchHost.sessionQuery.titleUpdates.confirmed(
                            profile,
                            physicalId,
                            updatedTitle,
                        )
                        directoryPolling.changed(profile)
                    },
                    onUnauthorized = onUnauthorized,
                )
            },
            onDelete = { item ->
                sprint.deleteRemoteSession(
                    item = item,
                    authGen = uiAuth,
                    access = batchAccess,
                    onHint = { state.hint = it },
                )
            },
            onCloudPin = shelves::pin,
            onCloudArchive = shelves::archive,
            onGroupArchive = shelves::archive,
            retainEdit = { profile, keys ->
                val grant = profiles.avatarGrant(profile)
                val retained = sprint.captureSessionRecheck(profile, keys)
                val current: () -> Boolean = {
                    taskAccess.active &&
                        grant != null &&
                        profiles.avatarGrant(profile) == grant &&
                        !sprint.isDirectoryDenied(profile) &&
                        retained()
                }
                current
            },
            shelfIssue = shelves::issue,
        )
    val currentServerOriginKey = api.origin.toString()
    val localPhoneName = stringResource(R.string.parity_top_this_phone)
    val savedSidebarServers =
        dashboard.phoneQuickEntry(localPhoneName) +
            dashboard.servers.map { srv ->
                SidebarServerQuickOption(
                    originKey = srv.originKey,
                    name = dashboard.label(srv) ?: srv.display.removePrefix("https://"),
                    address = srv.display,
                    health = wave2.serverHealthByOrigin[srv.originKey],
                    isCurrent = srv.originKey == currentServerOriginKey,
                    healthCheck = wave2.serverChecksByOrigin[srv.originKey] ?: ServerCheck(),
                )
            }
    val currentInstanceName =
        savedSidebarServers.firstOrNull { it.isCurrent }?.name?.takeIf(String::isNotBlank)
            ?: if (api.phone != null) localPhoneName else api.origin.host
    val switcher =
        ServerSwitcher(
            savedSidebarServers,
            refresh = { wave2.refreshStaleHealth(dashboard.servers, uiAuth) },
            select = accountSwitch::selectSavedServer,
            manage = onOpenServerSettings,
        )
    val pendingIndex = directoryRouter.identityIndex()
    val pendingApprovalSessionKeys =
        buildSet {
            for (s in state.sessions.values) {
                if (s.live?.hasOpenApproval == true) {
                    addAll(s.pendingApprovalKeys(pendingIndex))
                }
            }
            for (room in groups.rooms) {
                if (room.needsAction) add(room.key)
            }
        }
    val runningQualifiedIds =
        state.sessions.values
            .filter { it.live?.finished == false || it.runJob?.isActive == true }
            .mapNotNull { s ->
                if (pendingIndex.crossesForkBoundary(s)) return@mapNotNull null
                val sid = s.sessionId ?: s.storedSessionId ?: return@mapNotNull null
                profileSessionKey(s.botProfile, sid)
            }.toSet()
    val openLocal: (String) -> Unit = { key ->
        val target = state.sessions[key] ?: state.composer.takeIf { it.key == key }
        if (target != null) {
            sessionNavigation.openLocalEntry(ConversationReads.Entry(target, localSnapshot(target)))
        }
    }
    val openDirect: (DirectorySession) -> Unit = { entry ->
        val directIndex = directoryRouter.identityIndex()
        val routed = directIndex.normalizedForRouting(entry)
        val owner = routed.sessionId.sessionProfile()
        if (state.logged &&
            state.authGeneration == uiAuth &&
            canListSessions(owner) &&
            entry
                .branchAccessKeys(
                    routed,
                    directIndex.forkChildKeys,
                    directIndex.forkParentsByChild,
                ).none {
                    it.sessionProfile() != owner || taskAccess.sessionHidden(owner, it)
                }
        ) {
            val snapshot =
                resultAccess.reads.snapshot(
                    directIndex.findLocalSession(routed, state.sessions.values),
                    routed,
                    resultAccess::canPresentResult,
                )
            sessionNavigation.selectDirectorySession(routed, archived = routed.archived)
            revealDestinationChat()
            if (entryMatchesCurrent(routed)) {
                resultAccess.reads.entering(state.current, snapshot)
            }
        }
    }
    val openRoom: (HostedGroupRoom) -> Boolean = { room ->
        if (!canDisplayProfile(room.profile) || !groups.canReadRoom(room)) {
            false
        } else {
            val snapshot = resultAccess.reads.snapshot(room, groups.history(room))
            if (!sessionNavigation.openGroup(room)) {
                false
            } else {
                revealDestinationChat()
                if (state.current.hostedRoomKey != room.key) {
                    false
                } else {
                    resultAccess.reads.entering(state.current, snapshot)
                    true
                }
            }
        }
    }
    val openMessage: (MessageFeedRow) -> Unit = open@{ row ->
        val target = row.item
        if (!state.logged ||
            state.authGeneration != uiAuth ||
            !canDisplayProfile(row.profile) ||
            (row.room == null && !canListSessions(row.profile)) ||
            !row.canOpenConversation(taskAccess::sessionHidden)
        ) {
            return@open
        }
        val snapshot = resultAccess.reads.snapshot(row)
        target.onSelect()
        if (navigation.page != HomePage.Chat || !row.namesDestination(state.current)) return@open
        resultAccess.reads.entering(state.current, snapshot)
        if (row.archived && row.room == null) {
            state.current.applyArchivedWritePolicy(
                directoryRouter.identityIndex().crossesForkBoundary(state.current),
            )
        }
        if (row.summary.status == MessageStatus.Waiting) {
            val pending =
                inboxItems.map { it.target }.firstOrNull {
                    when (it) {
                        is InboxTarget.Prompt -> it.sessionKey == state.currentKey
                        is InboxTarget.Group -> it.room.key == row.room?.key
                        is InboxTarget.Directory -> it.entry.sessionId in target.sessionIds
                    }
                }
            when (pending) {
                is InboxTarget.Prompt -> inboxState.requestPrompt(pending)
                is InboxTarget.Group -> inboxState.requestGroupAction(pending)
                is InboxTarget.Directory ->
                    inboxState.requestPrompt(InboxTarget.Prompt(state.currentKey))
                null -> Unit
            }
        }
    }
    val feed =
        if (needsFeed) {
            rememberMessageFeed(
                state,
                groups,
                directoryOwner.transcripts,
                organization,
                markers,
                resultAccess.resultEntries,
                cloudArchivedItems,
                canDisplayProfile,
                canListSessions,
                taskAccess::sessionHidden,
                openLocal,
                openDirect,
                { openRoom(it) },
                pendingApprovalSessionKeys,
                runningQualifiedIds,
                forkLinks = forkLinks,
                identityIndex = archivedIndex,
            )
        } else {
            emptyList()
        }
    val totals =
        if (needsFeed) {
            inboxUnread(feed, markers, resultAccess.resultEntries)
        } else {
            UnreadSnapshot()
        }
    SideEffect {
        resultAccess.unreadAccess.update(feed, totals)
        resultAccess.reads.total = totals
    }
    val groupRooms =
        GroupRoomActions(
            groups = groups,
            currentAuth = { state.authGeneration },
            canDisplayProfile = canDisplayProfile,
            openRoom = openRoom,
            requestGroupManage = groupWorkgroup::requestGroupManage,
            clearPendingGroupManage = groupWorkgroup::clearPendingGroupManage,
        )
    val conversations =
        HomeConversationActions(
            reads = resultAccess.reads,
            open = openMessage,
            stop = { target, turn ->
                if (target.canRequestStop(turn) &&
                    !isSessionDenied(target) &&
                    canDisplayProfile(target.botProfile)
                ) {
                    turnCommands.stop(target, turn)
                }
            },
            settings = { groupRooms.settings(it) },
            chooseBranch = { row ->
                openMessage(row)
                if (navigation.page == HomePage.Chat) {
                    state.hint = "选择一条回复，再点「创建分支」"
                }
            },
            onVisible = { directoryOwner.updateVisibleSessions(it) },
        )
    return RootMessageFeedController(
        botFilterOptions = botFilterOptions,
        archivedIndex = archivedIndex,
        cloudArchivedItems = cloudArchivedItems,
        shelves = shelves,
        editRows = editRows,
        sidebarMutations = sidebarMutations,
        currentServerOriginKey = currentServerOriginKey,
        savedSidebarServers = savedSidebarServers,
        currentInstanceName = currentInstanceName,
        switcher = switcher,
        pendingApprovalSessionKeys = pendingApprovalSessionKeys,
        runningQualifiedIds = runningQualifiedIds,
        feed = feed,
        totals = totals,
        conversations = conversations,
        openLocal = openLocal,
        openDirect = openDirect,
        openRoom = openRoom,
        openMessage = openMessage,
    )
}

@Composable
internal fun RootDirectoryWorkspaceHost(
    tab: HomeTab,
    feedController: RootMessageFeedController,
    api: Api,
    profiles: BotProfileStore,
    state: ChatState,
    sprint: SprintWorkspaceController,
    directoryOwner: SessionDirectoryObservationOwner,
    accountLibrary: AccountLibrary,
    inboxItems: List<InboxItem>,
    mobileHandoffs: List<ForegroundHandoffItem>,
    results: List<TaskResult>,
    verifiedRoutes: List<String>,
    onSearch: () -> Unit,
    onOpenModule: (ParityRoute) -> Unit,
    onOpenResult: (TaskResult) -> Unit,
    onOpenMobileHandoff: (ForegroundHandoffItem) -> Unit,
    onOpenPrompt: (InboxTarget) -> Unit,
    onOpenRun: (MessageFeedRow) -> Unit,
    onPreviewPrompt: (InboxItem) -> Unit,
    onPreviewRun: (MessageFeedRow) -> Unit,
    onOpenSchedule: (String) -> Unit,
    onOpenLibrary: (SafeLibraryArtifact?) -> Unit,
    onOpenProjects: () -> Unit,
    onBack: () -> Unit,
) {
    WorkspaceDirectory(
        tab = tab,
        instance = feedController.currentInstanceName,
        services = api.services,
        profiles = profiles,
        directory = state.directory,
        inbox = inboxItems,
        mobileHandoffs = mobileHandoffs,
        onOpenMobileHandoff = onOpenMobileHandoff,
        running =
            feedController.feed.filter {
                it.activeTurn && it.summary.status != MessageStatus.Waiting
            },
        results = results,
        deliveries = countRoutinesInboxUnread(sprint.routinesSnapshots, verifiedRoutes.toSet()),
        artifacts = accountLibrary.visible,
        bots = feedController.botFilterOptions,
        onSearch = onSearch,
        onOpenModule = onOpenModule,
        onOpenResult = onOpenResult,
        onOpenPrompt = onOpenPrompt,
        onOpenRun = onOpenRun,
        onPreviewPrompt = onPreviewPrompt,
        onPreviewRun = onPreviewRun,
        onOpenSchedule = onOpenSchedule,
        onOpenLibrary = onOpenLibrary,
        onOpenProjects = onOpenProjects,
        checkingProfiles = directoryOwner.refreshingDirectory,
        onRetryDirectory = { directoryOwner.retryProfilesDirectory() },
        onBack = onBack,
    )
}

@Composable
internal fun RootMobileHomeFeedHost(
    navigation: MobileNavigation,
    usageMode: UsageMode,
    state: ChatState,
    api: Api,
    dashboard: DashboardSessions,
    accountKey: String,
    homeState: SaveableStateHolder,
    groups: HostedGroups,
    profiles: BotProfileStore,
    botPreferences: BotProfilePreferences,
    botCreator: DashboardBotCreator,
    groupPresets: GroupPresets,
    groupPeers: GroupPeerCoordinator,
    organization: SessionOrganization,
    markers: MessageReadState,
    feedController: RootMessageFeedController,
    groupRoomRefresh: RootGroupRoomRefreshCoordinator,
    directoryOwner: SessionDirectoryObservationOwner,
    handoffCoordinator: RootForegroundHandoffCoordinator,
    mobileHandoffs: List<ForegroundHandoffItem>,
    handoffAccountReady: () -> Boolean,
    canShowHandoff: (String) -> Boolean,
    resultLock: AndroidPhoneLock,
    wave2: Wave2WorkspaceController,
    sprint: SprintWorkspaceController,
    personalAccess: PersonalSessionAccess,
    persistence: WorkspacePersistenceCoordinator,
    taskAccess: TaskAccess,
    accountLibrary: AccountLibrary,
    workspaces: WorkspaceReadStores,
    localSearch: LocalSessionSearch,
    searchHost: RootSearchNavigationHost,
    searchState: RootSearchNavigationState,
    parity: ParityRootState,
    catalog: InboxProjects,
    projectAccess: ProjectSessionAccess,
    scheduleNavigation: ScheduleNavigation,
    workspace: HermesWorkspace?,
    onOpenWorkspace: (HermesWorkspace?) -> Unit,
    verifiedRoutes: List<String>,
    nextRoute: () -> String?,
    openBotDraft: (String, Int) -> Unit,
    openGroup: (HostedGroupRoom) -> Boolean,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal?) -> Unit,
    revealDestinationChat: () -> Unit,
    navigateTab: (HomeTab) -> Unit,
    creationModels: (String) -> BotCreationCatalog,
    pendingGroupBanner: @Composable () -> Unit,
    localSnapshot: (SessionState) -> UnreadSnapshot,
    openLocalEntry: (ConversationReads.Entry) -> Boolean,
    canDisplayProfile: (String?) -> Boolean,
    canListSessions: (String?) -> Boolean,
    canChat: (String?) -> Boolean,
    onUnauthorized: (Int) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiAuth = state.authGeneration
    val directoryPolling = directoryOwner.directoryPolling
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
            (historyFilter != null || rememberHandoffVisibility(resultLock))
    val filterAllowed =
        historyScope != null &&
            filterVisible &&
            handoffAccountReady() &&
            canShowHandoff(historyScope.subject.botProfile)
    val visibleRows =
        when {
            historyScope == null -> feedController.feed
            filterAllowed -> historyScope.privateRows(feedController.feed)
            else -> emptyList()
        }
    val home =
        MessageHomeActions(
            fetchingRooms = groupRoomRefresh.fetchingRooms,
            newPrivate = { openBotDraft(it, uiAuth) },
            newGroup = { room ->
                if (profiles.directoryVerified &&
                    room.profile in profiles.directory?.profiles.orEmpty() &&
                    (
                        room.created &&
                            groups.canReadRoom(room) ||
                            !room.created &&
                            groups.canCreateAsHost(room.profile)
                    )
                ) {
                    groups.bind(room.key, room)
                    if (openGroup(room)) {
                        revealDestinationChat()
                    }
                }
            },
            newStage = { host, proposal ->
                showMeeting(WorkgroupOrigin("inbox:" + UUID.randomUUID(), host), proposal)
            },
            refresh = {
                wave2.refreshServerHealth(dashboard.servers, uiAuth, force = true)
                directoryPolling.pull()
                groupRoomRefresh.refreshAll(
                    verifiedRoutes = verifiedRoutes,
                    isLogged = { state.logged },
                    currentAuth = { state.authGeneration },
                    canDisplayProfile = canDisplayProfile,
                    onUnauthorized = onUnauthorized,
                )
                if (!profiles.directoryVerified || profiles.directoryError.isNotBlank()) {
                    scope.launch {
                        try {
                            profiles.refresh(nextRoute())
                            if (state.authGeneration == uiAuth) directoryPolling.pull()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (failure is ApiException && failure.httpCode == 401) {
                                onUnauthorized(uiAuth)
                            }
                        }
                    }
                }
            },
            loadArchived = {
                if (state.directory.error != null || !state.directory.hasResult) {
                    directoryPolling.pull()
                }
            },
            settings = { onOpenWorkspace(HermesWorkspace.Settings(nextRoute())) },
            partners = {
                navigateTab(HomeTab.Management)
                if (navigation.workspace is HermesWorkspace.Settings) {
                    navigation.managementPage.value = "bots"
                }
            },
            directory = parity::openDirectory,
            sites = feedController.switcher,
            pending = pendingGroupBanner,
            recheck = {
                RootConversationRecheckHost(
                    state = state,
                    api = api,
                    profiles = profiles,
                    accountKey = accountKey,
                    sprint = sprint,
                    personalAccess = personalAccess,
                    persistence = persistence,
                    directoryOwner = directoryOwner,
                    canListSessions = canListSessions,
                    onUnauthorized = onUnauthorized,
                    onOpenTarget = { target ->
                        openLocalEntry(ConversationReads.Entry(target, localSnapshot(target)))
                    },
                )
                if (workspace == null && historyScope != null && historyFilter == null) {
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
                } else if (workspace == null) {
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
            groupPresets,
            organization,
            markers,
            visibleRows,
            feedController.sidebarMutations,
            feedController.conversations,
            home,
            covered = workspace != null,
            peerCoordinator = groupPeers,
            onBackFromArchive = {
                val destination = navigation.returnToSettings()
                if (destination == null) {
                    navigation.page = HomePage.Messages
                } else {
                    onOpenWorkspace(destination)
                }
            },
            catalog = catalog,
            gateway = api.nativeGateway,
            onUnauthorized = { onUnauthorized(uiAuth) },
            onSearch = { searchState.openOrdinarySearch(navigation) },
            creationModels = creationModels,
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
                            if (canDisplayProfile(profile)) {
                                onOpenWorkspace(HermesWorkspace.Settings(profile, openBot = true))
                            }
                        },
                        attachment = { item ->
                            val detail = accountLibrary.detailFor(item, taskAccess)
                            if (detail != null) {
                                onOpenWorkspace(detail)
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
                            if (canDisplayProfile(owner) &&
                                !workspaces.forProfile(owner).cannotReadJob(id)
                            ) {
                                onOpenWorkspace(
                                    HermesWorkspace.Schedule(sourceProfile = owner, taskId = id),
                                )
                            }
                        },
                        local = searchHost::openSearchResult,
                        remote = searchHost::openRemoteSearchResult,
                        search = searchHost.sessionQuery,
                        canListSessions = canListSessions,
                        denied = taskAccess::sessionHidden,
                    ),
                    initialSearch = searchState.requestedHistorySearch,
                    onInitialSearch = searchState::consumeHistorySearch,
                    onBack = {
                        val prior = searchState.takeHistorySearchOrigin(navigation)
                        if (prior != null && taskAccess.active && prior.host === navigation) {
                            navigation.page = prior.page
                            onOpenWorkspace(prior.workspace)
                            navigation.managementPage.value = prior.managementPage
                            parity.commandPaletteController.resumeResults()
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
                            canChat(owner) &&
                            canListSessions(owner) &&
                            !sprint.isDirectoryDenied(owner) &&
                            opening.authentication == api.nativeGateway.authenticationGeneration &&
                            opening.grant == runCatching { profiles.profileGrant(owner) }.getOrNull()
                        ) {
                            state.openProjectDraft(opening)
                            revealDestinationChat()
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
                    onUnauthorized = { onUnauthorized(uiAuth) },
                    scheduleNavigation = scheduleNavigation,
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
}

@Composable
internal fun RootSessionDrawerHost(
    palette: Palette,
    state: ChatState,
    accountKey: String,
    homeState: SaveableStateHolder,
    dashboard: DashboardSessions,
    profiles: BotProfileStore,
    botPreferences: BotProfilePreferences,
    groups: HostedGroups,
    organization: SessionOrganization,
    markers: MessageReadState,
    directoryOwner: SessionDirectoryObservationOwner,
    directoryFilters: SessionDirectoryFilterState,
    feedController: RootMessageFeedController,
    catalog: InboxProjects,
    navigation: MobileNavigation,
    scheduleNavigation: ScheduleNavigation,
    drawer: DrawerState,
    wave2: Wave2WorkspaceController,
    parity: ParityRootState,
    taskAccess: TaskAccess,
    batchAccess: SessionBatchAccess,
    localSearch: LocalSessionSearch,
    searchHost: RootSearchNavigationHost,
    resultAccess: RootResultAndInboxAccess,
    resultCoordinator: RootResultAndInboxCoordinator,
    inboxItems: List<InboxItem>,
    inboxState: RootResultAndInboxState,
    mobileHandoffs: List<ForegroundHandoffItem>,
    currentRoom: HostedGroupRoom?,
    workspace: HermesWorkspace?,
    onOpenWorkspace: (HermesWorkspace?) -> Unit,
    verifiedRoutes: List<String>,
    primaryBot: String?,
    libraryRoute: String?,
    forkLinks: List<SessionForkLink>,
    minimal: Boolean,
    wideRecents: Boolean,
    multiSelectDeleteMode: Boolean,
    networkOnline: Boolean,
    networkRestricted: Boolean,
    nextRoute: () -> String?,
    onNewChat: () -> Unit,
    onNavigateTab: (HomeTab) -> Unit,
    onLeaveFork: () -> Unit,
    onLeaveSelection: () -> Unit,
    canDisplayProfile: (String?) -> Boolean,
    canListSessions: (String?) -> Boolean,
    content: @Composable (openSidebar: () -> Unit) -> Unit,
) {
    val uiAuth = state.authGeneration
    val directoryPolling = directoryOwner.directoryPolling
    val sidebarProjectItems =
        remember(catalog.entries, profiles.summaries) {
            catalog.entries.map { listing ->
                val proj = listing.project
                val botLabel =
                    profiles.summaries[proj.profile]?.label?.takeIf(String::isNotBlank)
                        ?: proj.profile
                val qualifiedIds =
                    listing.previewIds.mapTo(mutableSetOf()) { raw ->
                        if (':' in raw) raw else profileSessionKey(proj.profile, raw)
                    }
                SidebarProjectItem(
                    key = "${proj.profile}:${proj.id}",
                    id = proj.id,
                    name = proj.name,
                    profile = proj.profile,
                    botLabel = botLabel,
                    subtitle =
                        proj.directories.firstOrNull()
                            ?: proj.description.takeIf(String::isNotBlank),
                    kind = proj.kind,
                    sessionCount = listing.count,
                    sessionIds = qualifiedIds,
                    onOpenProject = {
                        val owner = taskAccess.owner(proj.profile)
                        if (owner != null) {
                            navigation.requestProject(DirectedProject(owner, listing))
                        }
                        navigation.openProjects()
                    },
                )
            }
        }
    SessionDrawer(
        scheduleNavigation = scheduleNavigation,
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
                            active = drawer.isClosed && navigation.overlay == null,
                            onNew = onNewChat,
                            showAll = { onNavigateTab(HomeTab.Conversations) },
                        )
                    }
                }
            } else {
                null
            },
        destinations =
            DrawerDestinations(
                total = feedController.totals,
                rows =
                    feedController.feed.associate { row ->
                        row.key to row.unreadSnapshot(markers.marked(row.key))
                    },
                prepareMark = resultAccess.reads::prepareMark,
                select = onNavigateTab,
                minimal = minimal,
                onOpenProjects = navigation::openProjects,
                onOpenSchedule = {
                    val scheduleOwner = primaryBot ?: verifiedRoutes.firstOrNull()
                    if (scheduleOwner != null) {
                        navigation.showDetail(
                            HermesWorkspace.Schedule(sourceProfile = scheduleOwner),
                        )
                    } else {
                        onNavigateTab(HomeTab.Activity)
                    }
                },
                onOpenKanban = {
                    val kanbanOwner = primaryBot?.let(taskAccess::owner)
                    if (kanbanOwner != null) {
                        parity.openForBot(ParityRoute.Kanban, kanbanOwner)
                    } else {
                        onNavigateTab(HomeTab.Activity)
                    }
                },
                pendingActivityCount =
                    inboxItems.size +
                        resultCoordinator.drawerCounts.unreadResultCount +
                        mobileHandoffs.sumOf { it.count },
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
        onNewChat = onNewChat,
        onRefresh = {
            directoryPolling.pull()
            wave2.refreshServerHealth(dashboard.servers, uiAuth, force = true)
        },
        onOpenChanged = { open ->
            if (open) {
                onLeaveFork()
                wave2.refreshServerHealth(dashboard.servers, uiAuth)
            } else {
                onLeaveSelection()
            }
            directoryPolling.drawer(open)
        },
        onVisibleSessionsChanged = { directoryOwner.updateVisibleSessions(it) },
        coveredByWorkspace = workspace is HermesWorkspace.SidebarPage,
        drawer = drawer,
        localSearch = localSearch,
        onSearchHit = searchHost::openSearchResult,
        organization = organization,
        shelfVisible = resultCoordinator::shelfVisible,
        canDisplayProfile = canListSessions,
        drawerCounts = resultCoordinator.drawerCounts,
        onOpenResults = { inboxState.openResultsHistory() },
        onOpenBranchesLibrary =
            if (canDisplayProfile(libraryRoute)) {
                { onOpenWorkspace(HermesWorkspace.Plans(ParallelRoute.Library, libraryRoute)) }
            } else {
                null
            },
        serverName = feedController.currentInstanceName,
        serverHealth = wave2.serverHealthByOrigin[feedController.currentServerOriginKey],
        currentServerOriginKey = feedController.currentServerOriginKey,
        serverHealthCheck =
            wave2.serverChecksByOrigin[feedController.currentServerOriginKey] ?: ServerCheck(),
        savedServers = feedController.savedSidebarServers,
        onQuickSwitchServer = feedController.switcher.select,
        onOpenServerSettings = feedController.switcher.manage,
        multiSelectDeleteMode = multiSelectDeleteMode,
        onExitMultiSelectDelete = onLeaveSelection,
        onBulkDeleteSessions = { selectedItems, closed ->
            SessionBatchScreen(batchAccess, fromDrawer = selectedItems, onClose = closed)
        },
        pendingApprovalSessionKeys = feedController.pendingApprovalSessionKeys,
        botFilterOptions = feedController.botFilterOptions,
        selectedBotFilter = directoryFilters.selectedBotFilter,
        onSelectBotFilter = directoryFilters::selectBotFilter,
        supportsExternalChannelsToggle = verifiedRoutes.isNotEmpty(),
        includeExternalChannels = directoryFilters.includeExternalChannels,
        onToggleExternalChannels = directoryFilters::updateIncludeExternalChannels,
        remoteSearch = searchHost.sessionQuery,
        earlierMessageSearch = searchHost.earlierMessageSearchHost,
        isOffline = !networkOnline || networkRestricted,
        onRemoteSearchHit = searchHost::openRemoteSearchResult,
        supportsCloudArchive = verifiedRoutes.isNotEmpty(),
        cloudArchivedItems = feedController.cloudArchivedItems,
        identityIndex = feedController.archivedIndex,
        denied = taskAccess::sessionHidden,
        cloudArchivedLoading = state.directory.loading,
        onLoadArchivedSessions = {
            if (state.directory.error != null || !state.directory.hasResult) {
                directoryPolling.pull()
            }
        },
        mutations = feedController.sidebarMutations,
        forkLinks = forkLinks,
        extraItems =
            groups.rooms
                .filter { canDisplayProfile(it.profile) && groups.canReadRoom(it) }
                .map { room ->
                    val groupStatus =
                        if (room.needsAction) {
                            SessionDisplayStatus.NeedsConfirmation
                        } else {
                            SessionDisplayStatus.Idle
                        }
                    SessionSidebarItem(
                        key = room.key,
                        title = room.name,
                        status =
                            if (room.needsAction) {
                                SessionDisplayStatus.NeedsConfirmation.label
                            } else {
                                "群聊"
                            },
                        selected = currentRoom?.key == room.key,
                        lastActiveAt = room.updatedAt,
                        onSelect = { feedController.openRoom(room) },
                        nonHistoryTarget =
                            groups.captureRoomRead(room).let { read ->
                                SidebarNonHistoryTarget.group(room) {
                                    read() && canDisplayProfile(room.profile)
                                }
                            },
                        profileName = room.profile,
                        displayStatus = groupStatus,
                    )
                },
        externalSelection = currentRoom?.created == true,
        footer = { open, close ->
            BotProfileFooter(
                profiles,
                botPreferences.activeProfile,
                open,
                onSelect = {
                    botPreferences.select(it)
                    val route = nextRoute()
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
                    onOpenWorkspace(
                        HermesWorkspace.Settings(botPreferences.activeProfile ?: primaryBot),
                    )
                },
            )
        },
        content = content,
    )
}
