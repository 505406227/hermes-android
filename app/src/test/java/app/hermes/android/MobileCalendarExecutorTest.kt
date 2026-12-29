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
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

class MobileCalendarExecutorTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")

    private class FakeCalendarBackend(
        var readGranted: Boolean = true,
        var writeGranted: Boolean = true,
        val calendars: MutableList<MobileCalendarInfo> =
            mutableListOf(
                MobileCalendarInfo("1", 1L, "Work", "me@work.com", "com.google", writable = true, primary = true),
                MobileCalendarInfo("2", 2L, "Personal", "me@home.com", "com.google", writable = true, primary = false),
                MobileCalendarInfo("3", 3L, "Holidays", "holidays", "local", writable = false, primary = false),
            ),
    ) : CalendarProviderBackend {
        private var nextId = 100L
        val events = LinkedHashMap<String, MobileCalendarEventRecord>()

        override fun hasReadPermission(): Boolean = readGranted

        override fun hasWritePermission(): Boolean = readGranted && writeGranted

        override fun listCalendars(includeReadOnly: Boolean): List<MobileCalendarInfo> =
            if (includeReadOnly) calendars.toList() else calendars.filter { it.writable }

        override fun queryEvents(
            calendarIds: Set<String>,
            start: Instant,
            end: Instant,
            zone: ZoneId,
        ): List<MobileCalendarEventRecord> =
            events.values.filter { it.calendarId in calendarIds && it.end.isAfter(start) && it.start.isBefore(end) }

        override fun getEventById(eventId: String): MobileCalendarEventRecord? = events[eventId]

        override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord {
            val id = (nextId++).toString()
            val record =
                MobileCalendarEventRecord(
                    id = id,
                    calendarId = requireNotNull(input.calendarId),
                    title = input.title,
                    start = input.start,
                    end = input.end,
                    allDay = input.allDay,
                    notes = input.notes,
                    location = input.location,
                    timezone = input.timezone.id,
                    rrule = input.rrule,
                    reminderMinutes = input.reminderMinutes,
                )
            events[id] = record
            return record
        }

        override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord {
            val existing = requireNotNull(events[input.eventId])
            val updated =
                existing.copy(
                    calendarId = input.calendarId ?: existing.calendarId,
                    title = input.title ?: existing.title,
                    start = input.start ?: existing.start,
                    end = input.end ?: existing.end,
                    allDay = input.allDay ?: existing.allDay,
                    notes = if (input.clearNotes) null else (input.notes ?: existing.notes),
                    location = if (input.clearLocation) null else (input.location ?: existing.location),
                    timezone = input.timezone?.id ?: existing.timezone,
                    rrule = if (input.clearRrule) null else (input.rrule ?: existing.rrule),
                    reminderMinutes = input.reminderMinutes ?: existing.reminderMinutes,
                )
            events[updated.id] = updated
            return updated
        }

        override fun deleteEvent(eventId: String): Boolean = events.remove(eventId) != null
    }

    @Test
    fun wireEventsReturnsFullDetailsBeyond31DaysAnd50Events() {
        val backend = FakeCalendarBackend()
        val base = Instant.parse("2026-05-01T01:00:00Z")
        repeat(75) { index ->
            val start = base.plus(Duration.ofDays(index.toLong()))
            backend.events["evt-$index"] =
                MobileCalendarEventRecord(
                    id = "evt-$index",
                    calendarId = "1",
                    title = "Design Review #$index",
                    start = start,
                    end = start.plus(Duration.ofHours(1)),
                    notes = "Agenda item $index",
                    location = "Room ${index % 5}",
                    timezone = shanghai.id,
                    rrule = if (index == 0) "FREQ=WEEKLY;BYDAY=MO,WE" else null,
                    reminderMinutes = listOf(10, 30),
                )
        }
        // Event in unshared calendar must not appear.
        backend.events["secret"] =
            MobileCalendarEventRecord(
                id = "secret",
                calendarId = "2",
                title = "Private Appointment",
                start = base,
                end = base.plus(Duration.ofHours(1)),
            )

        val executor = MobileCalendarExecutor(backend, zoneProvider = { shanghai })
        val result =
            executor.executeWireEvents(
                arguments =
                    JSONObject()
                        .put("start", "2026-05-01T00:00:00+08:00")
                        .put("end", "2026-09-01T00:00:00+08:00"),
                allowedCalendarIds = setOf("1"),
            )

        assertEquals(75, result.getInt("count"))
        assertEquals(75, result.getInt("total"))
        val first = result.getJSONArray("events").getJSONObject(0)
        assertEquals("Design Review #0", first.getString("title"))
        assertEquals("Agenda item 0", first.getString("notes"))
        assertEquals("Room 0", first.getString("location"))
        assertEquals("FREQ=WEEKLY;BYDAY=MO,WE", first.getString("rrule"))
        assertEquals(10, first.getJSONArray("reminder_minutes").getInt(0))
        assertEquals(30, first.getJSONArray("reminder_minutes").getInt(1))

        // Requesting unshared calendar fails strictly.
        try {
            executor.executeWireEvents(
                arguments =
                    JSONObject()
                        .put("start", "2026-05-01T00:00:00Z")
                        .put("end", "2026-05-02T00:00:00Z")
                        .put("calendar_ids", JSONArray(listOf("2"))),
                allowedCalendarIds = setOf("1"),
            )
            fail("Expected unshared calendar rejection")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun wireCreateUpdateAndDeleteEnforceWritableScopeAndReminders() {
        val backend = FakeCalendarBackend()
        val executor = MobileCalendarExecutor(backend, zoneProvider = { shanghai })

        val created =
            executor.executeWireCreate(
                arguments =
                    JSONObject()
                        .put("title", "Q3 Planning")
                        .put("start", "2026-05-10T10:00:00+08:00")
                        .put("end", "2026-05-10T11:30:00+08:00")
                        .put("notes", "Bring roadmap"),
                writableCalendarIds = setOf("1"),
            )
        assertTrue(created.getBoolean("created"))
        val eventId = created.getString("id")
        assertEquals("1", created.getString("calendar_id"))
        assertEquals("Bring roadmap", created.getString("notes"))

        for (unsupported in listOf("location", "rrule", "recurrence", "all_day", "reminder_minutes", "alarms")) {
            val badArgs =
                JSONObject()
                    .put("title", "Q3 Planning")
                    .put("start", "2026-05-10T10:00:00+08:00")
                    .put("end", "2026-05-10T11:30:00+08:00")
                    .put(unsupported, if (unsupported == "all_day") true else "x")
            try {
                executor.executeWireCreate(badArgs, writableCalendarIds = setOf("1"))
                fail("Expected $unsupported to be rejected by upstream calendar.create")
            } catch (_: IllegalArgumentException) {
            }
        }

        // Update partial fields and clear location & rrule.
        val updated =
            executor.updateEvent(
                input =
                    MobileCalendarUpdateInput(
                        eventId = eventId,
                        title = "Q3 Planning (Updated)",
                        clearLocation = true,
                        clearRrule = true,
                        reminderMinutes = listOf(15),
                        calendarId = "2",
                    ),
                writableCalendarIds = setOf("1", "2"),
            )
        assertEquals("Q3 Planning (Updated)", updated.title)
        assertEquals("2", updated.calendarId)
        assertNull(updated.location)
        assertNull(updated.rrule)
        assertEquals(listOf(15), updated.reminderMinutes)

        // Updating event when its calendar is no longer writable fails.
        try {
            executor.updateEvent(
                MobileCalendarUpdateInput(eventId = eventId, title = "Blocked"),
                writableCalendarIds = setOf("1"),
            )
            fail("Expected out-of-scope update rejection")
        } catch (_: IllegalArgumentException) {
        }

        // Delete fails out of scope, succeeds in scope.
        try {
            executor.deleteEvent(eventId, writableCalendarIds = setOf("1"))
            fail("Expected out-of-scope delete rejection")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(executor.deleteEvent(eventId, writableCalendarIds = setOf("2")))
        assertNull(backend.getEventById(eventId))
    }

    @Test
    fun rruleRoundTripAndConflictFreeSlotDetectionWork() {
        val rule =
            CalendarRecurrenceRule(
                frequency = CalendarRecurrenceFrequency.WEEKLY,
                interval = 2,
                byDay = setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY),
                count = 10,
            )
        val serialized = rule.toRRule()
        assertEquals("FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE,FR;COUNT=10", serialized)
        assertEquals(rule, CalendarRecurrenceRule.parse("RRULE:$serialized"))

        val untilRule =
            CalendarRecurrenceRule(
                frequency = CalendarRecurrenceFrequency.MONTHLY,
                until = Instant.parse("2026-12-31T23:59:59Z"),
            )
        assertEquals(untilRule, CalendarRecurrenceRule.parse(untilRule.toRRule()))

        val backend = FakeCalendarBackend()
        val executor = MobileCalendarExecutor(backend, zoneProvider = { shanghai })
        val events =
            listOf(
                MobileCalendarEventRecord(
                    id = "a",
                    calendarId = "1",
                    title = "Standup",
                    start = Instant.parse("2026-05-11T01:00:00Z"),
                    end = Instant.parse("2026-05-11T02:00:00Z"),
                ),
                MobileCalendarEventRecord(
                    id = "b",
                    calendarId = "1",
                    title = "Overlap Call",
                    start = Instant.parse("2026-05-11T01:30:00Z"),
                    end = Instant.parse("2026-05-11T02:30:00Z"),
                ),
                MobileCalendarEventRecord(
                    id = "c",
                    calendarId = "1",
                    title = "Canceled Event",
                    start = Instant.parse("2026-05-11T01:45:00Z"),
                    end = Instant.parse("2026-05-11T02:45:00Z"),
                    status = "canceled",
                ),
                MobileCalendarEventRecord(
                    id = "d",
                    calendarId = "1",
                    title = "Afternoon Review",
                    start = Instant.parse("2026-05-11T04:00:00Z"),
                    end = Instant.parse("2026-05-11T05:00:00Z"),
                ),
            )

        val conflicts = executor.findConflicts(events)
        assertEquals(1, conflicts.size)
        assertEquals("a", conflicts[0].first.id)
        assertEquals("b", conflicts[0].second.id)
        assertEquals(Instant.parse("2026-05-11T01:30:00Z"), conflicts[0].overlapStart)
        assertEquals(Instant.parse("2026-05-11T02:00:00Z"), conflicts[0].overlapEnd)

        val freeSlots =
            executor.findFreeSlots(
                events = events,
                windowStart = Instant.parse("2026-05-11T00:00:00Z"),
                windowEnd = Instant.parse("2026-05-11T06:00:00Z"),
                minDuration = Duration.ofMinutes(45),
            )
        assertEquals(3, freeSlots.size)
        assertEquals(60L, freeSlots[0].durationMinutes)
        assertEquals(90L, freeSlots[1].durationMinutes)
        assertEquals(60L, freeSlots[2].durationMinutes)
        assertFalse(freeSlots.any { it.durationMinutes < 45L })
    }

    @Test
    fun allDayUtcNormalizationAndRfc2445DurationParsingWorkAcrossTimezones() {
        // Asia/Shanghai (+08:00): May 10 all-day converts to UTC midnight May 10..May 11 and round-trips cleanly.
        val shanghaiStart = Instant.parse("2026-05-09T16:00:00Z") // 2026-05-10 00:00 +08:00
        val shanghaiEnd = Instant.parse("2026-05-10T16:00:00Z") // 2026-05-11 00:00 +08:00
        val (utcStart, utcEnd) = toCalendarProviderAllDayRange(shanghaiStart, shanghaiEnd, shanghai)
        assertEquals(Instant.parse("2026-05-10T00:00:00Z").toEpochMilli(), utcStart)
        assertEquals(Instant.parse("2026-05-11T00:00:00Z").toEpochMilli(), utcEnd)
        assertEquals(shanghaiStart.toEpochMilli(), normalizeCalendarInstanceTime(utcStart, true, shanghai))
        assertEquals(shanghaiEnd.toEpochMilli(), normalizeCalendarInstanceTime(utcEnd, true, shanghai))

        // America/Los_Angeles (-07:00): partial-day all-day input rounds cleanly to 1 full UTC day.
        val la = ZoneId.of("America/Los_Angeles")
        val laStart = Instant.parse("2026-05-10T07:00:00Z") // 2026-05-10 00:00 -07:00
        val laEndSameDay = Instant.parse("2026-05-11T06:59:59Z") // 2026-05-10 23:59:59 -07:00
        val (laUtcStart, laUtcEnd) = toCalendarProviderAllDayRange(laStart, laEndSameDay, la)
        assertEquals(Instant.parse("2026-05-10T00:00:00Z").toEpochMilli(), laUtcStart)
        assertEquals(Instant.parse("2026-05-11T00:00:00Z").toEpochMilli(), laUtcEnd)

        // Android CalendarProvider RFC 2445 duration strings (without 'T') and ISO-8601 both parse.
        assertEquals(3_600_000L, parseCalendarProviderDurationMillis("P3600S"))
        assertEquals(86_400_000L, parseCalendarProviderDurationMillis("P1D"))
        assertEquals(14L * 86_400_000L, parseCalendarProviderDurationMillis("P2W"))
        assertEquals(5_400_000L, parseCalendarProviderDurationMillis("PT1H30M"))
        assertEquals(93_600_000L, parseCalendarProviderDurationMillis("P1DT2H"))
        assertNull(parseCalendarProviderDurationMillis("P"))
        assertNull(parseCalendarProviderDurationMillis("invalid"))
        assertNull(parseCalendarProviderDurationMillis(null))
    }

    @Test
    fun enforcesRealWritableCalendarsReadWriteSeparationAndStrictTargetResolution() {
        val backend = FakeCalendarBackend()
        val executor = MobileCalendarExecutor(backend, zoneProvider = { shanghai })
        val createArgs =
            JSONObject()
                .put("title", "Synthetic Sync")
                .put("start", "2026-05-12T10:00:00+08:00")
                .put("end", "2026-05-12T11:00:00+08:00")

        // 1. Read-only calendar ("3") can be read, NEVER created/updated/deleted even if passed in writableCalendarIds.
        val readOnlyEvents =
            executor.executeWireEvents(
                JSONObject()
                    .put("start", "2026-05-12T00:00:00+08:00")
                    .put("end", "2026-05-13T00:00:00+08:00")
                    .put("calendar_ids", JSONArray(listOf("3"))),
                allowedCalendarIds = setOf("3"),
            )
        assertEquals(0, readOnlyEvents.getInt("count"))
        try {
            executor.executeWireCreate(
                JSONObject(createArgs.toString()).put("calendar_id", "3"),
                writableCalendarIds = setOf("1", "3"),
            )
            fail("Expected read-only calendar rejection on create")
        } catch (_: IllegalArgumentException) {
        }
        backend.events["ro-evt"] =
            MobileCalendarEventRecord(
                id = "ro-evt",
                calendarId = "3",
                title = "Public Holiday",
                start = Instant.parse("2026-05-12T00:00:00Z"),
                end = Instant.parse("2026-05-13T00:00:00Z"),
            )
        try {
            executor.updateEvent(MobileCalendarUpdateInput("ro-evt", title = "Changed"), writableCalendarIds = setOf("3"))
            fail("Expected read-only calendar rejection on update")
        } catch (_: IllegalArgumentException) {
        }
        try {
            executor.deleteEvent("ro-evt", writableCalendarIds = setOf("3"))
            fail("Expected read-only calendar rejection on delete")
        } catch (_: IllegalArgumentException) {
        }

        // 2. Single real writable calendar ("2") mixed with read-only ("3") resolves unambiguously to "2".
        val resolvedSingle =
            executor.executeWireCreate(createArgs, writableCalendarIds = setOf("2", "3"))
        assertEquals("2", resolvedSingle.getString("calendar_id"))

        // 3. Multiple non-primary writable calendars without calendar_id fail closed (never guess!).
        backend.calendars[0] = backend.calendars[0].copy(primary = false)
        try {
            executor.executeWireCreate(createArgs, writableCalendarIds = setOf("1", "2"))
            fail("Expected ambiguous writable calendar rejection")
        } catch (_: IllegalArgumentException) {
        }

        // 4. Deleted/non-existent calendar rejected instead of returning misleading empty events.
        try {
            executor.executeWireEvents(
                JSONObject()
                    .put("start", "2026-05-12T00:00:00+08:00")
                    .put("end", "2026-05-13T00:00:00+08:00"),
                allowedCalendarIds = setOf("999"),
            )
            fail("Expected unavailable calendar rejection")
        } catch (_: IllegalArgumentException) {
        }

        // 5. Strict READ vs WRITE permission separation & strict argument typing.
        backend.writeGranted = false
        assertEquals(
            0,
            executor
                .executeWireEvents(
                    JSONObject()
                        .put("start", "2026-05-12T00:00:00+08:00")
                        .put("end", "2026-05-13T00:00:00+08:00"),
                    allowedCalendarIds = setOf("1"),
                ).getInt("count"),
        )
        try {
            executor.executeWireCreate(createArgs, writableCalendarIds = setOf("1"))
            fail("Expected WRITE_CALENDAR permission failure")
        } catch (_: IllegalStateException) {
        }
        backend.writeGranted = true
        for (badCreate in listOf(
            JSONObject(createArgs.toString()).put("all_day", "true"),
            JSONObject(createArgs.toString()).put("reminder_minutes", JSONArray(listOf(10.5))),
            JSONObject(createArgs.toString()).put("title", "Bad\u0000Title"),
        )) {
            try {
                executor.executeWireCreate(badCreate, writableCalendarIds = setOf("1"))
                fail("Expected strict type validation failure")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun busyProjectionExcludesFreeAndCanceledEventsMergesOverlapsAndEnforcesBounds() {
        val backend = FakeCalendarBackend()
        backend.events["e1"] =
            MobileCalendarEventRecord(
                id = "e1",
                calendarId = "1",
                title = "Private Title 1",
                start = Instant.parse("2026-05-15T01:00:00Z"),
                end = Instant.parse("2026-05-15T02:00:00Z"),
                availability = "busy",
            )
        backend.events["e2"] =
            MobileCalendarEventRecord(
                id = "e2",
                calendarId = "1",
                title = "Private Title 2",
                start = Instant.parse("2026-05-15T02:00:00Z"),
                end = Instant.parse("2026-05-15T03:00:00Z"),
                availability = "busy",
            )
        backend.events["e-free"] =
            MobileCalendarEventRecord(
                id = "e-free",
                calendarId = "1",
                title = "OOO Reminder",
                start = Instant.parse("2026-05-15T04:00:00Z"),
                end = Instant.parse("2026-05-15T05:00:00Z"),
                availability = "free",
            )
        backend.events["e-other"] =
            MobileCalendarEventRecord(
                id = "e-other",
                calendarId = "2",
                title = "Unshared Event",
                start = Instant.parse("2026-05-15T06:00:00Z"),
                end = Instant.parse("2026-05-15T07:00:00Z"),
                availability = "busy",
            )
        val executor = MobileCalendarExecutor(backend, zoneProvider = { shanghai })
        val busy =
            executor.executeWireBusy(
                arguments =
                    JSONObject()
                        .put("start", "2026-05-15T00:00:00Z")
                        .put("end", "2026-05-15T12:00:00Z"),
                allowedCalendarIds = setOf("1"),
                maxWindowDays = 7,
            )
        assertEquals("busy_only", busy.getString("coverage"))
        assertEquals(1, busy.getInt("count"))
        val merged = busy.getJSONArray("busy").getJSONObject(0)
        assertEquals("2026-05-15T01:00:00Z", merged.getString("start"))
        assertEquals("2026-05-15T03:00:00Z", merged.getString("end"))
        assertFalse(busy.toString().contains("Private Title"))

        // Window exceeding maxWindowDays rejected.
        try {
            executor.executeWireBusy(
                arguments =
                    JSONObject()
                        .put("start", "2026-05-01T00:00:00Z")
                        .put("end", "2026-05-20T00:00:00Z"),
                allowedCalendarIds = setOf("1"),
                maxWindowDays = 7,
            )
            fail("Expected maxWindowDays rejection")
        } catch (_: IllegalArgumentException) {
        }
    }
}
