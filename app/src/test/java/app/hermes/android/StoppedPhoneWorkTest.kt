package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class StoppedPhoneWorkTest {
    private val account = NativeUploadOwner("synthetic-login", "default")
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val stops = StoppedPhoneWork { prefs }
    private val target = RunningTarget(account.profile, "a", "epoch", NativeAdmission("turn", 4))

    @Test
    fun resumedSocketRejectsTheOriginalExecutionBeforeReceiptAndAfterColdStart() =
        runBlocking {
            val original = AuthoritySocketFixture(stops = stops, owner = account)
            val handle = original.attach()
            assertNotNull(original.socket.executionScope(target.sessionId))
            handle.stopPhoneWork(target)
            assertNull(original.socket.executionScope(target.sessionId))
            original.socket.onFailure(original, IOException("network switched"), null)
            handle.close()
            for (store in listOf(stops, StoppedPhoneWork { prefs })) {
                val resumed = AuthoritySocketFixture(stops = store, owner = account)
                val connection = resumed.attach()
                try {
                    assertTrue(connection.ownsExecution(target))
                    assertNull(resumed.socket.executionScope(target.sessionId))
                    assertEquals(listOf("session.resume"), resumed.methods)
                } finally {
                    connection.close()
                }
            }
            assertEquals(1, prefs.all.size)
            assertFalse(prefs.all.toString().contains(account.accountKey))
            assertFalse(prefs.all.toString().contains(target.admission.id))
        }

    @Test
    fun everyScopeFieldIsRequiredAndNoNewExecutionRevivesAnOldOne() =
        runBlocking {
            assertTrue(stops.block(account.accountKey, target))
            val other = account.copy(profile = "lily")
            for ((owner, execution) in listOf(
                account.copy(accountKey = "another-login") to target,
                other to target.copy(profile = other.profile),
                account to target.copy(sessionId = "b"),
                account to target.copy(epoch = "next-epoch"),
                account to target.copy(admission = NativeAdmission("different", 4)),
                account to target.copy(admission = NativeAdmission("turn", 5)),
            )) {
                val wire = AuthoritySocketFixture(stops = stops, owner = owner, target = execution)
                val handle = wire.attach()
                try {
                    assertNotNull(wire.socket.executionScope(execution.sessionId))
                    wire.socket.cancelStoppedPhoneWork(target)
                    assertNotNull(wire.socket.executionScope(execution.sessionId))
                    handle.stopPhoneWork(execution)
                    assertNull(wire.socket.executionScope(execution.sessionId))
                } finally {
                    handle.close()
                }
            }
            assertTrue(StoppedPhoneWork { prefs }.blocks(account.accountKey, target))
        }

    @Test
    fun offlineCheckpointRestoresOnlyACompleteMatchingRecordBeforeAttachment() =
        runBlocking {
            val current =
                SessionState("slot").apply {
                    botProfile = "default"
                    sessionId = "a"
                }
            val stop = StopRecord("default", "a", "epoch", "turn", 4, "original")
            fun bind(record: StopRecord) {
                val encoded = listOf(SessionNotice(STOP_UNKNOWN, SessionIssue.Stop, record.key())).encodeNotices()
                current.feedback.bind(decodeSessionNotices(encoded))
            }
            for (ignored in listOf(
                stop.copy(profile = "lily"),
                stop.copy(sid = "other"),
                stop.copy(epoch = ""),
                stop.copy(admission = ""),
                stop.copy(generation = null),
                stop.copy(generation = -1),
            )) {
                bind(ignored)
                assertNull(current.pendingPhoneStop())
            }
            bind(stop)
            assertEquals(target, current.pendingPhoneStop())
            assertTrue(stops.block(account.accountKey, requireNotNull(current.pendingPhoneStop())))
            val wire = AuthoritySocketFixture(stops = StoppedPhoneWork { prefs }, owner = account)
            val connection = wire.attach()
            assertNull(wire.socket.executionScope(target.sessionId))
            assertEquals(listOf("session.resume"), wire.methods)
            connection.close()
        }

    @Test
    fun failedPersistenceStillRevokesThisProcessAndUnreadableStorageCannotGrant() {
        var durable = false
        val storage = ChatReadingPositionStoreTest.InMemoryReadingPrefs { durable }
        val store = StoppedPhoneWork { storage }
        assertFalse(store.block(account.accountKey, target))
        assertTrue(store.blocks(account.accountKey, target))
        durable = true
        assertTrue(store.block(account.accountKey, target))
        assertTrue(StoppedPhoneWork { storage }.blocks(account.accountKey, target))
        assertTrue(StoppedPhoneWork { throw IOException() }.blocks(account.accountKey, target))
    }
}
