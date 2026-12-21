package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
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
    fun offlineCheckpointRestoresOnlyMatchingRecordBeforeAttachment() =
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
                stop.copy(admission = "", submission = ""),
                stop.copy(generation = null, submission = ""),
                stop.copy(generation = -1),
            )) {
                bind(ignored)
                assertNull(current.pendingPhoneStop())
            }
            bind(stop)
            assertEquals(stop, current.pendingPhoneStop())
            assertTrue(stops.block(account.accountKey, requireNotNull(current.pendingPhoneStop())))
            val wire = AuthoritySocketFixture(stops = StoppedPhoneWork { prefs }, owner = account)
            val connection = wire.attach()
            assertNull(wire.socket.executionScope(target.sessionId))
            assertEquals(listOf("session.resume"), wire.methods)
            connection.close()
        }

    private fun snapshot(input: String): JSONObject {
        val row =
            JSONObject()
                .put("ref", JSONObject().put("session_id", "a").put("profile_id", "default"))
                .put("input_id", input)
                .put("admission_id", "turn")
                .put("execution_generation", 4)
                .put("status", "started")
        return JSONObject()
            .put("session_id", "a")
            .put("replay_epoch", "epoch")
            .put("last_sequence", 0)
            .put("running", true)
            .put("execution_generation", 4)
            .put("pending", JSONArray().put(row))
    }

    @Test
    fun anAuthorityHomeIsComparedToTheSnapshotAndNeverStored() {
        val data = snapshot("lost-input")
        val home = "/synthetic/home"
        data.put("info", JSONObject().put("profile_name", account.profile).put("profile_id", home))
        data
            .getJSONArray("pending")
            .getJSONObject(0)
            .getJSONObject("ref")
            .put("profile_id", home)
        assertEquals("lost-input", data.activePhoneSubmission(target))
        val record = StopRecord("default", "a", "epoch", "", null, "lost-input")
        assertTrue(stops.block(account.accountKey, record))
        assertTrue(stops.bind(account.accountKey, target, data.activePhoneSubmission(target)))
        assertFalse(prefs.all.toString().contains(home))
        data.getJSONObject("info").put("profile_id", "/synthetic/different-home")
        assertNull(data.activePhoneSubmission(target))
        data.getJSONObject("info").put("profile_id", home).put("profile_name", "other")
        assertNull(data.activePhoneSubmission(target))
    }

    @Test
    fun lostSubmitReceiptIsBoundBeforeTheFirstDeviceActionOnResume() =
        runBlocking {
            val record = StopRecord("default", "a", "epoch", "", null, "lost-input")
            assertTrue(stops.block(account.accountKey, record))
            val duplicateInput = snapshot("lost-input")
            duplicateInput.getJSONArray("pending").put(JSONObject().put("input_id", "lost-input"))
            val foreignProfile = snapshot("lost-input")
            foreignProfile
                .getJSONArray("pending")
                .getJSONObject(0)
                .getJSONObject("ref")
                .put("profile_id", "lily")
            val matched = snapshot("lost-input")
            for (data in listOf(duplicateInput, foreignProfile, snapshot("different"), matched)) {
                val wire = AuthoritySocketFixture(stops = StoppedPhoneWork { prefs }, owner = account)
                wire.resumeSnapshot = data
                val handle = wire.attach()
                try {
                    assertTrue(handle.ownsExecution(target))
                    assertEquals(data === matched, wire.socket.executionScope("a") == null)
                    assertEquals(listOf("session.resume"), wire.methods)
                } finally {
                    handle.close()
                }
            }
            assertTrue(StoppedPhoneWork { prefs }.blocks(account.accountKey, target))
            assertFalse(prefs.all.toString().contains("lost-input"))
        }

    @Test
    fun aStopAfterTheSnapshotStillMatchesOnlyItsOwnInput() =
        runBlocking {
            val record = StopRecord("default", "a", "epoch", "", null, "lost-input")
            val wire = AuthoritySocketFixture(stops = stops, owner = account)
            wire.resumeSnapshot = snapshot("lost-input")
            val handle = wire.attach()
            try {
                for (foreign in listOf(
                    record.copy(profile = "lily"),
                    record.copy(epoch = "another"),
                    record.copy(admission = "other"),
                    record.copy(generation = 3),
                    record.copy(submission = "other"),
                )) {
                    stops.block(account.accountKey, foreign)
                    wire.socket.cancelStoppedPhoneWork(foreign)
                    assertNotNull(wire.socket.executionScope("a"))
                }
                stops.block(account.accountKey, record)
                wire.socket.cancelStoppedPhoneWork(record)
                assertNull(wire.socket.executionScope("a"))
                wire.event("message.start", JSONObject(), source = target.copy(admission = NativeAdmission("new", 5)))
                assertNotNull(wire.socket.executionScope("a"))
            } finally {
                handle.close()
            }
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
