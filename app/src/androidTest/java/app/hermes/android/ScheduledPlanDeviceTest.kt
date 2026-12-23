package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermes.android.designsystem.HermesTheme
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class ScheduledPlanDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    private fun stubRunsClient(profile: String = "rose"): ScheduledTaskClient {
        val http =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val body =
                        if (request.url.encodedPath.endsWith("/runs")) {
                            """{"runs":[],"limit":20}"""
                        } else {
                            "[]"
                        }
                    Response
                        .Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .message("OK")
                        .code(200)
                        .body(body.toResponseBody())
                        .build()
                }.build()
        return ScheduledTaskClient("https://test.invalid/".toHttpUrl(), http, profile)
    }

    @Test
    fun todayTimelineDiscoversPausedAndNonTodayPlansAndOpensThem() {
        val zone = ZoneId.systemDefault()
        val futureNext =
            LocalDate
                .now(zone)
                .plusDays(3)
                .atTime(10, 0)
                .atZone(zone)
                .toInstant()
                .toString()
        val pausedPlan =
            ScheduledTask(
                id = "111111111111",
                name = "已暂停周报",
                prompt = "整理周报",
                schedule = TaskSchedule("cron", "0 9 * * 1", "每周一 09:00"),
                enabled = false,
                state = "paused",
                next = "",
                last = "",
                lastStatus = "",
                lastError = "",
                deliveryError = "",
                profile = "rose",
                deliver = "local",
            )
        val futurePlan =
            ScheduledTask(
                id = "222222222222",
                name = "三天后巡检",
                prompt = "检查服务健康",
                schedule = TaskSchedule("cron", "0 10 * * 5", "每周五 10:00"),
                enabled = true,
                state = "scheduled",
                next = futureNext,
                last = "",
                lastStatus = "",
                lastError = "",
                deliveryError = "",
                profile = "rose",
                deliver = "local",
            )
        val client = stubRunsClient("rose")
        val opened = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                ScheduledTimeline(
                    rows =
                        listOf(
                            ScheduledTaskRowItem(pausedPlan, "rose", "小玫"),
                            ScheduledTaskRowItem(futurePlan, "rose", "小玫"),
                        ),
                    onlyProfile = "rose",
                    sources = mapOf("rose" to TimelineSource(client, null)),
                    revision = 0,
                    loaded = true,
                    onOpen = { task, _ -> opened.add(task.id) },
                    onInquiry = { false },
                    onUnauthorized = {},
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        ui.waitUntil(5_000L) {
            ui.onAllNodesWithTag("timeline-empty-day").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("timeline-empty-day").assertIsDisplayed()
        ui.onNodeWithTag("scheduled-timeline-list").performScrollToKey("section:paused")
        ui.onNodeWithText("已暂停 / 未启用（1）").assertIsDisplayed()
        ui.onNodeWithTag("scheduled-timeline-list").performScrollToKey("paused:rose:111111111111")
        ui.onNodeWithTag("timeline-paused:111111111111").assertIsDisplayed().performClick()
        ui.onNodeWithTag("scheduled-timeline-list").performScrollToKey("section:other-days")
        ui.onNodeWithText("其他日期的计划（1）").assertIsDisplayed()
        ui.onNodeWithTag("scheduled-timeline-list").performScrollToKey("other:rose:222222222222")
        ui.onNodeWithTag("timeline-other:222222222222").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf("111111111111", "222222222222"), opened)
        }
    }

    @Test
    fun pausedTaskTriggerExplicitlyWarnsPermanentResumeAndCancelSendsNothing() {
        val pausedJob =
            ScheduledTask(
                id = "aabbccddeeff",
                name = "夜间巡检",
                prompt = "核对集群磁盘占用",
                schedule = TaskSchedule("cron", "0 2 * * *", "每日 02:00"),
                enabled = false,
                state = "paused",
                next = "",
                last = "",
                lastStatus = "",
                lastError = "",
                deliveryError = "",
                profile = "lily",
                timezone = "Asia/Shanghai",
                deliver = "room:ops1@lily",
            )
        val rooms = listOf(CronRoomDeliveryOption(roomId = "ops1", hostProfile = "lily", roomName = "值班群"))
        val actions = mutableListOf<TaskAction>()
        ui.setContent {
            HermesTheme {
                ScheduledTaskDetail(
                    job = pausedJob,
                    enabled = true,
                    waiting = false,
                    onEdit = {},
                    onAction = { actions.add(it) },
                    ownerBotProfile = "lily",
                    ownerBotLabel = "小莉",
                    allowItemWrites = true,
                    hostedGroupTargets = rooms,
                )
            }
        }
        ui.onNodeWithText("群聊 · 值班群（lily）", substring = true).assertIsDisplayed()
        ui
            .onNodeWithTag("scheduled-trigger-button")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        ui.onNodeWithText("永久启用并立即执行？").assertIsDisplayed()
        ui.onNodeWithText("不支持对暂停计划单独试跑一次", substring = true).assertIsDisplayed()
        ui.onNodeWithText("取消").performClick()
        ui.runOnIdle { assertTrue(actions.isEmpty()) }

        ui.onNodeWithTag("scheduled-trigger-button").performScrollTo().performClick()
        ui.onNodeWithTag("scheduled-confirm-run-button").performClick()
        ui.runOnIdle { assertEquals(listOf(TaskAction.TRIGGER), actions) }
    }

    @Test
    fun pendingActionBlocksDuplicateTriggerAndDetailWithholdsUnverifiedHistoryAtDoubleFont() {
        val job =
            ScheduledTask(
                id = "1234567890ab",
                name = "脚本巡检",
                prompt = "",
                schedule = TaskSchedule("cron", "*/15 * * * *", "每 15 分钟"),
                enabled = true,
                state = "scheduled",
                next = "",
                last = "2026-12-23T08:00:00Z",
                lastStatus = "error",
                lastError = "exit code 1",
                deliveryError = "channel unavailable",
                profile = "rose",
                deliver = "local",
                script = "df -h",
                noAgent = true,
            )
        val ledgerFailure =
            ScheduledRun(
                id = "cron_output:1234567890ab:exec:1",
                title = "FAILED · unverified ledger",
                started = "2026-12-23T08:00:00Z",
                preview = "unverified preview",
                document = true,
                active = false,
                profile = null,
            )
        val scriptDoc =
            ScheduledRun(
                id = "cron_output:1234567890ab:2026-12-23_07-45-00",
                title = "COMPLETED · disk 42%",
                started = "2026-12-23T07:45:00Z",
                preview = "disk 42%",
                document = true,
                active = false,
                profile = null,
            )
        val verified =
            scriptDoc.copy(
                id = "cron_output:1234567890ab:2026-12-23_07-30-00",
                profile = "rose",
                title = "COMPLETED · disk 15%",
                preview = "verified result",
            )
        val history = ScheduledHistoryRead(rows = listOf(ledgerFailure, scriptDoc, verified), withheld = true)
        var pending by mutableStateOf<PendingScheduledAction?>(
            PendingScheduledAction(
                profile = "rose",
                jobId = job.id,
                operation = ScheduledOperation.RUN,
                baselineLastRun = job.last,
                baselineEnabled = true,
                baselineState = "scheduled",
                startedAtMs = 1_766_480_000_000L,
                uncertain = true,
            ),
        )
        var refreshCalls = 0
        var writeCalls = 0
        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                HermesTheme {
                    Column(Modifier.width(262.dp)) {
                        ScheduledTaskDetail(
                            job = job,
                            enabled = true,
                            waiting = pending != null,
                            onEdit = { writeCalls++ },
                            onAction = { writeCalls++ },
                            ownerBotProfile = "rose",
                            ownerBotLabel = "小玫",
                            allowItemWrites = true,
                            pendingAction = pending,
                            onRefreshPendingAction = { refreshCalls++ },
                            onAcknowledgePendingAction = { pending = null },
                            history = history,
                        )
                    }
                }
            }
        }
        ui
            .onAllNodes(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange),
                useUnmergedTree = true,
            ).assertCountEquals(0)
        ui.onNodeWithTag("pending-action-reconciliation").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("scheduled-trigger-button").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("pending-action-refresh").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(1, refreshCalls)
            assertEquals(0, writeCalls)
        }
        ui.onNodeWithText("执行错误：exit code 1").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("投递错误：channel unavailable").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("运行历史（1）").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("COMPLETED · disk 15%").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("verified result").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("部分记录无法核实所属 Bot，已隐藏。").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("FAILED · unverified ledger").assertDoesNotExist()
        ui.onNodeWithText("unverified preview").assertDoesNotExist()
        ui.onNodeWithText("COMPLETED · disk 42%").assertDoesNotExist()
        ui.onNodeWithText("disk 42%").assertDoesNotExist()

        ui.onNodeWithTag("pending-action-unlock").performScrollTo().performClick()
        ui.onNodeWithText("确认解除").performClick()
        ui.runOnIdle {
            assertEquals(null, pending)
            assertEquals(0, writeCalls)
        }
    }
}
