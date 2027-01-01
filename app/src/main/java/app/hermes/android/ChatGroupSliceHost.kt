package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException

internal fun buildGroupKeepAction(
    target: ActiveChatSessionTarget,
    groups: HostedGroups,
    mayRead: Boolean,
    canReadRoom: Boolean,
    state: ChatState,
    room: HostedGroupRoom,
    accountLibrary: AccountLibrary,
): ((HostedGroupEvent, HostedGroupFile?) -> Unit)? =
    if (mayRead && canReadRoom && !target.minimal) {
        { event, file ->
            if (target.isCurrent() &&
                target.canReadRoomNow(groups, room) &&
                !accountLibrary.keepGroup(room, event, file)
            ) {
                state.hint = "暂时无法保留，请回到原消息重试"
            }
        }
    } else {
        null
    }

internal fun buildGroupOpenEventAction(
    target: ActiveChatSessionTarget,
    groups: HostedGroups,
    openGroup: (HostedGroupRoom) -> Unit,
    inboxState: RootResultAndInboxState,
    state: ChatState,
): (HostedGroupRoom, String) -> Unit =
    openEvent@{ source, eventId ->
        if (!target.isCurrent()) return@openEvent
        if (target.canDisplayProfileNow(source.profile) &&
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
    target: ActiveChatSessionTarget,
    handle401: (Int) -> Unit,
): (suspend (String) -> Result<Unit>)? =
    if (canReadRoom && groups.manageCapabilities(room).canContinue) {
        continueAction@{ eventId ->
            if (!target.isAuthCurrent()) {
                return@continueAction Result.failure(ApiException("登录状态已变化", 401))
            }
            if (!target.canReadRoomNow(groups, room)) {
                return@continueAction Result.failure(ApiException("来源群已不可访问", 403))
            }
            executeGroupContinueDiscussion(
                eventId = eventId,
                continueCall = { expectedId ->
                    groups.continueDiscussion(
                        room,
                        expectedDiscussionEventId = expectedId,
                    )
                },
                isAuthCurrent = target::isAuthCurrent,
                onUnauthorized = { handle401(target.capturedAuth) },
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
    target: ActiveChatSessionTarget,
    primaryBot: String?,
    workgroupStore: WorkgroupDraftStore,
    attachmentStore: ComposerAttachmentStore,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal) -> Unit,
): ((ChatMsg, WorkgroupProposal) -> Unit)? =
    if (target.room == null &&
        (target.session.botProfile == null || target.session.botProfile == primaryBot)
    ) {
        { message, plan ->
            if (target.isCurrentUnforked(requirePrivateRoom = true) &&
                target.canDisplayProfileNow(target.session.botProfile) &&
                (target.session.botProfile == null || target.session.botProfile == primaryBot)
            ) {
                showMeeting(
                    resolvePrivateWorkgroupOrigin(
                        workgroupStore = workgroupStore,
                        attachmentStore = attachmentStore,
                        session = target.session,
                        primaryBot = primaryBot,
                        message = message,
                    ),
                    plan,
                )
            }
        }
    } else {
        null
    }

internal fun buildGroupTimelineSlot(
    target: ActiveChatSessionTarget,
    p: Palette,
    groups: HostedGroups,
    workgroupStore: WorkgroupDraftStore,
    markers: MessageReadState,
    mayRead: Boolean,
    sharing: TranscriptSharing?,
    state: ChatState,
    accountLibrary: AccountLibrary,
    inboxState: RootResultAndInboxState,
    profiles: BotProfileStore,
    openGroup: (HostedGroupRoom) -> Unit,
    openMemberApproval: (HostedGroupMember) -> Unit,
    sendGroup: (SessionState, String, List<ComposerAttachment>, Boolean) -> Unit,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal) -> Unit,
    handle401: (Int) -> Unit,
): (@Composable (Modifier) -> Unit)? =
    target.room
        ?.takeIf { target.canReadRoomNow(groups, it) }
        ?.let { room ->
            val session = target.session
            { area ->
                val canReadRoom = target.canReadRoomNow(groups, room)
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
                            target = target,
                            groups = groups,
                            mayRead = mayRead,
                            canReadRoom = canReadRoom,
                            state = state,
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
                            target = target,
                            groups = groups,
                            openGroup = openGroup,
                            inboxState = inboxState,
                            state = state,
                        ),
                    avatars = profiles.avatars,
                    onMemberApproval = openMemberApproval,
                    onMention = { mention ->
                        if (target.canReadRoomNow(groups, room) &&
                            target.canWriteNow(requireChatPermission = false)
                        ) {
                            session.input = groupMentionText(session.input, mention)
                        }
                    },
                    onPrepareAssignment = { text ->
                        target.canReadRoomNow(groups, room) &&
                            target.canWriteNow(requireChatPermission = false) &&
                            session.appendToDraft(text)
                    },
                    input = session.input,
                    sending = session.groupSending,
                    sentRevision = session.groupSentRevision,
                    canFollowUp = canReadRoom && target.canEditTargetNow(session),
                    onWorkgroupProposal = { event, plan ->
                        if (target.isCurrent() && target.canReadRoomNow(groups, room)) {
                            showMeeting(
                                buildGroupWorkgroupProposalOrigin(
                                    workgroupStore = workgroupStore,
                                    room = room,
                                    event = event,
                                    plan = plan,
                                ),
                                plan,
                            )
                        }
                    },
                    onResumeSend = { intent ->
                        if (target.canReadRoomNow(groups, room) &&
                            target.canWriteNow(requireChatPermission = false)
                        ) {
                            sendGroup(
                                session,
                                intent.text,
                                intent.files,
                                intent.consumeDraft,
                            )
                        }
                    },
                    boundedState = groupBoundedStateOrNull(canReadRoom, groups, room),
                    onContinueDiscussion =
                        buildGroupContinueDiscussionAction(
                            canReadRoom = canReadRoom,
                            groups = groups,
                            room = room,
                            target = target,
                            handle401 = handle401,
                        ),
                )
            }
        }

internal fun buildChatGroupSlice(
    target: ActiveChatSessionTarget,
    transcriptAvailable: Boolean,
    p: Palette,
    groups: HostedGroups,
    workgroupStore: WorkgroupDraftStore,
    attachmentStore: ComposerAttachmentStore,
    markers: MessageReadState,
    mayRead: Boolean,
    sharing: TranscriptSharing?,
    state: ChatState,
    accountLibrary: AccountLibrary,
    inboxState: RootResultAndInboxState,
    profiles: BotProfileStore,
    primaryBot: String?,
    openGroup: (HostedGroupRoom) -> Unit,
    openMemberApproval: (HostedGroupMember) -> Unit,
    sendGroup: (SessionState, String, List<ComposerAttachment>, Boolean) -> Unit,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal) -> Unit,
    handle401: (Int) -> Unit,
): ChatGroupSlice =
    ChatGroupSlice(
        locationSharingRoom = target.room,
        groupHistory = target.room?.takeIf { transcriptAvailable }?.let(groups::history),
        groupTimeline =
            buildGroupTimelineSlot(
                target = target,
                p = p,
                groups = groups,
                workgroupStore = workgroupStore,
                markers = markers,
                mayRead = mayRead,
                sharing = sharing,
                state = state,
                accountLibrary = accountLibrary,
                inboxState = inboxState,
                profiles = profiles,
                openGroup = openGroup,
                openMemberApproval = openMemberApproval,
                sendGroup = sendGroup,
                showMeeting = showMeeting,
                handle401 = handle401,
            ),
        onRevealGroupEvent = { eventId ->
            target.room
                ?.takeIf { target.isCurrent() && target.canReadRoomNow(groups, it) }
                ?.let { room ->
                    inboxState.requestGroupEvent(GroupEventLocation(room.key, eventId))
                }
        },
        onWorkgroupProposal =
            buildPrivateWorkgroupProposalAction(
                target = target,
                primaryBot = primaryBot,
                workgroupStore = workgroupStore,
                attachmentStore = attachmentStore,
                showMeeting = showMeeting,
            ),
    )
