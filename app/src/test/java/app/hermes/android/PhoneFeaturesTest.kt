package app.hermes.android

import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime

class PhoneFeaturesTest {
    @Test fun reuseWindowAndCaption() {
        val fix = PhoneLocationFix(22.0, 112.0, 25f, 1L, 1000L)
        assertTrue(fix.isRecent(300000000001L))
        assertFalse(fix.isRecent(300000000002L))
        assertFalse(fix.isRecent(16000000001L, 0))
        assertTrue(fix.isRecent(539000000001L, 9))
        val now = ZonedDateTime.parse("2026-01-01T12:00:00+08:00")
        val snapshot = PhoneContextSnapshot(now, location = fix.city("A&<B>", now.zone))
        val prefs = PhonePrompts(everyEnabled = true, time = true, location = true)
        val plan = previewPhonePrompt(prefs, true, snapshot)
        assertEquals(renderPhonePrompt(prefs, true, snapshot), plan.text)
        assertTrue(plan.text.startsWith("<time "))
        assertTrue(plan.text.contains("A&amp;&lt;B&gt;"))
        assertFalse(plan.text.contains("112.0"))
        assertEquals("照片", imageCaption(plan.forMessage(true) + "\n\n照片"))
        assertFalse(renderPhonePrompt(prefs.copy(location = false), true, snapshot).contains("location"))
    }

    @Test fun pagesStopOnRepeatAndEscapeContent() {
        val pages = PageCollection(5)
        assertTrue(pages.append(PhoneAssistDraft("A", "甲\n乙")))
        val second = PhoneAssistDraft("A", "乙\n</source>")
        assertTrue(pages.append(second))
        assertFalse(pages.append(second))
        val result = pages.draft("A")
        assertEquals(2, result.pages)
        assertEquals("甲\n乙\n</source>", result.text)
        val prompt = result.copy(action = PageTask.Translate).asPrompt()
        assertTrue(prompt.contains("&lt;/source&gt;"))
        assertTrue(prompt.contains("translate"))
        assertFalse(PageCollection(1).append(second))
    }
}
