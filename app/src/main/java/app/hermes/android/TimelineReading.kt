package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One conversation owns its bookmarks, cursor, question mode and return position. */
internal class TimelineReading(
    context: Context,
    private val api: Api,
    private val state: ChatState,
    account: String,
    private val session: SessionState,
    sprint: SprintWorkspaceController,
    private val tasks: TaskAccess,
    private val canRead: () -> Boolean,
    private val unauthorized: (Int) -> Unit,
    private val resources: (() -> Resources)? = null,
) {
    private val bound = TimelineLocation(session.key, null).boundTo(session)
    private val login = state.authGeneration
    private val profile = session.botProfile
    private val sid = session.historySessionId
    private val owner = profile?.let(tasks::owner)
    private val unchanged = profile?.let { sprint.captureSessionRecheck(it, session.knownSessionKeys() + listOfNotNull(sid)) }
    private val bookmarkScope = profile?.let { TimelineBookmarkScope(account, it, session.sessionId ?: session.key) }
    private val store = ConversationTimelineBookmarkStore(context, account)
    private val client by lazy { ConversationTimelineClient(api.origin, api.authenticatedHttpClient, { api.identity }) }
    private val loadMutex = Mutex()
    val navigator = ConversationTimelineNavigator()
    var bookmarks by mutableStateOf(bookmarkScope?.let(store::bookmarksFor).orEmpty())
        private set
    var index by mutableStateOf<RemoteTimelineIndex?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var unsupported by mutableStateOf(false)
        private set

    fun current(): Boolean =
        state.logged &&
            state.authGeneration == login &&
            state.current === session &&
            session.hostedRoomKey == null &&
            bound.belongsTo(session) &&
            canRead() &&
            unchanged?.invoke() != false &&
            (owner == null || tasks.retains(owner, sid))

    fun locate(node: ConversationTimelineNode): TimelineLocation? {
        if (!current()) return null
        return navigator.destination(session, node, index?.entries.orEmpty())?.copy(readAllowed = ::current)
    }

    fun restore(): TimelineLocation? {
        if (!current()) return null
        navigator.questionsOnlyReadingMode = false
        return navigator.returnDestination(session)?.copy(readAllowed = ::current)
    }

    fun toggle(node: ConversationTimelineNode) {
        if (!current()) return
        val scope = bookmarkScope
        if (scope == null || node.id.startsWith("local:")) {
            bookmarks = if (node.id in bookmarks) bookmarks - node.id else bookmarks + node.id
            return
        }
        bookmarks = store.toggle(scope, node.id) + bookmarks.filter { it.startsWith("local:") }
    }

    suspend fun load(manual: Boolean = true) {
        loadMutex.withLock {
            if (unsupported || !current() || index?.complete == true) return@withLock
            if (profile == null || sid == null || owner == null || !tasks.retains(owner, sid)) {
                if (manual) error = "暂时无法核对服务器对话。仍可查看已载入的提问。"
                return@withLock
            }
            val service = api.services.rest("/api/sessions/$sid/timeline", profile = profile)
            val route = api.services.epochFor(service)

            fun guard() {
                if (!current() || !tasks.retains(owner, sid) || route != api.services.epochFor(service)) {
                    throw CancellationException("时间轴来源已改变")
                }
                api.services.requireRead(service, manual = manual)
            }
            busy = true
            if (manual) error = null
            try {
                val resumeCursor = index?.cursor?.takeIf { client.hasCursor(profile, sid, it) }
                val page = client.fetchIndex(sid, profile, afterRowId = resumeCursor, guard = ::guard)
                if (current() && route == api.services.epochFor(service)) {
                    index = page
                    error = null
                }
            } catch (cancelled: CancellationException) {
                if (manual && current()) error = "已停止读取。请重试。"
                throw cancelled
            } catch (failure: Exception) {
                if (!current()) return@withLock
                val code = (failure as? ApiException)?.httpCode
                if (code == 404 || code == 405) unsupported = true
                error =
                    when (code) {
                        401 -> "请重新登录。"
                        403 -> "无权读取这条对话的提问目录。"
                        404, 405 -> "服务未提供提问目录。可在对话中上翻。"
                        429 -> "请求过多。请稍后重试。"
                        else ->
                            if (failure is ServiceReadDeferred) {
                                resources?.invoke()?.let { failure.localizedMessage(it) } ?: failure.message
                            } else {
                                "尚未读到完整目录。检查连接后重试。"
                            }
                    }
                if (code == 401) unauthorized(login)
            } finally {
                busy = false
            }
        }
    }

    /** Progressively pulls every page of `/api/sessions/{id}/timeline` so the right-edge rail covers the whole conversation. */
    suspend fun loadAllProgressively(maxPages: Int = 20) {
        var pages = 0
        while (current() && !unsupported && error == null && index?.complete != true && pages < maxPages) {
            val beforeCursor = index?.cursor
            val beforeCount = index?.entries?.size ?: 0
            load(manual = false)
            if (error != null || !current()) break
            pages++
            val after = index
            if (after == null || after.complete || (after.cursor == beforeCursor && after.entries.size == beforeCount)) break
            delay(80L)
        }
    }

    fun revealQuestion(
        location: TimelineLocation?,
        onRequestLocation: (TimelineLocation) -> Unit,
    ): Boolean =
        revealTimelineQuestion(
            location = location,
            isCurrent = current(),
            currentSession = state.current,
            ownerSession = session,
            onRequestLocation = onRequestLocation,
        )
}

internal fun revealTimelineQuestion(
    location: TimelineLocation?,
    isCurrent: Boolean,
    currentSession: SessionState,
    ownerSession: SessionState,
    onRequestLocation: (TimelineLocation) -> Unit,
): Boolean {
    if (location != null && isCurrent && location.belongsTo(currentSession)) {
        onRequestLocation(location)
        return true
    }
    if (currentSession === ownerSession) {
        ownerSession.queueNotice = "消息已变化。请重新选择。"
    }
    return false
}

@Composable
internal fun rememberTimelineReading(
    api: Api,
    accountKey: String,
    state: ChatState,
    sprint: SprintWorkspaceController,
    taskAccess: TaskAccess,
    access: RootSessionAccessPolicy,
    historyLoader: SessionHistoryLoader,
    session: SessionState,
    showVerifiedHistory: Boolean,
    onUnauthorized: (Int) -> Unit,
    resources: () -> Resources,
): TimelineReading {
    val appContext = LocalContext.current.applicationContext
    return remember(
        taskAccess,
        session,
        session.botProfile,
        session.historySessionId,
        session.sessionId,
        session.accessRevision,
        session.historyEpoch,
        showVerifiedHistory,
    ) {
        TimelineReading(
            appContext,
            api,
            state,
            accountKey,
            session,
            sprint,
            taskAccess,
            canRead = {
                showVerifiedHistory &&
                    access.canDisplayProfile(session.botProfile) &&
                    !access.isSessionDenied(session) &&
                    !historyLoader.crossesForkBoundary(session)
            },
            unauthorized = onUnauthorized,
            resources = resources,
        )
    }
}

@Composable
internal fun SessionQuestionTimeline(
    session: SessionState,
    reading: TimelineReading,
    reveal: (TimelineLocation?) -> Unit,
    branch: (ChatMsg) -> Unit,
    search: (String) -> Unit,
    dismiss: () -> Unit,
) {
    val initial = remember { reading }
    if (reading !== initial || !reading.current()) {
        androidx.compose.runtime.LaunchedEffect(Unit) { dismiss() }
        return
    }
    val scope = rememberCoroutineScope()
    val entries = reading.index?.entries.orEmpty()
    val visible = session.displayHistory
    val marks = reading.bookmarks
    val nodes =
        remember(visible, marks, entries) {
            mergeTimelineWithServerIndex(deriveLoadedTimelineNodes(visible, marks), entries, marks)
        }
    ConversationTimelineSheet(
        nodes = nodes,
        activeIndex = session.activeQuestion(nodes),
        questionsOnlyReadingMode = reading.navigator.questionsOnlyReadingMode,
        canReturnToPreviousPosition = reading.navigator.canReturnToPreviousPosition,
        hasMoreTimelineHistory = !reading.unsupported && !session.noMore && reading.index?.complete != true,
        loadingTimelineHistory = reading.busy,
        timelineError = reading.error,
        onJumpToNode = { reveal(reading.locate(it)) },
        onReturnToPreviousPosition = { reveal(reading.restore()) },
        onToggleQuestionsOnly = { if (reading.current()) reading.navigator.questionsOnlyReadingMode = it },
        onToggleBookmark = reading::toggle,
        onBranchFromNode = { node ->
            val original = node.original?.let(session::displayedOriginal)
            if (reading.current() && original?.serverId != null && node.serverRowId == original.serverId) {
                branch(original)
            } else {
                session.queueNotice = "消息已变化。请重新选择。"
            }
        },
        onSearchInConversation = { query -> if (reading.current()) search(query) },
        onLoadMoreTimelineHistory = { scope.launch { reading.load() } },
        onDismiss = dismiss,
    )
}
