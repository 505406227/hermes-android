package app.hermes.android

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class TopBarRenameRaceDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun savingRetainsDraftAcrossBackAndExternalSearchUntilExplicitRetry() {
        val first = CompletableDeferred<Result<Unit>>()
        val names = mutableListOf<String>()
        val search =
            CommandPaletteController(
                CommandPaletteUsageTracker(InMemoryCommandPaletteUsageStore()),
                onDispatchTarget = { _, _ -> error("Unexpected navigation") },
            )
        var title by mutableStateOf("原始标题")
        var exits = 0
        lateinit var dispatcher: OnBackPressedDispatcher
        ui.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            BackHandler { exits++ }
            HermesTheme {
                CompositionLocalProvider(LocalSoftwareKeyboardController provides null) {
                    TopBar(
                        title = title,
                        instance = "本机",
                        onOpenSidebar = {},
                        onSearch = { search.open() },
                        onBackToMessages = null,
                        minimal = false,
                        splitOpen = false,
                        onToggleSplit = null,
                        compactHeight = false,
                        botLabel = "助手",
                        execution = null,
                        botIdentity = null,
                        searchController = search,
                        renameSessionKey = "same-session",
                        onRenameTitle = { next ->
                            names += next
                            if (names.size == 1) {
                                first.await()
                            } else {
                                title = next
                                Result.success(Unit)
                            }
                        },
                        overflow = {},
                    )
                }
            }
        }

        ui.onNodeWithText("原始标题").performClick()
        val editor = ui.onNodeWithTag("topbar-inline-rename")
        val confirm = ui.onNodeWithTag("topbar-rename-confirm")
        editor.performTextReplacement("保留这个草稿")
        confirm.performClick()
        confirm.assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(listOf("保留这个草稿"), names)
            dispatcher.onBackPressed()
            assertEquals(0, exits)
            search.open("外部搜索")
        }
        ui.onNodeWithTag("topbar-inline-search").assertDoesNotExist()
        editor.assertIsDisplayed().assertTextEquals("保留这个草稿")
        ui.runOnIdle {
            assertFalse(search.visible)
            title = "远端更新"
            search.open("同时搜索")
            assertTrue(first.complete(Result.failure(IllegalStateException("保存失败，请重试"))))
        }
        ui.onNodeWithTag("topbar-rename-error").assertIsDisplayed().assertTextEquals("保存失败，请重试")
        editor.assertIsDisplayed().assertTextEquals("保留这个草稿")
        ui.runOnIdle {
            assertFalse(search.visible)
            assertEquals(listOf("保留这个草稿"), names)
            assertEquals(0, exits)
        }

        confirm.assertIsEnabled().performClick()
        editor.assertDoesNotExist()
        ui.onNodeWithText("保留这个草稿").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf("保留这个草稿", "保留这个草稿"), names)
            search.open("正常搜索")
        }
        ui.onNodeWithTag("topbar-inline-search").assertIsDisplayed()
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onNodeWithTag("topbar-inline-search").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(0, exits)
            dispatcher.onBackPressed()
            assertEquals(1, exits)
        }
    }
}
