package app.hermes.android

import android.annotation.SuppressLint
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class MobileConnectorBackgroundTest {
    private val subject =
        MobileGrantSubject(
            serverOrigin = "https://hermes.example.com",
            accountIdentity = "acct-1",
            deviceId = "dev_phone_1",
            botProfile = "default",
        )

    private class FakePhoneLock(
        initialUnlocked: Boolean = true,
    ) : PhoneLock {
        @Volatile
        var isUnlocked: Boolean = initialUnlocked
        private val listeners = CopyOnWriteArrayList<() -> Unit>()

        override fun unlocked(): Boolean = isUnlocked

        override fun observe(onLock: () -> Unit): AutoCloseable {
            listeners.add(onLock)
            return AutoCloseable { listeners.remove(onLock) }
        }

        fun lockScreen() {
            isUnlocked = false
            listeners.forEach { it() }
        }
    }

    private class RecordingWorkScheduler : RelayWorkScheduler {
        val periodicCalls = mutableListOf<Triple<String, ExistingPeriodicWorkPolicy, PeriodicWorkRequest>>()
        val oneTimeCalls = mutableListOf<Triple<String, ExistingWorkPolicy, OneTimeWorkRequest>>()
        val cancelled = mutableListOf<String>()

        override fun enqueueUniquePeriodic(
            uniqueWorkName: String,
            policy: ExistingPeriodicWorkPolicy,
            request: PeriodicWorkRequest,
        ) {
            periodicCalls += Triple(uniqueWorkName, policy, request)
        }

        override fun enqueueUniqueOneTime(
            uniqueWorkName: String,
            policy: ExistingWorkPolicy,
            request: OneTimeWorkRequest,
        ) {
            oneTimeCalls += Triple(uniqueWorkName, policy, request)
        }

        override fun cancelUniqueWork(uniqueWorkName: String) {
            cancelled += uniqueWorkName
        }
    }

    private fun grant(
        id: String,
        capability: MobileCapability = MobileCapability.REMINDERS,
        duration: MobileGrantDuration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        allowBackground: Boolean = false,
        allowScreenLocked: Boolean = false,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            grantId = id,
            subject = subject,
            capability = capability,
            allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
            dataScope =
                MobileDataScope(
                    calendarIds = setOf("cal-primary"),
                    allReminders = true,
                    allCalendars = false,
                ),
            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
            duration = duration,
            allowBackground = allowBackground,
            allowScreenLocked = allowScreenLocked,
            createdAtWallMs = 1_000L,
        )

    @Test
    fun backgroundEligibilityStrictlyEnforcesAllowBackgroundAllowScreenLockedAndDeny() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }

        // Foreground-only grant must NOT allow background or screen-locked execution
        store.upsert(grant("fg-only", allowBackground = false, allowScreenLocked = false))
        val fgOnly = evaluateConnectorBackgroundEligibility(store, subject, screenUnlocked = true, nowWallMs = 2_000L)
        assertFalse(fgOnly.canRunInBackground)
        assertFalse(fgOnly.canRunWhileLocked)
        assertFalse(fgOnly.canRunNow)

        // allowBackground=true, allowScreenLocked=false -> allowed unlocked, blocked when locked
        store.upsert(grant("bg-unlocked", allowBackground = true, allowScreenLocked = false))
        val unlockedBg = evaluateConnectorBackgroundEligibility(store, subject, screenUnlocked = true, nowWallMs = 2_000L)
        assertTrue(unlockedBg.canRunInBackground)
        assertFalse(unlockedBg.canRunWhileLocked)
        assertTrue(unlockedBg.canRunNow)
        val lockedBg = evaluateConnectorBackgroundEligibility(store, subject, screenUnlocked = false, nowWallMs = 2_000L)
        assertFalse(lockedBg.canRunNow)

        // allowBackground=true, allowScreenLocked=true -> allowed both unlocked & locked
        store.upsert(grant("bg-locked", allowBackground = true, allowScreenLocked = true))
        val lockedAllowed = evaluateConnectorBackgroundEligibility(store, subject, screenUnlocked = false, nowWallMs = 2_000L)
        assertTrue(lockedAllowed.canRunWhileLocked)
        assertTrue(lockedAllowed.canRunNow)

        // Explicit DENY overrides permitting grant on the same capability
        store.upsert(grant("deny-rem", duration = MobileGrantDuration.DENY, allowBackground = false))
        val denied = evaluateConnectorBackgroundEligibility(store, subject, screenUnlocked = true, nowWallMs = 2_000L)
        assertFalse(denied.canRunNow)
        assertTrue(denied.eligibleCapabilities.isEmpty())
    }

    @Test
    fun runtimeRespectsZeroScopeChurnDefersAdditiveSyncDuringInFlightAndStopsOnRevoke() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            val coordinator = MobileExecutionCoordinator(store) { 2_000L }
            store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true, allowScreenLocked = false))
            val lock = FakePhoneLock(initialUnlocked = true)
            val syncs = CopyOnWriteArrayList<ConnectorWireRegistration>()
            val gate = CompletableDeferred<Unit>()
            val executedIds = CopyOnWriteArrayList<String>()
            val stoppedSelf = AtomicBoolean(false)

            val pendingBatch =
                listOf(
                    MobileClaimedRequest(
                        id = "req-1",
                        profile = "default",
                        deviceId = "dev_phone_1",
                        operation = "reminders.list",
                        arguments = JSONObject(),
                        status = "running",
                        createdAt = 1.0,
                        expiresAt = 300.0,
                        lease = "a".repeat(32),
                    ),
                )
            val claims = AtomicInteger(0)
            val transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) {
                        syncs += registration
                    }

                    override suspend fun claimPending(): List<MobileClaimedRequest> =
                        if (claims.getAndIncrement() == 0) pendingBatch else emptyList()

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult {
                        gate.await()
                        executedIds += request.id
                        return ConnectorBackgroundExecResult.Completed
                    }
                }

            val binding =
                ConnectorBackgroundBinding(
                    subject = subject,
                    deviceId = "dev_phone_1",
                    store = store,
                    coordinator = coordinator,
                    transport = transport,
                    phoneLock = lock,
                )
            val runtime =
                ConnectorBackgroundRuntime(
                    binding = binding,
                    scope = backgroundScope,
                    clockWallMs = { 2_000L },
                    onShouldStopSelf = { stoppedSelf.set(true) },
                )

            // Start polling pass while request is held in flight on `gate`
            val pollJob = launch { runtime.pollOnce() }
            runCurrent()
            assertEquals(1, syncs.size) // Initial sync once
            assertEquals(1, runtime.inFlightCount)

            // Additive expansion while in-flight must DEFER PUT /devices/{id} (no scope churn!)
            store.upsert(grant("bg-cal", MobileCapability.CALENDAR, allowBackground = true, allowScreenLocked = false))
            runtime.handlePolicyOrLockChange(screenUnlocked = true)
            runCurrent()
            assertEquals(1, syncs.size) // Deferred until idle!

            // Unblock in-flight request -> deferred additive sync now flushes cleanly
            gate.complete(Unit)
            pollJob.join()
            assertEquals(listOf("req-1"), executedIds)
            assertEquals(2, syncs.size)
            assertTrue("calendar.read" in syncs[1].grants)

            // Subsequent poll with unchanged wire state must NOT call syncRegistration again
            runtime.pollOnce()
            assertEquals(2, syncs.size)

            // Revoke all grants -> immediate narrowing sync + stopSelf
            coordinator.revokeSubject(subject)
            runtime.handlePolicyOrLockChange(screenUnlocked = true)
            runCurrent()
            assertTrue(stoppedSelf.get())
            assertTrue(syncs.last().grants.isEmpty())
            runtime.close()
        }

    @Test
    fun screenLockStopsExecutionWithoutAllowScreenLockedAndKeepsRunningWhenGranted() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            val coordinator = MobileExecutionCoordinator(store) { 2_000L }
            val lock = FakePhoneLock(initialUnlocked = true)
            val stopCalls = AtomicInteger(0)
            val transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> = emptyList()

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                }
            val binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, transport, lock)

            // Case 1: allowScreenLocked = false -> locking screen stops service immediately
            store.upsert(grant("bg-only", allowBackground = true, allowScreenLocked = false))
            val runtime1 =
                ConnectorBackgroundRuntime(
                    binding = binding,
                    scope = backgroundScope,
                    clockWallMs = { 2_000L },
                    onShouldStopSelf = { stopCalls.incrementAndGet() },
                )
            assertTrue(runtime1.start())
            lock.lockScreen()
            runCurrent()
            assertEquals(1, stopCalls.get())
            assertFalse(runtime1.isRunning)
            runtime1.close()

            // Case 2: allowScreenLocked = true -> locking screen keeps runtime alive
            lock.isUnlocked = true
            store.upsert(grant("bg-locked", allowBackground = true, allowScreenLocked = true))
            val stopCalls2 = AtomicInteger(0)
            val runtime2 =
                ConnectorBackgroundRuntime(
                    binding = binding,
                    scope = backgroundScope,
                    clockWallMs = { 2_000L },
                    onShouldStopSelf = { stopCalls2.incrementAndGet() },
                )
            assertTrue(runtime2.start())
            lock.lockScreen()
            runCurrent()
            assertEquals(0, stopCalls2.get())
            assertTrue(runtime2.isRunning)
            runtime2.close()
        }

    @SuppressLint("RestrictedApi")
    @Test
    fun wakePayloadParsingDispatchAndRevokedRequestFenceWorkFailClosed() =
        runTest {
            // Exact relay/server.py payload
            val parsed = parseConnectorWakePayload(mapOf("hermes_wake" to "1", "device_id" to "dev_phone_1"))
            assertNotNull(parsed)
            assertEquals("dev_phone_1", parsed?.deviceId)
            assertNull(parseConnectorWakePayload(mapOf("hermes_sync" to "1", "device_id" to "dev_phone_1")))
            assertNull(parseConnectorWakePayload(mapOf("hermes_wake" to "1", "device_id" to "../bad")))
            assertNull(parseConnectorWakePayload(mapOf("hermes_wake" to "1", "device_id" to "dev_phone_1", "profile" to "INVALID")))

            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            val coordinator = MobileExecutionCoordinator(store) { 2_000L }
            val lock = FakePhoneLock(initialUnlocked = true)
            val executed = mutableListOf<String>()
            val transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> =
                        listOf(
                            MobileClaimedRequest(
                                id = "revoked-req",
                                profile = "default",
                                deviceId = "dev_phone_1",
                                operation = "reminders.list",
                                arguments = JSONObject(),
                                status = "running",
                                createdAt = 1.0,
                                expiresAt = 200.0,
                                lease = "b".repeat(32),
                            ),
                            MobileClaimedRequest(
                                id = "fresh-req",
                                profile = "default",
                                deviceId = "dev_phone_1",
                                operation = "reminders.list",
                                arguments = JSONObject(),
                                status = "running",
                                createdAt = 2.0,
                                expiresAt = 200.0,
                                lease = "c".repeat(32),
                            ),
                        )

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult {
                        executed += request.id
                        return ConnectorBackgroundExecResult.Completed
                    }
                }
            val binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, transport, lock)
            val scheduler = RecordingWorkScheduler()

            // No background grant -> IgnoredNotEligible, 0 WorkManager jobs enqueued
            val noGrantOutcome =
                MobileConnectorWakeHandler.dispatch(
                    payload = parsed!!,
                    scheduler = scheduler,
                    bindingProvider = { binding },
                    nudgeRunningService = { false },
                    clockWallMs = { 2_000L },
                )
            assertEquals(ConnectorWakeDispatchOutcome.IgnoredNotEligible, noGrantOutcome)
            assertTrue(scheduler.oneTimeCalls.isEmpty())

            // Grant allowBackground -> enqueues expedited WorkManager job
            store.upsert(grant("bg-rem", allowBackground = true, allowScreenLocked = false))
            val mismatchOutcome =
                MobileConnectorWakeHandler.dispatch(
                    payload = ConnectorWakePayload("other_device"),
                    scheduler = scheduler,
                    bindingProvider = { binding },
                    nudgeRunningService = { false },
                    clockWallMs = { 2_000L },
                )
            assertEquals(ConnectorWakeDispatchOutcome.IgnoredDeviceMismatch, mismatchOutcome)

            val enqueued =
                MobileConnectorWakeHandler.dispatch(
                    payload = parsed,
                    scheduler = scheduler,
                    bindingProvider = { binding },
                    nudgeRunningService = { false },
                    clockWallMs = { 2_000L },
                )
            assertEquals(
                ConnectorWakeDispatchOutcome.EnqueuedExpeditedWorker("hermes.connector.wake.dev_phone_1"),
                enqueued,
            )
            assertEquals(1, scheduler.oneTimeCalls.size)
            assertTrue(
                scheduler.oneTimeCalls[0]
                    .third.workSpec.expedited,
            )

            // Revoked request tombstone must NOT be executed when wake worker runs
            store.recordRevokedRequests(subject, listOf("revoked-req"), nowWallMs = 2_000L)
            val runOutcome = MobileConnectorWakeHandler.executeWakePass(parsed, binding, clockWallMs = { 2_000L })
            assertEquals(ConnectorWakeRunResult.Processed(1), runOutcome)
            assertEquals(listOf("fresh-req"), executed)
        }

    @SuppressLint("RestrictedApi")
    @Test
    fun workManagerSyncBuildersSchedulingAndLegacyJobSchedulerCleanupWork() {
        // Verify WorkRequest specs (constraints, backoff, expedited)
        val periodicRelay = buildRelayPeriodicWorkRequest()
        assertEquals(NetworkType.CONNECTED, periodicRelay.workSpec.constraints.requiredNetworkType)
        assertEquals(BackoffPolicy.EXPONENTIAL, periodicRelay.workSpec.backoffPolicy)

        val urgentRelay = buildRelayImmediateWorkRequest(urgent = true)
        assertTrue(urgentRelay.workSpec.expedited)
        assertEquals(NetworkType.CONNECTED, urgentRelay.workSpec.constraints.requiredNetworkType)

        val updateFetch = buildUpdateFetchWorkRequest()
        assertEquals(NetworkType.UNMETERED, updateFetch.workSpec.constraints.requiredNetworkType)
        assertTrue(updateFetch.workSpec.constraints.requiresStorageNotLow())

        // Scheduling deduplication & cleanup
        val scheduler = RecordingWorkScheduler()
        RelayWorkManagerSync.armRelayPeriodic(hasActiveWork = false, scheduler = scheduler)
        assertEquals(listOf(WORK_RELAY_PERIODIC), scheduler.cancelled)

        RelayWorkManagerSync.requestRelayImmediate(hasActiveWork = true, urgent = true, scheduler = scheduler)
        assertEquals(ExistingPeriodicWorkPolicy.KEEP, scheduler.periodicCalls.single().second)
        assertEquals(WORK_RELAY_IMMEDIATE, scheduler.oneTimeCalls.single().first)
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, scheduler.oneTimeCalls.single().second)

        // Non-urgent and periodic relay drains also retry with exponential backoff up to MAX_RELAY_SYNC_RETRIES
        assertEquals(ListenableWorker.Result.retry(), relaySyncWorkerOutcome(done = false, runAttemptCount = 0))
        assertEquals(
            ListenableWorker.Result.retry(),
            relaySyncWorkerOutcome(done = false, runAttemptCount = MAX_RELAY_SYNC_RETRIES - 1),
        )
        assertEquals(
            ListenableWorker.Result.failure(),
            relaySyncWorkerOutcome(done = false, runAttemptCount = MAX_RELAY_SYNC_RETRIES),
        )
        assertEquals(ListenableWorker.Result.success(), relaySyncWorkerOutcome(done = true, runAttemptCount = 0))

        RelayWorkManagerSync.scheduleUpdates(automaticDownload = true, scheduler = scheduler)
        assertEquals(WORK_UPDATE_CHECK_PERIODIC, scheduler.periodicCalls.last().first)
        assertEquals(ExistingPeriodicWorkPolicy.KEEP, scheduler.periodicCalls.last().second)
        assertEquals(WORK_UPDATE_FETCH, scheduler.oneTimeCalls.last().first)

        RelayWorkManagerSync.scheduleUpdates(automaticDownload = false, scheduler = scheduler)
        assertEquals(WORK_UPDATE_FETCH, scheduler.cancelled.last())

        // Legacy JobScheduler migration cancels all 4 legacy IDs exactly once
        val cancelledLegacy = mutableListOf<Int>()
        var migrated = false
        val canceller =
            object : LegacyJobCanceller {
                override fun cancelJob(jobId: Int) {
                    cancelledLegacy += jobId
                }
            }
        val flags =
            object : MigrationFlagStore {
                override fun isMigrated(): Boolean = migrated

                override fun markMigrated() {
                    migrated = true
                }
            }
        assertTrue(RelayWorkManagerSync.migrateFromLegacyJobScheduler(canceller, flags))
        assertEquals(listOf(710282, 710283, 710284, 710285), cancelledLegacy)
        assertFalse(RelayWorkManagerSync.migrateFromLegacyJobScheduler(canceller, flags))
        assertEquals(4, cancelledLegacy.size)
    }

    @Test
    fun registryClosesPreviousRuntimeOnBindingSwitchAndEnforcesProfileAndCapabilityIsolation() =
        runTest {
            val storeA = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            val coordA = MobileExecutionCoordinator(storeA) { 2_000L }
            val lock = FakePhoneLock(initialUnlocked = true)
            // Grant ONLY HEALTH in background — CALENDAR is NOT granted for background
            storeA.upsert(grant("bg-health", MobileCapability.HEALTH, allowBackground = true, allowScreenLocked = true))
            storeA.upsert(grant("fg-cal", MobileCapability.CALENDAR, allowBackground = false, allowScreenLocked = false))

            val executed = CopyOnWriteArrayList<String>()
            val mixedBatch =
                listOf(
                    MobileClaimedRequest(
                        id = "cal-blocked",
                        profile = "default",
                        deviceId = "dev_phone_1",
                        operation = "calendar.events",
                        arguments = JSONObject(),
                        status = "running",
                        createdAt = 1.0,
                        expiresAt = 300.0,
                        lease = "d".repeat(32),
                    ),
                    MobileClaimedRequest(
                        id = "wrong-profile",
                        profile = "other-bot",
                        deviceId = "dev_phone_1",
                        operation = "health.summary",
                        arguments = JSONObject(),
                        status = "running",
                        createdAt = 2.0,
                        expiresAt = 300.0,
                        lease = "e".repeat(32),
                    ),
                    MobileClaimedRequest(
                        id = "health-ok",
                        profile = "default",
                        deviceId = "dev_phone_1",
                        operation = "health.summary",
                        arguments = JSONObject(),
                        status = "running",
                        createdAt = 3.0,
                        expiresAt = 300.0,
                        lease = "f".repeat(32),
                    ),
                )
            val transport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> = mixedBatch

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult {
                        executed += request.id
                        return ConnectorBackgroundExecResult.Completed
                    }
                }
            val bindingA = ConnectorBackgroundBinding(subject, "dev_phone_1", storeA, coordA, transport, lock)
            val runtimeA = ConnectorBackgroundRuntime(bindingA, backgroundScope, clockWallMs = { 2_000L })

            // pollOnce must block calendar.events (not bg-granted) and wrong-profile, executing ONLY health-ok
            assertEquals(1, runtimeA.pollOnce())
            assertEquals(listOf("health-ok"), executed)

            // executeWakePass must reject mismatched profile and enforce same per-operation capability gate
            executed.clear()
            val scheduler = RecordingWorkScheduler()
            assertEquals(
                ConnectorWakeDispatchOutcome.IgnoredProfileMismatch,
                MobileConnectorWakeHandler.dispatch(
                    payload = ConnectorWakePayload("dev_phone_1", profile = "other-bot"),
                    scheduler = scheduler,
                    bindingProvider = { bindingA },
                    nudgeRunningService = { false },
                    clockWallMs = { 2_000L },
                ),
            )
            assertEquals(
                ConnectorWakeRunResult.SkippedProfileMismatch,
                MobileConnectorWakeHandler.executeWakePass(
                    payload = ConnectorWakePayload("dev_phone_1", profile = "other-bot"),
                    binding = bindingA,
                    clockWallMs = { 2_000L },
                ),
            )
            assertEquals(
                ConnectorWakeRunResult.Processed(1),
                MobileConnectorWakeHandler.executeWakePass(
                    payload = ConnectorWakePayload("dev_phone_1", profile = "default"),
                    binding = bindingA,
                    clockWallMs = { 2_000L },
                ),
            )
            assertEquals(listOf("health-ok"), executed)

            // Switching registry binding to a different profile must close the old runtime immediately
            try {
                MobileConnectorBackgroundRegistry.attachBinding(bindingA)
                assertTrue(runtimeA.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtimeA)
                assertTrue(MobileConnectorBackgroundRegistry.isServiceRuntimeActive())

                val subjectB = subject.copy(botProfile = "work")
                val bindingB = bindingA.copy(subject = subjectB)
                MobileConnectorBackgroundRegistry.attachBinding(bindingB)
                assertFalse(runtimeA.isRunning)
                assertFalse(MobileConnectorBackgroundRegistry.isServiceRuntimeActive())
            } finally {
                MobileConnectorBackgroundRegistry.clearBinding()
            }
        }

    @Test
    fun wakePassClassifiesProtocolErrors401And403AsTerminalInsteadOfRetryable() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            val coordinator = MobileExecutionCoordinator(store) { 2_000L }
            store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true))
            val lock = FakePhoneLock(initialUnlocked = true)
            val payload = ConnectorWakePayload("dev_phone_1", profile = "default")

            // 1. 409 Conflict during claimPending -> TerminalProtocolFailure (NOT RetryableFailure)
            val conflictBinding =
                ConnectorBackgroundBinding(
                    subject = subject,
                    deviceId = "dev_phone_1",
                    store = store,
                    coordinator = coordinator,
                    transport =
                        object : ConnectorBackgroundTransport {
                            override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                            override suspend fun claimPending(): List<MobileClaimedRequest> =
                                throw MobileConnectorConflictException("stale lease")

                            override suspend fun executeAndSubmit(
                                request: MobileClaimedRequest,
                                screenUnlocked: Boolean,
                            ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                        },
                    phoneLock = lock,
                )
            val conflictRes = MobileConnectorWakeHandler.executeWakePass(payload, conflictBinding, clockWallMs = { 2_000L })
            assertTrue(conflictRes is ConnectorWakeRunResult.TerminalProtocolFailure)
            assertEquals(409, (conflictRes as ConnectorWakeRunResult.TerminalProtocolFailure).httpCode)

            // 2. 401 during executeAndSubmit -> calls onAuthExpired & returns TerminalAuthFailure
            val authExpiredCalled = AtomicBoolean(false)
            val sampleReq =
                MobileClaimedRequest(
                    id = "req-401",
                    profile = "default",
                    deviceId = "dev_phone_1",
                    operation = "reminders.list",
                    arguments = JSONObject(),
                    status = "running",
                    createdAt = 1.0,
                    expiresAt = 300.0,
                    lease = "g".repeat(32),
                )
            val exec401Binding =
                ConnectorBackgroundBinding(
                    subject = subject,
                    deviceId = "dev_phone_1",
                    store = store,
                    coordinator = coordinator,
                    transport =
                        object : ConnectorBackgroundTransport {
                            override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                            override suspend fun claimPending(): List<MobileClaimedRequest> = listOf(sampleReq)

                            override suspend fun executeAndSubmit(
                                request: MobileClaimedRequest,
                                screenUnlocked: Boolean,
                            ): ConnectorBackgroundExecResult = throw MobileDeviceTokenRequiredException()
                        },
                    phoneLock = lock,
                    onAuthExpired = { authExpiredCalled.set(true) },
                )
            assertEquals(
                ConnectorWakeRunResult.TerminalAuthFailure,
                MobileConnectorWakeHandler.executeWakePass(payload, exec401Binding, clockWallMs = { 2_000L }),
            )
            assertTrue(authExpiredCalled.get())

            // 3. 403 during executeAndSubmit -> TerminalAuthFailure WITHOUT calling onAuthExpired
            val authExpired403 = AtomicBoolean(false)
            val exec403Binding =
                exec401Binding.copy(
                    transport =
                        object : ConnectorBackgroundTransport {
                            override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                            override suspend fun claimPending(): List<MobileClaimedRequest> = listOf(sampleReq.copy(id = "req_403"))

                            override suspend fun executeAndSubmit(
                                request: MobileClaimedRequest,
                                screenUnlocked: Boolean,
                            ): ConnectorBackgroundExecResult = throw MobileDeviceTokenRejectedException()
                        },
                    onAuthExpired = { authExpired403.set(true) },
                )
            assertEquals(
                ConnectorWakeRunResult.TerminalAuthFailure,
                MobileConnectorWakeHandler.executeWakePass(payload, exec403Binding, clockWallMs = { 2_000L }),
            )
            assertFalse(authExpired403.get())

            // 4. 503 Busy -> RetryableFailure
            val exec503Binding =
                exec401Binding.copy(
                    transport =
                        object : ConnectorBackgroundTransport {
                            override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                            override suspend fun claimPending(): List<MobileClaimedRequest> = listOf(sampleReq.copy(id = "req_503"))

                            override suspend fun executeAndSubmit(
                                request: MobileClaimedRequest,
                                screenUnlocked: Boolean,
                            ): ConnectorBackgroundExecResult = throw MobileConnectorBusyException()
                        },
                )
            val busyRes = MobileConnectorWakeHandler.executeWakePass(payload, exec503Binding, clockWallMs = { 2_000L })
            assertTrue(busyRes is ConnectorWakeRunResult.RetryableFailure)
        }

    @Test
    fun tokenRejectedResetsTransportCacheAndProtocolErrorsNeverLeaveZombieRuntime() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            val coordinator = MobileExecutionCoordinator(store) { 2_000L }
            store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true))
            val lock = FakePhoneLock(initialUnlocked = true)

            // 1. 403 resets transport registration fingerprint cache before single re-register retry.
            val cacheResets = AtomicInteger(0)
            val syncCount = AtomicInteger(0)
            val claimCalls = AtomicInteger(0)
            val retryTransport =
                object : ConnectorBackgroundTransport {
                    override fun resetRegistrationCache() {
                        cacheResets.incrementAndGet()
                    }

                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) {
                        syncCount.incrementAndGet()
                    }

                    override suspend fun claimPending(): List<MobileClaimedRequest> {
                        if (claimCalls.getAndIncrement() == 0) throw MobileDeviceTokenRejectedException()
                        return emptyList()
                    }

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                }
            val retryRuntime =
                ConnectorBackgroundRuntime(
                    binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, retryTransport, lock),
                    scope = backgroundScope,
                    clockWallMs = { 2_000L },
                )
            assertEquals(0, retryRuntime.pollOnce())
            assertEquals(1, cacheResets.get())
            assertEquals(2, syncCount.get())
            assertEquals(0, retryRuntime.pollOnce())
            retryRuntime.close()

            // 2. 503 ApiException backs off without stopping; 404 ApiException stops cleanly without zombie state.
            val stopped = AtomicBoolean(false)
            val failCode = AtomicInteger(503)
            val errorTransport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> = throw ApiException("server", failCode.get())

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                }
            val errRuntime =
                ConnectorBackgroundRuntime(
                    binding = ConnectorBackgroundBinding(subject, "dev_phone_1", store, coordinator, errorTransport, lock),
                    scope = backgroundScope,
                    clockWallMs = { 2_000L },
                    onShouldStopSelf = { stopped.set(true) },
                )
            assertTrue(errRuntime.start())
            assertEquals(0, errRuntime.pollOnce())
            assertFalse(stopped.get())
            assertTrue(errRuntime.isRunning)

            failCode.set(404)
            assertEquals(0, errRuntime.pollOnce())
            assertTrue(stopped.get())
            assertFalse(errRuntime.isRunning)
            errRuntime.close()
        }

    @Test
    fun pausedRegistrationBlocksRestoreAndWakeWithoutClearingMetadataAndIsolatesOtherBots() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            val coordinator = MobileExecutionCoordinator(store) { 2_000L }
            store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true))
            val lock = FakePhoneLock(initialUnlocked = true)
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            val persisted = ConnectorPersistedBindingMeta.fromSubject(subject, "dev_phone_1")
            assertTrue(metaStore.save(persisted))

            val noopTransport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> = emptyList()

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                }

            try {
                // Paused registration refuses cold-start restore WITHOUT erasing persisted metadata.
                val pausedRestore =
                    MobileConnectorBackgroundRegistry.restoreBindingFromPersistedMeta(
                        metadataStore = metaStore,
                        grantStore = store,
                        accountOrigin = subject.normalizedOrigin,
                        accountIdentity = subject.accountIdentity,
                        registrationWithdrawnOrPending = false,
                        registrationPaused = true,
                        deviceBindingResolver = { MobileBinding("dev_phone_1", "t".repeat(40)) },
                        phoneLock = lock,
                        transportBuilder = { _, _, _, _, _ -> noopTransport },
                        clockWallMs = { 2_000L },
                    )
                assertNull(pausedRestore)
                assertNotNull(metaStore.load())

                // Resuming restores cleanly and isolates isServiceRuntimeActiveFor per subject.
                val restored =
                    MobileConnectorBackgroundRegistry.restoreBindingFromPersistedMeta(
                        metadataStore = metaStore,
                        grantStore = store,
                        accountOrigin = subject.normalizedOrigin,
                        accountIdentity = subject.accountIdentity,
                        registrationWithdrawnOrPending = false,
                        registrationPaused = false,
                        deviceBindingResolver = { MobileBinding("dev_phone_1", "t".repeat(40)) },
                        phoneLock = lock,
                        transportBuilder = { _, _, _, _, _ -> noopTransport },
                        clockWallMs = { 2_000L },
                    )
                assertNotNull(restored)
                val runtime = ConnectorBackgroundRuntime(restored!!, backgroundScope, clockWallMs = { 2_000L })
                assertTrue(runtime.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtime)
                assertTrue(MobileConnectorBackgroundRegistry.isServiceRuntimeActiveFor(subject))
                assertFalse(MobileConnectorBackgroundRegistry.isServiceRuntimeActiveFor(subject.copy(botProfile = "other")))
                runtime.close()

                // Paused in-memory binding blocks wake dispatch & execution fail-closed.
                val pausedBinding = restored.copy(isPaused = { true })
                val scheduler = RecordingWorkScheduler()
                assertEquals(
                    ConnectorWakeDispatchOutcome.IgnoredNotEligible,
                    MobileConnectorWakeHandler.dispatch(
                        payload = ConnectorWakePayload("dev_phone_1", "default"),
                        scheduler = scheduler,
                        bindingProvider = { pausedBinding },
                        nudgeRunningService = { false },
                        clockWallMs = { 2_000L },
                    ),
                )
                assertEquals(
                    ConnectorWakeRunResult.SkippedIneligible,
                    MobileConnectorWakeHandler.executeWakePass(
                        payload = ConnectorWakePayload("dev_phone_1", "default"),
                        binding = pausedBinding,
                        clockWallMs = { 2_000L },
                    ),
                )
            } finally {
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
            }
        }

    @Test
    fun activeRuntimeSubjectFlowTracksLifecycleAndAuthExpiredPreservesPersistedMetadata() =
        runTest {
            val store = MobileGrantStore(InMemoryMobileGrantStorage()) { 2_000L }
            store.upsert(grant("bg-rem", MobileCapability.REMINDERS, allowBackground = true))
            val lock = FakePhoneLock(initialUnlocked = true)
            val metaStore = ConnectorBindingMetadataStore(InMemoryConnectorBindingMetadataStorage())
            assertTrue(metaStore.save(ConnectorPersistedBindingMeta.fromSubject(subject, "dev_phone_1")))
            val noopTransport =
                object : ConnectorBackgroundTransport {
                    override suspend fun syncRegistration(registration: ConnectorWireRegistration) = Unit

                    override suspend fun claimPending(): List<MobileClaimedRequest> = emptyList()

                    override suspend fun executeAndSubmit(
                        request: MobileClaimedRequest,
                        screenUnlocked: Boolean,
                    ): ConnectorBackgroundExecResult = ConnectorBackgroundExecResult.Completed
                }

            try {
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                val restored =
                    requireNotNull(
                        MobileConnectorBackgroundRegistry.restoreBindingFromPersistedMeta(
                            metadataStore = metaStore,
                            grantStore = store,
                            accountOrigin = subject.normalizedOrigin,
                            accountIdentity = subject.accountIdentity,
                            registrationWithdrawnOrPending = false,
                            registrationPaused = false,
                            deviceBindingResolver = { MobileBinding("dev_phone_1", "t".repeat(40)) },
                            phoneLock = lock,
                            transportBuilder = { _, _, _, _, _ -> noopTransport },
                            clockWallMs = { 2_000L },
                        ),
                    )
                val runtime = ConnectorBackgroundRuntime(restored, backgroundScope, clockWallMs = { 2_000L })
                assertTrue(runtime.start())
                MobileConnectorBackgroundRegistry.attachRuntime(runtime)
                assertEquals(subject, MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)

                // Stopping the runtime updates the StateFlow immediately without manual registry clear.
                runtime.close()
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)

                // 401 onAuthExpired stops runtime & clears in-memory binding WITHOUT wiping persisted metadata.
                restored.onAuthExpired()
                assertNull(MobileConnectorBackgroundRegistry.currentBinding())
                assertNull(MobileConnectorBackgroundRegistry.activeRuntimeSubject.value)
                assertNotNull(metaStore.load())
            } finally {
                MobileConnectorBackgroundRegistry.clearBinding(metadataStore = metaStore)
            }
        }
}
