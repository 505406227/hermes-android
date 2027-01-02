package app.hermes.android

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class Batch1022ConnectorParityTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val baseWallMs = Instant.parse("2026-06-01T08:00:00Z").toEpochMilli()
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://hermes-b1.example",
            accountIdentity = "acct-b1",
            deviceId = "dev-b1",
            botProfile = "default",
        )

    private class FakeCalBackend(
        private val calendars: List<MobileCalendarInfo>,
    ) : CalendarProviderBackend {
        var readGranted = true
        var writeGranted = true
        val events = linkedMapOf<String, MobileCalendarEventRecord>()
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

        override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord {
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
            return rec
        }

        override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = error("Unexpected updateEvent call")

        override fun deleteEvent(eventId: String): Boolean = events.remove(eventId) != null
    }

    private class FakeAlarmHandler : MobileAlarmRequestHandler {
        val cancelled = mutableListOf<String>()

        override fun permitted(): Boolean = true

        override fun listAlarms(): JSONObject = JSONObject().put("alarms", JSONArray())

        override fun createAlarm(action: MobileAction.Alarm): JSONObject = JSONObject().put("id", "a1").put("created", true)

        override fun startTimer(action: MobileAction.Timer): JSONObject = JSONObject().put("id", "t1").put("started", true)

        override fun cancelAlarm(id: String): JSONObject {
            cancelled.add(id)
            return JSONObject().put("id", id).put("cancelled", true)
        }
    }

    private fun buildDispatcher(
        store: MobileGrantStore,
        coordinator: MobileExecutionCoordinator,
        calBackend: FakeCalBackend,
        alarmHandler: FakeAlarmHandler,
    ): MobileBackgroundRequestDispatcher =
        MobileBackgroundRequestDispatcher(
            subject = subject,
            store = store,
            coordinator = coordinator,
            calendarExecutor = MobileCalendarExecutor(calBackend, { Instant.ofEpochMilli(baseWallMs) }) { zone },
            remindersExecutor =
                MobileRemindersExecutor(
                    InMemoryMobileRemindersStore(),
                    DefaultRegionalHolidayCalendar(),
                    { Instant.ofEpochMilli(baseWallMs) },
                ) { zone },
            contactsExecutor =
                MobileContactsExecutor(
                    object : ContactsProviderBackend {
                        override fun hasReadPermission(): Boolean = false

                        override fun searchContacts(
                            query: String,
                            limit: Int,
                            fields: Set<String>,
                        ): List<ContactRecord> = emptyList()
                    },
                ),
            healthExecutor =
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
                    Clock.fixed(Instant.ofEpochMilli(baseWallMs), zone),
                ) { zone },
            locationSource =
                object : MobileLocationSource {
                    override fun permission(): PhoneLocationPrecision? = null

                    override suspend fun sample(precision: PhoneLocationPrecision): MobilePlace? = null
                },
            calendarReadPermitted = { calBackend.hasReadPermission() },
            calendarWritePermitted = { calBackend.hasWritePermission() },
            contactsReadPermitted = { false },
            availableCalendarIds = { calBackend.listCalendars(true).mapTo(mutableSetOf()) { it.id } },
            clockWallMs = { baseWallMs },
            alarmHandler = alarmHandler,
        )

    private fun claimed(
        id: String,
        op: String,
        args: JSONObject = JSONObject(),
    ) = MobileClaimedRequest(
        id = id,
        profile = subject.botProfile,
        deviceId = subject.deviceId,
        operation = op,
        arguments = args,
        status = "running",
        createdAt = baseWallMs / 1000.0,
        expiresAt = baseWallMs / 1000.0 + 300.0,
        lease = "1".repeat(32),
        claimedAt = baseWallMs / 1000.0,
    )

    @Test
    fun removedUpstreamOperationsAreRejectedWhileSupportedReminderAndAlarmOpsSucceed() =
        runBlocking {
            withTimeout(5_000L) {
                for (removed in listOf("calendar.update", "calendar.delete", "reminders.delete")) {
                    assertNull("Expected $removed removed from connectorOperationMapping", connectorOperationMapping(removed))
                }
                assertEquals(MobileCapability.REMINDERS to MobileOperationType.UPDATE, connectorOperationMapping("reminders.update"))
                assertEquals(MobileCapability.REMINDERS to MobileOperationType.UPDATE, connectorOperationMapping("reminders.complete"))
                assertEquals(MobileCapability.REMINDERS to MobileOperationType.DELETE, connectorOperationMapping("alarms.cancel"))

                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
                val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
                val calBackend =
                    FakeCalBackend(
                        listOf(MobileCalendarInfo("cal-1", 1L, "工作", "a@example.invalid", "local", writable = true, primary = true)),
                    )
                val alarms = FakeAlarmHandler()
                val dispatcher = buildDispatcher(store, coordinator, calBackend, alarms)
                store.upsert(
                    MobileCapabilityGrant(
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                        dataScope = MobileDataScope(calendarIds = setOf("cal-1"), calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = true,
                        createdAtWallMs = baseWallMs,
                    ),
                )
                store.upsert(
                    MobileCapabilityGrant(
                        subject = subject,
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
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = true,
                        createdAtWallMs = baseWallMs,
                    ),
                )

                for (removed in listOf("calendar.update", "calendar.delete", "reminders.delete")) {
                    for (fg in listOf(true, false)) {
                        val out =
                            dispatcher.executeWithDecision(
                                claimed("rm-$removed-$fg", removed, JSONObject().put("id", "x").put("event_id", "x")),
                                screenUnlocked = true,
                                inForeground = fg,
                            )
                        val payload = (out as MobileDispatchOutcome.Denied).payload
                        assertEquals("unavailable", payload.status)
                    }
                }
                val cancelOut =
                    dispatcher.executeWithDecision(
                        claimed("cancel-ok", "alarms.cancel", JSONObject().put("id", "al-7")),
                        screenUnlocked = true,
                        inForeground = false,
                    )
                assertEquals("succeeded", (cancelOut as MobileDispatchOutcome.Executed).payload.status)
                assertEquals(listOf("al-7"), alarms.cancelled)
            }
        }

    @Test
    fun legacyCalendarOnlyUnsupportedOpsStayRevocableButNeverPermittingAndMixedGrantDoesNotWiden() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val legacyOnly =
            store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.UPDATE, MobileOperationType.DELETE),
                    dataScope = MobileDataScope(calendarIds = setOf("cal-1")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    allowBackground = true,
                    createdAtWallMs = baseWallMs,
                ),
            )
        assertTrue(legacyOnly.hasLegacyUnsupportedOperationsOnly())
        assertFalse(legacyOnly.isPermittingAt(baseWallMs))
        assertEquals(
            "旧规则 · 点此撤销",
            formatCompactGrantedSummary(
                MobileCapability.CALENDAR,
                legacyOnly,
                baseWallMs,
                context = TestXmlResources.contextFor(HermesLocale.ZH_CN),
            ),
        )
        assertTrue(store.activeGrantsFor(subject, baseWallMs).any { it.grantId == legacyOnly.grantId })
        assertFalse(hasAnyPermittingGrant(store, subject, baseWallMs))
        assertFalse(hasPersistentGrant(store, subject, baseWallMs))
        assertFalse(hasForegroundPermittingGrant(store, subject, MobileCapability.CALENDAR, baseWallMs, "calendar.events"))
        assertTrue(ConnectorWireRegistration.fromActiveGrants(listOf(legacyOnly)).grants.isEmpty())

        store.revokeGrant(subject, legacyOnly.grantId, baseWallMs + 10L)
        assertTrue(store.activeGrantsFor(subject, baseWallMs + 10L).isEmpty())

        val mixed =
            MobileCapabilityGrant(
                subject = subject,
                capability = MobileCapability.CALENDAR,
                allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.UPDATE),
                dataScope = MobileDataScope(calendarIds = setOf("cal-1")),
                confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                createdAtWallMs = baseWallMs,
            )
        assertEquals(setOf(MobileOperationType.READ), mixed.effectiveSupportedOperations())
        assertFalse(mixed.hasLegacyUnsupportedOperationsOnly())
        val wire = ConnectorWireRegistration.fromActiveGrants(listOf(mixed))
        assertEquals(setOf("calendar.read"), wire.grants)
        val calPerms =
            evaluateCapabilityPermissionItems(
                capability = MobileCapability.CALENDAR,
                selectedOperations = mixed.effectiveSupportedOperations(),
                dataScope = mixed.dataScope,
                allowBackground = false,
                snapshot = MobileGrantOsPermissionSnapshot(calendarReadGranted = true, calendarWriteGranted = false),
                context = TestXmlResources.contextFor(HermesLocale.ZH_CN),
            )
        assertTrue(calPerms.none { it.id == "calendar.write" && it.requiredForSelectedConfig })
    }

    @Test
    fun remindersDeleteUsesCancelAlarmLabelAndSupportsPerOpAlwaysAskOverride() =
        runBlocking {
            withTimeout(5_000L) {
                val zhContext = TestXmlResources.contextFor(HermesLocale.ZH_CN)
                assertEquals(
                    "取消应用闹钟或倒计时",
                    operationLabelFor(MobileCapability.REMINDERS, MobileOperationType.DELETE, context = zhContext),
                )
                val sanitized =
                    buildSanitizedEditorGrant(
                        grantId = "rem-1",
                        subject = subject,
                        capability = MobileCapability.REMINDERS,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        selectedOperations = setOf(MobileOperationType.READ, MobileOperationType.DELETE),
                        dataScope = MobileDataScope(allReminders = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        operationConfirmationOverrides = mapOf(MobileOperationType.DELETE to MobileConfirmationMode.ALWAYS_ASK),
                        nowWallMs = baseWallMs,
                    )
                assertNotNull(sanitized)
                val grant = requireNotNull(sanitized)
                assertTrue("alarms.manage" in ConnectorWireRegistration.fromActiveGrants(listOf(grant)).grants)
                assertTrue(
                    formatCompactGrantedSummary(MobileCapability.REMINDERS, grant, baseWallMs, context = zhContext)
                        .contains("取消应用闹钟或倒计时"),
                )

                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
                val coordinator = MobileExecutionCoordinator(store) { baseWallMs }
                store.upsert(grant)
                val dispatcher =
                    buildDispatcher(
                        store,
                        coordinator,
                        FakeCalBackend(emptyList()),
                        FakeAlarmHandler(),
                    )
                val out =
                    dispatcher.executeWithDecision(
                        claimed("ask-cancel", "alarms.cancel", JSONObject().put("id", "alarm-99")),
                        screenUnlocked = true,
                        inForeground = true,
                    )
                assertTrue(out is MobileDispatchOutcome.NeedsConfirmation)
                assertEquals(
                    ConfirmationReason.USER_ALWAYS_ASK,
                    (out as MobileDispatchOutcome.NeedsConfirmation).decision.reason,
                )
            }
        }

    @Test
    fun calendarCreateEnforcesUpstreamFieldsWhileReadRetainsFullEventMetadata() {
        val calBackend =
            FakeCalBackend(
                listOf(MobileCalendarInfo("cal-1", 1L, "工作", "a@example.invalid", "local", writable = true, primary = true)),
            )
        calBackend.events["existing"] =
            MobileCalendarEventRecord(
                id = "existing",
                calendarId = "cal-1",
                title = "Full Metadata Meeting",
                start = Instant.parse("2026-06-02T09:00:00Z"),
                end = Instant.parse("2026-06-02T10:00:00Z"),
                allDay = false,
                location = "Room 302",
                rrule = "FREQ=WEEKLY;COUNT=4",
                reminderMinutes = listOf(10, 30),
            )
        val executor = MobileCalendarExecutor(calBackend, { Instant.ofEpochMilli(baseWallMs) }) { zone }
        val created =
            executor.executeWireCreate(
                JSONObject()
                    .put("title", "Clean Event")
                    .put("start", "2026-06-02T11:00:00Z")
                    .put("end", "2026-06-02T12:00:00Z")
                    .put("notes", "Upstream note")
                    .put("calendar_id", "cal-1"),
                writableCalendarIds = setOf("cal-1"),
            )
        assertTrue(created.getBoolean("created"))

        for (extra in listOf("reminder_minutes", "alarms", "location", "rrule", "recurrence", "all_day")) {
            val args =
                JSONObject()
                    .put("title", "Clean Event")
                    .put("start", "2026-06-02T11:00:00Z")
                    .put("end", "2026-06-02T12:00:00Z")
                    .put(extra, if (extra == "all_day") true else "val")
            try {
                parseCalendarCreateArguments(args)
                fail("Expected $extra to be rejected")
            } catch (_: IllegalArgumentException) {
            }
        }

        val read =
            executor.executeWireEvents(
                JSONObject()
                    .put("start", "2026-06-02T00:00:00Z")
                    .put("end", "2026-06-03T00:00:00Z"),
                allowedCalendarIds = setOf("cal-1"),
            )
        val first = read.getJSONArray("events").getJSONObject(0)
        assertEquals("Room 302", first.getString("location"))
        assertEquals("FREQ=WEEKLY;COUNT=4", first.getString("rrule"))
        assertEquals(2, first.getJSONArray("reminder_minutes").length())
    }

    @Test
    fun duplicateCalendarNamesDoNotAutoPickAndUpstreamTitleKeepsLocalDisambiguationOffWire() {
        val dup1 = MobileCalendarInfo("10", 10L, "工作", "a@example.com", "google", writable = true, primary = true)
        val dup2 = MobileCalendarInfo("11", 11L, "工作", "b@example.com", "google", writable = true, primary = false)
        assertEquals(emptySet<String>(), defaultInitialCalendarSelection(listOf(dup1, dup2)))

        val unique1 = MobileCalendarInfo("1", 1L, "个人", "a@example.com", "local", writable = true, primary = true)
        val unique2 = MobileCalendarInfo("2", 2L, "团队", "a@example.com", "local", writable = true, primary = false)
        assertEquals(setOf("1"), defaultInitialCalendarSelection(listOf(unique1, unique2)))

        val localLabel = formatCalendarTargetDisplayLabelZh(dup1, listOf(dup1, dup2))
        val target = WritableCalendar(id = 10L, label = localLabel, fingerprint = "fp-10", upstreamTitle = dup1.title)
        val cap =
            MobileSessionScopeCap(
                allowedOperations = setOf("calendar.create"),
                allowedCapabilities = setOf(MobileCapability.CALENDAR),
                allowedCalendarIds = setOf("10"),
                calendarFingerprint = target.fingerprint,
                calendarAlias = "alias-10",
                calendarLabel = target.upstreamTitle,
                requirePerActionConfirmation = true,
                allowBackground = false,
            )
        val wireJson = cap.toWireRegistration().toJson(token = "t".repeat(32)).toString()
        assertFalse(wireJson.contains("a@example.com"))
        assertFalse(wireJson.contains("#10"))
    }

    @Test
    fun readOnlyAndUnknownWritableCalendarsNeverAdvertiseCalendarWriteAndDowngradePropagates() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { baseWallMs }
        val calGrant =
            store.upsert(
                MobileCapabilityGrant(
                    subject = subject,
                    capability = MobileCapability.CALENDAR,
                    allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                    dataScope = MobileDataScope(calendarIds = setOf("cal-ro", "cal-rw")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                    duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                    allowBackground = true,
                    createdAtWallMs = baseWallMs,
                ),
            )

        // 1. Unknown writability (null / omitted) MUST fail closed: readable stays readable, NO calendar.write.
        val wireUnknown =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(calGrant),
                availableCalendarIds = setOf("cal-ro", "cal-rw"),
                writableCalendarIds = null,
            )
        assertEquals(setOf("calendar.read"), wireUnknown.grants)
        assertTrue(wireUnknown.calendarAliases.all { !it.writable })

        // 2. Read-only single selection stays readable with writable = false and NO calendar.write.
        val roOnlyGrant = calGrant.copy(dataScope = MobileDataScope(calendarIds = setOf("cal-ro")))
        val wireRoOnly =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(roOnlyGrant),
                availableCalendarIds = setOf("cal-ro", "cal-rw"),
                writableCalendarIds = setOf("cal-rw"),
            )
        assertEquals(setOf("calendar.read"), wireRoOnly.grants)
        assertFalse(wireRoOnly.calendarAliases.single().writable)

        // 3. Mixed read-only + writable selection reports accurate per-calendar writable flags.
        val wireMixed =
            ConnectorWireRegistration.fromActiveGrants(
                grants = listOf(calGrant),
                availableCalendarIds = setOf("cal-ro", "cal-rw"),
                writableCalendarIds = setOf("cal-rw"),
            )
        assertEquals(setOf("calendar.read", "calendar.write"), wireMixed.grants)
        val mixedById = wireMixed.calendarAliases.associateBy { it.id }
        assertEquals(false, mixedById["cal-ro"]?.writable)
        assertEquals(true, mixedById["cal-rw"]?.writable)

        // 4. Writable downgraded to read-only propagates through evaluateConnectorBackgroundEligibility.
        var liveWritable = setOf("cal-rw")
        val beforeDowngrade =
            evaluateConnectorBackgroundEligibility(
                store = store,
                subject = subject,
                screenUnlocked = true,
                nowWallMs = baseWallMs,
                availableCalendarIds = setOf("cal-ro", "cal-rw"),
                writableCalendarIds = liveWritable,
            )
        assertTrue("calendar.write" in beforeDowngrade.wireRegistration.grants)
        liveWritable = emptySet()
        val afterDowngrade =
            evaluateConnectorBackgroundEligibility(
                store = store,
                subject = subject,
                screenUnlocked = true,
                nowWallMs = baseWallMs,
                availableCalendarIds = setOf("cal-ro", "cal-rw"),
                writableCalendarIds = liveWritable,
            )
        assertEquals(setOf("calendar.read"), afterDowngrade.wireRegistration.grants)
        assertTrue(afterDowngrade.wireRegistration.calendarAliases.all { !it.writable })

        // 5. Background restore passes real writableCalendarIds lambda (never defaults to writable).
        val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
        metaStore.save(ConnectorPersistedBindingMeta.fromSubject(subject, subject.deviceId))
        val unlockedPhoneLock =
            object : PhoneLock {
                override fun unlocked(): Boolean = true

                override fun observe(onLock: () -> Unit): AutoCloseable = AutoCloseable {}
            }
        val restored =
            MobileConnectorBackgroundRegistry.restoreBindingFromPersistedMeta(
                metadataStore = metaStore,
                grantStore = store,
                accountOrigin = subject.normalizedOrigin,
                accountIdentity = subject.accountIdentity,
                registrationWithdrawnOrPending = false,
                deviceBindingResolver = { MobileBinding(subject.deviceId, "k".repeat(43)) },
                phoneLock = unlockedPhoneLock,
                availableCalendars = {
                    mapOf(
                        "cal-ro" to DeviceCalendar(1L, "节假日"),
                        "cal-rw" to DeviceCalendar(2L, "工作"),
                    )
                },
                writableCalendarIds = { emptySet() },
                transportBuilder = { _, _, _, _, _ ->
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> = emptyList()

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                    }
                },
                clockWallMs = { baseWallMs },
            )
        assertNotNull(restored)
        assertEquals(emptySet<String>(), requireNotNull(restored).writableCalendarIds())
        MobileConnectorBackgroundRegistry.clearBinding(subject = subject, metadataStore = metaStore, clearPersisted = true)
    }

    @Test
    fun wireAccessRequestStringExtractorsIgnoreJsonNullAndNonStrings() {
        val calArgs =
            JSONObject()
                .put(
                    "calendar_ids",
                    JSONArray()
                        .put("work")
                        .put(JSONObject.NULL)
                        .put(123)
                        .put("  ")
                        .put("personal"),
                ).put("calendar_id", JSONObject.NULL)
        assertEquals(setOf("work", "personal"), extractWireCalendarIds(calArgs))
        assertEquals(emptySet<String>(), extractWireCalendarIds(JSONObject().put("calendar_id", JSONObject.NULL)))
        assertEquals(setOf("solo"), extractWireCalendarIds(JSONObject().put("calendar_id", " solo ")))

        val contactArgs =
            JSONObject()
                .put(
                    "fields",
                    JSONArray()
                        .put("Phone")
                        .put(JSONObject.NULL)
                        .put(true)
                        .put("")
                        .put("EMAIL"),
                )
        assertEquals(setOf("phone", "email"), extractWireContactFields(contactArgs))

        val healthArgs =
            JSONObject()
                .put(
                    "metrics",
                    JSONArray()
                        .put("Steps")
                        .put(JSONObject.NULL)
                        .put(42)
                        .put(" "),
                ).put(
                    "entries",
                    JSONArray()
                        .put(JSONObject().put("metric", JSONObject.NULL))
                        .put(JSONObject().put("metric", "Weight"))
                        .put(JSONObject().put("metric", 99)),
                )
        assertEquals(setOf("steps", "weight"), extractWireHealthMetrics(healthArgs))
    }
}
