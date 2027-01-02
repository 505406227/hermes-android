package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun rememberRootResultAndInboxHost(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
    activity: MainActivity,
    homeNav: RootHomeNavigationOwner,
    chatPrep: RootActiveChatPrep,
    branchCount: Int,
): RootResultAndInboxHost {
    val api = identity.api
    val state = identity.state
    val minimal = identity.minimal
    val dashboardAccount = identity.dashboardAccount
    val groups = collaboration.groups
    val accountLibrary = collaboration.accountLibrary
    val inboxState = homeNav.inboxState
    val parity = homeNav.parity
    val navigation = homeNav.navigation
    val scheduleNavigation = homeNav.scheduleNavigation
    val sessionNavigation = homeNav.sessionNavigation
    val revealDestinationChat = homeNav::revealDestinationChat
    val session = chatPrep.target.session
    val currentRoom = chatPrep.target.room
    val currentRoomSlot = chatPrep.target.roomSlot
    val transcriptAvailable = chatPrep.target.transcriptAvailable
    val timelineReading = chatPrep.readingSession.timelineReading
    val approvalJobSelections =
        LocalApprovalJobSelectionStore.current
            ?: remember(identity.accountKey, identity.state.authGeneration) { ApprovalJobSelectionStore() }
    val profiles = workspace.profiles
    val sessionAccess = workspace.access
    val sprint = workspace.sprint
    val wave2 = workspace.wave2
    val taskAccess = workspace.taskAccess
    val workspaces = workspace.workspaces
    val inboxItems =
        rememberInboxItems(
            state,
            groups,
            sessionAccess::canDisplayProfile,
            taskAccess,
            taskAccess::sessionHidden,
        )
    val pendingGroups = pendingGroupsFor(inboxItems, minimal)
    val pendingGroupBanner: @Composable () -> Unit = { PendingGroupBanner(pendingGroups, inboxState, minimal) }
    val resultInbox = directory.resultInbox
    val directoryOwner = directory.directoryOwner
    val directoryRouter = directoryOwner.directoryRouter
    val connectionState = directory.environment.connectionState
    val scheduleCacheRevision = connectionState.scheduleCacheRevision
    val networkOffline = directory.environment.networkRoute.let { !it.networkOnline || it.networkRestricted }
    val routes = sessionAccess.routes
    val scheduleProfile = currentRoom?.profile ?: session.botProfile ?: sessionAccess.nextRoute()
    val activeWorkspace = navigation.workspace
    val resultCache =
        remember(workspaces, scheduleProfile) {
            scheduleProfile?.let(workspaces::forProfile)
        }
    LaunchedEffect(resultCache) {
        resultCache?.accessRevision?.collect { connectionState.scheduleCacheRevision++ }
    }
    LaunchedEffect(activeWorkspace) {
        if (activeWorkspace == null) connectionState.scheduleCacheRevision++
    }
    val resultProfiles = if (profiles.directoryDenied) emptyList() else profiles.directory?.profiles
    val canPresent: (ResultSource) -> Boolean = { source ->
        source.canListInInbox(sprint::isDirectoryDenied, taskAccess::sessionHidden)
    }
    val visibleResults =
        if (state.logged) {
            visibleResultEntries(resultInbox, workspaces, groups, resultProfiles)
                .filter { canPresent(it.source) }
        } else {
            emptyList()
        }
    val resultEntries = visibleResults.filterNot { it.source.kind == ResultKind.Schedule }
    val resultEpoch = resultInbox.generation
    val resultAuth = state.authGeneration

    fun privateChatReview(): ChatReview? {
        if (currentRoom != null || session.hostedRoomKey != null) return null
        if (!transcriptAvailable || session.previewUnavailable) return null
        val grant = sessionAccess.inputHistoryGrant(session)
        val discoveries = DiscoveryReview(taskAccess, session, wave2.libraryIndex)
        return ChatReview(
            session,
            current = {
                state.logged &&
                    state.authGeneration == resultAuth &&
                    state.current === session &&
                    sessionAccess.roomSlot(session)?.let(groups::roomForDraft) == null &&
                    sessionAccess.canDisplayProfile(session.botProfile) &&
                    !sessionAccess.isSessionDenied(session) &&
                    !directoryOwner.historyLoader.crossesForkBoundary(session)
            },
            timeline = timelineReading::current,
            input = { grant != null && sessionAccess.inputHistoryGrant(session) == grant },
            results = { discoveries.current(session, taskAccess, wave2.libraryIndex) },
        )
    }

    fun roomResultReview(): RoomResultReview? {
        val room = currentRoom ?: return null
        val slot = currentRoomSlot ?: return null
        if (!transcriptAvailable || session.previewUnavailable) return null
        val binding = groups.attachmentScope(slot)
        val retained = groups.captureRoomRead(room)
        val revision = session.accessRevision
        return RoomResultReview(room) {
            state.logged &&
                state.authGeneration == resultAuth &&
                resultInbox.generation == resultEpoch &&
                state.current === session &&
                session.accessRevision == revision &&
                !session.previewUnavailable &&
                !sessionAccess.isSessionDenied(session) &&
                sessionAccess.canDisplayProfile(session.botProfile) &&
                sessionAccess.canDisplayProfile(room.profile) &&
                sessionAccess.roomSlot(session) == slot &&
                groups.attachmentScope(slot) == binding &&
                groups.roomForDraft(slot)?.let {
                    it.key == room.key && it.created && it.members.isNotEmpty()
                } == true &&
                retained()
        }
    }

    val localizedContext =
        LocalLocalizedContext.current
            ?: LocalContext.current.forHermesLocale(LocalHermesLocale.current)
    val localizedResources = localizedContext.resources
    val taskSnapshot by remember(
        state,
        taskAccess,
        routes,
        sprint,
        resultEntries,
        accountLibrary,
        localizedResources,
    ) {
        derivedStateOf(structuralEqualityPolicy()) {
            buildParityCommandCenterSnapshot(
                serverOrigin =
                    api.origin
                        .toString()
                        .trimEnd('/'),
                serverLabel = if (api.phone != null) "本机" else api.origin.host,
                allowedProfiles = routes.toSet(),
                state = state,
                access = taskAccess,
                sprint = sprint,
                results = resultEntries,
                artifacts = accountLibrary.visible,
                resources = localizedResources,
            )
        }
    }
    val localSnapshotAction: (SessionState) -> UnreadSnapshot = { target ->
        if (!sessionAccess.canListSessions(target.botProfile)) {
            UnreadSnapshot()
        } else {
            val match =
                directoryRouter.identityIndex().let { idx ->
                    state.directory.sessions().singleOrNull {
                        idx.findLocalSession(it, state.sessions.values) === target
                    }
                }
            directory.conversationReads.reads.snapshot(target, match, canPresent)
        }
    }
    val resultAccess =
        RootResultAndInboxAccess(
            resultCache = resultCache,
            resultProfiles = resultProfiles,
            visibleResults = visibleResults,
            resultEntries = resultEntries,
            resultEpoch = resultEpoch,
            resultAuth = resultAuth,
            taskSnapshot = taskSnapshot,
            unreadAccess = directory.conversationReads.unreadAccess,
            reads = directory.conversationReads.reads,
            canPresent = canPresent,
            buildPrivateChatReview = ::privateChatReview,
            buildRoomResultReview = ::roomResultReview,
            localSnapshotAction = localSnapshotAction,
        )

    BindRelayNotifications(
        activity,
        dashboardAccount,
        state,
        inboxState.noticeOpenings,
        directoryReady =
            profiles.directoryVerified ||
                profiles.directoryDenied ||
                profiles.directoryError.isNotBlank(),
        mayLeave = scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane(),
        allowed = { bot, id ->
            profiles.directoryVerified &&
                !profiles.directoryDenied &&
                sessionAccess.canListSessions(bot) &&
                !taskAccess.sessionHidden(bot, id)
        },
        capture = { bot, id ->
            captureRelaySnapshot(
                bot = bot,
                id = id,
                state = state,
                directoryRouter = directoryRouter,
                resultAccess = resultAccess,
                canListSessions = sessionAccess::canListSessions,
            )
        },
    ) { bot, info, snapshot ->
        val opened =
            sessionNavigation.openWorkspaceSession(
                id = info.id,
                profile = bot,
                sourceHint = info.source,
            ) { target, entry ->
                target.botProfile == bot &&
                    target.hostedRoomKey == null &&
                    !target.previewUnavailable &&
                    !sessionAccess.isSessionDenied(target) &&
                    (!isExternalChannelSource(target.sourceChannel) || target.sourceChannel == info.source) &&
                    entry?.archived != true &&
                    entry?.allKnownKeys()?.any { taskAccess.sessionHidden(bot, it) } != true
            }
        if (opened) resultAccess.reads.entering(state.current, snapshot)
        opened
    }
    RootQuickReplyReturnEffect(
        activity = activity,
        dashboardAccount = dashboardAccount,
        state = state,
        profiles = profiles,
        taskAccess = taskAccess,
        access = sessionAccess,
        scheduleNavigation = scheduleNavigation,
        noticeOpenings = inboxState.noticeOpenings,
        sessionOpener = sessionNavigation,
    )
    RootAgentProgressJumpEffect(
        activity = activity,
        accountKey = identity.accountKey,
        api = api,
        state = state,
        profiles = profiles,
        taskAccess = taskAccess,
        access = sessionAccess,
        parity = parity,
        scheduleNavigation = scheduleNavigation,
        noticeOpenings = inboxState.noticeOpenings,
        localSnapshot = resultAccess::localSnapshot,
        openLocalEntry = sessionNavigation::openLocalEntry,
        sessionOpener = sessionNavigation,
    )

    fun reviewTask(
        item: CommandCenterItem,
        showArtifacts: Boolean = false,
    ) {
        val source = item.source
        val owner = source.owner
        if (owner == null ||
            !taskAccess.retains(owner, source.sessionId?.takeIf { it.isNotBlank() }) ||
            owner.profile != source.profile ||
            source.serverId.trimEnd('/') != owner.server.trimEnd('/') ||
            source.location != null &&
            taskAccess.resolve(source.location, true) == null
        ) {
            state.hint = "无法核实原任务。请刷新后查看。"
            return
        }
        parity.review = TemporaryTaskReview(navigation.captureOrigin(state.current), item, showArtifacts)
    }

    fun privateDraftRecipient(profile: String): PrivateDraftRecipient? {
        val owner = taskAccess.owner(profile) ?: return null
        val slot = state.privateDraftSlot(profile)
        val binding = groups.attachmentScope(slot)
        if (binding.roomKey != null || groups.roomForDraft(slot) != null) return null
        val editor = state.composer.takeIf { it.botProfile == profile }
        if (editor != null && (!sessionAccess.canEditTarget(editor) || editor.previewUnavailable || editor.stale)) {
            return null
        }
        return PrivateDraftRecipient(owner, binding, editor)
    }

    val agentActions =
        agentPanelActions(
            ownerForBot = { profile -> parity.ownerForBot(profile) },
            modelFor = { actor ->
                agentPanelModel(
                    actor,
                    profiles.summaries[actor.profile],
                    profiles.details[actor.profile],
                    resultAccess.taskSnapshot.items,
                    offline = networkOffline,
                    defaultProfile = profiles.directory?.defaultProfile,
                )
            },
            avatarFor = { profiles.avatars[it.profile] },
            openPage = parity::openForBot,
            openProfile = { actor, field ->
                if (!taskAccess.retains(actor)) {
                    CHANGED_ROUTE_OWNER
                } else if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
                    "请先完成当前编辑。"
                } else {
                    navigation.workspace =
                        HermesWorkspace.Settings(
                            actor.profile,
                            ConsolidatedSettingsSection.MANAGED_PROFILE,
                            openBot = true,
                            requestedOwner = actor,
                            requestedField = field,
                        )
                    null
                }
            },
            openSchedule = { actor ->
                if (!taskAccess.retains(actor)) {
                    CHANGED_ROUTE_OWNER
                } else if (!scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane()) {
                    "请先完成当前编辑。"
                } else {
                    navigation.showDetail(
                        HermesWorkspace.Schedule(sourceProfile = actor.profile, requestedOwner = actor),
                    )
                    null
                }
            },
            openDraft = { actor ->
                when {
                    !taskAccess.retains(actor) -> CHANGED_ROUTE_OWNER
                    !sessionAccess.canChat(actor.profile) -> "请先连接实例并刷新 Bot 列表。"
                    !scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane() ->
                        "请先完成当前编辑。"
                    privateDraftRecipient(actor.profile)?.owner != actor ->
                        "请先处理该 Bot 的群聊草稿或检查权限。"
                    else -> {
                        sessionNavigation.openBotDraft(actor.profile, actor.login)
                        if (state.current === state.composer && state.current.botProfile == actor.profile) {
                            null
                        } else {
                            CHANGED_ROUTE_OWNER
                        }
                    }
                }
            },
            review = { actor, task ->
                val original = task.source
                val item =
                    original?.let { selected ->
                        resultAccess.taskSnapshot.items.singleOrNull {
                            it.belongsToAgent(actor) && it.matchesSelection(selected)
                        }
                    }
                if (item == null ||
                    !taskAccess.retains(actor, item.source.sessionId?.takeIf { it.isNotBlank() }) ||
                    item.source.location?.let { taskAccess.resolve(it, true) == null } == true
                ) {
                    "任务已变化。请重新查看。"
                } else {
                    // The review must restore the original conversation, not the dismissed menu.
                    if ((parity.activeChatOverlay as? ParityChatOverlay.AgentQuickPanel)?.owner == actor) {
                        parity.activeChatOverlay = null
                    }
                    reviewTask(item)
                    null
                }
            },
        )

    fun reviewPrompt(
        wanted: InboxTarget.Prompt,
        thread: SessionState,
    ) {
        val item =
            resultAccess.taskSnapshot.items.singleOrNull { item ->
                val source = item.source
                source.location?.sameTurn(thread) == true &&
                    wanted.startedAt == source.location.startedAt &&
                    wanted.sessionKey == thread.key &&
                    source.prompt?.promptSection() == wanted.section &&
                    (wanted.location == null || wanted.location == source.location) &&
                    (wanted.prompt == null || source.prompt === wanted.prompt) &&
                    source.pendingCard(thread) != null
            }
        if (item != null) reviewTask(item) else state.hint = "请求已处理或已变化。请刷新后查看。"
    }

    val shelfParents = sessionAccess.currentForkParentMap()

    fun shelfVisible(row: ShelvedSession): Boolean =
        workspace.personalAccess.shelfVisible(
            row,
            taskAccess::sessionHidden,
            shelfParents,
        )

    val archivedCount =
        directory.organization.entries.count { row ->
            row.shelf == SessionShelf.Archived &&
                shelfVisible(row) &&
                sessionAccess.canListSessions(row.entry?.sessionId?.sessionProfile())
        }
    val cachedScheduleJobs =
        remember(resultAccess.resultCache, scheduleCacheRevision, state.logged) {
            if (state.logged) resultAccess.resultCache?.cachedJobs() else null
        }
    val schedulesBlocked =
        remember(resultAccess.resultCache, scheduleCacheRevision, state.logged) {
            !state.logged || resultAccess.resultCache?.cannotReadJob(null) != false
        }
    val drawerCounts =
        computeDrawerCounts(
            inboxItems = inboxItems,
            resultEntries = resultAccess.resultEntries,
            cachedJobs = cachedScheduleJobs,
            schedulesBlocked = schedulesBlocked,
            branchCount = branchCount,
            archivedCount = archivedCount,
        )
    val activeResult = inboxState.activeResult()
    val resultLock = remember(activity) { AndroidPhoneLock(activity) }
    val requestedItem =
        activeResult?.let { tap ->
            val receipts by resultInbox.state.collectAsState()
            tap.target(resultAccess.visibleResults, receipts.entries)
        }
    val requestedSource = requestedItem?.source
    val hiddenResult =
        requestedSource?.takeIf { source ->
            minimal &&
                !profiles.directoryDenied &&
                !profiles.loginExpired &&
                source.confirmStandardMode(
                    verified = profiles.directoryVerified && source.profile in sessionAccess.verifiedRoutes,
                    refreshFailed =
                        !profiles.directoryVerified &&
                            !profiles.directoryDenied &&
                            profiles.directoryError.isNotBlank(),
                    cachedGrant = source.profile?.let(profiles::avatarGrant) != null,
                )
        }
    val canOpenResult =
        inboxState.requestedResult == null ||
            scheduleNavigation.canLeaveWorkspace() &&
            scheduleNavigation.canLeavePane()
    val displayed = inboxState.openResult
    val shownEntry =
        displayed?.let { target ->
            resultAccess.resultEntries.singleOrNull { entry ->
                target.stored.key == entry.key &&
                    target.display(entry) != null &&
                    inboxState.noticeOpenings.permitted() &&
                    resultInbox.currentResult(entry, target.epoch)
            }
        }

    fun openResultDiscussion(
        item: TaskResult,
        generation: Int,
        stored: TaskResult,
        epoch: Long,
        reader: ResultReadingTarget?,
    ): Boolean {
        val source = item.source
        val profile = source.profile ?: return false
        val readerMismatch =
            if (reader != null) {
                reader.display(stored) != item
            } else {
                stored != item || item.source.kind != ResultKind.Native
            }
        if (!state.logged ||
            generation != state.authGeneration ||
            inboxState.openResult !== reader ||
            !resultInbox.currentResult(stored, epoch) ||
            readerMismatch ||
            !inboxState.noticeOpenings.permitted() ||
            inboxState.cachedNotice == item.key ||
            !sessionAccess.canDisplayProfile(profile) ||
            !resultAccess.canPresentResult(source)
        ) {
            return false
        }
        var captured: ConversationReads.Entry? = null
        when (source.kind) {
            ResultKind.Native -> {
                if (!sessionAccess.canListSessions(profile)) return false
                val opened =
                    sessionNavigation.openSession(
                        id = source.owner,
                        rowId = item.discussionRow,
                        profile = profile,
                        sourceHint = null,
                    ) { target, entry ->
                        if (sessionAccess.isSessionDenied(target) ||
                            entry?.allKnownKeys()?.any { taskAccess.sessionHidden(profile, it) } == true
                        ) {
                            false
                        } else {
                            val snapshot = resultAccess.reads.snapshot(target, entry, resultAccess::canPresentResult)
                            captured = source.discussionEntry(target, snapshot)
                            captured != null
                        }
                    }
                if (!opened) return false
            }
            ResultKind.Group -> {
                val room =
                    groups.rooms.singleOrNull { it.key == source.owner && it.profile == profile } ?: return false
                if (!groups.canReadRoom(room)) return false
                val snapshot = resultAccess.reads.snapshot(room, groups.history(room))
                val target = sessionNavigation.draftForGroup(room)
                captured = source.discussionEntry(target, snapshot) ?: return false
                sessionNavigation.selectGroup(target)
                inboxState.requestGroupEvent(GroupEventLocation(room.key, item.eventId))
                revealDestinationChat()
            }
            ResultKind.Schedule, ResultKind.Legacy -> return false
        }
        val entry = captured ?: return false
        if (navigation.page != HomePage.Chat || !entry.matches(state.current)) return false
        resultAccess.reads.entering(entry)
        return true
    }

    fun showResultDetails(
        result: TaskResult,
        onAccepted: () -> Unit,
    ): Boolean =
        openResultDetailsIfCurrent(
            inboxState = inboxState,
            result = result,
            resultEntries = resultAccess.resultEntries,
            resultEpoch = resultAccess.resultEpoch,
            isLogged = state.logged,
            authGeneration = state.authGeneration,
            navigationGeneration = navigation.generation,
            isResultCurrent = resultInbox::currentResult,
            canPresentResult = resultAccess::canPresentResult,
            resolveGroupRoom = groups::noticeRoom,
            captureGroupRoom = groups::captureNoticeRoom,
            onAccepted = onAccepted,
            onRefreshGroup = { room, granted, generation ->
                identity.scope.launch {
                    if (!granted() ||
                        !inboxState.isOwnerCurrent() ||
                        !state.logged ||
                        state.authGeneration != generation
                    ) {
                        return@launch
                    }
                    try {
                        groups.refreshRooms(room.profile, setOf(room.id))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        if (failure is ApiException && failure.httpCode == 401) {
                            workspace.lifecycle.handle401(generation)
                        }
                    }
                }
            },
        )

    val resultCoordinator =
        RootResultAndInboxCoordinator(
            agentActions = agentActions,
            drawerCounts = drawerCounts,
            resultLock = resultLock,
            activeResult = activeResult,
            requestedItem = requestedItem,
            requestedSource = requestedSource,
            hiddenResult = hiddenResult,
            canOpenResult = canOpenResult,
            displayed = displayed,
            shownEntry = shownEntry,
            reviewTaskAction = ::reviewTask,
            privateDraftRecipientLookup = ::privateDraftRecipient,
            reviewPromptAction = ::reviewPrompt,
            shelfVisibleCheck = ::shelfVisible,
            openDiscussionAction = ::openResultDiscussion,
            showResultDetailsAction = ::showResultDetails,
        )
    val retryNotice = inboxState.effectiveRetryNotice(activeResult)

    BindPromptNotifications(
        activity,
        dashboardAccount,
        state,
        directory.markers,
        inboxState.noticeOpenings,
        allowed = {
            profiles.directoryVerified &&
                !profiles.directoryDenied &&
                sessionAccess.canListSessions(it)
        },
        denied = taskAccess::sessionHidden,
        snapshot = resultAccess::localSnapshot,
        snapshotReady = {
            (profiles.directoryVerified && state.restored && state.queueRestoreReady) ||
                profiles.directoryDenied
        },
        reattachingSessionRevisions = {
            (state.sessions.values + state.composer)
                .filter { session ->
                    val profile = session.botProfile
                    session.live == null &&
                        (session.nativePending != null || session.observedNative != null) &&
                        !session.stale &&
                        !session.previewUnavailable &&
                        profiles.directoryVerified &&
                        !profiles.directoryDenied &&
                        sessionAccess.canListSessions(profile) &&
                        !taskAccess.sessionHidden(profile, session.sessionId) &&
                        !taskAccess.sessionHidden(profile, session.storedSessionId) &&
                        !taskAccess.sessionHidden(profile, session.confirmedRealSid)
                }.associate { it.key to it.accessRevision }
        },
    ) { target, captured ->
        val thread = taskAccess.session(target.sessionKey)
        if (thread != null && captured.matches(thread)) {
            resultCoordinator.reviewPrompt(target, thread)
        } else {
            state.hint = "无法核实原请求。请打开动态查看。"
        }
    }

    LaunchedEffect(activeResult) {
        inboxState.syncActiveResult(activeResult)
    }

    DisposableEffect(activeResult, resultLock) {
        val watch = activeResult?.let { resultLock.observe(it::revoke) }
        onDispose { watch?.close() }
    }

    ResultNoticeEffect(
        inboxState.requestedResult,
        { inboxState.requestedResult },
        activeResult,
        state.logged,
        requestedSource,
        retryNotice,
        profiles.directoryVerified,
        profiles.directoryDenied,
        profiles.directoryError,
        minimal,
        canOpenResult,
    ) { tap ->
        if (activeResult == null || !resultLock.unlocked() || !resultInbox.validNotification(tap)) {
            inboxState.clearRequestedResult(tap)
            return@ResultNoticeEffect
        }
        if (!canOpenResult || retryNotice) return@ResultNoticeEffect
        if (!state.logged || hiddenResult != null) return@ResultNoticeEffect
        if (!profiles.directoryVerified &&
            !profiles.directoryDenied &&
            profiles.directoryError.isBlank()
        ) {
            return@ResultNoticeEffect
        }
        val account = dashboardAccount
        if (account == null ||
            requestedItem == null ||
            requestedSource == null ||
            !requestedSource.visibleTo(resultAccess.resultProfiles) ||
            profiles.directoryDenied ||
            minimal &&
            requestedSource.kind != ResultKind.Native
        ) {
            inboxState.clearRequestedResult(tap)
            state.hint = "此结果目前无法访问"
            return@ResultNoticeEffect
        }
        val generation = state.authGeneration
        val review =
            reviewResultNotice(
                account,
                requestedItem,
                profiles,
                sprint,
                groups,
                directoryOwner::evictUnavailablePhysicalSession,
            ) {
                inboxState.isOwnerCurrent() &&
                    inboxState.requestedResult === tap &&
                    inboxState.noticeOpenings.permitted() &&
                    state.logged &&
                    state.authGeneration == generation &&
                    activity.dashboard.account === account &&
                    resultInbox.validNotification(tap) &&
                    resultLock.unlocked()
            }
        currentCoroutineContext().ensureActive()
        val outcome =
            inboxState.applyNoticeReview(
                tap = tap,
                review = review,
                isStillValid = { resultInbox.validNotification(tap) },
                isResultCurrent = { resultInbox.currentResult(requestedItem, resultAccess.resultEpoch) },
                buildTarget = { preview -> ResultReadingTarget(requestedItem, resultAccess.resultEpoch, preview) },
            )
        if (outcome == NoticeReviewOutcome.Denied) {
            resultInbox.invalidateDeniedNotifications()
            state.hint = "无法核实这条通知，请回到消息列表查看"
        }
    }

    RootResultAndNoticeOverlaysHost(
        state = state,
        workspace = workspace,
        directory = directory,
        inboxState = inboxState,
        resultAccess = resultAccess,
        resultCoordinator = resultCoordinator,
        retryNotice = retryNotice,
        minimal = minimal,
        inboxItems = inboxItems,
        sessionKey = session.key,
        currentRoomKey = currentRoom?.key,
    )

    parity.review?.let { selection ->
        RootTemporaryTaskReviewSheetHost(
            selection = selection,
            identity = identity,
            workspace = workspace,
            directory = directory,
            collaboration = collaboration,
            homeNav = homeNav,
            resultAccess = resultAccess,
            minimal = minimal,
            approvalJobSelections = approvalJobSelections,
        )
    }

    RootHiddenResultAndRoomsHost(
        resultInbox = resultInbox,
        groups = groups,
        access = sessionAccess,
        minimal = minimal,
        homeNav = homeNav,
        coordinator = resultCoordinator,
        pendingGroups = pendingGroups,
    )

    return RootResultAndInboxHost(
        access = resultAccess,
        coordinator = resultCoordinator,
        inboxItems = inboxItems,
        pendingGroupBanner = pendingGroupBanner,
    )
}
