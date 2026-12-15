package app.hermes.android

import android.graphics.Bitmap
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val trailingGroupMention = Regex("(?:^|\\s)@([^\\s@]*)$")

internal fun groupMentionText(
    text: String,
    handle: String,
): String {
    val partial = trailingGroupMention.find(text)
    if (partial != null) return text.substringBeforeLast('@') + "@$handle "
    return text + (if (text.isNotEmpty() && !text.last().isWhitespace()) " " else "") + "@$handle "
}

internal fun shouldShowGroupPurposeBar(context: HostedGroupRoomContext?): Boolean = context?.purpose?.trim()?.isNotEmpty() == true

internal fun shouldShowBoundedContinueBar(
    boundedState: HostedGroupBoundedState?,
    hasContinueHandler: Boolean,
    driver: Boolean,
    working: Boolean,
    snapshotConsistent: Boolean = true,
): Boolean =
    boundedState != null &&
        boundedState.canContinue &&
        boundedState.discussionEventId.isNotBlank() &&
        hasContinueHandler &&
        driver &&
        !working &&
        snapshotConsistent

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HostedGroupTimeline(
    p: Palette,
    groups: HostedGroups,
    room: HostedGroupRoom,
    modifier: Modifier = Modifier,
    onMention: (String) -> Unit = {},
    input: String = "",
    sentRevision: Int = 0,
    sending: Boolean = false,
    canFollowUp: Boolean = false,
    onResumeSend: (HostedGroupIntent) -> Unit = {},
    onWorkgroupProposal: ((HostedGroupEvent, WorkgroupProposal) -> Unit)? = null,
    avatars: Map<String, Bitmap> = emptyMap(),
    onMemberApproval: ((HostedGroupMember) -> Unit)? = null,
    readState: MessageReadState? = null,
    requestedAction: InboxTarget.Group? = null,
    onActionRevealed: () -> Unit = {},
    workgroupStore: WorkgroupDraftStore? = null,
    requestedEvent: GroupEventLocation? = null,
    onEventRevealed: () -> Unit = {},
    onOpenEvent: (HostedGroupRoom, String) -> Unit = { _, _ -> },
    onPrepareAssignment: ((String) -> Boolean)? = null,
    roomContext: HostedGroupRoomContext? = null,
    canEditContext: Boolean = false,
    onEditContext: (() -> Unit)? = null,
    boundedState: HostedGroupBoundedState? = null,
    onContinueDiscussion: (suspend (String) -> Result<Unit>)? = null,
    onKeep: ((HostedGroupEvent, HostedGroupFile?) -> Unit)? = null,
    onShare: ((ShareAnchor) -> Unit)? = null,
) {
    key(groups, room.key) {
        val owner = LocalActivity.current as? LifecycleOwner
        val scope = rememberCoroutineScope()
        var syncError by remember { mutableStateOf<String?>(null) }
        var synced by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var continuing by remember { mutableStateOf(false) }
        var continueError by remember(boundedState?.discussionEventId) { mutableStateOf<String?>(null) }
        var purposeExpanded by rememberSaveable(room.key) { mutableStateOf(false) }
        var discard by remember { mutableStateOf<HostedGroupAction?>(null) }
        val download = rememberGroupDownload(groups, room) { status = it }
        val history = groups.history(room)
        val projectRoom = workgroupStore?.takeIf { groups.rooms.any { it.key == room.key } }?.projectStage(room)
        val decisions =
            remember(workgroupStore, projectRoom?.room?.key, workgroupStore?.decisionRevision) {
                if (projectRoom == null) emptyList() else workgroupStore.decisions(room)
            }
        var timelineOpen by rememberSaveable { mutableStateOf(false) }
        var editingEventId by rememberSaveable { mutableStateOf<String?>(null) }
        val pending = groups.pending(room)
        var recovered by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(pending?.id, pending?.accepted, sending) {
            if (pending?.accepted == true && !sending && recovered != pending.id) {
                recovered = pending.id
                onResumeSend(pending)
            }
        }
        LaunchedEffect(owner, room.created) {
            if (room.created) {
                suspend fun follow() {
                    try {
                        groups.follow(room) { error ->
                            syncError = error
                            synced = error == null
                        }
                    } finally {
                        synced = false
                    }
                }
                if (owner == null) follow() else owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { follow() }
            }
        }

        fun runAction(block: suspend () -> Unit) {
            if (busy) return
            busy = true
            scope.launch {
                try {
                    block()
                    status = null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    status = failure.message ?: "操作未完成"
                } finally {
                    busy = false
                }
            }
        }

        fun chooseTopic(row: HostedGroupEvent?) {
            if (sending || !canFollowUp) return
            try {
                groups.setFollowUp(room, row)
                status = null
            } catch (failure: Exception) {
                status = failure.message ?: "未能更改跟进目标"
            }
        }
        val scheme = MaterialTheme.colorScheme
        val typography = MaterialTheme.typography
        Column(modifier.fillMaxWidth()) {
            if (!room.created) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val heroShape = RoundedCornerShape(24.dp)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(heroShape)
                            .background(scheme.surfaceContainerLow, heroShape)
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(scheme.secondaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_group),
                                contentDescription = null,
                                modifier = Modifier.size(24.dp),
                                tint = scheme.onSecondaryContainer,
                            )
                        }
                        Text(
                            room.members.joinToString("、") { it.label },
                            color = scheme.onSurface,
                            style = typography.titleLargeEmphasized,
                        )
                        Text(
                            "发出第一条消息后创建群聊",
                            color = scheme.onSurfaceVariant,
                            style = typography.bodyMedium,
                        )
                    }
                }
            } else {
                val visibleContext = roomContext?.takeIf { groups.canReadRoom(room) }
                if (visibleContext != null && shouldShowGroupPurposeBar(visibleContext)) {
                    GroupPurposeBar(
                        context = visibleContext,
                        expanded = purposeExpanded,
                        onToggle = { purposeExpanded = !purposeExpanded },
                        canEdit = canEditContext && onEditContext != null,
                        onEdit = onEditContext,
                    )
                }
                if (projectRoom != null) {
                    FilledTonalButton(
                        onClick = { timelineOpen = true },
                        shapes = ButtonDefaults.shapes(),
                        colors =
                            ButtonDefaults.filledTonalButtonColors(
                                containerColor = scheme.secondaryContainer,
                                contentColor = scheme.onSecondaryContainer,
                            ),
                        modifier = Modifier.padding(vertical = 4.dp).heightIn(min = 48.dp),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_workgroup),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("项目决策时间线", style = typography.labelLarge)
                    }
                }
                GroupMessageList(
                    p,
                    groups,
                    room,
                    history,
                    Modifier.weight(1f),
                    avatars,
                    onMention,
                    onMemberApproval,
                    download.takeIf { groups.supports(room.profile, "groups.attachment.download") && history.driver },
                    onWorkgroupProposal,
                    onKeep = onKeep,
                    onShare = onShare,
                    decisionIds = remember(decisions) { decisions.mapTo(mutableSetOf()) { it.eventId } },
                    onDecision = if (projectRoom != null) { id -> editingEventId = id } else null,
                    onFollowUp = if (canFollowUp && !sending && pending == null) ::chooseTopic else null,
                    onOpenTopic = { id -> onOpenEvent(room, id) },
                    requestedEvent = requestedEvent,
                    sentRevision = sentRevision,
                    canMarkRead = readState != null,
                    synced = synced,
                    onCancelLocation = onEventRevealed,
                    onLocated = { found ->
                        if (!found) status = "未能定位到来源消息"
                        onEventRevealed()
                    },
                )
                when {
                    synced && !history.warmOnly && !history.hasMore && !history.driver ->
                        Box(Modifier.padding(vertical = 4.dp)) {
                            HermesTonalBadge(text = "群聊服务暂不可用", tone = HermesBadgeTone.Warning, tabular = false)
                        }
                    history.working ->
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GroupResponders(room, groups.responding(room), avatars)
                            if (synced) GroupTaskReminderActions(groups.resultInbox, room, history)
                        }
                }
                if (shouldShowBoundedContinueBar(
                        boundedState = boundedState,
                        hasContinueHandler = onContinueDiscussion != null,
                        driver = history.driver,
                        working = history.working,
                        snapshotConsistent = history.snapshotConsistent && !history.warmOnly,
                    ) &&
                    boundedState != null &&
                    onContinueDiscussion != null
                ) {
                    GroupBoundedContinueCard(
                        p = p,
                        continuing = continuing,
                        enabled = !busy && !continuing,
                        error = continueError,
                        onContinue = {
                            if (busy || continuing) return@GroupBoundedContinueCard
                            continuing = true
                            continueError = null
                            scope.launch {
                                try {
                                    onContinueDiscussion(boundedState.discussionEventId).fold(
                                        onSuccess = { continueError = null },
                                        onFailure = { failure ->
                                            continueError = failure.message?.takeIf { it.isNotBlank() } ?: "继续讨论失败，请刷新群状态后重试"
                                        },
                                    )
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    continueError = failure.message?.takeIf { it.isNotBlank() } ?: "继续讨论失败，请刷新群状态后重试"
                                } finally {
                                    continuing = false
                                }
                            }
                        },
                    )
                }
            }
            if (pending != null && !sending) {
                val pendingShape = RoundedCornerShape(16.dp)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(pendingShape)
                        .background(scheme.surfaceContainerHigh, pendingShape)
                        .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (pending.accepted) "群消息已送达" else "群消息待确认",
                        Modifier.weight(1f),
                        color = scheme.onSurfaceVariant,
                        style = typography.bodySmall,
                    )
                    FilledTonalButton(
                        enabled = pending.accepted || groups.supports(room.profile, "groups.send"),
                        onClick = { onResumeSend(pending) },
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(if (pending.accepted) "完成" else "重试", style = typography.labelLarge)
                    }
                }
            }
            GroupActionCards(
                p,
                room,
                history,
                busy,
                requestedAction,
                pendingSend = pending?.accepted == false && !sending,
                synced = synced,
                readState = readState,
                canAct = { history.driver && groups.supports(room.profile, it.method) },
                onRevealed = { found ->
                    if (!found) status = "这项群聊请求已处理或更新"
                    onActionRevealed()
                },
                onAnswer = { action, choice -> runAction { groups.act(room, action, choice) } },
                onDiscard = { discard = it },
            )
            (status ?: syncError)?.let { noticeText ->
                val isError = status == null && syncError != null
                val stripShape = RoundedCornerShape(12.dp)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(stripShape)
                        .background(if (isError) scheme.errorContainer else scheme.surfaceContainerHigh, stripShape)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        noticeText,
                        color = if (isError) scheme.onErrorContainer else scheme.onSurfaceVariant,
                        style = typography.labelMedium,
                    )
                }
            }
            groups.followUp(room)?.let { selected ->
                val row = remember(selected, room.key, history.events) { selected.resolve(room, history) }
                GroupFollowUpBar(selected, row, enabled = canFollowUp && !sending && pending == null) { chooseTopic(null) }
            }
            val partial = trailingGroupMention.find(input)?.groupValues?.get(1)
            if (partial != null) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    room.members.filter { it.handle.startsWith(partial, ignoreCase = true) }.forEach { member ->
                        Box(
                            Modifier
                                .heightIn(min = 48.dp)
                                .clip(CircleShape)
                                .background(scheme.surfaceContainerHigh, CircleShape)
                                .clickable(role = Role.Button, onClickLabel = "提及 ${member.label}") {
                                    onMention(member.handle)
                                }.padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("@${member.handle}", color = scheme.primary, style = typography.labelLarge)
                        }
                    }
                }
            }
        }
        if (projectRoom != null && (timelineOpen || editingEventId != null)) {
            val available = groups.rooms
            val projectRooms =
                remember(projectRoom, available) {
                    available.mapNotNull(workgroupStore::projectStage).filter {
                        it.project == projectRoom.project &&
                            it.room.profile == room.profile
                    }
                }
            val entries =
                remember(projectRoom, projectRooms, workgroupStore.decisionRevision) {
                    projectTimeline(projectRoom, projectRooms, workgroupStore::decisions)
                }
            val rooms = projectRooms.map { it.room }

            fun openEvidence(
                source: HostedGroupRoom,
                id: String,
            ) {
                editingEventId = null
                timelineOpen = false
                onOpenEvent(source, id)
            }
            if (timelineOpen) {
                ProjectTimelineDialog(p, projectRoom.project, entries, rooms, onOpen = { entry ->
                    openEvidence(entry.source.room, entry.decision.eventId)
                }, onOpenEvidence = ::openEvidence, onDismiss = { timelineOpen = false })
            }
            val event = editingEventId?.let { id -> history.events.find { it.id == id && !it.notice && !it.scheduled } }
            if (event != null) {
                ProjectDecisionEditor(
                    p,
                    projectRoom,
                    event,
                    decisions.find { it.eventId == event.id },
                    entries,
                    rooms,
                    onSave = { text, action -> workgroupStore.saveDecision(room, event, text, action) },
                    onVerify = { target, passed, result ->
                        check(groups.rooms.any { it.key == target.source.room.key }) { "行动项来源群已不可访问" }
                        workgroupStore.verify(target, projectRoom, event, passed, result)
                    },
                    onOpenEvidence = ::openEvidence,
                    onPrepareAssignment = onPrepareAssignment,
                    onDismiss = { editingEventId = null },
                )
            }
        }
        discard?.let { action ->
            AlertDialog(
                onDismissRequest = { discard = null },
                text = { Text("此任务的执行结果尚未确认，放弃后不会再从群聊重试。", style = typography.bodyMedium) },
                confirmButton = {
                    TextButton(onClick = {
                        discard = null
                        runAction { groups.act(room, action) }
                    }) { Text("放弃任务") }
                },
                dismissButton = { TextButton(onClick = { discard = null }) { Text("保留任务") } },
                containerColor = scheme.surfaceContainerHigh,
            )
        }
    }
}

@Composable
private fun GroupFollowUpBar(
    selected: GroupFollowUp,
    row: HostedGroupEvent?,
    enabled: Boolean,
    onClear: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val text =
        row?.let { event ->
            val body = event.workgroupReply()?.readableText ?: event.text
            body.takeIf { it.isNotBlank() } ?: event.files
                .firstOrNull()
                ?.name
                .orEmpty()
        }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(scheme.surfaceContainerHigh)
            .padding(start = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (selected.seq > 0) "跟进 #${selected.seq}" else "跟进",
            style = MaterialTheme.typography.labelMedium,
            color = scheme.primary,
        )
        Text(
            if (row == null) "原消息待核对" else "${row.author} · $text",
            Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
            color = scheme.onSurfaceVariant,
        )
        IconButton(onClick = onClear, enabled = enabled) {
            AppIcon(AppIconName.Close, contentDescription = "取消跟进", size = 18.dp)
        }
    }
}

@Composable
internal fun GroupMessageList(
    p: Palette,
    groups: HostedGroups,
    room: HostedGroupRoom,
    history: HostedGroupHistory,
    modifier: Modifier,
    avatars: Map<String, Bitmap>,
    onMention: (String) -> Unit,
    onMemberApproval: ((HostedGroupMember) -> Unit)?,
    download: ((HostedGroupEvent, HostedGroupFile) -> Unit)?,
    onWorkgroupProposal: ((HostedGroupEvent, WorkgroupProposal) -> Unit)?,
    decisionIds: Set<String> = emptySet(),
    onDecision: ((String) -> Unit)? = null,
    requestedEvent: GroupEventLocation? = null,
    canMarkRead: Boolean = false,
    synced: Boolean = false,
    onCancelLocation: () -> Unit = {},
    onLocated: (Boolean) -> Unit = {},
    sentRevision: Int = 0,
    onFollowUp: ((HostedGroupEvent) -> Unit)? = null,
    onOpenTopic: ((String) -> Unit)? = null,
    onKeep: ((HostedGroupEvent, HostedGroupFile?) -> Unit)? = null,
    onShare: ((ShareAnchor) -> Unit)? = null,
) {
    val rows = history.events
    val topics = remember(rows) { rows.groupTopicOrigins() }
    val list = rememberLazyListState()
    val dragging by list.interactionSource.collectIsDraggedAsState()
    if (canMarkRead) GroupResultReading(groups.resultInbox, room, list, rows)
    val latestRequestedEvent by rememberUpdatedState(requestedEvent)
    val cancelLocation by rememberUpdatedState(onCancelLocation)
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start && latestRequestedEvent != null) cancelLocation()
        }
    }
    val anchor = remember(room.key) { groups.reading(room) }
    var restored by remember { mutableStateOf(false) }
    var following by remember { mutableStateOf(anchor == null) }
    var highlighted by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(highlighted) {
        if (highlighted != null) {
            delay(2500)
            highlighted = null
        }
    }
    LaunchedEffect(requestedEvent, rows, synced, history.needsBackfill, history.hasMore) {
        val target = requestedEvent?.takeIf { it.roomKey == room.key } ?: return@LaunchedEffect
        val position = rows.indexOfFirst { it.id == target.eventId }
        if (position >= 0) {
            restored = true
            following = false
            list.scrollToItem(rows.lastIndex - position)
            groups.saveReading(room, rows[position].seq, 0)
            highlighted = target.eventId
            onLocated(true)
        } else if (synced && !history.hasMore && !history.needsBackfill) {
            onLocated(false)
        }
    }
    var lastSend by remember(room.key) { mutableIntStateOf(sentRevision) }
    LaunchedEffect(rows.lastOrNull()?.seq, history.needsBackfill, history.hasMore, requestedEvent, sentRevision) {
        val sent = sentRevision != lastSend
        lastSend = sentRevision
        if (requestedEvent != null) return@LaunchedEffect
        if (sent && !dragging) {
            restored = true
            following = true
            highlighted = null
            groups.saveReading(room, null, 0)
        }
        if (rows.isNotEmpty()) {
            if (!restored) {
                val fromStart = anchor?.let { saved -> rows.indexOfFirst { it.seq == saved.first } } ?: -1
                if (fromStart >= 0 && anchor != null) {
                    list.scrollToItem(rows.lastIndex - fromStart, anchor.second.coerceAtLeast(0))
                } else if (anchor != null && (history.needsBackfill || history.hasMore)) {
                    return@LaunchedEffect
                } else {
                    following = true
                }
                restored = true
            }
            // A request on the next measure takes precedence over reverse-layout key retention.
            if (following && !dragging && (sent || !list.isScrollInProgress)) list.requestScrollToItem(0)
        }
    }
    LaunchedEffect(list) {
        var scrolling = false
        snapshotFlow { list.isScrollInProgress }.collect { moving ->
            if (scrolling && !moving && list.layoutInfo.totalItemsCount > 0) {
                restored = true
                following = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset < 8
                val visible =
                    list.layoutInfo.visibleItemsInfo
                        .find { it.index == list.firstVisibleItemIndex }
                        ?.key
                val id = visible as? Long
                groups.saveReading(room, id.takeUnless { following }, list.firstVisibleItemScrollOffset)
            }
            scrolling = moving
        }
    }
    LazyColumn(modifier.fillMaxSize(), state = list, reverseLayout = true, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(rows.asReversed(), key = { it.seq }) { event ->
            val member = room.members.takeUnless { event.scheduled }?.find { it.id == event.memberId }
            val avatar = member?.takeIf { it.isLocal }?.let { avatars[it.profile] }
            val memberApproval = onMemberApproval?.takeIf { member?.isLocal == true }
            val highlight =
                if (event.id == highlighted) {
                    val shape = RoundedCornerShape(16.dp)
                    Modifier.clip(shape).background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f), shape)
                } else {
                    Modifier
                }
            Box(Modifier.fillMaxWidth().then(highlight)) {
                GroupEventRow(
                    p,
                    event,
                    member,
                    avatar,
                    onMention,
                    memberApproval,
                    download,
                    onWorkgroupProposal,
                    decisionLabel = if (event.id in decisionIds) "已记决定" else "记为决定",
                    onDecision = onDecision?.takeUnless { event.notice || event.scheduled }?.let { record -> { record(event.id) } },
                    onKeep = onKeep,
                    onShare = onShare,
                    room = room,
                    onFollowUp = onFollowUp?.takeIf { event.canFollowUp }?.let { choose -> { choose(event) } },
                    topic = topics[event.threadId]?.takeIf { event.mine && event.seq > it.seq },
                    onOpenTopic = onOpenTopic,
                )
            }
        }
    }
}

/** Live speakers only. A queued seat, stop in progress or approval keeps its own controls. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun GroupResponders(
    room: HostedGroupRoom,
    responding: Map<String, GroupReplyStatus>?,
    avatars: Map<String, Bitmap>,
) {
    val members = room.members.filter { it.id in responding.orEmpty() }
    if (responding == null || members.size != responding.size) {
        if (!rememberReducedMotion()) {
            LoadingIndicator(modifier = Modifier.size(18.dp), color = MaterialTheme.colorScheme.primary)
        }
        HermesTonalBadge(text = "成员正在回复…", tone = HermesBadgeTone.Primary, tabular = false)
        return
    }
    if (members.isEmpty()) return
    Row(horizontalArrangement = Arrangement.spacedBy((-6).dp)) {
        members.take(3).forEach { member ->
            BotAvatar(
                botKey = if (member.isLocal) member.profile else member.id,
                size = 26.dp,
                bitmap = if (member.isLocal) avatars[member.profile] else null,
                isRemote = !member.isLocal,
                working = true,
            )
        }
    }
    val title =
        if (members.size == 1) {
            val member = members.single()
            member.label.ifBlank { member.handle } + if (responding[member.id] == GroupReplyStatus.UsingTool) " 正在使用工具" else " 正在回复…"
        } else {
            "${members.size} 位成员正在回复…"
        }
    HermesTonalBadge(text = title, tone = HermesBadgeTone.Primary, tabular = false)
}

@Composable
internal fun GroupTaskReminderActions(
    store: ResultInboxStore,
    room: HostedGroupRoom,
    history: HostedGroupHistory,
) {
    val inbox by store.state.collectAsState()
    for (watch in history.reminderSources(room, inbox.subscriptions.values)) {
        val member = room.members.firstOrNull { watch.task.startsWith(groupReplyKey(it.id, "")) }
        key(watch.key) {
            ResultReminderAction(
                store,
                watch,
                subscribeLabel = member?.let { "${it.label} · 完成时提醒" } ?: "下一个成员结果提醒",
                subscribedLabel = member?.let { "${it.label} · 已订阅提醒" } ?: "已订阅下一个成员结果提醒",
            )
        }
    }
}

internal fun groupReplyKey(
    memberId: String,
    taskId: String,
) = "task:${memberId.length}:$memberId$taskId"

internal fun HostedGroupEvent.workgroupReply(): WorkgroupReply? = if (memberReply && !mine && !notice) parseWorkgroupReply(text) else null

@Composable
private fun GroupPurposeBar(
    context: HostedGroupRoomContext,
    expanded: Boolean,
    onToggle: () -> Unit,
    canEdit: Boolean,
    onEdit: (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val shape = RoundedCornerShape(14.dp)
    val purposeText = context.purpose.trim()
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .clip(shape)
                .background(scheme.surfaceContainerLow, shape),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.Button, onClick = onToggle)
                    .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_info),
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = scheme.primary,
            )
            Text(
                text = "目标：$purposeText",
                modifier = Modifier.weight(1f),
                color = scheme.onSurface,
                style = typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
            )
            Icon(
                painter = painterResource(R.drawable.ic_chevron_right),
                contentDescription = if (expanded) "收起房间目标" else "展开房间目标",
                modifier = Modifier.size(18.dp).hermesChevron(open = expanded),
                tint = scheme.onSurfaceVariant,
            )
        }
        if (expanded) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (context.notes.isNotBlank()) {
                    HermesTonalBadge(text = "已设共享笔记", tone = HermesBadgeTone.Secondary, tabular = false)
                }
                Spacer(Modifier.weight(1f))
                if (canEdit && onEdit != null) {
                    TextButton(
                        onClick = onEdit,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("编辑")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun GroupBoundedContinueCard(
    p: Palette,
    continuing: Boolean,
    enabled: Boolean,
    error: String?,
    onContinue: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .hermesAttention(p, active = true)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = "本轮讨论已达上限",
            color = scheme.onSurface,
            style = typography.titleSmallEmphasized,
        )
        Text(
            text = "成员已暂停发言，可继续讨论或发送新指引",
            color = scheme.onSurfaceVariant,
            style = typography.bodySmall,
        )
        if (!error.isNullOrBlank()) {
            SettingsNoticeCard(text = error, tone = HermesBadgeTone.Danger)
        }
        Button(
            onClick = onContinue,
            shapes = ButtonDefaults.shapes(),
            enabled = enabled,
            colors = ButtonDefaults.buttonColors(containerColor = p.accent, contentColor = p.accentInk),
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(if (continuing) "正在继续…" else "继续讨论", style = typography.labelLarge)
        }
    }
}
