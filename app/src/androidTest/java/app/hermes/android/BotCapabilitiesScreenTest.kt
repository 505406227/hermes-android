package app.hermes.android

import android.content.Context
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

class BotCapabilitiesScreenTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun rendersAuthorizedEmptySkillsMissingMcpAndDeniedMemoryIndependently() {
        val runtime = RuntimeSummary(instanceId = "worker-42", authorityEpoch = "8", profileId = "/srv/private/profile")
        ui.setContent {
            HermesTheme {
                BotProfileCapabilities(
                    profile = "review",
                    label = "审阅 Bot",
                    snapshot =
                        ProfileCapabilitySnapshot(
                            runtimeSummary = runtime,
                            skills = emptyList(),
                            mcpError = "服务器未提供此 Bot 的 MCP 配置摘要",
                            memoryError = "当前账号无权查看此能力",
                        ),
                    onRefresh = {},
                    onBack = {},
                )
            }
        }
        ui.onNodeWithText("审阅 Bot", substring = true).assertIsDisplayed()
        for (text in listOf("worker-42", "只读清单", "刷新", "技能目录")) {
            ui.onAllNodesWithText(text).assertCountEquals(0)
        }
        ui.onNodeWithText("暂无技能").assertIsDisplayed()
        ui.onNodeWithText("MCP").performClick()
        ui.onAllNodesWithText("配置摘要", substring = true).assertCountEquals(0)
        ui.onNodeWithText("暂不可用").assertIsDisplayed()
        ui.onNodeWithText("记忆").performClick()
        ui.onNodeWithText("无权查看").assertIsDisplayed()
        ui.onAllNodesWithText("/srv/private/profile", substring = true).assertCountEquals(0)
    }

    @Test
    fun ignoresAnOlderProfilesSnapshotUntilTheSelectedProfilesSnapshotArrives() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsName = "capabilities-test-" + UUID.randomUUID()
        val preferences = BotProfilePreferences(context.getSharedPreferences(prefsName, Context.MODE_PRIVATE), "https://dashboard.invalid")
        val reads = mutableListOf<Pair<String, Boolean>>()
        val source = mutableStateOf("other")
        val sourceSnapshot = mutableStateOf(ProfileCapabilitySnapshot(skills = listOf(SkillCapabilityItem("private-other-model"))))
        val storeRef = AtomicReference<BotProfileStore?>(null)
        try {
            ui.setContent {
                val client = remember { BotProfileClient { _, _, _ -> error("unexpected profile read") } }
                val profiles = remember { BotProfileStore(client, { NativeProfileDirectory("review", listOf("review", "other")) }) }
                storeRef.set(profiles)
                LaunchedEffect(profiles) { profiles.refreshDirectory() }
                DisposableEffect(profiles) { onDispose(profiles::close) }
                HermesTheme {
                    ProfileSettingsScreen(
                        store = profiles,
                        profile = "review",
                        preferences = preferences,
                        onBack = {},
                        onSignOut = {},
                        snapshotProfile = source.value,
                        capabilitySnapshot = sourceSnapshot.value,
                        onRefreshCapabilities = { profile, manual -> reads += profile to manual },
                    )
                }
            }
            ui.waitUntil(5_000L) { storeRef.get()?.directoryVerified == true }
            ui.onAllNodesWithText("private-other-model", substring = true).assertCountEquals(0)
            ui.onNodeWithTag("manage-Assistants").performScrollTo().performClick()
            ui.onNodeWithText("助手能干什么").performScrollTo().performClick()
            ui.onAllNodesWithText("private-other-model", substring = true).assertCountEquals(0)
            ui.runOnIdle {
                source.value = "review"
                sourceSnapshot.value = ProfileCapabilitySnapshot(skills = listOf(SkillCapabilityItem("review-skill")))
            }
            ui.onNodeWithText("review-skill").assertIsDisplayed()
            ui.onAllNodesWithText("private-other-model", substring = true).assertCountEquals(0)
            ui.onNodeWithTag("skill-results").performTouchInput { swipeDown() }
            ui.runOnIdle { assertEquals(listOf("review" to false, "review" to true), reads) }
        } finally {
            context.deleteSharedPreferences(prefsName)
        }
    }

    @Test
    fun skillDirectoryGroupsByRawNameAndResetsAfterRefreshWhileMemoryStaysReadOnly() {
        val all =
            listOf(
                SkillCapabilityItem("临时记录", " ", "保存原始记录", true),
                SkillCapabilityItem("路线", "research", "查看路线"),
                SkillCapabilityItem("晴雨", "research", "分析天气", true),
                SkillCapabilityItem("收藏", "trail-kit", enabled = true),
                SkillCapabilityItem("日记", "trail-kit", enabled = true),
                SkillCapabilityItem("补给", "trail-kit"),
            )
        val rows = mutableStateOf(all)
        val account = mutableStateOf("trail")
        ui.setContent {
            HermesTheme {
                BotProfileCapabilities(
                    profile = account.value,
                    label = account.value,
                    snapshot =
                        ProfileCapabilitySnapshot(
                            skills = rows.value,
                            mcpServers = emptyList(),
                            memorySummary = MemoryCapabilitySummary("内置记忆", builtinSizes = mapOf("USER.md" to 9L, "MEMORY.md" to 17L)),
                        ),
                    onRefresh = null,
                    onBack = {},
                )
            }
        }

        fun tap(text: String) = ui.onNodeWithText(text).performClick()

        fun missing(text: String) = ui.onAllNodesWithText(text).assertCountEquals(0)
        ui.onNodeWithText("已启用 4 / 6").assertIsDisplayed()
        missing("MEMORY.md")
        val query = ui.onNodeWithTag("skill-search")
        query.performTextReplacement("天气")
        ui.onNodeWithText("晴雨").assertExists()
        missing("路线")
        ui.onNodeWithContentDescription("清空搜索").performClick()
        ui.onNodeWithText("路线").assertExists()
        tap("全部分类")
        ui.onNode(hasText("研究分析") and hasClickAction()).performClick()
        ui.onNodeWithText("路线").performScrollTo().assertIsDisplayed()
        missing("临时记录")
        ui.onAllNodesWithText("研究分析").assertCountEquals(1)
        query.performTextReplacement("其他分类")
        ui.onNodeWithText("没有匹配的技能").assertExists()
        tap("清除筛选")
        ui.onNodeWithText("临时记录").assertExists()
        tap("全部分类")
        ui.onNode(hasText("研究分析") and hasClickAction()).performClick()
        tap("研究分析")
        ui.onNode(hasText("未分类") and hasClickAction()).performClick()
        missing("晴雨")
        ui.onNodeWithText("临时记录").assertExists()
        ui.runOnIdle { rows.value = all.drop(1) }
        ui.onNodeWithText("全部分类").assertExists()
        ui.onNodeWithText("路线").assertExists()
        ui.runOnIdle { rows.value = all.takeLast(3) }
        missing("全部分类")
        ui.onNodeWithText("已启用 2 / 3").assertExists()
        tap("记忆")
        ui.onNodeWithText("17 B").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("9 B").assertExists()
        ui.runOnIdle {
            account.value = "new"
            rows.value = all
        }
        missing("MEMORY.md")
        ui.onNodeWithText("全部分类").assertExists()
    }
}
