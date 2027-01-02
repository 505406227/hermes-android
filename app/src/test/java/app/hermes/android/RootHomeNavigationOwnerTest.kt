package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.MutableState
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class RootHomeNavigationOwnerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()

    private class TestDevice(
        private val files: File,
        private val cache: File,
    ) : ContextWrapper(null) {
        private val backing = DeliveryPersistenceTest.Device(files)

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = files

        override fun getCacheDir(): File = cache

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences = backing.getSharedPreferences(name, mode)
    }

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

    private class NoOpKeepAwakeBackend : PhoneKeepAwakeBackend {
        override fun acquirePartialCpuLock(timeoutMs: Long): Boolean = false

        override fun releasePartialCpuLock() = Unit

        override fun readBatteryStatus(): BatteryStatusSnapshot = BatteryStatusSnapshot()
    }

    private class OwnerHarness(
        val owner: RootHomeNavigationOwner,
        val state: ChatState,
        val navigation: MobileNavigation,
        val scheduleNavigation: ScheduleNavigation,
        val parity: ParityRootState,
        val botPreferences: BotProfilePreferences,
        val sprint: SprintWorkspaceController,
        val drawer: DrawerState,
        val inboxState: RootResultAndInboxState,
        val fallbackLeaveForkCalls: () -> Int,
    )

    private fun withOwner(
        roster: List<String> = listOf("alpha", "beta"),
        defaultProfile: String = "alpha",
        initialPage: HomePage = HomePage.Messages,
        authGeneration: Int = 3,
        initialDrawerValue: DrawerValue = DrawerValue.Closed,
        block: suspend OwnerHarness.() -> Unit,
    ) = runTest(dispatcher) {
        val device = TestDevice(tempFolder.newFolder("files"), tempFolder.newFolder("cache"))
        val accountKey = "nav-owner-acct"
        val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        val state =
            ChatState(ComposerDraftStore(prefs)).apply {
                logged = true
                this.authGeneration = authGeneration
            }
        val scope = CoroutineScope(dispatcher)
        val navigation = MobileNavigation(initialPage, owner = accountKey, generation = authGeneration)
        val scheduleNavigation = ScheduleNavigation()
        val searchState = RootSearchNavigationState(state, LocalSessionSearch.forTesting())
        val botPreferences = BotProfilePreferences(prefs, accountKey)
        val readingPositions =
            ChatReadingPositionStore(
                device.accountPreferences("readingPositions", accountKey),
                accountKey,
            )
        val drawer = DrawerState(initialDrawerValue)
        withDashboardTestApi { _, api ->
            val profiles =
                BotProfileStore(
                    client = BotProfileClient { _, _, _ -> JSONObject() },
                    loadDirectory = { NativeProfileDirectory(defaultProfile, roster) },
                    cache = null,
                    dispatcher = dispatcher,
                )
            val groupsWithGateway = HostedGroups(device, accountKey, api.nativeGateway::withProfile)
            val inputHistories = ComposerHistoryBook(device, accountKey, api)
            val sprint =
                SprintWorkspaceController(
                    context = device,
                    api = api,
                    accountKey = accountKey,
                    scope = scope,
                    currentAuthGeneration = { state.authGeneration },
                    isLogged = { state.logged },
                )
            val personalAccess =
                PersonalSessionAccess(
                    prefs = device.accountPreferences("personalAccess", accountKey),
                    recoverSources = { emptySet() },
                )
            val taskAccess = TaskAccess(api, state, profiles, sprint, personalAccess)
            val wave2 =
                Wave2WorkspaceController(
                    context = device,
                    api = api,
                    sprint = sprint,
                    accountKey = accountKey,
                    scope = scope,
                    currentAuthGeneration = { state.authGeneration },
                    isLogged = { state.logged },
                    isProfileAllowed = { true },
                    directoryGrant = profiles::avatarGrant,
                )
            val access =
                RootSessionAccessPolicy(
                    state = state,
                    profiles = profiles,
                    botPreferences = botPreferences,
                    groups = groupsWithGateway,
                    readingPositions = readingPositions,
                    inputHistories = inputHistories,
                )
            access.bindDirectoryOwners(sprint, personalAccess, taskAccess)
            val accountLibrary =
                AccountLibrary(
                    controller = wave2,
                    groups = groupsWithGateway,
                    current = { true },
                    canDisplay = { true },
                    denied = { _, _ -> false },
                    aliases = { _, _ -> emptySet() },
                )
            val usageTracker = CommandPaletteUsageTracker(SharedPreferencesCommandPaletteUsageStore(prefs))
            val paletteController =
                CommandPaletteController(
                    usageTracker = usageTracker,
                    context = null,
                    onDispatchTarget = { _, _ -> },
                )
            val errorRecoveryController =
                ErrorRecoveryController(
                    RetryAfterScheduler(
                        store = SharedPreferencesRetryAfterTaskStore(prefs),
                        policy =
                            RetryLifecyclePolicy(
                                restartPolicy = RetryRestartPolicy.INVALIDATE_ON_RESTART,
                                maxOverdueWindowMs = 30_000L,
                            ),
                    ),
                )
            val mobileGrantStore = MobileGrantStore(InMemoryMobileGrantStorage())
            val parity =
                ParityRootState(
                    navigation = navigation,
                    serverRequestRouter = ServerRequestRouter(),
                    webPreviewHost = WebPreviewHostController(),
                    commandPaletteController = paletteController,
                    errorRecoveryController = errorRecoveryController,
                    onboardingStore = OnboardingStore(prefs, scopeKey = accountKey),
                    mobileGrantStore = mobileGrantStore,
                    mobileCoordinator = MobileExecutionCoordinator(mobileGrantStore),
                    richEmbedConsentStore = RichEmbedConsentStore(),
                    richEmbedMetadataClient = RichEmbedMetadataClient(RichEmbedConsentStore(), services = api.services),
                    transcriptPlaybackMemory = TranscriptPlaybackMemory(),
                    artifactTracker = ArtifactDiscoveryTracker(prefs, accountKey),
                    capabilityClient =
                        CapabilityManagementClient(
                            origin = api.origin,
                            client = api.authenticatedHttpClient,
                            identity = { api.identity },
                        ),
                    memoryClient =
                        MemoryEditorClient(
                            origin = api.origin,
                            client = api.authenticatedHttpClient,
                            identity = { api.identity },
                        ),
                    keepAwakeController = KeepAwakeController(NoOpKeepAwakeBackend()),
                    agentProgressProjector = AgentProgressProjector(),
                    agentProgressPublisher = AgentProgressNotificationPublisher(device),
                    chatStatusBarConfigStore = ChatStatusBarConfigStore(prefs, scopeKey = accountKey),
                )
            parity.ownerForBot = taskAccess::owner
            val persistence =
                WorkspacePersistenceCoordinator(
                    prefs = prefs,
                    accountKey = accountKey,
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
                    canListSessions = access::canListSessions,
                    isSessionDenied = access::isSessionDenied,
                    isPhysicalDenied = taskAccess::sessionHidden,
                    onForkQuarantined = {},
                )
            val observation =
                SessionObservationCoordinator(
                    readStoredReceipt = { _, _, _, _ -> JSONObject() },
                    onClearedStaleObserved = { _, _ -> },
                    onTerminalObserved = { _, _, _ -> },
                    onUnauthorized = {},
                )
            val historyLoader =
                SessionHistoryLoader(
                    api = api,
                    state = state,
                    scope = scope,
                    authGeneration = state.authGeneration,
                    localSearch = NoopHistorySearch(),
                    canDisplayProfile = access::canDisplayProfile,
                    onUnauthorized = {},
                )
            val inboxState =
                RootResultAndInboxState(
                    ownerAuthGeneration = authGeneration,
                    currentAuthGeneration = { state.authGeneration },
                    isLogged = { state.logged },
                )
            val sessionNavigation =
                buildSessionNavigationCoordinator(
                    state = state,
                    scope = scope,
                    directoryRouter = router,
                    persistence = persistence,
                    bindGroup = groupsWithGateway::bind,
                    roomForDraft = groupsWithGateway::roomForDraft,
                    profiles = profiles,
                    botPreferences = botPreferences,
                    historyLoader = historyLoader,
                    observationCoordinator = observation,
                    navigation = navigation,
                    nextRoute = access::nextRoute,
                    canDisplayProfile = access::canDisplayProfile,
                    canListSessions = access::canListSessions,
                    isSessionDenied = access::isSessionDenied,
                    isPhysicalDenied = taskAccess::sessionHidden,
                    crossesForkBoundary = access::crossesForkBoundary,
                    hydrateReadingPosition = access::hydrateReadingPosition,
                    touchReadingPosition = access::touchReadingPosition,
                    saveReadingPosition = access::saveReadingPositionNow,
                    enteringRead = {},
                    watchSubagents = {},
                    observeDirectorySession = {},
                    setNextProfile = botPreferences::selectOrClear,
                    setRequestedLocation = {},
                    revealDestinationChat = {
                        revealWorkspaceDestinationChat(navigation, searchState, drawer, scope)
                    },
                )
            var fallbackLeaveForkCalls = 0
            val owner =
                RootHomeNavigationOwner(
                    state = state,
                    navigation = navigation,
                    scheduleNavigation = scheduleNavigation,
                    searchState = searchState,
                    parity = parity,
                    taskAccess = taskAccess,
                    accountLibrary = accountLibrary,
                    botPreferences = botPreferences,
                    wave2 = wave2,
                    sessionNavigation = sessionNavigation,
                    access = access,
                    drawer = drawer,
                    inboxState = inboxState,
                    scope = scope,
                    leaveFork = { fallbackLeaveForkCalls++ },
                    switchTo = sessionNavigation::switchTo,
                    revealDestinationChat = {
                        revealWorkspaceDestinationChat(navigation, searchState, drawer, scope)
                    },
                    notifyKanbanIssue = {},
                    sprint = sprint,
                    profiles = profiles,
                )
            val harness =
                OwnerHarness(
                    owner = owner,
                    state = state,
                    navigation = navigation,
                    scheduleNavigation = scheduleNavigation,
                    parity = parity,
                    botPreferences = botPreferences,
                    sprint = sprint,
                    drawer = drawer,
                    inboxState = inboxState,
                    fallbackLeaveForkCalls = { fallbackLeaveForkCalls },
                )
            try {
                profiles.refreshDirectory()
                harness.block()
            } finally {
                groupsWithGateway.close()
                profiles.close()
                state.appScope.cancel()
                scope.cancel()
            }
        }
    }

    @Before
    fun setUpMainDispatcher() {
        Dispatchers.setMain(dispatcher)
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

    @Test
    fun openScheduleOrActivityEnforcesAuthRosterAndFallsBackToActivity() =
        withOwner(roster = listOf("alpha", "beta")) {
            owner.openScheduleOrActivity(primaryBot = "alpha", uiAuth = 3)
            assertEquals(HermesWorkspace.Schedule(sourceProfile = "alpha"), navigation.workspace)

            navigation.workspace = null
            owner.openScheduleOrActivity(primaryBot = null, uiAuth = 3)
            assertEquals(HermesWorkspace.Schedule(sourceProfile = "alpha"), navigation.workspace)

            // Unauthorized primaryBot never opens a revoked schedule; it falls back to Activity.
            navigation.workspace = null
            owner.openScheduleOrActivity(primaryBot = "revoked", uiAuth = 3)
            assertEquals(HermesWorkspace.Directory(HomeTab.Activity), navigation.workspace)

            // Stale auth generation or logged-out state fails closed without navigating.
            navigation.workspace = null
            owner.openScheduleOrActivity(primaryBot = "alpha", uiAuth = 2)
            assertNull(navigation.workspace)

            state.logged = false
            owner.openScheduleOrActivity(primaryBot = "alpha", uiAuth = 3)
            assertNull(navigation.workspace)
        }

    @Test
    fun openScheduleOrActivityFallsBackToActivityWhenRosterEmpty() =
        withOwner(roster = emptyList(), defaultProfile = "") {
            owner.openScheduleOrActivity(primaryBot = null, uiAuth = 3)
            assertEquals(HermesWorkspace.Directory(HomeTab.Activity), navigation.workspace)
        }

    @Test
    fun openKanbanOrActivityUsesTaskOwnerAndFallsBackWhenUnavailable() =
        withOwner(roster = listOf("alpha")) {
            owner.openKanbanOrActivity(primaryBot = "alpha")
            val page = navigation.overlay as? NavigationOverlay.Page
            assertEquals(ParityRoute.Kanban, page?.route)
            assertEquals("alpha", page?.owner?.profile)

            navigation.closeOverlays()
            owner.openKanbanOrActivity(primaryBot = null)
            assertEquals(HermesWorkspace.Directory(HomeTab.Activity), navigation.workspace)

            navigation.workspace = null
            sprint.setDirectoryDenied("alpha", true)
            owner.openKanbanOrActivity(primaryBot = "alpha")
            assertEquals(HermesWorkspace.Directory(HomeTab.Activity), navigation.workspace)

            // Stale navigation generation fails closed before touching overlays or tabs.
            navigation.workspace = null
            state.authGeneration = 4
            owner.openKanbanOrActivity(primaryBot = "alpha")
            assertNull(navigation.workspace)
            assertNull(navigation.overlay)
        }

    @Test
    fun openBotsManagementRespectsTabLeaveGuardAndSetsBotsPage() =
        withOwner {
            val detach =
                scheduleNavigation.attach(
                    inPane = false,
                    ScheduleNavigation.Destination(canLeave = { false }, back = { false }),
                )
            owner.openBotsManagement()
            assertNull(navigation.workspace)
            assertEquals("", navigation.managementPage.value)
            detach()

            owner.openBotsManagement()
            assertTrue(navigation.workspace is HermesWorkspace.Settings)
            assertEquals("bots", navigation.managementPage.value)
        }

    @Test
    fun navigationHelpersHandleSearchDirectoryAndSelection() =
        withOwner(initialPage = HomePage.Chat) {
            owner.openSearch()
            assertTrue(parity.commandPaletteController.visible)

            parity.commandPaletteController.close()
            owner.openDirectory()
            assertTrue(parity.directoryOpen)

            // In Minimal mode, search and directory request confirmation instead of opening directly.
            parity.closeAll()
            botPreferences.setUsageMode(UsageMode.Minimal)
            owner.openSearch()
            assertFalse(parity.commandPaletteController.visible)
            assertTrue(navigation.pendingStandard != null)

            navigation.clearPendingStandard()
            owner.openDirectory()
            assertFalse(parity.directoryOpen)
            assertTrue(navigation.pendingStandard != null)
            navigation.clearPendingStandard()
            botPreferences.setUsageMode(UsageMode.Standard)

            navigation.fromSettings("alpha", selecting = true)
            owner.leaveSelection()
            assertNull(navigation.settingsOrigin)
            assertEquals(
                HermesWorkspace.Settings("alpha", ConsolidatedSettingsSection.SESSION_MAINTENANCE),
                navigation.workspace,
            )
        }

    @Test
    fun toggleSidebarInvokesCallbackWhenDrawerClosed() =
        withOwner(initialPage = HomePage.Chat, initialDrawerValue = DrawerValue.Closed) {
            var openCalls = 0
            assertFalse(drawer.isOpen)
            owner.toggleSidebar { openCalls++ }
            assertEquals(1, openCalls)
            assertFalse(drawer.isOpen)
        }

    @Test
    fun toggleSidebarClosesOpenDrawerWithoutOpening() =
        withOwner(initialPage = HomePage.Chat, initialDrawerValue = DrawerValue.Open) {
            var openCalls = 0
            assertTrue(drawer.isOpen)
            owner.toggleSidebar { openCalls++ }
            assertEquals(0, openCalls)
            assertFalse(drawer.isOpen)
        }

    private fun setImeComposition(
        session: SessionState,
        text: String,
        start: Int,
        end: Int,
    ) {
        val editor = session.composerEditor
        val editMethod =
            editor.javaClass.methods.first {
                it.name.startsWith("editWithNoSideEffects") && it.parameterCount == 1
            }
        editMethod.invoke(
            editor,
            object : Function1<androidx.compose.foundation.text.input.TextFieldBuffer, Unit> {
                override fun invoke(buffer: androidx.compose.foundation.text.input.TextFieldBuffer) {
                    buffer.replace(0, buffer.length, text)
                    val setComp =
                        buffer.javaClass.methods.first {
                            it.name.startsWith("setComposition") && it.parameterCount == 3
                        }
                    setComp.invoke(buffer, start, end, null)
                }
            },
        )
        assertEquals(TextRange(start, end), editor.composition)
    }

    @Suppress("UNCHECKED_CAST")
    private fun setPendingModelConfirmFor(
        sprint: SprintWorkspaceController,
        session: SessionState,
        physicalSessionId: String,
        profile: String = "alpha",
    ) {
        val confirm =
            SessionMutationOutcome.ConfirmationRequired(
                targetModel = "test-model",
                targetProvider = "test-provider",
                summary = "Confirm switch",
                warnings = emptyList(),
                confirmationHandle = "local",
            )
        val scopeClass =
            sprint.javaClass.declaredClasses.first {
                it.simpleName == "PendingModelConfirmScope"
            }
        val scopeConstructor =
            scopeClass.getDeclaredConstructor(
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
            )
        scopeConstructor.isAccessible = true
        val confirmScope =
            scopeConstructor.newInstance(
                sprint.accountKey,
                profile,
                session.key,
                physicalSessionId,
                1L,
                1L,
                0L,
            )
        val confirmField = sprint.javaClass.getDeclaredField("pendingModelConfirm\$delegate")
        confirmField.isAccessible = true
        (confirmField.get(sprint) as MutableState<SessionMutationOutcome.ConfirmationRequired?>).value = confirm
        val scopeField = sprint.javaClass.getDeclaredField("pendingModelConfirmScope\$delegate")
        scopeField.isAccessible = true
        (scopeField.get(sprint) as MutableState<Any?>).value = confirmScope
    }

    @Test
    fun isRootPendingReviewActiveReportsTrueForEveryBlockerAndFalseWhenClear() {
        fun active(
            taskPreviewOpen: Boolean = false,
            groupPendingOverlay: Boolean = false,
            hasPendingParityAction: Boolean = false,
            hasAssistDraft: Boolean = false,
            accountLibraryPendingDraft: Boolean = false,
            sharedReceiverVisible: Boolean = false,
            hasPendingModelConfirm: Boolean = false,
            hasPendingStandardMode: Boolean = false,
            accountSwitching: Boolean = false,
            updatePanelOpen: Boolean = false,
            hasResultOverlayOrTap: Boolean = false,
            transcriptToolsOpen: Boolean = false,
        ): Boolean =
            isRootPendingReviewActive(
                taskPreviewOpen = taskPreviewOpen,
                groupPendingOverlay = groupPendingOverlay,
                hasPendingParityAction = hasPendingParityAction,
                hasAssistDraft = hasAssistDraft,
                accountLibraryPendingDraft = accountLibraryPendingDraft,
                sharedReceiverVisible = sharedReceiverVisible,
                hasPendingModelConfirm = hasPendingModelConfirm,
                hasPendingStandardMode = hasPendingStandardMode,
                accountSwitching = accountSwitching,
                updatePanelOpen = updatePanelOpen,
                hasResultOverlayOrTap = hasResultOverlayOrTap,
                transcriptToolsOpen = transcriptToolsOpen,
            )

        assertFalse(active())
        assertTrue(active(taskPreviewOpen = true))
        assertTrue(active(groupPendingOverlay = true))
        assertTrue(active(hasPendingParityAction = true))
        assertTrue(active(hasAssistDraft = true))
        assertTrue(active(accountLibraryPendingDraft = true))
        assertTrue(active(sharedReceiverVisible = true))
        assertTrue(active(hasPendingModelConfirm = true))
        assertTrue(active(hasPendingStandardMode = true))
        assertTrue(active(accountSwitching = true))
        assertTrue(active(updatePanelOpen = true))
        assertTrue(active(hasResultOverlayOrTap = true))
        assertTrue(active(transcriptToolsOpen = true))
    }

    @Test
    fun allowsShellShortcutsEnforcesAuthPageParityAndLiveImeCompositionAcrossAB() =
        withOwner(initialPage = HomePage.Chat) {
            val sessionA = state.trackSession("sid-ime-a", "alpha", fromNativeCreate = true)
            val sessionB = state.trackSession("sid-ime-b", "alpha", fromNativeCreate = true)
            val allow: () -> Boolean = { owner.allowsShellShortcuts(hasPendingReview = false) }

            // Direction A (idle) -> B (composing).
            state.currentKey = sessionA.key
            setImeComposition(sessionB, "nihao", 0, 3)
            assertTrue(allow())
            state.currentKey = sessionB.key
            assertFalse(allow())

            // On Messages page, composing inside the hidden Chat editor does not block shell shortcuts.
            navigation.page = HomePage.Messages
            assertTrue(allow())
            navigation.page = HomePage.Chat
            assertFalse(allow())

            // Direction A (composing) -> B (idle).
            setImeComposition(sessionA, "abc", 0, 2)
            sessionB.composerEditor.edit { replace(0, length, "done") }
            state.currentKey = sessionA.key
            assertFalse(allow())
            state.currentKey = sessionB.key
            assertTrue(allow())

            // Fail-closed auth gates and parity blockers.
            assertFalse(owner.allowsShellShortcuts(hasPendingReview = true))
            parity.commandPaletteController.open()
            assertFalse(allow())
            parity.commandPaletteController.close()
            assertTrue(allow())

            state.logged = false
            assertFalse(allow())
            state.logged = true
            assertTrue(allow())

            state.authGeneration = navigation.generation + 1
            assertFalse(allow())
            state.authGeneration = navigation.generation
            assertTrue(allow())
        }

    @Test
    fun hasPendingModelConfirmForCurrentSessionTracksLiveSessionAcrossAB() =
        withOwner(initialPage = HomePage.Chat) {
            val sessionA = state.trackSession("sid-model-a", "alpha", fromNativeCreate = true)
            val sessionB = state.trackSession("sid-model-b", "alpha", fromNativeCreate = true)
            state.currentKey = sessionA.key
            assertFalse(owner.hasPendingModelConfirmForCurrentSession())

            setPendingModelConfirmFor(sprint, sessionB, physicalSessionId = "sid-model-b")
            assertFalse(owner.hasPendingModelConfirmForCurrentSession())

            state.currentKey = sessionB.key
            assertTrue(owner.hasPendingModelConfirmForCurrentSession())

            state.currentKey = sessionA.key
            assertFalse(owner.hasPendingModelConfirmForCurrentSession())

            sprint.clearPendingModelConfirm()
            state.currentKey = sessionB.key
            assertFalse(owner.hasPendingModelConfirmForCurrentSession())
        }

    @Test
    fun shellCoveredAndArchiveUndoBarPolicyTrackModeWorkspaceOverlayAndDrawer() =
        withOwner(initialPage = HomePage.Chat, initialDrawerValue = DrawerValue.Closed) {
            assertFalse(owner.isShellCovered(overlayOpen = false))
            assertTrue(owner.isShellCovered(overlayOpen = true))
            assertFalse(owner.isShellCovered(taskPreviewOpen = false, transcriptToolsOpen = false))
            assertTrue(owner.isShellCovered(taskPreviewOpen = true, transcriptToolsOpen = false))
            assertTrue(owner.isShellCovered(taskPreviewOpen = false, transcriptToolsOpen = true))
            assertTrue(owner.isShellCovered(taskPreviewOpen = true, transcriptToolsOpen = true))

            assertTrue(owner.showsArchiveUndoBar)
            assertFalse(owner.archiveUndoBarInListLayout)

            navigation.page = HomePage.Messages
            assertTrue(owner.archiveUndoBarInListLayout)

            navigation.page = HomePage.Chat
            drawer.snapTo(DrawerValue.Open)
            assertTrue(owner.archiveUndoBarInListLayout)
            drawer.snapTo(DrawerValue.Closed)
            assertFalse(owner.archiveUndoBarInListLayout)

            botPreferences.setUsageMode(UsageMode.Minimal)
            assertFalse(owner.showsArchiveUndoBar)
            botPreferences.setUsageMode(UsageMode.Standard)
            assertTrue(owner.showsArchiveUndoBar)

            navigation.workspace = HermesWorkspace.Directory(HomeTab.Activity)
            assertFalse(owner.showsArchiveUndoBar)
            navigation.workspace = null
            assertTrue(owner.showsArchiveUndoBar)

            assertTrue(inboxState.openResultsHistory())
            assertFalse(owner.showsArchiveUndoBar)
            inboxState.closeResultsHistory()
            assertTrue(owner.showsArchiveUndoBar)
        }

    @Test
    fun bindLeaveForkAndUnbindLeaveForkUseCasSemantics() =
        withOwner {
            var callsFirst = 0
            var callsSecond = 0
            val first: () -> Unit = { callsFirst++ }
            val second: () -> Unit = { callsSecond++ }

            owner.leaveFork()
            assertEquals(1, fallbackLeaveForkCalls())

            owner.bindLeaveFork(first)
            owner.leaveFork()
            assertEquals(1, callsFirst)
            assertEquals(1, fallbackLeaveForkCalls())

            owner.bindLeaveFork(second)
            owner.leaveFork()
            assertEquals(1, callsFirst)
            assertEquals(1, callsSecond)

            // Disposing a stale binding must not clobber the newer handler.
            owner.unbindLeaveFork(first)
            owner.leaveFork()
            assertEquals(2, callsSecond)
            assertEquals(1, fallbackLeaveForkCalls())

            owner.unbindLeaveFork(second)
            owner.leaveFork()
            assertEquals(2, fallbackLeaveForkCalls())
        }
}
