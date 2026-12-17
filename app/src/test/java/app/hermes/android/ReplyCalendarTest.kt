package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

class ReplyCalendarTest {
    private val local = ZoneId.of("Asia/Shanghai")

    private fun event(
        extra: String = "",
        start: String = "DTSTART:20261217T090000",
        title: String = "讨论",
    ): String = "BEGIN:VEVENT\nSUMMARY:$title\n$start\n$extra\nEND:VEVENT"

    private fun calendar(content: String) = "BEGIN:VCALENDAR\nVERSION:2.0\n$content\nEND:VCALENDAR"

    private fun parsed(body: String) = requireNotNull(parseReplyCalendar(body, local))

    @Test
    fun bareEventsAndWrappedCalendarPreserveOrderAndCollapseIdenticalEntries() {
        val first = event("DTEND:20261217T094500")
        val second = event(start = "DTSTART:20261218T190000Z", title = "晚餐")
        val body = "$first\n$second\n$first"
        val result = parsed(body)
        assertFalse(result.exportOnly)
        assertEquals(listOf("讨论", "晚餐"), result.events.map { it.title })
        assertEquals(result, parsed(calendar("METHOD:PUBLISH\n$body")))
        assertEquals(result, parsed(body.prependIndent("  ")))
        assertEquals(result.events, replyCalendarEvents(body, local))
        assertEquals(Instant.parse("2026-12-17T01:00:00Z").toEpochMilli(), result.events.first().start.millis)
        assertEquals(local, result.events.first().end.zone)
        assertEquals(ZoneOffset.UTC, result.events.last().start.zone)
        assertEquals(result.events.last().start, result.events.last().end)
    }

    @Test
    fun quotedParametersCrlfFoldingEscapesAndCaseAreHandledBeforeParsing() {
        val body =
            "\uFEFFbegin:vevent\r\nsummary;language=zh:线上\\,讨论\r\n  二期\r\n" +
                "dtstart;value=date-time;tzid=\"Asia/Tokyo\":20261217t090000\r\n" +
                "dtend:20261217T013000z\r\nlocation:会议室\\;A\\\\B\r\n" +
                "description;altrep=\"cid:notes\":第一行\\n第\r\n\t二行\r\nend:vevent\r\n"
        val item = parsed(body).events.single()
        assertEquals("线上,讨论 二期", item.title)
        assertEquals("会议室;A\\B", item.location)
        assertEquals("第一行\n第二行", item.description)
        assertEquals(ZoneId.of("Asia/Tokyo"), item.start.zone)
        assertEquals(Instant.parse("2026-12-17T00:00:00Z").toEpochMilli(), item.start.millis)
        assertEquals(Instant.parse("2026-12-17T01:30:00Z").toEpochMilli(), item.end.millis)
    }

    @Test
    fun allDayDatesKeepUtcMidnightAndExclusiveEndEvenWestOfUtc() {
        val first = event(start = "DTSTART;VALUE=DATE:20280229")
        val second = event("DTEND;VALUE=DATE:20280305", "DTSTART:20280302")
        val items = replyCalendarEvents("$first\n$second", ZoneId.of("America/Los_Angeles"))
        assertTrue(items.all { it.start.allDay && it.end.allDay && it.start.zone == ZoneOffset.UTC })
        assertEquals(Instant.parse("2028-02-29T00:00:00Z").toEpochMilli(), items.first().start.millis)
        assertEquals(Instant.parse("2028-03-01T00:00:00Z").toEpochMilli(), items.first().end.millis)
        assertEquals(Instant.parse("2028-03-05T00:00:00Z").toEpochMilli(), items.last().end.millis)
    }

    @Test
    fun localDayAndElapsedHoursDifferAcrossDaylightSaving() {
        val start = "DTSTART;TZID=America/New_York:20260307T120000"
        val day = parsed(event("DURATION:P1D", start)).events.single()
        val hours = parsed(event("DURATION:PT24H", start)).events.single()
        assertEquals(23 * 3600000L, day.end.millis - day.start.millis)
        assertEquals(24 * 3600000L, hours.end.millis - hours.start.millis)
    }

    @Test
    fun ordinaryRulesCanBeHandedToTheCalendarEditor() {
        val rules =
            listOf(
                "FREQ=DAILY;COUNT=3",
                "FREQ=WEEKLY;BYDAY=MO,TH;WKST=SU;INTERVAL=2",
                "FREQ=MONTHLY;BYDAY=-1TH",
                "FREQ=YEARLY;BYMONTH=12;BYMONTHDAY=17",
                "FREQ=DAILY;UNTIL=20261219T090000",
            )
        for (rule in rules) {
            val result = parsed(event("RRULE:$rule"))
            assertFalse(rule, result.exportOnly)
            assertEquals(rule, result.events.single().recurrenceRule)
        }
        assertEquals(rules.first(), parsed(event("RRULE:count=3;freq=daily")).events.single().recurrenceRule)
        val utcRule = "RRULE:FREQ=WEEKLY;UNTIL=20270101T000000Z"
        assertFalse(parsed(event(utcRule, "DTSTART;TZID=Asia/Shanghai:20261217T090000")).exportOnly)
        assertFalse(parsed(event("RRULE:FREQ=DAILY;UNTIL=20261219", "DTSTART;VALUE=DATE:20261217")).exportOnly)
    }

    @Test
    fun remindersExceptionsAndInvitationsKeepTheOriginalFileOnly() {
        val extras =
            listOf(
                "BEGIN:VALARM\nACTION:DISPLAY\nTRIGGER:-PT10M\nDESCRIPTION:提前十分钟\nEND:VALARM",
                "RRULE:FREQ=DAILY\nEXDATE:20261218T090000",
                "RDATE:20261219T090000",
                "RECURRENCE-ID:20261217T090000",
                "ATTENDEE:mailto:guest@example.org",
                "CLASS:PRIVATE",
                "TRANSP:TRANSPARENT",
                "STATUS:TENTATIVE",
            )
        for (extra in extras) {
            val result = parsed(calendar(event("DESCRIPTION:原说明\n$extra")))
            assertTrue(extra, result.exportOnly)
            assertEquals("原说明", result.events.single().description)
        }
        val first = event("UID:one")
        val update = event("UID:one", title = "更改")
        assertTrue(parsed(calendar("METHOD:REQUEST\n$first")).exportOnly)
        assertTrue(parsed("$first\n$update").exportOnly)
    }

    @Test
    fun unsupportedOrAmbiguousRepetitionNeverTurnsIntoAnEditableOneOff() {
        val rules =
            listOf(
                "COUNT=5",
                "FREQ=NEVER",
                "FREQ=DAILY;FREQ=MONTHLY",
                "FREQ=DAILY;COUNT=0",
                "FREQ=DAILY;INTERVAL=-1",
                "FREQ=DAILY;UNTIL=20260230T090000",
                "FREQ=DAILY;UNTIL=20261216T090000",
                "FREQ=DAILY;UNTIL=20261225T090000Z",
                "FREQ=DAILY;COUNT=2;UNTIL=20261225T090000",
                "FREQ=WEEKLY;BYDAY=1TH",
                "FREQ=MONTHLY;BYMONTHDAY=32",
                "FREQ=YEARLY;BYMONTH=13",
                "FREQ=YEARLY;X-UNSUPPORTED=1",
                "FREQ=DAILY\nRRULE:FREQ=WEEKLY",
            )
        for (rule in rules) assertTrue(rule, parsed(event("RRULE:$rule")).exportOnly)
    }

    @Test
    fun partialOrUnrelatedBodiesAndCancelledCalendarsRemainPlainText() {
        val valid = event()
        val invalid =
            listOf(
                "",
                "SUMMARY:讨论\nDTSTART:20261217T090000",
                "Example:\n$valid",
                "$valid\n不是日程",
                "DESCRIPTION:BEGIN:VEVENT\nSUMMARY:讨论\nDTSTART:20261217T090000\nEND:VEVENT",
                "BEGIN:VCALENDAR\n$valid",
                "BEGIN:VCALENDAR\nBEGIN:VTODO\nSUMMARY:采购\nEND:VTODO\nEND:VCALENDAR",
                "BEGIN:VTODO\n$valid\nEND:VTODO",
                "$valid\nBEGIN:VEVENT",
                "BEGIN:VEVENT\n$valid\nEND:VEVENT",
                event("BEGIN:VALARM\nEND:VTODO"),
                event("STATUS:CANCELLED"),
                calendar("METHOD:CANCEL\n$valid"),
            )
        for (body in invalid) assertNull(body, parseReplyCalendar(body, local))
    }

    @Test
    fun invalidEventsAloneStayReadableAndDoNotHideSiblingsInMixedCalendars() {
        val invalid =
            listOf(
                event(title = "  "),
                event(start = "DTSTART:20260229T080000"),
                event(start = "DTSTART:20261217T240000"),
                event(start = "DTSTART:2026-12-17T09:00:00"),
                event(start = "DTSTART;TZID=Mars/Olympus:20261217T090000"),
                event(start = "DTSTART;TZID=UTC:20261217T090000Z"),
                event(start = "DTSTART;TZID=UTC;TZID=Asia/Tokyo:20261217T090000"),
                event(start = "DTSTART;VALUE=DATE:20261217T090000"),
                event("DTSTART:20261217T120000"),
                event("DTEND:20261217T080000"),
                event("DTEND;VALUE=DATE:20261218"),
                event("DTEND:20261217T120000\nDURATION:PT1H"),
                event("DURATION:PT0M"),
                event("DURATION:P99999999999999999999W"),
                event("DURATION:PT1H", "DTSTART;VALUE=DATE:20261217"),
                event("STATUS:CANCELLED"),
            )
        val good = event(title = "保留")
        for (body in invalid) {
            assertNull(body, parseReplyCalendar(body, local))
            val mixed = parsed(calendar("$body\n$good"))
            assertTrue(body, mixed.exportOnly)
            assertEquals("保留", mixed.events.single().title)
        }
    }
}
