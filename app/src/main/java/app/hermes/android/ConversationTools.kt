package app.hermes.android

internal fun buildConversationActions(
    transcriptAvailable: Boolean,
    editable: Boolean,
    hasBranches: Boolean,
    canInviteGroup: Boolean,
    canViewGroup: Boolean,
    groupManage: HostedGroupManageCapabilities = HostedGroupManageCapabilities(),
    groupWorking: Boolean = false,
    onTranscriptTool: (TranscriptTool) -> Unit,
    onOpenBranches: () -> Unit,
    onInviteGroup: () -> Unit,
    onViewGroup: () -> Unit,
    onOpenGroupManage: () -> Unit = {},
    onReference: (() -> Unit)? = null,
): List<ConversationAction> =
    buildList {
        if (transcriptAvailable) {
            add(
                ConversationAction(
                    id = ConversationActionId.Search,
                    label = TranscriptTool.Search.label,
                    subtitle = "定位关键词与上下文",
                    onClick = { onTranscriptTool(TranscriptTool.Search) },
                ),
            )
            add(
                ConversationAction(
                    id = ConversationActionId.Share,
                    label = TranscriptTool.Share.label,
                    subtitle = "选择消息并分享",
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
                    subtitle = "对比分支回复并带回原对话",
                    onClick = onOpenBranches,
                ),
            )
        }
        if (canViewGroup) {
            add(
                ConversationAction(
                    id = ConversationActionId.ViewGroup,
                    label = "查看群成员",
                    subtitle = "成员名单、角色与群内审批",
                    onClick = onViewGroup,
                ),
            )
        } else if (canInviteGroup) {
            add(
                ConversationAction(
                    id = ConversationActionId.InviteGroup,
                    label = "邀请 Bot 加入群聊",
                    subtitle = "拉入多位 Bot 一起讨论",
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
                        subtitle = "修改当前群聊名称",
                        onClick = onOpenGroupManage,
                    ),
                )
            }
            if (groupManage.canStop) {
                add(
                    ConversationAction(
                        id = ConversationActionId.StopGroup,
                        label = "停止整群工作",
                        subtitle = if (groupWorking) "中断正在运行的群成员工作" else "停止本群进行中的成员任务",
                        onClick = onOpenGroupManage,
                    ),
                )
            }
            if (groupManage.canDisband) {
                add(
                    ConversationAction(
                        id = ConversationActionId.DisbandGroup,
                        label = "解散群聊",
                        subtitle = "结束此群聊，无法一键恢复",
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
