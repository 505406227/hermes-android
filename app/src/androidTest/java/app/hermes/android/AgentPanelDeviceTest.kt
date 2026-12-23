package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AgentPanelDeviceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun targetIsCapturedBeforeOpeningAndCannotBeReplacedByTheSameName() {
        val original = TaskOwner("https://synthetic.invalid", "owner", 1, 2L, "writer", 4L, 3L to 8L)
        val active = mutableStateOf(original)
        val requests = mutableListOf<TaskOwner>()
        var dismissed = 0
        ui.setContent {
            HermesTheme {
                AgentQuickPanelSheet(
                    owner = original,
                    actions =
                        AgentQuickPanelNavigationActions(
                            ownerForBot = { active.value },
                            modelFor = { AgentQuickPanelModel(it.profile, "原始作者") },
                            onSwitchModel = {
                                requests.add(it)
                                "请先完成当前编辑。"
                            },
                        ),
                    onDismiss = { dismissed++ },
                )
            }
        }
        ui.onNodeWithText("原始作者").assertIsDisplayed()
        ui.onNodeWithTag("quick-panel-switch-model").performClick()
        ui.onNodeWithText("请先完成当前编辑。").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(listOf(original), requests)
            assertEquals(0, dismissed)
            active.value = original.copy(grant = 5L)
        }
        ui.onNodeWithText(CHANGED_ROUTE_OWNER).assertIsDisplayed()
        ui.onAllNodesWithText("原始作者").assertCountEquals(0)
        ui.onAllNodesWithText("默认模型").assertCountEquals(0)
        ui.onNodeWithText("关闭").performClick()
        ui.runOnIdle {
            assertEquals(listOf(original), requests)
            assertEquals(1, dismissed)
        }
    }

    @Test
    fun oneTapOnMemoryOpensOnlyTheSelectedProfileAndClosesExactlyOnce() {
        val original = TaskOwner("https://synthetic.invalid", "owner", 1, 2L, "b", 4L, 3L to 8L)
        var dismissed = 0
        val requests = mutableListOf<TaskOwner>()
        ui.setContent {
            HermesTheme {
                AgentQuickPanelSheet(
                    owner = original,
                    actions =
                        AgentQuickPanelNavigationActions(
                            ownerForBot = { if (it == "b") original else original.copy(profile = "a") },
                            modelFor = { AgentQuickPanelModel(it.profile, "同名角色") },
                            onOpenMemory = {
                                requests.add(it)
                                null
                            },
                        ),
                    onDismiss = { dismissed++ },
                )
            }
        }
        ui.onNodeWithText("记忆与用户画像").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf(original), requests)
            assertEquals(1, dismissed)
        }
    }
}
