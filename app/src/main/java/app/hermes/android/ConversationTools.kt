package app.hermes.android

/** A keyboard prompt may outlive the chat that opened it. Never retarget it or replace an active selection. */
internal class ConversationTranscriptTarget(
    session: SessionState,
    private val roomKey: String?,
    private val canRead: () -> Boolean,
) {
    private val original = TimelineLocation(session.key, null).boundTo(session)

    fun canOpen(
        current: SessionState,
        pending: TranscriptRequest?,
    ): Boolean = pending == null && current.hostedRoomKey == roomKey && original.belongsTo(current) && canRead()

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

internal fun SessionState.allowsTaskTools(): Boolean = !previewUnavailable && !stale && !placeholderSid
