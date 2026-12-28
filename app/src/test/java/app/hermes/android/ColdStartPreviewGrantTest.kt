package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ColdStartPreviewGrantTest {
    private lateinit var state: ChatState
    private lateinit var session: SessionState

    @Before
    fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        state = ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())).apply { logged = true }
        session = state.trackSession("sess-1", "default")
        state.currentKey = session.key
    }

    @After
    fun tearDown() {
        state.appScope.cancel()
        Dispatchers.resetMain()
    }

    private fun storeWith(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        loadDirectory: suspend () -> NativeProfileDirectory,
    ): BotProfileStore =
        BotProfileStore(
            client = BotProfileClient { _, _, _ -> JSONObject() },
            loadDirectory = loadDirectory,
            cache = null,
            dispatcher = dispatcher,
        )

    private fun cachedPage(text: String = "cached reply"): HistoryPage =
        HistoryPage(
            messages = listOf(SessionMessage(role = "assistant", content = text, serverId = 1L)),
            hasMore = false,
        )

    @Test
    fun offlineColdStartWithCachedDirectoryLoadsPreviewWithoutThrowing() =
        runTest {
            var names = listOf("default")
            var offline = false
            val store =
                storeWith(StandardTestDispatcher(testScheduler)) {
                    if (offline) throw ApiException("offline")
                    NativeProfileDirectory(names.first(), names)
                }
            try {
                // Seed directory first, then fail a refresh so directory != null && directoryVerified == false.
                store.refreshDirectory()
                assertTrue(store.directoryVerified)
                offline = true
                try {
                    store.refreshDirectory()
                } catch (_: ApiException) {
                    // Expected offline failure keeping cached directory unverified.
                }
                assertFalse(store.directoryVerified)
                assertNotNull(store.directory)
                assertNotNull(store.avatarGrant("default"))

                val loaded =
                    loadCachedSessionPreview(
                        session = session,
                        isLogged = { state.logged },
                        authGeneration = { state.authGeneration },
                        isSessionActive = { state.sessions[session.key] === session },
                        canDisplayProfile = { name ->
                            canDisplayBotProfile(name, store.directory, store.directoryVerified, store.directoryDenied)
                        },
                        isSessionDenied = { false },
                        crossesForkBoundary = { false },
                        readGrant = store::avatarGrant,
                        sourceOwner = { null },
                        sessionInvalidationEpoch = { 0L },
                        loadPreview = { cachedPage("offline-hello") },
                        matchesCurrentOwner = { _, _, _ -> true },
                    )
                assertTrue(loaded)
                assertEquals(1, session.cachedPreview.size)
                assertTrue(
                    session.cachedPreview
                        .first()
                        .parts
                        .any { it is Part.Text && it.text == "offline-hello" },
                )
            } finally {
                store.close()
            }
        }

    @Test
    fun coldStartWithoutCachedDirectorySkipsPreviewAndDoesNotPassNullEqualsNull() =
        runTest {
            val store = storeWith(StandardTestDispatcher(testScheduler)) { NativeProfileDirectory("default", listOf("default")) }
            try {
                assertNull(store.directory)
                assertFalse(store.directoryVerified)
                assertNull(store.avatarGrant("default"))
                assertTrue(canDisplayBotProfile("default", store.directory, store.directoryVerified, store.directoryDenied))

                var previewInvoked = false
                val loaded =
                    loadCachedSessionPreview(
                        session = session,
                        isLogged = { state.logged },
                        authGeneration = { state.authGeneration },
                        isSessionActive = { state.sessions[session.key] === session },
                        canDisplayProfile = { name ->
                            canDisplayBotProfile(name, store.directory, store.directoryVerified, store.directoryDenied)
                        },
                        isSessionDenied = { false },
                        crossesForkBoundary = { false },
                        readGrant = store::avatarGrant,
                        sourceOwner = { null },
                        sessionInvalidationEpoch = { 0L },
                        loadPreview = {
                            previewInvoked = true
                            cachedPage("should-not-load")
                        },
                        matchesCurrentOwner = { _, _, _ -> true },
                    )
                assertFalse(loaded)
                assertFalse(previewInvoked)
                assertTrue(session.cachedPreview.isEmpty())
            } finally {
                store.close()
            }
        }

    @Test
    fun revocationMidReadRejectsStalePreviewWithoutThrowing() =
        runTest {
            var names = listOf("default")
            val store = storeWith(StandardTestDispatcher(testScheduler)) { NativeProfileDirectory(names.first(), names) }
            try {
                store.refreshDirectory()
                val started = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<HistoryPage?>()

                val job =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        loadCachedSessionPreview(
                            session = session,
                            isLogged = { state.logged },
                            authGeneration = { state.authGeneration },
                            isSessionActive = { state.sessions[session.key] === session },
                            canDisplayProfile = { name ->
                                canDisplayBotProfile(name, store.directory, store.directoryVerified, store.directoryDenied)
                            },
                            isSessionDenied = { false },
                            crossesForkBoundary = { false },
                            readGrant = store::avatarGrant,
                            sourceOwner = { null },
                            sessionInvalidationEpoch = { 0L },
                            loadPreview = {
                                started.complete(Unit)
                                gate.await()
                            },
                            matchesCurrentOwner = { _, _, _ -> true },
                        )
                    }
                started.await()
                names = listOf("other")
                store.refreshDirectory()
                assertNull(store.avatarGrant("default"))
                gate.complete(cachedPage("revoked-text"))
                assertFalse(job.await())
                assertTrue(session.cachedPreview.isEmpty())
            } finally {
                store.close()
            }
        }

    @Test
    fun revokeAndSameNameRegrantMidReadRejectsStalePreview() =
        runTest {
            var names = listOf("default")
            val store = storeWith(StandardTestDispatcher(testScheduler)) { NativeProfileDirectory(names.first(), names) }
            try {
                store.refreshDirectory()
                val initialGrant = store.avatarGrant("default")
                assertNotNull(initialGrant)

                val started = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<HistoryPage?>()
                val staleRead =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        loadCachedSessionPreview(
                            session = session,
                            isLogged = { state.logged },
                            authGeneration = { state.authGeneration },
                            isSessionActive = { state.sessions[session.key] === session },
                            canDisplayProfile = { name ->
                                canDisplayBotProfile(name, store.directory, store.directoryVerified, store.directoryDenied)
                            },
                            isSessionDenied = { false },
                            crossesForkBoundary = { false },
                            readGrant = store::avatarGrant,
                            sourceOwner = { null },
                            sessionInvalidationEpoch = { 0L },
                            loadPreview = {
                                started.complete(Unit)
                                gate.await()
                            },
                            matchesCurrentOwner = { _, _, _ -> true },
                        )
                    }
                started.await()
                names = listOf("other")
                store.refreshDirectory()
                runCurrent()
                names = listOf("default")
                store.refreshDirectory()
                runCurrent()

                val regranted = store.avatarGrant("default")
                assertNotNull(regranted)
                assertNotEquals(initialGrant, regranted)

                gate.complete(cachedPage("stale-before-regrant"))
                assertFalse(staleRead.await())
                assertTrue(session.cachedPreview.isEmpty())

                val freshLoaded =
                    loadCachedSessionPreview(
                        session = session,
                        isLogged = { state.logged },
                        authGeneration = { state.authGeneration },
                        isSessionActive = { state.sessions[session.key] === session },
                        canDisplayProfile = { name ->
                            canDisplayBotProfile(name, store.directory, store.directoryVerified, store.directoryDenied)
                        },
                        isSessionDenied = { false },
                        crossesForkBoundary = { false },
                        readGrant = store::avatarGrant,
                        sourceOwner = { null },
                        sessionInvalidationEpoch = { 0L },
                        loadPreview = { cachedPage("fresh-after-regrant") },
                        matchesCurrentOwner = { _, _, _ -> true },
                    )
                assertTrue(freshLoaded)
                assertTrue(
                    session.cachedPreview
                        .first()
                        .parts
                        .any { it is Part.Text && it.text == "fresh-after-regrant" },
                )
            } finally {
                store.close()
            }
        }

    @Test
    fun authGenerationChangeMidReadRejectsStalePreview() =
        runTest {
            val store = storeWith(StandardTestDispatcher(testScheduler)) { NativeProfileDirectory("default", listOf("default")) }
            try {
                store.refreshDirectory()
                val started = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<HistoryPage?>()
                val job =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        loadCachedSessionPreview(
                            session = session,
                            isLogged = { state.logged },
                            authGeneration = { state.authGeneration },
                            isSessionActive = { state.sessions[session.key] === session },
                            canDisplayProfile = { name ->
                                canDisplayBotProfile(name, store.directory, store.directoryVerified, store.directoryDenied)
                            },
                            isSessionDenied = { false },
                            crossesForkBoundary = { false },
                            readGrant = store::avatarGrant,
                            sourceOwner = { null },
                            sessionInvalidationEpoch = { 0L },
                            loadPreview = {
                                started.complete(Unit)
                                gate.await()
                            },
                            matchesCurrentOwner = { _, _, _ -> true },
                        )
                    }
                started.await()
                state.authGeneration++
                gate.complete(cachedPage("wrong-auth-gen"))
                assertFalse(job.await())
                assertTrue(session.cachedPreview.isEmpty())
            } finally {
                store.close()
            }
        }

    @Test
    fun botApprovalBatchTargetsDoesNotThrowWhenDirectoryUnverifiedOrDenied() =
        runTest {
            var deny = false
            var offline = false
            val store =
                storeWith(StandardTestDispatcher(testScheduler)) {
                    if (deny) throw ApiException("forbidden", 403)
                    if (offline) throw ApiException("offline")
                    NativeProfileDirectory("default", listOf("default"))
                }
            val prefs = BotProfilePreferences(ChatReadingPositionStoreTest.InMemoryReadingPrefs(), "acct")
            val batch = BotApprovalBatch(store, prefs)
            try {
                assertTrue(batch.targets(true).isEmpty())
                store.refreshDirectory()
                assertEquals(mapOf("default" to 0L), batch.targets(true))

                offline = true
                try {
                    store.refreshDirectory()
                } catch (_: ApiException) {
                    // Expected offline failure.
                }
                assertFalse(store.directoryVerified)
                assertTrue(batch.targets(true).isEmpty())

                offline = false
                deny = true
                try {
                    store.refreshDirectory()
                } catch (_: ApiException) {
                    // Expected 403 denial.
                }
                assertTrue(store.directoryDenied)
                assertTrue(batch.targets(true).isEmpty())
            } finally {
                store.close()
            }
        }

    @Test
    fun preReadGuardsRejectDeniedInactiveForkedOrHiddenSessionsBeforeLoadingPreview() =
        runTest {
            val store = storeWith(StandardTestDispatcher(testScheduler)) { NativeProfileDirectory("default", listOf("default")) }
            try {
                store.refreshDirectory()
                val blockedCases =
                    listOf(
                        "inactive" to listOf(false, true, false, false),
                        "cannotDisplay" to listOf(true, false, false, false),
                        "denied" to listOf(true, true, true, false),
                        "forked" to listOf(true, true, false, true),
                    )
                for ((label, flags) in blockedCases) {
                    var reads = 0
                    val loaded =
                        loadCachedSessionPreview(
                            session = session,
                            isLogged = { state.logged },
                            authGeneration = { state.authGeneration },
                            isSessionActive = { flags[0] },
                            canDisplayProfile = { flags[1] },
                            isSessionDenied = { flags[2] },
                            crossesForkBoundary = { flags[3] },
                            readGrant = store::avatarGrant,
                            sourceOwner = { null },
                            sessionInvalidationEpoch = { 0L },
                            loadPreview = {
                                reads++
                                cachedPage("unexpected-$label")
                            },
                            matchesCurrentOwner = { _, _, _ -> true },
                        )
                    assertFalse("case=$label must return false", loaded)
                    assertEquals("case=$label must not call loadPreview", 0, reads)
                    assertTrue("case=$label must keep preview empty", session.cachedPreview.isEmpty())
                }
            } finally {
                store.close()
            }
        }

    @Test
    fun sameFrameRevokeAndRegrantClearsInMemoryPreviewBlocksOldDbEpochAndPreservesDraft() {
        session.cachedPreview = listOf(ChatMsg("assistant", listOf(Part.Text("old-preview")), serverId = 1L))
        session.messages = listOf(ChatMsg("assistant", listOf(Part.Text("old-message")), serverId = 2L))
        session.composerEditor.edit { replace(0, length, "keep-my-draft") }
        val pausedQueue = ComposerQueue(listOf(QueuedPrompt("q1", "queued-text")), paused = true)
        val keptAttachment = ComposerAttachment(id = "att-1", name = "notes.txt", mime = "text/plain", size = 4L)
        assertTrue(session.saveComposer(pausedQueue, "keep-my-draft", listOf(keptAttachment)))

        state.holdUnauthorizedQueues(setOf("other"))
        assertTrue(session.cachedPreview.isEmpty())
        assertTrue(session.messages.isEmpty())
        assertEquals("keep-my-draft", session.composerEditor.text.toString())
        assertEquals("keep-my-draft", session.input)
        assertEquals(listOf("att-1"), session.draftAttachments.map { it.id })
        assertTrue(session.queue.paused)
        assertEquals(listOf("queued-text"), session.queue.entries.map { it.text })

        val epochs = SessionSearchInvalidationEpochs()
        val previewKey = profileSessionKey("default", "sess-1")
        assertTrue(epochs.isPreviewEligible(previewKey))
        epochs.invalidateProfilesNotIn(setOf("other"))
        epochs.invalidateProfilesNotIn(setOf("default"))
        assertFalse(epochs.isPreviewEligible(previewKey))
        epochs.markPreviewWritten(previewKey)
        assertTrue(epochs.isPreviewEligible(previewKey))
    }

    @Test
    fun markPreviewWrittenIfUnrevokedRejectsStaleCommitAfterRevocation() {
        val epochs = SessionSearchInvalidationEpochs()
        val previewKey = profileSessionKey("default", "sess-h1")
        val beforeRevocation = epochs.revocationEpoch(previewKey)
        assertEquals(0L, beforeRevocation)

        // Simulate revocation + same-frame re-grant occurring after SQLite commit but before markPreviewWritten.
        epochs.invalidateProfilesNotIn(setOf("other"))
        epochs.invalidateProfilesNotIn(setOf("default"))
        assertFalse(epochs.markPreviewWrittenIfUnrevoked(previewKey, beforeRevocation))
        assertFalse(epochs.isPreviewEligible(previewKey))

        val postRegrant = epochs.revocationEpoch(previewKey)
        assertTrue(postRegrant > beforeRevocation)
        assertTrue(epochs.markPreviewWrittenIfUnrevoked(previewKey, postRegrant))
        assertTrue(epochs.isPreviewEligible(previewKey))
    }

    @Test
    fun searchOfflineClearDoesNotBlockTranscriptPreviewEligibilityWhileClearAllDoes() {
        val epochs = SessionSearchInvalidationEpochs()
        val previewKey = profileSessionKey("default", "sess-m2")
        epochs.markPreviewWritten(previewKey)
        assertTrue(epochs.isPreviewEligible(previewKey))

        // Clearing OfflinePart.Search only invalidates search indexes, not transcript previews.
        epochs.invalidateAll()
        assertTrue(epochs.isPreviewEligible(previewKey))

        // Full account/storage clear blocks all prior previews until rewritten.
        epochs.markCleared()
        assertFalse(epochs.isPreviewEligible(previewKey))
        assertTrue(epochs.markPreviewWrittenIfUnrevoked(previewKey, epochs.revocationEpoch(previewKey)))
        assertTrue(epochs.isPreviewEligible(previewKey))
    }
}
