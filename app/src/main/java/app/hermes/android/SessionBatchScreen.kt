package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SessionBatchScreen(
    access: SessionBatchAccess,
    directory: List<DirectorySession> = emptyList(),
    fromDrawer: List<SessionSidebarItem>? = null,
    onClose: (Set<String>) -> Unit,
) {
    val controller = remember(access.controller, fromDrawer?.map { it.key }) {
        val targets = fromDrawer?.mapNotNull { item ->
            item.resolvedProfileName()?.let(access.owner)?.let { BatchTarget.from(item, it) }
        } ?: directory.mapNotNull { row ->
            row.storedSessionId.sessionProfile()?.let(access.owner)?.let { BatchTarget.from(row, it) }
        }
        SessionBatchController(access, targets, selected = if (fromDrawer == null) emptySet() else targets.mapTo(mutableSetOf()) { it.key })
    }
    val scope = rememberCoroutineScope()
    val action = controller.reviewing
    val drawer = fromDrawer != null
    val back = {
        when {
            controller.busy -> controller.stop()
            controller.reviewing != null -> controller.backToSelection()
            else -> onClose(controller.keys.filterTo(mutableSetOf()) { controller.rows[it]?.phase == BatchPhase.Deleted })
        }
    }
    val keys = controller.keys
    val sameNames = remember(controller) {
        keys.groupingBy { controller.rows.getValue(it).target.let { t -> t.profile to t.title } }
            .eachCount().filterValues { it > 1 }.keys
    }
    val selected = controller.selection
    val listing = rememberLazyListState()
    val reviewing = if (action != null) rememberLazyListState() else null
    val visibleKeys = controller.visibleKeys
    val canSelect = action == null && !controller.busy
    val scheme = MaterialTheme.colorScheme
    WorkspaceDialog(onClose = back) {
        Column(
            Modifier.alignInBatchWindow().testTag("session-batch"),
        ) {
            HermesPageTopBar(if (drawer) "删除对话" else "批量管理对话", back)
            LazyColumn(
                state = reviewing ?: listing,
                modifier = Modifier.fillMaxWidth().weight(1f).testTag("session-batch-list"),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    val missing = (fromDrawer?.size ?: 0) - keys.size
                    if (action == null && missing > 0) Text("$missing 项无法核对。请返回并刷新列表。", color = scheme.error)
                    if (keys.isEmpty()) {
                        Text("没有可管理的对话。请先打开 Bot 的对话列表。", color = scheme.onSurfaceVariant)
                    } else {
                        Text(
                            when {
                                action == SessionBatchAction.DELETE ->
                                    "将从服务器永久删除待确认的对话、压缩历史和关联子会话。其他设备也无法恢复。"
                                action == SessionBatchAction.ARCHIVE -> "归档后可在已归档对话中找到。"
                                action?.field == "unread" -> "只更改服务器上的已读标记。手机通知不会改变。"
                                action != null -> "仅修改待确认的对话。"
                                drawer -> "有草稿或任务的对话会保留。核对后再确认删除。"
                                else -> "选择服务器上的对话。一次最多 $MAX_BULK_DELETE_BATCH 条。"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (action == SessionBatchAction.DELETE) scheme.error else scheme.onSurfaceVariant,
                        )
                    }
                }
                if (canSelect && keys.isNotEmpty()) {
                    item {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            HermesButton(
                                if (keys.size > MAX_BULK_DELETE_BATCH) "选前 $MAX_BULK_DELETE_BATCH 条" else "全选",
                                { controller.selectAll(false) }, style = HermesButtonStyle.Text,
                            )
                            HermesButton("清空选择", { controller.selectAll(true) }, style = HermesButtonStyle.Text, enabled = selected.isNotEmpty())
                            val reversible = controller.lastChange.count { controller.rows[it]?.undo != null }
                            if (reversible > 0) {
                                HermesButton(
                                    "撤销上次修改（$reversible 条）",
                                    { scope.launch { controller.undoLast() } },
                                    style = HermesButtonStyle.Tonal, maxLines = 2,
                                )
                            }
                        }
                        if (!drawer) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                for (choice in SessionBatchAction.entries.filter { it != SessionBatchAction.DELETE }) {
                                    HermesButton(
                                        choice.label, { scope.launch { controller.review(choice) } },
                                        style = HermesButtonStyle.Tonal, enabled = selected.isNotEmpty(),
                                    )
                                }
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .toggleable(controller.keepPinned, role = Role.Checkbox, onValueChange = controller::protectPinned),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Checkbox(controller.keepPinned, onCheckedChange = null)
                            Text("删除时保留置顶对话", style = MaterialTheme.typography.bodyMedium)
                        }
                        HermesButton(
                            "核对要删除的对话", { scope.launch { controller.review(SessionBatchAction.DELETE) } },
                            style = HermesButtonStyle.Text, destructive = true, enabled = selected.isNotEmpty(), maxLines = 2,
                        )
                    }
                }
                if (action == SessionBatchAction.DELETE && !controller.keepPinned) {
                    item { Text("包括置顶对话及其关联记录。", color = scheme.error) }
                }
                item {
                    Text(
                        if (action != null) {
                            "本次核对 ${visibleKeys.size} 条 · 待确认 ${controller.prepared.size} 条"
                        } else {
                            "已选 ${selected.size} · 已完成 ${controller.completed.size}"
                        },
                        style = MaterialTheme.typography.labelLarge,
                        color = scheme.onSurfaceVariant,
                    )
                }
                items(visibleKeys, key = { it }) { key ->
                    val row = controller.rows.getValue(key)
                    val visible = controller.visible(row)
                    val enabled = canSelect && row.phase != BatchPhase.Deleted && (visible || key in selected)
                    BatchSelectionRow(
                        row, visible, key in selected, enabled, action != null, { controller.toggle(key) },
                        sameName = (row.target.profile to row.target.title) in sameNames,
                        onUndo = { scope.launch { controller.undo(key) } },
                    )
                }
            }
            if (controller.busy || action != null) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (controller.busy) {
                        HermesButton(if (controller.stopping) "正在停止" else "停止后续操作", controller::stop, enabled = !controller.stopping)
                    } else {
                        val count = controller.prepared.size
                        HermesButton("重新选择", controller::backToSelection, style = HermesButtonStyle.Text)
                        if (count != 0 && action != null) {
                            HermesButton(
                                "确认${action.label}（$count 条）", { scope.launch { controller.confirm() } },
                                style = if (action == SessionBatchAction.DELETE) HermesButtonStyle.Danger else HermesButtonStyle.Primary,
                                maxLines = 2,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun Modifier.alignInBatchWindow(): Modifier =
    this.then(Modifier.widthIn(max = 760.dp).fillMaxSize())

@Composable
private fun BatchSelectionRow(
    row: BatchRow,
    visible: Boolean,
    selected: Boolean,
    enabled: Boolean,
    reviewing: Boolean,
    toggle: () -> Unit,
    sameName: Boolean,
    onUndo: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val reviewed = row.snapshot
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .then(if (reviewing) Modifier else Modifier.toggleable(
                    selected, enabled = enabled, role = Role.Checkbox, onValueChange = { toggle() },
                ))
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!reviewing) Checkbox(selected, onCheckedChange = null, enabled = enabled)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (visible) {
                    val title = (reviewed?.title ?: row.target.title).ifBlank { "未命名对话" }
                    var expanded by remember(title, reviewing) { mutableStateOf(false) }
                    var truncated by remember(title, reviewing) { mutableStateOf(false) }
                    Text(
                        title,
                        style = MaterialTheme.typography.titleSmall,
                        color = scheme.onSurface,
                        maxLines = if (expanded) Int.MAX_VALUE else 3,
                        overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                        onTextLayout = { if (!expanded) truncated = it.hasVisualOverflow },
                    )
                    val flags = buildList {
                        add(row.target.profile)
                        if (reviewed?.pinned ?: row.target.pinned) add("置顶")
                        if (reviewed?.archived ?: row.target.archived) add("已归档")
                        when (if (reviewed != null) reviewed.unread else row.target.unread) {
                            true -> add("未读")
                            false -> add("已读")
                            null -> add("已读状态待核实")
                        }
                    }
                    Text(flags.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                    if (reviewing || sameName || truncated) {
                        Text(
                            "对话编号 ${row.target.id}",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant,
                        )
                    }
                    if (reviewing && (expanded || truncated)) {
                        HermesButton(
                            if (expanded) "收起标题" else "查看完整标题",
                            { expanded = !expanded }, style = HermesButtonStyle.Text, maxLines = 2,
                        )
                    }
                }
                if (row.status.isNotBlank() || !visible) {
                    val denied = !visible && row.phase != BatchPhase.Deleted
                    Text(
                        if (denied) "对话已不可访问" else row.status,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (denied || row.phase == BatchPhase.Rejected || row.phase == BatchPhase.Unconfirmed) {
                            scheme.error
                        } else {
                            scheme.primary
                        },
                    )
                }
            }
        }
        if (enabled && row.undo != null) {
            HermesButton("撤销此项", onUndo, style = HermesButtonStyle.Text)
        }
    }
}
