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
        assertEquals(prompts.readingTags, preview.text)
        assertTrue(preview.text.startsWith("<mobile "))
        assertTrue(preview.text.endsWith("</mobile>"))
        assertTrue("""reply="if-supported"""" in preview.text)
        assertTrue(preview.text.length < 1024)
        assertTrue("md:optional" in preview.text)
        assertTrue("""ask-each="calendar,location,folder,timer,alarm"""" in preview.text)
        assertTrue("""audio-video="bg,btw,refine:optional"""" in preview.text)
        assertTrue("""office="docx,xlsx:if-read_file|docx,xlsx,pptx:if-phone_office"""" in preview.text)
        val withoutFiles = prompts.toggleReadingPart(ReadingPart.Files, false)
        assertTrue("audio-video" !in withoutFiles.forTurn(first = true, now = now))
        assertEquals(
            withoutFiles.forTurn(first = true, now = now),
            previewPhonePrompt(withoutFiles, first = true, snapshot = PhoneContextSnapshot(now)).text,
        )
        listOf(CARD_CHOICES, CARD_CALLOUT, "html", "svg", "mermaid", "ics", "tool-result-only", "if-phone_feed", "computer_use", "som,ax,vision", "if-enabled,foreground").forEach {
            assertTrue(it in preview.text)
        }
        assertEquals(preview.text, prompts.forTurn(first = true, now = now))
        assertEquals("", prompts.forTurn(first = false, now = now))
        assertEquals("", PhonePrompts().forTurn(first = true, now = now))
    }

    @Test
    fun temporaryConnectorConsentAndAppNoticeLimitsStayInTheOptionalDevicePart() {
        val snapshot = PhoneContextSnapshot(now)
        val first = prompts.forTurn(true, now)
        val preview = previewPhonePrompt(prompts, first = true, snapshot = snapshot)
        assertEquals(first, preview.text)
        for (phrase in listOf("临时授权", "逐次确认", "单次提醒", "整数秒倒计时", "仅发应用通知", "静音时不保证响铃", "scheduled 只表示已安排")) {
            assertTrue(phrase, phrase in first)
        }
        assertTrue("title=,2-6 lines,send one" in first && "kind=info/tip/warn/danger/success" in first)
        assertTrue("VEVENT SUMMARY DTSTART DTEND" in first && first.length < 1024)
        val disabled = prompts.toggleReadingPart(ReadingPart.Device, false)
        assertTrue("<connector>" !in disabled.forTurn(true, now))
        assertEquals(disabled.forTurn(true, now), previewPhonePrompt(disabled, first = true, snapshot = snapshot).text)
        val custom = prompts.withReadingPart(ReadingPart.Device, "只使用我的设备说明")
        assertTrue("<connector>" !in custom.forTurn(true, now))
        assertTrue("只使用我的设备说明" in custom.forTurn(true, now))
        assertEquals(custom.forTurn(true, now), previewPhonePrompt(custom, first = true, snapshot = snapshot).text)
        assertEquals("", custom.forTurn(false, now))
    }

    @Test
    fun customizeDisableAndRestoreUseTheSameFirstTurnAsSettings() {
        val snapshot = PhoneContextSnapshot(now)
        val custom = prompts.withReadingPart(ReadingPart.Format, """<style size="short"/>""")
        val disabled = custom.toggleReadingPart(ReadingPart.Format, false)
        assertTrue("<style " in custom.forTurn(true, now))
        assertTrue("<markdown " !in custom.forTurn(true, now))
        assertTrue("<style " !in disabled.forTurn(true, now))
        assertEquals(custom, disabled.toggleReadingPart(ReadingPart.Format, true))
        assertEquals(custom.forTurn(true, now), snapshot.text(PhonePromptField.MOBILE_READING, custom))
        assertEquals(prompts, disabled.restoreReadingPreset())
        assertEquals("", custom.copy(readingDisabled = ReadingPart.entries.toSet()).forTurn(true, now))
        assertEquals("", custom.copy(firstEnabled = false).forTurn(true, now))
        assertEquals("", custom.copy(mobileReading = false).forTurn(true, now))
        assertEquals("", custom.forTurn(false, now))
    }

    @Test
    fun attachingAnImageDoesNotExposeTheGuideInTheUserCaption() {
        val preview = previewPhonePrompt(prompts, first = true, snapshot = PhoneContextSnapshot(now))
        val caption = "这些图片里有什么？"
        assertEquals(caption, imageCaption(preview.forMessage(withImages = true) + "\n\n" + caption))
        assertEquals(preview.text, preview.forMessage(withImages = false))
    }
}
