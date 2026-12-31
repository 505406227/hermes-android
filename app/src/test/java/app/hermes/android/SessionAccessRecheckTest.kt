package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class SessionAccessRecheckTest {
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private lateinit var state: ChatState
    private val live = profileSessionKey("alpha", "live")
    private val stored = profileSessionKey("alpha", "stored")
    private val root = profileSessionKey("alpha", "root")
    private val entry =
        DirectorySession(
            live,
            setOf(live, stored, root),
            "已核实",
            1,
            false,
            storedSessionId = stored,
            lineageRootId = root,
        )
    private val ok = SessionMessagesOutcome.Success(listOf(SessionMessage("user", "from server")), false)

    @Before fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
    }

    @After fun close() {
        state.appScope.cancel()
        Dispatchers.resetMain()
    }

    private fun coldStart(): SessionState {
        val original = state.trackSession("live", "alpha")
        original.storedSessionId = "stored"
        original.lastCreateKey = "original"
        original.pendingText = "in flight"
        original.nativePending = NativeCheckpoint(maybeAccepted = true)
        val queue = ComposerQueue(entries = listOf(QueuedPrompt("waiting", "later")))
        assertTrue(original.saveComposer(queue, "personal", emptyList()))
        original.clearUnavailableHistory()
        val editor = prefs.edit()
        writeSavedSessionIndex(editor, sessionRowsForPersist(state.order, state.sessions), readSavedSessionIndex(prefs))
        assertTrue(editor.commit())
        state.appScope.cancel()
        state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        val record = readSavedSessionIndex(prefs).entries.single()
        val restored = state.trackSession(record.sid, record.botProfile)
        restored.storedSessionId = record.historySid
        restored.nativePending = record.nativePending
        restored.pendingText = record.pendingText.orEmpty()
        restored.lastCreateKey = record.createKey.orEmpty()
        restored.clearUnavailableHistory()
        state.currentKey = state.trackSession("live", "beta").key
        return restored
    }

    @Test fun inactiveColdSessionGetsOneDirectReadPerDeniedIdentityAndNeverReplays() =
        runBlocking {
            val local = coldStart()
            val denied = mutableSetOf(live, stored, root, profileSessionKey("alpha", "old"))
            val request = heldConversations(state, { true }) { _, key -> key in denied }.single()
            assertTrue(request.target === local)
            val calls = mutableListOf<Pair<String, Int>>()
            val proof =
                checkConversationRows(request, entry, denied::contains, { request.current(state) }) { id, limit ->
                    calls += id to limit
                    ok
                }
            assertTrue(local.previewUnavailable)
            assertEquals(listOf("live" to 1, "root" to 1, "stored" to PAGE_SIZE), calls)
            requireNotNull(proof).restore(state, denied::remove) { target, _, page ->
                target.applyLatestPage(page, replaceExisting = true)
            }
            assertEquals(setOf(profileSessionKey("alpha", "old")), denied)
            assertFalse(local.previewUnavailable)
            assertEquals("beta", state.current.botProfile)
            assertEquals("personal", local.input)
            assertEquals("original", local.lastCreateKey)
            assertEquals("in flight", local.pendingText)
            assertTrue(local.nativePending?.hasSubmissionRisk == true)
            assertTrue(local.queue.paused)
            assertEquals(
                "later",
                local.queue.entries
                    .single()
                    .text,
            )
            assertNull(local.live)
        }

    @Test fun onlyExplicitRecheckReleasesAnOldDenialWhenThePersonalFenceIsUnreadable() =
        runBlocking {
            val session = coldStart()
            val fence = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            assertTrue(fence.edit().putInt("pending", 99).commit())
            val access = PersonalSessionAccess(fence, { readSavedSessionIndex(prefs).entries }) { emptySet() }
            val denied = mutableSetOf(live, stored, root)
            withDashboardTestApi { server, api ->
                val history =
                    SessionHistoryLoader(
                        api,
                        state,
                        state.appScope,
                        state.authGeneration,
                        Search(),
                        { true },
                        { error("unexpected login change") },
                        onSessionAvailable = { access.resolved(it) },
                        onSessionRechecked = { key ->
                            access.verifiedPhysical(key, state.sessions.values)
                            denied.remove(key)
                        },
                    )
                server.enqueue(historyResponse("stored", PAGE_SIZE))
                assertTrue(history.fetchHistory(stored, 0) is SessionMessagesOutcome.Success)
                assertTrue(access.awaitingRecovery(session))
                assertTrue(stored in denied)
                val request = HeldConversation(session, "alpha")
                val checked = requireNotNull(checkConversationRows(request, entry, denied::contains, { true }) { _, _ -> ok })
                assertTrue(history.restoreChecked(checked) != null)
                assertFalse(access.awaitingRecovery(session))
                assertTrue(denied.isEmpty())
                assertFalse(session.previewUnavailable)
                assertTrue(session.queue.paused)
                assertEquals("personal", session.input)
                assertEquals("in flight", session.pendingText)
                assertEquals(99, fence.getInt("pending", -1))
            }
        }

    @Test fun aDeniedAliasOfflineOrStaleReadCannotPublishPartialGrants() =
        runBlocking {
            val local = coldStart()
            val request = HeldConversation(local, "alpha")
            for (code in listOf(403, 404, 503)) {
                val result =
                    checkConversationRows(request, entry, { true }, { true }) { id, _ ->
                        if (id == "root") SessionMessagesOutcome.Failure("private", false, code) else ok
                    }
                assertNull(result)
                assertTrue(local.previewUnavailable)
            }
            val late =
                checkConversationRows(request, entry, { true }, { request.current(state) }) { _, _ ->
                    local.clearUnavailableHistory()
                    ok
                }
            assertNull(late)
            assertEquals("personal", local.input)
            assertTrue(local.previewUnavailable)
        }

    @Test fun anUnlistedUnambiguousSidCanBeCheckedOutsideThePrefetchWindow() =
        runBlocking {
            val local = state.trackSession("live", "alpha")
            local.input = "mine"
            local.clearUnavailableHistory()
            state.currentKey = state.trackSession("live", "beta").key
            assertTrue(heldConversations(state, { false }) { _, _ -> true }.isEmpty())
            val request = heldConversations(state, { true }) { _, _ -> false }.single()
            assertEquals("live", request.emptyCandidate)
            val row = DirectorySession(live, setOf(live), "A", 1, false)
            val calls = mutableListOf<String>()
            val result =
                checkConversationRows(request, row, { true }, { true }) { id, _ ->
                    calls += id
                    ok
                }
            assertEquals(listOf("live"), calls)
            assertEquals(setOf(live), result?.verified)
            assertTrue(heldConversations(state, { true }) { _, _ -> false }.isNotEmpty())
        }

    @Test fun anAmbiguousRowCrossBotSourceOrReplacedSessionCannotUnlock() =
        runBlocking {
            val local = coldStart()
            val request = HeldConversation(local, "alpha")
            assertNull(request.matching(listOf(entry, entry.copy(storedSessionId = root))))
            assertNull(request.matching(listOf(entry.copy(source = "telegram"))))
            assertNull(request.matching(listOf(entry.copy(lineageRootId = profileSessionKey("beta", "root")))))
            val proof = requireNotNull(checkConversationRows(request, entry, { true }, { true }) { _, _ -> ok })
            state.sessions.remove(local.key)
            assertNull(proof.restore(state, { error("must not restore") }) { _, _, _ -> error("must not publish") })
        }

    @Test fun emptyRecoveryMetadataMustHaveAnExplicitCountAndAnAllowedVisibleSource() {
        val row = JSONObject().put("id", "blank").put("source", "cli").put("started_at", 1L)
        assertNull(row.directorySession("alpha", allowEmpty = true))
        row.put("message_count", 0)
        assertNull(row.directorySession("alpha"))
        assertEquals("blank", row.directorySession("alpha", allowEmpty = true)?.sessionId?.rawSessionId())
        assertNull(row.put("hidden", true).directorySession("alpha", allowEmpty = true))
        row.put("hidden", false)
        assertNull(row.put("is_internal_child", true).directorySession("alpha", allowEmpty = true))
    }

    @Test fun refreshingBDoesNotCancelTheReadForAButAnotherActualDenialDoes() =
        runBlocking {
            val session = coldStart()
            val button = HeldConversation(session, "alpha")
            session.clearUnavailableHistory()
            assertFalse(button.current(state))
            val request = requireNotNull(button.atTap(state))
            val beta = profileSessionKey("beta", "live")
            state.directory = SessionDirectory(stored = listOf(entry))
            val proof =
                checkConversationRows(request, entry, { true }, { request.current(state) }) { _, _ ->
                    val now = state.directory.checkedThrough + 1
                    val changedB = DirectorySession(beta, setOf(beta), "B", now, false)
                    state.directory = SessionDirectory(stored = listOf(entry, changedB), checkedThrough = now)
                    assertEquals(listOf(entry), request.candidates(state.directory.sessions()))
                    assertTrue(session.holdPendingIfDenied(true))
                    assertTrue(session.holdPendingIfDenied(false))
                    ok
                }
            assertTrue(request.current(state))
            session.clearUnavailableHistory()
            assertFalse(request.current(state))
            assertNull(requireNotNull(proof).restore(state, { error("stale") }) { _, _, _ -> error("stale") })
            val fresh = requireNotNull(button.atTap(state))
            clearRevokedProfileHistory(listOf(session)) { false }
            assertFalse(fresh.current(state))
            assertTrue(session.previewUnavailable)
            assertEquals("personal", session.input)
            assertEquals("original", session.lastCreateKey)
            session.sessionId = "other"
            assertNull(button.atTap(state))
        }

    @Test fun firstDeniedRestoreIsolatesTheSessionExactlyOnce() {
        val session = state.trackSession("live", "alpha")
        session.pendingText = "mine"
        assertFalse(session.holdPendingIfDenied(false))
        val before = session.accessRevision
        assertTrue(session.holdPendingIfDenied(true))
        assertTrue(session.previewUnavailable)
        assertTrue(session.holdPendingIfDenied(true))
        assertEquals(before + 1, session.accessRevision)
        assertEquals("mine", session.pendingText)
    }

    private class Search : SessionHistorySearch {
        val recorded = mutableListOf<String>()
        val forgotten = mutableListOf<String>()

        override fun beginHistoryRead(
            storedId: String,
            offset: Int,
        ) = TranscriptPreviewRead(storedId, offset, TranscriptPreviewPass(), true)

        override fun forgetSession(
            scope: CoroutineScope,
            storedId: String,
        ) {
            forgotten += storedId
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
            assertEquals(storedId, read.storedId)
            recorded += storedId
        }
    }

    private fun historyResponse(
        id: String,
        limit: Int,
        profile: String = "alpha",
    ): MockResponse =
        MockResponse()
            .setHeader("Content-Type", "application/json")
            .setBody(
                """
                {"profile":"$profile","session_id":"$id","messages":[],
                 "pagination":{"order":"latest","limit":$limit,"offset":0}}
                """.trimIndent(),
            )

    @Test fun everyAliasRequiresItsOwnMatchingDashboardReply() =
        runBlocking {
            val session = coldStart()
            val request = HeldConversation(session, "alpha")
            val denied = mutableSetOf(live, root, stored)
            withDashboardTestApi { server, api ->
                suspend fun read() =
                    checkConversationRows(request, entry, denied::contains, { request.current(state) }) { id, limit ->
                        api.getSessionMessagesOutcome(id, "alpha", limit)
                    }

                server.enqueue(historyResponse("live", 1))
                server.enqueue(historyResponse("root", 1, "beta"))
                assertNull(read())
                server.enqueue(historyResponse("live", 1))
                server.enqueue(historyResponse("root", 1))
                server.enqueue(historyResponse("live", PAGE_SIZE))
                assertNull(read())
                assertTrue(session.previewUnavailable)
                assertEquals(setOf(live, stored, root), denied)
                server.enqueue(historyResponse("live", 1))
                server.enqueue(historyResponse("root", 1))
                server.enqueue(historyResponse("stored", PAGE_SIZE))
                assertEquals(denied, read()?.verified)
                assertEquals(8, server.requestCount)
                repeat(8) {
                    val wire = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                    assertEquals("GET", wire.method)
                    assertEquals("alpha", wire.requestUrl?.queryParameter("profile"))
                }
            }
        }

    @Test fun directoryActivityOnlyFetchesAuthorizedHistoryAndRejectsTheOldGrant() =
        runBlocking {
            val other = profileSessionKey("beta", "live")
            val external = profileSessionKey("alpha", "external")
            val visible =
                (1..6).map {
                    val id = profileSessionKey("alpha", "visible-$it")
                    DirectorySession(id, setOf(id), "visible", 0, false)
                }
            state.directory =
                SessionDirectory(
                    stored =
                        visible + entry +
                            listOf(
                                DirectorySession(other, setOf(other), "other", 0, false),
                                DirectorySession(external, setOf(external), "external", 0, false, source = "telegram"),
                            ),
                    activities =
                        mapOf(
                            live to NativeSessionActivity.Waiting,
                            other to NativeSessionActivity.Working,
                            external to NativeSessionActivity.Working,
                        ),
                )
            val rows = state.directory.previewCandidates(visible) { it.sessionId.sessionProfile() == "alpha" }
            assertEquals(visible + entry, rows)
            val search = Search()
            var grant = 1L
            val before = state.sessions.toMap()
            withDashboardTestApi { server, api ->
                val history =
                    SessionHistoryLoader(
                        api,
                        state,
                        state.appScope,
                        state.authGeneration,
                        search,
                        { true },
                        { error("late unauthorized response must not affect the current login") },
                        onSessionAvailable = { error("late response recovered access") },
                        readGrant = { grant },
                    )
                val load = async(start = CoroutineStart.UNDISPATCHED) { history.fetchHistory(rows.last().sessionId, 0) }
                val wire = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("GET", wire.method)
                assertEquals("/api/sessions/stored/messages", wire.requestUrl?.encodedPath)
                assertEquals("alpha", wire.requestUrl?.queryParameter("profile"))
                grant++
                server.enqueue(historyResponse("stored", PAGE_SIZE))
                assertTrue(load.await() is SessionMessagesOutcome.Failure)
                assertTrue(search.recorded.isEmpty())
                assertEquals(1, server.requestCount)
                assertEquals(before, state.sessions.toMap())
            }
        }

    @Test fun coldObservedSessionReconcilesReadOnlyWithoutBlockingOnResume() {
        val session = state.trackSession("live", "alpha")
        session.sourceChannel = "gateway"
        session.observedNative = NativeCheckpoint(maybeAccepted = true)
        assertEquals(SessionDisplayStatus.Syncing, session.displayStatus())
        session.attachmentState = AttachmentState.Attaching
        assertFalse(session.canSubmitInDirectory())
        session.attachmentState = AttachmentState.Detached
        session.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.Archived)
        assertEquals(SessionDisplayStatus.Syncing, session.displayStatus())
        assertFalse(session.canSubmitInDirectory())
        session.observedNative = null
        assertEquals(SessionDisplayStatus.ReadOnly, session.displayStatus())
        assertFalse(session.canSubmitInDirectory())
        session.writePolicy = SessionWritePolicy.Writable
        assertTrue(session.canSubmitInDirectory())
        session.nativePending = NativeCheckpoint(maybeAccepted = true)
        assertEquals(SessionDisplayStatus.Syncing, session.displayStatus())
    }

    @Test fun redirectedReadConfirmsOnlyTheVerifiedPhysicalRecordAndCannotRevokeANewerProof() =
        runBlocking {
            val session = coldStart()
            state.directory = SessionDirectory(stored = listOf(entry))
            val denied = mutableSetOf(live, stored, root)
            val search = Search()
            withDashboardTestApi { server, api ->
                val history =
                    SessionHistoryLoader(
                        api,
                        state,
                        state.appScope,
                        state.authGeneration,
                        search,
                        { true },
                        { error("unexpected login change") },
                        onSessionUnavailable = { denied += it },
                        onSessionAvailable = { denied -= it },
                    )
                server.enqueue(historyResponse("stored", PAGE_SIZE))
                assertTrue(history.fetchHistory(root, 0) is SessionMessagesOutcome.Success)
                val first = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("GET", first.method)
                assertEquals("/api/sessions/stored/messages", first.requestUrl?.encodedPath)
                assertEquals("alpha", first.requestUrl?.queryParameter("profile"))
                assertEquals(setOf(live, root), denied)
                assertEquals(listOf(stored), search.recorded)
                val old = async(start = CoroutineStart.UNDISPATCHED) { history.fetchHistory(live, 0) }
                val delayed = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("/api/sessions/stored/messages", delayed.requestUrl?.encodedPath)
                val held = HeldConversation(session, "alpha")
                val checked = requireNotNull(checkConversationRows(held, entry, denied::contains, { true }) { _, _ -> ok })
                assertTrue(history.restoreChecked(checked) != null)
                assertTrue(denied.isEmpty())
                assertNull(history.restoreChecked(checked))
                server.enqueue(MockResponse().setResponseCode(403))
                assertTrue(old.await() is SessionMessagesOutcome.Failure)
                assertTrue(search.forgotten.isEmpty())
                assertTrue(denied.isEmpty())
                assertFalse(session.previewUnavailable)
                assertEquals("personal", session.input)
                assertEquals("original", session.lastCreateKey)
                assertEquals(2, server.requestCount)
            }
        }
}
