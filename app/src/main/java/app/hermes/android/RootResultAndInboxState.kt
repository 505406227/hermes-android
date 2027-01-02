package app.hermes.android

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.core.util.Consumer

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

    fun effectiveRequestedRooms(minimal: Boolean): Set<String>? =
        requestedRooms.takeIf { requestedRoomsMinimal == minimal }

    fun effectiveRetryNotice(active: ResultNoticeTap?): Boolean =
        retryNotice && active != null && retryNoticeOwner === active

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
