package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

internal enum class ConversationTool(
    val label: String,
) {
    Review("双 Bot 独立评审"),
    Templates("任务模板"),
    Calendar("找日历空档"),
    Listen("收听队列"),
}

internal class ConversationTools {
    var open by mutableStateOf<ConversationTool?>(null)
    var templateText by mutableStateOf<String?>(null)
    var calendarQuestion by mutableStateOf<String?>(null)

    fun saveTemplate(text: String) {
        templateText = text
        open = ConversationTool.Templates
    }

    fun openTool(tool: ConversationTool) {
        templateText = null
        calendarQuestion = null
        open = tool
    }

    fun actions(
        editable: Boolean,
        reviewable: Boolean,
    ): List<Pair<String, () -> Unit>> =
        ConversationTool.entries
            .filter {
                when (it) {
                    ConversationTool.Listen -> true
                    ConversationTool.Review -> reviewable
                    else -> editable
                }
            }.map { tool ->
                tool.label to { openTool(tool) }
            }
}

internal fun buildConversationActions(
    transcriptAvailable: Boolean,
    editable: Boolean,
    reviewable: Boolean,
    hasBranches: Boolean,
    canInviteGroup: Boolean,
    canViewGroup: Boolean,
    meetingLabel: String?,
    groupManage: HostedGroupManageCapabilities = HostedGroupManageCapabilities(),
    groupWorking: Boolean = false,
    onTranscriptTool: (TranscriptTool) -> Unit,
    onTool: (ConversationTool) -> Unit,
    onOpenBranches: () -> Unit,
    onInviteGroup: () -> Unit,
    onViewGroup: () -> Unit,
    onPrepareMeeting: () -> Unit,
    onOpenGroupManage: () -> Unit = {},
    onGroupLocation: (() -> Unit)? = null,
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
                    subtitle = "打包问答分享或保存",
                    onClick = { onTranscriptTool(TranscriptTool.Share) },
                ),
            )
        }
        if (editable && onReference != null) {
            add(ConversationAction(id = ConversationActionId.Reference, label = "引用会话", onClick = onReference))
        }
        if (editable) {
            add(
                ConversationAction(
                    id = ConversationActionId.Templates,
                    label = ConversationTool.Templates.label,
                    subtitle = "套用常用模板生成草稿",
                    onClick = { onTool(ConversationTool.Templates) },
                ),
            )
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
        if (!meetingLabel.isNullOrBlank()) {
            add(
                ConversationAction(
                    id = ConversationActionId.PrepareMeeting,
                    label = meetingLabel,
                    subtitle = "安排工作群阶段与分工",
                    onClick = onPrepareMeeting,
                ),
            )
        }
        if (reviewable) {
            add(
                ConversationAction(
                    id = ConversationActionId.Review,
                    label = ConversationTool.Review.label,
                    subtitle = "两位 Bot 独立审阅同一材料",
                    onClick = { onTool(ConversationTool.Review) },
                ),
            )
        }
        if (editable) {
            add(
                ConversationAction(
                    id = ConversationActionId.Calendar,
                    label = ConversationTool.Calendar.label,
                    subtitle = "从本机日历查找可用时段",
                    onClick = { onTool(ConversationTool.Calendar) },
                ),
            )
        }
        if (editable && onGroupLocation != null) {
            add(
                ConversationAction(
                    id = ConversationActionId.GroupLocation,
                    label = "分享位置",
                    subtitle = "预览后将位置文字加入群聊草稿",
                    onClick = onGroupLocation,
                ),
            )
        }
        add(
            ConversationAction(
                id = ConversationActionId.Listen,
                label = ConversationTool.Listen.label,
                subtitle = "查看并播放朗读队列",
                onClick = { onTool(ConversationTool.Listen) },
            ),
        )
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

@Composable
internal fun ConversationToolDialogs(
    tools: ConversationTools,
    state: ChatState,
    session: SessionState,
    room: HostedGroupRoom?,
    profiles: BotProfileStore,
    groups: HostedGroups,
    workgroupStore: WorkgroupDraftStore,
    templates: TaskTemplateStore,
    personalAccess: PersonalSessionAccess,
    blobs: ComposerAttachmentStore,
    api: Api,
    caches: WorkspaceReadStores,
    canDisplay: (String?) -> Boolean,
    canEdit: (SessionState) -> Boolean,
    persist: () -> Unit,
    onSubmitReview: suspend (SessionState, String, String, List<ComposerAttachment>) -> Boolean,
    onOpenReviewer: (String, String?) -> Unit,
    onSendQuestion: (String) -> Unit,
    onUnauthorized: () -> Unit,
) {
    val tool = tools.open ?: return
    val auth = state.authGeneration
    val gateway = api.nativeGateway
    val primary = profiles.directory?.defaultProfile

    fun current() =
        state.logged &&
            state.authGeneration == auth &&
            state.current === session &&
            canEdit(session) &&
            session.allowsTaskTools() &&
            (room?.created != true || groups.rooms.any { it.key == room.key && it.members.isNotEmpty() })

    fun close() {
        tools.open = null
    }

    fun addText(text: String) = current() && session.appendToDraft(text)
    when {
        tool == ConversationTool.Listen -> ListeningQueueDialog(onDismiss = ::close)
        !current() -> return
        tool == ConversationTool.Calendar ->
            CalendarAvailabilityDialog(
                tools.calendarQuestion ?: session.input,
                ::addText,
                ::close,
                tools.calendarQuestion?.let { original ->
                    {
                        if (current() && session.input.trim() == original) {
                            close()
                            onSendQuestion(original)
                        }
                    }
                },
            )
        tool == ConversationTool.Templates -> {
            val createIds = remember { mutableMapOf<String?, String>() }
            TaskTemplateDialog(
                tools.templateText,
                session.input,
                room?.profile ?: session.botProfile,
                room?.key,
                session.historySessionId?.takeIf { room == null }?.let { profileSessionKey(session.botProfile, it) },
                templates,
                profiles,
                blobs,
                canRead = { template ->
                    canDisplay(template.profile) &&
                        template.session !in personalAccess.pending &&
                        (template.room == null || groups.rooms.any { it.key == template.room && it.members.isNotEmpty() })
                },
                onPlace = place@{ selectedBot, text, files ->
                    val route = selectedBot ?: primary ?: return@place false
                    if (!current() ||
                        !canDisplay(route) ||
                        !profiles.directoryVerified ||
                        route in profiles.chatUnavailable ||
                        selectedBot != null &&
                        selectedBot !in profiles.directory?.profiles.orEmpty()
                    ) {
                        return@place false
                    }
                    val target =
                        when {
                            room == null && session.botProfile == route -> session
                            groups.roomForDraft(newComposerSlot(route)) == null -> state.composerFor(route)
                            else -> {
                                val connection = gateway.forSession(route).open()
                                val attached =
                                    try {
                                        attachNative(connection, null, createIds.getOrPut(route, Api::newIdempotencyKey))
                                    } finally {
                                        connection.close()
                                    }
                                if (!current() || !canDisplay(selectedBot)) return@place false
                                state.trackSession(attached.resumeSessionId, route)
                            }
                        }
                    val combined = target.draftAttachments + files
                    if (!canEdit(target) ||
                        !target.fitsComposerAttachments(combined) ||
                        !target.saveComposer(target.queue, appendQueuedText(target.input, text), combined)
                    ) {
                        return@place false
                    }
                    state.currentKey = target.key
                    persist()
                    true
                },
                onDismiss = ::close,
            )
        }
        tool == ConversationTool.Review -> {
            val source = room?.key ?: session.sessionId?.let { "private:" + profileSessionKey(session.botProfile, it) } ?: return
            val material =
                remember(source) {
                    session.input.ifBlank {
                        if (room == null) {
                            session.displayHistory
                                .asReversed()
                                .firstNotNullOfOrNull { it.sessionSearchBody()?.text }
                                .orEmpty()
                        } else {
                            groups
                                .history(room)
                                .events
                                .asReversed()
                                .firstOrNull { it.memberReply || it.mine }
                                ?.let {
                                    it.workgroupReply()?.readableText
                                        ?: it.text
                                }.orEmpty()
                        }
                    }
                }
            IndependentReviewDialog(
                source,
                material,
                profiles,
                workgroupStore,
                api,
                caches,
                onSubmit = submit@{ lane, id, question, files ->
                    val profile = lane.profile
                    val key = lane.submission
                    if (!current() || !canDisplay(profile) || profile !in profiles.directory?.profiles.orEmpty()) return@submit false
                    val target = state.trackSession(id, profile, fromNativeCreate = lane.session == null)
                    target.live?.createKey == key ||
                        (target.nativePending != null && target.lastCreateKey == key) ||
                        onSubmitReview(target, question, key, files)
                },
                onReturn = { addText(it).also { success -> if (success) close() } },
                onUnauthorized = onUnauthorized,
                onDismiss = ::close,
                onOpenReviewer = { profile, id ->
                    if (current() && canDisplay(profile)) {
                        close()
                        onOpenReviewer(id, profile)
                    }
                },
            )
        }
    }
}
