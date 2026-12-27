package app.hermes.android

import android.content.Context
import android.view.ViewConfiguration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.HermesThemeMode
import app.hermes.android.designsystem.HermesThemePackSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class GuidanceDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val owner = "guide-test-${UUID.randomUUID()}"
    private val prefs = app.getSharedPreferences(owner, Context.MODE_PRIVATE)
    private val store = OnboardingStore(prefs, owner)
    private var permitted by mutableStateOf(true)
    private var scale by mutableStateOf(1f)
    private val host = GuidanceHost(store, { permitted }, { ui.mainClock.currentTime }, { 1_000_000L })
    private val badge get() = ui.onNodeWithTag("sample-badge", useUnmergedTree = true)
    private val hint get() = ui.onNodeWithTag("guide-tip_unread_drag", useUnmergedTree = true)

    @After
    fun cleanup() {
        ui.mainClock.autoAdvance = true
        app.deleteSharedPreferences(owner)
        app.deleteSharedPreferences("mo.results." + UUID.nameUUIDFromBytes(owner.toByteArray()))
    }

    private fun launch(
        reduced: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        ui.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, scale),
                LocalGuidance provides host,
            ) {
                HermesTheme(HermesThemePackSpec(reduceMotion = reduced, themeMode = HermesThemeMode.Dark)) {
                    GuidanceDriver(host)
                    Box(Modifier.fillMaxSize().observeGuidance(host), contentAlignment = Alignment.Center) { content() }
                }
            }
        }
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false
    }

    private fun nearMiss() {
        badge.performTouchInput {
            down(center)
            moveBy(Offset(width * .8f, 0f), 180L)
            up()
        }
        ui.mainClock.advanceTimeBy(120)
    }

    @Test
    fun upstreamSetupAndDesktopAppearanceOnlyRespondToDeliberateActions() {
        val choices = JSONArray().put(JSONObject().put("id", "focus").put("label", "专注"))
        val layout =
            JSONObject()
                .put("beat", "layout")
                .put("card", JSONObject().put("options", choices))
        var prompt by mutableStateOf(parseServerRequestPrompt("setup_beat", 1, layout, "rose", owner, 7L))
        val answers = mutableListOf<JSONObject>()
        ui.setContent {
            HermesTheme(HermesThemePackSpec(reduceMotion = true)) {
                prompt?.let { request ->
                    ServerRequestPromptDialog(request) {
                        answers += (it as ServerRequestReply.Result).payload
                        prompt = null
                    }
                }
            }
        }
        ui.onNodeWithText("提交选择").assertIsNotEnabled()
        assertTrue(answers.isEmpty())
        ui.onNodeWithText("专注").performScrollTo().performClick()
        ui.onNodeWithText("提交选择").performClick()
        ui.runOnIdle {
            assertEquals("focus", answers.single().getJSONObject("answer").getString("layout"))
            prompt = parseServerRequestPrompt("theme.pick", 2, JSONObject().put("picker", "accent"), "rose", owner, 7L)
        }
        ui.onNodeWithText("转达偏好").assertIsNotEnabled()
        ui.onNodeWithTag("desktop-preference-input").performScrollTo().performTextInput("blue")
        ui.onNodeWithText("转达偏好").performClick()
        ui.runOnIdle {
            assertEquals("blue", answers.last().getString("said"))
            assertTrue(!answers.last().has("picked"))
            prompt = parseServerRequestPrompt("setup_beat", 3, layout, "rose", owner, 7L)
        }
        ui.onNodeWithText("跳过").performClick()
        ui.runOnIdle {
            assertEquals(3, answers.size)
            assertEquals(0, answers.last().length())
        }
    }

    @Test
    fun readingNeverPromptsAndTwoNearMissesOnlyTeachTheUnchangedTarget() {
        var snapshot by mutableStateOf(UnreadSnapshot(notices = setOf("first")))
        var cleared = 0
        launch {
            UnreadBadge(snapshot, "sample-badge", {
                PendingRead(it) {
                    cleared++
                    true
                }
            })
        }
        ui.mainClock.advanceTimeBy(20_000)
        hint.assertDoesNotExist()
        nearMiss()
        ui.runOnIdle { snapshot = UnreadSnapshot(notices = setOf("replacement")) }
        ui.mainClock.advanceTimeBy(100)
        nearMiss()
        ui.mainClock.advanceTimeBy(2_300)
        hint.assertDoesNotExist()
        nearMiss()
        ui.mainClock.advanceTimeBy(700)
        hint.assertDoesNotExist()
        ui.mainClock.advanceTimeBy(1_600)
        hint.assertIsDisplayed()
        ui.onNodeWithContentDescription("关闭提示").performClick()
        ui.mainClock.advanceTimeBy(80)
        hint.assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(0, cleared)
            assertTrue(
                OnboardingStore(prefs, owner)
                    .state.value.dismissedCueIds
                    .contains(GuidanceCue.Unread.id),
            )
            assertTrue(
                store.state.value.masteredCueIds
                    .isEmpty(),
            )
        }
        repeat(2) { nearMiss() }
        ui.mainClock.advanceTimeBy(3_000)
        hint.assertDoesNotExist()
    }

    @Test
    fun readableLargeTypeAndLossOfEligibilitySuppressRatherThanPostponeAHint() {
        val snapshot = UnreadSnapshot(notices = setOf("same"))
        launch(reduced = true) {
            UnreadBadge(snapshot, "sample-badge", { PendingRead(it) { error("No acknowledgement without a successful drag") } })
        }
        ui.runOnIdle { scale = 2f }
        ui.mainClock.advanceTimeBy(100)
        repeat(2) { nearMiss() }
        ui.mainClock.advanceTimeBy(2_500)
        hint.assertDoesNotExist()
        ui.runOnIdle { scale = 1f }
        ui.mainClock.advanceTimeBy(100)
        repeat(2) { nearMiss() }
        ui.runOnIdle { permitted = false }
        ui.mainClock.advanceTimeBy(3_000)
        ui.runOnIdle { permitted = true }
        ui.mainClock.advanceTimeBy(5_000)
        hint.assertDoesNotExist()
        ui.runOnIdle {
            assertNull(host.pending)
            assertTrue(
                store.state.value.seenCueIds
                    .isEmpty(),
            )
        }
        repeat(2) { nearMiss() }
        ui.mainClock.advanceTimeBy(2_500)
        hint.assertIsDisplayed()
        ui.mainClock.advanceTimeBy(6_500)
        hint.assertDoesNotExist()
        assertTrue(
            store.state.value.dismissedCueIds
                .isEmpty(),
        )
    }

    @Test
    fun aSuccessfulReadIsRememberedOnlyAfterTheCapturedMarksWereCleared() {
        val inbox = ResultInboxStore.get(app, owner)
        try {
            val markers = MessageReadState(prefs, owner)
            markers.mark("conversation", true)
            val reads = ConversationReads(inbox, markers, onMarked = { store.mastered(GuidanceCue.Unread) }) { permitted }
            launch {
                UnreadBadge(UnreadSnapshot(marks = setOf("conversation")), "sample-badge", reads::prepareMark)
            }
            ui.runOnIdle { permitted = false }
            ui.mainClock.advanceTimeBy(100)
            badge.performTouchInput {
                down(center)
                moveBy(Offset(width * 2f, 0f))
                up()
            }
            assertTrue(markers.marked("conversation"))
            assertTrue(
                store.state.value.masteredCueIds
                    .isEmpty(),
            )
            ui.runOnIdle { permitted = true }
            ui.mainClock.advanceTimeBy(100)
            badge.performTouchInput {
                down(center)
                moveBy(Offset(width * 2f, 0f))
                up()
            }
            ui.runOnIdle {
                assertTrue(!markers.marked("conversation"))
                assertTrue(GuidanceCue.Unread.id in store.state.value.masteredCueIds)
            }
            repeat(2) { nearMiss() }
            ui.mainClock.advanceTimeBy(3_000)
            hint.assertDoesNotExist()
        } finally {
            inbox.forget { true }
            inbox.deactivate()
        }
    }

    @Test
    fun compactPhoneHasZeroBottomTabBarAndListUnreadDragLearnsAfterTwoNearMisses() {
        verifyWorkspaceGuidance(wide = false, list = true)
    }

    @Test
    fun actualTabletRailLearnsOnlyAfterTwoNearMisses() {
        verifyWorkspaceGuidance(wide = true, list = false)
    }

    @Test
    fun switchingDestinationsInterruptsTheListHintBeforeItIsCounted() {
        verifyWorkspaceGuidance(wide = true, list = true)
    }

    @Test
    fun rtlLargeTextRailKeepsTheUnreadDragInsideItsTab() {
        verifyWorkspaceGuidance(wide = true, list = false, rtlLarge = true)
    }

    @Test
    fun rtlLargeTextPhoneListKeepsTheUnreadDragCleanWithoutBottomBar() {
        verifyWorkspaceGuidance(wide = false, list = true, rtlLarge = true)
    }

    private fun verifyWorkspaceGuidance(
        wide: Boolean,
        list: Boolean,
        rtlLarge: Boolean = false,
    ) {
        val inbox = ResultInboxStore.get(app, owner)
        val markers = MessageReadState(prefs, owner)
        val reads = ConversationReads(inbox, markers, onMarked = { store.mastered(GuidanceCue.Unread) }) { permitted }
        val navigation = MobileNavigation(HomePage.Messages, owner)
        val roster =
            BotProfileStore(
                BotProfileClient {
                    _,
                    _,
                    _,
                    ->
                    error("unexpected network")
                },
                { NativeProfileDirectory("guide", listOf("guide")) },
            )
        val organization = SessionOrganization(prefs)
        val row =
            MessageFeedRow(
                SessionSidebarItem("example", "示例会话", null, false, 1L, {}, profileName = "guide"),
                MessageSummary("未读回复", 1L, 0, MessageStatus.Idle),
                null,
            )
        markers.mark(row.key, true)
        reads.total = row.unreadSnapshot(true)
        try {
            ui.setContent {
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val width = if (wide) 640.dp else 320.dp
                    val factor = minOf(maxWidth.value / width.value, maxHeight.value / 480f)
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density * factor, if (rtlLarge) 2f else 1f),
                        LocalLayoutDirection provides if (rtlLarge) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    ) {
                        HermesTheme(HermesThemePackSpec(reduceMotion = true)) {
                            Box(Modifier.width(width)) {
                                WorkspaceShell(
                                    profiles = roster,
                                    library = null,
                                    mobileActions = null,
                                    guidance = host,
                                    navigation = navigation,
                                    reads = reads,
                                    motion = rememberSlidingMotion(navigation.tab.ordinal),
                                    covered = false,
                                    onSelect = { navigation.selectTab(it, "guide") },
                                    onSearch = {},
                                    onDirectory = {},
                                ) {
                                    if (navigation.tab == HomeTab.Conversations) {
                                        MessageList(
                                            rows = listOf(row),
                                            profiles = roster,
                                            organization = organization,
                                            markers = markers,
                                            callbacks = SidebarMutationCallbacks(),
                                            actions = HomeConversationActions(reads, {}, { _, _ -> }, {}, {}, {}),
                                            minimal = false,
                                            emptyText = null,
                                        )
                                    } else {
                                        Text(navigation.tab.localizedTitle())
                                    }
                                }
                            }
                        }
                    }
                }
            }
            ui.waitForIdle()
            ui.mainClock.autoAdvance = false
            if (wide) {
                ui.onNodeWithTag("home-navigation-rail").assertIsDisplayed()
            } else {
                ui.onNodeWithTag("home-navigation").assertDoesNotExist()
                ui.onNodeWithTag("home-navigation-rail").assertDoesNotExist()
            }
            val target = ui.onNodeWithTag(if (list) "unread-${row.tag}" else "unread-all", useUnmergedTree = true)
            val node = target.assertIsDisplayed().fetchSemanticsNode()
            val bounds = node.boundsInRoot
            val hand = with(node.layoutInfo.density) { 48.dp.roundToPx().toFloat() }
            val threshold = with(node.layoutInfo.density) { 52.dp.toPx() }
            if (!list) {
                val tab = ui.onNodeWithTag("home-Conversations", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertEquals("visible width", hand, bounds.width, .5f)
                assertEquals("visible height", hand, bounds.height, .5f)
                assertTrue(bounds.left >= tab.left && bounds.right <= tab.right)
                assertTrue(bounds.top >= tab.top && bounds.bottom <= tab.bottom)
            }
            val distance = (if (wide || list) bounds.width else bounds.height) * .78f
            assertTrue("near miss at $distance of $threshold", distance >= threshold * .62f && distance < threshold)

            fun attempt() {
                target.performTouchInput {
                    down(center)
                    val dx = if (rtlLarge) -distance else distance
                    moveBy(if (wide || list) Offset(dx, 0f) else Offset(0f, -distance), 180L)
                    up()
                }
                ui.mainClock.advanceTimeBy(100)
            }
            attempt()
            ui.mainClock.advanceTimeBy(2_300)
            hint.assertDoesNotExist()
            attempt()
            if (rtlLarge) {
                ui.mainClock.advanceTimeBy(2_300)
                hint.assertDoesNotExist()
                ui.runOnIdle {
                    assertNull(host.pending)
                    assertTrue(markers.marked(row.key))
                    assertEquals(HomeTab.Conversations, navigation.tab)
                }
                target.performTouchInput {
                    down(Offset(2f, 2f))
                    moveBy(if (wide) Offset(-2f * hand, 0f) else Offset(0f, -2f * hand), 180L)
                    up()
                }
                ui.mainClock.advanceTimeBy(200)
                ui.runOnIdle {
                    assertTrue(!markers.marked(row.key))
                    assertEquals(HomeTab.Conversations, navigation.tab)
                }
                return
            }
            ui.runOnIdle { assertEquals(GuidanceCue.Unread, host.pending?.cue) }
            if (list && wide) {
                ui.onNodeWithTag("home-Resources").performTouchInput {
                    down(center)
                    up()
                }
                ui.mainClock.advanceTimeBy(2_300)
                hint.assertDoesNotExist()
                ui.runOnIdle {
                    assertNull(host.pending)
                    assertEquals(HomeTab.Resources, navigation.tab)
                }
            } else {
                ui.mainClock.advanceTimeBy(2_300)
                hint.assertIsDisplayed()
            }
            ui.runOnIdle { assertTrue(markers.marked(row.key)) }
        } finally {
            inbox.forget { true }
            inbox.deactivate()
        }
    }

    private fun launchPanel(
        locale: HermesLocale = HermesLocale.ZH_CN,
        direction: LayoutDirection = LayoutDirection.Ltr,
    ): ChatPanelMotion {
        lateinit var motion: ChatPanelMotion
        launch(reduced = true) {
            ProvideHermesLocaleLayoutDirection(locale, direction) {
                ChatSidePanel("sample", true, setOf(SplitSecondaryPane.LIBRARY), { _, _ -> Text("资料") }) { panel, _ ->
                    motion = checkNotNull(panel)
                    Box(Modifier.fillMaxSize().openChatSidePanel(panel).testTag("gesture-body"))
                }
            }
        }
        return motion
    }

    private fun TouchInjectionScope.dragPanel(distance: Float) {
        // Cross touch slop early. A single move after 400 ms is already a long press on API 34.
        repeat(5) { moveBy(Offset(-distance / 5f, 0f), 80L) }
    }

    @Test
    fun draggingAfterALongPressDoesNotTeachOrOpenThePanel() {
        val motion = launchPanel()
        val body = ui.onNodeWithTag("gesture-body")
        repeat(2) {
            body.performTouchInput {
                down(Offset(width * .92f, height * .5f))
                advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 50L)
                dragPanel(motion.widthPx * .4f)
                advanceEventTime(250)
                up()
            }
            ui.mainClock.advanceTimeBy(300)
        }
        ui.mainClock.advanceTimeBy(2_800)
        ui.onNodeWithTag("guide-tip_right_drawer", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithTag("chat-side-panel").assertDoesNotExist()
        ui.runOnIdle {
            assertNull(host.pending)
            assertTrue(
                store.state.value.seenCueIds
                    .isEmpty(),
            )
            assertTrue(
                store.state.value.masteredCueIds
                    .isEmpty(),
            )
        }
    }

    @Test
    fun aRealPanelOpeningImmediatelyEndsTheHintAndRecordsSuccess() {
        verifyPanelHint(HermesLocale.ZH_CN, LayoutDirection.Ltr, "向左轻滑即可打开会话活动。")
    }

    @Test
    fun arabicPanelHintLeadsToTheRealOpeningGesture() {
        verifyPanelHint(HermesLocale.AR, LayoutDirection.Rtl, "اسحب قليلًا إلى اليمين لفتح نشاط المحادثة.")
    }

    @Test
    fun rightToLeftLayoutWithEnglishFallbackStillTeachesARightwardSwipe() {
        verifyPanelHint(HermesLocale.EN, LayoutDirection.Rtl, "Swipe right slightly to open conversation activity.")
    }

    private fun verifyPanelHint(
        locale: HermesLocale,
        direction: LayoutDirection,
        expected: String,
    ) {
        val motion = launchPanel(locale, direction)
        val body = ui.onNodeWithTag("gesture-body")
        // Stay inside the panel gesture region but outside the system back gesture inset.
        val start = if (direction == LayoutDirection.Rtl) .12f else .88f
        val distance = if (direction == LayoutDirection.Rtl) -motion.widthPx else motion.widthPx
        repeat(2) {
            body.performTouchInput {
                down(Offset(width * start, height * .5f))
                dragPanel(distance * .22f)
                advanceEventTime(250)
                up()
            }
            ui.mainClock.advanceTimeBy(300)
        }
        ui.mainClock.advanceTimeBy(2_800)
        val panelHint = ui.onNodeWithTag("guide-tip_right_drawer", useUnmergedTree = true)
        panelHint.assertIsDisplayed()
        ui.onNodeWithText(expected).assertIsDisplayed()
        body.performTouchInput {
            down(Offset(width * start, height * .5f))
            dragPanel(distance * .75f)
            up()
        }
        ui.mainClock.advanceTimeBy(400)
        panelHint.assertDoesNotExist()
        ui.onNodeWithTag("chat-side-panel").assertIsDisplayed()
        assertTrue(GuidanceCue.Activity.id in OnboardingStore(prefs, owner).state.value.masteredCueIds)
    }
}
