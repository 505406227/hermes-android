package app.hermes.android

import android.content.Context
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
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
    private var locale by mutableStateOf(HermesLocale.ZH_CN)
    private var direction by mutableStateOf<LayoutDirection?>(null)
    private var submitExample: (String) -> AppStringKey? = { error("Unexpected draft") }
    private var readProgress: (suspend () -> AppStringKey)? = null
    private var serverEntry by mutableStateOf<SettingsServerEntry?>(null)
    private var overviewTheme by mutableStateOf(HermesThemePackSpec())
    private var wide by mutableStateOf(false)
    private var short by mutableStateOf(false)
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
        target.deleteSharedPreferences("mo.workspaces." + UUID.nameUUIDFromBytes(file.toByteArray()))
    }

    private fun mount(
        largeType: Boolean = false,
        activeHost: () -> GuidanceHost? = { null },
    ) {
        ui.setContent {
            val host = activeHost()
            if (host != null) GuidanceDriver(host)
            BoxWithConstraints(Modifier.fillMaxSize()) {
                // Keep density constant across the resize, including on a phone-sized host.
                val scale = minOf(constraints.maxWidth / 800f, constraints.maxHeight / 560f)
                val layout = direction ?: if (locale.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(
                    LocalInterfacePreferences provides prefs,
                    LocalDensity provides Density(scale, if (largeType) 1.8f else 1f),
                    LocalHermesLocale provides locale,
                    LocalLayoutDirection provides layout,
                ) {
                    HermesTheme(overviewTheme) {
                        val width =
                            when {
                                wide -> 760.dp
                                largeType -> 300.dp
                                else -> 360.dp
                            }
                        Box(Modifier.size(width, if (short) 300.dp else 520.dp)) {
                            when (screen) {
                                Screen.Welcome -> ProjectWelcome(1, { error("Unexpected connection") }, links)
                                Screen.Home ->
                                    ManagementOverview(
                                        server = serverEntry?.name ?: "本机",
                                        profile = "测试助手",
                                        mode = if (minimal) UsageMode.Minimal else UsageMode.Standard,
                                        scroll = narrowScroll,
                                        showCapabilities = true,
                                        showUsage = true,
                                        showStorage = storage,
                                        changeMode = true,
                                        status = { serverEntry?.let { ServerConnection(it) } },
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
                                        store = host?.store ?: guide,
                                        activeBot = "demo",
                                        availableBots = listOf("demo" to "测试助手"),
                                        exampleIssue = null,
                                        onUseExample = submitExample,
                                        onSelectBot = { error("Unexpected bot change") },
                                        onManageBot = { error("Unexpected bot settings") },
                                        onOpen = { error("Unexpected integration") },
                                        onSwitchServer = { error("Unexpected server change") },
                                        onRefreshBots = { error("Unexpected refresh") },
                                        onReadProgress = readProgress,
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
        ui.onNodeWithText("菜单布局 · ${AppStrings.resolve(HermesLocale.ZH_CN, mode.labelKey)}").assertExists()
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
    fun aLiveLocaleChangeKeepsTheSelectedLayoutAndMovesTheRightGroups() {
        locale = HermesLocale.EN
        mount()
        ui.onNodeWithText("General settings").assertExists()
        tap("interface-preset")
        ui.onNodeWithTag("preset-Simple").assertIsSelected().assert(hasText("Show all actions", substring = true))
        ui.runOnIdle { locale = HermesLocale.AR }
        ui.onNodeWithText("تخطيط القائمة").assertExists()
        ui.onNodeWithTag("preset-Simple").assertIsSelected().assert(hasText("عرض كل الإجراءات", substring = true))
        tap("preset-Advanced")
        ui.onNodeWithText("تخطيط القائمة · متقدم").assertExists()
        ui.onNodeWithText("الذاكرة والمهارات").assertExists()
        tap("advanced-settings")
        ui.onNodeWithText("ربط تطبيقات المراسلة").assertExists()
        ui.onNodeWithText("الذاكرة والمهارات").assertDoesNotExist()
        ui.runOnIdle { locale = HermesLocale.EN }
        ui.onNodeWithText("Advanced settings").assertExists()
        ui.onNodeWithText("Chat integrations").assertExists()
        back()
        ui.onNodeWithText("Menu layout · Advanced").assertExists()
        ui.runOnIdle { assertEquals(mapOf("standard_menu_preset" to "Advanced"), prefs.all) }
    }

    @Test
    fun aWelcomeGuideCanChangeLanguageWithoutChangingSettingsOrConnecting() {
        screen = Screen.Welcome
        locale = HermesLocale.EN
        mount()
        val toggle = ui.onNodeWithTag("welcome-tutorial")
        assertEquals("Collapsed", toggle.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        tap("welcome-tutorial")
        ui.onNodeWithText("Choose a connection").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { locale = HermesLocale.AR }
        assertEquals("موسع", toggle.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        ui.onNodeWithText("اختر طريقة الاتصال").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("اسمح بالوصول إلى الهاتف عند الحاجة").performScrollTo().assertIsDisplayed()
        tap("welcome-tutorial")
        ui.onNodeWithText("اختر طريقة الاتصال").assertDoesNotExist()
        assertEquals("مطوي", toggle.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        ui.runOnIdle {
            assertTrue(prefs.all.isEmpty())
            assertTrue(visits.isEmpty())
        }
    }

    @Test
    fun sidePanelTipFollowsTheGestureDirectionEvenWhenTheLanguageFallsBackToEnglish() {
        screen = Screen.Guide
        locale = HermesLocale.EN
        mount()
        ui.onNodeWithText("Review tips").performScrollTo().performClick()
        val toLeft = ui.onNodeWithText("swipe left from the right half", substring = true)
        val toRight = ui.onNodeWithText("swipe right from the left half", substring = true)
        toLeft.performScrollTo().assertIsDisplayed()
        toRight.assertDoesNotExist()
        ui.runOnIdle { direction = LayoutDirection.Rtl }
        toLeft.assertDoesNotExist()
        toRight.performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            direction = null
            locale = HermesLocale.AR
        }
        toRight.assertDoesNotExist()
        ui.onNodeWithText("اسحب إلى اليمين من النصف الأيسر", substring = true).performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(visits.isEmpty())
            assertTrue(prefs.all.isEmpty())
        }
    }

    @Test
    fun theExampleInsertedAfterALocaleChangeIsTheOneVisibleOnScreen() {
        val drafts = mutableListOf<String>()
        val prompt = "اكتب مسودة تذكير بمهامي كل يوم اثنين. اعرض المسودة عليّ أولا ولا تنشئ مهمة الآن."
        screen = Screen.Guide
        locale = HermesLocale.EN
        submitExample = {
            drafts += it
            null
        }
        mount()
        ui.onNodeWithText("Try a sample message").performScrollTo().performClick()
        ui.onNodeWithText("Draft a weekly reminder").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { locale = HermesLocale.AR }
        ui.onNodeWithText(prompt).performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertTrue(drafts.isEmpty()) }
        val button = ui.onNodeWithTag("use-example-automate_routine")
        button.assert(hasContentDescription("صياغة تذكير أسبوعي", substring = true))
        button.assert(hasContentDescription("demo", substring = true))
        button.performScrollTo().assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf(prompt), drafts)
            assertTrue(visits.isEmpty())
        }
    }

    @Test
    fun switchingLanguageRendersTheSameFailedDraftWithoutTryingAgain() {
        var attempts = 0
        screen = Screen.Guide
        locale = HermesLocale.EN
        submitExample = {
            attempts++
            AppStringKey.GUIDE_SAVE_DRAFT
        }
        mount()
        ui.onNodeWithText("Try a sample message").performScrollTo().performClick()
        val add = ui.onNodeWithTag("use-example-plan_day")
        add.performScrollTo().performClick()
        val error = ui.onNodeWithText("Could not save the draft.", substring = true)
        error.performScrollTo().assertIsDisplayed()
        ui.runOnIdle { locale = HermesLocale.AR }
        error.assertDoesNotExist()
        ui.onNodeWithText("تعذّر حفظ المسودة.", substring = true).performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(1, attempts)
            locale = HermesLocale.ZH_CN
        }
        ui.onNodeWithText("未能保存草稿。请检查手机存储后重试。").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(1, attempts)
            assertTrue(visits.isEmpty())
        }
        add.performScrollTo().performClick()
        ui.runOnIdle { assertEquals(2, attempts) }
    }

    @Test
    fun anExplicitDesktopCheckFollowsLocaleChangesWithoutStartingAnotherRead() {
        val outcome = kotlinx.coroutines.CompletableDeferred<AppStringKey>()
        var reads = 0
        screen = Screen.Guide
        locale = HermesLocale.EN
        readProgress = {
            reads++
            outcome.await()
        }
        mount()
        ui.runOnIdle { assertEquals(0, reads) }
        ui.onNodeWithText("Check desktop setup progress").performScrollTo().performClick()
        ui.onNodeWithText("Loading").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(1, reads)
            locale = HermesLocale.AR
        }
        ui.onNodeWithText("جار التحميل").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertTrue(outcome.complete(AppStringKey.GUIDE_DESKTOP_RUNNING)) }
        ui.onNodeWithText("إعداد نسخة سطح المكتب جارٍ.").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { locale = HermesLocale.ZH_CN }
        ui.onNodeWithText("桌面端引导进行中。").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertEquals(1, reads) }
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
        ui.onNodeWithText("本机所有账号", substring = true).assertExists()
        ui.onNodeWithTag("preset-Simple").assert(hasText("「展开全部操作」", substring = true))
        ui.onNodeWithTag("preset-Advanced").assert(hasText("「整理与更多操作」", substring = true))
        ui.onNodeWithTag("preset-Full").assert(hasText("「对话工具」", substring = true))
        for (mode in InterfaceMode.entries) {
            val option = ui.onNodeWithTag("preset-${mode.name}").performScrollTo().assertIsDisplayed()
            option.assert(hasText(AppStrings.resolve(HermesLocale.ZH_CN, mode.labelKey)))
            option.assert(hasText(AppStrings.resolve(HermesLocale.ZH_CN, mode.descriptionKey)))
            assertEquals(Role.RadioButton, option.fetchSemanticsNode().config[SemanticsProperties.Role])
        }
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
    fun welcomeKeepsExpandedGuideAndReadingPositionWhenReturningFromAbout() {
        lateinit var dispatcher: OnBackPressedDispatcher
        val restoration = StateRestorationTester(ui)
        restoration.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                HermesTheme(HermesThemePackSpec()) {
                    Box(Modifier.size(360.dp, 520.dp)) {
                        ProjectWelcome(1, { error("Unexpected connection") }, links)
                    }
                }
            }
        }
        choose(InterfaceMode.Advanced)
        tap("welcome-tutorial")
        repeat(2) { visit ->
            val about = ui.onNodeWithText("关于 Hermes").performScrollTo().assertIsDisplayed()
            val top = about.fetchSemanticsNode().boundsInRoot.top
            about.performClick()
            ui.onNodeWithText("项目缘起").performScrollTo().assertIsDisplayed()
            if (visit == 0) {
                back()
            } else {
                restoration.emulateSavedInstanceStateRestore()
                ui.onNodeWithText("项目缘起").assertIsDisplayed()
                ui.runOnIdle { dispatcher.onBackPressed() }
            }
            // Do not scroll until the restored position has been checked.
            val returned = ui.onNodeWithText("关于 Hermes").assertIsDisplayed()
            assertEquals(top, returned.fetchSemanticsNode().boundsInRoot.top, 1f)
            ui.onNodeWithText("收起入门指南").assertExists()
            ui.onNodeWithText("试着聊一句").assertExists()
            ui.onNodeWithText("按需开启手机能力").assertExists()
            ui.onNodeWithText("菜单布局 · 进阶").assertExists()
            ui.runOnIdle { assertEquals(mapOf("standard_menu_preset" to "Advanced"), prefs.all) }
        }
        tap("welcome-tutorial")
        ui.onNodeWithText("试着聊一句").assertDoesNotExist()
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
            val heading = ui.onNodeWithText("按需开启手机能力").performScrollTo().assertIsDisplayed()
            assertTrue(heading.fetchSemanticsNode().config.contains(SemanticsProperties.Heading))
            ui
                .onNodeWithText("在标准界面打开「设置」里的「使用指南」，点「重看操作提示」", substring = true)
                .performScrollTo()
                .assertIsDisplayed()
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
    fun translatedFirstUseRetainsBothChoicesAndTheOfficialListingWithoutOpeningAnything() {
        screen = Screen.Welcome
        locale = HermesLocale.EN
        short = true
        mount()
        ui.onNodeWithTag("project-disclosure").assert(hasText("unofficial", substring = true))
        ui.onNodeWithTag("welcome-local").performScrollTo().assert(hasText("Run on this phone"))
        ui.onNodeWithTag("welcome-remote").performScrollTo().assert(hasText("Connect to a server"))
        ui.onNodeWithText("Shared items (1). Connect to add them to a draft.").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Thanks to Nous Research and the Hermes Agent contributors").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Copy official app link").performScrollTo().assertIsDisplayed()
        tap("welcome-tutorial")
        ui.runOnIdle { locale = HermesLocale.AR }
        ui.onNodeWithTag("project-disclosure").assert(hasText("غير رسمي", substring = true))
        ui.onNodeWithTag("welcome-local").performScrollTo().assert(hasText("تشغيل على هذا الهاتف"))
        ui.onNodeWithTag("welcome-remote").performScrollTo().assert(hasText("اتصل بخادم موجود"))
        ui.onNodeWithText("يتوفر تطبيق رسمي للهواتف من Hermes Agent.").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("نسخ رابط التطبيق الرسمي").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("اختر طريقة الاتصال").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(visits.isEmpty())
            assertTrue(prefs.all.isEmpty())
        }
    }

    @Test
    fun compactHeightShowsOnlyOneStandardSearchAndKeepsMinimalChatPrivate() {
        short = true
        wide = true
        minimal = true
        mount()
        val icon = ui.onNodeWithContentDescription("搜索对话和功能")
        val capsule = ui.onNodeWithTag("manage-search-bar")
        icon.assertDoesNotExist()
        capsule.assertDoesNotExist()
        ui.runOnIdle { minimal = false }
        icon.assertIsDisplayed()
        capsule.assertDoesNotExist()
        ui.runOnIdle { wide = false }
        icon.assertIsDisplayed()
        capsule.assertDoesNotExist()
        ui.runOnIdle { minimal = true }
        icon.assertDoesNotExist()
        capsule.assertDoesNotExist()
        ui.runOnIdle {
            wide = true
            short = false
            minimal = false
        }
        icon.assertDoesNotExist()
        capsule.assertIsDisplayed()
    }

    @Test
    fun theLocalInstanceKeepsItsIdentityAcrossChatAndSettingsWhenTheLanguageChanges() {
        val origin = "local:test"
        var locale by mutableStateOf(HermesLocale.EN)
        var active by mutableStateOf(false)
        val selected = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalHermesLocale provides locale) {
                    val name = hermesString(AppStringKey.TOP_THIS_PHONE)
                    val entry = SettingsServerEntry(origin, name, name, isLocal = true, isCurrent = active, signedIn = active)
                    Column {
                        ConversationRecipient(name, null)
                        PhoneServerRow(entry, 0, 1) { selected += entry.originKey }
                    }
                }
            }
        }
        val label = ui.onNodeWithTag("chat-instance")
        label.assert(hasText("This phone"))
        ui.onNodeWithText("Run on this phone").assertIsDisplayed()
        ui.runOnIdle { locale = HermesLocale.AR }
        label.assert(hasText("هذا الهاتف"))
        ui.onNodeWithText("Run on this phone").assertDoesNotExist()
        ui.runOnIdle { assertTrue(selected.isEmpty()) }
        ui.onNodeWithText("التشغيل على هذا الهاتف").performClick()
        ui.runOnIdle {
            assertEquals(listOf(origin), selected)
            active = true
        }
        ui.onNodeWithText("قيد التشغيل").assertIsDisplayed()
        ui.runOnIdle { locale = HermesLocale.ZH_CN }
        label.assert(hasText("本机"))
        ui.onNodeWithText("运行中").assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf(origin), selected) }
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
    fun unreadablePreferencesHaveSafeDefaultsUntilAnExplicitChoice() {
        val preset = "standard_menu_preset"
        val tips = "onboarding_state_v1:wrong-type"
        val mode = "transcript_display_mode"
        val revision = "transcript_display_revision"
        val editor =
            prefs
                .edit()
                .putInt(preset, 3)
                .putBoolean(tips, true)
                .putInt(mode, 2)
                .putString(revision, "unknown")
        assertTrue(editor.putString("unrelated", "keep").commit())
        val before = prefs.all
        val damaged = OnboardingStore(prefs, "wrong-type")
        val display = TranscriptDisplaySettings(prefs)
        assertFalse(damaged.state.value.hintsEnabled)
        assertFalse(damaged.tryShow(GuidanceCue.Unread, 1_000L))
        assertEquals(TranscriptDisplayChoice(), display.choice)
        ui.setContent {
            CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                HermesTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        InterfacePresetOptions {}
                    }
                }
            }
        }
        ui.onNodeWithTag("preset-Simple").assertIsSelected()
        ui.runOnIdle {
            assertEquals(before, prefs.all)
            prefs.edit().putString(preset, "future-layout").apply()
        }
        ui.onNodeWithTag("preset-Simple").assertIsSelected()
        ui.runOnIdle {
            assertEquals("future-layout", prefs.getString(preset, null))
            prefs.edit().putString(preset, "Advanced").apply()
        }
        ui.onNodeWithTag("preset-Advanced").assertIsSelected()
        ui.runOnIdle { prefs.edit().putBoolean(preset, false).apply() }
        ui.onNodeWithTag("preset-Simple").assertIsSelected()
        ui.onNodeWithTag("preset-Full").performScrollTo().performClick()
        ui.onNodeWithTag("preset-Full").assertIsSelected()
        ui.runOnIdle {
            assertTrue(prefs.getBoolean(tips, false))
            assertEquals("Full", prefs.getString(preset, null))
            display.select(TranscriptDisplayMode.Expanded)
            damaged.setHintsEnabled(true)
            assertTrue(OnboardingStore(prefs, "wrong-type").state.value.hintsEnabled)
            assertEquals(TranscriptDisplayChoice(TranscriptDisplayMode.Expanded, 1), TranscriptDisplaySettings(prefs).choice)
            assertEquals("keep", prefs.getString("unrelated", null))
        }
    }

    @Test
    fun archiveAndAssistantInstructionsAreNotBuriedUnderVoice() {
        mount()
        val chat = ui.onNodeWithText("聊天与提醒").fetchSemanticsNode()
        val archive = ui.onNodeWithTag("manage-ConversationArchive").fetchSemanticsNode()
        val voice = ui.onNodeWithTag("manage-VoiceAndLanguage").fetchSemanticsNode()
        val gap = archive.positionInRoot.y - chat.positionInRoot.y - chat.size.height
        assertTrue(gap in -1f..(chat.size.height / 3f))
        assertTrue(archive.positionInRoot.y < voice.positionInRoot.y)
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
    fun changingLayoutInsideGeneralRetainsTheScrolledSectionAndItsBackStack() {
        val preferences = BotProfilePreferences(prefs, file)
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("Unexpected server read") },
                { NativeProfileDirectory("alpha", listOf("alpha")) },
            )
        val page = mutableStateOf(SettingsSectionLink.General.page)
        lateinit var dispatcher: OnBackPressedDispatcher
        ui.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            DisposableEffect(profiles) { onDispose(profiles::close) }
            CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                HermesTheme {
                    Box(Modifier.size(360.dp, 300.dp)) {
                        ProfileSettingsScreen(
                            store = profiles,
                            profile = "alpha",
                            preferences = preferences,
                            managementPage = page,
                            homeScroll = narrowScroll,
                            onBack = { error("Back escaped settings") },
                            onSignOut = { error("Unexpected sign out") },
                            onUsageMode = { error("Unexpected mode change") },
                            onOpenModule = { error("Unexpected module") },
                        )
                    }
                }
            }
        }
        ui.onNodeWithText("常规设置").assertIsDisplayed()
        ui.onNodeWithTag("manage-Assistants").assertDoesNotExist()
        val list = ui.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("interface-preset")))

        fun offset(): Float {
            val range = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            return ui.runOnIdle { range.value() }
        }

        // Keep the first row tappable. Never scroll it into view during the position checks.
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 12f) }
        val before = offset()
        assertTrue(before > 0f)
        for (mode in listOf(InterfaceMode.Advanced, InterfaceMode.Full, InterfaceMode.Simple)) {
            ui.onNodeWithTag("interface-preset").assertIsDisplayed().performClick()
            tap("preset-${mode.name}")
            ui.onNodeWithText("菜单布局 · ${AppStrings.resolve(HermesLocale.ZH_CN, mode.labelKey)}").assertIsDisplayed()
            ui.onNodeWithText("常规设置").assertIsDisplayed()
            ui.onNodeWithTag("manage-Assistants").assertDoesNotExist()
            ui.runOnIdle { assertEquals("settings-detail", page.value) }
            assertEquals(before, offset(), 1f)
        }
        tap("manage-VoiceAndLanguage")
        ui.onNodeWithText("朗读声音").assertExists()
        back()
        ui.onNodeWithText("常规设置").assertIsDisplayed()
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onNodeWithTag("manage-Assistants").assertExists()
        ui.runOnIdle {
            assertEquals("", page.value)
            assertEquals(0, narrowScroll.value)
        }
    }

    @Test
    fun switchingToSimpleOnWideSettingsRetiresTheDisplacedDetailAndFilter() {
        wide = true
        short = true
        mount()
        choose(InterfaceMode.Full)
        tap("manage-SystemAndData")
        ui.onNodeWithText("运行日志").assertExists()
        ui.onNodeWithTag("management-list").assertDoesNotExist()
        val left = ui.onNodeWithTag("interface-preset").performScrollTo().assertIsDisplayed()
        val pane = ui.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("interface-preset")))
        val before = pane.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        val top = ui.runOnIdle { before.value() }
        assertTrue(top > 0f)
        left.performClick()
        tap("preset-Simple")
        ui.onNodeWithText("运行日志").assertDoesNotExist()
        ui.onNodeWithTag("management-list").assertExists()
        ui.onNodeWithTag("manage-SystemAndData").assertDoesNotExist()
        left.assertIsDisplayed()
        val after = pane.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        ui.runOnIdle { assertEquals(top, after.value(), 1f) }
        tap("advanced-settings")
        ui.onNodeWithText("记忆关系图").assertExists()
        choose(InterfaceMode.Advanced)
        ui.onNodeWithText("记忆关系图").assertDoesNotExist()
        ui.onNodeWithText("运行日志").assertDoesNotExist()
        ui.onNodeWithTag("manage-MemoryAndSkills").assertExists()
        choose(InterfaceMode.Full)
        ui.onNodeWithText("运行日志").assertDoesNotExist()
        ui.onNodeWithTag("manage-SystemAndData").assertExists()
        ui.runOnIdle { assertTrue(visits.isEmpty()) }
    }

    @Test
    fun actualChildPagesReturnToTheSameSectionAndDiscardItOnProfileChange() {
        val preferences = BotProfilePreferences(prefs, file)
        var roster = listOf("alpha", "beta")
        val profiles =
            BotProfileStore(
                BotProfileClient { _, _, _ -> error("Unexpected server read") },
                { NativeProfileDirectory(roster.first(), roster) },
            )
        val access =
            StorageAccess(
                file,
                PersonalSettingsStore(preferences, TranscriptDisplaySettings(prefs), HermesThemePreferences(prefs)),
                LocalSessionSearch.forTesting(file),
                WorkspaceReadStores(target, file),
                TemporaryFiles(target.cacheDir.resolve(file), target.filesDir.resolve(file)),
                current = { true },
            )
        val page = mutableStateOf("")
        var profile by mutableStateOf<String?>(null)
        lateinit var dispatcher: OnBackPressedDispatcher
        ui.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            DisposableEffect(profiles) { onDispose(profiles::close) }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val scale = minOf(constraints.maxWidth / 360f, constraints.maxHeight / 520f)
                CompositionLocalProvider(LocalInterfacePreferences provides prefs, LocalDensity provides Density(scale, 1f)) {
                    HermesTheme {
                        Box(Modifier.size(360.dp, 520.dp)) {
                            ProfileSettingsScreen(
                                store = profiles,
                                profile = profile,
                                preferences = preferences,
                                managementPage = page,
                                homeScroll = narrowScroll,
                                storage = access,
                                onBack = { error("Back escaped settings") },
                                onSignOut = { error("Unexpected sign out") },
                                onOpenModule = { error("Unexpected module") },
                                phoneControlSlot = { _, _ -> },
                                onUsageMode = { error("Unexpected mode change") },
                            )
                        }
                    }
                }
            }
        }
        ui.runOnIdle { page.value = SettingsSectionLink.General.page }
        ui.onNodeWithText("常规设置").assertIsDisplayed()
        // No previous selection. Both late defaults and the matching explicit selection
        // must keep the section the user just opened while the first roster was pending.
        runBlocking { profiles.refreshDirectory() }
        ui.onNodeWithTag("manage-Assistants").assertDoesNotExist()
        ui.runOnIdle { profile = "alpha" }
        ui.onNodeWithTag("manage-Assistants").assertDoesNotExist()
        ui.runOnIdle { assertEquals("settings-detail", page.value) }
        back()
        tap("advanced-settings")
        ui
            .onNodeWithText("数据与存储")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.runOnIdle {
            assertEquals("storage", page.value)
            dispatcher.onBackPressed()
        }
        ui.onNodeWithText("高级设置").assertIsDisplayed()
        ui.onNodeWithText("数据与存储").assertIsDisplayed()
        back()
        ui.onNodeWithTag("advanced-settings").assertIsDisplayed()
        tap("manage-Assistants")
        ui.onNodeWithText("系统提示词").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("phone", page.value) }
        back()
        ui.onNodeWithText("当前助手设置").assertExists()
        ui.runOnIdle { profile = "beta" }
        ui.onNodeWithTag("manage-Assistants").assertExists()
        ui.onNodeWithText("当前助手设置").assertDoesNotExist()
        ui.runOnIdle { profile = "alpha" }
        ui.onNodeWithText("当前助手设置").assertDoesNotExist()
        tap("manage-Assistants")
        ui.onNodeWithText("当前助手设置").assertExists()
        roster = listOf("beta")
        runBlocking { profiles.refreshDirectory() }
        ui.onNodeWithText("当前助手设置").assertDoesNotExist()
        roster = listOf("alpha", "beta")
        runBlocking { profiles.refreshDirectory() }
        ui.onNodeWithText("当前助手设置").assertDoesNotExist()

        ui.runOnIdle { page.value = SettingsSectionLink.General.page }
        ui.onNodeWithText("常规设置").assertIsDisplayed()
        ui.onNodeWithTag("manage-Assistants").assertDoesNotExist()
        tap("manage-VoiceAndLanguage")
        ui.onNodeWithText("朗读声音").assertExists()
        back()
        ui.onNodeWithText("常规设置").assertIsDisplayed()
        ui.onNodeWithTag("manage-Assistants").assertDoesNotExist()
        back()
        choose(InterfaceMode.Advanced)
        ui.runOnIdle { page.value = SettingsSectionLink.Advanced.page }
        ui.onNodeWithText("高级设置").assertIsDisplayed()
        ui.onNodeWithText("记忆关系图").assertDoesNotExist()
        ui.onNodeWithText("运行日志").assertExists()
        back()
        choose(InterfaceMode.Full)
        ui.runOnIdle { page.value = SettingsSectionLink.Advanced.page }
        ui.onNodeWithText("高级设置").assertIsDisplayed()
        ui.onNodeWithText("运行日志").performScrollTo().assertIsDisplayed()
        back()
        ui.onNodeWithTag("manage-SystemAndData").assertExists()
        ui.runOnIdle {
            assertEquals("", page.value)
            assertEquals("Full", prefs.getString("standard_menu_preset", null))
        }
    }

    @Test
    fun translatedDirectoryRetainsTheQueryUntilAnExplicitLocalOrModuleChoice() {
        val pages = mutableListOf<String>()
        locale = HermesLocale.AR
        ui.setContent {
            CompositionLocalProvider(
                LocalInterfacePreferences provides prefs,
                LocalHermesLocale provides locale,
                LocalLayoutDirection provides if (locale.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                HermesTheme {
                    WorkspaceIndex(
                        keyboardHelp = false,
                        onOpenRoute = { visits += it },
                        onOpenCommandPalette = { error("Unexpected palette") },
                        onBack = { error("Unexpected back") },
                        onNavigate = { error("Unexpected tab") },
                        onOpenLocal = { pages += it },
                    )
                }
            }
        }
        val input = ui.onNodeWithTag("directory-search")

        fun search(text: String) {
            input.performScrollTo().performClick().performTextReplacement(text)
            input.performImeAction()
            input.assertIsNotFocused()
        }

        val shortcuts = ui.onNodeWithText("اختصارات لوحة المفاتيح")
        shortcuts.performScrollTo().assertIsDisplayed()
        assertEquals("مطوي", shortcuts.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        shortcuts.performClick()
        assertEquals("موسع", shortcuts.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        shortcuts.performScrollTo().performClick()
        search("تثبيت المهارات")
        ui.onNodeWithContentDescription("مسح حقل البحث").assertExists()
        ui.onNodeWithText("تثبيت المهارات وإدارتها").performScrollTo().assertIsDisplayed()
        search("安装和管理技能")
        ui.onNodeWithText("تثبيت المهارات وإدارتها").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { locale = HermesLocale.EN }
        assertEquals("安装和管理技能", input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        ui.runOnIdle {
            assertTrue(visits.isEmpty())
            assertTrue(pages.isEmpty())
        }
        ui.onNodeWithText("Install and manage skills").performScrollTo().performClick()
        ui.onNodeWithContentDescription("Clear search field").performScrollTo().performClick()
        assertTrue(
            input
                .fetchSemanticsNode()
                .config[SemanticsProperties.EditableText]
                .text
                .isEmpty(),
        )
        search("Advanced set")
        ui.onNodeWithText("Advanced settings").assertExists()
        search("Menu layout")
        ui.runOnIdle {
            assertEquals(listOf(ParityRoute.SkillCurator), visits)
            assertTrue(pages.isEmpty())
        }
        ui.onNodeWithText("Quick settings").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf("preset"), pages)
            assertEquals(listOf(ParityRoute.SkillCurator), visits)
            assertTrue(prefs.all.isEmpty())
        }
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

    @Test
    fun guideReplayKeepsDismissalsAndVersionAcknowledgementSeparateFromTheDeviceLayout() {
        val previous = (BuildConfig.VERSION_CODE - 1).coerceAtLeast(0)
        guide.mastered(GuidanceCue.Unread)
        guide.dismiss(GuidanceCue.Activity)
        guide.markWhatsNewSeen(previous)
        val seed = guide.state.value
        val other = OnboardingStore(prefs, "other")
        screen = Screen.Guide
        var host by mutableStateOf(GuidanceHost(guide, { false }))
        mount { host }
        ui.onNodeWithTag("guide-enabled").assertIsOn()
        ui.onNodeWithText("收起版本说明").assertDoesNotExist()
        tap("guide-enabled")
        ui.onNodeWithTag("guide-enabled").assertIsOff()
        ui.onNodeWithText("重看操作提示").performScrollTo().performClick()
        ui.onNodeWithText("试着聊一句").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("收起操作提示").performScrollTo().performClick()
        val optedOut = seed.copy(hintsEnabled = false)
        ui.runOnIdle { assertEquals(optedOut, guide.state.value) }
        tap("interface-preset")
        tap("preset-Full")
        ui.runOnIdle { assertEquals(optedOut, guide.state.value) }
        ui.onNodeWithText("查看版本说明").performScrollTo().performClick()
        ui.onNodeWithText("直接进入对话").performScrollTo().assertIsDisplayed()
        val seen = optedOut.copy(lastSeenVersionCode = BuildConfig.VERSION_CODE)
        ui.runOnIdle {
            assertEquals(seen, guide.state.value)
            assertEquals(OnboardingSnapshot(), other.state.value)
        }
        back()
        checkRows(memory = true, channels = true, system = true)
        ui.runOnIdle { host = GuidanceHost(other, { false }) }
        ui.onNodeWithText("使用指南").performScrollTo().performClick()
        ui.onNodeWithText("菜单布局 · 完整").assertExists()
        ui.onNodeWithTag("guide-enabled").assertIsOn()
        ui.onNodeWithText("收起操作提示").assertDoesNotExist()
        ui.onNodeWithText("收起版本说明").assertDoesNotExist()
        tap("interface-preset")
        tap("preset-Advanced")
        back()
        ui.runOnIdle { host = GuidanceHost(OnboardingStore(prefs, "synthetic"), { false }) }
        ui.onNodeWithText("使用指南").performScrollTo().performClick()
        ui.onNodeWithText("菜单布局 · 进阶").assertExists()
        ui.onNodeWithTag("guide-enabled").assertIsOff()
        ui.onNodeWithText("收起操作提示").assertDoesNotExist()
        ui.onNodeWithText("收起版本说明").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(seen, host.store.state.value)
            assertEquals(OnboardingSnapshot(), OnboardingStore(prefs, "other").state.value)
        }
    }

    @Test
    fun anOpenGuideReflectsAnotherObserverAndNeverRollsBackANewerVersionOrPreset() {
        val peer = OnboardingStore(prefs, "synthetic")
        val newerVersion = BuildConfig.VERSION_CODE + 1
        val host = GuidanceHost(guide, { false })
        screen = Screen.Guide
        mount { host }
        val stop = ui.runOnIdle { peer.observeChanges() }
        try {
            ui.onNodeWithTag("guide-enabled").assertIsOn()
            ui.runOnIdle {
                peer.setHintsEnabled(false)
                peer.dismiss(GuidanceCue.Unread)
                peer.markWhatsNewSeen(newerVersion)
            }
            ui.onNodeWithTag("guide-enabled").assertIsOff()
            val fromPeer = ui.runOnIdle { peer.state.value }
            ui.onNodeWithText("查看版本说明").performScrollTo().performClick()
            ui.onNodeWithText("收起版本说明").performScrollTo().performClick()
            tap("interface-preset")
            ui.onNodeWithTag("preset-Simple").assertIsSelected()
            ui.runOnIdle { prefs.edit().putString("standard_menu_preset", InterfaceMode.Full.name).apply() }
            ui.onNodeWithTag("preset-Full").assertIsSelected()
            ui.onNodeWithTag("preset-Simple").assertIsNotSelected()
            ui.onNodeWithText("取消").performClick()
            ui.onNodeWithText("菜单布局 · 完整").assertExists()
            ui.runOnIdle {
                assertEquals(fromPeer, guide.state.value)
                assertEquals(newerVersion, guide.state.value.lastSeenVersionCode)
            }
            tap("guide-enabled")
            ui.onNodeWithTag("guide-enabled").assertIsOn()
            ui.runOnIdle {
                val expected = fromPeer.copy(hintsEnabled = true)
                assertEquals(expected, peer.state.value)
                assertEquals(expected, OnboardingStore(prefs, "synthetic").state.value)
                assertEquals(InterfaceMode.Full.name, prefs.getString("standard_menu_preset", null))
            }
        } finally {
            ui.runOnIdle { stop() }
        }
    }

    @Test
    fun largeTypeShowsTheActiveLayoutAndEveryAdvancedDestinationWithoutAnEllipsis() {
        locale = HermesLocale.EN
        serverEntry =
            SettingsServerEntry(
                "site",
                "Lab",
                "https://site.invalid",
                health = ServerHealthSnapshot("site", ServerHealthState.HEALTHY, checkedAt = 1L),
                healthCheck = ServerCheck(issue = ServiceIssue.TIMEOUT),
            )
        mount(largeType = true)

        fun checkLabel(
            label: String,
            multiline: Boolean = false,
        ) {
            val layouts = mutableListOf<TextLayoutResult>()
            ui
                .onNodeWithText(label, useUnmergedTree = true)
                .performScrollTo()
                .assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
            val result = layouts.single()
            if (multiline) assertTrue(label, result.lineCount > 1)
            assertFalse(label, result.hasVisualOverflow)
            assertFalse(label, result.isLineEllipsized(result.lineCount - 1))
        }

        for (language in listOf(HermesLocale.EN, HermesLocale.AR)) {
            ui.runOnIdle { locale = language }

            fun name(key: AppStringKey) = AppStrings.resolve(language, key)
            val prior =
                AppStrings.resolve(
                    language,
                    AppStringKey.SITE_PRIOR,
                    name(AppStringKey.SITE_FAILED),
                    name(AppStringKey.SITE_ONLINE),
                )
            checkLabel(prior, multiline = true)
            checkLabel(name(AppStringKey.SETUP_SWITCH))
            checkLabel(name(AppStringKey.SETUP_GRANTS_HINT), multiline = true)
            checkLabel(name(AppStringKey.SETUP_SCREEN_HINT), multiline = true)
            checkLabel(AppStrings.resolve(language, AppStringKey.PRESET_LAYOUT_VALUE, name(AppStringKey.PRESET_SIMPLE)))
            checkLabel(name(AppStringKey.SETUP_ALERTS))
            checkLabel(name(AppStringKey.SETUP_USAGE_HINT))
            val system = name(AppStringKey.SETUP_MODE_SYSTEM)
            val preset = name(AppStringKey.SETUP_PACK_WINDOW)
            checkLabel(AppStrings.resolve(language, AppStringKey.SETUP_FONT_VALUE, "$preset · $system"))
            val custom = name(AppStringKey.SETUP_FONT) + " · 100%"
            ui.runOnIdle { overviewTheme = overviewTheme.copy(name = custom) }
            val nameAndMode = "${language.isolateTitle(custom)} · $system"
            checkLabel(AppStrings.resolve(language, AppStringKey.SETUP_FONT_VALUE, nameAndMode), multiline = true)
            ui.runOnIdle { overviewTheme = HermesThemePackSpec() }
            checkLabel(name(AppStringKey.SETUP_VOICE_HINT))
            checkLabel(name(AppStringKey.SETUP_MODE_HINT))
            val groups = listOf(AppStringKey.SETUP_MEMORY, AppStringKey.SETUP_CHANNELS, AppStringKey.SETUP_SYSTEM)
            checkLabel(groups.joinToString(language.listSeparator(), transform = ::name), multiline = true)
        }
        ui.runOnIdle {
            assertTrue(visits.isEmpty())
            assertTrue(prefs.all.isEmpty())
        }
    }

    @Test
    fun switchingBetweenIdenticallyNamedServersKeepsIndependentChecksAndUsesTheirKeys() {
        val a = SidebarServerQuickOption("a", "Lab", "a.invalid", isCurrent = true)
        val b =
            SidebarServerQuickOption(
                "b",
                "Lab",
                "b.invalid",
                health = ServerHealthSnapshot("b", ServerHealthState.HEALTHY, checkedAt = 1L),
                healthCheck = ServerCheck(issue = ServiceIssue.TIMEOUT),
            )
        val selected = mutableListOf<String>()
        var dismissed = 0
        var state by mutableStateOf(b)
        locale = HermesLocale.EN
        ui.setContent {
            CompositionLocalProvider(
                LocalHermesLocale provides locale,
                LocalLayoutDirection provides if (locale.isRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                HermesTheme(HermesThemePackSpec()) {
                    SidebarServerQuickSwitcherPanel(
                        servers = listOf(a, state),
                        onSelectServer = { selected.add(it) },
                        onOpenServerSettings = null,
                        onDismiss = { dismissed++ },
                    )
                }
            }
        }
        ui.onNodeWithText("a.invalid · Not checked").assertIsDisplayed().performClick()
        ui.onNodeWithText("b.invalid · Check failed · Last check — Online").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(1, dismissed)
            assertTrue(selected.isEmpty())
            locale = HermesLocale.AR
            state = b.copy(healthCheck = ServerCheck(checking = true))
        }
        val address = HermesLocale.AR.isolateTitle("b.invalid")
        ui.onNodeWithText("$address · جارٍ التحقق · آخر تحقق — متصل").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf("b"), selected)
            state = b.copy(healthCheck = ServerCheck())
        }
        ui.onNodeWithText("$address · متصل").assertIsDisplayed()
        ui.onNodeWithText("آخر تحقق", substring = true).assertDoesNotExist()
    }

    @Test
    fun inlineSwitcherScrollsToTheLastSiteAndSettingsAtLargeType() {
        val servers = List(12) { SidebarServerQuickOption("site-$it", "Lab ${it + 1}") }
        val visits = mutableListOf<String>()
        ui.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale = 1.8f),
                LocalHermesLocale provides HermesLocale.EN,
            ) {
                HermesTheme(HermesThemePackSpec()) {
                    Box(Modifier.size(280.dp, 240.dp)) {
                        DrawerServerSwitcher(
                            servers = servers,
                            onSelectServer = { visits.add(it) },
                            onOpenServerSettings = { visits.add("settings") },
                            onDismiss = { error("Unexpected dismissal") },
                        )
                    }
                }
            }
        }

        fun select(title: String) {
            ui
                .onNodeWithText(title)
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
        }
        select("Lab 12")
        select("Server settings")
        select("Lab 1")
        ui.runOnIdle { assertEquals(listOf("site-11", "settings", "site-0"), visits) }
    }
}
