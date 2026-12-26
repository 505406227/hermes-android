package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesIcon
import kotlinx.coroutines.CancellationException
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
    var showLayout by rememberSaveable { mutableStateOf(false) }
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
            ContextActionItem("菜单布局 · ${mode.label}", HermesIcon.Mode.drawableRes) {
                if (expanded) {
                    expanded = false
                    showLayout = true
                }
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
    if (showLayout) InterfacePresetDialog { showLayout = false }
    if (showBrowser) BrowserDialog { showBrowser = false }
    if (showTools) tools(actions.filterNot { it.id in directActions }) { showTools = false }
    val operation = edit ?: return
    SessionEditDialog(operation, item, editingId, mutations, policy) { edit = null }
}

/** A stable sidebar key can move to another physical tip after compression. */
internal class SessionEditReview(
    private val operation: ChatEdit,
    private val target: Pair<String, String>?,
    item: SessionSidebarItem?,
    retain: ((String, Set<String>) -> () -> Boolean)? = null,
) {
    val initialTitle = item?.title
    private val keys = item?.takeIf { operation == ChatEdit.Delete }?.deletionReviewKeys()

    private val retained =
        target?.let { (profile, id) ->
            retain?.invoke(profile, keys.orEmpty() + profileSessionKey(profile, id))
        }

    fun allows(
        item: SessionSidebarItem?,
        policy: SidebarRowActionPolicy,
    ): Boolean {
        if (target == null || item == null || resolveSidebarPhysicalSessionId(item) != target || retained?.invoke() == false) return false
        return when (operation) {
            ChatEdit.Rename -> policy.canRename
            ChatEdit.Delete ->
                policy.canDelete &&
                    policy.deleteAssessment?.canDelete == true &&
                    policy.deleteAssessment.warningText.isNotBlank() &&
                    item.title == initialTitle &&
                    item.deletionReviewKeys() == keys
        }
    }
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
    deleteTitle: String = "删除会话？",
    deleteLabel: String = "删除",
    dismiss: () -> Unit,
) {
    val deleting = operation == ChatEdit.Delete
    val review = remember(operation, editingId) { SessionEditReview(operation, editingId, item, mutations.retainEdit) }
    var expired by remember(review) { mutableStateOf(false) }
    val current by rememberUpdatedState(!expired && review.allows(item, policy))
    if (item == null || !current) {
        // Once withdrawn, a confirmation cannot reappear when access or an old row returns.
        SideEffect { expired = true }
        HermesConfirmDialog(
            title = "会话状态已变化",
            impact = "请核对会话列表，再重新选择操作。",
            confirmLabel = "知道了",
            onConfirm = { dismiss() },
            onDismiss = { dismiss() },
        )
        return
    }
    val scope = rememberCoroutineScope()
    val scheme = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val largeText = LocalDensity.current.fontScale >= 1.5f
    var title by remember(review) { mutableStateOf(initialTitle?.takeIf { it.isNotBlank() } ?: item.title) }
    var error by remember(review) { mutableStateOf<String?>(null) }
    var busy by remember(review) { mutableStateOf(false) }
    var finished by remember(review) { mutableStateOf(false) }

    fun canSubmit(): Boolean =
        !busy &&
            !finished &&
            !expired &&
            if (deleting) error == null else title.isNotBlank() && title.trim() != item.title

    fun cancelEdit() {
        if (busy || finished) return
        finished = true
        dismiss()
    }

    fun submit() {
        if (!current || !canSubmit()) return
        if (!review.allows(item, policy)) {
            expired = true
            return
        }
        val requested = title.trim()
        busy = true
        error = null
        if (deleting) haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        scope.launch {
            val result =
                try {
                    if (!current || !review.allows(item, policy)) {
                        expired = true
                        return@launch
                    }
                    if (deleting) {
                        mutations.onDelete?.invoke(item)
                    } else {
                        mutations.onRename?.invoke(item, requested)
                    }
                } catch (stop: CancellationException) {
                    throw stop
                } catch (failure: Exception) {
                    Result.failure(failure)
                } finally {
                    busy = false
                }
            if (!current) return@launch
            if (result?.isSuccess == true) {
                finished = true
                onSaved()
                dismiss()
            } else if (result?.exceptionOrNull() is SessionDeletionReviewChanged) {
                expired = true
            } else {
                error = if (deleting) "请先确认会话是否已删除" else "请检查会话标题是否已更改"
            }
        }
    }

    AlertDialog(
        onDismissRequest = ::cancelEdit,
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(28.dp),
        title = {
            Text(
                if (deleting) deleteTitle else "重命名会话",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = scheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).testTag("session-edit-body"),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (deleting) {
                        Text(
                            policy.deleteAssessment?.warningText.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                        )
                    } else {
                        if (item.title != review.initialTitle) {
                            Text("当前标题已更新为「${item.title}」。保存会覆盖这个标题。", style = MaterialTheme.typography.bodySmall)
                        }
                        OutlinedTextField(
                            value = title,
                            onValueChange = { if (!busy) title = it },
                            enabled = !busy,
                            label = { Text("会话标题") },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                error?.let {
                    Text(
                        it,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.error,
                    )
                }
            }
        },
        confirmButton = {
            val cancel: @Composable (Modifier) -> Unit = { modifier ->
                HermesButton(
                    text = "取消",
                    style = HermesButtonStyle.Tonal,
                    enabled = !busy,
                    onClick = ::cancelEdit,
                    modifier = modifier,
                )
            }
            val confirm: @Composable (Modifier) -> Unit = { modifier ->
                HermesButton(
                    text =
                        when {
                            deleting && busy -> "删除中…"
                            deleting -> deleteLabel
                            busy -> "保存中…"
                            else -> "保存"
                        },
                    style = if (deleting) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                    enabled = canSubmit(),
                    onClick = ::submit,
                    modifier = modifier,
                    maxLines = Int.MAX_VALUE,
                    centerWrappedLabel = true,
                )
            }
            if (largeText) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    confirm(Modifier.fillMaxWidth())
                    cancel(Modifier.fillMaxWidth())
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    cancel(Modifier.weight(1f))
                    confirm(Modifier.weight(1f))
                }
            }
        },
    )
}
