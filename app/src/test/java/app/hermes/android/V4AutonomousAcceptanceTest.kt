package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Section V.4 Natural Language Multi-Step Autonomous Acceptance Harness.
 *
 * Exercises REAL MobileGrantPolicyEngine, MobileExecutionCoordinator, MobileScopedActionFlow,
 * MobileCalendarExecutor, MobileRemindersExecutor, MobileContactsExecutor,
 * MobileHealthConnectExecutor, and MobilePlace across all 7 V.4 scenarios + mid-task revocation,
 * partial failure recovery, and Section 6 prompt purity verification.
 */
class V4AutonomousAcceptanceTest {
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val zoneOffset: ZoneOffset = ZoneOffset.ofHours(8)

    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://hermes-v4.example",
            accountIdentity = "account-v4-acceptance",
            deviceId = "android-api34-phone",
            botProfile = "default",
        )

    // ------------------------------------------------------------------------
    // Real-executor-backed in-memory Android backends
    // ------------------------------------------------------------------------

    private class InMemoryCalendarBackend(
        private val calendars: List<MobileCalendarInfo>,
        initialEvents: List<MobileCalendarEventRecord> = emptyList(),
    ) : CalendarProviderBackend {
        var readPermitted = true
        var writePermitted = true
        val events =
            linkedMapOf<String, MobileCalendarEventRecord>().apply {
                initialEvents.forEach { put(it.id, it) }
            }
        private var nextSeq = 100
        var failNextCreateOrUpdate: String? = null

        override fun hasReadPermission(): Boolean = readPermitted

        override fun hasWritePermission(): Boolean = writePermitted

        override fun listCalendars(includeReadOnly: Boolean): List<MobileCalendarInfo> =
            if (includeReadOnly) calendars else calendars.filter { it.writable }

        override fun queryEvents(
            calendarIds: Set<String>,
            start: Instant,
            end: Instant,
            zone: ZoneId,
        ): List<MobileCalendarEventRecord> =
            events.values
                .filter { it.calendarId in calendarIds && it.end.isAfter(start) && it.start.isBefore(end) }
                .sortedWith(compareBy<MobileCalendarEventRecord> { it.start }.thenBy { it.end }.thenBy { it.id })

        override fun getEventById(eventId: String): MobileCalendarEventRecord? = events[eventId]

        override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord {
            failNextCreateOrUpdate?.let { msg ->
                failNextCreateOrUpdate = null
                throw IllegalStateException(msg)
            }
            val id = "ev-${++nextSeq}"
            val targetCal = input.calendarId ?: calendars.first { it.writable }.id
            val record =
                MobileCalendarEventRecord(
                    id = id,
                    calendarId = targetCal,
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
            failNextCreateOrUpdate?.let { msg ->
                failNextCreateOrUpdate = null
                throw IllegalStateException(msg)
            }
            val existing = requireNotNull(events[input.eventId]) { "Missing event ${input.eventId}" }
            val updated =
                existing.copy(
                    calendarId = input.calendarId ?: existing.calendarId,
                    title = input.title ?: existing.title,
                    start = input.start ?: existing.start,
                    end = input.end ?: existing.end,
                    notes = if (input.clearNotes) null else input.notes ?: existing.notes,
                    location = if (input.clearLocation) null else input.location ?: existing.location,
                    allDay = input.allDay ?: existing.allDay,
                    timezone = input.timezone?.id ?: existing.timezone,
                    rrule = if (input.clearRrule) null else input.rrule ?: existing.rrule,
                    reminderMinutes = input.reminderMinutes ?: existing.reminderMinutes,
                )
            events[existing.id] = updated
            return updated
        }

        override fun deleteEvent(eventId: String): Boolean = events.remove(eventId) != null
    }

    private class InMemoryContactsBackend(
        private val contacts: List<ContactRecord>,
    ) : ContactsProviderBackend {
        var readPermitted = true

        override fun hasReadPermission(): Boolean = readPermitted

        override fun searchContacts(
            query: String,
            limit: Int,
            fields: Set<String>,
        ): List<ContactRecord> {
            val q = query.trim().lowercase()
            return contacts
                .filter { c ->
                    c.displayName.lowercase().contains(q) ||
                        ("email" in fields && c.emails.any { it.value.lowercase().contains(q) }) ||
                        ("phone" in fields && c.phones.any { it.value.contains(q) })
                }.take(limit)
        }
    }

    private class InMemoryHealthBackend(
        private val summed: Map<String, List<HealthIntervalSample>> = emptyMap(),
        private val measured: Map<String, List<HealthPointSample>> = emptyMap(),
        private val sleepNights: List<HealthSleepNightRecord> = emptyList(),
        private val workouts: List<HealthWorkoutRecord> = emptyList(),
    ) : HealthConnectBackend {
        var available = HealthConnectAvailability.Available
        val logged = mutableListOf<HealthLogEntry>()

        override fun availability(): HealthConnectAvailability = available

        var readPermissions = emptySet<String>()

        override suspend fun grantedPermissions(): Set<String> = readPermissions

        override suspend fun readSummedIntervals(
            metric: String,
            start: Instant,
            end: Instant,
        ): List<HealthIntervalSample> = summed[metric].orEmpty()

        override suspend fun readMeasuredPoints(
            metric: String,
            start: Instant,
            end: Instant,
        ): List<HealthPointSample> = measured[metric].orEmpty()

        override suspend fun readBloodPressure(
            start: Instant,
            end: Instant,
        ): List<HealthBloodPressureSample> = emptyList()

        override suspend fun readSleepNights(
            start: Instant,
            end: Instant,
        ): List<HealthSleepNightRecord> = sleepNights

        override suspend fun readMindfulnessIntervals(
            start: Instant,
            end: Instant,
        ): List<HealthIntervalSample> = emptyList()

        override suspend fun readWorkouts(
            start: Instant,
            end: Instant,
        ): List<HealthWorkoutRecord> = workouts

        override suspend fun writeEntries(entries: List<HealthLogEntry>): List<HealthLoggedRecord> {
            logged.addAll(entries)
            return entries.mapIndexed { idx, entry -> HealthLoggedRecord(entry, "hc-${idx + 1}") }
        }
    }

    /**
     * Bridges MobileScopedActionFlow directly into the REAL Android executors
     * (MobileCalendarExecutor, MobileRemindersExecutor, MobileContactsExecutor,
     * MobileHealthConnectExecutor, and MobilePlace).
     */
    private inner class V4UnifiedDeviceAdapter(
        val calendarBackend: InMemoryCalendarBackend,
        val calendarExecutor: MobileCalendarExecutor,
        val remindersStore: InMemoryMobileRemindersStore,
        val remindersExecutor: MobileRemindersExecutor,
        val contactsBackend: InMemoryContactsBackend,
        val contactsExecutor: MobileContactsExecutor,
        val healthBackend: InMemoryHealthBackend,
        val healthExecutor: MobileHealthConnectExecutor,
        val locationProvider: (LocationScopePrecision) -> MobilePlace?,
        val allowedCalendarIds: () -> Set<String>,
        val allowedContactFields: () -> Set<String>,
        val allowedHealthReadMetrics: () -> Set<String>,
        val allowedHealthWriteMetrics: () -> Set<String>,
    ) : MobileScopedActionDevice {
        val reservedTaskIds = mutableSetOf<String>()
        var beforeMutateHook: (suspend (MobileScopedAction, () -> Unit) -> Unit)? = null

        override fun permitted(
            capability: MobileCapability,
            operation: MobileOperationType,
        ): Boolean =
            when (capability) {
                MobileCapability.CALENDAR ->
                    if (operation == MobileOperationType.READ) {
                        calendarBackend.hasReadPermission()
                    } else {
                        calendarBackend.hasWritePermission()
                    }
                MobileCapability.CONTACTS -> contactsBackend.hasReadPermission()
                MobileCapability.HEALTH -> healthBackend.availability() == HealthConnectAvailability.Available
                MobileCapability.REMINDERS,
                MobileCapability.LOCATION,
                MobileCapability.FILES,
                MobileCapability.NOTIFICATIONS,
                MobileCapability.DEVICE_EXECUTION,
                -> true
            }

        override suspend fun describe(
            action: MobileScopedAction,
            zone: ZoneId,
        ): String? = null

        override suspend fun reserve(task: MobileTask): Boolean = reservedTaskIds.add(task.id)

        override suspend fun execute(
            action: MobileScopedAction,
            zone: ZoneId,
            shown: String?,
            verify: () -> Unit,
        ): JSONObject {
            if (action.operation.isMutating) {
                beforeMutateHook?.invoke(action, verify)
            }
            verify()
            return when (action) {
                is MobileScopedAction.CalendarRead -> {
                    val args =
                        JSONObject()
                            .put("start", action.start.toString())
                            .put("end", action.end.toString())
                    if (action.calendarIds.isNotEmpty()) {
                        args.put("calendar_ids", JSONArray(action.calendarIds.sorted()))
                    }
                    calendarExecutor.executeWireEvents(args, allowedCalendarIds())
                }
                is MobileScopedAction.CalendarCreate -> {
                    val ev = action.event
                    val args =
                        JSONObject()
                            .put("title", ev.title)
                            .put("start", ev.start.toString())
                            .put("end", ev.end.toString())
                            .put("all_day", ev.allDay)
                    ev.calendarId?.let { args.put("calendar_id", it) }
                    ev.notes?.let { args.put("notes", it) }
                    ev.location?.let { args.put("location", it) }
                    ev.recurrenceRule?.let { args.put("rrule", it) }
                    if (ev.reminderMinutes.isNotEmpty()) {
                        args.put("reminder_minutes", JSONArray(ev.reminderMinutes))
                    }
                    calendarExecutor.executeWireCreate(args, allowedCalendarIds())
                }
                is MobileScopedAction.CalendarUpdate -> {
                    val updated =
                        calendarExecutor.updateEvent(
                            MobileCalendarUpdateInput(
                                eventId = action.eventId,
                                title = action.title,
                                start = action.start,
                                end = action.end,
                                notes = action.notes,
                                location = action.location,
                                calendarId = action.calendarId,
                                allDay = action.allDay,
                                rrule = action.recurrenceRule,
                                reminderMinutes = action.reminderMinutes,
                            ),
                            writableCalendarIds = allowedCalendarIds(),
                        )
                    updated.toWireJson().put("updated", true)
                }
                is MobileScopedAction.CalendarDelete -> {
                    val deleted = calendarExecutor.deleteEvent(action.eventId, allowedCalendarIds())
                    JSONObject().put("id", action.eventId).put("deleted", deleted)
                }
                is MobileScopedAction.RemindersList -> {
                    val args = JSONObject()
                    action.status?.let { args.put("status", it) }
                    action.query?.let { args.put("query", it) }
                    if (action.listIds.isNotEmpty()) args.put("list_ids", JSONArray(action.listIds.sorted()))
                    action.limit?.let { args.put("limit", it) }
                    action.offset?.let { args.put("offset", it) }
                    remindersExecutor.executeWireList(args)
                }
                is MobileScopedAction.ReminderCreate -> {
                    val args = JSONObject().put("title", action.title)
                    action.due?.let { args.put("due", it.toString()) }
                    action.dueDate?.let { args.put("due_date", it) }
                    action.notes?.let { args.put("notes", it) }
                    action.listId?.let { args.put("list_id", it) }
                    action.priority?.let { args.put("priority", it) }
                    action.recurrenceJson?.let { args.put("recurrence", it) }
                    remindersExecutor.executeWireCreate(args)
                }
                is MobileScopedAction.ReminderComplete ->
                    remindersExecutor.executeWireComplete(JSONObject().put("id", action.id))
                is MobileScopedAction.ReminderUpdate -> {
                    val args = JSONObject().put("id", action.id)
                    action.fields.forEach { (k, v) -> args.put(k, v) }
                    remindersExecutor.executeWireUpdate(args)
                }
                is MobileScopedAction.ReminderDelete ->
                    JSONObject().put("id", action.id).put("deleted", remindersExecutor.deleteReminder(action.id))
                is MobileScopedAction.ContactsSearch -> {
                    val args = JSONObject().put("query", action.query).put("limit", action.limit)
                    if (action.fields.isNotEmpty()) args.put("fields", JSONArray(action.fields.sorted()))
                    contactsExecutor.executeWireSearch(args, allowedContactFields())
                }
                is MobileScopedAction.HealthSummary -> {
                    val args =
                        JSONObject()
                            .put("start", action.start.atOffset(zoneOffset).toString())
                            .put("end", action.end.atOffset(zoneOffset).toString())
                            .put("metrics", JSONArray(action.metrics.sorted()))
                    action.interval?.let { args.put("interval", it) }
                    healthExecutor.executeWireSummary(args, allowedHealthReadMetrics())
                }
                is MobileScopedAction.HealthLog -> {
                    val arr = JSONArray()
                    action.entries.forEach { (m, v) -> arr.put(JSONObject().put("metric", m).put("value", v)) }
                    val args = JSONObject().put("entries", arr)
                    action.date?.let { args.put("date", it.atOffset(zoneOffset).toString()) }
                    action.food?.let { args.put("food", it) }
                    healthExecutor.executeWireLog(args, allowedHealthWriteMetrics())
                }
                is MobileScopedAction.LocationRead -> {
                    val precision = action.requestedPrecision ?: LocationScopePrecision.APPROXIMATE
                    val place = requireNotNull(locationProvider(precision)) { "No location fix" }
                    place.answer().getJSONObject("data")
                }
                else -> error("Unsupported action in V4 harness: $action")
            }
        }
    }

    private fun zdt(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int = 0,
    ): Instant = ZonedDateTime.of(year, month, day, hour, minute, 0, 0, zone).toInstant()

    private fun task(
        id: String,
        operation: String,
        args: JSONObject,
        nowInstant: Instant,
    ): MobileTask =
        MobileTask(
            id = id,
            lease = "a".repeat(32),
            operation = operation,
            arguments = args,
            expiresAt = (nowInstant.epochSecond + 600).toDouble(),
        )

    private fun buildHarness(
        nowRef: () -> Instant,
        elapsedRef: () -> Long,
        initialEvents: List<MobileCalendarEventRecord> = emptyList(),
        initialReminders: List<MobileReminderItem> = emptyList(),
        contacts: List<ContactRecord> = emptyList(),
        healthSummed: Map<String, List<HealthIntervalSample>> = emptyMap(),
        healthWorkouts: List<HealthWorkoutRecord> = emptyList(),
        healthSleep: List<HealthSleepNightRecord> = emptyList(),
        storage: MobileGrantStorage = InMemoryMobileGrantStorage(),
        inForeground: () -> Boolean = { true },
        screenUnlocked: () -> Boolean = { true },
        taskId: () -> String? = { null },
        sessionId: () -> String? = { null },
        onPrompt: (MobileActionReview) -> Boolean = { false },
    ): HarnessContext {
        val store = MobileGrantStore(storage) { nowRef().toEpochMilli() }
        val coordinator = MobileExecutionCoordinator(store) { nowRef().toEpochMilli() }
        val engine = MobileGrantPolicyEngine(store, coordinator)
        val calendars =
            listOf(
                MobileCalendarInfo("work", 1L, "工作", "user@example.invalid", "local", writable = true, primary = true),
                MobileCalendarInfo("personal", 2L, "个人", "user@example.invalid", "local", writable = true),
            )
        val calBackend = InMemoryCalendarBackend(calendars, initialEvents)
        val calExecutor = MobileCalendarExecutor(calBackend, nowRef) { zone }
        val remStore = InMemoryMobileRemindersStore(initialItems = initialReminders)
        val remExecutor = MobileRemindersExecutor(remStore, DefaultRegionalHolidayCalendar(), nowRef) { zone }
        val contactsBackend = InMemoryContactsBackend(contacts)
        val contactsExecutor = MobileContactsExecutor(contactsBackend)
        val healthBackend = InMemoryHealthBackend(summed = healthSummed, sleepNights = healthSleep, workouts = healthWorkouts)
        val healthExecutor = MobileHealthConnectExecutor(healthBackend, Clock.fixed(nowRef(), zone)) { zone }

        val device =
            V4UnifiedDeviceAdapter(
                calendarBackend = calBackend,
                calendarExecutor = calExecutor,
                remindersStore = remStore,
                remindersExecutor = remExecutor,
                contactsBackend = contactsBackend,
                contactsExecutor = contactsExecutor,
                healthBackend = healthBackend,
                healthExecutor = healthExecutor,
                locationProvider = { precision ->
                    val fix =
                        PhoneLocationFix(
                            latitude = 31.2304,
                            longitude = 121.4737,
                            accuracyMeters = 18f,
                            elapsedNanos = 1_000_000L,
                            timestampMillis = nowRef().toEpochMilli(),
                        )
                    when (precision) {
                        LocationScopePrecision.PRECISE -> MobilePlace.precise(fix)
                        LocationScopePrecision.APPROXIMATE -> MobilePlace.city(fix, "Shanghai")
                        LocationScopePrecision.NONE -> null
                    }
                },
                allowedCalendarIds = {
                    store
                        .activeGrantsFor(subject, nowRef().toEpochMilli())
                        .filter { it.capability == MobileCapability.CALENDAR && it.duration != MobileGrantDuration.DENY }
                        .flatMap { if (it.dataScope.allCalendars) setOf("work", "personal") else it.dataScope.calendarIds }
                        .toSet()
                },
                allowedContactFields = {
                    store
                        .activeGrantsFor(subject, nowRef().toEpochMilli())
                        .filter { it.capability == MobileCapability.CONTACTS && it.duration != MobileGrantDuration.DENY }
                        .flatMap { it.dataScope.contactFields }
                        .toSet()
                },
                allowedHealthReadMetrics = {
                    store
                        .activeGrantsFor(subject, nowRef().toEpochMilli())
                        .filter { it.capability == MobileCapability.HEALTH && it.duration != MobileGrantDuration.DENY }
                        .flatMap { it.dataScope.healthReadMetrics }
                        .toSet()
                },
                allowedHealthWriteMetrics = {
                    store
                        .activeGrantsFor(subject, nowRef().toEpochMilli())
                        .filter { it.capability == MobileCapability.HEALTH && it.duration != MobileGrantDuration.DENY }
                        .flatMap { it.dataScope.healthWriteMetrics }
                        .toSet()
                },
            )

        val promptCount = AtomicInteger(0)
        val flow =
            MobileScopedActionFlow(
                subject = subject,
                policyEngine = engine,
                coordinator = coordinator,
                device = device,
                confirm = { review ->
                    promptCount.incrementAndGet()
                    onPrompt(review)
                },
                millis = elapsedRef,
                now = nowRef,
                zone = { zone },
                inForeground = inForeground,
                screenUnlocked = screenUnlocked,
                taskId = taskId,
                sessionId = sessionId,
            )
        return HarnessContext(store, coordinator, engine, device, flow, promptCount)
    }

    private data class HarnessContext(
        val store: MobileGrantStore,
        val coordinator: MobileExecutionCoordinator,
        val engine: MobileGrantPolicyEngine,
        val device: V4UnifiedDeviceAdapter,
        val flow: MobileScopedActionFlow,
        val promptCount: AtomicInteger,
    )

    // ------------------------------------------------------------------------
    // V.4 Scenario 1: Tomorrow afternoon 2h free slot + schedule study + 15m reminder
    // ------------------------------------------------------------------------
    @Test
    fun scenario1TomorrowAfternoonTwoHourStudySlotWith15MinReminder() =
        runBlocking {
            val now = zdt(2026, 4, 5, 10, 0)
            val existingMeetings =
                listOf(
                    MobileCalendarEventRecord("m1", "work", "下午茶沟通", zdt(2026, 4, 6, 13, 0), zdt(2026, 4, 6, 14, 30)),
                    MobileCalendarEventRecord("m2", "work", "晚间同步", zdt(2026, 4, 6, 17, 0), zdt(2026, 4, 6, 18, 0)),
                )
            val h = buildHarness({ now }, { 1_000L }, initialEvents = existingMeetings)
            h.store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                    dataScope =
                        MobileDataScope(
                            calendarIds = setOf("work", "personal"),
                            calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS,
                        ),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now.toEpochMilli(),
                ),
            )

            // 1. Read tomorrow afternoon schedule
            val winStart = zdt(2026, 4, 6, 13, 0)
            val winEnd = zdt(2026, 4, 6, 18, 0)
            val readRes =
                h.flow.process(
                    task("s1-read", "calendar.events", JSONObject().put("start", winStart.toString()).put("end", winEnd.toString()), now),
                    0L,
                )
            assertEquals("succeeded", readRes.getString("status"))
            assertEquals(2, readRes.getJSONObject("data").getInt("count"))

            // 2. Locate contiguous >= 2h slot using real MobileCalendarExecutor.findFreeSlots
            val slots =
                h.device.calendarExecutor.findFreeSlots(
                    h.device.calendarBackend.events.values
                        .toList(),
                    winStart,
                    winEnd,
                    Duration.ofHours(2),
                )
            assertEquals(1, slots.size)
            assertEquals(zdt(2026, 4, 6, 14, 30), slots.single().start)

            // 3. Create 2h study session with 15-min reminder
            val studyStart = slots.single().start
            val studyEnd = studyStart.plus(Duration.ofHours(2))
            val createRes =
                h.flow.process(
                    task(
                        "s1-create",
                        "calendar.create",
                        JSONObject()
                            .put("calendar_id", "personal")
                            .put("title", "学习")
                            .put("start", studyStart.toString())
                            .put("end", studyEnd.toString())
                            .put("reminder_minutes", JSONArray(listOf(15))),
                        now,
                    ),
                    0L,
                )
            assertEquals("succeeded", createRes.getString("status"))

            // 4. Verification read confirms actual calendar record + 15-min reminder + 0 conflicts
            val verifyRes =
                h.flow.process(
                    task("s1-verify", "calendar.events", JSONObject().put("start", winStart.toString()).put("end", winEnd.toString()), now),
                    0L,
                )
            assertEquals("succeeded", verifyRes.getString("status"))
            assertEquals(3, verifyRes.getJSONObject("data").getInt("count"))
            val created =
                h.device.calendarBackend.events.values
                    .single { it.title == "学习" }
            assertEquals(Duration.ofHours(2), Duration.between(created.start, created.end))
            assertEquals(listOf(15), created.reminderMinutes)
            assertTrue(
                h.device.calendarExecutor
                    .findConflicts(
                        h.device.calendarBackend.events.values
                            .toList(),
                    ).isEmpty(),
            )
            assertEquals(0, h.promptCount.get())
        }

    // ------------------------------------------------------------------------
    // V.4 Scenario 2: Project A scan + conflict resolution + move adjustable events
    // ------------------------------------------------------------------------
    @Test
    fun scenario2NextWeekProjectAConflictDetectionAndAutonomousReschedule() =
        runBlocking {
            val now = zdt(2026, 4, 5, 9, 0)
            val initial =
                listOf(
                    MobileCalendarEventRecord("fixed-1", "work", "客户评审会", zdt(2026, 4, 7, 10, 0), zdt(2026, 4, 7, 11, 30)),
                    MobileCalendarEventRecord("fixed-2", "work", "全员例会", zdt(2026, 4, 8, 14, 0), zdt(2026, 4, 8, 15, 0)),
                    MobileCalendarEventRecord("proj-1", "work", "项目 A 需求梳理", zdt(2026, 4, 7, 10, 30), zdt(2026, 4, 7, 11, 30)),
                    MobileCalendarEventRecord("proj-2", "work", "项目 A 接口联调", zdt(2026, 4, 8, 14, 30), zdt(2026, 4, 8, 16, 0)),
                    MobileCalendarEventRecord("proj-3", "work", "项目 A 阶段复盘", zdt(2026, 4, 9, 10, 0), zdt(2026, 4, 9, 11, 0)),
                )
            val h = buildHarness({ now }, { 1_000L }, initialEvents = initial)
            h.store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(calendarIds = setOf("work"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now.toEpochMilli(),
                ),
            )

            val weekStart = zdt(2026, 4, 6, 0, 0)
            val weekEnd = zdt(2026, 4, 13, 0, 0)
            val scan =
                h.flow.process(
                    task("s2-scan", "calendar.events", JSONObject().put("start", weekStart.toString()).put("end", weekEnd.toString()), now),
                    0L,
                )
            assertEquals("succeeded", scan.getString("status"))
            assertEquals(5, scan.getJSONObject("data").getInt("count"))

            val conflicts =
                h.device.calendarExecutor.findConflicts(
                    h.device.calendarBackend.events.values
                        .toList(),
                )
            assertEquals(2, conflicts.size)

            // Move the 2 conflicting Project A events to open free slots while leaving fixed meetings untouched
            val moves =
                listOf(
                    Triple("proj-1", zdt(2026, 4, 7, 14, 0), zdt(2026, 4, 7, 15, 0)),
                    Triple("proj-2", zdt(2026, 4, 8, 16, 0), zdt(2026, 4, 8, 17, 30)),
                )
            for ((idx, move) in moves.withIndex()) {
                val res =
                    h.flow.process(
                        task(
                            "s2-move-${idx + 1}",
                            "calendar.update",
                            JSONObject()
                                .put("event_id", move.first)
                                .put("calendar_id", "work")
                                .put("start", move.second.toString())
                                .put("end", move.third.toString()),
                            now,
                        ),
                        0L,
                    )
                assertEquals("succeeded", res.getString("status"))
            }

            // Verification read confirms 0 conflicts & fixed meetings untouched
            val verify =
                h.flow.process(
                    task(
                        "s2-verify",
                        "calendar.events",
                        JSONObject().put("start", weekStart.toString()).put("end", weekEnd.toString()),
                        now,
                    ),
                    0L,
                )
            assertEquals("succeeded", verify.getString("status"))
            assertTrue(
                h.device.calendarExecutor
                    .findConflicts(
                        h.device.calendarBackend.events.values
                            .toList(),
                    ).isEmpty(),
            )
            assertEquals(
                zdt(2026, 4, 7, 10, 0),
                h.device.calendarBackend.events["fixed-1"]
                    ?.start,
            )
            assertEquals(
                zdt(2026, 4, 8, 14, 0),
                h.device.calendarBackend.events["fixed-2"]
                    ?.start,
            )
            assertEquals(0, h.promptCount.get())
        }

    // ------------------------------------------------------------------------
    // V.4 Scenario 3: Contact lookup + calendar availability -> meeting schedule
    // ------------------------------------------------------------------------
    @Test
    fun scenario3ContactLookupCombinedWithCalendarMeetingSchedule() =
        runBlocking {
            val now = zdt(2026, 4, 6, 9, 0)
            val contacts =
                listOf(
                    ContactRecord(
                        id = "c-1",
                        displayName = "张明",
                        phones = listOf(ContactLabeledValue("+86-13800000001", "mobile")),
                        emails = listOf(ContactLabeledValue("zhangming@example.invalid", "work")),
                        birthday = "1990-05-01",
                        addresses = listOf(ContactLabeledValue("隐私家庭住址", "home")),
                    ),
                )
            val busy = listOf(MobileCalendarEventRecord("b1", "work", "产品评审", zdt(2026, 4, 6, 14, 0), zdt(2026, 4, 6, 15, 0)))
            val h = buildHarness({ now }, { 1_000L }, initialEvents = busy, contacts = contacts)
            h.store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.CONTACTS,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(contactFields = setOf("phone", "email")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now.toEpochMilli(),
                ),
            )
            h.store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                    dataScope = MobileDataScope(calendarIds = setOf("work"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now.toEpochMilli(),
                ),
            )

            // 1. Contact search returns ONLY permitted fields (phone/email) and strips unshared birthday/address
            val contactRes =
                h.flow.process(
                    task(
                        "s3-contact",
                        "contacts.search",
                        JSONObject().put("query", "张明").put("fields", JSONArray(listOf("phone", "email"))),
                        now,
                    ),
                    0L,
                )
            assertEquals("succeeded", contactRes.getString("status"))
            val contactJson = contactRes.getJSONObject("data").getJSONArray("contacts").getJSONObject(0)
            assertEquals("张明", contactJson.getString("name"))
            assertTrue(contactJson.has("phones") && contactJson.has("emails"))
            assertFalse(contactJson.has("birthday"))
            assertFalse(contactJson.has("addresses"))

            // 2. Check today's calendar & schedule 1h meeting in free slot (15:30-16:30)
            val calRes =
                h.flow.process(
                    task(
                        "s3-cal",
                        "calendar.events",
                        JSONObject().put("start", zdt(2026, 4, 6, 13, 0).toString()).put("end", zdt(2026, 4, 6, 18, 0).toString()),
                        now,
                    ),
                    0L,
                )
            assertEquals("succeeded", calRes.getString("status"))
            val bookRes =
                h.flow.process(
                    task(
                        "s3-book",
                        "calendar.create",
                        JSONObject()
                            .put("calendar_id", "work")
                            .put("title", "与张明见面")
                            .put("notes", "联系方式：+86-13800000001 / zhangming@example.invalid")
                            .put("start", zdt(2026, 4, 6, 15, 30).toString())
                            .put("end", zdt(2026, 4, 6, 16, 30).toString()),
                        now,
                    ),
                    0L,
                )
            assertEquals("succeeded", bookRes.getString("status"))
            assertEquals(0, h.promptCount.get())

            // Unshared field ("birthday") MUST trigger confirmation (OUT_OF_SCOPE) and not run autonomously!
            val blocked =
                h.flow.process(
                    task("s3-bday", "contacts.search", JSONObject().put("query", "张明").put("fields", JSONArray(listOf("birthday"))), now),
                    0L,
                )
            assertEquals("unavailable", blocked.getString("status"))
            assertEquals(1, h.promptCount.get())
        }

    // ------------------------------------------------------------------------
    // V.4 Scenario 4: Current location + today's calendar + reminders -> action plan
    // ------------------------------------------------------------------------
    @Test
    fun scenario4LocationCalendarAndRemindersCombinedActionPlan() =
        runBlocking {
            val now = zdt(2026, 4, 6, 10, 0)
            val todayEvents =
                listOf(
                    MobileCalendarEventRecord("t1", "work", "技术评审", zdt(2026, 4, 6, 14, 0), zdt(2026, 4, 6, 15, 30), location = "浦东软件园"),
                )
            val todayReminders =
                listOf(
                    MobileReminderItem(
                        id = "rem-1",
                        listId = InMemoryMobileRemindersStore.DEFAULT_REMINDER_LIST.id,
                        title = "提交季度报销单",
                        priority = ReminderPriority.HIGH,
                        due = zdt(2026, 4, 6, 17, 0),
                        createdAt = now.minusSeconds(3600),
                        updatedAt = now.minusSeconds(3600),
                    ),
                    MobileReminderItem(
                        id = "rem-2",
                        listId = InMemoryMobileRemindersStore.DEFAULT_REMINDER_LIST.id,
                        title = "取快递",
                        priority = ReminderPriority.MEDIUM,
                        due = zdt(2026, 4, 6, 19, 0),
                        createdAt = now.minusSeconds(1800),
                        updatedAt = now.minusSeconds(1800),
                    ),
                )
            val h = buildHarness({ now }, { 1_000L }, initialEvents = todayEvents, initialReminders = todayReminders)
            h.store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.LOCATION,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(locationPrecision = LocationScopePrecision.APPROXIMATE),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now.toEpochMilli(),
                ),
            )
            h.store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(calendarIds = setOf("work"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now.toEpochMilli(),
                ),
            )
            h.store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.REMINDERS,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(allReminders = true),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now.toEpochMilli(),
                ),
            )

            // Cross-tool autonomous chain: location (omitted precision -> APPROXIMATE) + calendar + reminders
            val locRes = h.flow.process(task("s4-loc", "location.current", JSONObject(), now), 0L)
            val calRes =
                h.flow.process(
                    task(
                        "s4-cal",
                        "calendar.events",
                        JSONObject().put("start", zdt(2026, 4, 6, 0, 0).toString()).put("end", zdt(2026, 4, 6, 23, 59).toString()),
                        now,
                    ),
                    0L,
                )
            val remRes = h.flow.process(task("s4-rem", "reminders.list", JSONObject().put("status", "incomplete"), now), 0L)

            assertEquals("succeeded", locRes.getString("status"))
            assertEquals("Shanghai", locRes.getJSONObject("data").getString("city"))
            assertEquals("succeeded", calRes.getString("status"))
            assertEquals(
                "技术评审",
                calRes
                    .getJSONObject("data")
                    .getJSONArray("events")
                    .getJSONObject(0)
                    .getString("title"),
            )
            assertEquals("succeeded", remRes.getString("status"))
            assertEquals(2, remRes.getJSONObject("data").getInt("total"))
            assertEquals(0, h.promptCount.get())
            assertEquals(3, h.coordinator.entriesFor(subject).count { it.autonomous && it.status == MobileExecutionStatus.SUCCEEDED })
        }

    // ------------------------------------------------------------------------
    // V.4 Scenario 5: Weekly Monday 09:00 report reminder skipping statutory holidays
    // ------------------------------------------------------------------------
    @Test
    fun scenario5WeeklyMondayReportReminderSkipsStatutoryNationalDayHoliday() =
        runBlocking {
            val now = zdt(2026, 9, 25, 10, 0)
            val h = buildHarness({ now }, { 1_000L })
            h.store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.REMINDERS,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE, MobileOperationType.UPDATE),
                    dataScope = MobileDataScope(allReminders = true, allowRecurringReminders = true),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now.toEpochMilli(),
                ),
            )

            // 1. Create recurring Monday 09:00 reminder with CN statutory holiday skip
            val recurrenceObj =
                JSONObject()
                    .put("frequency", "weekly")
                    .put("interval", 1)
                    .put("weekdays", JSONArray(listOf("monday")))
                    .put("skip_holidays", true)
                    .put("holiday_region", "CN")
            val firstMonday = zdt(2026, 9, 28, 9, 0) // Mon 2026-09-28 (workday before Oct 1-7 holiday)
            val createRes =
                h.flow.process(
                    task(
                        "s5-create",
                        "reminders.create",
                        JSONObject()
                            .put("title", "提交周报")
                            .put("due", firstMonday.toString())
                            .put("priority", "high")
                            .put("recurrence", recurrenceObj),
                        now,
                    ),
                    0L,
                )
            assertEquals("succeeded", createRes.getString("status"))
            val createdId = createRes.getJSONObject("data").getString("id")

            // 2. Verify recurrence schedule skips Mon 2026-10-05 (National Day statutory holiday!)
            val rec = ReminderRecurrence.fromJson(recurrenceObj)
            val upcoming =
                h.device.remindersExecutor.upcomingOccurrences(
                    recurrence = rec,
                    firstOrAnchorDate = LocalDate.of(2026, 9, 28),
                    timeOfDay = LocalTime.of(9, 0),
                    zone = zone,
                    count = 3,
                )
            assertEquals(
                listOf(LocalDate.of(2026, 9, 28), LocalDate.of(2026, 10, 12), LocalDate.of(2026, 10, 19)),
                upcoming.map { it.toLocalDate() },
            )

            // 3. Completing 2026-09-28 advances directly to 2026-10-12 09:00+08:00 (skipping 2026-10-05)
            val completeRes =
                h.flow.process(task("s5-complete", "reminders.complete", JSONObject().put("id", createdId), now), 0L)
            assertEquals("succeeded", completeRes.getString("status"))
            val nextDue = Instant.parse(completeRes.getJSONObject("data").getJSONObject("next_occurrence").getString("due"))
            assertEquals(zdt(2026, 10, 12, 9, 0), nextDue)

            // 4. Verification read confirms active reminder due on 2026-10-12
            val listRes = h.flow.process(task("s5-list", "reminders.list", JSONObject().put("status", "incomplete"), now), 0L)
            assertEquals("succeeded", listRes.getString("status"))
            assertEquals(1, listRes.getJSONObject("data").getInt("total"))
            assertEquals(
                zdt(2026, 10, 12, 9, 0).toString(),
                listRes
                    .getJSONObject("data")
                    .getJSONArray("reminders")
                    .getJSONObject(0)
                    .getString("due"),
            )
            assertEquals(0, h.promptCount.get())
        }

    // ------------------------------------------------------------------------
    // V.4 Scenario 6: Last 7 days Health Connect summary -> next week workout plan
    // ------------------------------------------------------------------------
    @Test
    fun scenario6HealthSummaryAnalysisAndNextWeekWorkoutPlanScheduling() =
        runBlocking {
            val now = zdt(2026, 4, 5, 20, 0)
            // Seed 6 days of steps (intentionally omit day 4 to verify null-not-zero!) + 2 workouts
            val stepSamples =
                listOf(
                    HealthIntervalSample(zdt(2026, 3, 30, 8, 0), zdt(2026, 3, 30, 20, 0), 9_200.0),
                    HealthIntervalSample(zdt(2026, 3, 31, 8, 0), zdt(2026, 3, 31, 20, 0), 8_500.0),
                    HealthIntervalSample(zdt(2026, 4, 1, 8, 0), zdt(2026, 4, 1, 20, 0), 4_100.0),
                    // 2026-04-02 intentionally absent -> MUST serialize as null, never 0!
                    HealthIntervalSample(zdt(2026, 4, 3, 8, 0), zdt(2026, 4, 3, 20, 0), 6_400.0),
                    HealthIntervalSample(zdt(2026, 4, 4, 8, 0), zdt(2026, 4, 4, 20, 0), 10_800.0),
                    HealthIntervalSample(zdt(2026, 4, 5, 8, 0), zdt(2026, 4, 5, 19, 0), 7_600.0),
                )
            val workouts =
                listOf(
                    HealthWorkoutRecord("running", zdt(2026, 3, 31, 18, 30), zdt(2026, 3, 31, 19, 15), "HealthConnect", "慢跑 5km"),
                    HealthWorkoutRecord("strength_training", zdt(2026, 4, 4, 10, 0), zdt(2026, 4, 4, 10, 50), "HealthConnect", "核心训练"),
                )
            val h =
                buildHarness(
                    { now },
                    { 1_000L },
                    healthSummed = mapOf("steps" to stepSamples),
                    healthWorkouts = workouts,
                )
            h.store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.HEALTH,
                    allowedOperations = setOf(MobileOperationType.READ),
                    dataScope = MobileDataScope(healthReadMetrics = setOf("steps", "workouts", "stand_minutes")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now.toEpochMilli(),
                ),
            )
            h.store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                    dataScope = MobileDataScope(calendarIds = setOf("personal"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    createdAtWallMs = now.toEpochMilli(),
                ),
            )

            // 1. Read 7-day Health Connect summary (steps + workouts + Android-unavailable stand_minutes)
            val metricsRequested = setOf("steps", "workouts", "stand_minutes")
            val summaryArgs =
                JSONObject()
                    .put("start", zdt(2026, 3, 30, 0, 0).toString())
                    .put("end", zdt(2026, 4, 6, 0, 0).toString())
                    .put("interval", "day")
                    .put("metrics", JSONArray(metricsRequested.toList()))
            val denied = runCatching { h.device.healthExecutor.preflightSummary(summaryArgs, metricsRequested) }.exceptionOrNull()
            assertTrue(denied is MobileHealthPermissionException)
            h.device.healthBackend.readPermissions = HealthConnectPermissionCatalog.requiredReadPermissions(setOf("steps", "workouts"))
            val summaryRes =
                h.flow.process(
                    task(
                        "s6-health",
                        "health.summary",
                        summaryArgs,
                        now,
                    ),
                    0L,
                )
            assertEquals("succeeded", summaryRes.getString("status"))
            val metrics = summaryRes.getJSONObject("data").getJSONObject("metrics")
            val stepsSeries = metrics.getJSONObject("steps").getJSONArray("series")
            assertEquals(7, stepsSeries.length())
            // Day index 3 (2026-04-02) has NO samples -> MUST be JSONObject.NULL (never fabricated 0!)
            assertTrue(stepsSeries.getJSONObject(3).isNull("value"))
            assertEquals(2, metrics.getJSONArray("workouts").length())
            assertTrue(metrics.isNull("stand_minutes"))
            assertEquals("stand_minutes", summaryRes.getJSONObject("data").getJSONArray("unavailable_metrics").getString(0))

            // 2. Check next week's personal calendar and schedule 3 workout sessions
            val readNext =
                h.flow.process(
                    task(
                        "s6-cal-read",
                        "calendar.events",
                        JSONObject().put("start", zdt(2026, 4, 6, 0, 0).toString()).put("end", zdt(2026, 4, 13, 0, 0).toString()),
                        now,
                    ),
                    0L,
                )
            assertEquals("succeeded", readNext.getString("status"))
            val planSessions =
                listOf(
                    Triple("慢跑有氧 45 分钟", zdt(2026, 4, 7, 18, 30), zdt(2026, 4, 7, 19, 15)),
                    Triple("力量与核心训练", zdt(2026, 4, 9, 18, 30), zdt(2026, 4, 9, 19, 20)),
                    Triple("周末长距离耐力跑", zdt(2026, 4, 11, 9, 0), zdt(2026, 4, 11, 10, 0)),
                )
            for ((idx, session) in planSessions.withIndex()) {
                val res =
                    h.flow.process(
                        task(
                            "s6-plan-${idx + 1}",
                            "calendar.create",
                            JSONObject()
                                .put("calendar_id", "personal")
                                .put("title", session.first)
                                .put("start", session.second.toString())
                                .put("end", session.third.toString())
                                .put("reminder_minutes", JSONArray(listOf(15))),
                            now,
                        ),
                        0L,
                    )
                assertEquals("succeeded", res.getString("status"))
            }
            assertEquals(3, h.device.calendarBackend.events.size)
            assertEquals(0, h.promptCount.get())
        }

    // ------------------------------------------------------------------------
    // V.4 Scenario 7: Stress test (10 reads + 5 writes + 2 verification reads = 17 calls, 0 prompts)
    //                 + mid-task revocation (immediate halt, 0 replay on re-grant)
    //                 + partial failure recovery
    // ------------------------------------------------------------------------
    @Test
    fun scenario7Stress17CallsZeroPromptsPlusMidTaskRevocationAndPartialFailureRecovery() =
        runBlocking {
            var now = zdt(2026, 4, 5, 19, 0)
            var elapsed = 0L
            val meetings =
                (6..10).map { day ->
                    MobileCalendarEventRecord(
                        id = "meeting-$day",
                        calendarId = "work",
                        title = "团队同步会 #$day",
                        start = zdt(2026, 4, day, 10, 0),
                        end = zdt(2026, 4, day, 11, 0),
                    )
                } +
                    listOf(
                        MobileCalendarEventRecord("stale-study", "personal", "旧学习计划", zdt(2026, 4, 6, 10, 0), zdt(2026, 4, 6, 12, 0)),
                        MobileCalendarEventRecord("movable-study", "personal", "待调整学习", zdt(2026, 4, 7, 10, 30), zdt(2026, 4, 7, 12, 30)),
                    )
            val sharedStorage = InMemoryMobileGrantStorage()
            val h =
                buildHarness(
                    nowRef = { now },
                    elapsedRef = { elapsed },
                    initialEvents = meetings,
                    storage = sharedStorage,
                    inForeground = { false },
                    screenUnlocked = { false },
                    taskId = { "v4-stress-task" },
                    sessionId = { "v4-session-1" },
                )
            val calGrant =
                h.store.upsert(
                    MobileCapabilityGrant(
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations =
                            setOf(
                                MobileOperationType.READ,
                                MobileOperationType.CREATE,
                                MobileOperationType.UPDATE,
                                MobileOperationType.DELETE,
                            ),
                        dataScope =
                            MobileDataScope(
                                calendarIds = setOf("work", "personal"),
                                calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS,
                            ),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.DURING_TASK,
                        allowBackground = true,
                        allowScreenLocked = true,
                        createdAtWallMs = now.toEpochMilli(),
                        boundTaskId = "v4-stress-task",
                        boundSessionId = "v4-session-1",
                    ),
                )

            // Part A: 10 reads across days/calendars (>10 min simulated task time, in background + screen locked!)
            for (i in 1..10) {
                elapsed += 65_000L
                now = now.plusSeconds(65)
                val day = 6 + ((i - 1) % 5)
                val res =
                    h.flow.process(
                        task(
                            "s7-read-$i",
                            "calendar.events",
                            JSONObject()
                                .put("start", zdt(2026, 4, day, 0, 0).toString())
                                .put("end", zdt(2026, 4, day, 23, 59).toString()),
                            now,
                        ),
                        started = elapsed - 35_000L,
                    )
                assertEquals("succeeded", res.getString("status"))
            }

            // Part B: 5 writes (1 auto-delete + 1 update + 3 creates = 5 mutations) with 0 extra prompts
            val deleteRes =
                h.flow.process(
                    task(
                        "s7-w1-del",
                        "calendar.delete",
                        JSONObject().put("event_id", "stale-study").put("calendar_id", "personal"),
                        now,
                    ),
                    elapsed,
                )
            assertEquals("succeeded", deleteRes.getString("status"))
            assertNull(h.device.calendarBackend.events["stale-study"])

            val moveRes =
                h.flow.process(
                    task(
                        "s7-w2-upd",
                        "calendar.update",
                        JSONObject()
                            .put("event_id", "movable-study")
                            .put("calendar_id", "personal")
                            .put("start", zdt(2026, 4, 7, 14, 0).toString())
                            .put("end", zdt(2026, 4, 7, 16, 0).toString()),
                        now,
                    ),
                    elapsed,
                )
            assertEquals("succeeded", moveRes.getString("status"))

            val studyDays = listOf(6, 8, 9)
            for ((idx, day) in studyDays.withIndex()) {
                val res =
                    h.flow.process(
                        task(
                            "s7-w${idx + 3}-create",
                            "calendar.create",
                            JSONObject()
                                .put("calendar_id", "personal")
                                .put("title", "每日两小时学习 (4/$day)")
                                .put("start", zdt(2026, 4, day, 14, 0).toString())
                                .put("end", zdt(2026, 4, day, 16, 0).toString()),
                            now,
                        ),
                        elapsed,
                    )
                assertEquals("succeeded", res.getString("status"))
            }

            // Part C: 2 verification reads confirming 0 conflicts & all meetings untouched
            for (v in 1..2) {
                val verifyRes =
                    h.flow.process(
                        task(
                            "s7-verify-$v",
                            "calendar.events",
                            JSONObject()
                                .put("start", zdt(2026, 4, 6, 0, 0).toString())
                                .put("end", zdt(2026, 4, 11, 23, 59).toString()),
                            now,
                        ),
                        elapsed,
                    )
                assertEquals("succeeded", verifyRes.getString("status"))
            }
            assertEquals(0, h.promptCount.get())
            assertEquals(17, h.coordinator.entriesFor(subject).size)
            assertTrue(
                h.device.calendarExecutor
                    .findConflicts(
                        h.device.calendarBackend.events.values
                            .toList(),
                    ).isEmpty(),
            )

            // Part D: Partial failure recovery (transient failure on one write does not corrupt prior state)
            h.device.calendarBackend.failNextCreateOrUpdate = "Transient calendar provider busy"
            val failedWrite =
                h.flow.process(
                    task(
                        "s7-partial-fail",
                        "calendar.create",
                        JSONObject()
                            .put("calendar_id", "personal")
                            .put("title", "每日两小时学习 (4/10)")
                            .put("start", zdt(2026, 4, 10, 14, 0).toString())
                            .put("end", zdt(2026, 4, 10, 16, 0).toString()),
                        now,
                    ),
                    elapsed,
                )
            assertEquals("failed", failedWrite.getString("status"))
            // Duplicate of failed requestId is blocked by idempotency reservation; fresh retry succeeds cleanly!
            val dupBlocked =
                h.flow.process(
                    task(
                        "s7-partial-fail",
                        "calendar.create",
                        JSONObject()
                            .put("calendar_id", "personal")
                            .put("title", "每日两小时学习 (4/10)")
                            .put("start", zdt(2026, 4, 10, 14, 0).toString())
                            .put("end", zdt(2026, 4, 10, 16, 0).toString()),
                        now,
                    ),
                    elapsed,
                )
            assertEquals("unavailable", dupBlocked.getString("status"))
            val retrySuccess =
                h.flow.process(
                    task(
                        "s7-partial-retry-ok",
                        "calendar.create",
                        JSONObject()
                            .put("calendar_id", "personal")
                            .put("title", "每日两小时学习 (4/10)")
                            .put("start", zdt(2026, 4, 10, 14, 0).toString())
                            .put("end", zdt(2026, 4, 10, 16, 0).toString()),
                        now,
                    ),
                    elapsed,
                )
            assertEquals("succeeded", retrySuccess.getString("status"))
            assertEquals(10, h.device.calendarBackend.events.size) // 5 meetings + 5 study blocks (Mon-Fri)

            // Part E: Mid-task revocation immediately halts in-flight write & re-grant NEVER replays it!
            val enteredWrite = CompletableDeferred<Unit>()
            val releaseWrite = CompletableDeferred<Unit>()
            h.device.beforeMutateHook = { _, verify ->
                enteredWrite.complete(Unit)
                releaseWrite.await()
                verify()
            }
            val inFlightJob =
                async {
                    h.flow.process(
                        task(
                            "s7-revoked-inflight",
                            "calendar.create",
                            JSONObject()
                                .put("calendar_id", "personal")
                                .put("title", "不应写入的日程")
                                .put("start", zdt(2026, 4, 11, 14, 0).toString())
                                .put("end", zdt(2026, 4, 11, 16, 0).toString()),
                            now,
                        ),
                        elapsed,
                    )
                }
            enteredWrite.await()
            assertEquals(1, h.coordinator.revokeCapability(subject, MobileCapability.CALENDAR, now.toEpochMilli() + 10L))
            releaseWrite.complete(Unit)
            assertTrue(runCatching { inFlightJob.await() }.exceptionOrNull() is CancellationException)
            assertTrue(
                h.device.calendarBackend.events.values
                    .none { it.title == "不应写入的日程" },
            )

            // Re-grant CALENDAR under a fresh grantId — revoked requestId STILL MUST NOT replay!
            h.device.beforeMutateHook = null
            h.store.upsert(calGrant.copy(grantId = UUID.randomUUID().toString(), createdAtWallMs = now.toEpochMilli() + 20L))
            val replayRes =
                h.flow.process(
                    task(
                        "s7-revoked-inflight",
                        "calendar.create",
                        JSONObject()
                            .put("calendar_id", "personal")
                            .put("title", "不应写入的日程")
                            .put("start", zdt(2026, 4, 11, 14, 0).toString())
                            .put("end", zdt(2026, 4, 11, 16, 0).toString()),
                        now.plusSeconds(1),
                    ),
                    elapsed,
                )
            assertEquals("unavailable", replayRes.getString("status"))
            assertTrue(replayRes.getString("error").contains("撤销"))
            assertEquals(0, h.promptCount.get())
        }

    // ------------------------------------------------------------------------
    // Section 6 System Prompt Purity & Preview == Sent Parity Check
    // ------------------------------------------------------------------------
    @Test
    fun section6PhoneContextPromptPreviewMatchesSentAndContainsZeroWorkflowDirectives() {
        val model =
            PhonePrompts(
                firstEnabled = true,
                everyEnabled = true,
                mobileReading = true,
                language = true,
                time = true,
                timeZone = true,
                deviceState = false,
                location = false,
            )
        val snapshot =
            PhoneContextSnapshot(
                now = ZonedDateTime.of(2026, 4, 6, 9, 30, 0, 0, zone),
                language = "zh-CN",
            )
        val firstPreview = previewPhonePrompt(model, first = true, snapshot = snapshot)
        val firstSent = renderPhonePrompt(model, first = true, snapshot = snapshot)
        assertEquals(firstPreview.text, firstSent)
        assertTrue(firstSent.contains("<mobile platform=\"android\" version=\"1\">"))
        assertTrue(firstSent.contains("<language locale=\"zh-CN\"/>"))
        assertTrue(firstSent.contains("<timezone id=\"Asia/Shanghai\""))
        assertNotNull(firstPreview.forMessage(withImages = true))

        val followPreview = previewPhonePrompt(model, first = false, snapshot = snapshot)
        val followSent = renderPhonePrompt(model, first = false, snapshot = snapshot)
        assertEquals(followPreview.text, followSent)

        // Zero workflow/preference/confirmation/call-count/readback/tool-steering directives!
        val combined = "$firstSent\n$followSent\n${model.readingTags}"
        val forbiddenDirectives =
            listOf(
                "确认",
                "回读",
                "最多",
                "优先",
                "先查询",
                "步骤",
                "calendar.",
                "reminders.",
                "contacts.",
                "health.",
                "always ask",
                "must confirm",
                "max calls",
            )
        for (phrase in forbiddenDirectives) {
            assertFalse(
                "Prompt must not leak workflow/policy directive '$phrase': $combined",
                combined.contains(phrase, ignoreCase = true),
            )
        }
    }
}
