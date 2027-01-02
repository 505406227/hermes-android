package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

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
