package app.hermes.android

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesBannerAction
import app.hermes.android.designsystem.HermesEmptyState
import app.hermes.android.designsystem.HermesIcon
import app.hermes.android.designsystem.HermesShimmerList
import app.hermes.android.designsystem.HermesWallpaperArea
import app.hermes.android.designsystem.LocalHermesSemanticColors
import app.hermes.android.designsystem.hermesSessionRowSwipe
import kotlin.math.roundToInt

internal class HomeConversationActions(
    val reads: ConversationReads,
    val open: (MessageFeedRow) -> Unit,
    val stop: (SessionState, LiveTurn) -> Unit,
    val settings: (HostedGroupRoom) -> Unit,
    val chooseBranch: (MessageFeedRow) -> Unit,
    val onVisible: (List<DirectorySession>) -> Unit,
)

/** Multiple conversations may expose actions. Back dismisses that layer only on the active page. */
internal class ConversationSwipes {
    private val rows = mutableStateMapOf<String, Unit>()

    operator fun contains(key: String): Boolean = key in rows

    fun reveal(
        key: String,
        open: Boolean,
    ) {
        if (open) rows[key] = Unit else rows.remove(key)
    }

    fun dismiss(key: String): Boolean = rows.remove(key) != null

    fun dismissAll(): Boolean {
        if (rows.isEmpty()) return false
        rows.clear()
        return true
    }

    fun retain(keys: Set<String>) {
        rows.keys
            .toList()
            .filterNot(keys::contains)
            .forEach(rows::remove)
    }

    @Composable
    fun HandleBack(active: Boolean) {
        BackHandler(enabled = active && LocalPaneBackEnabled.current && rows.isNotEmpty()) { dismissAll() }
    }
}

@Composable
internal fun MessageList(
    rows: List<MessageFeedRow>,
    profiles: BotProfileStore,
    organization: SessionOrganization,
    markers: MessageReadState,
    callbacks: SidebarMutationCallbacks,
    actions: HomeConversationActions,
    minimal: Boolean,
    emptyText: String?,
    state: LazyListState = rememberLazyListState(),
    active: Boolean = true,
    underNavigation: Boolean = false,
    swiped: ConversationSwipes = remember { ConversationSwipes() },
    onRetry: (() -> Unit)? = null,
) {
    swiped.HandleBack(active)
    var userScrollCount by remember(state, active) { mutableIntStateOf(0) }
    val userScrollObserver = remember(state, active) { userInputScrollObserver { userScrollCount++ } }
    ConversationListEntry(state, active, rows.any { it.activeTurn }, rows.firstOrNull()?.key, userScrollCount)
    LaunchedEffect(rows.map { it.key }) {
        swiped.retain(rows.mapTo(hashSetOf()) { it.key })
    }
    val verified = profiles.directoryVerified && !profiles.directoryDenied && !profiles.loginExpired
    // A transient directory refresh failure pauses Save without withdrawing cached read access.
    var edit by remember(profiles, active, minimal, profiles.directoryDenied, profiles.loginExpired, rows.isEmpty()) {
        mutableStateOf<Pair<Pair<String, String>, ChatEdit>?>(null)
    }
    val currentRows by rememberUpdatedState(rows)
    val visible by rememberUpdatedState(actions.onVisible)
    LaunchedEffect(state, active) {
        if (!active) return@LaunchedEffect
        snapshotFlow {
            state.layoutInfo.visibleItemsInfo.mapNotNull {
                currentRows
                    .getOrNull(it.index)
                    ?.takeIf { row -> row.key == it.key }
                    ?.item
                    ?.directoryEntry
            }
        }.collect { visible(it) }
    }
    if (rows.isEmpty()) {
        if (emptyText == null) {
            LazyColumn(
                Modifier.fillMaxSize().nestedScroll(userScrollObserver).testTag("messages-list"),
                state = state,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            ) {
                item(key = "messages-loading") {
                    HermesShimmerList(count = 5, lines = 2, showLeadingCircle = true)
                }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize().nestedScroll(userScrollObserver).testTag("messages-list"),
                state = state,
                contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                item(key = "messages-empty") {
                    HermesEmptyState(
                        icon = if (onRetry != null) HermesIcon.Info else HermesIcon.Comment,
                        title = emptyText,
                        description = "",
                        primaryAction =
                            onRetry?.let {
                                HermesBannerAction(
                                    label = "重试",
                                    icon = HermesIcon.Refresh,
                                    onClick = it,
                                )
                            },
                    )
                }
            }
        }
        return
    }
    val ambiguous = remember(rows) { rows.ambiguousTitles() }
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val minHeight = 66.dp + 48.dp * (LocalDensity.current.fontScale - 1f).coerceAtLeast(0f)
        val top = if (underNavigation) FeedTopOverlap else 0.dp
        val bottom = if (underNavigation) FeedBottomOverlap else 0.dp
        val height = messageRowHeight((maxHeight - top - bottom).coerceAtLeast(0.dp), minHeight, rows.size)
        LazyColumn(
            Modifier.fillMaxSize().nestedScroll(userScrollObserver).testTag("messages-list"),
            state = state,
            contentPadding = PaddingValues(top = top, bottom = bottom),
        ) {
            items(rows, key = { it.key }) { row ->
                val isGroup = row.room != null
                val item = row.item
                val physical = resolveSidebarPhysicalSessionId(item)
                val policy = resolveSidebarRowActionPolicy(item, isGroup, callbacks, row.shelf)
                val editable = active && !minimal && (isGroup || physical != null && verified)
                val shelfIssue = policy.shelfIssue?.takeUnless { minimal }
                val pin: (() -> Unit)? =
                    if (editable && policy.canPin && !row.archived) {
                        {
                            if (isGroup) {
                                organization.change(item, if (row.pinned) null else SessionShelf.Pinned)
                            } else {
                                callbacks.onCloudPin?.invoke(item, !row.pinned)
                            }
                        }
                    } else {
                        null
                    }
                val archive: (() -> Unit)? =
                    if (editable && policy.canArchive) {
                        {
                            if (isGroup && callbacks.onGroupArchive != null) {
                                callbacks.onGroupArchive.invoke(item, !row.archived)
                            } else if (isGroup) {
                                organization.change(item, if (row.archived) null else SessionShelf.Archived)
                            } else {
                                callbacks.onCloudArchive?.invoke(item, !row.archived)
                            }
                        }
                    } else {
                        null
                    }
                val delete: (() -> Unit)? =
                    if (editable && physical != null && policy.canDelete) {
                        { edit = physical to ChatEdit.Delete }
                    } else {
                        null
                    }
                val marked = markers.marked(row.key)
                SwipeConversation(
                    row = row,
                    height = height,
                    profiles = profiles,
                    showProfile = row.title in ambiguous,
                    showMenu = !minimal && active,
                    marked = marked,
                    prepare = actions.reads::prepareMark,
                    expanded = row.key in swiped,
                    reveal = { show -> swiped.reveal(row.key, show) },
                    delete = delete,
                    pin = pin,
                    archive = archive,
                    shelfIssue = shelfIssue,
                    open = {
                        if (!swiped.dismiss(row.key)) actions.open(row)
                    },
                ) { dismiss ->
                    fun choose(action: () -> Unit) {
                        dismiss()
                        action()
                    }

                    @Composable
                    fun action(
                        label: String,
                        icon: Int,
                        callback: () -> Unit,
                    ) {
                        ContextActionItem(label, icon) { choose(callback) }
                    }

                    val turn = row.local?.live?.takeUnless { it.finished }
                    val taskAction =
                        if (turn != null && row.local.feedback.pendingStop() != null) {
                            MessageRowTaskAction.CheckStop
                        } else if (turn != null && row.local.canRequestStop(turn) && row.summary.status == MessageStatus.Idle) {
                            MessageRowTaskAction.StopTask
                        } else {
                            when (row.summary.status) {
                                MessageStatus.Waiting ->
                                    when (row.summary.waitingKind) {
                                        MessageWaitingKind.Approval -> MessageRowTaskAction.OpenApproval
                                        MessageWaitingKind.Question -> MessageRowTaskAction.OpenQuestion
                                        MessageWaitingKind.General, null -> MessageRowTaskAction.OpenWaiting
                                    }
                                MessageStatus.Unsent -> MessageRowTaskAction.OpenUnsent
                                MessageStatus.Syncing -> null
                                MessageStatus.Failed -> MessageRowTaskAction.OpenFailed
                                MessageStatus.Working ->
                                    if (turn != null && row.local.canRequestStop(turn)) {
                                        MessageRowTaskAction.StopTask
                                    } else {
                                        null
                                    }
                                MessageStatus.Idle -> null
                            }
                        }
                    if (taskAction != null) {
                        val icon =
                            when (row.summary.status) {
                                MessageStatus.Working -> R.drawable.ic_stop
                                MessageStatus.Failed -> R.drawable.ic_info
                                else -> R.drawable.ic_inbox
                            }
                        action(taskAction.label, icon) {
                            if (taskAction == MessageRowTaskAction.StopTask && turn != null) {
                                actions.stop(row.local, turn)
                            } else {
                                actions.open(row)
                            }
                        }
                        HorizontalDivider()
                    }
                    if (pin != null) action(if (row.pinned) "取消置顶" else "置顶", R.drawable.ic_pin, pin)
                    if (shelfIssue != null && !row.archived) {
                        ContextActionItem(
                            (if (row.pinned) "取消置顶" else "置顶") + " · ${stringResource(shelfIssue.labelRes)}",
                            R.drawable.ic_pin,
                            enabled = false,
                        ) {}
                    }
                    if (marked || row.summary.unread > 0) {
                        action("标为已读", R.drawable.ic_check) { actions.reads.mark(row.unreadSnapshot(marked)) }
                    } else {
                        action("标为未读", R.drawable.ic_comment) { markers.mark(row.key, true) }
                    }
                    if (row.room != null && !row.archived) action("群聊设置", R.drawable.ic_settings) { actions.settings(row.room) }
                    if (editable &&
                        physical != null &&
                        policy.canRename
                    ) {
                        action("重命名", R.drawable.ic_edit) { edit = physical to ChatEdit.Rename }
                    }
                    if (editable &&
                        !isGroup &&
                        !row.archived &&
                        isVerifiedDirectSource(item.sourceChannel) &&
                        row.summary.status == MessageStatus.Idle &&
                        row.local?.directoryViewOnly != true
                    ) {
                        action("创建分支", R.drawable.ic_branch) { actions.chooseBranch(row) }
                    }
                    if (archive != null) action(if (row.archived) "恢复" else "归档", R.drawable.ic_archive, archive)
                    if (shelfIssue != null) {
                        ContextActionItem(
                            (if (row.archived) "恢复" else "归档") + " · ${stringResource(shelfIssue.labelRes)}",
                            R.drawable.ic_archive,
                            enabled = false,
                        ) {}
                    }
                    if (delete != null) {
                        HorizontalDivider()
                        ContextActionItem("删除会话", R.drawable.ic_delete, destructive = true) { choose(delete) }
                    }
                }
            }
        }
    }
    edit?.takeIf { active }?.let { (target, operation) ->
        val row =
            rows.singleOrNull {
                resolveSidebarPhysicalSessionId(it.item) == target &&
                    (
                        verified ||
                            (
                                operation == ChatEdit.Rename &&
                                    profiles.avatarGrant(target.first) != null &&
                                    callbacks.shelfIssue?.invoke(it.item).renamePause() != null
                            )
                    )
            }
        SessionListEditDialog(operation, row?.item, target, callbacks, organization) { edit = null }
    }
}

@Composable
private fun SwipeConversation(
    row: MessageFeedRow,
    height: Dp,
    profiles: BotProfileStore,
    showProfile: Boolean,
    showMenu: Boolean,
    marked: Boolean,
    prepare: (UnreadSnapshot) -> PendingRead?,
    expanded: Boolean,
    reveal: (Boolean) -> Unit,
    delete: (() -> Unit)?,
    pin: (() -> Unit)?,
    archive: (() -> Unit)?,
    shelfIssue: ControlIssue?,
    open: () -> Unit,
    menu: @Composable (() -> Unit) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pinLabel = if (row.pinned) "取消置顶" else "置顶"
    val archiveLabel = if (row.archived) "恢复" else "归档"
    val density = LocalDensity.current
    val isGroup = row.room != null
    val reduced = rememberReducedMotion()
    val side = if (isGroup) -1f else 1f
    val count = listOfNotNull(pin, archive, delete).size + if (shelfIssue == null) 0 else 1
    val pressSide = remember(row.key) { MenuPressSide() }
    var openMenu by remember(row.key, showMenu) { mutableStateOf(false) }
    val revealLatest by rememberUpdatedState(reveal)
    if (expanded && count == 0) {
        // Access may change while the row itself remains in the list.
        LaunchedEffect(row.key) { revealLatest(false) }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().height(height).clipToBounds()) {
        val width = minOf(76.dp, maxWidth * .76f / count.coerceAtLeast(1))
        val distance = with(density) { (width * count).toPx() }
        val threshold = minOf(distance * .35f, with(density) { 46.dp.toPx() })
        var dragging by remember(row.key, distance) { mutableStateOf<Float?>(null) }
        val target by animateFloatAsState(
            targetValue = dragging ?: if (expanded) distance else 0f,
            animationSpec = if (reduced || dragging != null) snap() else tween(155),
            label = "会话操作",
        )
        val currentOffset = (dragging ?: target) * side
        if (currentOffset != 0f) {
            Row(Modifier.align(if (isGroup) Alignment.CenterEnd else Alignment.CenterStart)) {
                if (pin != null) {
                    SwipeAction(pinLabel, R.drawable.ic_pin, width, height, colors.secondaryContainer, colors.onSecondaryContainer) {
                        reveal(false)
                        pin()
                    }
                }
                if (archive != null) {
                    SwipeAction(archiveLabel, R.drawable.ic_archive, width, height, colors.primaryContainer, colors.onPrimaryContainer) {
                        reveal(false)
                        archive()
                    }
                } else if (shelfIssue != null) {
                    val shelfIssueLabel = stringResource(shelfIssue.labelRes)
                    val shelfIssueReason = stringResource(shelfIssue.reasonRes)
                    Column(
                        Modifier
                            .size(width, height)
                            .padding(3.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(colors.surfaceContainerHigh)
                            .semantics {
                                disabled()
                                contentDescription = "$archiveLabel，$shelfIssueReason"
                            },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(archiveLabel, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        Text(shelfIssueLabel, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                }
                if (delete != null) {
                    SwipeAction("删除", R.drawable.ic_delete, width, height, colors.errorContainer, colors.onErrorContainer) {
                        reveal(false)
                        delete()
                    }
                }
            }
        }
        val wallpaper = LocalHermesAppearance.current.shows(HermesWallpaperArea.Messages) && currentOffset == 0f
        val selectedHere = LocalRecentPane.current && row.item.selected
        val background =
            when {
                selectedHere -> colors.secondaryContainer
                row.pinned -> colors.surfaceContainerLow.copy(alpha = if (wallpaper) .55f else 1f)
                wallpaper -> Color.Transparent
                else -> colors.surface
            }
        val interactive =
            Modifier
                .fillMaxSize()
                .semantics { if (selectedHere) selected = true }
                .hermesSessionRowSwipe(
                    owner = row.key,
                    revealed = expanded,
                    distance = distance,
                    fromEnd = isGroup,
                    onDrag = { dragging = it },
                    onRelease = { _, _, delta ->
                        revealLatest(if (expanded) delta > -threshold else delta >= threshold)
                    },
                ).offset { IntOffset(currentOffset.roundToInt(), 0) }
                .background(background)
                .testTag(row.tag)
                .trackMenuPress(pressSide, enabled = showMenu)
                .combinedClickable(
                    onClick = open,
                    onLongClick =
                        if (showMenu) {
                            {
                                reveal(false)
                                openMenu = true
                            }
                        } else {
                            null
                        },
                    role = Role.Button,
                )
        MessageLine(row, profiles, showProfile, marked, prepare, interactive)
        if (showMenu && openMenu) {
            PressedActionMenu(pressSide, { openMenu = false }) {
                menu { openMenu = false }
            }
        }
    }
}

@Composable
private fun SwipeAction(
    label: String,
    icon: Int,
    width: Dp,
    height: Dp,
    background: Color,
    tint: Color,
    action: () -> Unit,
) {
    Column(
        Modifier
            .size(width, height)
            .padding(horizontal = 3.dp, vertical = 4.dp)
            .clip(MaterialTheme.shapes.medium)
            .background(background)
            .clickable(role = Role.Button, onClick = action),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        Icon(painterResource(icon), null, Modifier.size(20.dp), tint = tint)
        Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
    }
}

@Composable
private fun MessageLine(
    row: MessageFeedRow,
    profiles: BotProfileStore,
    showProfile: Boolean,
    marked: Boolean,
    prepare: (UnreadSnapshot) -> PendingRead?,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val type = MaterialTheme.typography
    val summary = row.summary
    val indicator =
        when (summary.status) {
            MessageStatus.Working -> semantic.success
            MessageStatus.Waiting, MessageStatus.Unsent -> semantic.warning
            MessageStatus.Failed -> semantic.danger
            MessageStatus.Syncing, MessageStatus.Idle -> Color.Unspecified
        }
    Box(modifier) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                MessageIdentity(
                    row.profile,
                    row.profile?.let(profiles.avatars::get),
                    row.room != null,
                    44.dp,
                    working = summary.status == MessageStatus.Working,
                )
                if (indicator != Color.Unspecified) {
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .size(13.dp)
                            .background(colors.surface, CircleShape)
                            .padding(2.dp)
                            .background(indicator, CircleShape),
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        row.title,
                        Modifier.weight(1f),
                        style = type.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                        overflow = TextOverflow.Ellipsis,
                        maxLines = 1,
                    )
                    if (row.pinned) {
                        Icon(painterResource(R.drawable.ic_pin), "已置顶", Modifier.size(16.dp), tint = colors.primary)
                    }
                    Text(
                        messageTimeLabel(summary.time),
                        Modifier.padding(start = 8.dp),
                        style = type.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (showProfile) {
                        val profileLabel =
                            row.profile?.let { profiles.summaries[it]?.label?.takeIf(String::isNotBlank) ?: it }.orEmpty()
                        Text(
                            profileLabel,
                            modifier = Modifier.widthIn(max = 92.dp),
                            style = type.bodySmall,
                            color = colors.primary,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                        if (summary.preview.isNotBlank()) Text(" · ", style = type.bodySmall, color = colors.onSurfaceVariant)
                    }
                    Text(
                        summary.preview,
                        Modifier.weight(1f),
                        style = type.bodyMedium,
                        color = if (summary.status == MessageStatus.Failed) colors.error else colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (summary.unread > 0 || marked) {
                        androidx.compose.foundation.layout
                            .Spacer(Modifier.size(32.dp, 1.dp))
                    }
                }
            }
        }
        UnreadBadge(
            row.unreadSnapshot(marked),
            "unread-${row.tag}",
            prepare,
            Modifier.align(Alignment.BottomEnd).padding(end = 6.dp),
            dot = summary.unread == 0,
        )
    }
}

private enum class MessageRowTaskAction(
    val label: String,
) {
    CheckStop("核对停止结果"),
    StopTask("停止任务"),
    OpenApproval("查看审批"),
    OpenQuestion("回答问题"),
    OpenWaiting("查看待办"),
    OpenUnsent("查看未发消息"),
    OpenFailed("查看错误"),
}
