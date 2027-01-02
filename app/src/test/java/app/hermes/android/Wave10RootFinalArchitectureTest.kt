package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Method
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class Wave10RootFinalArchitectureTest {
    @get:Rule val temp = TemporaryFolder()

    private val profile = "alpha"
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

    private class OwnerFixture(
        val owner: RootHomeNavigationOwner,
        val state: ChatState,
        val navigation: MobileNavigation,
        val parity: ParityRootState,
        val botPreferences: BotProfilePreferences,
        val wave2: Wave2WorkspaceController,
        val drawer: DrawerState,
        val inboxState: RootResultAndInboxState,
        val fallbackCalls: () -> Int,
    )

    private lateinit var api: Api
    private lateinit var accountKey: String
    private lateinit var device: TestDevice
    private lateinit var prefs: ChatReadingPositionStoreTest.InMemoryReadingPrefs
    private lateinit var profiles: BotProfileStore
    private lateinit var state: ChatState
    private lateinit var sprint: SprintWorkspaceController
    private lateinit var groups: HostedGroups

    @Before
    fun setup() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        api = Api(origin, client, auth)
        accountKey = "w10-arch-${UUID.randomUUID()}"
        device = TestDevice(temp.newFolder("files-${UUID.randomUUID()}"), temp.newFolder("cache-${UUID.randomUUID()}"))
        prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("No profile requests") },
                loadDirectory = { NativeProfileDirectory(profile, listOf(profile, "beta")) },
                dispatcher = Dispatchers.Unconfined,
            )
        runBlocking { profiles.refreshDirectory() }
        state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
        sprint =
            SprintWorkspaceController(
                device,
                api,
                accountKey,
                state.appScope,
                { state.authGeneration },
                { state.logged },
            )
        groups = HostedGroups(device, accountKey) { error("No gateway") }
    }

    @After
    fun tearDown() {
        if (::groups.isInitialized) groups.close()
        if (::state.isInitialized) state.appScope.cancel()
        if (::profiles.isInitialized) profiles.close()
        if (::api.isInitialized) api.deactivate()
        Dispatchers.resetMain()
    }

    private fun createOwnerFixture(initialDrawerValue: DrawerValue = DrawerValue.Closed): OwnerFixture {
        val botPreferences = BotProfilePreferences(prefs, accountKey)
        val navigation = MobileNavigation(HomePage.Chat, accountKey, state.authGeneration)
        val wave2 =
            Wave2WorkspaceController(
                context = device,
                api = api,
                sprint = sprint,
                accountKey = accountKey,
                scope = state.appScope,
                currentAuthGeneration = { state.authGeneration },
                isLogged = { state.logged },
                isProfileAllowed = { true },
                directoryGrant = profiles::avatarGrant,
            )
        val personalAccess = PersonalSessionAccess(prefs, recoverSources = { emptySet() })
        val taskAccess = TaskAccess(api, state, profiles, sprint, personalAccess)
        val access =
            RootSessionAccessPolicy(
                state = state,
                profiles = profiles,
                botPreferences = botPreferences,
                groups = groups,
                readingPositions = ChatReadingPositionStore(prefs, accountKey),
                inputHistories = ComposerHistoryBook(device, accountKey, api),
            ).apply {
                bindDirectoryOwners(sprint, personalAccess, taskAccess)
            }
        val directoryRouter =
            DirectorySessionRouter(
                state = state,
                archivedEntries = { emptyList() },
                forkLinks = { emptyList() },
                routinesSnapshots = { emptyMap() },
                isProfileActive = access::canDisplayProfile,
                canListSessions = access::canListSessions,
                isSessionDenied = access::isSessionDenied,
                isPhysicalDenied = taskAccess::sessionHidden,
            )
        val sessionNavigation =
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

                        override fun revealDestinationChat() = Unit
                    },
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
        val parity = createWave8TestParityRootState(device, api, accountKey, navigation)
        val drawer = DrawerState(initialDrawerValue)
        val inboxState =
            RootResultAndInboxState(
                ownerAuthGeneration = state.authGeneration,
                currentAuthGeneration = { state.authGeneration },
            )
        var fallbackCount = 0
        val owner =
            RootHomeNavigationOwner(
                state = state,
                navigation = navigation,
                scheduleNavigation = ScheduleNavigation(),
                searchState = RootSearchNavigationState(state, LocalSessionSearch.forTesting(owner = accountKey)),
                parity = parity,
                taskAccess = taskAccess,
                accountLibrary = accountLibrary,
                botPreferences = botPreferences,
                wave2 = wave2,
                sessionNavigation = sessionNavigation,
                access = access,
                drawer = drawer,
                inboxState = inboxState,
                scope = state.appScope,
                leaveFork = { fallbackCount++ },
                switchTo = {},
                revealDestinationChat = {},
                notifyKanbanIssue = {},
                sprint = sprint,
                profiles = profiles,
            )
        return OwnerFixture(
            owner = owner,
            state = state,
            navigation = navigation,
            parity = parity,
            botPreferences = botPreferences,
            wave2 = wave2,
            drawer = drawer,
            inboxState = inboxState,
            fallbackCalls = { fallbackCount },
        )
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

    private fun sampleReviewItem(): CommandCenterItem =
        CommandCenterItem(
            id = "item-1",
            dedupKey = "dedup-1",
            source =
                CommandCenterSource(
                    serverId = "srv",
                    serverLabel = "srv",
                    profile = profile,
                    agentLabel = "Alpha",
                ),
            category = CommandCenterCategory.ACTIVE_RUN,
            stage = CommandCenterStage.RUNNING,
            title = "Sample run",
        )

    private fun sampleTaskResult(): TaskResult =
        TaskResult(
            source =
                ResultSource(
                    kind = ResultKind.Native,
                    profile = profile,
                    owner = "sid-1",
                    task = "task-1",
                    title = "Done",
                ),
            occurred = 1_700_000_000_000L,
            label = "Done",
            body = "ok",
        )

    private fun locateRepoRoot(): File {
        val candidates = listOf(File("."), File(".."))
        return candidates.firstOrNull { File(it, "gradle/libs.versions.toml").isFile }
            ?: error("Could not locate repo root from ${File(".").absolutePath}")
    }

    private fun logicalComposableParamCount(method: Method): Int {
        val params = method.parameterTypes.toList()
        val composerIdx = params.indexOfLast { it.name == "androidx.compose.runtime.Composer" }
        return if (composerIdx >= 0) composerIdx else params.size
    }

    private fun findMethods(
        methodName: String,
        className: String,
    ): List<Method> =
        Class
            .forName(className)
            .declaredMethods
            .filter { it.name == methodName }

    private fun extractFunctionBlock(
        source: String,
        signaturePrefix: String,
    ): String {
        val lines = source.lines()
        val start = lines.indexOfFirst { it.contains(signaturePrefix) }
        assertTrue("Missing function matching '$signaturePrefix'", start >= 0)
        val end = ((start + 1) until lines.size).firstOrNull { lines[it].trimEnd() == "}" }
        assertNotNull("Missing closing brace for '$signaturePrefix'", end)
        return lines.subList(start, end!! + 1).joinToString("\n")
    }

    @Test
    fun isRootPendingReviewActiveCoversAllTwelveFlagsIndependently() {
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
    fun homeNavigationOwnerShellCoverageShortcutsAndUndoBarStatesHold() =
        runTest {
            val fixture = createOwnerFixture()
            val owner = fixture.owner
            val session = fixture.state.trackSession("sid-w10", profile, fromNativeCreate = true)
            fixture.state.currentKey = session.key

            // Shell coverage checks.
            assertFalse(owner.isShellCovered(taskPreviewOpen = false, transcriptToolsOpen = false))
            assertTrue(owner.isShellCovered(taskPreviewOpen = true, transcriptToolsOpen = false))
            assertTrue(owner.isShellCovered(taskPreviewOpen = false, transcriptToolsOpen = true))

            fixture.navigation.fromSettings(profile = null, selecting = true)
            assertTrue(owner.isShellCovered(overlayOpen = false))
            fixture.navigation.returnToSettings()
            assertFalse(owner.isShellCovered(overlayOpen = false))

            val review = TemporaryTaskReview(fixture.navigation.captureOrigin(session), sampleReviewItem())
            fixture.parity.review = review
            assertTrue(owner.isShellCovered(overlayOpen = false))
            assertFalse(owner.allowsShellShortcuts(hasPendingReview = false))
            fixture.parity.review = null

            val target = ResultReadingTarget(sampleTaskResult(), epoch = 1L)
            assertTrue(fixture.inboxState.openResultTarget(target))
            assertTrue(owner.isShellCovered(overlayOpen = false))
            assertFalse(owner.showsArchiveUndoBar)
            fixture.inboxState.clearOpenResult(target)

            fixture.wave2.toggleSplit(setOf(SplitSecondaryPane.KANBAN), SplitSecondaryPane.KANBAN)
            assertTrue(owner.isShellCovered(overlayOpen = false))
            fixture.wave2.closeSplit()
            assertFalse(owner.isShellCovered(overlayOpen = false))

            fixture.botPreferences.setUsageMode(UsageMode.Minimal)
            assertTrue(owner.isShellCovered(overlayOpen = false))
            assertFalse(owner.showsArchiveUndoBar)
            fixture.navigation.workspace = HermesWorkspace.Directory(HomeTab.Activity)
            assertFalse(owner.isShellCovered(overlayOpen = false))
            assertFalse(owner.showsArchiveUndoBar)
            fixture.navigation.workspace = null
            fixture.botPreferences.setUsageMode(UsageMode.Standard)
            assertTrue(owner.showsArchiveUndoBar)

            // Archive undo bar layout & results overlay checks.
            assertFalse(owner.archiveUndoBarInListLayout)
            fixture.navigation.page = HomePage.Messages
            assertTrue(owner.archiveUndoBarInListLayout)
            fixture.navigation.page = HomePage.Chat
            fixture.drawer.snapTo(DrawerValue.Open)
            assertTrue(owner.archiveUndoBarInListLayout)
            fixture.drawer.snapTo(DrawerValue.Closed)
            assertFalse(owner.archiveUndoBarInListLayout)
            assertTrue(fixture.inboxState.openResultsHistory())
            assertFalse(owner.showsArchiveUndoBar)
            fixture.inboxState.closeResultsHistory()
            assertTrue(owner.showsArchiveUndoBar)

            // Shortcut gates.
            assertTrue(owner.allowsShellShortcuts(hasPendingReview = false))
            assertFalse(owner.allowsShellShortcuts(hasPendingReview = true))

            fixture.parity.commandPaletteController.open()
            assertFalse(owner.allowsShellShortcuts(hasPendingReview = false))
            fixture.parity.commandPaletteController.close()

            fixture.parity.stopRequest = TaskStopRequest(fixture.navigation.captureOrigin(session), null)
            assertFalse(owner.allowsShellShortcuts(hasPendingReview = false))
            fixture.parity.stopRequest = null

            fixture.parity.errorRecoveryController.presentReport(
                StructuredErrorReport(
                    category = ErrorRecoveryCategory.MODEL,
                    title = "Model error",
                    cause = "Fixture",
                    attribution = ErrorAttribution(sourceKind = ErrorAttributionSource.MODEL_API),
                    partialState = ErrorPartialExecutionState(),
                    retryPolicy =
                        ErrorRetryPolicy(
                            disposition = RetryDisposition.MANUAL_RETRY_SAFE,
                            allowBlindManualRetry = true,
                            canArmAutoRetry = false,
                        ),
                    actions = emptyList(),
                ),
            )
            assertFalse(owner.allowsShellShortcuts(hasPendingReview = false))
            fixture.parity.errorRecoveryController.dismissError()

            setImeComposition(session, "nihao", 0, 3)
            assertFalse(owner.allowsShellShortcuts(hasPendingReview = false))
            fixture.navigation.page = HomePage.Messages
            assertTrue(owner.allowsShellShortcuts(hasPendingReview = false))
            fixture.navigation.page = HomePage.Chat

            fixture.state.logged = false
            assertFalse(owner.allowsShellShortcuts(hasPendingReview = false))
            fixture.state.logged = true
            fixture.state.authGeneration = fixture.navigation.generation + 1
            assertFalse(owner.allowsShellShortcuts(hasPendingReview = false))
        }

    @Test
    fun leaveForkAndMobileActionsUseCasBindingSemantics() {
        val fixture = createOwnerFixture()
        val owner = fixture.owner
        var firstCalls = 0
        var secondCalls = 0
        val first: () -> Unit = { firstCalls++ }
        val second: () -> Unit = { secondCalls++ }

        owner.leaveFork()
        assertEquals(1, fixture.fallbackCalls())

        owner.bindLeaveFork(first)
        owner.leaveFork()
        assertEquals(1, firstCalls)

        owner.bindLeaveFork(second)
        owner.unbindLeaveFork(first)
        owner.leaveFork()
        assertEquals(1, firstCalls)
        assertEquals(1, secondCalls)

        owner.unbindLeaveFork(second)
        owner.leaveFork()
        assertEquals(2, fixture.fallbackCalls())

        // Verify RootTurnRuntime.BindMobileActions CAS contract via reflection + source.
        val runtimeClass = RootTurnRuntime::class.java
        val refField = runtimeClass.getDeclaredField("mobileActionsRef")
        assertEquals(AtomicReference::class.java, refField.type)
        val bindMethods = runtimeClass.declaredMethods.filter { it.name == "BindMobileActions" }
        assertEquals(1, bindMethods.size)
        assertEquals(1, logicalComposableParamCount(bindMethods.single()))

        val repoRoot = locateRepoRoot()
        val factorySource =
            File(repoRoot, "app/src/main/java/app/hermes/android/RootTurnOrchestratorFactory.kt")
                .readText(Charsets.UTF_8)
        assertTrue(factorySource.contains("DisposableEffect(mobileActionsRef, mobileActions)"))
        assertTrue(factorySource.contains("mobileActionsRef.set(mobileActions)"))
        assertTrue(factorySource.contains("mobileActionsRef.compareAndSet(mobileActions, null)"))
        assertTrue(factorySource.contains("else mobileActionsRef.get()"))
    }

    @Test
    fun chatHostsRespectParamCapsRemovedSymbolsAndWorkspaceLayerContract() {
        val repoRoot = locateRepoRoot()
        val srcRoot = File(repoRoot, "app/src/main/java/app/hermes/android")

        // Logical parameter caps (<= 15) on all refactored chat hosts and tail host.
        val cappedMethods =
            listOf(
                "rememberChatInputSession" to "app.hermes.android.ChatConversationBodyHostKt",
                "ChatConversationBodyHost" to "app.hermes.android.ChatConversationBodyHostKt",
                "ConversationBody" to "app.hermes.android.ChatInputSession",
                "ChatSplitWorkspaceHost" to "app.hermes.android.ChatSplitWorkspaceHostKt",
                "ChatTopBarChromeHost" to "app.hermes.android.ChatTopBarChromeHostKt",
                "ChatReadingAndBannersHost" to "app.hermes.android.RootChatReadingAndBannersKt",
                "rememberRootActiveChatPrep" to "app.hermes.android.ActiveChatSessionTargetKt",
                "RootParityAndDeepLinkTailHost" to "app.hermes.android.ParityCommandPaletteSyncKt",
            )
        for ((name, ownerClass) in cappedMethods) {
            val matches = findMethods(name, ownerClass)
            assertFalse("Expected $ownerClass#$name to exist", matches.isEmpty())
            for (method in matches) {
                val count = logicalComposableParamCount(method)
                assertTrue(
                    "Expected $ownerClass#$name logical param count <= 15, got $count",
                    count <= 15,
                )
            }
        }

        // ChatTopBarChromeHost takes ChatInputSession; RootChatReadingAndBanners dropped MobileActionChat;
        // rememberRootActiveChatPrep takes MainActivity; RootParityAndDeepLinkTailHost dropped searchHost.
        val topBarParams = findMethods("ChatTopBarChromeHost", "app.hermes.android.ChatTopBarChromeHostKt").single()
        assertTrue(topBarParams.parameterTypes.any { it == ChatInputSession::class.java })
        assertTrue(File(srcRoot, "ChatTopBarChromeHost.kt").readText(Charsets.UTF_8).contains("homeNav.searchHost"))

        val readingParams =
            findMethods("ChatReadingAndBannersHost", "app.hermes.android.RootChatReadingAndBannersKt").single()
        assertFalse(readingParams.parameterTypes.any { it == MobileActionChat::class.java })

        val chatPrepParams =
            findMethods("rememberRootActiveChatPrep", "app.hermes.android.ActiveChatSessionTargetKt").single()
        assertTrue(chatPrepParams.parameterTypes.any { it == MainActivity::class.java })
        assertFalse(chatPrepParams.parameterTypes.any { it.name == "androidx.lifecycle.Lifecycle" })

        val tailParams =
            findMethods("RootParityAndDeepLinkTailHost", "app.hermes.android.ParityCommandPaletteSyncKt").single()
        assertFalse(tailParams.parameterTypes.any { it == RootSearchNavigationHost::class.java })

        // RootWorkspaceLayerHost: zero Boolean params, zero $default bridge, no SaveableStateHolder param.
        val workspaceLayerClass = Class.forName("app.hermes.android.RootWorkspaceLayerHostKt")
        val layerMethods = workspaceLayerClass.declaredMethods.filter { it.name == "RootWorkspaceLayerHost" }
        assertEquals(1, layerMethods.size)
        val layerLogical = layerMethods.single().parameterTypes.take(logicalComposableParamCount(layerMethods.single()))
        assertFalse(layerLogical.any { it == Boolean::class.javaPrimitiveType || it == Boolean::class.javaObjectType })
        assertFalse(layerLogical.any { it.name == "androidx.compose.runtime.saveable.SaveableStateHolder" })
        assertFalse(workspaceLayerClass.declaredMethods.any { it.name == "RootWorkspaceLayerHost\$default" })

        // Deleted ports/files stay gone across all production sources.
        val removedGlobalSymbols =
            listOf("ChatSplitTopBarPort", "RootChatTopBarAndSplitPanelHostKt", "RootChatSurfaceHostKt")
        val mainKtFiles = srcRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        for (symbol in removedGlobalSymbols) {
            val hits = mainKtFiles.filter { symbol in it.readText(Charsets.UTF_8) }.map { it.name }
            assertTrue("Removed symbol $symbol still referenced in: $hits", hits.isEmpty())
        }

        // Chat host files never touch RootAccountRuntime/RootAccountScope directly.
        val chatHostFiles =
            listOf(
                "ChatConversationBodyHost.kt",
                "ChatSplitWorkspaceHost.kt",
                "ChatTopBarChromeHost.kt",
                "RootChatReadingAndBanners.kt",
                "ActiveChatSessionTarget.kt",
                "RootWorkspaceLayerHost.kt",
                "ParityCommandPaletteSync.kt",
            )
        for (fileName in chatHostFiles) {
            val text = File(srcRoot, fileName).readText(Charsets.UTF_8)
            assertFalse("$fileName must not reference RootAccountRuntime", text.contains("RootAccountRuntime"))
            assertFalse("$fileName must not reference RootAccountScope", text.contains("RootAccountScope"))
        }
    }

    @Test
    fun mainActivityRootIntegrationAndOffloadsStayClean() {
        val repoRoot = locateRepoRoot()
        val mainSource =
            File(repoRoot, "app/src/main/java/app/hermes/android/MainActivity.kt")
                .readText(Charsets.UTF_8)
        val rootBody = extractFunctionBlock(mainSource, "internal fun Root(")

        // Removed standalone wires must never creep back into MainActivity.Root.
        val forbiddenInRoot =
            listOf(
                "clearSearchRef",
                "PendingStandardModeHost",
                "HiddenRoomsHost",
                "taskPreview.Sheet()",
                "WorkspaceWidgetBridge",
                "rememberWorkspaceWidgetEnabled",
                "chatExternalKeyboardShortcuts",
                "rememberGroupAndWorkgroupState",
                "rememberRootSessionNavigation",
                "rememberRootSearchNavigationHost",
                "ArchiveUndoBar(",
                "WorkspaceShell(",
                "FirstQuestionBannerHost(",
                "RootStartupEntryEffects(",
            )
        for (forbidden in forbiddenInRoot) {
            assertFalse("MainActivity.Root must not contain '$forbidden'", rootBody.contains(forbidden))
        }

        // Expected Phase B host wiring in MainActivity.Root.
        assertTrue(rootBody.contains("turnRuntime.BindMobileActions(mobileActions)"))
        assertTrue(rootBody.contains("accountScope.BindRuntimeObservers("))
        assertTrue(rootBody.contains("rememberRootStartupHost("))
        assertTrue(rootBody.contains("startupHost.rememberForegroundHandoff("))
        assertTrue(rootBody.contains("homeNav.rememberShellReviewGate("))
        assertTrue(rootBody.contains("homeNav.Shell("))
        assertTrue(rootBody.contains("feedController.HomeAndDrawerHost("))
        assertTrue(rootBody.contains("rememberChatInputSession("))
        assertTrue(rootBody.contains("ConversationBody("))
        assertTrue(rootBody.contains("ArchiveUndoOverlay("))
        assertTrue(rootBody.contains("groupOwner.OverlaysHost("))

        // Group E BotAvatarBook preload & close + P1(b) IO offloads outside Root.
        assertTrue(
            mainSource.contains(
                "BotAvatarBook(this@MainActivity, account.storage, preloadScope = state.appScope)",
            ),
        )
        assertTrue(mainSource.contains("it.avatars.close()"))
        assertTrue(mainSource.contains("workspace?.avatars?.close()"))
        assertTrue(mainSource.contains("PhoneAssistService.initStoppedAutonomousStore(appContext)"))
        assertTrue(mainSource.contains("SystemIntegrationShortcuts.clearAccountShortcuts(appContext)"))
        assertTrue(mainSource.contains("HermesQuickTilePrefs.updateRuntimeStatus("))
        assertTrue(mainSource.contains("appContext,"))
        assertTrue(mainSource.contains("applyPendingFirstLaunchNotificationOptIn(appContext, account)"))
        assertTrue(mainSource.contains("produceState(false, storage)"))
        assertTrue(mainSource.contains("dashboard.migration.canClaimLegacy(storage)"))
        assertFalse(mainSource.contains("clearAccountShortcuts(this@MainActivity)"))
        assertFalse(mainSource.contains("applyPendingFirstLaunchNotificationOptIn(this@MainActivity, account)"))
    }

    @Test
    fun clearStoppedAutonomousGrantsBeforeInitDoesNotResurrectSignedOutKeys() {
        val prefsName = "phone_assist_stopped_autonomous"
        val keysField = "keys"
        val acctA = "acct-a"
        val acctAB = "acct-ab"
        val acctB = "acct-b"
        val acctC = "acct-c"
        val keyAOld = "$acctA\u0000old"
        val keyARelogin = "$acctA\u0000relogin-new"
        val keyAB = "$acctAB\u0000sibling"
        val keyB = "$acctB\u0000other"
        val keyCFresh = "$acctC\u0000fresh"
        val pauseA = "${guidePausePrefix(acctA)}grant-a"
        val pauseB = "${guidePausePrefix(acctB)}grant-b"

        @Suppress("UNCHECKED_CAST")
        fun resetStoppedAutonomousState() {
            val clazz = PhoneAssistService::class.java
            clazz.getDeclaredField("stoppedAutonomousPrefs").apply {
                isAccessible = true
                set(null, null)
            }
            clazz.getDeclaredField("autonomousPauses").apply {
                isAccessible = true
                set(null, null)
            }
            clazz.getDeclaredField("stoppedAutonomousLoaded").apply {
                isAccessible = true
                (get(null) as AtomicBoolean).set(false)
            }
            clazz.getDeclaredField("stoppedAutonomousKeys").apply {
                isAccessible = true
                (get(null) as MutableSet<String>).clear()
            }
            clazz.getDeclaredField("pendingStoppedClears").apply {
                isAccessible = true
                (get(null) as MutableSet<String>).clear()
            }
            clazz.getDeclaredField("pendingClearAllStopped").apply {
                isAccessible = true
                setBoolean(null, false)
            }
        }

        try {
            // Case 1: account-scoped sign-out before init, then re-login stop before init completes.
            resetStoppedAutonomousState()
            val deviceA =
                TestDevice(
                    temp.newFolder("stopped-a-files-${UUID.randomUUID()}"),
                    temp.newFolder("stopped-a-cache-${UUID.randomUUID()}"),
                )
            val prefsA = deviceA.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            prefsA
                .edit()
                .putStringSet(keysField, setOf(keyAOld, keyAB, keyB))
                .putString(pauseA, "manual")
                .putString(pauseB, "manual")
                .commit()

            PhoneAssistService.clearStoppedAutonomousGrants(acctA)
            PhoneAssistService.markAutonomousStopKey(keyARelogin)
            PhoneAssistService.initStoppedAutonomousStore(deviceA)

            assertFalse(PhoneAssistService.isAutonomousStopKeyRecorded(keyAOld))
            assertTrue(PhoneAssistService.isAutonomousStopKeyRecorded(keyARelogin))
            assertTrue(PhoneAssistService.isAutonomousStopKeyRecorded(keyAB))
            assertTrue(PhoneAssistService.isAutonomousStopKeyRecorded(keyB))
            assertEquals(
                setOf(keyARelogin, keyAB, keyB),
                prefsA.getStringSet(keysField, emptySet()),
            )
            assertFalse(prefsA.contains(pauseA))
            assertTrue(prefsA.contains(pauseB))

            // Case 2: clear-all before init, then fresh stop before init completes.
            resetStoppedAutonomousState()
            val deviceB =
                TestDevice(
                    temp.newFolder("stopped-b-files-${UUID.randomUUID()}"),
                    temp.newFolder("stopped-b-cache-${UUID.randomUUID()}"),
                )
            val prefsB = deviceB.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            prefsB
                .edit()
                .putStringSet(keysField, setOf(keyAOld, keyB))
                .putString(pauseA, "manual")
                .putString(pauseB, "manual")
                .commit()

            PhoneAssistService.clearStoppedAutonomousGrants(null)
            PhoneAssistService.markAutonomousStopKey(keyCFresh)
            PhoneAssistService.initStoppedAutonomousStore(deviceB)

            assertFalse(PhoneAssistService.isAutonomousStopKeyRecorded(keyAOld))
            assertFalse(PhoneAssistService.isAutonomousStopKeyRecorded(keyB))
            assertTrue(PhoneAssistService.isAutonomousStopKeyRecorded(keyCFresh))
            assertEquals(setOf(keyCFresh), prefsB.getStringSet(keysField, emptySet()))
            assertFalse(prefsB.contains(pauseA))
            assertFalse(prefsB.contains(pauseB))
        } finally {
            resetStoppedAutonomousState()
        }
    }
}
