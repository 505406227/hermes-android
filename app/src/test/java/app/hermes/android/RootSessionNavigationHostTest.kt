package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootSessionNavigationHostTest {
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
                authGeneration = 2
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
    fun openBotDraftHonorsProfilesCanStartChatAndUpdatesDestinationAndReturn() =
        runTest(dispatcher) {
            val botPreferences = BotProfilePreferences(prefs, "acct")
            val navigation = MobileNavigation(HomePage.Messages)
            val profiles =
                testStore {
                    NativeProfileDirectory("alpha", listOf("alpha", "beta"))
                }
            var revealed = 0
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
            val router =
                DirectorySessionRouter(
                    state = state,
                    archivedEntries = { emptyList() },
                    forkLinks = { emptyList() },
                    routinesSnapshots = { emptyMap() },
                    isProfileActive = { false },
                    canListSessions = { true },
                    isSessionDenied = { false },
                    isPhysicalDenied = { _, _ -> false },
                    onForkQuarantined = {},
                )
            val observation =
                SessionObservationCoordinator(
                    readStoredReceipt = { _, _, _, _ -> JSONObject() },
                    onClearedStaleObserved = { _, _ -> },
                    onTerminalObserved = { _, _, _ -> },
                    onUnauthorized = {},
                )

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
                    buildSessionNavigationCoordinator(
                        state = state,
                        scope = scope,
                        directoryRouter = router,
                        persistence = persistence,
                        bindGroup = { _, _ -> },
                        roomForDraft = { null },
                        profiles = profiles,
                        botPreferences = botPreferences,
                        historyLoader = historyLoader,
                        observationCoordinator = observation,
                        navigation = navigation,
                        nextRoute = { "alpha" },
                        canDisplayProfile = { true },
                        canListSessions = { true },
                        isSessionDenied = { false },
                        isPhysicalDenied = { _, _ -> false },
                        crossesForkBoundary = { false },
                        hydrateReadingPosition = { _, _ -> },
                        touchReadingPosition = {},
                        saveReadingPosition = {},
                        enteringRead = {},
                        watchSubagents = {},
                        observeDirectorySession = {},
                        setNextProfile = botPreferences::selectOrClear,
                        setRequestedLocation = {},
                        revealDestinationChat = { revealed++ },
                    )

                // Even when canDisplayProfile/canListSessions return true, unverified profiles cannot start chat.
                assertFalse(coordinator.openBotDraft("beta", expectedAuth = 2))
                assertEquals(0, revealed)
                assertNull(navigation.botReturn)

                // After directory verification, openBotDraft succeeds and updates preferences + return target.
                profiles.refreshDirectory()
                val returnTarget = HermesWorkspace.Settings("beta")
                assertTrue(coordinator.openBotDraft("beta", expectedAuth = 2, returnTo = returnTarget))
                assertEquals("beta", state.composer.botProfile)
                assertEquals("beta", botPreferences.activeProfile)
                assertSame(returnTarget, navigation.botReturn)
                assertEquals(1, revealed)
                assertEquals(state.composer.key, state.currentKey)

                // Auth mismatch refuses silently without mutating activeProfile or botReturn.
                assertFalse(coordinator.openBotDraft("alpha", expectedAuth = 99))
                assertEquals("beta", state.composer.botProfile)
                assertEquals("beta", botPreferences.activeProfile)
                assertEquals(1, revealed)
            }
        }

    @Test
    fun switchToAndGroupBindingForwardToDistinctAdaptersAndPhysicalDenialIsPreserved() =
        runBlocking {
            val botPreferences = BotProfilePreferences(prefs, "acct")
            val navigation = MobileNavigation(HomePage.Chat)
            val profiles =
                BotProfileStore(
                    client = BotProfileClient { _, _, _ -> JSONObject() },
                    loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                    cache = null,
                    dispatcher = StandardTestDispatcher(),
                )
            val boundRooms = mutableMapOf<String, HostedGroupRoom>()
            val events = mutableListOf<String>()
            val physicalDeniedCalls = mutableListOf<Pair<String?, String?>>()
            val physicalDeniedSet = mutableSetOf<Pair<String?, String?>>("alpha" to "hidden-sid")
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
                    saveReadingPosition = { events += "persistReading:${it.key}" },
                    returningCheckpoints = { emptySet() },
                    commitReturnedDraftsIfWaiting = { null },
                )
            val router =
                DirectorySessionRouter(
                    state = state,
                    archivedEntries = { emptyList() },
                    forkLinks = { emptyList() },
                    routinesSnapshots = { emptyMap() },
                    isProfileActive = { false },
                    canListSessions = { true },
                    isSessionDenied = { false },
                    isPhysicalDenied = { profile, sid ->
                        physicalDeniedCalls += profile to sid
                        (profile to sid) in physicalDeniedSet
                    },
                    onForkQuarantined = {},
                )
            val observation =
                SessionObservationCoordinator(
                    readStoredReceipt = { _, _, _, _ -> JSONObject() },
                    onClearedStaleObserved = { _, _ -> },
                    onTerminalObserved = { _, _, _ -> },
                    onUnauthorized = {},
                )
            val sessionA = state.trackSession("sid-a", "alpha")
            val sessionB = state.trackSession("sid-b", "alpha")
            state.currentKey = sessionA.key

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
                    buildSessionNavigationCoordinator(
                        state = state,
                        scope = scope,
                        directoryRouter = router,
                        persistence = persistence,
                        bindGroup = { key, room ->
                            boundRooms[key] = room
                            events += "bind:$key"
                        },
                        roomForDraft = { boundRooms[it] },
                        profiles = profiles,
                        botPreferences = botPreferences,
                        historyLoader = historyLoader,
                        observationCoordinator = observation,
                        navigation = navigation,
                        nextRoute = { "alpha" },
                        canDisplayProfile = { true },
                        canListSessions = { true },
                        isSessionDenied = { false },
                        isPhysicalDenied = { profile, sid ->
                            physicalDeniedCalls += profile to sid
                            (profile to sid) in physicalDeniedSet
                        },
                        crossesForkBoundary = { false },
                        hydrateReadingPosition = { s, touch -> events += "hydrate:${s.key}:$touch" },
                        touchReadingPosition = { events += "touch:${it.key}" },
                        saveReadingPosition = { events += "save:${it.key}" },
                        enteringRead = {},
                        watchSubagents = { events += "watch:${it.key}" },
                        observeDirectorySession = { events += "observe:${it.key}" },
                        setNextProfile = botPreferences::selectOrClear,
                        setRequestedLocation = {},
                        revealDestinationChat = { events += "reveal" },
                    )

                assertTrue(coordinator.switchTo(sessionB.key))
                assertEquals(sessionB.key, state.currentKey)
                assertTrue("save:${sessionA.key}" in events)
                assertTrue("touch:${sessionB.key}" in events)
                assertTrue("watch:${sessionB.key}" in events)

                val room =
                    HostedGroupRoom(
                        profile = "alpha",
                        id = "room-1",
                        name = "Room",
                        members = emptyList(),
                        created = true,
                        updatedAt = 1L,
                    )
                val groupDraft = coordinator.draftForGroup(room)
                assertSame(room, boundRooms[room.key])
                assertEquals(room.key, groupDraft.hostedRoomKey)

                // Physical denial callback stays distinct from isSessionDenied (which returned false).
                val opened = coordinator.openSession(id = "hidden-sid", profile = "alpha")
                assertFalse(opened)
                assertTrue(("alpha" to "hidden-sid") in physicalDeniedCalls)
            }
        }
}
