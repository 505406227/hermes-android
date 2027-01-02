package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

internal const val LINKED_MEETING_UNAVAILABLE_HINT = "这次提议对应的工作群已不可访问"
private const val PENDING_GROUP_CREATE_ERROR = "已有建群请求，请先确认上次发送结果"
internal const val OPENING_MESSAGE_SAVE_ERROR = "首条群消息未能保存"
internal const val MATERIALS_STILL_LOADING_ERROR = "材料仍在读取，完成后即可继续"
internal const val LOGIN_STATE_CHANGED_ERROR = "登录状态已变化"
internal const val GROUP_DRAFT_UPDATE_ERROR = "原草稿未能更新，可重新确认发送"

/**
 * Identity-scoped invite session binding the origin and the slot active when the invite opened.
 * Uses reference equality so reopening with identical values still yields a distinct session.
 */
internal class WorkgroupInviteSession(
    val origin: WorkgroupOrigin,
    val boundSlot: String?,
    val inviteKey: String,
)

internal fun resolveWorkgroupInviteKey(
    origin: WorkgroupOrigin,
    boundSlot: String?,
): String {
    val manualInvite = origin.key.startsWith("manual:")
    return origin.editing?.key
        ?: if (manualInvite && boundSlot != null) {
            boundSlot
        } else {
            "meeting-source:${origin.key}"
        }
}

@Stable
internal class WorkgroupMeetingState {
    var activeInvite by mutableStateOf<WorkgroupInviteSession?>(null)
        private set
    var plan by mutableStateOf<WorkgroupProposal?>(null)
        private set

    val origin: WorkgroupOrigin?
        get() = activeInvite?.origin

    fun open(
        origin: WorkgroupOrigin,
        boundSlot: String?,
        plan: WorkgroupProposal?,
    ): WorkgroupInviteSession {
        val session =
            WorkgroupInviteSession(
                origin = origin,
                boundSlot = boundSlot,
                inviteKey = resolveWorkgroupInviteKey(origin, boundSlot),
            )
        activeInvite = session
        this.plan = plan
        return session
    }

    fun isCurrent(session: WorkgroupInviteSession): Boolean = activeInvite === session

    fun updatePlan(
        session: WorkgroupInviteSession,
        plan: WorkgroupProposal?,
    ): Boolean {
        if (!isCurrent(session)) return false
        this.plan = plan
        return true
    }

    fun clearIfCurrent(session: WorkgroupInviteSession): Boolean {
        if (!isCurrent(session)) return false
        activeInvite = null
        plan = null
        return true
    }

    fun clear() {
        activeInvite = null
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

/**
 * Identity-scoped request to open the group management dialog for a specific room and auth epoch.
 * Uses reference equality so re-requesting the exact same [roomKey] always yields a distinct value.
 */
internal class PendingGroupManageRequest(
    val roomKey: String,
    val profile: String,
    val authGeneration: Int,
    val canRead: () -> Boolean,
)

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
    var pendingManageRequest by mutableStateOf<PendingGroupManageRequest?>(null)
        private set
    private var lastSyncedRoomKey: String? = null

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
        pendingManageRequest = null
        showGroupManage = true
    }

    fun closeGroupManage() {
        pendingManageRequest = null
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

    fun requestGroupManage(
        roomKey: String,
        profile: String,
        authGeneration: Int,
        canRead: () -> Boolean,
    ): PendingGroupManageRequest {
        val request =
            PendingGroupManageRequest(
                roomKey = roomKey,
                profile = profile,
                authGeneration = authGeneration,
                canRead = canRead,
            )
        pendingManageRequest = request
        return request
    }

    fun clearPendingGroupManage() {
        pendingManageRequest = null
    }

    fun syncRoomState(
        currentRoomKey: String?,
        activeSessionRoomKey: String?,
        authGeneration: Int,
        canDisplayProfile: (String?) -> Boolean,
        canReadCurrentRoom: Boolean,
    ) {
        if (currentRoomKey != lastSyncedRoomKey) {
            lastSyncedRoomKey = currentRoomKey
            showGroupManage = false
            showGroupMembersSheet = false
            showGroupContextSheet = false
        }
        if (!canReadCurrentRoom || this.authGeneration != authGeneration) {
            showGroupManage = false
            pendingManageRequest = null
            return
        }
        val pending = pendingManageRequest ?: return
        val authMismatch =
            pending.authGeneration != authGeneration || this.authGeneration != authGeneration
        val unauthorized = !pending.canRead() || !canDisplayProfile(pending.profile)
        val wrongActiveSession = activeSessionRoomKey != pending.roomKey
        if (authMismatch || unauthorized || wrongActiveSession) {
            pendingManageRequest = null
            showGroupManage = false
            return
        }
        if (currentRoomKey == pending.roomKey) {
            pendingManageRequest = null
            showGroupManage = canReadCurrentRoom
        }
        // Only the transient frame where activeSessionRoomKey == pending.roomKey and
        // currentRoomKey != pending.roomKey retains pendingManageRequest.
    }

    fun syncRoomAccess(
        canReadCurrentRoom: Boolean,
        groupContextLoaded: Boolean,
        onApprovalRevoked: () -> Unit,
    ) {
        if (!canReadCurrentRoom) {
            showMembers = false
            showGroupManage = false
            pendingManageRequest = null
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
    val activeInvite: WorkgroupInviteSession?
        get() = meeting.activeInvite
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

    fun dismissInvite(inviteSession: WorkgroupInviteSession): Boolean {
        if (!meeting.clearIfCurrent(inviteSession)) return false
        sheets.closeInvite()
        return true
    }

    fun requestGroupManage(
        roomKey: String,
        profile: String,
        authGeneration: Int,
        canRead: () -> Boolean,
    ): PendingGroupManageRequest =
        sheets.requestGroupManage(
            roomKey = roomKey,
            profile = profile,
            authGeneration = authGeneration,
            canRead = canRead,
        )

    fun clearPendingGroupManage() {
        sheets.clearPendingGroupManage()
    }

    fun syncRoomState(
        currentRoomKey: String?,
        activeSessionRoomKey: String?,
        authGeneration: Int,
        canDisplayProfile: (String?) -> Boolean,
        canReadCurrentRoom: Boolean,
    ) {
        sheets.syncRoomState(
            currentRoomKey = currentRoomKey,
            activeSessionRoomKey = activeSessionRoomKey,
            authGeneration = authGeneration,
            canDisplayProfile = canDisplayProfile,
            canReadCurrentRoom = canReadCurrentRoom,
        )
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

internal fun updateMeetingPlanIfCurrent(
    meeting: WorkgroupMeetingState,
    inviteSession: WorkgroupInviteSession,
    plan: WorkgroupProposal?,
    savePlan: (String, WorkgroupProposal?) -> Unit,
): Boolean {
    if (!meeting.isCurrent(inviteSession)) return false
    savePlan(inviteSession.origin.key, plan)
    return meeting.updatePlan(inviteSession, plan)
}

internal fun runIfInviteCurrent(
    meeting: WorkgroupMeetingState,
    inviteSession: WorkgroupInviteSession,
    block: (WorkgroupInviteSession) -> Unit,
): Boolean {
    if (!meeting.isCurrent(inviteSession)) return false
    block(inviteSession)
    return true
}

internal fun canCommitInviteDraftBinding(
    meeting: WorkgroupMeetingState,
    inviteSession: WorkgroupInviteSession,
    logged: Boolean,
    capturedAuth: Int,
    currentAuth: Int,
    currentRoomSlot: String?,
    nextRoom: HostedGroupRoom?,
    canDisplayProfile: (String?) -> Boolean,
): Boolean {
    if (!meeting.isCurrent(inviteSession)) return false
    if (!logged || currentAuth != capturedAuth) return false
    if (inviteSession.origin.key.startsWith("manual:") && currentRoomSlot != inviteSession.boundSlot) {
        return false
    }
    return nextRoom == null ||
        (
            canDisplayProfile(nextRoom.profile) &&
                nextRoom.members.all { canDisplayProfile(it.profile) }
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

internal fun shouldClearGroupReadingAnchor(
    wasCurrent: Boolean,
    newSend: Boolean,
    hasPendingGroupEvent: Boolean,
    currentReading: Pair<Long, Int>?,
    initialReading: Pair<Long, Int>?,
): Boolean = wasCurrent && newSend && !hasPendingGroupEvent && currentReading == initialReading
