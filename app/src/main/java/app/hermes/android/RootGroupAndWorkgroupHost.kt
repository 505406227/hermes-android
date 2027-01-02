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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private const val LINKED_MEETING_UNAVAILABLE_HINT = "这次提议对应的工作群已不可访问"
private const val PENDING_GROUP_CREATE_ERROR = "已有建群请求，请先确认上次发送结果"
private const val OPENING_MESSAGE_SAVE_ERROR = "首条群消息未能保存"
private const val MATERIALS_STILL_LOADING_ERROR = "材料仍在读取，完成后即可继续"
private const val LOGIN_STATE_CHANGED_ERROR = "登录状态已变化"
private const val GROUP_DRAFT_UPDATE_ERROR = "原草稿未能更新，可重新确认发送"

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

internal data class GroupSendDraftSnapshot(
    val initialEditorText: CharSequence?,
    val initialInput: String,
    val initialAttachments: List<ComposerAttachment>,
    val initialQueue: ComposerQueue,
    val initialDraftEditVersion: Long,
    val originDraftMarker: String?,
    val originDraftSlot: String? = null,
    val isResumeAttempt: Boolean,
)

internal sealed interface GroupDraftConsumeTarget {
    data class Live(
        val session: SessionState,
    ) : GroupDraftConsumeTarget

    data class Disk(
        val slot: String,
    ) : GroupDraftConsumeTarget
}

internal data class GroupSendSettlementPlan(
    val consumeTarget: GroupDraftConsumeTarget?,
    val promoteTarget: SessionState?,
    val unbindSlot: String? = null,
    val followToConfirmedRoom: Boolean,
) {
    val consumeOriginalDraft: Boolean get() = consumeTarget != null
    val consumeLiveSession: SessionState? get() = (consumeTarget as? GroupDraftConsumeTarget.Live)?.session
    val promoteSession: Boolean get() = promoteTarget != null
    val unbindOriginalSlot: Boolean get() = unbindSlot != null
}

internal fun isSameGroupSendBinding(
    currentRoomForSlot: HostedGroupRoom?,
    sourceRoom: HostedGroupRoom,
    confirmed: HostedGroupRoom,
): Boolean =
    currentRoomForSlot != null &&
        (
            currentRoomForSlot === sourceRoom ||
                currentRoomForSlot === confirmed ||
                (
                    currentRoomForSlot.profile == confirmed.profile &&
                        currentRoomForSlot.id == confirmed.id &&
                        currentRoomForSlot.created == confirmed.created &&
                        currentRoomForSlot.key == confirmed.key
                )
        )

private fun isCandidateSlotAuthorized(
    candidateSlot: String,
    activeSlot: String,
    sourceRoom: HostedGroupRoom,
    confirmed: HostedGroupRoom,
    slotReboundToOtherRoom: Boolean,
    roomForDraft: (String) -> HostedGroupRoom?,
    drafts: ComposerDraftStore?,
): Boolean {
    if (candidateSlot == "group:${confirmed.key}") return true
    val slotProfileAllowed =
        if (candidateSlot == "new") {
            drafts?.initialProfile == null || drafts.initialProfile == confirmed.profile
        } else {
            candidateSlot.removePrefix("group:").sessionProfile() == confirmed.profile
        }
    if (!slotProfileAllowed) return false
    if (candidateSlot == activeSlot) return !slotReboundToOtherRoom
    val boundRoom = roomForDraft(candidateSlot)
    return boundRoom == null || isSameGroupSendBinding(boundRoom, sourceRoom, confirmed)
}

internal fun evaluateGroupSendSettlement(
    slot: String,
    sourceRoom: HostedGroupRoom,
    confirmed: HostedGroupRoom,
    origin: GroupSendDraftSnapshot,
    resolvedOriginMarker: String?,
    resolvedOriginSlot: String? = origin.originDraftSlot ?: slot.takeIf { it != confirmed.key },
    sentText: String,
    sentFiles: List<ComposerAttachment>,
    consumeDraft: Boolean,
    session: SessionState,
    composer: SessionState,
    sessions: Collection<SessionState>,
    currentSession: SessionState,
    roomForDraft: (String) -> HostedGroupRoom?,
    drafts: ComposerDraftStore?,
): GroupSendSettlementPlan {
    val groupDraftSlot = "group:${confirmed.key}"
    val candidateSlots = listOfNotNull(resolvedOriginSlot, groupDraftSlot).distinct()
    val activeLiveEditors = (listOf(composer) + sessions).distinct()
    val alreadyPromotedOrExisting =
        session.hostedRoomKey == confirmed.key &&
            session.composerSlot == groupDraftSlot
    val alreadyPromotedEditor =
        activeLiveEditors.singleOrNull {
            it.hostedRoomKey == confirmed.key && it.composerSlot == groupDraftSlot
        } ?: session.takeIf { alreadyPromotedOrExisting }
    val otherEditorsOnOriginalSlot =
        if (slot != confirmed.key) {
            activeLiveEditors.filter { it !== session && it.composerSlot == slot }
        } else {
            emptyList()
        }
    val slotReboundToOtherRoom =
        slot != confirmed.key && !isSameGroupSendBinding(roomForDraft(slot), sourceRoom, confirmed)
    val diskMarkerAtOriginal = if (slot != confirmed.key && drafts != null) drafts.readMarker(slot) else null
    val persistedTextAtOriginal = if (slot != confirmed.key && drafts != null) drafts.read(slot) else ""
    val persistedFilesAtOriginal =
        if (slot != confirmed.key && drafts != null) drafts.readAttachments(slot) else emptyList()
    val persistedQueueAtOriginal =
        if (slot != confirmed.key && drafts != null) drafts.readQueue(slot) else ComposerQueue()
    val persistedHasContentAtOriginal =
        persistedTextAtOriginal.isNotEmpty() ||
            persistedFilesAtOriginal.isNotEmpty() ||
            persistedQueueAtOriginal != ComposerQueue()
    val markerMatchesOriginalDisk =
        resolvedOriginMarker != null && diskMarkerAtOriginal == resolvedOriginMarker
    val persistedReplacedOnOriginalSlot =
        when {
            slot == confirmed.key || drafts == null || !persistedHasContentAtOriginal -> false
            alreadyPromotedOrExisting || alreadyPromotedEditor != null -> true
            resolvedOriginMarker != null -> !markerMatchesOriginalDisk
            origin.isResumeAttempt -> true
            else ->
                persistedTextAtOriginal != origin.initialInput ||
                    persistedFilesAtOriginal != origin.initialAttachments ||
                    persistedQueueAtOriginal != origin.initialQueue
        }
    val matches = mutableListOf<GroupDraftConsumeTarget>()
    for (candidateSlot in candidateSlots) {
        val authorized =
            isCandidateSlotAuthorized(
                candidateSlot = candidateSlot,
                activeSlot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                slotReboundToOtherRoom = slotReboundToOtherRoom,
                roomForDraft = roomForDraft,
                drafts = drafts,
            )
        if (!authorized) continue
        val activeOnSlot = activeLiveEditors.filter { it.composerSlot == candidateSlot }
        val liveOnSlot =
            if (activeOnSlot.isNotEmpty()) {
                activeOnSlot
            } else if (session.composerSlot == candidateSlot) {
                listOf(session)
            } else {
                emptyList()
            }
        if (liveOnSlot.isNotEmpty()) {
            val candidateMarker = drafts?.readMarker(candidateSlot)
            val markerMatches =
                if (drafts != null) {
                    resolvedOriginMarker != null && candidateMarker == resolvedOriginMarker
                } else {
                    !origin.isResumeAttempt
                }
            for (editor in liveOnSlot) {
                val editorAuthorized =
                    (editor.hostedRoomKey == null || editor.hostedRoomKey == confirmed.key) &&
                        (editor.botProfile == null || editor.botProfile == confirmed.profile)
                if (!editorAuthorized || !markerMatches) continue
                val contentMatches =
                    if (editor === session && !origin.isResumeAttempt) {
                        origin.initialEditorText != null &&
                            editor.composerEditor.text === origin.initialEditorText &&
                            editor.draftEditVersion == origin.initialDraftEditVersion &&
                            editor.input == origin.initialInput &&
                            editor.input.trim() == sentText.trim() &&
                            editor.draftAttachments == origin.initialAttachments &&
                            editor.queue == origin.initialQueue
                    } else if (drafts != null) {
                        editor.input.trim() == sentText.trim() &&
                            editor.draftAttachments == sentFiles &&
                            (origin.isResumeAttempt || editor.queue == origin.initialQueue)
                    } else {
                        false
                    }
                if (contentMatches) matches += GroupDraftConsumeTarget.Live(editor)
            }
        } else if (drafts != null && resolvedOriginMarker != null) {
            val diskMarker = drafts.readMarker(candidateSlot)
            val diskText = drafts.read(candidateSlot)
            val diskFiles = drafts.readAttachments(candidateSlot)
            val diskQueue = drafts.readQueue(candidateSlot)
            val diskMatches =
                diskMarker == resolvedOriginMarker &&
                    diskText.trim() == sentText.trim() &&
                    diskFiles == sentFiles &&
                    (origin.isResumeAttempt || diskQueue == origin.initialQueue)
            if (diskMatches) matches += GroupDraftConsumeTarget.Disk(candidateSlot)
        }
    }
    val ambiguousMatches = matches.size > 1
    val consumeTarget = if (consumeDraft && matches.size == 1) matches.single() else null
    val singleOtherEditor = otherEditorsOnOriginalSlot.singleOrNull()
    val isUneditedContinuationEditor =
        !ambiguousMatches &&
            !alreadyPromotedOrExisting &&
            alreadyPromotedEditor == null &&
            slot != confirmed.key &&
            !slotReboundToOtherRoom &&
            singleOtherEditor != null &&
            markerMatchesOriginalDisk &&
            singleOtherEditor.input.trim() == sentText.trim() &&
            singleOtherEditor.draftAttachments == sentFiles &&
            (origin.isResumeAttempt || singleOtherEditor.queue == origin.initialQueue)
    val sessionOwnsSend =
        alreadyPromotedOrExisting ||
            (
                !ambiguousMatches &&
                    alreadyPromotedEditor == null &&
                    slot != confirmed.key &&
                    otherEditorsOnOriginalSlot.isEmpty() &&
                    !persistedReplacedOnOriginalSlot &&
                    !slotReboundToOtherRoom &&
                    session.composerSlot == slot
            )
    val promoteTarget =
        when {
            alreadyPromotedOrExisting -> session
            alreadyPromotedEditor != null -> alreadyPromotedEditor
            isUneditedContinuationEditor -> singleOtherEditor
            sessionOwnsSend -> session
            else -> null
        }
    val originSlotToUnbind =
        resolvedOriginSlot?.takeIf { it != confirmed.key } ?: slot.takeIf { it != confirmed.key }
    val originLiveEditors =
        if (originSlotToUnbind != null) {
            val active = activeLiveEditors.filter { it.composerSlot == originSlotToUnbind }
            if (active.isNotEmpty()) {
                active
            } else if (session.composerSlot == originSlotToUnbind) {
                listOf(session)
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
    val originOtherEditorHasContent =
        originLiveEditors.any {
            it !== session &&
                (
                    it.input.isNotEmpty() ||
                        it.draftAttachments.isNotEmpty() ||
                        it.queue != ComposerQueue()
                )
        }
    val originDiskHasContent =
        if (originSlotToUnbind != null && drafts != null) {
            drafts.read(originSlotToUnbind).isNotEmpty() ||
                drafts.readAttachments(originSlotToUnbind).isNotEmpty() ||
                drafts.readQueue(originSlotToUnbind) != ComposerQueue()
        } else {
            false
        }
    val originSlotConsumed =
        when (consumeTarget) {
            is GroupDraftConsumeTarget.Disk -> consumeTarget.slot == originSlotToUnbind
            is GroupDraftConsumeTarget.Live -> consumeTarget.session.composerSlot == originSlotToUnbind
            null -> false
        }
    val originSlotPromoted =
        promoteTarget != null && promoteTarget.composerSlot == originSlotToUnbind
    val originDiskMarker =
        if (originSlotToUnbind != null && drafts != null) drafts.readMarker(originSlotToUnbind) else null
    val originDiskReplaced =
        when {
            originSlotToUnbind == null || drafts == null || !originDiskHasContent || originSlotConsumed -> false
            alreadyPromotedOrExisting || alreadyPromotedEditor != null -> true
            resolvedOriginMarker != null -> originDiskMarker != resolvedOriginMarker
            origin.isResumeAttempt -> true
            else ->
                drafts.read(originSlotToUnbind) != origin.initialInput ||
                    drafts.readAttachments(originSlotToUnbind) != origin.initialAttachments ||
                    drafts.readQueue(originSlotToUnbind) != origin.initialQueue
        }
    val originSlotHasSameBinding =
        originSlotToUnbind != null &&
            isSameGroupSendBinding(roomForDraft(originSlotToUnbind), sourceRoom, confirmed)
    val unbindSlot =
        originSlotToUnbind?.takeIf {
            originSlotHasSameBinding &&
                !ambiguousMatches &&
                (
                    originSlotConsumed ||
                        originSlotPromoted ||
                        (!originOtherEditorHasContent && !originDiskReplaced && !originDiskHasContent)
                )
        }
    val followToConfirmedRoom =
        promoteTarget != null &&
            (currentSession === session || currentSession === promoteTarget)
    return GroupSendSettlementPlan(
        consumeTarget = consumeTarget,
        promoteTarget = promoteTarget,
        unbindSlot = unbindSlot,
        followToConfirmedRoom = followToConfirmedRoom,
    )
}

internal fun settleConfirmedGroupSend(
    slot: String,
    sourceRoom: HostedGroupRoom,
    confirmed: HostedGroupRoom,
    origin: GroupSendDraftSnapshot,
    resolvedOriginMarker: String?,
    resolvedOriginSlot: String? = origin.originDraftSlot ?: slot.takeIf { it != confirmed.key },
    sentText: String,
    session: SessionState,
    files: List<ComposerAttachment>,
    consumeDraft: Boolean,
    newSend: Boolean,
    initialReading: Pair<Long, Int>?,
    appState: ChatState,
    roomForDraft: (String) -> HostedGroupRoom?,
    bindRoom: (String, HostedGroupRoom?) -> Unit,
    finishSend: (String) -> Unit,
    reading: (HostedGroupRoom) -> Pair<Long, Int>?,
    saveReading: (HostedGroupRoom, Long?, Int) -> Unit,
    hasPendingGroupEvent: () -> Boolean,
    persist: () -> Unit,
): GroupSendSettlementPlan {
    val candidateSlots = listOfNotNull(resolvedOriginSlot, "group:${confirmed.key}").distinct()
    val liveEditorsToFlush =
        buildList {
            add(session)
            if (appState.composer !== session && appState.composer.composerSlot in candidateSlots) {
                add(appState.composer)
            }
            appState.sessions.values
                .filter { it !== session && it.composerSlot in candidateSlots }
                .forEach(::add)
        }.distinct()
    liveEditorsToFlush.forEach { it.flushEditorDraft() }
    val plan =
        evaluateGroupSendSettlement(
            slot = slot,
            sourceRoom = sourceRoom,
            confirmed = confirmed,
            origin = origin,
            resolvedOriginMarker = resolvedOriginMarker,
            resolvedOriginSlot = resolvedOriginSlot,
            sentText = sentText,
            sentFiles = files,
            consumeDraft = consumeDraft,
            session = session,
            composer = appState.composer,
            sessions = appState.sessions.values,
            currentSession = appState.current,
            roomForDraft = roomForDraft,
            drafts = appState.drafts,
        )
    when (val consumeTarget = plan.consumeTarget) {
        is GroupDraftConsumeTarget.Live -> {
            val live = consumeTarget.session
            val remainingText = if (live.input.trim() == sentText.trim()) "" else live.input
            check(
                live.saveComposer(
                    live.queue,
                    remainingText,
                    live.draftAttachments - files.toSet(),
                ),
            ) { GROUP_DRAFT_UPDATE_ERROR }
        }
        is GroupDraftConsumeTarget.Disk -> {
            val drafts = appState.drafts
            if (drafts != null) {
                val diskSlot = consumeTarget.slot
                val diskText = drafts.read(diskSlot)
                val diskFiles = drafts.readAttachments(diskSlot)
                val diskQueue = drafts.readQueue(diskSlot)
                val remainingText = if (diskText.trim() == sentText.trim()) "" else diskText
                check(
                    drafts.save(
                        diskSlot,
                        diskQueue,
                        remainingText,
                        diskFiles - files.toSet(),
                    ),
                ) { GROUP_DRAFT_UPDATE_ERROR }
            }
        }
        null -> Unit
    }
    bindRoom(confirmed.key, confirmed)
    val target =
        appState.groupSession(
            roomKey = confirmed.key,
            profile = confirmed.profile,
            promoted = plan.promoteTarget,
        )
    if (plan.followToConfirmedRoom) appState.currentKey = target.key
    finishSend(confirmed.key)
    session.feedback.resolve(SessionIssue.Group)
    target.feedback.resolve(SessionIssue.Group)
    val shouldClearAnchor =
        shouldClearGroupReadingAnchor(
            wasCurrent = plan.followToConfirmedRoom,
            newSend = newSend,
            hasPendingGroupEvent = hasPendingGroupEvent(),
            currentReading = reading(confirmed),
            initialReading = initialReading,
        )
    if (shouldClearAnchor) {
        // Recomposition can replace the list when the reply banner and keyboard close.
        // Clear the previous anchor before that new list takes its initial position.
        saveReading(confirmed, null, 0)
        target.groupSentRevision++
    }
    plan.unbindSlot?.let { bindRoom(it, null) }
    persist()
    return plan
}

internal fun sendHostedGroupMessage(
    scope: CoroutineScope,
    appState: ChatState,
    groups: HostedGroups,
    session: SessionState,
    text: String,
    files: List<ComposerAttachment>,
    consumeDraft: Boolean,
    roomSlot: (SessionState) -> String?,
    hasPendingGroupEvent: () -> Boolean,
    onUnauthorized: (Int) -> Unit,
    persist: () -> Unit,
    finishEdit: (Boolean) -> Unit = {},
): Boolean {
    val slot = roomSlot(session) ?: return false
    val sourceRoom = groups.roomForDraft(slot) ?: return false
    val position = groups.reading(sourceRoom)
    val previous = groups.pending(sourceRoom)
    val newSend = previous == null
    val isResumeAttempt =
        previous != null && previous.consumeDraft == consumeDraft && previous.sameDraft(text, files)
    val attempt = GroupSendAttempt(previous?.takeIf { isResumeAttempt })
    if (session.groupSending || (text.isBlank() && files.isEmpty())) return false
    val origin =
        if (isResumeAttempt) {
            GroupSendDraftSnapshot(
                initialEditorText = null,
                initialInput = "",
                initialAttachments = emptyList(),
                initialQueue = ComposerQueue(),
                initialDraftEditVersion = -1L,
                originDraftMarker = null,
                originDraftSlot = null,
                isResumeAttempt = true,
            )
        } else {
            session.flushEditorDraft()
            val marker = session.ensureDraftMarker()
            GroupSendDraftSnapshot(
                initialEditorText = session.composerEditor.text,
                initialInput = session.input,
                initialAttachments = session.draftAttachments,
                initialQueue = session.queue,
                initialDraftEditVersion = session.draftEditVersion,
                originDraftMarker = marker,
                originDraftSlot = slot,
                isResumeAttempt = false,
            )
        }
    val auth = appState.authGeneration
    session.groupSending = true
    scope.launch {
        var accepted = false
        try {
            val confirmed =
                groups.send(
                    slot,
                    text,
                    files,
                    attempt,
                    consumeDraft = consumeDraft,
                    originDraftMarker = if (isResumeAttempt) null else origin.originDraftMarker,
                    originDraftSlot = if (isResumeAttempt) null else origin.originDraftSlot,
                )
            if (auth != appState.authGeneration || !appState.logged) return@launch
            accepted = true
            val resolvedOriginMarker =
                groups.originDraftMarker(confirmed.key)
                    ?: groups.originDraftMarker(sourceRoom.key)
                    ?: origin.originDraftMarker
            val resolvedOriginSlot =
                groups.originDraftSlot(confirmed.key)
                    ?: groups.originDraftSlot(sourceRoom.key)
                    ?: origin.originDraftSlot
                    ?: slot.takeIf { it != confirmed.key }
            settleConfirmedGroupSend(
                slot = slot,
                sourceRoom = sourceRoom,
                confirmed = confirmed,
                origin = origin,
                resolvedOriginMarker = resolvedOriginMarker,
                resolvedOriginSlot = resolvedOriginSlot,
                sentText = text,
                session = session,
                files = files,
                consumeDraft = consumeDraft,
                newSend = newSend,
                initialReading = position,
                appState = appState,
                roomForDraft = groups::roomForDraft,
                bindRoom = groups::bind,
                finishSend = groups::finishSend,
                reading = groups::reading,
                saveReading = groups::saveReading,
                hasPendingGroupEvent = hasPendingGroupEvent,
                persist = persist,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (auth == appState.authGeneration) {
                if (error is ApiException && error.httpCode == 401) {
                    onUnauthorized(auth)
                } else {
                    session.feedback.report(SessionIssue.Group, attempt.notice(error, files))
                }
            }
        } finally {
            session.groupSending = false
            finishEdit(accepted)
        }
    }
    return true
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

@Composable
internal fun CollaborationOverlaysHost(
    groupState: GroupAndWorkgroupState,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    groups: HostedGroups,
    workgroupStore: WorkgroupDraftStore,
    turnCommands: RootTurnCommands,
    session: SessionState,
    sessionOpener: WorkspaceSessionOpener,
    revealDestinationChat: () -> Unit,
) {
    val api = identity.api
    val appState = identity.state
    val profiles = workspace.profiles
    val workspaces = workspace.workspaces
    val taskAccess = workspace.taskAccess
    val chatContracts = workspace.chatContracts
    val latestIdentity by rememberUpdatedState(identity)
    val latestWorkspace by rememberUpdatedState(workspace)
    val latestTurnCommands by rememberUpdatedState(turnCommands)
    val latestSessionOpener by rememberUpdatedState(sessionOpener)
    val latestRevealDestinationChat by rememberUpdatedState(revealDestinationChat)

    fun canUseCollaboration(target: TaskLocation): Boolean =
        canUseCollaborationTarget(
            minimal = latestIdentity.botPreferences.activeMode == UsageMode.Minimal,
            isCurrentSession = appState.current === session,
            matchesTaskAccess = taskAccess.resolve(target) === session,
            canEdit = latestWorkspace.access.canEditTarget(session),
            stale = session.stale,
            hostedRoomKey = session.hostedRoomKey,
            hasBoundRoom = latestWorkspace.access.roomSlot(session)?.let(groups::roomForDraft) != null,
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
                profiles = profiles,
                store = workgroupStore,
                api = api,
                caches = workspaces,
                access = taskAccess,
                sourceAllowed = { canUseCollaboration(target) },
                sourceRetained = {
                    taskAccess.resolve(target) === session &&
                        workgroupStore.canReviewSource(source)
                },
                supportsFiles = { chatContracts[it] != NativeChatContract.PlainDesktop },
                onSubmit = { delivery, question, files ->
                    val lane = delivery.lane
                    val reviewer = appState.reserveReview(lane)
                    var started = false
                    try {
                        if (reviewer.fitsComposerAttachments(files)) {
                            started =
                                latestTurnCommands.startNative(
                                    s = reviewer,
                                    text = question,
                                    key = lane.submission,
                                    attachments = files,
                                    consumeDraft = false,
                                    reviewDelivery = delivery,
                                    onAdmissionOutcome = { result ->
                                        try {
                                            delivery.acknowledge(result)
                                        } catch (_: Exception) {
                                            // The persisted pending marker remains authoritative on a failed commit.
                                        }
                                    },
                                )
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
                    if (taskAccess.active) latestWorkspace.lifecycle.handle401(target.owner.login)
                },
                onDismiss = groupState::dismissIndependentReview,
                onOpenReviewer = { lane ->
                    val id = lane.session
                    val pending =
                        appState.sessions.values.singleOrNull {
                            it.botProfile == lane.profile &&
                                it.lastCreateKey == lane.submission &&
                                !latestWorkspace.access.isSessionDenied(it)
                        }
                    val opened =
                        when {
                            !canUseCollaboration(target) -> false
                            id != null -> latestSessionOpener.openSession(id = id, profile = lane.profile)
                            pending != null && taskAccess.locate(pending) != null -> {
                                appState.currentKey = pending.key
                                latestRevealDestinationChat()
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
}

@Composable
internal fun WorkgroupInviteHost(
    groupState: GroupAndWorkgroupState,
    meetingController: WorkgroupMeetingController,
    state: ChatState,
    profiles: BotProfileStore,
    access: RootSessionAccessPolicy,
    groups: HostedGroups,
    workgroupStore: WorkgroupDraftStore,
    attachmentStore: ComposerAttachmentStore,
    session: SessionState,
) {
    val palette = LocalPalette.current
    val preferredMember = session.botProfile ?: profiles.directory?.defaultProfile
    val inviteSession = groupState.activeInvite
    if (state.logged && groupState.inviteGroup && inviteSession != null) {
        key(inviteSession) {
            val origin = inviteSession.origin
            val inviteAuth = remember(inviteSession) { state.authGeneration }
            val materialActions =
                rememberWorkgroupMaterialActions(origin, workgroupStore, attachmentStore)
            HostedGroupInvite(
                p = palette,
                groups = groups,
                profile = origin.host,
                draftKey = inviteSession.inviteKey,
                profiles = profiles,
                preferredMember = preferredMember,
                workgroup = groupState.meetingPlan,
                onWorkgroupChange = { plan ->
                    meetingController.updateMeeting(inviteSession, plan)
                },
                onWorkgroupDone = { room, plan ->
                    if (!groupState.meeting.isCurrent(inviteSession)) return@HostedGroupInvite
                    check(!materialActions.busy) { MATERIALS_STILL_LOADING_ERROR }
                    meetingController.prepareMeeting(inviteSession, room, plan)
                },
                materials = {
                    groupState.meetingPlan?.let { plan ->
                        WorkgroupMaterials(
                            origin,
                            groups,
                            attachmentStore,
                            plan,
                            { next -> meetingController.updateMeeting(inviteSession, next) },
                            materialActions,
                            workgroupStore,
                        )
                    }
                },
                canCommitDraft = { nextRoom ->
                    canCommitInviteDraftBinding(
                        meeting = groupState.meeting,
                        inviteSession = inviteSession,
                        logged = state.logged,
                        capturedAuth = inviteAuth,
                        currentAuth = state.authGeneration,
                        currentRoomSlot = access.roomSlot(state.current),
                        nextRoom = nextRoom,
                        canDisplayProfile = access::canDisplayProfile,
                    )
                },
                onDismiss = { groupState.dismissInvite(inviteSession) },
            )
        }
    }
}

@Composable
internal fun GroupRoomSheetSyncEffect(
    groupState: GroupAndWorkgroupState,
    appState: ChatState,
    currentRoom: HostedGroupRoom?,
    groups: HostedGroups,
    canDisplayProfile: (String?) -> Boolean,
) {
    val activeSessionRoomKey = appState.current.hostedRoomKey
    val currentRoomKey = currentRoom?.key
    val canReadCurrentManageRoom =
        appState.logged &&
            currentRoom != null &&
            currentRoom.created &&
            currentRoom.members.isNotEmpty() &&
            canDisplayProfile(currentRoom.profile) &&
            groups.canReadRoom(currentRoom)
    val latestCanDisplayProfile by rememberUpdatedState(canDisplayProfile)
    LaunchedEffect(
        currentRoomKey,
        activeSessionRoomKey,
        groupState.sheets.pendingManageRequest,
        appState.authGeneration,
        canReadCurrentManageRoom,
    ) {
        groupState.syncRoomState(
            currentRoomKey = currentRoomKey,
            activeSessionRoomKey = activeSessionRoomKey,
            authGeneration = appState.authGeneration,
            canDisplayProfile = { latestCanDisplayProfile(it) },
            canReadCurrentRoom = canReadCurrentManageRoom,
        )
    }
}

@Composable
internal fun CurrentGroupRoomSheetsHost(
    groupState: GroupAndWorkgroupState,
    state: ChatState,
    profiles: BotProfileStore,
    access: RootSessionAccessPolicy,
    lifecycle: RootWorkspaceLifecycleOwner,
    groups: HostedGroups,
    groupPeers: GroupPeerCoordinator,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    memberApprovalState: GroupMemberApprovalState,
    openMemberApproval: (HostedGroupMember) -> Unit,
    onNewChat: () -> Unit,
) {
    val palette = LocalPalette.current
    val appState = state
    val canDisplayProfile: (String?) -> Boolean = access::canDisplayProfile
    val latestOnNewChat by rememberUpdatedState(onNewChat)
    val latestLifecycle by rememberUpdatedState(lifecycle)
    if (!appState.logged || currentRoom == null) return

    val groupAuth = appState.authGeneration
    val groupHist = groups.history(currentRoom)
    val groupCaps = groups.manageCapabilities(currentRoom)
    val canReadCurrentRoom =
        currentRoom.created &&
            currentRoom.members.isNotEmpty() &&
            canDisplayProfile(currentRoom.profile) &&
            groups.canReadRoom(currentRoom)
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
            onApprovalRevoked = { memberApprovalState.dismiss() },
        )
    }
    val groupMemberEdit = groups.memberEditState(currentRoom)
    val groupProfileLabels =
        profiles.summaries.mapValues { (name, item) ->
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
            onUnauthorized = { latestLifecycle.handle401(it) },
            onSuccess = onSuccess,
            action = action,
        )

    if (groupState.showMembers && canReadCurrentRoom) {
        HostedGroupMembers(
            p = palette,
            room = currentRoom,
            avatars = profiles.avatars,
            onMember = openMemberApproval,
            peerLinkStatus = groups.peerLinkStatus(currentRoom),
            leadMemberId = groupContext.leadMemberId,
            canManageMembers = groupCaps.canUpdateMembers,
            onManageMembers =
                if (groupCaps.canUpdateMembers) {
                    groupState::openGroupMembersSheet
                } else {
                    null
                },
            hostCapabilitiesNote =
                if (groups.cachedCapabilities(currentRoom.profile)?.supportsCreation == false) {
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
                            groups.renameRoom(currentRoom, newName)
                        }
                    }
                } else {
                    null
                },
            onStop =
                if (manageCaps.canStop) {
                    {
                        runGroupMutation(manageAuth) {
                            groups.stopRoom(currentRoom)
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
                                if (appState.current === session) latestOnNewChat()
                            },
                        ) {
                            groups.disbandRoom(currentRoom)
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
                            groups.continueDiscussion(
                                currentRoom,
                                expectedDiscussionEventId = eventId,
                            )
                        }
                    }
                } else {
                    null
                },
            peerLinkStatus = groups.peerLinkStatus(currentRoom),
            peerRoom = currentRoom,
            peerCoordinator = groupPeers,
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
                            groups.updateMembers(roomTarget, selected, labelsMap)
                        },
                        updateContext = { roomTarget, ctxDraft ->
                            groups.updateContext(roomTarget, ctxDraft, expected = roomTarget.context)
                        },
                    )
                }
            },
            onDismiss = groupState::closeGroupMembersSheet,
            peerLinkStatus = groups.peerLinkStatus(currentRoom),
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
                    groups.updateContext(currentRoom, draft, expected = groupContext)
                }
            },
            onDismiss = groupState::closeGroupContextSheet,
        )
    }

    memberApprovalState.current
        ?.takeIf { memberApprovalState.isActive() && canDisplayProfile(it.member.profile) }
        ?.let { active ->
            MemberApprovalSheet(
                profiles,
                currentRoom,
                active.member,
                active.owner.grant,
                active.allowed,
            ) {
                memberApprovalState.dismiss(active)
            }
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

@Composable
internal fun RootGroupAndWorkgroupOverlaysHost(
    owner: RootGroupWorkgroupOwner,
    identity: AccountIdentityHandle,
    workspace: WorkspaceSessionHandle,
    collaboration: CollaborationStoresHandle,
    turnCommands: RootTurnCommands,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    sessionOpener: WorkspaceSessionOpener,
    onNewChat: () -> Unit,
    revealDestinationChat: () -> Unit,
) {
    CollaborationOverlaysHost(
        groupState = owner.groupState,
        identity = identity,
        workspace = workspace,
        groups = collaboration.groups,
        workgroupStore = collaboration.workgroupStore,
        turnCommands = turnCommands,
        session = session,
        sessionOpener = sessionOpener,
        revealDestinationChat = revealDestinationChat,
    )
    WorkgroupInviteHost(
        groupState = owner.groupState,
        meetingController = owner.meetingController,
        state = identity.state,
        profiles = workspace.profiles,
        access = workspace.access,
        groups = collaboration.groups,
        workgroupStore = collaboration.workgroupStore,
        attachmentStore = collaboration.attachmentStore,
        session = session,
    )
    CurrentGroupRoomSheetsHost(
        groupState = owner.groupState,
        state = identity.state,
        profiles = workspace.profiles,
        access = workspace.access,
        lifecycle = workspace.lifecycle,
        groups = collaboration.groups,
        groupPeers = collaboration.groupPeers,
        session = session,
        currentRoom = currentRoom,
        memberApprovalState = owner.memberApprovalState,
        openMemberApproval = owner.openMemberApproval,
        onNewChat = onNewChat,
    )
}
