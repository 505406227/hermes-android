package app.hermes.android

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SessionLookupDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test fun typingAndLocalRetryStayOnPhoneOnlyExplicitLookupCanReachTheChosenBots() {
        val query = mutableStateOf("初始词")
        val channels = mutableStateOf(false)
        val selected = mutableStateOf<String?>("alpha")
        val offline = mutableStateOf(false)
        var localFails = false
        val local = object : LocalSessionSearchSource {
            override val revision = MutableStateFlow(0L)
            override suspend fun search(query: String): List<LocalSessionSearchHit> {
                check(!localFails)
                return emptyList()
            }
        }
        val posted = mutableListOf<Triple<String, String?, Boolean>>()
        val lookup = object : SessionLookup {
            override val participants = setOf("alpha", "beta")
            override fun canRead(hit: LocalSessionSearchHit) = true
            override fun canRead(hit: RemoteSessionSearchHit) = true
            override suspend fun search(
                query: String, profile: String?, external: Boolean, manual: Boolean,
            ): Result<RemoteSessionResults> {
                check(manual)
                posted += Triple(query, profile, external)
                return Result.success(RemoteSessionResults(emptyList()))
            }
        }
        ui.setContent {
            HermesTheme {
                SidebarSearchResults(
                    LocalPalette.current, query.value, emptyList(), local, {}, Modifier.fillMaxSize(),
                    remoteSearch = lookup, selectedBotProfile = selected.value, includeExternalChannels = channels.value,
                    onClearBotFilter = { selected.value = null }, isOffline = offline.value,
                )
            }
        }
        ui.onNodeWithText("本机没有匹配的会话").assertIsDisplayed()
        ui.onNodeWithText("实例搜索范围 · alpha · 私聊，含已归档").assertIsDisplayed()
        ui.runOnIdle {
            query.value = "本机"
            localFails = true
        }
        ui.onNodeWithText("本机记录暂时无法读取。").assertIsDisplayed()
        ui.runOnIdle { localFails = false }
        ui.onNodeWithText("重新搜索本机").performScrollTo().performClick()
        ui.onNodeWithText("本机没有匹配的会话").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, posted.size) }
        ui.onNodeWithText("在当前实例中搜索").performClick()
        ui.onNodeWithText("没有匹配的会话").assertIsDisplayed()
        ui.runOnIdle { assertEquals(Triple("本机", "alpha", false), posted.single()) }
        ui.onNodeWithText("在全部 Bot 中搜索").performScrollTo().performClick()
        ui.runOnIdle { channels.value = true }
        ui.onNodeWithText("实例搜索范围 · 2 个 Bot · 私聊和外部渠道，含已归档").assertIsDisplayed()
        ui.runOnIdle { offline.value = true }
        ui.onNodeWithText("当前仅搜索本机记录").assertIsDisplayed()
        ui.runOnIdle { offline.value = false }
        ui.onNodeWithText("在当前实例中搜索").assertIsDisplayed()
        ui.runOnIdle { assertEquals(1, posted.size) }
        ui.onNodeWithText("在当前实例中搜索").performClick()
        ui.runOnIdle { assertEquals(Triple("本机", null, true), posted.last()) }
        ui.runOnIdle { query.value = "新词" }
        ui.onNodeWithText("本机没有匹配的会话").assertIsDisplayed()
        ui.runOnIdle { assertEquals(2, posted.size) }
    }
}
