package app.hermes.android

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.Density
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Single-page Compose and TalkBack verification for Routines Inbox with no gateway connection. */
class RoutinesInboxDeviceTest {
    @get:Rule
    val ui = createComposeRule()

    @Test
    fun deduplicatesItemsShowsAccurateTalkBackStatesAndNeverMarksRunningRead() {
        val runningItem =
            RoutinesInboxItem(
                sessionId = "cron-run",
                profile = "ops",
                jobId = "j-run",
                jobName = "实时巡检",
                deliveredAtEpochSec = 1_700_000_200L,
                preview = "正在采集指标",
                unread = true,
                running = true,
            )
        val unreadFinishedOlder =
            RoutinesInboxItem(
                sessionId = "cron-done",
                profile = "ops",
                jobId = "j-done",
                jobName = "每日简报",
                deliveredAtEpochSec = 1_700_000_100L,
                preview = "旧摘要",
                unread = true,
                running = false,
            )
        val unreadFinishedNewer =
            unreadFinishedOlder.copy(
                deliveredAtEpochSec = 1_700_000_150L,
                preview = "  已完成今日汇总  ",
            )
        val readFinished =
            RoutinesInboxItem(
                sessionId = "cron-read",
                profile = "ops",
                jobId = "j-read",
                jobName = "周报归档",
                deliveredAtEpochSec = 1_700_000_050L,
                preview = "已读结果",
                unread = false,
                running = false,
            )

        var snapshot by mutableStateOf(
            RoutinesInboxSnapshot(
                supported = true,
                items = listOf(runningItem, unreadFinishedOlder, unreadFinishedNewer, readFinished),
                unreadCount = 2,
            ),
        )
        val markedIds = mutableListOf<String>()
        val replies = mutableListOf<Pair<String, String>>()

        ui.setContent {
            HermesTheme {
                RoutinesInboxScreen(
                    snapshot = snapshot,
                    onRefresh = {},
                    onBack = {},
                    online = true,
                    isSplitSecondary = true,
                    loadBodyResult = { item ->
                        if (item.running) {
                            Result.success(RoutineInboxBodyResult.Empty)
                        } else {
                            Result.success(RoutineInboxBodyResult.Content("完整正文：${item.jobName}"))
                        }
                    },
                    onMarkRead = { item ->
                        markedIds.add(item.sessionId)
                        snapshot =
                            snapshot.copy(
                                items = snapshot.items.map { if (it.sessionId == item.sessionId) it.copy(unread = false) else it },
                                unreadCount = (snapshot.unreadCount - 1).coerceAtLeast(0),
                            )
                        Result.success(Unit)
                    },
                    onReplyAndContinue = { item, text ->
                        replies.add(item.sessionId to text)
                        Result.success(Unit)
                    },
                )
            }
        }

        // Duplicate (ops, cron-done) collapsed to 1 card showing newer trimmed preview; TalkBack states match.
        ui.onAllNodesWithText("每日简报").assertCountEquals(1)
        ui.onNodeWithText("已完成今日汇总").assertIsDisplayed()
        ui
            .onNodeWithTag("routines-inbox-item-ops-cron-run")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "运行中"))
        ui
            .onNodeWithTag("routines-inbox-item-ops-cron-done")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "未读"))
        ui
            .onNodeWithTag("routines-inbox-item-ops-cron-read")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已读"))

        // Unread filter excludes running item even if raw unread=true.
        ui.onNodeWithText("未读 (1)").performClick()
        ui.onNodeWithText("每日简报").assertIsDisplayed()
        ui.onAllNodesWithText("实时巡检").assertCountEquals(0)
        ui.onAllNodesWithText("周报归档").assertCountEquals(0)
        ui.onNodeWithText("全部").performClick()

        // Opening running item MUST NOT trigger onMarkRead and MUST disable reply.
        ui.onNodeWithTag("routines-inbox-item-ops-cron-run").performClick()
        ui.waitForIdle()
        ui.onNodeWithTag("routines-inbox-detail-status").assertIsDisplayed()
        ui.onNodeWithTag("routines-inbox-reply-send").assertIsNotEnabled()
        ui.runOnIdle { assertTrue("Running item must not auto mark read", markedIds.isEmpty()) }
        ui.onNodeWithText("返回列表").performClick()

        // Opening finished unread item marks read once after body loads cleanly.
        ui.onNodeWithTag("routines-inbox-item-ops-cron-done").performClick()
        ui.waitForIdle()
        ui.onNodeWithText("完整正文：每日简报").assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf("cron-done"), markedIds) }
        ui.onNodeWithText("返回列表").performClick()

        // Already-read finished item still allows reply continuation ("已读不影响执行").
        ui.onNodeWithTag("routines-inbox-item-ops-cron-read").performClick()
        ui.waitForIdle()
        ui.onNodeWithTag("routines-inbox-reply-input").performTextInput("继续分析异常项")
        ui.onNodeWithTag("routines-inbox-reply-send").assertIsEnabled().performClick()
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals(listOf("cron-read" to "继续分析异常项"), replies)
            assertEquals(listOf("cron-done"), markedIds)
        }
    }

    @Test
    fun offlinePreservesDraftAndMarkReadFailureOffersExplicitRetryAtDoubleFontScale() {
        val finishedUnread =
            RoutinesInboxItem(
                sessionId = "cron-retry",
                profile = "ops",
                jobId = "j-retry",
                jobName = "异常汇总",
                deliveredAtEpochSec = 1_700_000_400L,
                preview = "需要确认",
                unread = true,
                running = false,
            )
        var snapshot by mutableStateOf(
            RoutinesInboxSnapshot(supported = true, items = listOf(finishedUnread), unreadCount = 1),
        )
        var online by mutableStateOf(false)
        var failMarkRead by mutableStateOf(true)
        var markAttempts = 0
        val replies = mutableListOf<String>()

        ui.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                HermesTheme {
                    RoutinesInboxScreen(
                        snapshot = snapshot,
                        onRefresh = {},
                        onBack = {},
                        online = online,
                        isSplitSecondary = true,
                        loadBodyResult = { Result.success(RoutineInboxBodyResult.Content("汇总正文")) },
                        onMarkRead = {
                            markAttempts++
                            if (failMarkRead) {
                                Result.failure(ApiException("读取超时", 504))
                            } else {
                                snapshot = snapshot.copy(items = listOf(finishedUnread.copy(unread = false)), unreadCount = 0)
                                Result.success(Unit)
                            }
                        },
                        onReplyAndContinue = { _, text ->
                            replies.add(text)
                            Result.success(Unit)
                        },
                    )
                }
            }
        }

        // Offline: opening detail must NOT auto-mark-read; tapping send preserves draft and sends nothing.
        ui.onNodeWithTag("routines-inbox-item-ops-cron-retry").performClick()
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(0, markAttempts) }
        ui.onNodeWithTag("routines-inbox-reply-input").performTextInput("离线草稿")
        ui.onNodeWithTag("routines-inbox-reply-send").performClick()
        ui.onNodeWithText("当前离线，草稿已保留，联网后可转到聊天续写").assertIsDisplayed()
        ui.runOnIdle { assertTrue(replies.isEmpty()) }

        // Coming online triggers mark-read; failure exposes explicit "标为已读" retry button.
        ui.runOnIdle { online = true }
        ui.waitForIdle()
        ui.runOnIdle { assertEquals(1, markAttempts) }
        ui.onNodeWithTag("routines-inbox-mark-read-retry").performScrollTo().assertIsDisplayed()

        // Explicit retry succeeds and clears unread badge.
        ui.runOnIdle { failMarkRead = false }
        ui.onNodeWithTag("routines-inbox-mark-read-retry").performScrollTo().performClick()
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals(2, markAttempts)
            assertEquals(0, snapshot.unreadCount)
        }
    }

    @Test
    fun continuationFailurePreservesDraftDoubleTapRunsOnceAndItemOrAuthSwitchProtectsDraft() {
        val itemA =
            RoutinesInboxItem(
                sessionId = "cron-a",
                profile = "ops",
                jobId = "j-a",
                jobName = "任务A",
                deliveredAtEpochSec = 1_700_000_500L,
                preview = "摘要A",
                unread = false,
                running = false,
            )
        val itemB =
            RoutinesInboxItem(
                sessionId = "cron-b",
                profile = "ops",
                jobId = "j-b",
                jobName = "任务B",
                deliveredAtEpochSec = 1_700_000_600L,
                preview = "摘要B",
                unread = false,
                running = false,
            )
        val drafts = mutableMapOf("ops:cron-a" to "", "ops:cron-b" to "B原稿")
        val cleared = mutableListOf<String>()
        val calls = mutableListOf<Pair<String, String>>()
        var gate: CompletableDeferred<Result<Unit>>? = null
        var authGen by mutableStateOf(1)
        var currentItem by mutableStateOf(itemA)

        ui.setContent {
            HermesTheme {
                RoutinesInboxDetailScreen(
                    item = currentItem,
                    p = LocalPalette.current,
                    online = true,
                    profileLabel = "Ops",
                    avatar = null,
                    readTracker = RoutinesInboxReadTracker(),
                    loadBodyResult = { Result.success(RoutineInboxBodyResult.Content("正文")) },
                    onReplyAndContinue = { item, text ->
                        calls.add(item.sessionId to text)
                        val pending = gate
                        if (pending != null) pending.await() else Result.failure(IllegalStateException(ROUTINE_CONTINUE_FAILED_MESSAGE))
                    },
                    loadReplyDraft = { prof, sid -> drafts["$prof:$sid"].orEmpty() },
                    saveReplyDraft = { prof, sid, text -> drafts["$prof:$sid"] = text },
                    clearReplyDraft = { prof, sid ->
                        cleared.add("$prof:$sid")
                        drafts["$prof:$sid"] = ""
                    },
                    onBack = {},
                    isSplitSecondary = true,
                    authGeneration = authGen,
                )
            }
        }

        // Accurate continuation CTA copy is exposed to accessibility.
        ui.onNodeWithContentDescription("转到聊天续写").assertIsDisplayed()

        // Failure keeps draft in both UI state and store and surfaces the error.
        ui.onNodeWithTag("routines-inbox-reply-input").performTextInput("保留我")
        ui.onNodeWithTag("routines-inbox-reply-send").performClick()
        ui.waitForIdle()
        ui.onNodeWithText(ROUTINE_CONTINUE_FAILED_MESSAGE).assertIsDisplayed()
        ui.onNodeWithTag("routines-inbox-reply-input").assertTextContains("保留我")
        ui.runOnIdle {
            assertEquals("保留我", drafts["ops:cron-a"])
            assertTrue(cleared.isEmpty())
            assertEquals(listOf("cron-a" to "保留我"), calls)
        }

        // Double-tap while sending launches only 1 continuation; switching item before completion keeps item B's draft intact.
        val deferred = CompletableDeferred<Result<Unit>>()
        ui.runOnIdle { gate = deferred }
        ui.onNodeWithTag("routines-inbox-reply-send").performClick()
        ui.onNodeWithTag("routines-inbox-reply-send").performClick()
        ui.waitForIdle()
        ui.runOnIdle {
            assertEquals(2, calls.size)
            currentItem = itemB
        }
        ui.waitForIdle()
        ui.onNodeWithTag("routines-inbox-reply-input").assertTextContains("B原稿")
        ui.runOnIdle { deferred.complete(Result.success(Unit)) }
        ui.waitForIdle()
        ui.onNodeWithTag("routines-inbox-reply-input").assertTextContains("B原稿")
        ui.runOnIdle {
            assertEquals("B原稿", drafts["ops:cron-b"])
            assertTrue(cleared.isEmpty())
        }

        // Auth generation change while sending must not clear the new auth's draft.
        val authDeferred = CompletableDeferred<Result<Unit>>()
        ui.runOnIdle {
            gate = authDeferred
            drafts["ops:cron-b"] = "B原稿"
        }
        ui.onNodeWithTag("routines-inbox-reply-send").performClick()
        ui.waitForIdle()
        ui.runOnIdle {
            drafts["ops:cron-b"] = "新账号草稿"
            authGen = 2
        }
        ui.waitForIdle()
        ui.onNodeWithTag("routines-inbox-reply-input").assertTextContains("新账号草稿")
        ui.runOnIdle { authDeferred.complete(Result.success(Unit)) }
        ui.waitForIdle()
        ui.onNodeWithTag("routines-inbox-reply-input").assertTextContains("新账号草稿")
        ui.runOnIdle {
            assertEquals("新账号草稿", drafts["ops:cron-b"])
            assertTrue(cleared.isEmpty())
        }
    }
}
