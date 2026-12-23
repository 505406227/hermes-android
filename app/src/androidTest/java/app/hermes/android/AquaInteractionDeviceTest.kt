package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesReadingSize
import app.hermes.android.designsystem.HermesTheme
import app.hermes.android.designsystem.hermesSessionRowSwipe
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class AquaInteractionDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val owner = "aqua-${UUID.randomUUID()}"
    private val store = ResultInboxStore.get(app, owner)
    private val markers = MessageReadState(app.getSharedPreferences(owner, Context.MODE_PRIVATE), owner)
    private val reads = ConversationReads(store, markers) { true }

    @After
    fun cleanup() {
        store.forget { true }
        store.deactivate()
        app.deleteSharedPreferences(owner)
        app.deleteSharedPreferences("mo.results." + UUID.nameUUIDFromBytes(owner.toByteArray()))
    }

    @Test
    fun rightPanelTracksThePointerBeforeUpAndReversesWithoutChangingDrawers() {
        assertPanelTravel(LayoutDirection.Ltr)
    }

    @Test
    fun endPanelMirrorsInRtlAndReversesWithoutOpeningHistory() {
        assertPanelTravel(LayoutDirection.Rtl)
    }

    @Test
    fun feedRowsInBothDirectionsRevealReverseAndLeaveVerticalScrollingAlone() {
        var direction by mutableStateOf(LayoutDirection.Ltr)
        var fromEnd by mutableStateOf(false)
        var expanded by mutableStateOf(false)
        var releases = 0
        ui.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .testTag("feed-row")
                        .hermesSessionRowSwipe(
                            owner = "session",
                            revealed = expanded,
                            distance = 120f,
                            fromEnd = fromEnd,
                            onDrag = {},
                            onRelease = { offset, _, _ ->
                                expanded = offset >= 60f
                                releases++
                            },
                        ),
                )
            }
        }
        val row = ui.onNodeWithTag("feed-row")
        for (locale in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            for (group in listOf(false, true)) {
                ui.runOnIdle {
                    direction = locale
                    fromEnd = group
                }
                val sign = if ((locale == LayoutDirection.Rtl) != group) -1f else 1f
                val before = ui.runOnIdle { releases }
                row.performTouchInput {
                    down(center)
                    moveTo(center + Offset(-160f * sign, 0f), 100)
                    up()
                    down(center)
                    moveTo(center + Offset(20f, 140f), 100)
                    up()
                }
                ui.runOnIdle { assertEquals(before, releases) }
                row.performTouchInput {
                    down(center)
                    moveTo(center + Offset(160f * sign, 0f), 100)
                    up()
                }
                ui.runOnIdle { assertTrue(expanded) }
                row.performTouchInput {
                    down(center)
                    moveTo(center + Offset(-160f * sign, 0f), 100)
                    up()
                }
                ui.runOnIdle {
                    assertTrue(!expanded)
                    assertEquals(before + 2, releases)
                }
            }
        }
    }

    private fun assertPanelTravel(direction: LayoutDirection) {
        lateinit var motion: ChatPanelMotion
        lateinit var startDrawer: DrawerState
        ui.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                HermesTheme {
                    startDrawer = rememberDrawerState(DrawerValue.Closed)
                    ModalNavigationDrawer(
                        drawerState = startDrawer,
                        drawerContent = { ModalDrawerSheet(Modifier.width(250.dp)) { Text("会话") } },
                    ) {
                        ChatSidePanel("sample", true, setOf(SplitSecondaryPane.LIBRARY), { _, _ -> Text("产物") }) { panel, _ ->
                            motion = checkNotNull(panel)
                            Box(Modifier.fillMaxSize().openChatSidePanel(panel).testTag("chat-body"))
                        }
                    }
                }
            }
        }
        val root = ui.onRoot(useUnmergedTree = true)

        // Measure displacements from the logical end, including in wide windows capped at 420 dp.
        fun TouchInjectionScope.endPoint(fraction: Float): Offset {
            val inset = motion.widthPx * fraction
            return Offset(if (direction == LayoutDirection.Rtl) inset else width - inset, height * .5f)
        }

        root.performTouchInput {
            down(endPoint(.09f))
            moveTo(endPoint(.45f), 150)
        }
        val half = ui.runOnIdle { motion.revealed / motion.widthPx }
        assertTrue("first fraction $half", half in .24f..0.48f)
        ui.onNodeWithTag("chat-side-panel").assertIsDisplayed()
        root.performTouchInput {
            moveTo(endPoint(.24f), 150)
            advanceEventTime(220)
            up()
        }
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(0f, motion.revealed, 1f) }
        root.performTouchInput {
            down(endPoint(.08f))
            moveTo(endPoint(.84f), 300)
            up()
        }
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(motion.widthPx, motion.revealed, 1f) }
        root.performTouchInput {
            down(endPoint(.83f))
            moveTo(endPoint(.5f), 140)
        }
        ui.runOnIdle { assertTrue(motion.revealed / motion.widthPx in .48f..0.85f) }
        root.performTouchInput {
            moveTo(endPoint(.12f), 250)
            up()
        }
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(0f, motion.revealed, 1f) }
        ui.runOnIdle { assertTrue(startDrawer.isClosed) }
    }

    @Test
    fun revokedBatchPreservesBothReceiptsEvenWhenTheOtherBotStillHasABadge() {
        val revocations = DeliveryRevocations()
        var mastered = 0
        val secured =
            ConversationReads(
                store,
                markers,
                onMarked = { mastered++ },
                authorize = { _, results ->
                    val leases = results.map { revocations.capture(requireNotNull(it.source.profile), setOf(it.source.owner)) }
                    val allowed: DeliveryPermission = { leases.all { it() } }
                    allowed
                },
            ) { true }

        fun publish(
            profile: String,
            id: String,
        ): String {
            val result = TaskResult(ResultSource(ResultKind.Native, profile, id, "turn", "回复"), 123L, "答复", "完成")
            store.publish(result)
            return result.key
        }

        val first = publish("a", "one")
        val second = publish("b", "two")
        markers.mark("manual", true)
        val all = UnreadSnapshot(setOf(first, second), setOf("request"), setOf("manual"))
        secured.total = all
        ui.setContent {
            HermesTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                    WorkspaceNavigationRail(HomeTab.Management, {}, secured, {})
                }
            }
        }
        val badge = ui.onNodeWithTag("unread-all", useUnmergedTree = true)

        fun begin() {
            badge.performTouchInput {
                down(center)
                moveBy(Offset(0f, -height * 2f))
            }
        }

        fun untouched() {
            ui.runOnIdle {
                assertTrue(
                    store.state.value.entries
                        .all { it.unread },
                )
                assertTrue(markers.marked("manual"))
                assertTrue(!markers.hasRead("request"))
                assertEquals(0, mastered)
            }
        }
        begin()
        ui.runOnIdle {
            revocations.revoke("a", "one")
            secured.total = UnreadSnapshot(setOf(second))
        }
        badge.performTouchInput { up() }
        untouched()

        // Reopening the same target must not revive a grant captured before a second revocation.
        ui.runOnIdle { secured.total = all }
        begin()
        ui.runOnIdle { revocations.revoke("a") }
        badge.performTouchInput { up() }
        untouched()

        // A new independent gesture can acknowledge the remaining Bot and only that Bot.
        ui.runOnIdle { secured.total = UnreadSnapshot(setOf(second)) }
        begin()
        val newer =
            ui.runOnIdle {
                publish("b", "three").also { secured.total = UnreadSnapshot(setOf(second, it)) }
            }
        badge.performTouchInput { up() }
        ui.runOnIdle {
            assertEquals(
                setOf(first, newer),
                store.state.value.entries
                    .filter { it.unread }
                    .map { it.key }
                    .toSet(),
            )
            assertTrue(markers.marked("manual"))
            assertTrue(!markers.hasRead("request"))
            assertEquals(1, mastered)
        }
    }

    @Test
    fun permissionDenialAndStaleStoreGenerationPreventAllWritesAndMastery() {
        var mastered = 0
        val secured = ConversationReads(store, markers, onMarked = { mastered++ }) { true }
        val source = ResultSource(ResultKind.Native, "a", "public", "turn", "回复", storedId = "disk")
        val result = TaskResult(source, 124, "答复", "内容")
        store.publish(result)
        markers.mark("manual", true)
        val snapshot = UnreadSnapshot(setOf(result.key), setOf("notice"), setOf("manual"))
        val denied = app.accountPreferences("deniedPhysicalSessions", owner)
        val key = profileSessionKey("a", "disk")
        try {
            val revoked = requireNotNull(secured.prepareMark(snapshot))
            denied.edit().putBoolean(key, true).apply()
            assertTrue(!revoked.finish(snapshot))
            denied.edit().remove(key).apply()
            assertTrue(!revoked.finish(snapshot))
            val stale = requireNotNull(secured.prepareMark(snapshot))
            store.retainProfiles(setOf("a", "b"))
            assertTrue(!stale.finish(snapshot))
            assertTrue(markers.marked("manual") && !markers.hasRead("notice"))
            assertTrue(
                store.state.value.entries
                    .single()
                    .unread,
            )
            assertEquals(0, mastered)
            assertTrue(secured.mark(snapshot))
            assertEquals(1, mastered)
        } finally {
            denied.edit().remove(key).apply()
        }
    }

    @Test
    fun aReversedDragDoesNothingAndASuccessfulDragOnlyClearsTheCapturedItems() {
        fun publish(id: String): String {
            val source = ResultSource(ResultKind.Group, "alpha", "group:alpha:demo", id, "项目讨论")
            val result = TaskResult(source, 123L, "答复", "完成")
            store.publish(result)
            return result.key
        }
        val first = publish("one")
        val second = publish("two")
        markers.mark("manual", true)
        reads.total = UnreadSnapshot(setOf(first, second), setOf("request"), setOf("manual"))
        var active by mutableStateOf(HomeTab.Management)
        ui.setContent {
            HermesTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                    WorkspaceNavigationRail(active, { active = it }, reads, {})
                }
            }
        }
        val badge = ui.onNodeWithTag("unread-all", useUnmergedTree = true)
        badge.assertIsDisplayed().performTouchInput {
            down(center)
            moveBy(Offset(0f, -height * 2f))
            moveBy(Offset(0f, height * 1.8f))
            up()
        }
        ui.runOnIdle {
            assertEquals(
                2,
                store.state.value.entries
                    .count { it.unread },
            )
            assertEquals(HomeTab.Management, active)
        }
        badge.performTouchInput {
            down(center)
            moveBy(Offset(0f, -height * 2f))
        }
        val third =
            ui.runOnIdle {
                publish("three").also { reads.total = UnreadSnapshot(setOf(first, second, it), setOf("request"), setOf("manual")) }
            }
        badge.performTouchInput { up() }
        ui.runOnIdle {
            assertEquals(
                listOf(third),
                store.state.value.entries
                    .filter { it.unread }
                    .map { it.key },
            )
            assertTrue(markers.hasRead("request") && !markers.marked("manual"))
            assertEquals(HomeTab.Management, active)
        }
    }

    @Test
    fun readingSizeIsChangedFromTheSameFloatingChoiceAsEffort() {
        var chosen by mutableStateOf(HermesReadingSize.Standard)
        ui.setContent {
            HermesTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    ReadingSizePicker(chosen) { chosen = it }
                }
            }
        }
        ui.onNodeWithTag("reading-size").performClick()
        ui.onNodeWithTag("reading-Large").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(HermesReadingSize.Large, chosen) }
    }
}
