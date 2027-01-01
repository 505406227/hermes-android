package app.hermes.android

import android.content.res.Resources
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootHomeNavigationOwnerTest {
    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDownMainDispatcher() {
        Dispatchers.resetMain()
    }

    private fun newState(): ChatState =
        ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())).apply {
            logged = true
        }

    private fun owns(
        logged: Boolean = true,
        authGeneration: Int = 3,
        uiAuth: Int = 3,
        currentSession: SessionState,
        session: SessionState = currentSession,
        navigation: MobileNavigation,
        commandPaletteVisible: Boolean = false,
        reviewActive: Boolean = false,
        stopRequestActive: Boolean = false,
        hasPendingReview: Boolean = false,
        errorRecoveryActive: Boolean = false,
        drawerIsOpen: Boolean = false,
        drawerTargetClosed: Boolean = true,
        multiSelectDeleteMode: Boolean = false,
        sidePanelOpen: Boolean = false,
        requestedPromptActive: Boolean = false,
    ): Boolean =
        isChatKeyboardOwned(
            logged = logged,
            authGeneration = authGeneration,
            uiAuth = uiAuth,
            currentSession = currentSession,
            session = session,
            navigation = navigation,
            commandPaletteVisible = commandPaletteVisible,
            reviewActive = reviewActive,
            stopRequestActive = stopRequestActive,
            hasPendingReview = hasPendingReview,
            errorRecoveryActive = errorRecoveryActive,
            drawerIsOpen = drawerIsOpen,
            drawerTargetClosed = drawerTargetClosed,
            multiSelectDeleteMode = multiSelectDeleteMode,
            sidePanelOpen = sidePanelOpen,
            requestedPromptActive = requestedPromptActive,
        )

    private fun privateRow(
        key: String,
        session: SessionState,
    ): MessageFeedRow =
        MessageFeedRow(
            item = SessionSidebarItem(key, key, "", false, 1L, {}, profileName = session.botProfile),
            summary = MessageSummary("", 1L, 0, MessageStatus.Idle),
            shelf = null,
            local = session,
        )

    @Test
    fun chatKeyboardOwnershipRejectsEveryOverlayDrawerAuthAndSessionMismatch() {
        val navigation = MobileNavigation(HomePage.Chat)
        val current = SessionState("s1")
        val other = SessionState("s2")

        assertTrue(owns(currentSession = current, navigation = navigation))
        assertFalse(owns(logged = false, currentSession = current, navigation = navigation))
        assertFalse(owns(authGeneration = 2, uiAuth = 3, currentSession = current, navigation = navigation))
        assertFalse(owns(currentSession = other, session = current, navigation = navigation))
        assertFalse(owns(currentSession = current, navigation = MobileNavigation(HomePage.Messages)))
        assertFalse(owns(currentSession = current, navigation = navigation, commandPaletteVisible = true))
        assertFalse(owns(currentSession = current, navigation = navigation, reviewActive = true))
        assertFalse(owns(currentSession = current, navigation = navigation, stopRequestActive = true))
        assertFalse(owns(currentSession = current, navigation = navigation, hasPendingReview = true))
        assertFalse(owns(currentSession = current, navigation = navigation, errorRecoveryActive = true))
        assertFalse(owns(currentSession = current, navigation = navigation, drawerIsOpen = true))
        assertFalse(owns(currentSession = current, navigation = navigation, drawerTargetClosed = false))
        assertFalse(owns(currentSession = current, navigation = navigation, multiSelectDeleteMode = true))
        assertFalse(owns(currentSession = current, navigation = navigation, sidePanelOpen = true))
        assertFalse(owns(currentSession = current, navigation = navigation, requestedPromptActive = true))

        navigation.workspace = HermesWorkspace.Directory(HomeTab.Activity)
        assertFalse(owns(currentSession = current, navigation = navigation))

        navigation.workspace = null
        navigation.overlay = NavigationOverlay.Directory
        assertFalse(owns(currentSession = current, navigation = navigation))
    }

    @Test
    fun authorizedScheduleAndLibraryRejectStaleAuthAndUnpermittedTargets() {
        val artifact =
            SafeLibraryArtifact(
                id = "art-1",
                kind = LibraryArtifactKind.ATTACHMENT,
                title = "Report",
                subtitle = "PDF",
                sessionId = "sid-1",
                profile = "alpha",
                sessionTitle = "Session",
                timestampMs = 10L,
            )

        assertTrue(
            canOpenAuthorizedSchedule(
                logged = true,
                authGeneration = 5,
                uiAuth = 5,
                owner = "alpha",
                verifiedRoutes = listOf("alpha"),
                canDisplayProfile = { it == "alpha" },
            ),
        )
        assertFalse(
            canOpenAuthorizedSchedule(
                logged = false,
                authGeneration = 5,
                uiAuth = 5,
                owner = "alpha",
                verifiedRoutes = listOf("alpha"),
                canDisplayProfile = { true },
            ),
        )
        assertFalse(
            canOpenAuthorizedSchedule(
                logged = true,
                authGeneration = 6,
                uiAuth = 5,
                owner = "alpha",
                verifiedRoutes = listOf("alpha"),
                canDisplayProfile = { true },
            ),
        )
        assertFalse(
            canOpenAuthorizedSchedule(
                logged = true,
                authGeneration = 5,
                uiAuth = 5,
                owner = "beta",
                verifiedRoutes = listOf("alpha"),
                canDisplayProfile = { true },
            ),
        )
        assertFalse(
            canOpenAuthorizedSchedule(
                logged = true,
                authGeneration = 5,
                uiAuth = 5,
                owner = "alpha",
                verifiedRoutes = listOf("alpha"),
                canDisplayProfile = { false },
            ),
        )

        assertTrue(
            canOpenAuthorizedLibrary(
                logged = true,
                authGeneration = 5,
                uiAuth = 5,
                artifact = null,
                canRead = { false },
            ),
        )
        assertFalse(
            canOpenAuthorizedLibrary(
                logged = false,
                authGeneration = 5,
                uiAuth = 5,
                artifact = null,
                canRead = { true },
            ),
        )
        assertFalse(
            canOpenAuthorizedLibrary(
                logged = true,
                authGeneration = 4,
                uiAuth = 5,
                artifact = null,
                canRead = { true },
            ),
        )
        assertFalse(
            canOpenAuthorizedLibrary(
                logged = true,
                authGeneration = 5,
                uiAuth = 5,
                artifact = artifact,
                canRead = { false },
            ),
        )
        assertTrue(
            canOpenAuthorizedLibrary(
                logged = true,
                authGeneration = 5,
                uiAuth = 5,
                artifact = artifact,
                canRead = { it.id == "art-1" },
            ),
        )
    }

    @Test
    fun modeTransitionSwitchesBetweenStandardAndMinimalPreservingAndClearingState() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val botPreferences = BotProfilePreferences(prefs, "acct-1")
        val state = newState()
        val searchState = RootSearchNavigationState(state, LocalSessionSearch.forTesting())
        val navigation = MobileNavigation(HomePage.Messages)
        val previous = state.trackSession("sid-1", "alpha")
        state.currentKey = previous.key
        navigation.workspace = HermesWorkspace.Directory(HomeTab.Activity)
        navigation.viaHistory = true
        navigation.requestStandardMode({ "search" }, previous) {}
        navigation.requestAdjacent(previous, 1)
        searchState.requestHistorySearch(HistorySearchRequest("q", null), navigation.captureOrigin(previous))

        val saved = mutableListOf<SessionState>()
        val switched = mutableListOf<String>()
        var recentChosen = 0
        var splitClosed = 0
        var drawerClosed = 0
        var denied = false

        assertFalse(
            applyModeTransition(
                mode = UsageMode.Standard,
                keepDestination = false,
                state = state,
                navigation = navigation,
                searchState = searchState,
                botPreferences = botPreferences,
                canDisplayProfile = { true },
                isSessionDenied = { denied },
                saveReadingPositionNow = { saved += it },
                chooseRecentPrivate = { recentChosen++ },
                switchTo = { switched += it },
                closeSplit = { splitClosed++ },
                closeDrawer = { drawerClosed++ },
            ),
        )

        assertTrue(
            applyModeTransition(
                mode = UsageMode.Minimal,
                keepDestination = false,
                state = state,
                navigation = navigation,
                searchState = searchState,
                botPreferences = botPreferences,
                canDisplayProfile = { true },
                isSessionDenied = { denied },
                saveReadingPositionNow = { saved += it },
                chooseRecentPrivate = { recentChosen++ },
                switchTo = { switched += it },
                closeSplit = { splitClosed++ },
                closeDrawer = { drawerClosed++ },
            ),
        )
        assertEquals(UsageMode.Minimal, botPreferences.activeMode)
        assertEquals(HomePage.Messages, navigation.standardPage)
        assertEquals(previous.key, navigation.standardSession)
        assertEquals(HomePage.Chat, navigation.page)
        assertNull(navigation.workspace)
        assertNull(navigation.pendingStandard)
        assertNull(navigation.adjacentRequest)
        assertNull(searchState.historySearchOrigin)
        assertFalse(navigation.viaHistory)
        assertEquals(listOf(previous), saved)
        assertEquals(1, recentChosen)
        assertEquals(1, splitClosed)
        assertEquals(1, drawerClosed)

        // Switching back to Standard skips denied previous session and restores standardPage.
        denied = true
        assertTrue(
            applyModeTransition(
                mode = UsageMode.Standard,
                keepDestination = false,
                state = state,
                navigation = navigation,
                searchState = searchState,
                botPreferences = botPreferences,
                canDisplayProfile = { true },
                isSessionDenied = { denied },
                saveReadingPositionNow = { saved += it },
                chooseRecentPrivate = { recentChosen++ },
                switchTo = { switched += it },
                closeSplit = { splitClosed++ },
                closeDrawer = { drawerClosed++ },
            ),
        )
        assertTrue(switched.isEmpty())
        assertEquals(HomePage.Messages, navigation.page)
        assertNull(navigation.standardSession)
        assertNull(navigation.standardPage)

        // Back to Minimal then Standard with keepDestination=true keeps Chat with backTo=Messages.
        denied = false
        applyModeTransition(
            mode = UsageMode.Minimal,
            keepDestination = false,
            state = state,
            navigation = navigation,
            searchState = searchState,
            botPreferences = botPreferences,
            canDisplayProfile = { true },
            isSessionDenied = { denied },
            saveReadingPositionNow = { saved += it },
            chooseRecentPrivate = { recentChosen++ },
            switchTo = { switched += it },
            closeSplit = { splitClosed++ },
            closeDrawer = { drawerClosed++ },
        )
        applyModeTransition(
            mode = UsageMode.Standard,
            keepDestination = true,
            state = state,
            navigation = navigation,
            searchState = searchState,
            botPreferences = botPreferences,
            canDisplayProfile = { true },
            isSessionDenied = { denied },
            saveReadingPositionNow = { saved += it },
            chooseRecentPrivate = { recentChosen++ },
            switchTo = { switched += it },
            closeSplit = { splitClosed++ },
            closeDrawer = { drawerClosed++ },
        )
        assertEquals(HomePage.Chat, navigation.page)
        assertEquals(HomePage.Messages, navigation.backTo)
        assertTrue(switched.isEmpty())
    }

    @Test
    fun backNavigationResumesPaletteOrRestoresAuthorizedReturnWorkspace() {
        val state = newState()
        val searchState = RootSearchNavigationState(state, LocalSessionSearch.forTesting())
        val navigation = MobileNavigation(HomePage.Chat)
        val session = state.trackSession("sid-1", "alpha")
        state.currentKey = session.key
        var paletteResumed = 0
        var forkLeft = 0
        var saved = 0

        searchState.markPaletteConversation(session)
        performBackNavigation(
            enabled = true,
            state = state,
            navigation = navigation,
            searchState = searchState,
            verifiedRoutes = listOf("alpha"),
            canDisplayProfile = { it == "alpha" },
            saveReadingPositionNow = { saved++ },
            leaveFork = { forkLeft++ },
            resumePaletteResults = { paletteResumed++ },
        )
        assertEquals(1, paletteResumed)
        assertEquals(0, forkLeft)
        assertEquals(0, saved)

        navigation.scheduleReturn = "alpha"
        performBackNavigation(
            enabled = false,
            state = state,
            navigation = navigation,
            searchState = searchState,
            verifiedRoutes = listOf("alpha"),
            canDisplayProfile = { it == "alpha" },
            saveReadingPositionNow = { saved++ },
            leaveFork = { forkLeft++ },
            resumePaletteResults = { paletteResumed++ },
        )
        assertEquals(1, saved)
        assertEquals(1, forkLeft)
        assertEquals(HermesWorkspace.Schedule(sourceProfile = "alpha"), navigation.workspace)

        navigation.workspace = null
        navigation.libraryReturn = HermesWorkspace.Library("alpha", "art-1")
        performBackNavigation(
            enabled = false,
            state = state,
            navigation = navigation,
            searchState = searchState,
            verifiedRoutes = emptyList(),
            canDisplayProfile = { it == "alpha" },
            saveReadingPositionNow = { saved++ },
            leaveFork = { forkLeft++ },
            resumePaletteResults = { paletteResumed++ },
        )
        assertEquals(HermesWorkspace.Library("alpha", "art-1"), navigation.workspace)

        // Revoked profile cannot resume botReturn.
        navigation.workspace = null
        navigation.botReturn = HermesWorkspace.Settings("beta")
        performBackNavigation(
            enabled = false,
            state = state,
            navigation = navigation,
            searchState = searchState,
            verifiedRoutes = emptyList(),
            canDisplayProfile = { it == "alpha" },
            saveReadingPositionNow = { saved++ },
            leaveFork = { forkLeft++ },
            resumePaletteResults = { paletteResumed++ },
        )
        assertNull(navigation.workspace)
    }

    @Test
    fun consumeAdjacentConversationSetsChineseHintWhenMissingAndSavesReadingBeforeOpen() {
        val state = newState()
        val navigation = MobileNavigation(HomePage.Chat)
        val first = state.trackSession("sid-1", "alpha")
        val second = state.trackSession("sid-2", "alpha")
        state.currentKey = first.key
        val feed = listOf(privateRow("r1", first), privateRow("r2", second))
        val events = mutableListOf<String>()

        navigation.requestAdjacent(first, -1)
        assertFalse(
            consumeAdjacentConversation(
                minimal = false,
                state = state,
                navigation = navigation,
                session = first,
                currentFeed = feed,
                ownsKeyboard = { true },
                saveReadingPositionNow = { events += "save:${it.key}" },
                openMessage = { events += "open:${it.key}" },
            ),
        )
        assertEquals("没有相邻的对话，可在最近对话中选择", state.hint)
        assertTrue(events.isEmpty())

        // Stale origin or minimal mode ignores the request.
        state.hint = null
        navigation.requestAdjacent(first, 1)
        assertFalse(
            consumeAdjacentConversation(
                minimal = true,
                state = state,
                navigation = navigation,
                session = first,
                currentFeed = feed,
                ownsKeyboard = { true },
                saveReadingPositionNow = { events += "save:${it.key}" },
                openMessage = { events += "open:${it.key}" },
            ),
        )
        assertNull(state.hint)
        assertTrue(events.isEmpty())

        // Valid adjacent request saves reading position strictly before opening target.
        navigation.requestAdjacent(first, 1)
        assertTrue(
            consumeAdjacentConversation(
                minimal = false,
                state = state,
                navigation = navigation,
                session = first,
                currentFeed = feed,
                ownsKeyboard = { true },
                saveReadingPositionNow = { events += "save:${it.key}" },
                openMessage = { events += "open:${it.key}" },
            ),
        )
        assertEquals(listOf("save:${first.key}", "open:${feed[1].key}"), events)
    }

    @Test
    fun continuePendingStandardModeConsumesStaleAuthWithoutSwitching() {
        val state = newState()
        val session = state.trackSession("sid-1", "alpha")
        state.currentKey = session.key
        val navigation = MobileNavigation(HomePage.Chat, owner = "acct", generation = 2)
        val label: (Resources) -> String = { "Search" }
        var switched = 0
        var opened = 0

        state.authGeneration = 3
        navigation.requestStandardMode(label, session, open = { opened++ })
        val staleTarget = requireNotNull(navigation.pendingStandard)
        continuePendingStandardMode(staleTarget, state, navigation) { switched++ }
        assertNull(navigation.pendingStandard)
        assertEquals(0, switched)
        assertEquals(0, opened)

        state.authGeneration = 2
        navigation.requestStandardMode(label, session, open = { opened++ })
        val validTarget = requireNotNull(navigation.pendingStandard)
        continuePendingStandardMode(validTarget, state, navigation) { switched++ }
        assertNull(navigation.pendingStandard)
        assertEquals(1, switched)
        assertEquals(1, opened)
    }
}
