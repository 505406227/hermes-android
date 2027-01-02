package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState

@Stable
internal class WorkgroupMeetingController(
    private val groupState: GroupAndWorkgroupState,
    private val workgroupStore: WorkgroupDraftStore,
    private val groups: HostedGroups,
    private val appState: ChatState,
    private val canDisplayProfile: (String?) -> Boolean,
    private val openGroup: (HostedGroupRoom) -> Unit,
    private val revealDestinationChat: () -> Unit,
    private val persist: () -> Unit,
) {
    fun showMeeting(
        origin: WorkgroupOrigin,
        suggested: WorkgroupProposal?,
        currentRoomSlot: String?,
    ): WorkgroupInviteSession? {
        if (!appState.logged || appState.authGeneration != groupState.sheets.authGeneration) return null
        val linked = workgroupStore.destination(origin.key)
        if (linked != null && origin.editing == null) {
            val existing = groups.roomForDraft(linked)
            if (canAccessLinkedMeetingRoom(existing, canDisplayProfile)) {
                openGroup(requireNotNull(existing))
            } else {
                appState.hint = LINKED_MEETING_UNAVAILABLE_HINT
            }
            return null
        }
        val resolvedPlan =
            workgroupStore.plan(origin.key)
                ?: origin.editing?.let { workgroupStore.plan(it.key) }
                ?: suggested
        val inviteSession = groupState.meeting.open(origin, currentRoomSlot, resolvedPlan)
        resolvedPlan?.let { workgroupStore.save(origin.key, it) }
        if (origin.editing != null && !workgroupStore.hasMaterials(origin.key)) {
            workgroupStore.saveMaterials(origin.key, origin.localFiles)
        }
        groupState.sheets.openInvite()
        return inviteSession
    }

    fun updateMeeting(
        inviteSession: WorkgroupInviteSession,
        plan: WorkgroupProposal?,
    ): Boolean =
        updateMeetingPlanIfCurrent(
            meeting = groupState.meeting,
            inviteSession = inviteSession,
            plan = plan,
            savePlan = workgroupStore::save,
        )

    fun prepareMeeting(
        inviteSession: WorkgroupInviteSession,
        candidate: HostedGroupRoom,
        plan: WorkgroupProposal,
    ): Boolean =
        runIfInviteCurrent(groupState.meeting, inviteSession) { active ->
            val origin = active.origin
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
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    collaboration: CollaborationStoresHandle,
    sessionNavigation: SessionNavigationCoordinator,
    revealDestinationChat: () -> Unit,
): WorkgroupMeetingController {
    val workgroupStore = collaboration.workgroupStore
    val groups = collaboration.groups
    val appState = identity.state
    val latestWorkspace by rememberUpdatedState(workspace)
    val latestSessionNavigation by rememberUpdatedState(sessionNavigation)
    val latestRevealDestinationChat by rememberUpdatedState(revealDestinationChat)
    return remember(groupState, workgroupStore, groups, appState) {
        WorkgroupMeetingController(
            groupState = groupState,
            workgroupStore = workgroupStore,
            groups = groups,
            appState = appState,
            canDisplayProfile = { latestWorkspace.access.canDisplayProfile(it) },
            openGroup = { latestSessionNavigation.openGroup(it) },
            revealDestinationChat = { latestRevealDestinationChat() },
            persist = { latestWorkspace.persistence.persist() },
        )
    }
}

@Stable
internal class RootGroupWorkgroupOwner(
    val groupState: GroupAndWorkgroupState,
    val showMeeting: (WorkgroupOrigin, WorkgroupProposal?) -> Unit,
    val openMemberApproval: (HostedGroupMember) -> Unit,
    val hasPendingOverlay: () -> Boolean,
    internal val meetingController: WorkgroupMeetingController,
    internal val memberApprovalState: GroupMemberApprovalState,
) {
    @Composable
    fun OverlaysHost(
        identity: AccountIdentityHandle,
        workspace: WorkspaceSessionHandle,
        collaboration: CollaborationStoresHandle,
        turnCommands: RootTurnCommands,
        activeTarget: ActiveChatSessionTarget,
        sessionOpener: WorkspaceSessionOpener,
        onNewChat: () -> Unit,
        revealDestinationChat: () -> Unit,
    ) {
        RootGroupAndWorkgroupOverlaysHost(
            owner = this,
            identity = identity,
            workspace = workspace,
            collaboration = collaboration,
            turnCommands = turnCommands,
            session = activeTarget.session,
            currentRoom = activeTarget.room,
            sessionOpener = sessionOpener,
            onNewChat = onNewChat,
            revealDestinationChat = revealDestinationChat,
        )
    }
}

@Composable
internal fun rememberRootGroupWorkgroupOwner(
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    collaboration: CollaborationStoresHandle,
    homeNav: RootHomeNavigationOwner,
): RootGroupWorkgroupOwner {
    val groupState =
        rememberGroupAndWorkgroupState(
            profiles = workspace.profiles,
            taskAccess = workspace.taskAccess,
            authGeneration = identity.state.authGeneration,
        )
    return rememberRootGroupWorkgroupOwner(
        groupState = groupState,
        identity = identity,
        workspace = workspace,
        collaboration = collaboration,
        sessionNavigation = homeNav.sessionNavigation,
        revealDestinationChat = homeNav::revealDestinationChat,
    )
}

@Composable
internal fun rememberRootGroupWorkgroupOwner(
    groupState: GroupAndWorkgroupState,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    collaboration: CollaborationStoresHandle,
    sessionNavigation: SessionNavigationCoordinator,
    revealDestinationChat: () -> Unit,
): RootGroupWorkgroupOwner {
    val state = identity.state
    val session = state.current
    val currentRoomSlot = workspace.access.roomSlot(session)
    val currentRoom = currentRoomSlot?.let(collaboration.groups::roomForDraft)
    val meetingController =
        rememberWorkgroupMeetingController(
            groupState = groupState,
            identity = identity,
            workspace = workspace,
            collaboration = collaboration,
            sessionNavigation = sessionNavigation,
            revealDestinationChat = revealDestinationChat,
        )
    GroupRoomSheetSyncEffect(
        groupState = groupState,
        appState = state,
        currentRoom = currentRoom,
        groups = collaboration.groups,
        canDisplayProfile = workspace.access::canDisplayProfile,
    )
    val memberApprovalState =
        rememberGroupMemberApprovalState(workspace.profiles, currentRoom?.key) { hint ->
            state.hint = hint
        }
    val latestWorkspace by rememberUpdatedState(workspace)
    val latestCollaboration by rememberUpdatedState(collaboration)
    val latestIdentity by rememberUpdatedState(identity)
    val latestCurrentRoom by rememberUpdatedState(currentRoom)
    val latestCurrentRoomSlot by rememberUpdatedState(currentRoomSlot)
    val latestSession by rememberUpdatedState(session)
    return remember(groupState, meetingController, memberApprovalState) {
        RootGroupWorkgroupOwner(
            groupState = groupState,
            showMeeting = { origin, suggested ->
                meetingController.showMeeting(
                    origin,
                    suggested,
                    latestWorkspace.access.roomSlot(latestIdentity.state.current),
                )
            },
            openMemberApproval = { member ->
                memberApprovalState.openForSession(
                    member = member,
                    activeRoom = latestCurrentRoom,
                    slot = latestCurrentRoomSlot,
                    groups = latestCollaboration.groups,
                    taskAccess = latestWorkspace.taskAccess,
                    state = latestIdentity.state,
                    session = latestSession,
                )
            },
            hasPendingOverlay = {
                groupState.hasPendingOverlay || memberApprovalState.memberId != null
            },
            meetingController = meetingController,
            memberApprovalState = memberApprovalState,
        )
    }
}
