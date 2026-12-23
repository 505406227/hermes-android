package app.hermes.android

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DelegationNoticeBlockTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun messagesAlwaysStayOneLineEvenWhenTheTranscriptIsFullyExpanded() {
        val choice = mutableStateOf(TranscriptDisplayChoice())
        val raw = "[ASYNC DELEGATION BATCH COMPLETE — deleg_aed7a4ba]\n第一项\n  包含缩进的结果\n\n最后一项。"
        val notice = Part.DelegationNotice(raw, "deleg_aed7a4ba", 3, 1)
        compose.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalTranscriptDisplay provides choice.value) {
                    DelegationNoticeBlock(LocalPalette.current, notice)
                }
            }
        }
        val header = compose.onNodeWithText("子代理 · 3 项任务")
        val bounds = header.fetchSemanticsNode().boundsInRoot
        for ((index, mode) in TranscriptDisplayMode.entries.withIndex()) {
            compose.runOnIdle { choice.value = TranscriptDisplayChoice(mode, index + 1) }
            header.assertIsDisplayed().assertHasNoClickAction()
            compose.onNodeWithText("失败").assertIsDisplayed()
            assertEquals(bounds.height, header.fetchSemanticsNode().boundsInRoot.height, 1f)
            compose.onNodeWithText(raw).assertDoesNotExist()
        }
    }

    @Test
    fun theSideReaderContainsTheEntireReportEvenWithNoChildTranscript() {
        val raw = "[ASYNC DELEGATION BATCH COMPLETE — deleg_aed7a4ba]\n第一段\n\n最后一段"
        compose.setContent {
            HermesTheme {
                SubagentThreadReader(
                    LocalPalette.current,
                    "委派结果原文",
                    raw,
                    SubState.DONE,
                    false,
                    emptyList(),
                    running = false,
                    hasMore = false,
                    onRefresh = null,
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("委派结果原文").assertIsDisplayed()
        compose.onNodeWithText(raw).assertIsDisplayed()
    }
}
