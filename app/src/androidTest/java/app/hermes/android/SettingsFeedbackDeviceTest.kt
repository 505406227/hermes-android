package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Rule
import org.junit.Test

class SettingsFeedbackDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun absent(vararg words: String) {
        words.forEach { ui.onAllNodesWithText(it, substring = true).assertCountEquals(0) }
    }

    @Test
    fun loginDiscoveryIsQuietAndLeavesTheActualLoginFieldsVisible() {
        val discovery = CompletableDeferred<List<DashboardAuthProviderOption>>()
        val server = DashboardServer("https://login.invalid/".toHttpUrl())
        ui.setContent {
            HermesTheme {
                NousLoginScreen(
                    sharedCount = 0,
                    initialError = null,
                    activeServer = server,
                    servers = listOf(server),
                    onSelectServer = {},
                    onRemoveServer = {},
                    signIn = { error("Unexpected login") },
                    onCancel = {},
                    onSignedIn = {},
                    discoverProviders = { discovery.await() },
                    signInWithPassword = { _, _, _, _ -> error("Unexpected login") },
                )
            }
        }
        ui.onNodeWithText("修改地址").assertIsDisplayed()
        absent("正在获取", "连接已有", "正在通过服务器")
        ui.runOnIdle { discovery.complete(listOf(DashboardAuthProviderOption("basic", "Username & Password", true))) }
        ui.onNodeWithTag("login-username").assertIsDisplayed()
        ui.onNodeWithText("密码登录").assertIsDisplayed()
        absent("登录方式", "使用此服务器", "Username & Password")
    }

    @Test
    fun scheduledTaskShowsActionsOnlyWhenAllowedWithoutAdministrativeBanners() {
        val writable = mutableStateOf(false)
        val job =
            ScheduledTask(
                id = "112233445566",
                name = "每周计划",
                prompt = "生成一份周报",
                schedule = TaskSchedule("cron", "0 12 * * 5", "每周五"),
                enabled = true,
                state = "scheduled",
                next = "",
                last = "",
                lastStatus = "",
                lastError = "",
                deliveryError = "",
            )
        ui.setContent {
            HermesTheme {
                ScheduledTaskDetail(
                    job = job,
                    enabled = true,
                    waiting = false,
                    onEdit = {},
                    onAction = {},
                    ownerBotProfile = "default",
                    allowItemWrites = writable.value,
                )
            }
        }
        ui.onNodeWithText(job.name).assertIsDisplayed()
        ui.onNodeWithText(job.prompt).assertIsDisplayed()
        absent("无法确保", "当前服务", "最近一次执行", "尚无执行状态", "立即执行")
        ui.runOnIdle { writable.value = true }
        ui.onNodeWithText("立即执行").performScrollTo().assertIsDisplayed()
        absent("已允许编辑", "单条任务", "尚无执行状态")
    }
}
