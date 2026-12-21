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
        val first = store.merge(device, ready(firstEvent), 1000).single()
        val posted = requireNotNull(store.publish(device, first, relayNonce()) { true })
        assertTrue(posted.posted)
        val token = requireNotNull(posted.token)
        val reopened = cold()
        val consumed = requireNotNull(reopened.take(device, token))
        assertNull(cold().take(device, token))
        assertFalse(reopened.visible(device, posted))
        val second = event(2, prompt = true)
        val newer = reopened.merge(device, ready(firstEvent, second), 1000).single()
        assertEquals(second, newer.event)
        assertTrue(reopened.read(device, setOf(consumed.key)))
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
        val publishedA = requireNotNull(store.publish(first, a, relayNonce()) { true })
        val publishedB = requireNotNull(store.publish(other, b, relayNonce()) { true })
        store.merge(other, RelayPage(1000, 0, mapOf(event to RelayDisposition.Read)), 1000)
        assertEquals(listOf(publishedB.token), cancelled)
        assertTrue(store.visible(first, publishedA))
        assertTrue(store.enqueueGroup(first, "group-A"))
        assertTrue(store.enqueueGroup(other, "group-B"))
        store.retire(first.device)
        assertEquals(listOf(publishedB.token, publishedA.token), cancelled)
        assertTrue(cold().groups(first.device).isEmpty())
        assertEquals(listOf("group-B"), cold().groups(other.device))
        assertNull(cold().take(first, requireNotNull(publishedA.token)))
    }

    @Test
    fun failureToPersistBeforePostingOrLosingADeviceGrantPreventsDelivery() {
        val device = activate()
        val item = store.merge(device, ready(event(1)), 1000).single()
        durable = false
        assertNull(store.publish(device, item, relayNonce()) { error("not durable") })
        durable = true
        val disabled = store.update(device, RelayFlags(false, true))
        assertFalse(store.current(device))
        assertTrue(store.current(disabled))
        assertNull(store.publish(device, item, relayNonce()) { error("stale") })
        assertTrue(cold().items(device.device).isEmpty())
    }

    @Test
    fun notificationFailureAfterTheGrantDoesNotReplayItOnRestart() {
        val device = activate()
        val event = event(2, prompt = true)
        val item = store.merge(device, ready(event), 1000).single()
        assertNull(store.publish(device, item, relayNonce()) { false })
        assertTrue(cold().merge(device, ready(event), 1000).isEmpty())
        assertNull(cold().publish(device, item, relayNonce()) { error("duplicate") })
        val failed = cold().items(device.device).single()
        assertFalse(failed.posted)
        assertNull(cold().take(device, requireNotNull(failed.token)))
        store.prune(device.device, 1100)
        assertTrue(cold().items(device.device).isEmpty())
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
}
