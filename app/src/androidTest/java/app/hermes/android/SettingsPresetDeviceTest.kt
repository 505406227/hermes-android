package app.hermes.android

import android.content.Context
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class SettingsPresetDeviceTest {
    @get:Rule val ui = createComposeRule()

    private enum class Screen { Welcome, Home, Guide }

    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val file = "test-preset-${UUID.randomUUID()}"
    private val prefs = target.getSharedPreferences(file, Context.MODE_PRIVATE)
    private val services = ServiceAvailability(routes = MutableStateFlow(NetworkEnvironment()))
    private val links = ProjectLinks(services, ProjectLinkHandlers(false, emptyList())) { error("Unexpected external navigation") }
    private val guide = OnboardingStore(prefs, "synthetic")
    private val narrowScroll = ScrollState(0)
    private var screen by mutableStateOf(Screen.Home)
    private var wide by mutableStateOf(false)
    private var minimal by mutableStateOf(false)
    private var storage by mutableStateOf(true)
    private var modules by mutableStateOf(true)
    private val visits = mutableListOf<ParityRoute>()

    @After
    fun cleanup() {
        services.retire()
        // Flush any pending apply() before deleting only this test's private file.
        assertTrue(prefs.edit().clear().commit())
        target.deleteSharedPreferences(file)
    }

    private fun mount() {
        ui.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                // Keep density constant across the resize, including on a phone-sized host.
                val scale = minOf(constraints.maxWidth / 800f, constraints.maxHeight / 560f)
                CompositionLocalProvider(LocalInterfacePreferences provides prefs, LocalDensity provides Density(scale, 1f)) {
                    HermesTheme(HermesThemePackSpec()) {
                        Box(Modifier.size(if (wide) 760.dp else 360.dp, 520.dp)) {
                            when (screen) {
                                Screen.Welcome -> ProjectWelcome(1, { error("Unexpected connection") }, links)
                                Screen.Home ->
                                    ManagementOverview(
                                        server = "本机",
                                        profile = "测试助手",
                                        mode = if (minimal) UsageMode.Minimal else UsageMode.Standard,
                                        scroll = narrowScroll,
                                        showCapabilities = true,
                                        showUsage = true,
                                        showStorage = storage,
                                        changeMode = true,
                                        status = {},
                                        onOpenLocal = { error("Unexpected local action $it") },
                                        onBack = { error("Back escaped settings") },
                                        onOpenArchive = { error("Unexpected archive action") },
                                        onSearch = { error("Unexpected search") },
                                        onOpenModule =
                                            if (modules) {
                                                { route ->
                                                    visits += route
                                                    if (route == ParityRoute.OnboardingReplay) screen = Screen.Guide
                                                }
                                            } else {
                                                null
                                            },
                                        phoneControlSlot = { index, count ->
                                            ProfileSettingsRow("允许操控手机", index = index, count = count) {
                                                error("Unexpected permission change")
                                            }
                                        },
                                    )
                                Screen.Guide ->
                                    OnboardingFlowScreen(
                                        store = guide,
                                        activeBot = "demo",
                                        availableBots = listOf("demo" to "测试助手"),
                                        exampleIssue = null,
                                        onUseExample = { error("Unexpected draft") },
                                        onSelectBot = { error("Unexpected bot change") },
                                        onManageBot = { error("Unexpected bot settings") },
                                        onOpen = { error("Unexpected integration") },
                                        onSwitchServer = { error("Unexpected server change") },
                                        onRefreshBots = { error("Unexpected refresh") },
                                        onReadProgress = null,
                                        onClose = { screen = Screen.Home },
                                    )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun tap(tag: String) {
        ui
            .onNodeWithTag(tag)
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
    }

    private fun choose(mode: InterfaceMode) {
        tap("interface-preset")
        tap("preset-${mode.name}")
        ui.onNodeWithText("菜单布局").assertDoesNotExist()
        ui.onNodeWithText("菜单布局 · ${mode.label}").assertExists()
        ui.runOnIdle { assertEquals(mapOf("standard_menu_preset" to mode.name), prefs.all) }
    }

    private fun checkRows(
        memory: Boolean,
        channels: Boolean,
        system: Boolean,
    ) {
        fun present(
            tag: String,
            expected: Boolean,
        ) {
            val row = ui.onNodeWithTag(tag)
            if (expected) row.assertExists() else row.assertDoesNotExist()
        }
        present("manage-MemoryAndSkills", memory)
        present("manage-Channels", channels)
        present("manage-SystemAndData", system)
    }

    private fun back() {
        ui.onNodeWithContentDescription(target.getString(R.string.navigate_back)).performClick()
    }

    @Test
    fun cancelAndAllThreePresetsChangeOnlyLayoutAndNeverGrantAccess() {
        mount()
        ui.onNodeWithText("常规设置").assertExists()
        for (query in listOf("快捷设置", "新手", "进阶", "完整功能", "会话菜单")) {
            assertEquals(1, filterLocalSettingsEntries(query).count { it.localPage == "preset" })
        }
        checkRows(memory = false, channels = false, system = false)
        tap("interface-preset")
        ui.onNodeWithTag("preset-Simple").assertIsSelected()
        ui.onNodeWithTag("preset-Advanced").assertIsNotSelected()
        ui.onNodeWithTag("preset-Full").assertIsNotSelected()
        ui.onNodeWithText("取消").performClick()
        ui.onNodeWithText("菜单布局").assertDoesNotExist()
        ui.runOnIdle { assertTrue(prefs.all.isEmpty()) }
        tap("advanced-settings")
        ui.onNodeWithText("记忆关系图").assertExists()
        ui.onNodeWithText("绑定 Telegram").assertExists()
        ui.onNodeWithText("运行日志").assertExists()
        back()
        checkRows(memory = false, channels = false, system = false)
        choose(InterfaceMode.Advanced)
        checkRows(memory = true, channels = false, system = false)
        tap("advanced-settings")
        ui.onNodeWithText("记忆关系图").assertDoesNotExist()
        ui.onNodeWithText("绑定 Telegram").assertExists()
        ui.onNodeWithText("运行日志").assertExists()
        back()
        choose(InterfaceMode.Full)
        ui.onNodeWithTag("advanced-settings").assertDoesNotExist()
        checkRows(memory = true, channels = true, system = true)
        choose(InterfaceMode.Simple)
        checkRows(memory = false, channels = false, system = false)
        ui.onNodeWithTag("manage-PhoneCapabilities").assertExists()
        ui.runOnIdle {
            assertTrue(SelfAppControlGuard.isProtected)
            assertTrue(visits.isEmpty())
        }
    }

    @Test
    fun resizingPreservesOpenChooserSubgroupAndIndependentHomeScroll() {
        mount()
        tap("interface-preset")
        ui.runOnIdle { wide = true }
        ui.onNodeWithTag("preset-Simple").assertIsSelected()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { wide = false }
        ui.onNodeWithTag("advanced-settings").performScrollTo()
        val offset = ui.runOnIdle { narrowScroll.value }
        assertTrue(offset > 0)
        ui.runOnIdle { wide = true }
        ui.onNodeWithTag("interface-preset").assertExists()
        tap("advanced-settings")
        ui.onNodeWithText("系统健康诊断").assertExists()
        ui.onNodeWithTag("interface-preset").assertExists()
        ui.runOnIdle {
            assertTrue(SelfAppControlGuard.isProtected)
            wide = false
        }
        ui.onNodeWithTag("interface-preset").assertDoesNotExist()
        ui.onNodeWithText("系统健康诊断").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertFalse(SelfAppControlGuard.isProtected) }
        back()
        ui.onNodeWithTag("advanced-settings").assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(SelfAppControlGuard.isProtected)
            assertEquals(offset, narrowScroll.value)
            assertTrue(visits.isEmpty())
        }
    }

    @Test
    fun welcomeAndReplayShareThePresetWithoutAutoConnectingOrWritingADraft() {
        screen = Screen.Welcome
        mount()
        ui.onNodeWithTag("project-disclosure").assertExists()
        ui.onNodeWithTag("official-mobile").assertExists()
        ui.onNodeWithText("感谢 Nous Research 和贡献者").assertExists()
        ui.onNodeWithText("试着聊一句").assertDoesNotExist()
        repeat(2) {
            tap("welcome-tutorial")
            ui.onNodeWithText("试着聊一句").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("按需开启手机能力").performScrollTo().assertIsDisplayed()
            tap("welcome-tutorial")
            ui.onNodeWithText("试着聊一句").assertDoesNotExist()
        }
        ui.runOnIdle { assertTrue(prefs.all.isEmpty()) }
        choose(InterfaceMode.Advanced)
        ui.runOnIdle { screen = Screen.Home }
        checkRows(memory = true, channels = false, system = false)
        repeat(2) {
            ui.onNodeWithText("使用指南").performScrollTo().performClick()
            ui.onNodeWithTag("usage-help").assertExists()
            ui.onNodeWithText("重看操作提示").performScrollTo().performClick()
            ui.onNodeWithText("试着聊一句").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("按需开启手机能力").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("发送前检查").performScrollTo().assertIsDisplayed()
            ui.onNodeWithText("收起操作提示").performScrollTo().performClick()
            if (it == 0) choose(InterfaceMode.Full) else ui.onNodeWithText("菜单布局 · 完整").assertExists()
            back()
            checkRows(memory = true, channels = true, system = true)
        }
        ui.runOnIdle {
            assertEquals(List(2) { ParityRoute.OnboardingReplay }, visits)
            assertEquals(OnboardingSnapshot(), guide.state.value)
        }
    }

    @Test
    fun fullPresetDoesNotInventModulesOrOverrideMinimalNavigation() {
        modules = false
        mount()
        choose(InterfaceMode.Full)
        checkRows(memory = true, channels = false, system = true)
        ui.onNodeWithTag("manage-Models").assertDoesNotExist()
        tap("manage-SystemAndData")
        ui.onNodeWithText("数据与存储").assertExists()
        ui.runOnIdle { storage = false }
        ui.onNodeWithText("数据与存储").assertDoesNotExist()
        ui.onNodeWithTag("interface-preset").assertExists()
        ui.runOnIdle { assertTrue(SelfAppControlGuard.isProtected) }
        ui.onNodeWithTag("manage-SystemAndData").assertDoesNotExist()
        ui.onNodeWithTag("advanced-settings").assertDoesNotExist()
        ui.runOnIdle {
            storage = true
            minimal = true
        }
        ui.onNodeWithText("使用模式").assertExists()
        ui.onNodeWithText("关于 Hermes").assertExists()
        ui.onNodeWithTag("interface-preset").assertDoesNotExist()
        ui.onNodeWithTag("advanced-settings").assertDoesNotExist()
        checkRows(memory = false, channels = false, system = false)
        ui.runOnIdle { minimal = false }
        ui.onNodeWithText("菜单布局 · 完整").assertExists()
        checkRows(memory = true, channels = false, system = true)
        ui.runOnIdle { assertTrue(visits.isEmpty()) }
    }

    @Test
    fun archiveAndAssistantInstructionsAreNotBuriedUnderVoice() {
        mount()
        tap("manage-VoiceAndLanguage")
        ui.onNodeWithText("朗读声音").assertExists()
        ui.onNodeWithText("系统提示词").assertDoesNotExist()
        ui.onNodeWithText("自动归档").assertDoesNotExist()
        back()
        tap("manage-Assistants")
        ui.onNodeWithText("系统提示词").performScrollTo().assertIsDisplayed()
        back()
        ui.onNodeWithTag("manage-mode").assertExists()
        tap("manage-ConversationArchive")
        ui.onNodeWithText("已归档").assertExists()
        ui.onNodeWithText("自动归档").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf(ParityRoute.AutoArchive), visits) }
    }

    @Test
    fun searchingTheDirectoryOnlyNavigatesWhenTheUserChoosesAResult() {
        val nav = MobileNavigation(HomePage.Chat, "user", 9)
        nav.overlay = NavigationOverlay.Directory
        var allow = false
        ui.setContent {
            CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                HermesTheme {
                    if (nav.overlay == NavigationOverlay.Directory) {
                        WorkspaceIndex(
                            keyboardHelp = false,
                            onOpenRoute = { error("Expected a local setting") },
                            onOpenCommandPalette = { error("Unexpected palette") },
                            onBack = { error("Unexpected back") },
                            onNavigate = { error("Unexpected tab") },
                            onOpenLocal = { page ->
                                nav.openDirectorySetting(page, "user", 9) { tab ->
                                    if (allow) nav.selectTab(tab, "alpha")
                                }
                            },
                        )
                    } else if (nav.managementPage.value == "preset") {
                        Column { InterfacePresetOptions { error("Unexpected choice") } }
                    }
                }
            }
        }
        val input = ui.onNodeWithTag("directory-search")
        input.performClick().performTextReplacement("会话菜单")
        input.performImeAction()
        input.assertIsNotFocused()
        ui.runOnIdle { assertEquals(NavigationOverlay.Directory, nav.overlay) }
        ui.onNodeWithText("快捷设置").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(NavigationOverlay.Directory, nav.overlay)
            assertTrue(nav.managementPage.value.isEmpty())
            allow = true
        }
        ui.onNodeWithText("快捷设置").performScrollTo().performClick()
        ui.onNodeWithTag("preset-Simple").assertIsSelected()
        ui.runOnIdle {
            assertEquals(HermesWorkspace.Settings("alpha"), nav.workspace)
            assertEquals("preset", nav.managementPage.value)
            assertTrue(prefs.all.isEmpty())
        }
    }
}
