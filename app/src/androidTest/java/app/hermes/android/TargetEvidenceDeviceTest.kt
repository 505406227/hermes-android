package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Real Compose controls. No network or real approval/kill is performed. */
class TargetEvidenceDeviceTest {
    @get:Rule val ui = createComposeRule()

    private val exact = "选".repeat(499) + "📱"

    private fun editDenial() {
        val field = ui.onNode(hasSetTextAction())
        field.performTextReplacement(exact + "字")
        ui.onNodeWithText("拒绝").assertIsNotEnabled()
        ui.onNodeWithText("请缩短原因", substring = true, useUnmergedTree = true).assertExists()
        assertEquals(exact + "字", field.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        field.performTextReplacement(exact)
        ui.onNodeWithText("拒绝").assertIsEnabled()
    }

    @Test fun desktopDenialCanBeCorrectedWithoutSplittingAnEmoji() {
        val submitted = mutableListOf<Pair<String, String?>>()
        val prompt = Part.Approval("a", "访问文件", "", listOf("deny", "once"), kind = "access")
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ApprovalCard(
                        LocalPalette.current,
                        prompt,
                        busy = false,
                        onSubmitWithReason = { choice, reason -> submitted += choice to reason },
                    ) { error("wrong callback") }
                }
            }
        }
        ui.onNodeWithText("附带拒绝原因…").performScrollTo().performClick()
        editDenial()
        ui.runOnIdle { assertTrue(submitted.isEmpty()) }
        ui.onNodeWithText("拒绝").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("deny" to exact), submitted) }
    }

    @Test fun nativeApprovalRedactsCredentialsShowsContextAndKeepsReasonOptionalWithoutOverpromising() {
        val submitted = mutableListOf<Pair<String, String?>>()
        val secret = "secret_token_abc123456"
        val prompt =
            Part.Approval(
                requestId = "access-1",
                command = "curl -H 'Authorization: Bearer $secret' https://api.example.com/v1 --keep-flag=yes --final-tail-check",
                description = "",
                choices = listOf("deny", "once"),
                kind = "access",
                path = "docs/release.md",
            )
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(
                    LocalApprovalReviewContext provides
                        ApprovalReviewContext(
                            botName = "研发助手",
                            botProfile = "dev-bot",
                            sessionLabel = "发布检查",
                            sessionId = "sess-42",
                        ),
                ) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        ApprovalCard(
                            p = LocalPalette.current,
                            part = prompt,
                            busy = false,
                            onSubmitWithReason = { choice, reason -> submitted += choice to reason },
                        ) { error("wrong callback") }
                    }
                }
            }
        }
        ui.onNodeWithText("研发助手", substring = true).assertExists()
        ui.onNodeWithText("发布检查", substring = true).assertExists()
        ui.onNodeWithText("docs/release.md", substring = true).assertExists()
        ui.onNodeWithText("--keep-flag=yes", substring = true).assertExists()
        ui.onNodeWithText("--final-tail-check", substring = true).assertExists()
        ui.onAllNodesWithText(secret, substring = true).assertCountEquals(0)

        ui.onNodeWithText("附带拒绝原因…").performScrollTo().performClick()
        ui.onNodeWithText("是否采纳由服务端决定", substring = true, useUnmergedTree = true).assertExists()
        ui.onAllNodesWithText("拒绝时会将原因发给服务器", substring = true, useUnmergedTree = true).assertCountEquals(0)
        ui.onNodeWithText("拒绝").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("deny" to null), submitted) }
    }

    @Test fun externalConnectionDenialUsesTheSameCorrectionAndSubmissionRules() {
        val replies = mutableListOf<ServerRequestReply>()
        val prompt =
            ServerRequestPrompt.ConnectionRequest(
                "id",
                "id",
                "bot",
                "account",
                1L,
                "session",
                1L,
                null,
                "service",
                "访问资料",
                "资料库",
                listOf("只读"),
                "查询资料",
            )
        ui.setContent {
            HermesTheme { ServerRequestPromptDialog(prompt) { replies += it } }
        }
        ui.onNodeWithText("附带拒绝原因…").performScrollTo().performClick()
        editDenial()
        ui.runOnIdle { assertTrue(replies.isEmpty()) }
        ui.onNodeWithText("拒绝").performClick()
        ui.runOnIdle {
            val result = (replies.single() as ServerRequestReply.Result).payload
            assertFalse(result.getBoolean("approved"))
            assertEquals(exact, result.getString("reason"))
        }
    }

    @Test fun changedChildRefPreservesTheDraftAndRefusesBothWrites() {
        var generation = 4
        val calls = mutableListOf<String>()
        val client =
            SubagentControlClient { _, method, _ ->
                calls += method
                val child =
                    JSONObject()
                        .put("subagent_id", "child")
                        .put("status", "running")
                        .put("goal", "核对资料")
                        .put("started_at", 1234.5)
                        .put("execution_generation", 4)
                        .put("ref", JSONObject().put("execution_generation", generation))
                JSONObject().put("subagents", JSONArray().put(child))
            }
        val pane = SubagentPaneControlController(client, "bot", "parent")
        val selected = runBlocking { pane.refreshChildren().single() }
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SubagentInterventionBar(pane, selected, rememberCoroutineScope())
                }
            }
        }
        ui.onNodeWithTag("subagent-steer-input").performTextReplacement("draft")
        ui.runOnIdle { generation++ }
        ui.onNodeWithTag("subagent-steer-send").performScrollTo().performClick()
        ui.onNodeWithTag("subagent-interrupt-btn").performScrollTo().performClick()
        ui.onNodeWithText("确认中断").performClick()
        ui.runOnIdle {
            assertEquals(List(3) { "subagent.list" }, calls)
            assertFalse(selected.interruptRequested)
            assertEquals("draft", selected.draft)
        }
    }

    @Test fun unknownProcessIsReadOnlyAndReplacingTheConfirmedProcessCannotStopIt() {
        var stamp = 45.401012
        val calls = mutableListOf<String>()
        val client =
            SubagentControlClient { _, method, _ ->
                calls += method
                JSONObject().put(
                    "processes",
                    JSONArray()
                        .put(JSONObject().put("session_id", "incomplete"))
                        .put(
                            JSONObject()
                                .put("session_id", "exact")
                                .put("command", "check")
                                .put("started_epoch", stamp)
                                .put("status", "running"),
                        ),
                )
            }
        val pane = SubagentPaneControlController(client, "bot", "parent")
        runBlocking { pane.refreshProcesses() }
        ui.setContent {
            HermesTheme {
                val scope = rememberCoroutineScope()
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    BackgroundProcessControlList(
                        processes = pane.processes,
                        onKillProcess = { entry -> scope.launch { pane.killProcess(entry) } },
                        onStopAllProcesses = { entries -> scope.launch { pane.stopAllProcesses(entries) } },
                    )
                }
            }
        }
        ui.onNodeWithText("incomplete").assertExists()
        ui.onNodeWithText("只读").assertExists()
        ui.onAllNodesWithContentDescription("终止后台进程").assertCountEquals(1)
        ui.onNodeWithContentDescription("终止后台进程").performScrollTo().performClick()
        ui.runOnIdle { stamp += 0.00001 }
        ui.onNodeWithText("确认终止").performClick()
        ui.runOnIdle {
            assertEquals(listOf("process.list", "process.list"), calls)
            assertEquals("进程已变化。请核对列表。", pane.processFeedback)
        }
    }
}
