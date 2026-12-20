package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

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
}
