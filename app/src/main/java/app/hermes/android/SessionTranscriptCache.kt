package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive

internal data class TranscriptFingerprint(
    val transcriptId: String,
    val lastActiveAt: Long,
    val messageCount: Int,
)

/** Stores successful latest pages within one login generation and shares their in-flight requests. */
internal class SessionTranscriptCache(
    private val scope: CoroutineScope,
    private val maxPages: Int = DIRECTORY_LIMIT,
    private val maxCachedBytes: Long = 4L * 1024 * 1024,
    private val backgroundLimit: Int = 2,
    private val fetch: suspend (id: String, manual: Boolean) -> SessionMessagesOutcome,
) {
    private data class SavedPage(
        val fingerprint: TranscriptFingerprint?,
        val page: HistoryPage,
        val bytes: Long,
    ) {
        val latest: ChatMsg? by lazy { mapHistory(page.messages).lastVisibleMessage() }
    }

    private class Request(
        val fingerprint: TranscriptFingerprint,
        val result: Deferred<SessionMessagesOutcome>,
        val foregroundWaiters: MutableSet<Any> = mutableSetOf(),
    ) {
        val isForeground: Boolean get() = foregroundWaiters.isNotEmpty()
    }

    private data class Attempt(
        val fingerprint: TranscriptFingerprint,
        val failed: Boolean = false,
    )

    private val lock = Any()
    private val pages = LinkedHashMap<String, SavedPage>()
    private var cachedBytes = 0L
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()

    /** Read-only projection of already fetched pages. Neither starts a fetch nor touches LRU order. */
    fun summaries(): Map<TranscriptFingerprint, ChatMsg> {
        val snapshot = synchronized(lock) { pages.values.toList() }
        return snapshot
            .mapNotNull { entry ->
                val fingerprint = entry.fingerprint ?: return@mapNotNull null
                entry.latest?.let { fingerprint to it }
            }.toMap()
    }

    private val requests = mutableMapOf<String, Request>()
    private val background = mutableSetOf<Deferred<SessionMessagesOutcome>>()
    private val candidates = LinkedHashMap<String, TranscriptFingerprint>()
    private val attempted = mutableMapOf<String, Attempt>()
    private val oversized = LinkedHashMap<String, TranscriptFingerprint>()

    init {
        require(maxPages > 0 && maxCachedBytes > 0 && backgroundLimit > 0)
    }

    /** The last successful page is still useful while a newer version loads or fails. */
    fun peek(transcriptId: String): HistoryPage? = synchronized(lock) { touchPage(transcriptId)?.page }

    fun peek(fingerprint: TranscriptFingerprint): HistoryPage? =
        synchronized(lock) {
            val id = fingerprint.transcriptId
            if (pages[id]?.fingerprint == fingerprint) touchPage(id)?.page else null
        }

    suspend fun load(
        fingerprint: TranscriptFingerprint,
        force: Boolean = false,
        manual: Boolean = false,
    ): SessionMessagesOutcome {
        val id = fingerprint.transcriptId
        val waiter = Any()
        val (request, replaced) =
            synchronized(lock) {
                val current = requests[id]
                if (!force && current?.fingerprint == fingerprint) {
                    current.foregroundWaiters.add(waiter)
                    background.remove(current.result)
                    return@synchronized current to null
                }
                val cached = touchPage(id)
                if (!force && cached?.fingerprint == fingerprint) {
                    return SessionMessagesOutcome.Success(cached.page.messages, cached.page.hasMore)
                }
                if (id in candidates) {
                    candidates[id] = fingerprint
                    attempted[id] = Attempt(fingerprint)
                }
                newRequest(fingerprint, foreground = true, manual = manual, waiter = waiter) to current
            }
        replaced?.result?.cancel()
        return try {
            request.result.await()
        } finally {
            val cancelOrphan =
                synchronized(lock) {
                    request.foregroundWaiters.remove(waiter)
                    if (request.foregroundWaiters.isEmpty() && requests[id] === request) {
                        val keepAsPrefetch =
                            candidates[id] == request.fingerprint &&
                                background.size < backgroundLimit
                        if (keepAsPrefetch) {
                            background.add(request.result)
                            false
                        } else {
                            requests.remove(id)
                            if (attempted[id]?.fingerprint == request.fingerprint) attempted.remove(id)
                            background.remove(request.result)
                            true
                        }
                    } else {
                        false
                    }
                }
            if (cancelOrphan) {
                request.result.cancel()
                pump()
            }
        }
    }

    /** A successful directory check may retry failed reads, once within that check. */
    fun prefetch(
        fingerprints: List<TranscriptFingerprint>,
        retryFailed: Boolean = false,
    ) {
        val obsolete =
            synchronized(lock) {
                candidates.clear()
                fingerprints.asSequence().distinctBy { it.transcriptId }.take(DIRECTORY_LIMIT).forEach {
                    candidates[it.transcriptId] = it
                }
                attempted.entries.removeAll { (id, attempt) ->
                    candidates[id] != attempt.fingerprint || (retryFailed && attempt.failed)
                }
                removeRequests { request ->
                    val wanted = candidates[request.fingerprint.transcriptId]
                    if (wanted == null) !request.isForeground else wanted != request.fingerprint
                }
            }
        obsolete.forEach { it.cancel() }
        pump()
    }

    /** A click that joined a prefetch keeps its request when the directory is suspended. */
    fun pausePrefetch() {
        val cancelled =
            synchronized(lock) {
                candidates.clear()
                removeRequests { !it.isForeground }
            }
        cancelled.forEach { it.cancel() }
    }

    /** Discards cached pages and cancels requests matching [shouldEvict] (optionally keeping [keepRequest]). */
    fun evictWhere(
        keepRequest: Job? = null,
        shouldEvict: (String) -> Boolean,
    ) {
        val cancelled =
            synchronized(lock) {
                val removedRequests = removeRequests { shouldEvict(it.fingerprint.transcriptId) && it.result !== keepRequest }
                candidates.keys.removeAll(shouldEvict)
                attempted.keys.removeAll(shouldEvict)
                oversized.keys.removeAll(shouldEvict)
                val removedPages = pages.keys.filter(shouldEvict)
                removedPages.forEach { key ->
                    pages.remove(key)?.let { cachedBytes = (cachedBytes - it.bytes).coerceAtLeast(0L) }
                }
                if (removedPages.isNotEmpty()) changes.value++
                removedRequests
            }
        cancelled.forEach { it.cancel() }
    }

    /** Discards all pages and invalidates even uncooperative requests from the old login. */
    fun clear() {
        val cancelled =
            synchronized(lock) {
                val all = (requests.values.map { it.result } + background).toSet()
                requests.clear()
                background.clear()
                candidates.clear()
                attempted.clear()
                oversized.clear()
                pages.clear()
                changes.value++
                cachedBytes = 0
                all
            }
        cancelled.forEach { it.cancel() }
    }

    private fun removeRequests(predicate: (Request) -> Boolean): List<Deferred<SessionMessagesOutcome>> =
        requests.values.filter(predicate).map { request ->
            val stamp = request.fingerprint
            requests.remove(stamp.transcriptId)
            if (attempted[stamp.transcriptId]?.fingerprint == stamp) attempted.remove(stamp.transcriptId)
            request.result
        }

    private fun pump() {
        if (!scope.isActive) return
        val jobs =
            synchronized(lock) {
                buildList {
                    repeat((backgroundLimit - background.size).coerceAtLeast(0)) {
                        val next =
                            candidates.values.firstOrNull { stamp ->
                                val id = stamp.transcriptId
                                id !in requests &&
                                    attempted[id]?.fingerprint != stamp &&
                                    pages[id]?.fingerprint != stamp &&
                                    oversized[id] != stamp
                            } ?: return@buildList
                        attempted[next.transcriptId] = Attempt(next)
                        add(newRequest(next, foreground = false).result)
                    }
                }
            }
        jobs.forEach { it.start() }
    }

    private fun newRequest(
        fingerprint: TranscriptFingerprint,
        foreground: Boolean,
        manual: Boolean = false,
        waiter: Any? = null,
    ): Request {
        val id = fingerprint.transcriptId
        val result =
            scope.async(start = CoroutineStart.LAZY) {
                val outcome = fetch(id, manual)
                coroutineContext.ensureActive()
                synchronized(lock) {
                    if (requests[id]?.result !== coroutineContext[Job]) throw CancellationException("History request superseded")
                    if (outcome is SessionMessagesOutcome.Success) savePage(fingerprint, outcome)
                    if (outcome is SessionMessagesOutcome.Failure && candidates[id] == fingerprint) {
                        attempted[id] = Attempt(fingerprint, failed = true)
                    }
                }
                outcome
            }
        val waiters = if (foreground && waiter != null) mutableSetOf(waiter) else mutableSetOf()
        val request = Request(fingerprint, result, waiters)
        requests[id] = request
        if (!foreground) background.add(result)
        result.invokeOnCompletion {
            synchronized(lock) {
                if (requests[id] === request) requests.remove(id)
                background.remove(result)
            }
            pump()
        }
        return request
    }

    private fun touchPage(id: String): SavedPage? = pages.remove(id)?.also { pages[id] = it }

    private fun savePage(
        fingerprint: TranscriptFingerprint,
        outcome: SessionMessagesOutcome.Success,
    ) {
        val id = fingerprint.transcriptId
        val bytes =
            64 +
                outcome.messages.sumOf { message ->
                    256L + 2 * (
                        message.content.length.toLong() + message.reasoning.length + message.role.length +
                            message.timestamp.orEmpty().length + message.displayKind.orEmpty().length +
                            message.toolName.orEmpty().length + message.toolCallId.orEmpty().length
                    )
                }
        if (bytes > maxCachedBytes) {
            // Remember a single oversized page independently of candidate visibility.
            oversized.remove(id)
            oversized[id] = fingerprint
            if (oversized.size > DIRECTORY_LIMIT) oversized.remove(oversized.keys.first())
            val old = pages[id]
            if (old?.fingerprint == fingerprint) {
                pages[id] = old.copy(fingerprint = null)
                changes.value++
            }
            return
        }

        oversized.remove(id)
        pages.remove(id)?.let { cachedBytes -= it.bytes }
        pages[id] = SavedPage(fingerprint, HistoryPage(outcome.messages, outcome.hasMore), bytes)
        cachedBytes += bytes

        while (cachedBytes > maxCachedBytes || pages.size > maxPages) {
            val oldest = pages.entries.iterator()
            cachedBytes -= oldest.next().value.bytes
            oldest.remove()
        }
        changes.value++
    }
}
