package app.hermes.android

import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RootExternalShortcutTest {
    @Test
    fun authorizedBotPairsPreferLabelAndFallbackToProfileName() {
        val summaries =
            mapOf(
                "alpha" to BotProfileSummary("alpha", "Alpha Display", "Alpha Title", false, 1L, null),
                "beta" to BotProfileSummary("beta", "Beta Display", "", false, 1L, null),
                "gamma" to BotProfileSummary("gamma", "", "", false, 1L, null),
            )
        val pairs = authorizedBotPairs(listOf("alpha", "beta", "gamma", "delta"), summaries)
        assertEquals(
            listOf(
                "alpha" to "Alpha Title",
                "beta" to "Beta Display",
                "gamma" to "gamma",
                "delta" to "delta",
            ),
            pairs,
        )
    }

    @Test
    fun guardBlocksSendCompositionReviewAndRespectsDrawerOwnership() {
        assertEquals(
            ExternalShortcutGuard.Ignore,
            evaluateExternalShortcutGuard(
                action = ExternalShortcutAction.SendMessage,
                hasPendingReview = false,
                hasComposition = false,
                drawerOpen = false,
                chatOwnsKeyboard = true,
            ),
        )
        assertEquals(
            ExternalShortcutGuard.Ignore,
            evaluateExternalShortcutGuard(
                action = ExternalShortcutAction.NewChat,
                hasPendingReview = true,
                hasComposition = false,
                drawerOpen = false,
                chatOwnsKeyboard = true,
            ),
        )
        assertEquals(
            ExternalShortcutGuard.Ignore,
            evaluateExternalShortcutGuard(
                action = ExternalShortcutAction.NewChat,
                hasPendingReview = false,
                hasComposition = true,
                drawerOpen = false,
                chatOwnsKeyboard = true,
            ),
        )
        assertEquals(
            ExternalShortcutGuard.CloseDrawer,
            evaluateExternalShortcutGuard(
                action = ExternalShortcutAction.DismissOrStop,
                hasPendingReview = false,
                hasComposition = false,
                drawerOpen = true,
                chatOwnsKeyboard = false,
            ),
        )
        assertEquals(
            ExternalShortcutGuard.Dispatch,
            evaluateExternalShortcutGuard(
                action = ExternalShortcutAction.DismissOrStop,
                hasPendingReview = false,
                hasComposition = false,
                drawerOpen = false,
                chatOwnsKeyboard = false,
            ),
        )
        assertEquals(
            ExternalShortcutGuard.Dispatch,
            evaluateExternalShortcutGuard(
                action = ExternalShortcutAction.ToggleSidebar,
                hasPendingReview = false,
                hasComposition = false,
                drawerOpen = true,
                chatOwnsKeyboard = false,
            ),
        )
        assertEquals(
            ExternalShortcutGuard.Ignore,
            evaluateExternalShortcutGuard(
                action = ExternalShortcutAction.ToggleSidebar,
                hasPendingReview = false,
                hasComposition = false,
                drawerOpen = false,
                chatOwnsKeyboard = false,
            ),
        )
        assertEquals(
            ExternalShortcutGuard.Ignore,
            evaluateExternalShortcutGuard(
                action = ExternalShortcutAction.SwitchBotIndex(0),
                hasPendingReview = false,
                hasComposition = false,
                drawerOpen = true,
                chatOwnsKeyboard = false,
            ),
        )
        assertEquals(
            ExternalShortcutGuard.Dispatch,
            evaluateExternalShortcutGuard(
                action = ExternalShortcutAction.OpenCommandPalette,
                hasPendingReview = false,
                hasComposition = false,
                drawerOpen = false,
                chatOwnsKeyboard = true,
            ),
        )
    }

    @Test
    fun resolveSelectedBotOnlyResolvesInBoundsSwitchBotIndex() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                withDashboardTestApi { _, api ->
                    val state =
                        ChatState(
                            ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()),
                        ).apply { logged = true }
                    try {
                        val profiles =
                            BotProfileStore(
                                BotProfileClient { _, _, _ -> error("No profile requests") },
                                loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha", "beta")) },
                                dispatcher = Dispatchers.Unconfined,
                            )
                        profiles.refreshDirectory()
                        val account = requireNotNull(api.taskAccountKey())
                        val sprint =
                            SprintWorkspaceController(
                                OfflineComposerFixture(),
                                api,
                                account,
                                state.appScope,
                                { state.authGeneration },
                                { state.logged },
                            )
                        val access = TaskAccess(api, state, profiles, sprint)
                        val bots = listOf("alpha" to "Alpha", "beta" to "Beta")

                        assertNull(resolveSelectedBot(ExternalShortcutAction.NewChat, bots, access))
                        assertNull(resolveSelectedBot(ExternalShortcutAction.SwitchBotIndex(-1), bots, access))
                        assertNull(resolveSelectedBot(ExternalShortcutAction.SwitchBotIndex(2), bots, access))
                        val chosen = resolveSelectedBot(ExternalShortcutAction.SwitchBotIndex(1), bots, access)
                        assertNotNull(chosen)
                        assertEquals("beta", chosen?.profile)
                    } finally {
                        state.appScope.cancel()
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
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

    private class NoOpKeepAwakeBackend : PhoneKeepAwakeBackend {
        override fun acquirePartialCpuLock(timeoutMs: Long): Boolean = false

        override fun releasePartialCpuLock() = Unit

        override fun readBatteryStatus(): BatteryStatusSnapshot = BatteryStatusSnapshot()
    }

    @Test
    fun handleChatExternalShortcutChecksLiveCurrentSessionCompositionInsteadOfStaleSession() =
        runBlocking {
            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                withDashboardTestApi { _, api ->
                    val device = OfflineComposerFixture()
                    val prefs = device.getSharedPreferences("prefs", android.content.Context.MODE_PRIVATE)
                    val state = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
                    val profiles =
                        BotProfileStore(
                            BotProfileClient { _, _, _ -> error("No profile requests") },
                            loadDirectory = { NativeProfileDirectory("alpha", listOf("alpha")) },
                            dispatcher = Dispatchers.Unconfined,
                        )
                    try {
                        val account = requireNotNull(api.taskAccountKey())
                        val navigation =
                            MobileNavigation(
                                HomePage.Chat,
                                owner = account,
                                generation = state.authGeneration,
                            )
                        profiles.refreshDirectory()
                        val sprint =
                            SprintWorkspaceController(
                                device,
                                api,
                                account,
                                state.appScope,
                                { state.authGeneration },
                                { state.logged },
                            )
                        val access = TaskAccess(api, state, profiles, sprint)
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
                                onboardingStore = OnboardingStore(prefs, scopeKey = account),
                                mobileGrantStore = mobileGrantStore,
                                mobileCoordinator = MobileExecutionCoordinator(mobileGrantStore),
                                richEmbedConsentStore = RichEmbedConsentStore(),
                                richEmbedMetadataClient =
                                    RichEmbedMetadataClient(RichEmbedConsentStore(), services = api.services),
                                transcriptPlaybackMemory = TranscriptPlaybackMemory(),
                                artifactTracker = ArtifactDiscoveryTracker(prefs, account),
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
                                chatStatusBarConfigStore = ChatStatusBarConfigStore(prefs, scopeKey = account),
                            )
                        val sessionA = state.trackSession("sid-a", "alpha", fromNativeCreate = true)
                        val sessionB = state.trackSession("sid-b", "alpha", fromNativeCreate = true)
                        val transcriptTools =
                            TranscriptToolController(
                                target = null,
                                currentSession = { state.current },
                                canRead = { true },
                            )
                        var closeDrawerCalls = 0
                        var toggleSidebarCalls = 0
                        var newChatCalls = 0
                        var openSettingsCalls = 0
                        var openBotDraftCalls = 0
                        var inStandardModeCalls = 0

                        fun dispatch(
                            action: ExternalShortcutAction,
                            staleSession: SessionState,
                            drawerOpen: Boolean,
                            chatOwnsKeyboard: Boolean,
                        ): Boolean =
                            handleChatExternalShortcut(
                                action = action,
                                context = device,
                                shortcutLocale = HermesLocale.EN,
                                state = state,
                                session = staleSession,
                                uiAuth = state.authGeneration,
                                minimal = false,
                                drawerOpen = drawerOpen,
                                hasPendingReview = false,
                                chatOwnsKeyboard = chatOwnsKeyboard,
                                authorizedBots = listOf("alpha" to "Alpha"),
                                profiles = profiles,
                                parity = parity,
                                taskAccess = access,
                                navigation = navigation,
                                transcriptTools = transcriptTools,
                                onCloseDrawer = { closeDrawerCalls++ },
                                onToggleSidebar = { toggleSidebarCalls++ },
                                onNewChat = { newChatCalls++ },
                                onOpenSettings = { openSettingsCalls++ },
                                onOpenBotDraft = { _, _ -> openBotDraftCalls++ },
                                inStandardMode = { _, _, _, _ -> inStandardModeCalls++ },
                            )

                        // Stale sessionA is idle while live state.current (sessionB) is IME composing.
                        setImeComposition(sessionB, "nihao", 0, 3)
                        state.currentKey = sessionB.key
                        assertFalse(
                            dispatch(
                                ExternalShortcutAction.NewChat,
                                sessionA,
                                drawerOpen = false,
                                chatOwnsKeyboard = true,
                            ),
                        )
                        assertFalse(
                            dispatch(
                                ExternalShortcutAction.DismissOrStop,
                                sessionA,
                                drawerOpen = true,
                                chatOwnsKeyboard = false,
                            ),
                        )
                        assertEquals(0, closeDrawerCalls)
                        assertEquals(0, toggleSidebarCalls)
                        assertEquals(0, newChatCalls)
                        assertEquals(0, openSettingsCalls)
                        assertEquals(0, openBotDraftCalls)
                        assertEquals(0, inStandardModeCalls)

                        // Reverse: stale sessionA is composing while live state.current (sessionB) is idle.
                        setImeComposition(sessionA, "abc", 0, 2)
                        sessionB.composerEditor.edit { replace(0, length, "done") }
                        state.currentKey = sessionB.key
                        assertTrue(
                            dispatch(
                                ExternalShortcutAction.DismissOrStop,
                                sessionA,
                                drawerOpen = true,
                                chatOwnsKeyboard = false,
                            ),
                        )
                        assertEquals(1, closeDrawerCalls)
                        assertEquals(0, newChatCalls)
                    } finally {
                        profiles.close()
                        state.appScope.cancel()
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }
}
