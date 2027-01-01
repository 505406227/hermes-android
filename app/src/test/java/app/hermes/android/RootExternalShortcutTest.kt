package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
}
