package app.hermes.android

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ComposerHistoryDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun staleRecordsRemainHiddenUntilExplicitRemovalAndNeverStartSync() {
        val scope = InputHistoryScope("fixture", "https://example.invalid", "example")
        val other = scope.copy(profile = "other")
        val storage = InMemoryInputHistoryStorage()
        val store = CrossDeviceInputHistoryStore(storage)
        assertTrue(store.save(scope, listOf("原权限下的提问")))
        assertTrue(store.save(other, listOf("保留")))
        assertTrue(store.setOptions(scope, ComposerHistoryOptions(local = true, share = true)))
        assertTrue(storage.permissions.revoke(scope.storageKey))
        val frames = mutableListOf<String>()
        val rpc =
            CrossDeviceInputHistoryClient { method, _ ->
                frames += method
                JSONObject().put("entries", JSONArray())
            }
        val manager = ComposerHistory(scope, store, rpc, 1L, { true }, { true })
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                HermesTheme(darkTheme = true) {
                    CrossDeviceInputHistorySheet(manager, { error("No insertion allowed") }, {})
                }
            }
        }
        ui.onNodeWithText("旧输入历史已隔离").assertIsDisplayed()
        ui.onNodeWithText("原权限下的提问").assertDoesNotExist()
        ui.onNodeWithText("删除此 Bot 的旧输入历史").performScrollTo().performClick()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle {
            assertTrue(manager.locked)
            assertTrue(storage.getString(scope.storageKey) != null)
            assertTrue(frames.isEmpty())
        }
        ui.onNodeWithText("删除此 Bot 的旧输入历史").performScrollTo().performClick()
        ui.onNodeWithText("删除").performClick()
        ui.onNodeWithTag("input-history").assertExists()
        ui.runOnIdle {
            assertFalse(manager.locked)
            assertEquals(null, storage.getString(scope.storageKey))
            assertEquals(ComposerHistoryOptions(), store.options(scope))
            assertEquals(listOf("保留"), store.load(other))
            assertTrue(frames.isEmpty())
        }
    }

    @Test fun openingOrCancellingCannotReadRemotePromptsAndManualReadNeverUploadsText() {
        val scope = InputHistoryScope("fixture", "https://example.invalid", "example")
        val store = CrossDeviceInputHistoryStore(InMemoryInputHistoryStorage())
        val online = mutableStateOf(true)
        val reads = mutableListOf<String>()
        val rpc =
            CrossDeviceInputHistoryClient { method, params ->
                reads += method
                assertEquals(1, params.length())
                assertEquals(scope.profile, params.getString("profile"))
                JSONObject().put("entries", JSONArray().put("另一会话的提问"))
            }
        val manager = ComposerHistory(scope, store, rpc, 0L, { true }, { online.value })
        ui.setContent {
            HermesTheme(darkTheme = false) {
                CrossDeviceInputHistorySheet(manager, { error("Opening must not insert text") }, {})
            }
        }
        val history = ui.onNodeWithTag("input-history")
        history.performScrollToNode(hasText("读取跨端记录"))
        ui.onNodeWithText("读取跨端记录").performClick()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertTrue(reads.isEmpty()) }
        ui.onNodeWithText("读取跨端记录").performClick()
        ui.onNodeWithText("读取记录").performClick()
        ui.waitUntil(5_000L) { manager.controller.syncedRemote }
        history.performScrollToNode(hasText("另一会话的提问"))
        ui.onNodeWithText("另一会话的提问").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf("prompt.history.list"), reads)
            assertTrue(store.load(scope).isEmpty())
            online.value = false
        }
        ui.runOnIdle { online.value = true }
        ui.runOnIdle {
            assertEquals(listOf("prompt.history.list"), reads)
            manager.set(ComposerHistoryOptions(local = true))
        }
        ui.runOnIdle {
            val storeAfterSend = requireNotNull(manager.afterAcceptance("仅这条可写"))
            runBlocking { storeAfterSend() }
            assertEquals(listOf("prompt.history.list"), reads)
            val reopened = CrossDeviceInputHistoryController(scope, store, null)
            assertEquals(listOf("仅这条可写"), reopened.entries)
        }
    }

    @Test fun offlineHistorySettingsSearchAndClearStaySeparateFromChatAndDraft() {
        val scope = InputHistoryScope("fixture", "https://example.invalid", "草稿")
        val store = CrossDeviceInputHistoryStore(InMemoryInputHistoryStorage())
        assertTrue(store.save(scope, listOf("上次记录", "分析结果")))
        val manager = ComposerHistory(scope, store, null, 0L, { true }, { false })
        val current = SessionState("fixture").apply { input = "未发的草稿" }
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                HermesTheme(darkTheme = true) {
                    CrossDeviceInputHistorySheet(
                        history = manager,
                        onSelectEntry = { error("Searching for or clearing entries should not insert text") },
                        onDismiss = {},
                    )
                }
            }
        }
        ui.waitUntil(5_000L) { manager.controller.entries.size == 2 }
        ui.onNodeWithTag("input-history-search").performTextReplacement("结果 分析")
        ui.onNodeWithTag("input-history").performScrollToNode(hasText("分析结果"))
        ui.onNodeWithText("分析结果").assertIsDisplayed()
        ui.onNodeWithText("上次记录").assertDoesNotExist()
        ui.onNodeWithTag("input-history").performScrollToNode(hasText("记录设置"))
        ui.onNodeWithText("记录设置").performClick()
        ui.onNodeWithTag("input-history").performScrollToNode(hasText("记录本机提问"))
        ui.onNodeWithText("记录本机提问").performClick()
        ui.runOnIdle {
            assertTrue(store.options(scope).local)
            assertFalse(store.options(scope).share)
        }
        ui.onNodeWithTag("input-history").performScrollToNode(hasText("清除本机输入历史"))
        ui.onNodeWithText("清除本机输入历史").performClick()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertEquals(2, store.load(scope).size) }
        ui.onNodeWithTag("input-history").performScrollToNode(hasText("清除本机输入历史"))
        ui.onNodeWithText("清除本机输入历史").performClick()
        ui.onNodeWithText("清除").performClick()
        ui.runOnIdle {
            assertTrue(store.load(scope).isEmpty())
            assertTrue(manager.controller.entries.isEmpty())
            assertEquals("未发的草稿", current.input)
        }
    }
}
