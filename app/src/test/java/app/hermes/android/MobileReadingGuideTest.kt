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
