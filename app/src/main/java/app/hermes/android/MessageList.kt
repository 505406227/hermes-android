package app.hermes.android

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

internal class HomeConversationActions(
    val open: (MessageFeedRow) -> Unit,
    val stop: (SessionState, LiveTurn) -> Unit,
    val settings: (HostedGroupRoom) -> Unit,
    val chooseBranch: (MessageFeedRow) -> Unit,
    val onVisible: (List<DirectorySession>) -> Unit,
)

@Composable
internal fun MessageList(
    rows: List<MessageFeedRow>,
    profiles: BotProfileStore,
    organization: SessionOrganization,
    markers: MessageReadState,
    callbacks: SidebarMutationCallbacks,
    actions: HomeConversationActions,
    minimal: Boolean,
    emptyText: String,
    onRetry: (() -> Unit)? = null,
    state: LazyListState = rememberLazyListState(),
) {
    val colors = MaterialTheme.colorScheme
    var swipedKey by remember { mutableStateOf<String?>(null) }
    var edit by remember { mutableStateOf<Pair<Pair<String, String>, ChatEdit>?>(null) }
    val currentRows by rememberUpdatedState(rows)
    val visible by rememberUpdatedState(actions.onVisible)
    LaunchedEffect(state) {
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
        Column(
            Modifier.fillMaxSize().padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        ) {
            Text(emptyText, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
            if (onRetry != null) TextButton(onClick = onRetry) { Text("重试") }
        }
        return
    }
    val ambiguous = remember(rows) { rows.ambiguousTitles() }
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val minHeight = 78.dp + 52.dp * (LocalDensity.current.fontScale - 1f).coerceAtLeast(0f)
        val height = messageRowHeight(maxHeight, minHeight, rows.size)
        LazyColumn(Modifier.fillMaxSize().testTag("messages-list"), state = state) {
            items(rows, key = { it.key }) { row ->
                val isGroup = row.room != null
                val item = row.item
                val physical = resolveSidebarPhysicalSessionId(item)
                val policy = resolveSidebarRowActionPolicy(item, isGroup, callbacks, row.shelf)
                val editable = !minimal && (isGroup || physical != null && profiles.directoryVerified)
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
                            if (isGroup) {
                                organization.change(item, if (row.archived) null else SessionShelf.Archived)
                            } else {
                                callbacks.onCloudArchive?.invoke(item, !row.archived)
                            }
                        }
                    } else {
                        null
                    }
                val marked = markers.marked(row.key)
                SwipeConversation(
                    row = row,
                    height = height,
                    profiles = profiles,
                    showProfile = row.title in ambiguous,
                    showMenu = !minimal,
                    marked = marked,
                    expanded = swipedKey == row.key,
                    reveal = { swipedKey = if (it) row.key else null },
                    pin = pin,
                    archive = archive,
                    open = {
                        if (swipedKey != null) {
                            swipedKey = null
                        } else {
                            actions.open(row)
                        }
                    },
                ) { dismiss ->
                    fun choose(action: () -> Unit) {
                        dismiss()
                        action()
                    }

                    @Composable
                    fun action(
                        label: String,
                        callback: () -> Unit,
                    ) {
                        DropdownMenuItem(text = { Text(label) }, onClick = { choose(callback) })
                    }

                    val turn = row.local?.live?.takeUnless { it.finished }
                    val task =
                        when (row.summary.status) {
                            MessageStatus.Waiting ->
                                when (row.summary.preview) {
                                    "等待审批" -> "查看审批"
                                    "等待回答" -> "回答问题"
                                    else -> "查看待办"
                                }
                            MessageStatus.Failed -> "查看错误"
                            MessageStatus.Working ->
                                if (turn?.native?.canControl == true &&
                                    !row.local.directoryViewOnly
                                ) {
                                    "停止任务"
                                } else {
                                    null
                                }
                            MessageStatus.Idle -> null
                        }
                    if (task != null) {
                        action(task) {
                            if (task == "停止任务" && turn != null) {
                                actions.stop(row.local, turn)
                            } else {
                                actions.open(row)
                            }
                        }
                        HorizontalDivider()
                    }
                    if (pin != null) action(if (row.pinned) "取消置顶" else "置顶", pin)
                    action(if (marked) "取消未读标记" else "标为未读") { markers.mark(row.key, !marked) }
                    if (row.room != null && !row.archived) action("群聊设置") { actions.settings(row.room) }
                    if (editable && physical != null && policy.canRename) action("重命名") { edit = physical to ChatEdit.Rename }
                    if (editable &&
                        !isGroup &&
                        !row.archived &&
                        isVerifiedDirectSource(item.sourceChannel) &&
                        row.summary.status == MessageStatus.Idle &&
                        row.local?.directoryViewOnly != true
                    ) {
                        action("创建分支") { actions.chooseBranch(row) }
                    }
                    if (archive != null) action(if (row.archived) "恢复" else "归档", archive)
                    if (editable && physical != null && policy.canDelete) {
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("删除会话", color = colors.error) },
                            onClick = { choose { edit = physical to ChatEdit.Delete } },
                        )
                    }
                }
            }
        }
    }
    edit?.let { (target, operation) ->
        val row = rows.singleOrNull { resolveSidebarPhysicalSessionId(it.item) == target && profiles.directoryVerified }
        val policy = resolveSidebarRowActionPolicy(row?.item, false, callbacks, row?.shelf)
        SessionEditDialog(operation, row?.item, target, callbacks, policy) { edit = null }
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
    expanded: Boolean,
    reveal: (Boolean) -> Unit,
    pin: (() -> Unit)?,
    archive: (() -> Unit)?,
    open: () -> Unit,
    menu: @Composable (() -> Unit) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val pinLabel = if (row.pinned) "取消置顶" else "置顶"
    val archiveLabel = if (row.archived) "恢复" else "归档"
    val width = if (row.pinned) 102.dp else 78.dp
    val buttons = listOfNotNull(pin?.let { pinLabel to it }, archive?.let { archiveLabel to it })
    val limit = with(LocalDensity.current) { (width * buttons.size).toPx() }
    var openMenu by remember { mutableStateOf(false) }
    var currentOffset by remember(limit, expanded) { mutableFloatStateOf(if (expanded) -limit else 0f) }
    val density = LocalDensity.current
    val drag =
        rememberDraggableState { delta ->
            currentOffset = (currentOffset + delta).coerceIn(-limit, 0f)
        }

    Box(Modifier.fillMaxWidth().height(height).clipToBounds()) {
        if (currentOffset < 0f) {
            Row(Modifier.align(Alignment.CenterEnd)) {
                for ((label, action) in buttons) {
                    Box(
                        Modifier
                            .size(width, height)
                            .background(if (label == pinLabel) colors.secondaryContainer else colors.primaryContainer)
                            .clickable(role = Role.Button) {
                                reveal(false)
                                action()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(label, color = if (label == pinLabel) colors.onSecondaryContainer else colors.onPrimaryContainer)
                    }
                }
            }
        }
        val wallpaper = LocalHermesAppearance.current.reading.shows(WallArea.Messages) && currentOffset == 0f
        val background =
            when {
                row.pinned -> colors.surfaceContainerLow.copy(alpha = if (wallpaper) .55f else 1f)
                wallpaper -> Color.Transparent
                else -> colors.surface
            }
        val interactive =
            Modifier
                .fillMaxSize()
                .offset { IntOffset(currentOffset.roundToInt(), 0) }
                .background(background)
                .testTag(row.tag)
                .draggable(
                    drag,
                    Orientation.Horizontal,
                    enabled = buttons.isNotEmpty(),
                    onDragStopped = { velocity ->
                        val threshold = with(density) { 360.dp.toPx() }
                        val show = velocity < -threshold || velocity < threshold && currentOffset < -limit * 0.4f
                        currentOffset = if (show) -limit else 0f
                        reveal(show)
                    },
                ).combinedClickable(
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
        MessageLine(row, profiles, showProfile, marked, interactive)
        if (showMenu && openMenu) {
            DropdownMenu(expanded = true, onDismissRequest = { openMenu = false }) {
                menu { openMenu = false }
            }
        }
    }
}

@Composable
private fun MessageLine(
    row: MessageFeedRow,
    profiles: BotProfileStore,
    showProfile: Boolean,
    marked: Boolean,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val semantic = LocalHermesSemanticColors.current
    val type = MaterialTheme.typography
    val summary = row.summary
    val indicator =
        when (summary.status) {
            MessageStatus.Working -> semantic.success
            MessageStatus.Waiting -> semantic.warning
            MessageStatus.Failed -> semantic.danger
            MessageStatus.Idle -> Color.Unspecified
        }
    Box(modifier) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                MessageIdentity(
                    row.profile,
                    row.profile?.let(profiles.avatars::get),
                    row.room != null,
                    52.dp,
                    working = summary.status == MessageStatus.Working,
                )
                if (indicator != Color.Unspecified) {
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .size(15.dp)
                            .background(colors.surface, CircleShape)
                            .padding(2.dp)
                            .background(indicator, CircleShape),
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        row.title,
                        Modifier.weight(1f),
                        style = type.titleMedium,
                        fontWeight = FontWeight.Bold,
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
                        Text(
                            row.profile.orEmpty(),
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
                        val badge =
                            if (summary.unread > 0) {
                                Modifier.widthIn(min = 22.dp).heightIn(min = 22.dp)
                            } else {
                                Modifier.size(10.dp)
                            }
                        Box(
                            badge
                                .background(colors.primary, CircleShape)
                                .semantics { stateDescription = if (summary.unread > 0) "${summary.unread} 项未读" else "已标为未读" },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (summary.unread > 0) {
                                Text(
                                    if (summary.unread > 99) "99+" else summary.unread.toString(),
                                    Modifier.padding(horizontal = 5.dp),
                                    style = type.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.onPrimary,
                                )
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(
            Modifier.align(Alignment.BottomCenter).padding(start = 85.dp, end = 18.dp),
            color = colors.outlineVariant.copy(alpha = 0.52f),
        )
    }
}
