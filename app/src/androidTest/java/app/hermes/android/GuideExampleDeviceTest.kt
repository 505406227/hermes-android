package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class GuideExampleDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test-guide-examples-" + UUID.randomUUID()
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val guide = OnboardingStore(prefs, "synthetic")
    private var opening by mutableStateOf(0)
    private var language by mutableStateOf(HermesLocale.ZH_CN)
    private var issue by mutableStateOf<Int?>(null)
    private var fail = false
    private val session = SessionState("synthetic").apply { botProfile = "alpha" }
    private var grant: Long? = 8L
    private var destination by mutableStateOf(ExampleDestination(session, 3, "alpha", grant))
    private var label by mutableStateOf("资料助手")
    private val failure = "未能保存草稿。请检查手机存储后重试。"
    private val attempts = mutableListOf<String>()
    private val drafts = mutableListOf<String>()

    @After
    fun cleanup() {
        context.deleteSharedPreferences(name)
    }

    private fun OnboardingStarterIdea.title(locale: HermesLocale = HermesLocale.ZH_CN): String =
        context.forHermesLocale(locale).getString(titleRes)

    private fun OnboardingStarterIdea.prompt(locale: HermesLocale = HermesLocale.ZH_CN): String =
        context.forHermesLocale(locale).getString(promptRes)

    private val desktopRead = "查看桌面端引导状态"

    private fun mountDesktopRead(
        services: ServiceAvailability,
        visible: () -> Boolean = { true },
        read: suspend () -> Nothing,
    ) {
        ui.setContent {
            CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                HermesTheme {
                    if (visible()) {
                        OnboardingFlowScreen(
                            store = guide,
                            services = services,
                            activeBot = label,
                            availableBots = listOf("default" to label),
                            exampleIssue = null,
                            onUseExample = { error("Unexpected draft") },
                            onSelectBot = { error("Unexpected switch") },
                            onManageBot = { error("Unexpected settings") },
                            onOpen = { error("Unexpected navigation") },
                            onSwitchServer = { error("Unexpected switch") },
                            onRefreshBots = { error("Unexpected refresh") },
                            onReadProgress = read,
                            onClose = { error("Unexpected dismissal") },
                        )
                    }
                }
            }
        }
    }

    @Test
    fun theGuideRechecksServerWaitsAtTheTapAndNeverReadsOnReconnect() {
        val now = AtomicLong(1_000L)
        val routes = MutableStateFlow(NetworkEnvironment(RouteKind.NONE))
        val services = ServiceAvailability(routes = routes, elapsed = now::get)
        val progress = services.rpc("onboarding.state", "default")
        var reads = 0
        mountDesktopRead(services) {
            reads++
            error("Synthetic read failure")
        }

        fun awaitEnabled() {
            ui.waitUntil(5_000L) { ui.onAllNodes(hasText(desktopRead) and isEnabled()).fetchSemanticsNodes().size == 1 }
        }

        val check = ui.onNodeWithText(desktopRead)
        check.performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("手机已离线。联网后可重新读取。").assertExists()
        ui.runOnIdle { routes.value = NetworkEnvironment(RouteKind.WIFI, validated = true, epoch = 1L) }
        awaitEnabled()
        val click = requireNotNull(check.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        ui.runOnIdle {
            assertEquals(0, reads)
            // A different reader observed Retry-After after the button was rendered.
            services.begin(progress).failure(ServiceIssue.RATE_LIMITED, retryAfterMs = 120_000L)
            click()
        }
        ui.waitUntil(5_000L) { ui.onAllNodes(hasText("请求过多。请稍后重试。")).fetchSemanticsNodes().size == 1 }
        check.assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(0, reads)
            now.addAndGet(110_000L)
            routes.value = NetworkEnvironment(RouteKind.MOBILE, validated = true, epoch = 2L)
            assertFalse(services.shouldCheck(progress, manual = true))
        }
        check.assertIsNotEnabled()
        ui.runOnIdle {
            now.addAndGet(10_000L)
            routes.value = routes.value.copy(revision = 1)
        }
        awaitEnabled()
        ui.runOnIdle { assertEquals(0, reads) }
        check.performScrollTo().performClick()
        val problem = "无法读取桌面端引导状态。手机仍可使用。"
        ui.waitUntil(5_000L) { ui.onAllNodes(hasText(problem)).fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText(problem).performScrollTo().assertIsDisplayed()
        check.assertIsEnabled()
        ui.runOnIdle { assertEquals(1, reads) }
    }

    @Test
    fun leavingTheGuideCancelsOneInFlightReadAndReentryDoesNotRestartIt() {
        val services = ServiceAvailability(routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, validated = true)))
        val cancelled = CompletableDeferred<Unit>()
        var visible by mutableStateOf(true)
        var reads = 0
        mountDesktopRead(services, { visible }) {
            reads++
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val check = ui.onNodeWithText(desktopRead).performScrollTo().assertIsEnabled()
        val click = requireNotNull(check.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        ui.runOnIdle {
            assertTrue(click())
            click()
        }
        ui.onNodeWithText("正在读取").assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(1, reads)
            assertFalse(cancelled.isCompleted)
            visible = false
        }
        ui.waitUntil(5_000L) { cancelled.isCompleted }
        ui.onNodeWithText("正在读取").assertDoesNotExist()
        ui.runOnIdle { visible = true }
        ui.onNodeWithText(desktopRead).performScrollTo().assertIsEnabled()
        ui.onNodeWithText("无法读取桌面端引导状态。手机仍可使用。").assertDoesNotExist()
        ui.runOnIdle { assertEquals(1, reads) }
    }

    private fun mount(fontScale: Float = 1.6f) {
        ui.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val scale = minOf(constraints.maxWidth / 340f, constraints.maxHeight / 480f)
                ProvideHermesLocaleLayoutDirection(effectiveLocale = language) {
                    CompositionLocalProvider(
                        LocalInterfacePreferences provides prefs,
                        LocalDensity provides Density(scale, fontScale),
                    ) {
                        HermesTheme {
                            Box(Modifier.size(330.dp, 448.dp)) {
                                key(opening) {
                                    OnboardingFlowScreen(
                                        store = guide,
                                        activeBot = label,
                                        availableBots = listOf("alpha" to label),
                                        exampleDestination = destination,
                                        exampleIssue = issue,
                                        onUseExample = {
                                            attempts += it
                                            val rejection = destination.rejection(session, 3, "alpha", grant, true)
                                            when {
                                                rejection != null -> rejection
                                                fail -> R.string.parity_guide_save_draft
                                                else -> {
                                                    drafts += it
                                                    null
                                                }
                                            }
                                        },
                                        onSelectBot = { error("Unexpected switch") },
                                        onManageBot = { error("Unexpected settings") },
                                        onOpen = { error("Unexpected navigation") },
                                        onSwitchServer = { error("Unexpected switch") },
                                        onRefreshBots = { error("Unexpected refresh") },
                                        onReadProgress = null,
                                        onClose = { error("Unexpected dismissal") },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun expand() {
        ui.onNodeWithText("试用对话示例").performScrollTo().performClick()
    }

    private fun button(idea: OnboardingStarterIdea) = ui.onNodeWithContentDescription("将「${idea.title()}」加入${label}的草稿")

    private fun announcement(message: String) =
        ui.onNode(
            hasText(message) and SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            useUnmergedTree = true,
        )

    @Test
    fun managementFailureIsInlineAndOnlyAnExplicitBackRestoresTheOriginalGuide() {
        val navigation = MobileNavigation(HomePage.Chat)
        val first = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
        navigation.overlay = first
        val owner = TaskOwner("https://guide.invalid", "test", 3, 1L, "alpha", 8L, 0L to 0L)
        var permitted = false
        var current by mutableStateOf(session)
        ui.setContent {
            CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                HermesTheme {
                    val anchor = navigation.guideAnchor
                    val captured = rememberGuideDestination(anchor, current, 3, "alpha", grant)
                    val state = key(anchor) { rememberSaveableStateHolder() }
                    val page = navigation.overlay as? NavigationOverlay.Page
                    if (page != null) {
                        BoundRoutePage(
                            page,
                            "alpha",
                            { null },
                            false,
                            { error("Unexpected dismissal") },
                            visitKey = if (page.route == ParityRoute.OnboardingReplay && anchor != null) anchor else page,
                        ) {
                            state.SaveableStateProvider("usage-help") {
                                val original = requireNotNull(captured)
                                OnboardingFlowScreen(
                                    store = guide,
                                    activeBot = label,
                                    availableBots = listOf("alpha" to label),
                                    exampleDestination = original,
                                    exampleIssue = original.rejection(current, 3, "alpha", grant, true),
                                    onUseExample = { error("Unexpected draft") },
                                    onSelectBot = { error("Unexpected switch") },
                                    onManageBot = { navigation.showGuideSettings(page, owner.takeIf { permitted }) },
                                    onOpen = { error("Unexpected route") },
                                    onSwitchServer = { error("Unexpected switch") },
                                    onRefreshBots = { error("Unexpected refresh") },
                                    onReadProgress = null,
                                    onClose = { navigation.navigateGuide(page) { navigation.overlay = null } },
                                )
                            }
                        }
                    }
                }
            }
        }
        expand()
        val manage = ui.onNodeWithText("管理助手和默认模型")
        manage.performScrollTo().performClick()
        announcement(CHANGED_ROUTE_OWNER).performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(navigation.overlay === first && navigation.workspace == null)
            permitted = true
        }
        manage.performScrollTo().performClick()
        manage.assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(navigation.workspace is HermesWorkspace.Settings)
            current = SessionState("new").apply { botProfile = "alpha" }
            navigation.closeWorkspace()
        }
        ui.onNodeWithText("收起示例").assertExists()
        ui.onNodeWithText("对话或权限已变更。请重新打开使用指南。").performScrollTo().assertIsDisplayed()
        announcement(CHANGED_ROUTE_OWNER).assertDoesNotExist()
        manage.performScrollTo().performClick()
        manage.assertDoesNotExist()
        val second = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
        ui.runOnIdle { navigation.overlay = second }
        ui.onNodeWithText("收起示例").assertDoesNotExist()
        expand()
        button(OnboardingDefaults.starterIdeas.first()).assertIsEnabled()
        ui.runOnIdle { navigation.navigateGuide(second) { navigation.overlay = null } }
        manage.assertDoesNotExist()
        ui.runOnIdle { navigation.closeWorkspace() }
        manage.assertDoesNotExist()
        ui.runOnIdle { assertTrue(navigation.overlay == null && navigation.guideAnchor == null) }
    }

    @Test
    fun aGuideChildCannotRebindExpandedExamplesToAnotherDraftOrGrant() {
        val navigation = MobileNavigation(HomePage.Chat)

        fun openGuide() {
            navigation.overlay = NavigationOverlay.Page(ParityRoute.OnboardingReplay)
        }
        openGuide()
        var current by mutableStateOf(session)
        var permission by mutableStateOf(8L)
        ui.setContent {
            CompositionLocalProvider(LocalInterfacePreferences provides prefs) {
                HermesTheme {
                    val shown = navigation.overlay as NavigationOverlay.Page
                    val visit = navigation.guideAnchor
                    val original = rememberGuideDestination(visit, current, 3, "alpha", permission)
                    val state = key(visit) { rememberSaveableStateHolder() }
                    BoundRoutePage(
                        shown,
                        "alpha",
                        { null },
                        false,
                        { error("Unexpected dismissal") },
                        visitKey = if (shown.route == ParityRoute.OnboardingReplay && visit != null) visit else shown,
                    ) {
                        WorkspaceDialog(onClose = { error("Unexpected dismissal") }) {
                            Box(Modifier.size(330.dp, 448.dp)) {
                                if (shown.route == ParityRoute.OnboardingReplay) {
                                    state.SaveableStateProvider("usage-help") {
                                        val owner = requireNotNull(original)
                                        OnboardingFlowScreen(
                                            store = guide,
                                            activeBot = label,
                                            availableBots = listOf("alpha" to label),
                                            exampleDestination = owner,
                                            exampleIssue = owner.rejection(current, 3, "alpha", permission, true),
                                            onUseExample = { prompt ->
                                                attempts += prompt
                                                owner.rejection(current, 3, "alpha", permission, true).also { error ->
                                                    if (error == null) drafts += prompt
                                                }
                                            },
                                            onSelectBot = { error("Unexpected switch") },
                                            onManageBot = { error("Unexpected settings") },
                                            onOpen = { next ->
                                                navigation.navigateGuide(shown) { navigation.overlay = NavigationOverlay.Page(next) }
                                            },
                                            onSwitchServer = { error("Unexpected switch") },
                                            onRefreshBots = { error("Unexpected refresh") },
                                            onReadProgress = null,
                                            onClose = { error("Unexpected dismissal") },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val scroll = ui.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("usage-help")))

        fun offset(): Float {
            val range = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            return ui.runOnIdle { range.value() }
        }

        fun visitTheme(change: (() -> Unit)? = null) {
            val theme = ui.onNodeWithText("选择主题").performScrollTo()
            val before = offset()
            assertTrue(before > 0f)
            theme.performClick()
            ui.onNode(hasTestTag("usage-help")).assertDoesNotExist()
            ui.runOnIdle {
                val child = navigation.overlay as NavigationOverlay.Page
                assertEquals(ParityRoute.ThemeGallery, child.route)
                change?.invoke()
                navigation.navigateGuide(child, ::openGuide)
            }
            ui.onNodeWithText("收起示例").assertExists()
            // If the grant or draft changed, the form shrinks and legitimately clamps the previous offset.
            if (change == null) assertEquals(before, offset(), 1f)
        }

        val idea = OnboardingDefaults.starterIdeas.first()
        expand()
        visitTheme()
        button(idea).assertIsEnabled()
        visitTheme { permission++ }
        ui.onNodeWithText("对话或权限已变更。请重新打开使用指南。").performScrollTo().assertIsDisplayed()
        button(idea).assertDoesNotExist()
        ui.runOnIdle { openGuide() }
        ui.onNodeWithText("收起示例").assertDoesNotExist()
        assertEquals(0f, offset(), 1f)
        expand()
        visitTheme { current = SessionState("second").apply { botProfile = "alpha" } }
        button(idea).assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(attempts.isEmpty())
            assertTrue(drafts.isEmpty())
            openGuide()
        }
        expand()
        button(idea).performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf(idea.prompt()), drafts) }
    }

    @Test
    fun identicalBotLabelsHaveFullVisibleIdsAndDistinctActionsAtDoubleFontScale() {
        val alpha = "a".repeat(59) + "x"
        val beta = "a".repeat(59) + "y"
        val bots = listOf(alpha to label, beta to label)
        val active = guideAssistantName(alpha, label, bots)
        val selected = mutableListOf<String>()
        ui.setContent {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val scale = minOf(constraints.maxWidth / 340f, constraints.maxHeight / 480f)
                CompositionLocalProvider(LocalInterfacePreferences provides prefs, LocalDensity provides Density(scale, 2f)) {
                    HermesTheme {
                        Box(Modifier.size(320.dp, 456.dp)) {
                            OnboardingFlowScreen(
                                store = guide,
                                activeBot = active,
                                availableBots = bots,
                                exampleIssue = null,
                                onUseExample = { error("Unexpected draft") },
                                onSelectBot = { selected.add(it) },
                                onManageBot = { error("Unexpected settings") },
                                onOpen = { error("Unexpected navigation") },
                                onSwitchServer = { error("Unexpected switch") },
                                onRefreshBots = { error("Unexpected refresh") },
                                onReadProgress = null,
                                onClose = { error("Unexpected dismissal") },
                            )
                        }
                    }
                }
            }
        }
        ui.onNodeWithText("选择助手开始对话").performScrollTo().performClick()
        for (profile in listOf(alpha, beta)) {
            val layouts = mutableListOf<TextLayoutResult>()
            ui
                .onNodeWithText(profile, useUnmergedTree = true)
                .performScrollTo()
                .assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val text = layouts.single()
            assertFalse(text.hasVisualOverflow)
            assertTrue(text.lineCount > 1)
            assertEquals(profile.length, text.getLineEnd(text.lineCount - 1, visibleEnd = true))
            ui.onNodeWithText(profile).assertHasClickAction().performClick()
        }
        ui.runOnIdle { assertEquals(listOf(alpha, beta), selected) }
        expand()
        val idea = OnboardingDefaults.starterIdeas.first()
        ui.onNodeWithContentDescription("将「${idea.title()}」加入${active}的草稿").performScrollTo().assertIsEnabled()
    }

    @Test
    fun eachNamedActionAddsOnlyItsOwnExampleAndConsumesTheOpening() {
        mount()
        val ideas = OnboardingDefaults.starterIdeas
        assertEquals(4, ideas.size)
        for ((index, idea) in ideas.withIndex()) {
            if (index > 0) ui.runOnIdle { opening++ }
            expand()
            ui.runOnIdle { assertEquals(index, attempts.size) }
            val action = button(idea).performScrollTo().assertIsDisplayed()
            val node = action.fetchSemanticsNode()
            val minimum = with(node.layoutInfo.density) { 48.dp.roundToPx() }
            assertTrue(node.size.width >= minimum && node.size.height >= minimum)
            action
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                .assertHasClickAction()
                .assertIsEnabled()
                .performClick()
            for (other in ideas) button(other).assertIsNotEnabled()
            ui.runOnIdle {
                assertEquals(ideas.take(index + 1).map { it.prompt() }, drafts)
                assertEquals(drafts, attempts)
            }
        }
    }

    @Test
    fun everyTranslatedExampleAddsOnlyTheDisplayedDraftAtDoubleFontSize() {
        mount(fontScale = 2f)
        val expected = mutableListOf<String>()
        val primary = setOf(HermesLocale.SYSTEM, HermesLocale.ZH_CN, HermesLocale.EN, HermesLocale.AR)
        val locales = HermesLocale.entries.filterNot { it in primary }
        assertTrue(locales.isNotEmpty())
        for (locale in locales) {
            val localized = context.forHermesLocale(locale)
            val ideas = OnboardingDefaults.starterIdeas
            for (idea in ideas) {
                ui.runOnIdle {
                    language = locale
                    opening++
                }
                ui.onNodeWithText(localized.getString(R.string.parity_start_example)).performScrollTo().performClick()
                val title = idea.title(locale)
                val prompt = idea.prompt(locale)
                ui.onNodeWithText(title).performScrollTo().assertIsDisplayed()
                ui.onNodeWithText(prompt).performScrollTo().assertIsDisplayed()
                val caption = localized.getString(R.string.parity_start_draft)
                val tag = hasTestTag("use-example-${idea.id}")
                val text = mutableListOf<TextLayoutResult>()
                ui
                    .onNode(hasAnyAncestor(tag) and hasText(caption), useUnmergedTree = true)
                    .performScrollTo()
                    .assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(text)) }
                val layout = text.single()
                assertFalse(layout.hasVisualOverflow)
                assertFalse(layout.isLineEllipsized(layout.lineCount - 1))
                assertEquals(caption.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
                ui.runOnIdle { assertEquals(expected, attempts) }
                val action =
                    ui.onNodeWithContentDescription(
                        localized.getString(R.string.parity_start_add_draft, title, label),
                    )
                action
                    .performScrollTo()
                    .assertIsDisplayed()
                    .assertIsEnabled()
                    .performClick()
                expected += prompt
                ui.runOnIdle {
                    assertEquals(expected, attempts)
                    assertEquals(expected, drafts)
                }
                action.assertIsNotEnabled()
            }
        }
    }

    private fun invokeDetached(action: () -> Boolean) {
        val result = runCatching(action)
        val error = result.exceptionOrNull()
        if (error != null) {
            assertTrue(
                "Unexpected error: $error",
                error is IllegalStateException && error.message?.contains("not currently attached") == true,
            )
        } else {
            assertTrue(result.getOrThrow())
        }
    }

    @Test
    fun oldExampleActionsCannotAddTextAfterTranslationCollapseOrReopening() {
        mount()
        expand()
        val idea = OnboardingDefaults.starterIdeas.first()
        val action = ui.onNode(hasTestTag("use-example-${idea.id}"))

        fun readClick(): () -> Boolean {
            val config =
                action
                    .performScrollTo()
                    .assertIsDisplayed()
                    .fetchSemanticsNode()
                    .config
            return requireNotNull(config[SemanticsActions.OnClick].action)
        }

        val original = readClick()
        ui.runOnIdle { language = HermesLocale.JA }
        val jaContext = context.forHermesLocale(HermesLocale.JA)
        val japanese = OnboardingDefaults.starterIdeas.first()
        val japanesePrompt = japanese.prompt(HermesLocale.JA)
        ui.onNodeWithText(japanesePrompt).performScrollTo().assertIsDisplayed()
        val translated = readClick()
        ui.runOnIdle {
            invokeDetached(original)
            assertTrue(attempts.isEmpty())
        }
        ui.onNodeWithText(jaContext.getString(R.string.parity_start_hide_example)).performScrollTo().performClick()
        action.assertDoesNotExist()
        ui.runOnIdle {
            invokeDetached(translated)
            assertTrue(attempts.isEmpty())
        }
        val show = ui.onNodeWithText(jaContext.getString(R.string.parity_start_example))
        show.performScrollTo().performClick()
        val closed = readClick()
        ui.runOnIdle { opening++ }
        show.performScrollTo().performClick()
        val current = readClick()
        ui.runOnIdle {
            invokeDetached(closed)
            invokeDetached(original)
            invokeDetached(translated)
            assertTrue(attempts.isEmpty())
            assertTrue(current())
            assertTrue(current())
            assertEquals(listOf(japanesePrompt), attempts)
            assertEquals(attempts, drafts)
        }
    }

    @Test
    fun failedLastExampleIsVisibleAndRetryableWithoutScrollingBackToTheFirst() {
        fail = true
        mount()
        expand()
        val last = OnboardingDefaults.starterIdeas.last()
        val retry = button(last).performScrollTo()
        retry.performClick()
        ui.waitForIdle()
        ui.onNodeWithText(failure).assertIsDisplayed()
        val previous = announcement(failure).assertIsDisplayed().fetchSemanticsNode().id
        retry.assertIsDisplayed().assertIsEnabled().performClick()
        val repeated = announcement(failure).assertIsDisplayed().fetchSemanticsNode().id
        assertNotEquals(previous, repeated)
        retry.assertIsDisplayed().assertIsEnabled()
        ui.runOnIdle {
            assertEquals(List(2) { last.prompt() }, attempts)
            assertEquals(emptyList<String>(), drafts)
            fail = false
        }
        retry.performClick()
        ui.onNodeWithText(failure).assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(List(3) { last.prompt() }, attempts)
            assertEquals(listOf(last.prompt()), drafts)
        }
    }

    @Test
    fun changingALabelNeverRearmsTheSameDestinationButASeparateOpeningCanHaveTheSameName() {
        mount()
        expand()
        val idea = OnboardingDefaults.starterIdeas.first()
        button(idea).performScrollTo().performClick()
        ui.runOnIdle { label = "同名助手" }
        button(idea).assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals(listOf(idea.prompt()), drafts)
            grant = 9L
            destination = ExampleDestination(session, 3, "alpha", grant)
        }
        button(idea).assertIsEnabled()
        ui.runOnIdle { assertEquals(listOf(idea.prompt()), attempts) }
    }

    @Test
    fun aRevocationAfterRenderingIsRecheckedAtTheTapWithoutChangingTheDraft() {
        mount()
        expand()
        val idea = OnboardingDefaults.starterIdeas.last()
        val button = button(idea).performScrollTo().assertIsEnabled()
        // Deliberately leave exampleIssue null. No recomposition hides the old button for us.
        ui.runOnIdle { grant = null }
        button.performClick()
        announcement("对话或权限已变更。请重新打开使用指南。").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf(idea.prompt()), attempts)
            assertTrue(drafts.isEmpty())
            assertEquals("", session.input)
        }
    }

    @Test
    fun aLostDestinationSupersedesTheOldRetryAndDoesNotAddADraft() {
        fail = true
        mount()
        expand()
        val idea = OnboardingDefaults.starterIdeas.last()
        button(idea).performScrollTo().performClick()
        ui.onNodeWithText(failure).assertIsDisplayed()
        val changed = "对话或权限已变更。请重新打开使用指南。"
        ui.runOnIdle { issue = R.string.parity_guide_dest_changed }
        ui.onNodeWithText(changed).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(failure).assertDoesNotExist()
        for (other in OnboardingDefaults.starterIdeas) button(other).assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf(idea.prompt()), attempts)
            assertEquals(emptyList<String>(), drafts)
        }
    }
}
