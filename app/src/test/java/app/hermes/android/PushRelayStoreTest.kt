package app.hermes.android

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.spec.SecretKeySpec

class PushRelayStoreTest {
    private val install = "a".repeat(64)
    private val target = RelayTarget(install, "https://relay.invalid/app".toHttpUrl())
    private val flags = RelayFlags(true, true)
    private var durable = true
    private val memory = ChatReadingPositionStoreTest.InMemoryReadingPrefs { durable }
    private val cancelled = mutableListOf<String>()

    private fun cold() = PushRelayStore(memory, cancel = { cancelled.add(it) })

    private val store = cold()

    private fun registration(
        profile: String = "rose",
        account: String = "owner",
    ) = RelayRegistration(relayNonce(), profile, relayScope(account, profile, install), target, flags)

    private fun activate(pending: RelayRegistration = registration()): RelayRegistration {
        assertTrue(store.reserve(pending))
        return store.activate(pending)
    }

    private fun event(
        id: Int,
        prompt: Boolean = false,
    ) = RelayEvent(
        phoneTextDigest(id.toString()),
        "session",
        if (prompt) "clarify" else "reply",
        id.toLong(),
        990,
        1100,
    )

    private fun ready(vararg events: RelayEvent) = RelayPage(1000, 0, events.associateWith { RelayDisposition.Ready })

    @Test
    fun independentBindingsDoNotShareKeysOrRecoverAnOldAuthorization() {
        val rose = activate()
        val lily = activate(registration(profile = "lily"))
        val otherLogin = activate(registration(account = "other"))
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "HmacSHA256")
        val credential = RelayKeys.derive(key, rose)
        assertTrue(relayCode.matches(credential))
        assertNotEquals(credential, RelayKeys.derive(key, lily))
        assertNotEquals(credential, RelayKeys.derive(key, otherLogin))
        assertFalse(memory.all.toString().contains(credential))
        assertFalse(memory.all.toString().contains("owner"))
        assertFalse(store.reserve(registration()))
        val closing = requireNotNull(store.retire(rose.device))
        val next = activate()
        val fresh = cold()
        assertNotEquals(credential, RelayKeys.derive(key, next))
        assertFalse(fresh.current(rose))
        assertTrue(fresh.current(lily))
        assertTrue(fresh.current(next))
        assertTrue(fresh.current(otherLogin))
        assertTrue(fresh.current(closing))
        assertTrue(fresh.forget(closing))
        assertTrue(fresh.current(next))
    }

    @Test
    fun stalePageCannotRepublishAfterDisableOrOverwriteReplacementFid() {
        val first = activate()
        val config = RelayFirebase("unit-test", "1:123456:android:0123456789abcdef", "AIza" + "x".repeat(35), "app.hermes.android")
        val firstFid = store.update(first, firebase = config, fid = "a".repeat(22))
        val rotated = store.update(firstFid, fid = "b".repeat(22))
        assertTrue(runCatching { store.markSynced(firstFid) }.isFailure)
        assertTrue(runCatching { store.merge(firstFid, ready(event(1)), 1000) }.isFailure)
        val disabled = store.update(rotated, RelayFlags(true, false))
        val pending = cold().update(disabled, flags)
        assertFalse(pending.flags.requests)
        val committed = store.markSynced(pending)
        val reenabled = cold().update(committed, flags)
        assertTrue(reenabled.flags.requests)
        assertEquals("b".repeat(22), reenabled.fid)
        assertTrue(reenabled.revision > disabled.revision)
        assertFalse(store.current(disabled))
        val retired = requireNotNull(store.retire(first.device))
        assertNull(retired.firebase)
        assertNull(retired.fid)
        assertFalse(memory.all.toString().contains("b".repeat(22)))
        assertTrue(runCatching { store.update(reenabled, flags) }.isFailure)
    }

    @Test
    fun aColdClickIsSingleUseAndReadingOnlyTheCapturedSnapshotLeavesNewArrivals() {
        val device = activate()
        val firstEvent = event(1)
        val fresh = store.merge(device, ready(firstEvent), 1000).single()
        val stamp = relayStamp(device.scope, "session", "row:72")
        val first = requireNotNull(store.bind(device, fresh, stamp, 1000))
        val posted = requireNotNull(store.publish(device, requireNotNull(store.beginClaim(device, first))) { true })
        assertTrue(posted.posted)
        val token = requireNotNull(posted.token)
        val reopened = cold()
        val consumed = requireNotNull(reopened.take(device, token))
        assertNull(cold().take(device, token))
        assertFalse(reopened.visible(device, posted))
        val second = event(2, prompt = true)
        val newer = reopened.merge(device, ready(firstEvent, second), 1000).single()
        assertEquals(second, newer.event)
        assertTrue(reopened.seen(device, false, setOf(stamp), 1000))
        assertFalse(reopened.visible(device, consumed))
        assertTrue(reopened.visible(device, newer))
        reopened.posted(posted)
        val historical = cold().items(device.device).single { it.event == firstEvent }
        assertTrue(historical.read && historical.confirmed)
        val status = RelayPage(1000, 0, mapOf(firstEvent to RelayDisposition.Read))
        reopened.merge(device, status, 1000)
        assertEquals(listOf(newer), cold().items(device.device))
        assertEquals(listOf(token), cancelled)
    }

    @Test
    fun revocationAndOtherDeviceReadsRemoveOnlyTheRelevantNotificationAndGroupQueue() {
        val first = activate()
        val other = activate(registration(profile = "lily"))
        val event = event(1)
        val a = store.merge(first, ready(event), 1000).single()
        val b = store.merge(other, ready(event), 1000).single()
        val publishedA = requireNotNull(store.publish(first, requireNotNull(store.beginClaim(first, a))) { true })
        val publishedB = requireNotNull(store.publish(other, requireNotNull(store.beginClaim(other, b))) { true })
        store.merge(other, RelayPage(1000, 0, mapOf(event to RelayDisposition.Read)), 1000)
        assertEquals(listOf(publishedB.token), cancelled)
        assertTrue(store.visible(first, publishedA))
        assertTrue(store.enqueueLocal(first, "group-A"))
        assertTrue(store.enqueueLocal(other, "group-B"))
        store.retire(first.device)
        assertEquals(listOf(publishedB.token, publishedA.token), cancelled)
        assertTrue(cold().local(first, 1000).isEmpty())
        assertEquals(listOf("group-B"), cold().local(other, 1000).map { it.key })
        assertNull(cold().take(first, requireNotNull(publishedA.token)))
    }

    @Test
    fun failureToPersistBeforePostingOrLosingADeviceGrantPreventsDelivery() {
        val device = activate()
        val item = store.merge(device, ready(event(1)), 1000).single()
        durable = false
        assertNull(store.beginClaim(device, item))
        durable = true
        val disabled = store.update(device, RelayFlags(false, true))
        assertFalse(store.current(device))
        assertTrue(store.current(disabled))
        assertNull(store.beginClaim(device, item))
        assertTrue(cold().items(device.device).isEmpty())
    }

    @Test
    fun aLostClaimOrDefiniteRefusalBeforeNotifyCanOnlyResumeTheSameAttempt() {
        val device = activate()
        val event = event(2, prompt = true)
        val item = store.merge(device, ready(event), 1000).single()
        val first = requireNotNull(store.beginClaim(device, item))
        val mine = RelayPage(1000, 0, mapOf(event to RelayDisposition.Mine))
        assertEquals(first, cold().merge(device, ready(event), 1000).single())
        assertEquals(first, cold().merge(device, mine, 1000).single())
        assertNull(cold().beginClaim(device, item))
        assertNull(store.publish(device, first) { false })
        val resumed = cold().merge(device, mine, 1000).single()
        assertEquals(first, resumed)
        val accepted = requireNotNull(cold().publish(device, resumed) { true })
        assertEquals(first.attempt, accepted.attempt)
        assertTrue(cold().merge(device, mine, 1000).isEmpty())
        assertNull(cold().publish(device, resumed) { error("duplicate") })
        store.prune(device.device, 1100)
        assertTrue(cold().items(device.device).isEmpty())
    }

    @Test
    fun aCrashInsideNotifyRequiresSystemEvidenceAndCannotReplay() {
        val device = activate()
        val event = event(7)
        val first = store.merge(device, ready(event), 1000).single()
        val reserved = requireNotNull(store.beginClaim(device, first))
        assertTrue(runCatching { store.publish(device, reserved) { error("binder reply lost") } }.isFailure)
        val saved = cold().items(device.device).single()
        assertFalse(saved.posted)
        assertTrue(cold().merge(device, RelayPage(1000, 0, mapOf(event to RelayDisposition.Mine)), 1000).isEmpty())
        assertNull(cold().beginClaim(device, saved))
        val published = requireNotNull(cold().confirmPublished(device, saved))
        assertEquals(reserved.attempt, published.attempt)
        assertTrue(published.posted)
        assertNull(cold().confirmPublished(device, saved))
    }

    @Test
    fun togglingWhileTheFirstBotIsBlockedCannotRetireTheOtherBot() {
        val a = activate()
        val b = activate(registration("lily"))
        val retained = store.merge(b, ready(event(3, prompt = true)), 1000).single()
        val queue = store.all()
        val changed = RelayFlags(false, true)
        val nextA = store.update(a, changed)
        val nextB = store.update(b, changed)
        for (old in queue) assertNull(store.retire(old))
        assertEquals(nextA, cold().latest(a.device))
        assertEquals(nextB, cold().latest(b.device))
        assertTrue(cold().visible(nextB, retained))
        assertTrue(cold().current(nextA))
        assertEquals(RelayStage.Retiring, cold().retire(nextB)?.stage)
    }

    @Test
    fun aVisibleRowCanPrecedeDiscoveryAndNeverConsumesTheNextOrAnotherBot() {
        val a = activate()
        val b = activate(registration("lily"))
        val original = relayStamp(a.scope, "session", "row:104")
        val later = relayStamp(a.scope, "session", "row:105")
        assertFalse(store.seen(a, false, setOf(original), 1000))
        val synced = cold()
        val (one, two) = synced.merge(a, ready(event(1), event(2)), 1000)
        val seen = requireNotNull(synced.bind(a, one, original, 1001))
        assertTrue(seen.read)
        assertNull(synced.beginClaim(a, seen))
        val next = requireNotNull(synced.bind(a, two, later, 1001))
        assertFalse(next.read)
        val other = synced.merge(b, ready(event(1)), 1000).single()
        assertFalse(requireNotNull(synced.bind(b, other, original, 1001)).read)
        assertFalse(memory.all.toString().contains("row:104"))
        assertTrue(synced.seen(a, false, setOf(later), 1002))
        assertFalse(synced.visible(a, next))
        assertFalse(synced.seen(a, false, setOf(later), 1003))
    }

    @Test
    fun openingAMatchingRequestWithdrawsItsExactNotificationEvenOnTheOtherDevice() {
        val entry = activate()
        val a = event(4, prompt = true)
        val b = event(5, prompt = true)
        val first = relayStamp(entry.scope, "session", "approval:first")
        val second = relayStamp(entry.scope, "session", "approval:second")
        val (old, later) = store.merge(entry, ready(a, b), 1000)
        val original = requireNotNull(store.bind(entry, old, first, 1001))
        val next = requireNotNull(store.bind(entry, later, second, 1001))
        val posted = requireNotNull(store.publish(entry, requireNotNull(store.beginClaim(entry, original))) { true })
        val page = RelayPage(1000, 0, mapOf(a to RelayDisposition.Mine, b to RelayDisposition.Other))
        assertEquals(mapOf(posted to false, next to false), cold().reviews(entry, page, 1000))
        assertTrue(cold().seen(entry, true, setOf(first), 1002))
        assertEquals(listOf(posted.token), cancelled)
        assertFalse(store.visible(entry, posted))
        assertTrue(store.visible(entry, next))
        assertTrue(store.seen(entry, true, setOf(second), 1002))
        assertTrue(cold().items(entry.device).all { it.read })
    }

    @Test
    fun entryWithdrawsOnlyPreviouslyPostedHandlesWithoutClaimingARead() {
        val rose = activate()
        val lily = activate(registration("lily"))

        fun send(
            entry: RelayRegistration,
            event: RelayEvent,
        ): RelayItem {
            val item = store.merge(entry, ready(event), 1000).single()
            val stamp = relayStamp(entry.scope, event.session, "row:${event.sequence}")
            val bound = requireNotNull(store.bind(entry, item, stamp, 1000))
            return requireNotNull(store.publish(entry, requireNotNull(store.beginClaim(entry, bound))) { true })
        }

        val old = send(rose, event(1))
        val prompt = send(rose, event(2, prompt = true))
        val otherBot = send(lily, event(1))
        val otherSession = send(rose, event(3).copy(session = "other"))
        val before = cold().publishedForEntry(rose, setOf("session"))
        val later = send(rose, event(4))
        cold().posted(old)
        assertTrue(cold().dismissOnEntry(rose, before))
        assertEquals(setOf(old.token, prompt.token), cancelled.toSet())
        assertTrue(cold().dismissOnEntry(rose, before))
        assertEquals(2, cancelled.size)
        assertTrue(cold().visible(rose, later))
        assertTrue(cold().visible(rose, otherSession))
        assertTrue(cold().visible(lily, otherBot))
        val saved = cold().items(rose.device).single { it.key == old.key }
        assertTrue(saved.posted && saved.confirmed)
        assertFalse(saved.read)
        assertNull(saved.token)
        assertNull(cold().take(rose, requireNotNull(old.token)))
        assertTrue(cold().seen(rose, false, setOf(requireNotNull(saved.stamp)), 1001))
        assertTrue(cold().items(rose.device).single { it.key == old.key }.read)
    }

    @Test
    fun failedCheckpointRestoresThePreviousLongCursorAndRegistration() {
        val entry = activate()
        val first = Int.MAX_VALUE.toLong() + 5L
        val since = store.resultsSince(entry)
        assertTrue(since > first)
        store.advanceGroup(entry, "room", first)
        durable = false
        assertTrue(runCatching { store.advanceGroup(entry, "room", first + 1L) }.isFailure)
        durable = true
        assertEquals(first, cold().groupCursor(entry, "room"))
        assertEquals(since, cold().resultsSince(entry))
        store.advanceGroup(entry, "room", first + 2L)
        assertEquals(first + 2L, cold().groupCursor(entry, "room"))
    }

    @Test
    fun localGroupAndFailurePhasesAreResumableAndGuardedAcrossGrantChanges() {
        val a = activate()
        val b = activate(registration("lily"))
        store.advanceGroup(a, "private room", 11)
        assertEquals(11L, cold().groupCursor(a, "private room"))
        assertNull(cold().groupCursor(b, "private room"))
        assertFalse(memory.all.toString().contains("private room"))
        assertTrue(runCatching { store.advanceGroup(a, "private room", 3) }.isFailure)
        assertTrue(store.enqueueLocal(a, "opaque-key", now = 1000))
        val first = cold().local(a, 1001).single()
        assertTrue(store.enqueueLocal(a, "opaque-key", now = 1002))
        assertEquals(first, cold().local(a, 1003).single())
        assertEquals(LocalAction.Claim, first.action(false))
        assertTrue(store.transition(a, first, LocalPhase.Publishing))
        assertFalse(store.transition(a, first, LocalPhase.Other))
        val unknown = cold().local(a, 1004).single()
        assertEquals(LocalAction.Status, unknown.action(false))
        assertEquals(LocalAction.Posted, unknown.action(true))
        assertTrue(store.enqueueLocal(a, first.key, read = true, now = 1004))
        assertFalse(store.transition(a, unknown, LocalPhase.Posted))
        assertEquals(LocalAction.Read, cold().local(a, 1005).single().action(false))
        val disabled = store.update(a, RelayFlags(false, true))
        assertFalse(store.transition(a, unknown, LocalPhase.Posted))
        assertTrue(cold().local(disabled, 1005).isEmpty())
        val resumed = store.update(store.markSynced(disabled), flags)
        assertNull(cold().groupCursor(resumed, "private room"))
        assertTrue(cold().local(resumed, 1005).isEmpty())
    }

    @Test
    fun aReaderOnlyPostponesTheMatchingConversationAndDoesNotAcknowledgeIt() {
        val rose = activate()
        val lily = activate(registration(profile = "lily"))
        val item = store.merge(rose, ready(event(1)), 1000).single()
        val end = RelayReading.focus("owner", "rose", setOf("session"))
        try {
            assertTrue(RelayReading.visible(rose, "session"))
            assertFalse(RelayReading.visible(rose, "different"))
            assertFalse(RelayReading.visible(lily, "session"))
        } finally {
            end()
        }
        assertFalse(RelayReading.visible(rose, "session"))
        assertTrue(store.visible(rose, item))
    }

    private fun publishForReply(
        entry: RelayRegistration,
        event: RelayEvent,
    ): RelayItem {
        val now = System.currentTimeMillis() / 1000L
        val fresh = store.merge(entry, ready(event), now).single()
        val stamp = relayStamp(entry.scope, event.session, "row:" + event.sequence)
        val bound = requireNotNull(store.bind(entry, fresh, stamp, now))
        return requireNotNull(store.publish(entry, requireNotNull(store.beginClaim(entry, bound))) { true })
    }

    @Test
    fun replyStatusRequiresTheExactLiveUnreadPrivatePublication() {
        val entry = activate()
        val sibling = activate(registration("lily"))
        val first = publishForReply(entry, event(1))
        val other = publishForReply(sibling, event(1))

        fun accepts(
            grant: RelayRegistration,
            item: RelayItem,
            session: String = "session",
            allowed: Boolean = true,
        ): Boolean {
            var wrote = false
            cold().updateQuickReplyIfCurrent(grant, requireNotNull(item.token), session, { allowed }) { current ->
                assertTrue(Thread.holdsLock(memory))
                assertTrue(current())
                wrote = true
            }
            return wrote
        }

        assertTrue(accepts(entry, first))
        assertFalse(accepts(entry, first, allowed = false))
        assertFalse(accepts(entry, first, session = "other"))
        assertFalse(accepts(sibling, first))
        assertFalse(accepts(entry, publishForReply(entry, event(2, prompt = true))))
        assertFalse(accepts(entry, publishForReply(entry, event(3).copy(kind = "delivery"))))
        val captured = store.publishedForEntry(entry, setOf("session"))
        val later = publishForReply(entry, event(4))
        assertTrue(cold().dismissOnEntry(entry, captured))
        assertFalse(accepts(entry, first))
        assertTrue(accepts(entry, later))
        val now = System.currentTimeMillis() / 1000L
        assertTrue(cold().seen(entry, false, setOf(requireNotNull(later.stamp)), now))
        assertFalse(accepts(entry, later))
        assertTrue(accepts(sibling, other))
        val remote = publishForReply(entry, event(5))
        cold().merge(entry, RelayPage(1000, 0, mapOf(remote.event to RelayDisposition.Read)), now)
        assertFalse(accepts(entry, remote))
        val stale = publishForReply(entry, event(6))
        val disabled = cold().update(entry, RelayFlags(false, true))
        val restored = store.update(store.markSynced(disabled), flags)
        assertFalse(accepts(restored, stale))
        val live = publishForReply(restored, event(7))
        assertFalse(accepts(entry, live))
        assertTrue(accepts(restored, live))
        cold().retire(restored.device)
        assertFalse(accepts(restored, live))
        assertTrue(accepts(sibling, other))
    }

    @Test
    fun replyRechecksAfterPreparingTheStatusAndIgnoresUnpublishedOrExpiredItems() {
        val entry = activate()
        val now = System.currentTimeMillis() / 1000L
        val fresh = store.merge(entry, ready(event(1)), now).single()
        val claim = requireNotNull(store.beginClaim(entry, fresh))
        assertTrue(runCatching { store.publish(entry, claim) { error("lost reply") } }.isFailure)
        val reserved = cold().items(entry.device).single()
        val token = requireNotNull(reserved.token)
        cold().updateQuickReplyIfCurrent(entry, token, "session", { true }) { error("publish was not confirmed") }
        val published = requireNotNull(store.confirmPublished(entry, reserved))
        var active = true
        var prepared = false
        cold().updateQuickReplyIfCurrent(entry, token, "session", { active }) { current ->
            prepared = true
            assertTrue(current())
            active = false
            assertFalse(current())
            active = true
            assertTrue(current())
            assertTrue(store.dismissOnEntry(entry, listOf(published)))
            assertFalse(current())
        }
        assertTrue(prepared)
        val expired = publishForReply(entry, event(2))
        store.merge(entry, RelayPage(1100, 0, mapOf(expired.event to RelayDisposition.Mine)), now)
        cold().updateQuickReplyIfCurrent(entry, requireNotNull(expired.token), "session", { true }) { error("expired") }
    }
}
