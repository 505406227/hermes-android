package app.hermes.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Keep the actual stored receipt distinct from a verified group event fetched only for display. */
internal class ResultReadingTarget(
    val stored: TaskResult,
    val epoch: Long,
    private val preview: TaskResult = stored,
) {
    fun display(entry: TaskResult): TaskResult? {
        // Reading changes the badge. A successful storage check may add the formerly missing row.
        val expected =
            if (stored.storageIssue != null &&
                entry.storageIssue == null &&
                entry.rowId != null &&
                (stored.rowId == null || stored.rowId == entry.rowId)
            ) {
                stored.copy(
                    storageIssue = null,
                    rowId = entry.rowId,
                    body = if (stored.interrupted && !stored.hasReplyBody && entry.body.isNotBlank()) entry.body else stored.body,
                )
            } else {
                stored
            }
        if (expected.copy(unread = entry.unread) != entry) return null
        if (preview == stored) return entry
        if (entry.source.kind != ResultKind.Group ||
            entry.body.isNotBlank() ||
            preview.body.isBlank() ||
            preview.copy(source = preview.source.copy(title = stored.source.title), body = stored.body) != stored
        ) {
            return null
        }
        return preview.copy(unread = entry.unread)
    }
}

@Composable
internal fun visibleResultEntries(
    store: ResultInboxStore,
    caches: WorkspaceReadStores,
    groups: HostedGroups,
    profiles: Collection<String>?,
): List<TaskResult> {
    val state by store.state.collectAsState()
    val denied = mutableSetOf<String>()
    val accessible = state.entries.filter { it.source.visibleTo(profiles) }
    val scheduled = accessible.filter { it.source.kind == ResultKind.Schedule }
    for ((profile, items) in scheduled.groupBy { it.source.profile }) {
        val cache = caches.forProfile(profile)
        val access by cache.accessRevision.collectAsState()
        val blocked = items.filterNot { it.canReadScheduledContent(profile, cache) }.mapTo(hashSetOf()) { it.key }
        denied.addAll(blocked)
        LaunchedEffect(store, cache, access, blocked) {
            if (blocked.isNotEmpty()) {
                store.forget {
                    it.key in blocked ||
                        it.kind == ResultKind.Schedule &&
                        it.profile == profile &&
                        cache.cannotReadJob(
                            it.owner,
                        )
                }
            }
        }
    }
    val rooms = groups.rooms
    return accessible.filter { item ->
        item.key !in denied &&
            (
                item.source.kind != ResultKind.Group ||
                    rooms.any {
                        it.key == item.source.owner &&
                            it.profile == item.source.profile &&
                            it.members.isNotEmpty() &&
                            groups.canReadRoom(it)
                    }
            )
    }
}

@Composable
internal fun ResultBody(
    body: String,
    onRead: () -> Unit,
) {
    val acknowledge by rememberUpdatedState(onRead)
    var placed by remember(body) { mutableStateOf(false) }
    SelectionContainer {
        Text(
            text = body,
            modifier = Modifier.onGloballyPositioned { placed = it.isAttached && !it.boundsInWindow().isEmpty },
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    if (placed) WhileReaderFocused(body) { acknowledge() }
}

@Composable
internal fun ResultNoticeEffect(
    tap: ResultNoticeTap?,
    pending: () -> ResultNoticeTap?,
    vararg keys: Any?,
    review: suspend (ResultNoticeTap) -> Unit,
) {
    // The intent listener can set a tap during the initial apply, after this composition saw null.
    // A launch must consume only its own snapshot, never a newer tap from the listener.
    if (tap == null) return
    LaunchedEffect(tap, *keys) {
        if (pending() === tap) review(tap)
    }
}

@Composable
internal fun GroupNoticeProgress(
    retry: Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(if (retry) "暂时无法核对这条结果，请联网后重试。" else "正在核对这条结果…") },
        confirmButton = {
            if (retry) TextButton(onClick = onRetry) { Text("重试") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun ResultDialog(
    item: TaskResult,
    profiles: Collection<String>?,
    onRead: () -> Unit,
    onSource: (() -> Unit)?,
    onDismiss: () -> Unit,
    onCheckStorage: (suspend () -> Boolean)? = null,
    cachedOnly: Boolean = false,
) {
    if (!item.source.visibleTo(profiles) || item.source.kind == ResultKind.Schedule) return
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember(item.key) { mutableStateOf(false) }
    var unconfirmed by remember(item.key) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(item.source.title, color = scheme.onSurface) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HermesTonalBadge(
                    text = "${item.displayLabel} · ${resultTime(item.occurred)}",
                    tone = HermesBadgeTone.Secondary,
                    tabular = true,
                )
                if (cachedOnly) Text("暂时无法联网核实，仅显示本机保存的结果。")
                item.storageIssue?.let { issue ->
                    val notice =
                        if (item.interrupted && !item.hasReplyBody) {
                            "中断回执没有正文。请到原对话核对保存状态。"
                        } else {
                            issue.notice
                        }
                    Text(notice, color = scheme.onSurface, style = MaterialTheme.typography.bodyMedium)
                    if (onCheckStorage != null) {
                        TextButton(
                            enabled = !checking,
                            onClick = {
                                checking = true
                                scope.launch {
                                    try {
                                        unconfirmed = !onCheckStorage()
                                    } finally {
                                        checking = false
                                    }
                                }
                            },
                        ) { Text(if (checking) "正在核对…" else "核对保存状态") }
                        if (unconfirmed && !checking) {
                            Text(if (item.hasReplyBody) "尚未确认补记成功，原文仍在本机" else "尚未确认补记成功")
                        }
                    }
                    if (item.hasReplyBody) {
                        TextButton(onClick = { copyPlainTextSilently(context, "回答", item.body) }) {
                            Text(if (item.interrupted) "复制已收到的内容" else "复制完整回答")
                        }
                    }
                }
                Column(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .hermesSegmentedCard(index = 0, count = 1)
                            .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (item.body.isBlank() && item.source.kind == ResultKind.Group) {
                        Text("尚未取回正文，请查看原讨论。")
                    } else {
                        val fallback = if (item.interrupted) "请到原对话核对进度。部分操作可能已经执行。" else "本次任务没有正文"
                        ResultBody(item.body.ifBlank { fallback }, onRead)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        dismissButton = onSource?.let { open -> { TextButton(onClick = open) { Text("查看原讨论") } } },
        containerColor = scheme.surfaceContainerHigh,
    )
}
