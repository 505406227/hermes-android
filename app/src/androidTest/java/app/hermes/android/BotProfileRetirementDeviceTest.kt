package app.hermes.android

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests actual app-private persistence with a unique owner. No provider, calendar or server is used. */
class BotProfileRetirementDeviceTest {
    @Test
    fun lateRegistrationAndOldReceiptCannotCrossRetirementAndExplicitEmptyRePair() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "account-" + UUID.randomUUID().toString().padEnd(43, 't')
        val account = AccountStorageScope.registered(id)
        val binding = MobileBinding("local-fixture", "test".repeat(10))
        val old = MobileGrantSubject("https://retired.invalid", id, binding.id, "planner")
        val sibling = old.copy(botProfile = "another")
        val repository = MobileGrantStore.forContext(app)
        val origin = old.normalizedOrigin
        val exit = MobileProfileExit(origin, id) { it == old.botProfile }
        fun registration(profile: String) =
            MobileRegistration(app, account, profile, false, MobileProfileSessions.capture(origin, id, profile))
        val staleRegistration = registration(old.botProfile)
        val oldReceipts = MobileReceiptLog(app, account, old.botProfile)
        fun grant(subject: MobileGrantSubject) = MobileCapabilityGrant(
            subject = subject,
            capability = MobileCapability.CALENDAR,
            allowedOperations = setOf(MobileOperationType.READ),
            dataScope = MobileDataScope(calendarIds = setOf("fixture")),
            confirmationMode = MobileConfirmationMode.AUTO_IN_SCOPE,
            duration = MobileGrantDuration.PERSISTENT_UNTIL_REVOKED,
            allowBackground = true,
            createdAtWallMs = System.currentTimeMillis(),
        )
        try {
            val otherGrant = repository.upsert(grant(sibling))
            repository.upsert(grant(old))
            registration(sibling.botProfile).run {
                prepare(binding.id, withdrawing = false)
                acknowledge(binding.id, withdrawn = false)
            }
            staleRegistration.prepare(binding.id, withdrawing = false)
            val task = MobileTask("old", "lease", "calendar.events", JSONObject())
            val answer = JSONObject().put("status", "succeeded")
            oldReceipts.prepare(binding, task, answer)
            app.retireMobileProfiles(exit)
            assertTrue(runCatching { staleRegistration.acknowledge(binding.id, withdrawn = false) }.isFailure)
            assertTrue(registration(sibling.botProfile).registered)
            val reopened = MobileGrantStore.forContext(app)
            assertTrue(reopened.isGrantStillActive(sibling, otherGrant.grantId))
            assertTrue(reopened.isRequestRevoked(old, task.id))
            assertTrue(reopened.activeGrantsFor(old).isEmpty())
            val pairing = registration(old.botProfile)
            assertTrue(pairing.retired)
            assertNull(pairing.deviceId)
            assertTrue(runCatching { pairing.prepare(binding.id, withdrawing = false) }.isFailure)
            assertTrue(reopened.resetRetiredPairing(old, pairing.retired))
            val epoch = reopened.subjectGenerationFor(old)
            pairing.prepare(binding.id, withdrawing = false, resetting = true)
            assertTrue(registration(old.botProfile).retired)
            assertNull(registration(old.botProfile).deviceId)
            assertTrue(ConnectorWireRegistration.fromActiveGrants(reopened.activeGrantsFor(old)).grants.isEmpty())
            pairing.acknowledge(binding.id, withdrawn = false) { reopened.pairedEmpty(old, epoch) }
            assertTrue(pairing.registered)
            assertTrue(MobileGrantStore.forContext(app).activeGrantsFor(old).isEmpty())
            assertTrue(runCatching { oldReceipts.prepare(binding, task, answer) }.isFailure)
            assertFalse(MobileReceiptLog(app, account, old.botProfile).hasPending)
            assertTrue(registration(sibling.botProfile).registered)
            assertTrue(MobileGrantStore.forContext(app).isGrantStillActive(sibling, otherGrant.grantId))
        } finally {
            MobileProfileSessions.retire(MobileProfileExit(origin, id) { true })
            val policies = SharedPreferencesMobileGrantStorage(app)
            for (subject in listOf(old, sibling)) {
                policies.remove(subject.storageKey())
                val key = UUID.nameUUIDFromBytes(subject.storageKey().encodeToByteArray())
                app.deleteSharedPreferences(accountPreferenceName("mobile_grant_policy_v2", key))
            }
            app.deleteSharedPreferences(accountPreferenceName("calendar_registration", UUID.nameUUIDFromBytes(id.encodeToByteArray())))
        }
    }
}
