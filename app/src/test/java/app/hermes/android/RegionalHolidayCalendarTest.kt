package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class RegionalHolidayCalendarTest {
    private val calendar = DefaultRegionalHolidayCalendar()

    @Test
    fun chinaStatutoryHolidaysAndAdjustedMakeupWorkdaysEvaluateAccurately() {
        // 2026 statutory holidays
        val laborMon = calendar.evaluateDay(LocalDate.of(2026, 5, 4), "zh-CN")
        assertTrue(laborMon.isHoliday)
        assertTrue(laborMon.isOffDay)
        assertFalse(laborMon.isWorkingDay)
        assertEquals(RegionalDayKind.STATUTORY_HOLIDAY, laborMon.kind)
        assertEquals("劳动节", laborMon.label)

        val springMon = calendar.evaluateDay(LocalDate.of(2026, 2, 16), "CN")
        assertTrue(springMon.isHoliday)
        assertEquals("春节", springMon.label)

        // 2026 adjusted makeup workdays (Saturday/Sunday working days!)
        val makeupSat = calendar.evaluateDay(LocalDate.of(2026, 5, 9), "CN")
        assertFalse(makeupSat.isHoliday)
        assertTrue(makeupSat.isMakeupWorkday)
        assertFalse(makeupSat.isOffDay)
        assertTrue(makeupSat.isWorkingDay)
        assertEquals(RegionalDayKind.MAKEUP_WORKDAY, makeupSat.kind)
        assertEquals("劳动节调休补班", makeupSat.label)

        assertTrue(calendar.isMakeupWorkday(LocalDate.of(2026, 10, 10), "CN"))
        assertTrue(calendar.isWorkingDay(LocalDate.of(2026, 10, 10), "CN"))

        // Ordinary Saturday is a non-working weekend.
        val regularSat = calendar.evaluateDay(LocalDate.of(2026, 5, 16), "CN")
        assertEquals(RegionalDayKind.WEEKEND, regularSat.kind)
        assertTrue(regularSat.isOffDay)
        assertFalse(regularSat.isWorkingDay)
    }

    @Test
    fun usJpUkDeSgStatutoryAndSubstituteHolidayRulesWork() {
        // US observed substitution: July 4, 2026 (Sat) -> Friday July 3 observed; July 4, 2027 (Sun) -> Monday July 5.
        assertEquals("Independence Day (Observed)", calendar.holidayName(LocalDate.of(2026, 7, 3), "en-US"))
        assertEquals("Independence Day (Observed)", calendar.holidayName(LocalDate.of(2027, 7, 5), "US"))
        // Year-boundary US substitution: Jan 1, 2028 is Saturday -> Dec 31, 2027 observed.
        assertEquals("New Year's Day (Observed)", calendar.holidayName(LocalDate.of(2027, 12, 31), "US"))

        // Japan: 2026-05-03 (Sun 憲法記念日) cascades across May 4 & May 5 to 2026-05-06 (Wed 振替休日)!
        assertEquals("振替休日", calendar.holidayName(LocalDate.of(2026, 5, 6), "ja-JP"))
        // Japan Silver Week 2026: Sep 21 (Mon 敬老の日) & Sep 23 (Wed 秋分の日) -> Sep 22 (Tue 国民の休日)!
        assertEquals("国民の休日", calendar.holidayName(LocalDate.of(2026, 9, 22), "JP"))

        // UK: Easter 2026 is Apr 5 -> Good Friday Apr 3 & Easter Monday Apr 6; Boxing Day Sat Dec 26 -> Mon Dec 28.
        assertEquals(LocalDate.of(2026, 4, 5), gregorianEasterSunday(2026))
        assertEquals("Good Friday", calendar.holidayName(LocalDate.of(2026, 4, 3), "en-GB"))
        assertEquals("Easter Monday", calendar.holidayName(LocalDate.of(2026, 4, 6), "UK"))
        assertEquals("Boxing Day (Substitute)", calendar.holidayName(LocalDate.of(2026, 12, 28), "GB"))

        // Germany: Ostermontag, Tag der Deutschen Einheit.
        assertEquals("Ostermontag", calendar.holidayName(LocalDate.of(2026, 4, 6), "DE"))
        assertEquals("Tag der Deutschen Einheit", calendar.holidayName(LocalDate.of(2026, 10, 3), "DE"))

        // Singapore: Vesak Day Sunday 2026-05-31 -> Monday 2026-06-01 observed holiday.
        assertEquals("Vesak Day (Observed)", calendar.holidayName(LocalDate.of(2026, 6, 1), "SG"))
        assertTrue(SUPPORTED_HOLIDAY_REGIONS.map { it.code }.containsAll(listOf("CN", "US", "JP", "UK", "DE", "SG")))
    }

    @Test
    fun icsHolidayFeedParserHandlesRangesFoldingCancelledYearlyWorkdaysAndPrecedence() {
        val ics =
            """
            BEGIN:VCALENDAR
            VERSION:2.0
            PRODID:-//Hermes Test//Holidays//EN
            BEGIN:VEVENT
            DTSTART;VALUE=DATE:20260511
            DTEND;VALUE=DATE:20260513
            SUMMARY:Company Annual\, Offsite
             Break
            END:VEVENT
            BEGIN:VEVENT
            DTSTART;VALUE=DATE:20260516
            SUMMARY:公司调休补班（班）
            END:VEVENT
            BEGIN:VEVENT
            DTSTART;VALUE=DATE:20260518
            SUMMARY:Cancelled Holiday
            STATUS:CANCELLED
            END:VEVENT
            BEGIN:VEVENT
            DTSTART;VALUE=DATE:20250815
            RRULE:FREQ=YEARLY;UNTIL=20271231
            SUMMARY:Founders Day
            END:VEVENT
            END:VCALENDAR
            """.trimIndent().replace("\n", "\r\n")

        val feed = parseIcsHolidayFeed(ics, region = "CN", sourceName = "company-2026.ics")
        val enriched =
            calendar
                .withImportedFeed(feed)
                // Override statutory Labor Day Mon 2026-05-04 back to a working day to verify precedence!
                .withOverride(
                    "CN",
                    HolidayDateOverride(LocalDate.of(2026, 5, 4), HolidayOverrideKind.WORKING_DAY, "值班工作日"),
                )

        // Multi-day exclusive DTEND (May 11..13 -> May 11 & May 12, unfolded + unescaped).
        val may11 = enriched.evaluateDay(LocalDate.of(2026, 5, 11), "CN")
        assertTrue(may11.isHoliday)
        assertEquals(RegionalDayKind.ICS_HOLIDAY, may11.kind)
        assertEquals("Company Annual, OffsiteBreak", may11.label)
        assertEquals("ics:company-2026.ics", may11.source)
        assertTrue(enriched.isHoliday(LocalDate.of(2026, 5, 12), "CN"))
        assertFalse(enriched.isHoliday(LocalDate.of(2026, 5, 13), "CN"))

        // Makeup workday parsed from ICS summary (班).
        val may16 = enriched.evaluateDay(LocalDate.of(2026, 5, 16), "CN")
        assertTrue(may16.isMakeupWorkday)
        assertTrue(may16.isWorkingDay)
        assertFalse(may16.isHoliday)

        // Cancelled VEVENT ignored.
        assertFalse(enriched.isHoliday(LocalDate.of(2026, 5, 18), "CN"))

        // Yearly recurring ICS holiday matches 2026 & 2027, stops after UNTIL 2027.
        assertEquals("Founders Day", enriched.holidayName(LocalDate.of(2026, 8, 15), "CN"))
        assertEquals("Founders Day", enriched.holidayName(LocalDate.of(2027, 8, 15), "CN"))
        assertNull(enriched.holidayName(LocalDate.of(2028, 8, 15), "CN"))

        // Explicit WORKING_DAY override beats built-in statutory holiday.
        val overrideMay4 = enriched.evaluateDay(LocalDate.of(2026, 5, 4), "CN")
        assertFalse(overrideMay4.isHoliday)
        assertTrue(overrideMay4.isWorkingDay)
        assertEquals("override", overrideMay4.source)

        // Oversized ICS feed rejected cleanly.
        try {
            parseIcsHolidayFeed("x".repeat(MAX_ICS_FEED_BYTES + 1), region = "CN")
            fail("Expected IllegalArgumentException for oversized ICS feed")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun remindersExecutorSkipsStatutoryAndIcsHolidaysAndSupportsMakeupWorkdays() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val icsFeed =
            parseIcsHolidayFeed(
                """
                BEGIN:VCALENDAR
                BEGIN:VEVENT
                DTSTART;VALUE=DATE:20260511
                SUMMARY:公司年会放假
                END:VEVENT
                END:VCALENDAR
                """.trimIndent(),
                region = "CN",
                sourceName = "company.ics",
            )
        val holidayCalendar = DefaultRegionalHolidayCalendar().withImportedFeed(icsFeed)
        val store = InMemoryMobileRemindersStore()
        val executor =
            MobileRemindersExecutor(
                store = store,
                holidayCalendar = holidayCalendar,
                clock = { Instant.parse("2026-04-27T01:05:00Z") },
                zoneProvider = { shanghai },
            )

        // V.4 Scenario #5: Every Monday 09:00 skipping holidays (both statutory 2026-05-04 & ICS 2026-05-11!).
        val weeklyMonday =
            ReminderRecurrence(
                frequency = ReminderRecurrenceFrequency.WEEKLY,
                interval = 1,
                weekdays = setOf(DayOfWeek.MONDAY),
                skipHolidays = true,
                holidayRegion = "CN",
            )
        val skipped = executor.skippedHolidaysForNextOccurrence(weeklyMonday, LocalDate.of(2026, 4, 27))
        assertEquals(
            listOf(LocalDate.of(2026, 5, 4) to "劳动节", LocalDate.of(2026, 5, 11) to "公司年会放假"),
            skipped.map { it.date to it.label },
        )
        assertEquals(LocalDate.of(2026, 5, 18), executor.nextOccurrenceDate(weeklyMonday, LocalDate.of(2026, 4, 27)))

        // Workday schedule (Mon..Fri + includeMakeupWorkdays = true) skips Labor Day May 1..5 AND fires on
        // Saturday makeup workday May 9 (劳动节调休补班)!
        val workdaySchedule =
            ReminderRecurrence(
                frequency = ReminderRecurrenceFrequency.WEEKLY,
                interval = 1,
                weekdays =
                    setOf(
                        DayOfWeek.MONDAY,
                        DayOfWeek.TUESDAY,
                        DayOfWeek.WEDNESDAY,
                        DayOfWeek.THURSDAY,
                        DayOfWeek.FRIDAY,
                    ),
                skipHolidays = true,
                holidayRegion = "CN",
                includeMakeupWorkdays = true,
            )
        val upcomingWorkdays =
            executor.upcomingOccurrences(
                recurrence = workdaySchedule,
                firstOrAnchorDate = LocalDate.of(2026, 4, 30),
                timeOfDay = LocalTime.of(9, 0),
                zone = shanghai,
                count = 5,
            )
        assertEquals(
            listOf(
                LocalDate.of(2026, 4, 30), // Thu before Labor Day
                LocalDate.of(2026, 5, 6), // Wed after Labor Day (skips May 1..5)
                LocalDate.of(2026, 5, 7), // Thu
                LocalDate.of(2026, 5, 8), // Fri
                LocalDate.of(2026, 5, 9), // Sat makeup workday (调休补班)!
            ),
            upcomingWorkdays.map { it.toLocalDate() },
        )

        // Wire JSON round-trip preserves include_makeup_workdays.
        val created =
            executor.executeWireCreate(
                JSONObject()
                    .put("title", "每日晨会")
                    .put("due", "2026-05-08T09:00:00+08:00")
                    .put(
                        "recurrence",
                        JSONObject()
                            .put("frequency", "weekly")
                            .put("weekdays", JSONArray(listOf("monday", "tuesday", "wednesday", "thursday", "friday")))
                            .put("skip_holidays", true)
                            .put("holiday_region", "zh-CN")
                            .put("include_makeup_workdays", true),
                    ),
            )
        val completed = executor.executeWireComplete(JSONObject().put("id", created.getString("id")))
        assertEquals("2026-05-09T01:00:00Z", completed.getJSONObject("next_occurrence").getString("due"))
    }

    @Test
    fun icsIgnoresNestedValarmHandlesMidnightDtendPreciseUntilMergesRegionsAndGuardsEmptyWeekdays() {
        val ics =
            """
            BEGIN:VCALENDAR
            BEGIN:VEVENT
            DTSTART:20260610T000000Z
            DTEND:20260611T000000Z
            SUMMARY:Midyear Holiday
            BEGIN:VALARM
            ACTION:DISPLAY
            SUMMARY:Alarm Reminder Should Not Overwrite
            DTSTART:20260609T000000Z
            STATUS:CANCELLED
            END:VALARM
            END:VEVENT
            BEGIN:VEVENT
            DTSTART;VALUE=DATE:20250815
            RRULE:FREQ=YEARLY;UNTIL=20270501
            SUMMARY:Summer Anniversary
            END:VEVENT
            END:VCALENDAR
            """.trimIndent()
        val feed = parseIcsHolidayFeed(ics, region = "CN", sourceName = "apple-export.ics")

        // 1. Nested VALARM does not overwrite SUMMARY/DTSTART/STATUS, and midnight DTEND is exclusive (1 day only).
        assertEquals("Midyear Holiday", feed.lookup(LocalDate.of(2026, 6, 10))?.summary)
        assertNull(feed.lookup(LocalDate.of(2026, 6, 11)))
        assertNull(feed.lookup(LocalDate.of(2026, 6, 9)))

        // 2. RRULE UNTIL=20270501 matches 2026-08-15 but MUST NOT match 2027-08-15 (after May 1, 2027).
        assertEquals("Summer Anniversary", feed.lookup(LocalDate.of(2026, 8, 15))?.summary)
        assertNull(feed.lookup(LocalDate.of(2027, 8, 15)))

        // 3. Constructor merges aliased region keys ("CN" and "zh-CN") without dropping earlier entries.
        val merged =
            DefaultRegionalHolidayCalendar(
                customHolidaysByRegion =
                    mapOf(
                        "CN" to mapOf(LocalDate.of(2026, 7, 1) to "Custom A"),
                        "zh-CN" to mapOf(LocalDate.of(2026, 7, 2) to "Custom B"),
                    ),
                importedFeedsByRegion =
                    mapOf(
                        "CN" to listOf(feed),
                        "zh-CN" to
                            listOf(
                                parseIcsHolidayFeed(
                                    "BEGIN:VCALENDAR\nBEGIN:VEVENT\nDTSTART;VALUE=DATE:20260703\nSUMMARY:Feed B\nEND:VEVENT\nEND:VCALENDAR",
                                    region = "zh-CN",
                                    sourceName = "b.ics",
                                ),
                            ),
                    ),
            )
        assertEquals("Custom A", merged.holidayName(LocalDate.of(2026, 7, 1), "CN"))
        assertEquals("Custom B", merged.holidayName(LocalDate.of(2026, 7, 2), "CN"))
        assertEquals("Midyear Holiday", merged.holidayName(LocalDate.of(2026, 6, 10), "zh-CN"))
        assertEquals("Feed B", merged.holidayName(LocalDate.of(2026, 7, 3), "CN"))

        // 4. Weekly recurrence with empty weekdays + includeMakeupWorkdays=true must NOT drift to Saturday 2026-05-09.
        val executor = MobileRemindersExecutor(InMemoryMobileRemindersStore(), holidayCalendar = merged)
        val noWeekdaysWeekly =
            ReminderRecurrence(
                frequency = ReminderRecurrenceFrequency.WEEKLY,
                interval = 1,
                weekdays = emptySet(),
                skipHolidays = true,
                holidayRegion = "CN",
                includeMakeupWorkdays = true,
            )
        assertEquals(
            LocalDate.of(2026, 5, 13),
            executor.nextOccurrenceDate(noWeekdaysWeekly, LocalDate.of(2026, 5, 6)),
        )
    }

    @Test
    fun official2027ChinaAndSingaporeSchedulesSkipLogicOverridesAndCoverageWork() {
        // China Mainland 2027 (国办发明电〔2026〕10号): all 8 corrected dates.
        assertTrue(calendar.isHoliday(LocalDate.of(2027, 2, 13), "CN"))
        assertEquals("春节", calendar.holidayName(LocalDate.of(2027, 2, 13), "CN"))

        val jan31 = calendar.evaluateDay(LocalDate.of(2027, 1, 31), "CN")
        assertTrue(jan31.isMakeupWorkday)
        assertTrue(jan31.isWorkingDay)
        assertFalse(jan31.isHoliday)

        val apr25 = calendar.evaluateDay(LocalDate.of(2027, 4, 25), "CN")
        assertFalse(apr25.isMakeupWorkday)
        assertEquals(RegionalDayKind.WEEKEND, apr25.kind)
        assertFalse(apr25.isWorkingDay)

        assertTrue(calendar.isHoliday(LocalDate.of(2027, 6, 9), "CN"))
        assertEquals(RegionalDayKind.REGULAR_WEEKDAY, calendar.evaluateDay(LocalDate.of(2027, 6, 10), "CN").kind)
        assertEquals(RegionalDayKind.REGULAR_WEEKDAY, calendar.evaluateDay(LocalDate.of(2027, 6, 11), "CN").kind)

        assertTrue(calendar.isHoliday(LocalDate.of(2027, 9, 15), "CN"))
        assertEquals(RegionalDayKind.REGULAR_WEEKDAY, calendar.evaluateDay(LocalDate.of(2027, 9, 16), "CN").kind)
        assertEquals(RegionalDayKind.REGULAR_WEEKDAY, calendar.evaluateDay(LocalDate.of(2027, 9, 17), "CN").kind)

        // Singapore 2027 (MOM): Deepavali is 2027-10-28, NOT 2027-10-29.
        assertEquals("Deepavali", calendar.holidayName(LocalDate.of(2027, 10, 28), "SG"))
        assertNull(calendar.holidayName(LocalDate.of(2027, 10, 29), "SG"))
        assertEquals(RegionalDayKind.REGULAR_WEEKDAY, calendar.evaluateDay(LocalDate.of(2027, 10, 29), "SG").kind)

        // CN Thursday skipHolidays: after 2027-06-03 MUST be 2027-06-10 (must NOT skip an extra week!).
        val shanghai = ZoneId.of("Asia/Shanghai")
        val executor = MobileRemindersExecutor(InMemoryMobileRemindersStore(), holidayCalendar = calendar)
        val weeklyThu =
            ReminderRecurrence(
                frequency = ReminderRecurrenceFrequency.WEEKLY,
                interval = 1,
                weekdays = setOf(DayOfWeek.THURSDAY),
                skipHolidays = true,
                holidayRegion = "CN",
            )
        assertEquals(LocalDate.of(2027, 6, 10), executor.nextOccurrenceDate(weeklyThu, LocalDate.of(2027, 6, 3)))
        val nextAlarm =
            nextWeeklyAlarmInstant(
                time = "09:00",
                weekdays = setOf("thursday"),
                after = Instant.parse("2027-06-03T01:05:00Z"),
                zone = shanghai,
                skipHolidays = true,
                holidayRegion = "CN",
                holidayCalendar = calendar,
            )
        assertEquals(LocalDate.of(2027, 6, 10), nextAlarm.instant.atZone(shanghai).toLocalDate())

        // User overrides keep highest priority over corrected 2027 built-in data.
        val overridden =
            calendar
                .withOverride("CN", HolidayDateOverride(LocalDate.of(2027, 2, 13), HolidayOverrideKind.WORKING_DAY, "值班"))
                .withOverride("CN", HolidayDateOverride(LocalDate.of(2027, 6, 10), HolidayOverrideKind.HOLIDAY, "公司休息"))
        assertTrue(overridden.isWorkingDay(LocalDate.of(2027, 2, 13), "CN"))
        assertTrue(overridden.isHoliday(LocalDate.of(2027, 6, 10), "CN"))

        // Outside verified annual schedules (2025..2027), keep fixed Gregorian statutory days
        // per State Council Decree No. 795 Article 2 without extending or guessing makeup workdays.
        assertEquals("元旦", calendar.holidayName(LocalDate.of(2028, 1, 1), "CN"))
        assertEquals("劳动节", calendar.holidayName(LocalDate.of(2028, 5, 1), "CN"))
        assertEquals("劳动节", calendar.holidayName(LocalDate.of(2028, 5, 2), "CN"))
        assertNull(calendar.holidayName(LocalDate.of(2028, 5, 3), "CN"))
        assertEquals("劳动节", calendar.holidayName(LocalDate.of(2024, 5, 1), "CN"))
        assertNull(calendar.holidayName(LocalDate.of(2024, 5, 2), "CN"))
        val oct2Mon2028 = LocalDate.of(2028, 10, 2)
        val oct4Wed2028 = LocalDate.of(2028, 10, 4)
        assertEquals("国庆节", calendar.holidayName(oct2Mon2028, "CN"))
        assertTrue(calendar.isHoliday(oct2Mon2028, "CN"))
        assertFalse(calendar.isWorkingDay(oct2Mon2028, "CN"))
        assertNull(calendar.holidayName(oct4Wed2028, "CN"))
        assertFalse(calendar.isHoliday(oct4Wed2028, "CN"))
        assertTrue(calendar.isWorkingDay(oct4Wed2028, "CN"))
        assertNull(calendar.holidayName(LocalDate.of(2028, 10, 7), "CN"))
    }
}
