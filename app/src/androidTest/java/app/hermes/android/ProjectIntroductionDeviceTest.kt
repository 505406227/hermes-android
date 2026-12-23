package app.hermes.android

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemePack
import app.hermes.android.designsystem.HermesThemePackSpec
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real Compose pages. Synthetic routes and intent receivers never leave the test host. */
@RunWith(AndroidJUnit4::class)
class ProjectIntroductionDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val routes = MutableStateFlow(NetworkEnvironment())
    private val services = ServiceAvailability(routes = routes)
    private val opened = mutableListOf<Intent>()
    private val choices = mutableListOf<Boolean>()

    private fun links(
        store: Boolean = true,
        browser: Boolean = true,
    ): ProjectLinks =
        ProjectLinks(
            services,
            ProjectLinkHandlers(store, if (browser) listOf("test.browser") else emptyList()),
        ) { opened += it }

    @After
    fun close() {
        services.retire()
    }

    private fun assertFullyVisible(tag: String) {
        val node = ui.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode()
        assertEquals(tag, node.size.height.toFloat(), node.boundsInRoot.height, 1f)
        assertEquals(tag, node.size.width.toFloat(), node.boundsInRoot.width, 1f)
    }

    private fun assertSetupButton(
        tag: String,
        title: String,
        detail: String,
        requireTitleWrap: Boolean = false,
    ) {
        val button =
            ui
                .onNodeWithTag(tag)
                .assertIsEnabled()
                .assertHasClickAction()
                .fetchSemanticsNode()
        assertEquals(Role.Button, button.config[SemanticsProperties.Role])
        assertEquals(listOf(title, detail), button.config[SemanticsProperties.Text].map { it.text })
        assertNull(button.config.getOrNull(SemanticsProperties.ContentDescription))
        assertNull(button.config.getOrNull(SemanticsProperties.Selected))
        for (label in listOf(title, detail)) {
            val layouts = mutableListOf<TextLayoutResult>()
            val text = ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val node = text.fetchSemanticsNode()
            val layout = layouts.single()
            val input = layout.layoutInput
            val fontPx = with(input.density) { input.style.fontSize.toPx() }
            val lines = 0 until layout.lineCount
            val last = lines.last
            val end = layout.getLineEnd(last, visibleEnd = true)
            val lastGlyph = if (end == label.length) layout.getBoundingBox(label.lastIndex) else null
            val message =
                buildString {
                    append("$tag '$label' button=${button.boundsInRoot} text=${node.boundsInRoot} node=${node.size} ")
                    append("layout=${layout.size} constraints=${input.constraints} ")
                    append("paragraph=${layout.multiParagraph.width}×${layout.multiParagraph.height} ")
                    append("font=${input.style.fontSize} (${fontPx}px) scale=${input.density.fontScale} ")
                    append("lineHeight=${input.style.lineHeight} overflow=${layout.didOverflowWidth}/${layout.didOverflowHeight} ")
                    append("last='${label.last()}' box=$lastGlyph end=$end/${label.length} lines=${layout.lineCount}")
                    for (line in lines) {
                        append(" [$line ${layout.getLineStart(line)}..${layout.getLineEnd(line, visibleEnd = true)} ")
                        append("x=${layout.getLineLeft(line)}..${layout.getLineRight(line)} ")
                        append("y=${layout.getLineTop(line)}..${layout.getLineBottom(line)} ")
                        append("ellipsis=${layout.isLineEllipsized(line)}]")
                    }
                }
            assertFalse(message, layout.hasVisualOverflow)
            assertEquals(message, node.size, layout.size)
            assertEquals(message, node.size.width.toFloat(), node.boundsInRoot.width, 1f)
            assertEquals(message, node.size.height.toFloat(), node.boundsInRoot.height, 1f)
            assertEquals(message, label.length, layout.getLineEnd(last))
            assertEquals(message, label.length, end)
            assertTrue(message, lastGlyph != null && lastGlyph.width > 0f)
            if (requireTitleWrap && label == title) assertTrue(message, layout.lineCount > 1)
            for (line in lines) {
                assertFalse(message, layout.isLineEllipsized(line))
                assertTrue(message, layout.getLineLeft(line) >= 0f && layout.getLineRight(line) <= node.size.width)
                assertTrue(message, layout.getLineTop(line) >= 0f && layout.getLineBottom(line) <= node.size.height)
            }
        }
    }

    @Test
    fun tappingTheLocalActionGoesStraightToSetupWithoutWaitingForPlay() {
        val targets = links()
        ui.setContent {
            HermesTheme(darkTheme = false) { ProjectWelcome(0, { choices += it }, targets) }
        }
        ui.onNodeWithText("继续使用").assertDoesNotExist()
        ui.onNodeWithTag("initial-connection-mode").assertDoesNotExist()
        ui.onNodeWithTag("welcome-remote").assertHeightIsAtLeast(48.dp)
        ui
            .onNodeWithTag("welcome-local")
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .performTouchInput { click() }
        ui.runOnIdle {
            assertEquals(listOf(true), choices)
            assertTrue(opened.isEmpty())
        }
    }

    @Test
    fun doubleTextFirstViewportKeepsDisclosureAndBothSetupButtonsWhole() {
        val targets = links()
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 720.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Forest, reduceMotion = true), darkTheme = true) {
                        ProjectWelcome(1, { choices += it }, targets)
                    }
                }
            }
        }
        for (tag in listOf("project-disclosure", "welcome-local", "welcome-remote")) assertFullyVisible(tag)
        ui.onNodeWithText("独立开发的非官方客户端，基于 Hermes Agent。").assertIsDisplayed()
        assertSetupButton("welcome-local", "在这台手机上运行", "选择模型服务")
        assertSetupButton("welcome-remote", "连接已有服务器", "输入 Hermes 地址")
        val local = ui.onNodeWithTag("welcome-local").fetchSemanticsNode()
        val remote = ui.onNodeWithTag("welcome-remote").fetchSemanticsNode()
        assertTrue(local.boundsInRoot.bottom < remote.boundsInRoot.top)
        assertEquals(local.size.width, remote.size.width)
        ui.onNodeWithText("有 1 项分享。连接后可加入草稿。").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("感谢 Nous Research 和贡献者").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Hermes Agent 已有官方移动应用。").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("在 Google Play 查看官方应用").performScrollTo().assertIsEnabled()
        assertFullyVisible("official-mobile")
        ui.runOnIdle { assertTrue(opened.isEmpty() && choices.isEmpty()) }
    }

    @Test
    fun narrowMultiWindowLetsBothSetupTitlesWrapAndKeepsTheirLastCharacters() {
        val targets = links()
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(240.dp, 560.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    HermesTheme(darkTheme = true) { ProjectWelcome(0, { choices += it }, targets) }
                }
            }
        }
        ui.onNodeWithTag("welcome-local").performScrollTo()
        assertSetupButton("welcome-local", "在这台手机上运行", "选择模型服务", requireTitleWrap = true)
        ui.onNodeWithTag("welcome-remote").performScrollTo()
        assertSetupButton("welcome-remote", "连接已有服务器", "输入 Hermes 地址", requireTitleWrap = true)
        ui.runOnIdle { assertTrue(opened.isEmpty() && choices.isEmpty()) }
    }

    @Test
    fun switchingModesBySwipingStaysAvailableOnTheSetupFormOnly() {
        val local = mutableStateOf(true)
        val enabled = mutableStateOf(true)
        val direction = mutableStateOf(LayoutDirection.Ltr)
        ui.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                HermesTheme(HermesThemePackSpec(reduceMotion = true)) {
                    ConnectionHeader(local.value, enabled.value) {
                        local.value = !local.value
                        choices += local.value
                    }
                }
            }
        }
        val control = ui.onNodeWithTag("connection-mode")
        for (rtl in listOf(false, true)) {
            ui.runOnIdle {
                direction.value = if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr
                enabled.value = true
            }

            fun dragFromLocal(forward: Boolean) {
                control.performTouchInput {
                    val start = center.copy(x = width * if (forward != rtl) 0.25f else 0.75f)
                    swipe(start, center.copy(x = width - start.x))
                }
            }
            dragFromLocal(true)
            ui.onNodeWithText("远端").assertIsSelected()
            dragFromLocal(false)
            ui.onNodeWithText("本机").assertIsSelected()
            ui.runOnIdle { enabled.value = false }
            dragFromLocal(true)
            ui.onNodeWithText("本机").assertIsSelected()
        }
        ui.runOnIdle { assertEquals(listOf(false, true, false, true), choices) }
    }

    @Test
    fun focusedSetupButtonsSupportEnterWithoutASeparateConfirmation() {
        val targets = links()
        lateinit var input: InputModeManager
        ui.setContent {
            input = LocalInputModeManager.current
            HermesTheme { ProjectWelcome(0, { choices += it }, targets) }
        }
        ui.runOnIdle { input.requestInputMode(InputMode.Keyboard) }
        for (tag in listOf("welcome-local", "welcome-remote")) {
            val button = ui.onNodeWithTag(tag).performScrollTo()
            button.performSemanticsAction(SemanticsActions.RequestFocus)
            button.assertIsFocused().performKeyInput {
                keyDown(Key.Enter)
                keyUp(Key.Enter)
            }
        }
        ui.runOnIdle {
            assertEquals(listOf(true, false), choices)
            assertTrue(opened.isEmpty())
        }
    }

    @Test
    fun normalViewportShowsBothChoicesAndTheListingWithoutJumpsOnNetworkChanges() {
        val targets = links()
        ui.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(390.dp, 844.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(1f)) {
                    HermesTheme(darkTheme = false) { ProjectWelcome(0, { choices += it }, targets) }
                }
            }
        }
        val tags = listOf("project-disclosure", "welcome-local", "welcome-remote", "official-mobile")
        tags.forEach(::assertFullyVisible)
        assertSetupButton("welcome-local", "在这台手机上运行", "选择模型服务")
        assertSetupButton("welcome-remote", "连接已有服务器", "输入 Hermes 地址")
        val before = tags.map { ui.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot }
        assertTrue(before.zipWithNext().all { (first, next) -> first.bottom < next.top })
        ui.onNodeWithText("感谢 Nous Research 和贡献者").assertIsDisplayed()
        ui.runOnIdle { routes.value = NetworkEnvironment(RouteKind.NONE, epoch = 1) }
        waitFor("复制官方应用链接")
        tags.take(3).forEachIndexed { index, tag ->
            assertEquals(before[index], ui.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot)
        }
        ui.runOnIdle {
            routes.value = NetworkEnvironment(RouteKind.WIFI, validated = false, epoch = 2)
        }
        waitFor("在 Google Play 查看官方应用")
        assertEquals(before, tags.map { ui.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot })
        ui.runOnIdle { assertTrue(opened.isEmpty() && choices.isEmpty()) }
    }

    @Test
    fun shortWideWindowOnlyUsesColumnsWhenBothLabelsFit() {
        val targets = links()
        val enlarged = mutableStateOf(false)
        ui.setContent {
            val width = if (enlarged.value) 540.dp else 720.dp
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(width, 360.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(if (enlarged.value) 2f else 1f)) {
                    HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Paper), darkTheme = false) {
                        ProjectWelcome(0, { choices += it }, targets)
                    }
                }
            }
        }

        fun local() = ui.onNodeWithTag("welcome-local").fetchSemanticsNode()

        fun remote() = ui.onNodeWithTag("welcome-remote").fetchSemanticsNode()
        assertEquals(local().positionInRoot.y, remote().positionInRoot.y, 1f)
        assertTrue(local().positionInRoot.x != remote().positionInRoot.x)
        assertEquals(local().size.width.toFloat(), remote().size.width.toFloat(), 1f)
        ui.onNodeWithTag("welcome-local").performScrollTo()
        assertSetupButton("welcome-local", "在这台手机上运行", "选择模型服务")
        assertSetupButton("welcome-remote", "连接已有服务器", "输入 Hermes 地址")
        ui.runOnIdle { enlarged.value = true }
        assertTrue(local().positionInRoot.y < remote().positionInRoot.y)
        ui.onNodeWithTag("welcome-remote").performScrollTo().assertIsDisplayed()
        assertSetupButton("welcome-remote", "连接已有服务器", "输入 Hermes 地址")
        ui.onNodeWithTag("welcome-remote").performTouchInput { click() }
        ui.runOnIdle {
            assertEquals(listOf(false), choices)
            assertTrue(opened.isEmpty())
        }
    }

    @Test
    fun shortLandscapeContentShowsTheRemoteTitleBeforeScrolling() {
        val targets = links()
        ui.setContent {
            // API 34, 540 × 360 dp, 29 dp status bar and 24 dp gesture area leave 307 dp.
            // Model the measured content area without charging the host phone's portrait insets again.
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(540.dp, 307.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    Box(Modifier.consumeWindowInsets(WindowInsets.safeDrawing)) {
                        HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Paper), darkTheme = false) {
                            ProjectWelcome(0, { choices += it }, targets)
                        }
                    }
                }
            }
        }
        assertFullyVisible("project-disclosure")
        ui.onNodeWithText("独立开发的 Hermes Agent 非官方客户端").assertIsDisplayed()
        assertFullyVisible("welcome-local")
        val title = ui.onNodeWithText("连接已有服务器", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        val viewport = "540 × 307 dp content, 2× remote title: ${title.size} at ${title.boundsInRoot}"
        assertEquals(viewport, title.size.width.toFloat(), title.boundsInRoot.width, 1f)
        assertEquals(viewport, title.size.height.toFloat(), title.boundsInRoot.height, 1f)
        ui.runOnIdle { assertTrue(opened.isEmpty() && choices.isEmpty()) }
    }

    @Test
    fun storeHandoffAndSavedStateRestoreLeaveBothActionsOpenWithoutResending() {
        val restoration = StateRestorationTester(ui)
        val targets = links()
        restoration.setContent {
            HermesTheme { ProjectWelcome(2, { choices += it }, targets) }
        }
        ui.onNodeWithText("有 2 项分享。连接后可加入草稿。").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("在 Google Play 查看官方应用").performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        ui.onNodeWithTag("welcome-local").assertIsEnabled()
        ui.onNodeWithTag("welcome-remote").assertIsEnabled()
        ui.runOnIdle {
            assertTrue(choices.isEmpty())
            assertEquals(1, opened.size)
            assertEquals("com.android.vending", opened.single().`package`)
            assertEquals(OfficialHermesPlay.URL, opened.single().dataString)
            assertNull(opened.single().extras)
            assertEquals(ServiceStatus.UNKNOWN, services.state(OfficialHermesPlay.target).status)
        }
        ui.onNodeWithTag("welcome-remote").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf(false), choices)
            assertEquals(1, opened.size)
        }
    }

    @Test
    fun offlineAndDnsFailureRecoverWithoutOpeningALinkOrCommittingAChoice() {
        routes.value = NetworkEnvironment(RouteKind.NONE)
        val targets = links(store = false)
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Forest, reduceMotion = true), darkTheme = true) {
                    Box(Modifier.size(320.dp, 420.dp)) {
                        ProjectWelcome(0, { choices += it }, targets)
                    }
                }
            }
        }
        ui.onNodeWithText("感谢 Nous Research 和贡献者").performScrollTo().assertIsDisplayed()
        ui
            .onNodeWithTag("welcome-local")
            .performScrollTo()
            .assertIsEnabled()
            .assertIsDisplayed()
        ui
            .onNodeWithTag("welcome-remote")
            .performScrollTo()
            .assertIsEnabled()
            .assertIsDisplayed()
        ui.onNodeWithText("复制官方应用链接").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            routes.value = NetworkEnvironment(RouteKind.WIFI, epoch = 1)
            services.begin(OfficialHermesPlay.target).failure(ServiceIssue.DNS)
        }
        waitFor("Google Play · 找不到网站地址。请检查网络。")
        ui.onNodeWithText("重试").performScrollTo().assertIsEnabled()
        ui.runOnIdle { routes.value = NetworkEnvironment(RouteKind.MOBILE, epoch = 2) }
        waitFor("在浏览器查看 Google Play 页面")
        ui.runOnIdle { assertTrue(opened.isEmpty()) }
        ui.onNodeWithText("在浏览器查看 Google Play 页面").performScrollTo().performClick()
        ui
            .onNodeWithTag("welcome-remote")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        ui.runOnIdle {
            assertEquals(listOf(false), choices)
            assertEquals("test.browser", opened.single().`package`)
            assertEquals(OfficialHermesPlay.URL, opened.single().dataString)
            assertTrue(opened.single().hasCategory(Intent.CATEGORY_BROWSABLE))
        }
    }

    @Test
    fun noHandlerKeepsAttributionAndAnOfflineCopyWithoutBlockingSetup() {
        val targets = links(store = false, browser = false)
        ui.setContent {
            HermesTheme { ProjectWelcome(0, { choices += it }, targets) }
        }
        ui.onNodeWithText("没有可打开此链接的应用。", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("复制官方应用链接").performScrollTo().assertIsEnabled()
        ui.onNodeWithTag("welcome-local").performScrollTo().performClick()
        ui.runOnIdle {
            assertTrue(opened.isEmpty())
            assertEquals(listOf(true), choices)
        }
    }

    @Test
    fun aboutSurvivesRestorationAndReturnsToTheSameSetupPageWithoutContinuing() {
        routes.value = NetworkEnvironment(RouteKind.NONE)
        val restoration = StateRestorationTester(ui)
        val targets = links()
        var back = ""
        restoration.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Dynamic), darkTheme = true) {
                back = stringResource(R.string.navigate_back)
                ProjectWelcome(0, { choices += it }, targets)
            }
        }
        ui.onNodeWithText("关于 Hermes").performScrollTo().performClick()
        ui.onNodeWithText("项目缘起").performScrollTo().assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        ui.onNodeWithText("项目缘起").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription(back).performClick()
        ui.onNodeWithText("关于 Hermes").assertIsDisplayed()
        ui.onNodeWithTag("welcome-local").assertIsEnabled()
        ui.onNodeWithTag("welcome-remote").assertIsEnabled()
        ui.runOnIdle { assertTrue(choices.isEmpty() && opened.isEmpty()) }
    }

    @Test
    fun aboutKeepsAllSixParagraphsLicensesAndIdentityWithoutNetwork() {
        routes.value = NetworkEnvironment(RouteKind.NONE)
        val targets = links(store = false)
        ui.setContent {
            HermesTheme(HermesThemePackSpec(themePack = HermesThemePack.Paper), darkTheme = false) {
                ProjectWelcome(0, { choices += it }, targets)
            }
        }
        ui.onNodeWithText("关于 Hermes").performScrollTo().performClick()
        ui.onNodeWithTag("copy-app-version").performScrollTo().assertIsEnabled()
        ui.onNodeWithText("未获其背书", substring = true).performScrollTo().assertIsDisplayed()
        val paragraphs =
            listOf(
                "最初，我只是想在手机上使用自己的 Hermes Agent。",
                "那时，Hermes 还没有官方移动客户端。于是，我开始为自己开发一个能够连接 Hermes 网关的 Android 应用。",
                "在这个应用的开发过程中，Hermes 也迎来了官方移动客户端。",
                "而这个最初只是为了满足个人需求的小项目，也逐渐有了自己的样子。",
                "感谢 Nous Research，以及每一位为 Hermes Agent 付出努力的开发者。",
                "也感谢你愿意尝试这个应用。",
            )
        for (paragraph in paragraphs) ui.onNodeWithText(paragraph).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Hermes Agent 是 Nous Research Inc. 发布的官方移动应用。").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("复制官方应用链接").performScrollTo().assertIsEnabled()
        ui.onNodeWithText("许可、版权与第三方声明").performScrollTo().performClick()
        ui.onNodeWithText("浏览器组件声明").performScrollTo().assertIsDisplayed()
        waitFor("hermes-agent", substring = true)
        ui.runOnIdle {
            assertTrue(choices.isEmpty())
            assertTrue(opened.isEmpty())
        }
    }

    @Test
    fun appNetworkRestrictionKeepsUserDirectedExternalHandlers() {
        routes.value = NetworkEnvironment(RouteKind.WIFI, blocked = true)
        val targets = links(store = false)
        ui.setContent { HermesTheme { ProjectWelcome(0, { choices += it }, targets) } }
        ui.onNodeWithText("本应用联网受限。仍可用外部应用查看。").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("在浏览器查看 Google Play 页面").performScrollTo().performClick()
        ui.onNodeWithText("关于 Hermes").performScrollTo().performClick()
        ui.onNodeWithText("Nous Research 官网").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf(OfficialHermesPlay.URL, "https://nousresearch.com/"), opened.map { it.dataString })
            assertTrue(opened.all { it.`package` == "test.browser" })
            assertTrue(choices.isEmpty())
        }
    }

    @Test
    fun appRestrictionAllowsAnExplicitPlayStoreHandoffWithoutAProbe() {
        routes.value = NetworkEnvironment(RouteKind.WIFI, blocked = true, validated = true)
        val targets = links()
        ui.setContent { HermesTheme { ProjectWelcome(0, { choices += it }, targets) } }
        ui.onNodeWithText("在 Google Play 查看官方应用").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(ServiceIssue.APP_RESTRICTED, services.state(OfficialHermesPlay.target).issue)
            assertEquals("com.android.vending", opened.single().`package`)
            assertEquals(OfficialHermesPlay.URL, opened.single().dataString)
            assertTrue(choices.isEmpty())
        }
    }

    @Test
    fun offlineCopyControlsNameTheirOwnDestinations() {
        routes.value = NetworkEnvironment(RouteKind.NONE)
        val targets = links()
        val clipboard =
            InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(ClipboardManager::class.java)
        ui.setContent { HermesTheme { AboutHermes(onBack = {}, signedIn = false, links = targets) } }

        ui.onNodeWithTag("about-official-mobile").performScrollTo().assertIsDisplayed()
        ui
            .onNodeWithText("复制官方应用链接")
            .performScrollTo()
            .assertIsEnabled()
            .assertIsDisplayed()
        ui
            .onNodeWithContentDescription("复制「Google Play 上的官方应用」链接")
            .performScrollTo()
            .assertIsEnabled()
            .assertIsDisplayed()

        ui.onNodeWithTag("offline-links-notice").performScrollTo().assertIsDisplayed()
        ui.onAllNodesWithTag("offline-links-notice").assertCountEquals(1)
        ui.onAllNodesWithText(SHARED_OFFLINE_LINKS_NOTICE).assertCountEquals(1)
        ui.onAllNodesWithText("复制链接").assertCountEquals(0)
        ui.onAllNodesWithText("Nous Research 官网 · 手机已离线。").assertCountEquals(0)

        for (label in listOf(
            "复制 Hermes Agent 源码链接",
            "复制 Nous Research 官网链接",
            "复制 Hermes Android 仓库链接",
            "复制反馈问题链接",
        )) {
            ui
                .onNodeWithText(label)
                .performScrollTo()
                .assertHasClickAction()
                .assertIsEnabled()
                .assertIsDisplayed()
        }
        ui.onNodeWithText("复制 Nous Research 官网链接").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(
                "https://nousresearch.com/",
                clipboard
                    ?.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString(),
            )
            assertTrue(opened.isEmpty())
        }

        ui.onNodeWithText("许可、版权与第三方声明").performScrollTo().performClick()
        ui.onNodeWithTag("offline-links-notice").performScrollTo().assertIsDisplayed()
        ui.onAllNodesWithTag("offline-links-notice").assertCountEquals(1)
        ui.onAllNodesWithText("复制链接").assertCountEquals(0)
        for (noticeCopy in listOf("复制 Hermes Agent 源码链接", "复制文字识别与隐私链接", "复制浏览器源码链接")) {
            ui
                .onNodeWithText(noticeCopy)
                .performScrollTo()
                .assertHasClickAction()
                .assertIsEnabled()
                .assertIsDisplayed()
        }
        ui.runOnIdle { assertTrue(opened.isEmpty()) }
    }

    private fun assertTextWhole(label: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        val text = ui.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val node = text.fetchSemanticsNode()
        val layout = layouts.single()
        val last = layout.lineCount - 1
        assertFalse(label, layout.hasVisualOverflow)
        assertEquals(label, label.length, layout.getLineEnd(last, visibleEnd = true))
        for (line in 0 until layout.lineCount) {
            assertFalse(label, layout.isLineEllipsized(line))
            assertTrue(label, layout.getLineLeft(line) >= 0f && layout.getLineRight(line) <= node.size.width + 1f)
        }
    }

    @Test
    fun signedInLocalSheetDoesNotRepeatAboutOrUnofficialHeader() {
        val targets = links()
        ui.setContent {
            HermesTheme {
                PhoneEntrySurface(standalone = false, showAbout = false, leave = {}, links = targets) { openAbout ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                        assertNull(openAbout)
                        Text("在本机运行")
                    }
                }
            }
        }
        ui.onNodeWithText("在本机运行").assertIsDisplayed()
        ui.onAllNodesWithTag("connection-about").assertCountEquals(0)
        ui.onAllNodesWithText("非官方客户端").assertCountEquals(0)
        ui.onAllNodesWithText("关于 Hermes").assertCountEquals(0)
    }

    @Test
    fun standaloneLocalHeaderWrapsAboutAcrossViewportsAndSurvivesReturn() {
        routes.value = NetworkEnvironment(RouteKind.NONE)
        val targets = links()
        val restoration = StateRestorationTester(ui)
        val size = mutableStateOf(DpSize(390.dp, 844.dp))
        val scale = mutableStateOf(1f)
        var switched = 0
        var back = ""
        restoration.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size.value)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(scale.value)) {
                    HermesTheme(HermesThemePackSpec(reduceMotion = true), darkTheme = false) {
                        back = stringResource(R.string.navigate_back)
                        PhoneEntrySurface(standalone = true, showAbout = true, leave = {}, links = targets) { openAbout ->
                            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                                ConnectionHeader(local = true, enabled = true, onAbout = openAbout) { switched++ }
                            }
                        }
                    }
                }
            }
        }

        assertTextWhole("Hermes Android")
        assertTextWhole("非官方客户端")
        ui.onAllNodesWithTag("connection-about").assertCountEquals(1)
        ui.onNodeWithTag("connection-about").assertHeightIsAtLeast(48.dp).assertIsEnabled()
        val normalTitle = ui.onNodeWithText("Hermes Android", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val normalAbout = ui.onNodeWithTag("connection-about").fetchSemanticsNode().boundsInRoot
        val normalMode = ui.onNodeWithTag("connection-mode").fetchSemanticsNode().boundsInRoot
        assertTrue(normalAbout.left >= normalTitle.right - 1f)
        assertTrue(normalAbout.bottom <= normalMode.top)

        for (viewport in listOf(DpSize(320.dp, 640.dp), DpSize(240.dp, 560.dp), DpSize(540.dp, 360.dp))) {
            ui.runOnIdle {
                size.value = viewport
                scale.value = 2f
            }
            assertTextWhole("Hermes Android")
            assertTextWhole("非官方客户端")
            val wrappedDisclosure = ui.onNodeWithText("非官方客户端", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val wrappedAbout =
                ui
                    .onNodeWithTag("connection-about")
                    .assertHeightIsAtLeast(48.dp)
                    .fetchSemanticsNode()
                    .boundsInRoot
            val wrappedMode = ui.onNodeWithTag("connection-mode").fetchSemanticsNode().boundsInRoot
            if (viewport.width <= 320.dp) {
                assertTrue("$viewport", wrappedAbout.top >= wrappedDisclosure.bottom - 1f)
            }
            assertTrue("$viewport", wrappedAbout.bottom <= wrappedMode.top)
        }

        ui.onNodeWithTag("connection-about").performScrollTo().performClick()
        ui.onNodeWithText("项目缘起").performScrollTo().assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        ui.onNodeWithText("项目缘起").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription(back).performClick()
        assertTextWhole("非官方客户端")
        ui.onNodeWithTag("connection-mode").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, switched) }
    }

    @Test
    fun remoteStandaloneFormOpensAboutFromHeaderAtLargeFontAndRestoresAddressOnReturn() {
        routes.value = NetworkEnvironment(RouteKind.NONE)
        val targets = links()
        val restoration = StateRestorationTester(ui)
        val discovered = mutableListOf<String>()
        var back = ""
        restoration.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(320.dp, 680.dp))) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2f)) {
                    HermesTheme(HermesThemePackSpec(reduceMotion = true), darkTheme = false) {
                        back = stringResource(R.string.navigate_back)
                        NousLoginScreen(
                            sharedCount = 0,
                            initialError = null,
                            activeServer = null,
                            servers = emptyList(),
                            onSelectServer = {},
                            onRemoveServer = {},
                            signIn = { error("About must not start login") },
                            onCancel = {},
                            onSignedIn = {},
                            discoverProviders = { site ->
                                discovered += site.originKey
                                emptyList()
                            },
                            onDevice = {},
                            links = targets,
                        )
                    }
                }
            }
        }
        assertTextWhole("Hermes Android")
        assertTextWhole("非官方客户端")
        ui.onAllNodesWithTag("connection-about").assertCountEquals(1)
        ui.onAllNodesWithText("关于 Hermes").assertCountEquals(1)
        ui.onNodeWithTag("login-address").performScrollTo().performTextReplacement("https://hermes.example.com")
        ui
            .onNodeWithTag("connection-about")
            .performScrollTo()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        ui.onNodeWithText("项目缘起").performScrollTo().assertIsDisplayed()
        ui.onAllNodesWithTag("offline-links-notice").assertCountEquals(1)
        restoration.emulateSavedInstanceStateRestore()
        ui.onNodeWithText("项目缘起").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription(back).performClick()
        ui.onNodeWithText("https://hermes.example.com").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("login-continue").performScrollTo().assertIsEnabled()
        ui.runOnIdle { assertTrue(discovered.isEmpty() && opened.isEmpty()) }
    }

    private class PlayHost : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    @Test
    fun manualPlayReadsStopWhenScrolledAwayOrHostStopsAndDoNotReplay() {
        val owner = ui.runOnUiThread { PlayHost().apply { lifecycle.currentState = Lifecycle.State.RESUMED } }
        services.begin(OfficialHermesPlay.target).failure(ServiceIssue.DNS)
        val targets = links()
        var manualStarts = 0
        var manualStops = 0
        val reads =
            OfficialPlayReads { manual ->
                if (manual) {
                    manualStarts++
                    try {
                        awaitCancellation()
                    } finally {
                        manualStops++
                    }
                }
            }
        ui.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                HermesTheme {
                    Column(Modifier.size(320.dp, 260.dp).verticalScroll(rememberScrollState())) {
                        OfficialMobileLink(targets, reads)
                        Spacer(Modifier.height(560.dp))
                        Text("页尾")
                    }
                }
            }
        }

        fun retry() = ui.onNodeWithContentDescription("重新检查「Google Play 上的官方应用」")
        retry().performScrollTo().assertIsEnabled().performClick()
        ui.waitUntil(8_000) { ui.runOnUiThread { manualStarts == 1 } }
        ui.onNodeWithText("页尾").performScrollTo()
        ui.waitUntil(8_000) { ui.runOnUiThread { manualStops == 1 } }
        retry().performScrollTo()
        ui.runOnIdle { assertEquals(1, manualStarts) }
        retry().performClick()
        ui.waitUntil(8_000) { ui.runOnUiThread { manualStarts == 2 } }
        ui.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        ui.waitUntil(8_000) { ui.runOnUiThread { manualStops == 2 } }
        ui.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        retry().assertIsEnabled()
        ui.runOnIdle {
            assertEquals(2, manualStarts)
            assertTrue(opened.isEmpty())
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
        }
    }

    @Test
    fun diagnosticsExposeCachedAndPendingStatesWithoutStartingAutomaticChecks() {
        val origin = "https://127.0.0.1:4199/"
        val cached =
            SettingsServerEntry(
                origin,
                "sensitive",
                "sensitive",
                isCurrent = true,
                signedIn = true,
                health = ServerHealthSnapshot(origin, ServerHealthState.HEALTHY, checkedAt = 1_800_000_000_000L),
                healthCheck = ServerCheck(checking = true),
            )
        val server = mutableStateOf(cached)
        val targets = links()
        var checks = 0
        ui.setContent {
            HermesTheme { AboutHermes(onBack = {}, server = server.value, check = { checks++ }, links = targets) }
        }
        ui.onNodeWithText("诊断信息").performScrollTo().performClick()
        ui.onNodeWithText("上次站点检测　在线正常", substring = true).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("正在检查连接", substring = true).assertIsDisplayed()
        ui.onNodeWithText("重新检查连接").assertIsNotEnabled()
        ui.runOnIdle {
            server.value =
                cached.copy(
                    healthCheck = ServerCheck(issue = ServiceIssue.RATE_LIMITED, retryAtMs = System.nanoTime() / 1_000_000L + 120_000L),
                )
        }
        ui.onNodeWithText("分钟后重试", substring = true).assertIsDisplayed()
        ui.onNodeWithText("重新检查连接").assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(0, checks)
            server.value = cached.copy(healthCheck = ServerCheck(issue = ServiceIssue.TIMEOUT))
        }
        ui
            .onNodeWithText("重新检查连接")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        ui.runOnIdle { assertEquals(1, checks) }
    }

    @Test
    fun disappearingStoreFallsBackToTheSamePublicListingOnly() {
        val handlers = ProjectLinkHandlers(true, listOf("test.browser"))
        val handedOff =
            handlers.open(OfficialHermesPlay.URL) { intent ->
                opened += intent
                if (intent.`package` == "com.android.vending") throw ActivityNotFoundException()
            }
        assertTrue(handedOff)
        assertEquals(listOf("com.android.vending", "test.browser"), opened.map { it.`package` })
        assertTrue(opened.all { it.action == Intent.ACTION_VIEW && it.dataString == OfficialHermesPlay.URL && it.extras == null })
        assertFalse(handlers.open("http://play.google.com/") { error("Refuse cleartext") })
        assertFalse(handlers.open("https://user:pass@play.google.com/") { error("Refuse embedded credentials") })
        assertFalse(handlers.open("intent://play.google.com/") { error("Refuse external schemes") })
    }

    private fun waitFor(
        label: String,
        substring: Boolean = false,
    ) {
        ui.waitUntil(8_000L) {
            ui.onAllNodesWithText(label, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
