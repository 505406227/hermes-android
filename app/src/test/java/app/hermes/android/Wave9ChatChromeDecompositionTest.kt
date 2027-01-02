package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Resources
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.TextRange
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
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
import java.io.File
import java.lang.reflect.Method
import java.time.Instant
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class Wave9ChatChromeDecompositionTest {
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

    private class TestDevice(
        private val files: File,
        private val cache: File,
        private val xmlResources: Resources = TestXmlResources.resourcesFor(HermesLocale.EN),
    ) : ContextWrapper(null) {
        private val backing = DeliveryPersistenceTest.Device(files)

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = files

        override fun getCacheDir(): File = cache

        override fun getPackageName(): String = "app.hermes.android"

        override fun getResources(): Resources = xmlResources

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences = backing.getSharedPreferences(name, mode)
    }

    private class TestLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)

        override val lifecycle: Lifecycle get() = registry
    }

    private class TestResultRegistryOwner : ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry =
            object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int,
                    contract: ActivityResultContract<I, O>,
                    input: I,
                    options: ActivityOptionsCompat?,
                ) = Unit
            }
    }

    private lateinit var api: Api
    private lateinit var account: String
    private lateinit var device: TestDevice
    private lateinit var prefs: ChatReadingPositionStoreTest.InMemoryReadingPrefs
    private lateinit var profiles: BotProfileStore
    private lateinit var botPreferences: BotProfilePreferences
    private lateinit var state: ChatState
    private lateinit var sprint: SprintWorkspaceController
    private lateinit var wave2: Wave2WorkspaceController
    private lateinit var groups: HostedGroups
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
        account = "w9-chrome-${UUID.randomUUID()}"
        device = TestDevice(temp.newFolder("files-${UUID.randomUUID()}"), temp.newFolder("cache-${UUID.randomUUID()}"))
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
        wave2 =
            Wave2WorkspaceController(
                context = device,
                api = api,
                sprint = sprint,
                accountKey = account,
                scope = state.appScope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = { true },
                directoryGrant = profiles::avatarGrant,
            )
        groups = HostedGroups(device, account) { error("No gateway") }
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
                localSearch = Wave8NoopHistorySearch(),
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

    private fun testApplier(): AbstractApplier<Unit> =
        object : AbstractApplier<Unit>(Unit) {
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

    private fun logicalParamCount(method: Method): Int {
        val params = method.parameterTypes
        val composerIndex = params.indexOfLast { it.name == "androidx.compose.runtime.Composer" }
        return if (composerIndex >= 0) composerIndex else params.size
    }

    private fun portMemberNames(clazz: Class<*>): Set<String> =
        buildSet {
            clazz.methods.forEach { method ->
                val name = method.name
                add(name)
                when {
                    name.startsWith("get") && name.length > 3 ->
                        add(name.removePrefix("get").replaceFirstChar { it.lowercaseChar() })
                    name.startsWith("is") && name.length > 2 ->
                        add(name.removePrefix("is").replaceFirstChar { it.lowercaseChar() })
                    name.startsWith("set") && name.length > 3 ->
                        add(name.removePrefix("set").replaceFirstChar { it.lowercaseChar() })
                }
            }
        }

    private fun findMethods(
        methodName: String,
        candidateClasses: List<String>,
    ): List<Method> =
        candidateClasses.flatMap { className ->
            runCatching { Class.forName(className) }
                .getOrNull()
                ?.declaredMethods
                ?.filter { it.name == methodName }
                .orEmpty()
        }

    private fun testParityRootState(navigation: MobileNavigation): ParityRootState {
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
            onboardingStore = OnboardingStore(device.accountPreferences("onboarding", account), account),
            mobileGrantStore = grantStore,
            mobileCoordinator = MobileExecutionCoordinator(grantStore),
            richEmbedConsentStore = consentStore,
            richEmbedMetadataClient = RichEmbedMetadataClient(consentStore, services = api.services),
            transcriptPlaybackMemory = TranscriptPlaybackMemory(),
            artifactTracker = ArtifactDiscoveryTracker(device, account),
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
            chatStatusBarConfigStore = ChatStatusBarConfigStore(device.accountPreferences("status", account)),
        )
    }

    private fun testSessionNavigation(
        directoryRouter: DirectorySessionRouter,
        revealed: () -> Unit = {},
    ): SessionNavigationCoordinator =
        SessionNavigationCoordinator(
            state = state,
            scope = state.appScope,
            directoryRouter = directoryRouter,
            access =
                object : SessionNavigationAccess {
                    override fun nextRoute(): String? = access.nextRoute()

                    override fun canStartChat(profile: String?): Boolean = access.canChat(profile)

                    override fun canDisplayProfile(profile: String?): Boolean = access.canDisplayProfile(profile)

                    override fun canListSessions(profile: String?): Boolean = access.canListSessions(profile)

                    override fun isSessionDenied(session: SessionState): Boolean = access.isSessionDenied(session)

                    override fun isPhysicalDenied(
                        profile: String?,
                        sessionId: String?,
                    ): Boolean = false

                    override fun crossesForkBoundary(session: SessionState): Boolean = access.crossesForkBoundary(session)
                },
            persistence =
                object : SessionNavigationPersistence {
                    override fun persist(): Boolean = true

                    override fun quarantineForkSession(session: SessionState) = Unit
                },
            groups =
                object : SessionNavigationGroups {
                    override fun bind(
                        draftKey: String,
                        room: HostedGroupRoom,
                    ) = groups.bind(draftKey, room)

                    override fun roomForDraft(draftKey: String): HostedGroupRoom? = groups.roomForDraft(draftKey)
                },
            reading =
                object : SessionNavigationReading {
                    override fun hydrate(
                        session: SessionState,
                        touch: Boolean,
                    ) = Unit

                    override fun touch(session: SessionState) = Unit

                    override fun saveNow(session: SessionState) = Unit

                    override fun enteringRead(entry: ConversationReads.Entry) = Unit
                },
            sync =
                object : SessionNavigationSync {
                    override fun requestHistory(session: SessionState) = Unit

                    override fun watchSubagents(session: SessionState) = Unit

                    override fun observeDirectorySession(session: SessionState) = Unit

                    override suspend fun reconcileObservedCheckpoint(
                        session: SessionState,
                        profile: String,
                        authGen: Int,
                        current: () -> Boolean,
                    ): ObservationReconcileOutcome = ObservationReconcileOutcome.Unconfirmed
                },
            destination =
                object : SessionNavigationDestination {
                    override fun selectBotProfile(profile: String) = Unit

                    override fun setNextProfile(profile: String?) = Unit

                    override fun setRequestedLocation(location: TimelineLocation?) = Unit

                    override fun setBotReturn(returnTo: HermesWorkspace.Settings?) = Unit

                    override fun revealDestinationChat() = revealed()
                },
        )

    private fun testHomeNav(): RootHomeNavigationOwner {
        val navigation = MobileNavigation(HomePage.Chat, account, state.authGeneration)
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
        val accountLibrary =
            AccountLibrary(
                controller = wave2,
                groups = groups,
                current = { state.logged },
                canDisplay = access::canDisplayProfile,
                denied = taskAccess::sessionHidden,
                aliases = access::sessionAliases,
            )
        return RootHomeNavigationOwner(
            state = state,
            navigation = navigation,
            scheduleNavigation = ScheduleNavigation(),
            searchState = RootSearchNavigationState(state, LocalSessionSearch.forTesting(owner = account)),
            parity = testParityRootState(navigation),
            taskAccess = taskAccess,
            accountLibrary = accountLibrary,
            botPreferences = botPreferences,
            wave2 = wave2,
            sessionNavigation = testSessionNavigation(directoryRouter),
            access = access,
            drawer = DrawerState(DrawerValue.Closed),
            inboxState =
                RootResultAndInboxState(
                    ownerAuthGeneration = state.authGeneration,
                    currentAuthGeneration = { state.authGeneration },
                ),
            scope = state.appScope,
            leaveFork = {},
            switchTo = {},
            revealDestinationChat = {},
            notifyKanbanIssue = {},
        )
    }

    private fun testInputTaskPort(attachmentIntake: AttachmentIntake): ChatInputTaskPort =
        object : ChatInputTaskPort {
            override val api: Api = this@Wave9ChatChromeDecompositionTest.api
            override val accountKey: String = this@Wave9ChatChromeDecompositionTest.account
            override val dashboardAccount: DashboardAccount? = null
            override val state: ChatState = this@Wave9ChatChromeDecompositionTest.state
            override val prefs: SharedPreferences = this@Wave9ChatChromeDecompositionTest.prefs
            override val scope: CoroutineScope = this@Wave9ChatChromeDecompositionTest.state.appScope
            override val profiles: BotProfileStore = this@Wave9ChatChromeDecompositionTest.profiles
            override val groups: HostedGroups = this@Wave9ChatChromeDecompositionTest.groups
            override val workgroupStore: WorkgroupDraftStore = WorkgroupDraftStore(device, account)
            override val attachmentStore: ComposerAttachmentStore = ComposerAttachmentStore(device)
            override val attachmentIntake: AttachmentIntake = attachmentIntake
            override val sprint: SprintWorkspaceController = this@Wave9ChatChromeDecompositionTest.sprint
            override val wave2: Wave2WorkspaceController = this@Wave9ChatChromeDecompositionTest.wave2
            override val taskAccess: TaskAccess = this@Wave9ChatChromeDecompositionTest.taskAccess
            override val chatContracts: Map<String, NativeChatContract> =
                mapOf(profile to NativeChatContract.SessionAuthority)
            override val referenceAccess: ReferenceAccess =
                ReferenceAccess(api, taskAccess) { emptyList() }
            override val foregroundReplies: ForegroundVoiceReplies =
                ForegroundVoiceReplies(account, state.appScope) { _, _, _ -> }
            override val artifactReconciler: SessionArtifactReconciler =
                SessionArtifactReconciler(wave2.libraryIndex, wave2.confirmedDeliveries)
            override val historyLoader: SessionHistoryLoader = this@Wave9ChatChromeDecompositionTest.historyLoader
            override val observationCoordinator: SessionObservationCoordinator =
                SessionObservationCoordinator(
                    readStoredReceipt = { _, _, _, _ -> error("No receipt reads") },
                    onClearedStaleObserved = { _, _ -> },
                    onTerminalObserved = { _, _, _ -> },
                    onUnauthorized = {},
                )
            override val markers: MessageReadState = MessageReadState(prefs, account)

            override fun runningInput(): RunningInput = botPreferences.runningInput()

            override fun inputHistoryFor(session: SessionState): ComposerHistory? = null

            override fun notifyDirectoryChanged(profile: String?) = Unit

            override fun onUnauthorized(authGeneration: Int) = Unit
        }

    private fun testForkCoordinator(): RootForkAndInquiryCoordinator =
        RootForkAndInquiryCoordinator(
            createForkAction = { _, _, _ -> },
            startForkAction = { _, _ -> },
            showForkComparisonAction = {},
            canPrepareInquiryAction = { _, _ -> false },
            openScheduledInquiryAction = { _, _, _ -> false },
            insertConfirmedInquiryAction = { _, _ -> },
        )

    private fun testProjectOpening(): ProjectOpening =
        ProjectOpening(
            project =
                ProjectRecord(
                    profile = profile,
                    id = "proj-1",
                    slug = "proj",
                    createdAt = 1L,
                    fields = ProjectFields(name = "Project"),
                    archived = false,
                    folders = emptyList(),
                ),
            folder = null,
            grant = 1L,
            authentication = 1L,
        )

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

    @Test
    fun narrowPortsEnforceIsolationAndHostParameterCaps() {
        val deletedHostMissing =
            try {
                Class.forName("app.hermes.android.RootChatTopBarAndSplitPanelHostKt")
                false
            } catch (_: ClassNotFoundException) {
                true
            }
        assertTrue("RootChatTopBarAndSplitPanelHostKt should be deleted", deletedHostMissing)

        val controlMembers = portMemberNames(Class.forName("app.hermes.android.ChatSessionControlPort"))
        setOf(
            "accountKey",
            "dashboardAccount",
            "groups",
            "wave2",
            "organization",
            "accountLibrary",
            "scheduledDrafts",
            "cronClientKey",
            "directoryIdentityIndex",
            "displayStatus",
            "loadHistoryPage",
            "refreshLibraryDirectory",
            "workspaceCacheFor",
            "createCronClient",
            "loadMultiBotCron",
        ).forEach { forbidden ->
            assertFalse("ChatSessionControlPort must not expose $forbidden", forbidden in controlMembers)
        }
        assertTrue("hermesFeatures" in controlMembers)

        val splitMembers = portMemberNames(Class.forName("app.hermes.android.ChatSplitWorkspacePort"))
        setOf(
            "organization",
            "dashboardAccount",
            "displayStatus",
            "directoryIdentityIndex",
            "hermesFeatures",
            "capabilitySnapshots",
            "networkOnline",
            "networkRestricted",
            "networkRevision",
            "refreshCapabilities",
            "requestSessionHistory",
            "notifyDirectoryChanged",
            "historyFingerprint",
        ).forEach { forbidden ->
            assertFalse("ChatSplitWorkspacePort must not expose $forbidden", forbidden in splitMembers)
        }

        val topBarMembers = portMemberNames(Class.forName("app.hermes.android.ChatTopBarChromePort"))
        setOf(
            "accountKey",
            "wave2",
            "accountLibrary",
            "scheduledDrafts",
            "cronClientKey",
            "hermesFeatures",
            "loadHistoryPage",
            "refreshLibraryDirectory",
            "workspaceCacheFor",
            "createCronClient",
            "loadMultiBotCron",
            "networkOnline",
            "networkRestricted",
            "networkRevision",
            "capabilitySnapshots",
            "refreshCapabilities",
            "requestSessionHistory",
            "notifyDirectoryChanged",
            "historyFingerprint",
        ).forEach { forbidden ->
            assertFalse("ChatTopBarChromePort must not expose $forbidden", forbidden in topBarMembers)
        }

        val capChecks =
            listOf(
                "rememberRootActiveChatPrep" to listOf("app.hermes.android.ActiveChatSessionTargetKt"),
                "ChatSplitWorkspaceHost" to listOf("app.hermes.android.ChatSplitWorkspaceHostKt"),
                "rememberChatBubbleAction" to listOf("app.hermes.android.SessionBubbleKt"),
                "ChatTopBarChromeHost" to listOf("app.hermes.android.ChatTopBarChromeHostKt"),
            )
        capChecks.forEach { (methodName, classes) ->
            val methods = findMethods(methodName, classes)
            assertTrue("Expected $methodName in $classes", methods.isNotEmpty())
            methods.forEach { method ->
                val count = logicalParamCount(method)
                assertTrue("$methodName logical param count $count exceeds cap 15", count <= 15)
            }
        }

        val choicesMethods =
            findMethods("rememberRootChatSessionChoicesHost", listOf("app.hermes.android.RootChatSessionChoicesHostKt"))
        assertTrue(choicesMethods.isNotEmpty())
        choicesMethods.forEach { method ->
            val paramNames = method.parameterTypes.map { it.name }
            assertTrue("app.hermes.android.ChatSessionControlPort" in paramNames)
            assertFalse("app.hermes.android.ChatSplitTopBarPort" in paramNames)
        }

        val splitAvailabilityMethods =
            findMethods("rememberSplitWorkspaceAvailability", listOf("app.hermes.android.SplitWorkspaceLayoutKt"))
        assertTrue(splitAvailabilityMethods.isNotEmpty())
        splitAvailabilityMethods.forEach { method ->
            val paramNames = method.parameterTypes.map { it.name }
            assertTrue("app.hermes.android.ChatSplitWorkspacePort" in paramNames)
            assertFalse("app.hermes.android.ChatSplitTopBarPort" in paramNames)
        }
    }

    @Test
    fun rememberChatDraftTargetsStaysStableAcrossChildSessionDeliveryHostDeniedToggle() =
        runTest {
            var recomposer: Recomposer? = null
            var surface: Composition? = null
            try {
                val recomposerLocal = Recomposer(coroutineContext)
                recomposer = recomposerLocal
                val surfaceLocal = Composition(testApplier(), recomposerLocal)
                surface = surfaceLocal
                val lifecycleOwner =
                    TestLifecycleOwner().apply {
                        registry.currentState = Lifecycle.State.RESUMED
                    }
                val registryOwner = TestResultRegistryOwner()
                val attachmentIntake = AttachmentIntake(state, ComposerAttachmentStore(device)) { _, _ -> true }
                val inputPort = testInputTaskPort(attachmentIntake)
                val homeNav = testHomeNav()
                val turnCommands = createWave8TestTurnCommands(state, prefs, account, historyLoader)
                val target = buildTarget()

                val observed = mutableListOf<ChatDraftTargets>()
                var allowedRenders = 0
                var deniedRenders = 0

                fun compose(isDenied: Boolean) {
                    surfaceLocal.setContent {
                        CompositionLocalProvider(
                            LocalContext provides device,
                            LocalLocalizedContext provides device,
                            LocalResources provides device.resources,
                            LocalLifecycleOwner provides lifecycleOwner,
                            LocalActivityResultRegistryOwner provides registryOwner,
                            LocalHermesLocale provides HermesLocale.EN,
                        ) {
                            observed +=
                                rememberChatDraftTargets(
                                    target = target,
                                    port = inputPort,
                                    homeNav = homeNav,
                                    lifecycle = lifecycleOwner.lifecycle,
                                    turnCommands = turnCommands,
                                )
                            SessionDeliveryHost(
                                session = session,
                                room = null,
                                isDenied = isDenied,
                                deniedContent = { deniedRenders++ },
                            ) {
                                allowedRenders++
                            }
                        }
                    }
                }

                compose(isDenied = false)
                Snapshot.sendApplyNotifications()
                compose(isDenied = true)
                Snapshot.sendApplyNotifications()
                compose(isDenied = false)
                Snapshot.sendApplyNotifications()

                assertEquals(3, observed.size)
                assertEquals(2, allowedRenders)
                assertEquals(1, deniedRenders)

                val first = observed[0]
                val duringDenied = observed[1]
                val restored = observed[2]
                assertNotNull(first.referenceControls)
                assertSame(first, duringDenied)
                assertSame(duringDenied, restored)
                assertSame(first.destination, duringDenied.destination)
                assertSame(duringDenied.destination, restored.destination)
                assertSame(first.referenceControls, duringDenied.referenceControls)
                assertSame(duringDenied.referenceControls, restored.referenceControls)
                assertEquals(first.voiceAction?.sendFinal, duringDenied.voiceAction?.sendFinal)
                assertEquals(duringDenied.voiceAction?.sendFinal, restored.voiceAction?.sendFinal)
            } finally {
                surface?.dispose()
                recomposer?.cancel()
            }
        }

    @Test
    fun splitScreenGuardsRejectSameComposerBotSwitchRoomBindRevisionMinimalPageAndRevocation() {
        val room = HostedGroupRoom(profile, "room-1", "Team", emptyList(), created = true, updatedAt = 1L)
        val controlRoute = taskAccess.routeEpoch
        val controlTarget = taskAccess.locate(session)
        val target = buildTarget()
        val navChat = MobileNavigation(HomePage.Chat, account, state.authGeneration)
        val navMessages = MobileNavigation(HomePage.Messages, account, state.authGeneration)

        botPreferences.setUsageMode(UsageMode.Standard)
        assertTrue(
            canAcceptPanelContextCompact(
                target = target,
                groups = groups,
                taskAccess = taskAccess,
                controlRoute = controlRoute,
                controlTarget = controlTarget,
                botPreferences = botPreferences,
                navigation = navChat,
                sprint = sprint,
            ),
        )
        botPreferences.setUsageMode(UsageMode.Minimal)
        assertFalse(
            canAcceptPanelContextCompact(
                target = target,
                groups = groups,
                taskAccess = taskAccess,
                controlRoute = controlRoute,
                controlTarget = controlTarget,
                botPreferences = botPreferences,
                navigation = navChat,
                sprint = sprint,
            ),
        )
        botPreferences.setUsageMode(UsageMode.Standard)
        assertFalse(
            canAcceptPanelContextCompact(
                target = target,
                groups = groups,
                taskAccess = taskAccess,
                controlRoute = controlRoute,
                controlTarget = controlTarget,
                botPreferences = botPreferences,
                navigation = navMessages,
                sprint = sprint,
            ),
        )
        val navWithWorkspace =
            MobileNavigation(HomePage.Chat, account, state.authGeneration).apply {
                workspace = HermesWorkspace.Settings(profile = profile)
            }
        assertFalse(
            canAcceptPanelContextCompact(
                target = target,
                groups = groups,
                taskAccess = taskAccess,
                controlRoute = controlRoute,
                controlTarget = controlTarget,
                botPreferences = botPreferences,
                navigation = navWithWorkspace,
                sprint = sprint,
            ),
        )
        assertFalse(
            canAcceptPanelContextCompact(
                target = buildTarget(room = room),
                groups = groups,
                taskAccess = taskAccess,
                controlRoute = controlRoute,
                controlTarget = controlTarget,
                botPreferences = botPreferences,
                navigation = navChat,
                sprint = sprint,
            ),
        )

        val scheduleNavigation = ScheduleNavigation()
        val openedRequests = mutableListOf<SubagentReadingRequest>()
        val request =
            SubagentReadingRequest(
                SubagentBottomRoundEntry(
                    subagentId = "sub-1",
                    childSessionId = "child-1",
                    goal = "Check",
                    status = "done",
                ),
            )
        assertNull(
            buildSubagentReader(
                target = buildTarget(minimal = true),
                availableSplitPanes = setOf(SplitSecondaryPane.SUBAGENT),
                sidePanel = null,
                activeSplitPane = SplitSecondaryPane.SUBAGENT,
                scheduleNavigation = scheduleNavigation,
                onOpenSubagentRequest = { _, req -> openedRequests += req },
            ),
        )
        val reader =
            requireNotNull(
                buildSubagentReader(
                    target = target,
                    availableSplitPanes = setOf(SplitSecondaryPane.SUBAGENT),
                    sidePanel = null,
                    activeSplitPane = SplitSecondaryPane.SUBAGENT,
                    scheduleNavigation = scheduleNavigation,
                    onOpenSubagentRequest = { _, req -> openedRequests += req },
                ),
            )
        reader(request)
        assertEquals(1, openedRequests.size)

        // Same-composer bot switch rejects both compact and subagent reader.
        session.botProfile = "other"
        assertFalse(
            canAcceptPanelContextCompact(
                target = target,
                groups = groups,
                taskAccess = taskAccess,
                controlRoute = controlRoute,
                controlTarget = controlTarget,
                botPreferences = botPreferences,
                navigation = navChat,
                sprint = sprint,
            ),
        )
        reader(request)
        assertEquals(1, openedRequests.size)
        session.botProfile = profile

        // Room bind rejects both compact and subagent reader.
        session.hostedRoomKey = room.key
        groups.bind(room.key, room)
        assertFalse(
            canAcceptPanelContextCompact(
                target = target,
                groups = groups,
                taskAccess = taskAccess,
                controlRoute = controlRoute,
                controlTarget = controlTarget,
                botPreferences = botPreferences,
                navigation = navChat,
                sprint = sprint,
            ),
        )
        reader(request)
        assertEquals(1, openedRequests.size)
        session.hostedRoomKey = null
        groups.close()
        groups = HostedGroups(device, account) { error("No gateway") }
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
        val cleanTarget = buildTarget()
        val cleanReader =
            requireNotNull(
                buildSubagentReader(
                    target = cleanTarget,
                    availableSplitPanes = setOf(SplitSecondaryPane.SUBAGENT),
                    sidePanel = null,
                    activeSplitPane = SplitSecondaryPane.SUBAGENT,
                    scheduleNavigation = scheduleNavigation,
                    onOpenSubagentRequest = { _, req -> openedRequests += req },
                ),
            )

        // accessRevision bump rejects both compact and subagent reader.
        session.holdForAccessLoss()
        assertFalse(
            canAcceptPanelContextCompact(
                target = cleanTarget,
                groups = groups,
                taskAccess = taskAccess,
                controlRoute = controlRoute,
                controlTarget = taskAccess.locate(session),
                botPreferences = botPreferences,
                navigation = navChat,
                sprint = sprint,
            ),
        )
        cleanReader(request)
        assertEquals(1, openedRequests.size)

        // Revoked profile permissions reject both compact and subagent reader.
        val revisedTarget = buildTarget()
        val revisedReader =
            requireNotNull(
                buildSubagentReader(
                    target = revisedTarget,
                    availableSplitPanes = setOf(SplitSecondaryPane.SUBAGENT),
                    sidePanel = null,
                    activeSplitPane = SplitSecondaryPane.SUBAGENT,
                    scheduleNavigation = scheduleNavigation,
                    onOpenSubagentRequest = { _, req -> openedRequests += req },
                ),
            )
        refreshRoster(listOf("other"))
        assertFalse(
            canAcceptPanelContextCompact(
                target = revisedTarget,
                groups = groups,
                taskAccess = taskAccess,
                controlRoute = controlRoute,
                controlTarget = taskAccess.locate(session),
                botPreferences = botPreferences,
                navigation = navChat,
                sprint = sprint,
            ),
        )
        revisedReader(request)
        assertEquals(1, openedRequests.size)
    }

    @Test
    fun floatingBubbleGateAndDeliveryEnforceSessionSwitchAuthAccountRevokeRoomAndLiveSteerGuards() =
        runTest {
            val storageScope = AccountStorageScope.forAccount(api.origin, requireNotNull(api.identity))
            val accountA = DashboardAccount(api, storageScope, "acct-a")
            val accountB = DashboardAccount(api, storageScope, "acct-b")
            val room = HostedGroupRoom(profile, "room-1", "Team", emptyList(), created = true, updatedAt = 1L)
            val otherSession = state.trackSession("sid-2", profile, fromNativeCreate = true)
            val target = buildTarget()

            assertTrue(
                isChatBubbleAllowed(
                    target = target,
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            // Switching active session keeps the bubble allowed for the captured conversation.
            state.currentKey = otherSession.key
            assertTrue(
                isChatBubbleAllowed(
                    target = target,
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )

            // Fails on auth drift, account mismatch, room bind, projectStart, pendingInquiry, and revocation.
            state.authGeneration += 1
            assertFalse(
                isChatBubbleAllowed(
                    target = target,
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            state.authGeneration -= 1

            assertFalse(
                isChatBubbleAllowed(
                    target = target,
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountB,
                    expectedDashboardAccount = accountA,
                ),
            )

            session.hostedRoomKey = room.key
            groups.bind(room.key, room)
            assertFalse(
                isChatBubbleAllowed(
                    target = target,
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            session.hostedRoomKey = null

            state.composer.botProfile = profile
            val composerTarget = buildTarget(session = state.composer)
            assertTrue(
                isChatBubbleAllowed(
                    target = composerTarget,
                    candidate = state.composer,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            groups.bind(state.composer.composerSlot, room)
            assertFalse(
                isChatBubbleAllowed(
                    target = composerTarget,
                    candidate = state.composer,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            groups.close()
            groups = HostedGroups(device, account) { error("No gateway") }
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
            val cleanTarget = buildTarget()

            // Minimal mode, mismatched session identity, bot switch, and holdForAccessLoss() are rejected.
            val bubbleTarget = BubbleTarget(session)
            assertTrue(bubbleTarget.matches(session))
            assertFalse(
                isChatBubbleAllowed(
                    target = buildTarget(minimal = true),
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            assertFalse(
                isChatBubbleAllowed(
                    target = cleanTarget,
                    candidate = otherSession,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            session.botProfile = "other"
            assertFalse(
                isChatBubbleAllowed(
                    target = cleanTarget,
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            session.botProfile = profile

            session.projectStart = testProjectOpening()
            assertFalse(
                isChatBubbleAllowed(
                    target = cleanTarget,
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            session.projectStart = null

            session.pendingInquiry =
                ScheduledInquiry(
                    profile = profile,
                    jobId = "job-1",
                    session = "sid-1",
                    execution = null,
                    started = Instant.EPOCH,
                    ended = Instant.EPOCH,
                    message = "Check",
                )
            assertFalse(
                isChatBubbleAllowed(
                    target = cleanTarget,
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            session.pendingInquiry = null

            refreshRoster(listOf("other"))
            assertFalse(
                isChatBubbleAllowed(
                    target = cleanTarget,
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )

            // Restore authorized state for holdForAccessLoss() and deliverChatBubbleText checks.
            refreshRoster(listOf(profile, "other"))
            state.currentKey = session.key
            val commands =
                createWave8TestTurnCommands(
                    state = state,
                    prefs = prefs,
                    accountKey = account,
                    historyLoader = historyLoader,
                    chatContract = { NativeChatContract.PlainDesktop },
                )
            val preLossTarget = buildTarget()
            session.holdForAccessLoss()
            assertFalse(bubbleTarget.matches(session))
            assertFalse(
                isChatBubbleAllowed(
                    target = preLossTarget,
                    candidate = session,
                    groups = groups,
                    currentDashboardAccount = accountA,
                    expectedDashboardAccount = accountA,
                ),
            )
            assertFalse(
                deliverChatBubbleText(
                    target = preLossTarget,
                    state = state,
                    session = session,
                    text = "stale rev send",
                    preference = RunningInput.Queue,
                    turnCommands = commands,
                ),
            )

            val freshTarget = buildTarget()
            val wire =
                AuthoritySocketFixture(
                    owner = NativeUploadOwner(account, profile),
                    target = RunningTarget(profile, "sid-1", "epoch", NativeAdmission("turn", 4)),
                ) { _, _ -> JSONObject().put("status", "queued") }
            val conn = wire.attach()
            try {
                assertFalse(
                    deliverChatBubbleText(
                        target = freshTarget,
                        state = state,
                        session = session,
                        text = "   ",
                        preference = RunningInput.Queue,
                        turnCommands = commands,
                    ),
                )
                assertFalse(
                    deliverChatBubbleText(
                        target = buildTarget(minimal = true),
                        state = state,
                        session = session,
                        text = "minimal blocked",
                        preference = RunningInput.Queue,
                        turnCommands = commands,
                    ),
                )
                session.hostedRoomKey = room.key
                assertFalse(
                    deliverChatBubbleText(
                        target = freshTarget,
                        state = state,
                        session = session,
                        text = "room blocked",
                        preference = RunningInput.Queue,
                        turnCommands = commands,
                    ),
                )
                session.hostedRoomKey = null

                // Idle send routes through full deliverChatBubbleText -> turnCommands.sendPlainText without touching draft.
                session.input = "keep draft"
                val dispatched =
                    deliverChatBubbleText(
                        target = freshTarget,
                        state = state,
                        session = session,
                        text = "follow up",
                        preference = RunningInput.Queue,
                        turnCommands = commands,
                    )
                assertTrue(dispatched)
                assertEquals("keep draft", session.input)
                assertTrue(session.messages.any { it.role == "user" && it.plainText == "follow up" } || session.live != null)
                session.live = null
                session.nativePending = null
            } finally {
                conn.close()
            }
        }

    @Test
    fun bubbleEntryDenialRejectsRevokedProfileWithoutFramesOrQueue() =
        runTest {
            val commands =
                createWave8TestTurnCommands(
                    state = state,
                    prefs = prefs,
                    accountKey = account,
                    historyLoader = historyLoader,
                    chatContract = { NativeChatContract.PlainDesktop },
                )
            val freshTarget = buildTarget()
            val wire =
                AuthoritySocketFixture(
                    owner = NativeUploadOwner(account, profile),
                    target = RunningTarget(profile, "sid-1", "epoch", NativeAdmission("turn", 4)),
                ) { _, _ -> JSONObject().put("status", "queued") }
            val conn = wire.attach()
            try {
                val stream =
                    NativeTurnStream(NativeCheckpoint(epoch = "epoch", admissionId = "turn")).apply {
                        connection = conn
                        bind("turn", 4L)
                    }
                session.live = LiveTurn().apply { native = stream }
                refreshRoster(listOf("other"))
                wire.frames.clear()
                val steerBlocked =
                    deliverChatBubbleText(
                        target = freshTarget,
                        state = state,
                        session = session,
                        text = "entry revoked steer",
                        preference = RunningInput.Interject,
                        turnCommands = commands,
                    )
                assertFalse(steerBlocked)
                assertTrue(wire.frames.isEmpty())
                assertTrue(session.queue.entries.isEmpty())
            } finally {
                conn.close()
            }
        }

    @Test
    fun bubblePostEntryRevocationStopsSteerReportsAccessAndPausesQueue() =
        runTest {
            val storageScope = AccountStorageScope.forAccount(api.origin, requireNotNull(api.identity))
            val accountA = DashboardAccount(api, storageScope, "acct-a")
            val hookTarget = buildTarget()
            val hookWire =
                AuthoritySocketFixture(
                    owner = NativeUploadOwner(account, profile),
                    target = RunningTarget(profile, "sid-1", "epoch", NativeAdmission("turn", 4)),
                ) { _, _ -> JSONObject().put("status", "queued") }
            val hookConn = hookWire.attach()
            try {
                val stream =
                    NativeTurnStream(NativeCheckpoint(epoch = "epoch", admissionId = "turn")).apply {
                        connection = hookConn
                        bind("turn", 4L)
                    }
                session.live = LiveTurn().apply { native = stream }
                assertTrue(
                    isChatBubbleAllowed(
                        target = hookTarget,
                        candidate = session,
                        groups = groups,
                        currentDashboardAccount = accountA,
                        expectedDashboardAccount = accountA,
                    ),
                )
                assertEquals(ComposerAction.Interject, session.bubbleAction(RunningInput.Interject))
                hookWire.frames.clear()
                // Revoke right after entry passes inside deliverBubbleText's steer hook.
                deliverBubbleText(
                    session = session,
                    text = "post-entry hook revoke",
                    preference = RunningInput.Interject,
                    steer = { turn, card ->
                        refreshRoster(listOf("other"))
                        steerPrompt(
                            state = state,
                            session = session,
                            turn = turn,
                            raw = "post-entry hook revoke",
                            cardId = card,
                            allowSend = {
                                hookTarget.canChatNow(session.botProfile) && !hookTarget.isDeniedNow(session)
                            },
                        )
                    },
                    start = { error("Should route to steer, not start") },
                )
                assertTrue(hookWire.methods.none { it == "session.steer" })
                assertTrue(hookWire.frames.isEmpty())
                assertTrue(session.queue.paused)
                assertEquals(1, session.queue.entries.size)
                assertTrue(session.feedback.hasIssue(SessionIssue.Access))
            } finally {
                hookConn.close()
            }

            // Suspended post-stage steerPrompt revocation using StandardTestDispatcher.
            refreshRoster(listOf(profile, "other"))
            val standard = StandardTestDispatcher()
            Dispatchers.setMain(standard)
            val deferredState = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
            val deferredWire =
                AuthoritySocketFixture(
                    owner = NativeUploadOwner(account, profile),
                    target = RunningTarget(profile, "sid-deferred", "epoch", NativeAdmission("turn-d", 4)),
                ) { _, _ -> JSONObject().put("status", "queued") }
            val deferredConn = deferredWire.attach()
            try {
                val deferredSession = deferredState.trackSession("sid-deferred", profile, fromNativeCreate = true)
                deferredSession.storedSessionId = "sid-deferred"
                deferredState.currentKey = deferredSession.key
                val deferredTarget =
                    ActiveChatSessionTarget(
                        state = deferredState,
                        session = deferredSession,
                        capturedAuth = deferredState.authGeneration,
                        profile = profile,
                        room = null,
                        minimal = false,
                        showVerifiedHistory = true,
                        showSessionHistory = true,
                        isPrivateAuthority = true,
                        access = access,
                        crossesForkBoundary = historyLoader::crossesForkBoundary,
                    )
                val deferredStream =
                    NativeTurnStream(NativeCheckpoint(epoch = "epoch", admissionId = "turn-d")).apply {
                        connection = deferredConn
                        bind("turn-d", 4L)
                    }
                deferredSession.live = LiveTurn().apply { native = deferredStream }
                deferredWire.frames.clear()
                val staged =
                    deliverBubbleText(
                        session = deferredSession,
                        text = "post-stage revoke",
                        preference = RunningInput.Interject,
                        steer = { turn, card ->
                            steerPrompt(
                                state = deferredState,
                                session = deferredSession,
                                turn = turn,
                                raw = "post-stage revoke",
                                cardId = card,
                                allowSend = {
                                    deferredTarget.canChatNow(deferredSession.botProfile) &&
                                        !deferredTarget.isDeniedNow(deferredSession)
                                },
                            )
                        },
                        start = { error("Should route to steer, not start") },
                    )
                assertTrue(staged)
                assertNotNull(deferredSession.queue.steering)
                refreshRoster(listOf("other"))
                standard.scheduler.runCurrent()
                assertTrue(deferredWire.methods.none { it == "session.steer" })
                assertTrue(deferredWire.frames.isEmpty())
                assertTrue(deferredSession.queue.paused)
                assertNull(deferredSession.queue.steering)
                assertEquals(1, deferredSession.queue.entries.size)
                assertEquals("任务或网络已变化。原文已保留。", deferredSession.queueNotice)
            } finally {
                deferredConn.close()
                deferredState.appScope.cancel()
                Dispatchers.setMain(Dispatchers.Unconfined)
            }
        }

    @Test
    fun guardedRetryHistoryBlocksReboundSidWhileAllowingSameTargetAndRevokedScrub() {
        val retried = mutableListOf<SessionState>()
        val target = buildTarget()
        val retry =
            buildGuardedRetryHistoryAction(
                target = target,
                taskAccess = taskAccess,
                onRetryHistory = { retried += it },
            )
        val otherSession = state.trackSession("sid-other", profile, fromNativeCreate = true)

        // Legal same-target retry succeeds.
        retry(session)
        assertEquals(1, retried.size)
        assertSame(session, retried.single())

        // Different SessionState instance is rejected.
        retry(otherSession)
        assertEquals(1, retried.size)

        // Rebound sessionId while authorized must not pull history for the new SID.
        session.sessionId = "sid-2"
        retry(session)
        assertEquals(1, retried.size)
        session.sessionId = "sid-1"

        // Rebound storedSessionId while authorized must not pull history for the new SID.
        session.storedSessionId = "sid-stored-2"
        retry(session)
        assertEquals(1, retried.size)
        session.storedSessionId = "sid-1"

        // Revoked profile on exact original SID stays allowed for history scrub.
        refreshRoster(listOf("other"))
        retry(session)
        assertEquals(2, retried.size)

        // Revoked profile after rebinding sessionId or storedSessionId is blocked.
        session.sessionId = "sid-2"
        retry(session)
        assertEquals(2, retried.size)
        session.sessionId = "sid-1"
        session.storedSessionId = "sid-stored-2"
        retry(session)
        assertEquals(2, retried.size)
        session.storedSessionId = "sid-1"

        // Auth generation drift blocks even revoked scrub.
        state.authGeneration += 1
        retry(session)
        assertEquals(2, retried.size)
        state.authGeneration -= 1

        // Target composed without a valid TaskLocation never invokes retry.
        val draftSession = state.trackSession("sid-draft", null, fromNativeCreate = true)
        val draftTarget = buildTarget(session = draftSession, profile = null)
        val draftRetry =
            buildGuardedRetryHistoryAction(
                target = draftTarget,
                taskAccess = taskAccess,
                onRetryHistory = { retried += it },
            )
        draftRetry(draftSession)
        assertEquals(2, retried.size)
    }

    @Test
    fun buildRetryHistoryActionBlocksReboundStoredSidAndAllowsRevokedScrubOnOriginalSid() {
        val retried = mutableListOf<SessionState>()
        val target = buildTarget()
        val retryAction =
            buildRetryHistoryAction(
                target = target,
                taskAccess = taskAccess,
                onRetryHistory = { retried += it },
            )

        // Legal same-target retry succeeds.
        retryAction()
        assertEquals(1, retried.size)
        assertSame(session, retried.single())

        // Mutating storedSessionId on the same SessionState object blocks retry while authorized.
        session.storedSessionId = "sid-stored-rebound"
        retryAction()
        assertEquals(1, retried.size)
        session.storedSessionId = "sid-1"

        // Revoked profile on exact original SID runs revokedScrub.
        refreshRoster(listOf("other"))
        retryAction()
        assertEquals(2, retried.size)
        assertSame(session, retried.last())

        // Revoked profile after storedSessionId mutation is blocked.
        session.storedSessionId = "sid-stored-rebound"
        retryAction()
        assertEquals(2, retried.size)
    }

    @Test
    fun homeNavAllowsShellShortcutsTracksLiveSessionCompositionAndIsShellCovered() {
        val homeNav = testHomeNav()
        val sessionA = session
        val sessionB = state.trackSession("sid-ime-b", profile, fromNativeCreate = true)
        state.currentKey = sessionA.key
        setImeComposition(sessionB, "nihao", 0, 3)

        val allow: () -> Boolean = { homeNav.allowsShellShortcuts(hasPendingReview = false) }
        assertTrue(allow())
        state.currentKey = sessionB.key
        assertFalse(allow())
        assertTrue(homeNav.isShellCovered(overlayOpen = true))
        assertFalse(homeNav.isShellCovered(overlayOpen = false))

        // Reverse direction: capture while A is composing, switch to idle B.
        setImeComposition(sessionA, "abc", 0, 2)
        state.currentKey = sessionA.key
        assertFalse(allow())
        state.currentKey = sessionB.key
        sessionB.composerEditor.edit { replace(0, length, "done") }
        assertTrue(allow())
        assertFalse(homeNav.allowsShellShortcuts(hasPendingReview = true))
    }

    @Test
    fun workgroupMeetingControllerRejectsAuthDriftAndOwnerReportsPendingOverlay() {
        val groupState = GroupAndWorkgroupState(sheets = GroupSheetVisibilityState(authGeneration = state.authGeneration))
        val workgroupStore = WorkgroupDraftStore(device, account)
        val meetingController =
            WorkgroupMeetingController(
                groupState = groupState,
                workgroupStore = workgroupStore,
                groups = groups,
                appState = state,
                canDisplayProfile = access::canDisplayProfile,
                openGroup = {},
                revealDestinationChat = {},
                persist = {},
            )
        val memberApprovalState = GroupMemberApprovalState()
        val owner =
            RootGroupWorkgroupOwner(
                groupState = groupState,
                showMeeting = { _, _ -> },
                openMemberApproval = {},
                hasPendingOverlay = { groupState.hasPendingOverlay || memberApprovalState.memberId != null },
                meetingController = meetingController,
                memberApprovalState = memberApprovalState,
            )
        assertFalse(owner.hasPendingOverlay())

        val origin = WorkgroupOrigin("manual:s1", profile)
        assertNotNull(meetingController.showMeeting(origin, null, session.composerSlot))
        assertTrue(owner.hasPendingOverlay())

        state.authGeneration += 1
        assertNull(meetingController.showMeeting(origin, null, session.composerSlot))
        state.authGeneration -= 1
        state.logged = false
        assertNull(meetingController.showMeeting(origin, null, session.composerSlot))
        state.logged = true
    }

    @Test
    fun topBarStructuredActionsAndRelocatedHelpersEnforceLockedGuards() {
        val room = HostedGroupRoom(profile, "room-1", "Team", emptyList(), created = true, updatedAt = 1L)
        val groupWorkgroup = GroupAndWorkgroupState()
        val forkCoordinator = testForkCoordinator()
        val transcriptTools =
            TranscriptToolController(
                target = null,
                currentSession = { session },
                canRead = { true },
                isAvailable = true,
            )
        val referenceControls =
            ConversationReferences(
                session = session,
                target = null,
                access = ReferenceAccess(api, taskAccess) { emptyList() },
                current = { true },
                unauthorized = {},
                openSource = { _, _ -> },
            )
        val target = buildTarget()

        fun buildActions(): List<ConversationAction> =
            buildRootStructuredActions(
                target = target,
                state = state,
                groups = groups,
                currentRoomSlot = null,
                roomProfile = profile,
                toolsEditable = true,
                forkContext = null,
                destination = null,
                referenceControls = referenceControls,
                transcriptTools = transcriptTools,
                forkCoordinator = forkCoordinator,
                groupWorkgroup = groupWorkgroup,
                taskAccess = taskAccess,
                showMeeting = { _, _ -> },
            )

        val actions = buildActions()
        val review = actions.firstOrNull { it.id == ConversationActionId.IndependentReview }
        val delegate = actions.firstOrNull { it.id == ConversationActionId.Delegate }
        assertNotNull(review)
        assertNotNull(delegate)

        // Same-composer bot switch rejects both onReview and onDelegate.
        session.botProfile = "other"
        state.hint = null
        review!!.onClick()
        assertNull(groupWorkgroup.independentReview)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)

        state.hint = null
        delegate!!.onClick()
        assertNull(groupWorkgroup.delegateDraft)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)
        session.botProfile = profile

        // Room bind rejects both onReview and onDelegate.
        session.hostedRoomKey = room.key
        groups.bind(room.key, room)
        state.hint = null
        review.onClick()
        assertNull(groupWorkgroup.independentReview)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)

        state.hint = null
        delegate.onClick()
        assertNull(groupWorkgroup.delegateDraft)
        assertEquals(CHANGED_ROUTE_OWNER, state.hint)
        session.hostedRoomKey = null

        // Relocated minimal pending group banner thresholds.
        assertFalse(shouldShowMinimalPendingGroupBanner(minimal = false, chatHeightDp = 500f, hasLiveTurn = false))
        assertTrue(shouldShowMinimalPendingGroupBanner(minimal = true, chatHeightDp = 390f, hasLiveTurn = true))
        assertFalse(shouldShowMinimalPendingGroupBanner(minimal = true, chatHeightDp = 389f, hasLiveTurn = true))
        assertTrue(shouldShowMinimalPendingGroupBanner(minimal = true, chatHeightDp = 260f, hasLiveTurn = false))
        assertFalse(shouldShowMinimalPendingGroupBanner(minimal = true, chatHeightDp = 259f, hasLiveTurn = false))

        // Relocated handleChatReplyJump checks readability and session ownership.
        val timelineReading =
            TimelineReading(
                context = device,
                api = api,
                state = state,
                account = account,
                session = session,
                sprint = sprint,
                tasks = taskAccess,
                canRead = { true },
                unauthorized = {},
            )
        val inboxState =
            RootResultAndInboxState(
                ownerAuthGeneration = state.authGeneration,
                currentAuthGeneration = { state.authGeneration },
            )
        val assistantReply =
            DraftReply(
                profile = profile,
                sessionId = "sid-1",
                message = MessageReply(author = "assistant", excerpt = "answer", rowId = 1L, messageId = null),
            )
        val userReply =
            DraftReply(
                profile = profile,
                sessionId = "sid-1",
                message = MessageReply(author = "user", excerpt = "question", rowId = 2L, messageId = null),
            )
        val ownAssistantLocation = TimelineLocation(session.key, 1L, reply = assistantReply).boundTo(session)
        val ownUserLocation = TimelineLocation(session.key, 2L, reply = userReply).boundTo(session)
        val foreignLocation = TimelineLocation("other-session", 3L, reply = assistantReply)

        timelineReading.navigator.questionsOnlyReadingMode = true
        handleChatReplyJump(target, ownUserLocation, timelineReading, inboxState)
        assertSame(ownUserLocation, inboxState.requestedLocation)
        assertTrue(timelineReading.navigator.questionsOnlyReadingMode)

        inboxState.clearLocation()
        handleChatReplyJump(target, foreignLocation, timelineReading, inboxState)
        assertNull(inboxState.requestedLocation)
        assertTrue(timelineReading.navigator.questionsOnlyReadingMode)

        handleChatReplyJump(target, ownAssistantLocation, timelineReading, inboxState)
        assertSame(ownAssistantLocation, inboxState.requestedLocation)
        assertFalse(timelineReading.navigator.questionsOnlyReadingMode)
    }
}
