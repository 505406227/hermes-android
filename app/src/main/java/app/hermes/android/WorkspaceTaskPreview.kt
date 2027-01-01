package app.hermes.android

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

/** A directory hint or group action has no private LiveTurn. Reading one never attaches to a session. */
internal class WorkspaceTaskPreview(
    private val read: () -> WorkspaceTaskDetails?,
    private val openSource: () -> Unit,
) {
    private var closed = false

    fun details(): WorkspaceTaskDetails? = if (closed) null else read()

    fun enter(): Boolean {
        if (details() == null) return false
        closed = true
        openSource()
        return true
    }

    fun close() {
        closed = true
    }
}

internal class WorkspaceTaskDetails(
    val source: String,
    val title: String,
    val explanation: String,
    val recent: String?,
    val enterLabel: String,
)

internal fun List<MessageFeedRow>.currentActivityRun(selected: MessageFeedRow): MessageFeedRow? =
    singleOrNull { row ->
        row.activeTurn &&
            row.summary.status != MessageStatus.Waiting &&
            row.key == selected.key &&
            row.profile == selected.profile &&
            row.room?.key == selected.room?.key &&
            row.local === selected.local &&
            row.item.directoryEntry?.sessionId == selected.item.directoryEntry?.sessionId
    }

internal fun MessageFeedRow.activityTarget(access: TaskAccess): InboxTarget? {
    room?.let { return InboxTarget.Group(it) }
    val entry = item.directoryEntry ?: return null
    val owner = profile?.let(access::owner) ?: return null
    return InboxTarget.Directory(entry, owner)
}

internal fun workspaceTaskPreview(
    target: InboxTarget,
    running: Boolean,
    navigation: MobileNavigation,
    state: ChatState,
    access: TaskAccess,
    groups: HostedGroups,
    transcripts: SessionTranscriptCache,
    current: () -> Boolean,
    enter: (InboxTarget) -> Unit,
): WorkspaceTaskPreview? {
    if ((navigation.workspace as? HermesWorkspace.Directory)?.tab != HomeTab.Activity) return null
    val origin = navigation.captureOrigin(state.current)

    fun allowed() = access.active && navigation.isCurrentOrigin(origin, state.current) && current()

    return when (target) {
        is InboxTarget.Prompt -> null // Live cards always use TemporaryTaskSheet.
        is InboxTarget.Directory -> {
            val entry = target.entry
            val owner = target.owner ?: return null
            if (owner.profile != entry.sessionId.sessionProfile()) return null
            val retained = access.captureDirectoryPermission(owner, entry.allKnownKeys())
            WorkspaceTaskPreview(
                read = {
                    val directory = state.directory
                    if (!allowed() ||
                        !retained() ||
                        directory.sessions().singleOrNull { it.sessionId == entry.sessionId } != entry ||
                        !running &&
                        entry.activityIn(directory.activities) != NativeSessionActivity.Waiting
                    ) {
                        null
                    } else {
                        val local = entry.findLocal(state.sessions.values)
                        val latest =
                            local
                                ?.takeIf {
                                    !it.stale &&
                                        !it.previewUnavailable &&
                                        it.hostedRoomKey == null &&
                                        it.historySessionId == entry.storedSessionId.rawSessionId() &&
                                        access.locate(it) != null
                                }?.messages
                                ?.lastVisibleMessage()
                        val cached = transcripts.summaries()[entry.transcriptFingerprint()]
                        entry.previewDetails(owner.profile, running, listOfNotNull(latest, cached).maxByOrNull { it.sentAt })
                    }
                },
                openSource = { enter(target) },
            )
        }
        is InboxTarget.Group -> {
            val room = target.room
            val retained = groups.captureRoomRead(room)
            val pending = groups.pending(room).takeIf { target.pendingSend }
            val active =
                groups
                    .history(room)
                    .activeTasks
                    .takeIf { running }
                    .orEmpty()
            WorkspaceTaskPreview(
                read = {
                    val latest = groups.rooms.singleOrNull { it.key == room.key && it.profile == room.profile }
                    if (!allowed() ||
                        !retained() ||
                        latest == null ||
                        !groups.canReadRoom(latest) ||
                        latest.authorityGateway != room.authorityGateway ||
                        latest.authorityEpoch != room.authorityEpoch ||
                        latest.members != room.members
                    ) {
                        null
                    } else {
                        target
                            .copy(
                                room = latest,
                            ).groupPreviewDetails(groups.history(latest), running, active, pending, groups.pending(latest))
                    }
                },
                openSource = {
                    groups.rooms
                        .singleOrNull { it.key == room.key && it.profile == room.profile }
                        ?.let { enter(target.copy(room = it)) }
                },
            )
        }
    }
}

internal fun DirectorySession.previewDetails(
    profile: String,
    running: Boolean,
    latest: ChatMsg?,
): WorkspaceTaskDetails {
    val facts =
        listOfNotNull(
            "共 $messageCount 条消息".takeIf { messageCount > 0 },
            normalizeEpochMillis(lastActiveAt)?.let { "上次活动 ${resultTime(it)}" },
        ).joinToString(" · ")
    val message = latest?.plainText?.trim()?.ifBlank { "附件消息" }
    val explanation = if (running) "进入原对话可查看最新进度。" else "伙伴正在等待输入。请进入原对话核对具体请求。"
    return WorkspaceTaskDetails(
        source = "$profile · ${title.ifBlank { "未命名对话" }}",
        title = if (running) "任务进行中" else "等待补充信息",
        explanation = listOf(facts, explanation).filter(String::isNotBlank).joinToString("\n"),
        recent = message?.let { "最近一条消息\n${it.previewExcerpt()}" },
        enterLabel = "进入原对话",
    )
}

private fun String.previewExcerpt(): String {
    val text = sanitizeFreeTextHostPaths(trim())
    return if (text.length > 512) text.take(512) + "…" else text
}

/** Recheck the exact task, content and delivery. A replacement in the same room is a new choice. */
internal fun InboxTarget.Group.groupPreviewDetails(
    history: HostedGroupHistory,
    running: Boolean,
    active: Set<GroupMemberTask>,
    original: HostedGroupIntent?,
    pending: HostedGroupIntent?,
): WorkspaceTaskDetails? {
    fun member(id: String) =
        room.members
            .singleOrNull { it.id == id }
            ?.label
            ?.takeIf(String::isNotBlank) ?: id
    val (title, explanation) =
        when {
            pendingSend -> {
                if (original == null || pending == null || pending != original || pending.roomId != room.id || pending.accepted) return null
                val reason =
                    if (pending.delivery == GroupMessageDelivery.Unconfirmed) {
                        "还不能确定消息是否送达。请先在原工作组核对发送结果。"
                    } else {
                        "这条消息尚未发出。进入原工作组后可检查内容和附件。"
                    }
                pending.delivery.label to reason
            }
            action != null -> {
                val selected = history.actions.singleOrNull { it.sameCard(action) } ?: return null
                if (selected != action) return null
                val name = member(selected.memberId)
                when (selected.kind) {
                    "approval" ->
                        "等待审批" to
                            listOfNotNull(
                                name,
                                selected.approval?.safeSummary()?.takeIf(String::isNotBlank),
                                "进入原工作组查看完整请求并决定是否允许。",
                            ).joinToString("\n")
                    "retry" -> "成员任务待重试" to "$name 的任务未完成。进入原工作组后可核对进度并决定是否重试。"
                    "discard" -> "成员任务待确认" to "请在原工作组核对 $name 的任务结果，再决定是否放弃。"
                    else -> return null
                }
            }
            running -> {
                if (!history.working ||
                    history.actions.isNotEmpty() ||
                    active.isNotEmpty() &&
                    active.none(history.activeTasks::contains)
                ) {
                    return null
                }
                val members = history.activeTasks.map { member(it.memberId) }.distinct()
                "工作组进行中" to if (members.isEmpty()) "进入原工作组可查看讨论进度。" else "正在处理 · ${members.joinToString("、")}"
            }
            else -> {
                if (!room.needsAction || history.actions.isNotEmpty()) return null
                "工作组待处理" to "工作组有待处理事项。请进入原工作组核对最新请求。"
            }
        }
    val latest = history.events.lastOrNull { !it.notice && (it.text.isNotBlank() || it.files.isNotEmpty()) }
    val recent =
        latest?.let {
            val author = if (it.mine) "我" else it.author.ifBlank { member(it.memberId) }
            "最近一条群消息 · $author\n${it.text.ifBlank { "附件消息" }.previewExcerpt()}"
        }
    return WorkspaceTaskDetails("${room.profile} · ${room.name}", title, explanation, recent, "进入原工作组")
}

@Composable
internal fun WorkspaceTaskPreviewSheet(
    selection: WorkspaceTaskPreview,
    onDismiss: () -> Unit,
) {
    fun dismiss() {
        selection.close()
        onDismiss()
    }
    key(selection) {
        DisposableEffect(selection) { onDispose { selection.close() } }
        TemporaryTaskFrame(::dismiss) {
            val details = selection.details()
            val styles = MaterialTheme.typography
            if (details == null) {
                SideEffect { selection.close() }
                Text("任务或权限已变化。请重新选择。", style = styles.bodyMedium)
                return@TemporaryTaskFrame
            }
            Text(details.source, style = styles.labelLarge, color = MaterialTheme.colorScheme.primary)
            Text(details.title, style = styles.titleLarge, modifier = Modifier.semantics { heading() })
            Text(details.explanation, style = styles.bodyLarge)
            details.recent?.let { Text(it, style = styles.bodyMedium) }
            HermesButton(details.enterLabel, { if (selection.enter()) onDismiss() }, style = HermesButtonStyle.Tonal)
        }
    }
}

internal fun isActivityPreviewAvailable(
    taskAccessActive: Boolean,
    authGeneration: Int,
    uiAuth: Int,
    directoryVerified: Boolean,
    directoryDenied: Boolean,
    workspace: HermesWorkspace?,
    overlay: NavigationOverlay?,
    reviewActive: Boolean,
    stopRequestActive: Boolean,
    openResultActive: Boolean,
    commandPaletteVisible: Boolean,
): Boolean =
    taskAccessActive &&
        authGeneration == uiAuth &&
        directoryVerified &&
        !directoryDenied &&
        (workspace as? HermesWorkspace.Directory)?.tab == HomeTab.Activity &&
        overlay == null &&
        !reviewActive &&
        !stopRequestActive &&
        !openResultActive &&
        !commandPaletteVisible

internal fun shouldReviewActivityPrompt(
    target: InboxTarget.Prompt,
    thread: SessionState,
    isSessionDenied: (profile: String?, sessionId: String?) -> Boolean,
    canListSessions: (String?) -> Boolean,
): Boolean {
    val live = thread.pendingInboxTurn(isSessionDenied, canListSessions) ?: return false
    return live.startedAt == target.startedAt &&
        live.promptParts.any { it === target.prompt && it.pendingQuestionOrApproval() }
}

internal fun dispatchActivityPreviewEnter(
    source: InboxTarget,
    run: MessageFeedRow?,
    current: () -> Boolean,
    canLeave: () -> Boolean,
    openDirect: (DirectorySession) -> Unit,
    entryMatchesCurrent: (DirectorySession) -> Boolean,
    onRequestPrompt: () -> Unit,
    openRoom: (HostedGroupRoom) -> Unit,
    currentHostedRoomKey: () -> String?,
    onRequestGroupAction: (InboxTarget.Group) -> Unit,
) {
    if (!current() || !canLeave()) return
    when (source) {
        is InboxTarget.Directory -> {
            openDirect(source.entry)
            if (run == null && entryMatchesCurrent(source.entry)) {
                onRequestPrompt()
            }
        }
        is InboxTarget.Group -> {
            openRoom(source.room)
            if (run == null && currentHostedRoomKey() == source.room.key) {
                onRequestGroupAction(source)
            }
        }
        is InboxTarget.Prompt -> Unit
    }
}

internal fun dispatchActivityRunPreview(
    row: MessageFeedRow,
    hasPendingReview: Boolean,
    activityAvailable: Boolean,
    currentFeed: List<MessageFeedRow>,
    snapshotItems: List<CommandCenterItem>,
    taskAccess: TaskAccess,
    onReviewTask: (CommandCenterItem) -> Unit,
    onPreviewTask: (InboxTarget, MessageFeedRow) -> Unit,
    onHint: (String) -> Unit,
): Boolean {
    if (hasPendingReview || !activityAvailable) return false
    val selected = currentFeed.currentActivityRun(row) ?: return false
    val item = snapshotItems.singleOrNull { it.source.matchesRow(selected) }
    if (item != null && (item.source.location != null || item.canStop)) {
        onReviewTask(item)
        return true
    }
    val target = selected.activityTarget(taskAccess)
    if (target != null) {
        onPreviewTask(target, selected)
        return true
    }
    onHint("任务状态已变化。请刷新动态。")
    return false
}

@Stable
internal class RootActivityTaskPreviewOwner(
    private val controller: WorkspaceTaskPreviewController,
    private val uiAuth: Int,
    private val state: ChatState,
    private val profiles: BotProfileStore,
    private val taskAccess: TaskAccess,
    private val navigation: MobileNavigation,
    private val scheduleNavigation: ScheduleNavigation,
    private val parity: ParityRootState,
    private val groups: HostedGroups,
    private val transcripts: SessionTranscriptCache,
    private val inboxState: RootResultAndInboxState,
    private val resultAccess: RootResultAndInboxAccess,
    private val resultCoordinator: RootResultAndInboxCoordinator,
    private val feedController: RootMessageFeedController,
    private val handoffCoordinator: RootForegroundHandoffCoordinator,
    private val currentInbox: () -> List<InboxItem>,
    private val currentFeed: () -> List<MessageFeedRow>,
    private val canListSessions: (String?) -> Boolean,
    private val hasPendingReview: () -> Boolean,
    private val entryMatchesCurrent: (DirectorySession) -> Boolean,
) {
    fun activityAvailable(): Boolean =
        isActivityPreviewAvailable(
            taskAccessActive = taskAccess.active,
            authGeneration = state.authGeneration,
            uiAuth = uiAuth,
            directoryVerified = profiles.directoryVerified,
            directoryDenied = profiles.directoryDenied,
            workspace = navigation.workspace,
            overlay = navigation.overlay,
            reviewActive = parity.review != null,
            stopRequestActive = parity.stopRequest != null,
            openResultActive = inboxState.openResult != null,
            commandPaletteVisible = parity.commandPaletteController.visible,
        )

    fun previewTask(
        target: InboxTarget,
        run: MessageFeedRow? = null,
    ) {
        fun current(): Boolean =
            activityAvailable() &&
                if (run == null) {
                    currentInbox().findExactTarget(target)?.target?.matches(target) == true
                } else {
                    currentFeed().currentActivityRun(run) != null
                }
        if (hasPendingReview() || !current()) return
        if (target is InboxTarget.Prompt) {
            val thread = taskAccess.resolve(target.location, sameTurn = true) ?: return
            if (shouldReviewActivityPrompt(target, thread, taskAccess::sessionHidden, canListSessions)) {
                resultCoordinator.reviewPrompt(target, thread)
            }
            return
        }
        controller.show(
            workspaceTaskPreview(
                target,
                run != null,
                navigation,
                state,
                taskAccess,
                groups,
                transcripts,
                ::current,
            ) { source ->
                dispatchActivityPreviewEnter(
                    source = source,
                    run = run,
                    current = ::current,
                    canLeave = { scheduleNavigation.canLeaveWorkspace() && scheduleNavigation.canLeavePane() },
                    openDirect = feedController.openDirect,
                    entryMatchesCurrent = entryMatchesCurrent,
                    onRequestPrompt = { inboxState.requestPrompt(InboxTarget.Prompt(state.currentKey)) },
                    openRoom = { feedController.openRoom(it) },
                    currentHostedRoomKey = { state.current.hostedRoomKey },
                    onRequestGroupAction = inboxState::requestGroupAction,
                )
            },
        )
    }

    fun previewRun(row: MessageFeedRow) {
        dispatchActivityRunPreview(
            row = row,
            hasPendingReview = hasPendingReview(),
            activityAvailable = activityAvailable(),
            currentFeed = currentFeed(),
            snapshotItems = resultAccess.taskSnapshot.items,
            taskAccess = taskAccess,
            onReviewTask = resultCoordinator::reviewTask,
            onPreviewTask = ::previewTask,
            onHint = { state.hint = it },
        )
    }

    fun openMobileHandoff(item: ForegroundHandoffItem) {
        if (activityAvailable()) {
            handoffCoordinator.navigate(item.subject, item.sessionEpoch, item)
        }
    }
}

internal class WorkspaceTaskPreviewController {
    var active by mutableStateOf<WorkspaceTaskPreview?>(null)
        private set

    val isOpen: Boolean
        get() = active != null

    fun show(preview: WorkspaceTaskPreview?) {
        active = preview
    }

    fun dismiss(expected: WorkspaceTaskPreview) {
        if (active === expected) active = null
    }

    fun clear() {
        active?.close()
        active = null
    }

    fun bindActivityPreview(
        uiAuth: Int,
        state: ChatState,
        profiles: BotProfileStore,
        taskAccess: TaskAccess,
        navigation: MobileNavigation,
        scheduleNavigation: ScheduleNavigation,
        parity: ParityRootState,
        groups: HostedGroups,
        transcripts: SessionTranscriptCache,
        inboxState: RootResultAndInboxState,
        resultAccess: RootResultAndInboxAccess,
        resultCoordinator: RootResultAndInboxCoordinator,
        feedController: RootMessageFeedController,
        handoffCoordinator: RootForegroundHandoffCoordinator,
        currentInbox: () -> List<InboxItem>,
        currentFeed: () -> List<MessageFeedRow>,
        canListSessions: (String?) -> Boolean,
        hasPendingReview: () -> Boolean,
        entryMatchesCurrent: (DirectorySession) -> Boolean,
    ): RootActivityTaskPreviewOwner =
        RootActivityTaskPreviewOwner(
            controller = this,
            uiAuth = uiAuth,
            state = state,
            profiles = profiles,
            taskAccess = taskAccess,
            navigation = navigation,
            scheduleNavigation = scheduleNavigation,
            parity = parity,
            groups = groups,
            transcripts = transcripts,
            inboxState = inboxState,
            resultAccess = resultAccess,
            resultCoordinator = resultCoordinator,
            feedController = feedController,
            handoffCoordinator = handoffCoordinator,
            currentInbox = currentInbox,
            currentFeed = currentFeed,
            canListSessions = canListSessions,
            hasPendingReview = hasPendingReview,
            entryMatchesCurrent = entryMatchesCurrent,
        )

    @Composable
    fun Sheet() {
        val preview = active ?: return
        WorkspaceTaskPreviewSheet(preview) { dismiss(preview) }
    }
}

@Composable
internal fun rememberWorkspaceTaskPreviewController(
    navigation: MobileNavigation,
    workspace: HermesWorkspace?,
    taskAccess: TaskAccess,
): WorkspaceTaskPreviewController =
    remember(navigation, workspace, taskAccess) {
        WorkspaceTaskPreviewController()
    }
