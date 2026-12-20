package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch

internal enum class ChatEdit { Rename, Delete }

private val directActions =
    listOf(ConversationActionId.Search, ConversationActionId.Share, ConversationActionId.Reference, ConversationActionId.Branches)

@Composable
internal fun ChatOverflowMenu(
    actions: List<ConversationAction>,
    target: () -> SessionSidebarItem?,
    organization: SessionOrganization,
    mutations: SidebarMutationCallbacks,
    onBubble: (() -> Unit)? = null,
    bubbleOpen: Boolean = false,
    tools: @Composable (List<ConversationAction>, () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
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
            onClick = { expanded = !expanded },
        )
        ContextActionMenu(expanded, { expanded = false }) {
            for (action in focused) {
                val label =
                    when (action.id) {
                        ConversationActionId.Search -> "查找聊天记录"
                        ConversationActionId.Share -> "分享"
                        ConversationActionId.Reference -> "引用会话"
                        ConversationActionId.Branches -> "相关分支"
                        else -> action.label
                    }
                ContextActionItem(label, action.iconRes) {
                    expanded = false
                    action.onClick()
                }
            }
            if (policy.canRename) {
                ContextActionItem("重命名", R.drawable.ic_edit) {
                    expanded = false
                    request(ChatEdit.Rename)
                }
            }
            if (focused.isNotEmpty() || policy.canRename) HorizontalDivider()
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
            if (onBubble != null) {
                ContextActionItem(if (bubbleOpen) "关闭气泡" else "悬浮气泡", R.drawable.ic_session_bubble) {
                    expanded = false
                    onBubble()
                }
            }
            ContextActionItem("浏览器", R.drawable.ic_browser) {
                expanded = false
                showBrowser = true
            }
            ContextActionItem("会话工具", R.drawable.ic_settings) {
                expanded = false
                showTools = true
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
    dismiss: () -> Unit,
) {
    val physical = item?.let(::resolveSidebarPhysicalSessionId)
    val deleting = operation == ChatEdit.Delete
    if (item == null || physical == null || editingId != physical || (if (deleting) !policy.canDelete else !policy.canRename)) {
        AlertDialog(
            onDismissRequest = { dismiss() },
            text = { Text("会话状态有变化，请重新选择操作。") },
            confirmButton = { TextButton(onClick = { dismiss() }) { Text("知道了") } },
        )
        return
    }
    val scope = rememberCoroutineScope()
    var title by remember(editingId) { mutableStateOf(item.title) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(if (deleting) "删除会话？" else "重命名会话") },
        text = {
            Column {
                if (deleting) {
                    Text(policy.deleteAssessment?.warningText.orEmpty())
                } else {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        enabled = !busy,
                        label = { Text("会话标题") },
                        singleLine = true,
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { dismiss() }) { Text("取消") } },
        confirmButton = {
            TextButton(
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
                                dismiss()
                            } else {
                                error = if (deleting) "请先确认会话是否已删除" else "请检查会话标题是否已更改"
                            }
                            busy = false
                        }
                    }
                },
            ) {
                if (deleting) Text("删除", color = MaterialTheme.colorScheme.error) else Text("保存")
            }
        },
    )
}
