package app.hermes.android

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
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
    }

    @Test
    fun rightPanelTracksThePointerBeforeUpAndReversesWithoutChangingDrawers() {
        lateinit var motion: ChatPanelMotion
        ui.setContent {
            HermesTheme {
                val left = rememberDrawerState(DrawerValue.Closed)
                ModalNavigationDrawer(
                    drawerState = left,
                    drawerContent = { ModalDrawerSheet(Modifier.width(250.dp)) { Text("会话") } },
                ) {
                    ChatSidePanel("sample", true, setOf(SplitSecondaryPane.LIBRARY), { _, _ -> Text("产物") }) { panel, _ ->
                        motion = checkNotNull(panel)
                        Box(Modifier.fillMaxSize().openChatSidePanel(panel).testTag("chat-body"))
                    }
                }
            }
        }
        val root = ui.onRoot(useUnmergedTree = true)
        root.performTouchInput {
            down(Offset(width * .91f, height * .5f))
            moveTo(Offset(width * .55f, height * .5f), 150)
        }
        val half = ui.runOnIdle { motion.revealed / motion.widthPx }
        assertTrue("first fraction $half", half in .24f..0.48f)
        ui.onNodeWithTag("chat-side-panel").assertIsDisplayed()
        root.performTouchInput {
            moveTo(Offset(width * .76f, height * .5f), 150)
            advanceEventTime(220)
            up()
        }
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(0f, motion.revealed, 1f) }
        root.performTouchInput {
            down(Offset(width * .92f, height * .5f))
            moveTo(Offset(width * .16f, height * .5f), 300)
            up()
        }
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(motion.widthPx, motion.revealed, 1f) }
        root.performTouchInput {
            down(Offset(width * .17f, height * .5f))
            moveTo(Offset(width * .5f, height * .5f), 140)
        }
        ui.runOnIdle { assertTrue(motion.revealed / motion.widthPx in .48f..0.85f) }
        root.performTouchInput {
            moveTo(Offset(width * .88f, height * .5f), 250)
            up()
        }
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(0f, motion.revealed, 1f) }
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
        var active by mutableStateOf(HomeTab.Settings)
        ui.setContent {
            HermesTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    HomeNavigationBar(active, { active = it }, reads, rememberSlidingMotion(active.ordinal))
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
            assertEquals(2, store.state.value.entries.count { it.unread })
            assertEquals(HomeTab.Settings, active)
        }
        badge.performTouchInput {
            down(center)
            moveBy(Offset(0f, -height * 2f))
        }
        val third = ui.runOnIdle {
            publish("three").also { reads.total = UnreadSnapshot(setOf(first, second, it), setOf("request"), setOf("manual")) }
        }
        badge.performTouchInput { up() }
        ui.runOnIdle {
            assertEquals(listOf(third), store.state.value.entries.filter { it.unread }.map { it.key })
            assertTrue(markers.hasRead("request") && !markers.marked("manual"))
            assertEquals(HomeTab.Settings, active)
        }
    }

    @Test
    fun readingSizeIsChangedFromTheSameFloatingChoiceAsEffort() {
        var chosen by mutableStateOf(ReadingSize.Standard)
        ui.setContent {
            HermesTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    ReadingSizePicker(chosen) { chosen = it }
                }
            }
        }
        ui.onNodeWithTag("reading-size").performClick()
        ui.onNodeWithTag("reading-Large").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(ReadingSize.Large, chosen) }
    }
}
