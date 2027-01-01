package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class RootAccountRuntimeTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val dispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(dispatcher)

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
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        testScope.cancel()
        Dispatchers.resetMain()
    }

    private class RuntimeFixture(
        val device: TestDevice,
        val runtime: RootAccountRuntime,
        val networkState: MutableState<NetworkEnvironment>,
        val chatConnectionsState: MutableState<Map<String, Long>>,
        val forkLinksState: MutableState<List<SessionForkLink>>,
        private val pausedScope: CoroutineScope,
    ) {
        fun close() {
            runtime.resultInbox.deactivate()
            runtime.sprint.clearAll()
            runtime.groups.close()
            runtime.profiles.close()
            runtime.state.appScope.cancel()
            runtime.scope.cancel()
            pausedScope.cancel()
        }
    }

    private fun buildRuntimeFixture(
        api: Api,
        authGeneration: Int = 7,
    ): RuntimeFixture {
        val device =
            TestDevice(
                temp.newFolder("files-${UUID.randomUUID()}"),
                temp.newFolder("cache-${UUID.randomUUID()}"),
            )
        val account = "w7-1-${UUID.randomUUID()}"
        val prefs = device.getSharedPreferences("prefs", Context.MODE_PRIVATE)
        val scope = CoroutineScope(dispatcher)
        val pausedScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val dashboard = DashboardSessions(device, createApi = { _, _ -> api })
        val dashboardAccount =
            DashboardAccount(
                api,
                AccountStorageScope.beforeProviders(api.origin, account),
                account,
            )
        val state =
            ChatState(ComposerDraftStore(prefs)).apply {
                logged = true
                this.authGeneration = authGeneration
            }
        val botPreferences = BotProfilePreferences(prefs, account)
        val scheduledDrafts = ScheduledDraftStore(device.accountPreferences("scheduledDrafts", account))
        val markers = MessageReadState(prefs, account)
        val groupPresets = GroupPresets(prefs, account)
        val inputHistories = ComposerHistoryBook(device, account, api)
        val templates = TaskTemplateStore(device, account)
        val localSearch = LocalSessionSearch.forTesting()
        val profiles =
            BotProfileStore(
                client = BotProfileClient(api.nativeGateway),
                loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha", "beta")) },
                dispatcher = dispatcher,
            )
        runBlocking { profiles.refreshDirectory() }
        val botCreator = DashboardBotCreator(api)
        val chatContracts = mutableStateMapOf<String, NativeChatContract>()
        val workspaces = WorkspaceReadStores(device, account)
        val resultInbox = ResultInboxStore.get(device, account)
        val groups = HostedGroups(device, account) { api.nativeGateway.forSession(it) }
        val groupPeers = GroupPeerCoordinator(dashboard, api, groups, profiles, current = { state.logged })
        val workgroupStore = WorkgroupDraftStore(device, account)
        val readingPositions = ChatReadingPositionStore(prefs, account)
        val attachmentStore = ComposerAttachmentStore(device)
        val access =
            RootSessionAccessPolicy(
                state = state,
                profiles = profiles,
                botPreferences = botPreferences,
                groups = groups,
                readingPositions = readingPositions,
                inputHistories = inputHistories,
            )
        val sprint =
            SprintWorkspaceController(
                context = device,
                api = api,
                accountKey = account,
                scope = scope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
            )
        val organization = SessionOrganization(device.accountPreferences("shelves", account)) { emptySet() }
        val personalAccess = PersonalSessionAccess(prefs) { emptySet() }
        val archives = ArchiveChanges()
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
        val taskAccess = TaskAccess(api, state, profiles, sprint, personalAccess)
        val agentDistributionClient = runCatching { api.nativeGateway.agentDistributionClient() }.getOrNull()
        val botProfileClient = BotProfileClient(api.nativeGateway)
        val subagentControlClient = createGuardedSubagentControlClient(api, state, profiles, sprint, taskAccess)
        val accountLibrary =
            AccountLibrary(
                wave2,
                groups,
                { state.logged },
                access::canDisplayProfile,
                { _, _ -> false },
                access::sessionAliases,
            )
        val groupRoomRefresh = RootGroupRoomRefreshCoordinator(pausedScope, state.authGeneration) { _, _ -> }
        val connectionState =
            RootConnectionStatusState(
                accountInfoState = mutableStateOf(null),
                connectionStatusState = mutableStateOf(ServerHealthState.CHECKING),
                scheduleCacheRevisionState = mutableIntStateOf(0),
            )
        val capabilityReads = CapabilityReads(pausedScope)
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
        val lifecycle =
            RootWorkspaceLifecycleOwner(
                context = device,
                api = api,
                state = state,
                wave2 = wave2,
                sprint = sprint,
                profiles = profiles,
                groups = groups,
                inboxState = null,
                saveReadingPosition = {},
                onSignOut = {},
                clearAssistDraft = {},
            )
        val accountSwitch =
            RootAccountSwitchCoordinator(
                scope = scope,
                currentOrigin = api.origin,
                phoneOrigin = phoneOrigin,
                isLogged = { state.logged },
                authGeneration = { state.authGeneration },
                credentialRevision = { dashboard.credentialRevision },
                selectedServer = { dashboard.selected },
                switchingServer = { dashboard.switching },
                servers = { dashboard.servers },
                isAccountCurrent = { true },
                savedServerCredentialUserId = { null },
                openServerLogin = {},
                switchTo = { error("Unused") },
                showPhone = {},
                onFailureHint = {},
            )
        val evictionStores =
            RootSessionEvictionStores(
                archives = archives,
                personalAccess = personalAccess,
                organization = organization,
                templates = templates,
                workgroupStore = workgroupStore,
                workspaces = workspaces,
                resultInbox = resultInbox,
                readingPositions = readingPositions,
                artifactTracker = ArtifactDiscoveryTracker(device, account),
            )
        val evictionCoordinator =
            SessionEvictionCoordinator(
                state = state,
                api = api,
                accountKey = account,
                profilesState = mutableStateOf(profiles),
                sprintState = mutableStateOf(sprint),
                wave2State = mutableStateOf(wave2),
                persistenceState = mutableStateOf(persistence),
                storesState = mutableStateOf(evictionStores),
                onClearSearchMatchesState = mutableStateOf<(Set<String>, Set<String>) -> Unit>({ _, _ -> }),
            )
        val directoryRouter =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { emptyList() },
                forkLinks = { state.knownForkLinks },
                routinesSnapshots = { sprint.routinesSnapshots },
                isProfileActive = access::canDisplayProfile,
                canListSessions = access::canListSessions,
                isSessionDenied = access::isSessionDenied,
                isPhysicalDenied = taskAccess::sessionHidden,
            )
        val directoryHandles =
            DirectoryObservationHandles(
                activeProfiles = mutableStateMapOf(),
                directoryRouter = directoryRouter,
                artifactReconciler = SessionArtifactReconciler(wave2.libraryIndex, wave2.confirmedDeliveries),
                observationCoordinator =
                    SessionObservationCoordinator(
                        readStoredReceipt = { _, _, _, _ -> error("Unused") },
                        onClearedStaleObserved = { _, _ -> },
                        onTerminalObserved = { _, _, _ -> },
                        onUnauthorized = {},
                    ),
                historyLoader =
                    SessionHistoryLoader(
                        api = api,
                        state = state,
                        scope = pausedScope,
                        authGeneration = state.authGeneration,
                        localSearch = localSearch.asHistorySearch(),
                        canDisplayProfile = access::canDisplayProfile,
                        onUnauthorized = {},
                    ),
                referenceAccess = ReferenceAccess(api, taskAccess) { emptyList() },
                foregroundReplies = ForegroundVoiceReplies(account, pausedScope) { _, _, _ -> },
            )
        val directoryPolling = DirectoryPolling({ 0L }, { false }) {}
        val directoryOwner =
            SessionDirectoryObservationOwner(
                state = state,
                api = api,
                scope = pausedScope,
                eviction = evictionCoordinator,
                depsState =
                    mutableStateOf(
                        DirectoryObservationDeps(
                            profiles = profiles,
                            sprint = sprint,
                            taskAccess = taskAccess,
                            wave2 = wave2,
                            persistence = persistence,
                            localSearch = localSearch,
                            capabilityReads = capabilityReads,
                            chatContracts = chatContracts,
                        ),
                    ),
                environmentState =
                    mutableStateOf(
                        RootDirectoryEnvironment(
                            servers = emptyList(),
                            networkRevision = 0,
                            includeExternalChannels = false,
                            verifiedRoutes = listOf("alpha", "beta"),
                            forkLinks = emptyList(),
                        ),
                    ),
                onUnauthorizedState = mutableStateOf<(Int) -> Unit>({}),
                handlesRef = AtomicReference(directoryHandles),
                directoryPollingRef = AtomicReference(directoryPolling),
                visibleWindow = VisibleSessionWindow(),
            )
        val conversationReads =
            RootConversationReads(
                unreadAccess = UnreadAccess(profiles, groups, sprint, markers),
                reads = ConversationReads(resultInbox, markers) { state.logged },
            )
        val networkState = mutableStateOf(NetworkEnvironment())
        val chatConnectionsState = mutableStateOf<Map<String, Long>>(emptyMap())
        val forkLinksState = mutableStateOf<List<SessionForkLink>>(emptyList())
        val runtime =
            RootAccountRuntime(
                appContext = device,
                api = api,
                accountKey = account,
                dashboardAccount = dashboardAccount,
                state = state,
                prefs = prefs,
                scope = scope,
                botPreferences = botPreferences,
                scheduledDrafts = scheduledDrafts,
                markers = markers,
                groupPresets = groupPresets,
                inputHistories = inputHistories,
                templates = templates,
                localSearch = localSearch,
                profiles = profiles,
                botCreator = botCreator,
                chatContracts = chatContracts,
                workspaces = workspaces,
                resultInbox = resultInbox,
                groups = groups,
                groupPeers = groupPeers,
                workgroupStore = workgroupStore,
                readingPositions = readingPositions,
                attachmentStore = attachmentStore,
                access = access,
                sprint = sprint,
                organization = organization,
                personalAccess = personalAccess,
                archives = archives,
                wave2 = wave2,
                taskAccess = taskAccess,
                agentDistributionClient = agentDistributionClient,
                botProfileClient = botProfileClient,
                subagentControlClient = subagentControlClient,
                accountLibrary = accountLibrary,
                groupRoomRefresh = groupRoomRefresh,
                connectionState = connectionState,
                capabilityReads = capabilityReads,
                persistence = persistence,
                lifecycle = lifecycle,
                accountSwitch = accountSwitch,
                evictionCoordinator = evictionCoordinator,
                directoryOwner = directoryOwner,
                directoryHandles = directoryHandles,
                directoryPolling = directoryPolling,
                conversationReads = conversationReads,
                networkState = networkState,
                chatConnectionsState = chatConnectionsState,
                forkLinksState = forkLinksState,
            )
        return RuntimeFixture(
            device = device,
            runtime = runtime,
            networkState = networkState,
            chatConnectionsState = chatConnectionsState,
            forkLinksState = forkLinksState,
            pausedScope = pausedScope,
        )
    }

    private fun testPolicy(primaryBot: String? = "alpha"): TurnLivePolicySnapshot =
        TurnLivePolicySnapshot(
            isActivityStarted = { true },
            primaryBot = primaryBot,
            dashboardAccount = null,
            minimal = false,
            canDisplayProfile = { true },
            canChat = { true },
            isSessionDenied = { false },
            isSessionHidden = { _, _ -> false },
            isAttachmentHidden = { _, _ -> false },
            crossesForkBoundary = { false },
            crossesDirectoryForkBoundary = { false },
            isDirectoryVerified = { true },
            avatarGrant = { 1L },
            canReceiveChat = { _, _ -> true },
            captureSessionEpoch = { 1L },
            isSessionEpochCurrent = { _, epoch -> epoch == 1L },
            isServerQueueHeld = { false },
            isServerQueueResuming = { false },
            hasVerifiedWritableSource = { true },
            canEditTarget = { true },
            hasGroupRoom = { false },
            routeEpoch = { 10L },
            isSingleEntryActive = { _, _ -> true },
            isSingleEntryStillSending = { _, _, _, _ -> true },
            mayDispatchRetryTicket = { _, _ -> true },
            isDirectoryArchived = { false },
            isDirectoryDenied = { false },
            isProfileChatUnavailable = { false },
            isAwaitingDirectoryCheck = { false },
            isAwaitingRecovery = { false },
            isHistoryProfileAllowed = { true },
            isStructuredReplyAllowed = { true },
            isReferenceAllowed = { true },
            allowsPhoneLocation = { _, _ -> false },
            matchesPromptSnapshot = { _, _, _, _ -> true },
            isInChatDestination = { true },
            isWorkspaceOpen = { false },
        )

    @Test
    fun branchPrefsAndDynamicStateGettersReflectImmediately() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val fixture = buildRuntimeFixture(api)
                try {
                    val rt = fixture.runtime
                    assertSame(rt.prefs, rt.branchPrefs(null))
                    val alphaPrefs = rt.branchPrefs("alpha")
                    val slashedPrefs = rt.branchPrefs("team/beta")
                    assertNotSame(rt.prefs, alphaPrefs)
                    assertSame(
                        fixture.device.getSharedPreferences("mo.branches.${rt.accountKey}.alpha", Context.MODE_PRIVATE),
                        alphaPrefs,
                    )
                    assertSame(
                        fixture.device.getSharedPreferences("mo.branches.${rt.accountKey}.team_beta", Context.MODE_PRIVATE),
                        slashedPrefs,
                    )
                    assertEquals("alpha", rt.primaryBot)
                    assertFalse(rt.minimal)

                    val offline = NetworkEnvironment(kind = RouteKind.NONE, revision = 5)
                    fixture.networkState.value = offline
                    assertEquals(5, rt.network.revision)
                    assertEquals(5, rt.networkRoute.networkRevision)
                    assertEquals(
                        resolveRootNetworkRoute(api.services, offline, logged = true),
                        rt.networkRoute,
                    )
                    rt.state.logged = false
                    assertEquals(0, rt.networkRoute.networkRevision)
                    rt.state.logged = true

                    fixture.chatConnectionsState.value = mapOf("alpha" to 99L)
                    assertEquals(mapOf("alpha" to 99L), rt.chatConnections)

                    val link = SessionForkLink("parent-1", "child-1", "Parent", "Child")
                    fixture.forkLinksState.value = listOf(link)
                    assertEquals(listOf(link), rt.forkLinks)
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun dispatchPortsReadMobileActionsProviderDynamicallyWithoutStaleCapture() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val fixture = buildRuntimeFixture(api)
                try {
                    val rt = fixture.runtime
                    val owner = requireNotNull(rt.dashboardAccount)
                    val chatA = MobileActionChat(owner, { true }) { _, _ -> null }
                    val chatB = MobileActionChat(owner, { true }) { _, _ -> null }
                    var activeProvider: () -> MobileActionChat? = { null }
                    val ports =
                        buildRootTurnDispatchPorts(
                            runtime = rt,
                            prefs = rt.prefs,
                            mobileActionsProvider = { activeProvider() },
                            preparePhonePromptSnapshot = { _, _, _ -> error("Unused") },
                            effectiveLocaleResources = { error("Unused") },
                            sendGroup = { _, _, _, _, _ -> false },
                            handle401 = {},
                        )

                    assertNull(ports.mobileActions)
                    activeProvider = { chatA }
                    assertSame(chatA, ports.mobileActions)
                    activeProvider = { chatB }
                    assertSame(chatB, ports.mobileActions)
                    activeProvider = { null }
                    assertNull(ports.mobileActions)
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun settlementPortsGuardDirectoryPollingRefWhenAccessGuardIsRetired() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val fixture = buildRuntimeFixture(api, authGeneration = 4)
                var callsA = 0
                var callsB = 0
                var callsC = 0
                val pollingA = DirectoryPolling(now = { callsA++.let { 1_000L } }, load = { true }, showManualRefresh = {})
                val pollingB = DirectoryPolling(now = { callsB++.let { 1_000L } }, load = { true }, showManualRefresh = {})
                val pollingC = DirectoryPolling(now = { callsC++.let { 1_000L } }, load = { true }, showManualRefresh = {})
                val pollingRef = AtomicReference(pollingA)
                val jobA = testScope.launch { pollingA.whileVisible() }
                val jobB = testScope.launch { pollingB.whileVisible() }
                val jobC = testScope.launch { pollingC.whileVisible() }
                try {
                    val rt = fixture.runtime
                    lateinit var capturedGuard: RetirableTurnAccessGuard
                    lateinit var settlementPorts: TurnSettlementPorts
                    val orchestrator =
                        createRootTurnOrchestrator(
                            state = rt.state,
                            accountKey = rt.accountKey,
                            initialPolicy = testPolicy(),
                            settlementPorts = { guard, ownerId ->
                                capturedGuard = guard
                                buildRootTurnSettlementPorts(
                                    runtime = rt,
                                    accessGuard = guard,
                                    ownerIdentity = ownerId,
                                    prefs = rt.prefs,
                                    directoryPollingRef = pollingRef,
                                    parityProvider = { error("Unused") },
                                    handle401 = {},
                                ).also { settlementPorts = it }
                            },
                            connectPorts = { ownerId ->
                                buildRootTurnConnectPorts(
                                    runtime = rt,
                                    ownerIdentity = ownerId,
                                    prefs = rt.prefs,
                                    parityProvider = { error("Unused") },
                                    handle401 = {},
                                )
                            },
                            dispatchPorts = {
                                buildRootTurnDispatchPorts(
                                    runtime = rt,
                                    prefs = rt.prefs,
                                    mobileActionsProvider = { null },
                                    preparePhonePromptSnapshot = { _, _, _ -> error("Unused") },
                                    effectiveLocaleResources = { error("Unused") },
                                    sendGroup = { _, _, _, _, _ -> false },
                                    handle401 = {},
                                )
                            },
                        )

                    callsA = 0
                    callsB = 0
                    callsC = 0
                    pollingRef.set(pollingB)
                    settlementPorts.notifyDirectoryChanged("alpha")
                    assertEquals(0, callsA)
                    assertTrue(callsB > 0)
                    assertFalse(capturedGuard.retired)

                    callsA = 0
                    callsB = 0
                    callsC = 0
                    pollingRef.set(pollingC)
                    orchestrator.retire()
                    assertTrue(capturedGuard.retired)
                    settlementPorts.notifyDirectoryChanged("alpha")
                    assertEquals(0, callsA)
                    assertEquals(0, callsB)
                    assertEquals(0, callsC)

                    pollingC.changed("alpha")
                    assertTrue(callsC > 0)
                } finally {
                    jobA.cancel()
                    jobB.cancel()
                    jobC.cancel()
                    fixture.close()
                }
            }
        }

    @Test
    fun lifecycleInboxClearerUsesIdentityCheckedCasAndSkipsWhenLoggedOut() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val fixture = buildRuntimeFixture(api)
                try {
                    val rt = fixture.runtime
                    val owner = rt.lifecycle
                    var clearedA = 0
                    var clearedB = 0
                    val clearerA: () -> Unit = { clearedA++ }
                    val clearerB: () -> Unit = { clearedB++ }

                    // Logged-out lockWorkspace must be a no-op and never fire the clearer.
                    rt.state.logged = false
                    owner.bindInboxClearer(clearerA)
                    owner.lockWorkspace()
                    assertEquals(0, clearedA)

                    // Rebinding replaces A with B; unbinding A must NOT clear B.
                    rt.state.logged = true
                    owner.bindInboxClearer(clearerB)
                    owner.unbindInboxClearer(clearerA)
                    owner.lockWorkspace()
                    assertEquals(0, clearedA)
                    assertEquals(1, clearedB)

                    // Unbinding B succeeds and subsequent lockWorkspace does not throw or fire.
                    rt.state.logged = true
                    owner.unbindInboxClearer(clearerB)
                    owner.lockWorkspace()
                    assertEquals(0, clearedA)
                    assertEquals(1, clearedB)
                } finally {
                    fixture.close()
                }
            }
        }
}
