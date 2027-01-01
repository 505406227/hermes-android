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
import java.util.concurrent.atomic.AtomicInteger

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

    private fun response(
        log: Transcript,
        offset: Int = 0,
        profile: String = "alpha",
    ): MockResponse {
        val page = log.page(offset)
        val rows =
            page.messages.joinToString(",") { row ->
                val role = if (row.role == "hidden") "system" else row.role
                """{"id":${row.serverId},"role":"$role","content":"same"}"""
            }
        return MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody(
                """
                {"profile":"$profile","session_id":"chat","messages":[$rows],
                 "pagination":{"order":"latest","limit":$PAGE_SIZE,"offset":$offset,"has_more":${page.hasMore}}}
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

    @Test fun serverReportedFork404NeverEvictsParentOrRedirectsArchivedForkHistory() =
        runBlocking {
            val parentKey = profileSessionKey("alpha", "parent")
            val childKey = profileSessionKey("alpha", "child")
            val archivedChildKey = profileSessionKey("alpha", "arch-child")
            val parentEntry =
                DirectorySession(
                    parentKey,
                    setOf(parentKey, childKey, archivedChildKey),
                    "Parent",
                    10L,
                    false,
                    source = "gateway",
                )
            val childEntry =
                DirectorySession(
                    childKey,
                    setOf(childKey),
                    "Child",
                    12L,
                    false,
                    branchedFrom = "parent",
                    source = "gateway",
                )
            val archivedChild =
                DirectorySession(
                    archivedChildKey,
                    setOf(archivedChildKey),
                    "ArchivedChild",
                    11L,
                    false,
                    archived = true,
                    branchedFrom = "parent",
                    source = "gateway",
                )
            state.knownForkLinks = emptyList()
            state.directory = SessionDirectory(stored = listOf(parentEntry, childEntry))
            val parentSession =
                state.trackSession("parent", "alpha", exactSlotOnly = true).apply {
                    applyLatestPage(Transcript().page(0), replaceExisting = true)
                }
            val unavailable = mutableListOf<String>()
            val forgotten = mutableListOf<String>()
            val recordingSearch =
                object : SessionHistorySearch {
                    override fun beginHistoryRead(
                        storedId: String,
                        offset: Int,
                    ) = search.beginHistoryRead(storedId, offset)

                    override fun forgetSession(
                        scope: CoroutineScope,
                        storedId: String,
                    ) {
                        forgotten += storedId
                    }

                    override suspend fun restoreKnownNotices(
                        storedId: String,
                        messages: List<SessionMessage>,
                    ) = search.restoreKnownNotices(storedId, messages)

                    override suspend fun recordHistory(
                        storedId: String,
                        messages: List<SessionMessage>,
                        latestPageHasMore: Boolean,
                        read: TranscriptPreviewRead,
                    ) = search.recordHistory(storedId, messages, latestPageHasMore, read)
                }
            withDashboardTestApi { server, api ->
                withTimeout(15_000L) {
                    coroutineScope {
                        val loader =
                            SessionHistoryLoader(
                                api,
                                state,
                                this,
                                state.authGeneration,
                                recordingSearch,
                                { allowed },
                                { error("unexpected authentication change") },
                                onSessionUnavailable = { unavailable += it },
                                readGrant = { grant },
                                archivedEntries = { listOf(archivedChild) },
                            )
                        // L7: archived server-reported fork must not redirect to parent.
                        assertEquals(archivedChildKey, loader.fingerprint(archivedChildKey).transcriptId)

                        server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
                        val out = loader.fetchHistory(childKey, 0)
                        assertTrue(out is SessionMessagesOutcome.Failure)
                        assertEquals(listOf(childKey), unavailable)
                        assertEquals(listOf(childKey), forgotten)
                        assertFalse(parentSession.previewUnavailable)
                        assertEquals(listOf(13L, 14L, 15L, 16L), parentSession.messages.map { it.serverId })
                    }
                }
            }
        }

    @Test fun serverReportedFork404QuarantinesMixedSessionBeforeOnSessionUnavailablePersists() =
        runBlocking {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val parentKey = profileSessionKey("alpha", "parent")
            val childKey = profileSessionKey("alpha", "child")
            val parentEntry =
                DirectorySession(parentKey, setOf(parentKey), "Parent", 10L, false, source = "gateway")
            val childEntry =
                DirectorySession(childKey, setOf(childKey), "Child", 12L, false, branchedFrom = "parent", source = "gateway")
            state.knownForkLinks = emptyList()
            state.directory = SessionDirectory(stored = listOf(parentEntry, childEntry))
            val mixed =
                state.trackSession("parent", "alpha", exactSlotOnly = true).apply {
                    storedSessionId = "child"
                    sourceChannel = "gateway"
                    input = "keep-mixed"
                }
            val unavailable = mutableListOf<String>()
            val forgotten = mutableListOf<String>()
            val recordingSearch =
                object : SessionHistorySearch {
                    override fun beginHistoryRead(
                        storedId: String,
                        offset: Int,
                    ) = search.beginHistoryRead(storedId, offset)

                    override fun forgetSession(
                        scope: CoroutineScope,
                        storedId: String,
                    ) {
                        forgotten += storedId
                    }

                    override suspend fun restoreKnownNotices(
                        storedId: String,
                        messages: List<SessionMessage>,
                    ) = search.restoreKnownNotices(storedId, messages)

                    override suspend fun recordHistory(
                        storedId: String,
                        messages: List<SessionMessage>,
                        latestPageHasMore: Boolean,
                        read: TranscriptPreviewRead,
                    ) = search.recordHistory(storedId, messages, latestPageHasMore, read)
                }
            var persistedRow: SavedSession? = null
            withDashboardTestApi { server, api ->
                withTimeout(15_000L) {
                    coroutineScope {
                        val loader =
                            SessionHistoryLoader(
                                api,
                                state,
                                this,
                                state.authGeneration,
                                recordingSearch,
                                { allowed },
                                { error("unexpected authentication change") },
                                onSessionUnavailable = { key ->
                                    unavailable += key
                                    val editor = prefs.edit()
                                    writeSavedSessionIndex(
                                        editor,
                                        sessionRowsForPersist(state.order, state.sessions),
                                        readSavedSessionIndex(prefs),
                                    )
                                    assertTrue(editor.commit())
                                    persistedRow = readSavedSessionIndex(prefs).entries.singleOrNull { it.sid == "parent" }
                                },
                                readGrant = { grant },
                                archivedEntries = { emptyList() },
                            )
                        server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
                        val out = loader.fetchHistory(childKey, 0)
                        assertTrue(out is SessionMessagesOutcome.Failure)
                        assertEquals(listOf(childKey), unavailable)
                        assertEquals(listOf(childKey), forgotten)
                        assertTrue(mixed.forkQuarantined)
                        assertEquals(SessionWritePolicy.PendingSourceVerification, mixed.writePolicy)
                        val saved = requireNotNull(persistedRow)
                        assertTrue(saved.forkQuarantined)
                        assertTrue(saved.sourceUnverified)
                        assertEquals("keep-mixed", mixed.input)
                    }
                }
            }
        }

    private fun bindOldAlias(): SessionState {
        val child = session
        session = state.trackSession("parent", "alpha", exactSlotOnly = true)
        state.currentKey = session.key
        assertTrue(session.saveComposer(paused, "draft"))
        session.storedSessionId = "chat"
        state.directory = SessionDirectory(stored = listOf(DirectorySession(key, setOf(key), "Child", 7L, false)))
        return child
    }

    private fun confirmFork() {
        val row = state.directory.sessions().single()
        state.directory = SessionDirectory(stored = listOf(row.copy(branchedFrom = "parent")))
    }

    @Test fun inFlightChildHistoryDoesNotEnterItsParentWhenForkEvidenceArrives() =
        runBlocking {
            val child = bindOldAlias()
            readOnce(Transcript(), ::confirmFork)
            assertTrue(session.messages.isEmpty())
            assertTrue(verified.isEmpty())
            assertNull(session.historyRequest)
            assertNull(session.appliedHistory)
            assertEquals("draft", child.input)
            assertEquals(paused, child.queue)
        }

    @Test fun aWarmChildPageCannotPopulateTheParentsMixedEditor() =
        runBlocking {
            val child = bindOldAlias()
            confirmFork()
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
                        server.enqueue(response(Transcript()))
                        val version = loader.fingerprint(key)
                        assertTrue(loader.transcripts.load(version) is SessionMessagesOutcome.Success)
                        assertEquals(1, server.requestCount)
                        loader.requestSessionHistory(session)
                        assertTrue(session.messages.isEmpty())
                        assertTrue(session.cachedPreview.isEmpty())
                        assertNull(session.appliedHistory)
                        assertEquals("draft", session.input)
                        assertEquals(paused, session.queue)
                        loader.requestSessionHistory(child)
                        assertEquals(version, child.appliedHistory)
                        assertEquals(listOf(13L, 14L, 15L, 16L), child.messages.map { it.serverId })
                        assertEquals(1, server.requestCount)
                    }
                }
            }
        }

    @Test fun aLinearCompressionStillDeliversTheNewerPhysicalPageToItsEditor() =
        runBlocking {
            bindOldAlias()
            readOnce(Transcript())
            assertEquals(1, verified.size)
            assertEquals(listOf(13L, 14L, 15L, 16L), session.messages.map { it.serverId })
        }

    private suspend fun olderPageWithFork(
        knownBeforeRequest: Boolean,
        learnedDuringRequest: Boolean,
    ) {
        val child = bindOldAlias()
        session.applyLatestPage(Transcript().page(0))
        if (knownBeforeRequest) confirmFork()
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
                    val older = response(Transcript(), offset = 4)
                    if (!learnedDuringRequest) server.enqueue(older)
                    val read =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            loadEarlierMessages(session) { sid, offset ->
                                loader.loadHistoryPage(profileSessionKey("alpha", sid), offset, pagination = session)
                            }
                        }
                    if (learnedDuringRequest) {
                        try {
                            val request = withContext(Dispatchers.IO) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
                            assertEquals("GET", request.method)
                            assertEquals("4", request.requestUrl?.queryParameter("offset"))
                            confirmFork()
                        } finally {
                            server.enqueue(older)
                        }
                    }
                    val accepted = read.await()
                    assertEquals(if (knownBeforeRequest) 0 else 1, server.requestCount)
                    if (learnedDuringRequest || knownBeforeRequest) {
                        assertFalse(accepted)
                        assertTrue(session.messages.none { (it.serverId ?: Long.MAX_VALUE) <= 12L })
                    } else {
                        assertTrue(accepted)
                        assertEquals((9L..16L).toList(), session.messages.map { it.serverId })
                    }
                }
            }
        }
        assertFalse(session.loadingMore)
        for (editor in listOf(session, child)) {
            assertEquals(paused, editor.queue)
            assertEquals("draft", editor.input)
            assertNull(editor.live)
        }
    }

    @Test fun noPaginationRequestIsSentForAnAlreadyMixedFork() =
        runBlocking { olderPageWithFork(knownBeforeRequest = true, learnedDuringRequest = false) }

    @Test fun latePhysicalPageIsNotPrependedAfterTheForkBecomesKnown() =
        runBlocking { olderPageWithFork(knownBeforeRequest = false, learnedDuringRequest = true) }

    @Test fun anOrdinaryCompressedEditorCanStillScrollThroughItsOlderPages() =
        runBlocking { olderPageWithFork(knownBeforeRequest = false, learnedDuringRequest = false) }

    @Test fun localRaceOn200NeverReturnsSynthetic404OrClearsHistory() =
        runBlocking {
            val log = Transcript()
            session.applyLatestPage(log.page(0), replaceExisting = true)
            val keptIds = session.messages.map { it.serverId }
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
                        val read = async(Dispatchers.IO) { loader.fetchHistory(key, 0) }
                        try {
                            val request = withContext(Dispatchers.IO) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
                            assertEquals("GET", request.method)
                            loader.invalidateSessionReads(session.knownSessionKeys())
                        } finally {
                            server.enqueue(response(log))
                        }
                        val out = read.await() as SessionMessagesOutcome.Failure
                        assertEquals(0, out.httpCode)
                        assertTrue(out.retryable)
                        assertFalse(session.previewUnavailable)
                        assertEquals(keptIds, session.messages.map { it.serverId })
                    }
                }
            }
        }

    @Test fun archiveOnlyLinearTipFingerprintDoesNotRedirectToActiveRoot() =
        runBlocking {
            val rootKey = profileSessionKey("alpha", "root")
            val tipKey = profileSessionKey("alpha", "tip")
            val activeRoot =
                DirectorySession(
                    sessionId = rootKey,
                    aliases = setOf(rootKey, tipKey),
                    title = "Root",
                    startedAt = 20L,
                    running = false,
                    storedSessionId = rootKey,
                    source = "gateway",
                )
            val archivedTip =
                DirectorySession(
                    sessionId = tipKey,
                    aliases = setOf(tipKey),
                    title = "Tip",
                    startedAt = 10L,
                    running = false,
                    storedSessionId = tipKey,
                    archived = true,
                    source = "gateway",
                )
            var archived = listOf(archivedTip)
            state.directory = SessionDirectory(stored = listOf(activeRoot))
            withDashboardTestApi { _, api ->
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
                        archivedEntries = { archived },
                    )
                assertEquals(tipKey, loader.fingerprint(tipKey).transcriptId)
                val previous = profileSessionKey("alpha", "previous")
                archived = listOf(archivedTip.copy(lineageRootId = rootKey, aliases = setOf(tipKey, previous)))
                assertEquals(rootKey, loader.fingerprint(rootKey).transcriptId)
                assertEquals(tipKey, loader.fingerprint(tipKey).transcriptId)
                assertEquals(tipKey, loader.fingerprint(previous).transcriptId)
            }
        }

    @Test fun aNewForkLinkInvalidatesAnInFlightReadThroughAnOldLineageRoot() =
        runBlocking {
            val child = profileSessionKey("alpha", "child")
            val parent = profileSessionKey("alpha", "parent")
            val linear =
                DirectorySession(
                    sessionId = key,
                    aliases = setOf(key, child),
                    title = "Chat",
                    startedAt = 10L,
                    running = false,
                    lineageRootId = child,
                    source = "gateway",
                )
            state.directory = SessionDirectory(stored = listOf(linear))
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
                        assertEquals(key, loader.fingerprint(child).transcriptId)
                        val read = async(Dispatchers.IO) { loader.fetchHistory(child, 0) }
                        try {
                            val request = withContext(Dispatchers.IO) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
                            assertEquals("GET", request.method)
                            assertEquals("/api/sessions/chat/messages", request.requestUrl?.encodedPath)
                            state.knownForkLinks = listOf(SessionForkLink(parent, child, "Parent", "Child"))
                        } finally {
                            server.enqueue(response(Transcript()))
                        }
                        val late = read.await()
                        assertTrue(late is SessionMessagesOutcome.Failure && late.retryable && late.httpCode == 0)
                        assertEquals(child, loader.fingerprint(child).transcriptId)
                        assertEquals(key, loader.fingerprint(key).transcriptId)
                        assertTrue(search.recorded.isEmpty())
                        assertEquals(1, server.requestCount)
                        assertEquals("draft", session.input)
                        assertEquals(paused, session.queue)
                    }
                }
            }
        }

    @Test fun activeAndArchivedCopiesCannotRedirectAParentReadIntoItsChild() =
        runBlocking {
            val child = profileSessionKey("alpha", "child")
            val alias = profileSessionKey("alpha", "branch")
            val stale = DirectorySession(key, setOf(key, child), "Parent", 20L, false, storedSessionId = child, source = "gateway")
            val branch =
                DirectorySession(
                    alias,
                    setOf(alias, child),
                    "Branch",
                    10L,
                    false,
                    storedSessionId = child,
                    branchedFrom = "chat",
                    source = "gateway",
                )
            withDashboardTestApi { server, api ->
                withTimeout(15_000L) {
                    for ((active, archived) in listOf(stale to branch, branch to stale)) {
                        state.directory = SessionDirectory(stored = listOf(active))
                        val archive = listOf(archived.copy(archived = true))
                        val index = SessionIdentityIndex.from(state.directory, archive)
                        assertNull(index.findDirectoryEntry("alpha", "chat"))
                        assertEquals(child, index.findDirectoryEntry("alpha", "branch")?.storedSessionId)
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
                                archivedEntries = { archive },
                            )
                        server.enqueue(response(Transcript()))
                        val result = loader.fetchHistory(key, 0)
                        val request = withContext(Dispatchers.IO) { requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) }
                        assertEquals("GET", request.method)
                        assertEquals("/api/sessions/chat/messages", request.requestUrl?.encodedPath)
                        assertEquals("alpha", request.requestUrl?.queryParameter("profile"))
                        assertTrue(result is SessionMessagesOutcome.Success)
                        assertEquals(key, loader.fingerprint(key).transcriptId)
                        assertEquals(child, loader.fingerprint(alias).transcriptId)
                        assertEquals(child, loader.fingerprint(child).transcriptId)
                    }
                }
                assertEquals(2, server.requestCount)
            }
            assertEquals(listOf(key, key), search.recorded)
            assertEquals("draft", session.input)
            assertEquals(paused, session.queue)
            assertNull(session.live)
        }

    @Test fun forkChecksSkipSingleIdentityAndReadLiveArchiveOncePerDecision() =
        runBlocking {
            val child = profileSessionKey("alpha", "child")
            val alias = profileSessionKey("alpha", "branch")
            val branch =
                DirectorySession(
                    alias,
                    setOf(alias, child),
                    "Branch",
                    1L,
                    false,
                    archived = true,
                    storedSessionId = child,
                    branchedFrom = "chat",
                )
            var reads = 0
            var archive = listOf(branch)
            withDashboardTestApi { server, api ->
                val loader =
                    SessionHistoryLoader(
                        api,
                        state,
                        this,
                        state.authGeneration,
                        search,
                        { allowed },
                        { error("unexpected authentication change") },
                        archivedEntries = {
                            reads++
                            archive
                        },
                    )
                session.storedSessionId = "chat"
                assertFalse(loader.crossesForkBoundary(session))
                session.forkQuarantined = true
                assertTrue(loader.crossesForkBoundary(session))
                session.placeholderSid = true
                assertFalse(loader.crossesForkBoundary(session))
                assertEquals(0, reads)

                session.placeholderSid = false
                session.forkQuarantined = false
                session.storedSessionId = "child"
                assertTrue(loader.crossesForkBoundary(session))
                assertEquals(1, reads)
                archive = emptyList()
                assertFalse(loader.crossesForkBoundary(session))
                assertEquals(2, reads)
                archive = listOf(branch)
                session.sessionId = "branch"
                assertFalse(loader.crossesForkBoundary(session))
                assertEquals(3, reads)
                session.confirmedRealSid = "chat"
                assertTrue(loader.crossesForkBoundary(session))
                assertEquals(4, reads)
                assertEquals(0, server.requestCount)
            }
            assertEquals(paused, session.queue)
            assertEquals("draft", session.input)
        }

    @Test
    fun refreshBackoffPreservesDraftAndPausedQueueWithoutExtraWrites() =
        runBlocking {
            val cases =
                listOf(
                    429 to "服务正忙，稍后再试",
                    503 to "暂时无法读取历史消息",
                )
            for ((code, expectedMessage) in cases) {
                val refreshHits = AtomicInteger(0)
                val msgHits = AtomicInteger(0)
                val methods = mutableListOf<String>()
                val existing = listOf(ChatMsg("assistant", listOf(Part.Text("kept-$code")), serverId = 42L))
                session.messages = existing
                session.historyError = null
                session.input = "draft"
                withDashboardTestApi { server, api ->
                    server.dispatcher =
                        object : okhttp3.mockwebserver.Dispatcher() {
                            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                                methods += "${request.method} ${request.requestUrl?.encodedPath}"
                                return when {
                                    request.path == "/auth/native/refresh" -> {
                                        refreshHits.incrementAndGet()
                                        MockResponse()
                                            .setResponseCode(code)
                                            .setHeader("Retry-After", "45")
                                    }
                                    request.requestUrl?.encodedPath == "/api/sessions/chat/messages" -> {
                                        msgHits.incrementAndGet()
                                        MockResponse().setResponseCode(401)
                                    }
                                    else -> MockResponse().setResponseCode(404)
                                }
                            }
                        }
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
                            loader.requestSessionHistory(session, force = true)
                        }
                    }
                    assertEquals(1, msgHits.get())
                    assertEquals(1, refreshHits.get())
                    assertNull(session.historyRequest)
                    assertFalse(session.historyRetrying)
                    assertEquals(expectedMessage, session.historyError)
                    assertFalse(session.historyError.orEmpty().contains("中断"))
                    assertEquals(existing, session.messages)
                    assertTrue(methods.none { it.startsWith("POST /api/sessions/") || it.startsWith("PUT ") || it.startsWith("DELETE ") })
                    assertEquals("draft", session.input)
                    assertEquals(paused, session.queue)
                    assertNull(session.queueDispatch(true, NativeSessionActivity.Idle))
                    assertNull(session.live)
                }
            }
        }

    @Test
    fun evictSessionsInvalidatesLateHistoryGetWithoutBlockingOtherBotSameNamedSession() =
        runBlocking {
            val alphaKey = profileSessionKey("alpha", "chat")
            val betaKey = profileSessionKey("beta", "chat")
            val available = mutableListOf<String>()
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
                                onSessionAvailable = { available += it },
                                readGrant = { grant },
                            )
                        val alphaRead =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                loader.fetchHistory(alphaKey, 0)
                            }
                        try {
                            val request =
                                withContext(Dispatchers.IO) {
                                    requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                                }
                            assertEquals("GET", request.method)
                            assertTrue(request.path.orEmpty().contains("/api/sessions/chat/messages"))
                            loader.evictSessions(setOf(alphaKey))
                        } finally {
                            server.enqueue(response(Transcript(), offset = 0))
                        }
                        val alphaOutcome = alphaRead.await()
                        assertTrue(alphaOutcome is SessionMessagesOutcome.Failure)
                        assertFalse(alphaKey in available)
                        assertFalse(alphaKey in search.recorded)

                        // Another bot's same-named session continues cleanly.
                        server.enqueue(response(Transcript(), offset = 0, profile = "beta"))
                        val betaOutcome = loader.fetchHistory(betaKey, 0)
                        assertTrue(betaOutcome is SessionMessagesOutcome.Success)
                        assertTrue(betaKey in available)
                        assertTrue(betaKey in search.recorded)
                    }
                }
            }
        }
}
