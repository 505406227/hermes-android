package app.hermes.android

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.util.Consumer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal enum class NoticeReviewOutcome {
    Opened,
    Retry,
    Denied,
    Revoked,
    Stale,
    Superseded,
}

/**
 * Owns the 10 inbox/result selection and notice states for a single Root owner tuple.
 * Mutations reject stale or retired owners; clears always succeed so revoked state cannot linger.
 */
@Stable
internal class RootResultAndInboxState(
    val ownerAuthGeneration: Int,
    private val currentAuthGeneration: () -> Int,
    private val isLogged: () -> Boolean = { true },
    private val ownerIdentity: Any? = null,
    private val currentOwnerIdentity: () -> Any? = { ownerIdentity },
    private val ownerInboxIdentity: Any? = null,
    private val currentInboxIdentity: () -> Any? = { ownerInboxIdentity },
    initialMinimal: Boolean = false,
) {
    var requestedLocation by mutableStateOf<TimelineLocation?>(null)
        private set

    var requestedRooms by mutableStateOf<Set<String>?>(null)
        private set

    var showResults by mutableStateOf(false)
        private set

    var openResult by mutableStateOf<ResultReadingTarget?>(null)
        private set

    var cachedNotice by mutableStateOf<String?>(null)
        private set

    var requestedResult by mutableStateOf<ResultNoticeTap?>(null)
        private set

    var requestedPrompt by mutableStateOf<InboxTarget.Prompt?>(null)
        private set

    var requestedGroupAction by mutableStateOf<InboxTarget.Group?>(null)
        private set

    var requestedGroupEvent by mutableStateOf<GroupEventLocation?>(null)
        private set

    var retryNotice by mutableStateOf(false)
        private set

    private var requestedRoomsMinimal: Boolean = initialMinimal
    private var retryNoticeOwner: ResultNoticeTap? = null
    private var retired: Boolean = false

    val noticeOpenings: NoticeOpenings =
        NoticeOpenings {
            dismissNoticeState()
        }

    val hasResultOverlay: Boolean
        get() = showResults || openResult != null

    val hasResultOverlayOrTap: Boolean
        get() = showResults || openResult != null || requestedResult != null

    val hasResultOrPromptOpening: Boolean
        get() = requestedResult != null || requestedPrompt != null || openResult != null

    val hasColdStartPendingTarget: Boolean
        get() =
            requestedResult != null ||
                requestedPrompt != null ||
                requestedGroupAction != null ||
                requestedLocation != null ||
                openResult != null

    fun retire() {
        retired = true
    }

    fun isOwnerCurrent(): Boolean =
        !retired &&
            isLogged() &&
            currentAuthGeneration() == ownerAuthGeneration &&
            currentOwnerIdentity() === ownerIdentity &&
            currentInboxIdentity() === ownerInboxIdentity

    fun activeResult(): ResultNoticeTap? = requestedResult?.takeIf { it.current && noticeOpenings.permitted() }

    fun effectiveRequestedRooms(minimal: Boolean): Set<String>? = requestedRooms.takeIf { requestedRoomsMinimal == minimal }

    fun effectiveRetryNotice(active: ResultNoticeTap?): Boolean = retryNotice && active != null && retryNoticeOwner === active

    fun syncMode(minimal: Boolean) {
        if (requestedRoomsMinimal != minimal) {
            requestedRoomsMinimal = minimal
            requestedRooms = null
        }
    }

    fun syncActiveResult(active: ResultNoticeTap?) {
        if (retryNoticeOwner !== active) {
            retryNoticeOwner = active
            retryNotice = false
        }
    }

    fun requestLocation(location: TimelineLocation?): Boolean {
        if (location != null && !isOwnerCurrent()) return false
        requestedLocation = location
        return true
    }

    fun clearLocation(expected: TimelineLocation? = null) {
        if (expected == null || requestedLocation === expected) {
            requestedLocation = null
        }
    }

    fun requestRooms(
        keys: Set<String>?,
        minimal: Boolean,
    ): Boolean {
        if (keys != null && !isOwnerCurrent()) return false
        requestedRoomsMinimal = minimal
        requestedRooms = keys
        return true
    }

    fun clearRooms() {
        requestedRooms = null
    }

    fun openResultsHistory(): Boolean {
        if (!isOwnerCurrent()) return false
        showResults = true
        return true
    }

    fun closeResultsHistory() {
        showResults = false
    }

    fun openResultTarget(target: ResultReadingTarget): Boolean {
        if (!isOwnerCurrent()) return false
        openResult = target
        return true
    }

    fun clearOpenResult(expected: ResultReadingTarget? = null) {
        if (expected == null || openResult === expected) {
            openResult = null
        }
    }

    fun clearOpenResultIfHidden(
        displayed: ResultReadingTarget,
        shownEntry: TaskResult?,
    ) {
        if (openResult === displayed && shownEntry == null) {
            openResult = null
        }
    }

    fun beginNoticeIntent(
        tap: ResultNoticeTap,
        isGroup: Boolean,
        captureGroupRoom: () -> DeliveryPermission,
    ): Boolean {
        if (!isOwnerCurrent()) return false
        if (isGroup) {
            noticeOpenings.begin(captureGroupRoom())
        } else {
            noticeOpenings.begin()
        }
        retryNoticeOwner = null
        retryNotice = false
        requestedResult = tap
        return true
    }

    fun clearRequestedResult(expected: ResultNoticeTap? = null) {
        if (expected == null || requestedResult === expected) {
            requestedResult = null
            retryNotice = false
            retryNoticeOwner = null
        }
    }

    fun markRetryNotice(expected: ResultNoticeTap): Boolean {
        if (!isOwnerCurrent() || requestedResult !== expected || !expected.current) return false
        retryNoticeOwner = expected
        retryNotice = true
        return true
    }

    fun clearRetryNotice(expected: ResultNoticeTap? = null) {
        if (expected == null || requestedResult === expected) {
            retryNotice = false
            if (expected == null) retryNoticeOwner = null
        }
    }

    fun applyNoticeReview(
        tap: ResultNoticeTap,
        review: ReviewedNotice,
        isStillValid: () -> Boolean,
        isResultCurrent: () -> Boolean,
        buildTarget: (TaskResult) -> ResultReadingTarget,
    ): NoticeReviewOutcome {
        if (requestedResult !== tap) return NoticeReviewOutcome.Stale
        if (!isOwnerCurrent() || !noticeOpenings.permitted()) {
            clearRequestedResult(tap)
            return NoticeReviewOutcome.Revoked
        }
        if (review.access == ResultNoticeAccess.Retry && isStillValid()) {
            markRetryNotice(tap)
            return NoticeReviewOutcome.Retry
        }
        clearRequestedResult(tap)
        if (review.result == null || !isStillValid()) {
            return NoticeReviewOutcome.Denied
        }
        cachedNotice = tap.key.takeIf { review.access == ResultNoticeAccess.Cached }
        if (isResultCurrent()) {
            openResult = buildTarget(review.result)
            return NoticeReviewOutcome.Opened
        }
        return NoticeReviewOutcome.Superseded
    }

    fun requestPrompt(target: InboxTarget.Prompt?): Boolean {
        if (target != null && !isOwnerCurrent()) return false
        requestedPrompt = target
        return true
    }

    fun clearPrompt(expected: InboxTarget.Prompt? = null) {
        if (expected == null || requestedPrompt === expected) {
            requestedPrompt = null
        }
    }

    fun requestGroupAction(target: InboxTarget.Group?): Boolean {
        if (target != null && !isOwnerCurrent()) return false
        requestedGroupAction = target
        return true
    }

    fun clearGroupAction(expected: InboxTarget.Group? = null) {
        if (expected == null || requestedGroupAction === expected) {
            requestedGroupAction = null
        }
    }

    fun requestGroupEvent(location: GroupEventLocation?): Boolean {
        if (location != null && !isOwnerCurrent()) return false
        requestedGroupEvent = location
        return true
    }

    fun clearGroupEvent(expected: GroupEventLocation? = null) {
        if (expected == null || requestedGroupEvent === expected) {
            requestedGroupEvent = null
        }
    }

    fun clearStalePromptIfMissing(
        target: InboxTarget.Prompt,
        inboxItems: List<InboxItem>,
        matchesDirectory: (DirectorySession) -> Boolean,
    ): Boolean {
        if (requestedPrompt !== target || target.section != null) return false
        val stillPresent =
            inboxItems.any { item ->
                when (val origin = item.target) {
                    is InboxTarget.Prompt -> origin.sessionKey == target.sessionKey
                    is InboxTarget.Directory -> matchesDirectory(origin.entry)
                    is InboxTarget.Group -> false
                }
            }
        if (stillPresent) return false
        requestedPrompt = null
        return true
    }

    fun clearForSessionOrRoomChange(
        sessionKey: String,
        roomKey: String?,
    ) {
        if (requestedPrompt?.sessionKey != sessionKey) requestedPrompt = null
        if (requestedGroupAction?.room?.key != roomKey) requestedGroupAction = null
        if (requestedGroupEvent?.roomKey != roomKey) requestedGroupEvent = null
    }

    fun dismissNoticeState() {
        requestedResult?.revoke()
        requestedResult = null
        retryNotice = false
        retryNoticeOwner = null
        requestedPrompt = null
        cachedNotice = null
        openResult = null
        showResults = false
    }

    fun clearAll() {
        dismissNoticeState()
        requestedLocation = null
        requestedRooms = null
        requestedGroupAction = null
        requestedGroupEvent = null
    }
}

/**
 * Validates ownership, epoch, visibility, and group room resolution strictly before calling
 * [onAccepted], rotating [RootResultAndInboxState.noticeOpenings], or opening the target.
 */
internal fun openResultDetailsIfCurrent(
    inboxState: RootResultAndInboxState,
    result: TaskResult,
    resultEntries: List<TaskResult>,
    resultEpoch: Long,
    isLogged: Boolean,
    authGeneration: Int,
    navigationGeneration: Int,
    isResultCurrent: (TaskResult, Long) -> Boolean,
    canPresentResult: (ResultSource) -> Boolean,
    resolveGroupRoom: (ResultSource) -> HostedGroupRoom?,
    captureGroupRoom: (ResultSource) -> DeliveryPermission,
    onAccepted: () -> Unit = {},
    onRefreshGroup: (HostedGroupRoom, DeliveryPermission, Int) -> Unit = { _, _, _ -> },
): Boolean {
    if (!inboxState.isOwnerCurrent() || !isLogged || authGeneration != navigationGeneration) {
        return false
    }
    if (!isResultCurrent(result, resultEpoch)) return false
    val current =
        resultEntries.firstOrNull { it == result && canPresentResult(it.source) } ?: return false
    val isGroup = current.source.kind == ResultKind.Group
    val room =
        if (isGroup) {
            resolveGroupRoom(current.source) ?: return false
        } else {
            null
        }
    if (!isResultCurrent(current, resultEpoch)) return false
    onAccepted()
    val granted =
        if (isGroup) {
            inboxState.noticeOpenings.begin(captureGroupRoom(current.source))
        } else {
            inboxState.noticeOpenings.begin()
        }
    inboxState.openResultTarget(ResultReadingTarget(current, resultEpoch))
    if (room != null) {
        onRefreshGroup(room, granted, authGeneration)
    }
    return true
}

@Composable
internal fun rememberRootResultAndInboxState(
    state: ChatState,
    resultInbox: ResultInboxStore,
    groups: HostedGroups,
    minimal: Boolean,
): RootResultAndInboxState {
    val authGeneration = state.authGeneration
    val latestState by rememberUpdatedState(state)
    val latestInbox by rememberUpdatedState(resultInbox)
    val inboxState =
        remember(state, authGeneration, resultInbox, groups) {
            RootResultAndInboxState(
                ownerAuthGeneration = authGeneration,
                currentAuthGeneration = { latestState.authGeneration },
                isLogged = { latestState.logged },
                ownerIdentity = state,
                currentOwnerIdentity = { latestState },
                ownerInboxIdentity = resultInbox,
                currentInboxIdentity = { latestInbox },
                initialMinimal = minimal,
            )
        }
    DisposableEffect(inboxState) {
        onDispose { inboxState.retire() }
    }
    LaunchedEffect(inboxState, minimal) {
        inboxState.syncMode(minimal)
    }
    return inboxState
}

@Composable
internal fun rememberBoundRootInboxState(
    activity: MainActivity,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    directory: DirectoryReadHandle,
    collaboration: CollaborationStoresHandle,
): RootResultAndInboxState {
    val inboxState =
        rememberRootResultAndInboxState(
            identity.state,
            directory.resultInbox,
            collaboration.groups,
            identity.minimal,
        )
    val authGeneration = identity.state.authGeneration
    val noticeOpenings = inboxState.noticeOpenings
    DisposableEffect(activity, identity.accountKey, directory.resultInbox, authGeneration, noticeOpenings) {
        val open =
            Consumer<Intent> { intent ->
                if (!identity.state.logged || !inboxState.isOwnerCurrent()) return@Consumer
                val tap = directory.resultInbox.takeNotification(intent) ?: return@Consumer
                val source =
                    directory.resultInbox.state.value.entries
                        .singleOrNull { it.key == tap.key }
                        ?.source ?: return@Consumer
                inboxState.beginNoticeIntent(
                    tap = tap,
                    isGroup = source.kind == ResultKind.Group,
                    captureGroupRoom = { collaboration.groups.captureNoticeRoom(source) },
                )
            }
        activity.intent?.let(open::accept)
        activity.addOnNewIntentListener(open)
        onDispose { activity.removeOnNewIntentListener(open) }
    }
    BindLifecycleInboxClearer(workspace.lifecycle, inboxState)
    return inboxState
}

@Stable
internal class RootConversationReads(
    val unreadAccess: UnreadAccess,
    val reads: ConversationReads,
)

@Composable
internal fun rememberRootConversationReads(
    api: Api,
    state: ChatState,
    profiles: BotProfileStore,
    groups: HostedGroups,
    sprint: SprintWorkspaceController,
    markers: MessageReadState,
    directoryRouter: DirectorySessionRouter,
    resultInbox: ResultInboxStore,
    onMarked: () -> Unit = {},
): RootConversationReads {
    val latestOnMarked by rememberUpdatedState(onMarked)
    val unreadAccess =
        remember(profiles, groups, sprint, markers) {
            UnreadAccess(profiles, groups, sprint, markers)
        }
    val unreadIdentity = api.identity
    val unreadAuthentication = api.nativeGateway.authenticationGeneration
    val reads =
        remember(
            resultInbox,
            markers,
            state.authGeneration,
            unreadAccess,
            unreadIdentity,
            unreadAuthentication,
            directoryRouter,
        ) {
            val generation = state.authGeneration
            ConversationReads(
                resultInbox,
                markers,
                onMarked = { latestOnMarked() },
                authorize = unreadAccess::capture,
                identities = { directoryRouter.identityIndex() },
            ) {
                state.logged &&
                    state.authGeneration == generation &&
                    api.identity == unreadIdentity &&
                    api.nativeGateway.authenticationGeneration == unreadAuthentication
            }
        }
    return remember(unreadAccess, reads) {
        RootConversationReads(
            unreadAccess = unreadAccess,
            reads = reads,
        )
    }
}

@Stable
internal class RootResultAndInboxAccess(
    val resultCache: WorkspaceReadCache?,
    val resultProfiles: Collection<String>?,
    val visibleResults: List<TaskResult>,
    val resultEntries: List<TaskResult>,
    val resultEpoch: Long,
    val resultAuth: Int,
    val taskSnapshot: CommandCenterSnapshot,
    val unreadAccess: UnreadAccess,
    val reads: ConversationReads,
    private val canPresent: (ResultSource) -> Boolean,
    private val buildPrivateChatReview: () -> ChatReview?,
    private val buildRoomResultReview: () -> RoomResultReview?,
    private val localSnapshotAction: ((SessionState) -> UnreadSnapshot)? = null,
) {
    fun canPresentResult(source: ResultSource): Boolean = canPresent(source)

    fun privateChatReview(): ChatReview? = buildPrivateChatReview()

    fun roomResultReview(): RoomResultReview? = buildRoomResultReview()

    fun localSnapshot(target: SessionState): UnreadSnapshot = localSnapshotAction?.invoke(target) ?: UnreadSnapshot()
}

internal fun captureRelaySnapshot(
    bot: String,
    id: String,
    state: ChatState,
    directoryRouter: DirectorySessionRouter,
    resultAccess: RootResultAndInboxAccess,
    canListSessions: (String?) -> Boolean,
): UnreadSnapshot {
    val key = profileSessionKey(bot, id)
    val index = directoryRouter.identityIndex()
    val target = index.findLocalSession(bot, id, localArchive = false, state.sessions.values)
    val directory =
        state.directory.sessions().singleOrNull {
            key in index.normalizedForRouting(it).routingKeys(index.forkChildKeys)
        }
    return if (canListSessions(bot)) {
        resultAccess.reads.snapshot(target, directory, resultAccess::canPresentResult)
    } else {
        UnreadSnapshot()
    }
}

internal fun unreadResultsForSession(
    sessionKeys: Set<String>,
    entries: List<TaskResult>,
): List<TaskResult> =
    if (sessionKeys.isEmpty()) {
        emptyList()
    } else {
        entries.filter {
            it.unread && sessionKeys.any(it.source::belongsToSession)
        }
    }

@Stable
internal class RootResultAndInboxCoordinator(
    val agentActions: AgentQuickPanelNavigationActions,
    val drawerCounts: DrawerCounts,
    val resultLock: AndroidPhoneLock,
    val activeResult: ResultNoticeTap?,
    val requestedItem: TaskResult?,
    val requestedSource: ResultSource?,
    val hiddenResult: ResultSource?,
    val canOpenResult: Boolean,
    val displayed: ResultReadingTarget?,
    val shownEntry: TaskResult?,
    private val reviewTaskAction: (CommandCenterItem, Boolean) -> Unit,
    private val privateDraftRecipientLookup: (String) -> PrivateDraftRecipient?,
    private val reviewPromptAction: (InboxTarget.Prompt, SessionState) -> Unit,
    private val shelfVisibleCheck: (ShelvedSession) -> Boolean,
    private val openDiscussionAction: (TaskResult, Int, TaskResult, Long, ResultReadingTarget?) -> Boolean,
    private val showResultDetailsAction: (TaskResult, () -> Unit) -> Boolean,
) {
    fun reviewTask(
        item: CommandCenterItem,
        showArtifacts: Boolean = false,
    ) = reviewTaskAction(item, showArtifacts)

    fun privateDraftRecipient(profile: String): PrivateDraftRecipient? = privateDraftRecipientLookup(profile)

    fun reviewPrompt(
        wanted: InboxTarget.Prompt,
        thread: SessionState,
    ) = reviewPromptAction(wanted, thread)

    fun shelfVisible(row: ShelvedSession): Boolean = shelfVisibleCheck(row)

    fun openResultDiscussion(
        item: TaskResult,
        generation: Int,
        stored: TaskResult,
        epoch: Long,
        reader: ResultReadingTarget?,
    ): Boolean = openDiscussionAction(item, generation, stored, epoch, reader)

    fun showResultDetails(
        result: TaskResult,
        onAccepted: () -> Unit = {},
    ): Boolean = showResultDetailsAction(result, onAccepted)
}

@Stable
internal class RootResultAndInboxHost(
    val access: RootResultAndInboxAccess,
    val coordinator: RootResultAndInboxCoordinator,
    val inboxItems: List<InboxItem>,
    val pendingGroupBanner: @Composable () -> Unit,
)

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

    val localizedResources = (LocalLocalizedContext.current ?: LocalContext.current.forHermesLocale(LocalHermesLocale.current)).resources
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
                    state.directory.sessions().singleOrNull { idx.findLocalSession(it, state.sessions.values) === target }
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

    if (activeResult != null &&
        state.logged &&
        canOpenResult &&
        !minimal &&
        requestedSource?.kind == ResultKind.Group
    ) {
        GroupNoticeProgress(
            retryNotice,
            onRetry = { inboxState.clearRetryNotice(activeResult) },
            onDismiss = { inboxState.clearRequestedResult(activeResult) },
        )
    }

    LaunchedEffect(displayed, shownEntry) {
        if (displayed != null) {
            inboxState.clearOpenResultIfHidden(displayed, shownEntry)
        }
    }

    if (displayed != null && shownEntry != null) {
        val entry = shownEntry
        val item = requireNotNull(displayed.display(entry))
        val source = item.source
        val storageSession =
            state.sessions.values.singleOrNull {
                item.storageIssue != null &&
                    source.kind == ResultKind.Native &&
                    source.profile == it.botProfile &&
                    source.owner == it.sessionId &&
                    !it.previewUnavailable &&
                    !sessionAccess.isSessionDenied(it)
            }
        val checkAuth = state.authGeneration
        ResultDialog(
            item,
            resultAccess.resultProfiles,
            cachedOnly = inboxState.cachedNotice == item.key,
            onRead = {
                if (entry.unread) {
                    resultInbox.readVisibleBatch(
                        displayed.epoch,
                        listOf(entry),
                        allowed = {
                            inboxState.isOwnerCurrent() &&
                                state.logged &&
                                state.authGeneration == checkAuth &&
                                inboxState.openResult === displayed &&
                                inboxState.noticeOpenings.permitted() &&
                                resultLock.unlocked() &&
                                resultAccess.canPresentResult(entry.source)
                        },
                        markNotes = {},
                    )
                }
            },
            onSource =
                if (inboxState.cachedNotice != item.key &&
                    (source.kind == ResultKind.Native || source.kind == ResultKind.Group) &&
                    source.profile != null &&
                    sessionAccess.canDisplayProfile(source.profile)
                ) {
                    {
                        if (resultCoordinator.openResultDiscussion(item, checkAuth, entry, displayed.epoch, displayed)) {
                            inboxState.clearOpenResult(displayed)
                        } else {
                            state.hint = "无法核实原讨论，请回到消息列表查看"
                        }
                    }
                } else {
                    null
                },
            onDismiss = { inboxState.clearOpenResult(displayed) },
            onCheckStorage =
                storageSession?.takeUnless { inboxState.cachedNotice == item.key }?.let { original ->
                    suspend {
                        resultInbox.checkReplyStorage(item, original, sprint, checkAuth) {
                            inboxState.isOwnerCurrent() &&
                                state.logged &&
                                state.authGeneration == checkAuth &&
                                inboxState.openResult === displayed &&
                                resultInbox.currentResult(entry, displayed.epoch) &&
                                state.sessions[original.key] === original &&
                                sessionAccess.canDisplayProfile(source.profile)
                        }
                    }
                },
        )
    }

    LaunchedEffect(inboxState.requestedPrompt, inboxItems) {
        val target = inboxState.requestedPrompt ?: return@LaunchedEffect
        val cleared =
            inboxState.clearStalePromptIfMissing(target, inboxItems) { entry ->
                directoryRouter
                    .identityIndex()
                    .findLocalSession(entry, state.sessions.values)
                    ?.key == target.sessionKey
            }
        if (cleared && session.key == target.sessionKey) {
            state.hint = "这项请求已处理或更新"
        }
    }

    LaunchedEffect(session.key, currentRoom?.key) {
        inboxState.clearForSessionOrRoomChange(session.key, currentRoom?.key)
    }

    if (inboxState.showResults && state.logged) {
        ResultHistoryDialog(
            onDismiss = { inboxState.closeResultsHistory() },
            results = resultAccess.resultEntries,
            onResult = { result -> resultCoordinator.showResultDetails(result) },
        )
    }

    parity.review?.let { selection ->
        val source = selection.item.source
        val owner = source.owner
        val targetProfile = source.profile

        fun currentReview() =
            parity.review === selection &&
                taskAccess.active &&
                navigation.overlay == selection.origin.overlay &&
                navigation.workspace == selection.origin.workspace &&
                state.current.key == selection.origin.sessionKey
        TemporaryTaskSheet(
            selection = selection,
            access = taskAccess,
            scope = identity.scope,
            markers = directory.markers,
            artifacts = accountLibrary.visible,
            onOpenArtifact = { artifact ->
                if (currentReview() &&
                    navigation.isCurrentOrigin(selection.origin, state.current) &&
                    accountLibrary.canRead(artifact)
                ) {
                    parity.review = null
                    parity.activeRoute = null
                    navigation.showDetail(HermesWorkspace.Library(artifact.profile, artifact.id))
                }
            },
            allowSessionApproval =
                sessionAccess.canChat(targetProfile) &&
                    isPrivateAuthorityContract(workspace.chatContracts[targetProfile]),
            progressiveLongerApproval = minimal,
            current = ::currentReview,
            onStop = { item ->
                if (currentReview()) {
                    parity.review = null
                    parity.chooseStop(state.current, source.location, item)
                }
            },
            onEnter = enter@{ item ->
                if (!currentReview() ||
                    !navigation.isCurrentOrigin(selection.origin, state.current) ||
                    owner == null ||
                    !taskAccess.retains(owner, source.sessionId?.takeIf(String::isNotBlank)) ||
                    !scheduleNavigation.canLeaveWorkspace() ||
                    !scheduleNavigation.canLeavePane()
                ) {
                    parity.review = null
                    state.hint = "原页面已变化。请重新选择任务。"
                    return@enter
                }
                val exact = taskAccess.resolve(source.location, true)
                val sid = source.sessionId
                val entered =
                    when {
                        exact != null ->
                            sessionNavigation.openLocalEntry(ConversationReads.Entry(exact, resultAccess.localSnapshot(exact)))
                        source.location != null || sid.isNullOrBlank() -> false
                        else ->
                            sessionNavigation.openSession(
                                id = sid,
                                rowId = null,
                                profile = targetProfile,
                                sourceHint = if (source.schedule != null) "cron" else null,
                            ) { target, entry ->
                                taskAccess.retains(owner, sid) &&
                                    target.botProfile == targetProfile &&
                                    !sessionAccess.isSessionDenied(target) &&
                                    !target.previewUnavailable &&
                                    entry?.allKnownKeys()?.none {
                                        taskAccess.sessionHidden(targetProfile, it)
                                    } != false
                            }
                    }
                parity.review = null
                if (!entered) {
                    state.hint = "无法核实原对话。请刷新后查看。"
                    return@enter
                }
                parity.activeRoute = null
                if (exact != null && item.source.pendingCard(exact) != null) {
                    inboxState.requestPrompt(
                        InboxTarget.Prompt(
                            exact.key,
                            exact.live?.startedAt,
                            source.prompt?.promptSection(),
                        ),
                    )
                }
            },
            onDismiss = { if (parity.review === selection) parity.review = null },
            approvalJobSelections = approvalJobSelections,
            approvalAccountKey = identity.accountKey,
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

@Composable
private fun RootHiddenResultAndRoomsHost(
    resultInbox: ResultInboxStore,
    groups: HostedGroups,
    access: RootSessionAccessPolicy,
    minimal: Boolean,
    homeNav: RootHomeNavigationOwner,
    coordinator: RootResultAndInboxCoordinator,
    pendingGroups: List<InboxTarget.Group>,
) {
    val inboxState = homeNav.inboxState
    val navigation = homeNav.navigation
    val canDisplayProfile = access::canDisplayProfile
    val hiddenResult = coordinator.hiddenResult
    val activeResult = coordinator.activeResult
    if (hiddenResult != null) {
        StandardModeRequest(
            stringResource(
                if (hiddenResult.kind == ResultKind.Group) {
                    R.string.parity_mode_review_group
                } else {
                    R.string.parity_mode_review_task
                },
            ),
            onCancel = { inboxState.clearRequestedResult(activeResult) },
            onContinue = {
                if (inboxState.isOwnerCurrent() &&
                    inboxState.requestedResult === activeResult &&
                    activeResult != null &&
                    inboxState.noticeOpenings.permitted() &&
                    resultInbox.validNotification(activeResult)
                ) {
                    homeNav.changeMode(UsageMode.Standard, false)
                }
            },
        )
    } else if (minimal) {
        inboxState.effectiveRequestedRooms(minimal)?.let { keys ->
            val pending = pendingGroups.filter { it.room.key in keys }
            val only = pending.singleOrNull()
            if (pending.isEmpty()) {
                LaunchedEffect(keys) { inboxState.clearRooms() }
            } else {
                StandardModeRequest(
                    only?.let {
                        stringResource(
                            R.string.parity_mode_review_room,
                            LocalHermesLocale.current.isolateTitle(it.room.name),
                        )
                    } ?: stringResource(R.string.parity_mode_review_rooms),
                    onCancel = { inboxState.clearRooms() },
                    onContinue = {
                        inboxState.clearRooms()
                        if (only != null &&
                            groups.canReadRoom(only.room) &&
                            canDisplayProfile(only.room.profile)
                        ) {
                            homeNav.changeMode(UsageMode.Standard, true)
                            homeNav.sessionNavigation.openGroup(only.room)
                            inboxState.requestGroupAction(only)
                        } else if (pending.size > 1) {
                            homeNav.changeMode(UsageMode.Standard, false)
                            navigation.page = HomePage.Messages
                            navigation.groups = true
                        }
                    },
                )
            }
        }
    }
}
