package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class HistoryResyncInterleavingTest {
    // The oracle knows the complete physical transcript, not the client's merge algorithm.
    // Equal text deliberately gives no usable identity. Hidden rows count towards offsets.
    private data class Transcript(
        val ids: List<Long> = (1L..16L).toList(),
        val hidden: Set<Long> = emptySet(),
    ) {
        fun append() = copy(ids = ids + (ids.last() + 1))

        fun before(target: Long) = copy(ids = ids.takeWhile { it < target })

        fun page(offset: Int): HistoryPage {
            val end = ids.size - offset
            val start = (end - 4).coerceAtLeast(0)
            return HistoryPage(
                ids.subList(start, end).map { id ->
                    if (id in hidden) SessionMessage("hidden", "", serverId = id) else SessionMessage("user", "same", serverId = id)
                },
                start > 0,
            )
        }

        fun checkWindow(
            session: SessionState,
            first: Long,
        ) {
            val physical = ids.dropWhile { it < first }
            assertEquals(physical.filterNot { it in hidden }, session.messages.mapNotNull { it.serverId })
            assertEquals("next offset includes all hidden rows", physical.size, session.serverLoaded)
            assertEquals(first == ids.first(), session.noMore)
        }
    }

    private class Search : SessionHistorySearch {
        val recorded = mutableListOf<String>()

        override fun beginHistoryRead(
            storedId: String,
            offset: Int,
        ) = TranscriptPreviewRead(storedId, offset, TranscriptPreviewPass(), true)

        override fun forgetSession(
            scope: CoroutineScope,
            storedId: String,
        ) {
            error("no authoritative denial expected")
        }

        override suspend fun restoreKnownNotices(
            storedId: String,
            messages: List<SessionMessage>,
        ) = messages

        override suspend fun recordHistory(
            storedId: String,
            messages: List<SessionMessage>,
            latestPageHasMore: Boolean,
            read: TranscriptPreviewRead,
        ) {
            recorded += storedId
        }
    }

    private lateinit var state: ChatState
    private lateinit var session: SessionState
    private val key = profileSessionKey("alpha", "chat")
    private val search = Search()
    private val verified = mutableListOf<List<Long?>>()
    private val paused = ComposerQueue(listOf(QueuedPrompt("waiting", "same")), paused = true)
    private var allowed = true
    private var grant = 1L

    @Before fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        state = ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())).apply { logged = true }
        session = state.trackSession("chat", "alpha")
        state.currentKey = session.key
        assertTrue(session.saveComposer(paused, "draft"))
    }

    @After fun close() {
        state.appScope.cancel()
        Dispatchers.resetMain()
    }

    private suspend fun threePages(log: Transcript) {
        session.applyLatestPage(log.page(0))
        for (expected in listOf(4, 8)) {
            assertTrue(
                loadEarlierMessages(session) { sid, offset ->
                    assertEquals("chat", sid)
                    assertEquals(expected, offset)
                    log.page(offset)
                },
            )
        }
        log.checkWindow(session, 5L)
    }

    private fun response(log: Transcript): MockResponse {
        val page = log.page(0)
        val rows =
            page.messages.joinToString(",") { row ->
                val role = if (row.role == "hidden") "system" else row.role
                """{"id":${row.serverId},"role":"$role","content":"same"}"""
            }
        return MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody(
                """
                {"profile":"alpha","session_id":"chat","messages":[$rows],
                 "pagination":{"order":"latest","limit":$PAGE_SIZE,"offset":0,"has_more":${page.hasMore}}}
                """.trimIndent(),
            )
    }

    // Hold the real Dashboard request at the loopback server. Return only after loader
    // publication completes. Any extra request, including a write, fails this boundary.
    private suspend fun readOnce(
        log: Transcript,
        whileInFlight: () -> Unit = {},
    ) {
        withDashboardTestApi { server, api ->
            withTimeout(15_000L) {
                coroutineScope {
                    val loader =
                        SessionHistoryLoader(
                            api,
                            state,
                            this,
                            state.authGeneration,
                            search,
                            { allowed },
                            { error("unexpected authentication change") },
                            onVerifiedRows = { target, page ->
                                assertTrue(target === session)
                                verified += page.messages.map { it.serverId }
                            },
                            readGrant = { grant },
                        )
                    loader.requestSessionHistory(session, force = true)
                    val request = withContext(Dispatchers.IO) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
                    try {
                        assertEquals("GET", request.method)
                        assertEquals("/api/sessions/chat/messages", request.requestUrl?.encodedPath)
                        assertEquals("alpha", request.requestUrl?.queryParameter("profile"))
                        assertEquals("0", request.requestUrl?.queryParameter("offset"))
                        whileInFlight()
                    } finally {
                        server.enqueue(response(log))
                    }
                }
            }
            assertEquals(1, server.requestCount)
        }
        assertEquals("draft", session.input)
        assertEquals(paused, session.queue)
        assertNull(session.queueDispatch(true, NativeSessionActivity.Idle))
        assertNull(session.live)
    }

    @Test fun forcedRefreshPreservesThreePagesAndUnconfirmedSameText() =
        runBlocking {
            val log = Transcript(hidden = setOf(6L, 10L))
            threePages(log)
            val local = ChatMsg("user", listOf(Part.Text("same")), localSubmissionId = "unconfirmed")
            session.messages = session.messages + local
            val next = log.append()
            readOnce(next)
            next.checkWindow(session, 5L)
            assertEquals(listOf("unconfirmed"), session.messages.filter { it.serverId == null }.map { it.localSubmissionId })
            assertTrue(loadEarlierMessages(session) { _, offset -> next.page(offset) })
            next.checkWindow(session, 1L)
        }

    @Test fun reachedBeginningSurvivesRepeatedDesktopAppendAndRefreshWithoutAnOlderRead() =
        runBlocking {
            var log = Transcript(hidden = setOf(2L, 6L, 10L, 15L))
            threePages(log)
            assertTrue(
                loadEarlierMessages(session) { sid, offset ->
                    assertEquals("chat", sid)
                    assertEquals(12, offset)
                    log.page(offset)
                },
            )
            log.checkWindow(session, 1L)
            assertTrue(session.reachedBeginning)
            val token = session.loadMoreToken
            val unwanted = mutableListOf<Int>()
            repeat(3) {
                log = log.append()
                assertTrue(log.page(0).hasMore)
                readOnce(log)
                log.checkWindow(session, 1L)
                assertTrue(session.reachedBeginning)
                assertFalse(
                    loadEarlierMessages(session) { _, offset ->
                        unwanted += offset
                        null
                    },
                )
                assertTrue(unwanted.isEmpty())
                assertFalse(session.loadingMore)
            }
            assertEquals(token, session.loadMoreToken)
            assertEquals(3, verified.size)
        }

    @Test fun forcedRefreshPublishesVerifiedRowsAndHistorySearch() =
        runBlocking {
            val log = Transcript()
            readOnce(log)
            log.checkWindow(session, 13L)
            assertEquals(listOf(key), search.recorded)
            assertEquals(listOf(log.ids.takeLast(4)), verified)
        }

    @Test fun normalRefreshCountsHiddenRowsFromOlderPagesExactlyOnce() =
        runBlocking {
            val log = Transcript(hidden = setOf(6L, 10L, 15L))
            threePages(log)
            val next = log.append()
            repeat(2) {
                readOnce(next)
                next.checkWindow(session, 5L)
            }
        }

    @Test fun olderPageReturningAfterDesktopAppendCannotOverwriteNewerOffset() =
        runBlocking {
            val log = Transcript()
            threePages(log)
            val delayed = CompletableDeferred<HistoryPage>()
            val old =
                async(start = CoroutineStart.UNDISPATCHED) {
                    loadEarlierMessages(session) { _, offset ->
                        assertEquals(12, offset)
                        delayed.await()
                    }
                }
            assertTrue(session.loadingMore)
            val next = log.append()
            session.applyLatestPage(next.page(0))
            delayed.complete(log.page(12))
            old.await()
            assertFalse(session.loadingMore)
            // Rejecting the obsolete page is valid too, provided a fresh read bridges the gap.
            if (!session.noMore) {
                assertTrue(loadEarlierMessages(session) { _, offset -> next.page(offset) })
            }
            next.checkWindow(session, 1L)
        }

    @Test fun oldAccountResponseCannotPopulateSameNamedNewSession() =
        runBlocking {
            val log = Transcript()
            threePages(log)
            readOnce(log.append()) {
                state.authGeneration++
                state.sessions.remove(session.key)
                state.order.remove(session.key)
                state.currentKey = state.trackSession("chat", "alpha").key
            }
            assertTrue(state.current !== session)
            assertTrue(state.current.messages.isEmpty())
            assertTrue(search.recorded.isEmpty())
            assertTrue(verified.isEmpty())
            log.checkWindow(session, 5L)
        }

    @Test fun revokeAndRegrantBeforeReplyDoesNotRestoreStaleRowsOrStartQueue() =
        runBlocking {
            val log = Transcript()
            threePages(log)
            session.cachedPreview = session.messages
            readOnce(log.append()) {
                allowed = false
                clearRevokedProfileHistory(state.sessions.values) { allowed }
                grant++
                allowed = true
                clearRevokedProfileHistory(state.sessions.values) { allowed }
            }
            assertTrue(session.messages.isEmpty())
            assertTrue(session.cachedPreview.isEmpty())
            assertEquals(0, session.serverLoaded)
            assertTrue(search.recorded.isEmpty())
            assertTrue(verified.isEmpty())
        }

    @Test fun latePageAfterRewindCannotReviveRowsOrStrandPagination() =
        runBlocking {
            val log = Transcript()
            threePages(log)
            val inserted =
                loadEarlierMessages(session) { _, offset ->
                    session.applyLocalRewindState(targetMessageId = 13L, newHeadId = 12L)
                    log.page(offset)
                }
            assertFalse(inserted)
            val after = log.before(13L)
            after.checkWindow(session, 5L)
            assertFalse("a new read must be possible after rewind", session.loadingMore)
            assertTrue(loadEarlierMessages(session) { _, offset -> after.page(offset) })
            after.checkWindow(session, 1L)
        }

    @Test fun obsoleteOffsetCannotClearANewWindowButCurrentDenialsStillRevokeAccess() =
        runBlocking {
            val newer = Transcript((1L..25L).toList())
            for (code in listOf(403, 404)) {
                for (stale in listOf(true, false)) {
                    session.applyLatestPage(Transcript().page(0), replaceExisting = true)
                    val forgotten = mutableListOf<String>()
                    val index =
                        object : SessionHistorySearch by search {
                            override fun forgetSession(
                                scope: CoroutineScope,
                                storedId: String,
                            ) {
                                forgotten += storedId
                            }
                        }
                    withDashboardTestApi { server, api ->
                        withTimeout(15_000L) {
                            val loader =
                                SessionHistoryLoader(
                                    api,
                                    state,
                                    this,
                                    state.authGeneration,
                                    index,
                                    { allowed },
                                    { error("unexpected authentication change") },
                                    readGrant = { grant },
                                )
                            val read =
                                async(start = CoroutineStart.UNDISPATCHED) {
                                    loadEarlierMessages(session) { sid, offset ->
                                        loader.loadHistoryPage(profileSessionKey("alpha", sid), offset, pagination = session)
                                    }
                                }
                            try {
                                val request = withContext(Dispatchers.IO) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
                                assertEquals("GET", request.method)
                                assertEquals("4", request.requestUrl?.queryParameter("offset"))
                                if (stale) session.applyLatestPage(newer.page(0))
                            } finally {
                                server.enqueue(MockResponse().setResponseCode(code).setBody("{}"))
                            }
                            assertFalse(read.await())
                            assertEquals(1, server.requestCount)
                        }
                    }
                    assertFalse(session.loadingMore)
                    if (stale) {
                        newer.checkWindow(session, 22L)
                        assertFalse(session.previewUnavailable)
                        assertTrue(forgotten.isEmpty())
                    } else {
                        assertTrue(session.previewUnavailable)
                        assertTrue(session.messages.isEmpty())
                        assertTrue(key in forgotten)
                    }
                    assertTrue(search.recorded.isEmpty())
                    assertNull(session.queueDispatch(true, NativeSessionActivity.Idle))
                }
            }
        }

    @Test fun delayedDenialFromBeforeRewindCannotEraseTheRetainedPrefix() =
        runBlocking {
            for (code in listOf(403, 404)) {
                val log = Transcript()
                session.applyLatestPage(log.page(0), replaceExisting = true)
                assertTrue(loadEarlierMessages(session) { _, offset -> log.page(offset) })
                withDashboardTestApi { server, api ->
                    withTimeout(15_000L) {
                        coroutineScope {
                            val loader =
                                SessionHistoryLoader(
                                    api,
                                    state,
                                    this,
                                    state.authGeneration,
                                    search,
                                    { allowed },
                                    { error("unexpected authentication change") },
                                    readGrant = { grant },
                                )
                            val read = async(Dispatchers.IO) { loader.fetchHistory(key, 8) }
                            try {
                                val request = withContext(Dispatchers.IO) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
                                assertEquals("GET", request.method)
                                assertEquals("8", request.requestUrl?.queryParameter("offset"))
                                session.applyLocalRewindState(targetMessageId = 13L, newHeadId = 12L)
                                loader.invalidateSessionReads(session.knownSessionKeys())
                            } finally {
                                server.enqueue(MockResponse().setResponseCode(code).setBody("{}"))
                            }
                            assertTrue(read.await() is SessionMessagesOutcome.Failure)
                            assertEquals(1, server.requestCount)
                            log.before(13L).checkWindow(session, 9L)
                            assertEquals(paused, session.queue)
                            assertEquals("draft", session.input)
                            assertTrue(search.recorded.isEmpty())
                        }
                    }
                }
            }
        }
}
