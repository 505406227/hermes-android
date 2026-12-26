package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import kotlinx.coroutines.launch

internal enum class ChatEdit { Rename, Delete }

@Composable
internal fun MinimalConversationMenu(
    onNew: () -> Unit,
    navigate: (HomeTab) -> Unit,
    openDirectory: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        HermesIconButton(AppIconName.More, "更多会话操作", { expanded = true }, selected = expanded)
        ContextActionMenu(expanded, { expanded = false }) {
            ContextActionItem("新对话", simpleIcon(AppIconName.NewChat)) {
                expanded = false
                onNew()
            }
            ContextActionItem("管理", simpleIcon(AppIconName.Settings)) {
                expanded = false
                navigate(HomeTab.Management)
            }
            HorizontalDivider()
            ContextActionItem("打开功能目录", simpleIcon(AppIconName.Menu)) {
                expanded = false
                openDirectory()
            }
            for (tab in HomeTab.entries) {
                if (tab != HomeTab.Management) {
                    ContextActionItem("标准模式 · ${tab.label}", tab.icon.drawableRes) {
                        expanded = false
                        navigate(tab)
                    }
                }
            }
        }
    }
}

private enum class ConversationToolGroup(
    val title: String,
    val icon: HermesIcon,
    val summary: String,
) {
    Read("回看对话", HermesIcon.Clock, "时间线、输入历史和成果"),
    Create("输入与执行", HermesIcon.Prompt, "队列、语音、任务模板和粘贴"),
    Organize("整理对话", HermesIcon.Group, "伙伴和批量管理"),
}

/** These are actions on the current conversation. Opening the chooser never changes the recipient. */
@Composable
internal fun ConversationTools(
    profile: String?,
    showHistory: Boolean,
    editable: Boolean,
    canUseQueue: Boolean,
    openOverlay: (ParityChatOverlay) -> Unit,
    openPage: (ParityRoute) -> Unit,
) {
    var expanded by remember { mutableStateOf<ConversationToolGroup?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (group in ConversationToolGroup.entries) {
            if (group == ConversationToolGroup.Read && !showHistory) continue
            val open = expanded == group
            val summary =
                when (group) {
                    ConversationToolGroup.Read -> group.summary
                    ConversationToolGroup.Create ->
                        buildList {
                            if (canUseQueue) add("队列")
                            if (editable) add("语音和粘贴")
                            add("任务模板")
                        }.joinToString("、")
                    ConversationToolGroup.Organize -> if (profile == null) "批量管理" else group.summary
                }
            DirectoryRow(group.title, group.icon, summary, expanded = open) { expanded = if (open) null else group }
            if (!open) continue
            Column(Modifier.padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                when (group) {
                    ConversationToolGroup.Read -> {
                        DirectoryRow("时间线", HermesIcon.Clock) { openOverlay(ParityChatOverlay.Timeline) }
                        DirectoryRow("输入历史", HermesIcon.Edit) { openOverlay(ParityChatOverlay.InputHistory) }
                        DirectoryRow("本次对话的成果", HermesIcon.Folder) { openOverlay(ParityChatOverlay.ArtifactDiscovery) }
                    }
                    ConversationToolGroup.Create -> {
                        if (canUseQueue) {
                            DirectoryRow("发送队列", HermesIcon.Inbox) { openOverlay(ParityChatOverlay.QueueAndStop) }
                        }
                        if (editable) {
                            DirectoryRow("实时语音", HermesIcon.Mic) { openPage(ParityRoute.LiveVoice) }
                            DirectoryRow("粘贴与媒体", HermesIcon.Image) { openOverlay(ParityChatOverlay.SmartPasteAndRichMedia) }
                        }
                        DirectoryRow("任务模板", HermesIcon.Prompt) { openPage(ParityRoute.TaskTemplates) }
                    }
                    ConversationToolGroup.Organize -> {
                        if (profile != null) {
                            DirectoryRow("伙伴快捷操作", HermesIcon.Bot) { openOverlay(ParityChatOverlay.AgentQuickPanel(profile)) }
                        }
                        DirectoryRow("批量管理对话", HermesIcon.Group) { openOverlay(ParityChatOverlay.SessionBatch) }
                    }
                }
            }
        }
    }
}

private val directActions =
    listOf(ConversationActionId.Search, ConversationActionId.Share, ConversationActionId.Reference, ConversationActionId.Branches)

@Composable
internal fun ChatOverflowMenu(
    actions: List<ConversationAction>,
    target: () -> SessionSidebarItem?,
    organization: SessionOrganization,
    mutations: SidebarMutationCallbacks,
    onNewChat: () -> Unit,
    onDirectory: () -> Unit,
    onRecents: () -> Unit,
    onBubble: (() -> Unit)? = null,
    bubbleOpen: Boolean = false,
    splitOpen: Boolean = false,
    onToggleSplit: (() -> Unit)? = null,
    tools: @Composable (List<ConversationAction>, () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val mode = rememberInterfaceMode()
    var showAll by remember(mode) { mutableStateOf(false) }
    var showTools by remember { mutableStateOf(false) }
    var showBrowser by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf<ChatEdit?>(null) }
    var editingId by remember { mutableStateOf<Pair<String, String>?>(null) }
    // Resolve against the same permission-filtered row as the list only while the menu is in use.
    val row = if (expanded || edit != null) target() else null
    val physical = row?.let(::resolveSidebarPhysicalSessionId)
    val item = row?.takeIf { physical != null }
    val shelf = item?.let { current -> organization.entries.firstOrNull { it.matches(current) }?.shelf }
    val policy = resolveSidebarRowActionPolicy(item, false, mutations, shelf)
    val archived = item?.cloudArchived == true || shelf == SessionShelf.Archived
    val pinned = item?.cloudPinned == true || shelf == SessionShelf.Pinned
    val focused = directActions.mapNotNull { id -> actions.singleOrNull { it.id == id } }

    fun request(next: ChatEdit) {
        editingId = physical
        edit = next
    }

    Box {
        HermesIconButton(
            icon = AppIconName.More,
            selected = expanded,
            contentDescription = "更多会话操作",
            onClick = {
                showAll = false
                expanded = !expanded
            },
        )
        ContextActionMenu(expanded, { expanded = false }) {
            ContextActionItem("新对话", simpleIcon(AppIconName.NewChat)) {
                expanded = false
                onNewChat()
            }
            for (action in focused) {
                val label =
                    when (action.id) {
                        ConversationActionId.Search -> "查找聊天记录"
                        ConversationActionId.Share -> "分享"
                        else -> continue
                    }
                ContextActionItem(label, action.iconRes) {
                    expanded = false
                    action.onClick()
                }
            }
            ContextActionItem("对话工具", simpleIcon(AppIconName.Tool)) {
                expanded = false
                showTools = true
            }
            // Keep active controls reachable even when the user prefers a short menu.
            if (splitOpen && onToggleSplit != null) {
                ContextActionItem("关闭分屏", simpleIcon(AppIconName.SplitV)) {
                    expanded = false
                    onToggleSplit()
                }
            }
            if (bubbleOpen && onBubble != null) {
                ContextActionItem("关闭气泡", R.drawable.ic_session_bubble) {
                    expanded = false
                    onBubble()
                }
            }
            HorizontalDivider()
            if (mode == InterfaceMode.Simple && !showAll) {
                ContextActionItem("展开全部操作", simpleIcon(AppIconName.ChevronDown)) { showAll = true }
                return@ContextActionMenu
            }
            for (action in focused) {
                val label =
                    when (action.id) {
                        ConversationActionId.Reference -> "引用会话"
                        ConversationActionId.Branches -> "相关分支"
                        else -> continue
                    }
                ContextActionItem(label, action.iconRes) {
                    expanded = false
                    action.onClick()
                }
            }
            if (!splitOpen && onToggleSplit != null) {
                ContextActionItem("分屏查看", simpleIcon(AppIconName.SplitV)) {
                    expanded = false
                    onToggleSplit()
                }
            }
            if (!bubbleOpen && onBubble != null) {
                ContextActionItem("悬浮气泡", R.drawable.ic_session_bubble) {
                    expanded = false
                    onBubble()
                }
            }
            if (mode == InterfaceMode.Advanced && !showAll) {
                ContextActionItem("整理与更多操作", simpleIcon(AppIconName.ChevronDown)) { showAll = true }
                return@ContextActionMenu
            }
            if (policy.canRename) {
                ContextActionItem("重命名", R.drawable.ic_edit) {
                    expanded = false
                    request(ChatEdit.Rename)
                }
            }
            val restriction = policy.shelfIssue?.let { " · ${it.label}" }.orEmpty()
            if (item != null && !archived && (policy.canPin || policy.shelfIssue != null)) {
                ContextActionItem((if (pinned) "取消置顶" else "置顶会话") + restriction, R.drawable.ic_pin, enabled = policy.canPin) {
                    expanded = false
                    mutations.onCloudPin?.invoke(item, !pinned)
                }
            }
            if (item != null && (policy.canArchive || policy.shelfIssue != null)) {
                ContextActionItem(
                    (if (archived) "恢复会话" else "归档会话") + restriction,
                    R.drawable.ic_archive,
                    enabled = policy.canArchive,
                ) {
                    expanded = false
                    mutations.onCloudArchive?.invoke(item, !archived)
                }
            }
            ContextActionItem("浏览器", R.drawable.ic_browser) {
                expanded = false
                showBrowser = true
            }
            ContextActionItem("最近对话和栏目", simpleIcon(AppIconName.Comment)) {
                expanded = false
                onRecents()
            }
            ContextActionItem("功能目录", simpleIcon(AppIconName.Menu)) {
                expanded = false
                onDirectory()
            }
            if (policy.canDelete) {
                HorizontalDivider()
                ContextActionItem("删除会话", R.drawable.ic_delete, destructive = true) {
                    expanded = false
                    request(ChatEdit.Delete)
                }
            }
        }
    }
    if (showBrowser) BrowserDialog { showBrowser = false }
    if (showTools) tools(actions.filterNot { it.id in directActions }) { showTools = false }
    val operation = edit ?: return
    SessionEditDialog(operation, item, editingId, mutations, policy) { edit = null }
}

@Composable
internal fun SessionEditDialog(
    operation: ChatEdit,
    item: SessionSidebarItem?,
    editingId: Pair<String, String>?,
    mutations: SidebarMutationCallbacks,
    policy: SidebarRowActionPolicy,
    initialTitle: String? = null,
    onSaved: () -> Unit = {},
    dismiss: () -> Unit,
) {
    val physical = item?.let(::resolveSidebarPhysicalSessionId)
    val deleting = operation == ChatEdit.Delete
    if (item == null || physical == null || editingId != physical || (if (deleting) !policy.canDelete else !policy.canRename)) {
        HermesConfirmDialog(
            title = "会话状态已变化",
            impact = "请重新选择操作。",
            confirmLabel = "知道了",
            onConfirm = { dismiss() },
            onDismiss = { dismiss() },
        )
        return
    }
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    var title by remember(editingId) { mutableStateOf(initialTitle?.takeIf { it.isNotBlank() } ?: item.title) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                if (deleting) "删除会话？" else "重命名会话",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (deleting) {
                    Text(
                        policy.deleteAssessment?.warningText.orEmpty(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                    )
                } else {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        enabled = !busy,
                        label = { Text("会话标题") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.error) }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = { dismiss() },
                    modifier = Modifier.weight(1f),
                )
                HermesButton(
                    text = if (deleting) "删除" else "保存",
                    style = if (deleting) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                    enabled = !busy && (deleting || title.isNotBlank() && title.trim() != item.title),
                    onClick = {
                        if (!busy) {
                            busy = true
                            error = null
                            scope.launch {
                                val result =
                                    if (deleting) {
                                        mutations.onDelete?.invoke(item)
                                    } else {
                                        mutations.onRename?.invoke(item, title.trim())
                                    }
                                if (result?.isSuccess == true) {
                                    onSaved()
                                    dismiss()
                                } else {
                                    error = if (deleting) "请先确认会话是否已删除" else "请检查会话标题是否已更改"
                                }
                                busy = false
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        },
    )
}
