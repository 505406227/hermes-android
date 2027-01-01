package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException

internal fun buildGroupKeepAction(
    mayRead: Boolean,
    canReadRoom: Boolean,
    minimal: Boolean,
    state: ChatState,
    session: SessionState,
    room: HostedGroupRoom,
    accountLibrary: AccountLibrary,
): ((HostedGroupEvent, HostedGroupFile?) -> Unit)? =
    if (mayRead && canReadRoom && !minimal) {
        { event, file ->
            if (state.current === session &&
                !accountLibrary.keepGroup(room, event, file)
            ) {
                state.hint = "暂时无法保留，请回到原消息重试"
            }
        }
    } else {
        null
    }

internal fun buildGroupOpenEventAction(
    groups: HostedGroups,
    canDisplayProfile: (String?) -> Boolean,
    openGroup: (HostedGroupRoom) -> Unit,
    inboxState: RootResultAndInboxState,
    state: ChatState,
): (HostedGroupRoom, String) -> Unit =
    { source, eventId ->
        if (canDisplayProfile(source.profile) &&
            groups.rooms.any { it.key == source.key }
        ) {
            openGroup(source)
            inboxState.requestGroupEvent(GroupEventLocation(source.key, eventId))
        } else {
            state.hint = "来源群已不可访问"
        }
    }

internal fun buildGroupWorkgroupProposalOrigin(
    workgroupStore: WorkgroupDraftStore,
    room: HostedGroupRoom,
    event: HostedGroupEvent,
    plan: WorkgroupProposal,
): WorkgroupOrigin =
    WorkgroupOrigin(
        workgroupStore.proposalSource(room, event.id, plan),
        room.profile,
        room,
        event,
        excerpt = event.workgroupReply()?.readableText.orEmpty(),
    )

internal fun groupBoundedStateOrNull(
    canReadRoom: Boolean,
    groups: HostedGroups,
    room: HostedGroupRoom,
): HostedGroupBoundedState? = if (canReadRoom) groups.history(room).boundedState else null

internal suspend fun executeGroupContinueDiscussion(
    eventId: String,
    continueCall: suspend (String) -> Unit,
    isAuthCurrent: () -> Boolean,
    onUnauthorized: () -> Unit,
): Result<Unit> {
    if (!isAuthCurrent()) {
        return Result.failure(ApiException("登录状态已变化", 401))
    }
    return try {
        continueCall(eventId)
        if (!isAuthCurrent()) {
            Result.failure(ApiException("登录状态已变化", 401))
        } else {
            Result.success(Unit)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (error is ApiException && error.httpCode == 401) {
            onUnauthorized()
        }
        Result.failure(error)
    }
}

internal fun buildGroupContinueDiscussionAction(
    canReadRoom: Boolean,
    groups: HostedGroups,
    room: HostedGroupRoom,
    state: ChatState,
    uiAuth: Int,
    handle401: (Int) -> Unit,
): (suspend (String) -> Result<Unit>)? =
    if (canReadRoom && groups.manageCapabilities(room).canContinue) {
        { eventId ->
            executeGroupContinueDiscussion(
                eventId = eventId,
                continueCall = { expectedId ->
                    groups.continueDiscussion(
                        room,
                        expectedDiscussionEventId = expectedId,
                    )
                },
                isAuthCurrent = { state.logged && state.authGeneration == uiAuth },
                onUnauthorized = { handle401(uiAuth) },
            )
        }
    } else {
        null
    }

internal fun resolvePrivateWorkgroupOrigin(
    workgroupStore: WorkgroupDraftStore,
    attachmentStore: ComposerAttachmentStore,
    session: SessionState,
    primaryBot: String?,
    message: ChatMsg,
): WorkgroupOrigin {
    val source = workgroupStore.sourceFor(session, message)
    val originals = workgroupStore.originals(source)
    val readable = originals.filter(attachmentStore::hasFile)
    val messages = session.displayHistory
    val at = messages.indexOf(message)
    val user = if (at > 0) messages.take(at).lastOrNull { it.role == "user" } else null
    return WorkgroupOrigin(
        source,
        primaryBot,
        excerpt =
            message
                .workgroupMessageAction()
                ?.displayed
                ?.plainText
                .orEmpty(),
        fileNames =
            (
                user?.attachmentNames.orEmpty() +
                    originals.map { it.name }
            ).distinct() -
                readable.map { it.name }.toSet(),
        localFiles = readable,
    )
}

internal fun buildPrivateWorkgroupProposalAction(
    currentRoom: HostedGroupRoom?,
    session: SessionState,
    primaryBot: String?,
    workgroupStore: WorkgroupDraftStore,
    attachmentStore: ComposerAttachmentStore,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal) -> Unit,
): ((ChatMsg, WorkgroupProposal) -> Unit)? =
    if (currentRoom == null && (session.botProfile == null || session.botProfile == primaryBot)) {
        { message, plan ->
            showMeeting(
                resolvePrivateWorkgroupOrigin(
                    workgroupStore = workgroupStore,
                    attachmentStore = attachmentStore,
                    session = session,
                    primaryBot = primaryBot,
                    message = message,
                ),
                plan,
            )
        }
    } else {
        null
    }

internal fun buildGroupTimelineSlot(
    currentRoom: HostedGroupRoom?,
    p: Palette,
    groups: HostedGroups,
    workgroupStore: WorkgroupDraftStore,
    markers: MessageReadState,
    mayRead: Boolean,
    minimal: Boolean,
    sharing: TranscriptSharing?,
    state: ChatState,
    session: SessionState,
    accountLibrary: AccountLibrary,
    inboxState: RootResultAndInboxState,
    profiles: BotProfileStore,
    uiAuth: Int,
    canDisplayProfile: (String?) -> Boolean,
    canEditTarget: (SessionState) -> Boolean,
    openGroup: (HostedGroupRoom) -> Unit,
    openMemberApproval: (HostedGroupMember) -> Unit,
    sendGroup: (SessionState, String, List<ComposerAttachment>, Boolean) -> Boolean,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal) -> Unit,
    handle401: (Int) -> Unit,
): (@Composable (Modifier) -> Unit)? =
    currentRoom
        ?.takeIf { canDisplayProfile(it.profile) && groups.canReadRoom(it) }
        ?.let { room ->
            { area ->
                val canReadRoom = canDisplayProfile(room.profile) && groups.canReadRoom(room)
                HostedGroupTimeline(
                    p,
                    groups,
                    room,
                    area,
                    workgroupStore = workgroupStore.takeIf { canReadRoom },
                    readState = markers.takeIf { mayRead && canReadRoom },
                    onShare = sharing?.open,
                    onKeep =
                        buildGroupKeepAction(
                            mayRead = mayRead,
                            canReadRoom = canReadRoom,
                            minimal = minimal,
                            state = state,
                            session = session,
                            room = room,
                            accountLibrary = accountLibrary,
                        ),
                    requestedAction =
                        inboxState.requestedGroupAction?.takeIf {
                            it.room.key == room.key
                        },
                    onActionRevealed = { inboxState.clearGroupAction() },
                    requestedEvent =
                        inboxState.requestedGroupEvent?.takeIf {
                            it.roomKey == room.key
                        },
                    onEventRevealed = { inboxState.clearGroupEvent() },
                    onOpenEvent =
                        buildGroupOpenEventAction(
                            groups = groups,
                            canDisplayProfile = canDisplayProfile,
                            openGroup = openGroup,
                            inboxState = inboxState,
                            state = state,
                        ),
                    avatars = profiles.avatars,
                    onMemberApproval = openMemberApproval,
                    onMention = {
                        session.input = groupMentionText(session.input, it)
                    },
                    onPrepareAssignment = { text ->
                        canEditTarget(session) &&
                            session.appendToDraft(text)
                    },
                    input = session.input,
                    sending = session.groupSending,
                    sentRevision = session.groupSentRevision,
                    canFollowUp = canReadRoom && canEditTarget(session),
                    onWorkgroupProposal = { event, plan ->
                        showMeeting(
                            buildGroupWorkgroupProposalOrigin(
                                workgroupStore = workgroupStore,
                                room = room,
                                event = event,
                                plan = plan,
                            ),
                            plan,
                        )
                    },
                    onResumeSend = { intent ->
                        sendGroup(
                            session,
                            intent.text,
                            intent.files,
                            intent.consumeDraft,
                        )
                    },
                    boundedState = groupBoundedStateOrNull(canReadRoom, groups, room),
                    onContinueDiscussion =
                        buildGroupContinueDiscussionAction(
                            canReadRoom = canReadRoom,
                            groups = groups,
                            room = room,
                            state = state,
                            uiAuth = uiAuth,
                            handle401 = handle401,
                        ),
                )
            }
        }
