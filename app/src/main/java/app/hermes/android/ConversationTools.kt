package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue

/** A keyboard prompt may outlive the chat that opened it. Never retarget it or replace an active selection. */
internal class ConversationTranscriptTarget(
    session: SessionState,
    private val roomKey: String?,
    private val canRead: () -> Boolean,
) {
    private val original = TimelineLocation(session.key, null).boundTo(session)

    fun matchesSession(current: SessionState): Boolean = current.hostedRoomKey == roomKey && original.belongsTo(current)

    fun canOpen(
        current: SessionState,
        pending: TranscriptRequest?,
    ): Boolean = pending == null && matchesSession(current) && canRead()

    fun open(
        current: SessionState,
        pending: TranscriptRequest?,
        tool: TranscriptTool,
        accept: (TranscriptRequest) -> Unit,
    ): Boolean {
        if (!canOpen(current, pending)) return false
        accept(TranscriptRequest(tool))
        return true
    }
}

internal class TranscriptToolController(
    private val target: ConversationTranscriptTarget?,
    private val currentSession: () -> SessionState,
    private val canRead: () -> Boolean,
    private val sharingProvider: () -> TranscriptSharing? = { null },
    val isAvailable: Boolean = false,
) {
    var request by mutableStateOf<TranscriptRequest?>(null)
        private set

    val isOpen: Boolean
        get() = request != null

    val isShareActive: Boolean
        get() = request?.tool == TranscriptTool.Share

    val sharing: TranscriptSharing?
        get() = sharingProvider()

    fun canOpen(): Boolean = target?.canOpen(currentSession(), request) == true

    fun open(
        tool: TranscriptTool,
        origin: ShareAnchor? = null,
        initialQuery: String = "",
    ): Boolean {
        val activeTarget = target ?: return false
        if (!activeTarget.canOpen(currentSession(), request)) return false
        request = TranscriptRequest(tool = tool, origin = origin, initialQuery = initialQuery)
        return true
    }

    /** Share anchors from an already-verified message row may open directly while read access holds. */
    fun openShare(origin: ShareAnchor? = null): Boolean {
        if (!isAvailable || !canRead() || (target != null && !target.matchesSession(currentSession()))) return false
        request = TranscriptRequest(tool = TranscriptTool.Share, origin = origin)
        return true
    }

    fun openShareFromCommand(
        command: ComposerCommand,
        onUnavailable: () -> Unit,
    ) {
        if (isAvailable && canRead()) {
            command.open { openShare() }
        } else {
            onUnavailable()
        }
    }

    fun exportFromPalette(
        isCurrentSession: Boolean,
        canReadSource: Boolean,
        onReveal: () -> Unit,
        onReject: (String) -> Unit,
    ) {
        if (!isCurrentSession || !isAvailable || !canReadSource || !openShare()) {
            onReject("请先打开有记录的对话。")
        } else {
            onReveal()
        }
    }

    /** Search triggered from a verified timeline or palette query when the current session remains readable. */
    fun openSearchQuery(initialQuery: String): Boolean {
        if (initialQuery.isBlank() ||
            !isAvailable ||
            !canRead() ||
            (target != null && !target.matchesSession(currentSession()))
        ) {
            return false
        }
        request = TranscriptRequest(tool = TranscriptTool.Search, initialQuery = initialQuery)
        return true
    }

    /** Search triggered from a verified timeline callback only while that reading snapshot stays current. */
    fun openSearchQueryIfCurrent(
        query: String,
        timelineReading: TimelineReading,
    ): Boolean = query.isNotBlank() && timelineReading.current() && openSearchQuery(query)

    fun close() {
        request = null
    }
}

/**
 * Lifetime matches the exact 10 conversation/auth/permission keys so any transition resets
 * an open transcript tool immediately.
 */
@Composable
internal fun rememberTranscriptToolController(
    session: SessionState,
    roomKey: String?,
    transcriptBinding: Any?,
    transcriptAuth: Int,
    transcriptAvailable: Boolean,
    currentSession: () -> SessionState,
    canRead: () -> Boolean,
    sharing: TranscriptSharing? = null,
): TranscriptToolController {
    val latestSharing by rememberUpdatedState(sharing)
    return remember(
        session,
        session.historySessionId,
        session.historyEpoch,
        session.accessRevision,
        session.previewUnavailable,
        session.botProfile,
        session.composerSlot,
        roomKey,
        transcriptBinding,
        transcriptAuth,
        transcriptAvailable,
    ) {
        val lockedCanRead = canRead
        val lockedCurrentSession = currentSession
        val available = transcriptAvailable && !session.previewUnavailable
        val target =
            if (available) {
                ConversationTranscriptTarget(session, roomKey, lockedCanRead)
            } else {
                null
            }
        TranscriptToolController(
            target = target,
            currentSession = lockedCurrentSession,
            canRead = lockedCanRead,
            sharingProvider = {
                if (lockedCanRead() && (target == null || target.matchesSession(lockedCurrentSession()))) {
                    latestSharing
                } else {
                    null
                }
            },
            isAvailable = available,
        )
    }
}

internal fun buildConversationActions(
    transcriptAvailable: Boolean,
    editable: Boolean,
    hasBranches: Boolean,
    canInviteGroup: Boolean,
    canViewGroup: Boolean,
    groupManage: HostedGroupManageCapabilities = HostedGroupManageCapabilities(),
    onTranscriptTool: (TranscriptTool) -> Unit,
    onOpenBranches: () -> Unit,
    onInviteGroup: () -> Unit,
    onViewGroup: () -> Unit,
    onOpenGroupManage: () -> Unit = {},
    onReference: (() -> Unit)? = null,
    onReview: (() -> Unit)? = null,
    onDelegate: (() -> Unit)? = null,
): List<ConversationAction> =
    buildList {
        if (transcriptAvailable) {
            add(
                ConversationAction(
                    id = ConversationActionId.Search,
                    onClick = { onTranscriptTool(TranscriptTool.Search) },
                ),
            )
            add(
                ConversationAction(
                    id = ConversationActionId.Share,
                    onClick = { onTranscriptTool(TranscriptTool.Share) },
                ),
            )
        }
        if (editable && onReference != null) {
            add(ConversationAction(id = ConversationActionId.Reference, onClick = onReference))
        }
        if (hasBranches) {
            add(
                ConversationAction(
                    id = ConversationActionId.Branches,
                    onClick = onOpenBranches,
                ),
            )
        }
        if (!canViewGroup && editable) {
            onDelegate?.let {
                add(ConversationAction(ConversationActionId.Delegate, onClick = it))
            }
            onReview?.let {
                add(ConversationAction(ConversationActionId.IndependentReview, onClick = it))
            }
        }
        if (canViewGroup) {
            add(
                ConversationAction(
                    id = ConversationActionId.ViewGroup,
                    onClick = onViewGroup,
                ),
            )
        } else if (canInviteGroup) {
            add(
                ConversationAction(
                    id = ConversationActionId.InviteGroup,
                    onClick = onInviteGroup,
                ),
            )
        }
        if (canViewGroup && groupManage.hasAny) {
            if (groupManage.canRename) {
                add(
                    ConversationAction(
                        id = ConversationActionId.RenameGroup,
                        onClick = onOpenGroupManage,
                    ),
                )
            }
            if (groupManage.canStop) {
                add(
                    ConversationAction(
                        id = ConversationActionId.StopGroup,
                        onClick = onOpenGroupManage,
                    ),
                )
            }
            if (groupManage.canDisband) {
                add(
                    ConversationAction(
                        id = ConversationActionId.DisbandGroup,
                        destructive = true,
                        onClick = onOpenGroupManage,
                    ),
                )
            }
        }
    }

internal fun computeDrawerCounts(
    inboxItems: List<InboxItem>,
    resultEntries: List<TaskResult>,
    cachedJobs: List<ScheduledTask>?,
    schedulesBlocked: Boolean,
    branchCount: Int,
    archivedCount: Int,
): DrawerCounts {
    val activeSchedules =
        if (schedulesBlocked) {
            0
        } else {
            cachedJobs?.count { it.scheduleEnabled && !it.terminal } ?: 0
        }
    return DrawerCounts(
        inboxCount = inboxItems.size,
        unreadResultCount = resultEntries.count { it.unread },
        activeScheduleCount = activeSchedules,
        branchCount = branchCount.coerceAtLeast(0),
        archivedCount = archivedCount.coerceAtLeast(0),
        inboxUrgent = inboxItems.isNotEmpty(),
    )
}

internal fun resolveTranscriptAvailable(
    currentRoom: HostedGroupRoom?,
    showVerifiedHistory: Boolean,
    showSessionHistory: Boolean,
    canDisplayProfile: (String?) -> Boolean,
): Boolean =
    if (currentRoom == null) {
        showVerifiedHistory
    } else {
        showSessionHistory &&
            currentRoom.created &&
            currentRoom.members.isNotEmpty() &&
            canDisplayProfile(currentRoom.profile)
    }

@Composable
internal fun rememberRootTranscriptToolController(
    state: ChatState,
    groups: HostedGroups,
    access: RootSessionAccessPolicy,
    historyLoader: SessionHistoryLoader,
    session: SessionState,
    currentRoom: HostedGroupRoom?,
    currentRoomSlot: String?,
    transcriptAvailable: Boolean,
): TranscriptToolController {
    val transcriptAuth = state.authGeneration
    val transcriptBinding = currentRoomSlot?.let(groups::attachmentScope)
    val transcriptRoomRead = currentRoom?.let(groups::captureRoomRead)
    val lockedBotProfile = session.botProfile
    val lockedComposerSlot = session.composerSlot
    return rememberTranscriptToolController(
        session = session,
        roomKey = currentRoom?.key,
        transcriptBinding = transcriptBinding,
        transcriptAuth = transcriptAuth,
        transcriptAvailable = transcriptAvailable,
        currentSession = { state.current },
        canRead = {
            state.logged &&
                state.authGeneration == transcriptAuth &&
                session.botProfile == lockedBotProfile &&
                session.composerSlot == lockedComposerSlot &&
                access.canDisplayProfile(session.botProfile) &&
                !access.isSessionDenied(session) &&
                access.roomSlot(session)?.let(groups::attachmentScope) == transcriptBinding &&
                if (currentRoom == null) {
                    !historyLoader.crossesForkBoundary(session)
                } else {
                    access.canDisplayProfile(currentRoom.profile) && transcriptRoomRead?.invoke() == true
                }
        },
    )
}

internal fun HostedGroups.manageCapabilitiesIfVisible(
    room: HostedGroupRoom?,
    canDisplayProfile: (String?) -> Boolean,
): HostedGroupManageCapabilities =
    room
        ?.takeIf {
            it.created &&
                it.members.isNotEmpty() &&
                canDisplayProfile(it.profile) &&
                canReadRoom(it)
        }?.let(::manageCapabilities)
        ?: HostedGroupManageCapabilities()

internal fun buildRootStructuredActions(
    target: ActiveChatSessionTarget,
    state: ChatState,
    groups: HostedGroups,
    currentRoomSlot: String? = target.roomSlot,
    roomProfile: String?,
    toolsEditable: Boolean = target.toolsEditable,
    forkContext: String?,
    destination: ReferenceTarget?,
    referenceControls: ConversationReferences,
    transcriptTools: TranscriptToolController,
    forkCoordinator: RootForkAndInquiryCoordinator,
    groupWorkgroup: GroupAndWorkgroupState,
    taskAccess: TaskAccess,
    showMeeting: (WorkgroupOrigin, WorkgroupProposal?) -> Unit,
): List<ConversationAction> {
    val session = target.session
    val currentRoom = target.room
    val minimal = target.minimal
    val canInviteGroup = session === state.composer && currentRoom?.created != true && !session.groupSending
    val canViewGroup = currentRoom?.created == true
    val groupManage = groups.manageCapabilitiesIfVisible(currentRoom, target::canDisplayProfileNow)
    val collaboration = if (!minimal && currentRoom == null && toolsEditable) taskAccess.locate(session) else null
    return buildConversationActions(
        transcriptAvailable = transcriptTools.isAvailable,
        editable = toolsEditable,
        hasBranches = forkContext != null,
        canInviteGroup = canInviteGroup,
        canViewGroup = canViewGroup,
        groupManage = groupManage,
        onTranscriptTool = { tool -> transcriptTools.open(tool) },
        onOpenBranches = forkCoordinator::showForkComparison,
        onInviteGroup = {
            if (target.canOpenManualGroupInviteNow(state, groups)) {
                showMeeting(
                    WorkgroupOrigin(
                        "manual:$currentRoomSlot",
                        roomProfile,
                        excerpt = session.input,
                        localFiles = session.draftAttachments,
                    ),
                    null,
                )
            }
        },
        onViewGroup = groupWorkgroup::openMembers,
        onOpenGroupManage = groupWorkgroup::openGroupManage,
        onReview =
            collaboration?.let { task ->
                {
                    if (!target.isLockedTargetCurrent(groups) || !target.ownsTask(taskAccess, task)) {
                        state.hint = CHANGED_ROUTE_OWNER
                    } else if (reviewSourceKey(task) == null) {
                        state.hint = "请先开始一段对话。评审记录会保存在这里。"
                    } else {
                        groupWorkgroup.openIndependentReview(task)
                    }
                }
            },
        onDelegate =
            collaboration?.let { task ->
                {
                    if (target.isLockedTargetCurrent(groups) && target.ownsTask(taskAccess, task)) {
                        groupWorkgroup.openDelegateDraft(task)
                    } else {
                        state.hint = CHANGED_ROUTE_OWNER
                    }
                }
            },
        onReference =
            if (destination != null && !minimal && session.queue.draftReferences?.valid != false) {
                { referenceControls.show() }
            } else {
                null
            },
    )
}

@Composable
internal fun rememberBotMentionCandidates(
    verifiedRoutes: List<String>,
    summaries: Map<String, BotProfileSummary>,
    currentRoom: HostedGroupRoom?,
): List<BotMentionCandidate> =
    remember(verifiedRoutes, summaries, currentRoom?.members) {
        val seated = currentRoom?.members?.mapTo(mutableSetOf()) { it.profile }.orEmpty()
        verifiedRoutes.map { prof ->
            BotMentionCandidate(
                profile = prof,
                displayName = summaries[prof]?.label?.takeIf(String::isNotBlank) ?: prof,
                isSeatedInGroup = prof in seated,
            )
        }
    }

internal fun SessionState.allowsTaskTools(): Boolean = !previewUnavailable && !stale && !placeholderSid
