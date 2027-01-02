package app.hermes.android

import android.widget.Toast
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.hermes.android.designsystem.HermesDesign
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.UUID

internal fun shouldPullArchivedDirectory(directory: SessionDirectory): Boolean = directory.error != null || !directory.hasResult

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
            required = navigation.page == HomePage.Projects || navigation.projectFilter != null || homeNav.drawer.isOpen,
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
