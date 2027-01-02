package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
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
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class Wave6WorkspaceAndParityTest {
    @get:Rule val temp = TemporaryFolder()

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

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun testParityRootState(
        device: Context,
        api: Api,
        accountKey: String,
        navigation: MobileNavigation,
    ): ParityRootState {
        val grantStore = MobileGrantStore(InMemoryMobileGrantStorage())
        val consentStore = RichEmbedConsentStore()
        return ParityRootState(
            navigation = navigation,
            serverRequestRouter = ServerRequestRouter(),
            webPreviewHost = WebPreviewHostController(),
            commandPaletteController =
                CommandPaletteController(
                    usageTracker = CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                    onDispatchTarget = { _, _ -> },
                ),
            errorRecoveryController =
                ErrorRecoveryController(
                    RetryAfterScheduler(
                        store = InMemoryRetryAfterTaskStore(),
                        backend = NoOpRetryAfterBackgroundBackend,
                    ),
                ),
            onboardingStore = OnboardingStore(device.accountPreferences("onboarding", accountKey), accountKey),
            mobileGrantStore = grantStore,
            mobileCoordinator = MobileExecutionCoordinator(grantStore),
            richEmbedConsentStore = consentStore,
            richEmbedMetadataClient = RichEmbedMetadataClient(consentStore, services = api.services),
            transcriptPlaybackMemory = TranscriptPlaybackMemory(),
            artifactTracker = ArtifactDiscoveryTracker(device, accountKey),
            capabilityClient = CapabilityManagementClient(api.origin, api.authenticatedHttpClient, { api.identity }),
            memoryClient = MemoryEditorClient(api.origin, api.authenticatedHttpClient, { api.identity }),
            keepAwakeController =
                KeepAwakeController(
                    object : PhoneKeepAwakeBackend {
                        override fun acquirePartialCpuLock(timeoutMs: Long): Boolean = true

                        override fun releasePartialCpuLock() = Unit

                        override fun readBatteryStatus(): BatteryStatusSnapshot = BatteryStatusSnapshot()
                    },
                ),
            agentProgressProjector = AgentProgressProjector(),
            agentProgressPublisher = AgentProgressNotificationPublisher(device),
            chatStatusBarConfigStore = ChatStatusBarConfigStore(device.accountPreferences("status", accountKey)),
        )
    }

    private class Harness(
        val device: TestDevice,
        val account: String,
        val prefs: SharedPreferences,
        val state: ChatState,
        val scope: CoroutineScope,
        val profiles: BotProfileStore,
        val sprint: SprintWorkspaceController,
        val wave2: Wave2WorkspaceController,
        val groups: HostedGroups,
        val taskAccess: TaskAccess,
        val personalAccess: PersonalSessionAccess,
        val access: RootSessionAccessPolicy,
        val navigation: MobileNavigation,
        val parity: ParityRootState,
        val workspaces: WorkspaceReadStores,
        val persistence: WorkspacePersistenceCoordinator,
        val localSearch: LocalSessionSearch,
    ) {
        fun close() {
            scope.cancel()
            state.appScope.cancel()
            sprint.clearAll()
            groups.close()
            profiles.close()
        }
    }

    private fun buildHarness(
        api: Api,
        roster: List<String> = listOf("alpha", "beta"),
    ): Harness {
        val device =
            TestDevice(
                temp.newFolder("files-${UUID.randomUUID()}"),
                temp.newFolder("cache-${UUID.randomUUID()}"),
            )
        val account = "w6-5-${UUID.randomUUID()}"
        val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        val scope = CoroutineScope(UnconfinedTestDispatcher())
        val state =
            ChatState(ComposerDraftStore(prefs)).apply {
                logged = true
                authGeneration = 5
            }
        val profiles =
            BotProfileStore(
                client = BotProfileClient(api.nativeGateway),
                loadDirectory = { NativeProfileDirectory(roster.first(), roster) },
                dispatcher = UnconfinedTestDispatcher(),
            )
        runBlocking { profiles.refreshDirectory() }
        val sprint =
            SprintWorkspaceController(
                context = device,
                api = api,
                accountKey = account,
                scope = scope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
            )
        val wave2 =
            Wave2WorkspaceController(
                context = device,
                api = api,
                sprint = sprint,
                accountKey = account,
                scope = scope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = { true },
                directoryGrant = profiles::avatarGrant,
            )
        val groups = HostedGroups(device, account) { api.nativeGateway.forSession(it) }
        val taskAccess = TaskAccess(api, state, profiles, sprint)
        val personalAccess = PersonalSessionAccess(prefs) { emptySet() }
        val botPreferences = BotProfilePreferences(prefs, account)
        val readingPositions = ChatReadingPositionStore(prefs, account)
        val inputHistories = ComposerHistoryBook(device, account, api)
        val access =
            RootSessionAccessPolicy(
                state = state,
                profiles = profiles,
                botPreferences = botPreferences,
                groups = groups,
                readingPositions = readingPositions,
                inputHistories = inputHistories,
            )
        val navigation = MobileNavigation(HomePage.Chat, account, state.authGeneration)
        val parity = testParityRootState(device, api, account, navigation)
        val workspaces = WorkspaceReadStores(device, account)
        val persistence =
            WorkspacePersistenceCoordinator(
                prefs = prefs,
                accountKey = account,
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
        return Harness(
            device = device,
            account = account,
            prefs = prefs,
            state = state,
            scope = scope,
            profiles = profiles,
            sprint = sprint,
            wave2 = wave2,
            groups = groups,
            taskAccess = taskAccess,
            personalAccess = personalAccess,
            access = access,
            navigation = navigation,
            parity = parity,
            workspaces = workspaces,
            persistence = persistence,
            localSearch = LocalSessionSearch.forTesting(),
        )
    }

    @Test
    fun openPaletteScheduledTasksAndLibraryRouteThroughWorkspaceWithPrimaryBotFallback() =
        runTest(UnconfinedTestDispatcher()) {
            withDashboardTestApi { _, api ->
                val harness = buildHarness(api, roster = listOf("alpha", "beta"))
                try {
                    val alphaOwner = requireNotNull(harness.taskAccess.owner("alpha"))
                    val betaOwner = requireNotNull(harness.taskAccess.owner("beta"))
                    var hint: String? = null

                    // Explicit unknown profile fails closed instead of falling back to primaryBot.
                    openPaletteScheduledTasks("missing", "alpha", harness.taskAccess, harness.navigation) { hint = it }
                    assertEquals(CHANGED_ROUTE_OWNER, hint)
                    assertNull(harness.navigation.workspace)

                    hint = null
                    openPaletteLibrary("missing", "alpha", harness.taskAccess, harness.navigation) { hint = it }
                    assertEquals(CHANGED_ROUTE_OWNER, hint)
                    assertNull(harness.navigation.workspace)

                    // Null profile uses primaryBot fallback (not parityBot).
                    hint = null
                    openPaletteScheduledTasks(null, "alpha", harness.taskAccess, harness.navigation) { hint = it }
                    assertNull(hint)
                    val scheduleFromPrimary = harness.navigation.workspace as HermesWorkspace.Schedule
                    assertEquals("alpha", scheduleFromPrimary.sourceProfile)
                    assertEquals(alphaOwner, scheduleFromPrimary.requestedOwner)

                    hint = null
                    openPaletteLibrary(null, "alpha", harness.taskAccess, harness.navigation) { hint = it }
                    assertNull(hint)
                    val libraryFromPrimary = harness.navigation.workspace as HermesWorkspace.Library
                    assertEquals("alpha", libraryFromPrimary.profile)
                    assertEquals(alphaOwner, libraryFromPrimary.requestedOwner)

                    // Explicit authorized profile takes precedence over primaryBot.
                    hint = null
                    openPaletteScheduledTasks("beta", "alpha", harness.taskAccess, harness.navigation) { hint = it }
                    assertNull(hint)
                    val scheduleBeta = harness.navigation.workspace as HermesWorkspace.Schedule
                    assertEquals("beta", scheduleBeta.sourceProfile)
                    assertEquals(betaOwner, scheduleBeta.requestedOwner)

                    // Both null or unauthorized primaryBot yield CHANGED_ROUTE_OWNER.
                    harness.navigation.workspace = null
                    hint = null
                    openPaletteScheduledTasks(null, null, harness.taskAccess, harness.navigation) { hint = it }
                    assertEquals(CHANGED_ROUTE_OWNER, hint)
                    assertNull(harness.navigation.workspace)

                    hint = null
                    openPaletteLibrary(null, "missing", harness.taskAccess, harness.navigation) { hint = it }
                    assertEquals(CHANGED_ROUTE_OWNER, hint)
                    assertNull(harness.navigation.workspace)

                    // Shared helper passes resolved owner directly to caller factory.
                    var capturedOwner: TaskOwner? = null
                    openPaletteWorkspace(
                        profile = null,
                        primaryBot = "beta",
                        taskAccess = harness.taskAccess,
                        navigation = harness.navigation,
                        onHint = { hint = it },
                    ) { owner ->
                        capturedOwner = owner
                        HermesWorkspace.Library(profile = owner.profile, requestedOwner = owner)
                    }
                    assertEquals(betaOwner, capturedOwner)
                    assertEquals(betaOwner, (harness.navigation.workspace as HermesWorkspace.Library).requestedOwner)
                } finally {
                    harness.close()
                }
            }
        }

    @Test
    fun useOnboardingExampleDraftEnforcesAccessForkAndPendingEditGuards() =
        runTest(UnconfinedTestDispatcher()) {
            withDashboardTestApi { _, api ->
                val harness = buildHarness(api, roster = listOf("alpha"))
                try {
                    val session =
                        harness.state.trackSession("sid-1", "alpha", fromNativeCreate = true).apply {
                            sourceChannel = "cli"
                        }
                    harness.state.currentKey = session.key
                    val grant = requireNotNull(harness.profiles.avatarGrant("alpha"))
                    val destination = ExampleDestination(session, harness.state.authGeneration, "alpha", grant)
                    val scheduleNavigation = ScheduleNavigation()
                    var reveals = 0

                    harness.parity.activeRoute = ParityRoute.OnboardingReplay

                    // Unbound RootSessionAccessPolicy fails closed without mutating the draft.
                    assertEquals(
                        R.string.parity_guide_dest_read_only,
                        useOnboardingExampleDraft(
                            destination = destination,
                            text = "starter prompt",
                            state = harness.state,
                            parity = harness.parity,
                            profiles = harness.profiles,
                            scheduleNavigation = scheduleNavigation,
                            access = harness.access,
                            revealDestinationChat = { reveals++ },
                        ),
                    )
                    assertEquals("", session.input)
                    assertEquals(0, reveals)

                    harness.access.bindDirectoryOwners(harness.sprint, harness.personalAccess, harness.taskAccess)

                    // Wrong route or logged-out state rejects before checking draft.
                    harness.parity.activeRoute = ParityRoute.CommandCenter
                    assertEquals(
                        R.string.parity_guide_sign_in_changed,
                        useOnboardingExampleDraft(
                            destination = destination,
                            text = "starter prompt",
                            state = harness.state,
                            parity = harness.parity,
                            profiles = harness.profiles,
                            scheduleNavigation = scheduleNavigation,
                            access = harness.access,
                            revealDestinationChat = { reveals++ },
                        ),
                    )
                    harness.parity.activeRoute = ParityRoute.OnboardingReplay

                    // Pending pane edit blocks draft mutation and reveal.
                    val detach =
                        scheduleNavigation.attach(
                            inPane = true,
                            ScheduleNavigation.Destination({ false }, { true }),
                        )
                    assertEquals(
                        R.string.parity_guide_pending_edit,
                        useOnboardingExampleDraft(
                            destination = destination,
                            text = "starter prompt",
                            state = harness.state,
                            parity = harness.parity,
                            profiles = harness.profiles,
                            scheduleNavigation = scheduleNavigation,
                            access = harness.access,
                            revealDestinationChat = { reveals++ },
                        ),
                    )
                    detach()
                    assertEquals("", session.input)
                    assertEquals(0, reveals)

                    // Fork-boundary crossing rejects even when destination otherwise matches.
                    session.storedSessionId = "sid-child"
                    harness.state.knownForkLinks =
                        listOf(SessionForkLink("sid-1", "sid-child", "Parent", "Child").forProfile("alpha"))
                    val forkDestination = ExampleDestination(session, harness.state.authGeneration, "alpha", grant)
                    assertEquals(
                        R.string.parity_guide_dest_read_only,
                        useOnboardingExampleDraft(
                            destination = forkDestination,
                            text = "blocked",
                            state = harness.state,
                            parity = harness.parity,
                            profiles = harness.profiles,
                            scheduleNavigation = scheduleNavigation,
                            access = harness.access,
                            revealDestinationChat = { reveals++ },
                        ),
                    )
                    assertEquals("", session.input)
                    assertEquals(0, reveals)

                    // Clean writable session appends draft and reveals chat.
                    harness.state.knownForkLinks = emptyList()
                    session.storedSessionId = null
                    val cleanDestination = ExampleDestination(session, harness.state.authGeneration, "alpha", grant)
                    assertNull(
                        useOnboardingExampleDraft(
                            destination = cleanDestination,
                            text = "hello example",
                            state = harness.state,
                            parity = harness.parity,
                            profiles = harness.profiles,
                            scheduleNavigation = scheduleNavigation,
                            access = harness.access,
                            revealDestinationChat = { reveals++ },
                        ),
                    )
                    assertEquals("hello example", session.input)
                    assertEquals(1, reveals)
                } finally {
                    harness.close()
                }
            }
        }

    @Test
    fun authorizedBotPairsFallsBackToProfileIdWhenLabelMissingOrBlank() {
        val summaries =
            mapOf(
                "alpha" to BotProfileSummary("alpha", "Alpha Display", "Alpha Label", false, 1L, null),
                "beta" to BotProfileSummary("beta", "   ", "", false, 1L, null),
            )
        assertEquals(
            listOf("alpha" to "Alpha Label", "beta" to "beta", "gamma" to "gamma"),
            authorizedBotPairs(listOf("alpha", "beta", "gamma"), summaries),
        )
        assertEquals(emptyList<Pair<String, String>>(), authorizedBotPairs(emptyList(), summaries))
    }

    @Test
    fun refreshParityPaletteForwardsManualDetailsWithoutMemoryAndConditionallyRefreshesProjects() =
        runTest(UnconfinedTestDispatcher()) {
            withDashboardTestApi { _, api ->
                val harness = buildHarness(api, roster = listOf("alpha"))
                val pausedScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
                val resultInbox = ResultInboxStore.get(harness.device, harness.account)
                try {
                    val profile = "alpha"
                    val capabilityReads = CapabilityReads(pausedScope)
                    val archives = ArchiveChanges()
                    val evictionStores =
                        RootSessionEvictionStores(
                            archives = archives,
                            personalAccess = harness.personalAccess,
                            organization = SessionOrganization(harness.prefs),
                            templates = TaskTemplateStore(harness.device, harness.account),
                            workgroupStore = WorkgroupDraftStore(harness.device, harness.account),
                            workspaces = harness.workspaces,
                            resultInbox = resultInbox,
                            readingPositions = ChatReadingPositionStore(harness.prefs, harness.account),
                            artifactTracker = harness.parity.artifactTracker,
                        )
                    val eviction =
                        SessionEvictionCoordinator(
                            state = harness.state,
                            api = api,
                            accountKey = harness.account,
                            profilesState = mutableStateOf(harness.profiles),
                            sprintState = mutableStateOf(harness.sprint),
                            wave2State = mutableStateOf(harness.wave2),
                            persistenceState = mutableStateOf(harness.persistence),
                            storesState = mutableStateOf(evictionStores),
                            onClearSearchMatchesState = mutableStateOf<(Set<String>, Set<String>) -> Unit>({ _, _ -> }),
                        )
                    val directoryRouter =
                        DirectorySessionRouter(
                            state = harness.state,
                            archivedEntries = { emptyList() },
                            forkLinks = { harness.state.knownForkLinks },
                            routinesSnapshots = { harness.sprint.routinesSnapshots },
                            isProfileActive = harness.access::canDisplayProfile,
                            canListSessions = harness.access::canListSessions,
                            isSessionDenied = harness.access::isSessionDenied,
                            isPhysicalDenied = harness.taskAccess::sessionHidden,
                        )
                    val handles =
                        DirectoryObservationHandles(
                            activeProfiles = mutableStateMapOf(),
                            directoryRouter = directoryRouter,
                            artifactReconciler =
                                SessionArtifactReconciler(
                                    harness.wave2.libraryIndex,
                                    harness.wave2.confirmedDeliveries,
                                ),
                            observationCoordinator =
                                SessionObservationCoordinator(
                                    readStoredReceipt = { _, _, _, _ -> error("No receipt calls") },
                                    onClearedStaleObserved = { _, _ -> },
                                    onTerminalObserved = { _, _, _ -> },
                                    onUnauthorized = {},
                                ),
                            historyLoader =
                                SessionHistoryLoader(
                                    api = api,
                                    state = harness.state,
                                    scope = pausedScope,
                                    authGeneration = harness.state.authGeneration,
                                    localSearch = harness.localSearch.asHistorySearch(),
                                    canDisplayProfile = harness.access::canDisplayProfile,
                                    onUnauthorized = {},
                                ),
                            referenceAccess = ReferenceAccess(api, harness.taskAccess) { emptyList() },
                            foregroundReplies = ForegroundVoiceReplies(harness.account, pausedScope) { _, _, _ -> },
                        )
                    val deps =
                        DirectoryObservationDeps(
                            profiles = harness.profiles,
                            sprint = harness.sprint,
                            taskAccess = harness.taskAccess,
                            wave2 = harness.wave2,
                            persistence = harness.persistence,
                            localSearch = harness.localSearch,
                            capabilityReads = capabilityReads,
                            chatContracts = mutableMapOf(),
                        )
                    val env =
                        RootDirectoryEnvironment(
                            servers = emptyList(),
                            networkRevision = 1,
                            includeExternalChannels = false,
                            verifiedRoutes = listOf(profile),
                            forkLinks = emptyList(),
                        )
                    val directoryOwner =
                        SessionDirectoryObservationOwner(
                            state = harness.state,
                            api = api,
                            scope = pausedScope,
                            eviction = eviction,
                            depsState = mutableStateOf(deps),
                            environmentState = mutableStateOf(env),
                            onUnauthorizedState = mutableStateOf<(Int) -> Unit>({}),
                            handlesState = mutableStateOf(handles),
                            directoryPollingState =
                                mutableStateOf(
                                    DirectoryPolling({ 0L }, { false }) {},
                                ),
                            visibleWindow = VisibleSessionWindow(),
                        )
                    val catalog =
                        InboxProjects(
                            mapOf(profile to harness.profiles.avatarGrant(profile)),
                            listOf(profile),
                        )
                    val searchState =
                        RootSearchNavigationState(harness.state, harness.localSearch).apply {
                            bindProjectCatalog(catalog)
                        }

                    refreshParityPalette(
                        profile = profile,
                        includeProjects = false,
                        searchState = searchState,
                        directoryOwner = directoryOwner,
                    )
                    assertEquals(0, catalog.revision)
                    assertFalse(catalog.loading)
                    assertEquals(1L, archives.route(profile))
                    val snapshot = requireNotNull(capabilityReads.values[profile])
                    assertTrue(snapshot.runtimeLoading)
                    assertTrue(snapshot.skillsLoading)
                    assertTrue(snapshot.mcpLoading)
                    assertFalse(snapshot.memoryLoading)

                    refreshParityPalette(
                        profile = profile,
                        includeProjects = true,
                        searchState = searchState,
                        directoryOwner = directoryOwner,
                    )
                    assertEquals(1, catalog.revision)
                    assertTrue(catalog.loading)
                    assertEquals(2L, archives.route(profile))
                    assertFalse(requireNotNull(capabilityReads.values[profile]).memoryLoading)

                    searchState.clearProjectCatalog(catalog)
                    refreshParityPalette(
                        profile = profile,
                        includeProjects = true,
                        searchState = searchState,
                        directoryOwner = directoryOwner,
                    )
                    assertEquals(3L, archives.route(profile))
                } finally {
                    pausedScope.cancel()
                    resultInbox.deactivate()
                    harness.close()
                }
            }
        }

    @Test
    fun isSettingsStorageAccessValidEvaluatesLiveAuthGatewayAndAccountState() =
        runTest(UnconfinedTestDispatcher()) {
            withDashboardTestApi { _, api ->
                val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
                val state =
                    ChatState(ComposerDraftStore(prefs)).apply {
                        logged = true
                        authGeneration = 9
                    }
                try {
                    val scope = AccountStorageScope.forAccount(api.origin, requireNotNull(api.identity))
                    val accountA = DashboardAccount(api, scope, "owner-a")
                    val accountB = DashboardAccount(api, scope, "owner-b")

                    assertTrue(
                        isSettingsStorageAccessValid(
                            state = state,
                            pageAuth = 9,
                            gatewayAuth = 4L,
                            currentGatewayAuth = 4L,
                            dashboardAccount = accountA,
                            currentDashboardAccount = accountA,
                        ),
                    )

                    state.logged = false
                    assertFalse(
                        isSettingsStorageAccessValid(
                            state = state,
                            pageAuth = 9,
                            gatewayAuth = 4L,
                            currentGatewayAuth = 4L,
                            dashboardAccount = accountA,
                            currentDashboardAccount = accountA,
                        ),
                    )

                    state.logged = true
                    state.authGeneration = 10
                    assertFalse(
                        isSettingsStorageAccessValid(
                            state = state,
                            pageAuth = 9,
                            gatewayAuth = 4L,
                            currentGatewayAuth = 4L,
                            dashboardAccount = accountA,
                            currentDashboardAccount = accountA,
                        ),
                    )

                    state.authGeneration = 9
                    assertFalse(
                        isSettingsStorageAccessValid(
                            state = state,
                            pageAuth = 9,
                            gatewayAuth = 4L,
                            currentGatewayAuth = 5L,
                            dashboardAccount = accountA,
                            currentDashboardAccount = accountA,
                        ),
                    )
                    assertFalse(
                        isSettingsStorageAccessValid(
                            state = state,
                            pageAuth = 9,
                            gatewayAuth = 4L,
                            currentGatewayAuth = 4L,
                            dashboardAccount = accountA,
                            currentDashboardAccount = accountB,
                        ),
                    )
                    assertTrue(
                        isSettingsStorageAccessValid(
                            state = state,
                            pageAuth = 9,
                            gatewayAuth = 4L,
                            currentGatewayAuth = 4L,
                            dashboardAccount = null,
                            currentDashboardAccount = accountB,
                        ),
                    )
                } finally {
                    state.appScope.cancel()
                }
            }
        }

    @Test
    fun wave7DeletedWrappersAndHostSignaturesMatchContract() {
        listOf(
            "app.hermes.android.RootAccountRuntime",
            "app.hermes.android.SessionDirectoryObservationBinding",
            "app.hermes.android.ParityPaletteScope",
            "app.hermes.android.ParityPaletteSources",
            "app.hermes.android.ParityPaletteActions",
            "app.hermes.android.ReviewNativeStarter",
        ).forEach { className ->
            assertTrue(
                "$className should be deleted",
                runCatching { Class.forName(className) }.isFailure,
            )
        }
        val paletteClass = Class.forName("app.hermes.android.ParityCommandPaletteSyncKt")
        val tailMethods = paletteClass.declaredMethods.filter { it.name == "RootParityAndDeepLinkTailHost" }
        assertTrue(tailMethods.isNotEmpty())
        val requiredTailParams =
            setOf(
                "app.hermes.android.AccountIdentityHandle",
                "app.hermes.android.WorkspaceSessionHandle",
                "app.hermes.android.DirectoryReadHandle",
                "app.hermes.android.CollaborationStoresHandle",
                "app.hermes.android.RootTurnCommands",
                "app.hermes.android.ColdStartRestoreCoordinator",
                "app.hermes.android.RootResultAndInboxHost",
                "app.hermes.android.RootActiveChatPrep",
            )
        val forbiddenTailParams =
            setOf(
                "app.hermes.android.RootAccountRuntime",
                "app.hermes.android.RootTurnRuntime",
                "app.hermes.android.SubagentControlClient",
                "app.hermes.android.AttachmentIntake",
                "app.hermes.android.WebDraftDelivery",
                "app.hermes.android.RootResultAndInboxAccess",
                "app.hermes.android.RootResultAndInboxCoordinator",
                "app.hermes.android.TimelineReading",
                "app.hermes.android.TranscriptToolController",
            )
        tailMethods.forEach { method ->
            val paramNames = method.parameterTypes.map { it.name }.toSet()
            requiredTailParams.forEach { expected ->
                assertTrue("Expected $expected on RootParityAndDeepLinkTailHost", expected in paramNames)
            }
            forbiddenTailParams.forEach { forbidden ->
                assertFalse("Unexpected $forbidden on RootParityAndDeepLinkTailHost", forbidden in paramNames)
            }
        }
        val transferClass = Class.forName("app.hermes.android.RootTransferAndPaletteHostKt")
        val transferMethods = transferClass.declaredMethods.filter { it.name == "RootTransferDestinationOverlay" }
        assertTrue(transferMethods.isNotEmpty())
        val requiredTransferParams =
            setOf(
                "app.hermes.android.AccountIdentityHandle",
                "app.hermes.android.WorkspaceSessionHandle",
                "app.hermes.android.CollaborationStoresHandle",
                "app.hermes.android.MainActivity",
                "app.hermes.android.RootHomeNavigationOwner",
                "app.hermes.android.FirstQuestionPlacementUi",
            )
        val forbiddenTransferParams =
            setOf(
                "app.hermes.android.SessionNavigationCoordinator",
                "app.hermes.android.ScheduleNavigation",
                "app.hermes.android.LibraryActions",
                "app.hermes.android.AttachmentIntake",
                "app.hermes.android.FirstQuestionPlacementState",
            )
        transferMethods.forEach { method ->
            assertFalse(method.parameterTypes.any { it == Boolean::class.javaPrimitiveType })
            val paramNames = method.parameterTypes.map { it.name }.toSet()
            requiredTransferParams.forEach { expected ->
                assertTrue("Expected $expected on RootTransferDestinationOverlay", expected in paramNames)
            }
            forbiddenTransferParams.forEach { forbidden ->
                assertFalse("Unexpected $forbidden on RootTransferDestinationOverlay", forbidden in paramNames)
            }
        }
        val detachedClass = Class.forName("app.hermes.android.DetachedSearchMatchOverlayKt")
        val detachedMethods = detachedClass.declaredMethods.filter { it.name == "DetachedSearchMatchOverlay" }
        assertTrue(detachedMethods.isNotEmpty())
        detachedMethods.forEach { method ->
            assertTrue(method.parameterTypes.any { it.name == "app.hermes.android.RootSearchNavigationState" })
            assertTrue(method.parameterTypes.any { it.name == "app.hermes.android.RootSessionAccessPolicy" })
        }
        val routerClass = Class.forName("app.hermes.android.RootPaletteRecordRouter")
        assertTrue(
            routerClass.declaredConstructors.none { ctor ->
                ctor.parameterTypes.any { it.name == "app.hermes.android.RootAccountRuntime" }
            },
        )
    }

    @Test
    fun detachedSearchMatchGuardsEnforceLiveRevocationEpochAndIdentity() {
        val qualified = profileSessionKey("alpha", "sid-1")
        var canList = true
        var epoch = 3L
        val match =
            DetachedSearchMatch(
                botProfile = "alpha",
                message = ChatMsg("assistant", listOf(Part.Text("hit"))),
                qualifiedSessionKey = qualified,
                invalidationEpoch = 3L,
                canStillList = { canList },
            )
        var current: DetachedSearchMatch? = match

        assertTrue(
            isDetachedSearchMatchVisible(
                match = match,
                canDisplayProfile = { it == "alpha" },
                currentEpoch = { epoch },
                canListSessions = { it == "alpha" },
            ),
        )
        assertTrue(
            isDetachedSearchMatchAllowed(
                currentMatch = { current },
                match = match,
                currentEpoch = { epoch },
                canListSessions = { it == "alpha" },
            ),
        )

        canList = false
        assertFalse(
            isDetachedSearchMatchVisible(
                match = match,
                canDisplayProfile = { it == "alpha" },
                currentEpoch = { epoch },
                canListSessions = { it == "alpha" },
            ),
        )
        assertFalse(
            isDetachedSearchMatchAllowed(
                currentMatch = { current },
                match = match,
                currentEpoch = { epoch },
                canListSessions = { it == "alpha" },
            ),
        )

        canList = true
        epoch = 4L
        assertFalse(
            isDetachedSearchMatchAllowed(
                currentMatch = { current },
                match = match,
                currentEpoch = { epoch },
                canListSessions = { it == "alpha" },
            ),
        )

        epoch = 3L
        val replacement = match.copy()
        assertFalse(dismissDetachedSearchMatchIfCurrent(replacement, match) { current = null })
        assertTrue(current === match)
        assertTrue(dismissDetachedSearchMatchIfCurrent(current, match) { current = null })
        assertNull(current)
    }
}
