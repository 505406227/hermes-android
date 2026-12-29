package app.hermes.android

import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

class CorruptedGrantRecoveryTest {
    private val baseWallMs = Instant.parse("2026-05-01T08:00:00Z").toEpochMilli()
    private val subjectA =
        MobileGrantSubject(
            serverOrigin = "https://hermes-a.example/",
            accountIdentity = "acct-a",
            deviceId = "phone-1",
            botProfile = "planner",
        )
    private val subjectOtherBot = subjectA.copy(botProfile = "writer")
    private val subjectOtherAccount = subjectA.copy(accountIdentity = "acct-b")
    private val subjectOtherServer = subjectA.copy(serverOrigin = "https://hermes-b.example/")

    private class ControllableStorage : MobileGrantStorage {
        private val delegate = InMemoryMobileGrantStorage()
        var failWrites = false

        override fun read(namespace: String): String? = delegate.read(namespace)

        override fun write(
            namespace: String,
            payload: String,
        ): Boolean = !failWrites && delegate.write(namespace, payload)

        override fun remove(namespace: String): Boolean = delegate.remove(namespace)

        override fun namespaces(): Set<String> = delegate.namespaces()
    }

    private fun coldStore(storage: MobileGrantStorage): MobileGrantStore =
        MobileGrantStore(object : MobileGrantStorage by storage {}, { baseWallMs })

    private fun calendarGrant(
        subject: MobileGrantSubject,
        duration: MobileGrantDuration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
        taskId: String? = null,
    ): MobileCapabilityGrant =
        MobileCapabilityGrant(
            subject = subject,
            capability = MobileCapability.CALENDAR,
            allowedOperations = setOf(MobileOperationType.READ, MobileOperationType.CREATE),
            dataScope = MobileDataScope(calendarIds = setOf("work")),
            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
            duration = duration,
            allowBackground = true,
            createdAtWallMs = baseWallMs,
            boundTaskId = taskId,
        )

    private fun calendarRequest(
        subject: MobileGrantSubject,
        requestId: String,
        taskId: String? = null,
    ): MobileActionAccessRequest =
        MobileActionAccessRequest(
            subject = subject,
            capability = MobileCapability.CALENDAR,
            operation = MobileOperationType.READ,
            actionName = "calendar.events",
            requestId = requestId,
            nowWallMs = baseWallMs,
            requestedCalendarIds = setOf("work"),
            taskId = taskId,
        )

    @Test
    fun pairedCorruptReopenResetEmptyPairAndRegrantIsolatesOldReceiptsAndHealthySubjects() =
        runTest {
            val storage = ControllableStorage()
            val store = MobileGrantStore(storage) { baseWallMs }
            val coordinator = MobileExecutionCoordinator(store) { baseWallMs }

            val healthyBotGrant = store.upsert(calendarGrant(subjectOtherBot))
            val healthyAccountGrant = store.upsert(calendarGrant(subjectOtherAccount))
            val healthyServerGrant = store.upsert(calendarGrant(subjectOtherServer))
            val oldGrant = store.upsert(calendarGrant(subjectA))
            val priorGen = store.subjectGenerationFor(subjectA)

            var activeCancelled = false
            val inFlightHandle =
                requireNotNull(
                    coordinator.begin(
                        request = calendarRequest(subjectA, "late-inflight-req"),
                        grant = oldGrant,
                        autonomous = true,
                        scopeSummary = "日历",
                        onCancel = { activeCancelled = true },
                    ),
                )
            val healthyHandle =
                requireNotNull(
                    coordinator.begin(
                        request = calendarRequest(subjectOtherBot, "healthy-req"),
                        grant = healthyBotGrant,
                        autonomous = true,
                        scopeSummary = "日历",
                    ),
                )

            // Corrupt ONLY subjectA's persisted record.
            val corruptRaw = JSONObject().put("schema_version", 2).put("grants", "corrupted").toString()
            storage.write(subjectA.storageKey(), corruptRaw)

            // Reopen simulates process restart reading the corrupted payload.
            val reopened = coldStore(storage)
            val reopenedCoordinator = MobileExecutionCoordinator(reopened) { baseWallMs }
            assertTrue(reopened.isUnreadable(subjectA))
            assertTrue(reopened.isRetired(subjectA))
            assertTrue(reopened.activeGrantsFor(subjectA, baseWallMs).isEmpty())
            assertFalse(reopened.isUnreadable(subjectOtherBot))
            assertEquals(corruptRaw, storage.read(subjectA.storageKey()))

            // Healthy operations & revoke APIs must never auto-reset or silently succeed on corrupt store.
            assertTrue(runCatching { reopened.pairedEmpty(subjectA, 0L) }.isFailure)
            assertTrue(runCatching { reopened.upsert(calendarGrant(subjectA)) }.isFailure)
            assertEquals(corruptRaw, storage.read(subjectA.storageKey()))

            // Revoke APIs on the live coordinator cancel active handles while surfacing UnreadableMobileGrantStoreException.
            try {
                coordinator.revokeGrant(subjectA, oldGrant.grantId, baseWallMs + 1L)
                fail("Expected UnreadableMobileGrantStoreException from revokeGrant")
            } catch (_: UnreadableMobileGrantStoreException) {
            }
            assertTrue(activeCancelled)
            assertTrue(inFlightHandle.isCancelled)
            assertTrue(coordinator.isRequestRevoked(subjectA, "late-inflight-req", baseWallMs + 1L))
            assertTrue(coordinator.isHandleValid(healthyHandle, baseWallMs + 1L))
            assertEquals(corruptRaw, storage.read(subjectA.storageKey()))

            // Explicit user-confirmed reset on the corrupted subject cancels handles, tombstones receipts, and bumps generation.
            val resetGen =
                reopenedCoordinator.resetCorruptedSubjectForEmptyPairing(
                    subject = subjectA,
                    revokedRequestIds = listOf("pending-receipt-1", "late-inflight-req"),
                    nowWallMs = baseWallMs + 10L,
                )
            assertTrue(resetGen > 0L)
            assertFalse(reopened.isUnreadable(subjectA))
            assertTrue(reopened.isRetired(subjectA))
            assertTrue(reopened.activeGrantsFor(subjectA, baseWallMs + 10L).isEmpty())
            assertTrue(reopened.isRequestRevoked(subjectA, "pending-receipt-1", baseWallMs + 10L))
            assertTrue(reopened.isRequestRevoked(subjectA, "late-inflight-req", baseWallMs + 10L))
            assertTrue(runCatching { reopened.upsert(oldGrant, priorGen) }.isFailure)

            // Retryable if empty pairing fails: a second reset before pairing succeeds still bumps generation safely.
            assertTrue(runCatching { reopened.pairedEmpty(subjectA, 0L) }.isFailure)
            val retryGen =
                reopenedCoordinator.resetCorruptedSubjectForEmptyPairing(
                    subject = subjectA,
                    revokedRequestIds = listOf("pending-receipt-2"),
                    nowWallMs = baseWallMs + 20L,
                )
            assertTrue(retryGen > resetGen)
            assertTrue(runCatching { reopened.pairedEmpty(subjectA, resetGen) }.isFailure)

            // Verified empty pairing clears retirement with zero grants and preserves tombstones.
            val wire = ConnectorWireRegistration.fromActiveGrants(reopened.activeGrantsFor(subjectA, baseWallMs + 20L))
            assertTrue(wire.grants.isEmpty())
            reopened.pairedEmpty(subjectA, retryGen)
            assertFalse(reopened.isRetired(subjectA))
            assertFalse(reopened.isUnreadable(subjectA))
            assertTrue(reopened.activeGrantsFor(subjectA, baseWallMs + 20L).isEmpty())
            assertTrue(reopened.subjectGenerationFor(subjectA) > retryGen)

            // Old grant must never be revived; fresh re-grant works only for new requests, never late receipts.
            assertNull(reopened.grantById(subjectA, oldGrant.grantId))
            val freshGrant = reopened.upsert(calendarGrant(subjectA))
            assertNull(reopenedCoordinator.begin(calendarRequest(subjectA, "pending-receipt-1"), freshGrant, true, "日历"))
            assertNull(reopenedCoordinator.begin(calendarRequest(subjectA, "pending-receipt-2"), freshGrant, true, "日历"))
            assertNull(reopenedCoordinator.begin(calendarRequest(subjectA, "late-inflight-req"), freshGrant, true, "日历"))
            val freshHandle = reopenedCoordinator.begin(calendarRequest(subjectA, "fresh-req-1"), freshGrant, true, "日历")
            assertNotNull(freshHandle)
            assertTrue(reopenedCoordinator.isHandleValid(checkNotNull(freshHandle), baseWallMs + 30L))

            // Healthy sibling bot, account, and server remained completely untouched.
            assertTrue(reopened.isGrantStillActive(subjectOtherBot, healthyBotGrant.grantId, baseWallMs + 30L))
            assertTrue(reopened.isGrantStillActive(subjectOtherAccount, healthyAccountGrant.grantId, baseWallMs + 30L))
            assertTrue(reopened.isGrantStillActive(subjectOtherServer, healthyServerGrant.grantId, baseWallMs + 30L))
            assertFalse(reopened.isRequestRevoked(subjectOtherBot, "healthy-req", baseWallMs + 30L))
            assertTrue(coordinator.isHandleValid(healthyHandle, baseWallMs + 30L))
        }

    @Test
    fun revokeCapabilityAndRevokeTaskThrowUnreadableWithoutOverwritingAndCancelActiveHandles() {
        val storage = ControllableStorage()
        val store = MobileGrantStore(storage) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }

        val taskGrant =
            store.upsert(calendarGrant(subjectA, duration = MobileGrantDuration.DURING_TASK, taskId = "task-1"))
        var capCancelled = false
        var taskCancelled = false
        coordinator.begin(
            request = calendarRequest(subjectA, "cap-req", taskId = "task-1"),
            grant = taskGrant,
            autonomous = true,
            scopeSummary = "日历",
            onCancel = { capCancelled = true },
        )

        val corruptRaw = "{not-json"
        storage.write(subjectA.storageKey(), corruptRaw)

        try {
            coordinator.revokeCapability(subjectA, MobileCapability.CALENDAR, baseWallMs + 1L)
            fail("Expected UnreadableMobileGrantStoreException from revokeCapability")
        } catch (_: UnreadableMobileGrantStoreException) {
        }
        assertTrue(capCancelled)
        assertTrue(coordinator.isRequestRevoked(subjectA, "cap-req", baseWallMs + 1L))
        assertEquals(corruptRaw, storage.read(subjectA.storageKey()))

        try {
            store.revokeTask(subjectA, "task-1", baseWallMs + 2L)
            fail("Expected UnreadableMobileGrantStoreException from store.revokeTask")
        } catch (_: UnreadableMobileGrantStoreException) {
            taskCancelled = true
        }
        assertTrue(taskCancelled)
        assertTrue(runCatching { store.bumpCapabilityGeneration(subjectA, MobileCapability.CALENDAR) }.isFailure)
        assertTrue(runCatching { store.recordRevokedRequests(subjectA, listOf("x"), baseWallMs) }.isFailure)
        assertEquals(corruptRaw, storage.read(subjectA.storageKey()))
    }

    @Test
    fun saveRecordFailureDuringResetKeepsSubjectBlockedAndRefusesResettingHealthySubject() {
        val storage = ControllableStorage()
        val store = MobileGrantStore(storage) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }

        // Healthy active subject must never be reset by corrupted-store recovery or suffer side effects.
        val healthyGrant = store.upsert(calendarGrant(subjectA))
        val healthyEpochBefore = store.sessionEpochFor(subjectA)
        var healthyNotified = 0
        val sub = store.addListener { if (it?.matches(subjectA) == true) healthyNotified++ }
        val healthyHandle =
            requireNotNull(
                coordinator.begin(
                    request = calendarRequest(subjectA, "healthy-active-req"),
                    grant = healthyGrant,
                    autonomous = true,
                    scopeSummary = "日历",
                ),
            )
        try {
            assertTrue(
                runCatching {
                    coordinator.resetCorruptedSubjectForEmptyPairing(
                        subject = subjectA,
                        revokedRequestIds = listOf("must-not-fence"),
                    )
                }.isFailure,
            )
        } finally {
            sub.close()
        }
        assertFalse(store.isRetired(subjectA))
        assertEquals(1, store.activeGrantsFor(subjectA, baseWallMs).size)
        assertEquals(healthyEpochBefore, store.sessionEpochFor(subjectA))
        assertEquals(0, healthyNotified)
        assertTrue(coordinator.isHandleValid(healthyHandle, baseWallMs))
        assertFalse(coordinator.isRequestRevoked(subjectA, "must-not-fence", baseWallMs))
        coordinator.stopExecution(healthyHandle.entryId, baseWallMs)

        // Corrupt subject + failing storage write leaves subject blocked and raw payload intact.
        val corruptRaw = JSONObject().put("schema_version", 999).put("grants", JSONArray()).toString()
        storage.write(subjectA.storageKey(), corruptRaw)
        storage.failWrites = true

        assertTrue(
            runCatching {
                coordinator.resetCorruptedSubjectForEmptyPairing(
                    subject = subjectA,
                    revokedRequestIds = listOf("blocked-receipt"),
                    nowWallMs = baseWallMs + 5L,
                )
            }.isFailure,
        )
        assertTrue(store.isRetired(subjectA))
        assertTrue(store.isUnreadable(subjectA))
        assertTrue(coordinator.isRequestRevoked(subjectA, "blocked-receipt", baseWallMs + 5L))
        assertEquals(corruptRaw, storage.read(subjectA.storageKey()))

        // Once writes recover, retry succeeds cleanly and persists the pending receipt tombstone.
        storage.failWrites = false
        val resetGen =
            coordinator.resetCorruptedSubjectForEmptyPairing(
                subject = subjectA,
                revokedRequestIds = listOf("blocked-receipt"),
                nowWallMs = baseWallMs + 10L,
            )
        assertTrue(resetGen > 0L)
        assertFalse(store.isUnreadable(subjectA))
        assertTrue(store.isRetired(subjectA))
        assertTrue(store.isRequestRevoked(subjectA, "blocked-receipt", baseWallMs + 10L))
    }

    @Test
    fun generationBumpDefeatsStaleInMemoryGenerationEvenAfterCorruption() {
        val storage = ControllableStorage()
        val store = MobileGrantStore(storage) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }

        store.upsert(calendarGrant(subjectA))
        store.revokeSubject(subjectA, baseWallMs + 1L)
        store.revokeSubject(subjectA, baseWallMs + 2L)
        val priorHighGen = store.subjectGenerationFor(subjectA)
        assertTrue(priorHighGen >= 2L)

        storage.write(subjectA.storageKey(), "{broken")
        val resetGen = coordinator.resetCorruptedSubjectForEmptyPairing(subjectA, nowWallMs = baseWallMs + 5L)
        assertTrue(resetGen > priorHighGen)
        assertTrue(runCatching { store.pairedEmpty(subjectA, priorHighGen) }.isFailure)
        store.pairedEmpty(subjectA, resetGen)
        assertFalse(store.isRetired(subjectA))
    }

    @Test
    fun withdrawalWithCorruptedStoreAndPendingIdsStillCancelsHandlesFencesIdsAndBumpsEpoch() {
        val storage = ControllableStorage()
        val store = MobileGrantStore(storage) { baseWallMs }
        val coordinator = MobileExecutionCoordinator(store) { baseWallMs }

        val activeGrant = store.upsert(calendarGrant(subjectA))
        var activeCancelled = false
        val activeHandle =
            requireNotNull(
                coordinator.begin(
                    request = calendarRequest(subjectA, "inflight-withdraw-req"),
                    grant = activeGrant,
                    autonomous = true,
                    scopeSummary = "日历",
                    onCancel = { activeCancelled = true },
                ),
            )
        val epochBefore = store.sessionEpochFor(subjectA)
        val corruptRaw = "{corrupt-withdrawal"
        storage.write(subjectA.storageKey(), corruptRaw)

        val cleanupError =
            coordinator.fenceAndRevokeSubjectForWithdrawal(
                subject = subjectA,
                pendingRequestIds = listOf("pending-withdraw-1", "pending-withdraw-2"),
                nowWallMs = baseWallMs + 5L,
            )

        assertTrue(cleanupError is UnreadableMobileGrantStoreException)
        assertTrue(activeCancelled)
        assertTrue(activeHandle.isCancelled)
        assertTrue(store.sessionEpochFor(subjectA) > epochBefore)
        assertTrue(store.isRetired(subjectA))
        assertTrue(coordinator.isRequestRevoked(subjectA, "pending-withdraw-1", baseWallMs + 5L))
        assertTrue(coordinator.isRequestRevoked(subjectA, "pending-withdraw-2", baseWallMs + 5L))
        assertTrue(coordinator.isRequestRevoked(subjectA, "inflight-withdraw-req", baseWallMs + 5L))
        assertEquals(corruptRaw, storage.read(subjectA.storageKey()))
    }
}
