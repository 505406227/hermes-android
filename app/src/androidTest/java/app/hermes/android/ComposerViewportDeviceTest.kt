package app.hermes.android

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ComposerViewportDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun jumpHasItsOwnSpaceAndResumeIsVisibleOnlyWhenPermitted() {
        var canResume by mutableStateOf(true)
        var jumped by mutableStateOf(false)
        var resumed = 0
        ui.setContent {
            val density = LocalDensity.current.density
            HermesTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, 1.45f)) {
                    Column(Modifier.width(320.dp).height(280.dp)) {
                        ChatWithPrompts(
                            modifier = Modifier.weight(1f),
                            p = LocalPalette.current,
                            live = null,
                            readState = null,
                            allowSessionApproval = false,
                            notices = emptyList(),
                            busy = null,
                            selected = null,
                            onSelect = {},
                            onApproval = { _, _, _ -> },
                            onClarify = { _, _, _ -> },
                            onJumpToBottom = if (jumped) null else ({ jumped = true }),
                        ) {
                            Text("长文持续生成".repeat(60), Modifier.fillMaxSize().testTag("transcript"))
                        }
                        QueueCardFace(
                            p = LocalPalette.current,
                            entry = QueuedPrompt("waiting", "原草稿"),
                            number = 1,
                            height = 52.dp,
                            paused = true,
                            onClick = {},
                            onResume = if (canResume) ({ resumed++ }) else null,
                        )
                    }
                }
            }
        }
        val message = ui.onNodeWithTag("transcript")
        val action = ui.onNodeWithContentDescription("回到底部")
        val card = ui.onNodeWithTag("queue-card-waiting")
        val area = message.fetchSemanticsNode().boundsInRoot
        val button = action.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(area.bottom <= button.top)
        assertTrue(button.bottom <= card.fetchSemanticsNode().boundsInRoot.top)
        ui.onNodeWithText("已暂停", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("继续", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithContentDescription("1，继续队列").performClick()
        ui.runOnIdle {
            assertEquals(1, resumed)
            canResume = false
        }
        ui.onNodeWithText("继续", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("已暂停", useUnmergedTree = true).assertIsDisplayed()
        action.performClick()
        action.assertDoesNotExist()
        assertTrue(message.fetchSemanticsNode().boundsInRoot.bottom > area.bottom)
    }

    @Test
    fun theLastControlStaysReachableAlongsideTheDraftAndPendingApprovalInAShortWindow() {
        val session =
            SessionState("editor").apply {
                input = "保留我的输入"
                live =
                    LiveTurn().apply {
                        parts = listOf(Part.Approval("request", "查看单个附件", "", listOf("once", "deny")))
                    }
            }
        var height by mutableStateOf(320.dp)
        var lastClicked = false
        ui.setContent {
            val density = LocalDensity.current.density
            HermesTheme {
                CompositionLocalProvider(LocalDensity provides Density(density, 2f)) {
                    Column(Modifier.width(320.dp).height(height)) {
                        ChatWithPrompts(
                            modifier = Modifier.weight(1f),
                            p = LocalPalette.current,
                            live = session.live,
                            readState = null,
                            allowSessionApproval = false,
                            notices = emptyList(),
                            busy = null,
                            selected = null,
                            onSelect = {},
                            onApproval = { _, _, _ -> error("Unexpected approval") },
                            onClarify = { _, _, _ -> error("Unexpected answer") },
                            onJumpToBottom = null,
                        ) { Box(Modifier.fillMaxSize()) }
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = session.queue,
                            actions =
                                ComposerQueueActions({
                                }, { _, _ ->
                                }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                            runningInput = RunningInput.Queue,
                            onSend = { error("Unexpected send") },
                            onStop = { error("Unexpected stop") },
                            availableHeight = height,
                            status = {
                                repeat(7) { index ->
                                    TextButton(
                                        onClick = { lastClicked = index == 6 },
                                        modifier = Modifier.testTag("extra-$index"),
                                    ) { Text("第${index + 1}项") }
                                }
                            },
                        )
                    }
                }
            }
        }
        ui.onNodeWithTag("composer-action").assertIsDisplayed()
        ui.runOnIdle { height = 220.dp }
        ui
            .onNodeWithTag("extra-6")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.onNodeWithTag("chat-prompt-controls").assertIsDisplayed()
        ui.onNodeWithTag("composer-action").assertIsDisplayed()
        ui.onNodeWithTag("extra-0").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(lastClicked)
            assertEquals("保留我的输入", session.input)
        }
    }
}
