package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatComposerLabelsTest {
    private val en = HermesLocale.EN.composerLabels
    private val ar = HermesLocale.AR.composerLabels
    private val zh = HermesLocale.ZH_CN.composerLabels

    @Test
    fun leadingButtonDescribesTheCurrentAction() {
        assertEquals("Add attachment", en.attachment(false))
        assertEquals("Close attachment panel", en.attachment(true))
        assertEquals("Hide keyboard and review approval", en.review(true))
        assertEquals("Hide keyboard and view question", en.review(false))
        assertEquals("Hide keyboard and view queue (12)", en.queue(12))
        assertEquals("收起键盘，查看 12 条待发", zh.queue(12))
        assertEquals("إضافة مرفق", ar.attachment(false))
        assertTrue(ar.queue(12).contains("\u206812\u2069"))
    }

    @Test
    fun actionLabelsIncludeAutomaticSendOnlyWhenSelected() {
        assertEquals("Voice input", en.action(ComposerAction.Mic))
        assertTrue(en.action(ComposerAction.Mic, sendVoice = true).contains("automatically"))
        assertEquals("Send", en.action(ComposerAction.Send))
        assertEquals("Send suggestion", en.action(ComposerAction.Send, sendSuggestion = true))
        assertEquals("插话", zh.action(ComposerAction.Interject))
        for (action in ComposerAction.entries) {
            for (labels in listOf(en, ar)) {
                val label = labels.action(action)
                assertTrue(label.isNotBlank())
                assertFalse(label.any { it in '\u4e00'..'\u9fff' })
            }
        }
    }

    @Test
    fun suggestionUsesTheOriginalTextWithRtlIsolationOnlyInTheLabel() {
        val text = "Ops Bot · 42"
        assertEquals("Insert", en.suggestionFill)
        assertEquals("إدراج", ar.suggestionFill)
        assertEquals("填入", zh.suggestionFill)
        assertTrue(en.suggestionDescription(text).endsWith(text))
        assertTrue(ar.suggestionDescription(text).endsWith("\u2068$text\u2069"))
    }

    @Test
    fun localNoticesFollowTheLanguageAndFeedbackStaysVerbatim() {
        for (reason in ComposerBlock.entries) {
            assertTrue(zh.notice(reason).any { it in '\u4e00'..'\u9fff' })
            assertTrue(en.notice(reason).any { it in 'a'..'z' })
            assertTrue(ar.notice(reason).any { it in '\u0600'..'\u06ff' })
        }
        val original = zh.notice(ComposerBlock.CheckCurrentTask)
        val feedback = ComposerNotice.Feedback(original)
        assertEquals(original, en.notice(feedback))
        assertEquals(original, ar.notice(feedback))
    }

    @Test
    fun clearingThePhoneQueueIdentifiesWhatStays() {
        assertEquals("将移除当前会话的 1 条待发消息，保留输入框中的草稿。", zh.clearPausedImpact(1, false))
        assertEquals("将移除当前会话的 2 条待发消息，保留草稿和未确认消息。", zh.clearPausedImpact(2, true))
        assertTrue(en.clearWaitingImpact(5).contains("server queue"))
        assertTrue(ar.clearWaitingImpact(12).contains("\u206812\u2069"))
    }

    @Test
    fun localArchiveCardRetainsItsFullTitleAndShortPlaceholder() {
        assertEquals("本机归档记录 · 仅查看", zh.localArchiveChat)
        assertEquals("本机归档 · 仅查看", zh.localArchive)
        assertEquals("外部频道 · 只读会话", zh.readOnlyChat("  "))
        assertEquals(ar.readOnlyChat(null), ar.readOnlyChat("\t"))
        assertEquals("\u2068/review\u2069 · \u2068Status 42\u2069", ar.command("/review", "Status 42"))
    }

    @Test
    fun voiceAndConfirmationLabelsFollowTheLanguageOfSendAndCancel() {
        val extras = listOf(HermesLocale.JA, HermesLocale.KO, HermesLocale.DE, HermesLocale.FR, HermesLocale.ES, HermesLocale.PT_BR)
        for (locale in extras) {
            val labels = locale.composerLabels
            assertEquals(AppStrings.resolve(locale, AppStringKey.CHAT_SEND), labels.action(ComposerAction.Send))
            assertNotEquals(labels.action(ComposerAction.Send), "Send")
            assertNotEquals(AppStrings.resolve(locale, AppStringKey.ACTION_CANCEL), "Cancel")
            assertNotEquals(labels.action(ComposerAction.Mic), en.action(ComposerAction.Mic))
            assertNotEquals(labels.action(ComposerAction.Mic, sendVoice = true), en.action(ComposerAction.Mic, sendVoice = true))
            assertNotEquals(labels.releaseToCancel, en.releaseToCancel)
            assertNotEquals(labels.transcribe, en.transcribe)
            assertNotEquals(labels.retry, en.retry)
            assertNotEquals(labels.discard, en.discard)
            assertNotEquals(labels.transcriptNotSaved, en.transcriptNotSaved)
            assertNotEquals(labels.liveTranscript, en.liveTranscript)
            assertNotEquals(labels.transcribing, en.transcribing)
            assertNotEquals(labels.insertQuestion, en.insertQuestion)
            assertNotEquals(labels.confirmClear, en.confirmClear)
            assertNotEquals(labels.clearPausedQueue, en.clearPausedQueue)
            assertNotEquals(labels.clearWaitingImpact(3), en.clearWaitingImpact(3))
            assertNotEquals(labels.clearPausedImpact(2, true), labels.clearPausedImpact(2, false))
        }
        for (locale in HermesLocale.entries) {
            val labels = locale.composerLabels
            assertNotEquals(labels.liveTranscript, labels.transcribing)
        }
    }
}
