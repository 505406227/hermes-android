package app.hermes.android

import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class CalendarMessageTest {
    private val day = """BEGIN:VEVENT
SUMMARY:看展
DTSTART;VALUE=DATE:20270501
DTEND;VALUE=DATE:20270503
LOCATION:东馆
END:VEVENT"""

    @Test fun calendarIsSpokenAndAllDayEndIsExclusive() {
        val spoken = listeningParagraphs("~~~ics\n$day\n~~~").joinToString()
        assertTrue(spoken, "看展" in spoken && "东馆" in spoken && "全天" in spoken)
        assertFalse(spoken, "VEVENT" in spoken)
        val clock = ZoneId.of("America/Los_Angeles")
        val label = parseReplyCalendar(day, clock)!!.events.single().labelIn(clock)
        assertEquals(1, label.day.dayOfMonth)
        assertTrue(label.time, "2日" in label.time && "3日" !in label.time)
    }

    @Test fun exportKeepsTheOriginalFieldsAndUsesCalendarLineEndings() {
        val lone = day.calendarFile().decodeToString()
        assertTrue(lone.startsWith("BEGIN:VCALENDAR\r\nVERSION:2.0\r\n"))
        assertTrue(lone.endsWith("END:VEVENT\r\nEND:VCALENDAR\r\n"))
        assertEquals(lone, lone.calendarFile().decodeToString())
        val alarm = lone.replace("END:VEVENT", "BEGIN:VALARM\r\nTRIGGER:-PT20M\r\nEND:VALARM\r\nEND:VEVENT")
        assertEquals(alarm, alarm.calendarFile().decodeToString())
    }
}
