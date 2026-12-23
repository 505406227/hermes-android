package app.hermes.android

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
                    label = TranscriptTool.Search.label,
                    onClick = { onTranscriptTool(TranscriptTool.Search) },
                ),
            )
            add(
                ConversationAction(
                    id = ConversationActionId.Share,
                    label = TranscriptTool.Share.label,
                    onClick = { onTranscriptTool(TranscriptTool.Share) },
                ),
            )
        }
        if (editable && onReference != null) {
            add(ConversationAction(id = ConversationActionId.Reference, label = "引用会话", onClick = onReference))
        }
        if (hasBranches) {
            add(
                ConversationAction(
                    id = ConversationActionId.Branches,
                    label = "分支对照",
                    onClick = onOpenBranches,
                ),
            )
        }
        if (!canViewGroup && editable) {
            onDelegate?.let {
                add(ConversationAction(ConversationActionId.Delegate, "请求委派", "交给子 Agent，先填写草稿", onClick = it))
            }
            onReview?.let {
                add(ConversationAction(ConversationActionId.IndependentReview, "独立评审", "让两位 Bot 分别给出意见", onClick = it))
            }
        }
        if (canViewGroup) {
            add(
                ConversationAction(
                    id = ConversationActionId.ViewGroup,
                    label = "查看群成员",
                    onClick = onViewGroup,
                ),
            )
        } else if (canInviteGroup) {
            add(
                ConversationAction(
                    id = ConversationActionId.InviteGroup,
                    label = "邀请 Bot 加入群聊",
                    onClick = onInviteGroup,
                ),
            )
        }
        if (canViewGroup && groupManage.hasAny) {
            if (groupManage.canRename) {
                add(
                    ConversationAction(
                        id = ConversationActionId.RenameGroup,
                        label = "重命名群聊",
                        onClick = onOpenGroupManage,
                    ),
                )
            }
            if (groupManage.canStop) {
                add(
                    ConversationAction(
                        id = ConversationActionId.StopGroup,
                        label = "停止整群工作",
                        onClick = onOpenGroupManage,
                    ),
                )
            }
            if (groupManage.canDisband) {
                add(
                    ConversationAction(
                        id = ConversationActionId.DisbandGroup,
                        label = "解散群聊",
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
