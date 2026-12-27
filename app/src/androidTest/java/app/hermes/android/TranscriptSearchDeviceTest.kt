package app.hermes.android

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.hermes.android.designsystem.HermesTheme
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@RunWith(AndroidJUnit4::class)
class TranscriptSearchDeviceTest {
    @get:Rule val ui = createComposeRule()

    private fun row(
        key: String,
        body: String,
    ) = TranscriptEntry(key, "Writer", false, body, groupEvent = key)

    private class HeldSearch : CoroutineDispatcher() {
        val work = ConcurrentLinkedDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            work.addLast(block)
        }
    }

    @Test
    fun rapidReplacementRetiresOldHitsEvenWhenTheirSearchFinishesLast() {
        val waiting = HeldSearch()
        val entries = listOf(row("old", "first first first"), row("new", "second"))
        val opened = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalHermesLocale provides HermesLocale.EN) {
                    Column {
                        TranscriptSearch(entries, { opened.add(it.key) }, "first", waiting)
                    }
                }
            }
        }
        ui.waitUntil(timeoutMillis = 5_000) { waiting.work.size == 1 }
        ui.onNodeWithText("Searching…").assertIsDisplayed()
        ui.onNodeWithTag("transcript-query").performTextReplacement("second")
        ui.waitUntil(timeoutMillis = 5_000) { waiting.work.size == 2 }
        ui.onNodeWithText("Go to message").assertDoesNotExist()
        waiting.work.removeLast().run()
        ui.waitForIdle()
        ui.onNodeWithTag("transcript-match-count").assertTextEquals("1 of 1")
        waiting.work.removeFirst().run()
        ui.waitForIdle()
        ui.onNodeWithTag("transcript-match-count").assertTextEquals("1 of 1")
        ui.onNodeWithText("Go to message").performClick()
        ui.runOnIdle { assertEquals(listOf("new"), opened) }
        ui.onNodeWithTag("transcript-query").performTextReplacement("")
        ui.onNodeWithTag("transcript-match-count").assertDoesNotExist()
        ui.onNodeWithText("Go to message").assertDoesNotExist()
    }

    @Test
    fun olderHistoryAndLanguageChangesKeepTheChosenMessageInTheNarrowLayout() {
        val locale = mutableStateOf(HermesLocale.EN)
        val page = mutableStateOf(listOf(row("one", "find"), row("two", "FIND")))
        val opened = mutableListOf<String>()
        ui.setContent {
            HermesTheme {
                val direction = if (locale.value == HermesLocale.AR) LayoutDirection.Rtl else LayoutDirection.Ltr
                CompositionLocalProvider(LocalHermesLocale provides locale.value, LocalLayoutDirection provides direction) {
                    Column(Modifier.widthIn(max = 300.dp)) {
                        TranscriptSearch(page.value, { opened.add(it.key) }, "find", Dispatchers.Unconfined)
                    }
                }
            }
        }
        ui.onNodeWithTag("transcript-match-count").assertTextEquals("1 of 2")
        ui.onNodeWithText("Next").performClick()
        ui.onNodeWithTag("transcript-match-count").assertTextEquals("2 of 2")
        ui.runOnIdle { page.value = listOf(row("older", "find find")) + page.value }
        ui.onNodeWithTag("transcript-match-count").assertTextEquals("4 of 4")
        ui.runOnIdle { locale.value = HermesLocale.AR }
        ui.onNodeWithText("عرض الرسالة الأصلية").assertIsDisplayed().performClick()
        ui.onNodeWithText("السابق").performClick()
        ui.runOnIdle { locale.value = HermesLocale.ZH_CN }
        ui.onNodeWithTag("transcript-match-count").assertTextEquals("第 3 / 4 处")
        ui.onNodeWithText("查看原消息").performClick()
        ui.runOnIdle { assertEquals(listOf("two", "one"), opened) }
        ui.onNodeWithTag("transcript-query").performTextReplacement("absent")
        ui.onNodeWithText("已加载的消息中没有匹配文字").assertIsDisplayed()
        ui.onNodeWithText("查看原消息").assertDoesNotExist()
    }

    @Test
    fun translatingTheOpenDialogNeverRetriesAnEarlierPageByItself() {
        val locale = mutableStateOf(HermesLocale.EN)
        val requests = AtomicInteger()
        val session =
            SessionState("search").apply {
                botProfile = "writer"
                sessionId = "one"
                messages = listOf(ChatMsg("user", listOf(Part.Text("recent"))))
            }
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalHermesLocale provides locale.value) {
                    TranscriptToolDialog(
                        session = session,
                        timeline = emptyList(),
                        assistant = "Writer",
                        room = null,
                        group = null,
                        loadMore = {
                            requests.incrementAndGet()
                            false
                        },
                        onRetryHistory = { error("Only the earlier page stalled") },
                        onReveal = { error("No selection") },
                        onClose = {},
                    )
                }
            }
        }
        ui.onNodeWithText("Find in this chat").assertIsDisplayed()
        ui.onNodeWithText("Retry loading earlier messages").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(1, requests.get())
            locale.value = HermesLocale.ZH_CN
        }
        ui.onNodeWithText("查找当前会话").assertIsDisplayed()
        ui.runOnIdle { assertEquals(1, requests.get()) }
        ui.onNodeWithText("重试搜索更早的消息").performClick()
        ui.runOnIdle { assertEquals(2, requests.get()) }
    }

    @Test
    fun anEmptyHistoryErrorAllowsManualReloadWithoutFetchingAPageAtOffsetZero() {
        val refreshes = AtomicInteger()
        val session =
            SessionState("empty").apply {
                botProfile = "writer"
                sessionId = "one"
                historyError = "offline"
            }
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalHermesLocale provides HermesLocale.EN) {
                    TranscriptToolDialog(
                        session = session,
                        timeline = emptyList(),
                        assistant = "Writer",
                        room = null,
                        group = null,
                        loadMore = { error("Initial history is not an earlier page") },
                        onRetryHistory = { refreshes.incrementAndGet() },
                        onReveal = { error("No selection") },
                        onClose = {},
                    )
                }
            }
        }
        ui.onNodeWithText("Retry loading chat").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, refreshes.get()) }
        ui.onNodeWithText("Retry loading chat").performClick()
        ui.runOnIdle { assertEquals(1, refreshes.get()) }
        ui.onNodeWithText("Retry loading earlier messages").assertDoesNotExist()
    }

    @Test
    fun transientWaitingToggleAfterStallNeverRetriesLoadMoreAutomatically() {
        val requests = AtomicInteger()
        val session =
            SessionState("stalled").apply {
                botProfile = "writer"
                sessionId = "one"
                messages = listOf(ChatMsg("user", listOf(Part.Text("recent"))))
            }
        ui.setContent {
            HermesTheme {
                CompositionLocalProvider(LocalHermesLocale provides HermesLocale.EN) {
                    TranscriptToolDialog(
                        session = session,
                        timeline = emptyList(),
                        assistant = "Writer",
                        room = null,
                        group = null,
                        loadMore = {
                            requests.incrementAndGet()
                            false
                        },
                        onRetryHistory = {},
                        onReveal = { error("No selection") },
                        onClose = {},
                    )
                }
            }
        }
        ui.onNodeWithText("Retry loading earlier messages").assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(1, requests.get())
            session.directoryOpening = true
        }
        ui.waitForIdle()
        ui.runOnIdle { session.directoryOpening = false }
        ui.onNodeWithText("Retry loading earlier messages").assertIsDisplayed()
        ui.runOnIdle { assertEquals(1, requests.get()) }
        ui.onNodeWithText("Retry loading earlier messages").performClick()
        ui.runOnIdle { assertEquals(2, requests.get()) }
    }
}
