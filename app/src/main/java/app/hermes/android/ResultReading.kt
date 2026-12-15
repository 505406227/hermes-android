package app.hermes.android

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest

/** A wrapper can hide the Activity. Use the actual screen lifecycle, including dialog focus changes. */
@Composable
internal fun WhileReaderFocused(
    vararg keys: Any,
    observe: suspend () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    LaunchedEffect(lifecycle, window, *keys) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { window.isWindowFocused }.collectLatest { focused ->
                if (focused) observe()
            }
        }
    }
}

@Composable
internal fun ResultReading(
    store: ResultInboxStore?,
    rows: List<TaskResult>,
    reading: ChatReadingLayout,
    scroll: ScrollState,
) {
    if (store == null || rows.isEmpty()) return
    WhileReaderFocused(store, rows, reading, scroll) {
        snapshotFlow {
            reading.revision
            val visible = reading.capture(scroll.value, scroll.viewportSize)?.candidates.orEmpty()
            rows
                .filter { result ->
                    val mark =
                        ReadingRow(
                            "assistant",
                            result.rowId,
                            result.source.task.takeIf { result.source.kind == ResultKind.Native },
                            result.source.started,
                        )
                    visible.any {
                        it.row.matches(mark) && (it.part?.startsWith("body:") == true || it.part?.startsWith("failure:") == true)
                    }
                }.map { it.key }
        }.collect { visible -> visible.forEach(store::read) }
    }
}

/** Pending requests live in the dock. Measuring its switch button alone must not consume a notice. */
@Composable
internal fun VisibleRequestCard(
    store: MessageReadState?,
    request: MessageRequest?,
    content: @Composable () -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    if (visible && store != null && request != null && !store.hasRead(request.key)) {
        WhileReaderFocused(store, request.key) { store.read(listOf(request.key)) }
    }
    Box(
        Modifier.fillMaxWidth().onGloballyPositioned {
            visible = it.isAttached && !it.boundsInWindow().isEmpty
        },
    ) { content() }
}

internal fun HostedGroupAction.listKey(): String = listOf(kind, memberId, taskId, generation, requestId).joinToString("\u0000")

@Composable
internal fun GroupRequestReading(
    store: MessageReadState?,
    room: HostedGroupRoom,
    actions: List<HostedGroupAction>,
    list: LazyListState,
) {
    if (store == null || actions.isEmpty()) return
    WhileReaderFocused(store, room.key, actions, list) {
        val requests = actions.associate { it.listKey() to it.messageRequest(room)?.key }
        snapshotFlow {
            list.layoutInfo.visibleItemsInfo.mapNotNull { requests[it.key as? String] }
        }.collect(store::read)
    }
}

@Composable
internal fun GroupResultReading(
    store: ResultInboxStore,
    room: HostedGroupRoom,
    list: LazyListState,
    events: List<HostedGroupEvent>,
) {
    val state by store.state.collectAsState()
    val unread =
        state.entries.filter {
            it.unread && it.source.kind == ResultKind.Group && it.source.owner == room.key && it.source.profile == room.profile
        }
    if (unread.isEmpty()) return
    WhileReaderFocused(store, unread, events, list) {
        val bySequence = events.associateBy { it.seq }
        snapshotFlow {
            list.layoutInfo.visibleItemsInfo.mapNotNullTo(hashSetOf()) { visible ->
                (visible.key as? Long)?.let { bySequence[it]?.id }
            }
        }.collect { ids -> unread.filter { it.eventId in ids }.forEach { store.read(it.key) } }
    }
}
