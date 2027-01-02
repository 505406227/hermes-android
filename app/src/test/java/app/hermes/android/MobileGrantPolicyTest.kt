package app.hermes.android

import android.Manifest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MobileGrantPolicyTest {
    private val baseWallMs = Instant.parse("2026-04-01T08:00:00Z").toEpochMilli()
    private val baseInstant = Instant.ofEpochMilli(baseWallMs)
    private val zone = ZoneId.of("Asia/Shanghai")

    private val subjectA =
        MobileGrantSubject(
            serverOrigin = "https://hermes-a.example/",
            accountIdentity = "account-aaa",
            deviceId = "phone-1",
            botProfile = "planner",
        )
    private val subjectOtherBot = subjectA.copy(botProfile = "assistant")
    private val subjectOtherDevice = subjectA.copy(deviceId = "phone-2")
    private val subjectOtherAccount = subjectA.copy(accountIdentity = "account-bbb")
    private val subjectOtherServer = subjectA.copy(serverOrigin = "https://hermes-b.example")

    private fun newFixture(
        nowMs: () -> Long = { baseWallMs },
    ): Triple<MobileGrantStore, MobileExecutionCoordinator, MobileGrantPolicyEngine> {
        val store = MobileGrantStore(InMemoryMobileGrantStorage(), nowMs)
        val coordinator = MobileExecutionCoordinator(store, nowMs)
        val engine = MobileGrantPolicyEngine(store, coordinator)
        return Triple(store, coordinator, engine)
    }

    private fun fullCalendarGrant(
        subject: MobileGrantSubject = subjectA,
        operations: Set<MobileOperationType> =
            setOf(
                MobileOperationType.READ,
                MobileOperationType.CREATE,
            ),
        confirmationMode: MobileConfirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
        overrides: Map<MobileOperationType, MobileConfirmationMode> = emptyMap(),
        duration: MobileGrantDuration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        calendarIds: Set<String> = setOf("work", "personal"),
        allCalendars: Boolean = false,
        detailLevel: CalendarDetailLevel = CalendarDetailLevel.FULL_DETAILS,
        allowBackground: Boolean = true,
        allowScreenLocked: Boolean = false,
        expiresAtWallMs: Long? = null,
        boundTaskId: String? = null,
        boundSessionId: String? = null,
        maxWindowDays: Int? = null,
        maxIntervals: Int? = null,
        writableFields: Set<String>? = null,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            subject = subject,
            capability = MobileCapability.CALENDAR,
            allowedOperations = operations,
            dataScope =
                MobileDataScope(
                    calendarIds = calendarIds,
                    allCalendars = allCalendars,
                    calendarDetailLevel = detailLevel,
                    calendarMaxWindowDays = maxWindowDays,
                    calendarMaxIntervals = maxIntervals,
                    calendarWritableFields = writableFields,
                ),
            confirmationMode = confirmationMode,
            operationConfirmationOverrides = overrides,
            duration = duration,
            allowBackground = allowBackground,
            allowScreenLocked = allowScreenLocked,
            createdAtWallMs = baseWallMs,
            expiresAtWallMs = expiresAtWallMs,
            customDurationMs = expiresAtWallMs?.let { it - baseWallMs },
            boundTaskId = boundTaskId,
            boundSessionId = boundSessionId,
        )

    private class InMemoryTestCalendarBackend(
        initialCalendars: List<MobileCalendarInfo> =
            listOf(
                MobileCalendarInfo("work", 1L, "工作", "a@example.invalid", "local", writable = true, primary = true),
                MobileCalendarInfo("personal", 2L, "个人", "a@example.invalid", "local", writable = true),
            ),
    ) : CalendarProviderBackend {
        var readGranted = true
        var writeGranted = true
        var calendars = initialCalendars
        val events = linkedMapOf<String, MobileCalendarEventRecord>()
        var onBeforeCreate: ((() -> Unit) -> Unit)? = null
        private var seq = 0

        override fun hasReadPermission(): Boolean = readGranted

        override fun hasWritePermission(): Boolean = writeGranted

        override fun listCalendars(includeReadOnly: Boolean): List<MobileCalendarInfo> =
            if (includeReadOnly) calendars else calendars.filter { it.writable }

        override fun queryEvents(
            calendarIds: Set<String>,
            start: Instant,
            end: Instant,
            zone: ZoneId,
        ): List<MobileCalendarEventRecord> =
            events.values.filter { it.calendarId in calendarIds && it.end.isAfter(start) && it.start.isBefore(end) }

        override fun getEventById(eventId: String): MobileCalendarEventRecord? = events[eventId]

        override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord = createEvent(input, {}, {})

        override fun createEvent(
            input: MobileCalendarCreateInput,
            beforeCommit: () -> Unit,
        ): MobileCalendarEventRecord = createEvent(input, beforeCommit) {}

        override fun createEvent(
            input: MobileCalendarCreateInput,
            beforeCommit: () -> Unit,
            onCommitted: () -> Unit,
        ): MobileCalendarEventRecord {
            val hook = onBeforeCreate
            if (hook != null) hook(beforeCommit) else beforeCommit()
            val id = "ev-${++seq}"
            val rec =
                MobileCalendarEventRecord(
                    id = id,
                    calendarId = input.calendarId ?: calendars.first { it.writable }.id,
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
            events[id] = rec
            onCommitted()
            return rec
        }

        override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = error("Not used in V2 connector dispatcher")

        override fun deleteEvent(eventId: String): Boolean = events.remove(eventId) != null
    }

    private class InMemoryTestAlarmHandler : MobileAlarmRequestHandler {
        val cancelled = mutableListOf<String>()

        override fun permitted(): Boolean = true

        override fun listAlarms(): JSONObject = JSONObject().put("alarms", JSONArray())

        override fun createAlarm(action: MobileAction.Alarm): JSONObject = JSONObject().put("id", "al-1").put("created", true)

        override fun startTimer(action: MobileAction.Timer): JSONObject = JSONObject().put("id", "tm-1").put("started", true)

        override fun cancelAlarm(id: String): JSONObject {
            cancelled.add(id)
            return JSONObject().put("id", id).put("cancelled", true)
        }
    }

    private class RealDispatcherFixture(
        val store: MobileGrantStore,
        val coordinator: MobileExecutionCoordinator,
        val engine: MobileGrantPolicyEngine,
        val calendarBackend: InMemoryTestCalendarBackend,
        val remindersStore: InMemoryMobileRemindersStore,
        val alarmHandler: InMemoryTestAlarmHandler,
        val dispatcher: MobileBackgroundRequestDispatcher,
        val promptCount: AtomicInteger,
        val observedReasons: MutableList<ConfirmationReason>,
        var approvePrompt: Boolean = false,
    ) {
        suspend fun dispatch(
            req: MobileClaimedRequest,
            inForeground: Boolean,
            screenUnlocked: Boolean,
        ): JSONObject =
            when (
                val out =
                    dispatcher.executeWithDecision(
                        request = req,
                        screenUnlocked = screenUnlocked,
                        inForeground = inForeground,
                    )
            ) {
                is MobileDispatchOutcome.Executed ->
                    JSONObject().put("status", out.payload.status).apply {
                        out.payload.data?.let { put("data", it) }
                        out.payload.error?.let { put("error", it) }
                    }
                is MobileDispatchOutcome.NeedsConfirmation -> {
                    promptCount.incrementAndGet()
                    observedReasons.add(out.decision.reason)
                    if (!approvePrompt) {
                        JSONObject().put("status", "unavailable").put("error", out.decision.detail)
                    } else {
                        when (
                            val confirmed =
                                dispatcher.executeConfirmedForegroundOutcome(
                                    request = req,
                                    accessRequest = out.accessRequest,
                                    grant = out.decision.grant,
                                    confirmedPlan = out.confirmedPlan,
                                    expectedSubjectGeneration = out.expectedSubjectGeneration,
                                    expectedCapabilityGeneration = out.expectedCapabilityGeneration,
                                )
                        ) {
                            is MobileDispatchOutcome.Executed ->
                                JSONObject().put("status", confirmed.payload.status).apply {
                                    confirmed.payload.data?.let { put("data", it) }
                                    confirmed.payload.error?.let { put("error", it) }
                                }
                            is MobileDispatchOutcome.Denied ->
                                JSONObject().put("status", confirmed.payload.status).put("error", confirmed.payload.error)
                            is MobileDispatchOutcome.CommittedButRevoked ->
                                JSONObject().put("status", confirmed.payload.status).put("error", confirmed.payload.error)
                            MobileDispatchOutcome.Revoked -> JSONObject().put("status", "unavailable").put("error", "已撤销")
                            MobileDispatchOutcome.Expired -> JSONObject().put("status", "unavailable").put("error", "已过期")
                            is MobileDispatchOutcome.NeedsConfirmation ->
                                JSONObject().put("status", "unavailable").put("error", confirmed.decision.detail)
                        }
                    }
                }
                is MobileDispatchOutcome.Denied ->
                    JSONObject().put("status", out.payload.status).put("error", out.payload.error)
                is MobileDispatchOutcome.CommittedButRevoked ->
                    JSONObject().put("status", out.payload.status).put("error", out.payload.error)
                MobileDispatchOutcome.Revoked -> JSONObject().put("status", "unavailable").put("error", "已撤销")
                MobileDispatchOutcome.Expired -> JSONObject().put("status", "unavailable").put("error", "已过期")
            }
    }

    private fun newRealDispatcherFixture(
        nowMs: () -> Long = { baseWallMs },
        initialCalendars: List<MobileCalendarInfo> =
            listOf(
                MobileCalendarInfo("work", 1L, "工作", "a@example.invalid", "local", writable = true, primary = true),
                MobileCalendarInfo("personal", 2L, "个人", "a@example.invalid", "local", writable = true),
            ),
    ): RealDispatcherFixture {
        val (store, coordinator, engine) = newFixture(nowMs)
        val calBackend = InMemoryTestCalendarBackend(initialCalendars)
        val calExecutor = MobileCalendarExecutor(calBackend, { Instant.ofEpochMilli(nowMs()) }) { zone }
        val remStore = InMemoryMobileRemindersStore()
        val remExecutor = MobileRemindersExecutor(remStore, DefaultRegionalHolidayCalendar(), { Instant.ofEpochMilli(nowMs()) }) { zone }
        val alarmHandler = InMemoryTestAlarmHandler()
        val contactsExecutor =
            MobileContactsExecutor(
                object : ContactsProviderBackend {
                    override fun hasReadPermission(): Boolean = false

                    override fun searchContacts(
                        query: String,
                        limit: Int,
                        fields: Set<String>,
                    ): List<ContactRecord> = emptyList()
                },
            )
        val healthExecutor =
            MobileHealthConnectExecutor(
                object : HealthConnectBackend {
                    override fun availability(): HealthConnectAvailability = HealthConnectAvailability.Unavailable

                    override suspend fun grantedPermissions(): Set<String> = emptySet()

                    override suspend fun readSummedIntervals(
                        metric: String,
                        start: Instant,
                        end: Instant,
                    ): List<HealthIntervalSample> = emptyList()

                    override suspend fun readMeasuredPoints(
                        metric: String,
                        start: Instant,
                        end: Instant,
                    ): List<HealthPointSample> = emptyList()

                    override suspend fun readBloodPressure(
                        start: Instant,
                        end: Instant,
                    ): List<HealthBloodPressureSample> = emptyList()

                    override suspend fun readSleepNights(
                        start: Instant,
                        end: Instant,
                    ): List<HealthSleepNightRecord> = emptyList()

                    override suspend fun readMindfulnessIntervals(
                        start: Instant,
                        end: Instant,
                    ): List<HealthIntervalSample> = emptyList()

                    override suspend fun readWorkouts(
                        start: Instant,
                        end: Instant,
                    ): List<HealthWorkoutRecord> = emptyList()

                    override suspend fun writeEntries(entries: List<HealthLogEntry>): List<HealthLoggedRecord> = emptyList()
                },
                Clock.fixed(Instant.ofEpochMilli(nowMs()), zone),
            ) { zone }
        val locationSource =
            object : MobileLocationSource {
                override fun permission(): PhoneLocationPrecision? = null

                override suspend fun sample(precision: PhoneLocationPrecision): MobilePlace? = null
            }
        val dispatcher =
            MobileBackgroundRequestDispatcher(
                subject = subjectA,
                store = store,
                coordinator = coordinator,
                calendarExecutor = calExecutor,
                remindersExecutor = remExecutor,
                contactsExecutor = contactsExecutor,
                healthExecutor = healthExecutor,
                locationSource = locationSource,
                calendarReadPermitted = { calBackend.hasReadPermission() },
                calendarWritePermitted = { calBackend.hasWritePermission() },
                contactsReadPermitted = { false },
                availableCalendarIds = { calBackend.calendars.mapTo(mutableSetOf()) { it.id } },
                clockWallMs = nowMs,
                alarmHandler = alarmHandler,
            )
        return RealDispatcherFixture(
            store = store,
            coordinator = coordinator,
            engine = engine,
            calendarBackend = calBackend,
            remindersStore = remStore,
            alarmHandler = alarmHandler,
            dispatcher = dispatcher,
            promptCount = AtomicInteger(0),
            observedReasons = mutableListOf(),
        )
    }

    private fun claimed(
        id: String,
        operation: String,
        arguments: JSONObject,
        wallMs: Long,
        lease: String = "1".repeat(32),
    ): MobileClaimedRequest =
        MobileClaimedRequest(
            id = id,
            profile = subjectA.botProfile,
            deviceId = subjectA.deviceId,
            operation = operation,
            arguments = arguments,
            status = "running",
            createdAt = wallMs / 1000.0,
            expiresAt = wallMs / 1000.0 + 300.0,
            lease = lease,
            claimedAt = wallMs / 1000.0,
        )

    @Test
    fun autonomousMultiStepTaskRuns10Reads5EditsIncludingAutoDeleteAnd2VerificationReadsWithZeroPrompts() =
        runBlocking {
            var wallMs = baseWallMs
            val fx = newRealDispatcherFixture(nowMs = { wallMs })

            // 1. DURING_TASK grants are excluded from Connector V2 wire registration and do not run without task_id/session_id.
            val duringTaskCal =
                fx.store.upsert(
                    fullCalendarGrant(
                        duration = MobileGrantDuration.DURING_TASK,
                        boundTaskId = "replan-next-week",
                        boundSessionId = "sess-1",
                        allowBackground = true,
                        allowScreenLocked = true,
                    ),
                )
            assertTrue(ConnectorWireRegistration.fromActiveGrants(listOf(duringTaskCal)).grants.isEmpty())
            val readArgs =
                JSONObject()
                    .put("calendar_ids", JSONArray(listOf("work", "personal")))
                    .put("start", "2026-04-01T00:00:00Z")
                    .put("end", "2026-04-15T00:00:00Z")
                    .put("detail_level", "full_details")
            val duringRes = fx.dispatch(claimed("dt-1", "calendar.events", readArgs, wallMs), inForeground = false, screenUnlocked = false)
            assertEquals("unavailable", duringRes.getString("status"))
            fx.coordinator.revokeGrant(subjectA, duringTaskCal.grantId, wallMs)

            // 2. Valid TIMED_CUSTOM (2h) background + lockscreen grant runs 17 autonomous steps with 0 prompts.
            val twoHoursMs = 2 * 3_600_000L
            fx.store.upsert(
                fullCalendarGrant(
                    duration = MobileGrantDuration.TIMED_CUSTOM,
                    expiresAtWallMs = wallMs + twoHoursMs,
                    allowBackground = true,
                    allowScreenLocked = true,
                ),
            )
            fx.store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.REMINDERS,
                    allowedOperations =
                        setOf(
                            MobileOperationType.READ,
                            MobileOperationType.CREATE,
                            MobileOperationType.UPDATE,
                            MobileOperationType.DELETE,
                        ),
                    dataScope = MobileDataScope(allReminders = true),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.TIMED_CUSTOM,
                    allowBackground = true,
                    allowScreenLocked = true,
                    createdAtWallMs = wallMs,
                    expiresAtWallMs = wallMs + twoHoursMs,
                    customDurationMs = twoHoursMs,
                ),
            )

            // Step 1..10: 10 multi-calendar full-detail queries across >10 simulated minutes
            for (i in 1..10) {
                wallMs += 60_000L
                val res =
                    fx.dispatch(claimed("read-$i", "calendar.events", readArgs, wallMs), inForeground = false, screenUnlocked = false)
                assertEquals("succeeded", res.getString("status"))
            }

            // Step 11..15: 5 supported mutations (2 upstream calendar.create, reminders.create, reminders.update, alarms.cancel)
            val createdReminder =
                fx.dispatch(
                    claimed(
                        "mut-3",
                        "reminders.create",
                        JSONObject().put("title", "准备周报"),
                        wallMs,
                    ),
                    inForeground = false,
                    screenUnlocked = false,
                )
            assertEquals("succeeded", createdReminder.getString("status"))
            val reminderId = createdReminder.getJSONObject("data").getString("id")

            val mutationSpecs =
                listOf(
                    "mut-1" to
                        Pair(
                            "calendar.create",
                            JSONObject()
                                .put("calendar_id", "personal")
                                .put("title", "深度学习")
                                .put("start", "2026-04-06T09:00:00+08:00")
                                .put("end", "2026-04-06T11:00:00+08:00")
                                .put("notes", "系统学习两小时"),
                        ),
                    "mut-2" to
                        Pair(
                            "calendar.create",
                            JSONObject()
                                .put("calendar_id", "work")
                                .put("title", "项目复盘")
                                .put("start", "2026-04-07T14:00:00+08:00")
                                .put("end", "2026-04-07T16:00:00+08:00"),
                        ),
                    "mut-4" to
                        Pair(
                            "reminders.update",
                            JSONObject().put("id", reminderId).put("title", "准备周报（已更新）"),
                        ),
                    "mut-5" to
                        Pair(
                            "alarms.cancel",
                            JSONObject().put("id", "alarm-1"),
                        ),
                )
            for ((id, spec) in mutationSpecs) {
                wallMs += 35_000L
                val res =
                    fx.dispatch(
                        claimed(id, spec.first, spec.second, wallMs, lease = "2".repeat(32)),
                        inForeground = false,
                        screenUnlocked = false,
                    )
                assertEquals("succeeded", res.getString("status"))
            }

            // Step 16..17: 2 verification reads
            for (v in 1..2) {
                wallMs += 20_000L
                val res =
                    fx.dispatch(
                        claimed("verify-$v", "calendar.events", readArgs, wallMs, lease = "3".repeat(32)),
                        inForeground = false,
                        screenUnlocked = false,
                    )
                assertEquals("succeeded", res.getString("status"))
            }

            assertEquals(0, fx.promptCount.get())
            assertEquals(2, fx.calendarBackend.events.size)
            assertEquals(listOf("alarm-1"), fx.alarmHandler.cancelled)

            val succeededEntries =
                fx.coordinator
                    .entriesFor(subjectA)
                    .filter { it.autonomous && it.status == MobileExecutionStatus.SUCCEEDED }
            assertEquals(17, succeededEntries.size)
            assertEquals(0, fx.coordinator.activeCount())
        }

    @Test
    fun confirmationIsStillRequiredForUnauthorizedOutOfScopeAlwaysAskOsMandatedAndAmbiguousRequests() =
        runBlocking {
            val fx = newRealDispatcherFixture()
            val readArgs =
                JSONObject()
                    .put("calendar_ids", JSONArray(listOf("work")))
                    .put("start", "2026-04-02T00:00:00Z")
                    .put("end", "2026-04-03T00:00:00Z")
                    .put("detail_level", "full_details")

            // 1. Unauthorized (NO_GRANT) -> must prompt in foreground
            assertEquals(
                "unavailable",
                fx
                    .dispatch(claimed("r-nogrant", "calendar.events", readArgs, baseWallMs), inForeground = true, screenUnlocked = true)
                    .getString("status"),
            )
            assertEquals(ConfirmationReason.NO_GRANT, fx.observedReasons.last())

            // Grant CALENDAR READ+CREATE (BUSY_ONLY, foreground-only, unlocked-only, 14-day window)
            val workOnlyGrant =
                fx.store.upsert(
                    fullCalendarGrant(
                        operations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        calendarIds = setOf("work"),
                        detailLevel = CalendarDetailLevel.BUSY_ONLY,
                        allowBackground = false,
                        allowScreenLocked = false,
                        maxWindowDays = 14,
                    ),
                )
            // Grant REMINDERS AUTO with DELETE ("取消应用闹钟或倒计时") overridden to ALWAYS_ASK
            fx.store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.REMINDERS,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.DELETE),
                    dataScope = MobileDataScope(allReminders = true),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    operationConfirmationOverrides = mapOf(MobileOperationType.DELETE to MobileConfirmationMode.ALWAYS_ASK),
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )

            // 2. Out of scope: requesting FULL_DETAILS when only BUSY_ONLY granted
            val fullDetailReq =
                MobileActionAccessRequest(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    operation = MobileOperationType.READ,
                    actionName = "calendar.events",
                    requestId = "r-detail",
                    nowWallMs = baseWallMs,
                    requestedCalendarIds = setOf("work"),
                    requestedCalendarDetails = CalendarDetailLevel.FULL_DETAILS,
                )
            val detailDecision = fx.engine.evaluate(fullDetailReq)
            assertTrue(
                detailDecision is MobileGrantDecision.RequireConfirmation &&
                    detailDecision.reason == ConfirmationReason.OUT_OF_SCOPE,
            )

            // 3. Out of scope: requesting calendar "personal" when only "work" granted
            val wrongCal =
                JSONObject()
                    .put("calendar_ids", JSONArray(listOf("personal")))
                    .put("start", "2026-04-02T00:00:00Z")
                    .put("end", "2026-04-03T00:00:00Z")
            assertEquals(
                "unavailable",
                fx
                    .dispatch(claimed("r-cal", "calendar.events", wrongCal, baseWallMs), inForeground = true, screenUnlocked = true)
                    .getString("status"),
            )
            assertEquals(ConfirmationReason.OUT_OF_SCOPE, fx.observedReasons.last())

            // 4. Out of scope: exceeding user's custom 14-day cap (verified directly on policy engine)
            val windowDecision =
                fx.engine.evaluate(
                    fullDetailReq.copy(
                        requestId = "r-win",
                        requestedCalendarDetails = CalendarDetailLevel.BUSY_ONLY,
                        requestedWindowDays = 28.0,
                    ),
                )
            assertTrue(
                windowDecision is MobileGrantDecision.RequireConfirmation &&
                    windowDecision.reason == ConfirmationReason.OUT_OF_SCOPE,
            )

            // 5. User override ALWAYS_ASK on REMINDERS DELETE (alarms.cancel)
            val cancelArgs = JSONObject().put("id", "alarm-ask")
            assertEquals(
                "unavailable",
                fx
                    .dispatch(claimed("r-del", "alarms.cancel", cancelArgs, baseWallMs), inForeground = true, screenUnlocked = true)
                    .getString("status"),
            )
            assertEquals(ConfirmationReason.USER_ALWAYS_ASK, fx.observedReasons.last())

            // 6. Background blocked when allowBackground = false
            val validRead =
                JSONObject()
                    .put("calendar_ids", JSONArray(listOf("work")))
                    .put("start", "2026-04-02T00:00:00Z")
                    .put("end", "2026-04-03T00:00:00Z")
            assertEquals(
                "unavailable",
                fx
                    .dispatch(claimed("r-bg", "calendar.events", validRead, baseWallMs), inForeground = false, screenUnlocked = true)
                    .getString("status"),
            )

            // 7. Screen locked blocked when allowScreenLocked = false
            assertEquals(
                "unavailable",
                fx
                    .dispatch(claimed("r-lock", "calendar.events", validRead, baseWallMs), inForeground = true, screenUnlocked = false)
                    .getString("status"),
            )

            // 8. OS-mandated interactive consent -> prompts even when AUTO_IN_SCOPE (policy engine check)
            val osMandatedDecision =
                fx.engine.evaluate(
                    fullDetailReq.copy(
                        requestId = "r-os",
                        requestedCalendarDetails = CalendarDetailLevel.BUSY_ONLY,
                        osMandatesInteractiveConsent = true,
                    ),
                )
            assertTrue(
                osMandatedDecision is MobileGrantDecision.RequireConfirmation &&
                    osMandatedDecision.reason == ConfirmationReason.OS_MANDATED,
            )

            // 9. Substantive ambiguity -> multiple writable calendars on calendar.create without calendar_id
            fx.coordinator.revokeGrant(subjectA, workOnlyGrant.grantId, baseWallMs)
            fx.store.upsert(fullCalendarGrant(calendarIds = setOf("work", "personal"), detailLevel = CalendarDetailLevel.FULL_DETAILS))
            val ambigCreate =
                JSONObject()
                    .put("title", "未指定日历")
                    .put("start", "2026-04-02T10:00:00Z")
                    .put("end", "2026-04-02T11:00:00Z")
            assertEquals(
                "unavailable",
                fx
                    .dispatch(claimed("r-ambig", "calendar.create", ambigCreate, baseWallMs), inForeground = true, screenUnlocked = true)
                    .getString("status"),
            )
            assertEquals(ConfirmationReason.OUT_OF_SCOPE, fx.observedReasons.last())

            // 10. OS permission missing -> hard DENY (0 extra prompts, 0 executions!)
            val promptsBeforeOsDeny = fx.promptCount.get()
            fx.calendarBackend.readGranted = false
            assertEquals(
                "unavailable",
                fx
                    .dispatch(claimed("r-noperm", "calendar.events", validRead, baseWallMs), inForeground = true, screenUnlocked = true)
                    .getString("status"),
            )
            assertEquals(promptsBeforeOsDeny, fx.promptCount.get())
            fx.calendarBackend.readGranted = true

            // 11. Explicit DENY grant takes strict precedence over allow grant (0 extra prompts, 0 executions!)
            fx.store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.DENY,
                    createdAtWallMs = baseWallMs,
                ),
            )
            assertEquals(
                "unavailable",
                fx
                    .dispatch(claimed("r-deny", "calendar.events", validRead, baseWallMs), inForeground = true, screenUnlocked = true)
                    .getString("status"),
            )
            assertEquals(promptsBeforeOsDeny, fx.promptCount.get())
            assertEquals(0, fx.calendarBackend.events.size)
        }

    @Test
    fun immediateRevocationCancelsInFlightAndQueuedActionsAndReGrantNeverReplaysThem() =
        runBlocking {
            val fx = newRealDispatcherFixture()
            val grant = fx.store.upsert(fullCalendarGrant())
            val startedRunning = CountDownLatch(1)
            val releaseDevice = CountDownLatch(1)
            fx.calendarBackend.onBeforeCreate = { verify ->
                startedRunning.countDown()
                releaseDevice.await(5, TimeUnit.SECONDS)
                verify()
            }

            val createArgs =
                JSONObject()
                    .put("calendar_id", "work")
                    .put("title", "将被撤销的日程")
                    .put("start", "2026-04-02T09:00:00Z")
                    .put("end", "2026-04-02T10:00:00Z")
            val inFlightReq = claimed("req-inflight", "calendar.create", createArgs, baseWallMs)

            // Queue a second action in coordinator waiting to start
            val queuedCancelled = AtomicInteger(0)
            val queuedRequest =
                MobileActionAccessRequest(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    operation = MobileOperationType.CREATE,
                    actionName = "calendar.create",
                    requestId = "req-queued",
                    nowWallMs = baseWallMs,
                    requestedCalendarIds = setOf("work"),
                )
            val queuedHandle =
                requireNotNull(
                    fx.coordinator.begin(
                        request = queuedRequest,
                        grant = grant,
                        autonomous = true,
                        scopeSummary = "排队中的日程创建",
                        initialStatus = MobileExecutionStatus.QUEUED,
                        onCancel = { queuedCancelled.incrementAndGet() },
                    ),
                )

            val runningJob =
                async(Dispatchers.IO) {
                    fx.dispatch(inFlightReq, inForeground = true, screenUnlocked = true)
                }
            assertTrue(startedRunning.await(5, TimeUnit.SECONDS))
            assertEquals(2, fx.coordinator.activeCount())

            // REVOKE IMMEDIATELY!
            val cancelledCount = fx.coordinator.revokeGrant(subjectA, grant.grantId, baseWallMs + 500L)
            assertEquals(2, cancelledCount)
            assertEquals(1, queuedCancelled.get())
            assertTrue(queuedHandle.isCancelled)
            assertEquals(0, fx.coordinator.activeCount())

            releaseDevice.countDown()
            val outcome = runningJob.await()
            assertEquals("unavailable", outcome.getString("status"))
            assertEquals(0, fx.calendarBackend.events.size)

            // Re-grant the EXACT same capability + scope immediately after revocation!
            fx.calendarBackend.onBeforeCreate = null
            fx.store.upsert(fullCalendarGrant())

            // Revoked in-flight request (even with a rotated lease) MUST NEVER replay or resume!
            val replayResult =
                fx.dispatch(
                    claimed("req-inflight", "calendar.create", createArgs, baseWallMs, lease = "9".repeat(32)),
                    inForeground = true,
                    screenUnlocked = true,
                )
            assertEquals("unavailable", replayResult.getString("status"))
            assertTrue(replayResult.getString("error").contains("撤销"))

            // Revoked queued request MUST NEVER replay or resume either!
            val replayQueuedResult =
                fx.dispatch(
                    claimed("req-queued", "calendar.create", createArgs, baseWallMs, lease = "8".repeat(32)),
                    inForeground = true,
                    screenUnlocked = true,
                )
            assertEquals("unavailable", replayQueuedResult.getString("status"))
            assertEquals(0, fx.calendarBackend.events.size)

            // A genuinely NEW request under the fresh grant succeeds cleanly with 0 prompts!
            val freshResult =
                fx.dispatch(
                    claimed("req-brand-new", "calendar.create", createArgs, baseWallMs, lease = "7".repeat(32)),
                    inForeground = true,
                    screenUnlocked = true,
                )
            assertEquals("succeeded", freshResult.getString("status"))
            assertEquals(1, fx.calendarBackend.events.size)
        }

    @Test
    fun grantsAreStrictlyIsolatedAcrossServerAccountDeviceAndBot() {
        val (store, coordinator, engine) = newFixture()
        store.upsert(fullCalendarGrant(subject = subjectA, allCalendars = true))

        fun eval(subject: MobileGrantSubject): MobileGrantDecision =
            engine.evaluate(
                MobileActionAccessRequest(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    operation = MobileOperationType.READ,
                    actionName = "calendar.events",
                    requestId = "iso-${subject.storageKey()}",
                    nowWallMs = baseWallMs,
                    requestedCalendarIds = setOf("work"),
                    requestedCalendarDetails = CalendarDetailLevel.FULL_DETAILS,
                ),
            )

        assertTrue(eval(subjectA) is MobileGrantDecision.AllowAutonomous)
        for (foreign in listOf(subjectOtherBot, subjectOtherDevice, subjectOtherAccount, subjectOtherServer)) {
            val decision = eval(foreign)
            assertTrue(
                "Foreign subject $foreign must NOT inherit grant from subjectA",
                decision is MobileGrantDecision.RequireConfirmation && decision.reason == ConfirmationReason.NO_GRANT,
            )
        }

        // Revoking a foreign subject must NOT affect subjectA
        coordinator.revokeSubject(subjectOtherBot, baseWallMs + 100L)
        assertTrue(eval(subjectA) is MobileGrantDecision.AllowAutonomous)

        // Normalized trailing slash on server origin matches same subject
        val sameWithNoSlash = subjectA.copy(serverOrigin = "https://hermes-a.example")
        assertTrue(eval(sameWithNoSlash) is MobileGrantDecision.AllowAutonomous)
    }

    @Test
    fun onceTimedCustomAndDuringTaskLifecycleAndWindowRenewalBehaveCorrectly() =
        runBlocking {
            var wallMs = baseWallMs
            val fx = newRealDispatcherFixture(nowMs = { wallMs })

            // 1. ONCE grant allows exactly 1 autonomous execution then consumes itself
            fx.store.upsert(fullCalendarGrant(duration = MobileGrantDuration.ONCE))
            val readArgs =
                JSONObject()
                    .put("calendar_ids", JSONArray(listOf("work")))
                    .put("start", "2026-04-02T00:00:00Z")
                    .put("end", "2026-04-03T00:00:00Z")
            val first = fx.dispatch(claimed("once-1", "calendar.events", readArgs, wallMs), inForeground = true, screenUnlocked = true)
            assertEquals("succeeded", first.getString("status"))
            assertEquals(0, fx.promptCount.get())
            val second = fx.dispatch(claimed("once-2", "calendar.events", readArgs, wallMs), inForeground = true, screenUnlocked = true)
            assertEquals("unavailable", second.getString("status"))
            assertEquals(1, fx.promptCount.get())

            // 2. DURING_TASK grant does not run on connector V2 dispatcher without wire task input,
            //    while local-bridge evaluate + coordinator.revokeTask enforces task scoping cleanly.
            val duringGrant =
                fx.store.upsert(
                    fullCalendarGrant(
                        duration = MobileGrantDuration.DURING_TASK,
                        boundTaskId = "task-local-1",
                        boundSessionId = "sess-local-1",
                    ),
                )
            assertEquals(
                "unavailable",
                fx
                    .dispatch(claimed("dt-v2", "calendar.events", readArgs, wallMs), inForeground = true, screenUnlocked = true)
                    .getString("status"),
            )
            val localReq =
                MobileActionAccessRequest(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    operation = MobileOperationType.READ,
                    actionName = "calendar.events",
                    requestId = "dt-local",
                    nowWallMs = wallMs,
                    taskId = "task-local-1",
                    sessionId = "sess-local-1",
                    requestedCalendarIds = setOf("work"),
                )
            assertTrue(fx.engine.evaluate(localReq) is MobileGrantDecision.AllowAutonomous)
            fx.coordinator.revokeTask(subjectA, "task-local-1", wallMs)
            assertTrue(fx.engine.evaluate(localReq.copy(requestId = "dt-local-after")) is MobileGrantDecision.RequireConfirmation)
            assertTrue(duringGrant.boundTaskId == "task-local-1")

            // 3. TIMED_CUSTOM supports > 5 minutes (e.g., 2 hours) and expires cleanly at boundary
            val twoHoursMs = 2 * 3_600_000L
            fx.store.upsert(
                fullCalendarGrant(
                    duration = MobileGrantDuration.TIMED_CUSTOM,
                    expiresAtWallMs = wallMs + twoHoursMs,
                ),
            )
            wallMs += 30 * 60_000L // 30 minutes later (old 5-min cap would have expired!)
            val at30Min =
                fx.engine.evaluate(
                    MobileActionAccessRequest(
                        subject = subjectA,
                        capability = MobileCapability.CALENDAR,
                        operation = MobileOperationType.READ,
                        actionName = "calendar.events",
                        requestId = "timed-30m",
                        nowWallMs = wallMs,
                        requestedCalendarIds = setOf("work"),
                    ),
                )
            assertTrue(at30Min is MobileGrantDecision.AllowAutonomous)

            wallMs = baseWallMs + twoHoursMs // Exactly expired
            val atExpiry =
                fx.engine.evaluate(
                    MobileActionAccessRequest(
                        subject = subjectA,
                        capability = MobileCapability.CALENDAR,
                        operation = MobileOperationType.READ,
                        actionName = "calendar.events",
                        requestId = "timed-exp",
                        nowWallMs = wallMs,
                        requestedCalendarIds = setOf("work"),
                    ),
                )
            assertTrue(atExpiry is MobileGrantDecision.RequireConfirmation && atExpiry.reason == ConfirmationReason.NO_GRANT)

            // 3. MobileActionWindow lifts 5-min foreground-only cap for persistent, background, lockscreen, and renewable timed grants
            val access = PhoneProfileAccess()
            var inForeground = false
            var screenUnlocked = false
            val persistentWindow =
                MobileActionWindow(
                    grant = access,
                    accepted = 1_000L,
                    present = { inForeground },
                    policy = MobileWindowPolicy.persistent(allowBackground = true, allowScreenLocked = true),
                    unlocked = { screenUnlocked },
                )
            // Survives 10 hours, background, and screen lock!
            assertEquals(Long.MAX_VALUE, persistentWindow.remaining(1_000L + 10 * 3_600_000L))
            // Revoking PhoneProfileAccess kills it immediately and permanently!
            access.revoke()
            assertEquals(0L, persistentWindow.remaining(1_000L + 10 * 3_600_000L + 1L))

            // Renewable custom timed window extends cleanly while live, but refuses renewal once closed
            val liveAccess = PhoneProfileAccess()
            val timedWindow =
                MobileActionWindow(
                    grant = liveAccess,
                    accepted = 10_000L,
                    present = { false },
                    policy = MobileWindowPolicy.customTimed(durationMs = 3_600_000L, allowBackground = true, renewable = true),
                )
            assertEquals(3_590_000L, timedWindow.remaining(20_000L))
            assertTrue(timedWindow.renew(now = 20_000L, extraMillis = 7_200_000L))
            assertEquals(7_200_000L, timedWindow.remaining(20_000L))
            timedWindow.close()
            assertFalse(timedWindow.renew(now = 20_001L, extraMillis = 7_200_000L))
            assertEquals(0L, timedWindow.remaining(20_001L))
        }

    @Test
    fun legacyMigrationPreservesAlwaysAskBlocksInterruptedTemporaryWindowsAndIsIdempotent() {
        val storage = InMemoryMobileGrantStorage()
        val store = MobileGrantStore(storage) { baseWallMs }

        // 1. Interrupted legacy 5-min temporary window NEVER auto-restores & bumps generation
        val interrupted =
            store.migrateLegacyWindowState(
                subject = subjectA,
                legacy =
                    LegacyMobileWindowState(
                        registrationState = "temporary",
                        legacyGrant = MobileActionGrant.Calendar,
                        acceptedAtWallMs = baseWallMs - 60_000L,
                        expiresAtWallMs = baseWallMs + 240_000L,
                        calendarId = "cal-1",
                    ),
                nowWallMs = baseWallMs,
            )
        assertFalse(interrupted.alreadyMigrated)
        assertTrue(interrupted.migratedGrants.isEmpty())
        assertTrue(interrupted.requiresReauthorization)
        assertTrue(interrupted.generationBumped)
        assertEquals(1L, store.generationFor(subjectA))

        // 2. Active non-expired legacy 5-min window migrates to TIMED_CUSTOM with ALWAYS_ASK (NEVER escalates!)
        val activeTimed =
            store.migrateLegacyWindowState(
                subject = subjectOtherBot,
                legacy =
                    LegacyMobileWindowState(
                        registrationState = "registered",
                        legacyGrant = MobileActionGrant.Calendar,
                        acceptedAtWallMs = baseWallMs - 60_000L,
                        expiresAtWallMs = baseWallMs + 240_000L,
                        calendarId = "work",
                    ),
                nowWallMs = baseWallMs,
            )
        assertEquals(1, activeTimed.migratedGrants.size)
        val calGrant = activeTimed.migratedGrants.single()
        assertEquals(MobileConfirmationMode.ALWAYS_ASK, calGrant.confirmationMode)
        assertEquals(MobileGrantDuration.TIMED_CUSTOM, calGrant.duration)
        assertFalse(calGrant.allowBackground)
        assertFalse(calGrant.allowScreenLocked)
        assertEquals(CalendarDetailLevel.BUSY_ONLY, calGrant.dataScope.calendarDetailLevel)

        // Re-running migration after user revoked the migrated grant MUST NOT revive it!
        store.revokeGrant(subjectOtherBot, calGrant.grantId, baseWallMs + 10L)
        val rerun =
            store.migrateLegacyWindowState(
                subject = subjectOtherBot,
                legacy =
                    LegacyMobileWindowState(
                        registrationState = "registered",
                        legacyGrant = MobileActionGrant.Calendar,
                        acceptedAtWallMs = baseWallMs - 60_000L,
                        expiresAtWallMs = baseWallMs + 240_000L,
                        calendarId = "work",
                    ),
                nowWallMs = baseWallMs + 20L,
            )
        assertTrue(rerun.alreadyMigrated)
        assertTrue(store.activeGrantsFor(subjectOtherBot, baseWallMs + 20L).isEmpty())

        // 3. Legacy persistent read + location registration migrates cleanly to PERSISTENT_UNTIL_REVOKED + ALWAYS_ASK
        val persistentLegacy =
            store.migrateLegacyWindowState(
                subject = subjectOtherDevice,
                legacy =
                    LegacyMobileWindowState(
                        registrationState = "registered",
                        legacyGrant = null,
                        readCalendarId = "primary",
                        includeLocation = true,
                    ),
                nowWallMs = baseWallMs,
            )
        assertEquals(2, persistentLegacy.migratedGrants.size)
        assertTrue(persistentLegacy.migratedGrants.all { it.confirmationMode == MobileConfirmationMode.ALWAYS_ASK })
        assertTrue(persistentLegacy.migratedGrants.all { it.duration == MobileGrantDuration.PERSISTENT_UNTIL_REVOKED })

        // 4. Reloading from persisted storage preserves grants identically; corrupted payload fails closed
        val reloaded = MobileGrantStore(storage) { baseWallMs }
        assertEquals(2, reloaded.activeGrantsFor(subjectOtherDevice, baseWallMs).size)
        storage.write(subjectOtherAccount.storageKey(), "{corrupted-json")
        assertTrue(reloaded.activeGrantsFor(subjectOtherAccount, baseWallMs).isEmpty())

        // 5. Legacy PhoneFolder migrates idempotently to SPECIFIC_FOLDERS + ALWAYS_ASK and never revives after revoke
        val folderMig = store.migrateLegacyPhoneFolder(subjectOtherServer, "content://tree/docs", editable = true, baseWallMs)
        assertFalse(folderMig.alreadyMigrated)
        val folderGrant = requireNotNull(folderMig.grant)
        assertEquals(FileAccessTier.SPECIFIC_FOLDERS, folderGrant.dataScope.fileAccessTier)
        assertEquals(setOf("content://tree/docs"), folderGrant.dataScope.fileRoots)
        assertEquals(MobileConfirmationMode.ALWAYS_ASK, folderGrant.confirmationMode)
        assertTrue(MobileOperationType.UPDATE in folderGrant.allowedOperations)
        store.revokeGrant(subjectOtherServer, folderGrant.grantId, baseWallMs + 10L)
        val folderRerun = store.migrateLegacyPhoneFolder(subjectOtherServer, "content://tree/docs", editable = true, baseWallMs + 20L)
        assertTrue(folderRerun.alreadyMigrated)
        assertNull(folderRerun.grant)
        assertTrue(store.activeGrantsFor(subjectOtherServer, baseWallMs + 20L).isEmpty())

        // 6. Legacy "registration" (unacknowledged) & clock-skewed active window are handled safely
        val unacked =
            store.migrateLegacyWindowState(
                subject = subjectA.copy(botProfile = "unacked-bot"),
                legacy = LegacyMobileWindowState(registrationState = "registration", legacyGrant = MobileActionGrant.Reminders),
                nowWallMs = baseWallMs,
            )
        assertTrue(unacked.requiresReauthorization && unacked.generationBumped && unacked.migratedGrants.isEmpty())
        val skewed =
            store.migrateLegacyWindowState(
                subject = subjectA.copy(botProfile = "skewed-bot"),
                legacy =
                    LegacyMobileWindowState(
                        registrationState = "registered",
                        legacyGrant = MobileActionGrant.Calendar,
                        acceptedAtWallMs = baseWallMs + 600_000L,
                        expiresAtWallMs = baseWallMs + 120_000L,
                        calendarId = "work",
                    ),
                nowWallMs = baseWallMs,
            )
        assertEquals(1, skewed.migratedGrants.size)
        assertTrue(skewed.migratedGrants.single().createdAtWallMs < skewed.migratedGrants.single().expiresAtWallMs!!)
    }

    @Test
    fun requestProcessorUnboundedRangeFullDetailsAndAutonomousLocationWorkWithZeroPrompts() =
        runBlocking {
            val (store, coordinator, engine) = newFixture()
            store.upsert(fullCalendarGrant(allCalendars = true, detailLevel = CalendarDetailLevel.FULL_DETAILS))
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.LOCATION,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    allowBackground = true,
                    createdAtWallMs = baseWallMs,
                ),
            )

            // Unbounded MobileRange handles >31 days (120 days) and >50 intervals (80 intervals) without failing!
            val longRange =
                MobileRange.unbounded(
                    start = 0L,
                    end = 120L * 86_400_000L,
                    zone = zone,
                    calendarIds = setOf("work", "personal"),
                )
            val eightyIntervals = List(80) { CalendarInterval(it * 10_000L, it * 10_000L + 5_000L) }
            val busyAnswer = longRange.answer(eightyIntervals)
            assertEquals("succeeded", busyAnswer.getString("status"))
            assertEquals(80, busyAnswer.getJSONObject("data").getJSONArray("busy").length())

            // Full details answer returns full titles, notes, locations, recurrence, reminders!
            val detailAnswer =
                longRange.answerDetails(
                    listOf(
                        MobileCalendarEventDetail(
                            id = "e1",
                            calendarId = "work",
                            title = "项目 A 评审",
                            start = 1_000L,
                            end = 7_200_000L,
                            location = "A301",
                            notes = "带季度数据",
                            recurrenceRule = "FREQ=WEEKLY;BYDAY=MO",
                            reminderMinutes = listOf(15),
                        ),
                    ),
                )
            assertEquals("full_details", detailAnswer.getJSONObject("data").getString("coverage"))
            assertEquals(
                "项目 A 评审",
                detailAnswer
                    .getJSONObject("data")
                    .getJSONArray("events")
                    .getJSONObject(0)
                    .getString("title"),
            )

            // Autonomous calendar + location read via MobileRequestProcessor runs with ZERO confirmation prompts!
            val prompts = AtomicInteger(0)
            val sampleFix =
                PhoneLocationFix(
                    latitude = 31.2304,
                    longitude = 121.4737,
                    accuracyMeters = 25f,
                    timestampMillis = baseWallMs,
                    elapsedNanos = 1_000_000L,
                )
            val cityPlace = requireNotNull(MobilePlace.city(sampleFix, "Shanghai"))
            val processor =
                MobileRequestProcessor(
                    alias = null,
                    clock = { 100_000L },
                    checkAccess = {},
                    confirm = {
                        prompts.incrementAndGet()
                        false
                    },
                    policy =
                        MobileReadPolicyConfig(
                            subject = subjectA,
                            policyEngine = engine,
                            coordinator = coordinator,
                            nowWallMs = { baseWallMs },
                            inForeground = { false },
                            autonomousLocationRead = { precision ->
                                assertEquals(LocationScopePrecision.APPROXIMATE, precision)
                                cityPlace
                            },
                            zone = { zone },
                        ),
                ) { range ->
                    assertEquals(setOf("work", "personal"), range.calendarIds)
                    range.answerDetails(emptyList())
                }

            val calTask =
                MobileTask(
                    id = "cal-120d",
                    lease = "1".repeat(32),
                    operation = "calendar.events",
                    arguments =
                        JSONObject()
                            .put("calendar_ids", JSONArray(listOf("work", "personal")))
                            .put("start", "2026-04-01T00:00:00Z")
                            .put("end", "2026-07-30T00:00:00Z")
                            .put("detail_level", "full_details"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            // Notice elapsed = 100_000 - 0 > 30s legacy cap — succeeds cleanly because replyBudgetMillis = Long.MAX_VALUE!
            val calRes = processor.process(calTask, started = 0L)
            assertEquals("succeeded", calRes.getString("status"))

            val locTask =
                MobileTask(
                    id = "loc-city",
                    lease = "2".repeat(32),
                    operation = "location.current",
                    arguments = JSONObject().put("precision", "city"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val locRes = processor.process(locTask, started = 0L)
            assertEquals("succeeded", locRes.getString("status"))
            assertEquals("Shanghai", locRes.getJSONObject("data").getString("city"))
            assertEquals(0, prompts.get())
        }

    @Test
    fun phoneFilePolicyAllowsAutonomousReadAndSaveInGrantedMultiFoldersAndBlocksUnselectedFolders() {
        val (store, coordinator, engine) = newFixture()
        val folderA = "content://com.android.externalstorage.documents/tree/primary%3AWork"
        val folderB = "content://com.android.externalstorage.documents/tree/primary%3ANotes"
        val folderOther = "content://com.android.externalstorage.documents/tree/primary%3ASecret"
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.FILES,
                allowedOperations =
                    setOf(
                        MobileOperationType.READ,
                        MobileOperationType.CREATE,
                        MobileOperationType.UPDATE,
                        MobileOperationType.EXECUTE,
                    ),
                dataScope =
                    MobileDataScope(
                        fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                        fileRoots = setOf(folderA, folderB),
                        allowMultiFileWrite = true,
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = true,
                allowScreenLocked = true,
                createdAtWallMs = baseWallMs,
            ),
        )
        val policyCtx =
            PhoneFilePolicyContext(
                subject = subjectA,
                policyEngine = engine,
                coordinator = coordinator,
                inForeground = { false },
                screenUnlocked = { false },
                nowWallMs = { baseWallMs },
            )
        val readReq = requireNotNull(PhoneFileRequest.parse("read_file", "Read plan.md", "plan.md", edit = true))
        val saveWrite = PhoneWrite("plan.md", "updated".encodeToByteArray(), "old".encodeToByteArray(), null)

        // Folder A & B: autonomous with 0 prompts for both read AND save (eliminating double confirmation!)
        val readDecision = evaluatePhoneFileAccess(folderA, folderEditable = true, readReq, policyCtx, "file-r1")
        assertTrue(readDecision is PhoneFileAccessDecision.AllowAutonomous)
        val saveDecision = evaluatePhoneFileSave(folderB, folderEditable = true, saveWrite, policyCtx, "file-w1", fileCount = 3)
        assertTrue(saveDecision is PhoneFileAccessDecision.AllowAutonomous)

        // Unselected folder: out-of-scope -> prompts user!
        val outsideDecision = evaluatePhoneFileAccess(folderOther, folderEditable = true, readReq, policyCtx, "file-r2")
        assertTrue(outsideDecision is PhoneFileAccessDecision.PromptUser && outsideDecision.reason == ConfirmationReason.OUT_OF_SCOPE)

        // Revoke FILES -> immediately stops autonomous access
        coordinator.revokeCapability(subjectA, MobileCapability.FILES, baseWallMs + 10L)
        val afterRevoke = evaluatePhoneFileAccess(folderA, folderEditable = true, readReq, policyCtx, "file-r3")
        assertTrue(afterRevoke is PhoneFileAccessDecision.PromptUser && afterRevoke.reason == ConfirmationReason.NO_GRANT)
    }

    @Test
    fun connectorWireRegistrationCombinesMultiGrantsExactUpstreamScopesAndFeatures() {
        val (store, _, _) = newFixture()
        store.upsert(fullCalendarGrant(calendarIds = setOf("work", "personal")))
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.REMINDERS,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(allReminders = true, allowRecurringReminders = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.LOCATION,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.PRECISE),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.CONTACTS,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(contactFields = setOf("phone", "email", "ignored_field")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.HEALTH,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope =
                    MobileDataScope(
                        healthReadMetrics = setOf("steps", "workouts", "stand_minutes"),
                        healthWriteMetrics = setOf("water", "weight"),
                    ),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )

        val wire =
            ConnectorWireRegistration.fromActiveGrants(
                grants = store.activeGrantsFor(subjectA, baseWallMs),
                writableCalendarIds = setOf("work", "personal"),
            )
        assertEquals(
            setOf(
                "calendar.read",
                "calendar.write",
                "reminders.read",
                "reminders.write",
                "alarms.manage",
                "location.read",
                "contacts.read",
                "health.read",
                "health.write",
            ),
            wire.grants,
        )
        assertEquals(setOf("reminders.query", "reminders.update"), wire.features)
        assertEquals(setOf("phone", "email"), wire.contactFields)
        // stand_minutes is filtered out because Android Health Connect does not provide it
        assertEquals(setOf("steps", "workouts"), wire.healthMetrics)
        assertEquals(setOf("water", "weight"), wire.healthWriteMetrics)

        val payload = wire.toJson(token = "t".repeat(40))
        assertEquals(9, payload.getJSONArray("grants").length())
        assertEquals(2, payload.getJSONObject("scope").getJSONArray("calendar_ids").length())
        assertEquals(2, payload.getJSONArray("features").length())

        // Scope-churn guard (#41): local-only changes skip redundant PUT, additive changes defer during in-flight,
        // and narrowing/revocation syncs immediately!
        val sameWireDifferentOrder =
            wire.copy(
                grants = wire.grants.reversed().toSet(),
                calendarAliases = wire.calendarAliases.reversed(),
            )
        assertEquals(
            ConnectorWireSyncAction.SKIP_UNCHANGED,
            sameWireDifferentOrder.planRemoteSync(previous = wire, hasInFlightRequests = true),
        )
        val expanded = wire.copy(healthMetrics = wire.healthMetrics + "sleep")
        assertEquals(
            ConnectorWireSyncAction.DEFER_UNTIL_IDLE,
            expanded.planRemoteSync(previous = wire, hasInFlightRequests = true),
        )
        assertEquals(
            ConnectorWireSyncAction.SYNC_IMMEDIATELY,
            expanded.planRemoteSync(previous = wire, hasInFlightRequests = false),
        )
        val narrowed = wire.copy(grants = wire.grants - "calendar.write")
        assertEquals(
            ConnectorWireSyncAction.SYNC_IMMEDIATELY,
            narrowed.planRemoteSync(previous = wire, hasInFlightRequests = true),
        )
        assertEquals(
            ConnectorWireSyncAction.SYNC_IMMEDIATELY,
            ConnectorWireRegistration.empty().planRemoteSync(previous = wire, hasInFlightRequests = true),
        )
    }

    @Test
    fun dstAmbiguousLocalAlarmTriggersSubstantiveAmbiguityInsteadOfSilentGuessing() {
        val nyZone = ZoneId.of("America/New_York")
        val dstSpringForward = Instant.parse("2026-03-08T06:00:00Z")
        val task =
            MobileTask(
                id = "alarm-dst",
                lease = "1".repeat(32),
                operation = "alarms.create",
                arguments = JSONObject().put("time", "02:30").put("label", "早起"),
                expiresAt = (dstSpringForward.epochSecond + 600).toDouble(),
            )
        val parsed = requireNotNull(task.parseScopedAction(dstSpringForward, nyZone))
        assertNotNull(parsed.substantiveAmbiguity)
        assertTrue(parsed.substantiveAmbiguity!!.contains("夏令时"))

        val (store, coordinator, engine) = newFixture { dstSpringForward.toEpochMilli() }
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.REMINDERS,
                allowedOperations = setOf(MobileOperationType.CREATE),
                dataScope = MobileDataScope(allReminders = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = dstSpringForward.toEpochMilli(),
            ),
        )
        val decision = engine.evaluate(parsed.toAccessRequest(subjectA, task, dstSpringForward.toEpochMilli()))
        assertTrue(
            decision is MobileGrantDecision.RequireConfirmation &&
                decision.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
        )
    }

    @Test
    fun persistentRegistrationLiftsFirstSendHoldAndViewFormattersRenderAccurately() {
        assertTrue(mobileDiscoveryNotice(persistentRegistration = true, receiverReady = true).contains("持续登记"))

        val grant = fullCalendarGrant()
        val zhContext = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        assertEquals("持续至主动撤销", formatGrantDurationSummary(grant, baseWallMs, context = zhContext))
        assertEquals("读取 / 创建", formatOperationSummary(grant.allowedOperations, context = zhContext))
        assertTrue(formatScopeSummary(MobileCapability.CALENDAR, grant.dataScope, context = zhContext).contains("完整日程详情"))
        assertTrue(formatGrantStatusBadge(grant, baseWallMs, context = zhContext).contains("范围内自动执行"))
        assertEquals(
            "撤权已停",
            formatLedgerStatusLabel(
                zhContext,
                MobileExecutionStatus.CANCELLED_BY_REVOCATION,
            ),
        )
    }

    @Test
    fun updateGrantToDenyOrNarrowScopeCancelsInFlightAndRejectsResurrectingRevokedGrantId() {
        val (store, coordinator, _) = newFixture()
        val grant = store.upsert(fullCalendarGrant(calendarIds = setOf("work", "personal")))
        val cancelled = AtomicInteger(0)
        val req =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.CREATE,
                actionName = "calendar.create",
                requestId = "narrow-1",
                nowWallMs = baseWallMs,
                requestedCalendarIds = setOf("personal"),
            )
        val handle =
            requireNotNull(
                coordinator.begin(req, grant, autonomous = true, scopeSummary = "删除日程", onCancel = { cancelled.incrementAndGet() }),
            )
        assertTrue(coordinator.isHandleValid(handle, baseWallMs))

        // Narrowing grant to remove "personal" immediately cancels the in-flight handle!
        val narrowed = grant.copy(dataScope = grant.dataScope.copy(calendarIds = setOf("work")))
        val (_, cancelCount) = coordinator.updateGrant(narrowed, baseWallMs + 100L)
        assertEquals(1, cancelCount)
        assertEquals(1, cancelled.get())
        assertFalse(coordinator.isHandleValid(handle, baseWallMs + 100L))

        // Editing to DENY makes isGrantStillActive return false and cancels in-flight handle!
        val workReq = req.copy(requestId = "deny-1", requestedCalendarIds = setOf("work"))
        val handle2 = requireNotNull(coordinator.begin(workReq, narrowed, autonomous = true, scopeSummary = "工作日程"))
        val denied = narrowed.copy(duration = MobileGrantDuration.DENY)
        val (savedDeny, cancelCount2) = coordinator.updateGrant(denied, baseWallMs + 200L)
        assertEquals(1, cancelCount2)
        assertFalse(store.isGrantStillActive(subjectA, savedDeny.grantId, baseWallMs + 200L))
        assertFalse(coordinator.isHandleValid(handle2, baseWallMs + 200L))

        // Tightening AUTO_IN_SCOPE -> ALWAYS_ASK also cancels autonomous in-flight handle
        val freshGrant = store.upsert(fullCalendarGrant(calendarIds = setOf("work")))
        val autoReq = req.copy(requestId = "tighten-1", requestedCalendarIds = setOf("work"))
        val handle3 = requireNotNull(coordinator.begin(autoReq, freshGrant, autonomous = true, scopeSummary = "自动"))
        // Remove the DENY first by revoking it so freshGrant is active
        coordinator.revokeGrant(subjectA, savedDeny.grantId, baseWallMs + 250L)
        val (_, cancelCount3) =
            coordinator.updateGrant(
                freshGrant.copy(confirmationMode = MobileConfirmationMode.ALWAYS_ASK),
                baseWallMs + 300L,
            )
        assertEquals(1, cancelCount3)
        assertFalse(coordinator.isHandleValid(handle3, baseWallMs + 300L))

        // Attempting to resurrect a revoked grantId via upsert() MUST fail!
        assertTrue(runCatching { store.upsert(savedDeny.copy(revokedAtWallMs = null)) }.isFailure)
    }

    @Test
    fun revokedRequestTombstonesSurviveProcessRestartAcrossStoreAndCoordinatorRecreation() {
        val sharedStorage = InMemoryMobileGrantStorage()
        var wallMs = baseWallMs
        val store1 = MobileGrantStore(sharedStorage) { wallMs }
        val coord1 = MobileExecutionCoordinator(store1) { wallMs }
        val grant = store1.upsert(fullCalendarGrant())
        val req =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.CREATE,
                actionName = "calendar.create",
                requestId = "persist-revoked-req",
                nowWallMs = wallMs,
                requestedCalendarIds = setOf("work"),
            )
        requireNotNull(coord1.begin(req, grant, autonomous = true, scopeSummary = "日程"))
        assertEquals(1, coord1.revokeGrant(subjectA, grant.grantId, wallMs + 50L))

        // Simulate full process restart: brand-new Store, Coordinator, and PolicyEngine reading same storage
        wallMs += 24L * 3_600_000L // 24 hours later (within bridge.db 24h window and 48h tombstone TTL)
        val store2 = MobileGrantStore(sharedStorage) { wallMs }
        val coord2 = MobileExecutionCoordinator(store2) { wallMs }
        val engine2 = MobileGrantPolicyEngine(store2, coord2)
        store2.upsert(fullCalendarGrant()) // User re-grants after restart

        val decision = engine2.evaluate(req.copy(nowWallMs = wallMs))
        assertTrue(decision is MobileGrantDecision.Deny && decision.reason == DenialReason.REVOKED)
        assertNull(coord2.begin(req.copy(nowWallMs = wallMs), null, autonomous = false, scopeSummary = "replay"))

        // Fresh requestId succeeds under re-granted policy
        val freshDecision = engine2.evaluate(req.copy(requestId = "fresh-after-restart", nowWallMs = wallMs))
        assertTrue(freshDecision is MobileGrantDecision.AllowAutonomous)
    }

    @Test
    fun omittedCalendarIdsMultiListIdsAndMissingMutationCalendarFailClosedWithoutScopeLeak() =
        runBlocking {
            val (store, coordinator, engine) = newFixture()
            store.upsert(
                fullCalendarGrant(
                    calendarIds = setOf("work"),
                    allCalendars = false,
                    detailLevel = CalendarDetailLevel.FULL_DETAILS,
                ),
            )

            // 1. Omitted calendar_ids populates authorized calendarIds so answerDetails NEVER leaks "personal"!
            val omittedTask =
                MobileTask(
                    id = "cal-omitted",
                    lease = "1".repeat(32),
                    operation = "calendar.events",
                    arguments =
                        JSONObject()
                            .put("start", "2026-04-01T00:00:00Z")
                            .put("end", "2026-04-10T00:00:00Z"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val allEvents =
                listOf(
                    MobileCalendarEventDetail("e1", "work", "工作会议", baseWallMs + 1_000L, baseWallMs + 3_600_000L),
                    MobileCalendarEventDetail("e2", "personal", "私人安排", baseWallMs + 1_000L, baseWallMs + 3_600_000L),
                )
            val processor =
                MobileRequestProcessor(
                    alias = null,
                    clock = { 0L },
                    checkAccess = {},
                    confirm = { error("should be autonomous") },
                    policy =
                        MobileReadPolicyConfig(
                            subject = subjectA,
                            policyEngine = engine,
                            coordinator = coordinator,
                            nowWallMs = { baseWallMs },
                            zone = { zone },
                        ),
                ) { range ->
                    assertEquals(setOf("work"), range.calendarIds)
                    assertFalse(range.allCalendars)
                    range.answerDetails(allEvents)
                }
            val result = processor.process(omittedTask, started = 0L)
            val returned = result.getJSONObject("data").getJSONArray("events")
            assertEquals(1, returned.length())
            assertEquals("work", returned.getJSONObject(0).getString("calendar_id"))

            // 2. calendar.delete is no longer supported on upstream connector V2 (parseScopedAction returns null).
            val deleteWithoutCal =
                MobileTask(
                    id = "del-no-cal",
                    lease = "1".repeat(32),
                    operation = "calendar.delete",
                    arguments = JSONObject().put("event_id", "ev-9"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            assertNull(deleteWithoutCal.parseScopedAction(baseInstant, zone))

            // 3. reminders.list with 2+ list_ids checks ALL ids (never bypassed by singleOrNull!)
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.REMINDERS,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(allReminders = false, reminderListIds = setOf("list-work")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
            val multiListTask =
                MobileTask(
                    id = "rem-multi",
                    lease = "1".repeat(32),
                    operation = "reminders.list",
                    arguments = JSONObject().put("list_ids", JSONArray(listOf("list-work", "list-secret"))),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val parsedRem = requireNotNull(multiListTask.parseScopedAction(baseInstant, zone))
            val remDecision = engine.evaluate(parsedRem.toAccessRequest(subjectA, multiListTask, baseWallMs))
            assertTrue(
                remDecision is MobileGrantDecision.RequireConfirmation &&
                    remDecision.reason == ConfirmationReason.OUT_OF_SCOPE,
            )
        }

    @Test
    fun partialCapabilityRevocationDoesNotKillUnrelatedActiveCapabilities() {
        val (store, coordinator, _) = newFixture()
        val calGrant = store.upsert(fullCalendarGrant())
        val remGrant =
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.REMINDERS,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(allReminders = true),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
        val calReq =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.READ,
                actionName = "calendar.events",
                requestId = "active-cal",
                nowWallMs = baseWallMs,
                requestedCalendarIds = setOf("work"),
            )
        val remReq =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.REMINDERS,
                operation = MobileOperationType.READ,
                actionName = "reminders.list",
                requestId = "active-rem",
                nowWallMs = baseWallMs,
            )
        val calCancelled = AtomicInteger(0)
        val remCancelled = AtomicInteger(0)
        val calHandle =
            requireNotNull(coordinator.begin(calReq, calGrant, true, "日历", onCancel = { calCancelled.incrementAndGet() }))
        val remHandle =
            requireNotNull(coordinator.begin(remReq, remGrant, true, "提醒", onCancel = { remCancelled.incrementAndGet() }))

        // Revoking REMINDERS cancels ONLY remHandle; calHandle remains completely valid!
        assertEquals(1, coordinator.revokeCapability(subjectA, MobileCapability.REMINDERS, baseWallMs + 50L))
        assertEquals(1, remCancelled.get())
        assertEquals(0, calCancelled.get())
        assertFalse(coordinator.isHandleValid(remHandle, baseWallMs + 50L))
        assertTrue(coordinator.isHandleValid(calHandle, baseWallMs + 50L))
    }

    @Test
    fun omittedUpstreamDetailAndPrecisionSucceedUnderBusyOnlyAndApproximateAndWireHonorsAllCalendarsAndDeny() =
        runBlocking {
            val (store, coordinator, engine) = newFixture()
            store.upsert(
                fullCalendarGrant(
                    calendarIds = emptySet(),
                    allCalendars = true,
                    detailLevel = CalendarDetailLevel.BUSY_ONLY,
                ),
            )
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.LOCATION,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )

            // Omitted detail_level on calendar.events succeeds autonomously against BUSY_ONLY grant!
            val calTask =
                MobileTask(
                    id = "up-cal",
                    lease = "1".repeat(32),
                    operation = "calendar.events",
                    arguments = JSONObject().put("start", "2026-04-01T00:00:00Z").put("end", "2026-04-02T00:00:00Z"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val parsedCal = requireNotNull(calTask.parseScopedAction(baseInstant, zone))
            assertNull(parsedCal.requestedCalendarDetails)
            assertTrue(engine.evaluate(parsedCal.toAccessRequest(subjectA, calTask, baseWallMs)) is MobileGrantDecision.AllowAutonomous)

            // Omitted precision on location.current succeeds autonomously against APPROXIMATE grant, and errors clean up handle!
            val locTask =
                MobileTask(
                    id = "up-loc-err",
                    lease = "1".repeat(32),
                    operation = "location.current",
                    arguments = JSONObject(),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val processor =
                MobileRequestProcessor(
                    alias = null,
                    clock = { 0L },
                    checkAccess = {},
                    confirm = { error("should be autonomous") },
                    policy =
                        MobileReadPolicyConfig(
                            subject = subjectA,
                            policyEngine = engine,
                            coordinator = coordinator,
                            nowWallMs = { baseWallMs },
                            autonomousLocationRead = { precision ->
                                assertEquals(LocationScopePrecision.APPROXIMATE, precision)
                                throw IllegalStateException("GPS failed")
                            },
                            zone = { zone },
                        ),
                ) { error("unused") }
            val locErrResult = processor.process(locTask, started = 0L)
            assertEquals("failed", locErrResult.getString("status"))
            assertEquals(0, coordinator.activeCount()) // Zero leaked handles!

            // Wire registration expands allCalendars=true against availableCalendarIds AND subtracts DENY grants!
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.CREATE, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.DENY,
                    createdAtWallMs = baseWallMs,
                ),
            )
            val wire =
                ConnectorWireRegistration.fromActiveGrants(
                    grants = store.activeGrantsFor(subjectA, baseWallMs),
                    availableCalendarIds = setOf("cal-a", "cal-b"),
                )
            assertTrue("calendar.read" in wire.grants)
            assertFalse("calendar.write" in wire.grants)
            assertEquals(setOf("cal-a", "cal-b"), wire.calendarAliases.map { it.id }.toSet())
        }

    @Test
    fun phoneFileLeaseRemainsRunningUntilFinishAndCancelsOnMidFlightRevocation() {
        val (store, coordinator, engine) = newFixture()
        val folderRoot = "content://com.android.externalstorage.documents/tree/primary%3AWork"
        store.upsert(
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf(folderRoot)),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            ),
        )
        val revokedCallbackCount = AtomicInteger(0)
        val policyCtx =
            PhoneFilePolicyContext(
                subject = subjectA,
                policyEngine = engine,
                coordinator = coordinator,
                nowWallMs = { baseWallMs },
                onCancelActive = { revokedCallbackCount.incrementAndGet() },
            )
        val req = requireNotNull(PhoneFileRequest.parse("read_file", "Read a.txt", "a.txt", edit = true))
        val decision =
            evaluatePhoneFileAccess(folderRoot, folderEditable = true, req, policyCtx, "lease-req-1")
                as PhoneFileAccessDecision.AllowAutonomous
        val lease =
            PhoneFileExecutionLease(
                allowed = true,
                autonomous = true,
                requestId = "lease-req-1",
                handle = decision.handle,
                coordinator = coordinator,
                nowWallMs = { baseWallMs },
            )
        // Handle stays RUNNING while executing (NOT prematurely marked SUCCEEDED!)
        assertEquals(1, coordinator.activeCount())
        assertTrue(lease.isStillValid())

        // Revoking FILES mid-flight cancels handle & fires callback immediately!
        assertEquals(1, coordinator.revokeCapability(subjectA, MobileCapability.FILES, baseWallMs + 10L))
        assertEquals(1, revokedCallbackCount.get())
        assertFalse(lease.isStillValid())
        assertEquals(0, coordinator.activeCount())
        assertEquals(MobileExecutionStatus.CANCELLED_BY_REVOCATION, coordinator.entriesFor(subjectA).first().status)
    }

    @Test
    fun permanentRevocationAndSameNameRepairStartEmptyWithoutRestoringHighRiskGrants() {
        val (store, coordinator, _) = newFixture()
        val metadata = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
        store.upsert(fullCalendarGrant(subject = subjectA, allowBackground = true, allowScreenLocked = true))
        store.upsert(fullCalendarGrant(subject = subjectOtherBot, allowBackground = true, allowScreenLocked = false))

        assertTrue(hasPersistentBackgroundGrant(store, subjectA, baseWallMs))
        assertTrue(hasPersistentBackgroundGrant(store, subjectOtherBot, baseWallMs))

        // Permanent revocation clears subjectA grants without touching subjectOtherBot.
        coordinator.revokeSubject(subjectA, baseWallMs + 10L)
        assertTrue(store.activeGrantsFor(subjectA, baseWallMs + 10L).isEmpty())
        assertTrue(ConnectorWireRegistration.fromActiveGrants(store.activeGrantsFor(subjectA, baseWallMs + 10L)).grants.isEmpty())
        assertFalse(hasPersistentBackgroundGrant(store, subjectA, baseWallMs + 10L))
        assertTrue(hasPersistentBackgroundGrant(store, subjectOtherBot, baseWallMs + 10L))

        // Retiring subjectA (e.g., same-name Bot rebuild) leaves subjectOtherBot untouched and re-pairs empty.
        retireMobileSubjects(
            exit = MobileProfileExit(subjectA.normalizedOrigin, subjectA.accountIdentity) { it == subjectA.botProfile },
            store = store,
            metadata = metadata,
            registrations = listOf(subjectA),
        )
        assertTrue(store.isRetired(subjectA))
        assertFalse(store.isRetired(subjectOtherBot))
        val gen = store.subjectGenerationFor(subjectA)
        store.pairedEmpty(subjectA, gen)
        assertFalse(store.isRetired(subjectA))
        assertTrue(store.activeGrantsFor(subjectA, baseWallMs + 20L).isEmpty())
        assertFalse(hasPersistentBackgroundGrant(store, subjectA, baseWallMs + 20L))
    }

    @Test
    fun hasAnyPermittingGrantReflectsActiveRevokedDenyAndRetiredStates() {
        val (store, coordinator, _) = newFixture()
        assertFalse(hasAnyPermittingGrant(store, subjectA, baseWallMs))

        store.upsert(fullCalendarGrant(subject = subjectA, allowBackground = false))
        assertTrue(hasAnyPermittingGrant(store, subjectA, baseWallMs))

        // DENY on the only granted capability causes hasAnyPermittingGrant to return false.
        val deny =
            store.upsert(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = emptySet(),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    duration = MobileGrantDuration.DENY,
                    createdAtWallMs = baseWallMs,
                ),
            )
        assertFalse(hasAnyPermittingGrant(store, subjectA, baseWallMs))

        // Revoking DENY restores permitting state; revoking subject clears it immediately.
        coordinator.revokeGrant(subjectA, deny.grantId, baseWallMs + 10L)
        assertTrue(hasAnyPermittingGrant(store, subjectA, baseWallMs + 10L))
        coordinator.revokeSubject(subjectA, baseWallMs + 20L)
        assertFalse(hasAnyPermittingGrant(store, subjectA, baseWallMs + 20L))
    }

    @Test
    fun singleCalendarCreateWithoutCalendarIdMatchesScopeWhileMultiCalendarAndUpdateDeleteFailClosed() {
        val (store, _, engine) = newFixture()
        store.upsert(fullCalendarGrant(calendarIds = setOf("cal-only"), allCalendars = false))

        // Single authorized calendar: omitting calendar_id on calendar.create is unambiguous and in-scope.
        val createWithoutCal =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.CREATE,
                actionName = "calendar.create",
                requestId = "single-create-omit",
                nowWallMs = baseWallMs,
                requestedCalendarIds = emptySet(),
            )
        assertTrue(engine.evaluate(createWithoutCal) is MobileGrantDecision.AllowAutonomous)

        // Unsupported calendar.update / calendar.delete fail closed as EXPLICITLY_DENIED without prompting.
        val updateWithoutCal =
            createWithoutCal.copy(
                operation = MobileOperationType.UPDATE,
                actionName = "calendar.update",
                requestId = "single-upd-omit",
            )
        val updateDecision = engine.evaluate(updateWithoutCal)
        assertTrue(updateDecision is MobileGrantDecision.Deny && updateDecision.reason == DenialReason.EXPLICITLY_DENIED)

        val deleteWithoutCal =
            createWithoutCal.copy(
                operation = MobileOperationType.DELETE,
                actionName = "calendar.delete",
                requestId = "single-del-omit",
            )
        val deleteDecision = engine.evaluate(deleteWithoutCal)
        assertTrue(deleteDecision is MobileGrantDecision.Deny && deleteDecision.reason == DenialReason.EXPLICITLY_DENIED)

        // Multiple authorized calendars: omitting calendar_id on calendar.create is ambiguous -> OutOfScope.
        val (storeMulti, _, engineMulti) = newFixture()
        storeMulti.upsert(fullCalendarGrant(calendarIds = setOf("cal-1", "cal-2"), allCalendars = false))
        val multiCreateDecision = engineMulti.evaluate(createWithoutCal.copy(requestId = "multi-create-omit"))
        assertTrue(
            multiCreateDecision is MobileGrantDecision.RequireConfirmation && multiCreateDecision.reason == ConfirmationReason.OUT_OF_SCOPE,
        )
    }

    @Test
    fun wireRegistrationRespectsReadOnlyCalendarsCreateOnlyWriteDuringTaskExclusionAndMinimalReminderFeatures() {
        // 1. UPDATE/DELETE-only calendar grant must NOT emit calendar.write (2.0.4 only supports calendar.create).
        val updateDeleteOnly =
            fullCalendarGrant(
                operations = setOf(MobileOperationType.UPDATE, MobileOperationType.DELETE),
                calendarIds = setOf("cal-rw"),
            )
        val wireUpdateDelete = ConnectorWireRegistration.fromActiveGrants(listOf(updateDeleteOnly))
        assertTrue(wireUpdateDelete.grants.isEmpty())
        assertTrue(wireUpdateDelete.calendarAliases.isEmpty())

        val readUpdateDelete =
            fullCalendarGrant(
                operations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                calendarIds = setOf("cal-rw"),
            )
        val wireReadNoCreate = ConnectorWireRegistration.fromActiveGrants(listOf(readUpdateDelete))
        assertEquals(setOf("calendar.read"), wireReadNoCreate.grants)
        assertFalse(wireReadNoCreate.calendarAliases.single().writable)

        // 2. Read-only calendar must NOT emit calendar.write even when CREATE is granted.
        val readCreateGrant =
            fullCalendarGrant(
                operations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                calendarIds = setOf("cal-ro"),
            )
        val wireReadOnlyCal =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(readCreateGrant),
                writableCalendarIds = setOf("cal-rw"),
            )
        assertEquals(setOf("calendar.read"), wireReadOnlyCal.grants)
        assertEquals(1, wireReadOnlyCal.calendarAliases.size)
        assertFalse(wireReadOnlyCal.calendarAliases.single().writable)

        // Write-only on a read-only calendar emits nothing at all.
        val createOnlyReadOnlyCal =
            fullCalendarGrant(
                operations = setOf(MobileOperationType.CREATE),
                calendarIds = setOf("cal-ro"),
            )
        val wireEmptyRo =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(createOnlyReadOnlyCal),
                writableCalendarIds = setOf("cal-rw"),
            )
        assertTrue(wireEmptyRo.grants.isEmpty())
        assertTrue(wireEmptyRo.calendarAliases.isEmpty())

        // Mixed writable + read-only calendars report accurate per-calendar writable flags.
        val mixedAllCals =
            fullCalendarGrant(
                operations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                calendarIds = emptySet(),
                allCalendars = true,
            )
        val wireMixed =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(mixedAllCals),
                availableCalendarIds = setOf("cal-rw", "cal-ro"),
                writableCalendarIds = setOf("cal-rw"),
            )
        assertEquals(setOf("calendar.read", "calendar.write"), wireMixed.grants)
        val byId = wireMixed.calendarAliases.associateBy { it.id }
        assertEquals(true, byId["cal-rw"]?.writable)
        assertEquals(false, byId["cal-ro"]?.writable)

        // Resolver marking a calendar read-only also prevents calendar.write even when writableCalendarIds is null.
        val wireResolverRo =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(readCreateGrant),
                calendarAliasResolver = { id, _ -> ConnectorCalendarAlias(id, "只读节假日", writable = false) },
            )
        assertEquals(setOf("calendar.read"), wireResolverRo.grants)
        assertFalse(wireResolverRo.calendarAliases.single().writable)

        // 3. DURING_TASK grants are excluded from connector v2.0.4 wire (no task_id/session_id in 2.0.4).
        val duringTaskCal =
            fullCalendarGrant(
                duration = MobileGrantDuration.DURING_TASK,
                boundTaskId = "task-local-1",
            )
        val wireDuringTask = ConnectorWireRegistration.fromActiveGrants(listOf(duringTaskCal))
        assertTrue(wireDuringTask.grants.isEmpty())
        assertTrue(wireDuringTask.calendarAliases.isEmpty())

        // 4. REMINDERS emits minimal grants & features per operation (DELETE only -> alarms.manage, CREATE only -> no reminders.update).
        fun remGrant(ops: Set<MobileOperationType>) =
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.REMINDERS,
                allowedOperations = ops,
                dataScope = MobileDataScope(allReminders = true),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            )
        val remDeleteOnly = ConnectorWireRegistration.fromActiveGrants(listOf(remGrant(setOf(MobileOperationType.DELETE))))
        assertEquals(setOf("alarms.manage"), remDeleteOnly.grants)
        assertTrue(remDeleteOnly.features.isEmpty())

        val remCreateOnly = ConnectorWireRegistration.fromActiveGrants(listOf(remGrant(setOf(MobileOperationType.CREATE))))
        assertEquals(setOf("reminders.write", "alarms.manage"), remCreateOnly.grants)
        assertEquals(setOf("reminders.query"), remCreateOnly.features)

        val remUpdateOnly = ConnectorWireRegistration.fromActiveGrants(listOf(remGrant(setOf(MobileOperationType.UPDATE))))
        assertEquals(setOf("reminders.write"), remUpdateOnly.grants)
        assertEquals(setOf("reminders.update"), remUpdateOnly.features)

        // 5. FILES, NOTIFICATIONS, DEVICE_EXECUTION never map to connector wire.
        val nonConnectorGrants =
            listOf(
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.FILES,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf("content://tree/a")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.NOTIFICATIONS,
                    allowedOperations = setOf(MobileOperationType.SEND),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
                MobileCapabilityGrant(
                    subject = subjectA,
                    capability = MobileCapability.DEVICE_EXECUTION,
                    allowedOperations = setOf(MobileOperationType.EXECUTE),
                    dataScope = MobileDataScope(),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = baseWallMs,
                ),
            )
        assertTrue(ConnectorWireRegistration.fromActiveGrants(nonConnectorGrants).grants.isEmpty())
    }

    @Test
    fun editorGrantSanitizationPreventsDenyInheritanceEnforcesLockDependencyAndRejectsUnsupportedDuringTask() {
        // 1. Saving DENY strips all previous ops, scope, overrides, confirmation mode, and bg/lock flags.
        val denied =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    duration = MobileGrantDuration.DENY,
                    selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.DELETE),
                    dataScope =
                        MobileDataScope(
                            allCalendars = true,
                            calendarIds = setOf("cal-1"),
                            calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS,
                        ),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    operationConfirmationOverrides = mapOf(MobileOperationType.DELETE to MobileConfirmationMode.ALWAYS_ASK),
                    allowBackground = true,
                    allowScreenLocked = true,
                    nowWallMs = baseWallMs,
                ),
            )
        assertEquals(MobileGrantDuration.DENY, denied.duration)
        assertTrue(denied.allowedOperations.isEmpty())
        assertEquals(MobileDataScope(), denied.dataScope)
        assertEquals(MobileConfirmationMode.ALWAYS_ASK, denied.confirmationMode)
        assertTrue(denied.operationConfirmationOverrides.isEmpty())
        assertFalse(denied.allowBackground)
        assertFalse(denied.allowScreenLocked)

        // 2. allowScreenLocked requires allowBackground in editor sanitization, JSON deserialization, and policy engine.
        val lockWithoutBg =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(calendarIds = setOf("cal-1")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    allowBackground = false,
                    allowScreenLocked = true,
                    nowWallMs = baseWallMs,
                ),
            )
        assertFalse(lockWithoutBg.allowBackground)
        assertFalse(lockWithoutBg.allowScreenLocked)

        val brokenJson =
            fullCalendarGrant(allowBackground = false, allowScreenLocked = true).toJson()
        val parsed = requireNotNull(MobileCapabilityGrant.fromJson(brokenJson))
        assertFalse(parsed.allowBackground)
        assertFalse(parsed.allowScreenLocked)

        val (store, _, engine) = newFixture()
        store.upsert(fullCalendarGrant(allowBackground = false, allowScreenLocked = true))
        val lockedDecision =
            engine.evaluate(
                MobileActionAccessRequest(
                    subject = subjectA,
                    capability = MobileCapability.CALENDAR,
                    operation = MobileOperationType.READ,
                    actionName = "calendar.events",
                    requestId = "locked-no-bg",
                    nowWallMs = baseWallMs,
                    requestedCalendarIds = setOf("work"),
                    inForeground = true,
                    screenUnlocked = false,
                ),
            )
        assertTrue(
            lockedDecision is MobileGrantDecision.RequireConfirmation &&
                lockedDecision.reason == ConfirmationReason.SCREEN_LOCKED_NOT_ALLOWED,
        )

        // 3. LOCATION and FILES clamp background & lockscreen to false due to OS/PhoneBridge constraints.
        val locGrant =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.LOCATION,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    allowBackground = true,
                    allowScreenLocked = true,
                    nowWallMs = baseWallMs,
                ),
            )
        assertFalse(locGrant.allowBackground)
        assertFalse(locGrant.allowScreenLocked)

        val filesGrant =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.FILES,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf("content://tree/a")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    allowBackground = true,
                    allowScreenLocked = true,
                    nowWallMs = baseWallMs,
                ),
            )
        assertFalse(filesGrant.allowBackground)
        assertFalse(filesGrant.allowScreenLocked)

        // 4. DURING_TASK is rejected on connector capabilities (never silently replaced with permanent),
        //    and allowed on FILES only when hostProvidesTaskLifecycle == true with a non-blank taskId.
        assertFalse(supportsDuringTaskDuration(MobileCapability.CALENDAR, "task-1", hostProvidesTaskLifecycle = true))
        assertNull(
            buildSanitizedEditorGrant(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                duration = MobileGrantDuration.DURING_TASK,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(calendarIds = setOf("cal-1")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                nowWallMs = baseWallMs,
                boundTaskId = "task-1",
                hostProvidesTaskLifecycle = true,
            ),
        )
        assertFalse(supportsDuringTaskDuration(MobileCapability.FILES, "task-1", hostProvidesTaskLifecycle = false))
        assertTrue(supportsDuringTaskDuration(MobileCapability.FILES, "task-1", hostProvidesTaskLifecycle = true))
        val filesDuringTask =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.FILES,
                    duration = MobileGrantDuration.DURING_TASK,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS, fileRoots = setOf("content://tree/a")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    nowWallMs = baseWallMs,
                    boundTaskId = "task-1",
                    boundSessionId = "sess-1",
                    hostProvidesTaskLifecycle = true,
                ),
            )
        assertEquals(MobileGrantDuration.DURING_TASK, filesDuringTask.duration)
        assertEquals("task-1", filesDuringTask.boundTaskId)

        // 5. Unavailable capabilities cannot build grants; REMINDERS clamps allowSystemReminders=false.
        assertNull(
            buildSanitizedEditorGrant(
                subject = subjectA,
                capability = MobileCapability.NOTIFICATIONS,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                selectedOperations = setOf(MobileOperationType.SEND),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                nowWallMs = baseWallMs,
            ),
        )
        assertNull(
            buildSanitizedEditorGrant(
                subject = subjectA,
                capability = MobileCapability.DEVICE_EXECUTION,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                selectedOperations = setOf(MobileOperationType.EXECUTE),
                dataScope = MobileDataScope(),
                confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                nowWallMs = baseWallMs,
            ),
        )
        val remGrant =
            requireNotNull(
                buildSanitizedEditorGrant(
                    subject = subjectA,
                    capability = MobileCapability.REMINDERS,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(allReminders = true, allowSystemReminders = true),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                    nowWallMs = baseWallMs,
                ),
            )
        assertFalse(remGrant.dataScope.allowSystemReminders)
    }

    @Test
    fun nonV2ServerPreservesLocalFilesChannelAndSeparatesUnavailableCapabilities() {
        assertEquals(
            CapabilityAvailabilityState.LOCAL_ONLY_WITHOUT_V2,
            resolveCapabilityAvailability(MobileCapability.FILES, SharingAvailability.NotSupported),
        )
        assertEquals(
            CapabilityAvailabilityState.LOCAL_ONLY_WITHOUT_V2,
            resolveCapabilityAvailability(MobileCapability.FILES, SharingAvailability.ReadOnly),
        )
        assertEquals(
            CapabilityAvailabilityState.READ_ONLY_V202,
            resolveCapabilityAvailability(MobileCapability.CALENDAR, SharingAvailability.ReadOnly),
        )
        assertEquals(
            CapabilityAvailabilityState.READ_ONLY_V202,
            resolveCapabilityAvailability(MobileCapability.LOCATION, SharingAvailability.ReadOnly),
        )
        assertEquals(
            CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE,
            resolveCapabilityAvailability(MobileCapability.CONTACTS, SharingAvailability.ReadOnly),
        )
        assertEquals(
            CapabilityAvailabilityState.CONNECTOR_UNAVAILABLE,
            resolveCapabilityAvailability(MobileCapability.CALENDAR, SharingAvailability.NotSupported),
        )
        assertEquals(
            CapabilityAvailabilityState.NOT_OPEN_IN_BUILD,
            resolveCapabilityAvailability(MobileCapability.NOTIFICATIONS, SharingAvailability.Ready),
        )
        assertEquals(
            CapabilityAvailabilityState.AVAILABLE,
            resolveCapabilityAvailability(MobileCapability.DEVICE_EXECUTION, SharingAvailability.Ready),
        )
        assertEquals(
            CapabilityAvailabilityState.LOCAL_ONLY_WITHOUT_V2,
            resolveCapabilityAvailability(MobileCapability.DEVICE_EXECUTION, SharingAvailability.NotSupported),
        )
    }

    @Test
    fun onDemandPermissionEvaluatorCoversAllStatesRecoveryAndFallbacksWithoutBatchRequests() {
        // 1. Pure runtime state classifier covers all 5 transitions.
        assertEquals(RuntimePermissionState.UNAVAILABLE, classifyRuntimePermissionState(false, false, false, available = false))
        assertEquals(RuntimePermissionState.GRANTED, classifyRuntimePermissionState(true, false, true))
        assertEquals(RuntimePermissionState.NOT_REQUESTED, classifyRuntimePermissionState(false, false, false))
        assertEquals(RuntimePermissionState.DENIED_RETRYABLE, classifyRuntimePermissionState(false, true, true))
        assertEquals(RuntimePermissionState.PERMANENTLY_DENIED, classifyRuntimePermissionState(false, false, true))

        val zhContext = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        // 2. Contacts: first ask -> runtime READ_CONTACTS; permanent denial -> APP_DETAILS settings + fallback.
        val contactsFresh =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.CONTACTS,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(contactFields = setOf("phone")),
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(contactsReadGranted = false),
                context = zhContext,
            ).single()
        assertEquals(RuntimePermissionState.NOT_REQUESTED, contactsFresh.state)
        assertEquals(
            GrantPermissionActionKind.RequestRuntimePermissions(listOf(Manifest.permission.READ_CONTACTS)),
            contactsFresh.action,
        )
        assertNotNull(contactsFresh.fallbackGuidance)

        val contactsPermDenied =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.CONTACTS,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(contactFields = setOf("phone")),
                allowBackground = false,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        contactsReadGranted = false,
                        requestedPermissions = setOf(Manifest.permission.READ_CONTACTS),
                    ),
                context = zhContext,
            ).single()
        assertEquals(RuntimePermissionState.PERMANENTLY_DENIED, contactsPermDenied.state)
        assertEquals(
            GrantPermissionActionKind.OpenSystemSettings(SystemPermissionRequest(SystemPermissionDestination.APP_DETAILS)),
            contactsPermDenied.action,
        )

        // 3. Location: service disabled -> OPEN_LOCATION_SETTINGS; APPROXIMATE asks ONLY COARSE; PRECISE asks COARSE+FINE.
        val locDisabledItems =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.LOCATION,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(locationServiceEnabled = false),
                context = zhContext,
            )
        assertEquals(GrantPermissionActionKind.OpenLocationSettings, locDisabledItems.first { it.id == "location.source" }.action)
        assertEquals(
            GrantPermissionActionKind.RequestRuntimePermissions(listOf(Manifest.permission.ACCESS_COARSE_LOCATION)),
            locDisabledItems.first { it.id == "location.access" }.action,
        )

        val locPrecisePartial =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.LOCATION,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.PRECISE),
                allowBackground = false,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        locationServiceEnabled = true,
                        locationCoarseGranted = true,
                        locationFineGranted = false,
                    ),
                context = zhContext,
            ).single()
        assertEquals("仅获大致位置", locPrecisePartial.statusLabel)
        assertEquals(
            GrantPermissionActionKind.RequestRuntimePermissions(
                listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
            ),
            locPrecisePartial.action,
        )

        // 4. Reminders: channel disabled routes straight to NOTIFICATION_CHANNEL; missing alarm routes to EXACT_ALARM.
        val remItems =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.REMINDERS,
                selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(allReminders = true),
                allowBackground = false,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        postNotificationsGranted = true,
                        reminderChannelEnabled = false,
                        exactAlarmGranted = false,
                    ),
                context = zhContext,
            )
        val remNotif = remItems.first { it.id == "reminders.notifications" }
        assertEquals(
            GrantPermissionActionKind.OpenSystemSettings(
                SystemPermissionRequest(SystemPermissionDestination.NOTIFICATION_CHANNEL, channelId = MOBILE_REMINDER_CHANNEL),
            ),
            remNotif.action,
        )
        val remAlarm = remItems.first { it.id == "reminders.exact_alarm" }
        assertEquals(
            GrantPermissionActionKind.OpenSystemSettings(SystemPermissionRequest(SystemPermissionDestination.EXACT_ALARM)),
            remAlarm.action,
        )

        // 5. Health Connect: unavailable gives clear fallback; available requests only selected metrics + bg read + optional history.
        val hcUnavailable =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.HEALTH,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(healthConnectAvailability = HealthConnectAvailability.Unavailable),
                context = zhContext,
            ).single()
        assertEquals(RuntimePermissionState.UNAVAILABLE, hcUnavailable.state)
        assertNotNull(hcUnavailable.fallbackGuidance)

        val stepsPerm = HealthConnectPermissionCatalog.requiredReadPermissions(listOf("steps"))
        val waterWritePerm = HealthConnectPermissionCatalog.requiredWritePermissions(listOf("water"))
        val hcItems =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.HEALTH,
                selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps"), healthWriteMetrics = setOf("water")),
                allowBackground = true,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        healthConnectAvailability = HealthConnectAvailability.Available,
                        healthConnectGrantedPermissions = stepsPerm,
                        healthConnectPermissionsLoaded = true,
                    ),
                context = zhContext,
            )
        assertEquals(RuntimePermissionState.GRANTED, hcItems.first { it.id == "health.read" }.state)
        assertEquals(
            GrantPermissionActionKind.RequestHealthConnectPermissions(waterWritePerm),
            hcItems.first { it.id == "health.write" }.action,
        )
        assertEquals(
            GrantPermissionActionKind.RequestHealthConnectPermissions(setOf(HealthConnectPermissionCatalog.backgroundReadPermission)),
            hcItems.first { it.id == "health.background" }.action,
        )
        val historyItem = hcItems.first { it.id == "health.history" }
        assertFalse(historyItem.requiredForSelectedConfig)

        // Overview OS readiness ignores optional history permission when all required permissions are granted.
        val healthGrant =
            MobileCapabilityGrant(
                subject = subjectA,
                capability = MobileCapability.HEALTH,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                allowBackground = false,
                createdAtWallMs = baseWallMs,
            )
        assertNull(
            summarizeCapabilityOsReadiness(
                capability = MobileCapability.HEALTH,
                grant = healthGrant,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        healthConnectAvailability = HealthConnectAvailability.Available,
                        healthConnectGrantedPermissions = stepsPerm,
                        healthConnectPermissionsLoaded = true,
                    ),
                context = zhContext,
            ),
        )
        assertNotNull(
            summarizeCapabilityOsReadiness(
                capability = MobileCapability.HEALTH,
                grant = healthGrant.copy(allowBackground = true),
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        healthConnectAvailability = HealthConnectAvailability.Available,
                        healthConnectGrantedPermissions = stepsPerm,
                        healthConnectPermissionsLoaded = true,
                    ),
                context = zhContext,
            ),
        )
    }

    @Test
    fun updateGrantNarrowingCancelsNonAutonomousHandleImmediatelyWhileExpansionPreservesConfirmedHandle() {
        val (store, coordinator, _) = newFixture()
        val grant = store.upsert(fullCalendarGrant(calendarIds = setOf("work", "personal")))
        val cancelled = AtomicInteger(0)
        val personalReq =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.CREATE,
                actionName = "calendar.create",
                requestId = "narrow-manual-1",
                nowWallMs = baseWallMs,
                requestedCalendarIds = setOf("personal"),
            )
        val manualHandle =
            requireNotNull(
                coordinator.begin(
                    personalReq,
                    grant,
                    autonomous = false,
                    scopeSummary = "手动确认删除日程",
                    onCancel = { cancelled.incrementAndGet() },
                ),
            )
        val narrowed = grant.copy(dataScope = grant.dataScope.copy(calendarIds = setOf("work")))
        val (_, cancelCount) = coordinator.updateGrant(narrowed, baseWallMs + 100L)
        assertEquals(1, cancelCount)
        assertEquals(1, cancelled.get())
        assertFalse(coordinator.isHandleValid(manualHandle, baseWallMs + 100L))

        val askGrant =
            store.upsert(
                fullCalendarGrant(
                    calendarIds = setOf("work"),
                    confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                ),
            )
        val workCancelled = AtomicInteger(0)
        val workReq =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.CREATE,
                actionName = "calendar.create",
                requestId = "expand-manual-2",
                nowWallMs = baseWallMs + 150L,
                requestedCalendarIds = setOf("work"),
            )
        val confirmedHandle =
            requireNotNull(
                coordinator.begin(
                    workReq,
                    askGrant,
                    autonomous = false,
                    scopeSummary = "已确认更新工作日程",
                    onCancel = { workCancelled.incrementAndGet() },
                ),
            )
        val expanded = askGrant.copy(dataScope = askGrant.dataScope.copy(calendarIds = setOf("work", "personal")))
        val (_, expandCancelCount) = coordinator.updateGrant(expanded, baseWallMs + 200L)
        assertEquals(0, expandCancelCount)
        assertEquals(0, workCancelled.get())
        assertEquals(confirmedHandle.grantId, expanded.grantId)
    }

    @Test
    fun concurrentCalendarCreateGrantsWithOmittedCalendarIdRequireAmbiguityConfirmation() {
        val omitCreateReq =
            MobileActionAccessRequest(
                subject = subjectA,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.CREATE,
                actionName = "calendar.create",
                requestId = "omit-cal-1",
                nowWallMs = baseWallMs,
                requestedCalendarIds = emptySet(),
            )

        // (a) Concurrent {work} + {work, personal} -> SUBSTANTIVE_AMBIGUITY (never silently pick {work})
        val (storeA, _, engineA) = newFixture()
        val workOnlyA = storeA.upsert(fullCalendarGrant(calendarIds = setOf("work"), allCalendars = false))
        val bothA = storeA.upsert(fullCalendarGrant(calendarIds = setOf("work", "personal"), allCalendars = false))
        val decA = engineA.evaluate(omitCreateReq)
        assertTrue(
            decA is MobileGrantDecision.RequireConfirmation && decA.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
        )

        // (d) Explicit calendar_id="work" with concurrent {work} + {work, personal} succeeds with zero prompt.
        val explicitA = engineA.evaluate(omitCreateReq.copy(requestId = "explicit-cal-work", requestedCalendarIds = setOf("work")))
        assertTrue(explicitA is MobileGrantDecision.AllowAutonomous)

        // Intersecting with writableCalendarIds = {work} disambiguates {work} + {work, personal} back to single writable target.
        val singleWritableA =
            engineA.evaluate(
                omitCreateReq.copy(
                    requestId = "single-writable-work",
                    writableCalendarIds = setOf("work"),
                ),
            )
        assertTrue(singleWritableA is MobileGrantDecision.AllowAutonomous)
        assertTrue(workOnlyA.coversRequestAt(omitCreateReq, baseWallMs))
        assertFalse(bothA.coversRequestAt(omitCreateReq, baseWallMs))

        // updateGrant cancels an in-flight autonomous omitted-target handle when a second conflicting grant is added.
        val (storeUpd, coordUpd, _) = newFixture()
        val g1 = storeUpd.upsert(fullCalendarGrant(calendarIds = setOf("work"), allCalendars = false))
        val autoCancelled = AtomicInteger(0)
        val autoHandle =
            requireNotNull(
                coordUpd.begin(
                    omitCreateReq.copy(requestId = "auto-omit-upd"),
                    g1,
                    autonomous = true,
                    scopeSummary = "自动写入工作日历",
                    onCancel = { autoCancelled.incrementAndGet() },
                ),
            )
        val (_, updCancelCount) =
            coordUpd.updateGrant(
                fullCalendarGrant(calendarIds = setOf("personal"), allCalendars = false),
                baseWallMs + 50L,
            )
        assertEquals(1, updCancelCount)
        assertEquals(1, autoCancelled.get())
        assertFalse(coordUpd.isHandleValid(autoHandle, baseWallMs + 50L))

        // (b) Concurrent {work} + {personal} -> SUBSTANTIVE_AMBIGUITY.
        val (storeB, _, engineB) = newFixture()
        storeB.upsert(fullCalendarGrant(calendarIds = setOf("work"), allCalendars = false))
        storeB.upsert(fullCalendarGrant(calendarIds = setOf("personal"), allCalendars = false))
        val decB = engineB.evaluate(omitCreateReq.copy(requestId = "omit-cal-b"))
        assertTrue(
            decB is MobileGrantDecision.RequireConfirmation && decB.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
        )

        // (c) Concurrent {work} (AUTO_IN_SCOPE) + {work} (ALWAYS_ASK) -> SUBSTANTIVE_AMBIGUITY in either insertion order.
        val (storeC1, _, engineC1) = newFixture()
        storeC1.upsert(fullCalendarGrant(calendarIds = setOf("work"), confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE))
        storeC1.upsert(fullCalendarGrant(calendarIds = setOf("work"), confirmationMode = MobileConfirmationMode.ALWAYS_ASK))
        val decC1 = engineC1.evaluate(omitCreateReq.copy(requestId = "omit-cal-c1"))
        assertTrue(
            decC1 is MobileGrantDecision.RequireConfirmation && decC1.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
        )

        val (storeC2, _, engineC2) = newFixture()
        storeC2.upsert(fullCalendarGrant(calendarIds = setOf("work"), confirmationMode = MobileConfirmationMode.ALWAYS_ASK))
        storeC2.upsert(fullCalendarGrant(calendarIds = setOf("work"), confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE))
        val decC2 = engineC2.evaluate(omitCreateReq.copy(requestId = "omit-cal-c2"))
        assertTrue(
            decC2 is MobileGrantDecision.RequireConfirmation && decC2.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
        )

        // Concurrent {work} + {allCalendars = true}: unbounded or >1 writable -> SUBSTANTIVE_AMBIGUITY; single writable -> Allow.
        val (storeAll, _, engineAll) = newFixture()
        storeAll.upsert(fullCalendarGrant(calendarIds = setOf("work"), allCalendars = false))
        val allGrant = storeAll.upsert(fullCalendarGrant(calendarIds = emptySet(), allCalendars = true))
        val decAllUnbounded = engineAll.evaluate(omitCreateReq.copy(requestId = "omit-cal-all-null"))
        assertTrue(
            decAllUnbounded is MobileGrantDecision.RequireConfirmation &&
                decAllUnbounded.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
        )
        val decAllTwo =
            engineAll.evaluate(
                omitCreateReq.copy(requestId = "omit-cal-all-two", writableCalendarIds = setOf("work", "personal")),
            )
        assertTrue(
            decAllTwo is MobileGrantDecision.RequireConfirmation && decAllTwo.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
        )
        val decAllOne =
            engineAll.evaluate(
                omitCreateReq.copy(requestId = "omit-cal-all-one", writableCalendarIds = setOf("work")),
            )
        assertTrue(decAllOne is MobileGrantDecision.AllowAutonomous)
        assertFalse(allGrant.coversRequestAt(omitCreateReq, baseWallMs))
        assertFalse(allGrant.coversRequestAt(omitCreateReq.copy(writableCalendarIds = setOf("work", "personal")), baseWallMs))
        assertTrue(allGrant.coversRequestAt(omitCreateReq.copy(writableCalendarIds = setOf("work")), baseWallMs))

        // Single allCalendars=true grant with omitted calendar_id matches coversRequestAt semantics.
        val (storeSingleAll, _, engineSingleAll) = newFixture()
        storeSingleAll.upsert(fullCalendarGrant(calendarIds = emptySet(), allCalendars = true))
        val singleAllNull = engineSingleAll.evaluate(omitCreateReq.copy(requestId = "single-all-null"))
        assertTrue(
            singleAllNull is MobileGrantDecision.RequireConfirmation &&
                singleAllNull.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
        )
        val singleAllTwo =
            engineSingleAll.evaluate(
                omitCreateReq.copy(requestId = "single-all-two", writableCalendarIds = setOf("work", "personal")),
            )
        assertTrue(
            singleAllTwo is MobileGrantDecision.RequireConfirmation &&
                singleAllTwo.reason == ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
        )
        val singleAllOne =
            engineSingleAll.evaluate(
                omitCreateReq.copy(requestId = "single-all-one", writableCalendarIds = setOf("work")),
            )
        assertTrue(singleAllOne is MobileGrantDecision.AllowAutonomous)
    }

    @Test
    fun corruptAndUnknownSchemaGrantRecordsFailClosedWithoutOverwritingRawPayload() {
        val cases =
            listOf(
                "{not-valid-json",
                JSONObject().put("schema_version", 999).put("grants", JSONArray()).toString(),
                JSONObject().put("schema_version", 2).put("grants", "corrupt").toString(),
                JSONObject()
                    .put("schema_version", 2)
                    .put("retired", "yes")
                    .put("grants", JSONArray())
                    .toString(),
                JSONObject().put("schema_version", 2).put("grants", JSONArray().put("not-an-object")).toString(),
            )
        for (rawPayload in cases) {
            val storage = InMemoryMobileGrantStorage()
            storage.write(subjectA.storageKey(), rawPayload)
            val store = MobileGrantStore(storage) { baseWallMs }
            val engine = MobileGrantPolicyEngine(store)

            assertTrue(store.isRetired(subjectA))
            assertTrue(store.activeGrantsFor(subjectA, baseWallMs).isEmpty())
            val decision =
                engine.evaluate(
                    MobileActionAccessRequest(
                        subject = subjectA,
                        capability = MobileCapability.CALENDAR,
                        operation = MobileOperationType.READ,
                        actionName = "calendar.events",
                        requestId = "corrupt-check",
                        nowWallMs = baseWallMs,
                    ),
                )
            assertTrue(decision is MobileGrantDecision.Deny && decision.reason == DenialReason.REVOKED)
            assertTrue(runCatching { store.upsert(fullCalendarGrant()) }.isFailure)
            assertTrue(runCatching { store.pairedEmpty(subjectA, 0L) }.isFailure)
            store.retire(subjectA, baseWallMs + 5L)
            store.revokeSubject(subjectA, baseWallMs + 8L)
            store.revokeAll(baseWallMs + 10L)
            assertEquals(rawPayload, storage.read(subjectA.storageKey()))
        }
    }

    @Test
    fun mobileActionFlowConsumesOnceGrantBeforeReservingDevice() =
        runBlocking {
            val (store, coordinator, engine) = newFixture()
            val onceGrant =
                store.upsert(
                    MobileCapabilityGrant(
                        subject = subjectA,
                        capability = MobileCapability.REMINDERS,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allReminders = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.ONCE,
                        createdAtWallMs = baseWallMs,
                    ),
                )
            val consumedBeforeReserve = mutableListOf<Boolean>()
            var executeCalls = 0
            val device =
                object : MobileActionDevice {
                    override fun permitted(): Boolean = true

                    override suspend fun describe(
                        action: MobileAction,
                        zone: ZoneId,
                    ): String? = null

                    override suspend fun reserve(task: MobileTask): Boolean {
                        consumedBeforeReserve.add(store.grantById(subjectA, onceGrant.grantId)?.isConsumed == true)
                        return true
                    }

                    override suspend fun execute(
                        action: MobileAction,
                        zone: ZoneId,
                        shown: String?,
                        verify: () -> Unit,
                    ): JSONObject {
                        executeCalls++
                        verify()
                        return JSONObject().put("started", true)
                    }
                }
            val flow =
                MobileActionFlow(
                    scope = MobileActionScope(),
                    device = device,
                    confirm = { error("should run autonomously") },
                    millis = { 0L },
                    now = { baseInstant },
                    zone = { zone },
                    policyEngine = engine,
                    subject = subjectA,
                    coordinator = coordinator,
                )
            val task =
                MobileTask(
                    id = "timer-once-1",
                    lease = "2".repeat(32),
                    operation = "timers.start",
                    arguments = JSONObject().put("duration_seconds", 60).put("label", "tea"),
                    expiresAt = (baseWallMs / 1000.0) + 300.0,
                )
            val first = flow.process(task, alias = null, started = 0L, access = {}, verifyRemote = {})
            assertEquals("succeeded", first.getString("status"))
            assertEquals(listOf(true), consumedBeforeReserve)
            assertEquals(1, executeCalls)

            // When ONCE grant is consumed before execution, reserve must not be called.
            val (store2, coordinator2, engine2) = newFixture()
            val onceGrant2 =
                store2.upsert(
                    MobileCapabilityGrant(
                        subject = subjectA,
                        capability = MobileCapability.REMINDERS,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allReminders = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.ONCE,
                        createdAtWallMs = baseWallMs,
                    ),
                )
            var reserveCalls2 = 0
            var executeCalls2 = 0
            val device2 =
                object : MobileActionDevice {
                    override fun permitted(): Boolean = true

                    override suspend fun describe(
                        action: MobileAction,
                        zone: ZoneId,
                    ): String? = null

                    override suspend fun reserve(task: MobileTask): Boolean {
                        reserveCalls2++
                        return true
                    }

                    override suspend fun execute(
                        action: MobileAction,
                        zone: ZoneId,
                        shown: String?,
                        verify: () -> Unit,
                    ): JSONObject {
                        executeCalls2++
                        return JSONObject().put("started", true)
                    }
                }
            val flow2 =
                MobileActionFlow(
                    scope = MobileActionScope(),
                    device = device2,
                    confirm = { error("should run autonomously") },
                    millis = { 0L },
                    now = { baseInstant },
                    zone = { zone },
                    policyEngine = engine2,
                    subject = subjectA,
                    coordinator = coordinator2,
                )
            val task2 =
                MobileTask(
                    id = "timer-once-2",
                    lease = task.lease,
                    operation = task.operation,
                    arguments = task.arguments,
                    expiresAt = task.expiresAt,
                )
            val aborted =
                runCatching {
                    flow2.process(
                        task2,
                        alias = null,
                        started = 0L,
                        access = {},
                        verifyRemote = { store2.consumeOnceGrant(subjectA, onceGrant2.grantId, baseWallMs) },
                    )
                }
            assertTrue(aborted.isFailure || aborted.getOrNull()?.getString("status") == "unavailable")
            assertEquals(0, reserveCalls2)
            assertEquals(0, executeCalls2)
        }

    @Test
    fun missingWritableFolderLabelsChecksAllRootsAndHealthLoadErrorStaysUnloaded() {
        val rootA = "content://com.android.externalstorage.documents/tree/primary%3ADocsA"
        val rootB = "content://com.android.externalstorage.documents/tree/primary%3ADocsB"
        val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
        val missing = missingWritableFolderLabels(setOf(rootA, rootB), setOf(rootA), zhRes)
        assertEquals(listOf("DocsB"), missing)
        assertTrue(missingWritableFolderLabels(setOf(rootA, rootB), setOf(rootA, rootB), zhRes).isEmpty())
        assertEquals(listOf("DocsA", "DocsB"), missingWritableFolderLabels(setOf(rootA, rootB), null, zhRes))

        val zhContext = TestXmlResources.contextFor(HermesLocale.ZH_CN)
        val fileItems =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.FILES,
                selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                dataScope =
                    MobileDataScope(
                        fileAccessTier = FileAccessTier.SPECIFIC_FOLDERS,
                        fileRoots = setOf(rootA, rootB),
                    ),
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(),
                availableFolderRootsCount = 2,
                selectedFolderWritable = missing.isEmpty(),
                nonWritableFolderLabels = missing,
                context = zhContext,
            )
        assertEquals(1, fileItems.size)
        assertTrue(fileItems.single().detail.contains("DocsB"))

        val errorMsg = "读取 Health Connect 权限状态失败，请重试。"
        val healthItems =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.HEALTH,
                selectedOperations = setOf(MobileOperationType.READ),
                dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                allowBackground = false,
                snapshot =
                    MobileGrantOsPermissionSnapshot(
                        healthConnectAvailability = HealthConnectAvailability.Available,
                        healthConnectGrantedPermissions = emptySet(),
                        healthConnectPermissionsLoaded = false,
                        healthConnectLoadError = errorMsg,
                    ),
                context = zhContext,
            )
        val readItem = healthItems.first { it.id == "health.read" }
        assertEquals("读取失败", readItem.statusLabel)
        assertEquals(errorMsg, readItem.detail)
        assertTrue(readItem.state != RuntimePermissionState.GRANTED)
    }

    @Test
    fun dataSyncBackgroundNotesDescribeRolling24Hour6HourQuotaNotSingleRunCap() {
        val dataSyncCapabilities =
            listOf(
                MobileCapability.CALENDAR,
                MobileCapability.REMINDERS,
                MobileCapability.CONTACTS,
                MobileCapability.HEALTH,
            )
        for (capability in dataSyncCapabilities) {
            val note = backgroundPolicyFor(capability).backgroundNote
            assertTrue("Expected 24-hour rolling quota copy for $capability: $note", note.contains("24 小时滚动窗口内累计 6 小时"))
            assertTrue("Expected Android 15+ wording for $capability: $note", note.contains("Android 15 及以上"))
            assertFalse("Must not claim Android 14+ limit for $capability: $note", note.contains("Android 14+"))
            assertFalse("Must not leak dataSync jargon in UI copy for $capability: $note", note.contains("dataSync"))
            assertFalse("Must not say single-run 6h cap for $capability: $note", note.contains("6 小时单次上限"))
        }
    }

    @Test
    fun localCalendarMutationsRequireExplicitOptInAndNeverAutoExpandLegacyOrRemoteScope() {
        val nowMs = 1_767_000_000_000L
        val subject = MobileGrantSubject("https://phone.local", "acct-1", "dev-1", "default")
        assertEquals(listOf(MobileOperationType.READ, MobileOperationType.CREATE), supportedOperationsFor(MobileCapability.CALENDAR))
        assertEquals(
            listOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE, MobileOperationType.DELETE),
            supportedOperationsFor(MobileCapability.CALENDAR, localCalendarHandlerEnabled = true),
        )

        // Legacy persisted grant with UPDATE/DELETE but no localCalendarMutationsGranted flag MUST NOT auto-expand.
        val legacyJson =
            MobileCapabilityGrant(
                grantId = "legacy-cal",
                subject = subject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs - 1_000L,
            ).toJson()
        assertFalse(legacyJson.has("local_calendar_mutations_granted"))
        val legacy = checkNotNull(MobileCapabilityGrant.fromJson(legacyJson))
        assertFalse(legacy.localCalendarMutationsGranted)
        assertEquals(setOf(MobileOperationType.READ), legacy.effectiveSupportedOperations(localCalendarHandlerEnabled = true))

        val legacyStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        legacyStore.upsert(legacy)
        val legacyEngine = MobileGrantPolicyEngine(legacyStore)
        val updateReq =
            MobileActionAccessRequest(
                subject = subject,
                capability = MobileCapability.CALENDAR,
                operation = MobileOperationType.UPDATE,
                actionName = "phone_calendar.reschedule",
                requestId = "req-upd",
                nowWallMs = nowMs,
                requestedCalendarIds = setOf("cal-1"),
                writableCalendarIds = setOf("cal-1"),
                osPermissionGranted = true,
            )
        assertTrue(legacyEngine.evaluate(updateReq, localCalendarHandlerEnabled = true) is MobileGrantDecision.RequireConfirmation)
        assertTrue(legacyEngine.evaluate(updateReq, localCalendarHandlerEnabled = false) is MobileGrantDecision.Deny)

        // Remote editor (localCalendarHandlerEnabled = false) strips UPDATE/DELETE and clears opt-in flag.
        val remoteSaved =
            checkNotNull(
                buildSanitizedEditorGrant(
                    grantId = "remote-cal",
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE, MobileOperationType.DELETE),
                    dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    nowWallMs = nowMs,
                    localCalendarHandlerEnabled = false,
                ),
            )
        assertFalse(remoteSaved.localCalendarMutationsGranted)
        assertEquals(setOf(MobileOperationType.READ), remoteSaved.allowedOperations)

        // Local editor (localCalendarHandlerEnabled = true) persists explicit opt-in, while connector wire stays READ/CREATE-only.
        val localSaved =
            checkNotNull(
                buildSanitizedEditorGrant(
                    grantId = "local-cal",
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    selectedOperations = setOf(MobileOperationType.UPDATE, MobileOperationType.DELETE),
                    dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    operationConfirmationOverrides = mapOf(MobileOperationType.DELETE to MobileConfirmationMode.ALWAYS_ASK),
                    nowWallMs = nowMs,
                    localCalendarHandlerEnabled = true,
                ),
            )
        assertTrue(localSaved.localCalendarMutationsGranted)
        assertEquals(
            setOf(MobileOperationType.UPDATE, MobileOperationType.DELETE),
            localSaved.effectiveSupportedOperations(localCalendarHandlerEnabled = true),
        )
        assertTrue(localSaved.effectiveSupportedOperations(localCalendarHandlerEnabled = false).isEmpty())
        assertTrue(ConnectorWireRegistration.fromActiveGrants(listOf(localSaved)).grants.isEmpty())

        val roundTripped = checkNotNull(MobileCapabilityGrant.fromJson(localSaved.toJson()))
        assertTrue(roundTripped.localCalendarMutationsGranted)
        val localStore = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        localStore.upsert(roundTripped)
        val localEngine = MobileGrantPolicyEngine(localStore)
        assertTrue(localEngine.evaluate(updateReq, localCalendarHandlerEnabled = true) is MobileGrantDecision.AllowAutonomous)
        assertTrue(localEngine.evaluate(updateReq, localCalendarHandlerEnabled = false) is MobileGrantDecision.Deny)
        val deleteReq = updateReq.copy(operation = MobileOperationType.DELETE, actionName = "phone_calendar.delete", requestId = "req-del")
        assertTrue(localEngine.evaluate(deleteReq, localCalendarHandlerEnabled = true) is MobileGrantDecision.RequireConfirmation)
    }

    @Test
    fun allFilesScopeFailsClosedWithoutOsPermissionAndMatchesWhenGranted() {
        val nowMs = 1_767_000_000_000L
        val subject = MobileGrantSubject("https://phone.local", "acct-1", "dev-1", "default")
        val scope = MobileDataScope(fileAccessTier = FileAccessTier.ALL_FILES, maxFileBytes = 1024L)
        val store = MobileGrantStore(InMemoryMobileGrantStorage(), clockWallMs = { nowMs })
        store.upsert(
            MobileCapabilityGrant(
                grantId = "all-files-read",
                subject = subject,
                capability = MobileCapability.FILES,
                allowedOperations = setOf(MobileOperationType.READ),
                dataScope = scope,
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = nowMs,
            ),
        )
        val engine = MobileGrantPolicyEngine(store)
        val reqWithoutOs =
            MobileActionAccessRequest(
                subject = subject,
                capability = MobileCapability.FILES,
                operation = MobileOperationType.READ,
                actionName = "read_file",
                requestId = "req-all-off",
                nowWallMs = nowMs,
                requestedFileRoot = "content://com.android.externalstorage.documents/tree/primary%3ADocs",
                requestedFileBytes = 256L,
                osPermissionGranted = true,
            )
        assertFalse(reqWithoutOs.allFilesOsPermissionGranted)
        assertTrue(scope.matches(reqWithoutOs) is ScopeMatchResult.OutOfScope)
        val decisionOff = engine.evaluate(reqWithoutOs)
        assertTrue(decisionOff is MobileGrantDecision.RequireConfirmation)
        assertEquals(ConfirmationReason.OUT_OF_SCOPE, (decisionOff as MobileGrantDecision.RequireConfirmation).reason)

        val reqWithOs = reqWithoutOs.copy(requestId = "req-all-on", allFilesOsPermissionGranted = true)
        assertEquals(ScopeMatchResult.InScope, scope.matches(reqWithOs))
        assertTrue(engine.evaluate(reqWithOs) is MobileGrantDecision.AllowAutonomous)

        val reqOversized = reqWithOs.copy(requestId = "req-all-big", requestedFileBytes = 2048L)
        assertTrue(scope.matches(reqOversized) is ScopeMatchResult.OutOfScope)
    }
}
