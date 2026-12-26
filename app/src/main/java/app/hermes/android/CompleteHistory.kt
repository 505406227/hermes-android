package app.hermes.android

import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.yield

/** The pane owns this job. Share the chat reader's offset, page lock, and identity checks. */
internal suspend fun completeParentHistory(
    session: SessionState,
    page: suspend (String, Int) -> HistoryPage?,
) {
    val sid = session.historySessionId ?: return
    val epoch = session.historyEpoch

    fun current() =
        session.historySessionId == sid &&
            session.historyEpoch == epoch &&
            !session.noMore &&
            !session.previewUnavailable &&
            !session.historyRetrying &&
            !session.directoryOpening &&
            session.historyError == null &&
            session.forkPreview.isEmpty()
    var previous: List<SessionMessage>? = null
    while (current()) {
        if (session.loadingMore) {
            snapshotFlow { session.loadingMore }.first { !it }
            continue
        }
        val offset = session.serverLoaded
        loadEarlierMessages(session) { source, start ->
            if (!current()) return@loadEarlierMessages null
            val next = page(source, start) ?: return@loadEarlierMessages null
            if (!current() || next.messages == previous) return@loadEarlierMessages null
            previous = next.messages
            next
        }
        if (session.serverLoaded <= offset) return
        yield()
    }
}

/** Present the newest page immediately. Count raw rows, including hidden records and overlaps. */
internal suspend fun readSubagentHistory(
    cached: List<SessionMessage>?,
    current: () -> Boolean,
    fetch: suspend (Int) -> SessionMessagesOutcome,
    publish: (List<SessionMessage>, Boolean) -> Unit,
    failure: (SessionMessagesOutcome.Failure) -> Unit,
    unauthorized: () -> Unit,
) {
    var offset = 0
    var previous: List<SessionMessage>? = null
    var loaded = emptyList<SessionMessage>()
    var oldest: Long? = null
    val evictedIds = hashSetOf<Long>()
    var driftRetries = 0
    while (current()) {
        currentCoroutineContext().ensureActive()
        val outcome = fetch(offset)
        currentCoroutineContext().ensureActive()
        if (!current()) return
        when (outcome) {
            SessionMessagesOutcome.Unauthorized -> return unauthorized()
            is SessionMessagesOutcome.Failure -> return failure(outcome)
            is SessionMessagesOutcome.Success -> {
                val page = outcome.messages
                if (page.isNotEmpty() && page == previous) {
                    // A server ignoring offset must not spin or mark a partial history complete.
                    return failure(SessionMessagesOutcome.Failure("", retryable = true))
                }
                previous = page
                val first = page.mapNotNull { it.serverId }.minOrNull()
                val drifted = pageDriftedPastAnchor(first, oldest)
                if (drifted) {
                    driftRetries++
                    if (driftRetries > MAX_PAGE_DRIFT_RETRIES) {
                        return failure(SessionMessagesOutcome.Failure("", retryable = true))
                    }
                } else {
                    driftRetries = 0
                }
                page.filter { it.role == "hidden" }.mapNotNullTo(evictedIds) { it.serverId }
                val incoming = if (drifted) page.filter { it.role == "hidden" } else page
                loaded = mergeSubagentThreadMessages(loaded, incoming, prepend = true)
                if (!drifted && first != null) oldest = first
                val more = outcome.hasMore && page.isNotEmpty()
                // Preserve already readable, older cached rows until the server confirms the end.
                val boundary = oldest ?: first
                val earlier =
                    if (more && boundary != null && cached != null) {
                        cached.filter { it.serverId != null && it.serverId < boundary && it.serverId !in evictedIds }
                    } else {
                        emptyList()
                    }
                publish(earlier + loaded, more)
                if (!more) return
                offset += page.size
                yield()
            }
        }
    }
}
