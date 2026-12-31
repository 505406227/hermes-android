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
import java.time.ZoneOffset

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

    @Test
    fun atomicBatchOperationsAndOnCommittedOrderingHoldForCreateAndUpdate() {
        val eventsLog = mutableListOf<String>()
        val createInput =
            MobileCalendarCreateInput(
                title = "Sprint Sync",
                start = Instant.parse("2026-05-18T02:00:00Z"),
                end = Instant.parse("2026-05-18T03:00:00Z"),
                calendarId = "1",
                timezone = shanghai,
                reminderMinutes = listOf(30, 10, 10),
            )
        val createOps = buildCalendarCreateOperations(createInput, calendarId = 1L)
        assertEquals(3, createOps.size)
        assertTrue(createOps[0] is CalendarBatchOperation.InsertEvent)
        val firstReminder = createOps[1] as CalendarBatchOperation.InsertAlertReminder
        val secondReminder = createOps[2] as CalendarBatchOperation.InsertAlertReminder
        assertEquals(0, firstReminder.eventBackRefIndex)
        assertEquals(10, firstReminder.minutes)
        assertEquals(CALENDAR_REMINDER_METHOD_ALERT, firstReminder.method)
        assertEquals(30, secondReminder.minutes)

        // Successful batch calls beforeCommit -> applyBatch -> onCommitted in strict order.
        executeCalendarBatchWithOrdering(
            operations = createOps,
            beforeCommit = { eventsLog.add("before") },
            applyBatch = {
                eventsLog.add("batch:${it.size}")
                true
            },
            didCommit = { it },
            onCommitted = { eventsLog.add("committed") },
        )
        assertEquals(listOf("before", "batch:3", "committed"), eventsLog)

        // Failing beforeCommit skips applyBatch and onCommitted.
        val beforeFailLog = mutableListOf<String>()
        try {
            executeCalendarBatchWithOrdering(
                operations = createOps,
                beforeCommit = {
                    beforeFailLog.add("before")
                    throw IllegalStateException("revoked")
                },
                applyBatch = {
                    beforeFailLog.add("batch")
                    true
                },
                didCommit = { it },
                onCommitted = { beforeFailLog.add("committed") },
            )
            fail("Expected beforeCommit failure")
        } catch (_: IllegalStateException) {
        }
        assertEquals(listOf("before"), beforeFailLog)

        // Failing applyBatch never invokes onCommitted.
        val batchFailLog = mutableListOf<String>()
        try {
            executeCalendarBatchWithOrdering(
                operations = createOps,
                beforeCommit = { batchFailLog.add("before") },
                applyBatch = {
                    batchFailLog.add("batch")
                    throw RuntimeException("atomic failure")
                },
                didCommit = { true },
                onCommitted = { batchFailLog.add("committed") },
            )
            fail("Expected applyBatch failure")
        } catch (_: RuntimeException) {
        }
        assertEquals(listOf("before", "batch"), batchFailLog)

        // Zero committed rows never invokes onCommitted.
        val zeroCommitLog = mutableListOf<String>()
        executeCalendarBatchWithOrdering(
            operations = createOps,
            beforeCommit = { zeroCommitLog.add("before") },
            applyBatch = {
                zeroCommitLog.add("batch")
                false
            },
            didCommit = { it },
            onCommitted = { zeroCommitLog.add("committed") },
        )
        assertEquals(listOf("before", "batch"), zeroCommitLog)
    }

    @Test
    fun updateReminderBatchTargetsOnlyAlertRemindersAndLeavesNonAlertUntouched() {
        val existing =
            MobileCalendarEventRecord(
                id = "42",
                calendarId = "1",
                title = "Release Check",
                start = Instant.parse("2026-05-19T02:00:00Z"),
                end = Instant.parse("2026-05-19T03:00:00Z"),
                timezone = shanghai.id,
                reminderMinutes = listOf(15),
            )
        // Updating title + reminders packs event update + alert-only delete + new alert inserts into one atomic batch.
        val opsWithReminders =
            buildCalendarUpdateOperations(
                input =
                    MobileCalendarUpdateInput(
                        eventId = "42",
                        title = "Release Check v2",
                        reminderMinutes = listOf(60, 5),
                    ),
                existing = existing,
                eventId = 42L,
                fallbackZone = shanghai,
            )
        assertEquals(4, opsWithReminders.size)
        assertTrue(opsWithReminders[0] is CalendarBatchOperation.UpdateEvent)
        val deleteOp = opsWithReminders[1] as CalendarBatchOperation.DeleteAlertReminders
        assertEquals(42L, deleteOp.eventId)
        val insert5 = opsWithReminders[2] as CalendarBatchOperation.InsertAlertReminder
        val insert60 = opsWithReminders[3] as CalendarBatchOperation.InsertAlertReminder
        assertEquals(42L, insert5.eventId)
        assertEquals(5, insert5.minutes)
        assertEquals(CALENDAR_REMINDER_METHOD_ALERT, insert5.method)
        assertEquals(60, insert60.minutes)
        assertEquals(CALENDAR_REMINDER_METHOD_ALERT, insert60.method)

        // Omitting reminderMinutes omits all reminder operations.
        val titleOnlyOps =
            buildCalendarUpdateOperations(
                input = MobileCalendarUpdateInput(eventId = "42", title = "Title Only"),
                existing = existing,
                eventId = 42L,
                fallbackZone = shanghai,
            )
        assertEquals(1, titleOnlyOps.size)
        assertTrue(titleOnlyOps[0] is CalendarBatchOperation.UpdateEvent)

        // Clearing reminderMinutes deletes only METHOD_ALERT rows (simulated with email/alarm/default preserved).
        val clearReminderOps =
            buildCalendarUpdateOperations(
                input = MobileCalendarUpdateInput(eventId = "42", reminderMinutes = emptyList()),
                existing = existing,
                eventId = 42L,
                fallbackZone = shanghai,
            )
        assertEquals(listOf(CalendarBatchOperation.DeleteAlertReminders(42L)), clearReminderOps)
        val storedRows = mutableListOf(0 to 10, 1 to 15, 2 to 1440, 4 to 30) // (method, minutes)
        for (op in clearReminderOps) {
            if (op is CalendarBatchOperation.DeleteAlertReminders) {
                storedRows.removeAll { it.first == CALENDAR_REMINDER_METHOD_ALERT }
            }
        }
        assertEquals(listOf(0 to 10, 2 to 1440, 4 to 30), storedRows)
    }

    @Test
    fun recurringEventMutationsRequireExplicitScopeAndBlockSilentMasterOverwrite() {
        val backend = FakeCalendarBackend()
        val seriesStart = Instant.parse("2026-05-20T01:00:00Z")
        backend.events["rec-1"] =
            MobileCalendarEventRecord(
                id = "rec-1",
                calendarId = "1",
                title = "Weekly Standup",
                start = seriesStart,
                end = seriesStart.plus(Duration.ofMinutes(30)),
                timezone = shanghai.id,
                rrule = "FREQ=WEEKLY;BYDAY=WE",
            )
        val executor = MobileCalendarExecutor(backend, zoneProvider = { shanghai })
        var committed = 0

        // Missing recurrenceScope on update refuses silent master overwrite.
        try {
            executor.updateEvent(
                input = MobileCalendarUpdateInput(eventId = "rec-1", title = "Changed"),
                writableCalendarIds = setOf("1"),
                onCommitted = { committed++ },
            )
            fail("Expected missing recurrenceScope rejection on update")
        } catch (_: IllegalArgumentException) {
        }
        assertEquals("Weekly Standup", backend.events["rec-1"]?.title)
        assertEquals(0, committed)

        // Missing recurrenceScope on delete refuses silent master delete.
        try {
            executor.deleteEvent("rec-1", writableCalendarIds = setOf("1"), onCommitted = { committed++ })
            fail("Expected missing recurrenceScope rejection on delete")
        } catch (_: IllegalArgumentException) {
        }
        assertTrue(backend.events.containsKey("rec-1"))
        assertEquals(0, committed)

        // SINGLE_INSTANCE and THIS_AND_FOLLOWING require instanceStart.
        for (scope in listOf(CalendarRecurrenceScope.SINGLE_INSTANCE, CalendarRecurrenceScope.THIS_AND_FOLLOWING)) {
            try {
                executor.updateEvent(
                    MobileCalendarUpdateInput(eventId = "rec-1", title = "One", recurrenceScope = scope),
                    writableCalendarIds = setOf("1"),
                )
                fail("Expected missing instanceStart rejection for $scope")
            } catch (_: IllegalArgumentException) {
            }
            try {
                validateRecurringScope(
                    existing = requireNotNull(backend.events["rec-1"]),
                    recurrenceScope = scope,
                    instanceStart = seriesStart,
                    masterOnlyBackend = true,
                )
                fail("Expected UnsupportedOperationException for master-only backend on $scope")
            } catch (_: UnsupportedOperationException) {
            }
            try {
                executor.deleteEvent(
                    eventId = "rec-1",
                    writableCalendarIds = setOf("1"),
                    recurrenceScope = scope,
                    instanceStart = seriesStart,
                )
                fail("Expected UnsupportedOperationException for default delete backend on $scope")
            } catch (_: UnsupportedOperationException) {
            }
        }

        // Explicit ALL_EVENTS proceeds cleanly.
        val updated =
            executor.updateEvent(
                MobileCalendarUpdateInput(
                    eventId = "rec-1",
                    title = "Weekly Standup (All)",
                    recurrenceScope = CalendarRecurrenceScope.ALL_EVENTS,
                ),
                writableCalendarIds = setOf("1"),
                onCommitted = { committed++ },
            )
        assertEquals("Weekly Standup (All)", updated.title)
        assertEquals(1, committed)
        assertTrue(
            executor.deleteEvent(
                eventId = "rec-1",
                writableCalendarIds = setOf("1"),
                onCommitted = { committed++ },
                recurrenceScope = CalendarRecurrenceScope.ALL_EVENTS,
            ),
        )
        assertEquals(2, committed)
        assertNull(backend.events["rec-1"])
    }

    @Test
    fun resolveCalendarEventZonePrefersEventTimezoneAndPreservesAllDayAcrossTimezones() {
        val tokyo = ZoneId.of("Asia/Tokyo")
        val newYork = ZoneId.of("America/New_York")
        assertEquals(newYork, resolveCalendarEventZone("America/New_York", tokyo))
        assertEquals(ZoneId.of("UTC"), resolveCalendarEventZone("UTC", tokyo))
        assertEquals(tokyo, resolveCalendarEventZone("", tokyo))
        assertEquals(tokyo, resolveCalendarEventZone(null, tokyo))
        assertEquals(tokyo, resolveCalendarEventZone("Not/A_Zone", tokyo))

        // All-day event stored in UTC keeps exact UTC midnight day on rrule update (no 1-day shift under +09:00/+08:00).
        val allDayUtc =
            MobileCalendarEventRecord(
                id = "allday-1",
                calendarId = "1",
                title = "Holiday",
                start = Instant.parse("2026-05-10T00:00:00Z"),
                end = Instant.parse("2026-05-11T00:00:00Z"),
                allDay = true,
                timezone = "UTC",
            )
        val ops =
            buildCalendarUpdateOperations(
                input =
                    MobileCalendarUpdateInput(
                        eventId = "allday-1",
                        rrule = "FREQ=YEARLY",
                        timezone = shanghai,
                    ),
                existing = allDayUtc,
                eventId = 1L,
                fallbackZone = shanghai,
            )
        val updateOp = ops.single() as CalendarBatchOperation.UpdateEvent
        assertEquals(Instant.parse("2026-05-10T00:00:00Z").toEpochMilli(), updateOp.dtStartMs)
        assertEquals("P1D", updateOp.duration)
        assertEquals("UTC", updateOp.eventTimezone)
        assertTrue(updateOp.clearDtEnd)

        // All-day event stored with blank timezone normalized under fallback zone round-trips cleanly without shifting.
        val allDayFallback =
            MobileCalendarEventRecord(
                id = "allday-2",
                calendarId = "1",
                title = "Local Holiday",
                start = Instant.parse("2026-05-09T16:00:00Z"),
                end = Instant.parse("2026-05-10T16:00:00Z"),
                allDay = true,
                timezone = shanghai.id,
            )
        val fallbackOps =
            buildCalendarUpdateOperations(
                input = MobileCalendarUpdateInput(eventId = "allday-2", rrule = "FREQ=YEARLY"),
                existing = allDayFallback,
                eventId = 2L,
                fallbackZone = tokyo,
            )
        val fallbackUpdate = fallbackOps.single() as CalendarBatchOperation.UpdateEvent
        assertEquals(Instant.parse("2026-05-10T00:00:00Z").toEpochMilli(), fallbackUpdate.dtStartMs)
        assertEquals("P1D", fallbackUpdate.duration)

        // Updating only end + timezone on an all-day event keeps existing.start in existing.timezone (no day shift).
        val endOnlyOps =
            buildCalendarUpdateOperations(
                input =
                    MobileCalendarUpdateInput(
                        eventId = "allday-2",
                        end = Instant.parse("2026-05-12T04:00:00Z"), // 2026-05-12 00:00 -04:00
                        timezone = newYork,
                    ),
                existing = allDayFallback,
                eventId = 2L,
                fallbackZone = tokyo,
            )
        val endOnlyUpdate = endOnlyOps.single() as CalendarBatchOperation.UpdateEvent
        assertEquals(Instant.parse("2026-05-10T00:00:00Z").toEpochMilli(), endOnlyUpdate.dtStartMs)
        assertEquals(Instant.parse("2026-05-12T00:00:00Z").toEpochMilli(), endOnlyUpdate.dtEndMs)
    }

    @Test
    fun nonPrimaryLocalCalendarsNeverShowPrimaryBadge() {
        val localNonPrimary =
            MobileCalendarInfo(
                id = "10",
                providerId = 10L,
                title = "工作",
                accountName = "",
                accountType = "LOCAL",
                writable = true,
                primary = false,
            )
        val localUnsetPrimary =
            MobileCalendarInfo(
                id = "11",
                providerId = 11L,
                title = "个人",
                accountName = "",
                accountType = "LOCAL",
                writable = true,
            )
        val localPrimary =
            MobileCalendarInfo(
                id = "12",
                providerId = 12L,
                title = "默认",
                accountName = "",
                accountType = "LOCAL",
                writable = true,
                primary = true,
            )
        val all = listOf(localNonPrimary, localUnsetPrimary, localPrimary)
        assertFalse(formatCalendarTargetDisplayLabelZh(localNonPrimary, all).contains("主日历"))
        assertFalse(formatCalendarTargetDisplayLabelZh(localUnsetPrimary, all).contains("主日历"))
        assertTrue(formatCalendarTargetDisplayLabelZh(localPrimary, all).contains(" · 主日历"))
    }

    @Test
    fun pureRescheduleEmitsZeroReminderOpsAndNormalizeFiltersDefaultMinusOne() {
        val raw = listOf(-1, 15, 15, 0, 30)
        assertEquals(listOf(0, 15, 30), normalizeAlertReminderMinutes(raw))
        val existing =
            MobileCalendarEventRecord(
                id = "7",
                calendarId = "1",
                title = "Standup",
                start = Instant.parse("2026-12-30T01:00:00Z"),
                end = Instant.parse("2026-12-30T01:30:00Z"),
                timezone = "Asia/Shanghai",
                reminderMinutes = normalizeAlertReminderMinutes(raw),
                rawAlertReminderMinutes = raw,
            )
        val ops =
            buildCalendarUpdateOperations(
                input =
                    MobileCalendarUpdateInput(
                        eventId = "7",
                        start = Instant.parse("2026-12-30T02:00:00Z"),
                        end = Instant.parse("2026-12-30T02:30:00Z"),
                        reminderMinutes = null,
                    ),
                existing = existing,
                eventId = 7L,
                fallbackZone = shanghai,
            )
        assertTrue(ops.any { it is CalendarBatchOperation.UpdateEvent })
        assertTrue(ops.none { it is CalendarBatchOperation.DeleteAlertReminders })
        assertTrue(ops.none { it is CalendarBatchOperation.InsertAlertReminder })
    }

    @Test
    fun mapCalendarEventStatusDistinguishesNullFromTentativeAndPreservesKnownValues() {
        assertEquals("unspecified", mapCalendarEventStatus(null))
        assertEquals("tentative", mapCalendarEventStatus(0))
        assertEquals("confirmed", mapCalendarEventStatus(1))
        assertEquals("canceled", mapCalendarEventStatus(2))
        assertEquals("unspecified", mapCalendarEventStatus(99))
    }

    @Test
    fun calendarProviderTimezoneNormalizationHandlesZeroOffsetNonIntegerOffsetsAndNamedZones() {
        // Zero offsets store "UTC", never "Z", and never switch to device local timezone.
        for (zeroZone in listOf(ZoneOffset.UTC, ZoneId.of("Z"), ZoneId.of("+00:00"), ZoneId.of("-00:00"))) {
            assertEquals("UTC", zeroZone.toCalendarProviderTimezoneId())
            val createOp =
                buildCalendarCreateOperations(
                    MobileCalendarCreateInput(
                        title = "UTC Study",
                        start = Instant.parse("2027-01-01T14:30:00Z"),
                        end = Instant.parse("2027-01-01T16:30:00Z"),
                        calendarId = "1",
                        timezone = zeroZone,
                    ),
                    calendarId = 1L,
                ).first() as CalendarBatchOperation.InsertEvent
            assertEquals("UTC", createOp.eventTimezone)
        }
        assertEquals("UTC", resolveCalendarEventZone("Z", shanghai).id)
        assertEquals("UTC", resolveCalendarEventZone("+00:00", shanghai).id)
        assertEquals("UTC", resolveCalendarEventZone("-00:00", shanghai).id)

        // Non-integer offsets and named IANA timezones stay exact.
        for (zoneId in listOf("+05:30", "+05:45", "-03:30", "Asia/Shanghai", "Asia/Kolkata", "UTC")) {
            val zone = ZoneId.of(zoneId)
            assertEquals(zoneId, zone.toCalendarProviderTimezoneId())
            val createOp =
                buildCalendarCreateOperations(
                    MobileCalendarCreateInput(
                        title = "Offset Study",
                        start = Instant.parse("2027-01-01T14:30:00Z"),
                        end = Instant.parse("2027-01-01T16:30:00Z"),
                        calendarId = "1",
                        timezone = zone,
                    ),
                    calendarId = 1L,
                ).first() as CalendarBatchOperation.InsertEvent
            assertEquals(zoneId, createOp.eventTimezone)
            val updateOp =
                buildCalendarUpdateOperations(
                    MobileCalendarUpdateInput(eventId = "9", timezone = zone),
                    existing =
                        MobileCalendarEventRecord(
                            id = "9",
                            calendarId = "1",
                            title = "Offset Study",
                            start = Instant.parse("2027-01-01T14:30:00Z"),
                            end = Instant.parse("2027-01-01T16:30:00Z"),
                            timezone = "UTC",
                        ),
                    eventId = 9L,
                    fallbackZone = shanghai,
                ).first() as CalendarBatchOperation.UpdateEvent
            assertEquals(zoneId, updateOp.eventTimezone)
        }
    }

    @Test
    fun decodeCalendarRowsTreatsSqlNullStatusAsUnspecifiedAndPreservesNumericStatuses() {
        fun cursorForRow(
            status: Int?,
            deleted: Int = 0,
            attendeeStatus: Int = 0,
        ): android.database.Cursor {
            val values =
                arrayOf<Any?>(
                    42L, // 0: _ID / EVENT_ID
                    1L, // 1: CALENDAR_ID
                    "Cursor Event", // 2: TITLE
                    "Notes", // 3: DESCRIPTION
                    "Room A", // 4: LOCATION
                    1_798_784_400_000L, // 5: BEGIN / DTSTART
                    1_798_788_000_000L, // 6: END / DTEND
                    0, // 7: ALL_DAY
                    "UTC", // 8: EVENT_TIMEZONE
                    null, // 9: RRULE
                    0, // 10: AVAILABILITY
                    status, // 11: STATUS
                    if (deleted != 0) deleted else attendeeStatus, // 12: DELETED (Events) / SELF_ATTENDEE_STATUS (Instances)
                    null, // 13: DURATION
                )
            return java.lang.reflect.Proxy.newProxyInstance(
                android.database.Cursor::class.java.classLoader,
                arrayOf(android.database.Cursor::class.java),
            ) { _, method, args ->
                val idx = (args?.firstOrNull() as? Int) ?: -1
                when (method.name) {
                    "isNull" -> values[idx] == null
                    "getInt" -> (values[idx] as? Number)?.toInt() ?: 0
                    "getLong" -> (values[idx] as? Number)?.toLong() ?: 0L
                    "getString" -> values[idx]?.toString()
                    "close" -> null
                    else -> 0
                }
            } as android.database.Cursor
        }

        val cases =
            listOf(
                null to "unspecified",
                0 to "tentative",
                1 to "confirmed",
                2 to "canceled",
            )
        for ((rawStatus, expected) in cases) {
            val eventRecord =
                decodeCalendarEventRow(cursorForRow(rawStatus, deleted = 0), shanghai) { emptyList() }
            assertEquals("getEventById status for $rawStatus", expected, eventRecord?.status)

            val instanceRecord =
                decodeCalendarInstanceRow(cursorForRow(rawStatus, attendeeStatus = 0), shanghai) { emptyList() }
            if (rawStatus == 2) {
                assertNull("Canceled instance must be filtered out", instanceRecord)
            } else {
                assertEquals("queryEvents instance status for $rawStatus", expected, instanceRecord?.status)
            }
        }
        assertNull(
            "Deleted event must be filtered out",
            decodeCalendarEventRow(cursorForRow(1, deleted = 1), shanghai) { emptyList() },
        )
        assertNull(
            "Declined instance must be filtered out",
            decodeCalendarInstanceRow(cursorForRow(1, attendeeStatus = 2), shanghai) { emptyList() },
        )
    }
}
