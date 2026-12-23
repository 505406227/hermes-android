package app.hermes.android

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ArtifactIdentityPersistenceTest {
    @get:Rule val files = TemporaryFolder()

    private val scope = ArtifactSession("local", "https://example.invalid", "rose", "sid")
    private val profile = scope.profile
    private val account = scope.account
    private val prefix = botPreferencePrefix(account)
    private val media = "MEDIA:/workspace/plan.md"
    private val body = "我的原文"
    private val diagram = "```mermaid\ngraph LR\nA --> B\n```"
    private val history = profileSessionKey(profile, scope.sessionId)

    private fun note(
        owner: String = "",
        bot: String = profile,
    ): SafeLibraryArtifact {
        val message = ChatMsg("assistant", listOf(Part.Text(body)), serverId = 10L, sentAt = 15L)
        return requireNotNull(keptPrivateText(bot, "sid", "记录", message, body)).copy(indexOwner = owner)
    }

    private fun rows(device: Context): List<JSONObject> {
        val prefs = device.accountPreferences("library_artifacts", account)
        val saved = JSONArray(requireNotNull(prefs.getString(prefix + "items_v1", null)))
        return List(saved.length()) { saved.getJSONObject(it) }.filter { it.getString("profile") == profile }
    }

    /** The second file can fail after the first file reached disk. Its failed edit
     * also changes the preferences map, as it does on Android. */
    private class CardFailure(
        private val device: DeliveryPersistenceTest.Device,
        account: String,
    ) : ContextWrapper(device) {
        private val original = device.accountPreferences("artifact_discovery", account)
        var fail = false
        private val cards =
            object : SharedPreferences by original {
                override fun edit(): SharedPreferences.Editor {
                    val editor = original.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun commit(): Boolean {
                            if (fail) {
                                fail = false
                                device.failures = 1
                            }
                            return editor.commit()
                        }
                    }
                }
            }

        override fun getApplicationContext(): Context = this

        override fun getFilesDir(): File = device.filesDir

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            val prefs = device.getSharedPreferences(name, mode)
            return if (prefs === original) cards else prefs
        }
    }

    @Test fun eitherCommitFailurePreservesBothSnapshotsAndOnlyAnExplicitColdRetryFinishes() {
        for (failCards in listOf(false, true)) {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val context = CardFailure(device, account)
            val actions = ProfileArtifacts(context, account, scope.server)
            val index = LibraryArtifactIndex(context, account)
            val tracker = ArtifactDiscoveryTracker(context, account)
            val sibling = scope.copy(profile = "lily")
            val old = tracker.recordMessage(scope, "here", media, messageId = 8L).single()
            val other = tracker.recordMessage(sibling, "here", media, messageId = 8L).single()
            assertTrue(index.keepFromMessage(note()))
            assertTrue(index.keepFromMessage(note(bot = "lily")))
            requireNotNull(actions.beginReview(profile))
            val held = requireNotNull(actions.heldIdentity(profile))
            val before = listOf("library_artifacts", "artifact_discovery").associateWith { context.accountPreferences(it, account).all }
            if (failCards) context.fail = true else device.failures = 1
            assertFalse(actions.continueAsNew(profile, held))
            assertFalse(context.fail)
            assertTrue(actions.pending(profile))
            assertTrue(index.unsettledOwners(profile).isEmpty())
            assertSame(other, tracker.get(sibling, other.slug))
            val cold = device.reboot()
            for ((store, contents) in before) {
                assertEquals(contents, context.accountPreferences(store, account).all)
                assertEquals(contents, cold.accountPreferences(store, account).all)
            }
            val raw =
                ArtifactDiscoveryTracker(
                    cold.accountPreferences("artifact_discovery", account),
                    account,
                    evidence = DeliveryEvidence(cold, account, "artifact-sessions"),
                )
            assertEquals(old, raw.get(scope, old.slug))
            val reopened = ProfileArtifacts(cold, account, scope.server)
            val fresh = LibraryArtifactIndex(cold, account)
            reopened.verified(setOf(profile, sibling.profile))
            assertTrue(reopened.pending(profile))
            assertFalse(reopened.continueAsNew(profile, held))
            val choice = requireNotNull(reopened.heldIdentity(profile))
            assertTrue(reopened.continueAsNew(profile, choice))
            assertFalse(reopened.pending(profile))
            assertNull(raw.get(scope, old.slug))
            assertEquals(other, raw.get(sibling, other.slug))
            assertEquals(listOf(note(bot = "lily")), fresh.all())
            assertEquals(listOf(choice.owner), fresh.unsettledOwners(profile))
            assertEquals(body, rows(cold).single().getString("payload_text"))
        }
    }

    @Test fun interruptedProofWriteKeepsTheOriginalHoldAndReusesTheStagedReplacementOnExplicitRetry() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val actions = ProfileArtifacts(device, account, scope.server)
        val index = LibraryArtifactIndex(device, account)
        assertTrue(index.keepFromMessage(note()))
        val request = requireNotNull(actions.beginReview(profile))
        val held = requireNotNull(actions.heldIdentity(profile))
        // Fail the final proof update in the isolated test directory after preferences have committed.
        val directory = File(device.filesDir, "delivery-evidence/${phoneTextDigest(account)}/library-owners")
        val blocker = File(directory, phoneTextDigest("retired:$profile"))
        assertTrue(blocker.mkdir())
        val marker = File(blocker, "occupied")
        assertTrue(marker.createNewFile())
        assertFalse(actions.continueAsNew(profile, held))
        assertFalse(actions.releaseRejected(profile, request))
        assertTrue(index.unsettledOwners(profile).isEmpty())
        assertNull(index.sourceOwner(profile))
        val cold = device.reboot()
        val reopened = ProfileArtifacts(cold, account, scope.server)
        val fresh = LibraryArtifactIndex(cold, account)
        val raw = cold.accountPreferences("library_artifacts", account)
        val staged = JSONObject(requireNotNull(raw.getString(prefix + "library_owners_v1", null))).getString(profile)
        assertNotEquals(held.owner, staged)
        assertTrue(marker.delete())
        assertTrue(blocker.delete())
        reopened.verified(setOf(profile))
        assertNull(fresh.sourceOwner(profile))
        val again = requireNotNull(reopened.heldIdentity(profile))
        assertEquals(held.owner, again.owner)
        assertTrue(reopened.continueAsNew(profile, again))
        assertEquals(staged, fresh.sourceOwner(profile))
        assertEquals(listOf(held.owner), fresh.unsettledOwners(profile))
        assertFalse(fresh.keepFromMessage(note()))
        assertTrue(fresh.keepFromMessage(note(staged)))
        val saved = rows(cold)
        assertEquals(setOf("", staged), saved.map { it.optString("index_owner") }.toSet())
        assertTrue(saved.all { it.getString("payload_text") == body })
    }

    @Test fun olderRetirementsStaySeparateAndStaleCardsCannotBeAdoptedWithAnIntactSessionReceipt() =
        runBlocking {
            val device = DeliveryPersistenceTest.Device(files.newFolder())
            val tracker = ArtifactDiscoveryTracker(device, account)
            val index = LibraryArtifactIndex(device, account)
            val old = tracker.recordMessage(scope, "here", media, messageId = 8L).single()
            val ticket = tracker.capture(scope)
            assertTrue(index.keepFromMessage(note()))
            // Simulate an interrupted directory restriction. The discovery file and its receipt still exist.
            index.retireProfile(profile)
            index.verifiedProfiles(setOf(profile))
            val owner = requireNotNull(index.sourceOwner(profile))
            assertFalse(ticket())
            assertNull(tracker.get(scope, old.slug))
            assertNull(ArtifactDiscoveryTracker(device.reboot(), account).get(scope, old.slug))
            assertFalse(tracker.setDismissed(old, true))
            val row = ChatMsg("assistant", listOf(Part.Text(media)), serverId = 8L)
            assertTrue(tracker.observe(scope, "here", listOf(row)) { true }.isEmpty())
            val wrong = row.withArtifactSource(owner, profileSessionKey(profile, "different"))
            assertTrue(tracker.observe(scope, "here", listOf(wrong)) { true }.isEmpty())
            val current = row.withArtifactSource(owner, history)
            val fresh = tracker.observe(scope, "here", listOf(current)) { true }.single()
            assertEquals(1, fresh.versions.size)
            assertEquals(owner, fresh.indexOwner)
            assertNotEquals(old.key, fresh.key)
            val export =
                DiscoveredArtifactCandidate(
                    "paper",
                    "paper.pdf",
                    ArtifactFilterKind.FILE,
                    ArtifactSourceKind.REPORT_EXPORT,
                    path = "/workspace/paper.pdf",
                    contentHash = "published",
                )
            assertTrue(tracker.recordCandidates(scope, "here", listOf(export)).isEmpty())
            assertTrue(tracker.recordCandidates(scope, "here", listOf(export), source = old).isEmpty())
            val report = tracker.recordCandidates(scope, "here", listOf(export), source = fresh).single()
            assertEquals(owner, report.indexOwner)
            assertFalse(tracker.setDismissed(old, true))
            assertEquals(fresh, ArtifactDiscoveryTracker(device.reboot(), account).get(scope, old.slug))
            assertTrue(index.keepFromMessage(note(owner)))
            val actions = ProfileArtifacts(device, account, scope.server)
            requireNotNull(actions.beginReview(profile))
            assertTrue(actions.continueAsNew(profile, requireNotNull(actions.heldIdentity(profile))))
            assertEquals(listOf(owner), index.unsettledOwners(profile))
            val saved = rows(device)
            assertEquals(2, saved.size)
            assertFalse(saved.single { !it.has("index_owner") }.optBoolean("unsettled"))
            assertTrue(saved.single { it.optString("index_owner") == owner }.getBoolean("unsettled"))
            assertTrue(tracker.observe(scope, "here", listOf(current)) { true }.isEmpty())
        }

    @Test fun twoControllersCanOnlyCommitTheSameReviewOnce() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val index = LibraryArtifactIndex(device, account)
        assertTrue(index.keepFromMessage(note()))
        val first = ProfileArtifacts(device, account, scope.server)
        val second = ProfileArtifacts(device, account, scope.server)
        requireNotNull(first.beginReview(profile))
        val choices = listOf(first, second).map { it to requireNotNull(it.heldIdentity(profile)) }
        val pool = Executors.newFixedThreadPool(2)
        val start = CyclicBarrier(2)
        try {
            val results =
                choices.map { (actions, held) ->
                    pool.submit<Boolean> {
                        start.await(5, TimeUnit.SECONDS)
                        actions.continueAsNew(profile, held)
                    }
                }
            assertEquals(1, results.count { it.get(10, TimeUnit.SECONDS) })
            val current = requireNotNull(index.sourceOwner(profile))
            assertTrue(current.isNotBlank())
            assertEquals(listOf(choices.first().second.owner), index.unsettledOwners(profile))
            assertEquals(current, LibraryArtifactIndex(device.reboot(), account).sourceOwner(profile))
            assertEquals(body, rows(device).single().getString("payload_text"))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun privateAndHostedHistoryNeedAnOriginalMatchingSourceAfterRegrant() {
        val device = DeliveryPersistenceTest.Device(files.newFolder())
        val index = LibraryArtifactIndex(device, account)
        val room = HostedGroupRoom(profile, "group", "组", listOf(HostedGroupMember(profile)), true, 1L)
        val event = HostedGroupEvent(1L, "event", profile, "成员", diagram, false, "", emptyList(), memberReply = true)
        val message = SessionMessage("assistant", diagram, serverId = 9L)

        fun deliveries(row: SessionMessage) = index.sessionDeliveries(profile, "sid", "记录", listOf(row))
        val allowed = setOf(profile)
        assertEquals(1, deliveries(message).size)
        assertEquals(1, index.groupDeliveries(room, listOf(event), allowed).size)
        index.retireProfile(profile)
        index.verifiedProfiles(allowed)
        val next = requireNotNull(index.sourceOwner(profile))
        assertTrue(deliveries(message).isEmpty())
        assertTrue(deliveries(message.withSourceOwner(next, profileSessionKey(profile, "different"))).isEmpty())
        assertEquals(next, deliveries(message.withSourceOwner(next, history)).single().indexOwner)
        assertTrue(index.groupDeliveries(room, listOf(event), allowed).isEmpty())
        assertFalse(index.keepGroupMessage(room, event, null, allowed))
        val latest = event.copy(sourceOwner = next)
        assertEquals(next, index.groupDeliveries(room, listOf(event, latest), allowed).single().indexOwner)
        assertTrue(index.keepGroupMessage(room, latest, null, allowed))
    }
}
