package app.hermes.android

import androidx.compose.material3.DrawerValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

class ChatReadingGateTest {
    @get:Rule val temp = TemporaryFolder()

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
        val origin = "https://example.invalid/".toHttpUrl()
        val client = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
        val auth =
            HermesNativeAuth(
                origin,
                client,
                object : NativeCredentialStore {
                    override fun read() = NativeCredentials("test", "fixture", 4_000_000_000L, "local-reader")

                    override fun write(credentials: NativeCredentials?) = error("No credential changes")
                },
            )
        val api = Api(origin, client, auth)
        val account = "reading-gate-${UUID.randomUUID()}"
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val device = DeliveryPersistenceTest.Device(temp.newFolder())
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile requests") },
                loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                dispatcher = Dispatchers.Unconfined,
            )
        val groups = HostedGroups(device, account) { error("No gateway") }
        val state = ChatState().apply { logged = true }
        val access =
            RootSessionAccessPolicy(
                state = state,
                profiles = profiles,
                botPreferences = BotProfilePreferences(prefs, account),
                groups = groups,
                readingPositions = ChatReadingPositionStore(prefs, account),
                inputHistories = ComposerHistoryBook(device, account, api),
            )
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
            val sentinelLink =
                SessionForkLink(
                    profileSessionKey("other", "p"),
                    profileSessionKey("other", "c"),
                    "P",
                    "C",
                )
            state.knownForkLinks =
                object : AbstractList<SessionForkLink>() {
                    override val size: Int = 1

                    override fun get(index: Int): SessionForkLink =
                        if (index == 0) sentinelLink else throw IndexOutOfBoundsException(index.toString())

                    override fun iterator(): Iterator<SessionForkLink> {
                        parentMapCalls++
                        return listOf(sentinelLink).iterator()
                    }
                }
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

            fun makeTarget(
                candidate: SessionState,
                showVerifiedHistory: Boolean = true,
                currentRoom: HostedGroupRoom? = null,
            ): ActiveChatSessionTarget =
                ActiveChatSessionTarget(
                    state = state,
                    session = candidate,
                    capturedAuth = state.authGeneration,
                    profile = candidate.botProfile,
                    room = currentRoom,
                    minimal = false,
                    showVerifiedHistory = showVerifiedHistory,
                    showSessionHistory = true,
                    isPrivateAuthority = false,
                    access = access,
                    crossesForkBoundary = { false },
                )

            assertEquals(
                emptySet<String>(),
                resolveActiveChatSessionKeys(
                    target = makeTarget(candidate = session, showVerifiedHistory = true, currentRoom = null),
                    mayRead = false,
                    directoryRouter = router,
                ),
            )
            assertEquals(
                emptySet<String>(),
                resolveActiveChatSessionKeys(
                    target = makeTarget(candidate = session, showVerifiedHistory = false, currentRoom = null),
                    mayRead = true,
                    directoryRouter = router,
                ),
            )
            val room = HostedGroupRoom("alpha", "r1", "Group", listOf(HostedGroupMember("alpha")), true, 1L)
            assertEquals(
                emptySet<String>(),
                resolveActiveChatSessionKeys(
                    target = makeTarget(candidate = session, showVerifiedHistory = true, currentRoom = room),
                    mayRead = true,
                    directoryRouter = router,
                ),
            )
            assertEquals(0, parentMapCalls)

            val keys =
                resolveActiveChatSessionKeys(
                    target = makeTarget(candidate = session, showVerifiedHistory = true, currentRoom = null),
                    mayRead = true,
                    directoryRouter = router,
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
                    target = makeTarget(candidate = unknownSession, showVerifiedHistory = true, currentRoom = null),
                    mayRead = true,
                    directoryRouter = router,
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
            val forkRouter =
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
                    target = makeTarget(candidate = forkSession, showVerifiedHistory = true, currentRoom = null),
                    mayRead = true,
                    directoryRouter = forkRouter,
                ),
            )
        } finally {
            groups.close()
            profiles.close()
            api.deactivate()
            state.appScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
