package app.hermes.android

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
    val context = LocalContext.current
    val lock = remember(context) { AndroidPhoneLock(context) }
    LaunchedEffect(lifecycle, window, lock, *keys) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { window.isWindowFocused }.collectLatest { focused ->
                if (focused && lock.unlocked()) observe()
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
    val access = session.accessRevision
    val context = LocalContext.current
    val lock = remember(context) { AndroidPhoneLock(context) }
    WhileReaderFocused(store, rows, reading, scroll, session, sid, profile, relay, access) {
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
            if (session.previewUnavailable ||
                session.botProfile != profile ||
                session.historySessionId != sid ||
                session.accessRevision != access ||
                session.stale ||
                session.showingPreview ||
                !lock.unlocked()
            ) {
                return@collect
            }
            keys.forEach(store::read)
            if (profile != null && sid != null && ids.isNotEmpty()) {
                store.seeRelay(profile, sid, false, ids.map { "row:$it" })
            }
        }
    }
}

/** A drawer can cover a still-focused transcript even before its selected anchor changes. */
internal val LocalDrawerLeavesChatVisible = compositionLocalOf<() -> Boolean> { { true } }

/** A measured card cannot be read or acknowledged under another page, drawer or side sheet. */
@Composable
internal fun VisibleRequestCard(
    store: MessageReadState?,
    request: MessageRequest?,
    onVisible: (suspend (() -> Boolean) -> Unit)? = null,
    permitted: () -> Boolean = { true },
    content: @Composable () -> Unit,
) {
    var visible by remember(request?.key) { mutableStateOf(false) }
    val currentStore by rememberUpdatedState(store)
    val latestPermission by rememberUpdatedState(permitted)
    val window = LocalWindowInfo.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    if (visible && store != null && request != null && permitted()) {
        val context = LocalContext.current
        WhileReaderFocused(store, request.key, onVisible != null) {
            fun foreground() =
                visible &&
                    currentStore === store &&
                    window.isWindowFocused &&
                    lifecycle.currentState == Lifecycle.State.RESUMED &&
                    latestPermission()
            if (!foreground()) return@WhileReaderFocused
            store.read(listOf(request.key))
            if (request.profile != null && request.session != null && foreground()) {
                ResultInboxStore.get(context, store.owner).seeRelay(request.profile, request.session, true, listOf(request.section))
            }
            if (foreground()) onVisible?.invoke(::foreground)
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
