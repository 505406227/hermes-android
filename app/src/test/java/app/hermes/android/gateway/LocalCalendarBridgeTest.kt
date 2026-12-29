package app.hermes.android.gateway

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LocalCalendarBridgeTest {
    private class FakeCalendarAdapter(
        initialCalendars: List<LocalCalendarInfo> =
            listOf(
                LocalCalendarInfo(
                    id = "cal-1",
                    title = "Personal",
                    accountName = "local",
                    accountType = "local",
                    writable = true,
                    primary = true,
                ),
            ),
    ) : LocalCalendarAdapter {
        var readGranted = true
        var writeGranted = true
        var calendars = initialCalendars
        val events = linkedMapOf<String, LocalCalendarEvent>()
        var nextId = 1
        var supportSplitScope = false
        val updateScopes = mutableListOf<LocalCalendarRecurringScope?>()
        val deleteScopes = mutableListOf<LocalCalendarRecurringScope?>()

        override fun hasReadPermission(): Boolean = readGranted

        override fun hasWritePermission(): Boolean = writeGranted

        override fun listCalendars(includeReadOnly: Boolean): List<LocalCalendarInfo> =
            if (includeReadOnly) calendars else calendars.filter { it.writable }

        override fun queryEvents(
            calendarIds: Set<String>,
            start: Instant,
            end: Instant,
        ): List<LocalCalendarEvent> =
            events.values.filter {
                it.calendarId in calendarIds && it.end.isAfter(start) && it.start.isBefore(end)
            }

        override fun findEvents(
            calendarIds: Set<String>,
            query: String?,
            start: Instant?,
            end: Instant?,
        ): List<LocalCalendarEvent> =
            events.values.filter { event ->
                event.calendarId in calendarIds &&
                    (query == null || event.title.contains(query, ignoreCase = true)) &&
                    (start == null || event.end.isAfter(start)) &&
                    (end == null || event.start.isBefore(end))
            }

        override fun getEventById(eventId: String): LocalCalendarEvent? = events[eventId]

        override fun createEvent(
            command: LocalCalendarCreateCommand,
            beforeCommit: () -> Unit,
        ): LocalCalendarEvent {
            beforeCommit()
            val id = "evt-${nextId++}"
            val event =
                LocalCalendarEvent(
                    id = id,
                    calendarId = command.calendarId,
                    title = command.title,
                    start = command.start,
                    end = command.end,
                    allDay = command.allDay,
                    notes = command.notes,
                    location = command.location,
                    timezone = command.timezone.id,
                    rrule = command.rrule,
                    reminderMinutes = command.reminderMinutes,
                )
            events[id] = event
            return event
        }

        override fun updateEvent(
            command: LocalCalendarUpdateCommand,
            beforeCommit: () -> Unit,
        ): LocalCalendarEvent {
            val isSplit =
                command.scope == LocalCalendarRecurringScope.THIS_ONLY ||
                    command.scope == LocalCalendarRecurringScope.FOLLOWING
            if (isSplit && !supportSplitScope) {
                throw UnsupportedOperationException("split scope unsupported")
            }
            beforeCommit()
            updateScopes.add(command.scope)
            val existing = checkNotNull(events[command.eventId])
            val updated =
                existing.copy(
                    title = command.title ?: existing.title,
                    start = command.start ?: existing.start,
                    end = command.end ?: existing.end,
                    calendarId = command.calendarId ?: existing.calendarId,
                    timezone = command.timezone?.id ?: existing.timezone,
                    allDay = command.allDay ?: existing.allDay,
                    notes = if (command.clearNotes) null else command.notes ?: existing.notes,
                    location = if (command.clearLocation) null else command.location ?: existing.location,
                    rrule = if (command.clearRrule) null else command.rrule ?: existing.rrule,
                    reminderMinutes = command.reminderMinutes ?: existing.reminderMinutes,
                )
            events[existing.id] = updated
            return updated
        }

        override fun deleteEvent(
            eventId: String,
            scope: LocalCalendarRecurringScope?,
            instanceStart: Instant?,
            beforeCommit: () -> Unit,
        ): Boolean {
            val isSplit =
                scope == LocalCalendarRecurringScope.THIS_ONLY ||
                    scope == LocalCalendarRecurringScope.FOLLOWING
            if (isSplit && !supportSplitScope) {
                throw UnsupportedOperationException("split scope unsupported")
            }
            beforeCommit()
            deleteScopes.add(scope)
            return events.remove(eventId) != null
        }
    }

    private class FakeAuthorizer(
        var active: Boolean = true,
        var allowedIds: Set<String> = setOf("cal-1"),
        var writableIds: Set<String> = setOf("cal-1"),
    ) : LocalCalendarAuthorizer {
        override fun isActive(): Boolean = active

        override fun authorize(request: LocalCalendarAuthRequest): LocalCalendarAuthDecision =
            if (!active) {
                LocalCalendarAuthDecision(false, code = "authorization_revoked", reason = "Revoked.")
            } else {
                LocalCalendarAuthDecision(true, allowedIds, writableIds)
            }
    }

    @Test
    fun createRescheduleAndDeleteKeepSystemCalendarAsSingleOwner() {
        val adapter = FakeCalendarAdapter()
        val handler = LocalCalendarBridgeHandler(adapter, FakeAuthorizer())

        val created =
            handler.handle(
                JSONObject()
                    .put("action", "create")
                    .put("title", "早会")
                    .put("start", "2026-12-30T09:00:00+08:00")
                    .put("end", "2026-12-30T10:00:00+08:00")
                    .put("timezone", "Asia/Shanghai")
                    .put("reminder_minutes", JSONArray(listOf(15)))
                    .toString(),
            )
        assertEquals(200, created.status)
        assertEquals("LOCAL_CALENDAR_BRIDGE", created.body.getString("channel"))
        assertEquals("system_calendar", created.body.getString("reminder_owner"))
        assertEquals(listOf("2026-12-30T08:45:00+08:00"), created.body.getJSONArray("active_alert_times").toList())
        val eventId = created.body.getJSONObject("event").getString("id")

        val moved =
            handler.handle(
                JSONObject()
                    .put("action", "reschedule")
                    .put("event_id", eventId)
                    .put("new_start", "2026-12-30T10:00:00+08:00")
                    .toString(),
            )
        assertEquals(200, moved.status)
        assertEquals("single", moved.body.getString("applied_scope"))
        assertEquals(listOf("2026-12-30T08:45:00+08:00"), moved.body.getJSONArray("silenced_alert_times").toList())
        assertEquals(listOf("2026-12-30T09:45:00+08:00"), moved.body.getJSONArray("active_alert_times").toList())
        assertEquals("2026-12-30T11:00:00+08:00", moved.body.getJSONObject("event").getString("end"))

        val deleted = handler.handle(JSONObject().put("action", "delete").put("event_id", eventId).toString())
        assertEquals(200, deleted.status)
        assertTrue(deleted.body.getBoolean("deleted"))
        assertTrue(deleted.body.getBoolean("silent"))
        assertTrue(deleted.body.getJSONArray("active_alert_times").length() == 0)
        assertEquals(listOf("2026-12-30T09:45:00+08:00"), deleted.body.getJSONArray("silenced_alert_times").toList())
        assertTrue(adapter.events.isEmpty())
    }

    @Test
    fun rescheduleWithEmptyRemindersClearsAlertsAndUpdateRejectsNoOpClear() {
        val adapter = FakeCalendarAdapter()
        val handler = LocalCalendarBridgeHandler(adapter, FakeAuthorizer())
        val created =
            handler.handle(
                JSONObject()
                    .put("action", "create")
                    .put("title", "Focus Block")
                    .put("start", "2026-12-30T09:00:00+08:00")
                    .put("end", "2026-12-30T10:00:00+08:00")
                    .put("timezone", "Asia/Shanghai")
                    .put("reminder_minutes", JSONArray(listOf(15)))
                    .toString(),
            )
        val eventId = created.body.getJSONObject("event").getString("id")

        val noOp =
            handler.handle(
                JSONObject()
                    .put("action", "update")
                    .put("event_id", eventId)
                    .put("clear_notes", false)
                    .toString(),
            )
        assertEquals(400, noOp.status)
        assertEquals("invalid_request", noOp.body.getString("code"))

        val movedSilent =
            handler.handle(
                JSONObject()
                    .put("action", "reschedule")
                    .put("event_id", eventId)
                    .put("new_start", "2026-12-30T10:00:00+08:00")
                    .put("reminder_minutes", JSONArray())
                    .toString(),
            )
        assertEquals(200, movedSilent.status)
        assertEquals(listOf("2026-12-30T08:45:00+08:00"), movedSilent.body.getJSONArray("silenced_alert_times").toList())
        assertEquals(0, movedSilent.body.getJSONArray("active_alert_times").length())
    }

    @Test
    fun createFailsClosedWhenMultipleWritableCalendarsAreAmbiguous() {
        val twoCalendars =
            listOf(
                LocalCalendarInfo("cal-1", "Work", "work@example.org", "acct-a", writable = true, primary = true),
                LocalCalendarInfo("cal-2", "Home", "home@example.org", "acct-b", writable = true, primary = true),
            )
        val handler =
            LocalCalendarBridgeHandler(
                FakeCalendarAdapter(twoCalendars),
                FakeAuthorizer(allowedIds = setOf("cal-1", "cal-2"), writableIds = setOf("cal-1", "cal-2")),
            )
        val res =
            handler.handle(
                JSONObject()
                    .put("action", "create")
                    .put("title", "Ambiguous")
                    .put("start", "2026-12-30T09:00:00+08:00")
                    .put("end", "2026-12-30T10:00:00+08:00")
                    .toString(),
            )
        assertEquals(409, res.status)
        assertEquals("ambiguous_calendar_target", res.body.getString("code"))
    }

    @Test
    fun failsClosedOnAmbiguousMatchMissingTimezoneInvalidReminderAndUnscopedRecurrence() {
        val adapter = FakeCalendarAdapter()
        val handler = LocalCalendarBridgeHandler(adapter, FakeAuthorizer())
        adapter.events["e-1"] =
            LocalCalendarEvent(
                id = "e-1",
                calendarId = "cal-1",
                title = "Weekly Sync",
                start = Instant.parse("2026-12-30T01:00:00Z"),
                end = Instant.parse("2026-12-30T02:00:00Z"),
                timezone = "Asia/Shanghai",
                rrule = "FREQ=WEEKLY;BYDAY=WE",
                reminderMinutes = listOf(15),
            )
        adapter.events["e-2"] =
            LocalCalendarEvent(
                id = "e-2",
                calendarId = "cal-1",
                title = "Weekly Sync",
                start = Instant.parse("2026-12-31T01:00:00Z"),
                end = Instant.parse("2026-12-31T02:00:00Z"),
                timezone = "Asia/Shanghai",
            )

        val ambiguous =
            handler.handle(
                JSONObject()
                    .put("action", "reschedule")
                    .put("query", "Weekly Sync")
                    .put("new_start", "2026-12-30T10:00:00+08:00")
                    .toString(),
            )
        assertEquals(409, ambiguous.status)
        assertEquals("ambiguous_event_match", ambiguous.body.getString("code"))
        assertEquals(2, ambiguous.body.getJSONArray("candidates").length())

        val unscoped =
            handler.handle(
                JSONObject()
                    .put("action", "delete")
                    .put("event_id", "e-1")
                    .toString(),
            )
        assertEquals(409, unscoped.status)
        assertEquals("recurrence_scope_required", unscoped.body.getString("code"))
        assertTrue(adapter.events.containsKey("e-1"))

        val unsupportedSplit =
            handler.handle(
                JSONObject()
                    .put("action", "reschedule")
                    .put("event_id", "e-1")
                    .put("new_start", "2026-12-30T10:00:00+08:00")
                    .put("recurrence_scope", "this_only")
                    .put("instance_start", "2026-12-30T09:00:00+08:00")
                    .toString(),
            )
        assertEquals(501, unsupportedSplit.status)
        assertEquals("unsupported_recurrence_scope", unsupportedSplit.body.getString("code"))
        assertEquals(Instant.parse("2026-12-30T01:00:00Z"), adapter.events.getValue("e-1").start)

        val missingTz =
            handler.handle(
                JSONObject()
                    .put("action", "create")
                    .put("title", "No TZ")
                    .put("start", "2026-12-30T09:00:00")
                    .put("end", "2026-12-30T10:00:00")
                    .toString(),
            )
        assertEquals(400, missingTz.status)
        assertEquals("missing_timezone", missingTz.body.getString("code"))

        val badReminder =
            handler.handle(
                JSONObject()
                    .put("action", "create")
                    .put("title", "Bad Reminder")
                    .put("start", "2026-12-30T09:00:00+08:00")
                    .put("end", "2026-12-30T10:00:00+08:00")
                    .put("reminder_minutes", JSONArray(listOf(-5)))
                    .toString(),
            )
        assertEquals(400, badReminder.status)
        assertEquals("invalid_reminder_offset", badReminder.body.getString("code"))
    }

    @Test
    fun revocationBeforeCommitBlocksWrite() {
        val adapter = FakeCalendarAdapter()
        val authActive = AtomicBoolean(true)
        var calls = 0
        val authorizer =
            object : LocalCalendarAuthorizer {
                override fun isActive(): Boolean = authActive.get()

                override fun authorize(request: LocalCalendarAuthRequest): LocalCalendarAuthDecision {
                    calls++
                    if (calls >= 2) authActive.set(false)
                    return if (authActive.get()) {
                        LocalCalendarAuthDecision(true, setOf("cal-1"), setOf("cal-1"))
                    } else {
                        LocalCalendarAuthDecision(false, code = "authorization_revoked", reason = "Revoked.")
                    }
                }
            }
        val handler = LocalCalendarBridgeHandler(adapter, authorizer)
        val res =
            handler.handle(
                JSONObject()
                    .put("action", "create")
                    .put("title", "Should abort")
                    .put("start", "2026-12-30T09:00:00+08:00")
                    .put("end", "2026-12-30T10:00:00+08:00")
                    .toString(),
            )
        assertEquals(403, res.status)
        assertEquals("authorization_revoked", res.body.getString("code"))
        assertTrue(adapter.events.isEmpty())
    }

    @Test
    fun loopbackServerEnforcesBearerAndRejectsOriginAndConnectorSpoofing() {
        val handler = LocalCalendarBridgeHandler(FakeCalendarAdapter(), FakeAuthorizer())
        val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
        val oldGrant = LocalCalendarBridge(handler).use { it.grant }
        LocalCalendarBridge(handler).use { bridge ->
            assertNotEquals(oldGrant, bridge.grant)
            assertEquals("LOCAL_CALENDAR_BRIDGE", bridge.channel)
            val url = "http://127.0.0.1:${bridge.port}/phone/calendar"
            val jsonType = "application/json; charset=utf-8".toMediaType()
            val body = JSONObject().put("action", "list_calendars").toString()

            fun post(
                target: String = url,
                token: String = bridge.grant,
                extraHeaders: Map<String, String> = emptyMap(),
                payload: String = body,
            ) = Request
                .Builder()
                .url(target)
                .addHeader("Authorization", "Bearer $token")
                .apply { extraHeaders.forEach { (k, v) -> addHeader(k, v) } }
                .post(payload.toRequestBody(jsonType))
                .build()

            client.newCall(post(token = oldGrant)).execute().use { assertEquals(401, it.code) }
            client.newCall(post(extraHeaders = mapOf("Origin" to "https://evil.example"))).execute().use {
                assertEquals(403, it.code)
                assertEquals("origin_forbidden", JSONObject(it.body.string()).getString("code"))
            }
            client.newCall(post(extraHeaders = mapOf("X-Forwarded-For" to "10.0.0.1"))).execute().use {
                assertEquals(403, it.code)
            }
            client.newCall(post(extraHeaders = mapOf("X-Forwarded-Host" to "evil.example"))).execute().use {
                assertEquals(403, it.code)
            }
            client.newCall(post(extraHeaders = mapOf("X-Forwarded-Proto" to "https"))).execute().use {
                assertEquals(403, it.code)
            }
            client.newCall(post(target = "http://127.0.0.1:${bridge.port}/other")).execute().use {
                assertEquals(404, it.code)
            }
            val spoof = JSONObject().put("action", "list_calendars").put("channel", "CONNECTOR_V2").toString()
            client.newCall(post(payload = spoof)).execute().use { assertEquals(403, it.code) }
            client.newCall(post()).execute().use {
                assertEquals(200, it.code)
                val parsed = JSONObject(it.body.string())
                assertEquals("LOCAL_CALENDAR_BRIDGE", parsed.getString("channel"))
                assertEquals("system_calendar", parsed.getString("reminder_owner"))
                assertEquals(1, parsed.getJSONArray("calendars").length())
                assertFalse(parsed.toString().contains(bridge.grant))
            }
        }
    }

    @Test
    fun updateRejectsNonexistentOrReadOnlyDestinationCalendar() {
        val calendars =
            listOf(
                LocalCalendarInfo("cal-1", "Personal", "local", "local", writable = true, primary = true),
                LocalCalendarInfo("cal-ro", "Holidays", "local", "local", writable = false),
            )
        val adapter = FakeCalendarAdapter(calendars)
        val authorizer =
            FakeAuthorizer(
                allowedIds = setOf("cal-1", "cal-ro", "missing-cal"),
                writableIds = setOf("cal-1", "cal-ro", "missing-cal"),
            )
        val handler = LocalCalendarBridgeHandler(adapter, authorizer)
        adapter.events["e-1"] =
            LocalCalendarEvent(
                id = "e-1",
                calendarId = "cal-1",
                title = "Dentist",
                start = Instant.parse("2026-12-30T01:00:00Z"),
                end = Instant.parse("2026-12-30T02:00:00Z"),
                timezone = "Asia/Shanghai",
            )

        for (dest in listOf("missing-cal", "cal-ro")) {
            val res =
                handler.handle(
                    JSONObject()
                        .put("action", "update")
                        .put("event_id", "e-1")
                        .put("calendar_id", dest)
                        .toString(),
                )
            assertEquals(403, res.status)
            assertEquals("calendar_not_authorized", res.body.getString("code"))
        }
        assertEquals("cal-1", adapter.events.getValue("e-1").calendarId)
    }

    @Test
    fun unexpectedAdapterFailureReturns500AndSignedRruleIntegersAreRejected() {
        val failingAdapter =
            object : LocalCalendarAdapter {
                override fun hasReadPermission(): Boolean = true

                override fun hasWritePermission(): Boolean = true

                override fun listCalendars(includeReadOnly: Boolean): List<LocalCalendarInfo> =
                    listOf(LocalCalendarInfo("cal-1", "Personal", "local", "local", writable = true, primary = true))

                override fun queryEvents(
                    calendarIds: Set<String>,
                    start: Instant,
                    end: Instant,
                ): List<LocalCalendarEvent> = emptyList()

                override fun findEvents(
                    calendarIds: Set<String>,
                    query: String?,
                    start: Instant?,
                    end: Instant?,
                ): List<LocalCalendarEvent> = emptyList()

                override fun getEventById(eventId: String): LocalCalendarEvent? = null

                override fun createEvent(
                    command: LocalCalendarCreateCommand,
                    beforeCommit: () -> Unit,
                ): LocalCalendarEvent = throw RuntimeException("provider write failed")

                override fun updateEvent(
                    command: LocalCalendarUpdateCommand,
                    beforeCommit: () -> Unit,
                ): LocalCalendarEvent = throw RuntimeException("provider write failed")

                override fun deleteEvent(
                    eventId: String,
                    scope: LocalCalendarRecurringScope?,
                    instanceStart: Instant?,
                    beforeCommit: () -> Unit,
                ): Boolean = throw RuntimeException("provider delete failed")
            }
        val handler = LocalCalendarBridgeHandler(failingAdapter, FakeAuthorizer())

        val failed =
            handler.handle(
                JSONObject()
                    .put("action", "create")
                    .put("title", "Boom")
                    .put("start", "2026-12-30T09:00:00+08:00")
                    .put("end", "2026-12-30T10:00:00+08:00")
                    .toString(),
            )
        assertEquals(500, failed.status)
        assertEquals("bridge_error", failed.body.getString("code"))
        assertFalse(failed.body.toString().contains("provider write failed"))

        for (badRule in listOf("FREQ=WEEKLY;INTERVAL=+2", "FREQ=DAILY;COUNT=+5")) {
            val bad =
                handler.handle(
                    JSONObject()
                        .put("action", "create")
                        .put("title", "Signed RRULE")
                        .put("start", "2026-12-30T09:00:00+08:00")
                        .put("end", "2026-12-30T10:00:00+08:00")
                        .put("timezone", "Asia/Shanghai")
                        .put("rrule", badRule)
                        .toString(),
                )
            assertEquals(400, bad.status)
            assertEquals("invalid_rrule", bad.body.getString("code"))
        }
    }

    private fun JSONArray.toList(): List<String> = List(length()) { getString(it) }
}
