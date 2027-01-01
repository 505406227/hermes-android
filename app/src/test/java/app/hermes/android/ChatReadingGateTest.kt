package app.hermes.android

import androidx.compose.material3.DrawerValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatReadingGateTest {
    private fun mayReadNow(
        drawerLeavesChatVisible: Boolean = true,
        workspaceOpen: Boolean = false,
        page: HomePage = HomePage.Chat,
        hasNavigationOverlay: Boolean = false,
        commandPaletteVisible: Boolean = false,
        hasParityReview: Boolean = false,
        hasParityStopRequest: Boolean = false,
        multiSelectDeleteMode: Boolean = false,
        sidePanelOpen: Boolean = false,
        hasRequestedRooms: Boolean = false,
        hasPendingReview: Boolean = false,
        referenceControlsVisible: Boolean = false,
        panelCoversChat: Boolean = false,
        drawerCurrentValue: DrawerValue = DrawerValue.Closed,
        drawerTargetValue: DrawerValue = DrawerValue.Closed,
        splitActive: Boolean = false,
        inGroupRoom: Boolean = false,
        showVerifiedHistory: Boolean = true,
        showSessionHistory: Boolean = true,
        sessionDenied: Boolean = false,
    ): Boolean =
        evaluateChatMayReadNow(
            drawerLeavesChatVisible = drawerLeavesChatVisible,
            workspaceOpen = workspaceOpen,
            page = page,
            hasNavigationOverlay = hasNavigationOverlay,
            commandPaletteVisible = commandPaletteVisible,
            hasParityReview = hasParityReview,
            hasParityStopRequest = hasParityStopRequest,
            multiSelectDeleteMode = multiSelectDeleteMode,
            sidePanelOpen = sidePanelOpen,
            hasRequestedRooms = hasRequestedRooms,
            hasPendingReview = hasPendingReview,
            referenceControlsVisible = referenceControlsVisible,
            panelCoversChat = panelCoversChat,
            drawerCurrentValue = drawerCurrentValue,
            drawerTargetValue = drawerTargetValue,
            splitActive = splitActive,
            inGroupRoom = inGroupRoom,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            sessionDenied = sessionDenied,
        )

    @Test
    fun dynamicDrawerAndPanelGuardsBlockReadingImmediately() {
        assertTrue(mayReadNow())
        assertFalse(mayReadNow(drawerLeavesChatVisible = false))
        assertFalse(mayReadNow(panelCoversChat = true))
        assertFalse(mayReadNow(drawerCurrentValue = DrawerValue.Open))
        assertFalse(mayReadNow(drawerTargetValue = DrawerValue.Open))
        assertFalse(mayReadNow(splitActive = true))
        assertFalse(mayReadNow(workspaceOpen = true))
        assertFalse(mayReadNow(page = HomePage.History))
        assertFalse(mayReadNow(hasNavigationOverlay = true))
        assertFalse(mayReadNow(commandPaletteVisible = true))
        assertFalse(mayReadNow(hasParityReview = true))
        assertFalse(mayReadNow(hasParityStopRequest = true))
        assertFalse(mayReadNow(multiSelectDeleteMode = true))
        assertFalse(mayReadNow(sidePanelOpen = true))
        assertFalse(mayReadNow(hasRequestedRooms = true))
        assertFalse(mayReadNow(hasPendingReview = true))
        assertFalse(mayReadNow(referenceControlsVisible = true))
        assertFalse(mayReadNow(sessionDenied = true))
    }

    @Test
    fun privateAndGroupChatsUseTheirOwnHistoryFlags() {
        assertTrue(mayReadNow(inGroupRoom = false, showVerifiedHistory = true, showSessionHistory = false))
        assertFalse(mayReadNow(inGroupRoom = false, showVerifiedHistory = false, showSessionHistory = true))
        assertTrue(mayReadNow(inGroupRoom = true, showVerifiedHistory = false, showSessionHistory = true))
        assertFalse(mayReadNow(inGroupRoom = true, showVerifiedHistory = true, showSessionHistory = false))
    }

    @Test
    fun readingAllowedRequiresPrivateAuthorizedCurrentSession() {
        assertTrue(
            evaluateChatReadingAllowed(
                mayReadNow = true,
                inGroupRoom = false,
                logged = true,
                authMatches = true,
                canChatProfile = true,
                canListProfile = true,
                page = HomePage.Chat,
                isCurrentSession = true,
            ),
        )
        assertFalse(
            evaluateChatReadingAllowed(
                mayReadNow = false,
                inGroupRoom = false,
                logged = true,
                authMatches = true,
                canChatProfile = true,
                canListProfile = true,
                page = HomePage.Chat,
                isCurrentSession = true,
            ),
        )
        assertFalse(
            evaluateChatReadingAllowed(
                mayReadNow = true,
                inGroupRoom = true,
                logged = true,
                authMatches = true,
                canChatProfile = true,
                canListProfile = true,
                page = HomePage.Chat,
                isCurrentSession = true,
            ),
        )
        assertFalse(
            evaluateChatReadingAllowed(
                mayReadNow = true,
                inGroupRoom = false,
                logged = true,
                authMatches = false,
                canChatProfile = true,
                canListProfile = true,
                page = HomePage.Chat,
                isCurrentSession = true,
            ),
        )
        assertFalse(
            evaluateChatReadingAllowed(
                mayReadNow = true,
                inGroupRoom = false,
                logged = true,
                authMatches = true,
                canChatProfile = false,
                canListProfile = true,
                page = HomePage.Chat,
                isCurrentSession = true,
            ),
        )
        assertFalse(
            evaluateChatReadingAllowed(
                mayReadNow = true,
                inGroupRoom = false,
                logged = true,
                authMatches = true,
                canChatProfile = true,
                canListProfile = false,
                page = HomePage.Chat,
                isCurrentSession = true,
            ),
        )
        assertFalse(
            evaluateChatReadingAllowed(
                mayReadNow = true,
                inGroupRoom = false,
                logged = true,
                authMatches = true,
                canChatProfile = true,
                canListProfile = true,
                page = HomePage.History,
                isCurrentSession = true,
            ),
        )
        assertFalse(
            evaluateChatReadingAllowed(
                mayReadNow = true,
                inGroupRoom = false,
                logged = true,
                authMatches = true,
                canChatProfile = true,
                canListProfile = true,
                page = HomePage.Chat,
                isCurrentSession = false,
            ),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun resolveActiveChatSessionKeysRespectsVisibilityAndForkBoundary() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val state = ChatState().apply { logged = true }
        try {
            val session =
                SessionState("chat").apply {
                    botProfile = "alpha"
                    sessionId = "s1"
                }
            val entry =
                DirectorySession(
                    sessionId = profileSessionKey("alpha", "s1"),
                    aliases = setOf(profileSessionKey("alpha", "s1"), profileSessionKey("alpha", "old1")),
                    title = "Demo",
                    startedAt = 1L,
                    running = false,
                    storedSessionId = profileSessionKey("alpha", "s1"),
                )
            state.directory = state.directory.copy(stored = listOf(entry))
            var parentMapCalls = 0
            val router =
                DirectorySessionRouter(
                    state = state,
                    archivedEntries = { emptyList() },
                    forkLinks = { state.knownForkLinks },
                    routinesSnapshots = { emptyMap() },
                    isProfileActive = { false },
                    canListSessions = { true },
                    isSessionDenied = { false },
                    isPhysicalDenied = { _, _ -> false },
                    onForkQuarantined = {},
                )

            assertEquals(
                emptySet<String>(),
                resolveActiveChatSessionKeys(
                    mayRead = false,
                    showVerifiedHistory = true,
                    currentRoom = null,
                    session = session,
                    directoryRouter = router,
                    currentForkParentMap = {
                        parentMapCalls++
                        emptyMap()
                    },
                ),
            )
            assertEquals(
                emptySet<String>(),
                resolveActiveChatSessionKeys(
                    mayRead = true,
                    showVerifiedHistory = false,
                    currentRoom = null,
                    session = session,
                    directoryRouter = router,
                    currentForkParentMap = {
                        parentMapCalls++
                        emptyMap()
                    },
                ),
            )
            val room = HostedGroupRoom("alpha", "r1", "Group", listOf(HostedGroupMember("alpha")), true, 1L)
            assertEquals(
                emptySet<String>(),
                resolveActiveChatSessionKeys(
                    mayRead = true,
                    showVerifiedHistory = true,
                    currentRoom = room,
                    session = session,
                    directoryRouter = router,
                    currentForkParentMap = {
                        parentMapCalls++
                        emptyMap()
                    },
                ),
            )
            assertEquals(0, parentMapCalls)

            val keys =
                resolveActiveChatSessionKeys(
                    mayRead = true,
                    showVerifiedHistory = true,
                    currentRoom = null,
                    session = session,
                    directoryRouter = router,
                    currentForkParentMap = {
                        parentMapCalls++
                        emptyMap()
                    },
                )
            assertEquals(1, parentMapCalls)
            assertTrue(profileSessionKey("alpha", "s1") in keys)
            assertTrue(profileSessionKey("alpha", "old1") in keys)

            val unknownSession =
                SessionState("unknown").apply {
                    botProfile = "alpha"
                    sessionId = "s2"
                }
            assertEquals(
                setOf(profileSessionKey("alpha", "s2")),
                resolveActiveChatSessionKeys(
                    mayRead = true,
                    showVerifiedHistory = true,
                    currentRoom = null,
                    session = unknownSession,
                    directoryRouter = router,
                    currentForkParentMap = { emptyMap() },
                ),
            )

            val forkParent =
                DirectorySession(
                    sessionId = profileSessionKey("alpha", "parent"),
                    aliases = setOf(profileSessionKey("alpha", "parent")),
                    title = "Parent",
                    startedAt = 1L,
                    running = false,
                    storedSessionId = profileSessionKey("alpha", "parent"),
                )
            val forkChild =
                DirectorySession(
                    sessionId = profileSessionKey("alpha", "child"),
                    aliases = setOf(profileSessionKey("alpha", "child")),
                    title = "Child",
                    startedAt = 2L,
                    running = false,
                    storedSessionId = profileSessionKey("alpha", "child"),
                    branchedFrom = "parent",
                )
            val forkSession =
                SessionState("fork").apply {
                    botProfile = "alpha"
                    sessionId = "parent"
                    storedSessionId = "child"
                }
            state.directory = state.directory.copy(stored = listOf(entry, forkParent, forkChild))
            state.knownForkLinks =
                listOf(
                    SessionForkLink(
                        profileSessionKey("alpha", "parent"),
                        profileSessionKey("alpha", "child"),
                        "Parent",
                        "Child",
                    ),
                )
            assertEquals(
                emptySet<String>(),
                resolveActiveChatSessionKeys(
                    mayRead = true,
                    showVerifiedHistory = true,
                    currentRoom = null,
                    session = forkSession,
                    directoryRouter = router,
                    currentForkParentMap = { emptyMap() },
                ),
            )
        } finally {
            state.appScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
