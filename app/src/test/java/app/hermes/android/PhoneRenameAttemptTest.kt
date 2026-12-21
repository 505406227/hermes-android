package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class PhoneRenameAttemptTest {
    private class PlannedInterruption : RuntimeException()

    private val owner = "private-account"
    private val key = "random-id"
    private val stage = "stage:$key"

    @Test
    fun newFileLostDuringDispatchOrVerificationPreservesTheOriginalFailureAndOneLocalNotice() {
        val failures =
            listOf(
                FolderProblem("已停止共享", "Folder access ended"),
                SecurityException("private-path"),
                CancellationException("private-path"),
                PlannedInterruption(),
            )
        for (failure in failures) {
            for (duringDispatch in listOf(true, false)) {
                var writes = 0
                val prefs =
                    ChatReadingPositionStoreTest.InMemoryReadingPrefs {
                        writes++
                        true
                    }
                val records = PhoneBackupRecords(prefs)
                records.begin(owner, stage)
                val installation = PhoneRenameAttempt()
                val stopped =
                    runCatching {
                        installation.dispatch {
                            if (duringDispatch) throw failure
                            "private-path"
                        }
                        installation.verify<Unit> { throw failure }
                    }.exceptionOrNull()
                assertSame(failure, stopped)
                assertTrue(installation.unconfirmed)
                records.finishStage(owner, key, true, installation, (stopped as? FolderProblem)?.nameIssue)
                assertEquals(2, writes)
                val cold = PhoneBackupRecords(prefs)
                val reminder = "rename:$key"
                assertEquals(reminder, cold.unresolved(owner))
                assertEquals(PhoneNameIssue.Unconfirmed, cold.pending(owner)?.issue)
                assertNull(cold.unresolved("other"))
                assertEquals(setOf(reminder, "reason:$reminder"), prefs.all.keys)
                assertEquals(setOf(phoneTextDigest(owner), PhoneNameIssue.Unconfirmed.name), prefs.all.values.toSet())
                cold.dismiss(owner, checkNotNull(cold.pending(owner)))
                assertTrue(prefs.all.isEmpty())
            }
        }
    }

    @Test
    fun losingAccessBeforeDispatchOrAfterVerificationDoesNotInventAnInstallation() {
        for (completed in listOf(false, true)) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val records = PhoneBackupRecords(prefs)
            records.begin(owner, stage)
            val installation = PhoneRenameAttempt()
            val revoked = SecurityException()
            val stopped =
                runCatching {
                    if (completed) {
                        installation.dispatch { Unit }
                        assertEquals("checked", installation.verify { "checked" })
                    }
                    throw revoked
                }.exceptionOrNull()
            assertSame(revoked, stopped)
            assertEquals(completed, installation.verified)
            assertFalse(installation.unconfirmed)
            records.finishStage(owner, key, true, installation, null)
            assertTrue(prefs.all.isEmpty())
        }
    }

    @Test
    fun interruptedBackupThenVerifiedRestorationLeavesNoPendingInstallation() {
        val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
        val records = PhoneBackupRecords(prefs)
        records.begin(owner, stage)
        records.begin(owner, key)
        val backup = PhoneRenameAttempt()
        backup.dispatch { Unit }
        val stopped = PlannedInterruption()
        assertSame(stopped, runCatching { backup.verify<Unit> { throw stopped } }.exceptionOrNull())
        val restoration = PhoneRenameAttempt()
        restoration.dispatch { Unit }
        restoration.verify { Unit }
        assertFalse(backup.backupResolved(restoration) { false })
        records.finish(key, backup.backupResolved(restoration) { true })
        records.finishStage(owner, key, true, PhoneRenameAttempt(), PhoneNameIssue.Unconfirmed)
        assertNull(PhoneBackupRecords(prefs).unresolved(owner))
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun aNameAloneCannotConfirmRestorationOfAChangedOrUnavailableBackup() {
        val notSent = PhoneRenameAttempt()
        assertTrue(notSent.backupResolved(PhoneRenameAttempt()) { error("nothing to restore") })
        for (beganRestore in listOf(false, true)) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val records = PhoneBackupRecords(prefs)
            records.begin(owner, stage)
            records.begin(owner, key)
            val backup = PhoneRenameAttempt()
            backup.dispatch { Unit }
            val restoration = PhoneRenameAttempt()
            if (beganRestore) restoration.dispatch { Unit }
            val resolved = backup.backupResolved(restoration) { error("unverified restore") }
            assertFalse(resolved)
            records.finish(key, resolved)
            records.finishStage(owner, key, true, PhoneRenameAttempt(), null)
            assertEquals(key, PhoneBackupRecords(prefs).unresolved(owner))
            assertEquals(setOf(key), prefs.all.keys)
        }
    }

    @Test
    fun retainTheBackupAndOnlyAddAReasonWhenTheInstallationWasNotVerified() {
        for (completed in listOf(false, true)) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val records = PhoneBackupRecords(prefs)
            records.begin(owner, stage)
            records.begin(owner, key)
            val installation = PhoneRenameAttempt()
            installation.dispatch { Unit }
            if (completed) installation.verify { Unit }
            records.finish(key, false)
            records.finishStage(owner, key, true, installation, null)
            val cold = PhoneBackupRecords(prefs)
            assertEquals(key, cold.unresolved(owner))
            assertEquals(if (completed) null else PhoneNameIssue.Unconfirmed, cold.pending(owner)?.issue)
            cold.dismiss(owner, checkNotNull(cold.pending(owner)))
            assertTrue(prefs.all.isEmpty())
        }
    }

    @Test
    fun unverifiedInstallationSurvivesRollbackAndUsesTheScratchRecordIfAvailable() {
        for (removed in listOf(false, true)) {
            val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val records = PhoneBackupRecords(prefs)
            records.begin(owner, stage)
            records.begin(owner, key)
            val backup = PhoneRenameAttempt()
            backup.dispatch { Unit }
            backup.verify { Unit }
            val installation = PhoneRenameAttempt()
            installation.dispatch { Unit }
            val restoration = PhoneRenameAttempt()
            restoration.dispatch { Unit }
            restoration.verify { Unit }
            records.finish(key, backup.backupResolved(restoration) { true })
            records.finishStage(owner, key, removed, installation, PhoneNameIssue.Occupied)
            val cold = PhoneBackupRecords(prefs)
            val reminder = if (removed) "rename:$key" else stage
            assertEquals(reminder, cold.unresolved(owner))
            assertEquals(PhoneNameIssue.Unconfirmed, cold.pending(owner)?.issue)
            cold.dismiss(owner, checkNotNull(cold.pending(owner)))
            assertNull(cold.unresolved(owner))
        }
    }
}
