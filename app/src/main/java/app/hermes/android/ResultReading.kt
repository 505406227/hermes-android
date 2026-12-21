package app.hermes.android

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.collectLatest

/** A wrapper can hide the Activity. Use the actual screen lifecycle, including dialog focus changes. */
@Composable
internal fun WhileReaderFocused(
    vararg keys: Any?,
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
    session: SessionState,
) {
    if (store == null) return
    val profile = session.botProfile
    val sid = session.historySessionId
    val relay =
        remember(store, session, profile, sid) {
            profile != null && sid != null && store.tracksRelay(profile)
        }
    if (rows.isEmpty() && !relay) return
    WhileReaderFocused(store, rows, reading, scroll, session, sid, profile, relay) {
        snapshotFlow {
            reading.revision
            val visible =
                reading
                    .capture(scroll.value, scroll.viewportSize)
                    ?.candidates
                    .orEmpty()
                    .filter { it.part?.startsWith("body:") == true || it.part?.startsWith("failure:") == true }
            val matched =
                rows.filter { result ->
                    val mark =
                        ReadingRow(
                            "assistant",
                            result.rowId,
                            result.source.task.takeIf { result.source.kind == ResultKind.Native },
                            result.source.started,
                        )
                    visible.any { it.row.matches(mark) }
                }
            val ids =
                if (relay) {
                    buildSet {
                        for (mark in visible) if (mark.row.role == "assistant") mark.row.server?.let(::add)
                        for (result in matched) {
                            if (result.source.profile == profile && result.source.storedId == sid) result.rowId?.let(::add)
                        }
                    }
                } else {
                    emptySet()
                }
            matched.map { it.key } to ids
        }.collect { (keys, ids) ->
            if (session.previewUnavailable || session.botProfile != profile || session.historySessionId != sid) return@collect
            keys.forEach(store::read)
            if (profile != null && sid != null && ids.isNotEmpty()) {
                store.seeRelay(profile, sid, false, ids.map { "row:$it" })
            }
        }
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
    if (visible && store != null && request != null) {
        val context = LocalContext.current
        WhileReaderFocused(store, request.key) {
            store.read(listOf(request.key))
            if (request.profile != null && request.session != null) {
                ResultInboxStore.get(context, store.owner).seeRelay(request.profile, request.session, true, listOf(request.section))
            }
        }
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
    messages: List<HostedGroupEvent>,
    list: LazyListState,
    permitted: DeliveryPermission = { true },
) {
    val state by store.state.collectAsState()
    val keys =
        state.entries
            .asSequence()
            .filter { it.unread && it.source.kind == ResultKind.Group && it.source.owner == room.key && it.source.profile == room.profile }
            .associate { it.eventId to it.key }
    if (keys.isEmpty()) return
    WhileReaderFocused(store, room.key, keys, messages, list) {
        val bySequence = messages.associate { it.seq to keys[it.id] }
        snapshotFlow {
            list.layoutInfo.visibleItemsInfo
                .mapNotNull { bySequence[it.key as? Long] }
                .toSet()
        }.collect { if (permitted()) store.readAll(it) }
    }
}
