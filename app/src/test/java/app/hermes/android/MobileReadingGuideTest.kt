package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZonedDateTime

class MobileReadingGuideTest {
    private val now = ZonedDateTime.parse("2026-01-01T12:00:00Z")
    private val prompts = PhonePrompts(firstEnabled = true, mobileReading = true)

    @Test
    fun readingGuideMatchesThePreviewAndOnlyAppearsOnce() {
        val preview = previewPhonePrompt(prompts, first = true, snapshot = PhoneContextSnapshot(now))
        assertTrue(preview.text.startsWith("Hermes 安卓客户端"))
        assertTrue(CARD_CHOICES in preview.text)
        assertTrue(CARD_CALLOUT in preview.text)
        assertTrue("点成员名字可以提及该成员，点楼层号可跟进原话题" in preview.text)
        assertTrue("长按选取文字、双击单条消息阅读原文" in preview.text)
        assertTrue("在消息流中勾选消息" in preview.text)
        assertTrue("自动补齐记录" in preview.text)
        assertTrue("表格和图表可直接预览" in preview.text)
        assertTrue("html 代码块" in preview.text)
        assertTrue("边生成边预览" in preview.text)
        assertTrue("内置浏览器" in preview.text)
        for (retired in listOf("消息编号旁的箭头", "长按消息保留正文", "独立评审", "查找空档", "任务保存为模板")) {
            assertTrue(retired !in preview.text)
        }
        assertEquals(preview.text, prompts.forTurn(first = true, now = now))
        assertEquals("", prompts.forTurn(first = false, now = now))
        assertEquals("", PhonePrompts().forTurn(first = true, now = now))
    }

    @Test
    fun attachingAnImageDoesNotExposeTheGuideInTheUserCaption() {
        val preview = previewPhonePrompt(prompts, first = true, snapshot = PhoneContextSnapshot(now))
        val caption = "这些图片里有什么？"
        assertEquals(caption, imageCaption(preview.forMessage(withImages = true) + "\n\n" + caption))
        assertEquals(preview.text, preview.forMessage(withImages = false))
    }
}
