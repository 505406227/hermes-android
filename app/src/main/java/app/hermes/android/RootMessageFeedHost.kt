package app.hermes.android

import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.ui.res.stringResource

internal fun shouldPullArchivedDirectory(directory: SessionDirectory): Boolean =
    directory.error != null || !directory.hasResult

internal fun filterRunningFeedRows(feed: List<MessageFeedRow>): List<MessageFeedRow> =
    feed.filter { it.activeTurn && it.summary.status != MessageStatus.Waiting }

internal fun canOpenOrCreateGroup(
    room: HostedGroupRoom,
    profiles: BotProfileStore,
    groups: HostedGroups,
): Boolean =
    profiles.directoryVerified &&
        room.profile in profiles.directory?.profiles.orEmpty() &&
        (
            room.created &&
                groups.canReadRoom(room) ||
                !room.created &&
                groups.canCreateAsHost(room.profile)
        )

internal fun buildDrawerUnreadRows(
    feed: List<MessageFeedRow>,
    markers: MessageReadState,
): Map<String, UnreadSnapshot> =
    feed.associate { row ->
        row.key to row.unreadSnapshot(markers.marked(row.key))
    }

internal fun buildDrawerGroupItems(
    groups: HostedGroups,
    currentRoom: HostedGroupRoom?,
    canDisplayProfile: (String?) -> Boolean,
    openRoom: (HostedGroupRoom) -> Boolean,
): List<SessionSidebarItem> =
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
                onSelect = { openRoom(room).let { } },
                nonHistoryTarget =
                    groups.captureRoomRead(room).let { read ->
                        SidebarNonHistoryTarget.group(room) {
                            read() && canDisplayProfile(room.profile)
                        }
                    },
                profileName = room.profile,
                displayStatus = groupStatus,
            )
        }

internal fun buildDrawerProjectItems(
    entries: List<ProjectListing>,
    summaries: Map<String, BotProfileSummary>,
    taskAccess: TaskAccess,
    navigation: MobileNavigation,
): List<SidebarProjectItem> =
    entries.map { listing ->
        val proj = listing.project
        val botLabel =
            summaries[proj.profile]?.label?.takeIf(String::isNotBlank)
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

internal fun drawerPendingActivityCount(
    inboxCount: Int,
    unreadResultCount: Int,
    mobileHandoffs: List<ForegroundHandoffItem>,
): Int = inboxCount + unreadResultCount + mobileHandoffs.sumOf { it.count }

/**
 * Cohesive owner for the computed message feed, unread snapshot, conversation mutations,
 * server switcher, live directory/health projections, and shared commands across home,
 * directory, drawer, and chat.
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
    val uiAuth: Int,
    val directory: SessionDirectory,
    val currentRoom: HostedGroupRoom?,
    val forkLinks: List<SessionForkLink>,
    val supportsCloudArchive: Boolean,
    val supportsExternalChannelsToggle: Boolean,
    val isOffline: Boolean,
    val cloudArchivedLoading: Boolean,
    val checkingProfiles: Boolean,
    val currentServerHealth: ServerHealthSnapshot?,
    val currentServerHealthCheck: ServerCheck,
    private val deliveriesCountProvider: () -> Int,
    val pullDirectory: () -> Unit,
    val loadArchivedIfNeeded: () -> Unit,
    val retryProfilesDirectory: () -> Unit,
    val setDrawerDirectoryOpen: (Boolean) -> Unit,
    val updateVisibleSessions: (List<DirectorySession>) -> Unit,
    val refreshServerHealth: (Boolean) -> Unit,
    val refreshDirectoryAndHealth: () -> Unit,
    val localSnapshot: (SessionState) -> UnreadSnapshot,
    val onUnauthorized: (Int) -> Unit,
    val batchAccess: SessionBatchAccess,
) {
    val archivedForkChildKeys: Set<String>
        get() = archivedIndex.forkChildKeys

    val runningRows: List<MessageFeedRow>
        get() = filterRunningFeedRows(feed)

    val deliveriesCount: Int
        get() = deliveriesCountProvider()

    @Composable
    fun HomeAndDrawerHost(
        identity: AccountIdentityHandle,
        workspace: WorkspaceSessionHandle,
        directory: DirectoryReadHandle,
        collaboration: CollaborationStoresHandle,
        botCreator: DashboardBotCreator,
        homeNav: RootHomeNavigationOwner,
        handoffHost: RootForegroundHandoffHost,
        resultHost: RootResultAndInboxHost,
        transcriptTools: TranscriptToolController,
        showMeeting: (WorkgroupOrigin, WorkgroupProposal?) -> Unit,
        content: @Composable (openSidebar: () -> Unit) -> Unit,
    ) {
        RootHomeAndDrawerHost(
            identity = identity,
            workspace = workspace,
            directory = directory,
            collaboration = collaboration,
            botCreator = botCreator,
            homeState = homeNav.homeState,
            feedController = this,
            homeNav = homeNav,
            handoffHost = handoffHost,
            directoryFilters = directory.filters,
            searchHost = homeNav.searchHost,
            resultHost = resultHost,
            transcriptTools = transcriptTools,
            showMeeting = showMeeting,
            content = content,
        )
    }
}

@Composable
internal fun rememberRootMessageFeed(
    activity: MainActivity,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    groups: HostedGroups,
    accountSwitch: RootAccountSwitchCoordinator,
    dashboard: DashboardSessions,
    searchHost: RootSearchNavigationHost,
    resultHost: RootResultAndInboxHost,
    homeNav: RootHomeNavigationOwner,
    turnCommands: RootTurnCommands,
    groupWorkgroup: GroupAndWorkgroupState,
    currentRoom: HostedGroupRoom?,
): RootMessageFeedController {
    val widget = rememberWorkspaceWidgetEnabled(activity, identity.dashboardAccount)
    val controller =
        rememberRootMessageFeed(
            identity = identity,
            workspace = workspace,
            directory = directory,
            groups = groups,
            accountSwitch = accountSwitch,
            dashboard = dashboard,
            searchHost = searchHost,
            resultHost = resultHost,
            homeNav = homeNav,
            turnCommands = turnCommands,
            groupWorkgroup = groupWorkgroup,
            currentRoom = currentRoom,
            widgetEnabled = widget,
        )
    WorkspaceWidgetBridge(
        activity = activity,
        identity = identity,
        workspace = workspace,
        homeNav = homeNav,
        feedController = controller,
        inboxItems = resultHost.inboxItems,
        visible = widget,
    )
    return controller
}

@Composable
internal fun rememberRootMessageFeed(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    groups: HostedGroups,
    accountSwitch: RootAccountSwitchCoordinator,
    dashboard: DashboardSessions,
    searchHost: RootSearchNavigationHost,
    resultHost: RootResultAndInboxHost,
    homeNav: RootHomeNavigationOwner,
    turnCommands: RootTurnCommands,
    groupWorkgroup: GroupAndWorkgroupState,
    currentRoom: HostedGroupRoom?,
    widgetEnabled: Boolean,
): RootMessageFeedController {
    val state = identity.state
    val api = identity.api
    val minimal = identity.minimal
    val profiles = workspace.profiles
    val sprint = workspace.sprint
    val wave2 = workspace.wave2
    val taskAccess = workspace.taskAccess
    val access = workspace.access
    val onUnauthorized: (Int) -> Unit = workspace.lifecycle::handle401
    val organization = directory.organization
    val markers = directory.markers
    val archives = directory.archives
    val directoryOwner = directory.directoryOwner
    val resultAccess = resultHost.access
    val inboxItems = resultHost.inboxItems
    val localSnapshot: (SessionState) -> UnreadSnapshot = resultAccess::localSnapshot
    val navigation = homeNav.navigation
    val sessionNavigation = homeNav.sessionNavigation
    val inboxState = homeNav.inboxState
    val revealDestinationChat = homeNav::revealDestinationChat
    val forkLinks = directory.environment.forkLinks
    val networkOnline = directory.environment.networkRoute.networkOnline
    val networkRestricted = directory.environment.networkRoute.networkRestricted
    val uiAuth = state.authGeneration
    val verifiedRoutes = access.verifiedRoutes
    val directoryRouter = directoryOwner.directoryRouter
    val compactChat = !minimal && compactChatWindow()
    val showFeed = navigation.page != HomePage.Chat
    val needsDrawerCounts =
        !minimal &&
            (
                !compactChat ||
                    navigation.workspace != null ||
                    homeNav.drawer.isOpen ||
                    homeNav.drawer.targetValue == DrawerValue.Open ||
                    navigation.adjacentRequest != null
            )
    val needsFeed = widgetEnabled || showFeed || needsDrawerCounts
    val batchAccess =
        conversationBatchAccess(
            api = api,
            state = state,
            profiles = profiles,
            sprint = sprint,
            taskAccess = taskAccess,
            organization = organization,
            directoryOwner = directoryOwner,
            onUnauthorized = onUnauthorized,
            expectedAuth = uiAuth,
            onNewChat = sessionNavigation::newChat,
        )
    val onOpenServerSettings: () -> Unit = {
        navigation.workspace =
            HermesWorkspace.Settings(
                profile = identity.botPreferences.activeProfile ?: workspace.primaryBot,
                initialSection = ConsolidatedSettingsSection.SERVER_ACCOUNT,
            )
    }
    val pullDirectory: () -> Unit = {
        directoryOwner.directoryPolling.pull()
    }
    val loadArchivedIfNeeded: () -> Unit = {
        if (shouldPullArchivedDirectory(state.directory)) {
            directoryOwner.directoryPolling.pull()
        }
    }
    val retryProfilesDirectory: () -> Unit = {
        directoryOwner.retryProfilesDirectory()
    }
    val setDrawerDirectoryOpen: (Boolean) -> Unit = { open ->
        directoryOwner.directoryPolling.drawer(open)
    }
    val updateVisibleSessions: (List<DirectorySession>) -> Unit = { entries ->
        directoryOwner.updateVisibleSessions(entries)
    }
    val refreshServerHealth: (Boolean) -> Unit = { force ->
        wave2.refreshServerHealth(dashboard.servers, uiAuth, force = force)
    }
    val refreshDirectoryAndHealth: () -> Unit = {
        pullDirectory()
        refreshServerHealth(true)
    }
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
            .filter { access.canListSessions(it.sessionId.sessionProfile()) }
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
                            access.canListSessions(bot) &&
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
                            if (directoryOwner.entryMatchesCurrent(routed)) {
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
                    access.canDisplayProfile(target.profile) &&
                    (
                        !target.group ||
                            groups.rooms.any {
                                it.key == target.id &&
                                    it.profile == target.profile &&
                                    groups.canReadRoom(it)
                            }
                    )
            },
            changed = { profile -> directoryOwner.directoryPolling.changed(profile) },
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
                access.canListSessions(profile) &&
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
                        directoryOwner.directoryPolling.changed(profile)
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
    val currentServerHealth = wave2.serverHealthByOrigin[currentServerOriginKey]
    val currentServerHealthCheck = wave2.serverChecksByOrigin[currentServerOriginKey] ?: ServerCheck()
    val currentInstanceName =
        savedSidebarServers.firstOrNull { it.isCurrent }?.name?.takeIf(String::isNotBlank)
            ?: if (api.phone != null) localPhoneName else api.origin.host
    val switcher =
        ServerSwitcher(
            savedSidebarServers,
            refresh = { refreshServerHealth(false) },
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
            access.canListSessions(owner) &&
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
            if (directoryOwner.entryMatchesCurrent(routed)) {
                resultAccess.reads.entering(state.current, snapshot)
            }
        }
    }
    val openRoom: (HostedGroupRoom) -> Boolean = { room ->
        if (!access.canDisplayProfile(room.profile) || !groups.canReadRoom(room)) {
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
            !access.canDisplayProfile(row.profile) ||
            (row.room == null && !access.canListSessions(row.profile)) ||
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
                access::canDisplayProfile,
                access::canListSessions,
                taskAccess::sessionHidden,
                openLocal,
                openDirect,
                { openRoom(it).let { } },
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
            canDisplayProfile = access::canDisplayProfile,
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
                    !access.isSessionDenied(target) &&
                    access.canDisplayProfile(target.botProfile)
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
            onVisible = updateVisibleSessions,
        )
    val supportsCloudArchive = verifiedRoutes.isNotEmpty()
    val supportsExternalChannelsToggle = verifiedRoutes.isNotEmpty()
    val isOffline = !networkOnline || networkRestricted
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
        uiAuth = uiAuth,
        directory = state.directory,
        currentRoom = currentRoom,
        forkLinks = forkLinks,
        supportsCloudArchive = supportsCloudArchive,
        supportsExternalChannelsToggle = supportsExternalChannelsToggle,
        isOffline = isOffline,
        cloudArchivedLoading = state.directory.loading,
        checkingProfiles = directoryOwner.refreshingDirectory,
        currentServerHealth = currentServerHealth,
        currentServerHealthCheck = currentServerHealthCheck,
        deliveriesCountProvider = {
            countRoutinesInboxUnread(sprint.routinesSnapshots, access.verifiedRoutes.toSet())
        },
        pullDirectory = pullDirectory,
        loadArchivedIfNeeded = loadArchivedIfNeeded,
        retryProfilesDirectory = retryProfilesDirectory,
        setDrawerDirectoryOpen = setDrawerDirectoryOpen,
        updateVisibleSessions = updateVisibleSessions,
        refreshServerHealth = refreshServerHealth,
        refreshDirectoryAndHealth = refreshDirectoryAndHealth,
        localSnapshot = localSnapshot,
        onUnauthorized = onUnauthorized,
        batchAccess = batchAccess,
    )
}
