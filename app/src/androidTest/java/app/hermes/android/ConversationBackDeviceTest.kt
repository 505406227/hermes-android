package app.hermes.android

import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ConversationBackDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun backDismissesOnlyVisibleSuggestionsAndRetainsDraftAndCursor() {
        val session = SessionState("test").apply { input = "给 @" }
        val group = HostedGroupRoom("test", "room", "讨论", emptyList(), true, 0L)
        val covered = mutableStateOf(false)
        val inGroup = mutableStateOf(true)
        lateinit var dispatcher: OnBackPressedDispatcher
        var exits = 0
        ui.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            BackHandler { exits++ }
            HermesTheme {
                CompositionLocalProvider(
                    LocalPaneBackEnabled provides !covered.value,
                    LocalSoftwareKeyboardController provides null,
                ) {
                    Column {
                        ChatComposer(
                            p = LocalPalette.current,
                            session = session,
                            queue = ComposerQueue(),
                            actions = ComposerQueueActions({}, { _, _ -> }, {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }, {}),
                            runningInput = RunningInput.Queue,
                            onSend = { error("Back sent a message") },
                            onStop = {},
                            locationSharingRoom = if (inGroup.value) group else null,
                            mentionCandidates = listOf(BotMentionCandidate("alice", isSeatedInGroup = true)),
                            slashCapabilities = SlashCommandCapabilities(sessionAuthority = true, canSwitchModel = true),
                            onSlashCommand = { error("Back ran a command") },
                        )
                    }
                }
            }
        }
        ui.onAllNodesWithText("@alice").assertCountEquals(1)
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onAllNodesWithText("@alice").assertCountEquals(0)
        ui.runOnIdle {
            assertEquals("给 @", session.input)
            assertEquals(3, session.composerEditor.selection.end)
            assertEquals(0, exits)
            dispatcher.onBackPressed()
            assertEquals(1, exits)
            session.input = "给 @a"
            covered.value = true
        }
        ui.onAllNodesWithText("@alice").assertCountEquals(1)
        ui.runOnIdle {
            dispatcher.onBackPressed()
            assertEquals(2, exits)
            covered.value = false
        }
        ui.onAllNodesWithText("@alice").assertCountEquals(1)
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onAllNodesWithText("@alice").assertCountEquals(0)
        ui.runOnIdle {
            assertEquals("给 @a", session.input)
            inGroup.value = false
            session.input = "/mod"
        }
        ui.onAllNodesWithText("/model").assertCountEquals(1)
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.onAllNodesWithText("/model").assertCountEquals(0)
        ui.runOnIdle {
            assertEquals("/mod", session.input)
            assertEquals(4, session.composerEditor.selection.end)
            assertEquals(2, exits)
        }
    }

    @Test
    fun inactiveTabAndCoveredRowsNeverStealBack() {
        val hidden = ConversationSwipes().apply { reveal("hidden", true) }
        val visible =
            ConversationSwipes().apply {
                reveal("first", true)
                reveal("second", true)
            }
        val covered = mutableStateOf(true)
        lateinit var dispatcher: OnBackPressedDispatcher
        var exits = 0
        ui.setContent {
            dispatcher = requireNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            BackHandler { exits++ }
            CompositionLocalProvider(LocalPaneBackEnabled provides !covered.value) {
                visible.HandleBack(active = true)
                hidden.HandleBack(active = false)
            }
        }
        ui.runOnIdle {
            dispatcher.onBackPressed()
            assertEquals(1, exits)
            assertTrue("first" in visible)
            assertTrue("second" in visible)
            covered.value = false
        }
        ui.runOnIdle { dispatcher.onBackPressed() }
        ui.runOnIdle {
            assertEquals(1, exits)
            assertFalse("first" in visible)
            assertFalse("second" in visible)
            assertTrue("hidden" in hidden)
            dispatcher.onBackPressed()
            assertEquals(2, exits)
        }
    }
}
