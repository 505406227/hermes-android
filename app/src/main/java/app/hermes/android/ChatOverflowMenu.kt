package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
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
    splitOpen: Boolean = false,
    onToggleSplit: (() -> Unit)? = null,
    reminder: @Composable (() -> Unit) -> Unit = {},
    tools: @Composable (List<ConversationAction>, () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var showTools by remember { mutableStateOf(false) }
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
            contentDescription = "更多会话操作",
            onClick = { expanded = !expanded },
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = RoundedCornerShape(18.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            modifier = Modifier.widthIn(min = 196.dp, max = 272.dp),
        ) {
            for (action in focused) {
                val label =
                    when (action.id) {
                        ConversationActionId.Search -> "查找聊天记录"
                        ConversationActionId.Share -> "分享"
                        ConversationActionId.Reference -> "引用会话"
                        ConversationActionId.Branches -> "相关分支"
                        else -> action.label
                    }
                ChatMenuItem(label, action.iconRes) {
                    expanded = false
                    action.onClick()
                }
            }
            if (policy.canRename) {
                ChatMenuItem("重命名", R.drawable.ic_edit) {
                    expanded = false
                    request(ChatEdit.Rename)
                }
            }
            if (focused.isNotEmpty() || policy.canRename) HorizontalDivider()
            if (item != null && policy.canPin && !archived) {
                ChatMenuItem(if (pinned) "取消置顶" else "置顶会话", R.drawable.ic_pin) {
                    expanded = false
                    mutations.onCloudPin?.invoke(item, !pinned)
                }
            }
            if (item != null && policy.canArchive) {
                ChatMenuItem(if (archived) "恢复会话" else "归档会话", R.drawable.ic_archive) {
                    expanded = false
                    mutations.onCloudArchive?.invoke(item, !archived)
                }
            }
            reminder { expanded = false }
            if (onToggleSplit != null) {
                ChatMenuItem(if (splitOpen) "关闭分屏" else "打开分屏", R.drawable.ic_review) {
                    expanded = false
                    onToggleSplit()
                }
            }
            ChatMenuItem("会话工具", R.drawable.ic_settings) {
                expanded = false
                showTools = true
            }
            if (policy.canDelete) {
                HorizontalDivider()
                ChatMenuItem("删除会话", R.drawable.ic_delete, destructive = true) {
                    expanded = false
                    request(ChatEdit.Delete)
                }
            }
        }
    }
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
                                error = result?.exceptionOrNull()?.message ?: "操作未完成，请刷新后核对。"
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

@Composable
internal fun ChatMenuItem(
    label: String,
    icon: Int,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    DropdownMenuItem(
        text = { Text(label, color = color) },
        leadingIcon = { Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(19.dp), tint = color) },
        onClick = onClick,
    )
}
