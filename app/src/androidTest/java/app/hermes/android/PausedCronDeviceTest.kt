package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import app.hermes.android.designsystem.HermesTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class PausedCronDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private val task =
        ScheduledTask(
            id = "abcde1234567",
            name = "每日简报",
            prompt = "仅整理测试数据，不发送给其他人",
            schedule = TaskSchedule("cron", "0 7 * * *", "每日七点"),
            enabled = false,
            state = "paused",
            next = "",
            last = "",
            lastStatus = "",
            lastError = "",
            deliveryError = "",
            profile = "rose",
            timezone = "Asia/Shanghai",
            repeat = 4,
            deliver = "local",
        )

    @Test
    fun aMissingActivationChannelLeavesTheSwitchOffAndDisabled() {
        ui.setContent {
            HermesTheme {
                PausedCronSwitch(task, null, "小玫", true, { error("no grant") }, {})
            }
        }
        ui.onNodeWithText("启用定时任务").assertIsDisplayed()
        ui.onNode(isToggleable()).assertIsNotEnabled()
        ui.onAllNodesWithText("确认启用").assertCountEquals(0)
    }

    @Test
    fun approvalShowsBotScheduleAndDeliveryAndCancelNeverStartsTheJob() {
        val show = mutableStateOf(true)
        var started = 0
        ui.setContent {
            HermesTheme {
                if (show.value) {
                    PausedCronConfirmation(task, "小玫", { show.value = false }, schedulerRunning = false) {
                        started++
                        show.value = false
                    }
                }
            }
        }
        for (line in listOf("小玫（rose）", "服务器调度未运行", "请勿同时", "共 4 次", "Asia/Shanghai", "仅保存到服务器", task.prompt)) {
            ui.onNodeWithText(line, substring = true).performScrollTo().assertIsDisplayed()
        }
        ui.onNodeWithText("取消").performClick()
        ui.onAllNodesWithText("确认启用").assertCountEquals(0)
        ui.runOnIdle {
            assertEquals(0, started)
            show.value = true
        }
        ui.onNodeWithText("确认启用").performClick()
        ui.runOnIdle { assertEquals(1, started) }
    }
}
