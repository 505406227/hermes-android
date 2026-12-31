package app.hermes.android.gateway

import app.hermes.android.CalendarBatchOperation
import app.hermes.android.CalendarDetailLevel
import app.hermes.android.CalendarProviderBackend
import app.hermes.android.CalendarRecurrenceScope
import app.hermes.android.ConfirmationReason
import app.hermes.android.InMemoryMobileGrantStorage
import app.hermes.android.MobileActionReview
import app.hermes.android.MobileCalendarCreateInput
import app.hermes.android.MobileCalendarEventRecord
import app.hermes.android.MobileCalendarInfo
import app.hermes.android.MobileCalendarUpdateInput
import app.hermes.android.MobileCapability
import app.hermes.android.MobileCapabilityGrant
import app.hermes.android.MobileConfirmationMode
import app.hermes.android.MobileDataScope
import app.hermes.android.MobileGrantDecision
import app.hermes.android.MobileGrantDuration
import app.hermes.android.MobileGrantPolicyEngine
import app.hermes.android.MobileGrantStore
import app.hermes.android.MobileGrantSubject
import app.hermes.android.MobileOperationType
import app.hermes.android.buildCalendarUpdateOperations
import app.hermes.android.normalizeAlertReminderMinutes
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class LocalCalendarBridgeTest {
    private val alertMethod = 1
    private val nowMs = Instant.parse("2026-12-29T17:00:00Z").toEpochMilli()
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://phone.local",
            accountIdentity = "acct-1",
            deviceId = "phone-1",
            botProfile = "default",
        )

    private fun ownership(
        bot: String = "default",
        sessionId: String = "sess-1",
        taskId: String = "task-1",
        callId: String = "call-1",
        idempotencyKey: String = "idem-1",
        channel: String = LocalCalendarBridgeProtocol.CHANNEL,
        inForeground: Boolean = true,
    ) = LocalCalendarOwnership(
        subject = subject.copy(botProfile = bot),
        sessionId = sessionId,
        taskId = taskId,
        callId = callId,
        idempotencyKey = idempotencyKey,
        channel = channel,
        inForeground = inForeground,
    )

    private class FakeCalendarBackend(
        var readGranted: Boolean = true,
        var writeGranted: Boolean = true,
        var calendars: MutableList<MobileCalendarInfo> =
            mutableListOf(
                MobileCalendarInfo("cal-1", 1L, "Personal", "local", "local", writable = true, primary = true),
            ),
    ) : CalendarProviderBackend {
        val events = linkedMapOf<String, MobileCalendarEventRecord>()
        val rawReminders = linkedMapOf<String, MutableList<Pair<Int, Int>>>()
        var nextId = 1
        var beforeCreateHook: (() -> Unit)? = null
        var beforeUpdateHook: (() -> Unit)? = null
        var failAfterCommitAttempt: RuntimeException? = null
        var failAfterOnCommitted: RuntimeException? = null
        var queryOverride: ((Set<String>, Instant, Instant, ZoneId) -> List<MobileCalendarEventRecord>)? = null
        var queryCalls = 0
        val seenUpdateScopes = mutableListOf<CalendarRecurrenceScope?>()
        val seenUpdateInputs = mutableListOf<MobileCalendarUpdateInput>()
        val seenDeleteScopes = mutableListOf<CalendarRecurrenceScope?>()

        override fun hasReadPermission(): Boolean = readGranted

        override fun hasWritePermission(): Boolean = readGranted && writeGranted

        override fun listCalendars(includeReadOnly: Boolean): List<MobileCalendarInfo> =
            if (includeReadOnly) calendars.toList() else calendars.filter { it.writable }

        override fun queryEvents(
            calendarIds: Set<String>,
            start: Instant,
            end: Instant,
            zone: ZoneId,
        ): List<MobileCalendarEventRecord> {
            queryCalls++
            return queryOverride?.invoke(calendarIds, start, end, zone)
                ?: events.values.filter {
                    it.calendarId in calendarIds && it.end.isAfter(start) && it.start.isBefore(end)
                }
        }

        override fun getEventById(eventId: String): MobileCalendarEventRecord? = events[eventId]

        override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord = createEvent(input, {}, {})

        override fun createEvent(
            input: MobileCalendarCreateInput,
            beforeCommit: () -> Unit,
            onCommitted: () -> Unit,
        ): MobileCalendarEventRecord {
            beforeCreateHook?.invoke()
            beforeCommit()
            failAfterCommitAttempt?.let { throw it }
            val id = "evt-${nextId++}"
            val alertRows =
                input.reminderMinutes
                    .distinct()
                    .sorted()
                    .map { 1 to it }
                    .toMutableList()
            rawReminders[id] = alertRows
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
                    reminderMinutes = input.reminderMinutes.distinct().sorted(),
                )
            events[id] = record
            onCommitted()
            failAfterOnCommitted?.let { throw it }
            return record
        }

        override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = updateEvent(input, {}, {})

        override fun updateEvent(
            input: MobileCalendarUpdateInput,
            beforeCommit: () -> Unit,
            onCommitted: () -> Unit,
        ): MobileCalendarEventRecord {
            beforeUpdateHook?.invoke()
            beforeCommit()
            failAfterCommitAttempt?.let { throw it }
            seenUpdateScopes.add(input.recurrenceScope)
            seenUpdateInputs.add(input)
            val existing = checkNotNull(events[input.eventId])
            val rows = rawReminders.getOrPut(existing.id) { mutableListOf() }
            if (input.reminderMinutes != null) {
                // Mirror b4cdd815 AndroidCalendarProviderBackend: replace only METHOD_ALERT (1).
                rows.removeAll { it.first == 1 }
                input.reminderMinutes
                    .distinct()
                    .sorted()
                    .forEach { rows.add(1 to it) }
            }
            val rawAlert =
                rows
                    .filter { it.first == 1 }
                    .map { it.second }
                    .sorted()
            val alertMinutes = normalizeAlertReminderMinutes(rawAlert)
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
                    reminderMinutes = alertMinutes,
                    rawAlertReminderMinutes = rawAlert,
                )
            events[existing.id] = updated
            onCommitted()
            return updated
        }

        override fun deleteEvent(eventId: String): Boolean = deleteEvent(eventId, {}, {})

        override fun deleteEvent(
            eventId: String,
            beforeCommit: () -> Unit,
            onCommitted: () -> Unit,
        ): Boolean = deleteEvent(eventId, null, null, beforeCommit, onCommitted)

        override fun deleteEvent(
            eventId: String,
            recurrenceScope: CalendarRecurrenceScope?,
            instanceStart: Instant?,
            beforeCommit: () -> Unit,
            onCommitted: () -> Unit,
        ): Boolean {
            beforeCommit()
            seenDeleteScopes.add(recurrenceScope)
            val removed = events.remove(eventId) != null
            if (removed) {
                rawReminders.remove(eventId)
                onCommitted()
            }
            return removed
        }
    }

    private fun grantStoreWith(
        targetSubject: MobileGrantSubject = subject,
        ops: Set<MobileOperationType> = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
        detailLevel: CalendarDetailLevel = CalendarDetailLevel.FULL_DETAILS,
        calendarIds: Set<String> = setOf("cal-1"),
        duration: MobileGrantDuration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        boundTaskId: String? = null,
        boundSessionId: String? = null,
        allowBackground: Boolean = false,
        localCalendarMutationsGranted: Boolean = false,
    ): MobileGrantStore {
        val store = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        store.upsert(
            MobileCapabilityGrant(
                grantId = "grant-1",
                subject = targetSubject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = ops,
                dataScope = MobileDataScope(calendarIds = calendarIds, calendarDetailLevel = detailLevel),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = duration,
                boundTaskId = boundTaskId,
                boundSessionId = boundSessionId,
                allowBackground = allowBackground,
                createdAtWallMs = nowMs - 1_000L,
                localCalendarMutationsGranted = localCalendarMutationsGranted,
            ),
        )
        return store
    }

    @Test
    fun realPolicyEngineEnforcesSubjectBusyOnlyAndDefaultMutationFailClosed() {
        val backend = FakeCalendarBackend()
        val busyStore = grantStoreWith(detailLevel = CalendarDetailLevel.BUSY_ONLY)
        val busyHandler = PhoneCalendarTaskHandler(backend, busyStore, MobileGrantPolicyEngine(busyStore), wallClock = { nowMs })
        val busyRes = busyHandler.handle(ownership(), JSONObject().put("action", "list_calendars"))
        assertEquals(403, busyRes.status)
        assertEquals("authorization_required", busyRes.body.getString("code"))

        val fullStore = grantStoreWith(duration = MobileGrantDuration.DURING_TASK, boundTaskId = "task-1", boundSessionId = "sess-1")
        val handler = PhoneCalendarTaskHandler(backend, fullStore, MobileGrantPolicyEngine(fullStore), wallClock = { nowMs })

        val wrongBot = handler.handle(ownership(bot = "other-bot"), JSONObject().put("action", "list_calendars"))
        assertEquals(403, wrongBot.status)

        val wrongSession = handler.handle(ownership(sessionId = "sess-2"), JSONObject().put("action", "list_calendars"))
        assertEquals(403, wrongSession.status)

        val created =
            handler.handle(
                ownership(callId = "c-1", idempotencyKey = "idem-create"),
                JSONObject()
                    .put("action", "create")
                    .put("title", "Standup")
                    .put("start", "2026-12-30T09:00:00+08:00")
                    .put("end", "2026-12-30T10:00:00+08:00")
                    .put("timezone", "Asia/Shanghai")
                    .put("reminder_minutes", JSONArray(listOf(15))),
            )
        assertEquals(200, created.status)
        assertEquals("system_calendar", created.body.getString("reminder_owner"))
        assertEquals("LOCAL_CALENDAR_BRIDGE", created.body.getString("channel"))
        val eventId = created.body.getJSONObject("event").getString("id")

        // Default {READ, CREATE} grant denies reschedule.
        val moveDenied =
            handler.handle(
                ownership(callId = "c-2", idempotencyKey = "idem-move"),
                JSONObject().put("action", "reschedule").put("event_id", eventId).put("new_start", "2026-12-30T10:00:00+08:00"),
            )
        assertEquals(403, moveDenied.status)
        assertEquals("authorization_required", moveDenied.body.getString("code"))

        // Legacy grant carrying UPDATE without localCalendarMutationsGranted opt-in also fails closed.
        val legacyStore =
            grantStoreWith(
                ops = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                localCalendarMutationsGranted = false,
            )
        val legacyHandler = PhoneCalendarTaskHandler(backend, legacyStore, MobileGrantPolicyEngine(legacyStore), wallClock = { nowMs })
        val legacyMove =
            legacyHandler.handle(
                ownership(callId = "c-3", idempotencyKey = "idem-legacy-move"),
                JSONObject().put("action", "reschedule").put("event_id", eventId).put("new_start", "2026-12-30T10:00:00+08:00"),
            )
        assertEquals(403, legacyMove.status)
        assertEquals("authorization_required", legacyMove.body.getString("code"))
    }

    @Test
    fun idempotencyReplaysReceiptBlocksUnknownOutcomeAndIsolatesOwners() {
        val backend = FakeCalendarBackend()
        val store = grantStoreWith()
        val handler = PhoneCalendarTaskHandler(backend, store, MobileGrantPolicyEngine(store), wallClock = { nowMs })
        val createJson =
            JSONObject()
                .put("action", "create")
                .put("title", "One Only")
                .put("start", "2026-12-30T09:00:00+08:00")
                .put("end", "2026-12-30T10:00:00+08:00")

        val first = handler.handle(ownership(callId = "c-1", idempotencyKey = "k-1"), createJson)
        val replay = handler.handle(ownership(callId = "c-1", idempotencyKey = "k-1"), createJson)
        assertEquals(200, first.status)
        assertFalse(first.body.getBoolean("replayed"))
        assertEquals(200, replay.status)
        assertTrue(replay.body.getBoolean("replayed"))
        assertEquals(1, backend.events.size)

        val otherBot = handler.handle(ownership(bot = "other", callId = "c-1", idempotencyKey = "k-1"), createJson)
        assertEquals(403, otherBot.status)

        backend.failAfterCommitAttempt = RuntimeException("simulated disconnect")
        val unknown = handler.handle(ownership(callId = "c-2", idempotencyKey = "k-2"), createJson)
        assertEquals(409, unknown.status)
        assertEquals("outcome_unknown", unknown.body.getString("code"))
        assertFalse(unknown.body.getBoolean("retry_safe"))

        backend.failAfterCommitAttempt = null
        val retryAfterUnknown = handler.handle(ownership(callId = "c-2", idempotencyKey = "k-2"), createJson)
        assertEquals(409, retryAfterUnknown.status)
        assertEquals("outcome_unknown", retryAfterUnknown.body.getString("code"))
        assertEquals(1, backend.events.size)
    }

    @Test
    fun ownershipSpoofingCancelledTaskAndRevocationBeforeCommitFailClosed() {
        val backend = FakeCalendarBackend()
        val store = grantStoreWith()
        val active = AtomicBoolean(true)
        val handler =
            PhoneCalendarTaskHandler(
                backend = backend,
                grantStore = store,
                policyEngine = MobileGrantPolicyEngine(store),
                activeScopeCheck = { active.get() },
                wallClock = { nowMs },
            )

        val wrongChannel = handler.handle(ownership(channel = "CONNECTOR_V2"), JSONObject().put("action", "list_calendars"))
        assertEquals(403, wrongChannel.status)
        assertEquals("origin_forbidden", wrongChannel.body.getString("code"))

        val blankTask = handler.handle(ownership(taskId = " "), JSONObject().put("action", "list_calendars"))
        assertEquals(403, blankTask.status)
        assertEquals("ownership_required", blankTask.body.getString("code"))

        val spoof = handler.handle(ownership(), JSONObject().put("action", "list_calendars").put("bot_profile", "admin"))
        assertEquals(400, spoof.status)
        assertEquals("invalid_request", spoof.body.getString("code"))

        val cancelled =
            handler.handle(ownership(), JSONObject().put("action", "list_calendars"), isCancelled = { true })
        assertEquals(409, cancelled.status)
        assertEquals("cancelled", cancelled.body.getString("code"))

        backend.beforeCreateHook = { store.revokeGrant(subject, "grant-1", nowMs) }
        val revoked =
            handler.handle(
                ownership(callId = "c-rev", idempotencyKey = "idem-rev"),
                JSONObject()
                    .put("action", "create")
                    .put("title", "Blocked")
                    .put("start", "2026-12-30T09:00:00+08:00")
                    .put("end", "2026-12-30T10:00:00+08:00"),
            )
        assertEquals(403, revoked.status)
        assertEquals("authorization_revoked", revoked.body.getString("code"))
        assertTrue(backend.events.isEmpty())
    }

    @Test
    fun weeklyCreateAndSeriesUpdateUseEveryValidatedDayInReviewsAndWrites() {
        val backend = FakeCalendarBackend()
        val store =
            grantStoreWith(
                ops = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE),
                localCalendarMutationsGranted = true,
            )
        val handler = PhoneCalendarTaskHandler(backend, store, MobileGrantPolicyEngine(store), wallClock = { nowMs })
        val created =
            handler.handle(
                ownership(callId = "create", idempotencyKey = "weekly-create"),
                JSONObject()
                    .put("action", "create")
                    .put("title", "Standup")
                    .put("start", "2026-12-30T09:00:00Z")
                    .put("end", "2026-12-30T10:00:00Z")
                    .put("timezone", "UTC")
                    .put("rrule", "RRULE:count=10;BYDAY=fr , we , Mo , FR;freq=weekly;interval=2"),
            )
        assertEquals(200, created.status)
        val event = created.body.getJSONObject("event")
        val id = event.getString("id")
        val rule = "FREQ=WEEKLY;INTERVAL=2;BYDAY=MO,WE,FR;COUNT=10"
        assertEquals(rule, backend.events.getValue(id).rrule)
        assertEquals(rule, event.getString("rrule"))
        assertEquals("每 2 周，周一、周三、周五，共 10 次", formatRruleZh(event.getString("rrule")))

        fun update(
            days: String,
            call: String,
        ) = handler.handle(
            ownership(callId = call, idempotencyKey = "weekly-$call"),
            JSONObject()
                .put("action", "update")
                .put("event_id", id)
                .put("recurrence_scope", "all")
                .put("timezone", "UTC")
                .put("rrule", "FREQ=WEEKLY;BYDAY=$days;UNTIL=20271231"),
        )

        val invalid = listOf("", "MO,", ",WE", "MO, ,FR", "MO,,FR", "MO,XX,FR", "1MO", "MO;BYDAY=WE")
        for ((index, days) in invalid.withIndex()) {
            val rejected = update(days, "bad-$index")
            assertEquals(days, 400, rejected.status)
            assertEquals("invalid_rrule", rejected.body.getString("code"))
        }
        assertTrue(backend.seenUpdateInputs.isEmpty())
        assertEquals(rule, backend.events.getValue(id).rrule)

        val updated = update("su , sa , fr , th , we , tu , mo", "all-days")
        assertEquals(200, updated.status)
        val allDays = "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR,SA,SU;UNTIL=20271231"
        assertEquals(allDays, backend.seenUpdateInputs.single().rrule)
        assertEquals(allDays, updated.body.getJSONObject("event").getString("rrule"))
        assertEquals(CalendarRecurrenceScope.ALL_EVENTS, backend.seenUpdateScopes.single())
    }

    @Test
    fun reschedulePreservesNonAlertRemindersDetectsExternalEditsAndGuardsRecurrence() {
        val backend = FakeCalendarBackend()
        backend.calendars.add(MobileCalendarInfo("cal-ro", 2L, "Holidays", "local", "local", writable = false))
        val store =
            grantStoreWith(
                ops = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                calendarIds = setOf("cal-1", "cal-ro"),
                localCalendarMutationsGranted = true,
            )
        val handler =
            PhoneCalendarTaskHandler(
                backend = backend,
                grantStore = store,
                policyEngine = MobileGrantPolicyEngine(store),
                wallClock = { nowMs },
            )
        backend.events["e-1"] =
            MobileCalendarEventRecord(
                id = "e-1",
                calendarId = "cal-1",
                title = "早会",
                start = Instant.parse("2026-12-30T01:00:00Z"),
                end = Instant.parse("2026-12-30T02:00:00Z"),
                timezone = "Asia/Shanghai",
                reminderMinutes = listOf(15),
            )
        // Method 0 (default) and 2 (email) must survive METHOD_ALERT (1) replacement.
        backend.rawReminders["e-1"] = mutableListOf(0 to 30, alertMethod to 15, 2 to 1440)

        val moved =
            handler.handle(
                ownership(callId = "c-move", idempotencyKey = "idem-move"),
                JSONObject()
                    .put("action", "reschedule")
                    .put("event_id", "e-1")
                    .put("new_start", "2026-12-30T10:00:00+08:00"),
            )
        assertEquals(200, moved.status)
        assertEquals(listOf("2026-12-30T08:45:00+08:00"), moved.body.getJSONArray("silenced_alert_times").toList())
        assertEquals(listOf("2026-12-30T09:45:00+08:00"), moved.body.getJSONArray("active_alert_times").toList())
        assertNull(backend.seenUpdateInputs.single().reminderMinutes)
        assertEquals(listOf(0 to 30, alertMethod to 15, 2 to 1440), backend.rawReminders["e-1"])

        val badDest =
            handler.handle(
                ownership(callId = "c-ro", idempotencyKey = "idem-ro"),
                JSONObject().put("action", "update").put("event_id", "e-1").put("calendar_id", "cal-ro"),
            )
        assertEquals(403, badDest.status)
        assertEquals("calendar_not_authorized", badDest.body.getString("code"))

        // External edit between lookup and commit -> 409 event_conflict, no clobber.
        backend.beforeUpdateHook = {
            backend.events["e-1"] = backend.events.getValue("e-1").copy(start = Instant.parse("2026-12-30T04:00:00Z"))
        }
        val conflict =
            handler.handle(
                ownership(callId = "c-conf", idempotencyKey = "idem-conf"),
                JSONObject().put("action", "reschedule").put("event_id", "e-1").put("new_start", "2026-12-30T11:00:00+08:00"),
            )
        assertEquals(409, conflict.status)
        assertEquals("event_conflict", conflict.body.getString("code"))
        assertEquals(Instant.parse("2026-12-30T04:00:00Z"), backend.events.getValue("e-1").start)

        // External delete between lookup and commit -> 404 event_not_found.
        backend.beforeUpdateHook = { backend.events.remove("e-1") }
        val vanished =
            handler.handle(
                ownership(callId = "c-gone", idempotencyKey = "idem-gone"),
                JSONObject().put("action", "reschedule").put("event_id", "e-1").put("new_start", "2026-12-30T11:00:00+08:00"),
            )
        assertEquals(404, vanished.status)
        assertEquals("event_not_found", vanished.body.getString("code"))

        backend.beforeUpdateHook = null
        backend.events["rec-1"] =
            MobileCalendarEventRecord(
                id = "rec-1",
                calendarId = "cal-1",
                title = "Weekly",
                start = Instant.parse("2026-12-30T01:00:00Z"),
                end = Instant.parse("2026-12-30T02:00:00Z"),
                timezone = "Asia/Shanghai",
                rrule = "FREQ=WEEKLY;BYDAY=WE",
            )
        val unscoped =
            handler.handle(
                ownership(callId = "c-rec1", idempotencyKey = "idem-rec1"),
                JSONObject().put("action", "delete").put("event_id", "rec-1"),
            )
        assertEquals(409, unscoped.status)
        assertEquals("recurrence_scope_required", unscoped.body.getString("code"))
        val unsupportedSplit =
            handler.handle(
                ownership(callId = "c-rec2", idempotencyKey = "idem-rec2"),
                JSONObject()
                    .put("action", "delete")
                    .put("event_id", "rec-1")
                    .put("recurrence_scope", "this_only")
                    .put("instance_start", "2026-12-30T09:00:00+08:00"),
            )
        assertEquals(501, unsupportedSplit.status)
        assertEquals("unsupported_recurrence_scope", unsupportedSplit.body.getString("code"))
        assertTrue(backend.events.containsKey("rec-1"))

        val unsupportedFollowing =
            handler.handle(
                ownership(callId = "c-rec-fol", idempotencyKey = "idem-rec-fol"),
                JSONObject()
                    .put("action", "update")
                    .put("event_id", "rec-1")
                    .put("title", "Following")
                    .put("recurrence_scope", "following")
                    .put("instance_start", "2026-12-30T09:00:00+08:00"),
            )
        assertEquals(501, unsupportedFollowing.status)
        assertEquals("unsupported_recurrence_scope", unsupportedFollowing.body.getString("code"))
        assertEquals("Weekly", backend.events.getValue("rec-1").title)

        val updatedAll =
            handler.handle(
                ownership(callId = "c-rec-upd", idempotencyKey = "idem-rec-upd"),
                JSONObject()
                    .put("action", "update")
                    .put("event_id", "rec-1")
                    .put("title", "Weekly (All)")
                    .put("recurrence_scope", "all"),
            )
        assertEquals(200, updatedAll.status)
        assertEquals("all", updatedAll.body.getString("applied_scope"))
        assertEquals(CalendarRecurrenceScope.ALL_EVENTS, backend.seenUpdateScopes.last())

        val deletedAll =
            handler.handle(
                ownership(callId = "c-rec-del", idempotencyKey = "idem-rec-del"),
                JSONObject()
                    .put("action", "delete")
                    .put("event_id", "rec-1")
                    .put("recurrence_scope", "all"),
            )
        assertEquals(200, deletedAll.status)
        assertEquals("all", deletedAll.body.getString("applied_scope"))
        assertEquals(CalendarRecurrenceScope.ALL_EVENTS, backend.seenDeleteScopes.last())
        assertFalse(backend.events.containsKey("rec-1"))
    }

    @Test
    fun onceGrantAllowsExactlyOneCommitAcrossConcurrentDistinctKeysAndMapsErrors() {
        val backend = FakeCalendarBackend()
        val onceStore = grantStoreWith(duration = MobileGrantDuration.ONCE)
        val handler = PhoneCalendarTaskHandler(backend, onceStore, MobileGrantPolicyEngine(onceStore), wallClock = { nowMs })
        val createJson =
            JSONObject()
                .put("action", "create")
                .put("title", "Single Shot")
                .put("start", "2026-12-30T09:00:00+08:00")
                .put("end", "2026-12-30T10:00:00+08:00")
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 =
                pool.submit<LocalCalendarResponse> {
                    ready.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    handler.handle(ownership(callId = "once-1", idempotencyKey = "idem-once-1"), createJson)
                }
            val f2 =
                pool.submit<LocalCalendarResponse> {
                    ready.countDown()
                    start.await(5, TimeUnit.SECONDS)
                    handler.handle(ownership(callId = "once-2", idempotencyKey = "idem-once-2"), createJson)
                }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val statuses = listOf(f1.get(5, TimeUnit.SECONDS).status, f2.get(5, TimeUnit.SECONDS).status).sorted()
            assertEquals(listOf(200, 403), statuses)
            assertEquals(1, backend.events.size)
        } finally {
            pool.shutdownNow()
        }

        val errBackend = FakeCalendarBackend()
        val errStore = grantStoreWith()
        val errHandler = PhoneCalendarTaskHandler(errBackend, errStore, MobileGrantPolicyEngine(errStore), wallClock = { nowMs })
        errBackend.beforeCreateHook = { throw IllegalArgumentException("bad field") }
        val badArg = errHandler.handle(ownership(callId = "arg-1", idempotencyKey = "idem-arg-1"), createJson)
        assertEquals(400, badArg.status)
        assertEquals("invalid_request", badArg.body.getString("code"))
        errBackend.beforeCreateHook = null
        val retriedClean = errHandler.handle(ownership(callId = "arg-1", idempotencyKey = "idem-arg-1"), createJson)
        assertEquals(200, retriedClean.status)

        errBackend.failAfterCommitAttempt = UnsupportedOperationException("late unsupported")
        val lateUnsupported = errHandler.handle(ownership(callId = "unsup-1", idempotencyKey = "idem-unsup-1"), createJson)
        assertEquals(409, lateUnsupported.status)
        assertEquals("outcome_unknown", lateUnsupported.body.getString("code"))
    }

    @Test
    fun review87a15ad6OnceUpdateOnlyPostCommitIseRecurringQueryAndExplicitEventId() {
        // [H1] + [M3]: ONCE {UPDATE, DELETE}-only grant mutates by explicit event_id, consumes once, blocks second call & query lookup.
        val backend = FakeCalendarBackend()
        backend.calendars.add(MobileCalendarInfo("cal-2", 2L, "Other", "local", "local", writable = true))
        backend.events["evt-own"] =
            MobileCalendarEventRecord(
                id = "evt-own",
                calendarId = "cal-1",
                title = "Target",
                start = Instant.parse("2026-12-30T01:00:00Z"),
                end = Instant.parse("2026-12-30T02:00:00Z"),
                timezone = "Asia/Shanghai",
            )
        backend.events["evt-other"] =
            backend.events.getValue("evt-own").copy(id = "evt-other", calendarId = "cal-2")
        val onceStore =
            grantStoreWith(
                ops = setOf(MobileOperationType.UPDATE, MobileOperationType.DELETE),
                calendarIds = setOf("cal-1"),
                duration = MobileGrantDuration.ONCE,
                localCalendarMutationsGranted = true,
            )
        val onceHandler = PhoneCalendarTaskHandler(backend, onceStore, MobileGrantPolicyEngine(onceStore), wallClock = { nowMs })
        val byQueryDenied =
            onceHandler.handle(
                ownership(callId = "q-deny", idempotencyKey = "idem-q-deny"),
                JSONObject().put("action", "reschedule").put("query", "Target").put("new_start", "2026-12-30T10:00:00+08:00"),
            )
        assertEquals(403, byQueryDenied.status)
        val otherCalDenied =
            onceHandler.handle(
                ownership(callId = "cal-deny", idempotencyKey = "idem-cal-deny"),
                JSONObject()
                    .put("action", "reschedule")
                    .put("event_id", "evt-other")
                    .put("query", "No Leak")
                    .put("new_start", "2026-12-30T10:00:00+08:00"),
            )
        assertEquals(403, otherCalDenied.status)
        assertEquals("calendar_not_authorized", otherCalDenied.body.getString("code"))
        val firstMove =
            onceHandler.handle(
                ownership(callId = "once-upd-1", idempotencyKey = "idem-once-upd-1"),
                JSONObject().put("action", "reschedule").put("event_id", "evt-own").put("new_start", "2026-12-30T10:00:00+08:00"),
            )
        assertEquals(200, firstMove.status)
        assertFalse(onceStore.isGrantStillActive(subject, "grant-1", nowMs, localCalendarHandlerEnabled = true))
        val secondMove =
            onceHandler.handle(
                ownership(callId = "once-upd-2", idempotencyKey = "idem-once-upd-2"),
                JSONObject().put("action", "delete").put("event_id", "evt-own"),
            )
        assertEquals(403, secondMove.status)
        assertTrue(backend.events.containsKey("evt-own"))

        // Two separate per-calendar UPDATE grants (grant-a -> cal-1, grant-b -> cal-2): mutating cal-2 by event_id
        // without calendar_ids must succeed without dropping the second grant.
        val splitStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        splitStore.upsert(
            MobileCapabilityGrant(
                grantId = "grant-a",
                subject = subject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.UPDATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_000L,
                localCalendarMutationsGranted = true,
            ),
        )
        splitStore.upsert(
            MobileCapabilityGrant(
                grantId = "grant-b",
                subject = subject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.UPDATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-2"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_000L,
                localCalendarMutationsGranted = true,
            ),
        )
        val splitHandler = PhoneCalendarTaskHandler(backend, splitStore, MobileGrantPolicyEngine(splitStore), wallClock = { nowMs })
        val splitMove =
            splitHandler.handle(
                ownership(callId = "split-upd", idempotencyKey = "idem-split-upd"),
                JSONObject().put("action", "reschedule").put("event_id", "evt-other").put("new_start", "2026-12-30T11:00:00+08:00"),
            )
        assertEquals(200, splitMove.status)

        // [H2]: IllegalStateException AFTER onCommitted() must record outcome_unknown in durable ledger and block duplicate retry.
        val storage = InMemoryLocalCalendarReceiptStorage()
        val iseBackend = FakeCalendarBackend()
        val fullStore =
            grantStoreWith(
                ops = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                localCalendarMutationsGranted = true,
            )
        val iseHandler =
            PhoneCalendarTaskHandler(
                backend = iseBackend,
                grantStore = fullStore,
                policyEngine = MobileGrantPolicyEngine(fullStore),
                ledger = DurableLocalCalendarIdempotencyLedger(storage),
                wallClock = { nowMs },
            )
        iseBackend.failAfterOnCommitted = IllegalStateException("post-commit readback failed")
        val createJson =
            JSONObject()
                .put("action", "create")
                .put("title", "Once Post Commit")
                .put("start", "2026-12-30T09:00:00+08:00")
                .put("end", "2026-12-30T10:00:00+08:00")
        val postCommit = iseHandler.handle(ownership(callId = "pc-1", idempotencyKey = "idem-pc-1"), createJson)
        assertEquals(409, postCommit.status)
        assertEquals("outcome_unknown", postCommit.body.getString("code"))
        assertTrue(
            storage
                .readAll()
                .values
                .single()
                .contains("\"state\":\"unknown\""),
        )
        iseBackend.failAfterOnCommitted = null
        val retryBlocked = iseHandler.handle(ownership(callId = "pc-1", idempotencyKey = "idem-pc-1"), createJson)
        assertEquals(409, retryBlocked.status)
        assertEquals("outcome_unknown", retryBlocked.body.getString("code"))
        assertEquals(1, iseBackend.events.size)

        // [M2]: Multiple Instances rows for one recurring event deduplicate cleanly and resolve master series before conflict check.
        val master =
            MobileCalendarEventRecord(
                id = "rec-q",
                calendarId = "cal-1",
                title = "Standup",
                start = Instant.parse("2026-12-01T01:00:00Z"),
                end = Instant.parse("2026-12-01T01:30:00Z"),
                timezone = "Asia/Shanghai",
                rrule = "FREQ=DAILY",
            )
        iseBackend.events["rec-q"] = master
        iseBackend.queryOverride = { _, _, _, _ ->
            listOf(
                master.copy(start = Instant.parse("2026-12-30T01:00:00Z"), end = Instant.parse("2026-12-30T01:30:00Z")),
                master.copy(start = Instant.parse("2026-12-31T01:00:00Z"), end = Instant.parse("2026-12-31T01:30:00Z")),
                master.copy(start = Instant.parse("2027-01-01T01:00:00Z"), end = Instant.parse("2027-01-01T01:30:00Z")),
            )
        }
        val needScope =
            iseHandler.handle(
                ownership(callId = "rec-q-1", idempotencyKey = "idem-rec-q-1"),
                JSONObject().put("action", "update").put("query", "Standup").put("title", "Standup 2"),
            )
        assertEquals(409, needScope.status)
        assertEquals("recurrence_scope_required", needScope.body.getString("code"))
        val thisOnly =
            iseHandler.handle(
                ownership(callId = "rec-q-2", idempotencyKey = "idem-rec-q-2"),
                JSONObject()
                    .put("action", "update")
                    .put("query", "Standup")
                    .put("title", "Single")
                    .put("recurrence_scope", "this_only")
                    .put("instance_start", "2026-12-30T09:00:00+08:00"),
            )
        assertEquals(501, thisOnly.status)
        assertEquals("unsupported_recurrence_scope", thisOnly.body.getString("code"))
        val updatedAll =
            iseHandler.handle(
                ownership(callId = "rec-q-3", idempotencyKey = "idem-rec-q-3"),
                JSONObject()
                    .put("action", "update")
                    .put("query", "Standup")
                    .put("title", "Standup All")
                    .put("recurrence_scope", "all"),
            )
        assertEquals(200, updatedAll.status)
        assertEquals("Standup All", iseBackend.events.getValue("rec-q").title)

        // [L1]: Ledger full of unresolved unknown/in_flight rows fails closed without dropping entries.
        val fullStorage = InMemoryLocalCalendarReceiptStorage()
        val boundedLedger = DurableLocalCalendarIdempotencyLedger(fullStorage, maxEntries = 1)
        assertEquals(LocalCalendarClaimResult.Claimed, boundedLedger.claimOrGet("stuck-1", nowMs))
        val overflowHandler =
            PhoneCalendarTaskHandler(
                backend = iseBackend,
                grantStore = fullStore,
                policyEngine = MobileGrantPolicyEngine(fullStore),
                ledger = boundedLedger,
                wallClock = { nowMs },
            )
        val overflowRes = overflowHandler.handle(ownership(callId = "ov-1", idempotencyKey = "idem-ov-1"), createJson)
        assertEquals(500, overflowRes.status)
        assertEquals(1, fullStorage.readAll().size)
    }

    @Test
    fun inlineRequireConfirmationAndOnceGrantExactConsumption() =
        runBlocking {
            val backend = FakeCalendarBackend()
            backend.calendars.add(MobileCalendarInfo("cal-2", 2L, "Work", "sync@example", "com.google", writable = true))
            val createJson =
                JSONObject()
                    .put("action", "create")
                    .put("title", "Confirm Me")
                    .put("start", "2026-12-30T09:00:00+08:00")
                    .put("end", "2026-12-30T10:00:00+08:00")
                    .put("calendar_id", "cal-1")

            fun makeStore(
                ops: Set<MobileOperationType>,
                mode: MobileConfirmationMode,
                duration: MobileGrantDuration,
                calendarIds: Set<String> = setOf("cal-1"),
                localMutations: Boolean = true,
            ): MobileGrantStore =
                MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs }).apply {
                    upsert(
                        MobileCapabilityGrant(
                            grantId = "g-1",
                            subject = subject,
                            capability = MobileCapability.CALENDAR,
                            allowedOperations = ops,
                            dataScope = MobileDataScope(calendarIds = calendarIds, calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                            confirmationMode = mode,
                            duration = duration,
                            createdAtWallMs = nowMs - 1_000L,
                            localCalendarMutationsGranted = localMutations,
                        ),
                    )
                }

            // (1) ALWAYS_ASK create: approve executes ONCE in same request (no double prompt in beforeCommit).
            val prompts = AtomicInteger(0)
            val seenReviews = mutableListOf<LocalCalendarConfirmationRequest>()
            val alwaysStore =
                makeStore(
                    ops = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                    mode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                )
            var nextDecision = LocalCalendarConfirmationResult(approved = true)
            val fakeConfirmer =
                object : LocalCalendarConfirmer {
                    override suspend fun confirm(
                        request: LocalCalendarConfirmationRequest,
                        isCancelled: () -> Boolean,
                    ): LocalCalendarConfirmationResult {
                        prompts.incrementAndGet()
                        seenReviews.add(request)
                        return nextDecision
                    }
                }
            val askHandler =
                PhoneCalendarTaskHandler(
                    backend = backend,
                    grantStore = alwaysStore,
                    policyEngine = MobileGrantPolicyEngine(alwaysStore),
                    confirmer = fakeConfirmer,
                    wallClock = { nowMs },
                )
            val created = askHandler.handleSuspending(ownership(callId = "ask-1", idempotencyKey = "idem-ask-1"), createJson)
            assertEquals(200, created.status)
            assertEquals(1, prompts.get())
            assertTrue(
                seenReviews
                    .single()
                    .review.details
                    .contains("Confirm Me"),
            )
            assertEquals(1, backend.events.size)

            // (2) Cancel returns user_cancelled and writes nothing.
            nextDecision = LocalCalendarConfirmationResult(approved = false, reasonCode = "user_cancelled")
            val cancelled = askHandler.handleSuspending(ownership(callId = "ask-2", idempotencyKey = "idem-ask-2"), createJson)
            assertEquals(403, cancelled.status)
            assertEquals("user_cancelled", cancelled.body.getString("code"))
            assertEquals(1, backend.events.size)

            // (3) Multi-calendar ambiguity picker selects cal-2 inline in same request.
            val ambigStore =
                makeStore(
                    ops = setOf(MobileOperationType.CREATE),
                    mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    calendarIds = setOf("cal-1", "cal-2"),
                )
            val pickerConfirmer =
                object : LocalCalendarConfirmer {
                    override suspend fun confirm(
                        request: LocalCalendarConfirmationRequest,
                        isCancelled: () -> Boolean,
                    ): LocalCalendarConfirmationResult {
                        assertEquals(2, request.review.calendarTargets.size)
                        return LocalCalendarConfirmationResult(approved = true, selectedCalendarId = "cal-2")
                    }
                }
            val ambigHandler =
                PhoneCalendarTaskHandler(
                    backend = backend,
                    grantStore = ambigStore,
                    policyEngine = MobileGrantPolicyEngine(ambigStore),
                    confirmer = pickerConfirmer,
                    wallClock = { nowMs },
                )
            val picked =
                ambigHandler.handleSuspending(
                    ownership(callId = "pick-1", idempotencyKey = "idem-pick-1"),
                    JSONObject(createJson.toString()).apply { remove("calendar_id") },
                )
            assertEquals(200, picked.status)
            assertEquals("cal-2", picked.body.getJSONObject("event").getString("calendar_id"))

            // (4) Revoked while waiting writes nothing and returns authorization_revoked.
            val revokeConfirmer =
                object : LocalCalendarConfirmer {
                    override suspend fun confirm(
                        request: LocalCalendarConfirmationRequest,
                        isCancelled: () -> Boolean,
                    ): LocalCalendarConfirmationResult {
                        alwaysStore.revokeGrant(subject, "g-1", nowMs)
                        return LocalCalendarConfirmationResult(approved = true)
                    }
                }
            val revokeHandler =
                PhoneCalendarTaskHandler(
                    backend = backend,
                    grantStore = alwaysStore,
                    policyEngine = MobileGrantPolicyEngine(alwaysStore),
                    confirmer = revokeConfirmer,
                    wallClock = { nowMs },
                )
            val revokedRes = revokeHandler.handleSuspending(ownership(callId = "rev-1", idempotencyKey = "idem-rev-1"), createJson)
            assertEquals(403, revokedRes.status)
            assertEquals("authorization_revoked", revokedRes.body.getString("code"))
            assertEquals(2, backend.events.size)

            // (5) Background or missing host returns confirmation_unavailable without writing; timeout returns confirmation_timeout.
            val bgStore =
                makeStore(
                    ops = setOf(MobileOperationType.CREATE),
                    mode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                )
            val bgHandler =
                PhoneCalendarTaskHandler(
                    backend = backend,
                    grantStore = bgStore,
                    policyEngine = MobileGrantPolicyEngine(bgStore),
                    confirmer = null,
                    wallClock = { nowMs },
                )
            val noHost = bgHandler.handleSuspending(ownership(callId = "nh-1", idempotencyKey = "idem-nh-1"), createJson)
            assertEquals(403, noHost.status)
            assertEquals("confirmation_unavailable", noHost.body.getString("code"))

            val hubRes =
                LocalCalendarConfirmationHub.confirm(
                    LocalCalendarConfirmationRequest(
                        id = "hub-bg",
                        ownership = ownership(inForeground = false),
                        operation = MobileOperationType.CREATE,
                        action = "phone_calendar.create",
                        review = MobileActionReview("t", "d", nowMs + 1_000L),
                        requireConfirmation =
                            MobileGrantDecision.RequireConfirmation(
                                ConfirmationReason.USER_ALWAYS_ASK,
                                null,
                                "d",
                            ),
                    ),
                ) { false }
            assertFalse(hubRes.approved)
            assertEquals("confirmation_unavailable", hubRes.reasonCode)

            val slowConfirmer =
                object : LocalCalendarConfirmer {
                    override suspend fun confirm(
                        request: LocalCalendarConfirmationRequest,
                        isCancelled: () -> Boolean,
                    ): LocalCalendarConfirmationResult {
                        delay(500L)
                        return LocalCalendarConfirmationResult(approved = true)
                    }
                }
            val slowHandler =
                PhoneCalendarTaskHandler(
                    backend = backend,
                    grantStore = bgStore,
                    policyEngine = MobileGrantPolicyEngine(bgStore),
                    confirmer = slowConfirmer,
                    confirmationTimeoutMs = 50L,
                    wallClock = { nowMs },
                )
            val timedOut = slowHandler.handleSuspending(ownership(callId = "to-1", idempotencyKey = "idem-to-1"), createJson)
            assertEquals(409, timedOut.status)
            assertEquals("confirmation_timeout", timedOut.body.getString("code"))
            assertEquals(2, backend.events.size)

            // (6a) Standalone READ with ONCE grant consumes once cleanly; 2nd standalone read denied (403).
            val readOnceStore =
                makeStore(
                    ops = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                    mode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.ONCE,
                )
            val readOnceHandler =
                PhoneCalendarTaskHandler(backend, readOnceStore, MobileGrantPolicyEngine(readOnceStore), wallClock = { nowMs })
            val ro1 =
                readOnceHandler.handleSuspending(
                    ownership(callId = "ro-1", idempotencyKey = "idem-ro-1"),
                    JSONObject().put("action", "list_calendars"),
                )
            assertEquals(200, ro1.status)
            assertFalse(ro1.committed)
            assertTrue(ro1.onceConsumedBySelf)
            val ro2 =
                readOnceHandler.handleSuspending(
                    ownership(callId = "ro-2", idempotencyKey = "idem-ro-2"),
                    JSONObject().put("action", "list_calendars"),
                )
            assertEquals(403, ro2.status)
            assertFalse(ro2.committed)
            assertFalse(ro2.onceConsumedBySelf)

            // (6b) Query-based reschedule with ONCE {READ, UPDATE} + ALWAYS_ASK: READ prompts to authorize search
            // without burning ONCE, UPDATE prompts once on the concrete event, and ONCE is consumed once on commit.
            val writePrompts = AtomicInteger(0)
            val writeOnceStore =
                makeStore(
                    ops = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                    mode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.ONCE,
                )
            val writeOnceHandler =
                PhoneCalendarTaskHandler(
                    backend = backend,
                    grantStore = writeOnceStore,
                    policyEngine = MobileGrantPolicyEngine(writeOnceStore),
                    confirmer =
                        object : LocalCalendarConfirmer {
                            override suspend fun confirm(
                                request: LocalCalendarConfirmationRequest,
                                isCancelled: () -> Boolean,
                            ): LocalCalendarConfirmationResult {
                                writePrompts.incrementAndGet()
                                return LocalCalendarConfirmationResult(approved = true)
                            }
                        },
                    wallClock = { nowMs },
                )
            val moved =
                writeOnceHandler.handleSuspending(
                    ownership(callId = "wo-1", idempotencyKey = "idem-wo-1"),
                    JSONObject()
                        .put("action", "reschedule")
                        .put("query", "Confirm Me")
                        .put("new_start", "2026-12-30T10:00:00+08:00"),
                )
            assertEquals(200, moved.status)
            assertEquals(2, writePrompts.get())
            assertFalse(writeOnceStore.isGrantStillActive(subject, "g-1", nowMs, localCalendarHandlerEnabled = true))
            val movedAgain =
                writeOnceHandler.handleSuspending(
                    ownership(callId = "wo-2", idempotencyKey = "idem-wo-2"),
                    JSONObject()
                        .put("action", "reschedule")
                        .put("query", "Confirm Me")
                        .put("new_start", "2026-12-30T11:00:00+08:00"),
                )
            assertEquals(403, movedAgain.status)

            // (7) READ = USER_ALWAYS_ASK + UPDATE = AUTO_IN_SCOPE: cancelling READ prevents queryEvents & candidate leak.
            backend.events["dup-1"] =
                backend.events.values
                    .first()
                    .copy(id = "dup-1", calendarId = "cal-1", title = "Secret Meet 1")
            backend.events["dup-2"] =
                backend.events.values
                    .first()
                    .copy(id = "dup-2", calendarId = "cal-1", title = "Secret Meet 2")
            val readAskStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
            readAskStore.upsert(
                MobileCapabilityGrant(
                    grantId = "g-read-ask",
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    operationConfirmationOverrides = mapOf(MobileOperationType.READ to MobileConfirmationMode.ALWAYS_ASK),
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = nowMs - 1_000L,
                    localCalendarMutationsGranted = true,
                ),
            )
            val queriesBefore = backend.queryCalls
            val readAskHandler =
                PhoneCalendarTaskHandler(
                    backend = backend,
                    grantStore = readAskStore,
                    policyEngine = MobileGrantPolicyEngine(readAskStore),
                    confirmer =
                        object : LocalCalendarConfirmer {
                            override suspend fun confirm(
                                request: LocalCalendarConfirmationRequest,
                                isCancelled: () -> Boolean,
                            ): LocalCalendarConfirmationResult {
                                assertEquals(MobileOperationType.READ, request.operation)
                                return LocalCalendarConfirmationResult(approved = false, reasonCode = "user_cancelled")
                            }
                        },
                    wallClock = { nowMs },
                )
            val noLeak =
                readAskHandler.handleSuspending(
                    ownership(callId = "nl-1", idempotencyKey = "idem-nl-1"),
                    JSONObject()
                        .put("action", "reschedule")
                        .put("query", "Secret Meet")
                        .put("new_start", "2026-12-30T12:00:00+08:00"),
                )
            assertEquals(403, noLeak.status)
            assertEquals("user_cancelled", noLeak.body.getString("code"))
            assertFalse(noLeak.body.has("candidates"))
            assertEquals(queriesBefore, backend.queryCalls)
        }

    @Test
    fun unifiedConfirmationSummaryAndSameBotSessionIsolation() =
        runBlocking {
            val personal = MobileCalendarInfo("cal-1", 1L, "个人日历", "local", "local", writable = true, primary = true)
            val work = MobileCalendarInfo("cal-2", 2L, "工作日历", "sync@example", "com.google", writable = true)
            val allCals = listOf(personal, work)
            val baseEvent =
                MobileCalendarEventRecord(
                    id = "ev-1",
                    calendarId = "cal-1",
                    title = "周会",
                    start = Instant.parse("2026-12-30T01:00:00Z"),
                    end = Instant.parse("2026-12-30T02:00:00Z"),
                    allDay = false,
                    notes = "旧备注",
                    location = "A座301",
                    timezone = "Asia/Shanghai",
                    rrule = "FREQ=WEEKLY;BYDAY=WE",
                    reminderMinutes = listOf(15),
                )
            val own = ownership(sessionId = "sess-alpha", callId = "call-99")

            // Location-only change
            val locSummary =
                buildCalendarConfirmationSummary(
                    LocalCalendarDiffSpec(
                        action = "update",
                        ownership = own,
                        existing = baseEvent,
                        location = "B座502",
                        sourceCalendar = personal,
                        allWritableCalendars = allCals,
                    ),
                )
            assertTrue(locSummary.contains("sess-alpha"))
            assertTrue(locSummary.contains("地点：A座301 → B座502"))
            assertFalse(locSummary.contains("cal-1"))

            // Notes-only change + all-day toggle + timezone change + recurrence rule & scope in plain Chinese
            val richSummary =
                buildCalendarConfirmationSummary(
                    LocalCalendarDiffSpec(
                        action = "update",
                        ownership = own,
                        existing = baseEvent,
                        notes = "新议程",
                        allDay = true,
                        explicitTimezoneChange = ZoneId.of("UTC"),
                        rrule = "FREQ=DAILY;INTERVAL=2;COUNT=5",
                        recurrenceScope = LocalCalendarRecurrenceScope.ALL,
                        sourceCalendar = personal,
                        allWritableCalendars = allCals,
                    ),
                )
            assertTrue(richSummary.contains("备注：旧备注 → 新议程"))
            assertTrue(richSummary.contains("全天：否 → 是"))
            assertTrue(richSummary.contains("时区：Asia/Shanghai → UTC"))
            assertTrue(richSummary.contains("每周，周三 → 每 2 天，共 5 次"))
            assertFalse(richSummary.contains("FREQ="))
            assertTrue(richSummary.contains("适用范围：整个重复系列"))

            // Calendar move shows source display name -> destination display name + sync consequence (no raw IDs)
            val moveSummary =
                buildCalendarConfirmationSummary(
                    LocalCalendarDiffSpec(
                        action = "update",
                        ownership = own,
                        existing = baseEvent,
                        sourceCalendar = personal,
                        destinationCalendar = work,
                        allWritableCalendars = allCals,
                    ),
                )
            assertTrue(moveSummary.contains("日历："))
            assertTrue(moveSummary.contains("个人日历"))
            assertTrue(moveSummary.contains("→"))
            assertTrue(moveSummary.contains("工作日历"))
            assertTrue(moveSummary.contains("同步"))
            assertFalse(moveSummary.contains("cal-1"))
            assertFalse(moveSummary.contains("cal-2"))

            // Clearing reminders explicitly displays 取消提醒
            val clearRemSummary =
                buildCalendarConfirmationSummary(
                    LocalCalendarDiffSpec(
                        action = "reschedule",
                        ownership = own,
                        existing = baseEvent,
                        reminderMinutes = emptyList(),
                        sourceCalendar = personal,
                        allWritableCalendars = allCals,
                    ),
                )
            assertTrue(clearRemSummary.contains("提前 15 分钟提醒 → 取消提醒"))

            // Same-Bot different session must refuse confirmation with confirmation_unavailable.
            var activeSession = "sess-other"
            val reg =
                LocalCalendarConfirmationHub.registerHost(
                    accountIdentity = subject.accountIdentity,
                    profile = subject.botProfile,
                    isActive = { true },
                    activeSessionIdProvider = { activeSession },
                ) { _, _ -> LocalCalendarConfirmationResult(approved = true) }
            try {
                val prompt =
                    LocalCalendarConfirmationRequest(
                        id = "req-sess-mismatch",
                        ownership = own,
                        operation = MobileOperationType.UPDATE,
                        action = "phone_calendar.update",
                        review = MobileActionReview("修改日程", locSummary, nowMs + 10_000L),
                        requireConfirmation =
                            MobileGrantDecision.RequireConfirmation(
                                ConfirmationReason.USER_ALWAYS_ASK,
                                null,
                                locSummary,
                            ),
                    )
                val mismatched = LocalCalendarConfirmationHub.confirm(prompt) { false }
                assertFalse(mismatched.approved)
                assertEquals("confirmation_unavailable", mismatched.reasonCode)

                activeSession = "sess-alpha"
                val matched = LocalCalendarConfirmationHub.confirm(prompt) { false }
                assertTrue(matched.approved)
            } finally {
                reg.close()
            }
        }

    @Test
    fun durableLedgerSurvivesRestartMultiClientBackgroundingAndPruningWithoutPii() {
        val storage = InMemoryLocalCalendarReceiptStorage()
        val backend = FakeCalendarBackend()
        val store = grantStoreWith(allowBackground = false)
        val createJson =
            JSONObject()
                .put("action", "create")
                .put("title", "Restart Event")
                .put("notes", "secret notes")
                .put("location", "room 42")
                .put("start", "2026-12-30T09:00:00+08:00")
                .put("end", "2026-12-30T10:00:00+08:00")

        val handler1 =
            PhoneCalendarTaskHandler(
                backend = backend,
                grantStore = store,
                policyEngine = MobileGrantPolicyEngine(store),
                ledger = DurableLocalCalendarIdempotencyLedger(storage),
                wallClock = { nowMs },
            )
        val first = handler1.handle(ownership(callId = "r-1", idempotencyKey = "idem-r-1"), createJson)
        assertEquals(200, first.status)
        assertEquals(1, backend.events.size)

        val persistedText = storage.readAll().values.joinToString("\n")
        assertFalse(persistedText.contains("Restart Event"))
        assertFalse(persistedText.contains("secret notes"))
        assertFalse(persistedText.contains("room 42"))

        // Simulate process restart / second client reconciling over the same durable storage.
        val handler2 =
            PhoneCalendarTaskHandler(
                backend = backend,
                grantStore = store,
                policyEngine = MobileGrantPolicyEngine(store),
                ledger = DurableLocalCalendarIdempotencyLedger(storage),
                wallClock = { nowMs + 5_000L },
            )
        val replay = handler2.handle(ownership(callId = "r-1", idempotencyKey = "idem-r-1"), createJson)
        assertEquals(200, replay.status)
        assertTrue(replay.body.getBoolean("replayed"))
        assertEquals(LocalCalendarBridgeProtocol.CHANNEL, replay.body.getString("channel"))
        assertEquals(LocalCalendarBridgeProtocol.REMINDER_OWNER, replay.body.getString("reminder_owner"))
        assertEquals(first.body.getJSONObject("event").getString("id"), replay.body.getString("event_id"))
        assertEquals(1, backend.events.size)

        // Pre-existing in_flight row left across restart fails closed as outcome_unknown.
        val inFlightLedger = DurableLocalCalendarIdempotencyLedger(storage)
        val crashOwner = ownership(callId = "r-crash", idempotencyKey = "idem-crash")
        assertEquals(LocalCalendarClaimResult.Claimed, inFlightLedger.claimOrGet(crashOwner.scopedIdempotencyKey(), nowMs))
        val afterCrash = handler2.handle(crashOwner, createJson)
        assertEquals(409, afterCrash.status)
        assertEquals("outcome_unknown", afterCrash.body.getString("code"))
        assertTrue(afterCrash.body.getBoolean("outcome_unknown"))
        assertFalse(afterCrash.body.getBoolean("retry_safe"))
        assertEquals(1, backend.events.size)

        // Corrupt JSON row fails closed as outcome_unknown.
        val corruptOwner = ownership(callId = "r-bad", idempotencyKey = "idem-bad")
        val corruptLedger = DurableLocalCalendarIdempotencyLedger(storage)
        val keysBeforeCorrupt = storage.readAll().keys
        assertEquals(LocalCalendarClaimResult.Claimed, corruptLedger.claimOrGet(corruptOwner.scopedIdempotencyKey(), nowMs))
        val corruptKey = (storage.readAll().keys - keysBeforeCorrupt).single()
        storage.writeEntry(corruptKey, "{not-json")
        val corruptRes = handler2.handle(corruptOwner, createJson)
        assertEquals(409, corruptRes.status)
        assertEquals("outcome_unknown", corruptRes.body.getString("code"))

        // Backgrounded execution denied when allowBackground = false, allowed when allowBackground = true.
        val bgDenied = handler2.handle(ownership(callId = "r-bg1", idempotencyKey = "idem-bg1", inForeground = false), createJson)
        assertEquals(403, bgDenied.status)
        assertEquals("authorization_required", bgDenied.body.getString("code"))
        assertEquals(1, backend.events.size)

        val bgStore = grantStoreWith(allowBackground = true)
        val bgHandler =
            PhoneCalendarTaskHandler(
                backend = backend,
                grantStore = bgStore,
                policyEngine = MobileGrantPolicyEngine(bgStore),
                ledger = DurableLocalCalendarIdempotencyLedger(storage),
                wallClock = { nowMs },
            )
        val bgAllowed = bgHandler.handle(ownership(callId = "r-bg2", idempotencyKey = "idem-bg2", inForeground = false), createJson)
        assertEquals(200, bgAllowed.status)
        assertEquals(2, backend.events.size)

        // Storage write failure refuses mutation before dispatch.
        val failStorage =
            object : LocalCalendarReceiptStorage {
                override fun readAll(): Map<String, String> = emptyMap()

                override fun writeEntry(
                    key: String,
                    value: String?,
                ): Boolean = false
            }
        val failHandler =
            PhoneCalendarTaskHandler(
                backend = backend,
                grantStore = bgStore,
                policyEngine = MobileGrantPolicyEngine(bgStore),
                ledger = DurableLocalCalendarIdempotencyLedger(failStorage),
                wallClock = { nowMs },
            )
        val failRes = failHandler.handle(ownership(callId = "r-fail", idempotencyKey = "idem-fail"), createJson)
        assertEquals(500, failRes.status)
        assertEquals("bridge_error", failRes.body.getString("code"))
        assertEquals(2, backend.events.size)

        // Pruning evicts oldest completed entries while keeping in_flight/unknown rows.
        val pruneStorage = InMemoryLocalCalendarReceiptStorage()
        val pruneLedger = DurableLocalCalendarIdempotencyLedger(pruneStorage, maxEntries = 2)
        assertEquals(LocalCalendarClaimResult.Claimed, pruneLedger.claimOrGet("k-unknown", 1L))
        pruneLedger.recordUnknown("k-unknown", "outcome_unknown", "uncertain", 1L)
        assertEquals(LocalCalendarClaimResult.Claimed, pruneLedger.claimOrGet("k-done-old", 2L))
        pruneLedger.complete("k-done-old", LocalCalendarResponse(200, JSONObject().put("created", true)), 2L)
        assertEquals(LocalCalendarClaimResult.Claimed, pruneLedger.claimOrGet("k-done-new", 3L))
        pruneLedger.complete("k-done-new", LocalCalendarResponse(200, JSONObject().put("created", true)), 3L)
        assertEquals(2, pruneStorage.readAll().size)
        assertTrue(pruneLedger.claimOrGet("k-unknown", 4L) is LocalCalendarClaimResult.PreviousUnknown)
        assertEquals(LocalCalendarClaimResult.Claimed, pruneLedger.claimOrGet("k-done-old", 4L))
    }

    @Test
    fun onceReadAndPreConsumeRevokeSetOnceConsumedBySelfAccurately() =
        runBlocking {
            val backend = FakeCalendarBackend()
            val event =
                MobileCalendarEventRecord(
                    id = "evt-tmr",
                    calendarId = "cal-1",
                    title = "明天晨会",
                    start = Instant.parse("2026-12-30T01:00:00Z"),
                    end = Instant.parse("2026-12-30T02:00:00Z"),
                    timezone = "Asia/Shanghai",
                )
            backend.events[event.id] = event
            val listJson =
                JSONObject()
                    .put("action", "list")
                    .put("start", "2026-12-30T00:00:00+08:00")
                    .put("end", "2026-12-31T00:00:00+08:00")
            val findJson =
                JSONObject()
                    .put("action", "find")
                    .put("query", "晨会")
                    .put("start", "2026-12-30T00:00:00+08:00")
                    .put("end", "2026-12-31T00:00:00+08:00")

            // 1. ONCE list -> committed=false, onceConsumedBySelf=true.
            val onceListStore =
                grantStoreWith(
                    ops = setOf(MobileOperationType.READ),
                    duration = MobileGrantDuration.ONCE,
                )
            val onceListHandler =
                PhoneCalendarTaskHandler(backend, onceListStore, MobileGrantPolicyEngine(onceListStore), wallClock = { nowMs })
            val listRes = onceListHandler.handleSuspending(ownership(callId = "ol-1", idempotencyKey = "idem-ol-1"), listJson)
            assertEquals(200, listRes.status)
            assertFalse(listRes.committed)
            assertTrue(listRes.onceConsumedBySelf)
            assertEquals(1, listRes.body.getInt("count"))

            // 2. ONCE find -> committed=false, onceConsumedBySelf=true.
            val onceFindStore =
                grantStoreWith(
                    ops = setOf(MobileOperationType.READ),
                    duration = MobileGrantDuration.ONCE,
                )
            val onceFindHandler =
                PhoneCalendarTaskHandler(backend, onceFindStore, MobileGrantPolicyEngine(onceFindStore), wallClock = { nowMs })
            val findRes = onceFindHandler.handleSuspending(ownership(callId = "of-1", idempotencyKey = "idem-of-1"), findJson)
            assertEquals(200, findRes.status)
            assertFalse(findRes.committed)
            assertTrue(findRes.onceConsumedBySelf)
            assertEquals(1, findRes.body.getInt("count"))

            // 3. Persistent list -> committed=false, onceConsumedBySelf=false.
            val persistStore =
                grantStoreWith(
                    ops = setOf(MobileOperationType.READ),
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                )
            val persistHandler =
                PhoneCalendarTaskHandler(backend, persistStore, MobileGrantPolicyEngine(persistStore), wallClock = { nowMs })
            val persistRes = persistHandler.handleSuspending(ownership(callId = "pl-1", idempotencyKey = "idem-pl-1"), listJson)
            assertEquals(200, persistRes.status)
            assertFalse(persistRes.committed)
            assertFalse(persistRes.onceConsumedBySelf)

            // 4. Explicit user revoke BEFORE consumeOnceIfNeeded -> committed=false, onceConsumedBySelf=false.
            val revokedMidReadStore =
                grantStoreWith(
                    ops = setOf(MobileOperationType.READ),
                    duration = MobileGrantDuration.ONCE,
                )
            backend.queryOverride = { _, _, _, _ ->
                revokedMidReadStore.revokeCapability(subject, MobileCapability.CALENDAR, nowMs)
                listOf(event)
            }
            try {
                val revokedMidReadHandler =
                    PhoneCalendarTaskHandler(
                        backend,
                        revokedMidReadStore,
                        MobileGrantPolicyEngine(revokedMidReadStore),
                        wallClock = { nowMs },
                    )
                val revokedRes =
                    revokedMidReadHandler.handleSuspending(ownership(callId = "rv-1", idempotencyKey = "idem-rv-1"), listJson)
                assertEquals(403, revokedRes.status)
                assertEquals("authorization_revoked", revokedRes.body.getString("code"))
                assertFalse(revokedRes.committed)
                assertFalse(revokedRes.onceConsumedBySelf)
            } finally {
                backend.queryOverride = null
            }

            // 5. ONCE create -> committed=true, onceConsumedBySelf=true.
            val onceCreateStore =
                grantStoreWith(
                    ops = setOf(MobileOperationType.CREATE),
                    duration = MobileGrantDuration.ONCE,
                )
            val onceCreateHandler =
                PhoneCalendarTaskHandler(backend, onceCreateStore, MobileGrantPolicyEngine(onceCreateStore), wallClock = { nowMs })
            val createRes =
                onceCreateHandler.handleSuspending(
                    ownership(callId = "oc-1", idempotencyKey = "idem-oc-1"),
                    JSONObject()
                        .put("action", "create")
                        .put("title", "新会议")
                        .put("start", "2026-12-30T10:00:00+08:00")
                        .put("end", "2026-12-30T11:00:00+08:00")
                        .put("calendar_id", "cal-1"),
                )
            assertEquals(200, createRes.status)
            assertTrue(createRes.committed)
            assertTrue(createRes.onceConsumedBySelf)
        }

    @Test
    fun reschedulePreservesRawRemindersAndPreCommitDetectsAllFieldConflicts() =
        runBlocking {
            val baseEvent =
                MobileCalendarEventRecord(
                    id = "evt-c1",
                    calendarId = "cal-1",
                    title = "周会",
                    start = Instant.parse("2026-12-30T01:00:00Z"),
                    end = Instant.parse("2026-12-30T02:00:00Z"),
                    notes = "orig-notes",
                    location = "Room A",
                    timezone = "Asia/Shanghai",
                    reminderMinutes = listOf(15),
                    rawAlertReminderMinutes = listOf(-1, 15),
                )

            fun setup(onConfirm: (MobileCalendarEventRecord) -> Unit): Pair<FakeCalendarBackend, PhoneCalendarTaskHandler> {
                val backend = FakeCalendarBackend()
                backend.events[baseEvent.id] = baseEvent
                backend.rawReminders[baseEvent.id] = mutableListOf(1 to -1, 1 to 15)
                val store =
                    grantStoreWith(
                        ops = setOf(MobileOperationType.READ, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                        localCalendarMutationsGranted = true,
                    )
                val grant = store.activeGrantsFor(subject, nowMs).single()
                store.upsert(grant.copy(confirmationMode = MobileConfirmationMode.ALWAYS_ASK))
                val handler =
                    PhoneCalendarTaskHandler(
                        backend = backend,
                        grantStore = store,
                        policyEngine = MobileGrantPolicyEngine(store),
                        confirmer =
                            object : LocalCalendarConfirmer {
                                override suspend fun confirm(
                                    request: LocalCalendarConfirmationRequest,
                                    isCancelled: () -> Boolean,
                                ): LocalCalendarConfirmationResult {
                                    onConfirm(checkNotNull(backend.events[baseEvent.id]))
                                    return LocalCalendarConfirmationResult(approved = true)
                                }
                            },
                        wallClock = { nowMs },
                    )
                return backend to handler
            }

            // 1. Pure reschedule passes reminderMinutes=null, preserves -1 default + existing 15 + user-added 30.
            var b1Ref: FakeCalendarBackend? = null
            val (b1, h1) =
                setup { current ->
                    val b = checkNotNull(b1Ref)
                    val nextRaw = listOf(-1, 15, 30)
                    b.rawReminders[current.id] = nextRaw.map { alertMethod to it }.toMutableList()
                    b.events[current.id] =
                        current.copy(
                            reminderMinutes = normalizeAlertReminderMinutes(nextRaw),
                            rawAlertReminderMinutes = nextRaw,
                        )
                }
            b1Ref = b1
            val pureRes =
                h1.handleSuspending(
                    ownership(callId = "pr-1", idempotencyKey = "idem-pr-1"),
                    JSONObject()
                        .put("action", "reschedule")
                        .put("event_id", baseEvent.id)
                        .put("new_start", "2026-12-30T10:00:00+08:00"),
                )
            assertEquals(200, pureRes.status)
            assertNull(b1.seenUpdateInputs.single().reminderMinutes)
            val ops =
                buildCalendarUpdateOperations(
                    input = b1.seenUpdateInputs.single(),
                    existing = baseEvent,
                    eventId = 1L,
                    fallbackZone = ZoneId.of("Asia/Shanghai"),
                )
            assertTrue(ops.none { it is CalendarBatchOperation.DeleteAlertReminders })
            assertTrue(ops.none { it is CalendarBatchOperation.InsertAlertReminder })
            assertEquals(listOf(-1, 15, 30), b1.events[baseEvent.id]?.rawAlertReminderMinutes)
            val prevReminders =
                pureRes.body.getJSONArray("previous_reminder_minutes").let { arr ->
                    List(arr.length()) { arr.getInt(it) }
                }
            assertEquals(listOf(15), prevReminders)
            assertEquals(2, pureRes.body.getJSONArray("active_alert_times").length())

            // 2. Explicit reminder_minutes update rejects extra duplicate offset or default -1 added during confirmation.
            for ((idx, extraRow) in listOf(15, -1).withIndex()) {
                var beRef: FakeCalendarBackend? = null
                val (be, he) =
                    setup { current ->
                        val b = checkNotNull(beRef)
                        val nextRaw = listOf(-1, 15, extraRow).sorted()
                        b.rawReminders[current.id] = nextRaw.map { alertMethod to it }.toMutableList()
                        b.events[current.id] =
                            current.copy(
                                reminderMinutes = normalizeAlertReminderMinutes(nextRaw),
                                rawAlertReminderMinutes = nextRaw,
                            )
                    }
                beRef = be
                val conflictRes =
                    he.handleSuspending(
                        ownership(callId = "rc-$idx", idempotencyKey = "idem-rc-$idx"),
                        JSONObject()
                            .put("action", "update")
                            .put("event_id", baseEvent.id)
                            .put("reminder_minutes", JSONArray(listOf(30))),
                    )
                assertEquals(409, conflictRes.status)
                assertEquals("event_conflict", conflictRes.body.getString("code"))
                assertTrue(be.seenUpdateInputs.isEmpty())
            }

            // 3. Title edit during confirmation conflicts on reschedule, update, and delete.
            val titleCases =
                listOf(
                    JSONObject()
                        .put("action", "reschedule")
                        .put("event_id", baseEvent.id)
                        .put("new_start", "2026-12-30T10:00:00+08:00"),
                    JSONObject().put("action", "update").put("event_id", baseEvent.id).put("location", "Room B"),
                    JSONObject().put("action", "delete").put("event_id", baseEvent.id),
                )
            for ((idx, req) in titleCases.withIndex()) {
                var backendRef: FakeCalendarBackend? = null
                val (bt, ht) =
                    setup { current ->
                        checkNotNull(backendRef).events[baseEvent.id] = current.copy(title = "用户改名")
                    }
                backendRef = bt
                val conflictRes = ht.handleSuspending(ownership(callId = "tc-$idx", idempotencyKey = "idem-tc-$idx"), req)
                assertEquals(409, conflictRes.status)
                assertEquals("event_conflict", conflictRes.body.getString("code"))
                assertTrue(bt.events.containsKey(baseEvent.id))
                assertTrue(bt.seenUpdateInputs.isEmpty())
            }

            // 4. Notes/location edits conflict when overwritten on update or on delete.
            val fieldCases =
                listOf(
                    Triple(
                        JSONObject().put("action", "update").put("event_id", baseEvent.id).put("notes", "new-notes"),
                        { ev: MobileCalendarEventRecord -> ev.copy(notes = "user-notes") },
                        "update-notes",
                    ),
                    Triple(
                        JSONObject().put("action", "update").put("event_id", baseEvent.id).put("location", "Room B"),
                        { ev: MobileCalendarEventRecord -> ev.copy(location = "Room User") },
                        "update-loc",
                    ),
                    Triple(
                        JSONObject().put("action", "delete").put("event_id", baseEvent.id),
                        { ev: MobileCalendarEventRecord -> ev.copy(notes = "user-notes") },
                        "delete-notes",
                    ),
                    Triple(
                        JSONObject().put("action", "delete").put("event_id", baseEvent.id),
                        { ev: MobileCalendarEventRecord -> ev.copy(location = "Room User") },
                        "delete-loc",
                    ),
                    Triple(
                        JSONObject().put("action", "delete").put("event_id", baseEvent.id),
                        { ev: MobileCalendarEventRecord ->
                            ev.copy(rawAlertReminderMinutes = listOf(-1, 15, 45), reminderMinutes = listOf(15, 45))
                        },
                        "delete-rem",
                    ),
                )
            for ((req, mutate, tag) in fieldCases) {
                var backendRef: FakeCalendarBackend? = null
                val (bf, hf) =
                    setup { current ->
                        checkNotNull(backendRef).events[baseEvent.id] = mutate(current)
                    }
                backendRef = bf
                val conflictRes = hf.handleSuspending(ownership(callId = tag, idempotencyKey = "idem-$tag"), req)
                assertEquals(409, conflictRes.status)
                assertEquals("event_conflict", conflictRes.body.getString("code"))
                assertTrue(bf.events.containsKey(baseEvent.id))
                assertTrue(bf.seenUpdateInputs.isEmpty())
            }
        }

    @Test
    fun bridgeNormalizesZeroOffsetReportsPlannedAndRemovedSchedulesAndListsAllowedParamsWithoutEchoing() {
        val backend = FakeCalendarBackend()
        val store =
            grantStoreWith(
                ops = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                calendarIds = setOf("cal-1"),
                localCalendarMutationsGranted = true,
            )
        val storage = InMemoryLocalCalendarReceiptStorage()
        val handler =
            PhoneCalendarTaskHandler(
                backend = backend,
                grantStore = store,
                policyEngine = MobileGrantPolicyEngine(store),
                ledger = DurableLocalCalendarIdempotencyLedger(storage),
                wallClock = { nowMs },
            )

        // Zero offset -> "UTC" (never "Z"), non-integer offset -> "+05:30", explicit IANA -> "Asia/Kolkata".
        val utcCreate =
            handler.handle(
                ownership(callId = "tz-utc", idempotencyKey = "idem-tz-utc"),
                JSONObject()
                    .put("action", "create")
                    .put("calendar_id", "cal-1")
                    .put("title", "学习")
                    .put("start", "2027-01-01T14:30:00Z")
                    .put("end", "2027-01-01T16:30:00Z")
                    .put("reminder_minutes", JSONArray(listOf(15))),
            )
        assertEquals(200, utcCreate.status)
        assertEquals("UTC", utcCreate.body.getJSONObject("event").getString("timezone"))
        assertEquals(listOf("2027-01-01T14:15:00Z"), utcCreate.body.getJSONArray("planned_alert_times").toList())
        assertEquals(listOf("2027-01-01T14:15:00Z"), utcCreate.body.getJSONArray("active_alert_times").toList())
        assertEquals("scheduled_in_calendar_db", utcCreate.body.getString("delivery_status"))

        // Post-restart durable idempotent replay preserves planned_alert_times & delivery_status identically.
        val restartedHandler =
            PhoneCalendarTaskHandler(
                backend = backend,
                grantStore = store,
                policyEngine = MobileGrantPolicyEngine(store),
                ledger = DurableLocalCalendarIdempotencyLedger(storage),
                wallClock = { nowMs },
            )
        val utcReplay =
            restartedHandler.handle(
                ownership(callId = "tz-utc", idempotencyKey = "idem-tz-utc"),
                JSONObject()
                    .put("action", "create")
                    .put("calendar_id", "cal-1")
                    .put("title", "学习")
                    .put("start", "2027-01-01T14:30:00Z")
                    .put("end", "2027-01-01T16:30:00Z")
                    .put("reminder_minutes", JSONArray(listOf(15))),
            )
        assertEquals(200, utcReplay.status)
        assertTrue(utcReplay.body.getBoolean("replayed"))
        assertEquals(listOf("2027-01-01T14:15:00Z"), utcReplay.body.getJSONArray("planned_alert_times").toList())
        assertEquals("scheduled_in_calendar_db", utcReplay.body.getString("delivery_status"))

        val eventId = utcCreate.body.getJSONObject("event").getString("id")
        val listed =
            handler.handle(
                ownership(callId = "tz-list", idempotencyKey = "idem-tz-list"),
                JSONObject()
                    .put("action", "list")
                    .put("start", "2027-01-01T00:00:00Z")
                    .put("end", "2027-01-02T00:00:00Z"),
            )
        assertEquals(200, listed.status)
        val listedEvent = listed.body.getJSONArray("events").getJSONObject(0)
        assertEquals("UTC", listedEvent.getString("timezone"))
        assertEquals(listOf("2027-01-01T14:15:00Z"), listedEvent.getJSONArray("planned_alert_times").toList())

        val moved =
            handler.handle(
                ownership(callId = "tz-move", idempotencyKey = "idem-tz-move"),
                JSONObject()
                    .put("action", "reschedule")
                    .put("event_id", eventId)
                    .put("new_start", "2027-01-01T15:30:00Z"),
            )
        assertEquals(200, moved.status)
        assertEquals(listOf("2027-01-01T14:15:00Z"), moved.body.getJSONArray("removed_alert_times").toList())
        assertEquals(listOf("2027-01-01T14:15:00Z"), moved.body.getJSONArray("silenced_alert_times").toList())
        assertEquals(listOf("2027-01-01T15:15:00Z"), moved.body.getJSONArray("planned_alert_times").toList())
        assertEquals("scheduled_in_calendar_db", moved.body.getString("delivery_status"))

        val updated =
            handler.handle(
                ownership(callId = "tz-upd", idempotencyKey = "idem-tz-upd"),
                JSONObject()
                    .put("action", "update")
                    .put("event_id", eventId)
                    .put("reminder_minutes", JSONArray(listOf(30))),
            )
        assertEquals(200, updated.status)
        assertEquals(listOf("2027-01-01T15:15:00Z"), updated.body.getJSONArray("removed_alert_times").toList())
        assertEquals(listOf("2027-01-01T15:15:00Z"), updated.body.getJSONArray("silenced_alert_times").toList())
        assertEquals(listOf("2027-01-01T15:00:00Z"), updated.body.getJSONArray("planned_alert_times").toList())
        assertEquals("scheduled_in_calendar_db", updated.body.getString("delivery_status"))

        val deleted =
            handler.handle(
                ownership(callId = "tz-del", idempotencyKey = "idem-tz-del"),
                JSONObject().put("action", "delete").put("event_id", eventId),
            )
        assertEquals(200, deleted.status)
        assertEquals(emptyList<String>(), deleted.body.getJSONArray("planned_alert_times").toList())
        assertEquals(listOf("2027-01-01T15:00:00Z"), deleted.body.getJSONArray("removed_alert_times").toList())
        assertEquals("removed_from_calendar_db", deleted.body.getString("delivery_status"))
        val deletedReplay =
            restartedHandler.handle(
                ownership(callId = "tz-del", idempotencyKey = "idem-tz-del"),
                JSONObject().put("action", "delete").put("event_id", eventId),
            )
        assertEquals(200, deletedReplay.status)
        assertTrue(deletedReplay.body.getBoolean("replayed"))
        assertEquals(listOf("2027-01-01T15:00:00Z"), deletedReplay.body.getJSONArray("removed_alert_times").toList())
        assertEquals("removed_from_calendar_db", deletedReplay.body.getString("delivery_status"))

        val offsetCreate =
            handler.handle(
                ownership(callId = "tz-off", idempotencyKey = "idem-tz-off"),
                JSONObject()
                    .put("action", "create")
                    .put("calendar_id", "cal-1")
                    .put("title", "Half-hour offset")
                    .put("start", "2027-01-02T10:00:00+05:30")
                    .put("end", "2027-01-02T11:00:00+05:30"),
            )
        assertEquals(200, offsetCreate.status)
        assertEquals("+05:30", offsetCreate.body.getJSONObject("event").getString("timezone"))

        val namedCreate =
            handler.handle(
                ownership(callId = "tz-iana", idempotencyKey = "idem-tz-iana"),
                JSONObject()
                    .put("action", "create")
                    .put("calendar_id", "cal-1")
                    .put("title", "Named zone")
                    .put("start", "2027-01-02T10:00:00+05:30")
                    .put("end", "2027-01-02T11:00:00+05:30")
                    .put("timezone", "Asia/Kolkata"),
            )
        assertEquals(200, namedCreate.status)
        assertEquals("Asia/Kolkata", namedCreate.body.getJSONObject("event").getString("timezone"))

        // Counter-example 1 (#1445): "只记日程，不要提醒我" -> create with empty reminders.
        val noRemCreate =
            handler.handle(
                ownership(callId = "rem-none-create", idempotencyKey = "idem-rem-none-create"),
                JSONObject()
                    .put("action", "create")
                    .put("calendar_id", "cal-1")
                    .put("title", "无提醒会议")
                    .put("start", "2027-01-04T09:00:00Z")
                    .put("end", "2027-01-04T10:00:00Z")
                    .put("reminder_minutes", JSONArray()),
            )
        assertEquals(200, noRemCreate.status)
        assertEquals(emptyList<String>(), noRemCreate.body.getJSONArray("planned_alert_times").toList())
        assertEquals(emptyList<String>(), noRemCreate.body.getJSONArray("active_alert_times").toList())
        assertEquals("no_reminders_scheduled", noRemCreate.body.getString("delivery_status"))
        val noRemReplay =
            restartedHandler.handle(
                ownership(callId = "rem-none-create", idempotencyKey = "idem-rem-none-create"),
                JSONObject()
                    .put("action", "create")
                    .put("calendar_id", "cal-1")
                    .put("title", "无提醒会议")
                    .put("start", "2027-01-04T09:00:00Z")
                    .put("end", "2027-01-04T10:00:00Z")
                    .put("reminder_minutes", JSONArray()),
            )
        assertEquals(200, noRemReplay.status)
        assertTrue(noRemReplay.body.getBoolean("replayed"))
        assertEquals(emptyList<String>(), noRemReplay.body.getJSONArray("planned_alert_times").toList())
        assertEquals("no_reminders_scheduled", noRemReplay.body.getString("delivery_status"))

        // Deleting a reminder-less event reports no_reminders_scheduled (nothing removed).
        val noRemEventId = noRemCreate.body.getJSONObject("event").getString("id")
        val noRemDelete =
            handler.handle(
                ownership(callId = "rem-none-del", idempotencyKey = "idem-rem-none-del"),
                JSONObject().put("action", "delete").put("event_id", noRemEventId),
            )
        assertEquals(200, noRemDelete.status)
        assertEquals(emptyList<String>(), noRemDelete.body.getJSONArray("removed_alert_times").toList())
        assertEquals("no_reminders_scheduled", noRemDelete.body.getString("delivery_status"))

        // Counter-example 2 (#1445): "去掉提醒，保留会议" -> clear existing reminders via update.
        val withRemCreate =
            handler.handle(
                ownership(callId = "rem-clear-src", idempotencyKey = "idem-rem-clear-src"),
                JSONObject()
                    .put("action", "create")
                    .put("calendar_id", "cal-1")
                    .put("title", "保留会议去提醒")
                    .put("start", "2027-01-05T10:00:00Z")
                    .put("end", "2027-01-05T11:00:00Z")
                    .put("reminder_minutes", JSONArray(listOf(10))),
            )
        assertEquals(200, withRemCreate.status)
        val clearEventId = withRemCreate.body.getJSONObject("event").getString("id")
        val cleared =
            handler.handle(
                ownership(callId = "rem-clear-upd", idempotencyKey = "idem-rem-clear-upd"),
                JSONObject()
                    .put("action", "update")
                    .put("event_id", clearEventId)
                    .put("reminder_minutes", JSONArray()),
            )
        assertEquals(200, cleared.status)
        assertEquals(emptyList<String>(), cleared.body.getJSONArray("planned_alert_times").toList())
        assertEquals(emptyList<String>(), cleared.body.getJSONArray("active_alert_times").toList())
        assertEquals(listOf("2027-01-05T09:50:00Z"), cleared.body.getJSONArray("removed_alert_times").toList())
        assertEquals("removed_from_calendar_db", cleared.body.getString("delivery_status"))
        val clearedReplay =
            restartedHandler.handle(
                ownership(callId = "rem-clear-upd", idempotencyKey = "idem-rem-clear-upd"),
                JSONObject()
                    .put("action", "update")
                    .put("event_id", clearEventId)
                    .put("reminder_minutes", JSONArray()),
            )
        assertEquals(200, clearedReplay.status)
        assertTrue(clearedReplay.body.getBoolean("replayed"))
        assertEquals(emptyList<String>(), clearedReplay.body.getJSONArray("planned_alert_times").toList())
        assertEquals(listOf("2027-01-05T09:50:00Z"), clearedReplay.body.getJSONArray("removed_alert_times").toList())
        assertEquals("removed_from_calendar_db", clearedReplay.body.getString("delivery_status"))

        // Unsupported parameter lists allowed keys for that action and never echoes unknown keys or values.
        val secretKey = "private_param_999"
        val secretVal = "secret_value_abc"
        for ((action, badReq) in listOf(
            "find" to JSONObject().put("action", "find").put("window_start", "2027-01-01T00:00:00Z").put(secretKey, secretVal),
            "list" to JSONObject().put("action", "list").put("window_end", "2027-01-02T00:00:00Z").put(secretKey, secretVal),
            "list_calendars" to JSONObject().put("action", "list_calendars").put("bot_profile", "spoofed"),
        )) {
            val badRes =
                handler.handle(
                    ownership(callId = "bad-$action", idempotencyKey = "idem-bad-$action"),
                    badReq,
                )
            assertEquals(400, badRes.status)
            assertEquals("invalid_request", badRes.body.getString("code"))
            val errMsg = badRes.body.getString("error")
            assertTrue(errMsg.contains("action '$action'"))
            if (action in listOf("list", "find")) {
                assertTrue(errMsg.contains("start"))
                assertTrue(errMsg.contains("end"))
                assertFalse(errMsg.contains("window_start"))
                assertFalse(errMsg.contains("window_end"))
            }
            assertFalse(errMsg.contains(secretKey))
            assertFalse(errMsg.contains(secretVal))
            assertFalse(errMsg.contains("spoofed"))
        }
    }

    private fun JSONArray.toList(): List<String> = List(length()) { getString(it) }
}
