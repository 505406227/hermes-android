package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class Wave8ChatDomainInterfacesTest {
    @get:Rule val temp = TemporaryFolder()

    private val profile = "rose"
    private var roster = listOf(profile, "other")
    private val origin = "https://example.invalid/".toHttpUrl()
    private val client = OkHttpClient.Builder().addInterceptor { error("No network") }.build()
    private val auth =
        HermesNativeAuth(
            origin,
            client,
            object : NativeCredentialStore {
                override fun read() = NativeCredentials("test", "fixture", 4_000_000_000L, "local-reader")

                override fun write(credentials: NativeCredentials?) = error("No credential changes")
            },
        )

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

    private lateinit var api: Api
    private lateinit var account: String
    private lateinit var device: DeliveryPersistenceTest.Device
    private lateinit var prefs: ChatReadingPositionStoreTest.InMemoryReadingPrefs
    private lateinit var profiles: BotProfileStore
    private lateinit var botPreferences: BotProfilePreferences
    private lateinit var state: ChatState
    private lateinit var sprint: SprintWorkspaceController
    private lateinit var groups: HostedGroups
    private lateinit var organization: SessionOrganization
    private lateinit var personalAccess: PersonalSessionAccess
    private lateinit var taskAccess: TaskAccess
    private lateinit var access: RootSessionAccessPolicy
    private lateinit var historyLoader: SessionHistoryLoader
    private lateinit var session: SessionState

    @Before
    fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        roster = listOf(profile, "other")
        api = Api(origin, client, auth)
        account = "w8-domain-${UUID.randomUUID()}"
        device = DeliveryPersistenceTest.Device(temp.newFolder())
        prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile requests") },
                loadDirectory = { NativeProfileDirectory(roster.first(), roster) },
                dispatcher = Dispatchers.Unconfined,
            )
        runBlocking { profiles.refreshDirectory() }
        botPreferences = BotProfilePreferences(prefs, account)
        state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        sprint =
            SprintWorkspaceController(
                device,
                api,
                account,
                state.appScope,
                { state.authGeneration },
                { state.logged },
            )
        groups = HostedGroups(device, account) { error("No gateway") }
        organization = SessionOrganization(device.accountPreferences("shelves", account)) { emptySet() }
        personalAccess = PersonalSessionAccess(prefs, recoverSources = { emptySet() })
        taskAccess = TaskAccess(api, state, profiles, sprint, personalAccess)
        access =
            RootSessionAccessPolicy(
                state = state,
                profiles = profiles,
                botPreferences = botPreferences,
                groups = groups,
                readingPositions = ChatReadingPositionStore(prefs, account),
                inputHistories = ComposerHistoryBook(device, account, api),
            ).apply {
                bindDirectoryOwners(sprint, personalAccess, taskAccess)
            }
        historyLoader =
            SessionHistoryLoader(
                api = api,
                state = state,
                scope = state.appScope,
                authGeneration = state.authGeneration,
                localSearch = NoopHistorySearch(),
                canDisplayProfile = access::canDisplayProfile,
                onUnauthorized = {},
                archivedEntries = { sprint.archivedEntries.values.flatten() },
            )
        session = state.trackSession("sid-1", profile, fromNativeCreate = true)
        session.storedSessionId = "sid-1"
        state.currentKey = session.key
    }

    @After
    fun tearDown() {
        if (::groups.isInitialized) groups.close()
        if (::state.isInitialized) state.appScope.cancel()
        if (::profiles.isInitialized) profiles.close()
        if (::api.isInitialized) api.deactivate()
        Dispatchers.resetMain()
    }

    private fun refreshRoster(next: List<String>) {
        roster = next
        runBlocking { profiles.refreshDirectory() }
    }

    private fun buildTarget(
        session: SessionState = this.session,
        capturedAuth: Int = state.authGeneration,
        profile: String? = session.botProfile,
        room: HostedGroupRoom? = null,
        minimal: Boolean = false,
        showVerifiedHistory: Boolean = true,
        showSessionHistory: Boolean = true,
        isPrivateAuthority: Boolean = true,
    ): ActiveChatSessionTarget =
        ActiveChatSessionTarget(
            state = state,
            session = session,
            capturedAuth = capturedAuth,
            profile = profile,
            room = room,
            minimal = minimal,
            showVerifiedHistory = showVerifiedHistory,
            showSessionHistory = showSessionHistory,
            isPrivateAuthority = isPrivateAuthority,
            access = access,
            crossesForkBoundary = historyLoader::crossesForkBoundary,
        )

    private inner class FakeChatSessionControlPort(
        override val chatContracts: Map<String, NativeChatContract> =
            mapOf(profile to NativeChatContract.SessionAuthority),
        override val capabilitySnapshots: Map<String, ProfileCapabilitySnapshot> = emptyMap(),
        override val networkOnline: Boolean = true,
        override val networkRestricted: Boolean = false,
        override val networkRevision: Int = 1,
        private val fingerprintProvider: (String) -> TranscriptFingerprint = { key ->
            TranscriptFingerprint(key, 100L, 2)
        },
    ) : ChatSessionControlPort {
        override val state: ChatState get() = this@Wave8ChatDomainInterfacesTest.state
        override val scope: CoroutineScope get() = this@Wave8ChatDomainInterfacesTest.state.appScope
        override val profiles: BotProfileStore get() = this@Wave8ChatDomainInterfacesTest.profiles
        override val sprint: SprintWorkspaceController get() = this@Wave8ChatDomainInterfacesTest.sprint
        override val taskAccess: TaskAccess get() = this@Wave8ChatDomainInterfacesTest.taskAccess
        override val access: RootSessionAccessPolicy get() = this@Wave8ChatDomainInterfacesTest.access
        override val botPreferences: BotProfilePreferences get() = this@Wave8ChatDomainInterfacesTest.botPreferences

        override fun refreshCapabilities(
            targetProfile: String?,
            includeDetails: Boolean,
            manual: Boolean,
        ) = Unit

        override fun requestSessionHistory(
            session: SessionState,
            force: Boolean,
        ) = Unit

        override fun notifyDirectoryChanged(profile: String?) = Unit

        override fun historyFingerprint(key: String): TranscriptFingerprint = fingerprintProvider(key)

        override fun hermesFeatures(): HermesFeatures = HermesFeatures()

        override fun onUnauthorized(authGen: Int) = Unit
    }

    private inner class FakeChatTopBarChromePort(
        private val statusProvider: (SessionState, NativeSessionActivity?) -> SessionDisplayStatus = { _, _ ->
            SessionDisplayStatus.Idle
        },
        private val indexProvider: () -> SessionIdentityIndex = {
            SessionIdentityIndex.from(state.directory)
        },
    ) : ChatTopBarChromePort {
        override val state: ChatState get() = this@Wave8ChatDomainInterfacesTest.state
        override val scope: CoroutineScope get() = this@Wave8ChatDomainInterfacesTest.state.appScope
        override val profiles: BotProfileStore get() = this@Wave8ChatDomainInterfacesTest.profiles
        override val access: RootSessionAccessPolicy get() = this@Wave8ChatDomainInterfacesTest.access
        override val taskAccess: TaskAccess get() = this@Wave8ChatDomainInterfacesTest.taskAccess
        override val groups: HostedGroups get() = this@Wave8ChatDomainInterfacesTest.groups
        override val organization: SessionOrganization get() = this@Wave8ChatDomainInterfacesTest.organization

        override fun directoryIdentityIndex(): SessionIdentityIndex = indexProvider()

        override fun displayStatus(
            session: SessionState,
            activity: NativeSessionActivity?,
        ): SessionDisplayStatus = statusProvider(session, activity)
    }

    @Suppress("UNCHECKED_CAST")
    private fun seedModelCatalog(
        targetProfile: String,
        model: String,
    ) {
        val field = SprintWorkspaceController::class.java.getDeclaredField("modelCatalogs")
        field.isAccessible = true
        val map = field.get(sprint) as MutableMap<String, AdmittedModelCatalog>
        map[targetProfile] =
            AdmittedModelCatalog(
                ModelCatalogSnapshot(
                    providers = emptyList(),
                    currentProvider = "prov",
                    currentModel = model,
                ),
            ) { true }
    }

    @Test
    fun wave8ChatFacadesExposeZeroRootAccountRuntimeParametersAndNoDeletedOwners() {
        val rootRuntimeClassName = "app.hermes.android.RootAccountRuntime"
        val rootRuntimeClass =
            try {
                Class.forName(rootRuntimeClassName)
            } catch (_: ClassNotFoundException) {
                null
            }
        val facades =
            listOf(
                "app.hermes.android.ChatSplitWorkspaceHostKt",
                "app.hermes.android.ChatTopBarChromeHostKt",
                "app.hermes.android.SplitWorkspaceLayoutKt",
                "app.hermes.android.RootChatSessionChoicesHostKt",
                "app.hermes.android.RootColdStartRestoreHostKt",
                "app.hermes.android.TimelineReadingKt",
                "app.hermes.android.SessionLinkPreviewsKt",
                "app.hermes.android.ConversationToolsKt",
                "app.hermes.android.TranscriptShareKt",
                "app.hermes.android.RootChatReadingAndBannersKt",
                "app.hermes.android.ChatSessionAndHistoryBuildersKt",
                "app.hermes.android.ChatInlineGoalQueueOwnerKt",
                "app.hermes.android.VoiceDraftTargetKt",
                "app.hermes.android.ReferencePickerKt",
                "app.hermes.android.RootChatRecoveryAndSlashHostKt",
                "app.hermes.android.ChatTurnActionsOwnerKt",
                "app.hermes.android.ChatGroupSliceHostKt",
                "app.hermes.android.ChatInlineTasksOwnerKt",
                "app.hermes.android.RootSessionArtifactEffectKt",
                "app.hermes.android.ChatConversationBodyHostKt",
            )
        val deletedMethodNames =
            setOf(
                "SplitSecondaryPaneOwner",
                "KanbanSplitPaneOwner",
                "AnalyticsSplitPaneOwner",
                "RoutinesSplitPaneOwner",
                "SubagentSplitPaneOwner",
                "CronSplitPaneOwner",
                "LibrarySplitPaneOwner",
                "rememberRootChatRewindActions",
                "chatRecoveryActionsOrNull",
            )

        val loadedFacades = facades.map { name -> name to Class.forName(name) }
        for ((name, clazz) in loadedFacades) {
            for (method in clazz.declaredMethods) {
                val forbiddenParam =
                    method.parameterTypes.any { param ->
                        param.name == rootRuntimeClassName || (rootRuntimeClass != null && param == rootRuntimeClass)
                    }
                assertFalse("Method $name#${method.name} must not accept RootAccountRuntime", forbiddenParam)
                assertFalse("Deleted helper ${method.name} must not exist on $name", method.name in deletedMethodNames)
            }
            for (ctor in clazz.declaredConstructors) {
                val forbiddenParam =
                    ctor.parameterTypes.any { param ->
                        param.name == rootRuntimeClassName || (rootRuntimeClass != null && param == rootRuntimeClass)
                    }
                assertFalse("Constructor on $name must not accept RootAccountRuntime", forbiddenParam)
            }
        }

        val rootChatSurfaceMissing =
            try {
                Class.forName("app.hermes.android.RootChatSurfaceHostKt")
                false
            } catch (_: ClassNotFoundException) {
                true
            }
        assertTrue("RootChatSurfaceHostKt must be deleted", rootChatSurfaceMissing)

        val deletedWave9Classes =
            listOf(
                "app.hermes.android.RootChatTopBarAndSplitPanelHostKt",
                "app.hermes.android.ChatSplitTopBarPort",
                "app.hermes.android.ChatTopBarAndSplitChromeState",
                "app.hermes.android.RootChatTopBarActions",
            )
        for (deletedName in deletedWave9Classes) {
            val missing =
                try {
                    Class.forName(deletedName)
                    false
                } catch (_: ClassNotFoundException) {
                    true
                }
            assertTrue("$deletedName must be deleted", missing)
        }

        val coldStartMethods =
            Class
                .forName("app.hermes.android.RootColdStartRestoreHostKt")
                .declaredMethods
                .filter { !it.isSynthetic && (it.modifiers and 0x00000040) == 0 && it.name == "restoreDefaultComposerIfVerified" }
        assertEquals("restoreDefaultComposerIfVerified must have exactly 1 overload", 1, coldStartMethods.size)

        val sessionKeyMethods =
            Class
                .forName("app.hermes.android.RootChatReadingAndBannersKt")
                .declaredMethods
                .filter { !it.isSynthetic && (it.modifiers and 0x00000040) == 0 && it.name == "resolveActiveChatSessionKeys" }
        assertEquals("resolveActiveChatSessionKeys must have exactly 1 overload", 1, sessionKeyMethods.size)
    }

    @Test
    fun resolveChatSessionAuthorityUsesPortForHistoryRuntimeAndNetworkGates() {
        val key = profileSessionKey(profile, "sid-1")
        val matchingFingerprint = TranscriptFingerprint(key, 42L, 3)
        session.appliedHistory = matchingFingerprint
        val runtimeSummary = RuntimeSummary(instanceId = "inst-1", model = "hermes-4")
        val readyPort =
            FakeChatSessionControlPort(
                capabilitySnapshots = mapOf(profile to ProfileCapabilitySnapshot(runtimeSummary = runtimeSummary)),
                fingerprintProvider = { matchingFingerprint },
            )

        val ready =
            resolveChatSessionAuthority(
                port = readyPort,
                session = session,
                currentRoom = null,
                uiAuth = state.authGeneration,
                showVerifiedHistory = true,
            )
        assertTrue(ready.isPrivateAuthority)
        assertTrue(ready.authoritativeHistoryCurrent)
        assertEquals(runtimeSummary, ready.activeChatRuntimeSummary)
        assertEquals(matchingFingerprint, ready.currentHistoryFingerprint)
        assertNull(ready.modelRouteIssue)

        val staleHistoryPort =
            FakeChatSessionControlPort(
                fingerprintProvider = { TranscriptFingerprint(key, 99L, 4) },
            )
        val stale =
            resolveChatSessionAuthority(
                port = staleHistoryPort,
                session = session,
                currentRoom = null,
                uiAuth = state.authGeneration,
                showVerifiedHistory = true,
            )
        assertTrue(stale.isPrivateAuthority)
        assertFalse(stale.authoritativeHistoryCurrent)

        val room = HostedGroupRoom(profile, "room-1", "Team", emptyList(), created = true, updatedAt = 1L)
        val inRoom =
            resolveChatSessionAuthority(
                port = readyPort,
                session = session,
                currentRoom = room,
                uiAuth = state.authGeneration,
                showVerifiedHistory = true,
            )
        assertFalse(inRoom.isPrivateAuthority)
        assertFalse(inRoom.authoritativeHistoryCurrent)

        val offline =
            resolveChatSessionAuthority(
                port = FakeChatSessionControlPort(networkOnline = false),
                session = session,
                currentRoom = null,
                uiAuth = state.authGeneration,
                showVerifiedHistory = true,
            )
        assertEquals(ControlIssue.Offline, offline.modelRouteIssue)

        val restricted =
            resolveChatSessionAuthority(
                port = FakeChatSessionControlPort(networkRestricted = true),
                session = session,
                currentRoom = null,
                uiAuth = state.authGeneration,
                showVerifiedHistory = true,
            )
        assertEquals(ControlIssue.Restricted, restricted.modelRouteIssue)

        val hiddenRuntime =
            resolveChatSessionAuthority(
                port = readyPort,
                session = session,
                currentRoom = null,
                uiAuth = state.authGeneration,
                showVerifiedHistory = false,
                showSessionHistory = false,
            )
        assertNull(hiddenRuntime.activeChatRuntimeSummary)
    }

    @Test
    fun resolveCurrentChatSidebarItemRespectsDirectoryAuthAndRevocation() {
        val qualifiedId = profileSessionKey(profile, "sid-1")
        state.directory =
            SessionDirectory(
                stored =
                    listOf(
                        DirectorySession(
                            sessionId = qualifiedId,
                            aliases = emptySet(),
                            title = "Main Thread",
                            startedAt = 10L,
                            running = false,
                            storedSessionId = qualifiedId,
                        ),
                    ),
            )
        val port = FakeChatTopBarChromePort()
        val editRows = SessionEditRows(state, emptyMap(), emptyList()) { true }
        val target = buildTarget()

        val selected = resolveCurrentChatSidebarItem(target, port, session.accessRevision, editRows)
        assertNotNull(selected)
        assertTrue(selected!!.selected)
        assertEquals("Main Thread", selected.title)

        val staleTarget = buildTarget(capturedAuth = state.authGeneration - 1)
        assertNull(resolveCurrentChatSidebarItem(staleTarget, port, session.accessRevision, editRows))

        val room = HostedGroupRoom(profile, "room-1", "Team", emptyList(), created = true, updatedAt = 1L)
        assertNull(resolveCurrentChatSidebarItem(buildTarget(room = room), port, session.accessRevision, editRows))

        BotProfileStore::class.java
            .getDeclaredMethod("setDirectoryDenied", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(profiles, true)
        assertNull(resolveCurrentChatSidebarItem(target, port, session.accessRevision, editRows))
    }

    @Test
    fun resolveChatTopBarTitleStateUsesPortStatusIdentityAndAttention() {
        val otherSession = state.trackSession("sid-2", "other", fromNativeCreate = true)
        otherSession.storedSessionId = "sid-2"
        val attentionItem =
            CommandCenterItem(
                id = "att-1",
                dedupKey = "att-1",
                source =
                    CommandCenterSource(
                        serverId = "srv",
                        serverLabel = "Server",
                        profile = "other",
                        agentLabel = "Other",
                        sessionId = "sid-2",
                        location = taskAccess.locate(otherSession),
                    ),
                category = CommandCenterCategory.APPROVAL,
                stage = CommandCenterStage.WAITING_INPUT,
                title = "Approval",
            )
        val snapshot = CommandCenterSnapshot(items = listOf(attentionItem))
        val port = FakeChatTopBarChromePort(statusProvider = { _, _ -> SessionDisplayStatus.Thinking })

        val title =
            resolveChatTopBarTitleState(
                target = buildTarget(),
                port = port,
                currentInstanceName = "Primary",
                currentGroupWorking = false,
                compactHeight = true,
                visibleChatTitle = "Hello",
                taskSnapshot = snapshot,
                onOpenBotQuickPanel = null,
            )
        assertEquals("Hello", title.visibleTitle)
        assertEquals("Primary", title.instanceName)
        assertTrue(title.showPrivateBotIdentity)
        assertTrue(title.privateWorking)
        assertEquals(profile, title.botLabel)
        assertEquals(SessionDisplayStatus.Thinking, title.executionStatus)
        assertTrue(title.otherSessionsAttention)
        assertTrue(title.compactHeight)

        val minimalTitle =
            resolveChatTopBarTitleState(
                target = buildTarget(minimal = true),
                port = port,
                currentInstanceName = "Primary",
                currentGroupWorking = false,
                compactHeight = false,
                visibleChatTitle = "Hello",
                taskSnapshot = snapshot,
                onOpenBotQuickPanel = null,
            )
        assertFalse(minimalTitle.showPrivateBotIdentity)
        assertFalse(minimalTitle.otherSessionsAttention)
    }

    @Test
    fun resolveActiveChatLiveMetricsHonorsCatalogFallbackAndNullableDefaultProfile() {
        seedModelCatalog("default", "catalog-default-model")
        seedModelCatalog(profile, "catalog-rose-model")

        val withFallback =
            resolveActiveChatLiveMetrics(
                activeChatProfile = null,
                primaryBot = null,
                activeParamState = null,
                activeContextSummary = null,
                sprint = sprint,
            )
        assertEquals("default", withFallback.activeProfile)
        assertEquals("catalog-default-model", withFallback.model)

        val analyticsWithoutFallback =
            resolveActiveChatLiveMetrics(
                activeChatProfile = null,
                primaryBot = null,
                activeParamState = null,
                activeContextSummary = null,
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertNull(analyticsWithoutFallback.activeProfile)
        assertNull(analyticsWithoutFallback.model)

        val explicit =
            resolveActiveChatLiveMetrics(
                activeChatProfile = profile,
                primaryBot = null,
                activeParamState = SessionParameterState(model = "param-model", reasoningEffort = "high"),
                activeContextSummary = SessionContextSummary(usedTokens = 120L, maxTokens = 1000L, percent = 12),
                sprint = sprint,
                includeCatalogFallback = false,
                defaultProfileFallback = null,
            )
        assertEquals(profile, explicit.activeProfile)
        assertEquals("param-model", explicit.model)
        assertEquals("high", explicit.reasoningEffort)
        assertEquals(120L, explicit.contextUsedTokens)
        assertEquals(1000L, explicit.contextWindowTokens)
    }

    @Test
    fun buildSubagentReaderGuardsAvailabilityAndStaleOrRevokedTargets() {
        val scheduleNavigation = ScheduleNavigation()
        val received = mutableListOf<Pair<ChatPanelMotion?, SubagentReadingRequest>>()
        val request =
            SubagentReadingRequest(
                SubagentBottomRoundEntry(
                    subagentId = "sub-1",
                    childSessionId = "child-1",
                    goal = "Inspect",
                    status = "done",
                ),
            )

        assertNull(
            buildSubagentReader(
                target = buildTarget(),
                availableSplitPanes = setOf(SplitSecondaryPane.KANBAN),
                sidePanel = null,
                activeSplitPane = SplitSecondaryPane.KANBAN,
                scheduleNavigation = scheduleNavigation,
                onOpenSubagentRequest = { panel, req -> received += panel to req },
            ),
        )
        assertNull(
            buildSubagentReader(
                target = buildTarget(minimal = true),
                availableSplitPanes = setOf(SplitSecondaryPane.SUBAGENT),
                sidePanel = null,
                activeSplitPane = SplitSecondaryPane.SUBAGENT,
                scheduleNavigation = scheduleNavigation,
                onOpenSubagentRequest = { panel, req -> received += panel to req },
            ),
        )
        assertNull(
            buildSubagentReader(
                target = buildTarget(),
                availableSplitPanes = setOf(SplitSecondaryPane.SUBAGENT),
                sidePanel = null,
                activeSplitPane = null,
                scheduleNavigation = scheduleNavigation,
                onOpenSubagentRequest = { panel, req -> received += panel to req },
            ),
        )

        val reader =
            buildSubagentReader(
                target = buildTarget(),
                availableSplitPanes = setOf(SplitSecondaryPane.SUBAGENT),
                sidePanel = null,
                activeSplitPane = SplitSecondaryPane.SUBAGENT,
                scheduleNavigation = scheduleNavigation,
                onOpenSubagentRequest = { panel, req -> received += panel to req },
            )
        assertNotNull(reader)
        reader!!.invoke(request)
        assertEquals(1, received.size)
        assertNull(received.single().first)
        assertSame(request, received.single().second)

        session.previewUnavailable = true
        reader.invoke(request)
        assertEquals(1, received.size)

        session.previewUnavailable = false
        refreshRoster(listOf("other"))
        reader.invoke(request)
        assertEquals(1, received.size)
    }
}
