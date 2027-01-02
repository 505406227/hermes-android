package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Modifier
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

    private class ScopeFixture(
        val device: TestDevice,
        val accountScope: RootAccountScope,
        val readingPositions: ChatReadingPositionStore,
        val artifactTracker: ArtifactDiscoveryTracker,
        val handlesState: MutableState<DirectoryObservationHandles>,
        val directoryPollingState: MutableState<DirectoryPolling>,
        val networkState: MutableState<NetworkEnvironment>,
        val chatConnectionsState: MutableState<Map<String, Long>>,
        val forkLinksState: MutableState<List<SessionForkLink>>,
        var onClearSearchMatches: (Set<String>, Set<String>) -> Unit,
        val pausedScope: CoroutineScope,
    ) {
        fun close() {
            accountScope.directory.resultInbox.deactivate()
            accountScope.workspace.sprint.clearAll()
            accountScope.collaboration.groups.close()
            accountScope.workspace.profiles.close()
            accountScope.identity.state.appScope
                .cancel()
            accountScope.identity.scope.cancel()
            pausedScope.cancel()
        }
    }

    private fun buildScopeFixture(
        api: Api,
        authGeneration: Int = 7,
        directoryPolling: DirectoryPolling = DirectoryPolling({ 0L }, { false }) {},
    ): ScopeFixture {
        val device =
            TestDevice(
                temp.newFolder("files-${UUID.randomUUID()}"),
                temp.newFolder("cache-${UUID.randomUUID()}"),
            )
        val account = "w8-1-${UUID.randomUUID()}"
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
        val groupPeersState = mutableStateOf(groupPeers)
        val workgroupStore = WorkgroupDraftStore(device, account)
        val readingPositions = ChatReadingPositionStore(prefs, account)
        val attachmentStore = ComposerAttachmentStore(device)
        val attachmentIntake = AttachmentIntake(state, attachmentStore) { _, _ -> false }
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
        val artifactTracker = ArtifactDiscoveryTracker(device, account)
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
                artifactTracker = artifactTracker,
            )
        lateinit var fixture: ScopeFixture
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
                onClearSearchMatchesState =
                    mutableStateOf<(Set<String>, Set<String>) -> Unit>({ qualified, local ->
                        fixture.onClearSearchMatches(qualified, local)
                    }),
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
        val handlesState = mutableStateOf(directoryHandles)
        val directoryPollingState = mutableStateOf(directoryPolling)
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
                handlesState = handlesState,
                directoryPollingState = directoryPollingState,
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
        val identity =
            AccountIdentityHandle(
                appContext = device,
                api = api,
                accountKey = account,
                dashboardAccount = dashboardAccount,
                state = state,
                prefs = prefs,
                scope = scope,
                botPreferences = botPreferences,
            )
        val workspace =
            WorkspaceSessionHandle(
                profiles = profiles,
                access = access,
                sprint = sprint,
                wave2 = wave2,
                taskAccess = taskAccess,
                persistence = persistence,
                lifecycle = lifecycle,
                personalAccess = personalAccess,
                chatContracts = chatContracts,
                workspaces = workspaces,
            )
        val liveEnvironment =
            AccountLiveEnvironment(
                api = api,
                state = state,
                connectionState = connectionState,
                capabilityReads = capabilityReads,
                networkState = networkState,
                chatConnectionsState = chatConnectionsState,
                forkLinksState = forkLinksState,
            )
        val directory =
            DirectoryReadHandle(
                directoryOwner = directoryOwner,
                localSearch = localSearch,
                organization = organization,
                archives = archives,
                markers = markers,
                resultInbox = resultInbox,
                conversationReads = conversationReads,
                environment = liveEnvironment,
            )
        val collaboration =
            CollaborationStoresHandle(
                groups = groups,
                groupPeersState = groupPeersState,
                groupPresets = groupPresets,
                groupRoomRefresh = groupRoomRefresh,
                workgroupStore = workgroupStore,
                attachmentStore = attachmentStore,
                accountLibrary = accountLibrary,
                scheduledDrafts = scheduledDrafts,
                templates = templates,
                attachmentIntake = attachmentIntake,
            )
        val observerResources =
            RootAccountObserverResources(
                identity = identity,
                workspace = workspace,
                directory = directory,
                collaboration = collaboration,
                readingPositions = readingPositions,
                capabilityReads = capabilityReads,
                networkState = networkState,
            )
        val accountScope =
            RootAccountScope(
                identity = identity,
                workspace = workspace,
                directory = directory,
                collaboration = collaboration,
                botCreator = botCreator,
                accountSwitch = accountSwitch,
                subagentControlClient = subagentControlClient,
                observerResources = observerResources,
                distributionClient = agentDistributionClient,
                profileClient = botProfileClient,
            )
        fixture =
            ScopeFixture(
                device = device,
                accountScope = accountScope,
                readingPositions = readingPositions,
                artifactTracker = artifactTracker,
                handlesState = handlesState,
                directoryPollingState = directoryPollingState,
                networkState = networkState,
                chatConnectionsState = chatConnectionsState,
                forkLinksState = forkLinksState,
                onClearSearchMatches = { _, _ -> },
                pausedScope = pausedScope,
            )
        return fixture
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
                val fixture = buildScopeFixture(api)
                try {
                    val accountScope = fixture.accountScope
                    val identity = accountScope.identity
                    val env = accountScope.directory.environment
                    assertSame(identity.prefs, identity.branchPrefs(null))
                    val alphaPrefs = identity.branchPrefs("alpha")
                    val slashedPrefs = identity.branchPrefs("team/beta")
                    assertNotSame(identity.prefs, alphaPrefs)
                    assertSame(
                        fixture.device.getSharedPreferences(
                            "mo.branches.${identity.accountKey}.alpha",
                            Context.MODE_PRIVATE,
                        ),
                        alphaPrefs,
                    )
                    assertSame(
                        fixture.device.getSharedPreferences(
                            "mo.branches.${identity.accountKey}.team_beta",
                            Context.MODE_PRIVATE,
                        ),
                        slashedPrefs,
                    )
                    assertEquals("alpha", accountScope.workspace.primaryBot)
                    assertFalse(identity.minimal)

                    val offline = NetworkEnvironment(kind = RouteKind.NONE, revision = 5, epoch = 11)
                    fixture.networkState.value = offline
                    assertEquals(5, env.networkRoute.networkRevision)
                    assertEquals(11L, env.networkRoute.networkEpoch)
                    assertEquals(
                        resolveRootNetworkRoute(api.services, offline, logged = true),
                        env.networkRoute,
                    )
                    identity.state.logged = false
                    assertEquals(0, env.networkRoute.networkRevision)
                    assertEquals(11L, env.networkRoute.networkEpoch)
                    identity.state.logged = true

                    fixture.chatConnectionsState.value = mapOf("alpha" to 99L)
                    assertEquals(mapOf("alpha" to 99L), env.chatConnections)

                    val link = SessionForkLink("parent-1", "child-1", "Parent", "Child")
                    fixture.forkLinksState.value = listOf(link)
                    assertEquals(listOf(link), env.forkLinks)
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun dispatchPortsReadMobileActionsProviderDynamicallyWithoutStaleCapture() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val fixture = buildScopeFixture(api)
                try {
                    val accountScope = fixture.accountScope
                    val owner = requireNotNull(accountScope.identity.dashboardAccount)
                    val chatA = MobileActionChat(owner, { true }) { _, _ -> null }
                    val chatB = MobileActionChat(owner, { true }) { _, _ -> null }
                    var activeProvider: () -> MobileActionChat? = { null }
                    val ports =
                        buildRootTurnDispatchPorts(
                            identity = accountScope.identity,
                            workspace = accountScope.workspace,
                            directory = accountScope.directory,
                            collaboration = accountScope.collaboration,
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
    fun settlementPortsGuardDirectoryPollingWhenAccessGuardIsRetired() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val fixture = buildScopeFixture(api, authGeneration = 4)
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
                    val accountScope = fixture.accountScope
                    lateinit var capturedGuard: RetirableTurnAccessGuard
                    lateinit var settlementPorts: TurnSettlementPorts
                    val orchestrator =
                        createRootTurnOrchestrator(
                            state = accountScope.identity.state,
                            accountKey = accountScope.identity.accountKey,
                            initialPolicy = testPolicy(),
                            settlementPorts = { guard, ownerId ->
                                capturedGuard = guard
                                buildRootTurnSettlementPorts(
                                    identity = accountScope.identity,
                                    workspace = accountScope.workspace,
                                    directory = accountScope.directory,
                                    collaboration = accountScope.collaboration,
                                    accessGuard = guard,
                                    ownerIdentity = ownerId,
                                    directoryPolling = { pollingRef.get() },
                                    parityProvider = { error("Unused") },
                                    handle401 = {},
                                ).also { settlementPorts = it }
                            },
                            connectPorts = { ownerId ->
                                buildRootTurnConnectPorts(
                                    identity = accountScope.identity,
                                    workspace = accountScope.workspace,
                                    directory = accountScope.directory,
                                    collaboration = accountScope.collaboration,
                                    ownerIdentity = ownerId,
                                    parityProvider = { error("Unused") },
                                    handle401 = {},
                                )
                            },
                            dispatchPorts = {
                                buildRootTurnDispatchPorts(
                                    identity = accountScope.identity,
                                    workspace = accountScope.workspace,
                                    directory = accountScope.directory,
                                    collaboration = accountScope.collaboration,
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
                val fixture = buildScopeFixture(api)
                try {
                    val accountScope = fixture.accountScope
                    val owner = accountScope.workspace.lifecycle
                    var clearedA = 0
                    var clearedB = 0
                    val clearerA: () -> Unit = { clearedA++ }
                    val clearerB: () -> Unit = { clearedB++ }

                    // Logged-out lockWorkspace must be a no-op and never fire the clearer.
                    accountScope.identity.state.logged = false
                    owner.bindInboxClearer(clearerA)
                    owner.lockWorkspace()
                    assertEquals(0, clearedA)

                    // Rebinding replaces A with B; unbinding A must NOT clear B.
                    accountScope.identity.state.logged = true
                    owner.bindInboxClearer(clearerB)
                    owner.unbindInboxClearer(clearerA)
                    owner.lockWorkspace()
                    assertEquals(0, clearedA)
                    assertEquals(1, clearedB)

                    // Unbinding B succeeds and subsequent lockWorkspace does not throw or fire.
                    accountScope.identity.state.logged = true
                    owner.unbindInboxClearer(clearerB)
                    owner.lockWorkspace()
                    assertEquals(0, clearedA)
                    assertEquals(1, clearedB)
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun rootAccountRuntimeAndDirectoryBindingAreDeletedAndInternalsStayPrivate() {
        val deletedTypes =
            listOf(
                "app.hermes.android.RootAccountRuntime",
                "app.hermes.android.SessionDirectoryObservationBinding",
            )
        for (className in deletedTypes) {
            val missing =
                try {
                    Class.forName(className)
                    false
                } catch (_: ClassNotFoundException) {
                    true
                }
            assertTrue("$className must be deleted", missing)
        }

        val forbidden =
            setOf(
                "inputHistories",
                "readingPositions",
                "capabilityReads",
                "evictionCoordinator",
                "directoryHandles",
                "activeProfiles",
                "network",
                "agentDistributionClient",
                "botProfileClient",
                "appContext",
            ).mapTo(mutableSetOf()) { it.lowercase() }

        val scopeClass = RootAccountScope::class.java
        for (method in scopeClass.declaredMethods) {
            if (Modifier.isPrivate(method.modifiers) || method.isSynthetic) continue
            val base = method.name.substringBefore('$')
            val stripped =
                when {
                    base.startsWith("get") && base.length > 3 -> base.removePrefix("get")
                    base.startsWith("is") && base.length > 2 -> base.removePrefix("is")
                    else -> base
                }.lowercase()
            assertFalse(
                "RootAccountScope must not expose ${method.name}",
                stripped in forbidden || base.lowercase() in forbidden,
            )
        }
        for (field in scopeClass.declaredFields) {
            if (field.isSynthetic) continue
            assertFalse(
                "RootAccountScope must not declare field ${field.name}",
                field.name.lowercase() in forbidden,
            )
        }
    }

    @Test
    fun evictDeletedSessionsClearsAllStoresNotifiesCallbacksAndQuarantinesForkBoundary() =
        runTest(dispatcher) {
            var pollingChanges = 0
            val polling = DirectoryPolling(now = { pollingChanges++.let { 1_000L } }, load = { true }, showManualRefresh = {})
            val pollingJob = testScope.launch { polling.whileVisible() }
            withDashboardTestApi { _, api ->
                val fixture = buildScopeFixture(api, directoryPolling = polling)
                try {
                    val accountScope = fixture.accountScope
                    val state = accountScope.identity.state
                    val accountKey = accountScope.identity.accountKey
                    val delQualified = profileSessionKey("alpha", "del-1")
                    val mixedParentQualified = profileSessionKey("alpha", "mixed-parent")
                    val mixedChildQualified = profileSessionKey("alpha", "mixed-child")

                    val clean = state.trackSession("del-1", "alpha")
                    state.currentKey = clean.key
                    val mixed =
                        state.trackSession("mixed-parent", "alpha").apply {
                            storedSessionId = "mixed-child"
                            messages = listOf(ChatMsg("user", listOf(Part.Text("stale"))))
                        }
                    state.knownForkLinks =
                        listOf(SessionForkLink(mixedParentQualified, mixedChildQualified, "Parent", "Child"))

                    val delEntry =
                        DirectorySession(
                            sessionId = delQualified,
                            aliases = setOf(delQualified),
                            title = "Deleted",
                            startedAt = 10L,
                            running = false,
                            storedSessionId = delQualified,
                        )
                    val delRow =
                        SessionSidebarItem(
                            key = "session:$delQualified",
                            title = "Deleted",
                            status = null,
                            selected = false,
                            lastActiveAt = 10L,
                            onSelect = {},
                            directoryEntry = delEntry,
                            sessionIds = setOf(delQualified),
                            profileName = "alpha",
                        )
                    assertTrue(accountScope.directory.organization.change(delRow, SessionShelf.Pinned))
                    assertNotNull(accountScope.directory.archives.begin(delRow, ShelfAction.Archive, grant = 1L, previous = null))
                    accountScope.directory.resultInbox.publish(
                        TaskResult(
                            source = ResultSource(ResultKind.Native, "alpha", "del-1", "task-1", "Deleted"),
                            occurred = 100L,
                            label = "Done",
                            body = "ok",
                        ),
                        completedTurn = false,
                    )
                    fixture.readingPositions.save(
                        "alpha",
                        "del-1",
                        ChatReadingPosition(listOf(ReadingMark(ReadingRow("user", 1L, null, 1L), null, 0, 10)), 42),
                    )
                    val artifactScope =
                        ArtifactSession(accountKey, api.origin.toString().trimEnd('/'), "alpha", "del-1")
                    fixture.artifactTracker.recordMessage(
                        scope = artifactScope,
                        serverLabel = "srv",
                        markdown = "[report](https://example.com/report.pdf)",
                        messageId = 1L,
                        timestampMs = 100L,
                    )
                    assertTrue(fixture.artifactTracker.artifactsForSession(artifactScope).isNotEmpty())

                    val clearedQualified = mutableSetOf<String>()
                    val clearedLocal = mutableSetOf<String>()
                    fixture.onClearSearchMatches = { qualified, local ->
                        clearedQualified += qualified
                        clearedLocal += local
                    }
                    var newChatCalls = 0
                    pollingChanges = 0

                    accountScope.directory.directoryOwner.evictDeletedSessions(
                        profile = "alpha",
                        deletedIds = setOf("del-1", "mixed-parent"),
                        onNewChat = { newChatCalls++ },
                    )

                    assertEquals(1, newChatCalls)
                    assertFalse(clean.key in state.sessions)
                    assertFalse(clean.key in state.order)
                    assertTrue(mixed.key in state.sessions)
                    assertTrue(mixed.forkQuarantined)
                    assertTrue(mixed.messages.isEmpty())
                    assertTrue(
                        accountScope.directory.organization.entries
                            .isEmpty(),
                    )
                    assertTrue(
                        accountScope.directory.resultInbox.state.value.entries
                            .isEmpty(),
                    )
                    assertTrue(
                        accountScope.directory.archives.items
                            .isEmpty(),
                    )
                    assertNull(fixture.readingPositions.read("alpha", "del-1"))
                    assertTrue(fixture.artifactTracker.artifactsForSession(artifactScope).isEmpty())
                    assertTrue(delQualified in clearedQualified)
                    assertTrue(mixedParentQualified in clearedQualified)
                    assertTrue(clean.key in clearedLocal)
                    assertTrue(mixed.key in clearedLocal)
                    assertTrue(pollingChanges > 0)
                } finally {
                    pollingJob.cancel()
                    fixture.close()
                }
            }
        }

    @Test
    fun directoryOwnerReadsStateBackedPollingAndHandlesImmediatelyWithoutSideEffect() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val fixture = buildScopeFixture(api)
                try {
                    val owner = fixture.accountScope.directory.directoryOwner
                    val initialPolling = owner.directoryPolling
                    val initialHandlesLoader = owner.historyLoader
                    val nextPolling = DirectoryPolling({ 42L }, { false }) {}
                    val nextHandles =
                        DirectoryObservationHandles(
                            activeProfiles = mutableStateMapOf("alpha" to true),
                            directoryRouter = owner.directoryRouter,
                            artifactReconciler = owner.artifactReconciler,
                            observationCoordinator = owner.observationCoordinator,
                            historyLoader =
                                SessionHistoryLoader(
                                    api = api,
                                    state = fixture.accountScope.identity.state,
                                    scope = fixture.pausedScope,
                                    authGeneration = fixture.accountScope.identity.state.authGeneration,
                                    localSearch =
                                        fixture.accountScope.directory.localSearch
                                            .asHistorySearch(),
                                    canDisplayProfile = { true },
                                    onUnauthorized = {},
                                ),
                            referenceAccess = owner.referenceAccess,
                            foregroundReplies = owner.foregroundReplies,
                        )

                    fixture.directoryPollingState.value = nextPolling
                    fixture.handlesState.value = nextHandles

                    assertSame(owner, fixture.accountScope.directory.directoryOwner)
                    assertNotSame(initialPolling, owner.directoryPolling)
                    assertSame(nextPolling, owner.directoryPolling)
                    assertNotSame(initialHandlesLoader, owner.historyLoader)
                    assertSame(nextHandles.historyLoader, owner.historyLoader)
                    assertSame(nextHandles.activeProfiles, owner.activeProfiles)
                    assertEquals(true, owner.activeProfiles["alpha"])
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun narrowChromePortsAndCollaborationAttachmentIntakeShareSingleBackingInstances() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val fixture = buildScopeFixture(api)
                try {
                    val accountScope = fixture.accountScope
                    assertSame(accountScope.chatSessionControl, accountScope.chatSplitWorkspace)
                    assertSame(accountScope.chatSessionControl, accountScope.chatTopBarChrome)
                    assertSame(
                        accountScope.collaboration.attachmentIntake,
                        accountScope.chatInputTask.attachmentIntake,
                    )
                    assertSame(accountScope.workspace.personalAccess, accountScope.chatReadingRestore.personalAccess)
                    assertSame(accountScope.workspace.persistence, accountScope.chatReadingRestore.persistence)
                    assertSame(accountScope.directory.directoryOwner, accountScope.chatReadingRestore.directoryOwner)
                    assertEquals(
                        accountScope.workspace.wave2.splitState.activePane,
                        accountScope.chatReadingRestore.activeSplitPane,
                    )

                    val state = accountScope.identity.state
                    val current = state.trackSession("match-1", "alpha")
                    state.currentKey = current.key
                    val matchingKey = profileSessionKey("alpha", "match-1")
                    val otherKey = profileSessionKey("alpha", "other-2")
                    val matchingEntry =
                        DirectorySession(
                            sessionId = matchingKey,
                            aliases = setOf(matchingKey),
                            title = "Match",
                            startedAt = 10L,
                            running = false,
                            storedSessionId = matchingKey,
                        )
                    val otherEntry =
                        DirectorySession(
                            sessionId = otherKey,
                            aliases = setOf(otherKey),
                            title = "Other",
                            startedAt = 10L,
                            running = false,
                            storedSessionId = otherKey,
                        )
                    state.directory = SessionDirectory(stored = listOf(matchingEntry, otherEntry))
                    assertTrue(accountScope.directory.directoryOwner.entryMatchesCurrent(matchingEntry))
                    assertFalse(accountScope.directory.directoryOwner.entryMatchesCurrent(otherEntry))
                } finally {
                    fixture.close()
                }
            }
        }

    @Test
    fun rememberRootChatControlSyncRetainsIdentityAcrossUnrelatedRecomposition() =
        runTest(dispatcher) {
            withDashboardTestApi { _, api ->
                val fixture = buildScopeFixture(api)
                var recomposer: androidx.compose.runtime.Recomposer? = null
                var surface: androidx.compose.runtime.Composition? = null
                try {
                    val lifecycleOwner =
                        object : androidx.lifecycle.LifecycleOwner {
                            val registry = androidx.lifecycle.LifecycleRegistry.createUnsafe(this)

                            override val lifecycle: androidx.lifecycle.Lifecycle get() = registry
                        }.apply {
                            registry.currentState = androidx.lifecycle.Lifecycle.State.CREATED
                        }
                    val accountScope = fixture.accountScope
                    val state = accountScope.identity.state
                    val session = state.trackSession("ctrl-sync-1", "alpha", fromNativeCreate = true)
                    state.currentKey = session.key
                    val observed = mutableListOf<RootChatControlSync>()
                    val applier =
                        object : androidx.compose.runtime.AbstractApplier<Unit>(Unit) {
                            override fun insertBottomUp(
                                index: Int,
                                instance: Unit,
                            ) = Unit

                            override fun insertTopDown(
                                index: Int,
                                instance: Unit,
                            ) = Unit

                            override fun move(
                                from: Int,
                                to: Int,
                                count: Int,
                            ) = Unit

                            override fun remove(
                                index: Int,
                                count: Int,
                            ) = Unit

                            override fun onClear() = Unit
                        }

                    val recomposerLocal = androidx.compose.runtime.Recomposer(coroutineContext)
                    recomposer = recomposerLocal
                    val surfaceLocal = androidx.compose.runtime.Composition(applier, recomposerLocal)
                    surface = surfaceLocal

                    fun compose(tickValue: Int) {
                        surfaceLocal.setContent {
                            check(tickValue >= 0)
                            observed +=
                                rememberRootChatControlSync(
                                    lifecycle = lifecycleOwner.lifecycle,
                                    port = accountScope.chatSessionControl,
                                    directoryOwner = accountScope.directory.directoryOwner,
                                    session = session,
                                    activeChatProfile = "alpha",
                                    currentRoom = null,
                                    showSessionHistory = true,
                                    showVerifiedHistory = true,
                                    chatConnection = null,
                                    resources = { fixture.device.resources },
                                )
                        }
                    }
                    compose(0)
                    Snapshot.sendApplyNotifications()
                    compose(1)
                    Snapshot.sendApplyNotifications()
                    assertEquals(2, observed.size)
                    assertSame(observed[0], observed[1])
                } finally {
                    surface?.dispose()
                    recomposer?.cancel()
                    fixture.close()
                }
            }
        }
}
