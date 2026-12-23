package app.hermes.android

import android.app.Notification
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ResultNoticeDeviceTest {
    @get:Rule val ui = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val owner = ResultReminderOwner("private-account", "https://example.invalid", "private-user")
    private val source = ResultSource(ResultKind.Group, "alpha", "private-room", "event-id", "private-title")
    private val item = ResultNoticeLink(requireNotNull(TaskResult(source, 30L, "成员任务已完成", "private-body").noticeFor(owner)))

    @Test fun initialApplyAndAnIntentReplacingAnOlderOneReviewOnlyTheNewTap() {
        val pending = mutableStateOf<ResultNoticeTap?>(null)
        val delivered = mutableStateOf(ResultNoticeTap(item.notice))
        val captures = mutableListOf<ResultNoticeTap>()
        ui.setContent {
            val current = pending.value
            val incoming = delivered.value
            // This is the order used by MainActivity when the launching intent is available.
            DisposableEffect(incoming) {
                pending.value = incoming
                onDispose {}
            }
            ResultNoticeEffect(current, { pending.value }) { tap ->
                assertTrue(current === tap)
                captures.add(tap)
                pending.value = null
            }
        }
        ui.runOnIdle {
            assertEquals(listOf(delivered.value), captures)
            pending.value = ResultNoticeTap(ResultNotice("stale", "old"))
            delivered.value = ResultNoticeTap(ResultNotice("fresh", "new"))
        }
        ui.runOnIdle {
            assertEquals(listOf(item.notice.key, "new"), captures.map { it.key })
            assertNull(pending.value)
        }
    }

    @Test fun newerPrivateClickDismissesPendingGroupAndItsLateReplyCannotBeRead() {
        val pending = mutableStateOf<ResultNoticeTap?>(null)
        val visible = mutableStateOf(false)
        val privateOpen = mutableStateOf(false)
        val waiting = CompletableDeferred<Unit>()
        val response = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        val clicks =
            NoticeOpenings {
                pending.value?.revoke()
                pending.value = null
                visible.value = false
            }
        clicks.begin()
        pending.value = ResultNoticeTap(item.notice)
        ui.setContent {
            HermesTheme {
                val current = pending.value
                ResultNoticeEffect(current, { pending.value }) { tap ->
                    waiting.complete(Unit)
                    response.await()
                    if (tap.current && pending.value === tap) visible.value = true
                }
                if (current != null) GroupNoticeProgress(false, onRetry = {}, onDismiss = {})
                if (privateOpen.value) Text("私聊请求")
                if (visible.value) ResultBody("旧群回复") { reads.incrementAndGet() }
            }
        }
        ui.waitUntil(5_000) { waiting.isCompleted }
        ui.onNodeWithText("正在核对这条结果…").assertIsDisplayed()
        ui.runOnIdle {
            val selected = clicks.begin()
            privateOpen.value = selected()
            response.complete(Unit)
        }
        ui.onNodeWithText("私聊请求").assertIsDisplayed()
        ui.onNodeWithText("旧群回复").assertDoesNotExist()
        ui.onNodeWithText("正在核对这条结果…").assertDoesNotExist()
        ui.runOnIdle {
            assertNull(pending.value)
            assertEquals(0, reads.get())
        }
    }

    @Test fun metadataAndProgressNeverReadAGroupUntilTheRealReplyIsVisible() {
        val receipt = TaskResult(source, 30L, "成员任务已完成", "", eventId = source.task)
        val stage = mutableStateOf(0)
        val reads = AtomicInteger()
        ui.setContent {
            HermesTheme {
                if (stage.value < 1) {
                    GroupNoticeProgress(true, onRetry = { stage.value = 1 }, onDismiss = {})
                } else {
                    ResultDialog(
                        if (stage.value == 1) receipt else receipt.copy(body = "真实群回复"),
                        listOf("alpha"),
                        onRead = { reads.incrementAndGet() },
                        onSource = {},
                        onDismiss = {},
                    )
                }
            }
        }
        ui.onNodeWithText("重试").performClick()
        ui.onNodeWithText("尚未取回正文，请查看原讨论。").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(0, reads.get())
            stage.value = 2
        }
        ui.onNodeWithText("真实群回复").assertIsDisplayed()
        ui.waitUntil(5_000) { reads.get() == 1 }
    }

    @Test fun permissionIsRequestedOnlyByTheSwitchAndCanBeRevokedEvenIfAndroidBlocksIt() {
        val enabled = mutableStateOf(false)
        val allowed = mutableStateOf(false)
        var requests = 0
        ui.setContent {
            HermesTheme {
                Column {
                    ResultReminderSwitch(enabled.value, allowed.value, false, {
                        requests++
                        if (allowed.value) enabled.value = true
                    }) { enabled.value = false }
                }
            }
        }
        val toggle = ui.onNode(isToggleable() and hasText("任务完成时提醒"))
        toggle.assertIsOff()
        ui.runOnIdle { assertEquals(0, requests) }
        toggle.performClick().assertIsOff()
        ui.runOnIdle { allowed.value = true }
        toggle.assertIsOff().performClick().assertIsOn()
        ui.runOnIdle { allowed.value = false }
        ui.onNodeWithText("去开启").assertExists()
        toggle.performClick().assertIsOff()
        ui.runOnIdle { assertEquals(2, requests) }
    }

    @Test fun onlyTheRightAccountCanConsumeTheLinkAndOnlyOnce() {
        val wrong = ResultReminders.intent(context, item)
        assertNull(ResultReminders.take(wrong, owner.copy(userId = "someone-else")))
        assertNull(ResultReminders.take(wrong, owner))
        val extra = ResultReminders.intent(context, item)
        extra.data =
            extra.data!!
                .buildUpon()
                .appendQueryParameter("x", "y")
                .build()
        assertNull(ResultReminders.take(extra, owner))
        val intent = ResultReminders.intent(context, item)
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals(item, ResultReminders.take(intent, owner))
        assertNull(ResultReminders.take(intent, owner))
    }

    @Test fun privateTextAndIdentifiersAreNotInTheIntentOrNotification() {
        val notification = ResultReminders.notification(context, item)
        val intent = ResultReminders.intent(context, item)
        assertNull(intent.extras)
        assertEquals(Notification.VISIBILITY_SECRET, notification.visibility)
        assertTrue((notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)
        assertTrue((notification.flags and Notification.FLAG_AUTO_CANCEL) != 0)
        assertNotNull(notification.contentIntent)
        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString()
        assertFalse(notification.extras.toString().contains(item.token))
        for (secret in listOf(owner.origin, owner.storageKey, owner.userId, "alpha", source.owner, source.title, "private-body")) {
            assertFalse((intent.dataString + title + text).contains(secret))
        }
    }
}
