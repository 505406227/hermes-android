package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceNetworkRouteTrackerTest {
    private val wifiValidated =
        NetworkEnvironment(
            kind = RouteKind.WIFI,
            internet = true,
            validated = true,
            metered = false,
            captive = false,
        )
    private val wifiCaptive =
        NetworkEnvironment(
            kind = RouteKind.WIFI,
            internet = true,
            validated = false,
            metered = false,
            captive = true,
        )
    private val mobileValidated =
        NetworkEnvironment(
            kind = RouteKind.MOBILE,
            internet = true,
            validated = true,
            metered = true,
            captive = false,
        )
    private val vpnValidated =
        NetworkEnvironment(
            kind = RouteKind.VPN,
            internet = true,
            validated = true,
            metered = false,
            captive = false,
        )

    @Test
    fun coldStartFromOfflineBuffersUntilBlockedStatusArrives() {
        val tracker = DeviceNetworkRouteTracker<String>()

        val offline = tracker.onInitial(hasNetwork = false)
        assertEquals(RouteKind.NONE, offline.kind)
        assertEquals(ServiceIssue.OFFLINE, offline.accessIssue)
        assertTrue(offline.disconnected)
        assertFalse(offline.mayHaveInternet)
        assertEquals(0L, offline.epoch)
        assertEquals(0, offline.revision)

        val available = tracker.onAvailable("wifi")
        assertEquals(NetworkEnvironment(kind = RouteKind.UNKNOWN, epoch = 1L, revision = 0), available)
        assertNull(available.validated)
        assertNull(available.internet)

        val capabilities = tracker.onCapabilitiesChanged("wifi", wifiValidated)
        assertEquals(NetworkEnvironment(kind = RouteKind.UNKNOWN, epoch = 1L, revision = 0), capabilities)

        val published = tracker.onBlockedStatusChanged("wifi", blocked = false)
        assertEquals(RouteKind.WIFI, published.kind)
        assertEquals(true, published.internet)
        assertEquals(true, published.validated)
        assertEquals(false, published.metered)
        assertFalse(published.captive)
        assertFalse(published.blocked)
        assertNull(published.accessIssue)
        assertFalse(published.disconnected)
        assertTrue(published.mayHaveInternet)
        assertEquals(1L, published.epoch)
        assertEquals(1, published.revision)
    }

    @Test
    fun coldStartFromUnknownDoesNotBumpRevisionOnFirstRoute() {
        val tracker = DeviceNetworkRouteTracker<String>()

        val initial = tracker.onInitial(hasNetwork = true)
        assertEquals(RouteKind.UNKNOWN, initial.kind)
        assertEquals(0L, initial.epoch)
        assertEquals(0, initial.revision)

        assertEquals(NetworkEnvironment(epoch = 0L, revision = 0), tracker.onAvailable("wifi"))
        assertEquals(NetworkEnvironment(epoch = 0L, revision = 0), tracker.onCapabilitiesChanged("wifi", wifiValidated))

        val published = tracker.onBlockedStatusChanged("wifi", blocked = false)
        assertEquals(RouteKind.WIFI, published.kind)
        assertEquals(true, published.validated)
        assertFalse(published.blocked)
        assertEquals(0L, published.epoch)
        assertEquals(0, published.revision)
    }

    @Test
    fun restrictedAppBlocksWithoutRevisionBumpAndClearsWithRevisionBump() {
        val tracker = DeviceNetworkRouteTracker<String>()
        tracker.onInitial(hasNetwork = false)
        tracker.onAvailable("wifi")
        tracker.onCapabilitiesChanged("wifi", wifiValidated)
        tracker.onBlockedStatusChanged("wifi", blocked = false)

        val blocked = tracker.onBlockedStatusChanged("wifi", blocked = true)
        assertEquals(RouteKind.WIFI, blocked.kind)
        assertTrue(blocked.blocked)
        assertEquals(ServiceIssue.APP_RESTRICTED, blocked.accessIssue)
        assertTrue(blocked.disconnected)
        assertFalse(blocked.mayHaveInternet)
        assertEquals(2L, blocked.epoch)
        assertEquals(1, blocked.revision)

        val meteredWhileBlocked = tracker.onCapabilitiesChanged("wifi", wifiValidated.copy(metered = true))
        assertTrue(meteredWhileBlocked.blocked)
        assertEquals(ServiceIssue.APP_RESTRICTED, meteredWhileBlocked.accessIssue)
        assertEquals(true, meteredWhileBlocked.metered)
        assertEquals(2L, meteredWhileBlocked.epoch)
        assertEquals(1, meteredWhileBlocked.revision)

        val unblocked = tracker.onBlockedStatusChanged("wifi", blocked = false)
        assertFalse(unblocked.blocked)
        assertNull(unblocked.accessIssue)
        assertFalse(unblocked.disconnected)
        assertTrue(unblocked.mayHaveInternet)
        assertEquals(3L, unblocked.epoch)
        assertEquals(2, unblocked.revision)
    }

    @Test
    fun initialRestrictedRouteSuppressesRevisionUntilUnblocked() {
        val tracker = DeviceNetworkRouteTracker<String>()
        tracker.onInitial(hasNetwork = false)
        tracker.onAvailable("wifi")
        tracker.onCapabilitiesChanged("wifi", wifiValidated)

        val blocked = tracker.onBlockedStatusChanged("wifi", blocked = true)
        assertEquals(RouteKind.WIFI, blocked.kind)
        assertTrue(blocked.blocked)
        assertEquals(ServiceIssue.APP_RESTRICTED, blocked.accessIssue)
        assertEquals(1L, blocked.epoch)
        assertEquals(0, blocked.revision)

        val unblocked = tracker.onBlockedStatusChanged("wifi", blocked = false)
        assertFalse(unblocked.blocked)
        assertNull(unblocked.accessIssue)
        assertEquals(2L, unblocked.epoch)
        assertEquals(1, unblocked.revision)
    }

    @Test
    fun captivePortalPublishesWithoutRevisionBumpUntilCleared() {
        val tracker = DeviceNetworkRouteTracker<String>()
        tracker.onInitial(hasNetwork = false)
        tracker.onAvailable("wifi")
        tracker.onCapabilitiesChanged("wifi", wifiCaptive)

        val captive = tracker.onBlockedStatusChanged("wifi", blocked = false)
        assertEquals(RouteKind.WIFI, captive.kind)
        assertTrue(captive.captive)
        assertEquals(false, captive.validated)
        assertFalse(captive.blocked)
        assertNull(captive.accessIssue)
        assertFalse(captive.mayHaveInternet)
        assertEquals(1L, captive.epoch)
        assertEquals(0, captive.revision)

        val cleared = tracker.onCapabilitiesChanged("wifi", wifiValidated)
        assertEquals(RouteKind.WIFI, cleared.kind)
        assertFalse(cleared.captive)
        assertEquals(true, cleared.validated)
        assertTrue(cleared.mayHaveInternet)
        assertEquals(2L, cleared.epoch)
        assertEquals(1, cleared.revision)
    }

    @Test
    fun routeHandoversAndLossTransitionCleanly() {
        val tracker = DeviceNetworkRouteTracker<String>()
        tracker.onInitial(hasNetwork = false)

        tracker.onAvailable("wifi")
        tracker.onCapabilitiesChanged("wifi", wifiValidated)
        val wifi = tracker.onBlockedStatusChanged("wifi", blocked = false)
        assertEquals(RouteKind.WIFI, wifi.kind)
        assertEquals(1L, wifi.epoch)
        assertEquals(1, wifi.revision)

        assertEquals(NetworkEnvironment(epoch = 2L, revision = 1), tracker.onAvailable("mobile"))
        assertEquals(NetworkEnvironment(epoch = 2L, revision = 1), tracker.onCapabilitiesChanged("mobile", mobileValidated))
        val mobile = tracker.onBlockedStatusChanged("mobile", blocked = false)
        assertEquals(RouteKind.MOBILE, mobile.kind)
        assertEquals(true, mobile.metered)
        assertEquals(2L, mobile.epoch)
        assertEquals(2, mobile.revision)

        assertEquals(NetworkEnvironment(epoch = 3L, revision = 2), tracker.onAvailable("vpn"))
        assertEquals(NetworkEnvironment(epoch = 3L, revision = 2), tracker.onCapabilitiesChanged("vpn", vpnValidated))
        val vpn = tracker.onBlockedStatusChanged("vpn", blocked = false)
        assertEquals(RouteKind.VPN, vpn.kind)
        assertEquals(3L, vpn.epoch)
        assertEquals(3, vpn.revision)

        val lost = tracker.onLost("vpn")
        assertEquals(RouteKind.NONE, lost.kind)
        assertEquals(ServiceIssue.OFFLINE, lost.accessIssue)
        assertTrue(lost.disconnected)
        assertEquals(4L, lost.epoch)
        assertEquals(3, lost.revision)
    }

    @Test
    fun staleAndDuplicateCallbacksAreIgnored() {
        val tracker = DeviceNetworkRouteTracker<String>()
        tracker.onInitial(hasNetwork = false)
        tracker.onAvailable("wifi")
        tracker.onCapabilitiesChanged("wifi", wifiValidated)
        val wifi = tracker.onBlockedStatusChanged("wifi", blocked = false)

        assertEquals(wifi, tracker.onAvailable("wifi"))

        val pendingMobile = tracker.onAvailable("mobile")
        assertEquals(NetworkEnvironment(epoch = 2L, revision = 1), pendingMobile)
        assertEquals(pendingMobile, tracker.onCapabilitiesChanged("wifi", wifiCaptive))
        assertEquals(pendingMobile, tracker.onBlockedStatusChanged("wifi", blocked = true))
        assertEquals(pendingMobile, tracker.onLost("wifi"))

        tracker.onCapabilitiesChanged("mobile", mobileValidated)
        val mobile = tracker.onBlockedStatusChanged("mobile", blocked = false)
        assertEquals(RouteKind.MOBILE, mobile.kind)
        assertEquals(2L, mobile.epoch)
        assertEquals(2, mobile.revision)

        assertEquals(mobile, tracker.onLost("wifi"))
    }

    @Test
    fun unsubscribeBumpsEpochPreservesRevisionAndResetsPendingState() {
        val tracker = DeviceNetworkRouteTracker<String>()
        tracker.onInitial(hasNetwork = false)
        tracker.onAvailable("wifi")
        tracker.onCapabilitiesChanged("wifi", wifiValidated)
        tracker.onBlockedStatusChanged("wifi", blocked = false)

        tracker.onAvailable("mobile")
        tracker.onCapabilitiesChanged("mobile", mobileValidated)

        val unsubscribed = tracker.onUnsubscribe()
        assertEquals(NetworkEnvironment(epoch = 3L, revision = 1), unsubscribed)
        assertEquals(unsubscribed, tracker.state)
        assertEquals(unsubscribed, tracker.onCapabilitiesChanged("mobile", wifiCaptive))
        assertEquals(unsubscribed, tracker.onBlockedStatusChanged("mobile", blocked = false))
        assertEquals(unsubscribed, tracker.onLost("mobile"))

        val resubscribed = DeviceNetworkRouteTracker<String>(initial = tracker.state)
        resubscribed.onInitial(hasNetwork = true)
        resubscribed.onAvailable("wifi2")
        resubscribed.onCapabilitiesChanged("wifi2", wifiValidated)
        val replayed = resubscribed.onBlockedStatusChanged("wifi2", blocked = false)
        assertEquals(RouteKind.WIFI, replayed.kind)
        assertEquals(3L, replayed.epoch)
        assertEquals(1, replayed.revision)
    }

    @Test
    fun availableWithoutCapabilitiesFallsBackToOtherAndPreservesPendingWake() {
        val tracker = DeviceNetworkRouteTracker<String>()
        tracker.onInitial(hasNetwork = false)

        tracker.onAvailable("first")
        tracker.onAvailable("second")
        val published = tracker.onBlockedStatusChanged("second", blocked = false)
        assertEquals(RouteKind.OTHER, published.kind)
        assertEquals(1L, published.epoch)
        assertEquals(1, published.revision)

        val stale = tracker.onBlockedStatusChanged("first", blocked = true)
        assertEquals(published, stale)
    }
}
