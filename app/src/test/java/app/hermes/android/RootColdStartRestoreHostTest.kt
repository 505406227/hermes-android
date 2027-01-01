package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootColdStartRestoreHostTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val scope = TestScope(dispatcher)
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val drafts = ComposerDraftStore(prefs)
    private lateinit var state: ChatState

    private class NoopHistorySearch : SessionHistorySearch {
        override fun beginHistoryRead(
            storedId: String,
            offset: Int,
        ) = TranscriptPreviewRead(storedId, offset, TranscriptPreviewPass(), true)

        override fun forgetSession(
            scope: CoroutineScope,
            storedId: String,
        ) = Unit

        override suspend fun restoreKnownNotices(
            storedId: String,
            messages: List<SessionMessage>,
        ) = messages

        override suspend fun recordHistory(
            storedId: String,
            messages: List<SessionMessage>,
            latestPageHasMore: Boolean,
            read: TranscriptPreviewRead,
        ) = Unit
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        state =
            ChatState(drafts).apply {
                logged = true
                authGeneration = 3
            }
    }

    @After
    fun tearDown() {
        state.appScope.cancel()
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun testStore(loadDirectory: suspend () -> NativeProfileDirectory): BotProfileStore =
        BotProfileStore(
            client = BotProfileClient { _, _, _ -> JSONObject() },
            loadDirectory = loadDirectory,
            cache = null,
            dispatcher = dispatcher,
        )

    @Test
    fun restorePendingHonorsAwaitingVerificationDeniedAndPlainDesktopHoldWithoutAutoResend() =
        runTest(dispatcher) {
            val persistence =
                WorkspacePersistenceCoordinator(
                    prefs = prefs,
                    accountKey = "acct",
                    isLogged = { state.logged },
                    isRestored = { true },
                    currentSession = { state.current },
                    composerSession = { state.composer },
                    sessionOrder = { state.order },
                    sessions = { state.sessions },
                    saveReadingPosition = {},
                    returningCheckpoints = { emptySet() },
                    commitReturnedDraftsIfWaiting = { null },
                )
            val observation =
                SessionObservationCoordinator(
                    readStoredReceipt = { _, _, _, _ -> JSONObject() },
                    onClearedStaleObserved = { _, _ -> },
                    onTerminalObserved = { _, _, _ -> },
                    onUnauthorized = {},
                )
            var awaiting = true
            var denied = false
            val physicalDeniedCalls = mutableListOf<Pair<String?, String?>>()
            val heldDesktop = mutableListOf<String>()
            var nativeResumes = 0

            withDashboardTestApi { _, api ->
                val historyLoader =
                    SessionHistoryLoader(
                        api = api,
                        state = state,
                        scope = scope,
                        authGeneration = state.authGeneration,
                        localSearch = NoopHistorySearch(),
                        canDisplayProfile = { true },
                        onUnauthorized = {},
                    )
                val coordinator =
                    buildColdStartRestoreCoordinator(
                        prefs = prefs,
                        accountKey = "acct",
                        state = state,
                        scope = scope,
                        persistence = persistence,
                        historyLoader = historyLoader,
                        observationCoordinator = observation,
                        bindGroup = { _, _ -> },
                        roomForDraft = { null },
                        isPhysicalSessionDenied = { profile, sid ->
                            physicalDeniedCalls += profile to sid
                            false
                        },
                        isSessionDenied = { denied },
                        awaitingVerification = { awaiting },
                        crossesForkBoundary = { false },
                        canDisplayProfile = { true },
                        canChat = { true },
                        nextRoute = { "alpha" },
                        hydrateReadingPosition = { _, _ -> },
                        touchReadingPosition = {},
                        watchSubagents = {},
                        holdDesktopDelivery = { heldDesktop += it.key },
                        startNativeRestoring = { _, _, _ ->
                            nativeResumes++
                            true
                        },
                    )

                val session =
                    state.trackSession("sid-1", "alpha").apply {
                        pendingText = "draft message"
                        lastCreateKey = "create-1"
                        nativePending = NativeCheckpoint(maybeAccepted = true, plainDesktop = true)
                    }

                // While awaiting directory verification or personal recovery, nothing runs.
                coordinator.restorePending(session)
                assertTrue(heldDesktop.isEmpty())
                assertEquals(0, nativeResumes)

                // Denied session holds pending work instead of resuming.
                awaiting = false
                denied = true
                coordinator.restorePending(session)
                assertTrue(heldDesktop.isEmpty())
                assertEquals(0, nativeResumes)

                // Unconfirmed plain-desktop send on an un-denied session holds delivery and never auto-resends.
                val plainSession =
                    state.trackSession("sid-2", "alpha").apply {
                        pendingText = "draft message"
                        lastCreateKey = "create-2"
                        nativePending = NativeCheckpoint(maybeAccepted = true, plainDesktop = true)
                    }
                denied = false
                coordinator.restorePending(plainSession)
                assertEquals(listOf(plainSession.key), heldDesktop)
                assertEquals(0, nativeResumes)
                assertEquals("draft message", plainSession.pendingText)
                assertTrue(physicalDeniedCalls.isEmpty())
            }
        }

    @Test
    fun restoreDefaultComposerIfVerifiedChecksDirectorySavedEditorInviteAndRoomDraft() =
        runTest(dispatcher) {
            val profiles =
                testStore {
                    NativeProfileDirectory("alpha", listOf("alpha", "beta"))
                }
            var roomDraftChecks = 0

            // Unverified directory short-circuits before inspecting room drafts or mutating nextBot.
            restoreDefaultComposerIfVerified(
                state = state,
                prefs = prefs,
                accountKey = "acct",
                profiles = profiles,
                hasRoomDraft = {
                    roomDraftChecks++
                    false
                },
                inviteGroup = false,
                nextRoute = { "alpha" },
            )
            assertNull(state.nextBot)
            assertEquals(0, roomDraftChecks)

            profiles.refreshDirectory()

            // inviteGroup short-circuits room draft check and preserves composer profile.
            state.newChatFor("beta", bindInitial = true)
            state.currentKey = state.composer.key
            restoreDefaultComposerIfVerified(
                state = state,
                prefs = prefs,
                accountKey = "acct",
                profiles = profiles,
                hasRoomDraft = {
                    roomDraftChecks++
                    false
                },
                inviteGroup = true,
                nextRoute = { "alpha" },
            )
            assertEquals("alpha", state.nextBot)
            assertEquals("beta", state.composer.botProfile)
            assertEquals(0, roomDraftChecks)

            // Active room draft blocks replacing the composer profile.
            restoreDefaultComposerIfVerified(
                state = state,
                prefs = prefs,
                accountKey = "acct",
                profiles = profiles,
                hasRoomDraft = {
                    roomDraftChecks++
                    true
                },
                inviteGroup = false,
                nextRoute = { "alpha" },
            )
            assertEquals("beta", state.composer.botProfile)
            assertEquals(1, roomDraftChecks)

            // Saved editor key prevents overriding an existing non-null composer profile.
            assertTrue(prefs.edit().putString("mo_current_editor:acct", "saved").commit())
            restoreDefaultComposerIfVerified(
                state = state,
                prefs = prefs,
                accountKey = "acct",
                profiles = profiles,
                hasRoomDraft = { false },
                inviteGroup = false,
                nextRoute = { "alpha" },
            )
            assertEquals("beta", state.composer.botProfile)

            // Unknown nextRoute is ignored rather than applied as nextBot.
            assertTrue(prefs.edit().remove("mo_current_editor:acct").commit())
            restoreDefaultComposerIfVerified(
                state = state,
                prefs = prefs,
                accountKey = "acct",
                profiles = profiles,
                hasRoomDraft = { false },
                inviteGroup = false,
                nextRoute = { "removed-bot" },
            )
            assertNull(state.nextBot)
            assertEquals("beta", state.composer.botProfile)

            // Verified route with no saved editor or group draft updates both nextBot and composer.
            restoreDefaultComposerIfVerified(
                state = state,
                prefs = prefs,
                accountKey = "acct",
                profiles = profiles,
                hasRoomDraft = { false },
                inviteGroup = false,
                nextRoute = { "alpha" },
            )
            assertEquals("alpha", state.nextBot)
            assertEquals("alpha", state.composer.botProfile)
            assertEquals(state.composer.key, state.currentKey)
        }

    @Test
    fun restoreOnceBindsSavedRoomAndChecksPhysicalSessionDenialSeparately() =
        runTest(dispatcher) {
            val persistence =
                WorkspacePersistenceCoordinator(
                    prefs = prefs,
                    accountKey = "acct",
                    isLogged = { state.logged },
                    isRestored = { true },
                    currentSession = { state.current },
                    composerSession = { state.composer },
                    sessionOrder = { state.order },
                    sessions = { state.sessions },
                    saveReadingPosition = {},
                    returningCheckpoints = { emptySet() },
                    commitReturnedDraftsIfWaiting = { null },
                )
            val observation =
                SessionObservationCoordinator(
                    readStoredReceipt = { _, _, _, _ -> JSONObject() },
                    onClearedStaleObserved = { _, _ -> },
                    onTerminalObserved = { _, _, _ -> },
                    onUnauthorized = {},
                )
            val room =
                HostedGroupRoom(
                    profile = "alpha",
                    id = "room-9",
                    name = "Design",
                    members = emptyList(),
                    created = true,
                    updatedAt = 2L,
                )
            val bound = mutableMapOf<String, HostedGroupRoom>()
            val roomByDraft = mutableMapOf("draft-slot" to room)
            val physicalDeniedCalls = mutableListOf<Pair<String?, String?>>()
            assertTrue(prefs.edit().putString("mo_current_room:acct", "draft-slot").commit())

            withDashboardTestApi { _, api ->
                val historyLoader =
                    SessionHistoryLoader(
                        api = api,
                        state = state,
                        scope = scope,
                        authGeneration = state.authGeneration,
                        localSearch = NoopHistorySearch(),
                        canDisplayProfile = { true },
                        onUnauthorized = {},
                    )
                val coordinator =
                    buildColdStartRestoreCoordinator(
                        prefs = prefs,
                        accountKey = "acct",
                        state = state,
                        scope = scope,
                        persistence = persistence,
                        historyLoader = historyLoader,
                        observationCoordinator = observation,
                        bindGroup = { key, value -> bound[key] = value },
                        roomForDraft = { roomByDraft[it] },
                        isPhysicalSessionDenied = { profile, sid ->
                            physicalDeniedCalls += profile to sid
                            sid == "hidden-sid"
                        },
                        isSessionDenied = { false },
                        awaitingVerification = { false },
                        crossesForkBoundary = { false },
                        canDisplayProfile = { true },
                        canChat = { true },
                        nextRoute = { "alpha" },
                        hydrateReadingPosition = { _, _ -> },
                        touchReadingPosition = {},
                        watchSubagents = {},
                        holdDesktopDelivery = {},
                        startNativeRestoring = { _, _, _ -> false },
                    )
                assertNull(coordinator.restoreOnce())
                assertTrue(state.restored)
                assertTrue(state.queueRestoreReady)
                assertSame(room, bound[room.key])
                assertEquals(state.groupSession(room.key, room.profile).key, state.currentKey)

                // Saved row exercises isPhysicalSessionDenied independently of isSessionDenied (false).
                state.restored = false
                state.restoring = false
                val saved = SavedSession(sid = "hidden-sid", botProfile = "alpha", title = "Secret", updatedAt = 10L)
                val editor = prefs.edit()
                writeSavedSessionIndex(editor, listOf(saved), readSavedSessionIndex(prefs))
                assertTrue(editor.commit())
                coordinator.restoreOnce()?.join()
                assertTrue(("alpha" to "hidden-sid") in physicalDeniedCalls)
            }
        }
}
