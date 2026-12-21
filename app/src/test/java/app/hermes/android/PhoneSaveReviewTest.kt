package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneSaveReviewTest {
    private val owner = "owner-a"
    private val key = "temp-id"
    private val stage = "stage:$key"

    @Test
    fun processDeathDuringInstallationRetainsOneReviewForAllPossibleNames() {
        for (overwrite in listOf(false, true)) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val live = PhoneBackupRecords(prefs)
            live.begin(owner, stage)
            if (overwrite) live.begin(owner, key)
            live.prepareInstallation(owner, key)
            assertNull(live.pending(owner))
            val durable = prefs.all
            val cold = checkNotNull(phoneSaveReview(durable, owner))
            assertTrue(cold.scratch)
            assertEquals(overwrite, cold.backup)
            assertEquals(PhoneNameIssue.Unconfirmed, cold.issue)
            assertNull(phoneSaveReview(durable, "owner-b"))
            assertEquals(setOf(phoneTextDigest(owner), PhoneNameIssue.Unconfirmed.name), durable.values.toSet())
            if (overwrite) live.finish(key, true)
            live.finishStage(owner, key, true, PhoneRenameAttempt(), null)
            assertTrue(prefs.all.isEmpty())
        }
    }

    @Test
    fun journalFailureOrWrongOwnerStopsTheInstallationBeforeDispatch() {
        for (wrongOwner in listOf(false, true)) {
            var writes = 0
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs { ++writes != 2 }
            val live = PhoneBackupRecords(prefs)
            val installation = PhoneRenameAttempt()
            live.begin(owner, stage)
            val failure =
                runCatching {
                    live.prepareInstallation(if (wrongOwner) "owner-b" else owner, key)
                    installation.dispatch { Unit }
                }
            assertTrue(failure.isFailure)
            assertEquals(if (wrongOwner) 1 else 2, writes)
            assertFalse(installation.dispatched)
            live.finishStage(owner, key, true, installation, null)
            assertNull(live.pending(owner))
        }
    }

    @Test
    fun aLateRevocationOrSuccessfulVerificationClearsTheProvisionalReason() {
        for (sent in listOf(false, true)) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val live = PhoneBackupRecords(prefs)
            live.begin(owner, stage)
            live.prepareInstallation(owner, key)
            val installation = PhoneRenameAttempt()
            if (sent) {
                installation.dispatch { Unit }
                installation.verify { Unit }
            }
            live.finishStage(owner, key, sent, installation, null)
            assertNull(live.pending(owner)?.issue)
            if (!sent) {
                val review = checkNotNull(live.pending(owner))
                assertTrue(review.scratch)
                live.dismiss(owner, review)
            }
            assertTrue(prefs.all.isEmpty())
        }
    }

    @Test
    fun oneAcknowledgementClearsOnlyTheDisplayedSetFromTheSameAccount() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val records = PhoneBackupRecords(prefs)
        val edit = prefs.edit()
        edit.putString(key, phoneTextDigest(owner)).putString(stage, phoneTextDigest(owner)).apply()
        val before = checkNotNull(records.pending(owner))
        assertTrue(before.scratch && before.backup)
        assertNull(before.issue)
        prefs.edit().putString("reason:$stage", PhoneNameIssue.Unconfirmed.name).apply()
        val after = checkNotNull(records.pending(owner))
        records.dismiss(owner, before)
        records.dismiss("owner-b", after)
        assertEquals(after, records.pending(owner))
        records.dismiss(owner, after)
        assertTrue(prefs.all.isEmpty())
    }
}
