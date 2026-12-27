package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneControlReturnTest {
    private val owner = MobileGrantSubject("https://example.test", "account-a", "device-a", "writer")
    private val key = owner.storageKey()
    private val revision = 7
    private val now = 1_766_000_000_000L

    private fun paused(): List<Any> =
        requireNotNull(
            PhoneControlReturn(key, revision)
                .apply {
                    begin(now)
                    onPause()
                }.snapshot(),
        )

    @Test
    fun restoringARequestRequiresTheSameServerAccountDeviceBotAndLoginRevision() {
        val values = paused()
        assertEquals(listOf(key, revision, now, false), values)
        val others =
            listOf(
                owner.copy(serverOrigin = "https://another.test"),
                owner.copy(accountIdentity = "account-b"),
                owner.copy(deviceId = "device-b"),
                owner.copy(botProfile = "reader"),
            )
        for (other in others) {
            assertNull(PhoneControlReturn.restore(values, other.storageKey(), revision))
        }
        assertNull(PhoneControlReturn.restore(values, null, revision))
        assertNull(PhoneControlReturn.restore(values, key, revision + 1))
        assertNull(PhoneControlReturn.restore(values.dropLast(1), key, revision))
        val pending = requireNotNull(PhoneControlReturn.restore(values, key, revision))
        assertTrue(pending.resume(true, now + 2L))
        assertFalse(pending.resume(true, now + 3L))
        assertNull(pending.snapshot())
    }

    @Test
    fun initialResumeOrFailedNavigationCannotConsumeAnUnobservedReturn() {
        val pending = PhoneControlReturn(key, revision)
        assertFalse(pending.resume(true, now))
        pending.begin(now)
        assertNull(pending.snapshot())
        assertFalse(pending.resume(true, now + 1L))
        pending.clear()
        pending.onPause()
        assertFalse(pending.resume(true, now + 2L))
        assertNull(pending.snapshot())
        val absent = PhoneControlReturn(null, revision)
        absent.begin(now)
        absent.onPause()
        assertFalse(absent.resume(true, now + 1L))
    }

    @Test
    fun aDeclinedReturnCanShowAHintButCannotBecomeALaterGrant() {
        val pending = requireNotNull(PhoneControlReturn.restore(paused(), key, revision))
        assertFalse(pending.resume(false, now + 1L))
        assertTrue(pending.returnedWithoutAccessibility)
        val hint = requireNotNull(PhoneControlReturn.restore(requireNotNull(pending.snapshot()), key, revision))
        assertTrue(hint.returnedWithoutAccessibility)
        hint.onPause()
        assertFalse(hint.resume(true, now + 2L))
        assertFalse(hint.returnedWithoutAccessibility)
        assertNull(hint.snapshot())
    }

    @Test
    fun aClockRollbackOrExpiredRequestNeverEnablesOrSurvivesAnotherResume() {
        for (time in listOf(now - 1L, now + AWAITING_ACCESSIBILITY_TTL_MS + 1L)) {
            val pending = requireNotNull(PhoneControlReturn.restore(paused(), key, revision))
            assertFalse(pending.resume(true, time))
            assertNull(pending.snapshot())
            assertFalse(pending.resume(true, now + 100L))
        }
    }

    @Test
    fun revocationInAnotherWindowRetiresTheReturnEvenWhenThereWasNoGrantYet() {
        val local = owner.copy(deviceId = "fallback")
        val devices = listOf(owner, local)
        for (target in devices) {
            val memory = InMemoryMobileGrantStorage()
            val first = MobileGrantStore(memory) { now }
            val other = MobileGrantStore(memory) { now }
            val before = requireNotNull(first.phoneControlReviewKey(owner, devices))
            val receipt =
                PhoneControlReturn(before, revision).apply {
                    begin(now)
                    onPause()
                }
            val saved = requireNotNull(receipt.snapshot())
            other.revokeCapability(target, MobileCapability.CALENDAR)
            other.revokeCapability(target.copy(botProfile = "other"), MobileCapability.DEVICE_EXECUTION)
            assertEquals(before, first.phoneControlReviewKey(owner, devices))
            other.revokeCapability(target, MobileCapability.DEVICE_EXECUTION)
            val after = requireNotNull(first.phoneControlReviewKey(owner, devices))
            assertFalse(before == after)
            assertNull(PhoneControlReturn.restore(saved, after, revision))
            assertTrue(first.grantsFor(target, includeInactive = true).isEmpty())
        }
    }

    @Test
    fun removingChangingOrAddingADeviceOrGrantRequiresAnotherExplicitChoice() {
        val first = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val local = owner.copy(deviceId = "fallback")
        val devices = listOf(owner, local)
        val before = requireNotNull(first.phoneControlReviewKey(owner, devices))
        assertEquals(before, first.phoneControlReviewKey(owner, devices + owner))
        assertFalse(before == first.phoneControlReviewKey(owner, listOf(owner)))
        assertFalse(before == first.phoneControlReviewKey(owner, listOf(owner, local.copy(deviceId = "replacement"))))
        val grant = first.upsert(buildUnifiedPhoneControlGrant(local, now, "local-control"))
        val added = requireNotNull(first.phoneControlReviewKey(owner, devices))
        assertFalse(before == added)
        first.upsert(grant.copy(dataScope = grant.dataScope.copy(screenAllowTextInput = false)))
        val narrowed = requireNotNull(first.phoneControlReviewKey(owner, devices))
        assertFalse(added == narrowed)
        first.revokeSubject(owner)
        assertFalse(narrowed == first.phoneControlReviewKey(owner, devices))
        first.retire(owner)
        assertNull(first.phoneControlReviewKey(owner, devices))
        assertTrue(first.isGrantStillActive(local, grant.grantId, now))
    }

    @Test
    fun anOldGrantDetailMustNotIncludeTargetsBelongingToAnotherAccountServerOrBot() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val siblings =
            listOf(
                owner.copy(accountIdentity = "replacement"),
                owner.copy(serverOrigin = "https://another.example.test"),
                owner.copy(botProfile = "writer-2"),
            )
        for (foreign in siblings) {
            assertNull(store.phoneControlReviewKey(owner, listOf(owner, foreign)))
            assertNull(store.phoneControlReviewKey(owner, listOf(foreign)))
        }
        assertNull(store.phoneControlReviewKey(owner, emptyList()))
        assertNull(store.phoneControlReviewKey(owner, listOf(owner.copy(deviceId = "new-primary"), owner)))
    }

    @Test
    fun onlyStoppingTheReviewedGrantInvalidatesItsCapturedState() {
        val store = MobileGrantStore(InMemoryMobileGrantStorage()) { now }
        val devices = listOf(owner)
        store.upsert(buildUnifiedPhoneControlGrant(owner, now, "active"))
        val approved = requireNotNull(store.phoneControlReviewKey(owner, devices))
        val unrelated = store.phoneControlReviewKey(owner, devices) { it.grantId == "unrelated" }
        val stopped = store.phoneControlReviewKey(owner, devices) { it.grantId == "active" }
        assertEquals(approved, unrelated)
        assertFalse(approved == stopped)
        assertTrue(store.isGrantStillActive(owner, "active", now))
    }

    @Test
    fun revokeAllOnEmptyStoreInvalidatesPendingPhoneControlReturn() {
        val local = owner.copy(deviceId = "fallback")
        val devices = listOf(owner, local)
        val memory = InMemoryMobileGrantStorage()
        val first = MobileGrantStore(memory) { now }
        val other = MobileGrantStore(memory) { now }
        assertTrue(memory.namespaces().isEmpty())
        val before = requireNotNull(first.phoneControlReviewKey(owner, devices))
        val receipt =
            PhoneControlReturn(before, revision).apply {
                begin(now)
                onPause()
            }
        val saved = requireNotNull(receipt.snapshot())
        other.revokeAll(now + 10L)
        val after = requireNotNull(first.phoneControlReviewKey(owner, devices))
        assertFalse(before == after)
        assertNull(PhoneControlReturn.restore(saved, after, revision))
        assertTrue(memory.namespaces().isEmpty())
    }

    @Test
    fun resolvePhoneControlResumeRejectsClockRollbackDirectly() {
        for (badNow in listOf(now - 1L, 0L, -1L)) {
            val action =
                resolvePhoneControlResume(
                    awaitingAccessibility = true,
                    accessibilityEnabled = true,
                    awaitingStartedAtWallMs = now,
                    nowWallMs = badNow,
                )
            assertTrue(action.clearAwaiting)
            assertFalse(action.autoEnableNow)
            assertFalse(action.returnedWithoutAccessibility)
        }
    }

    @Test
    fun corruptGlobalRevocationMetadataFailsClosedAndSubsequentRevokeUsesFreshNonce() {
        val local = owner.copy(deviceId = "fallback")
        val devices = listOf(owner, local)
        val memory = InMemoryMobileGrantStorage()
        val store = MobileGrantStore(memory) { now }
        val before = requireNotNull(store.phoneControlReviewKey(owner, devices))
        store.revokeAll(now + 10L)
        val afterFirst = requireNotNull(store.phoneControlReviewKey(owner, devices))
        assertFalse(before == afterFirst)
        assertTrue(memory.write("__meta_global_revocation__", "{not-valid-json"))
        assertNull(store.phoneControlReviewKey(owner, devices))
        assertTrue(memory.write("__meta_global_revocation__", """{"revoke_all_generation":1,"revoke_all_nonce":""}"""))
        assertNull(store.phoneControlReviewKey(owner, devices))
        assertTrue(memory.write("__meta_global_revocation__", """{"revoke_all_generation":1,"revoke_all_nonce":123}"""))
        assertNull(store.phoneControlReviewKey(owner, devices))
        assertTrue(memory.write("__meta_global_revocation__", """{"revoke_all_generation":"1","revoke_all_nonce":"abc"}"""))
        assertNull(store.phoneControlReviewKey(owner, devices))
        assertTrue(memory.write("__meta_global_revocation__", """{"revoke_all_generation":-1,"revoke_all_nonce":"abc"}"""))
        assertNull(store.phoneControlReviewKey(owner, devices))
        store.revokeAll(now + 20L)
        val afterRecovery = requireNotNull(store.phoneControlReviewKey(owner, devices))
        assertFalse(before == afterRecovery)
        assertFalse(afterFirst == afterRecovery)
    }

    @Test
    fun revokeAllStillRevokesNamespacesWhenMetadataWriteFailsAndRejectsNegativeStart() {
        val backing = InMemoryMobileGrantStorage()
        val failingMeta =
            object : MobileGrantStorage by backing {
                override fun write(
                    namespace: String,
                    payload: String,
                ): Boolean = if (namespace == "__meta_global_revocation__") false else backing.write(namespace, payload)
            }
        val store = MobileGrantStore(failingMeta) { now }
        store.upsert(buildUnifiedPhoneControlGrant(owner, now, "active"))
        var threw = false
        try {
            store.revokeAll(now + 5L)
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue(store.activeGrantsFor(owner, now + 5L).isEmpty())
        val negativeStart =
            resolvePhoneControlResume(
                awaitingAccessibility = true,
                accessibilityEnabled = true,
                awaitingStartedAtWallMs = -1L,
                nowWallMs = now,
            )
        assertTrue(negativeStart.clearAwaiting)
        assertFalse(negativeStart.autoEnableNow)
    }
}
