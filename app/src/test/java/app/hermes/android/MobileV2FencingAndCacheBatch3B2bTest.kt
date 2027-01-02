package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MobileV2FencingAndCacheBatch3B2bTest {
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://example.test",
            accountIdentity = "acct-1",
            deviceId = "dev_phone_1",
            botProfile = "lab",
        )

    private val binding = MobileBinding("dev_phone_1", "m".repeat(43))

    private class InMemoryPrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)

        override fun getString(
            key: String?,
            defValue: String?,
        ): String? = (data[key] as? String) ?: defValue

        override fun getStringSet(
            key: String?,
            defValues: MutableSet<String>?,
        ): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        }

        override fun getInt(
            key: String?,
            defValue: Int,
        ): Int = (data[key] as? Int) ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ): Long = (data[key] as? Long) ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ): Float = (data[key] as? Float) ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean = (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val pending = LinkedHashMap<String, Any?>()
                private var clearAll = false

                override fun putString(
                    key: String?,
                    value: String?,
                ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ): SharedPreferences.Editor = apply { if (key != null) pending[key] = values?.toSet() }

                override fun putInt(
                    key: String?,
                    value: Int,
                ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }

                override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = null }

                override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

                override fun commit(): Boolean {
                    apply()
                    return true
                }

                override fun apply() {
                    if (clearAll) data.clear()
                    pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private fun fakeContext(prefs: SharedPreferences = InMemoryPrefs()): Context =
        object : ContextWrapper(null) {
            private val xmlContext = TestXmlResources.multiLocaleContext()

            override fun getApplicationContext(): Context = this

            override fun getResources(): Resources = xmlContext.resources

            override fun createConfigurationContext(overrideConfiguration: Configuration): Context =
                xmlContext.createConfigurationContext(overrideConfiguration)

            override fun getSharedPreferences(
                name: String?,
                mode: Int,
            ): SharedPreferences = prefs
        }

    private fun claimedReq(
        id: String,
        op: String,
        args: JSONObject = JSONObject(),
        createdAt: Double = 1_000.0,
        expiresAt: Double = 1_030.0,
        claimedAt: Double? = 1_000.0,
    ) = MobileClaimedRequest(
        id = id,
        profile = subject.botProfile,
        deviceId = subject.deviceId,
        operation = op,
        arguments = args,
        status = "running",
        createdAt = createdAt,
        expiresAt = expiresAt,
        lease = "a".repeat(32),
        claimedAt = claimedAt,
    )

    private fun makeGrant(
        id: String,
        capability: MobileCapability,
        ops: Set<MobileOperationType>,
        scope: MobileDataScope = MobileDataScope(allCalendars = true, allReminders = true),
        duration: MobileGrantDuration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        allowBackground: Boolean = true,
        allowScreenLocked: Boolean = true,
        confirmation: MobileConfirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
    ) = MobileCapabilityGrant(
        grantId = id,
        subject = subject,
        capability = capability,
        allowedOperations = ops,
        dataScope = scope,
        confirmationMode = confirmation,
        duration = duration,
        allowBackground = allowBackground,
        allowScreenLocked = allowScreenLocked,
        createdAtWallMs = 1_000L,
    )

    private val testScope = AccountStorageScope.beforeProviders("https://example.test/".toHttpUrl(), "acct-1")

    private fun emptyCalendarBackend(
        events: List<MobileCalendarEventRecord> = emptyList(),
        onCreate: () -> Unit = {},
    ): CalendarProviderBackend =
        object : CalendarProviderBackend {
            override fun hasReadPermission() = true

            override fun hasWritePermission() = true

            override fun listCalendars(includeReadOnly: Boolean) =
                listOf(MobileCalendarInfo("cal-1", 1L, "Main", "acct", "local", writable = true))

            override fun queryEvents(
                calendarIds: Set<String>,
                start: Instant,
                end: Instant,
                zone: ZoneId,
            ) = events

            override fun getEventById(eventId: String) = events.firstOrNull { it.id == eventId }

            override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord {
                onCreate()
                return MobileCalendarEventRecord("evt-1", input.calendarId ?: "cal-1", input.title, input.start, input.end)
            }

            override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = error("unexpected update")

            override fun deleteEvent(eventId: String): Boolean = error("unexpected delete")
        }

    private fun stubContactsBackend(onSearch: () -> Unit = {}): ContactsProviderBackend =
        object : ContactsProviderBackend {
            override fun hasReadPermission() = true

            override fun searchContacts(
                query: String,
                limit: Int,
                fields: Set<String>,
            ): List<ContactRecord> {
                onSearch()
                return listOf(ContactRecord("c1", "Alice"))
            }
        }

    private fun stubHealthBackend(
        writeError: Throwable? = null,
        onInsert: () -> Unit = {},
    ): HealthConnectBackend =
        object : HealthConnectBackend {
            override fun availability() = HealthConnectAvailability.Available

            override suspend fun grantedPermissions() =
                HealthConnectPermissionCatalog.requiredWritePermissions(listOf("water")) +
                    HealthConnectPermissionCatalog.requiredReadPermissions(listOf("steps", "water")) +
                    HealthConnectPermissionCatalog.backgroundReadPermission

            override suspend fun readSummedIntervals(
                metric: String,
                start: Instant,
                end: Instant,
            ) = listOf(HealthIntervalSample(start, start.plusSeconds(60), 100.0))

            override suspend fun readMeasuredPoints(
                metric: String,
                start: Instant,
                end: Instant,
            ) = emptyList<HealthPointSample>()

            override suspend fun readBloodPressure(
                start: Instant,
                end: Instant,
            ) = emptyList<HealthBloodPressureSample>()

            override suspend fun readSleepNights(
                start: Instant,
                end: Instant,
            ) = emptyList<HealthSleepNightRecord>()

            override suspend fun readMindfulnessIntervals(
                start: Instant,
                end: Instant,
            ) = emptyList<HealthIntervalSample>()

            override suspend fun readWorkouts(
                start: Instant,
                end: Instant,
            ) = emptyList<HealthWorkoutRecord>()

            override suspend fun writeEntries(entries: List<HealthLogEntry>): List<HealthLoggedRecord> {
                if (writeError != null) throw writeError
                onInsert()
                return entries.map { HealthLoggedRecord(it, "rec-${it.metric}") }
            }
        }

    private fun stubLocationSource(
        osPerm: PhoneLocationPrecision = PhoneLocationPrecision.PRECISE,
        wallMs: () -> Long,
        onSample: (PhoneLocationPrecision) -> Unit = {},
    ): MobileLocationSource =
        object : MobileLocationSource {
            override fun permission() = osPerm

            override suspend fun sample(precision: PhoneLocationPrecision): MobilePlace? {
                onSample(precision)
                val fix =
                    PhoneLocationFix(
                        latitude = 31.2304,
                        longitude = 121.4737,
                        accuracyMeters = 10f,
                        elapsedNanos = 1_000_000L,
                        timestampMillis = wallMs(),
                    )
                return if (precision == PhoneLocationPrecision.PRECISE) {
                    MobilePlace.precise(fix)
                } else {
                    MobilePlace.city(fix, "Shanghai")
                }
            }
        }

    @Test
    fun preSideEffectRevocationBlocksWriteWithoutConsumingOnceOrWedgingLedger() =
        runBlocking {
            var now = 1_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coordinator = MobileExecutionCoordinator(store) { now }
            store.upsert(
                makeGrant(
                    id = "once-cal",
                    capability = MobileCapability.CALENDAR,
                    ops = setOf(MobileOperationType.CREATE),
                    duration = MobileGrantDuration.ONCE,
                ),
            )
            val writes = AtomicInteger(0)
            val listCalls = AtomicInteger(0)
            val revokingCalendar =
                object : CalendarProviderBackend by emptyCalendarBackend(onCreate = { writes.incrementAndGet() }) {
                    override fun listCalendars(includeReadOnly: Boolean): List<MobileCalendarInfo> {
                        // First call feeds buildAccessRequest().writableCalendarIds(); revoke on the 2nd call inside preflightWireCreate!
                        if (listCalls.incrementAndGet() >= 2) {
                            store.revokeGrant(subject, "once-cal", now)
                        }
                        return listOf(MobileCalendarInfo("cal-1", 1L, "Main", "acct", "local", writable = true))
                    }
                }
            val ledger = MobileEffectLedger(fakeContext(), testScope, subject.botProfile)
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    calendarExecutor = MobileCalendarExecutor(revokingCalendar),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    availableCalendarIds = { setOf("cal-1") },
                    clockWallMs = { now },
                )
            val outcome =
                dispatcher.executeWithDecision(
                    request =
                        claimedReq(
                            id = "req-revoked-cal",
                            op = "calendar.create",
                            args =
                                JSONObject()
                                    .put("title", "Should not write")
                                    .put("calendar_id", "cal-1")
                                    .put("start", "2026-12-30T10:00:00Z")
                                    .put("end", "2026-12-30T11:00:00Z"),
                            expiresAt = 1_030.0,
                            claimedAt = 1_000.0,
                        ),
                    screenUnlocked = true,
                    inForeground = true,
                    binding = binding,
                    effectLedger = ledger,
                )
            assertEquals(MobileDispatchOutcome.Revoked, outcome)
            assertEquals(0, writes.get())
            assertNull(ledger.unconfirmed)
            // ONCE grant was never consumed before commit (only revoked explicitly by test).
            assertNull(store.grantById(subject, "once-cal")?.consumedAtWallMs)
        }

    @Test
    fun committedWriteRevokedAfterCommitPreservesTruthfulLocalOutcomeWithoutFalseUnavailable() =
        runBlocking {
            val now = 1_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coordinator = MobileExecutionCoordinator(store) { now }
            store.upsert(
                makeGrant(
                    id = "rem-write",
                    capability = MobileCapability.REMINDERS,
                    ops = setOf(MobileOperationType.CREATE, MobileOperationType.UPDATE),
                    scope = MobileDataScope(allReminders = true, allowRecurringReminders = true),
                ),
            )
            // Control case (#996 ④): unrevoked recurring complete spawns exactly 1 next_occurrence.
            val controlStore = InMemoryMobileRemindersStore()
            controlStore.upsertItem(
                MobileReminderItem(
                    id = "rec-ctrl",
                    listId = InMemoryMobileRemindersStore.DEFAULT_REMINDER_LIST.id,
                    title = "Control daily",
                    notes = null,
                    priority = ReminderPriority.NONE,
                    due = Instant.parse("2026-12-30T09:00:00Z"),
                    dueDate = null,
                    allDay = false,
                    completed = false,
                    completedAt = null,
                    recurrence = ReminderRecurrence(ReminderRecurrenceFrequency.DAILY),
                    createdAt = Instant.ofEpochMilli(now),
                    updatedAt = Instant.ofEpochMilli(now),
                ),
            )
            val controlDispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                    remindersExecutor = MobileRemindersExecutor(controlStore),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    clockWallMs = { now },
                )
            val controlOutcome =
                controlDispatcher.executeWithDecision(
                    request = claimedReq("req-rem-ctrl", "reminders.complete", JSONObject().put("id", "rec-ctrl")),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(controlOutcome is MobileDispatchOutcome.Executed)
            assertEquals("succeeded", (controlOutcome as MobileDispatchOutcome.Executed).payload.status)
            assertEquals(2, controlStore.allItems().size)

            val remindersStore = InMemoryMobileRemindersStore()
            val recurring =
                MobileReminderItem(
                    id = "rec-1",
                    listId = InMemoryMobileRemindersStore.DEFAULT_REMINDER_LIST.id,
                    title = "Daily standup",
                    notes = null,
                    priority = ReminderPriority.NONE,
                    due = Instant.parse("2026-12-30T09:00:00Z"),
                    dueDate = null,
                    allDay = false,
                    completed = false,
                    completedAt = null,
                    recurrence = ReminderRecurrence(ReminderRecurrenceFrequency.DAILY),
                    createdAt = Instant.ofEpochMilli(now),
                    updatedAt = Instant.ofEpochMilli(now),
                )
            remindersStore.upsertItem(recurring)
            // Revoke immediately after the primary reminder is marked completed, before next_occurrence write!
            val revokingStore =
                object : MobileRemindersStore by remindersStore {
                    override fun upsertItem(item: MobileReminderItem): MobileReminderItem {
                        val saved = remindersStore.upsertItem(item)
                        if (item.id == "rec-1" && item.completed) {
                            store.revokeGrant(subject, "rem-write", now)
                        }
                        return saved
                    }
                }
            val ledger = MobileEffectLedger(fakeContext(), testScope, subject.botProfile)
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                    remindersExecutor = MobileRemindersExecutor(revokingStore),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    clockWallMs = { now },
                )
            val outcome =
                dispatcher.executeWithDecision(
                    request = claimedReq("req-rem-race", "reminders.complete", JSONObject().put("id", "rec-1")),
                    screenUnlocked = true,
                    inForeground = true,
                    binding = binding,
                    effectLedger = ledger,
                )
            assertTrue(outcome is MobileDispatchOutcome.CommittedButRevoked)
            assertTrue(remindersStore.findItem("rec-1")!!.completed)
            // Second occurrence must NOT be created after revocation!
            assertEquals(1, remindersStore.allItems().size)
            assertNotNull(ledger.unconfirmed)
            val entry = coordinator.entriesFor(subject).first { it.requestId == "req-rem-race" }
            assertTrue(entry.status.terminal)
            assertTrue(entry.error.orEmpty().contains("本机操作已完成"))
        }

    @Test
    fun firstDeliveryBeforeDeliverAbortShortCircuitsWithoutFollowUpGet() =
        runBlocking {
            withDashboardTestApi { server, api ->
                server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
                val client = api.mobileConnector("lab")
                val req = claimedReq("req_abort_1", "reminders.list", expiresAt = 2_000.0, claimedAt = 1_000.0)
                var guardHit = false
                val failure =
                    runCatching {
                        client.completeV2(
                            binding = binding,
                            request = req,
                            result = MobileDeviceResultPayload("succeeded", JSONObject().put("ok", true)),
                            beforeDeliver = {
                                guardHit = true
                                throw IllegalStateException("revoked")
                            },
                        )
                    }.exceptionOrNull()
                assertTrue(guardHit)
                assertTrue(failure is NativeWriteGuardAbortedException)
                assertTrue(failure?.cause is IllegalStateException)
                // Zero POST and zero follow-up GET hit the wire!
                assertEquals(0, server.requestCount)

                // Even when beforeDeliver throws an IOException, submitResult must NOT fall back to GET!
                var ioGuardHit = false
                val ioFailure =
                    runCatching {
                        client.completeV2(
                            binding = binding,
                            request = req,
                            result = MobileDeviceResultPayload("succeeded", JSONObject().put("ok", true)),
                            beforeDeliver = {
                                ioGuardHit = true
                                throw java.io.IOException("guard-io")
                            },
                        )
                    }.exceptionOrNull()
                assertTrue(ioGuardHit)
                assertTrue(ioFailure is NativeWriteGuardAbortedException)
                assertTrue(ioFailure?.cause is java.io.IOException)
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun healthWriteRefusalLeavesEffectSlotFreeForSubsequentReminder() =
        runBlocking {
            val now = 1_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coordinator = MobileExecutionCoordinator(store) { now }
            store.upsert(
                makeGrant(
                    id = "health-w",
                    capability = MobileCapability.HEALTH,
                    ops = setOf(MobileOperationType.CREATE),
                    scope = MobileDataScope(healthWriteMetrics = setOf("water")),
                ),
            )
            store.upsert(
                makeGrant(
                    id = "rem-w",
                    capability = MobileCapability.REMINDERS,
                    ops = setOf(MobileOperationType.CREATE),
                ),
            )
            val remindersStore = InMemoryMobileRemindersStore()
            val ledger = MobileEffectLedger(fakeContext(), testScope, subject.botProfile)
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                    remindersExecutor = MobileRemindersExecutor(remindersStore),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor =
                        MobileHealthConnectExecutor(
                            stubHealthBackend(writeError = MobileHealthPermissionException("Denied by system")),
                        ),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    clockWallMs = { now },
                )
            val healthOutcome =
                dispatcher.executeWithDecision(
                    request =
                        claimedReq(
                            id = "req-health-denied",
                            op = "health.log",
                            args =
                                JSONObject().put(
                                    "entries",
                                    JSONArray().put(JSONObject().put("metric", "water").put("value", 250)),
                                ),
                        ),
                    screenUnlocked = true,
                    inForeground = true,
                    binding = binding,
                    effectLedger = ledger,
                )
            assertTrue(healthOutcome is MobileDispatchOutcome.Executed)
            assertEquals("unavailable", (healthOutcome as MobileDispatchOutcome.Executed).payload.status)
            assertNull(ledger.unconfirmed)

            val remOutcome =
                dispatcher.executeWithDecision(
                    request = claimedReq("req-rem-after-health", "reminders.create", JSONObject().put("title", "喝水")),
                    screenUnlocked = true,
                    inForeground = true,
                    binding = binding,
                    effectLedger = ledger,
                )
            assertTrue(remOutcome is MobileDispatchOutcome.Executed)
            assertEquals("succeeded", (remOutcome as MobileDispatchOutcome.Executed).payload.status)
            assertEquals(1, remindersStore.allItems().size)
        }

    @Test
    fun batchExpiryRespects35sLeaseAnd31sConfirmationSucceeds() =
        runBlocking {
            var now = 1_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coordinator = MobileExecutionCoordinator(store) { now }
            store.upsert(
                makeGrant(
                    id = "rem-ask",
                    capability = MobileCapability.REMINDERS,
                    ops = setOf(MobileOperationType.CREATE),
                    duration = MobileGrantDuration.ONCE,
                    confirmation = MobileConfirmationMode.ALWAYS_ASK,
                ),
            )
            val remindersStore = InMemoryMobileRemindersStore()
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                    remindersExecutor = MobileRemindersExecutor(remindersStore),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    clockWallMs = { now },
                )
            // expiresAt is 30s after claim, lease is claimedAt + 35s => effective deadline is 1035.0s!
            val req = claimedReq("req-31s", "reminders.create", JSONObject().put("title", "31s确认"), 1_000.0, 1_030.0, 1_000.0)
            val needsConfirm = dispatcher.executeWithDecision(req, screenUnlocked = true, inForeground = true)
            assertTrue(needsConfirm is MobileDispatchOutcome.NeedsConfirmation)

            now = 1_031_000L
            val confirmed =
                dispatcher.executeConfirmedForegroundOutcome(
                    request = req,
                    accessRequest = (needsConfirm as MobileDispatchOutcome.NeedsConfirmation).accessRequest,
                    grant = needsConfirm.decision.grant,
                )
            assertTrue(confirmed is MobileDispatchOutcome.Executed)
            assertEquals("succeeded", (confirmed as MobileDispatchOutcome.Executed).payload.status)

            // Past both expiresAt (1030s) and claimedAt + 35s (1035s) => Expired, 0 writes, 0 ONCE consumed!
            now = 1_000_000L
            store.upsert(
                makeGrant(
                    id = "rem-exp",
                    capability = MobileCapability.REMINDERS,
                    ops = setOf(MobileOperationType.CREATE),
                    duration = MobileGrantDuration.ONCE,
                ),
            )
            now = 1_036_000L
            val expired =
                dispatcher.executeWithDecision(
                    request = claimedReq("req-expired", "reminders.create", JSONObject().put("title", "Late"), 1_000.0, 1_030.0, 1_000.0),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertEquals(MobileDispatchOutcome.Expired, expired)
            assertEquals(1, remindersStore.allItems().size)
            assertNull(store.grantById(subject, "rem-exp")?.consumedAtWallMs)
        }

    @Test
    fun stopNotificationGuardRejectsCrossBotAndStaleGeneration() {
        val botB = subject.copy(botProfile = "bot-b")
        assertFalse(
            shouldApplyConnectorBgStop(
                intentOrigin = subject.normalizedOrigin,
                intentAccountIdentity = subject.accountIdentity,
                intentDeviceId = subject.deviceId,
                intentBotProfile = "bot-a",
                intentGeneration = 2L,
                activeSubject = botB,
                activeGeneration = 2L,
            ),
        )
        assertFalse(
            shouldApplyConnectorBgStop(
                intentOrigin = botB.normalizedOrigin,
                intentAccountIdentity = botB.accountIdentity,
                intentDeviceId = botB.deviceId,
                intentBotProfile = botB.botProfile,
                intentGeneration = 1L,
                activeSubject = botB,
                activeGeneration = 2L,
            ),
        )
        assertFalse(
            shouldApplyConnectorBgStop(
                intentOrigin = botB.normalizedOrigin,
                intentAccountIdentity = botB.accountIdentity,
                intentDeviceId = botB.deviceId,
                intentBotProfile = botB.botProfile,
                intentGeneration = 2L,
                activeSubject = botB,
                activeGeneration = 2L,
                intentStopToken = "tok-old-a",
                activeStopToken = "tok-new-b",
            ),
        )
        assertTrue(
            shouldApplyConnectorBgStop(
                intentOrigin = botB.normalizedOrigin,
                intentAccountIdentity = botB.accountIdentity,
                intentDeviceId = botB.deviceId,
                intentBotProfile = botB.botProfile,
                intentGeneration = 2L,
                activeSubject = botB,
                activeGeneration = 2L,
                intentStopToken = "tok-new-b",
                activeStopToken = "tok-new-b",
            ),
        )
    }

    @Test
    fun repeatingRemindersAndCityLocationEnforceStrictScope() =
        runBlocking {
            val now = 1_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coordinator = MobileExecutionCoordinator(store) { now }
            store.upsert(
                makeGrant(
                    id = "rem-no-rec",
                    capability = MobileCapability.REMINDERS,
                    ops = setOf(MobileOperationType.UPDATE), // CREATE intentionally NOT granted
                    scope = MobileDataScope(allReminders = false, reminderListIds = setOf("list-a"), allowRecurringReminders = false),
                ),
            )
            store.upsert(
                makeGrant(
                    id = "loc-precise",
                    capability = MobileCapability.LOCATION,
                    ops = setOf(MobileOperationType.READ),
                    scope = MobileDataScope(locationPrecision = LocationScopePrecision.PRECISE),
                ),
            )
            val remindersStore = InMemoryMobileRemindersStore()
            remindersStore.upsertList(MobileReminderList("list-a", "Work"))
            remindersStore.upsertItem(
                MobileReminderItem(
                    id = "r-rec",
                    listId = "list-a",
                    title = "Weekly",
                    notes = null,
                    priority = ReminderPriority.NONE,
                    due = Instant.parse("2026-12-30T09:00:00Z"),
                    dueDate = null,
                    allDay = false,
                    completed = false,
                    completedAt = null,
                    recurrence = ReminderRecurrence(ReminderRecurrenceFrequency.WEEKLY),
                    createdAt = Instant.ofEpochMilli(now),
                    updatedAt = Instant.ofEpochMilli(now),
                ),
            )
            val sampledPrecisions = mutableListOf<PhoneLocationPrecision>()
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                    remindersExecutor = MobileRemindersExecutor(remindersStore),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource =
                        stubLocationSource(
                            osPerm = PhoneLocationPrecision.PRECISE,
                            wallMs = { now },
                            onSample = { sampledPrecisions.add(it) },
                        ),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    clockWallMs = { now },
                )
            // Completing recurring reminder with allowRecurringReminders=false & no CREATE must NOT spawn next_occurrence!
            val completeOutcome =
                dispatcher.executeWithDecision(
                    request = claimedReq("req-rec-comp", "reminders.complete", JSONObject().put("id", "r-rec")),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(completeOutcome is MobileDispatchOutcome.Executed)
            assertEquals("succeeded", (completeOutcome as MobileDispatchOutcome.Executed).payload.status)
            assertEquals(1, remindersStore.allItems().size)

            // City request under PRECISE grant+OS must NEVER escalate to precise coordinates!
            val cityOutcome =
                dispatcher.executeWithDecision(
                    request = claimedReq("req-city", "location.current", JSONObject().put("precision", "city")),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(cityOutcome is MobileDispatchOutcome.Executed)
            val cityData = (cityOutcome as MobileDispatchOutcome.Executed).payload.data as JSONObject
            assertEquals("city", cityData.getString("precision"))
            assertFalse(cityData.has("latitude"))
            assertEquals(listOf(PhoneLocationPrecision.APPROXIMATE), sampledPrecisions)

            // Unknown precision fails closed.
            val badPrec =
                dispatcher.executeWithDecision(
                    request = claimedReq("req-bad-prec", "location.current", JSONObject().put("precision", "pinpoint")),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(badPrec is MobileDispatchOutcome.Denied)
            clearPhoneCityCache()
        }

    @Test
    fun weeklyAlarmReviewBusyOnlyCancelNoticeAndRemindersByteLimitWork() {
        val zone = ZoneId.of("Asia/Shanghai")
        val tue = Instant.parse("2026-12-29T00:00:00Z") // Tue 08:00 CST
        val first = nextWeeklyAlarmInstant("09:00", setOf("monday"), tue, zone)
        assertEquals(LocalDate.of(2027, 1, 4), first.instant.atZone(zone).toLocalDate())
        val second = nextWeeklyAlarmInstant("09:00", setOf("monday"), first.instant, zone)
        assertEquals(LocalDate.of(2027, 1, 11), second.instant.atZone(zone).toLocalDate())

        val id = UUID.randomUUID().toString()
        val longLabel = "闹钟".repeat(90) // 180 chars (> old 100-char cap)
        val encoded =
            MobileReminder(
                owner = "a".repeat(64),
                id = id,
                label = longLabel,
                alarm = true,
                due = first.instant.toEpochMilli(),
                boot = 1,
                profile = "lab",
                weekdays = setOf("monday"),
                localTime = "09:00",
                zoneId = zone.id,
            ).encode()
        val decoded = requireNotNull(MobileReminder.decode(id, encoded))
        assertEquals(setOf("monday"), decoded.weekdays)
        assertEquals(longLabel, decoded.label)

        // Review details for ReminderUpdate and HealthLog
        val updateReq =
            claimedReq(
                "r-upd",
                "reminders.update",
                JSONObject().put("id", "r1").put("title", "交周报").put("due", JSONObject.NULL),
            ).toMobileTask().parseScopedAction(tue, zone)!!
        val updateReview =
            updateReq.action.review(
                zone,
                2_000_000L,
                ConfirmationReason.USER_ALWAYS_ASK,
                "需确认",
                "「旧标题」",
                resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
            )
        assertTrue(updateReview.details.contains("旧标题"))
        assertTrue(updateReview.details.contains("交周报"))
        assertTrue(updateReview.details.contains("清除"))

        val healthReq =
            claimedReq(
                "h-log",
                "health.log",
                JSONObject()
                    .put("date", "2026-12-28T08:00:00Z")
                    .put(
                        "entries",
                        JSONArray().put(JSONObject().put("metric", "water").put("value", 500).put("food", "矿泉水")),
                    ),
            ).toMobileTask().parseScopedAction(tue, zone)!!
        val healthReview =
            healthReq.action.review(
                zone,
                2_000_000L,
                ConfirmationReason.USER_ALWAYS_ASK,
                "需确认",
                null,
                resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
            )
        assertTrue(healthReview.details.contains("500.0 ml"))
        assertTrue(healthReview.details.contains("矿泉水"))

        // alarms.cancel cancelled=false notice
        assertEquals(
            "未找到对应提醒，未取消",
            describeV2Notice(
                "alarms.cancel",
                MobileDeviceResultPayload("succeeded", JSONObject().put("id", "missing").put("cancelled", false)),
            ),
        )

        // BUSY_ONLY excludes free/canceled and merges overlaps
        val busyBackend =
            emptyCalendarBackend(
                events =
                    listOf(
                        MobileCalendarEventRecord(
                            "e-free",
                            "cal-1",
                            "Free",
                            Instant.parse("2026-12-30T10:00:00Z"),
                            Instant.parse("2026-12-30T11:00:00Z"),
                            availability = "free",
                        ),
                        MobileCalendarEventRecord(
                            "e-cancel",
                            "cal-1",
                            "Canceled",
                            Instant.parse("2026-12-30T11:00:00Z"),
                            Instant.parse("2026-12-30T12:00:00Z"),
                            status = "canceled",
                        ),
                        MobileCalendarEventRecord(
                            "e-b1",
                            "cal-1",
                            "Secret 1",
                            Instant.parse("2026-12-30T13:00:00Z"),
                            Instant.parse("2026-12-30T14:00:00Z"),
                        ),
                        MobileCalendarEventRecord(
                            "e-b2",
                            "cal-1",
                            "Secret 2",
                            Instant.parse("2026-12-30T13:30:00Z"),
                            Instant.parse("2026-12-30T14:30:00Z"),
                        ),
                    ),
            )
        val busyRes =
            MobileCalendarExecutor(busyBackend).executeWireBusy(
                JSONObject().put("start", "2026-12-30T08:00:00Z").put("end", "2026-12-30T18:00:00Z"),
                setOf("cal-1"),
            )
        assertEquals(1, busyRes.getInt("count"))
        val slot = busyRes.getJSONArray("busy").getJSONObject(0)
        assertEquals("2026-12-30T13:00:00Z", slot.getString("start"))
        assertEquals("2026-12-30T14:30:00Z", slot.getString("end"))

        // reminders.list 50 x 500 CJK chars bounded under ASCII-escaped 128000 bytes
        val remStore = InMemoryMobileRemindersStore()
        repeat(50) { idx ->
            remStore.upsertItem(
                MobileReminderItem(
                    id = "rem-$idx",
                    listId = InMemoryMobileRemindersStore.DEFAULT_REMINDER_LIST.id,
                    title = "测".repeat(500),
                    notes = null,
                    priority = ReminderPriority.NONE,
                    due = null,
                    dueDate = null,
                    allDay = false,
                    completed = false,
                    completedAt = null,
                    recurrence = null,
                    createdAt = Instant.ofEpochSecond(1_000L + idx),
                    updatedAt = Instant.ofEpochSecond(1_000L + idx),
                ),
            )
        }
        val executor = MobileRemindersExecutor(remStore)
        val seenIds = LinkedHashSet<String>()
        var offset: Int? = 0
        var pages = 0
        while (offset != null) {
            val page = executor.executeWireList(JSONObject().put("offset", offset))
            assertTrue(jsonAsciiEscapedByteSize(page.toString()) <= MOBILE_CONNECTOR_MAX_RESULT_BYTES)
            val rows = page.getJSONArray("reminders")
            for (i in 0 until rows.length()) seenIds.add(rows.getJSONObject(i).getString("id"))
            if (pages == 0) {
                assertTrue(rows.length() < 50)
                assertFalse(page.isNull("next_offset"))
            }
            offset = if (page.isNull("next_offset")) null else page.getInt("next_offset")
            pages++
        }
        assertTrue(pages >= 2)
        assertEquals(50, seenIds.size)
    }

    @Test
    fun sessionTranscriptCacheIsolatesMultipleReadersAndCancelsOrphans() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<SessionMessagesOutcome>()
            val cancelled = AtomicInteger(0)
            val cache =
                SessionTranscriptCache(scope = backgroundScope) { _, _ ->
                    started.complete(Unit)
                    try {
                        gate.await()
                    } finally {
                        cancelled.incrementAndGet()
                    }
                }
            val fp = TranscriptFingerprint("s1", 10L, 1)
            cache.prefetch(listOf(fp))
            started.await()
            val readerA = async { cache.load(fp) }
            val readerB = async { cache.load(fp) }
            testScheduler.runCurrent()

            // pausePrefetch keeps active foreground waiters alive
            cache.pausePrefetch()
            assertEquals(0, cancelled.get())

            // Cancelling A keeps B alive
            readerA.cancelAndJoin()
            assertEquals(0, cancelled.get())
            gate.complete(SessionMessagesOutcome.Success(emptyList(), hasMore = false))
            assertTrue(readerB.await() is SessionMessagesOutcome.Success)

            // Cancelling both readers cancels underlying fetch with null peek and unchanged revision
            val started2 = CompletableDeferred<Unit>()
            val gate2 = CompletableDeferred<SessionMessagesOutcome>()
            val cancelled2 = AtomicInteger(0)
            val cache2 =
                SessionTranscriptCache(scope = backgroundScope) { _, _ ->
                    started2.complete(Unit)
                    try {
                        gate2.await()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        cancelled2.incrementAndGet()
                        throw e
                    }
                }
            val revBefore = cache2.revision.value
            val fp2 = TranscriptFingerprint("s2", 20L, 1)
            val r1 = async { cache2.load(fp2) }
            val r2 = async { cache2.load(fp2) }
            started2.await()
            r1.cancelAndJoin()
            assertEquals(0, cancelled2.get())
            r2.cancelAndJoin()
            assertEquals(1, cancelled2.get())
            assertNull(cache2.peek("s2"))
            assertEquals(revBefore, cache2.revision.value)
        }

    @Test
    fun onceNotBurnedOnBlockedLedgerPostInsertFailureKeepsSlotAndNoOpDoesNotCommit() =
        runBlocking {
            val now = 1_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coordinator = MobileExecutionCoordinator(store) { now }
            store.upsert(
                makeGrant(
                    id = "cal-once",
                    capability = MobileCapability.CALENDAR,
                    ops = setOf(MobileOperationType.CREATE, MobileOperationType.DELETE),
                    duration = MobileGrantDuration.ONCE,
                ),
            )
            val prefs = InMemoryPrefs()
            val ledger = MobileEffectLedger(fakeContext(prefs), testScope, subject.botProfile)
            // Pre-occupy pending slot to simulate an unrelated unconfirmed write.
            assertTrue(ledger.reserve(binding, claimedReq("prior-unconfirmed", "reminders.create").toMobileTask()))

            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    availableCalendarIds = { setOf("cal-1") },
                    clockWallMs = { now },
                )
            val blockedOutcome =
                dispatcher.executeWithDecision(
                    request =
                        claimedReq(
                            id = "req-blocked-once",
                            op = "calendar.create",
                            args =
                                JSONObject()
                                    .put("title", "Blocked")
                                    .put("calendar_id", "cal-1")
                                    .put("start", "2026-12-30T10:00:00Z")
                                    .put("end", "2026-12-30T11:00:00Z"),
                        ),
                    screenUnlocked = true,
                    inForeground = true,
                    binding = binding,
                    effectLedger = ledger,
                )
            assertTrue(blockedOutcome is MobileDispatchOutcome.Executed)
            assertEquals("unavailable", (blockedOutcome as MobileDispatchOutcome.Executed).payload.status)
            assertNull(store.grantById(subject, "cal-once")?.consumedAtWallMs)

            // Now clear prior slot and test insert succeeded -> reminder/read-back throws IllegalStateException
            val ledger2 = MobileEffectLedger(fakeContext(InMemoryPrefs()), testScope, subject.botProfile)
            val partialCalBackend =
                object : CalendarProviderBackend by emptyCalendarBackend() {
                    override fun createEvent(
                        input: MobileCalendarCreateInput,
                        beforeCommit: () -> Unit,
                        onCommitted: () -> Unit,
                    ): MobileCalendarEventRecord {
                        beforeCommit()
                        onCommitted()
                        throw IllegalStateException("Read-back failed after insert")
                    }
                }
            val partialDispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    calendarExecutor = MobileCalendarExecutor(partialCalBackend),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    availableCalendarIds = { setOf("cal-1") },
                    clockWallMs = { now },
                )
            val partialOutcome =
                partialDispatcher.executeWithDecision(
                    request =
                        claimedReq(
                            id = "req-partial-cal",
                            op = "calendar.create",
                            args =
                                JSONObject()
                                    .put("title", "Partial")
                                    .put("calendar_id", "cal-1")
                                    .put("start", "2026-12-30T10:00:00Z")
                                    .put("end", "2026-12-30T11:00:00Z"),
                        ),
                    screenUnlocked = true,
                    inForeground = true,
                    binding = binding,
                    effectLedger = ledger2,
                )
            assertTrue(partialOutcome is MobileDispatchOutcome.CommittedButRevoked)
            assertNotNull(ledger2.unconfirmed)

            // No-op alarms.cancel (cancelled=false) revoked afterward must NOT report CommittedButRevoked or stick ledger
            val store2 = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coord2 = MobileExecutionCoordinator(store2) { now }
            store2.upsert(makeGrant("rem-noop", MobileCapability.REMINDERS, setOf(MobileOperationType.DELETE)))
            val ledger3 = MobileEffectLedger(fakeContext(InMemoryPrefs()), testScope, subject.botProfile)
            val noopAlarm =
                object : MobileAlarmRequestHandler {
                    override fun permitted() = false // also proves #977 cancel works without notification channel

                    override fun listAlarms() = JSONObject().put("alarms", JSONArray())

                    override fun createAlarm(action: MobileAction.Alarm) = error("unused")

                    override fun startTimer(action: MobileAction.Timer) = error("unused")

                    override fun cancelAlarm(id: String): JSONObject {
                        store2.revokeGrant(subject, "rem-noop", now)
                        return JSONObject().put("id", id).put("cancelled", false)
                    }
                }
            val noopDispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store2,
                    coordinator = coord2,
                    calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    clockWallMs = { now },
                    alarmHandler = noopAlarm,
                )
            val noopOutcome =
                noopDispatcher.executeWithDecision(
                    request = claimedReq("req-noop-cancel", "alarms.cancel", JSONObject().put("id", "missing")),
                    screenUnlocked = true,
                    inForeground = true,
                    binding = binding,
                    effectLedger = ledger3,
                )
            assertEquals(MobileDispatchOutcome.Revoked, noopOutcome)
            assertNull(ledger3.unconfirmed)
        }

    @Test
    fun twoSelectedCalendarsWithSingleWritableAutoSelectsWithoutPrompt() =
        runBlocking {
            val now = 1_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coordinator = MobileExecutionCoordinator(store) { now }
            store.upsert(
                makeGrant(
                    id = "cal-two",
                    capability = MobileCapability.CALENDAR,
                    ops = setOf(MobileOperationType.CREATE),
                    scope = MobileDataScope(allCalendars = false, calendarIds = setOf("cal-ro", "cal-rw")),
                ),
            )
            var createdIn: String? = null
            val twoCalBackend =
                object : CalendarProviderBackend by emptyCalendarBackend() {
                    override fun listCalendars(includeReadOnly: Boolean): List<MobileCalendarInfo> {
                        val all =
                            listOf(
                                MobileCalendarInfo("cal-ro", 1L, "RO", "a", "local", writable = false),
                                MobileCalendarInfo("cal-rw", 2L, "RW", "a", "local", writable = true),
                            )
                        return if (includeReadOnly) all else all.filter { it.writable }
                    }

                    override fun createEvent(
                        input: MobileCalendarCreateInput,
                        beforeCommit: () -> Unit,
                        onCommitted: () -> Unit,
                    ): MobileCalendarEventRecord {
                        beforeCommit()
                        createdIn = input.calendarId
                        onCommitted()
                        return MobileCalendarEventRecord("e2", input.calendarId ?: "cal-rw", input.title, input.start, input.end)
                    }
                }
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    calendarExecutor = MobileCalendarExecutor(twoCalBackend),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    availableCalendarIds = { setOf("cal-ro", "cal-rw") },
                    clockWallMs = { now },
                )
            val outcome =
                dispatcher.executeWithDecision(
                    request =
                        claimedReq(
                            id = "req-auto-rw",
                            op = "calendar.create",
                            args =
                                JSONObject()
                                    .put("title", "Auto RW")
                                    .put("start", "2026-12-30T10:00:00Z")
                                    .put("end", "2026-12-30T11:00:00Z"),
                        ),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(outcome is MobileDispatchOutcome.Executed)
            assertEquals("cal-rw", createdIn)
        }

    @Test
    fun bootReschedulePreservesWeeklyAlarmAndSameBootTimerAcrossClockShift() {
        val zone = ZoneId.of("Asia/Shanghai")
        val prefs = InMemoryPrefs()
        val weeklyId = UUID.randomUUID().toString()
        val timerId = UUID.randomUUID().toString()
        val monMissed = Instant.parse("2026-12-28T01:00:00Z") // Mon 09:00 CST (missed)
        val tueReopen = Instant.parse("2026-12-29T01:00:00Z") // Tue 09:00 CST
        val weekly =
            MobileReminder(
                owner = "a".repeat(64),
                id = weeklyId,
                label = "Weekly standup",
                alarm = true,
                due = monMissed.toEpochMilli(),
                boot = 1,
                profile = "lab",
                weekdays = setOf("monday"),
                localTime = "09:00",
                zoneId = zone.id,
            )
        // 1h timer started at elapsed=0, 5m elapsed (elapsed=300_000ms => 55m left = 3_300_000ms).
        // Wall clock shifted +2h before MY_PACKAGE_REPLACED so old planned wallMs is in the past!
        val timer =
            MobileReminder(
                owner = "a".repeat(64),
                id = timerId,
                label = "Tea",
                alarm = false,
                due = 3_600_000L,
                boot = 2,
                profile = "lab",
                planned = tueReopen.toEpochMilli() - 3_600_000L,
            )
        prefs
            .edit()
            .putString(weeklyId, weekly.encode())
            .putString(timerId, timer.encode())
            .commit()

        val scheduled = mutableMapOf<String, Long>()
        val summary =
            rescheduleMobileRemindersAfterBoot(
                prefs = prefs,
                currentWallMs = tueReopen.toEpochMilli(),
                currentElapsedMs = 300_000L,
                currentBootCount = 2,
                canScheduleExactAlarms = true,
                renewalCheck = { { null } },
                scheduler = { id, _, triggerAt -> scheduled[id] = triggerAt },
            )
        assertEquals(2, summary.rescheduledCount)
        val updatedWeekly = requireNotNull(MobileReminder.decode(weeklyId, prefs.getString(weeklyId, null)!!))
        assertEquals(LocalDate.of(2027, 1, 4), Instant.ofEpochMilli(updatedWeekly.due).atZone(zone).toLocalDate())
        assertEquals(setOf("monday"), updatedWeekly.weekdays)
        assertEquals(3_600_000L, scheduled[timerId])
        val updatedTimer = requireNotNull(MobileReminder.decode(timerId, prefs.getString(timerId, null)!!))
        assertEquals(tueReopen.toEpochMilli() + 3_300_000L, updatedTimer.planned)
    }

    @Test
    fun healthOmittedMetricsEvidenceAndStaleGrantVersionAreEnforced() =
        runBlocking {
            val now = 1_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coordinator = MobileExecutionCoordinator(store) { now }
            val gHealth =
                store.upsert(
                    makeGrant(
                        id = "h-read",
                        capability = MobileCapability.HEALTH,
                        ops = setOf(MobileOperationType.READ),
                        scope = MobileDataScope(healthReadMetrics = setOf("steps", "resting_energy")),
                    ),
                )
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coordinator,
                    calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    clockWallMs = { now },
                )
            val bmrOnly =
                setOf(
                    androidx.health.connect.client.permission.HealthPermission
                        .getReadPermission(androidx.health.connect.client.records.BasalMetabolicRateRecord::class),
                )
            assertTrue(HealthConnectPermissionCatalog.missingReadPermissions(listOf("resting_energy"), bmrOnly).isEmpty())

            // Simulate handle pinned with resolved metrics after omitted-metrics health.summary
            val access =
                MobileActionAccessRequest(
                    subject = subject,
                    capability = MobileCapability.HEALTH,
                    operation = MobileOperationType.READ,
                    actionName = "health.summary",
                    requestId = "h-omitted-1",
                    nowWallMs = now,
                    requestedHealthMetrics = emptySet(),
                )
            val handle = requireNotNull(coordinator.begin(access, gHealth, autonomous = true, scopeSummary = "health.summary"))
            handle.resolvedHealthMetrics = setOf("steps")
            val stepsPerm =
                androidx.health.connect.client.permission.HealthPermission
                    .getReadPermission(androidx.health.connect.client.records.StepsRecord::class)
            val permCtx =
                object : ContextWrapper(null) {
                    override fun checkSelfPermission(permission: String): Int =
                        if (permission == stepsPerm) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
                }
            assertTrue(dispatcher.canDeliverResult(permCtx, handle, MobileDeviceResultPayload("succeeded", JSONObject())))

            // #980 ①: stale grant version rejected by begin()
            store.upsert(gHealth.copy(dataScope = MobileDataScope(healthReadMetrics = setOf("steps"))))
            val staleHandle =
                coordinator.begin(
                    request = access.copy(requestId = "h-stale-gen"),
                    grant = gHealth,
                    autonomous = true,
                    scopeSummary = "health.summary",
                    expectedSubjectGeneration = store.subjectGenerationFor(subject),
                    expectedCapabilityGeneration = gHealth.revocationGeneration,
                    expectedGrant = gHealth,
                )
            assertNull(staleHandle)
        }

    @Test
    fun backgroundRuntimePreservesSingleOnceReadAndFencesUnstartedBatchOnPause() =
        runBlocking {
            val now = 1_000_000L
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                // #981 ①: Single ONCE background grant delivers request 1 without self-cancelling
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coordinator = MobileExecutionCoordinator(store) { now }
                val onceGrant =
                    store.upsert(
                        makeGrant(
                            id = "once-bg",
                            capability = MobileCapability.REMINDERS,
                            ops = setOf(MobileOperationType.READ),
                            duration = MobileGrantDuration.ONCE,
                            allowBackground = true,
                            allowScreenLocked = true,
                        ),
                    )
                val execEntered = CompletableDeferred<Unit>()
                val execGate = CompletableDeferred<Unit>()
                val submitted = mutableListOf<String>()
                val batchOutcome = CompletableDeferred<Result<Unit>>()
                val transport =
                    object : ConnectorBackgroundTransport {
                        private var polled = false

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> {
                            if (polled) return emptyList()
                            polled = true
                            return listOf(claimedReq("once-req-1", "reminders.list", expiresAt = 1_030.0, claimedAt = 1_000.0))
                        }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            try {
                                val h =
                                    requireNotNull(
                                        coordinator.begin(
                                            request =
                                                MobileActionAccessRequest(
                                                    subject = subject,
                                                    capability = MobileCapability.REMINDERS,
                                                    operation = MobileOperationType.READ,
                                                    actionName = request.operation,
                                                    requestId = request.id,
                                                    nowWallMs = now,
                                                    inForeground = false,
                                                ),
                                            grant = onceGrant,
                                            autonomous = true,
                                            scopeSummary = request.operation,
                                        ),
                                    )
                                execEntered.complete(Unit)
                                assertTrue(coordinator.consumeOnceGrantIfNeeded(h, now))
                                execGate.await()
                                assertTrue(coordinator.isHandleValid(h, now))
                                coordinator.completeSucceeded(h, request.operation, now)
                                submitted.add(request.id)
                                batchOutcome.complete(Result.success(Unit))
                                return ConnectorBackgroundExecResult.Completed
                            } catch (failure: Throwable) {
                                batchOutcome.complete(Result.failure(failure))
                                throw failure
                            }
                        }
                    }
                val bgBinding =
                    ConnectorBackgroundBinding(
                        subject = subject,
                        deviceId = subject.deviceId,
                        store = store,
                        coordinator = coordinator,
                        transport = transport,
                        phoneLock =
                            object : PhoneLock {
                                override fun unlocked() = true

                                override fun observe(onLock: () -> Unit) = AutoCloseable {}
                            },
                    )
                val runtime = ConnectorBackgroundRuntime(bgBinding, scope, clockWallMs = { now })
                try {
                    assertTrue(runtime.start())
                    withTimeout(5_000L) { execEntered.await() }
                    execGate.complete(Unit)
                    withTimeout(5_000L) { batchOutcome.await() }.getOrThrow()
                    assertEquals(listOf("once-req-1"), submitted)
                } finally {
                    execGate.complete(Unit)
                    runtime.close()
                }

                // #981 ②: Pause during R1 fences unstarted R2 permanently even after resume; new R3 still runs
                val store2 = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord2 = MobileExecutionCoordinator(store2) { now }
                store2.upsert(
                    makeGrant(
                        "rem-bg-2",
                        MobileCapability.REMINDERS,
                        setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                    ),
                )
                var activeFlag = true
                var pass = 0
                val ranIds = mutableListOf<String>()
                val transport2 =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> {
                            pass++
                            return if (pass == 1) {
                                listOf(
                                    claimedReq("r1", "reminders.list", expiresAt = 2_000.0, claimedAt = 1_000.0),
                                    claimedReq("r2", "reminders.create", expiresAt = 2_000.0, claimedAt = 1_000.0),
                                )
                            } else {
                                listOf(
                                    claimedReq("r2", "reminders.create", expiresAt = 2_000.0, claimedAt = 1_000.0),
                                    claimedReq("r3", "reminders.create", expiresAt = 2_000.0, claimedAt = 1_000.0),
                                )
                            }
                        }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            ranIds.add(request.id)
                            if (request.id == "r1") activeFlag = false
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                val binding2 =
                    ConnectorBackgroundBinding(
                        subject = subject,
                        deviceId = subject.deviceId,
                        store = store2,
                        coordinator = coord2,
                        transport = transport2,
                        phoneLock =
                            object : PhoneLock {
                                override fun unlocked() = true

                                override fun observe(onLock: () -> Unit) = AutoCloseable {}
                            },
                        isRegistrationActive = { activeFlag },
                    )
                val runtime2 = ConnectorBackgroundRuntime(binding2, scope, clockWallMs = { now })
                assertEquals(1, runtime2.pollOnce())
                assertEquals(listOf("r1"), ranIds)
                assertTrue(coord2.isRequestRevoked(subject, "r2", now))
                runtime2.close()

                // Resume 36s later: R2 remains fenced (0 executions), new R3 executes!
                activeFlag = true
                val resumed = ConnectorBackgroundRuntime(binding2, scope, clockWallMs = { now + 36_000L })
                assertEquals(1, resumed.pollOnce())
                assertEquals(listOf("r1", "r3"), ranIds)
                resumed.close()

                // #976 ①: Register A -> expand A+B loses ack (throws) -> revoke B -> 3rd sync sends narrowed A!
                val store3 = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord3 = MobileExecutionCoordinator(store3) { now }
                store3.upsert(makeGrant("g-a", MobileCapability.REMINDERS, setOf(MobileOperationType.READ)))
                val syncedWires = mutableListOf<Set<String>>()
                var resetCount = 0
                val transport3 =
                    object : ConnectorBackgroundTransport {
                        override fun resetRegistrationCache() {
                            resetCount++
                        }

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) {
                            syncedWires.add(registration.grants)
                            if (syncedWires.size == 2) throw java.io.IOException("lost ack")
                        }

                        override suspend fun claimPending(): List<MobileClaimedRequest> = emptyList()

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                    }
                val binding3 =
                    ConnectorBackgroundBinding(
                        subject = subject,
                        deviceId = subject.deviceId,
                        store = store3,
                        coordinator = coord3,
                        transport = transport3,
                        phoneLock =
                            object : PhoneLock {
                                override fun unlocked() = true

                                override fun observe(onLock: () -> Unit) = AutoCloseable {}
                            },
                    )
                val runtime3 = ConnectorBackgroundRuntime(binding3, scope, clockWallMs = { now })
                val gB =
                    makeGrant(
                        "g-b",
                        MobileCapability.CONTACTS,
                        setOf(MobileOperationType.READ),
                        scope = MobileDataScope(contactFields = setOf("phone")),
                    )
                runtime3.pollOnce() // 1st sync: A
                store3.upsert(gB)
                runtime3.pollOnce() // 2nd sync: A+B throws (lost ack)
                store3.revokeGrant(subject, "g-b", now)
                runtime3.pollOnce() // 3rd sync: must NOT skip as "A unchanged" — must resend narrowed A!
                assertEquals(3, syncedWires.size)
                assertTrue(resetCount >= 1)
                assertEquals(syncedWires.first(), syncedWires.last())
                assertTrue("contacts.read" in syncedWires[1])
                runtime3.close()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun lazyJobRegisteredBeforeImmediateExecutionAndPreStartStopCancels() =
        runBlocking {
            val now = 2_000_000L
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                // #1003 ②: Child runs synchronously before first suspension; inFlightJobs must already contain it!
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coordinator = MobileExecutionCoordinator(store) { now }
                val onceGrant =
                    store.upsert(
                        makeGrant(
                            id = "once-imm",
                            capability = MobileCapability.REMINDERS,
                            ops = setOf(MobileOperationType.READ),
                            duration = MobileGrantDuration.ONCE,
                            allowBackground = true,
                            allowScreenLocked = true,
                        ),
                    )
                lateinit var runtime: ConnectorBackgroundRuntime
                var inFlightAtEntry = -1
                var validAfterConsume = false
                var ranCount = 0
                val transport =
                    object : ConnectorBackgroundTransport {
                        private var polled = false

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> {
                            if (polled) return emptyList()
                            polled = true
                            return listOf(claimedReq("imm-1", "reminders.list", expiresAt = 2_030.0, claimedAt = 2_000.0))
                        }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            inFlightAtEntry = runtime.inFlightCount
                            val h =
                                requireNotNull(
                                    coordinator.begin(
                                        request =
                                            MobileActionAccessRequest(
                                                subject = subject,
                                                capability = MobileCapability.REMINDERS,
                                                operation = MobileOperationType.READ,
                                                actionName = request.operation,
                                                requestId = request.id,
                                                nowWallMs = now,
                                                inForeground = false,
                                            ),
                                        grant = onceGrant,
                                        autonomous = true,
                                        scopeSummary = request.operation,
                                    ),
                                )
                            assertTrue(coordinator.consumeOnceGrantIfNeeded(h, now))
                            validAfterConsume = coordinator.isHandleValid(h, now)
                            coordinator.completeSucceeded(h, request.operation, now)
                            ranCount++
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                runtime =
                    ConnectorBackgroundRuntime(
                        ConnectorBackgroundBinding(
                            subject = subject,
                            deviceId = subject.deviceId,
                            store = store,
                            coordinator = coordinator,
                            transport = transport,
                            phoneLock =
                                object : PhoneLock {
                                    override fun unlocked() = true

                                    override fun observe(onLock: () -> Unit) = AutoCloseable {}
                                },
                        ),
                        scope,
                        clockWallMs = { now },
                    )
                assertEquals(1, withTimeout(5_000L) { runtime.pollOnce() })
                assertEquals(1, inFlightAtEntry)
                assertTrue(validAfterConsume)
                assertEquals(1, ranCount)
                assertEquals(0, runtime.inFlightCount)
                runtime.close()

                // Pre-start stop/binding loss fences claimed request with 0 executions
                val store2 = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coordinator2 = MobileExecutionCoordinator(store2) { now }
                store2.upsert(makeGrant("rem-stop", MobileCapability.REMINDERS, setOf(MobileOperationType.READ)))
                var activeFlag = true
                var ranStopped = 0
                val transport2 =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> {
                            activeFlag = false
                            return listOf(claimedReq("stop-1", "reminders.list", expiresAt = 2_030.0, claimedAt = 2_000.0))
                        }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            ranStopped++
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                val runtime2 =
                    ConnectorBackgroundRuntime(
                        ConnectorBackgroundBinding(
                            subject = subject,
                            deviceId = subject.deviceId,
                            store = store2,
                            coordinator = coordinator2,
                            transport = transport2,
                            phoneLock =
                                object : PhoneLock {
                                    override fun unlocked() = true

                                    override fun observe(onLock: () -> Unit) = AutoCloseable {}
                                },
                            isRegistrationActive = { activeFlag },
                        ),
                        scope,
                        clockWallMs = { now },
                    )
                assertEquals(0, withTimeout(5_000L) { runtime2.pollOnce() })
                assertEquals(0, ranStopped)
                assertTrue(coordinator2.isRequestRevoked(subject, "stop-1", now))
                runtime2.close()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun lockScreenCallbackRightBeforePostHonorsAllowScreenLocked() =
        runBlocking {
            val now = 3_000_000L
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                // Positive 1: allowScreenLocked = true ONCE grant survives lock-screen callback right before POST
                val unlocked1 = AtomicBoolean(true)
                var onLock1: (() -> Unit)? = null
                val store1 = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord1 = MobileExecutionCoordinator(store1) { now }
                val onceLockedOk =
                    store1.upsert(
                        makeGrant(
                            id = "once-lock-ok",
                            capability = MobileCapability.REMINDERS,
                            ops = setOf(MobileOperationType.READ),
                            duration = MobileGrantDuration.ONCE,
                            allowBackground = true,
                            allowScreenLocked = true,
                        ),
                    )
                val beforePost1 = CompletableDeferred<Unit>()
                val resumePost1 = CompletableDeferred<Unit>()
                val outcome1 = CompletableDeferred<Result<Unit>>()
                val posted1 = mutableListOf<String>()
                val synced1 = mutableListOf<Set<String>>()
                val transport1 =
                    object : ConnectorBackgroundTransport {
                        private var polled = false

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) {
                            synced1.add(registration.grants)
                        }

                        override suspend fun claimPending(): List<MobileClaimedRequest> {
                            if (polled) return emptyList()
                            polled = true
                            return listOf(claimedReq("lock-ok-1", "reminders.list", expiresAt = 3_030.0, claimedAt = 3_000.0))
                        }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            var h: MobileExecutionHandle? = null
                            return try {
                                h =
                                    requireNotNull(
                                        coord1.begin(
                                            request =
                                                MobileActionAccessRequest(
                                                    subject = subject,
                                                    capability = MobileCapability.REMINDERS,
                                                    operation = MobileOperationType.READ,
                                                    actionName = request.operation,
                                                    requestId = request.id,
                                                    nowWallMs = now,
                                                    inForeground = false,
                                                ),
                                            grant = onceLockedOk,
                                            autonomous = true,
                                            scopeSummary = request.operation,
                                        ),
                                    )
                                assertTrue(coord1.consumeOnceGrantIfNeeded(h, now))
                                coord1.completeSucceeded(h, request.operation, now, awaitingDelivery = true)
                                // active is now empty, pendingDeliveries holds h!
                                assertEquals(0, coord1.activeCount())
                                beforePost1.complete(Unit)
                                resumePost1.await()
                                assertTrue(coord1.hasValidActiveRequest(subject, request.id, now, screenUnlocked = unlocked1.get()))
                                posted1.add(request.id)
                                outcome1.complete(Result.success(Unit))
                                ConnectorBackgroundExecResult.Completed
                            } catch (failure: Throwable) {
                                outcome1.complete(Result.failure(failure))
                                throw failure
                            } finally {
                                h?.let(coord1::endResultDelivery)
                            }
                        }
                    }
                val runtime1 =
                    ConnectorBackgroundRuntime(
                        ConnectorBackgroundBinding(
                            subject = subject,
                            deviceId = subject.deviceId,
                            store = store1,
                            coordinator = coord1,
                            transport = transport1,
                            phoneLock =
                                object : PhoneLock {
                                    override fun unlocked() = unlocked1.get()

                                    override fun observe(onLock: () -> Unit): AutoCloseable {
                                        onLock1 = onLock
                                        return AutoCloseable { onLock1 = null }
                                    }
                                },
                        ),
                        scope,
                        clockWallMs = { now },
                    )
                try {
                    assertTrue(runtime1.start())
                    withTimeout(5_000L) { beforePost1.await() }
                    unlocked1.set(false)
                    onLock1?.invoke()
                    resumePost1.complete(Unit)
                    withTimeout(5_000L) { outcome1.await() }.getOrThrow()
                    assertEquals(listOf("lock-ok-1"), posted1)
                    // Natural ONCE depletion must NOT push an empty PUT wiping the result row
                    assertTrue(synced1.none { it.isEmpty() })
                } finally {
                    resumePost1.complete(Unit)
                    runtime1.close()
                }

                // Positive 2: persistent allowScreenLocked=true + unlocked-only grant (narrowed on lock) still delivers POST
                val unlocked2 = AtomicBoolean(true)
                var onLock2: (() -> Unit)? = null
                val store2 = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord2 = MobileExecutionCoordinator(store2) { now }
                val lockOkGrant =
                    store2.upsert(
                        makeGrant(
                            id = "rem-lock-ok",
                            capability = MobileCapability.REMINDERS,
                            ops = setOf(MobileOperationType.READ),
                            allowBackground = true,
                            allowScreenLocked = true,
                        ),
                    )
                store2.upsert(
                    makeGrant(
                        id = "cal-unlocked-only",
                        capability = MobileCapability.CALENDAR,
                        ops = setOf(MobileOperationType.READ),
                        allowBackground = true,
                        allowScreenLocked = false,
                    ),
                )
                val beforePost2 = CompletableDeferred<Unit>()
                val resumePost2 = CompletableDeferred<Unit>()
                val posted2 = mutableListOf<String>()
                val outcome2 = CompletableDeferred<Result<Unit>>()
                val synced2 = mutableListOf<Set<String>>()
                val transport2 =
                    object : ConnectorBackgroundTransport {
                        private var polled = false

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) {
                            synced2.add(registration.grants)
                        }

                        override suspend fun claimPending(): List<MobileClaimedRequest> {
                            if (polled) return emptyList()
                            polled = true
                            return listOf(claimedReq("lock-combo-1", "reminders.list", expiresAt = 3_030.0, claimedAt = 3_000.0))
                        }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            var h: MobileExecutionHandle? = null
                            return try {
                                h =
                                    requireNotNull(
                                        coord2.begin(
                                            request =
                                                MobileActionAccessRequest(
                                                    subject = subject,
                                                    capability = MobileCapability.REMINDERS,
                                                    operation = MobileOperationType.READ,
                                                    actionName = request.operation,
                                                    requestId = request.id,
                                                    nowWallMs = now,
                                                    inForeground = false,
                                                ),
                                            grant = lockOkGrant,
                                            autonomous = true,
                                            scopeSummary = request.operation,
                                        ),
                                    )
                                coord2.completeSucceeded(h, request.operation, now, awaitingDelivery = true)
                                beforePost2.complete(Unit)
                                resumePost2.await()
                                assertTrue(coord2.hasValidActiveRequest(subject, request.id, now, screenUnlocked = unlocked2.get()))
                                posted2.add(request.id)
                                outcome2.complete(Result.success(Unit))
                                ConnectorBackgroundExecResult.Completed
                            } catch (failure: Throwable) {
                                outcome2.complete(Result.failure(failure))
                                throw failure
                            } finally {
                                h?.let(coord2::endResultDelivery)
                            }
                        }
                    }
                val runtime2 =
                    ConnectorBackgroundRuntime(
                        ConnectorBackgroundBinding(
                            subject = subject,
                            deviceId = subject.deviceId,
                            store = store2,
                            coordinator = coord2,
                            transport = transport2,
                            phoneLock =
                                object : PhoneLock {
                                    override fun unlocked() = unlocked2.get()

                                    override fun observe(onLock: () -> Unit): AutoCloseable {
                                        onLock2 = onLock
                                        return AutoCloseable { onLock2 = null }
                                    }
                                },
                        ),
                        scope,
                        clockWallMs = { now },
                    )
                try {
                    assertTrue(runtime2.start())
                    withTimeout(5_000L) { beforePost2.await() }
                    unlocked2.set(false)
                    onLock2?.invoke()
                    resumePost2.complete(Unit)
                    withTimeout(5_000L) { outcome2.await() }.getOrThrow()
                    assertEquals(listOf("lock-combo-1"), posted2)
                    assertTrue(synced2.any { "reminders.read" in it })
                } finally {
                    resumePost2.complete(Unit)
                    runtime2.close()
                }

                // Negative: allowScreenLocked = false grant IS cancelled and produces 0 POSTs when locked right before POST
                val unlocked3 = AtomicBoolean(true)
                var onLock3: (() -> Unit)? = null
                val store3 = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord3 = MobileExecutionCoordinator(store3) { now }
                val lockedDeniedGrant =
                    store3.upsert(
                        makeGrant(
                            id = "rem-lock-no",
                            capability = MobileCapability.REMINDERS,
                            ops = setOf(MobileOperationType.READ),
                            allowBackground = true,
                            allowScreenLocked = false,
                        ),
                    )
                val beforePost3 = CompletableDeferred<Unit>()
                val cancelled3 = CompletableDeferred<Unit>()
                val posted3 = mutableListOf<String>()
                val transport3 =
                    object : ConnectorBackgroundTransport {
                        private var polled = false

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> {
                            if (polled) return emptyList()
                            polled = true
                            return listOf(claimedReq("lock-no-1", "reminders.list", expiresAt = 3_030.0, claimedAt = 3_000.0))
                        }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            var h: MobileExecutionHandle? = null
                            return try {
                                h =
                                    requireNotNull(
                                        coord3.begin(
                                            request =
                                                MobileActionAccessRequest(
                                                    subject = subject,
                                                    capability = MobileCapability.REMINDERS,
                                                    operation = MobileOperationType.READ,
                                                    actionName = request.operation,
                                                    requestId = request.id,
                                                    nowWallMs = now,
                                                    inForeground = false,
                                                ),
                                            grant = lockedDeniedGrant,
                                            autonomous = true,
                                            scopeSummary = request.operation,
                                        ),
                                    )
                                coord3.completeSucceeded(h, request.operation, now, awaitingDelivery = true)
                                beforePost3.complete(Unit)
                                CompletableDeferred<Unit>().await()
                                posted3.add(request.id)
                                ConnectorBackgroundExecResult.Completed
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                cancelled3.complete(Unit)
                                throw e
                            } finally {
                                h?.let(coord3::endResultDelivery)
                            }
                        }
                    }
                val runtime3 =
                    ConnectorBackgroundRuntime(
                        ConnectorBackgroundBinding(
                            subject = subject,
                            deviceId = subject.deviceId,
                            store = store3,
                            coordinator = coord3,
                            transport = transport3,
                            phoneLock =
                                object : PhoneLock {
                                    override fun unlocked() = unlocked3.get()

                                    override fun observe(onLock: () -> Unit): AutoCloseable {
                                        onLock3 = onLock
                                        return AutoCloseable { onLock3 = null }
                                    }
                                },
                        ),
                        scope,
                        clockWallMs = { now },
                    )
                try {
                    assertTrue(runtime3.start())
                    withTimeout(5_000L) { beforePost3.await() }
                    unlocked3.set(false)
                    onLock3?.invoke()
                    withTimeout(5_000L) { cancelled3.await() }
                    assertTrue(posted3.isEmpty())
                } finally {
                    runtime3.close()
                }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun privateChatOnceNaturalDepletionPreservesDeliveryAndRevocationCloses() {
        val now = 4_000_000L
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val coord = MobileExecutionCoordinator(store) { now }
        val once =
            store.upsert(
                makeGrant(
                    id = "chat-once",
                    capability = MobileCapability.REMINDERS,
                    ops = setOf(MobileOperationType.READ),
                    duration = MobileGrantDuration.ONCE,
                    allowBackground = false,
                    allowScreenLocked = false,
                ),
            )
        val policy = resolveActionWindowPolicy(store, subject, now)
        assertEquals(MobileGrantDuration.ONCE, policy.duration)
        val window =
            MobileActionWindow(
                grant = PhoneProfileAccess(),
                accepted = 100L,
                present = { true },
                policy = policy,
                unlocked = { true },
                revocationCheck = { isChatGrantSessionAlive(store, coord, subject, now, screenUnlocked = true) },
            )
        val h =
            requireNotNull(
                coord.begin(
                    request =
                        MobileActionAccessRequest(
                            subject = subject,
                            capability = MobileCapability.REMINDERS,
                            operation = MobileOperationType.READ,
                            actionName = "reminders.list",
                            requestId = "chat-once-1",
                            nowWallMs = now,
                            inForeground = true,
                        ),
                    grant = once,
                    autonomous = true,
                    scopeSummary = "reminders.list",
                ),
            )
        assertTrue(coord.consumeOnceGrantIfNeeded(h, now))
        assertTrue(isNaturalOnceDepletionWithoutRevocation(store, subject, now))
        assertTrue(isChatGrantSessionAlive(store, coord, subject, now, screenUnlocked = true))
        assertTrue(window.isActive(150L))
        // Transition from active -> pendingDeliveries keeps window alive through POST delivery
        coord.completeSucceeded(h, "reminders.list", now, awaitingDelivery = true)
        assertTrue(window.isActive(160L))
        coord.endResultDelivery(h)
        assertTrue(isNaturalOnceDepletionWithoutRevocation(store, subject, now))
        assertFalse(isChatGrantSessionAlive(store, coord, subject, now, screenUnlocked = true))
        assertFalse(window.isActive(170L))

        // Contrast: explicit revocation mid-delivery immediately closes window and marks non-natural depletion
        val store2 = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val coord2 = MobileExecutionCoordinator(store2) { now }
        val once2 =
            store2.upsert(
                makeGrant(
                    id = "chat-once-rev",
                    capability = MobileCapability.REMINDERS,
                    ops = setOf(MobileOperationType.READ),
                    duration = MobileGrantDuration.ONCE,
                    allowBackground = false,
                    allowScreenLocked = false,
                ),
            )
        val window2 =
            MobileActionWindow(
                grant = PhoneProfileAccess(),
                accepted = 100L,
                present = { true },
                policy = resolveActionWindowPolicy(store2, subject, now),
                unlocked = { true },
                revocationCheck = { isChatGrantSessionAlive(store2, coord2, subject, now, screenUnlocked = true) },
            )
        val h2 =
            requireNotNull(
                coord2.begin(
                    request =
                        MobileActionAccessRequest(
                            subject = subject,
                            capability = MobileCapability.REMINDERS,
                            operation = MobileOperationType.READ,
                            actionName = "reminders.list",
                            requestId = "chat-once-2",
                            nowWallMs = now,
                            inForeground = true,
                        ),
                    grant = once2,
                    autonomous = true,
                    scopeSummary = "reminders.list",
                ),
            )
        assertTrue(coord2.consumeOnceGrantIfNeeded(h2, now))
        coord2.completeSucceeded(h2, "reminders.list", now, awaitingDelivery = true)
        coord2.revokeGrant(subject, "chat-once-rev", now + 10L)
        assertFalse(isNaturalOnceDepletionWithoutRevocation(store2, subject, now + 10L))
        assertFalse(isChatGrantSessionAlive(store2, coord2, subject, now + 10L, screenUnlocked = true))
        assertFalse(window2.isActive(160L))
        assertTrue(coord2.isRequestRevoked(subject, "chat-once-2", now + 10L))
    }

    @Test
    fun pairedBatchPreservesUnrelatedCapabilitiesAndFencesOnlyStoppedScope() =
        runBlocking {
            val now = 5_000_000L
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                suspend fun runPairedScenario(
                    label: String,
                    secondGrant: MobileCapabilityGrant,
                    batch: List<MobileClaimedRequest>,
                    secondPass: List<MobileClaimedRequest>,
                    expectedFirstPass: List<String>,
                    expectedSecondPass: List<String>,
                ) {
                    val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                    val coord = MobileExecutionCoordinator(store) { now }
                    val onceRem =
                        store.upsert(
                            makeGrant(
                                id = "rem-once-$label",
                                capability = MobileCapability.REMINDERS,
                                ops = setOf(MobileOperationType.READ),
                                duration = MobileGrantDuration.ONCE,
                            ),
                        )
                    val g2 = store.upsert(secondGrant)
                    val executed = mutableListOf<String>()
                    val firstDone = CompletableDeferred<Unit>()
                    val secondDone = CompletableDeferred<Unit>()
                    val firstErr = CompletableDeferred<Result<Unit>>()
                    var pass = 0
                    val transport =
                        object : ConnectorBackgroundTransport {
                            override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                            override suspend fun claimPending(): List<MobileClaimedRequest> {
                                pass++
                                return when (pass) {
                                    1 -> batch
                                    2 -> secondPass
                                    else -> emptyList()
                                }
                            }

                            override suspend fun executeAndSubmit(
                                request: MobileClaimedRequest,
                                screenUnlocked: Boolean,
                            ): ConnectorBackgroundExecResult {
                                try {
                                    val isRem = request.operation.startsWith("reminders.")
                                    val g = if (isRem) onceRem else g2
                                    val cap = g.capability
                                    val op =
                                        if (request.operation == "calendar.create") {
                                            MobileOperationType.CREATE
                                        } else {
                                            MobileOperationType.READ
                                        }
                                    val h =
                                        requireNotNull(
                                            coord.begin(
                                                request =
                                                    MobileActionAccessRequest(
                                                        subject = subject,
                                                        capability = cap,
                                                        operation = op,
                                                        actionName = request.operation,
                                                        requestId = request.id,
                                                        nowWallMs = now,
                                                        inForeground = false,
                                                    ),
                                                grant = g,
                                                autonomous = true,
                                                scopeSummary = request.operation,
                                            ),
                                        )
                                    if (isRem) assertTrue(coord.consumeOnceGrantIfNeeded(h, now))
                                    coord.completeSucceeded(h, request.operation, now)
                                    executed.add(request.id)
                                    if (executed.size == expectedFirstPass.size) firstDone.complete(Unit)
                                    if (pass >= 2 && executed.size == expectedFirstPass.size + expectedSecondPass.size) {
                                        secondDone.complete(Unit)
                                    }
                                    return ConnectorBackgroundExecResult.Completed
                                } catch (failure: Throwable) {
                                    firstErr.complete(Result.failure(failure))
                                    throw failure
                                }
                            }
                        }
                    val runtime =
                        ConnectorBackgroundRuntime(
                            ConnectorBackgroundBinding(
                                subject = subject,
                                deviceId = subject.deviceId,
                                store = store,
                                coordinator = coord,
                                transport = transport,
                                phoneLock =
                                    object : PhoneLock {
                                        override fun unlocked() = true

                                        override fun observe(onLock: () -> Unit) = AutoCloseable {}
                                    },
                                availableCalendarIds = { setOf("cal-1") },
                            ),
                            scope,
                            clockWallMs = { now },
                            basePollIntervalMs = 250L,
                            maxPollIntervalMs = 250L,
                        )
                    try {
                        assertTrue(runtime.start())
                        withTimeout(5_000L) { firstDone.await() }
                        if (expectedSecondPass.isNotEmpty()) {
                            runtime.nudgePoll()
                            withTimeout(5_000L) { secondDone.await() }
                        }
                        if (firstErr.isCompleted) firstErr.await().getOrThrow()
                        assertEquals("$label mismatch", expectedFirstPass + expectedSecondPass, executed)
                    } finally {
                        runtime.close()
                    }
                }

                // Normal order: [ONCE reminders.list, persistent calendar.create]
                val calGrant =
                    makeGrant("cal-p", MobileCapability.CALENDAR, setOf(MobileOperationType.CREATE))
                runPairedScenario(
                    label = "normal-cal",
                    secondGrant = calGrant,
                    batch =
                        listOf(
                            claimedReq("p-rem-1", "reminders.list", expiresAt = 5_030.0, claimedAt = 5_000.0),
                            claimedReq("p-cal-1", "calendar.create", expiresAt = 5_030.0, claimedAt = 5_000.0),
                        ),
                    secondPass =
                        listOf(
                            claimedReq("p-rem-2", "reminders.list", expiresAt = 5_030.0, claimedAt = 5_000.0),
                            claimedReq("p-cal-2", "calendar.create", expiresAt = 5_030.0, claimedAt = 5_000.0),
                        ),
                    expectedFirstPass = listOf("p-rem-1", "p-cal-1"),
                    expectedSecondPass = listOf("p-cal-2"),
                )

                // Normal order with contacts.search(phone)
                val contactsGrant =
                    makeGrant(
                        "contacts-p",
                        MobileCapability.CONTACTS,
                        setOf(MobileOperationType.READ),
                        scope = MobileDataScope(contactFields = setOf("phone")),
                    )
                runPairedScenario(
                    label = "normal-contacts",
                    secondGrant = contactsGrant,
                    batch =
                        listOf(
                            claimedReq("c-rem-1", "reminders.list", expiresAt = 5_030.0, claimedAt = 5_000.0),
                            claimedReq("c-con-1", "contacts.search", expiresAt = 5_030.0, claimedAt = 5_000.0),
                        ),
                    secondPass =
                        listOf(
                            claimedReq("c-rem-2", "reminders.list", expiresAt = 5_030.0, claimedAt = 5_000.0),
                            claimedReq("c-con-2", "contacts.search", expiresAt = 5_030.0, claimedAt = 5_000.0),
                        ),
                    expectedFirstPass = listOf("c-rem-1", "c-con-1"),
                    expectedSecondPass = listOf("c-con-2"),
                )

                // Reverse order: [persistent calendar.create, ONCE reminders.list]
                runPairedScenario(
                    label = "reverse-cal",
                    secondGrant = calGrant.copy(grantId = "cal-rev"),
                    batch =
                        listOf(
                            claimedReq("r-cal-1", "calendar.create", expiresAt = 5_030.0, claimedAt = 5_000.0),
                            claimedReq("r-rem-1", "reminders.list", expiresAt = 5_030.0, claimedAt = 5_000.0),
                        ),
                    secondPass =
                        listOf(
                            claimedReq("r-rem-2", "reminders.list", expiresAt = 5_030.0, claimedAt = 5_000.0),
                            claimedReq("r-cal-2", "calendar.create", expiresAt = 5_030.0, claimedAt = 5_000.0),
                        ),
                    expectedFirstPass = listOf("r-cal-1", "r-rem-1"),
                    expectedSecondPass = listOf("r-cal-2"),
                )

                // Single-capability explicit revoke through real runtime.start() listener (#1010 ②),
                // plus unknown op (#1009 NPE fix), plus re-grant claiming old fenced ID + new ID!
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                val remP =
                    store.upsert(
                        makeGrant(
                            "rem-p",
                            MobileCapability.REMINDERS,
                            setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                        ),
                    )
                val calP = store.upsert(makeGrant("cal-keep", MobileCapability.CALENDAR, setOf(MobileOperationType.CREATE)))
                val ran = mutableListOf<String>()
                val pass1Done = CompletableDeferred<Unit>()
                val regranted = CompletableDeferred<Unit>()
                val pass2Done = CompletableDeferred<Unit>()
                val testErr = CompletableDeferred<Result<Unit>>()
                var pass = 0
                val transport =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> {
                            pass++
                            return when (pass) {
                                1 ->
                                    listOf(
                                        claimedReq("unk-op-1", "unknown.unsupported.op", expiresAt = 5_030.0, claimedAt = 5_000.0),
                                        claimedReq("rev-rem-1", "reminders.list", expiresAt = 5_030.0, claimedAt = 5_000.0),
                                        claimedReq("rev-rem-2", "reminders.create", expiresAt = 5_030.0, claimedAt = 5_000.0),
                                        claimedReq("keep-cal-1", "calendar.create", expiresAt = 5_030.0, claimedAt = 5_000.0),
                                    )
                                2 -> {
                                    // Explicit re-grant gate (#1018): pass 2 never races before rem-p-2 is upserted!
                                    if (!regranted.isCompleted) {
                                        pass = 1
                                        return emptyList()
                                    }
                                    listOf(
                                        claimedReq("rev-rem-2", "reminders.create", expiresAt = 5_030.0, claimedAt = 5_000.0),
                                        claimedReq("new-rem-3", "reminders.create", expiresAt = 5_030.0, claimedAt = 5_000.0),
                                    )
                                }
                                else -> emptyList()
                            }
                        }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            try {
                                val isRem = request.operation.startsWith("reminders.")
                                val g =
                                    if (isRem) {
                                        store
                                            .activeGrantsFor(subject, now)
                                            .firstOrNull { it.capability == MobileCapability.REMINDERS }
                                            ?: remP
                                    } else {
                                        calP
                                    }
                                val h =
                                    requireNotNull(
                                        coord.begin(
                                            request =
                                                MobileActionAccessRequest(
                                                    subject = subject,
                                                    capability = g.capability,
                                                    operation =
                                                        if (request.operation.endsWith(".create")) {
                                                            MobileOperationType.CREATE
                                                        } else {
                                                            MobileOperationType.READ
                                                        },
                                                    actionName = request.operation,
                                                    requestId = request.id,
                                                    nowWallMs = now,
                                                    inForeground = false,
                                                ),
                                            grant = g,
                                            autonomous = true,
                                            scopeSummary = request.operation,
                                        ),
                                    )
                                ran.add(request.id)
                                if (request.id == "rev-rem-1") {
                                    coord.revokeCapability(subject, MobileCapability.REMINDERS, now)
                                    coord.completeFailed(h, "revoked", MobileExecutionStatus.CANCELLED_BY_REVOCATION, now)
                                    return ConnectorBackgroundExecResult.SkippedRevoked
                                }
                                coord.completeSucceeded(h, request.operation, now)
                                if (request.id == "keep-cal-1") pass1Done.complete(Unit)
                                if (request.id == "new-rem-3") pass2Done.complete(Unit)
                                return ConnectorBackgroundExecResult.Completed
                            } catch (failure: Throwable) {
                                testErr.complete(Result.failure(failure))
                                throw failure
                            }
                        }
                    }
                val runtime =
                    ConnectorBackgroundRuntime(
                        ConnectorBackgroundBinding(
                            subject = subject,
                            deviceId = subject.deviceId,
                            store = store,
                            coordinator = coord,
                            transport = transport,
                            phoneLock =
                                object : PhoneLock {
                                    override fun unlocked() = true

                                    override fun observe(onLock: () -> Unit) = AutoCloseable {}
                                },
                            availableCalendarIds = { setOf("cal-1") },
                        ),
                        scope,
                        clockWallMs = { now },
                        basePollIntervalMs = 250L,
                        maxPollIntervalMs = 250L,
                    )
                try {
                    assertTrue(runtime.start())
                    withTimeout(5_000L) {
                        kotlinx.coroutines.selects.select<Unit> {
                            pass1Done.onAwait {}
                            testErr.onAwait { it.getOrThrow() }
                        }
                    }
                    assertEquals(listOf("rev-rem-1", "keep-cal-1"), ran)
                    assertTrue(coord.isRequestRevoked(subject, "rev-rem-2", now))
                    assertFalse(coord.isRequestRevoked(subject, "keep-cal-1", now))

                    // Re-grant REMINDERS and re-claim old rev-rem-2 + new-rem-3: old stays fenced, new executes!
                    store.upsert(makeGrant("rem-p-2", MobileCapability.REMINDERS, setOf(MobileOperationType.CREATE)))
                    regranted.complete(Unit)
                    runtime.nudgePoll()
                    withTimeout(5_000L) {
                        kotlinx.coroutines.selects.select<Unit> {
                            pass2Done.onAwait {}
                            testErr.onAwait { it.getOrThrow() }
                        }
                    }
                    assertEquals(listOf("rev-rem-1", "keep-cal-1", "new-rem-3"), ran)
                    assertTrue(coord.isRequestRevoked(subject, "rev-rem-2", now))
                } finally {
                    runtime.close()
                }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun parentCancellationAfterPrimaryWriteRecordsFactAndPreWriteCancelsCleanly() =
        runBlocking {
            val now = 6_000_000L
            // Positive: primary write committed via onCommitted(), then parent cancels -> CancellationException + unconfirmed ledger
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coord = MobileExecutionCoordinator(store) { now }
            store.upsert(makeGrant("cal-cancel", MobileCapability.CALENDAR, setOf(MobileOperationType.CREATE)))
            val ledger = MobileEffectLedger(fakeContext(), testScope, subject.botProfile)
            val committed = CompletableDeferred<Unit>()
            val holdAfterCommit = CompletableDeferred<Unit>()
            val backend =
                object : CalendarProviderBackend {
                    override fun hasReadPermission() = true

                    override fun hasWritePermission() = true

                    override fun listCalendars(includeReadOnly: Boolean) =
                        listOf(MobileCalendarInfo("cal-1", 1L, "Main", "acct", "local", writable = true))

                    override fun queryEvents(
                        calendarIds: Set<String>,
                        start: Instant,
                        end: Instant,
                        zone: ZoneId,
                    ) = emptyList<MobileCalendarEventRecord>()

                    override fun getEventById(eventId: String): MobileCalendarEventRecord? = null

                    override fun createEvent(input: MobileCalendarCreateInput) = error("use 3-arg overload")

                    override fun createEvent(
                        input: MobileCalendarCreateInput,
                        beforeCommit: () -> Unit,
                        onCommitted: () -> Unit,
                    ): MobileCalendarEventRecord {
                        beforeCommit()
                        onCommitted()
                        committed.complete(Unit)
                        runBlocking { holdAfterCommit.await() }
                        return MobileCalendarEventRecord("evt-c", "cal-1", input.title, input.start, input.end)
                    }

                    override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = error("unused")

                    override fun deleteEvent(eventId: String): Boolean = error("unused")
                }
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coord,
                    calendarExecutor = MobileCalendarExecutor(backend),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    availableCalendarIds = { setOf("cal-1") },
                    clockWallMs = { now },
                )
            val job =
                async(Dispatchers.IO) {
                    dispatcher.executeWithDecision(
                        request =
                            claimedReq(
                                id = "cal-cancel-after",
                                op = "calendar.create",
                                args =
                                    JSONObject()
                                        .put("title", "重要会议")
                                        .put("start", "2026-12-30T10:00:00Z")
                                        .put("end", "2026-12-30T11:00:00Z")
                                        .put("calendar_id", "cal-1"),
                                createdAt = 6_000.0,
                                expiresAt = 6_030.0,
                                claimedAt = 6_000.0,
                            ),
                        screenUnlocked = true,
                        inForeground = true,
                        binding = binding,
                        effectLedger = ledger,
                    )
                }
            val thrown =
                try {
                    withTimeout(5_000L) { committed.await() }
                    job.cancel()
                    holdAfterCommit.complete(Unit)
                    runCatching { withTimeout(5_000L) { job.await() } }.exceptionOrNull()
                } finally {
                    holdAfterCommit.complete(Unit)
                }
            assertTrue(thrown is kotlinx.coroutines.CancellationException)
            assertFalse(thrown is kotlinx.coroutines.TimeoutCancellationException)
            assertTrue(job.isCompleted)
            assertNotNull(ledger.unconfirmed)
            assertEquals("calendar.create", coord.entriesFor(subject).first().summary)

            // Counter-example: parent cancels BEFORE commit -> zero writes, effect ledger stays empty!
            val ledger2 = MobileEffectLedger(fakeContext(), testScope, subject.botProfile)
            var wrote2 = 0
            val beforeEntered = CompletableDeferred<Unit>()
            val releaseBefore = CompletableDeferred<Unit>()
            val backend2 =
                object : CalendarProviderBackend by backend {
                    override fun createEvent(
                        input: MobileCalendarCreateInput,
                        beforeCommit: () -> Unit,
                        onCommitted: () -> Unit,
                    ): MobileCalendarEventRecord {
                        beforeEntered.complete(Unit)
                        runBlocking { releaseBefore.await() }
                        beforeCommit()
                        wrote2++
                        onCommitted()
                        return MobileCalendarEventRecord("evt-c2", "cal-1", input.title, input.start, input.end)
                    }
                }
            val dispatcher2 =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coord,
                    calendarExecutor = MobileCalendarExecutor(backend2),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    availableCalendarIds = { setOf("cal-1") },
                    clockWallMs = { now },
                )
            val job2 =
                async(Dispatchers.IO) {
                    dispatcher2.executeWithDecision(
                        request =
                            claimedReq(
                                id = "cal-cancel-before",
                                op = "calendar.create",
                                args =
                                    JSONObject()
                                        .put("title", "取消前会议")
                                        .put("start", "2026-12-30T10:00:00Z")
                                        .put("end", "2026-12-30T11:00:00Z")
                                        .put("calendar_id", "cal-1"),
                                createdAt = 6_000.0,
                                expiresAt = 6_030.0,
                                claimedAt = 6_000.0,
                            ),
                        screenUnlocked = true,
                        inForeground = true,
                        binding = binding,
                        effectLedger = ledger2,
                    )
                }
            val thrown2 =
                try {
                    withTimeout(5_000L) { beforeEntered.await() }
                    job2.cancel()
                    releaseBefore.complete(Unit)
                    runCatching { withTimeout(5_000L) { job2.await() } }.exceptionOrNull()
                } finally {
                    releaseBefore.complete(Unit)
                }
            assertTrue(thrown2 is kotlinx.coroutines.CancellationException)
            assertFalse(thrown2 is kotlinx.coroutines.TimeoutCancellationException)
            assertTrue(job2.isCompleted)
            assertEquals(0, wrote2)
            assertNull(ledger2.unconfirmed)
        }

    @Test
    fun step2ExplicitCalendarConflictReviewEnrichmentBindingCheckAndStaleConfirmedGrant() =
        runBlocking {
            val now = 7_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coord = MobileExecutionCoordinator(store) { now }
            val gCalA =
                store.upsert(
                    makeGrant(
                        id = "cal-a",
                        capability = MobileCapability.CALENDAR,
                        ops = setOf(MobileOperationType.CREATE),
                        scope = MobileDataScope(calendarIds = setOf("cal-A")),
                    ),
                )
            val gContactsAsk =
                store.upsert(
                    makeGrant(
                        id = "con-ask",
                        capability = MobileCapability.CONTACTS,
                        ops = setOf(MobileOperationType.READ),
                        scope = MobileDataScope(contactFields = setOf("phone", "email")),
                        confirmation = MobileConfirmationMode.ALWAYS_ASK,
                    ),
                )
            store.upsert(
                makeGrant(
                    id = "alarm-ask",
                    capability = MobileCapability.REMINDERS,
                    ops = setOf(MobileOperationType.READ),
                    confirmation = MobileConfirmationMode.ALWAYS_ASK,
                ),
            )
            val writesTo = mutableListOf<String>()
            val twoCal =
                object : CalendarProviderBackend {
                    override fun hasReadPermission() = true

                    override fun hasWritePermission() = true

                    override fun listCalendars(includeReadOnly: Boolean) =
                        listOf(
                            MobileCalendarInfo("cal-A", 1L, "Calendar A", "acct", "local", writable = true),
                            MobileCalendarInfo("cal-B", 2L, "Calendar B", "acct", "local", writable = true),
                        )

                    override fun queryEvents(
                        calendarIds: Set<String>,
                        start: Instant,
                        end: Instant,
                        zone: ZoneId,
                    ) = emptyList<MobileCalendarEventRecord>()

                    override fun getEventById(eventId: String): MobileCalendarEventRecord? = null

                    override fun createEvent(input: MobileCalendarCreateInput) = error("use 3-arg overload")

                    override fun createEvent(
                        input: MobileCalendarCreateInput,
                        beforeCommit: () -> Unit,
                        onCommitted: () -> Unit,
                    ): MobileCalendarEventRecord {
                        beforeCommit()
                        writesTo.add(input.calendarId ?: "default")
                        onCommitted()
                        return MobileCalendarEventRecord("evt-2", input.calendarId ?: "cal-A", input.title, input.start, input.end)
                    }

                    override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = error("unused")

                    override fun deleteEvent(eventId: String): Boolean = error("unused")
                }
            val alarmHandler =
                object : MobileAlarmRequestHandler {
                    override fun permitted() = true

                    override fun listAlarms() =
                        JSONObject().put(
                            "alarms",
                            JSONArray().put(
                                JSONObject().put("id", "a-1").put("label", "吃药").put("fire_at", "2026-12-30T08:00:00Z"),
                            ),
                        )

                    override fun createAlarm(action: MobileAction.Alarm) = JSONObject()

                    override fun startTimer(action: MobileAction.Timer) = JSONObject()

                    override fun cancelAlarm(id: String) = JSONObject().put("cancelled", false)
                }
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coord,
                    calendarExecutor = MobileCalendarExecutor(twoCal),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    availableCalendarIds = { setOf("cal-A", "cal-B") },
                    clockWallMs = { now },
                    alarmHandler = alarmHandler,
                )

            // #995 / #1052: Bare explicit foreground calendar B vs auto-grant A (no active B session) -> Denied, 0 writes to A!
            val conflictOutcome =
                dispatcher.executeWithDecision(
                    request =
                        claimedReq(
                            id = "cal-conflict-1",
                            op = "calendar.create",
                            args =
                                JSONObject()
                                    .put("title", "日程冲突测试")
                                    .put("start", "2026-12-30T10:00:00Z")
                                    .put("end", "2026-12-30T11:00:00Z"),
                            createdAt = 7_000.0,
                            expiresAt = 7_030.0,
                            claimedAt = 7_000.0,
                        ),
                    screenUnlocked = true,
                    inForeground = true,
                    explicitForegroundCalendarId = "cal-B",
                )
            assertTrue(conflictOutcome is MobileDispatchOutcome.Denied)
            val deniedError =
                (conflictOutcome as MobileDispatchOutcome.Denied)
                    .payload
                    .error
                    .orEmpty()
            assertTrue(deniedError.contains("不在自动授权范围"))
            assertTrue(writesTo.isEmpty())

            // #988 ①: isBindingActive == false aborts before createEvent!
            val inactiveOutcome =
                dispatcher.executeWithDecision(
                    request =
                        claimedReq(
                            id = "cal-inactive-1",
                            op = "calendar.create",
                            args =
                                JSONObject()
                                    .put("title", "失绑测试")
                                    .put("start", "2026-12-30T10:00:00Z")
                                    .put("end", "2026-12-30T11:00:00Z")
                                    .put("calendar_id", "cal-A"),
                            createdAt = 7_000.0,
                            expiresAt = 7_030.0,
                            claimedAt = 7_000.0,
                        ),
                    screenUnlocked = true,
                    inForeground = true,
                    isBindingActive = { false },
                )
            assertTrue(inactiveOutcome is MobileDispatchOutcome.Executed)
            assertEquals("unavailable", (inactiveOutcome as MobileDispatchOutcome.Executed).payload.status)
            assertTrue(writesTo.isEmpty())

            // #983 & #988 ③ & #1007 ②: human-readable contact fields & limit; alarms.list shows formatted local time
            val conReq =
                claimedReq(
                    id = "con-review-1",
                    op = "contacts.search",
                    args = JSONObject().put("query", "Alice").put("limit", 5),
                    createdAt = 7_000.0,
                    expiresAt = 7_030.0,
                    claimedAt = 7_000.0,
                )
            val conOutcome = dispatcher.executeWithDecision(conReq, screenUnlocked = true, inForeground = true)
            assertTrue(conOutcome is MobileDispatchOutcome.NeedsConfirmation)
            val conEnriched =
                dispatcher.enrichConfirmationReview(
                    conReq,
                    (conOutcome as MobileDispatchOutcome.NeedsConfirmation).decision,
                    resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                )
            val conDetails = conEnriched.review?.details.orEmpty()
            assertTrue(conDetails.contains("最多 5 人，姓名、电话和邮箱"))
            assertFalse(conDetails.contains("请求省略 fields"))
            assertFalse(conDetails.contains("phone"))
            assertFalse(conDetails.contains("email"))

            val alarmReq =
                claimedReq(
                    id = "alarm-review-1",
                    op = "alarms.list",
                    createdAt = 7_000.0,
                    expiresAt = 7_030.0,
                    claimedAt = 7_000.0,
                )
            val alarmOutcome = dispatcher.executeWithDecision(alarmReq, screenUnlocked = true, inForeground = true)
            assertTrue(alarmOutcome is MobileDispatchOutcome.NeedsConfirmation)
            val alarmEnriched =
                dispatcher.enrichConfirmationReview(
                    alarmReq,
                    (alarmOutcome as MobileDispatchOutcome.NeedsConfirmation).decision,
                    resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                )
            assertTrue(
                alarmEnriched.review
                    ?.details
                    .orEmpty()
                    .contains("吃药"),
            )

            // #1007 ② direct MobileActionFlow ContactsSearch.review check
            val flowReview =
                MobileScopedAction
                    .ContactsSearch(query = "Alice", limit = 5, fields = setOf("phone", "email"))
                    .review(
                        ZoneId.of("UTC"),
                        8_000_000L,
                        ConfirmationReason.USER_ALWAYS_ASK,
                        "需确认",
                        null,
                        resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                    )
            assertTrue(flowReview.details.contains("最多 5 人，姓名、电话和邮箱"))
            assertFalse(flowReview.details.contains("phone"))
            assertFalse(flowReview.details.contains("email"))

            // #1007 ①: recurring alarm cancel summary shows local time, Chinese weekdays, and whole-group notice
            val recAlarmHandler =
                object : MobileAlarmRequestHandler by alarmHandler {
                    override fun listAlarms() =
                        JSONObject().put(
                            "alarms",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "rec-1")
                                    .put("label", "晨会")
                                    .put("fire_at", "2026-12-30T07:00:00Z")
                                    .put("weekdays", JSONArray().put("monday").put("wednesday")),
                            ),
                        )
                }
            val recDispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coord,
                    calendarExecutor = MobileCalendarExecutor(twoCal),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    availableCalendarIds = { setOf("cal-A", "cal-B") },
                    clockWallMs = { now },
                    alarmHandler = recAlarmHandler,
                )
            val cancelReq =
                claimedReq(
                    id = "alarm-cancel-rec",
                    op = "alarms.cancel",
                    args = JSONObject().put("id", "rec-1"),
                    createdAt = 7_000.0,
                    expiresAt = 7_030.0,
                    claimedAt = 7_000.0,
                )
            val cancelEnriched =
                recDispatcher.enrichConfirmationReview(
                    cancelReq,
                    MobileGrantDecision.RequireConfirmation(ConfirmationReason.USER_ALWAYS_ASK, null, "需确认"),
                    zone = ZoneId.of("Asia/Shanghai"),
                    resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                )
            val cancelDetails = cancelEnriched.review?.details.orEmpty()
            assertTrue(cancelDetails.contains("15:00"))
            assertTrue(cancelDetails.contains("周一、周三"))
            assertTrue(cancelDetails.contains("整组重复提醒"))

            // #984: confirmed foreground execution rejects stale grant version!
            store.upsert(gContactsAsk.copy(dataScope = MobileDataScope(contactFields = setOf("phone"))))
            val staleConfirmed =
                dispatcher.executeConfirmedForegroundOutcome(
                    request = conReq,
                    accessRequest = conOutcome.accessRequest,
                    grant = gContactsAsk,
                    expectedSubjectGeneration = conOutcome.expectedSubjectGeneration,
                    expectedCapabilityGeneration = conOutcome.expectedCapabilityGeneration,
                )
            assertTrue(staleConfirmed is MobileDispatchOutcome.Revoked)
            assertNotNull(gCalA)
        }

    @Test
    fun pastDueConfirmedAlarmRefusesWithoutConsumingOnceOrWedgingLedger() =
        runBlocking {
            var now = 7_000_000L // 1970-01-01T01:56:40Z
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coord = MobileExecutionCoordinator(store) { now }
            val onceAlarm =
                store.upsert(
                    makeGrant(
                        id = "alarm-once",
                        capability = MobileCapability.REMINDERS,
                        ops = setOf(MobileOperationType.CREATE),
                        duration = MobileGrantDuration.ONCE,
                        confirmation = MobileConfirmationMode.ALWAYS_ASK,
                    ),
                )
            val ledger = MobileEffectLedger(fakeContext(), testScope, subject.botProfile)
            var createdAlarms = 0
            val handler =
                object : MobileAlarmRequestHandler {
                    override fun permitted() = true

                    override fun listAlarms() = JSONObject().put("alarms", JSONArray())

                    override fun createAlarm(action: MobileAction.Alarm): JSONObject {
                        createdAlarms++
                        return JSONObject().put("id", "a-new").put("label", action.label)
                    }

                    override fun startTimer(action: MobileAction.Timer) = JSONObject()

                    override fun cancelAlarm(id: String) = JSONObject().put("cancelled", false)
                }
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coord,
                    calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    clockWallMs = { now },
                    alarmHandler = handler,
                )
            // Scheduled 2 seconds ahead; user confirms 4 seconds later -> now past due!
            val req =
                claimedReq(
                    id = "alarm-past-1",
                    op = "alarms.create",
                    args =
                        JSONObject()
                            .put("label", "起床")
                            .put("at", Instant.ofEpochMilli(now + 2_000L).toString()),
                    createdAt = 7_000.0,
                    expiresAt = 7_030.0,
                    claimedAt = 7_000.0,
                )
            val ask = dispatcher.executeWithDecision(req, screenUnlocked = true, inForeground = true)
            assertTrue(ask is MobileDispatchOutcome.NeedsConfirmation)
            ask as MobileDispatchOutcome.NeedsConfirmation

            now += 4_000L
            val confirmed =
                dispatcher.executeConfirmedForegroundOutcome(
                    request = req,
                    accessRequest = ask.accessRequest,
                    grant = onceAlarm,
                    confirmedPlan = ask.confirmedPlan,
                    binding = binding,
                    effectLedger = ledger,
                    expectedSubjectGeneration = ask.expectedSubjectGeneration,
                    expectedCapabilityGeneration = ask.expectedCapabilityGeneration,
                )
            assertTrue(confirmed is MobileDispatchOutcome.Executed)
            val payload = (confirmed as MobileDispatchOutcome.Executed).payload
            assertEquals("unavailable", payload.status)
            assertTrue(payload.error.orEmpty().contains("不会自动顺延"))
            assertEquals(0, createdAlarms)
            assertNull(ledger.unconfirmed)
            // ONCE grant was NOT burned and ledger is free for next write!
            assertTrue(store.isGrantStillActive(subject, onceAlarm.grantId, now))
            val nextWrite =
                dispatcher.executeConfirmedForegroundOutcome(
                    request =
                        claimedReq(
                            id = "alarm-future-2",
                            op = "alarms.create",
                            args =
                                JSONObject()
                                    .put("label", "开会")
                                    .put("at", Instant.ofEpochMilli(now + 60_000L).toString()),
                            createdAt = 7_004.0,
                            expiresAt = 7_034.0,
                            claimedAt = 7_004.0,
                        ),
                    accessRequest = ask.accessRequest.copy(requestId = "alarm-future-2", nowWallMs = now),
                    grant = onceAlarm,
                    binding = binding,
                    effectLedger = ledger,
                )
            assertTrue(nextWrite is MobileDispatchOutcome.Executed)
            assertEquals("succeeded", (nextWrite as MobileDispatchOutcome.Executed).payload.status)
            assertEquals(1, createdAlarms)
        }

    @Test
    fun sessionScopeCapEnforcesWriteCalendarReadBusyAndBeatsPendingDelivery() =
        runBlocking {
            val now = 8_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coord = MobileExecutionCoordinator(store) { now }
            // Broad persistent AUTO_IN_SCOPE grant covering ALL calendars (A primary, B non-primary) with FULL details!
            val broadWrite =
                store.upsert(
                    makeGrant(
                        id = "cal-all-write",
                        capability = MobileCapability.CALENDAR,
                        ops = setOf(MobileOperationType.CREATE),
                        scope = MobileDataScope(allCalendars = true),
                        confirmation = MobileConfirmationMode.AUTO_IN_SCOPE,
                    ),
                )
            store.upsert(
                makeGrant(
                    id = "cal-all-read",
                    capability = MobileCapability.CALENDAR,
                    ops = setOf(MobileOperationType.READ),
                    scope = MobileDataScope(allCalendars = true, calendarDetailLevel = CalendarDetailLevel.FULL_DETAILS),
                    confirmation = MobileConfirmationMode.AUTO_IN_SCOPE,
                ),
            )
            var fpB = "fp-B-v1"
            val writesTo = mutableListOf<String>()
            val readsFrom = mutableListOf<Set<String>>()
            val calA = MobileCalendarInfo("cal-A", 1L, "Work A", "acct", "local", writable = true, primary = true)
            val calB = MobileCalendarInfo("cal-B", 2L, "Personal B", "acct", "local", writable = true, primary = false)
            val backend =
                object : CalendarProviderBackend {
                    override fun hasReadPermission() = true

                    override fun hasWritePermission() = true

                    override fun listCalendars(includeReadOnly: Boolean) = listOf(calA, calB)

                    override fun queryEvents(
                        calendarIds: Set<String>,
                        start: Instant,
                        end: Instant,
                        zone: ZoneId,
                    ): List<MobileCalendarEventRecord> {
                        readsFrom.add(calendarIds)
                        return listOf(
                            MobileCalendarEventRecord(
                                "e-b",
                                "cal-B",
                                "Secret Title",
                                Instant.ofEpochSecond(8_000L),
                                Instant.ofEpochSecond(9_000L),
                                location = "Secret Room",
                                notes = "Secret Notes",
                            ),
                        )
                    }

                    override fun getEventById(eventId: String): MobileCalendarEventRecord? = null

                    override fun createEvent(input: MobileCalendarCreateInput) = error("use 3-arg")

                    override fun createEvent(
                        input: MobileCalendarCreateInput,
                        beforeCommit: () -> Unit,
                        onCommitted: () -> Unit,
                    ): MobileCalendarEventRecord {
                        beforeCommit()
                        val target = input.calendarId ?: "cal-A"
                        writesTo.add(target)
                        onCommitted()
                        return MobileCalendarEventRecord("evt-${writesTo.size}", target, input.title, input.start, input.end)
                    }

                    override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = error("unused")

                    override fun deleteEvent(eventId: String): Boolean = error("unused")
                }
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coord,
                    calendarExecutor = MobileCalendarExecutor(backend),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    availableCalendarIds = { setOf("cal-A", "cal-B") },
                    clockWallMs = { now },
                    calendarFingerprintProvider = { id -> if (id == "cal-B") fpB else "fp-A" },
                )

            // Simulate a broader handle sitting in pendingDeliveries; activating cap immediately invalidates it (#1011 > #985)!
            val oldHandle =
                requireNotNull(
                    coord.begin(
                        request =
                            MobileActionAccessRequest(
                                subject = subject,
                                capability = MobileCapability.CALENDAR,
                                operation = MobileOperationType.CREATE,
                                actionName = "calendar.create",
                                requestId = "old-broad-1",
                                nowWallMs = now,
                            ),
                        grant = broadWrite,
                        autonomous = true,
                        scopeSummary = "calendar.create",
                    ),
                )
            coord.completeSucceeded(oldHandle, "calendar.create", now, awaitingDelivery = true)

            // #1008: Activate "only write B" cap with fingerprint + per-action confirmation
            val writeCap =
                coord.activateSessionScopeCap(
                    subject,
                    MobileSessionScopeCap(
                        allowedOperations = setOf("calendar.create"),
                        allowedCapabilities = setOf(MobileCapability.CALENDAR),
                        allowedCalendarIds = setOf("cal-B"),
                        calendarFingerprint = "fp-B-v1",
                        calendarAlias = "alias-b",
                        calendarLabel = "Personal B",
                        requirePerActionConfirmation = true,
                        allowBackground = false,
                    ),
                    now,
                )
            assertFalse(coord.isHandleValid(oldHandle, now))
            assertTrue(oldHandle.isCancelled)
            assertFalse(evaluateConnectorBackgroundEligibility(store, subject, true, now, setOf("cal-A", "cal-B")).canRunNow)

            // Wire registration contains ONLY alias-b write
            val writeWire = writeCap.toWireRegistration()
            assertEquals(setOf("calendar.write"), writeWire.grants)
            assertEquals(listOf("alias-b"), writeWire.calendarAliases.map { it.id })

            // Explicit cal-A rejected (0 writes!)
            val denyA =
                dispatcher.executeWithDecision(
                    claimedReq(
                        "cap-deny-a",
                        "calendar.create",
                        JSONObject()
                            .put("title", "写A")
                            .put("start", "2026-12-30T10:00:00Z")
                            .put("end", "2026-12-30T11:00:00Z")
                            .put("calendar_id", "cal-A"),
                        8_000.0,
                        8_030.0,
                        8_000.0,
                    ),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(denyA is MobileDispatchOutcome.Denied)
            assertTrue(writesTo.isEmpty())

            // Unknown alias rejected (0 writes!)
            val denyUnknown =
                dispatcher.executeWithDecision(
                    claimedReq(
                        "cap-deny-unk",
                        "calendar.create",
                        JSONObject()
                            .put("title", "写未知")
                            .put("start", "2026-12-30T10:00:00Z")
                            .put("end", "2026-12-30T11:00:00Z")
                            .put("calendar_id", "alias-other"),
                        8_000.0,
                        8_030.0,
                        8_000.0,
                    ),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(denyUnknown is MobileDispatchOutcome.Denied)
            assertTrue(writesTo.isEmpty())

            // Omitted calendar_id requires confirmation -> after approval writes ONLY cal-B!
            val reqOmitted =
                claimedReq(
                    "cap-omit-b",
                    "calendar.create",
                    JSONObject()
                        .put("title", "写B")
                        .put("start", "2026-12-30T10:00:00Z")
                        .put("end", "2026-12-30T11:00:00Z"),
                    8_000.0,
                    8_030.0,
                    8_000.0,
                )
            val askB = dispatcher.executeWithDecision(reqOmitted, screenUnlocked = true, inForeground = true)
            assertTrue(askB is MobileDispatchOutcome.NeedsConfirmation)
            askB as MobileDispatchOutcome.NeedsConfirmation
            val execB =
                dispatcher.executeConfirmedForegroundOutcome(
                    request = reqOmitted,
                    accessRequest = askB.accessRequest,
                    grant = askB.decision.grant,
                    confirmedPlan = askB.confirmedPlan,
                    expectedSubjectGeneration = askB.expectedSubjectGeneration,
                    expectedCapabilityGeneration = askB.expectedCapabilityGeneration,
                )
            assertTrue(execB is MobileDispatchOutcome.Executed)
            assertEquals("succeeded", (execB as MobileDispatchOutcome.Executed).payload.status)
            assertEquals(listOf("cal-B"), writesTo)

            // Alias resolves to cal-B too!
            val reqAlias =
                claimedReq(
                    "cap-alias-b",
                    "calendar.create",
                    JSONObject()
                        .put("title", "别名写B")
                        .put("start", "2026-12-30T12:00:00Z")
                        .put("end", "2026-12-30T13:00:00Z")
                        .put("calendar_id", "alias-b"),
                    8_000.0,
                    8_030.0,
                    8_000.0,
                )
            val askAlias =
                dispatcher.executeWithDecision(
                    reqAlias,
                    screenUnlocked = true,
                    inForeground = true,
                ) as MobileDispatchOutcome.NeedsConfirmation
            val execAlias =
                dispatcher.executeConfirmedForegroundOutcome(
                    reqAlias,
                    askAlias.accessRequest,
                    askAlias.decision.grant,
                    confirmedPlan = askAlias.confirmedPlan,
                )
            assertEquals("succeeded", (execAlias as MobileDispatchOutcome.Executed).payload.status)
            assertEquals(listOf("cal-B", "cal-B"), writesTo)

            // Stale fingerprint blocks write with 0 extra writes!
            fpB = "fp-B-v2"
            val staleB =
                dispatcher.executeConfirmedForegroundOutcome(
                    claimedReq(
                        "cap-stale-b",
                        "calendar.create",
                        JSONObject()
                            .put("title", "旧指纹")
                            .put("start", "2026-12-30T14:00:00Z")
                            .put("end", "2026-12-30T15:00:00Z"),
                        8_000.0,
                        8_030.0,
                        8_000.0,
                    ),
                    askB.accessRequest.copy(requestId = "cap-stale-b"),
                    null,
                    confirmedPlan = askB.confirmedPlan,
                )
            assertEquals("unavailable", (staleB as MobileDispatchOutcome.Executed).payload.status)
            assertEquals(2, writesTo.size)

            // Clearing writeCap invalidates old confirmation from expanding to restored persistent grants
            coord.clearSessionScopeCap(subject, writeCap.generation, now)
            val afterClear =
                dispatcher.executeConfirmedForegroundOutcome(
                    reqOmitted.copy(id = "cap-after-clear"),
                    askB.accessRequest.copy(requestId = "cap-after-clear"),
                    null,
                    confirmedPlan = askB.confirmedPlan,
                )
            assertTrue(afterClear is MobileDispatchOutcome.Revoked)

            // #1011: Activate "busy-only on B" cap -> A denied, B returns ONLY busy intervals (zero secret fields!)
            val busyCap =
                coord.activateSessionScopeCap(
                    subject,
                    MobileSessionScopeCap(
                        allowedOperations = setOf("calendar.events"),
                        allowedCapabilities = setOf(MobileCapability.CALENDAR),
                        allowedCalendarIds = setOf("cal-B"),
                        calendarAlias = "busy-b",
                        calendarLabel = "Personal B",
                        maxCalendarDetailLevel = CalendarDetailLevel.BUSY_ONLY,
                        requirePerActionConfirmation = true,
                        allowBackground = false,
                    ),
                    now,
                )
            assertEquals(setOf("calendar.read"), busyCap.toWireRegistration().grants)
            val readDenyA =
                dispatcher.executeWithDecision(
                    claimedReq(
                        "busy-deny-a",
                        "calendar.events",
                        JSONObject()
                            .put("start", "1970-01-01T00:00:00Z")
                            .put("end", "1970-01-02T00:00:00Z")
                            .put("calendar_id", "cal-A"),
                        8_000.0,
                        8_030.0,
                        8_000.0,
                    ),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(readDenyA is MobileDispatchOutcome.Denied)
            assertTrue(readsFrom.isEmpty())

            val readReqB =
                claimedReq(
                    "busy-read-b",
                    "calendar.events",
                    JSONObject()
                        .put("start", "1970-01-01T00:00:00Z")
                        .put("end", "1970-01-02T00:00:00Z"),
                    8_000.0,
                    8_030.0,
                    8_000.0,
                )
            val askBusy =
                dispatcher.executeWithDecision(
                    readReqB,
                    screenUnlocked = true,
                    inForeground = true,
                ) as MobileDispatchOutcome.NeedsConfirmation
            val busyPayload =
                (
                    dispatcher.executeConfirmedForegroundOutcome(
                        readReqB,
                        askBusy.accessRequest,
                        null,
                        confirmedPlan = askBusy.confirmedPlan,
                    ) as MobileDispatchOutcome.Executed
                ).payload
            assertEquals("succeeded", busyPayload.status)
            assertEquals(listOf(setOf("cal-B")), readsFrom)
            val busyJson = busyPayload.data.toString()
            assertFalse(busyJson.contains("Secret Title"))
            assertFalse(busyJson.contains("Secret Room"))
            assertFalse(busyJson.contains("Secret Notes"))
            coord.clearSessionScopeCap(subject, busyCap.generation, now)

            // Location-only cap denies calendar reads/writes completely
            val locCap =
                coord.activateSessionScopeCap(
                    subject,
                    MobileSessionScopeCap(
                        allowedOperations = setOf("location.current"),
                        allowedCapabilities = setOf(MobileCapability.LOCATION),
                        requirePerActionConfirmation = true,
                        allowBackground = false,
                    ),
                    now,
                )
            val locDenied =
                dispatcher.executeWithDecision(
                    readReqB.copy(id = "loc-deny-cal"),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(locDenied is MobileDispatchOutcome.Denied)
            coord.clearSessionScopeCap(subject, locCap.generation, now)

            // Pure auto mode with multiple writable calendars requires confirmation when calendar_id is omitted (#1199),
            // and executes with ZERO prompts when targeting an explicit authorized calendar.
            val ambiguousAuto =
                dispatcher.executeWithDecision(
                    claimedReq(
                        "pure-auto-ambiguous",
                        "calendar.create",
                        JSONObject()
                            .put("title", "自动写入未指定")
                            .put("start", "2026-12-30T16:00:00Z")
                            .put("end", "2026-12-30T17:00:00Z"),
                        8_000.0,
                        8_030.0,
                        8_000.0,
                    ),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(ambiguousAuto is MobileDispatchOutcome.NeedsConfirmation)
            assertEquals(
                ConfirmationReason.SUBSTANTIVE_AMBIGUITY,
                (ambiguousAuto as MobileDispatchOutcome.NeedsConfirmation).decision.reason,
            )
            assertEquals(2, writesTo.size)
            val autoRes =
                dispatcher.executeWithDecision(
                    claimedReq(
                        "pure-auto-1",
                        "calendar.create",
                        JSONObject()
                            .put("title", "自动写入")
                            .put("start", "2026-12-30T16:00:00Z")
                            .put("end", "2026-12-30T17:00:00Z")
                            .put("calendar_id", "cal-A"),
                        8_000.0,
                        8_030.0,
                        8_000.0,
                    ),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(autoRes is MobileDispatchOutcome.Executed)
            assertEquals("succeeded", (autoRes as MobileDispatchOutcome.Executed).payload.status)
        }

    @Test
    fun wakeWorkerFencesOldBatchOnPauseResumeAndKeepsRetryableOnTransientErrors() =
        runBlocking {
            val now = 9_000_000L
            // 3 pause+resume timepoints (#1009): during claim, during R1 execution, right after R1 before R2!
            for (point in listOf("claim", "r1", "after_r1")) {
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    makeGrant(
                        "con-$point",
                        MobileCapability.CONTACTS,
                        setOf(MobileOperationType.READ),
                        MobileDataScope(contactFields = setOf("phone")),
                    ),
                )
                store.upsert(makeGrant("rem-$point", MobileCapability.REMINDERS, setOf(MobileOperationType.CREATE)))
                val ran = mutableListOf<String>()
                var pass = 0
                val transport =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> {
                            pass++
                            if (pass == 1 && point == "claim") store.bumpSessionEpoch(subject)
                            return if (pass == 1) {
                                listOf(
                                    claimedReq("$point-r1", "contacts.search", expiresAt = 9_030.0, claimedAt = 9_000.0),
                                    claimedReq("$point-r2", "reminders.create", expiresAt = 9_030.0, claimedAt = 9_000.0),
                                )
                            } else {
                                listOf(claimedReq("$point-r3", "reminders.create", expiresAt = 9_030.0, claimedAt = 9_000.0))
                            }
                        }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            ran.add(request.id)
                            if (request.id == "$point-r1" && (point == "r1" || point == "after_r1")) {
                                // Pause + resume before R1 returns!
                                store.bumpSessionEpoch(subject)
                            }
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                val bgBinding =
                    ConnectorBackgroundBinding(
                        subject = subject,
                        deviceId = subject.deviceId,
                        store = store,
                        coordinator = coord,
                        transport = transport,
                        phoneLock =
                            object : PhoneLock {
                                override fun unlocked() = true

                                override fun observe(onLock: () -> Unit) = AutoCloseable {}
                            },
                    )
                val wakePayload = ConnectorWakePayload(subject.deviceId, subject.botProfile)
                val first =
                    withTimeout(5_000L) {
                        MobileConnectorWakeHandler.executeWakePass(
                            wakePayload,
                            bgBinding,
                            clockWallMs = { now },
                        )
                    }
                if (point == "claim") {
                    assertTrue(first is ConnectorWakeRunResult.SkippedIneligible)
                    assertTrue(ran.isEmpty())
                }
                assertTrue("$point must fence r2", coord.isRequestRevoked(subject, "$point-r2", now))
                // After resume, a new claim with R3 succeeds!
                val second =
                    withTimeout(5_000L) {
                        MobileConnectorWakeHandler.executeWakePass(
                            wakePayload,
                            bgBinding,
                            clockWallMs = { now },
                        )
                    }
                assertTrue(second is ConnectorWakeRunResult.Processed)
                assertTrue("$point-r3" in ran)
                assertFalse("$point-r2" in ran)
            }

            // #1013: Foreground-only CONTACTS grant must NOT be fenced as revoked when background Wake/Service skips it!
            val storeFg = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coordFg = MobileExecutionCoordinator(storeFg) { now }
            storeFg.upsert(
                makeGrant(
                    "cal-bg-ok",
                    MobileCapability.CALENDAR,
                    setOf(MobileOperationType.READ),
                    allowBackground = true,
                    allowScreenLocked = true,
                ),
            )
            storeFg.upsert(
                makeGrant(
                    "con-fg-only",
                    MobileCapability.CONTACTS,
                    setOf(MobileOperationType.READ),
                    scope = MobileDataScope(contactFields = setOf("phone")),
                    allowBackground = false,
                    allowScreenLocked = false,
                ),
            )
            val ranFg = mutableListOf<String>()
            val fgBinding =
                ConnectorBackgroundBinding(
                    subject = subject,
                    deviceId = subject.deviceId,
                    store = storeFg,
                    coordinator = coordFg,
                    transport =
                        object : ConnectorBackgroundTransport {
                            override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                            override suspend fun claimPending(): List<MobileClaimedRequest> =
                                listOf(
                                    claimedReq("fg-con-1", "contacts.search", expiresAt = 9_030.0, claimedAt = 9_000.0),
                                    claimedReq("bg-cal-1", "calendar.events", expiresAt = 9_030.0, claimedAt = 9_000.0),
                                )

                            override suspend fun executeAndSubmit(
                                request: MobileClaimedRequest,
                                screenUnlocked: Boolean,
                            ): ConnectorBackgroundExecResult {
                                ranFg.add(request.id)
                                return ConnectorBackgroundExecResult.Completed
                            }
                        },
                    phoneLock =
                        object : PhoneLock {
                            override fun unlocked() = true

                            override fun observe(onLock: () -> Unit) = AutoCloseable {}
                        },
                )
            val wakeFg =
                withTimeout(5_000L) {
                    MobileConnectorWakeHandler.executeWakePass(
                        ConnectorWakePayload(subject.deviceId, subject.botProfile),
                        fgBinding,
                        clockWallMs = { now },
                    )
                }
            assertEquals(ConnectorWakeRunResult.Processed(1), wakeFg)
            assertEquals(listOf("bg-cal-1"), ranFg)
            assertFalse(coordFg.isRequestRevoked(subject, "fg-con-1", now))

            // M2: Transient 429 / IOException during R1 does NOT permanently fence unstarted R2!
            val storeM2 = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coordM2 = MobileExecutionCoordinator(storeM2) { now }
            storeM2.upsert(
                makeGrant(
                    "rem-m2",
                    MobileCapability.REMINDERS,
                    setOf(MobileOperationType.READ, MobileOperationType.CREATE),
                ),
            )
            val transportM2 =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> =
                        listOf(
                            claimedReq("m2-r1", "reminders.list", expiresAt = 9_030.0, claimedAt = 9_000.0),
                            claimedReq("m2-r2", "reminders.create", expiresAt = 9_030.0, claimedAt = 9_000.0),
                        )

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult = throw MobileConnectorBusyException("busy", retryAfterMs = 1_000L)
                }
            val bindingM2 =
                ConnectorBackgroundBinding(
                    subject = subject,
                    deviceId = subject.deviceId,
                    store = storeM2,
                    coordinator = coordM2,
                    transport = transportM2,
                    phoneLock =
                        object : PhoneLock {
                            override fun unlocked() = true

                            override fun observe(onLock: () -> Unit) = AutoCloseable {}
                        },
                )
            val m2Res =
                withTimeout(5_000L) {
                    MobileConnectorWakeHandler.executeWakePass(
                        ConnectorWakePayload(subject.deviceId, subject.botProfile),
                        bindingM2,
                        clockWallMs = { now },
                    )
                }
            assertTrue(m2Res is ConnectorWakeRunResult.RetryableFailure)
            assertFalse(coordM2.isRequestRevoked(subject, "m2-r2", now))
        }

    @Test
    fun naturalOnceDepletionSkipsEmptyPutUnlessEarlierRevocationUnsyncedAndCancelPropagates() =
        runBlocking {
            val now = 10_000_000L
            // M1: Grant B revoked at t=900 with NO confirmed sync after t=900; Grant A (ONCE) consumed at t=1000
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coord = MobileExecutionCoordinator(store) { now }
            val gA =
                store.upsert(
                    makeGrant(
                        "once-a",
                        MobileCapability.REMINDERS,
                        setOf(MobileOperationType.READ),
                        duration = MobileGrantDuration.ONCE,
                    ),
                )
            store.upsert(
                makeGrant(
                    "pers-b",
                    MobileCapability.CONTACTS,
                    setOf(MobileOperationType.READ),
                    MobileDataScope(contactFields = setOf("phone")),
                ),
            )
            store.revokeGrant(subject, "pers-b", nowWallMs = 900L)
            val hA =
                requireNotNull(
                    coord.begin(
                        MobileActionAccessRequest(
                            subject,
                            MobileCapability.REMINDERS,
                            MobileOperationType.READ,
                            "reminders.list",
                            "m1-a",
                            nowWallMs = 1_000L,
                        ),
                        gA,
                        autonomous = true,
                        scopeSummary = "reminders.list",
                    ),
                )
            assertTrue(coord.consumeOnceGrantIfNeeded(hA, nowWallMs = 1_000L))
            // Unsynced revocation at t=900 -> MUST NOT skip empty PUT!
            assertFalse(isNaturalOnceDepletionWithoutRevocation(store, subject, 1_000L, lastConfirmedSyncWallMs = null))
            assertFalse(isNaturalOnceDepletionWithoutRevocation(store, subject, 1_000L, lastConfirmedSyncWallMs = 800L))
            // Confirmed narrowed sync at t=950 -> safe to skip empty PUT!
            assertTrue(isNaturalOnceDepletionWithoutRevocation(store, subject, 1_000L, lastConfirmedSyncWallMs = 950L))

            // L1: CancellationException thrown inside beforeDeliver propagates cleanly with 0 HTTP requests
            withDashboardTestApi { server, api ->
                server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"unexpected"}"""))
                val client = api.mobileConnector("lab")
                val req = claimedReq("l1-cancel", "reminders.list", expiresAt = 10_030.0, claimedAt = 10_000.0)
                val thrown =
                    runCatching {
                        withTimeout(5_000L) {
                            client.completeV2(
                                binding = binding,
                                request = req,
                                result = MobileDeviceResultPayload("succeeded", JSONObject().put("ok", true)),
                                beforeDeliver = { throw kotlinx.coroutines.CancellationException("caller cancelled") },
                            )
                        }
                    }.exceptionOrNull()
                assertTrue(thrown is kotlinx.coroutines.CancellationException)
                assertFalse(thrown is kotlinx.coroutines.TimeoutCancellationException)
                assertEquals(0, server.requestCount)
            }
        }

    @Test
    fun healthSummaryOmittedMetricsPreviewPinsExecutionAndChecksLiveGrant() =
        runBlocking {
            val now = 11_000_000L
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
            val coord = MobileExecutionCoordinator(store) { now }
            val gHealth =
                store.upsert(
                    makeGrant(
                        id = "health-ask",
                        capability = MobileCapability.HEALTH,
                        ops = setOf(MobileOperationType.READ),
                        scope = MobileDataScope(healthReadMetrics = setOf("steps", "sleep")),
                        confirmation = MobileConfirmationMode.ALWAYS_ASK,
                    ),
                )
            val queriedMetrics = mutableListOf<String>()
            val backend =
                object : HealthConnectBackend by stubHealthBackend() {
                    override suspend fun grantedPermissions() =
                        HealthConnectPermissionCatalog.requiredReadPermissions(listOf("steps", "sleep", "heart_rate")) +
                            HealthConnectPermissionCatalog.backgroundReadPermission

                    override suspend fun readSummedIntervals(
                        metric: String,
                        start: Instant,
                        end: Instant,
                    ): List<HealthIntervalSample> {
                        queriedMetrics.add(metric)
                        return listOf(HealthIntervalSample(start, start.plusSeconds(60), 100.0))
                    }

                    override suspend fun readSummedIntervals(
                        metric: String,
                        start: Instant,
                        end: Instant,
                        checkActive: () -> Unit,
                    ): List<HealthIntervalSample> {
                        checkActive()
                        return readSummedIntervals(metric, start, end)
                    }

                    override suspend fun readMeasuredPoints(
                        metric: String,
                        start: Instant,
                        end: Instant,
                    ): List<HealthPointSample> {
                        queriedMetrics.add(metric)
                        return emptyList()
                    }

                    override suspend fun readMeasuredPoints(
                        metric: String,
                        start: Instant,
                        end: Instant,
                        checkActive: () -> Unit,
                    ): List<HealthPointSample> {
                        checkActive()
                        return readMeasuredPoints(metric, start, end)
                    }
                }
            val dispatcher =
                MobileBackgroundRequestDispatcher(
                    subject = subject,
                    store = store,
                    coordinator = coord,
                    calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                    remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                    contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                    healthExecutor = MobileHealthConnectExecutor(backend),
                    locationSource = stubLocationSource(wallMs = { now }),
                    calendarReadPermitted = { true },
                    calendarWritePermitted = { true },
                    contactsReadPermitted = { true },
                    clockWallMs = { now },
                )
            val req =
                claimedReq(
                    id = "health-omit-1",
                    op = "health.summary",
                    args =
                        JSONObject()
                            .put("start", "2026-12-22T00:00:00Z")
                            .put("end", "2026-12-29T00:00:00Z"),
                    createdAt = 11_000.0,
                    expiresAt = 11_035.0,
                    claimedAt = 11_000.0,
                )
            val ask =
                dispatcher.executeWithDecision(
                    req,
                    screenUnlocked = true,
                    inForeground = true,
                ) as MobileDispatchOutcome.NeedsConfirmation
            val enriched =
                dispatcher.enrichConfirmationReview(
                    req,
                    ask.decision,
                    resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                )
            val details = enriched.review?.details.orEmpty()
            assertTrue("Expected Chinese health labels in '$details'", details.contains("睡眠") && details.contains("步数"))
            assertEquals(setOf("sleep", "steps"), ask.confirmedPlan?.confirmedHealthMetrics)

            // Direct HealthSummary.review also renders readable labels
            val directReview =
                MobileScopedAction
                    .HealthSummary(
                        Instant.parse("2026-12-22T00:00:00Z"),
                        Instant.parse("2026-12-29T00:00:00Z"),
                        setOf("steps", "sleep"),
                        null,
                    ).review(
                        ZoneId.of("UTC"),
                        11_035_000L,
                        ConfirmationReason.USER_ALWAYS_ASK,
                        "需确认",
                        null,
                        resources = TestXmlResources.resourcesFor(HermesLocale.ZH_CN),
                    )
            assertTrue(directReview.details.contains("步数、睡眠"))

            // Expanding grant to include heart_rate before execution must NOT expand beyond previewed {sleep, steps}!
            val expandedGrant =
                store.upsert(gHealth.copy(dataScope = MobileDataScope(healthReadMetrics = setOf("steps", "sleep", "heart_rate"))))
            val exec =
                dispatcher.executeConfirmedForegroundOutcome(
                    request = req,
                    accessRequest = ask.accessRequest,
                    grant = expandedGrant,
                    confirmedPlan = ask.confirmedPlan,
                )
            assertTrue(exec is MobileDispatchOutcome.Executed)
            assertEquals("succeeded", (exec as MobileDispatchOutcome.Executed).payload.status)
            assertTrue(queriedMetrics.isNotEmpty())
            assertFalse("heart_rate" in queriedMetrics)

            // Narrowing/revoking sleep after preview fails closed with 0 extra reads!
            queriedMetrics.clear()
            val narrowedGrant = store.upsert(gHealth.copy(dataScope = MobileDataScope(healthReadMetrics = setOf("steps"))))
            val narrowedExec =
                dispatcher.executeConfirmedForegroundOutcome(
                    request = req.copy(id = "health-omit-2"),
                    accessRequest = ask.accessRequest.copy(requestId = "health-omit-2"),
                    grant = narrowedGrant,
                    confirmedPlan = ask.confirmedPlan,
                )
            assertEquals("unavailable", (narrowedExec as MobileDispatchOutcome.Executed).payload.status)
            assertTrue(queriedMetrics.isEmpty())

            // Stale grant version (passing old gHealth after modification) is rejected before reading!
            val staleExec =
                dispatcher.executeConfirmedForegroundOutcome(
                    request = req.copy(id = "health-omit-stale"),
                    accessRequest = ask.accessRequest.copy(requestId = "health-omit-stale"),
                    grant = gHealth,
                    confirmedPlan = ask.confirmedPlan,
                )
            assertTrue(staleExec is MobileDispatchOutcome.Revoked)
            assertTrue(queriedMetrics.isEmpty())

            // AUTO_IN_SCOPE still runs with 0 prompts
            store.upsert(
                gHealth.copy(
                    dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                    confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                ),
            )
            val autoRes =
                dispatcher.executeWithDecision(
                    req.copy(id = "health-auto-3"),
                    screenUnlocked = true,
                    inForeground = true,
                )
            assertTrue(autoRes is MobileDispatchOutcome.Executed)
            assertEquals("succeeded", (autoRes as MobileDispatchOutcome.Executed).payload.status)
        }

    @Test
    fun shouldAutoReceiveForegroundGrantsHonorsPauseScopeCapAndBackgroundYield() {
        val now = 12_000_000L
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        // No grants -> false
        assertFalse(
            shouldAutoReceiveForegroundGrants(
                store = store,
                subject = subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = false,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = false,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = false,
                nowWallMs = now,
            ),
        )
        // Foreground-only AUTO_IN_SCOPE -> true
        store.upsert(
            makeGrant(
                "fg-auto",
                MobileCapability.CALENDAR,
                setOf(MobileOperationType.READ),
                allowBackground = false,
                allowScreenLocked = false,
            ),
        )
        assertTrue(
            shouldAutoReceiveForegroundGrants(
                store,
                subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = false,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = false,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = false,
                nowWallMs = now,
            ),
        )
        // Explicit pause -> false
        assertFalse(
            shouldAutoReceiveForegroundGrants(
                store,
                subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = true,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = false,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = false,
                nowWallMs = now,
            ),
        )
        // Active session cap -> false
        val cap =
            store.activateSessionScopeCap(
                subject,
                MobileSessionScopeCap(
                    allowedOperations = setOf("calendar.events"),
                    allowedCapabilities = setOf(MobileCapability.CALENDAR),
                    allowedCalendarIds = setOf("cal-B"),
                ),
            )
        assertFalse(
            shouldAutoReceiveForegroundGrants(
                store,
                subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = false,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = false,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = false,
                nowWallMs = now,
            ),
        )
        store.clearSessionScopeCap(subject, cap.generation)
        // Pure background AUTO while bg running -> false (no churn)
        store.revokeGrant(subject, "fg-auto", now)
        store.upsert(
            makeGrant(
                "bg-auto",
                MobileCapability.CALENDAR,
                setOf(MobileOperationType.READ),
                allowBackground = true,
                confirmation = MobileConfirmationMode.AUTO_IN_SCOPE,
            ),
        )
        assertFalse(
            shouldAutoReceiveForegroundGrants(
                store,
                subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = false,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = false,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = true,
                nowWallMs = now,
            ),
        )
        // #1031: Background execution owned by another receiver (empty ownedRequestIds) must NOT wake foreground receiver!
        val bgCoord = MobileExecutionCoordinator(store) { now }
        val bgGrant = store.grantById(subject, "bg-auto")!!
        val bgHandle =
            requireNotNull(
                bgCoord.begin(
                    MobileActionAccessRequest(
                        subject,
                        MobileCapability.CALENDAR,
                        MobileOperationType.READ,
                        "calendar.events",
                        "bg-owned-1",
                        nowWallMs = now,
                        inForeground = false,
                    ),
                    bgGrant,
                    autonomous = true,
                    scopeSummary = "calendar.events",
                ),
            )
        assertFalse(
            shouldKeepForegroundGrantReceiverAlive(
                store,
                bgCoord,
                subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = false,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = false,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = true,
                ownedRequestIds = emptySet(),
                nowWallMs = now,
            ),
        )
        bgCoord.completeSucceeded(bgHandle, "calendar.events", now)

        // Mixed bg AUTO + ALWAYS_ASK while bg running -> true (yields to foreground for prompt!)
        store.upsert(
            makeGrant(
                "bg-ask",
                MobileCapability.REMINDERS,
                setOf(MobileOperationType.READ),
                allowBackground = true,
                confirmation = MobileConfirmationMode.ALWAYS_ASK,
            ),
        )
        assertTrue(
            shouldAutoReceiveForegroundGrants(
                store,
                subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = false,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = false,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = true,
                nowWallMs = now,
            ),
        )

        // #1029: Single foreground ONCE grant consumed mid-flight (+ pending receipt before POST)
        // must NOT allow starting R2, yet MUST keep active receiver alive until endResultDelivery!
        val onceStore = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val onceCoord = MobileExecutionCoordinator(onceStore) { now }
        val onceLoc =
            onceStore.upsert(
                makeGrant(
                    "fg-once-loc",
                    MobileCapability.LOCATION,
                    setOf(MobileOperationType.READ),
                    duration = MobileGrantDuration.ONCE,
                    allowBackground = false,
                    allowScreenLocked = false,
                ),
            )
        val locHandle =
            requireNotNull(
                onceCoord.begin(
                    MobileActionAccessRequest(
                        subject,
                        MobileCapability.LOCATION,
                        MobileOperationType.READ,
                        "location.current",
                        "loc-r1",
                        nowWallMs = now,
                        inForeground = true,
                    ),
                    onceLoc,
                    autonomous = true,
                    scopeSummary = "location.current",
                ),
            )
        assertTrue(onceCoord.consumeOnceGrantIfNeeded(locHandle, now))
        onceCoord.completeSucceeded(locHandle, "location.current", now, awaitingDelivery = true)
        assertFalse(
            shouldAutoReceiveForegroundGrants(
                onceStore,
                subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = false,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = true,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = false,
                nowWallMs = now,
            ),
        )
        assertTrue(
            shouldKeepForegroundGrantReceiverAlive(
                onceStore,
                onceCoord,
                subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = false,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = true,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = false,
                ownedRequestIds = setOf("loc-r1"),
                nowWallMs = now,
            ),
        )
        // Explicit pause immediately terminates in-flight receiver
        assertFalse(
            shouldKeepForegroundGrantReceiverAlive(
                onceStore,
                onceCoord,
                subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = true,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = true,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = false,
                ownedRequestIds = setOf("loc-r1"),
                nowWallMs = now,
            ),
        )
        // After delivery completes, receiver stops naturally (R2 cannot run!)
        onceCoord.endResultDelivery(locHandle)
        assertFalse(
            shouldKeepForegroundGrantReceiverAlive(
                onceStore,
                onceCoord,
                subject,
                inPrivateChatForeground = true,
                screenUnlocked = true,
                registered = true,
                paused = false,
                withdrawnOrPending = false,
                retired = false,
                hasPendingReceiptsOrUnconfirmedEffects = false,
                hasExplicitActionChatSession = false,
                bgRuntimeActiveForSubject = false,
                ownedRequestIds = emptySet(),
                nowWallMs = now,
            ),
        )
    }

    @Test
    fun unifiedForegroundV2PathHandlesCapConfirmRemoteCancelLease31sAndMidnightPastDue() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                var now = Instant.parse("2026-12-29T23:59:58Z").toEpochMilli()
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    makeGrant(
                        "cal-all-auto",
                        MobileCapability.CALENDAR,
                        setOf(MobileOperationType.CREATE),
                        scope = MobileDataScope(allCalendars = true),
                        confirmation = MobileConfirmationMode.AUTO_IN_SCOPE,
                    ),
                )
                store.upsert(
                    makeGrant(
                        "alarm-ask-u",
                        MobileCapability.REMINDERS,
                        setOf(MobileOperationType.CREATE),
                        confirmation = MobileConfirmationMode.ALWAYS_ASK,
                    ),
                )
                val writesTo = mutableListOf<String>()
                val calBackend =
                    object : CalendarProviderBackend {
                        override fun hasReadPermission() = true

                        override fun hasWritePermission() = true

                        override fun listCalendars(includeReadOnly: Boolean) =
                            listOf(
                                MobileCalendarInfo("cal-A", 1L, "Work A", "acct", "local", writable = true, primary = true),
                                MobileCalendarInfo("cal-B", 2L, "Personal B", "acct", "local", writable = true, primary = false),
                            )

                        override fun queryEvents(
                            calendarIds: Set<String>,
                            start: Instant,
                            end: Instant,
                            zone: ZoneId,
                        ) = emptyList<MobileCalendarEventRecord>()

                        override fun getEventById(eventId: String): MobileCalendarEventRecord? = null

                        override fun createEvent(input: MobileCalendarCreateInput) = error("use 3-arg")

                        override fun createEvent(
                            input: MobileCalendarCreateInput,
                            beforeCommit: () -> Unit,
                            onCommitted: () -> Unit,
                        ): MobileCalendarEventRecord {
                            beforeCommit()
                            writesTo.add(input.calendarId ?: "default")
                            onCommitted()
                            return MobileCalendarEventRecord(
                                "evt-u-${writesTo.size}",
                                input.calendarId ?: "cal-A",
                                input.title,
                                input.start,
                                input.end,
                            )
                        }

                        override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = error("unused")

                        override fun deleteEvent(eventId: String): Boolean = error("unused")
                    }
                var alarmsCreated = 0
                val alarmHandler =
                    object : MobileAlarmRequestHandler {
                        override fun permitted() = true

                        override fun listAlarms() = JSONObject().put("alarms", JSONArray())

                        override fun createAlarm(action: MobileAction.Alarm): JSONObject {
                            alarmsCreated++
                            return JSONObject().put("id", "ua-$alarmsCreated").put("label", action.label)
                        }

                        override fun startTimer(action: MobileAction.Timer) = JSONObject()

                        override fun cancelAlarm(id: String) = JSONObject().put("cancelled", false)
                    }
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(calBackend),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                        locationSource = stubLocationSource(wallMs = { now }),
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { setOf("cal-A", "cal-B") },
                        clockWallMs = { now },
                        alarmHandler = alarmHandler,
                        calendarFingerprintProvider = { id -> if (id == "cal-B") "fp-b" else "fp-a" },
                    )
                val receipts = MobileReceiptLog(InMemoryPrefs(), "lab")
                val effects = MobileEffectLedger(fakeContext(), testScope, "lab")
                val access = PhoneProfileAccess()

                data class ExpectedPost(
                    val req: MobileClaimedRequest,
                    val expectedStatus: String,
                    val checkPayload: (JSONObject) -> Unit,
                )
                val expectedPosts = ConcurrentLinkedQueue<ExpectedPost>()
                val storedRecords = ConcurrentHashMap<String, JSONObject>()
                val dispatcherFailure = AtomicReference<Throwable?>(null)
                val postCount = AtomicInteger(0)
                val origDispatcher = server.dispatcher
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse {
                            val path = request.requestUrl?.encodedPath.orEmpty()
                            if (request.method == "POST" && path.contains("/devices/${binding.id}/results/")) {
                                val reqId = path.substringAfterLast("/")
                                val exp = expectedPosts.poll()
                                if (exp == null || exp.req.id != reqId) {
                                    val err = AssertionError("Unexpected POST for reqId=$reqId expected=${exp?.req?.id}")
                                    dispatcherFailure.compareAndSet(null, err)
                                    return MockResponse()
                                        .setResponseCode(400)
                                        .addHeader("Content-Type", "application/json")
                                        .setBody("""{"detail":"unexpected post"}""")
                                }
                                return try {
                                    val bodyJson = JSONObject(request.body.readUtf8())
                                    assertEquals(exp.req.lease, bodyJson.getString("lease"))
                                    val resultJson = bodyJson.getJSONObject("result")
                                    assertEquals(exp.expectedStatus, resultJson.getString("status"))
                                    val observedAt = resultJson.getString("observed_at")
                                    assertTrue(observedAt.isNotBlank())
                                    Instant.parse(observedAt)
                                    exp.checkPayload(resultJson)
                                    postCount.incrementAndGet()
                                    val rec =
                                        JSONObject()
                                            .put("id", exp.req.id)
                                            .put("profile", exp.req.profile)
                                            .put("device_id", exp.req.deviceId)
                                            .put("operation", exp.req.operation)
                                            .put("arguments", exp.req.arguments)
                                            .put("status", resultJson.getString("status"))
                                            .put("created_at", exp.req.createdAt)
                                            .put("expires_at", exp.req.expiresAt)
                                            .put("result", resultJson)
                                    storedRecords[reqId] = rec
                                    MockResponse()
                                        .setResponseCode(200)
                                        .addHeader("Content-Type", "application/json")
                                        .setBody(rec.toString())
                                } catch (failure: Throwable) {
                                    dispatcherFailure.compareAndSet(null, failure)
                                    MockResponse()
                                        .setResponseCode(500)
                                        .addHeader("Content-Type", "application/json")
                                        .setBody("""{"detail":"assertion failed"}""")
                                }
                            }
                            if (request.method == "GET" && path.contains("/requests/")) {
                                val reqId = path.substringAfterLast("/")
                                val existing = storedRecords[reqId]
                                if (existing != null) {
                                    return MockResponse()
                                        .setResponseCode(200)
                                        .addHeader("Content-Type", "application/json")
                                        .setBody(existing.toString())
                                }
                                dispatcherFailure.compareAndSet(null, AssertionError("Unexpected GET for unknown reqId=$reqId"))
                                return MockResponse()
                                    .setResponseCode(404)
                                    .addHeader("Content-Type", "application/json")
                                    .setBody("""{"detail":"not found"}""")
                            }
                            dispatcherFailure.compareAndSet(
                                null,
                                AssertionError("Unexpected request ${request.method} $path"),
                            )
                            return origDispatcher.dispatch(request)
                        }
                    }

                fun expectCompleted(
                    req: MobileClaimedRequest,
                    expectedStatus: String,
                    checkPayload: (JSONObject) -> Unit,
                ) {
                    expectedPosts.add(ExpectedPost(req, expectedStatus, checkPayload))
                }

                // 1. Cap "only write B" + broad allCalendars auto-grant MUST confirm ONCE (never legacy bypass!) and write ONLY B
                val capB =
                    coord.activateSessionScopeCap(
                        subject,
                        MobileSessionScopeCap(
                            allowedOperations = setOf("calendar.create"),
                            allowedCapabilities = setOf(MobileCapability.CALENDAR),
                            allowedCalendarIds = setOf("cal-B"),
                            calendarFingerprint = "fp-b",
                            calendarAlias = "alias-b",
                            calendarLabel = "Personal B",
                            requirePerActionConfirmation = true,
                            allowBackground = false,
                        ),
                        now,
                    )
                val reqCap =
                    claimedReq(
                        id = "u-cap-b",
                        op = "calendar.create",
                        args =
                            JSONObject()
                                .put("title", "私聊B日程")
                                .put("start", "2026-12-30T10:00:00Z")
                                .put("end", "2026-12-30T11:00:00Z"),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 35.0,
                        claimedAt = now / 1000.0,
                    )
                var confirms1 = 0
                var verifyRemote1 = 0
                var authority: MobileExecutionHandle? = null
                expectCompleted(reqCap, "succeeded") { result ->
                    val data = result.getJSONObject("data")
                    assertEquals("cal-B", data.getString("calendar_id"))
                    assertEquals("私聊B日程", data.getString("title"))
                    assertTrue(data.getBoolean("created"))
                }
                val rem1 = linkedSetOf(reqCap.id)
                val step1 =
                    executeUnifiedForegroundV2Request(
                        context = fakeContext(),
                        claimed = reqCap,
                        task = reqCap.toMobileTask(),
                        client = client,
                        binding = binding,
                        receipts = receipts,
                        effects = effects,
                        dispatcher = dispatcher,
                        profile = "lab",
                        access = access,
                        hasActions = true,
                        hasCalendar = false,
                        hasLocation = false,
                        hasActiveSessionCap = true,
                        explicitForegroundCalendarId = "cal-B",
                        screenUnlocked = true,
                        liveBindingActive = { true },
                        retainAuthority = { authority = it },
                        readAuthority = { authority },
                        checkAccess = {},
                        checkProfile = {},
                        verifyRemote = { verifyRemote1++ },
                        deliveryForPayload = { null },
                        beforeDeliverFor = { {} },
                        confirmForegroundAction = { _, _ ->
                            confirms1++
                            true
                        },
                        actionStatus = {},
                        rawStatus = {},
                        remainingBatchIds = rem1,
                        clockWallMs = { now },
                    )
                assertEquals(ForegroundV2DispatchStep.CONTINUE, step1)
                assertEquals(1, confirms1)
                assertEquals(1, verifyRemote1)
                assertEquals(listOf("cal-B"), writesTo)
                authority?.let(coord::endResultDelivery)
                coord.clearSessionScopeCap(subject, capB.generation, now)

                // 2. Pure auto (no cap, explicit calendar when multiple writable exist per #1199) -> 0 prompts, writes once!
                val reqAuto =
                    reqCap.copy(
                        id = "u-auto-2",
                        arguments = JSONObject(reqCap.arguments.toString()).put("calendar_id", "cal-A"),
                    )
                var confirms2 = 0
                expectCompleted(reqAuto, "succeeded") { result ->
                    val data = result.getJSONObject("data")
                    assertEquals("cal-A", data.getString("calendar_id"))
                    assertTrue(data.getBoolean("created"))
                }
                val step2 =
                    executeUnifiedForegroundV2Request(
                        context = fakeContext(),
                        claimed = reqAuto,
                        task = reqAuto.toMobileTask(),
                        client = client,
                        binding = binding,
                        receipts = receipts,
                        effects = effects,
                        dispatcher = dispatcher,
                        profile = "lab",
                        access = access,
                        hasActions = false,
                        hasCalendar = false,
                        hasLocation = false,
                        hasActiveSessionCap = false,
                        explicitForegroundCalendarId = null,
                        screenUnlocked = true,
                        liveBindingActive = { true },
                        retainAuthority = { authority = it },
                        readAuthority = { authority },
                        checkAccess = {},
                        checkProfile = {},
                        verifyRemote = {},
                        deliveryForPayload = { null },
                        beforeDeliverFor = { {} },
                        confirmForegroundAction = { _, _ ->
                            confirms2++
                            true
                        },
                        actionStatus = {},
                        rawStatus = {},
                        remainingBatchIds = linkedSetOf(reqAuto.id),
                        clockWallMs = { now },
                    )
                assertEquals(ForegroundV2DispatchStep.CONTINUE, step2)
                assertEquals(0, confirms2)
                assertEquals(2, writesTo.size)
                authority?.let(coord::endResultDelivery)

                // 3. Remote verifyActive returns cancelled -> 0 writes, 0 POST!
                val reqRemCancel =
                    claimedReq(
                        id = "u-remote-cancel",
                        op = "alarms.create",
                        args = JSONObject().put("label", "被撤闹钟").put("at", "2026-12-30T00:00:30Z"),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 35.0,
                        claimedAt = now / 1000.0,
                    )
                val beforeReqCount = server.requestCount
                val beforePostCount = postCount.get()
                val step3 =
                    executeUnifiedForegroundV2Request(
                        context = fakeContext(),
                        claimed = reqRemCancel,
                        task = reqRemCancel.toMobileTask(),
                        client = client,
                        binding = binding,
                        receipts = receipts,
                        effects = effects,
                        dispatcher = dispatcher,
                        profile = "lab",
                        access = access,
                        hasActions = true,
                        hasCalendar = false,
                        hasLocation = false,
                        hasActiveSessionCap = false,
                        explicitForegroundCalendarId = null,
                        screenUnlocked = true,
                        liveBindingActive = { true },
                        retainAuthority = { authority = it },
                        readAuthority = { authority },
                        checkAccess = {},
                        checkProfile = {},
                        verifyRemote = { throw IllegalArgumentException("cancelled remotely") },
                        deliveryForPayload = { null },
                        beforeDeliverFor = { {} },
                        confirmForegroundAction = { _, _ -> true },
                        actionStatus = {},
                        rawStatus = {},
                        remainingBatchIds = linkedSetOf(reqRemCancel.id),
                        clockWallMs = { now },
                    )
                assertEquals(ForegroundV2DispatchStep.CONTINUE, step3)
                assertEquals(0, alarmsCreated)
                assertEquals(beforeReqCount, server.requestCount)
                assertEquals(beforePostCount, postCount.get())

                // 4. 35s lease confirmed at 31st second -> succeeds once!
                val claimStart4 = now
                var confirms4 = 0
                val req31 =
                    claimedReq(
                        id = "u-lease-31",
                        op = "alarms.create",
                        args = JSONObject().put("label", "第31秒").put("at", "2026-12-30T00:05:00Z"),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 35.0,
                        claimedAt = now / 1000.0,
                    )
                expectCompleted(req31, "succeeded") { result ->
                    val data = result.getJSONObject("data")
                    assertEquals("ua-1", data.getString("id"))
                    assertEquals("第31秒", data.getString("label"))
                }
                val step4 =
                    executeUnifiedForegroundV2Request(
                        context = fakeContext(),
                        claimed = req31,
                        task = req31.toMobileTask(),
                        client = client,
                        binding = binding,
                        receipts = receipts,
                        effects = effects,
                        dispatcher = dispatcher,
                        profile = "lab",
                        access = access,
                        hasActions = true,
                        hasCalendar = false,
                        hasLocation = false,
                        hasActiveSessionCap = false,
                        explicitForegroundCalendarId = null,
                        screenUnlocked = true,
                        liveBindingActive = { true },
                        retainAuthority = { authority = it },
                        readAuthority = { authority },
                        checkAccess = {},
                        checkProfile = {},
                        verifyRemote = {},
                        deliveryForPayload = { null },
                        beforeDeliverFor = { {} },
                        confirmForegroundAction = { _, _ ->
                            confirms4++
                            now += 31_000L
                            true
                        },
                        actionStatus = {},
                        rawStatus = {},
                        remainingBatchIds = linkedSetOf(req31.id),
                        clockWallMs = { now },
                    )
                assertEquals(ForegroundV2DispatchStep.CONTINUE, step4)
                assertEquals(1, confirms4)
                assertTrue(now - claimStart4 >= 30_000L)
                assertEquals(1, alarmsCreated)
                authority?.let(coord::endResultDelivery)

                // 5. Midnight crossing: 23:59:58 claim for 23:59:59 alarm, confirmed at 00:00:02 next day -> past due refused, ledger free!
                now = Instant.parse("2026-12-29T23:59:58Z").toEpochMilli()
                val reqMid =
                    claimedReq(
                        id = "u-midnight-past",
                        op = "alarms.create",
                        args = JSONObject().put("label", "跨点闹钟").put("at", "2026-12-29T23:59:59Z"),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 35.0,
                        claimedAt = now / 1000.0,
                    )
                expectCompleted(reqMid, "unavailable") { result ->
                    assertTrue(result.getString("error").contains("已过"))
                }
                val step5 =
                    executeUnifiedForegroundV2Request(
                        context = fakeContext(),
                        claimed = reqMid,
                        task = reqMid.toMobileTask(),
                        client = client,
                        binding = binding,
                        receipts = receipts,
                        effects = effects,
                        dispatcher = dispatcher,
                        profile = "lab",
                        access = access,
                        hasActions = true,
                        hasCalendar = false,
                        hasLocation = false,
                        hasActiveSessionCap = false,
                        explicitForegroundCalendarId = null,
                        screenUnlocked = true,
                        liveBindingActive = { true },
                        retainAuthority = { authority = it },
                        readAuthority = { authority },
                        checkAccess = {},
                        checkProfile = {},
                        verifyRemote = {},
                        deliveryForPayload = { null },
                        beforeDeliverFor = { {} },
                        confirmForegroundAction = { _, _ ->
                            now += 4_000L
                            true
                        },
                        actionStatus = {},
                        rawStatus = {},
                        remainingBatchIds = linkedSetOf(reqMid.id),
                        clockWallMs = { now },
                    )
                assertEquals(ForegroundV2DispatchStep.CONTINUE, step5)
                assertEquals(1, alarmsCreated)
                assertNull(effects.unconfirmed)
                assertNull(dispatcherFailure.get())
                assertEquals(4, postCount.get())
                assertTrue(expectedPosts.isEmpty())
            }
        }

    @Test
    fun handoffTransfersForegroundAAndRespectsSingleClaimerAndStopClearsQueue() =
        runBlocking {
            withTimeout(5_000L) {
                var now = 200_000L
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                // Mixed grant: Reminders auto-in-bg (B), Contacts fg-only (A), Alarms delete = ALWAYS_ASK
                store.upsert(
                    makeGrant(
                        "rem-bg-auto",
                        MobileCapability.REMINDERS,
                        setOf(MobileOperationType.READ, MobileOperationType.DELETE),
                        allowBackground = true,
                        allowScreenLocked = false,
                        confirmation = MobileConfirmationMode.AUTO_IN_SCOPE,
                    ).copy(operationConfirmationOverrides = mapOf(MobileOperationType.DELETE to MobileConfirmationMode.ALWAYS_ASK)),
                )
                store.upsert(
                    makeGrant(
                        "contacts-fg",
                        MobileCapability.CONTACTS,
                        setOf(MobileOperationType.READ),
                        allowBackground = false,
                        allowScreenLocked = false,
                        confirmation = MobileConfirmationMode.AUTO_IN_SCOPE,
                    ),
                )
                val reqAutoList =
                    claimedReq(
                        id = "handoff-auto-list",
                        op = "alarms.list",
                        args = JSONObject(),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 35.0,
                        claimedAt = now / 1000.0,
                    )
                val reqA =
                    claimedReq(
                        id = "handoff-fg-a",
                        op = "contacts.search",
                        args = JSONObject().put("query", "Alice"),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 35.0,
                        claimedAt = now / 1000.0,
                    )
                val reqCancel =
                    claimedReq(
                        id = "handoff-del-ask",
                        op = "alarms.cancel",
                        args = JSONObject().put("id", "a-1"),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 35.0,
                        claimedAt = now / 1000.0,
                    )
                var claimCalls = 0
                val executedBg = mutableListOf<String>()
                val transport =
                    object : ConnectorBackgroundTransport {
                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> {
                            claimCalls++
                            return listOf(reqAutoList, reqA, reqCancel)
                        }

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            executedBg.add(request.id)
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                val bgBinding =
                    ConnectorBackgroundBinding(
                        subject = subject,
                        deviceId = binding.id,
                        store = store,
                        coordinator = coord,
                        transport = transport,
                        phoneLock =
                            object : PhoneLock {
                                override fun unlocked() = true

                                override fun observe(onLock: () -> Unit) = AutoCloseable {}
                            },
                    )
                val runtime =
                    ConnectorBackgroundRuntime(
                        binding = bgBinding,
                        scope = this,
                        clockWallMs = { now },
                    )
                val fgWakes = AtomicInteger(0)
                val fgToken = "fg-test-token"
                try {
                    MobileConnectorBackgroundRegistry.attachBinding(bgBinding)
                    // 1. Before foreground enters: bg executes auto read, hands off fg-only A + ALWAYS_ASK cancel under original lease.
                    runtime.pollOnce()
                    assertEquals(1, claimCalls)
                    assertEquals(listOf(reqAutoList.id), executedBg)
                    assertFalse(coord.isRequestRevoked(subject, reqA.id, now))
                    assertFalse(coord.isRequestRevoked(subject, reqCancel.id, now))
                    val epoch0 = store.sessionEpochFor(subject)
                    val drained1 =
                        MobileConnectorBackgroundRegistry.drainForegroundHandoff(
                            subject = subject,
                            nowWallMs = now,
                            expectedSessionEpoch = epoch0,
                        )
                    assertEquals(listOf(reqA.id, reqCancel.id), drained1.map { it.id })
                    assertEquals(reqA.lease, drained1[0].lease)
                    assertEquals(reqCancel.lease, drained1[1].lease)

                    // 2. While foreground receiver is active: bg pollOnce yields (0 new claims), wake nudges fg without claiming.
                    MobileConnectorBackgroundRegistry.registerForegroundReceiver(subject, fgToken) {
                        fgWakes.incrementAndGet()
                    }
                    assertEquals(0, runtime.pollOnce())
                    assertEquals(1, claimCalls)
                    val wakeResult =
                        MobileConnectorWakeHandler.executeWakePass(
                            payload = ConnectorWakePayload(binding.id, "lab"),
                            binding = bgBinding,
                            clockWallMs = { now },
                        )
                    assertEquals(ConnectorWakeRunResult.SkippedIneligible, wakeResult)
                    assertEquals(1, claimCalls)
                    assertTrue(fgWakes.get() >= 1)

                    // 3. #1041: Notification pause bumps epoch & clears queue; late enqueue with old epoch is rejected; A2 drains cleanly.
                    val staleEpoch = store.sessionEpochFor(subject)
                    MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(subject, reqA, claimedSessionEpoch = staleEpoch)
                    val pausedEpoch = store.bumpSessionEpoch(subject)
                    MobileConnectorBackgroundRegistry.clearForegroundHandoff(subject)
                    val rejectedLate =
                        MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(
                            subject = subject,
                            request = reqCancel,
                            claimedSessionEpoch = staleEpoch,
                            currentSessionEpochProvider = { store.sessionEpochFor(subject) },
                        )
                    assertEquals(reqCancel.id, rejectedLate?.id)
                    assertTrue(
                        MobileConnectorBackgroundRegistry
                            .drainForegroundHandoff(subject, now, expectedSessionEpoch = pausedEpoch)
                            .isEmpty(),
                    )
                    val reqA2 = reqA.copy(id = "handoff-fg-a2")
                    assertNull(
                        MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(
                            subject = subject,
                            request = reqA2,
                            claimedSessionEpoch = pausedEpoch,
                            currentSessionEpochProvider = { store.sessionEpochFor(subject) },
                        ),
                    )
                    assertEquals(
                        listOf(reqA2.id),
                        MobileConnectorBackgroundRegistry
                            .drainForegroundHandoff(subject, now, expectedSessionEpoch = pausedEpoch)
                            .map { it.id },
                    )

                    // 4. Explicit stopActiveRuntime clears handoff queue so stopped requests never resume.
                    MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(subject, reqCancel, claimedSessionEpoch = pausedEpoch)
                    MobileConnectorBackgroundRegistry.stopActiveRuntime()
                    assertTrue(
                        MobileConnectorBackgroundRegistry
                            .drainForegroundHandoff(subject, now, expectedSessionEpoch = store.sessionEpochFor(subject))
                            .isEmpty(),
                    )

                    // 5. #1036: Distinct MobileGrantStore wrappers on same backing storage share runtime; separate storage does not.
                    val sharedStorage = InMemoryMobileGrantStorage()
                    val storeWrap1 = MobileGrantStore(sharedStorage) { now }
                    val storeWrap2 = MobileGrantStore(sharedStorage) { now }
                    val otherStore = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                    assertTrue(storeWrap1 !== storeWrap2)
                    assertTrue(storeWrap1.sharesBackingRuntimeWith(storeWrap2))
                    assertFalse(storeWrap1.sharesBackingRuntimeWith(otherStore))
                } finally {
                    MobileConnectorBackgroundRegistry.unregisterForegroundReceiver(subject, fgToken)
                    runtime.close()
                    MobileConnectorBackgroundRegistry.clearBinding(subject)
                }
            }
        }

    @Test
    fun deliverableFailureRetainsHandleOnlyUntilDeliveryExpiryOrRevocation() =
        runBlocking {
            withTimeout(5_000L) {
                var now = 300_000L
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    makeGrant(
                        "health-once",
                        MobileCapability.HEALTH,
                        setOf(MobileOperationType.READ),
                        scope = MobileDataScope(healthReadMetrics = setOf("steps")),
                        duration = MobileGrantDuration.ONCE,
                        allowBackground = false,
                        allowScreenLocked = false,
                    ),
                )
                val healthErr = MobileHealthUnavailableException("Health Connect 不可用")
                val failingHealth =
                    object : HealthConnectBackend {
                        override fun availability() = HealthConnectAvailability.Available

                        override suspend fun grantedPermissions() = HealthConnectPermissionCatalog.requiredReadPermissions(listOf("steps"))

                        override suspend fun readSummedIntervals(
                            metric: String,
                            start: Instant,
                            end: Instant,
                        ): List<HealthIntervalSample> = throw healthErr

                        override suspend fun readMeasuredPoints(
                            metric: String,
                            start: Instant,
                            end: Instant,
                        ) = emptyList<HealthPointSample>()

                        override suspend fun readBloodPressure(
                            start: Instant,
                            end: Instant,
                        ) = emptyList<HealthBloodPressureSample>()

                        override suspend fun readSleepNights(
                            start: Instant,
                            end: Instant,
                        ) = emptyList<HealthSleepNightRecord>()

                        override suspend fun readMindfulnessIntervals(
                            start: Instant,
                            end: Instant,
                        ) = emptyList<HealthIntervalSample>()

                        override suspend fun readWorkouts(
                            start: Instant,
                            end: Instant,
                        ) = emptyList<HealthWorkoutRecord>()

                        override suspend fun writeEntries(entries: List<HealthLogEntry>) = emptyList<HealthLoggedRecord>()
                    }
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                        healthExecutor = MobileHealthConnectExecutor(failingHealth),
                        locationSource = stubLocationSource(wallMs = { now }),
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { setOf("cal-1") },
                        clockWallMs = { now },
                    )
                val req =
                    claimedReq(
                        id = "fail-keep-1",
                        op = "health.summary",
                        args =
                            JSONObject()
                                .put("start", Instant.ofEpochMilli(now - 3_600_000L).toString())
                                .put("end", Instant.ofEpochMilli(now).toString())
                                .put("metrics", JSONArray(listOf("steps"))),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 30.0,
                        claimedAt = now / 1000.0,
                    )
                var retained: MobileExecutionHandle? = null
                val outcome =
                    dispatcher.executeWithDecision(
                        request = req,
                        screenUnlocked = true,
                        inForeground = true,
                        retainAuthority = { retained = it },
                        trackPendingDelivery = true,
                    )
                assertTrue(outcome is MobileDispatchOutcome.Executed)
                assertEquals("unavailable", (outcome as MobileDispatchOutcome.Executed).payload.status)
                val handle = retained
                assertNotNull(handle)
                assertTrue(
                    shouldKeepForegroundGrantReceiverAlive(
                        store,
                        coord,
                        subject,
                        inPrivateChatForeground = true,
                        screenUnlocked = true,
                        registered = true,
                        paused = false,
                        withdrawnOrPending = false,
                        retired = false,
                        hasPendingReceiptsOrUnconfirmedEffects = true,
                        hasExplicitActionChatSession = false,
                        bgRuntimeActiveForSubject = false,
                        ownedRequestIds = setOf(req.id),
                        nowWallMs = now + 5_000L,
                    ),
                )
                // Effective deadline uses claimedAt + 35s lease (#1042): still valid at +34s, expired after +35s!
                val deadlineMs = req.effectiveDeadlineWallMs()
                assertTrue(coord.hasValidActiveRequest(subject, req.id, deadlineMs - 1_000L, screenUnlocked = true))
                assertFalse(coord.hasValidActiveRequest(subject, req.id, deadlineMs + 1_000L, screenUnlocked = true))
                coord.endResultDelivery(requireNotNull(handle))
                assertFalse(coord.hasValidActiveRequest(subject, req.id, now + 5_000L, screenUnlocked = true))

                // M1: if grant TTL expires before failDeliverable runs, outcome MUST be Revoked (not Executed) with retained == null.
                val expiringHealth =
                    object : HealthConnectBackend by failingHealth {
                        override suspend fun readSummedIntervals(
                            metric: String,
                            start: Instant,
                            end: Instant,
                        ): List<HealthIntervalSample> {
                            now += 35_000L
                            throw healthErr
                        }

                        override suspend fun readSummedIntervals(
                            metric: String,
                            start: Instant,
                            end: Instant,
                            checkActive: () -> Unit,
                        ): List<HealthIntervalSample> {
                            checkActive()
                            return readSummedIntervals(metric, start, end)
                        }
                    }
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "health-ttl",
                        subject = subject,
                        capability = MobileCapability.HEALTH,
                        allowedOperations = setOf(MobileOperationType.READ),
                        dataScope = MobileDataScope(healthReadMetrics = setOf("steps")),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.TIMED_CUSTOM,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = now,
                        expiresAtWallMs = now + 20_000L,
                    ),
                )
                val expDispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                        healthExecutor = MobileHealthConnectExecutor(expiringHealth),
                        locationSource = stubLocationSource(wallMs = { now }),
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { setOf("cal-1") },
                        clockWallMs = { now },
                    )
                val reqTtl = req.copy(id = "fail-ttl-2", createdAt = now / 1000.0, expiresAt = now / 1000.0 + 60.0)
                var retainedTtl: MobileExecutionHandle? = null
                val outTtl =
                    expDispatcher.executeWithDecision(
                        request = reqTtl,
                        screenUnlocked = true,
                        inForeground = true,
                        retainAuthority = { retainedTtl = it },
                        trackPendingDelivery = true,
                    )
                assertEquals(MobileDispatchOutcome.Revoked, outTtl)
                assertNull(retainedTtl)
            }
        }

    @Test
    fun perOperationDeleteAlwaysAskSplitsListAutoFromCancelConfirm() =
        runBlocking {
            withTimeout(5_000L) {
                val now = 400_000L
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    makeGrant(
                        "rem-del-ask",
                        MobileCapability.REMINDERS,
                        setOf(MobileOperationType.READ, MobileOperationType.DELETE),
                        allowBackground = true,
                        allowScreenLocked = false,
                        confirmation = MobileConfirmationMode.AUTO_IN_SCOPE,
                    ).copy(operationConfirmationOverrides = mapOf(MobileOperationType.DELETE to MobileConfirmationMode.ALWAYS_ASK)),
                )
                assertTrue(
                    shouldAutoReceiveForegroundGrants(
                        store = store,
                        subject = subject,
                        inPrivateChatForeground = true,
                        screenUnlocked = true,
                        registered = true,
                        paused = false,
                        withdrawnOrPending = false,
                        retired = false,
                        hasPendingReceiptsOrUnconfirmedEffects = false,
                        hasExplicitActionChatSession = false,
                        bgRuntimeActiveForSubject = true,
                        nowWallMs = now,
                    ),
                )
                assertFalse(requiresForegroundConfirmation(store, subject, "alarms.list", now))
                assertTrue(requiresForegroundConfirmation(store, subject, "alarms.cancel", now))
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                        locationSource = stubLocationSource(wallMs = { now }),
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { setOf("cal-1") },
                        clockWallMs = { now },
                        alarmHandler =
                            object : MobileAlarmRequestHandler {
                                override fun permitted() = true

                                override fun listAlarms() = JSONObject().put("alarms", JSONArray())

                                override fun createAlarm(action: MobileAction.Alarm) = JSONObject()

                                override fun startTimer(action: MobileAction.Timer) = JSONObject()

                                override fun cancelAlarm(id: String) = JSONObject().put("id", id).put("cancelled", true)
                            },
                    )
                val listReq =
                    claimedReq(
                        id = "rem-list-auto",
                        op = "alarms.list",
                        args = JSONObject(),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 30.0,
                        claimedAt = now / 1000.0,
                    )
                val cancelReq =
                    claimedReq(
                        id = "rem-cancel-ask",
                        op = "alarms.cancel",
                        args = JSONObject().put("id", "a-1"),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 30.0,
                        claimedAt = now / 1000.0,
                    )
                val listOut = dispatcher.executeWithDecision(listReq, screenUnlocked = true, inForeground = true)
                assertTrue(listOut is MobileDispatchOutcome.Executed)
                val cancelOut = dispatcher.executeWithDecision(cancelReq, screenUnlocked = true, inForeground = true)
                assertTrue(cancelOut is MobileDispatchOutcome.NeedsConfirmation)
            }
        }

    @Test
    fun foregroundOnlyLockOrLeaveBeforeReadOrCommitFailsClosedWithoutCrossCapabilityBypass() =
        runBlocking {
            withTimeout(5_000L) {
                val now = 500_000L
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                store.upsert(
                    makeGrant(
                        "cal-fg-only",
                        MobileCapability.CALENDAR,
                        setOf(MobileOperationType.CREATE),
                        allowBackground = false,
                        allowScreenLocked = false,
                        confirmation = MobileConfirmationMode.AUTO_IN_SCOPE,
                    ),
                )
                // Unrelated capability allows bg + lockscreen; MUST NOT bypass calendar!
                store.upsert(
                    makeGrant(
                        "rem-bg-lock",
                        MobileCapability.REMINDERS,
                        setOf(MobileOperationType.READ),
                        allowBackground = true,
                        allowScreenLocked = true,
                        confirmation = MobileConfirmationMode.AUTO_IN_SCOPE,
                    ),
                )
                var writes = 0
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend(onCreate = { writes++ })),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                        locationSource = stubLocationSource(wallMs = { now }),
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { setOf("cal-1") },
                        clockWallMs = { now },
                    )
                val reqLock =
                    claimedReq(
                        id = "fg-lock-race",
                        op = "calendar.create",
                        args =
                            JSONObject()
                                .put("title", "锁屏竞态")
                                .put("start", "2026-12-30T10:00:00Z")
                                .put("end", "2026-12-30T11:00:00Z"),
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 30.0,
                        claimedAt = now / 1000.0,
                    )
                var unlocked = true
                var inFg = true
                val outLock =
                    dispatcher.executeWithDecision(
                        request = reqLock,
                        screenUnlocked = true,
                        inForeground = true,
                        screenUnlockedProvider = {
                            val current = unlocked
                            unlocked = false
                            current
                        },
                        inForegroundProvider = { inFg },
                    )
                assertTrue(outLock is MobileDispatchOutcome.Executed)
                val lockPayload = (outLock as MobileDispatchOutcome.Executed).payload
                assertEquals("unavailable", lockPayload.status)
                assertTrue(lockPayload.error.orEmpty().contains("锁屏"))
                assertEquals(0, writes)

                unlocked = true
                inFg = true
                val reqLeave = reqLock.copy(id = "fg-leave-race")
                val outLeave =
                    dispatcher.executeWithDecision(
                        request = reqLeave,
                        screenUnlocked = true,
                        inForeground = true,
                        screenUnlockedProvider = { true },
                        inForegroundProvider = {
                            val current = inFg
                            inFg = false
                            current
                        },
                    )
                assertTrue(outLeave is MobileDispatchOutcome.Executed)
                val leavePayload = (outLeave as MobileDispatchOutcome.Executed).payload
                assertEquals("unavailable", leavePayload.status)
                assertTrue(leavePayload.error.orEmpty().contains("前台"))
                assertEquals(0, writes)

                // M2: delivery-time canDeliverResult MUST enforce per-handle inForeground + screenUnlocked!
                val reqDeliver = reqLock.copy(id = "fg-deliver-race")
                var deliveredHandle: MobileExecutionHandle? = null
                val outDeliver =
                    dispatcher.executeWithDecision(
                        request = reqDeliver,
                        screenUnlocked = true,
                        inForeground = true,
                        retainAuthority = { deliveredHandle = it },
                        trackPendingDelivery = true,
                    )
                assertTrue(outDeliver is MobileDispatchOutcome.Executed)
                val successPayload = (outDeliver as MobileDispatchOutcome.Executed).payload
                assertEquals("succeeded", successPayload.status)
                val h = requireNotNull(deliveredHandle)
                assertTrue(dispatcher.canDeliverResult(fakeContext(), h, successPayload, inForeground = true, screenUnlocked = true))
                assertFalse(dispatcher.canDeliverResult(fakeContext(), h, successPayload, inForeground = false, screenUnlocked = true))
                assertFalse(dispatcher.canDeliverResult(fakeContext(), h, successPayload, inForeground = true, screenUnlocked = false))
                coord.endResultDelivery(h)
            }
        }

    @Test
    fun confirmationTimeoutAndLateDecisionSkipWithoutBlockingR2AndR3() =
        runBlocking {
            withTimeout(5_000L) {
                withDashboardTestApi { server, api ->
                    val client = api.mobileConnector("lab")
                    var now = 600_000L
                    val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                    val coord = MobileExecutionCoordinator(store) { now }
                    store.upsert(
                        makeGrant(
                            "alarm-once-ask",
                            MobileCapability.REMINDERS,
                            setOf(MobileOperationType.CREATE),
                            duration = MobileGrantDuration.ONCE,
                            confirmation = MobileConfirmationMode.ALWAYS_ASK,
                        ),
                    )
                    var created = 0
                    val dispatcher =
                        MobileBackgroundRequestDispatcher(
                            subject = subject,
                            store = store,
                            coordinator = coord,
                            calendarExecutor = MobileCalendarExecutor(emptyCalendarBackend()),
                            remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                            contactsExecutor = MobileContactsExecutor(stubContactsBackend()),
                            healthExecutor = MobileHealthConnectExecutor(stubHealthBackend()),
                            locationSource = stubLocationSource(wallMs = { now }),
                            calendarReadPermitted = { true },
                            calendarWritePermitted = { true },
                            contactsReadPermitted = { true },
                            clockWallMs = { now },
                            alarmHandler =
                                object : MobileAlarmRequestHandler {
                                    override fun permitted() = true

                                    override fun listAlarms() = JSONObject().put("alarms", JSONArray())

                                    override fun createAlarm(action: MobileAction.Alarm): JSONObject {
                                        created++
                                        return JSONObject().put("id", "ta-$created").put("label", action.label)
                                    }

                                    override fun startTimer(action: MobileAction.Timer) = JSONObject()

                                    override fun cancelAlarm(id: String) = JSONObject().put("cancelled", false)
                                },
                        )
                    val receipts = MobileReceiptLog(InMemoryPrefs(), "lab")
                    val effects = MobileEffectLedger(fakeContext(), testScope, "lab")
                    val access = PhoneProfileAccess()
                    val posts = AtomicInteger(0)
                    val postedIds = ConcurrentLinkedQueue<String>()
                    val postStatuses = ConcurrentHashMap<String, String>()
                    server.dispatcher =
                        object : Dispatcher() {
                            override fun dispatch(request: RecordedRequest): MockResponse {
                                val path = request.requestUrl?.encodedPath.orEmpty()
                                if (request.method == "POST" && path.contains("/devices/${binding.id}/results/")) {
                                    val reqId = path.substringAfterLast("/")
                                    val body = JSONObject(request.body.readUtf8())
                                    val res = body.getJSONObject("result")
                                    posts.incrementAndGet()
                                    postedIds.add(reqId)
                                    postStatuses[reqId] = res.getString("status")
                                    val rec =
                                        JSONObject()
                                            .put("id", reqId)
                                            .put("profile", "lab")
                                            .put("device_id", binding.id)
                                            .put("operation", "alarms.create")
                                            .put(
                                                "arguments",
                                                JSONObject()
                                                    .put(
                                                        "label",
                                                        when (reqId) {
                                                            "t-r2" -> "R2"
                                                            "t-r3" -> "R3"
                                                            else -> "R1"
                                                        },
                                                    ).put("at", "2026-12-30T00:05:00Z"),
                                            ).put("status", res.getString("status"))
                                            .put("created_at", now / 1000.0)
                                            .put("expires_at", if (reqId == "t-r1-exp") now / 1000.0 + 0.12 else now / 1000.0 + 35.0)
                                            .put("result", res)
                                    return MockResponse()
                                        .setResponseCode(200)
                                        .addHeader("Content-Type", "application/json")
                                        .setBody(rec.toString())
                                }
                                return MockResponse().setResponseCode(404).setBody("""{"detail":"not found"}""")
                            }
                        }

                    // 1. R1 unclicked past short deadline -> times out cleanly, 0 writes, 0 POST, ONCE NOT consumed!
                    val r1 =
                        claimedReq(
                            id = "t-r1-exp",
                            op = "alarms.create",
                            args = JSONObject().put("label", "R1").put("at", "2026-12-30T00:05:00Z"),
                            createdAt = now / 1000.0,
                            expiresAt = now / 1000.0 + 0.12,
                            claimedAt = null,
                        )
                    var auth: MobileExecutionHandle? = null
                    val stepR1 =
                        executeUnifiedForegroundV2Request(
                            context = fakeContext(),
                            claimed = r1,
                            task = r1.toMobileTask(),
                            client = client,
                            binding = binding,
                            receipts = receipts,
                            effects = effects,
                            dispatcher = dispatcher,
                            profile = "lab",
                            access = access,
                            hasActions = true,
                            hasCalendar = false,
                            hasLocation = false,
                            hasActiveSessionCap = false,
                            explicitForegroundCalendarId = null,
                            screenUnlocked = true,
                            liveBindingActive = { true },
                            retainAuthority = { auth = it },
                            readAuthority = { auth },
                            checkAccess = {},
                            checkProfile = {},
                            verifyRemote = {},
                            deliveryForPayload = { null },
                            beforeDeliverFor = { {} },
                            confirmForegroundAction = { _, _ -> CompletableDeferred<Boolean>().await() },
                            actionStatus = {},
                            rawStatus = {},
                            remainingBatchIds = linkedSetOf(r1.id),
                            clockWallMs = { now },
                        )
                    assertEquals(ForegroundV2DispatchStep.CONTINUE, stepR1)
                    assertEquals(0, created)
                    assertEquals(0, posts.get())
                    assertTrue(store.activeGrantsFor(subject, now).any { it.grantId == "alarm-once-ask" && !it.isConsumed })

                    // 2. Late Reject after effectiveDeadlineWallMs (+35s lease on short 10s expiresAt) -> CONTINUE, 0 POST!
                    val leaseStart = now
                    val rLate =
                        claimedReq(
                            id = "t-r1-late",
                            op = "alarms.create",
                            args = JSONObject().put("label", "R1").put("at", "2026-12-30T00:05:00Z"),
                            createdAt = leaseStart / 1000.0,
                            expiresAt = leaseStart / 1000.0 + 10.0,
                            claimedAt = leaseStart / 1000.0,
                        )
                    assertEquals(leaseStart + 35_000L, rLate.effectiveDeadlineWallMs())
                    val stepLate =
                        executeUnifiedForegroundV2Request(
                            context = fakeContext(),
                            claimed = rLate,
                            task = rLate.toMobileTask(),
                            client = client,
                            binding = binding,
                            receipts = receipts,
                            effects = effects,
                            dispatcher = dispatcher,
                            profile = "lab",
                            access = access,
                            hasActions = true,
                            hasCalendar = false,
                            hasLocation = false,
                            hasActiveSessionCap = false,
                            explicitForegroundCalendarId = null,
                            screenUnlocked = true,
                            liveBindingActive = { true },
                            retainAuthority = { auth = it },
                            readAuthority = { auth },
                            checkAccess = {},
                            checkProfile = {},
                            verifyRemote = {},
                            deliveryForPayload = { null },
                            beforeDeliverFor = { {} },
                            confirmForegroundAction = { _, _ ->
                                now = leaseStart + 36_000L
                                false
                            },
                            actionStatus = {},
                            rawStatus = {},
                            remainingBatchIds = linkedSetOf(rLate.id),
                            clockWallMs = { now },
                        )
                    assertEquals(ForegroundV2DispatchStep.CONTINUE, stepLate)
                    assertEquals(0, created)
                    assertEquals(0, posts.get())

                    // 3. In-time explicit Reject on R2 -> exactly 1 unavailable POST; R3 still allowed to run!
                    val r2 =
                        claimedReq(
                            id = "t-r2",
                            op = "alarms.create",
                            args = JSONObject().put("label", "R2").put("at", "2026-12-30T00:05:00Z"),
                            createdAt = now / 1000.0,
                            expiresAt = now / 1000.0 + 35.0,
                            claimedAt = now / 1000.0,
                        )
                    val stepR2 =
                        executeUnifiedForegroundV2Request(
                            context = fakeContext(),
                            claimed = r2,
                            task = r2.toMobileTask(),
                            client = client,
                            binding = binding,
                            receipts = receipts,
                            effects = effects,
                            dispatcher = dispatcher,
                            profile = "lab",
                            access = access,
                            hasActions = true,
                            hasCalendar = false,
                            hasLocation = false,
                            hasActiveSessionCap = false,
                            explicitForegroundCalendarId = null,
                            screenUnlocked = true,
                            liveBindingActive = { true },
                            retainAuthority = { auth = it },
                            readAuthority = { auth },
                            checkAccess = {},
                            checkProfile = {},
                            verifyRemote = {},
                            deliveryForPayload = { null },
                            beforeDeliverFor = { {} },
                            confirmForegroundAction = { _, _ -> false },
                            actionStatus = {},
                            rawStatus = {},
                            remainingBatchIds = linkedSetOf(r2.id),
                            clockWallMs = { now },
                        )
                    assertEquals(ForegroundV2DispatchStep.CONTINUE, stepR2)
                    assertEquals(0, created)
                    assertEquals("unavailable", postStatuses["t-r2"])

                    val r3 =
                        claimedReq(
                            id = "t-r3",
                            op = "alarms.create",
                            args = JSONObject().put("label", "R3").put("at", "2026-12-30T00:05:00Z"),
                            createdAt = now / 1000.0,
                            expiresAt = now / 1000.0 + 35.0,
                            claimedAt = now / 1000.0,
                        )
                    val stepR3 =
                        executeUnifiedForegroundV2Request(
                            context = fakeContext(),
                            claimed = r3,
                            task = r3.toMobileTask(),
                            client = client,
                            binding = binding,
                            receipts = receipts,
                            effects = effects,
                            dispatcher = dispatcher,
                            profile = "lab",
                            access = access,
                            hasActions = true,
                            hasCalendar = false,
                            hasLocation = false,
                            hasActiveSessionCap = false,
                            explicitForegroundCalendarId = null,
                            screenUnlocked = true,
                            liveBindingActive = { true },
                            retainAuthority = { auth = it },
                            readAuthority = { auth },
                            checkAccess = {},
                            checkProfile = {},
                            verifyRemote = {},
                            deliveryForPayload = { null },
                            beforeDeliverFor = { {} },
                            confirmForegroundAction = { _, _ -> true },
                            actionStatus = {},
                            rawStatus = {},
                            remainingBatchIds = linkedSetOf(r3.id),
                            clockWallMs = { now },
                        )
                    assertEquals(ForegroundV2DispatchStep.CONTINUE, stepR3)
                    assertEquals(1, created)
                    assertEquals("succeeded", postStatuses["t-r3"])
                    assertEquals(listOf("t-r2", "t-r3"), postedIds.toList())
                }
            }
        }

    @Test
    fun targetBoundBackgroundStartAndStopRejectStaleAndCrossBotIntents() =
        runBlocking {
            val subjectA = subject.copy(botProfile = "botA", deviceId = "dev_a")
            val subjectB = subject.copy(botProfile = "botB", deviceId = "dev_b")
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 1_000L }
            val coord = MobileExecutionCoordinator(store) { 1_000L }
            val dummyTransport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending() = emptyList<MobileClaimedRequest>()

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ) = ConnectorBackgroundExecResult.Completed
                }
            val lock =
                object : PhoneLock {
                    override fun unlocked() = true

                    override fun observe(onLock: () -> Unit) = AutoCloseable {}
                }
            val bindingB = ConnectorBackgroundBinding(subjectB, subjectB.deviceId, store, coord, dummyTransport, lock)
            try {
                // 1. B active, stale START targets A -> rejected (never wakes B!)
                val seqA = MobileConnectorBackgroundRegistry.beginStartIntent(subjectA)
                assertFalse(
                    shouldApplyConnectorBgStart(
                        intentOrigin = subjectA.normalizedOrigin,
                        intentAccountIdentity = subjectA.accountIdentity,
                        intentDeviceId = subjectA.deviceId,
                        intentBotProfile = subjectA.botProfile,
                        intentStartSequence = seqA,
                        intentSessionEpoch = store.sessionEpochFor(subjectA),
                        binding = bindingB,
                        expectedLatestSubject = subjectA,
                        latestStartSequence = seqA,
                    ),
                )
                // 2. B resumes with fresh matching sequence & epoch -> accepted!
                val seqB = MobileConnectorBackgroundRegistry.beginStartIntent(subjectB)
                val epochB = store.sessionEpochFor(subjectB)
                assertTrue(
                    shouldApplyConnectorBgStart(
                        intentOrigin = subjectB.normalizedOrigin,
                        intentAccountIdentity = subjectB.accountIdentity,
                        intentDeviceId = subjectB.deviceId,
                        intentBotProfile = subjectB.botProfile,
                        intentStartSequence = seqB,
                        intentSessionEpoch = epochB,
                        binding = bindingB,
                        expectedLatestSubject = subjectB,
                        latestStartSequence = seqB,
                    ),
                )
                // 3. After invalidateStartIntents(B), old START intent is rejected!
                MobileConnectorBackgroundRegistry.invalidateStartIntents(subjectB)
                val (latestSeq, latestTarget) = MobileConnectorBackgroundRegistry.latestStartState()
                assertFalse(
                    shouldApplyConnectorBgStart(
                        intentOrigin = subjectB.normalizedOrigin,
                        intentAccountIdentity = subjectB.accountIdentity,
                        intentDeviceId = subjectB.deviceId,
                        intentBotProfile = subjectB.botProfile,
                        intentStartSequence = seqB,
                        intentSessionEpoch = epochB,
                        binding = bindingB,
                        expectedLatestSubject = latestTarget,
                        latestStartSequence = latestSeq,
                    ),
                )
                // 4. Valid STOP matches B, rejects A!
                assertTrue(
                    shouldApplyConnectorBgStop(
                        intentOrigin = subjectB.normalizedOrigin,
                        intentAccountIdentity = subjectB.accountIdentity,
                        intentDeviceId = subjectB.deviceId,
                        intentBotProfile = subjectB.botProfile,
                        intentGeneration = 7L,
                        activeSubject = subjectB,
                        activeGeneration = 7L,
                        intentStopToken = "tok-b",
                        activeStopToken = "tok-b",
                    ),
                )
                assertFalse(
                    shouldApplyConnectorBgStop(
                        intentOrigin = subjectA.normalizedOrigin,
                        intentAccountIdentity = subjectA.accountIdentity,
                        intentDeviceId = subjectA.deviceId,
                        intentBotProfile = subjectA.botProfile,
                        intentGeneration = 7L,
                        activeSubject = subjectB,
                        activeGeneration = 7L,
                        intentStopToken = "tok-b",
                        activeStopToken = "tok-b",
                    ),
                )
            } finally {
                MobileConnectorBackgroundRegistry.invalidateStartIntents()
            }
        }
}
