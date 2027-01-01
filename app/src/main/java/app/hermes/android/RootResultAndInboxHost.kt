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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.res.stringResource
import androidx.core.util.Consumer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
 * Mutations reject stale owners; clears always succeed so revoked state cannot linger.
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

    fun isOwnerCurrent(): Boolean =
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

@Composable
internal fun rememberRootResultAndInboxState(
    state: ChatState,
    resultInbox: ResultInboxStore,
    groups: HostedGroups,
    minimal: Boolean,
): RootResultAndInboxState {
    val authGeneration = state.authGeneration
    val inboxState =
        remember(state, authGeneration, resultInbox, groups) {
            RootResultAndInboxState(
                ownerAuthGeneration = authGeneration,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                ownerIdentity = state,
                currentOwnerIdentity = { state },
                ownerInboxIdentity = resultInbox,
                currentInboxIdentity = { resultInbox },
                initialMinimal = minimal,
            )
        }
    LaunchedEffect(inboxState, minimal) {
        inboxState.syncMode(minimal)
    }
    return inboxState
}

@Composable
internal fun BindResultNotificationIntents(
    activity: MainActivity,
    accountKey: String,
    state: ChatState,
    resultInbox: ResultInboxStore,
    groups: HostedGroups,
    inboxState: RootResultAndInboxState,
) {
    val authGeneration = state.authGeneration
    val noticeOpenings = inboxState.noticeOpenings
    DisposableEffect(activity, accountKey, resultInbox, authGeneration, noticeOpenings) {
        val open =
            Consumer<Intent> { intent ->
                if (!state.logged || !inboxState.isOwnerCurrent()) return@Consumer
                val tap = resultInbox.takeNotification(intent) ?: return@Consumer
                val inbox = resultInbox.state.value
                val source = inbox.entries.singleOrNull { it.key == tap.key }?.source ?: return@Consumer
                inboxState.beginNoticeIntent(
                    tap = tap,
                    isGroup = source.kind == ResultKind.Group,
                    captureGroupRoom = { groups.captureNoticeRoom(source) },
                )
            }
        activity.intent?.let(open::accept)
        activity.addOnNewIntentListener(open)
        onDispose { activity.removeOnNewIntentListener(open) }
    }
}

internal class ResultInboxAccessEnv(
    val api: Api,
    val state: ChatState,
    val resultInbox: ResultInboxStore,
    val workspaces: WorkspaceReadStores,
    val groups: HostedGroups,
    val profiles: BotProfileStore,
    val sprint: SprintWorkspaceController,
    val markers: MessageReadState,
)

internal class ResultInboxReviewEnv(
    val taskAccess: TaskAccess,
    val wave2: Wave2WorkspaceController,
    val accountLibrary: AccountLibrary,
    val directoryRouter: DirectorySessionRouter,
    val timelineReading: TimelineReading,
    val historyLoader: SessionHistoryLoader,
    val parity: ParityRootState,
    val navigation: MobileNavigation,
)

internal class ResultInboxAccessInputs(
    val session: SessionState,
    val currentRoom: HostedGroupRoom?,
    val currentRoomSlot: String?,
    val transcriptAvailable: Boolean,
    val scheduleProfile: String?,
    val workspace: HermesWorkspace?,
    val routes: List<String>,
    val botDirectory: NativeProfileDirectory?,
    val onScheduleCacheChanged: () -> Unit,
)

internal class ResultInboxAccessCallbacks(
    val roomSlot: (SessionState) -> String?,
    val inputHistoryGrant: (SessionState) -> Long?,
    val canDisplayProfile: (String?) -> Boolean,
    val isSessionDenied: (SessionState) -> Boolean,
)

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
    val callbacks: ResultInboxAccessCallbacks,
    private val canPresent: (ResultSource) -> Boolean,
    private val buildPrivateChatReview: () -> ChatReview?,
    private val buildRoomResultReview: () -> RoomResultReview?,
) {
    fun canPresentResult(source: ResultSource): Boolean = canPresent(source)

    fun privateChatReview(): ChatReview? = buildPrivateChatReview()

    fun roomResultReview(): RoomResultReview? = buildRoomResultReview()
}

@Composable
internal fun rememberRootResultAndInboxAccess(
    env: ResultInboxAccessEnv,
    reviewEnv: ResultInboxReviewEnv,
    inputs: ResultInboxAccessInputs,
    callbacks: ResultInboxAccessCallbacks,
): RootResultAndInboxAccess {
    val resultCache =
        remember(env.workspaces, inputs.scheduleProfile) {
            inputs.scheduleProfile?.let(env.workspaces::forProfile)
        }
    LaunchedEffect(resultCache) {
        resultCache?.accessRevision?.collect { inputs.onScheduleCacheChanged() }
    }
    LaunchedEffect(inputs.workspace) {
        if (inputs.workspace == null) inputs.onScheduleCacheChanged()
    }
    val resultProfiles = if (env.profiles.directoryDenied) emptyList() else inputs.botDirectory?.profiles
    val canPresent: (ResultSource) -> Boolean = { source ->
        source.canListInInbox(env.sprint::isDirectoryDenied, reviewEnv.taskAccess::sessionHidden)
    }
    val visibleResults =
        if (env.state.logged) {
            visibleResultEntries(env.resultInbox, env.workspaces, env.groups, resultProfiles)
                .filter { canPresent(it.source) }
        } else {
            emptyList()
        }
    val resultEntries = visibleResults.filterNot { it.source.kind == ResultKind.Schedule }
    val resultEpoch = env.resultInbox.generation
    val resultAuth = env.state.authGeneration

    fun privateChatReview(): ChatReview? {
        val session = inputs.session
        if (inputs.currentRoom != null || session.hostedRoomKey != null) return null
        if (!inputs.transcriptAvailable || session.previewUnavailable) return null
        val grant = callbacks.inputHistoryGrant(session)
        val discoveries = DiscoveryReview(reviewEnv.taskAccess, session, reviewEnv.wave2.libraryIndex)
        return ChatReview(
            session,
            current = {
                env.state.logged &&
                    env.state.authGeneration == resultAuth &&
                    env.state.current === session &&
                    callbacks.roomSlot(session)?.let(env.groups::roomForDraft) == null &&
                    callbacks.canDisplayProfile(session.botProfile) &&
                    !callbacks.isSessionDenied(session) &&
                    !reviewEnv.historyLoader.crossesForkBoundary(session)
            },
            timeline = reviewEnv.timelineReading::current,
            input = { grant != null && callbacks.inputHistoryGrant(session) == grant },
            results = { discoveries.current(session, reviewEnv.taskAccess, reviewEnv.wave2.libraryIndex) },
        )
    }

    fun roomResultReview(): RoomResultReview? {
        val room = inputs.currentRoom ?: return null
        val slot = inputs.currentRoomSlot
        val session = inputs.session
        if (!inputs.transcriptAvailable || session.previewUnavailable) return null
        val binding = env.groups.attachmentScope(slot)
        val retained = env.groups.captureRoomRead(room)
        val revision = session.accessRevision
        return RoomResultReview(room) {
            env.state.logged &&
                env.state.authGeneration == resultAuth &&
                env.resultInbox.generation == resultEpoch &&
                env.state.current === session &&
                session.accessRevision == revision &&
                !session.previewUnavailable &&
                !callbacks.isSessionDenied(session) &&
                callbacks.canDisplayProfile(session.botProfile) &&
                callbacks.canDisplayProfile(room.profile) &&
                callbacks.roomSlot(session) == slot &&
                env.groups.attachmentScope(slot) == binding &&
                env.groups.roomForDraft(slot)?.let {
                    it.key == room.key && it.created && it.members.isNotEmpty()
                } == true &&
                retained()
        }
    }

    val taskSnapshot by remember(
        env.state,
        reviewEnv.taskAccess,
        inputs.routes,
        env.sprint,
        resultEntries,
        reviewEnv.accountLibrary,
    ) {
        derivedStateOf(structuralEqualityPolicy()) {
            buildParityCommandCenterSnapshot(
                serverOrigin = env.api.origin.toString().trimEnd('/'),
                serverLabel = if (env.api.phone != null) "本机" else env.api.origin.host,
                allowedProfiles = inputs.routes.toSet(),
                state = env.state,
                access = reviewEnv.taskAccess,
                sprint = env.sprint,
                results = resultEntries,
                artifacts = reviewEnv.accountLibrary.visible,
            )
        }
    }
    val unreadAccess =
        remember(env.profiles, env.groups, env.sprint, env.markers) {
            UnreadAccess(env.profiles, env.groups, env.sprint, env.markers)
        }
    val unreadIdentity = env.api.identity
    val unreadAuthentication = env.api.nativeGateway.authenticationGeneration
    val reads =
        remember(
            env.resultInbox,
            env.markers,
            env.state.authGeneration,
            unreadAccess,
            unreadIdentity,
            unreadAuthentication,
            reviewEnv.parity,
            reviewEnv.directoryRouter,
        ) {
            val generation = env.state.authGeneration
            ConversationReads(
                env.resultInbox,
                env.markers,
                onMarked = { reviewEnv.parity.onboardingStore.mastered(GuidanceCue.Unread) },
                authorize = unreadAccess::capture,
                identities = { reviewEnv.directoryRouter.identityIndex() },
            ) {
                env.state.logged &&
                    env.state.authGeneration == generation &&
                    env.api.identity == unreadIdentity &&
                    env.api.nativeGateway.authenticationGeneration == unreadAuthentication
            }
        }
    return RootResultAndInboxAccess(
        resultCache = resultCache,
        resultProfiles = resultProfiles,
        visibleResults = visibleResults,
        resultEntries = resultEntries,
        resultEpoch = resultEpoch,
        resultAuth = resultAuth,
        taskSnapshot = taskSnapshot,
        unreadAccess = unreadAccess,
        reads = reads,
        callbacks = callbacks,
        canPresent = canPresent,
        buildPrivateChatReview = ::privateChatReview,
        buildRoomResultReview = ::roomResultReview,
    )
}

internal class ResultInboxUiContext(
    val activity: MainActivity,
    val scope: CoroutineScope,
    val dashboardAccount: DashboardAccount?,
    val accountKey: String,
    val minimal: Boolean,
    val scheduleNavigation: ScheduleNavigation,
    val organization: SessionOrganization,
    val personalAccess: PersonalSessionAccess,
    val approvalJobSelections: ApprovalJobSelectionStore,
    val verifiedRoutes: List<String>,
)

internal class ResultInboxUiSnapshot(
    val session: SessionState,
    val currentRoom: HostedGroupRoom?,
    val inboxItems: List<InboxItem>,
    val branchCount: Int,
    val scheduleCacheRevision: Int,
    val chatContracts: Map<String, NativeChatContract>,
    val networkOnline: Boolean,
    val networkRestricted: Boolean,
)

internal class ResultInboxActions(
    val canChat: (String?) -> Boolean,
    val canListSessions: (String?) -> Boolean,
    val canEditTarget: (SessionState) -> Boolean,
    val currentForkParentMap: () -> Map<String, Set<String>>,
    val localSnapshot: (SessionState) -> UnreadSnapshot,
    val openBotDraft: (String, Int) -> Unit,
    val openWorkspaceSession: (
        id: String,
        rowId: Long?,
        profile: String?,
        sourceHint: String?,
        beforeOpen: (SessionState, DirectorySession?) -> Boolean,
    ) -> Boolean,
    val openLocalEntry: (ConversationReads.Entry) -> Boolean,
    val selectGroup: (SessionState) -> Unit,
    val draftForGroup: (HostedGroupRoom) -> SessionState,
    val revealDestinationChat: () -> Unit,
    val handle401: (Int) -> Unit,
    val evictUnavailablePhysicalSession: (String) -> Unit,
)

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
    private val showResultDetailsAction: (TaskResult) -> Unit,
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

    fun showResultDetails(result: TaskResult) = showResultDetailsAction(result)
}

@Composable
internal fun rememberRootResultAndInboxCoordinator(
    inboxState: RootResultAndInboxState,
    accessEnv: ResultInboxAccessEnv,
    reviewEnv: ResultInboxReviewEnv,
    access: RootResultAndInboxAccess,
    uiContext: ResultInboxUiContext,
    uiSnapshot: ResultInboxUiSnapshot,
    actions: ResultInboxActions,
): RootResultAndInboxCoordinator {
    val state = accessEnv.state
    val profiles = accessEnv.profiles
    val groups = accessEnv.groups
    val resultInbox = accessEnv.resultInbox
    val sprint = accessEnv.sprint
    val taskAccess = reviewEnv.taskAccess
    val parity = reviewEnv.parity
    val navigation = reviewEnv.navigation
    val scheduleNavigation = uiContext.scheduleNavigation
    val callbacks = access.callbacks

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
        if (editor != null && (!actions.canEditTarget(editor) || editor.previewUnavailable || editor.stale)) {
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
                    access.taskSnapshot.items,
                    offline = !uiSnapshot.networkOnline || uiSnapshot.networkRestricted,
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
                    !actions.canChat(actor.profile) -> "请先连接实例并刷新 Bot 列表。"
                    !scheduleNavigation.canLeaveWorkspace() || !scheduleNavigation.canLeavePane() ->
                        "请先完成当前编辑。"
                    privateDraftRecipient(actor.profile)?.owner != actor ->
                        "请先处理该 Bot 的群聊草稿或检查权限。"
                    else -> {
                        actions.openBotDraft(actor.profile, actor.login)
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
                        access.taskSnapshot.items.singleOrNull {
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
            access.taskSnapshot.items.singleOrNull { item ->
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

    val shelfParents = actions.currentForkParentMap()

    fun shelfVisible(row: ShelvedSession): Boolean =
        uiContext.personalAccess.shelfVisible(row, taskAccess::sessionHidden, shelfParents)

    val archivedCount =
        uiContext.organization.entries.count { row ->
            row.shelf == SessionShelf.Archived &&
                shelfVisible(row) &&
                actions.canListSessions(row.entry?.sessionId?.sessionProfile())
        }
    val cachedScheduleJobs =
        remember(access.resultCache, uiSnapshot.scheduleCacheRevision, state.logged) {
            if (state.logged) access.resultCache?.cachedJobs() else null
        }
    val schedulesBlocked =
        remember(access.resultCache, uiSnapshot.scheduleCacheRevision, state.logged) {
            !state.logged || access.resultCache?.cannotReadJob(null) != false
        }
    val drawerCounts =
        computeDrawerCounts(
            inboxItems = uiSnapshot.inboxItems,
            resultEntries = access.resultEntries,
            cachedJobs = cachedScheduleJobs,
            schedulesBlocked = schedulesBlocked,
            branchCount = uiSnapshot.branchCount,
            archivedCount = archivedCount,
        )
    val activeResult = inboxState.activeResult()
    val resultLock = remember(uiContext.activity) { AndroidPhoneLock(uiContext.activity) }
    val requestedItem =
        activeResult?.let { tap ->
            val receipts by resultInbox.state.collectAsState()
            tap.target(access.visibleResults, receipts.entries)
        }
    val requestedSource = requestedItem?.source
    val hiddenResult =
        requestedSource?.takeIf { source ->
            uiContext.minimal &&
                !profiles.directoryDenied &&
                !profiles.loginExpired &&
                source.confirmStandardMode(
                    verified = profiles.directoryVerified && source.profile in uiContext.verifiedRoutes,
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
            access.resultEntries.singleOrNull { entry ->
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
            !callbacks.canDisplayProfile(profile) ||
            !access.canPresentResult(source)
        ) {
            return false
        }
        var captured: ConversationReads.Entry? = null
        when (source.kind) {
            ResultKind.Native -> {
                if (!actions.canListSessions(profile)) return false
                val opened =
                    actions.openWorkspaceSession(
                        source.owner,
                        item.discussionRow,
                        profile,
                        null,
                    ) { target, directory ->
                        if (callbacks.isSessionDenied(target) ||
                            directory?.allKnownKeys()?.any { taskAccess.sessionHidden(profile, it) } == true
                        ) {
                            false
                        } else {
                            val snapshot = access.reads.snapshot(target, directory, access::canPresentResult)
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
                val snapshot = access.reads.snapshot(room, groups.history(room))
                val target = actions.draftForGroup(room)
                captured = source.discussionEntry(target, snapshot) ?: return false
                actions.selectGroup(target)
                inboxState.requestGroupEvent(GroupEventLocation(room.key, item.eventId))
                actions.revealDestinationChat()
            }
            ResultKind.Schedule, ResultKind.Legacy -> return false
        }
        val entry = captured ?: return false
        if (navigation.page != HomePage.Chat || !entry.matches(state.current)) return false
        access.reads.entering(entry)
        return true
    }

    fun showResultDetails(result: TaskResult) {
        if (!state.logged || state.authGeneration != navigation.generation) return
        val current =
            access.resultEntries.firstOrNull { it == result && access.canPresentResult(it.source) } ?: return
        if (current.source.kind == ResultKind.Group) {
            val room = groups.noticeRoom(current.source) ?: return
            val granted = inboxState.noticeOpenings.begin(groups.captureNoticeRoom(current.source))
            val generation = state.authGeneration
            uiContext.scope.launch {
                if (!granted() || !state.logged || state.authGeneration != generation) return@launch
                try {
                    groups.refreshRooms(room.profile, setOf(room.id))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure is ApiException && failure.httpCode == 401) actions.handle401(generation)
                }
            }
        } else {
            inboxState.noticeOpenings.begin()
        }
        if (resultInbox.currentResult(current, access.resultEpoch)) {
            inboxState.openResultTarget(ResultReadingTarget(current, access.resultEpoch))
        }
    }

    return RootResultAndInboxCoordinator(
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
}

@Composable
internal fun RootResultAndInboxOverlaysHost(
    inboxState: RootResultAndInboxState,
    accessEnv: ResultInboxAccessEnv,
    reviewEnv: ResultInboxReviewEnv,
    access: RootResultAndInboxAccess,
    uiContext: ResultInboxUiContext,
    uiSnapshot: ResultInboxUiSnapshot,
    actions: ResultInboxActions,
    coordinator: RootResultAndInboxCoordinator,
) {
    val state = accessEnv.state
    val profiles = accessEnv.profiles
    val resultInbox = accessEnv.resultInbox
    val taskAccess = reviewEnv.taskAccess
    val parity = reviewEnv.parity
    val navigation = reviewEnv.navigation
    val scheduleNavigation = uiContext.scheduleNavigation
    val activeResult = coordinator.activeResult
    val requestedItem = coordinator.requestedItem
    val requestedSource = coordinator.requestedSource
    val hiddenResult = coordinator.hiddenResult
    val canOpenResult = coordinator.canOpenResult
    val displayed = coordinator.displayed
    val shownEntry = coordinator.shownEntry
    val resultLock = coordinator.resultLock
    val retryNotice = inboxState.effectiveRetryNotice(activeResult)

    BindPromptNotifications(
        uiContext.activity,
        uiContext.dashboardAccount,
        state,
        accessEnv.markers,
        inboxState.noticeOpenings,
        allowed = { profiles.directoryVerified && !profiles.directoryDenied && actions.canListSessions(it) },
        denied = taskAccess::sessionHidden,
        snapshot = actions.localSnapshot,
    ) { target, captured ->
        val thread = taskAccess.session(target.sessionKey)
        if (thread != null && captured.matches(thread)) {
            coordinator.reviewPrompt(target, thread)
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
        uiContext.minimal,
        canOpenResult,
    ) { tap ->
        if (activeResult == null || !resultLock.unlocked() || !resultInbox.validNotification(tap)) {
            inboxState.clearRequestedResult(tap)
            return@ResultNoticeEffect
        }
        if (!canOpenResult || retryNotice) return@ResultNoticeEffect
        if (!state.logged || hiddenResult != null) return@ResultNoticeEffect
        if (!profiles.directoryVerified && !profiles.directoryDenied && profiles.directoryError.isBlank()) {
            return@ResultNoticeEffect
        }
        val account = uiContext.dashboardAccount
        if (account == null ||
            requestedItem == null ||
            requestedSource == null ||
            !requestedSource.visibleTo(access.resultProfiles) ||
            profiles.directoryDenied ||
            uiContext.minimal &&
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
                accessEnv.sprint,
                accessEnv.groups,
                actions.evictUnavailablePhysicalSession,
            ) {
                inboxState.requestedResult === tap &&
                    inboxState.noticeOpenings.permitted() &&
                    state.logged &&
                    state.authGeneration == generation &&
                    uiContext.activity.dashboard.account === account &&
                    resultInbox.validNotification(tap) &&
                    resultLock.unlocked()
            }
        currentCoroutineContext().ensureActive()
        val outcome =
            inboxState.applyNoticeReview(
                tap = tap,
                review = review,
                isStillValid = { resultInbox.validNotification(tap) },
                isResultCurrent = { resultInbox.currentResult(requestedItem, access.resultEpoch) },
                buildTarget = { preview -> ResultReadingTarget(requestedItem, access.resultEpoch, preview) },
            )
        if (outcome == NoticeReviewOutcome.Denied) {
            resultInbox.invalidateDeniedNotifications()
            state.hint = "无法核实这条通知，请回到消息列表查看"
        }
    }

    if (activeResult != null &&
        state.logged &&
        canOpenResult &&
        !uiContext.minimal &&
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
                    !access.callbacks.isSessionDenied(it)
            }
        val checkAuth = state.authGeneration
        ResultDialog(
            item,
            access.resultProfiles,
            cachedOnly = inboxState.cachedNotice == item.key,
            onRead = {
                if (entry.unread) {
                    resultInbox.readVisibleBatch(
                        displayed.epoch,
                        listOf(entry),
                        allowed = {
                            state.logged &&
                                state.authGeneration == checkAuth &&
                                inboxState.openResult === displayed &&
                                inboxState.noticeOpenings.permitted() &&
                                resultLock.unlocked() &&
                                access.canPresentResult(entry.source)
                        },
                        markNotes = {},
                    )
                }
            },
            onSource =
                if (inboxState.cachedNotice != item.key &&
                    (source.kind == ResultKind.Native || source.kind == ResultKind.Group) &&
                    source.profile != null &&
                    access.callbacks.canDisplayProfile(source.profile)
                ) {
                    {
                        if (coordinator.openResultDiscussion(item, checkAuth, entry, displayed.epoch, displayed)) {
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
                        resultInbox.checkReplyStorage(item, original, accessEnv.sprint, checkAuth) {
                            state.logged &&
                                state.authGeneration == checkAuth &&
                                inboxState.openResult === displayed &&
                                resultInbox.currentResult(entry, displayed.epoch) &&
                                state.sessions[original.key] === original &&
                                access.callbacks.canDisplayProfile(source.profile)
                        }
                    }
                },
        )
    }

    LaunchedEffect(inboxState.requestedPrompt, uiSnapshot.inboxItems) {
        val target = inboxState.requestedPrompt ?: return@LaunchedEffect
        val cleared =
            inboxState.clearStalePromptIfMissing(target, uiSnapshot.inboxItems) { entry ->
                reviewEnv.directoryRouter
                    .identityIndex()
                    .findLocalSession(entry, state.sessions.values)
                    ?.key == target.sessionKey
            }
        if (cleared && uiSnapshot.session.key == target.sessionKey) {
            state.hint = "这项请求已处理或更新"
        }
    }

    LaunchedEffect(uiSnapshot.session.key, uiSnapshot.currentRoom?.key) {
        inboxState.clearForSessionOrRoomChange(uiSnapshot.session.key, uiSnapshot.currentRoom?.key)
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
            scope = uiContext.scope,
            markers = accessEnv.markers,
            artifacts = reviewEnv.accountLibrary.visible,
            onOpenArtifact = { artifact ->
                if (currentReview() &&
                    navigation.isCurrentOrigin(selection.origin, state.current) &&
                    reviewEnv.accountLibrary.canRead(artifact)
                ) {
                    parity.review = null
                    parity.activeRoute = null
                    navigation.showDetail(HermesWorkspace.Library(artifact.profile, artifact.id))
                }
            },
            allowSessionApproval =
                actions.canChat(targetProfile) &&
                    isPrivateAuthorityContract(uiSnapshot.chatContracts[targetProfile]),
            progressiveLongerApproval = uiContext.minimal,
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
                            actions.openLocalEntry(ConversationReads.Entry(exact, actions.localSnapshot(exact)))
                        source.location != null || sid.isNullOrBlank() -> false
                        else ->
                            actions.openWorkspaceSession(
                                sid,
                                null,
                                targetProfile,
                                if (source.schedule != null) "cron" else null,
                            ) { target, entry ->
                                taskAccess.retains(owner, sid) &&
                                    target.botProfile == targetProfile &&
                                    !access.callbacks.isSessionDenied(target) &&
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
            approvalJobSelections = uiContext.approvalJobSelections,
            approvalAccountKey = uiContext.accountKey,
        )
    }

    if (inboxState.showResults && state.logged) {
        ResultHistoryDialog(
            onDismiss = { inboxState.closeResultsHistory() },
            results = access.resultEntries,
            onResult = coordinator::showResultDetails,
        )
    }
}

@Composable
internal fun RootHiddenResultAndRoomsHost(
    inboxState: RootResultAndInboxState,
    coordinator: RootResultAndInboxCoordinator,
    resultInbox: ResultInboxStore,
    groups: HostedGroups,
    navigation: MobileNavigation,
    minimal: Boolean,
    pendingGroups: List<InboxTarget.Group>,
    canDisplayProfile: (String?) -> Boolean,
    changeMode: (UsageMode, Boolean) -> Unit,
    openGroup: (HostedGroupRoom) -> Unit,
) {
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
                if (inboxState.requestedResult === activeResult &&
                    activeResult != null &&
                    inboxState.noticeOpenings.permitted() &&
                    resultInbox.validNotification(activeResult)
                ) {
                    changeMode(UsageMode.Standard, false)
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
                            changeMode(UsageMode.Standard, true)
                            openGroup(only.room)
                            inboxState.requestGroupAction(only)
                        } else if (pending.size > 1) {
                            changeMode(UsageMode.Standard, false)
                            navigation.page = HomePage.Messages
                            navigation.groups = true
                        }
                    },
                )
            }
        }
    }
}
