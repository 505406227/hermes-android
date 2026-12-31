package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuidePauseRetentionTest {
    private val subject = MobileGrantSubject("https://example.invalid", "account-a", "device-a", "bot-a")
    private val grant = buildUnifiedPhoneControlGrant(subject, nowWallMs = 1_000L, grantId = "grant-a")
    private val saved = mutableMapOf<String, String>()
    private val evidence = mutableMapOf<String, String>()
    private var failWrite = false
    private var wrongType = false
    private var failProof = false
    private var pauses = openStore()

    private fun openStore() =
        GuidePauseStore(
            read = { key ->
                if (wrongType) throw ClassCastException()
                saved[key]
            },
            write = { key, value ->
                if (!failWrite) {
                    if (value == null) saved.remove(key) else saved[key] = value
                }
                !failWrite
            },
            matches = { key, value -> evidence[key] == value },
            grant = { key, value ->
                if (!failProof) evidence[key] = value
                !failProof
            },
            revoke = { key ->
                evidence.remove(key)
                true
            },
        )

    private fun record(policy: MobileCapabilityGrant): GuidePauseRecord {
        val guide = requireNotNull(GuideGrant.fromMobileGrant(policy, nowWallMs = 1_000L)).resolveForDevice("example.app")
        return pauses.record(requireNotNull(guide.autonomousPauseKey))
    }

    private fun start(
        policy: MobileCapabilityGrant = grant,
        states: MutableList<TouchYieldState> = mutableListOf(),
    ): TouchYieldController =
        TouchYieldController(ScreenActionLedger(clockMs = { 1_000L }), states::add).apply {
            onSessionStarted(standby = true, pauseRecord = record(policy))
        }

    @Test
    fun touchThenServiceTeardownDoesNotPermitFreshRequestsUntilExplicitResume() {
        val first = start()
        assertTrue(first.engage())
        assertTrue(first.onOutsideTouch())
        first.onSessionStopped()

        val states = mutableListOf<TouchYieldState>()
        val next = start(states = states)
        assertTrue(states.single().paused)
        assertFalse(next.isMonitorEnabled)
        assertFalse("unlock must not admit another screen call", next.engage())
        assertEquals(GuidePauseReason.UserTouch, next.pauseReason)
        assertEquals("paused_by_user", next.pausedError().getString("code"))
        assertFalse(first.resume())
        assertFalse(matchesGuidePauseTicket(next, next.isPaused, 1L, first, 1L))
        assertTrue(matchesGuidePauseTicket(next, next.isPaused, 1L, next, 1L))
        assertTrue(next.resume(standby = true))
        assertTrue(next.engage())
        next.onSessionStopped()
        assertTrue(start().engage())
    }

    @Test
    fun grantGenerationAndSubjectAreIsolatedAndOneShotGrantsDoNotReopen() {
        val first = start()
        assertTrue(first.pause())
        first.onSessionStopped()
        val others =
            listOf(
                grant.copy(subject = subject.copy(serverOrigin = "https://other.invalid")),
                grant.copy(subject = subject.copy(accountIdentity = "account-b")),
                grant.copy(subject = subject.copy(deviceId = "device-b")),
                grant.copy(subject = subject.copy(botProfile = "bot-b")),
                grant.copy(grantId = "grant-b"),
                grant.copy(createdAtWallMs = 2_000L),
                grant.copy(revocationGeneration = grant.revocationGeneration + 1),
            )
        for (other in others) {
            val different = start(other)
            assertTrue(different.engage())
            different.onSessionStopped()
        }
        assertEquals(GuidePauseReason.Manual, start().pauseReason)
        assertNull(GuideGrant.fromMobileGrant(grant.copy(duration = MobileGrantDuration.ONCE)))
        assertNull(GuideGrant.fromMobileGrant(grant.copy(revokedAtWallMs = 2_000L)))
    }

    @Test
    fun explicitStopClearsOnlyItsOwnPauseAndTeardownWithoutAPauseStaysIdle() {
        val other = grant.copy(subject = subject.copy(botProfile = "other-bot"))
        val idle = start()
        idle.onSessionStopped()
        assertNull(record(grant).restore())
        val paused = start()
        assertTrue(paused.pause(GuidePauseReason.GestureCancelled))
        paused.onSessionStopped()
        val stopping = start(other)
        assertTrue(stopping.pause())
        stopping.onSessionStopped(stopSaved = true)
        assertFalse(other.guidePauseKey() in saved)
        assertEquals(GuidePauseReason.GestureCancelled, start().pauseReason)
        assertTrue(saved.keys.single().startsWith(guidePausePrefix(subject.accountIdentity)))
        assertFalse(saved.keys.single().startsWith(guidePausePrefix("account-b")))
    }

    @Test
    fun failedPauseOrStopDoesNotReuseOldReadinessAndResumeCanRetry() {
        val first = start()
        assertTrue(first.engage())
        failWrite = true
        assertTrue(first.onOutsideTouch())
        first.onSessionStopped(stopSaved = false)
        assertEquals(GuidePauseReason.UserTouch, start().pauseReason)
        pauses = openStore()
        val recovered = start()
        assertFalse(recovered.engage())
        assertFalse(recovered.resume())
        assertTrue(recovered.isPaused)
        failWrite = false
        failProof = true
        assertFalse(recovered.resume())
        pauses = openStore()
        assertTrue(start().isPaused)
        failProof = false
        assertTrue(recovered.resume(standby = true))
        assertTrue(start().engage())
    }

    @Test
    fun failedStopRetainsOriginalReasonAndCorruptPreferencesStayPaused() {
        val paused = start()
        paused.pause(GuidePauseReason.UserInteraction)
        paused.onSessionStopped(stopSaved = false)
        pauses = openStore()
        assertEquals(GuidePauseReason.UserInteraction, start().pauseReason)
        wrongType = true
        assertTrue(start().isPaused)
        wrongType = false
        saved[grant.guidePauseKey()] = "invalid"
        assertTrue(start().isPaused)
    }

    @Test
    fun pairingCarriesPauseToNormalizedGenerationBeforeNewGrantIsVisible() {
        val paired = subject.copy(deviceId = "paired")
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        val winner = store.upsert(grant)
        store.bumpCapabilityGeneration(paired, MobileCapability.DEVICE_EXECUTION)
        val first = start(winner)
        first.pause(GuidePauseReason.UserTouch)
        first.onSessionStopped()
        var published: GuidePauseReason? = null
        store.addListener {
            if (it == paired) {
                val current = store.activeGrantsFor(paired).singleOrNull()
                if (current != null) published = pauses.restore(current.guidePauseKey(), initialize = false)
            }
        }

        fun migrate() =
            reconcileScreenControlGrants(
                store,
                MobileExecutionCoordinator(store),
                paired,
                listOf(paired, subject),
                nowWallMs = 2_000L,
                pauseStore = pauses,
            )
        failWrite = true
        assertNull(migrate().activeGrant)
        assertTrue(store.activeGrantsFor(paired).isEmpty())
        assertEquals(winner, store.activeGrantsFor(subject).single())
        failWrite = false
        val replacement = requireNotNull(migrate().activeGrant)
        assertEquals(1L, replacement.revocationGeneration)
        assertEquals(GuidePauseReason.UserTouch, published)
        pauses = openStore()
        assertEquals(GuidePauseReason.UserTouch, start(replacement).pauseReason)
        assertFalse(winner.guidePauseKey() in saved)
        assertFalse(pauses.preserve(replacement, replacement.copy(subject = paired.copy(botProfile = "other"))))
        assertTrue(start(replacement.copy(revocationGeneration = 0L)).engage())
    }

    @Test
    fun legacyTighteningAcceptsOnlyItsOwnRevocationAndPreservesPause() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        val old = store.upsert(grant.copy(dataScope = grant.dataScope.copy(allowSystemUiControl = true)))
        start(old).pause()
        val result =
            reconcileScreenControlGrants(
                store,
                MobileExecutionCoordinator(store),
                subject,
                listOf(subject),
                nowWallMs = 2_000L,
                pauseStore = pauses,
            )
        val tightened = requireNotNull(result.activeGrant)
        assertTrue(result.tightenedLegacySystemUi)
        assertFalse(tightened.dataScope.allowSystemUiControl)
        assertTrue(start(tightened).isPaused)
    }

    @Test
    fun legacyTighteningDoesNotUndoAnInterveningRevokeAllOrCapabilityRevocation() {
        for (revokeAll in listOf(true, false)) {
            val store = MobileGrantStore(InMemoryMobileGrantStorage())
            val old = store.upsert(grant.copy(dataScope = grant.dataScope.copy(allowSystemUiControl = true)))
            var intervened = false
            store.addListener {
                if (!intervened && store.grantById(subject, old.grantId)?.isRevoked == true) {
                    intervened = true
                    if (revokeAll) store.revokeAll(2_001L) else store.revokeCapability(subject, old.capability, 2_001L)
                }
            }
            val result =
                reconcileScreenControlGrants(
                    store,
                    MobileExecutionCoordinator(store),
                    subject,
                    listOf(subject),
                    nowWallMs = 2_000L,
                    pauseStore = pauses,
                )
            assertTrue(intervened)
            assertNull(result.activeGrant)
            assertTrue(store.activeGrantsFor(subject).isEmpty())
        }
    }

    @Test
    fun pairingCleanupCannotRevokeANewDenialUnderTheOldId() {
        val paired = subject.copy(deviceId = "paired")
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        val winner = store.upsert(grant)
        var denial: MobileCapabilityGrant? = null
        store.addListener {
            if (it == paired && denial == null) {
                denial = store.upsert(winner.copy(duration = MobileGrantDuration.DENY, createdAtWallMs = 2_001L))
            }
        }
        val result =
            reconcileScreenControlGrants(
                store,
                MobileExecutionCoordinator(store),
                paired,
                listOf(paired, subject),
                nowWallMs = 2_000L,
                pauseStore = pauses,
            )
        assertNull(result.activeGrant)
        assertEquals(requireNotNull(denial), store.activeGrantsFor(subject).single())
        assertTrue(store.activeGrantsFor(paired).isEmpty())
    }

    @Test
    fun pairingDoesNotRecreateAGrantRevokedByATargetChangeListener() {
        val paired = subject.copy(deviceId = "paired")
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        val coordinator = MobileExecutionCoordinator(store)
        val winner = store.upsert(grant)
        val old = store.upsert(grant.copy(subject = paired, grantId = "old", createdAtWallMs = 500L))
        var revoked = false
        store.addListener {
            if (it == paired && !revoked && store.grantById(paired, old.grantId)?.isRevoked == true) {
                revoked = true
                coordinator.revokeGrant(subject, winner.grantId, 2_001L)
            }
        }
        val result =
            reconcileScreenControlGrants(
                store,
                coordinator,
                paired,
                listOf(paired, subject),
                nowWallMs = 2_000L,
                pauseStore = pauses,
            )
        assertTrue(revoked)
        assertNull(result.activeGrant)
        assertTrue(store.activeGrantsFor(subject).isEmpty())
        assertTrue(store.activeGrantsFor(paired).isEmpty())
    }

    @Test
    fun failedStopTransferDoesNotReplaceALegacyGrant() {
        assertStopTransferBlocked(legacy = true)
    }

    @Test
    fun failedStopTransferDoesNotRemoveATargetWithTheSameId() {
        assertStopTransferBlocked(legacy = false)
    }

    private fun assertStopTransferBlocked(legacy: Boolean) {
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        val paired = subject.copy(deviceId = "paired")
        val winner = store.upsert(grant.copy(dataScope = grant.dataScope.copy(allowSystemUiControl = legacy)))
        val existing = if (legacy) null else store.upsert(grant.copy(subject = paired, createdAtWallMs = 500L))
        val result =
            reconcileScreenControlGrants(
                store,
                MobileExecutionCoordinator(store),
                paired,
                listOf(paired, subject),
                nowWallMs = 2_000L,
                grantIdProvider = { "replacement" },
                stoppedKeyCheck = { policy, _ -> policy == winner },
                onPreserveStopped = { _, _, _, _ -> false },
            )
        assertNull(result.activeGrant)
        assertEquals(listOf(winner), store.activeGrantsFor(subject))
        assertEquals(listOfNotNull(existing), store.activeGrantsFor(paired))
    }

    @Test
    fun cleanupRetainsPausedGrantsUntilExpiryOrRevocationIsConfirmed() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        val original = store.upsert(grant)
        val owner = AutonomousGuideAuthorization(store, listOf(subject), subject, null, null, original)
        start(original).pause()
        owner.forgetIfRetired(pauses)
        assertTrue(start(original).isPaused)
        store.revokeGrant(subject, original.grantId)
        owner.forgetIfRetired(pauses)
        assertFalse(original.guidePauseKey() in saved)
        val timed =
            store.upsert(
                grant.copy(grantId = "timed", duration = MobileGrantDuration.TIMED_CUSTOM, expiresAtWallMs = 3_000L),
            )
        val timedOwner = AutonomousGuideAuthorization(store, listOf(subject), subject, null, null, timed)
        start(timed)
        timedOwner.forgetIfRetired(pauses, nowWallMs = 2_999L)
        assertTrue(timed.guidePauseKey() in evidence)
        timedOwner.forgetIfRetired(pauses, nowWallMs = 3_000L)
        assertFalse(timed.guidePauseKey() in evidence)
        assertFalse(timed.guidePauseKey() in saved)
    }

    @Test
    fun grantReplacementRevocationAndDenyInvalidateTheCachedSelection() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage())
        val first = store.upsert(grant)

        fun binding(current: MobileCapabilityGrant) = AutonomousGuideAuthorization(store, listOf(subject), subject, null, null, current)
        val initial = binding(first)

        fun authorized(auth: AutonomousGuideAuthorization) = auth.current(subject.accountIdentity, subject.botProfile)
        assertTrue(authorized(initial))
        assertFalse(initial.current("other-account", subject.botProfile))
        assertFalse(initial.current(subject.accountIdentity, "other-profile"))
        val restricted = store.upsert(first.copy(dataScope = first.dataScope.copy(screenAllowTextInput = false)))
        assertFalse(authorized(initial))
        assertTrue(authorized(binding(restricted)))
        store.upsert(grant.copy(grantId = "deny", duration = MobileGrantDuration.DENY))
        assertFalse(authorized(binding(restricted)))
        store.revokeGrant(subject, "deny")
        assertTrue(authorized(binding(restricted)))
        store.revokeGrant(subject, restricted.grantId)
        assertFalse(authorized(binding(restricted)))
    }
}
