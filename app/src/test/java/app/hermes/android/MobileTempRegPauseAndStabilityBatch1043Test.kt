package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.content.res.Resources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MobileTempRegPauseAndStabilityBatch1043Test {
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://example.test",
            accountIdentity = "acct-1043",
            deviceId = "dev_1043",
            botProfile = "rose",
        )
    private val binding = MobileBinding("dev_1043", "m".repeat(43))
    private val testScope = AccountStorageScope.beforeProviders("https://example.test/".toHttpUrl(), "acct-1043")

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
        ): MutableSet<String>? = null

        override fun getInt(
            key: String?,
            defValue: Int,
        ) = (data[key] as? Int) ?: defValue

        override fun getLong(
            key: String?,
            defValue: Long,
        ) = (data[key] as? Long) ?: defValue

        override fun getFloat(
            key: String?,
            defValue: Float,
        ) = (data[key] as? Float) ?: defValue

        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ) = (data[key] as? Boolean) ?: defValue

        override fun contains(key: String?) = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor =
            object : SharedPreferences.Editor {
                private val updates = LinkedHashMap<String, Any?>()
                private var cleared = false

                override fun putString(
                    key: String?,
                    value: String?,
                ) = apply { if (key != null) updates[key] = value }

                override fun putStringSet(
                    key: String?,
                    values: MutableSet<String>?,
                ) = this

                override fun putInt(
                    key: String?,
                    value: Int,
                ) = apply { if (key != null) updates[key] = value }

                override fun putLong(
                    key: String?,
                    value: Long,
                ) = apply { if (key != null) updates[key] = value }

                override fun putFloat(
                    key: String?,
                    value: Float,
                ) = apply { if (key != null) updates[key] = value }

                override fun putBoolean(
                    key: String?,
                    value: Boolean,
                ) = apply { if (key != null) updates[key] = value }

                override fun remove(key: String?) = apply { if (key != null) updates[key] = null }

                override fun clear() = apply { cleared = true }

                override fun commit(): Boolean {
                    apply()
                    return true
                }

                override fun apply() {
                    if (cleared) data.clear()
                    updates.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                }
            }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }

    private fun fakeContext(): Context =
        object : ContextWrapper(null) {
            private val prefsByName = HashMap<String, SharedPreferences>()
            private val xmlContext = TestXmlResources.multiLocaleContext()

            override fun getApplicationContext(): Context = this

            override fun getResources(): Resources = xmlContext.resources

            override fun createConfigurationContext(overrideConfiguration: Configuration): Context =
                xmlContext.createConfigurationContext(overrideConfiguration)

            override fun getSharedPreferences(
                name: String?,
                mode: Int,
            ): SharedPreferences = prefsByName.getOrPut(name.orEmpty()) { InMemoryPrefs() }
        }

    private fun stubContacts() =
        object : ContactsProviderBackend {
            override fun hasReadPermission() = true

            override fun searchContacts(
                query: String,
                limit: Int,
                fields: Set<String>,
            ): List<ContactRecord> = emptyList()
        }

    private fun stubHealth() =
        object : HealthConnectBackend {
            override fun availability() = HealthConnectAvailability.Available

            override suspend fun grantedPermissions() = emptySet<String>()

            override suspend fun readSummedIntervals(
                metric: String,
                start: Instant,
                end: Instant,
            ) = emptyList<HealthIntervalSample>()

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

    private fun stubLocation() =
        object : MobileLocationSource {
            override fun permission() = PhoneLocationPrecision.PRECISE

            override suspend fun sample(precision: PhoneLocationPrecision): MobilePlace? = null
        }

    private fun stubCalendarBackend(
        calendarsProvider: () -> List<MobileCalendarInfo>,
        writesTo: MutableList<String>,
    ) = object : CalendarProviderBackend {
        override fun hasReadPermission() = true

        override fun hasWritePermission() = true

        override fun listCalendars(includeReadOnly: Boolean) = calendarsProvider()

        override fun queryEvents(
            calendarIds: Set<String>,
            start: Instant,
            end: Instant,
            zone: ZoneId,
        ) = emptyList<MobileCalendarEventRecord>()

        override fun getEventById(eventId: String): MobileCalendarEventRecord? = null

        override fun createEvent(input: MobileCalendarCreateInput): MobileCalendarEventRecord {
            val calId = input.calendarId ?: "missing"
            writesTo.add(calId)
            return MobileCalendarEventRecord("evt-${writesTo.size}", calId, input.title, input.start, input.end)
        }

        override fun updateEvent(input: MobileCalendarUpdateInput): MobileCalendarEventRecord = error("unused")

        override fun deleteEvent(eventId: String): Boolean = error("unused")
    }

    private fun stubPhoneLock(unlocked: () -> Boolean = { true }) =
        object : PhoneLock {
            override fun unlocked(): Boolean = unlocked()

            override fun observe(onLock: () -> Unit): AutoCloseable = AutoCloseable {}
        }

    private fun echoResultDispatcher(
        reqById: Map<String, MobileClaimedRequest>,
        postStatuses: MutableList<String>,
    ): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val reqId =
                    request.requestUrl
                        ?.encodedPath
                        .orEmpty()
                        .substringAfterLast("/")
                val orig = reqById[reqId] ?: return MockResponse().setResponseCode(404)
                val body = JSONObject(request.body.readUtf8())
                val res = body.getJSONObject("result")
                postStatuses.add(res.getString("status"))
                val rec =
                    JSONObject()
                        .put("id", orig.id)
                        .put("profile", orig.profile)
                        .put("device_id", orig.deviceId)
                        .put("operation", orig.operation)
                        .put("arguments", orig.arguments)
                        .put("status", res.getString("status"))
                        .put("created_at", orig.createdAt)
                        .put("expires_at", orig.expiresAt)
                        .put("result", res)
                return MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody(rec.toString())
            }
        }

    private fun reminderReq(
        id: String,
        lease: String,
        nowMs: Long,
        operation: String = "reminders.create",
        title: String = "合成提醒",
    ) = MobileClaimedRequest(
        id = id,
        profile = "rose",
        deviceId = binding.id,
        operation = operation,
        arguments =
            if (operation == "reminders.create") {
                JSONObject().put("title", title)
            } else {
                JSONObject()
            },
        status = "running",
        createdAt = nowMs / 1000.0,
        expiresAt = nowMs / 1000.0 + 300.0,
        lease = lease,
        claimedAt = nowMs / 1000.0,
    )

    private fun jsonResponse(
        body: String,
        code: Int = 200,
    ) = MockResponse()
        .setResponseCode(code)
        .addHeader("Content-Type", "application/json")
        .setBody(body)

    @Test
    fun batch1043TemporaryOwnershipDistinguishesActiveHolderProcessDeathAndClearTemporary() {
        val prefs = InMemoryPrefs()
        val reg = MobileRegistration(prefs, "rose", previous = false)
        val holderA = "holder-${UUID.randomUUID()}"
        val holderB = "holder-${UUID.randomUUID()}"

        reg.prepare(binding.id, withdrawing = false)
        reg.temporary(binding.id, holderA)

        // Held temporary owner is NOT treated as pending withdrawal; unrelated holder & cold start ARE blocked.
        assertTrue(reg.withdrawalPending)
        assertTrue(reg.isHeldByTemporaryOwner(holderA))
        assertFalse(reg.isHeldByTemporaryOwner(holderB))
        assertFalse(reg.isWithdrawalPendingForHolder(holderA))
        assertTrue(reg.isWithdrawalPendingForHolder(holderB))
        assertTrue(reg.isWithdrawalPendingForHolder(null))
        assertFalse(reg.temporaryCleanupPending)
        assertFalse(reg.permanentWithdrawalPending)

        // Explicit release simulates stopping or process death: becomes temporaryCleanupPending without permanent withdrawal.
        MobileRegistration.releaseTemporaryOwnerByToken(holderA)
        assertTrue(reg.temporaryCleanupPending)
        assertFalse(reg.permanentWithdrawalPending)
        assertTrue(reg.isWithdrawalPendingForHolder(holderA))

        // Pending receipt keeps deviceId across clearTemporary so verifyPending() still works; dismissing clears orphan deviceId.
        prefs.edit().putString("current:rose:pending", "req-1:a:b:c").commit()
        reg.clearTemporary(binding.id)
        assertFalse(reg.withdrawalPending)
        assertFalse(reg.withdrawn)
        assertFalse(reg.registered)
        assertEquals(binding.id, reg.deviceId)
        assertEquals(listOf("req-1"), reg.acknowledgeUnverifiedReceipts())
        assertNull(reg.deviceId)

        // Fresh temporary use is permitted again after clearTemporary (never permanently withdrawn).
        reg.prepare(binding.id, withdrawing = false)
        reg.temporary(binding.id, holderB)
        assertFalse(reg.isWithdrawalPendingForHolder(holderB))
        reg.clearTemporary(binding.id)
        assertNull(reg.deviceId)
        assertFalse(reg.withdrawn)
    }

    @Test
    fun batch1055PermanentWithdrawalVsTemporaryCleanupStatesStayIsolated() {
        val prefs = InMemoryPrefs()
        val reg = MobileRegistration(prefs, "rose", previous = false)
        val holder = "holder-1055"

        // Temporary cleanup pending is NOT permanent withdrawal pending.
        reg.prepare(binding.id, withdrawing = false)
        reg.temporary(binding.id, holder)
        reg.releaseTemporaryOwner(holder)
        assertTrue(reg.temporaryCleanupPending)
        assertFalse(reg.permanentWithdrawalPending)
        assertTrue(reg.withdrawalPending)

        // Permanent withdrawal pending IS permanentWithdrawalPending and NOT temporaryCleanupPending.
        reg.prepare(binding.id, withdrawing = true)
        assertFalse(reg.temporaryCleanupPending)
        assertTrue(reg.permanentWithdrawalPending)
        assertTrue(reg.withdrawalPending)
        assertTrue(runCatching { reg.clearTemporary(binding.id) }.isFailure)
        reg.acknowledge(binding.id, withdrawn = true)
        assertTrue(reg.withdrawn)
        assertFalse(reg.permanentWithdrawalPending)
        assertFalse(reg.temporaryCleanupPending)
    }

    @Test
    fun batch1046PauseFencesQueuedRequestAcrossLeaseRotationWhileNewRequestExecutesOnceAndUnpausedStaleLeaseIsBlocked() =
        runBlocking {
            withTimeout(5_000L) {
                MobileConnectorBackgroundRegistry.clearBinding(clearPersisted = false)
                val now = AtomicLong(System.currentTimeMillis())
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now.get() }
                val coord = MobileExecutionCoordinator(store) { now.get() }
                val remindersStore = InMemoryMobileRemindersStore()
                val remindersExecutor = MobileRemindersExecutor(remindersStore)
                // Persistent background capability B (contacts read) + foreground-only auto reminders.create
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "contacts-bg",
                        subject = subject,
                        capability = MobileCapability.CONTACTS,
                        allowedOperations = setOf(MobileOperationType.READ),
                        dataScope = MobileDataScope(contactFields = setOf("phone")),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = true,
                        allowScreenLocked = false,
                        createdAtWallMs = now.get(),
                    ),
                )
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "rem-fg-auto",
                        subject = subject,
                        capability = MobileCapability.REMINDERS,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allReminders = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        allowScreenLocked = false,
                        createdAtWallMs = now.get(),
                    ),
                )
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(stubCalendarBackend({ emptyList() }, mutableListOf())),
                        remindersExecutor = remindersExecutor,
                        contactsExecutor = MobileContactsExecutor(stubContacts()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                        locationSource = stubLocation(),
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        clockWallMs = { now.get() },
                    )
                val lease1 = "1".repeat(32)
                val lease2 = "2".repeat(32)
                val leaseS = "s".repeat(32)
                val reqR1 = reminderReq("req_r", lease1, now.get(), title = "旧 R")
                val executedIds = mutableListOf<String>()
                val fakeTransport =
                    object : ConnectorBackgroundTransport {
                        var nextBatch: List<MobileClaimedRequest> = listOf(reqR1)

                        override fun resetRegistrationCache() = Unit

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> = nextBatch

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            executedIds.add("${request.id}:${request.lease}")
                            return ConnectorBackgroundExecResult.Completed
                        }
                    }
                val bgBinding =
                    ConnectorBackgroundBinding(
                        subject = subject,
                        deviceId = binding.id,
                        store = store,
                        coordinator = coord,
                        phoneLock = stubPhoneLock(),
                        transport = fakeTransport,
                        onAuthExpired = {},
                        sessionEpochProvider = { store.sessionEpochFor(subject) },
                    )
                try {
                    MobileConnectorBackgroundRegistry.attachBinding(bgBinding)
                    val runtime = ConnectorBackgroundRuntime(bgBinding, this, clockWallMs = { now.get() })
                    // t0: background claims fg-only auto reminders.create R(L1) -> queued into foreground handoff.
                    assertEquals(0, runtime.pollOnce())
                    // +5s: explicit stop/pause clears handoff AND writes persistent revoked fence for R.
                    now.addAndGet(5_000L)
                    MobileConnectorBackgroundRegistry.stopActiveRuntime(now.get())
                    assertTrue(coord.isRequestRevoked(subject, "req_r", now.get()))

                    // +36s: resume returns R with rotated lease L2 (original arguments/createdAt/expiresAt kept) AND brand-new S.
                    now.addAndGet(31_000L)
                    val reqR2 = reqR1.copy(lease = lease2, claimedAt = now.get() / 1_000.0)
                    val reqS = reminderReq("req_s", leaseS, now.get(), title = "全新 S")
                    coord.registerClaimedLease(subject, reqR2.id, reqR2.lease, now.get())
                    coord.registerClaimedLease(subject, reqS.id, reqS.lease, now.get())
                    withDashboardTestApi { server, api ->
                        val client = api.mobileConnector("rose")
                        val postStatuses = mutableListOf<String>()
                        val reqById = mapOf(reqR2.id to reqR2, reqS.id to reqS)
                        server.dispatcher = echoResultDispatcher(reqById, postStatuses)
                        val receipts = MobileReceiptLog(InMemoryPrefs(), "rose")
                        val effects = MobileEffectLedger(fakeContext(), testScope, "rose")
                        val access = PhoneProfileAccess()
                        val remaining = linkedSetOf(reqR2.id, reqS.id)
                        for (item in listOf(reqR2, reqS)) {
                            if (shouldSkipForegroundClaimedRequest(coord, subject, item, now.get())) {
                                remaining.remove(item.id)
                                continue
                            }
                            val step =
                                executeUnifiedForegroundV2Request(
                                    context = fakeContext(),
                                    claimed = item,
                                    task = item.toMobileTask(),
                                    client = client,
                                    binding = binding,
                                    receipts = receipts,
                                    effects = effects,
                                    dispatcher = dispatcher,
                                    profile = "rose",
                                    access = access,
                                    hasActions = true,
                                    hasCalendar = false,
                                    hasLocation = false,
                                    hasActiveSessionCap = false,
                                    explicitForegroundCalendarId = null,
                                    screenUnlocked = true,
                                    liveBindingActive = { true },
                                    retainAuthority = {},
                                    readAuthority = { null },
                                    checkAccess = {},
                                    checkProfile = {},
                                    verifyRemote = {},
                                    deliveryForPayload = { null },
                                    beforeDeliverFor = { {} },
                                    confirmForegroundAction = null,
                                    confirmForegroundActionChoice = null,
                                    actionStatus = {},
                                    rawStatus = {},
                                    remainingBatchIds = remaining,
                                    clockWallMs = { now.get() },
                                )
                            assertEquals(ForegroundV2DispatchStep.CONTINUE, step)
                        }
                        assertEquals(listOf("succeeded"), postStatuses)
                    }
                    assertEquals(1, remindersStore.allItems().size)
                    assertEquals("全新 S", remindersStore.allItems().single().title)
                    assertTrue(executedIds.isEmpty())

                    // Wake pass also skips fenced R without re-enqueuing into handoff.
                    fakeTransport.nextBatch = listOf(reqR2)
                    MobileConnectorBackgroundRegistry.attachBinding(bgBinding)
                    val wakeRes =
                        MobileConnectorWakeHandler.executeWakePass(
                            payload = ConnectorWakePayload(deviceId = binding.id, profile = "rose"),
                            binding = bgBinding,
                            clockWallMs = { now.get() },
                        )
                    assertTrue(wakeRes is ConnectorWakeRunResult.Processed)
                    assertTrue(MobileConnectorBackgroundRegistry.drainForegroundHandoff(subject, now.get()).isEmpty())

                    // Unpaused lease rotation on a fresh ID: L1 must not execute or deliver once L2 is registered.
                    val rot1 = reminderReq("req_rot", "a".repeat(32), now.get(), title = "旋转 L1")
                    val rot2 = reminderReq("req_rot", "b".repeat(32), now.get(), title = "旋转 L2")
                    coord.registerClaimedLease(subject, rot1.id, rot1.lease, now.get())
                    val staleQueued =
                        MobileConnectorBackgroundRegistry.enqueueForegroundHandoff(subject, rot1, store.sessionEpochFor(subject))
                    assertNull(staleQueued)
                    coord.registerClaimedLease(subject, rot2.id, rot2.lease, now.get())
                    // Stale L1 is filtered by drainForegroundHandoff and rejected by executeWithDecision.
                    val drainedAfterRotate =
                        MobileConnectorBackgroundRegistry.drainForegroundHandoff(
                            subject = subject,
                            nowWallMs = now.get(),
                            isLeaseCurrent = { req -> coord.isCurrentLease(subject, req.id, req.lease) },
                        )
                    assertTrue(drainedAfterRotate.isEmpty())
                    val staleOut = dispatcher.executeWithDecision(rot1, screenUnlocked = true, inForeground = true)
                    assertEquals(MobileDispatchOutcome.Revoked, staleOut)
                    val freshOut = dispatcher.executeWithDecision(rot2, screenUnlocked = true, inForeground = true)
                    assertTrue(freshOut is MobileDispatchOutcome.Executed)
                    assertEquals(2, remindersStore.allItems().size)
                    assertTrue(remindersStore.allItems().any { it.title == "旋转 L2" })
                    assertFalse(remindersStore.allItems().any { it.title == "旋转 L1" })
                    runtime.close()
                } finally {
                    MobileConnectorBackgroundRegistry.clearBinding(clearPersisted = false)
                }
            }
        }

    @Test
    fun batch1070InFlightPauseSkipFencesBothServiceAndWakeWithoutFencingRetryableErrors() =
        runBlocking {
            withTimeout(5_000L) {
                MobileConnectorBackgroundRegistry.clearBinding(clearPersisted = false)
                val now = AtomicLong(System.currentTimeMillis())
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now.get() }
                val coord = MobileExecutionCoordinator(store) { now.get() }
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "rem-bg-1070",
                        subject = subject,
                        capability = MobileCapability.REMINDERS,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allReminders = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = true,
                        allowScreenLocked = false,
                        createdAtWallMs = now.get(),
                    ),
                )
                val reqSvc = reminderReq("req_svc_1070", "1".repeat(32), now.get(), title = "服务暂停跳过")
                val svcTransport =
                    object : ConnectorBackgroundTransport {
                        override fun resetRegistrationCache() = Unit

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> = listOf(reqSvc)

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            store.bumpSessionEpoch(subject)
                            return ConnectorBackgroundExecResult.SkippedIneligible
                        }
                    }
                val svcBinding =
                    ConnectorBackgroundBinding(
                        subject = subject,
                        deviceId = binding.id,
                        store = store,
                        coordinator = coord,
                        phoneLock = stubPhoneLock(),
                        transport = svcTransport,
                        onAuthExpired = {},
                        sessionEpochProvider = { store.sessionEpochFor(subject) },
                    )
                val runtime = ConnectorBackgroundRuntime(svcBinding, this, clockWallMs = { now.get() })
                runtime.pollOnce()
                assertTrue(coord.isRequestRevoked(subject, "req_svc_1070", now.get()))
                runtime.close()

                // Wake pass: pause mid-item fences BOTH the paused item and remaining batch items.
                val reqW1 = reminderReq("req_w1_1070", "2".repeat(32), now.get(), title = "W1")
                val reqW2 = reminderReq("req_w2_1070", "3".repeat(32), now.get(), title = "W2")
                val wakePauseTransport =
                    object : ConnectorBackgroundTransport {
                        override fun resetRegistrationCache() = Unit

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> = listOf(reqW1, reqW2)

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            store.bumpSessionEpoch(subject)
                            return ConnectorBackgroundExecResult.SkippedIneligible
                        }
                    }
                val wakePauseBinding = svcBinding.copy(transport = wakePauseTransport)
                MobileConnectorWakeHandler.executeWakePass(
                    payload = ConnectorWakePayload(deviceId = binding.id, profile = "rose"),
                    binding = wakePauseBinding,
                    clockWallMs = { now.get() },
                )
                assertTrue(coord.isRequestRevoked(subject, "req_w1_1070", now.get()))
                assertTrue(coord.isRequestRevoked(subject, "req_w2_1070", now.get()))

                // Normal retryable IOException WITHOUT pause must NOT fence the request ID.
                val reqRetry = reminderReq("req_retry_1070", "4".repeat(32), now.get(), title = "重试")
                val retryTransport =
                    object : ConnectorBackgroundTransport {
                        override fun resetRegistrationCache() = Unit

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> = listOf(reqRetry)

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult = throw java.io.IOException("transient")
                    }
                val wakeRetry =
                    MobileConnectorWakeHandler.executeWakePass(
                        payload = ConnectorWakePayload(deviceId = binding.id, profile = "rose"),
                        binding = svcBinding.copy(transport = retryTransport),
                        clockWallMs = { now.get() },
                    )
                assertTrue(wakeRetry is ConnectorWakeRunResult.RetryableFailure)
                assertFalse(coord.isRequestRevoked(subject, "req_retry_1070", now.get()))

                // Superseded lease returning SkippedRevoked while active must NOT fence the whole ID (#1074).
                val reqSup1 = reminderReq("req_sup_1074", "a".repeat(32), now.get(), title = "旧租约")
                val supTransport =
                    object : ConnectorBackgroundTransport {
                        override fun resetRegistrationCache() = Unit

                        override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                        override suspend fun claimPending(): List<MobileClaimedRequest> = listOf(reqSup1)

                        override suspend fun executeAndSubmit(
                            request: MobileClaimedRequest,
                            screenUnlocked: Boolean,
                        ): ConnectorBackgroundExecResult {
                            coord.registerClaimedLease(subject, request.id, "b".repeat(32), now.get())
                            return ConnectorBackgroundExecResult.SkippedRevoked
                        }
                    }
                val supRuntime =
                    ConnectorBackgroundRuntime(
                        binding = svcBinding.copy(transport = supTransport),
                        scope = this,
                        clockWallMs = { now.get() },
                    )
                supRuntime.pollOnce()
                assertFalse(coord.isRequestRevoked(subject, "req_sup_1074", now.get()))
                supRuntime.close()
                MobileConnectorWakeHandler.executeWakePass(
                    payload = ConnectorWakePayload(deviceId = binding.id, profile = "rose"),
                    binding = svcBinding.copy(transport = supTransport),
                    clockWallMs = { now.get() },
                )
                assertFalse(coord.isRequestRevoked(subject, "req_sup_1074", now.get()))
            }
        }

    @Test
    fun batch1053ExplicitDenyBlocksSessionCapAndMidConfirmRevocationWithZeroWritesWhileNeverGrantedStillWorks() =
        runBlocking {
            withTimeout(5_000L) {
                val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                val writesTo = mutableListOf<String>()
                val calA = MobileCalendarInfo("1", 1L, "主日历", "", "LOCAL", writable = true, primary = true)
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                val coord = MobileExecutionCoordinator(store) { now }
                val remindersStore = InMemoryMobileRemindersStore()
                val dispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(stubCalendarBackend({ listOf(calA) }, writesTo)),
                        remindersExecutor = MobileRemindersExecutor(remindersStore),
                        contactsExecutor = MobileContactsExecutor(stubContacts()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                        locationSource = stubLocation(),
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { setOf("1") },
                        clockWallMs = { now },
                    )

                // 1. Explicit DENY on CALENDAR & REMINDERS blocks even an active temporary session cap and preserves DENY.
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "deny-cal",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = MobileOperationType.entries.toSet(),
                        dataScope = MobileDataScope(allCalendars = true),
                        confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                        duration = MobileGrantDuration.DENY,
                        createdAtWallMs = now,
                    ),
                )
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "deny-rem",
                        subject = subject,
                        capability = MobileCapability.REMINDERS,
                        allowedOperations = MobileOperationType.entries.toSet(),
                        dataScope = MobileDataScope(allReminders = true),
                        confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                        duration = MobileGrantDuration.DENY,
                        createdAtWallMs = now,
                    ),
                )
                assertTrue(isCapabilityExplicitlyDenied(store, subject, MobileCapability.CALENDAR, now))
                assertTrue(isCapabilityExplicitlyDenied(store, subject, MobileCapability.REMINDERS, now))
                val cap =
                    store.activateSessionScopeCap(
                        subject,
                        MobileSessionScopeCap(
                            allowedOperations = setOf("calendar.create", "reminders.create"),
                            allowedCapabilities = setOf(MobileCapability.CALENDAR, MobileCapability.REMINDERS),
                            allowedCalendarIds = setOf("1"),
                            requirePerActionConfirmation = true,
                        ),
                    )
                val calReq =
                    MobileClaimedRequest(
                        id = "deny-cal-1",
                        profile = "rose",
                        deviceId = binding.id,
                        operation = "calendar.create",
                        arguments =
                            JSONObject()
                                .put("title", "被拒绝日程")
                                .put("start", "2026-12-30T10:00:00Z")
                                .put("end", "2026-12-30T11:00:00Z"),
                        status = "running",
                        createdAt = now / 1000.0,
                        expiresAt = now / 1000.0 + 35.0,
                        lease = "d".repeat(32),
                        claimedAt = now / 1000.0,
                    )
                val calDenied = dispatcher.executeWithDecision(calReq, screenUnlocked = true, inForeground = true)
                assertTrue(calDenied is MobileDispatchOutcome.Denied)
                val remDenied =
                    dispatcher.executeWithDecision(
                        reminderReq("deny-rem-1", "e".repeat(32), now),
                        screenUnlocked = true,
                        inForeground = true,
                    )
                assertTrue(remDenied is MobileDispatchOutcome.Denied)
                assertTrue(writesTo.isEmpty())
                assertTrue(remindersStore.allItems().isEmpty())
                assertTrue(isCapabilityExplicitlyDenied(store, subject, MobileCapability.CALENDAR, now))
                store.clearSessionScopeCap(subject, cap.generation)

                // 2. Never-granted / read-only-granted paired Bot is NOT explicitly denied and allows temporary session cap with confirm.
                store.revokeSubject(subject, now)
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "cal-ro",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.READ),
                        dataScope = MobileDataScope(allCalendars = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        createdAtWallMs = now,
                    ),
                )
                assertFalse(isCapabilityExplicitlyDenied(store, subject, MobileCapability.CALENDAR, now))
                val tempCap =
                    store.activateSessionScopeCap(
                        subject,
                        MobileSessionScopeCap(
                            allowedOperations = setOf("calendar.create"),
                            allowedCapabilities = setOf(MobileCapability.CALENDAR),
                            allowedCalendarIds = setOf("1"),
                            requirePerActionConfirmation = true,
                        ),
                    )
                val tempOkNeeds =
                    dispatcher.executeWithDecision(
                        calReq.copy(id = "allow-temp-ok", lease = "1".repeat(32)),
                        screenUnlocked = true,
                        inForeground = true,
                    ) as MobileDispatchOutcome.NeedsConfirmation
                val tempOkOut =
                    dispatcher.executeConfirmedForegroundOutcome(
                        request = calReq.copy(id = "allow-temp-ok", lease = "1".repeat(32)),
                        accessRequest = tempOkNeeds.accessRequest,
                        grant = tempOkNeeds.decision.grant,
                        confirmedPlan = tempOkNeeds.confirmedPlan,
                    )
                assertTrue(tempOkOut is MobileDispatchOutcome.Executed)
                assertEquals(listOf("1"), writesTo)

                val tempNeeds =
                    dispatcher.executeWithDecision(
                        calReq.copy(id = "allow-temp-1", lease = "2".repeat(32)),
                        screenUnlocked = true,
                        inForeground = true,
                    ) as MobileDispatchOutcome.NeedsConfirmation

                // 3. Mid-confirmation explicit DENY refuses confirmed execution with 0 additional writes.
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "mid-deny",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = MobileOperationType.entries.toSet(),
                        dataScope = MobileDataScope(allCalendars = true),
                        confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                        duration = MobileGrantDuration.DENY,
                        createdAtWallMs = now,
                    ),
                )
                val midOut =
                    dispatcher.executeConfirmedForegroundOutcome(
                        request = calReq.copy(id = "allow-temp-1", lease = "2".repeat(32)),
                        accessRequest = tempNeeds.accessRequest,
                        grant = tempNeeds.decision.grant,
                        confirmedPlan = tempNeeds.confirmedPlan,
                    )
                assertTrue(midOut is MobileDispatchOutcome.Denied)
                assertEquals(listOf("1"), writesTo)
                store.clearSessionScopeCap(subject, tempCap.generation)
                Unit
            }
        }

    @Test
    fun batch1061MalformedProtocolV2ResponsesNormalizeWithoutCrashingAndAllowCleanRecovery() =
        runBlocking {
            withTimeout(5_000L) {
                withDashboardTestApi { server, api ->
                    val v2 = api.mobileConnectorV2("rose")
                    // Missing "requests", wrong type, old format, JSON array
                    val badBodies =
                        listOf(
                            "{}",
                            """{"requests":"bad"}""",
                            """{"tasks":[]}""",
                            "[]",
                        )
                    for (body in badBodies) {
                        server.enqueue(jsonResponse(body))
                        val err = runCatching { v2.claimPending(binding) }.exceptionOrNull()
                        assertTrue("Expected malformed for $body, got $err", err is MobileConnectorMalformedResponseException)
                        assertEquals(MobilePollFailureKind.Terminal, classifyMobilePollFailure(err!!))
                        assertEquals(SharingAvailability.Incompatible, sharingAvailabilityFailure(err as Exception))
                    }
                    // Explicit empty batch still parses cleanly.
                    server.enqueue(jsonResponse("""{"requests":[]}"""))
                    assertTrue(v2.claimPending(binding).isEmpty())

                    // CancellationException is NOT swallowed by parseConnectorProtocolResponse.
                    val cancel =
                        runCatching {
                            parseConnectorProtocolResponse<Unit>("test") { throw CancellationException("stop") }
                        }.exceptionOrNull()
                    assertTrue(cancel is CancellationException)

                    // Background runtime stops cleanly on malformed response without crashing scope.
                    val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                    val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                    val coord = MobileExecutionCoordinator(store) { now }
                    store.upsert(
                        MobileCapabilityGrant(
                            grantId = "bg-ok",
                            subject = subject,
                            capability = MobileCapability.CONTACTS,
                            allowedOperations = setOf(MobileOperationType.READ),
                            dataScope = MobileDataScope(contactFields = setOf("phone")),
                            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                            allowBackground = true,
                            createdAtWallMs = now,
                        ),
                    )
                    val badTransport =
                        object : ConnectorBackgroundTransport {
                            override fun resetRegistrationCache() = Unit

                            override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                            override suspend fun claimPending(): List<MobileClaimedRequest> =
                                throw MobileConnectorMalformedResponseException("missing requests")

                            override suspend fun executeAndSubmit(
                                request: MobileClaimedRequest,
                                screenUnlocked: Boolean,
                            ) = error("must not execute")
                        }
                    val bgBinding =
                        ConnectorBackgroundBinding(
                            subject = subject,
                            deviceId = binding.id,
                            store = store,
                            coordinator = coord,
                            phoneLock = stubPhoneLock(),
                            transport = badTransport,
                            onAuthExpired = {},
                        )
                    val stoppedRef = AtomicInteger(0)
                    val runtime =
                        ConnectorBackgroundRuntime(
                            binding = bgBinding,
                            scope = this,
                            onShouldStopSelf = { stoppedRef.incrementAndGet() },
                        )
                    assertEquals(0, runtime.pollOnce())
                    assertEquals(1, stoppedRef.get())

                    val wakeResult =
                        MobileConnectorWakeHandler.executeWakePass(
                            payload = ConnectorWakePayload(deviceId = binding.id, profile = "rose"),
                            binding = bgBinding,
                            clockWallMs = { now },
                        )
                    assertTrue(wakeResult is ConnectorWakeRunResult.TerminalProtocolFailure)
                }
            }
        }

    @Test
    fun batch1062AutoAlarmPreservesFirstParseAcrossMinuteAndAutoCalendarPinsFirstWritableSet() =
        runBlocking {
            withTimeout(5_000L) {
                val zone = ZoneId.systemDefault()
                val monBefore =
                    LocalDate
                        .of(2026, 12, 28)
                        .atTime(LocalTime.of(19, 59, 59))
                        .atZone(zone)
                        .toInstant()
                        .toEpochMilli()
                val monAfter =
                    LocalDate
                        .of(2026, 12, 28)
                        .atTime(LocalTime.of(20, 0, 1))
                        .atZone(zone)
                        .toInstant()
                        .toEpochMilli()
                val clock = AtomicLong(monBefore)
                val createdAlarms = mutableListOf<MobileAction.Alarm>()
                val createdTimers = mutableListOf<MobileAction.Timer>()
                val alarmHandler =
                    object : MobileAlarmRequestHandler {
                        override fun permitted() = true

                        override fun listAlarms() = JSONObject().put("alarms", JSONArray())

                        override fun createAlarm(action: MobileAction.Alarm): JSONObject {
                            // Simulate clock crossing 20:00:00 between policy parse and executor call.
                            createdAlarms.add(action)
                            return JSONObject().put("id", "a-${createdAlarms.size}")
                        }

                        override fun startTimer(action: MobileAction.Timer): JSONObject {
                            createdTimers.add(action)
                            return JSONObject().put("id", "t-${createdTimers.size}").put("duration_seconds", action.seconds)
                        }

                        override fun cancelAlarm(id: String) = JSONObject().put("id", id).put("cancelled", false)
                    }
                val store = MobileGrantStore(InMemoryMobileGrantStorage()) { clock.get() }
                val coord = MobileExecutionCoordinator(store) { clock.get() }
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "auto-alarms",
                        subject = subject,
                        capability = MobileCapability.REMINDERS,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allReminders = true, allowRecurringReminders = true),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = true,
                        createdAtWallMs = monBefore,
                    ),
                )
                val singleReq =
                    MobileClaimedRequest(
                        id = "auto-alarm-1",
                        profile = "rose",
                        deviceId = binding.id,
                        operation = "alarms.create",
                        arguments = JSONObject().put("time", "20:00").put("label", "单次"),
                        status = "running",
                        createdAt = monBefore / 1000.0,
                        expiresAt = monBefore / 1000.0 + 35.0,
                        lease = "1".repeat(32),
                        claimedAt = monBefore / 1000.0,
                    )
                val recurReq =
                    MobileClaimedRequest(
                        id = "auto-alarm-rec",
                        profile = "rose",
                        deviceId = binding.id,
                        operation = "alarms.create",
                        arguments =
                            JSONObject()
                                .put("time", "20:00")
                                .put("label", "周期")
                                .put("weekdays", JSONArray(listOf("monday", "wednesday", "friday"))),
                        status = "running",
                        createdAt = monBefore / 1000.0,
                        expiresAt = monBefore / 1000.0 + 35.0,
                        lease = "2".repeat(32),
                        claimedAt = monBefore / 1000.0,
                    )
                val timerReq =
                    MobileClaimedRequest(
                        id = "auto-timer-1",
                        profile = "rose",
                        deviceId = binding.id,
                        operation = "timers.start",
                        arguments = JSONObject().put("duration_seconds", 120).put("label", "泡茶"),
                        status = "running",
                        createdAt = monBefore / 1000.0,
                        expiresAt = monBefore / 1000.0 + 35.0,
                        lease = "3".repeat(32),
                        claimedAt = monBefore / 1000.0,
                    )

                // Dispatcher whose clock advances past 20:00 right before executor execution.
                val calA = MobileCalendarInfo("1", 1L, "A", "a@example.com", "com.google", writable = true, primary = false)
                val calB = MobileCalendarInfo("2", 2L, "B", "b@example.com", "com.google", writable = true, primary = false)
                val listCalls = AtomicInteger(0)
                val calWrites = mutableListOf<String>()
                val dynamicCalBackend =
                    stubCalendarBackend(
                        calendarsProvider = {
                            if (listCalls.incrementAndGet() == 1) listOf(calA) else listOf(calB)
                        },
                        writesTo = calWrites,
                    )
                val crossingDispatcher =
                    MobileBackgroundRequestDispatcher(
                        subject = subject,
                        store = store,
                        coordinator = coord,
                        calendarExecutor = MobileCalendarExecutor(dynamicCalBackend),
                        remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                        contactsExecutor = MobileContactsExecutor(stubContacts()),
                        healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                        locationSource = stubLocation(),
                        calendarReadPermitted = { true },
                        calendarWritePermitted = { true },
                        contactsReadPermitted = { true },
                        availableCalendarIds = { setOf("1", "2") },
                        clockWallMs = {
                            val current = clock.get()
                            if (current == monBefore) {
                                clock.set(monAfter)
                            }
                            current
                        },
                        alarmHandler = alarmHandler,
                    )
                // Foreground & background: past-due single-shot and recurring Mon/Wed/Fri refuse with 0 writes.
                val fgSingle = crossingDispatcher.executeWithDecision(singleReq, screenUnlocked = true, inForeground = true)
                assertTrue(fgSingle is MobileDispatchOutcome.Executed)
                assertEquals("unavailable", (fgSingle as MobileDispatchOutcome.Executed).payload.status)

                clock.set(monBefore)
                val bgRecur = crossingDispatcher.executeWithDecision(recurReq, screenUnlocked = true, inForeground = false)
                assertTrue(bgRecur is MobileDispatchOutcome.Executed)
                assertEquals("unavailable", (bgRecur as MobileDispatchOutcome.Executed).payload.status)
                assertTrue(createdAlarms.isEmpty())

                // First-parse strictly AFTER 20:00 rolls to Tuesday 20:00 cleanly.
                clock.set(monAfter)
                val rolledOut =
                    crossingDispatcher.executeWithDecision(
                        singleReq.copy(id = "auto-alarm-roll", lease = "4".repeat(32)),
                        screenUnlocked = true,
                        inForeground = true,
                    )
                assertTrue(rolledOut is MobileDispatchOutcome.Executed)
                assertEquals("succeeded", (rolledOut as MobileDispatchOutcome.Executed).payload.status)
                assertEquals(1, createdAlarms.size)
                assertEquals(
                    LocalDateTime.of(2026, 12, 29, 20, 0).atZone(zone).toInstant(),
                    createdAlarms.single().whenDue,
                )

                // Timer preserves full duration.
                clock.set(monBefore)
                val timerOut = crossingDispatcher.executeWithDecision(timerReq, screenUnlocked = true, inForeground = true)
                assertTrue(timerOut is MobileDispatchOutcome.Executed)
                assertEquals(120L, createdTimers.single().seconds)

                // Auto calendar A+B (allCalendars=false), listCalendars flips A-only -> B-only between policy & preflight -> 0 writes!
                clock.set(monBefore)
                store.upsert(
                    MobileCapabilityGrant(
                        grantId = "auto-cal-ab",
                        subject = subject,
                        capability = MobileCapability.CALENDAR,
                        allowedOperations = setOf(MobileOperationType.CREATE),
                        dataScope = MobileDataScope(allCalendars = false, calendarIds = setOf("1", "2")),
                        confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
                        duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                        allowBackground = false,
                        createdAtWallMs = monBefore,
                    ),
                )
                listCalls.set(0)
                val calReqAb =
                    MobileClaimedRequest(
                        id = "auto-cal-flip",
                        profile = "rose",
                        deviceId = binding.id,
                        operation = "calendar.create",
                        arguments =
                            JSONObject()
                                .put("title", "翻转测试")
                                .put("start", "2026-12-30T10:00:00Z")
                                .put("end", "2026-12-30T11:00:00Z"),
                        status = "running",
                        createdAt = monBefore / 1000.0,
                        expiresAt = monBefore / 1000.0 + 35.0,
                        lease = "5".repeat(32),
                        claimedAt = monBefore / 1000.0,
                    )
                val flipOut = crossingDispatcher.executeWithDecision(calReqAb, screenUnlocked = true, inForeground = true)
                assertTrue(flipOut is MobileDispatchOutcome.Denied)
                assertEquals("unavailable", (flipOut as MobileDispatchOutcome.Denied).payload.status)
                assertTrue(calWrites.isEmpty())
            }
        }

    @Test
    fun batch1063SingleOriginalAmbiguousRequestManualSwitchToBWritesOnlyBOnce() =
        runBlocking {
            withTimeout(5_000L) {
                withDashboardTestApi { server, api ->
                    val client = api.mobileConnector("rose")
                    val now = Instant.parse("2026-12-29T10:00:00Z").toEpochMilli()
                    val calA = MobileCalendarInfo("1", 1L, "工作", "", "LOCAL", writable = true, primary = false)
                    val calB = MobileCalendarInfo("2", 2L, "工作", "b@example.com", "com.google", writable = true, primary = false)
                    val writesTo = mutableListOf<String>()
                    val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
                    val coord = MobileExecutionCoordinator(store) { now }
                    store.upsert(
                        MobileCapabilityGrant(
                            grantId = "cal-ask-e2e",
                            subject = subject,
                            capability = MobileCapability.CALENDAR,
                            allowedOperations = setOf(MobileOperationType.CREATE),
                            dataScope = MobileDataScope(allCalendars = true),
                            confirmationMode = MobileConfirmationMode.ALWAYS_ASK,
                            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
                            allowBackground = false,
                            createdAtWallMs = now,
                        ),
                    )
                    val dispatcher =
                        MobileBackgroundRequestDispatcher(
                            subject = subject,
                            store = store,
                            coordinator = coord,
                            calendarExecutor = MobileCalendarExecutor(stubCalendarBackend({ listOf(calA, calB) }, writesTo)),
                            remindersExecutor = MobileRemindersExecutor(InMemoryMobileRemindersStore()),
                            contactsExecutor = MobileContactsExecutor(stubContacts()),
                            healthExecutor = MobileHealthConnectExecutor(stubHealth()),
                            locationSource = stubLocation(),
                            calendarReadPermitted = { true },
                            calendarWritePermitted = { true },
                            contactsReadPermitted = { true },
                            availableCalendarIds = { setOf("1", "2") },
                            clockWallMs = { now },
                        )
                    val req =
                        MobileClaimedRequest(
                            id = "cal-e2e-switch-b",
                            profile = "rose",
                            deviceId = binding.id,
                            operation = "calendar.create",
                            arguments =
                                JSONObject()
                                    .put("title", "同一原请求改选B")
                                    .put("start", "2026-12-30T10:00:00Z")
                                    .put("end", "2026-12-30T11:00:00Z"),
                            status = "running",
                            createdAt = now / 1000.0,
                            expiresAt = now / 1000.0 + 35.0,
                            lease = "f".repeat(32),
                            claimedAt = now / 1000.0,
                        )
                    val postStatuses = mutableListOf<String>()
                    server.dispatcher = echoResultDispatcher(mapOf(req.id to req), postStatuses)
                    var callbacks = 0
                    val step =
                        executeUnifiedForegroundV2Request(
                            context = fakeContext(),
                            claimed = req,
                            task = req.toMobileTask(),
                            client = client,
                            binding = binding,
                            receipts = MobileReceiptLog(InMemoryPrefs(), "rose"),
                            effects = MobileEffectLedger(fakeContext(), testScope, "rose"),
                            dispatcher = dispatcher,
                            profile = "rose",
                            access = PhoneProfileAccess(),
                            hasActions = true,
                            hasCalendar = false,
                            hasLocation = false,
                            hasActiveSessionCap = false,
                            explicitForegroundCalendarId = null,
                            screenUnlocked = true,
                            liveBindingActive = { true },
                            retainAuthority = {},
                            readAuthority = { null },
                            checkAccess = {},
                            checkProfile = {},
                            verifyRemote = {},
                            deliveryForPayload = { null },
                            beforeDeliverFor = { {} },
                            confirmForegroundAction = null,
                            confirmForegroundActionChoice = { _, enriched ->
                                callbacks++
                                val review = requireNotNull(enriched.review)
                                assertEquals(2, review.calendarTargets.size)
                                assertNull(review.preselectedCalendarId)
                                MobileForegroundActionDecision(approved = true, selectedCalendarId = "2")
                            },
                            actionStatus = {},
                            rawStatus = {},
                            remainingBatchIds = linkedSetOf(req.id),
                            clockWallMs = { now },
                        )
                    assertEquals(ForegroundV2DispatchStep.CONTINUE, step)
                    assertEquals(1, callbacks)
                    assertEquals(listOf("2"), writesTo)
                    assertEquals(listOf("succeeded"), postStatuses)
                }
            }
        }
}
