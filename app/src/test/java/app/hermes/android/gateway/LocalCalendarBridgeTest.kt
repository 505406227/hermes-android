package app.hermes.android.gateway

import app.hermes.android.CalendarDetailLevel
import app.hermes.android.CalendarProviderBackend
import app.hermes.android.CalendarRecurrenceScope
import app.hermes.android.DenialReason
import app.hermes.android.InMemoryMobileGrantStorage
import app.hermes.android.MobileActionAccessRequest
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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
        val seenUpdateScopes = mutableListOf<CalendarRecurrenceScope?>()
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
        ): List<MobileCalendarEventRecord> =
            events.values.filter {
                it.calendarId in calendarIds && it.end.isAfter(start) && it.start.isBefore(end)
            }

        override fun getEventById(eventId: String): MobileCalendarEventRecord? = events[eventId]

        override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord =
            createEvent(input, {}, {})

        override fun createEvent(
            input: MobileCalendarCreateInput,
            beforeCommit: () -> Unit,
            onCommitted: () -> Unit,
        ): MobileCalendarEventRecord {
            beforeCreateHook?.invoke()
            beforeCommit()
            failAfterCommitAttempt?.let { throw it }
            val id = "evt-${nextId++}"
            val alertRows = input.reminderMinutes.distinct().sorted().map { 1 to it }.toMutableList()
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
            return record
        }

        override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord =
            updateEvent(input, {}, {})

        override fun updateEvent(
            input: MobileCalendarUpdateInput,
            beforeCommit: () -> Unit,
            onCommitted: () -> Unit,
        ): MobileCalendarEventRecord {
            beforeUpdateHook?.invoke()
            beforeCommit()
            failAfterCommitAttempt?.let { throw it }
            seenUpdateScopes.add(input.recurrenceScope)
            val existing = checkNotNull(events[input.eventId])
            val rows = rawReminders.getOrPut(existing.id) { mutableListOf() }
            if (input.reminderMinutes != null) {
                // Mirror b4cdd815 AndroidCalendarProviderBackend: replace only METHOD_ALERT (1).
                rows.removeAll { it.first == 1 }
                input.reminderMinutes.distinct().sorted().forEach { rows.add(1 to it) }
            }
            val alertMinutes = rows.filter { it.first == 1 }.map { it.second }.distinct().sorted()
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
            ),
        )
        return store
    }

    /** Test-only evaluator simulating Stage 4 enabling UPDATE/DELETE in MobileGrantPolicy while still enforcing store revocation. */
    private class Stage4MutationGrantEvaluator(
        private val store: MobileGrantStore,
        private val nowProvider: () -> Long,
    ) : CalendarGrantEvaluator {
        override fun evaluate(request: MobileActionAccessRequest): MobileGrantDecision {
            if (store.isRetired(request.subject)) {
                return MobileGrantDecision.Deny(DenialReason.REVOKED, "Retired.")
            }
            val grant =
                store
                    .activeGrantsFor(request.subject, nowProvider())
                    .firstOrNull {
                        it.capability == MobileCapability.CALENDAR &&
                            it.subject.matches(request.subject) &&
                            it.isPermittingAt(nowProvider()) &&
                            request.operation in it.allowedOperations &&
                            (
                                it.dataScope.allCalendars ||
                                    request.requestedCalendarIds.all { cid -> cid in it.dataScope.calendarIds }
                            )
                    }
                    ?: return MobileGrantDecision.Deny(
                        DenialReason.EXPLICITLY_DENIED,
                        "No matching grant.",
                    )
            return MobileGrantDecision.AllowAutonomous(grant, 1L, 1L)
        }

        override fun isRetired(subject: MobileGrantSubject): Boolean = store.isRetired(subject)

        override fun activeCalendarGrants(
            subject: MobileGrantSubject,
            nowWallMs: Long,
        ): List<MobileCapabilityGrant> =
            store.activeGrantsFor(subject, nowWallMs).filter { it.capability == MobileCapability.CALENDAR }

        override fun consumeOnceGrant(
            subject: MobileGrantSubject,
            grantId: String,
            nowWallMs: Long,
        ): Boolean = store.consumeOnceGrant(subject, grantId, nowWallMs)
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

        // Default MobileGrantPolicyEngine does not expose UPDATE/DELETE on CALENDAR yet -> fails closed.
        val moveDenied =
            handler.handle(
                ownership(callId = "c-2", idempotencyKey = "idem-move"),
                JSONObject().put("action", "reschedule").put("event_id", eventId).put("new_start", "2026-12-30T10:00:00+08:00"),
            )
        assertEquals(403, moveDenied.status)
        assertEquals("authorization_required", moveDenied.body.getString("code"))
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
    fun reschedulePreservesNonAlertRemindersDetectsExternalEditsAndGuardsRecurrence() {
        val backend = FakeCalendarBackend()
        backend.calendars.add(MobileCalendarInfo("cal-ro", 2L, "Holidays", "local", "local", writable = false))
        val store =
            grantStoreWith(
                ops = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                calendarIds = setOf("cal-1", "cal-ro"),
            )
        val handler =
            PhoneCalendarTaskHandler(
                backend = backend,
                grantEvaluator = Stage4MutationGrantEvaluator(store) { nowMs },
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
        assertEquals(listOf(0 to 30, 2 to 1440, alertMethod to 15), backend.rawReminders["e-1"])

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

    private fun JSONArray.toList(): List<String> = List(length()) { getString(it) }
}
