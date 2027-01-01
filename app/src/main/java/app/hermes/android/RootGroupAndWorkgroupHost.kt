package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException

private const val LINKED_MEETING_UNAVAILABLE_HINT = "这次提议对应的工作群已不可访问"
private const val PENDING_GROUP_CREATE_ERROR = "已有建群请求，请先确认上次发送结果"
private const val OPENING_MESSAGE_SAVE_ERROR = "首条群消息未能保存"
private const val MATERIALS_STILL_LOADING_ERROR = "材料仍在读取，完成后即可继续"
private const val LOGIN_STATE_CHANGED_ERROR = "登录状态已变化"

@Stable
internal class WorkgroupMeetingState {
    var origin by mutableStateOf<WorkgroupOrigin?>(null)
        private set
    var plan by mutableStateOf<WorkgroupProposal?>(null)
        private set

    fun open(
        origin: WorkgroupOrigin,
        plan: WorkgroupProposal?,
    ) {
        this.origin = origin
        this.plan = plan
    }

    fun updatePlan(plan: WorkgroupProposal?) {
        this.plan = plan
    }

    fun clear() {
        origin = null
        plan = null
    }
}

@Stable
internal class CollaborationOverlayState {
    var independentReview by mutableStateOf<TaskLocation?>(null)
        private set
    var delegateDraft by mutableStateOf<TaskLocation?>(null)
        private set

    val hasPendingOverlay: Boolean
        get() = independentReview != null || delegateDraft != null

    fun openIndependentReview(target: TaskLocation) {
        independentReview = target
    }

    fun dismissIndependentReview() {
        independentReview = null
    }

    fun openDelegateDraft(target: TaskLocation) {
        delegateDraft = target
    }

    fun dismissDelegateDraft() {
        delegateDraft = null
    }
}

@Stable
internal class GroupSheetVisibilityState(
    val authGeneration: Int = 0,
) {
    var inviteGroup by mutableStateOf(false)
        private set
    var showMembers by mutableStateOf(false)
        private set
    var showGroupManage by mutableStateOf(false)
        private set
    var showGroupMembersSheet by mutableStateOf(false)
        private set
    var showGroupContextSheet by mutableStateOf(false)
        private set

    val hasBackBlockingSheet: Boolean
        get() = showMembers || showGroupManage || inviteGroup

    val hasAnyOpenSheet: Boolean
        get() =
            showMembers ||
                showGroupManage ||
                inviteGroup ||
                showGroupMembersSheet ||
                showGroupContextSheet

    fun openInvite() {
        inviteGroup = true
    }

    fun closeInvite() {
        inviteGroup = false
    }

    fun openMembers() {
        showMembers = true
    }

    fun closeMembers() {
        showMembers = false
    }

    fun openGroupManage() {
        showGroupManage = true
    }

    fun closeGroupManage() {
        showGroupManage = false
    }

    fun openGroupMembersSheet() {
        showGroupMembersSheet = true
    }

    fun closeGroupMembersSheet() {
        showGroupMembersSheet = false
    }

    fun openGroupContextSheet() {
        showGroupContextSheet = true
    }

    fun closeGroupContextSheet() {
        showGroupContextSheet = false
    }

    fun syncRoomChange(
        pendingManageRoom: String?,
        currentRoomKey: String?,
    ) {
        showGroupManage = pendingManageRoom != null && pendingManageRoom == currentRoomKey
        showGroupMembersSheet = false
        showGroupContextSheet = false
    }

    fun syncRoomAccess(
        canReadCurrentRoom: Boolean,
        groupContextLoaded: Boolean,
        onApprovalRevoked: () -> Unit,
    ) {
        if (!canReadCurrentRoom) {
            showMembers = false
            showGroupMembersSheet = false
            onApprovalRevoked()
        }
        if (!canReadCurrentRoom || !groupContextLoaded) {
            showGroupContextSheet = false
        }
    }
}

@Stable
internal class GroupAndWorkgroupState(
    val meeting: WorkgroupMeetingState = WorkgroupMeetingState(),
    val collaboration: CollaborationOverlayState = CollaborationOverlayState(),
    val sheets: GroupSheetVisibilityState = GroupSheetVisibilityState(),
) {
    val meetingOrigin: WorkgroupOrigin?
        get() = meeting.origin
    val meetingPlan: WorkgroupProposal?
        get() = meeting.plan
    val independentReview: TaskLocation?
        get() = collaboration.independentReview
    val delegateDraft: TaskLocation?
        get() = collaboration.delegateDraft
    val inviteGroup: Boolean
        get() = sheets.inviteGroup
    val showMembers: Boolean
        get() = sheets.showMembers
    val showGroupManage: Boolean
        get() = sheets.showGroupManage
    val showGroupMembersSheet: Boolean
        get() = sheets.showGroupMembersSheet
    val showGroupContextSheet: Boolean
        get() = sheets.showGroupContextSheet

    val hasBackBlockingSheet: Boolean
        get() = sheets.hasBackBlockingSheet

    val hasPendingOverlay: Boolean
        get() = collaboration.hasPendingOverlay || sheets.hasAnyOpenSheet

    fun openIndependentReview(target: TaskLocation) {
        collaboration.openIndependentReview(target)
    }

    fun dismissIndependentReview() {
        collaboration.dismissIndependentReview()
    }

    fun openDelegateDraft(target: TaskLocation) {
        collaboration.openDelegateDraft(target)
    }

    fun dismissDelegateDraft() {
        collaboration.dismissDelegateDraft()
    }

    fun openMembers() {
        sheets.openMembers()
    }

    fun closeMembers() {
        sheets.closeMembers()
    }

    fun openGroupManage() {
        sheets.openGroupManage()
    }

    fun closeGroupManage() {
        sheets.closeGroupManage()
    }

    fun openGroupMembersSheet() {
        sheets.openGroupMembersSheet()
    }

    fun closeGroupMembersSheet() {
        sheets.closeGroupMembersSheet()
    }

    fun openGroupContextSheet() {
        sheets.openGroupContextSheet()
    }

    fun closeGroupContextSheet() {
        sheets.closeGroupContextSheet()
    }

    fun dismissInvite() {
        sheets.closeInvite()
        meeting.clear()
    }

    fun syncRoomChange(
        pendingManageRoom: String?,
        currentRoomKey: String?,
    ) {
        sheets.syncRoomChange(pendingManageRoom, currentRoomKey)
    }
}

internal data class GroupAndWorkgroupScopeKeys(
    val profiles: Any?,
    val taskAccess: Any?,
    val authGeneration: Int,
)

internal fun advanceGroupAndWorkgroupState(
    previous: GroupAndWorkgroupState?,
    previousKeys: GroupAndWorkgroupScopeKeys?,
    nextKeys: GroupAndWorkgroupScopeKeys,
): GroupAndWorkgroupState {
    val meeting =
        if (previous != null && previousKeys != null && previousKeys.profiles == nextKeys.profiles) {
            previous.meeting
        } else {
            WorkgroupMeetingState()
        }
    val collaboration =
        if (previous != null && previousKeys != null && previousKeys.taskAccess == nextKeys.taskAccess) {
            previous.collaboration
        } else {
            CollaborationOverlayState()
        }
    val sheets =
        if (previous != null && previousKeys != null && previousKeys.authGeneration == nextKeys.authGeneration) {
            previous.sheets
        } else {
            GroupSheetVisibilityState(nextKeys.authGeneration)
        }
    return if (
        previous != null &&
        meeting === previous.meeting &&
        collaboration === previous.collaboration &&
        sheets === previous.sheets
    ) {
        previous
    } else {
        GroupAndWorkgroupState(
            meeting = meeting,
            collaboration = collaboration,
            sheets = sheets,
        )
    }
}

private class CommittedGroupScope {
    var keys: GroupAndWorkgroupScopeKeys? = null
    var state: GroupAndWorkgroupState? = null
}

@Composable
internal fun rememberGroupAndWorkgroupState(
    profiles: BotProfileStore,
    taskAccess: TaskAccess,
    authGeneration: Int,
): GroupAndWorkgroupState {
    val committed = remember { CommittedGroupScope() }
    val nextKeys = GroupAndWorkgroupScopeKeys(profiles, taskAccess, authGeneration)
    val state =
        remember(committed, profiles, taskAccess, authGeneration) {
            advanceGroupAndWorkgroupState(
                previous = committed.state,
                previousKeys = committed.keys,
                nextKeys = nextKeys,
            )
        }
    SideEffect {
        committed.keys = nextKeys
        committed.state = state
    }
    return state
}

internal fun canAccessLinkedMeetingRoom(
    room: HostedGroupRoom?,
    canDisplayProfile: (String?) -> Boolean,
): Boolean = room != null && room.members.isNotEmpty() && canDisplayProfile(room.profile)

internal fun ensureMeetingRoomPreparable(
    bound: HostedGroupRoom?,
    pending: HostedGroupIntent?,
) {
    check(bound?.created != true && pending == null) { PENDING_GROUP_CREATE_ERROR }
}

internal fun buildPreparedMeetingRoom(
    origin: WorkgroupOrigin,
    candidate: HostedGroupRoom,
    plan: WorkgroupProposal,
    resolveDraftId: (String, String) -> String,
    nowMillis: Long = System.currentTimeMillis(),
): HostedGroupRoom {
    val id = origin.editing?.id ?: resolveDraftId(origin.key, candidate.id)
    return candidate.copy(
        id = id,
        name = "${plan.project.trim()} · ${plan.stage.label}",
        workroom = true,
        updatedAt = nowMillis,
    )
}

internal fun canUseCollaborationTarget(
    minimal: Boolean,
    isCurrentSession: Boolean,
    matchesTaskAccess: Boolean,
    canEdit: Boolean,
    stale: Boolean,
    hostedRoomKey: String?,
    hasBoundRoom: Boolean,
): Boolean =
    !minimal &&
        isCurrentSession &&
        matchesTaskAccess &&
        canEdit &&
        !stale &&
        hostedRoomKey == null &&
        !hasBoundRoom

internal fun canAppendCollaborationText(
    allowed: Boolean,
    replacementWriting: Boolean,
    workflowWriting: Boolean,
    hasSideImageDispatch: Boolean,
    keptSteeringDraft: Boolean,
): Boolean =
    allowed &&
        !replacementWriting &&
        !workflowWriting &&
        !hasSideImageDispatch &&
        !keptSteeringDraft

internal fun isDetachedSearchMatchVisible(
    match: DetachedSearchMatch,
    canDisplayProfile: (String?) -> Boolean,
    currentEpoch: (String) -> Long,
): Boolean =
    canDisplayProfile(match.botProfile) &&
        (
            match.qualifiedSessionKey.isBlank() ||
                match.invalidationEpoch == currentEpoch(match.qualifiedSessionKey)
        )

internal fun isDetachedSearchMatchAllowed(
    isSameMatch: Boolean,
    match: DetachedSearchMatch,
    currentEpoch: (String) -> Long,
): Boolean {
    val source = match.qualifiedSessionKey.takeIf { it.sessionProfile() == match.botProfile }
    return isSameMatch &&
        source != null &&
        match.invalidationEpoch == currentEpoch(source)
}

internal suspend fun runAuthorizedGroupMutation(
    capturedAuth: Int,
    isLogged: () -> Boolean,
    currentAuth: () -> Int,
    onUnauthorized: (Int) -> Unit,
    onSuccess: () -> Unit = {},
    action: suspend () -> Unit,
): Result<Unit> =
    try {
        action()
        if (!isLogged() || currentAuth() != capturedAuth) {
            Result.failure(ApiException(LOGIN_STATE_CHANGED_ERROR, 401))
        } else {
            onSuccess()
            Result.success(Unit)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (error is ApiException && error.httpCode == 401) {
            onUnauthorized(capturedAuth)
        }
        Result.failure(error)
    }

@Stable
internal class WorkgroupMeetingController(
    private val groupState: GroupAndWorkgroupState,
    private val workgroupStore: WorkgroupDraftStore,
    private val groups: HostedGroups,
    private val appState: AppState,
    private val canDisplayProfile: (String?) -> Boolean,
    private val openGroup: (HostedGroupRoom) -> Unit,
    private val revealDestinationChat: () -> Unit,
    private val persist: () -> Unit,
) {
    fun showMeeting(
        origin: WorkgroupOrigin,
        suggested: WorkgroupProposal?,
    ) {
        val linked = workgroupStore.destination(origin.key)
        if (linked != null && origin.editing == null) {
            val existing = groups.roomForDraft(linked)
            if (canAccessLinkedMeetingRoom(existing, canDisplayProfile)) {
                openGroup(requireNotNull(existing))
            } else {
                appState.hint = LINKED_MEETING_UNAVAILABLE_HINT
            }
            return
        }
        val resolvedPlan =
            workgroupStore.plan(origin.key)
                ?: origin.editing?.let { workgroupStore.plan(it.key) }
                ?: suggested
        groupState.meeting.open(origin, resolvedPlan)
        resolvedPlan?.let { workgroupStore.save(origin.key, it) }
        if (origin.editing != null && !workgroupStore.hasMaterials(origin.key)) {
            workgroupStore.saveMaterials(origin.key, origin.localFiles)
        }
        groupState.sheets.openInvite()
    }

    fun updateMeeting(plan: WorkgroupProposal?) {
        val origin = groupState.meetingOrigin ?: return
        workgroupStore.save(origin.key, plan)
        groupState.meeting.updatePlan(plan)
    }

    fun prepareMeeting(
        candidate: HostedGroupRoom,
        plan: WorkgroupProposal,
    ) {
        val origin = requireNotNull(groupState.meetingOrigin)
        val room = buildPreparedMeetingRoom(origin, candidate, plan, workgroupStore::draftId)
        ensureMeetingRoomPreparable(
            bound = groups.roomForDraft(room.key),
            pending = groups.pending(room),
        )
        val target = appState.groupSession(room.key, room.profile)
        val previous = workgroupStore.plan(room.key)
        val opening = plan.openingForDraft(target.input, previous)
        val files = workgroupStore.materials(origin.key)
        groupAttachmentError(files)?.let { throw IllegalArgumentException(it) }
        check(target.saveComposer(target.queue, opening, files)) { OPENING_MESSAGE_SAVE_ERROR }
        groups.bind(room.key, room)
        workgroupStore.link(origin.key, room, plan)
        workgroupStore.releaseMaterials(origin.key)
        appState.currentKey = target.key
        if (origin.key.startsWith("inbox:")) revealDestinationChat()
        persist()
    }
}

@Composable
internal fun rememberWorkgroupMeetingController(
    groupState: GroupAndWorkgroupState,
    workgroupStore: WorkgroupDraftStore,
    groups: HostedGroups,
    appState: AppState,
    canDisplayProfile: (String?) -> Boolean,
    openGroup: (HostedGroupRoom) -> Unit,
    revealDestinationChat: () -> Unit,
    persist: () -> Unit,
): WorkgroupMeetingController {
    val latestCanDisplayProfile by rememberUpdatedState(canDisplayProfile)
    val latestOpenGroup by rememberUpdatedState(openGroup)
    val latestRevealDestinationChat by rememberUpdatedState(revealDestinationChat)
    val latestPersist by rememberUpdatedState(persist)
    return remember(groupState, workgroupStore, groups, appState) {
        WorkgroupMeetingController(
            groupState = groupState,
            workgroupStore = workgroupStore,
            groups = groups,
            appState = appState,
            canDisplayProfile = { latestCanDisplayProfile(it) },
            openGroup = { latestOpenGroup(it) },
            revealDestinationChat = { latestRevealDestinationChat() },
            persist = { latestPersist() },
        )
    }
}

internal class GroupOverlayStores(
    val api: Api,
    val appState: AppState,
    val profiles: BotProfileStore,
    val groups: HostedGroups,
    val groupPeers: GroupPeerCoordinator,
    val workgroupStore: WorkgroupDraftStore,
    val workspaces: WorkspaceReadStores,
    val taskAccess: TaskAccess,
    val attachmentStore: ComposerAttachmentStore,
    val chatContracts: Map<String, NativeChatContract>,
)

internal class GroupOverlayContext(
    val palette: Palette,
    val minimal: Boolean,
    val session: SessionState,
    val currentRoomSlot: String?,
    val currentRoom: HostedGroupRoom?,
    val primaryBot: String?,
    val memberApprovalState: GroupMemberApprovalState,
    val approvalActive: Boolean,
    val detachedSearchMatch: DetachedSearchMatch?,
)

internal fun interface ReviewNativeStarter {
    suspend fun start(
        reviewer: SessionState,
        question: String,
        submissionKey: String,
        attachments: List<ComposerAttachment>,
        delivery: ReviewDelivery,
        onAdmissionOutcome: (Result<Unit>) -> Unit,
    ): Boolean
}

internal class GroupOverlayActions(
    val canDisplayProfile: (String?) -> Boolean,
    val canEditTarget: (SessionState) -> Boolean,
    val roomSlot: (SessionState) -> String?,
    val isSessionDenied: (SessionState) -> Boolean,
    val startReviewNative: ReviewNativeStarter,
    val openWorkspaceSession: (String, String?) -> Boolean,
    val openMemberApproval: (HostedGroupMember) -> Unit,
    val revealDestinationChat: () -> Unit,
    val onNewChat: () -> Unit,
    val onUnauthorized: (Int) -> Unit,
    val currentSearchInvalidationEpoch: (String) -> Long,
    val onDismissDetachedSearchMatch: () -> Unit,
)

@Composable
internal fun RootGroupAndWorkgroupOverlayHost(
    groupState: GroupAndWorkgroupState,
    stores: GroupOverlayStores,
    meetingController: WorkgroupMeetingController,
    context: GroupOverlayContext,
    actions: GroupOverlayActions,
) {
    val latestContext by rememberUpdatedState(context)
    val latestActions by rememberUpdatedState(actions)
    val session = context.session
    val appState = stores.appState

    fun canUseCollaboration(target: TaskLocation): Boolean =
        canUseCollaborationTarget(
            minimal = latestContext.minimal,
            isCurrentSession = appState.current === session,
            matchesTaskAccess = stores.taskAccess.resolve(target) === session,
            canEdit = latestActions.canEditTarget(session),
            stale = session.stale,
            hostedRoomKey = session.hostedRoomKey,
            hasBoundRoom = latestActions.roomSlot(session)?.let(stores.groups::roomForDraft) != null,
        )

    fun appendCollaboration(
        target: TaskLocation,
        text: String,
    ): Boolean =
        canAppendCollaborationText(
            allowed = canUseCollaboration(target),
            replacementWriting = session.replacement.writing,
            workflowWriting = session.workflow.writing,
            hasSideImageDispatch = session.sideImageDispatch != null,
            keptSteeringDraft = session.queue.steering?.keptDraft == true,
        ) &&
            session.appendToDraft(text)

    groupState.delegateDraft?.let { target ->
        DelegationDraft(
            owner = target.owner,
            allowed = { canUseCollaboration(target) },
            onAppend = { appendCollaboration(target, it) },
            onDismiss = groupState::dismissDelegateDraft,
        )
    }

    groupState.independentReview?.let { target ->
        val source = reviewSourceKey(target)
        if (source != null) {
            IndependentReviewDialog(
                sourceKey = source,
                initialMaterial = session.input.takeIf { canUseCollaboration(target) }.orEmpty(),
                profiles = stores.profiles,
                store = stores.workgroupStore,
                api = stores.api,
                caches = stores.workspaces,
                access = stores.taskAccess,
                sourceAllowed = { canUseCollaboration(target) },
                sourceRetained = {
                    stores.taskAccess.resolve(target) === session &&
                        stores.workgroupStore.canReviewSource(source)
                },
                supportsFiles = { stores.chatContracts[it] != NativeChatContract.PlainDesktop },
                onSubmit = { delivery, question, files ->
                    val lane = delivery.lane
                    val reviewer = appState.reserveReview(lane)
                    var started = false
                    try {
                        if (reviewer.fitsComposerAttachments(files)) {
                            started =
                                latestActions.startReviewNative.start(
                                    reviewer = reviewer,
                                    question = question,
                                    submissionKey = lane.submission,
                                    attachments = files,
                                    delivery = delivery,
                                ) { result ->
                                    try {
                                        delivery.acknowledge(result)
                                    } catch (_: Exception) {
                                        // The persisted pending marker remains authoritative on a failed commit.
                                    }
                                }
                        }
                        started
                    } finally {
                        if (!started) {
                            appState.releaseUnusedReview(reviewer)
                            if (reviewer.nativePending == null && reviewer.live == null) {
                                delivery.notStarted()
                            }
                        }
                    }
                },
                onReturn = { appendCollaboration(target, it) },
                onUnauthorized = {
                    if (stores.taskAccess.active) latestActions.onUnauthorized(target.owner.login)
                },
                onDismiss = groupState::dismissIndependentReview,
                onOpenReviewer = { lane ->
                    val id = lane.session
                    val pending =
                        appState.sessions.values.singleOrNull {
                            it.botProfile == lane.profile &&
                                it.lastCreateKey == lane.submission &&
                                !latestActions.isSessionDenied(it)
                        }
                    val opened =
                        when {
                            !canUseCollaboration(target) -> false
                            id != null -> latestActions.openWorkspaceSession(id, lane.profile)
                            pending != null && stores.taskAccess.locate(pending) != null -> {
                                appState.currentKey = pending.key
                                latestActions.revealDestinationChat()
                                true
                            }
                            else -> false
                        }
                    if (opened) groupState.dismissIndependentReview()
                    opened
                },
            )
        }
    }

    val origin = groupState.meetingOrigin
    val currentRoomSlot = context.currentRoomSlot
    if (appState.logged && groupState.inviteGroup && origin != null) {
        val manualInvite = origin.key.startsWith("manual:")
        val inviteKey =
            origin.editing?.key
                ?: if (manualInvite && currentRoomSlot != null) {
                    currentRoomSlot
                } else {
                    "meeting-source:${origin.key}"
                }
        val materialActions =
            key(origin.key) {
                rememberWorkgroupMaterialActions(origin, stores.workgroupStore, stores.attachmentStore)
            }
        HostedGroupInvite(
            p = context.palette,
            groups = stores.groups,
            profile = origin.host,
            draftKey = inviteKey,
            profiles = stores.profiles,
            preferredMember = session.botProfile ?: context.primaryBot,
            workgroup = groupState.meetingPlan,
            onWorkgroupChange = meetingController::updateMeeting,
            onWorkgroupDone = { room, plan ->
                check(!materialActions.busy) { MATERIALS_STILL_LOADING_ERROR }
                meetingController.prepareMeeting(room, plan)
            },
            materials = {
                groupState.meetingPlan?.let {
                    WorkgroupMaterials(
                        origin,
                        stores.groups,
                        stores.attachmentStore,
                        it,
                        meetingController::updateMeeting,
                        materialActions,
                        stores.workgroupStore,
                    )
                }
            },
            onDismiss = groupState::dismissInvite,
        )
    }

    val currentRoom = context.currentRoom
    if (appState.logged && currentRoom != null) {
        val groupAuth = appState.authGeneration
        val groupHist = stores.groups.history(currentRoom)
        val groupCaps = stores.groups.manageCapabilities(currentRoom)
        val canReadCurrentRoom =
            actions.canDisplayProfile(currentRoom.profile) && stores.groups.canReadRoom(currentRoom)
        val groupContextLoaded =
            canReadCurrentRoom && (currentRoom.contextLoaded || groupHist.contextLoaded)
        val groupContext =
            when {
                !groupContextLoaded -> HostedGroupRoomContext()
                groupHist.contextLoaded -> groupHist.roomContext
                else -> currentRoom.context
            }
        LaunchedEffect(currentRoom.key, canReadCurrentRoom, groupContextLoaded) {
            groupState.sheets.syncRoomAccess(
                canReadCurrentRoom = canReadCurrentRoom,
                groupContextLoaded = groupContextLoaded,
                onApprovalRevoked = { context.memberApprovalState.dismiss() },
            )
        }
        val groupMemberEdit = stores.groups.memberEditState(currentRoom)
        val groupProfileLabels =
            stores.profiles.summaries.mapValues { (name, item) ->
                item.label.takeIf { it.isNotBlank() } ?: name
            }

        suspend fun runGroupMutation(
            capturedAuth: Int,
            onSuccess: () -> Unit = {},
            action: suspend () -> Unit,
        ): Result<Unit> =
            runAuthorizedGroupMutation(
                capturedAuth = capturedAuth,
                isLogged = { appState.logged },
                currentAuth = { appState.authGeneration },
                onUnauthorized = { latestActions.onUnauthorized(it) },
                onSuccess = onSuccess,
                action = action,
            )

        if (groupState.showMembers && canReadCurrentRoom) {
            HostedGroupMembers(
                p = context.palette,
                room = currentRoom,
                avatars = stores.profiles.avatars,
                onMember = actions.openMemberApproval,
                peerLinkStatus = stores.groups.peerLinkStatus(currentRoom),
                leadMemberId = groupContext.leadMemberId,
                canManageMembers = groupCaps.canUpdateMembers,
                onManageMembers =
                    if (groupCaps.canUpdateMembers) {
                        groupState::openGroupMembersSheet
                    } else {
                        null
                    },
                hostCapabilitiesNote =
                    if (stores.groups.cachedCapabilities(currentRoom.profile)?.supportsCreation == false) {
                        SECONDARY_BOT_MEMBER_ONLY_NOTICE
                    } else {
                        null
                    },
                onDismiss = groupState::closeMembers,
            )
        }

        if (groupState.showGroupManage &&
            currentRoom.created &&
            currentRoom.members.isNotEmpty() &&
            canReadCurrentRoom
        ) {
            val manageAuth = groupAuth
            val manageCaps = groupCaps
            HostedGroupManageDialog(
                roomName = currentRoom.name,
                capabilities = manageCaps,
                working = groupHist.working,
                onRename =
                    if (manageCaps.canRename) {
                        { newName ->
                            runGroupMutation(manageAuth) {
                                stores.groups.renameRoom(currentRoom, newName)
                            }
                        }
                    } else {
                        null
                    },
                onStop =
                    if (manageCaps.canStop) {
                        {
                            runGroupMutation(manageAuth) {
                                stores.groups.stopRoom(currentRoom)
                            }
                        }
                    } else {
                        null
                    },
                onDisband =
                    if (manageCaps.canDisband) {
                        {
                            runGroupMutation(
                                capturedAuth = manageAuth,
                                onSuccess = {
                                    if (appState.current === session) latestActions.onNewChat()
                                },
                            ) {
                                stores.groups.disbandRoom(currentRoom)
                            }
                        }
                    } else {
                        null
                    },
                bounded = groupHist.boundedState,
                memberEditState = groupMemberEdit,
                roomContext = groupContext,
                onManageMembers =
                    if (manageCaps.canUpdateMembers) {
                        groupState::openGroupMembersSheet
                    } else {
                        null
                    },
                onEditContext =
                    if (manageCaps.canEditContext) {
                        groupState::openGroupContextSheet
                    } else {
                        null
                    },
                onContinueDiscussion =
                    if (manageCaps.canContinue) {
                        { eventId ->
                            runGroupMutation(manageAuth) {
                                stores.groups.continueDiscussion(
                                    currentRoom,
                                    expectedDiscussionEventId = eventId,
                                )
                            }
                        }
                    } else {
                        null
                    },
                peerLinkStatus = stores.groups.peerLinkStatus(currentRoom),
                peerRoom = currentRoom,
                peerCoordinator = stores.groupPeers,
                onDismiss = groupState::closeGroupManage,
            )
        }

        if (groupState.showGroupMembersSheet && currentRoom.created && canReadCurrentRoom) {
            HostedGroupMembersSheet(
                roomName = currentRoom.name,
                state = groupMemberEdit,
                profileLabels = groupProfileLabels,
                canChangeLead = groupCaps.canEditContext,
                contextLoaded = groupContextLoaded,
                onSave = { draft ->
                    runGroupMutation(groupAuth) {
                        applyGroupMemberAndLeadUpdate(
                            room = currentRoom.copy(context = groupContext, contextLoaded = groupContextLoaded),
                            draft = draft,
                            labels = groupProfileLabels,
                            canEditContext = groupCaps.canEditContext,
                            updateMembers = { roomTarget, selected, labelsMap ->
                                stores.groups.updateMembers(roomTarget, selected, labelsMap)
                            },
                            updateContext = { roomTarget, ctxDraft ->
                                stores.groups.updateContext(roomTarget, ctxDraft, expected = roomTarget.context)
                            },
                        )
                    }
                },
                onDismiss = groupState::closeGroupMembersSheet,
                peerLinkStatus = stores.groups.peerLinkStatus(currentRoom),
            )
        }

        if (groupState.showGroupContextSheet &&
            currentRoom.created &&
            canReadCurrentRoom &&
            groupContextLoaded
        ) {
            HostedGroupContextSheet(
                roomName = currentRoom.name,
                roomKey = currentRoom.key,
                initial = groupContext,
                members = currentRoom.members,
                contextLoaded = groupContextLoaded,
                onSave = { draft ->
                    runGroupMutation(groupAuth) {
                        stores.groups.updateContext(currentRoom, draft, expected = groupContext)
                    }
                },
                onDismiss = groupState::closeGroupContextSheet,
            )
        }

        context.memberApprovalState.current
            ?.takeIf { context.approvalActive && actions.canDisplayProfile(it.member.profile) }
            ?.let { active ->
                MemberApprovalSheet(
                    stores.profiles,
                    currentRoom,
                    active.member,
                    active.owner.grant,
                    active.allowed,
                ) {
                    context.memberApprovalState.dismiss(active)
                }
            }
    }

    context.detachedSearchMatch
        ?.takeIf { match ->
            isDetachedSearchMatchVisible(
                match = match,
                canDisplayProfile = actions.canDisplayProfile,
                currentEpoch = actions.currentSearchInvalidationEpoch,
            )
        }?.let { match ->
            val source = match.qualifiedSessionKey.takeIf { it.sessionProfile() == match.botProfile }
            DeliveryDocumentHost(
                profile = match.botProfile,
                session = source?.rawSessionId(),
                allowed = {
                    isDetachedSearchMatchAllowed(
                        isSameMatch = latestContext.detachedSearchMatch === match,
                        match = match,
                        currentEpoch = latestActions.currentSearchInvalidationEpoch,
                    )
                },
            ) {
                CachedMatchDialog(match.message) {
                    latestActions.onDismissDetachedSearchMatch()
                }
            }
        }
}
