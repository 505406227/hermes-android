package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

class ApprovalProgressiveDisclosureDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun fullRequest(
        requestId: String = "req-1",
        command: String = "git status",
    ) = Part.Approval(
        requestId = requestId,
        command = command,
        description = "检查仓库状态",
        choices = listOf("deny", "once", "session", "always"),
        allowPermanent = true,
        toolName = "terminal",
    )

    private fun assertSessionBeforeAlways() {
        ui.onNodeWithText("始终允许").performScrollTo()
        val sessionBounds = ui.onNodeWithText("本会话允许").fetchSemanticsNode().boundsInRoot
        val alwaysBounds = ui.onNodeWithText("始终允许").fetchSemanticsNode().boundsInRoot
        val ordered =
            if (abs(sessionBounds.top - alwaysBounds.top) > 1f) {
                sessionBounds.top < alwaysBounds.top
            } else {
                sessionBounds.left < alwaysBounds.left
            }
        assertTrue("Expected 本会话允许 ($sessionBounds) before 始终允许 ($alwaysBounds)", ordered)
    }

    @Test fun standardApprovalCardShowsLongerOptionsImmediately() {
        val choices = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ApprovalCard(
                        p = LocalPalette.current,
                        part = fullRequest(),
                        busy = false,
                        available = true,
                        allowSession = true,
                        allowPermanent = true,
                        progressiveLongerApproval = false,
                    ) { choices.add(it) }
                }
            }
        }
        ui.onNodeWithTag("approval-more-options").assertDoesNotExist()
        ui.onNodeWithText("本会话允许").assertExists()
        ui.onNodeWithText("始终允许").assertExists()
        assertSessionBeforeAlways()
    }

    @Test fun minimalApprovalCardDisclosesLongerOptionsProgressivelyAndResetsOnSwitch() {
        val prompt = mutableStateOf(fullRequest(requestId = "req-1", command = "git status"))
        val available = mutableStateOf(true)
        val choices = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ApprovalCard(
                        p = LocalPalette.current,
                        part = prompt.value,
                        busy = false,
                        available = available.value,
                        allowSession = true,
                        allowPermanent = true,
                        progressiveLongerApproval = true,
                    ) { choices.add(it) }
                }
            }
        }
        ui.onNodeWithText("拒绝").assertExists()
        ui.onNodeWithText("允许一次").assertExists()
        ui.onNodeWithTag("approval-more-options").assertExists()
        ui.onAllNodesWithText("本会话允许").assertCountEquals(0)
        ui.onAllNodesWithText("始终允许").assertCountEquals(0)

        ui.onNodeWithText("更多授权选项").performScrollTo().performClick()
        ui.onNodeWithTag("approval-more-options").assertDoesNotExist()
        assertSessionBeforeAlways()

        ui.onNodeWithText("本会话允许").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-session").assertExists()
        ui.runOnIdle { assertTrue(choices.isEmpty()) }
        ui.onNodeWithText("取消").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-session").assertDoesNotExist()
        ui.runOnIdle { assertTrue(choices.isEmpty()) }

        // Switching requestId resets expanded longer options.
        ui.runOnIdle { prompt.value = fullRequest(requestId = "req-2", command = "git status") }
        ui.onNodeWithTag("approval-more-options").assertExists()
        ui.onAllNodesWithText("本会话允许").assertCountEquals(0)
        ui.onAllNodesWithText("始终允许").assertCountEquals(0)

        // Authority/availability loss resets expanded longer options.
        ui.onNodeWithText("更多授权选项").performScrollTo().performClick()
        ui.onNodeWithText("本会话允许").assertExists()
        ui.runOnIdle { available.value = false }
        ui.onNodeWithTag("approval-more-options").assertDoesNotExist()
        ui.runOnIdle { available.value = true }
        ui.onNodeWithTag("approval-more-options").assertExists()
        ui.onAllNodesWithText("本会话允许").assertCountEquals(0)

        // Target change under the same requestId resets expanded longer options.
        ui.onNodeWithText("更多授权选项").performScrollTo().performClick()
        ui.onNodeWithText("本会话允许").assertExists()
        ui.runOnIdle { prompt.value = fullRequest(requestId = "req-2", command = "git diff") }
        ui.onNodeWithTag("approval-more-options").assertExists()
        ui.onAllNodesWithText("本会话允许").assertCountEquals(0)

        // Confirming session inside second confirmation submits once.
        ui.onNodeWithText("更多授权选项").performScrollTo().performClick()
        ui.onNodeWithText("本会话允许").performScrollTo().performClick()
        ui
            .onNode(hasText("本会话允许") and hasAnyAncestor(hasTestTag("approval-confirm-session")))
            .performScrollTo()
            .performClick()
        ui.runOnIdle { assertEquals(listOf("session"), choices) }
    }

    @Test fun minimalApprovalMorphContentMatchesProgressiveDisclosureContract() {
        val prompt = mutableStateOf(fullRequest(requestId = "morph-1", command = "git status"))
        val choices = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ApprovalMorphContent(
                        p = LocalPalette.current,
                        part = prompt.value,
                        busy = false,
                        available = true,
                        allowSession = true,
                        allowPermanent = true,
                        onSubmitWithReason = { choice, _ -> choices.add(choice) },
                        progressiveLongerApproval = true,
                    ) { choices.add(it) }
                }
            }
        }
        ui.onNodeWithText("拒绝").assertExists()
        ui.onNodeWithText("允许一次").assertExists()
        ui.onNodeWithText("附带拒绝原因").assertExists()
        ui.onNodeWithTag("approval-more-options").assertExists()
        ui.onAllNodesWithText("本会话允许").assertCountEquals(0)
        ui.onAllNodesWithText("始终允许").assertCountEquals(0)

        ui.onNodeWithText("更多授权选项").performScrollTo().performClick()
        ui.onNodeWithTag("approval-more-options").assertDoesNotExist()
        ui.onNodeWithText("附带拒绝原因").assertExists()
        assertSessionBeforeAlways()

        ui.onNodeWithText("始终允许").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-always").assertExists()
        ui.onNodeWithText("在该 Bot 的 Hermes 配置里移除", substring = true).assertExists()
        ui.onNodeWithText("也可能涉及其他应用", substring = true).assertExists()
        ui.onNodeWithText("切回人工审批会保留规则", substring = true).assertExists()
        ui.onAllNodesWithText("审批设置中手动撤销", substring = true).assertCountEquals(0)
        ui.runOnIdle { assertTrue(choices.isEmpty()) }
        ui.onNodeWithText("取消").performScrollTo().performClick()
        ui.onNodeWithTag("approval-confirm-always").assertDoesNotExist()

        ui.runOnIdle { prompt.value = fullRequest(requestId = "morph-2", command = "git status") }
        ui.onNodeWithTag("approval-more-options").assertExists()
        ui.onAllNodesWithText("本会话允许").assertCountEquals(0)
        ui.onAllNodesWithText("始终允许").assertCountEquals(0)

        ui.onNodeWithText("更多授权选项").performScrollTo().performClick()
        ui.onNodeWithText("始终允许").performScrollTo().performClick()
        ui.onNodeWithText("确认始终允许").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf("always"), choices) }
    }

    @Test fun minimalOnceDenyRequestNeverFabricatesMoreOptions() {
        val onceDenyOnly =
            Part.Approval(
                requestId = "once-only-1",
                command = "git status",
                description = "检查仓库状态",
                choices = listOf("deny", "once"),
                allowPermanent = true,
                toolName = "terminal",
            )
        val morphMode = mutableStateOf(false)
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (morphMode.value) {
                        ApprovalMorphContent(
                            p = LocalPalette.current,
                            part = onceDenyOnly,
                            busy = false,
                            available = true,
                            allowSession = true,
                            allowPermanent = true,
                            progressiveLongerApproval = true,
                        ) {}
                    } else {
                        ApprovalCard(
                            p = LocalPalette.current,
                            part = onceDenyOnly,
                            busy = false,
                            available = true,
                            allowSession = true,
                            allowPermanent = true,
                            progressiveLongerApproval = true,
                        ) {}
                    }
                }
            }
        }
        ui.onNodeWithText("拒绝").assertExists()
        ui.onNodeWithText("允许一次").assertExists()
        ui.onNodeWithTag("approval-more-options").assertDoesNotExist()
        ui.onAllNodesWithText("更多授权选项").assertCountEquals(0)
        ui.onAllNodesWithText("本会话允许").assertCountEquals(0)
        ui.onAllNodesWithText("始终允许").assertCountEquals(0)

        ui.runOnIdle { morphMode.value = true }
        ui.onNodeWithText("拒绝").assertExists()
        ui.onNodeWithText("允许一次").assertExists()
        ui.onNodeWithTag("approval-more-options").assertDoesNotExist()
        ui.onAllNodesWithText("更多授权选项").assertCountEquals(0)
        ui.onAllNodesWithText("本会话允许").assertCountEquals(0)
        ui.onAllNodesWithText("始终允许").assertCountEquals(0)
    }

    @Test fun minimalAlwaysOnlyRequestNeverFabricatesSessionOption() {
        val alwaysOnly =
            Part.Approval(
                requestId = "always-only-1",
                command = "git status",
                description = "检查仓库状态",
                choices = listOf("deny", "once", "always"),
                allowPermanent = true,
                toolName = "terminal",
            )
        ui.setContent {
            HermesTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ApprovalCard(
                        p = LocalPalette.current,
                        part = alwaysOnly,
                        busy = false,
                        available = true,
                        allowSession = true,
                        allowPermanent = true,
                        progressiveLongerApproval = true,
                    ) {}
                }
            }
        }
        ui.onNodeWithTag("approval-more-options").assertExists()
        ui.onAllNodesWithText("本会话允许").assertCountEquals(0)
        ui.onAllNodesWithText("始终允许").assertCountEquals(0)

        ui.onNodeWithText("更多授权选项").performScrollTo().performClick()
        ui.onNodeWithTag("approval-more-options").assertDoesNotExist()
        ui.onAllNodesWithText("本会话允许").assertCountEquals(0)
        ui.onNodeWithText("始终允许").assertExists()
    }
}
