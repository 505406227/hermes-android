package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServiceAvailabilityTest {
    private val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false)
    private val routes = MutableStateFlow(wifi)
    private var now = 0L
    private val services = ServiceAvailability(routes = routes, elapsed = { now })
    private val phone = ServiceTarget.phone(ServiceId.MODEL_CHAT, ServiceAction.SEND, ServiceScope.of("provider"))
    private val remote = services.downstream(ServiceId.MODEL_CHAT, ServiceAction.SEND, ServiceScope.of("provider"))
    private val directory = services.rest("/api/profiles")

    @Test
    fun routeLossInvalidatesWithoutWakingAndRestorationDoesNotProveReachability() {
        val pending = services.begin(directory)
        routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), true)
        assertEquals(0, routes.value.revision)
        assertEquals(ServiceIssue.OFFLINE, services.state(directory).issue)
        assertFalse(services.shouldCheck(directory))
        assertEquals(ServiceStatus.UNAVAILABLE, services.decision(listOf(directory)).status)
        assertEquals(ServiceStatus.PARTIAL, services.decision(listOf(directory), hasCache = true).status)
        assertEquals(ServiceStatus.AVAILABLE, services.decision(emptyList()).status)
        assertEquals(ServiceStatus.PARTIAL, services.decision(emptyList(), listOf(directory)).status)
        routes.value = routes.value.transition(wifi.copy(kind = RouteKind.MOBILE, metered = true), true)
        assertEquals(1, routes.value.revision)
        pending.success()
        assertEquals(ServiceStatus.UNKNOWN, services.state(directory).status)
        assertTrue(services.shouldCheck(directory))
        services.begin(directory).success()
        assertEquals(ServiceStatus.AVAILABLE, services.state(directory).status)
        routes.value = routes.value.transition(wifi, true)
        assertEquals(2, routes.value.revision)
        assertEquals(ServiceStatus.UNKNOWN, services.state(directory).status)
    }

    @Test
    fun offlineReopenKeepsLocalEngineAndAuthorizedCacheButNoInferredUpstreamAccess() {
        val local = ServiceAvailability(local = true, routes = routes)
        val engine = local.rest("/api/profiles")
        val model = local.downstream(ServiceId.MODEL_CHAT, ServiceAction.SEND, ServiceScope.of("provider"))
        val running = local.begin(engine)
        routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), true)
        running.success()
        assertEquals(ServiceStatus.AVAILABLE, local.state(engine).status)
        assertEquals(ServiceIssue.OFFLINE, local.state(model).issue)
        assertEquals(ServiceStatus.UNKNOWN, services.state(remote).status)
        assertTrue(services.decision(listOf(directory), hasCache = true).useCache)
        assertFalse(services.decision(listOf(directory), hasCache = false).useCache)
        val reopened = ServiceAvailability(routes = routes)
        assertEquals(ServiceStatus.PARTIAL, reopened.decision(listOf(directory), hasCache = true).status)
        assertFalse(OfficialHermesPlay.allowed(routes.value, manual = true))
    }

    @Test
    fun mixedReachabilitySeparatesPhoneFromSelectedHermesInBothDirections() {
        services.begin(phone).failure(ServiceIssue.DNS)
        services.begin(remote).success()
        services.begin(directory).success()
        assertEquals(ServiceStatus.AVAILABLE, services.decision(listOf(directory, remote)).status)
        assertEquals(ServiceIssue.DNS, services.state(phone).issue)
        services.begin(phone).success()
        services.begin(remote).failure(ServiceIssue.TIMEOUT)
        assertEquals(ServiceStatus.AVAILABLE, services.state(phone).status)
        assertEquals(ServiceStatus.UNAVAILABLE, services.decision(listOf(directory, remote)).status)
        assertEquals(ServiceStatus.PARTIAL, services.decision(listOf(directory), listOf(remote)).status)
        assertEquals(ServiceStatus.UNKNOWN, ServiceAvailability(routes = routes).state(remote).status)
        assertEquals(ServiceStatus.UNKNOWN, services.state(remote.copy(subject = ServiceScope.of("other"))).status)
        assertEquals(ServiceStatus.UNKNOWN, services.state(remote.copy(action = ServiceAction.DISCOVER)).status)
        routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), true)
        assertEquals(ServiceIssue.TIMEOUT, services.state(remote).issue)
        assertEquals(ServiceIssue.OFFLINE, services.state(phone).issue)
    }

    @Test
    fun unvalidatedLanCanReachGatewayWithoutPublicAccess() {
        routes.value = wifi.copy(validated = false, internet = false)
        assertFalse(OfficialHermesPlay.allowed(routes.value, manual = false))
        assertTrue(services.shouldCheck(directory))
        services.begin(directory).success()
        assertEquals(ServiceStatus.AVAILABLE, services.state(directory).status)
        assertEquals(ServiceStatus.UNKNOWN, services.state(phone).status)
        routes.value = routes.value.transition(wifi.copy(captive = true, validated = false), false)
        assertEquals(ServiceIssue.CAPTIVE_PORTAL, services.state(phone).issue)
        assertFalse(services.shouldCheck(phone))
        assertTrue(services.shouldCheck(directory))
    }

    @Test
    fun ownerAndRouteRevocationCannotBeUndoneByDelayedCompletions() {
        val first = services.rpc("model.options", "alpha")
        val second = services.rpc("model.options", "beta")
        val old = services.begin(first)
        services.begin(second).success()
        services.restrictProfiles(setOf("beta"))
        assertFalse(services.decision(listOf(first), hasCache = true).useCache)
        services.restrictProfiles(setOf("alpha", "beta"))
        old.success()
        assertEquals(ServiceStatus.UNKNOWN, services.state(first).status)
        assertEquals(ServiceStatus.AVAILABLE, services.state(second).status)
        val pending = services.begin(first)
        services.retire()
        pending.success()
        services.begin(second).success()
        assertEquals(ServiceStatus.UNKNOWN, services.state(first).status)
        assertEquals(ServiceStatus.UNKNOWN, services.state(second).status)
        assertFalse(services.shouldCheck(first, manual = true))
        assertFalse(services.decision(listOf(first), hasCache = true).useCache)
    }

    @Test
    fun staleRequestsAndPermissionFailuresNeverExposeCachedContent() {
        val older = services.begin(directory)
        services.begin(directory).failure(ServiceIssue.PERMISSION)
        older.success()
        assertFalse(services.decision(listOf(directory), hasCache = true).useCache)
        assertFalse(services.shouldCheck(directory, manual = true))
        routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), true)
        assertFalse(services.decision(listOf(directory), hasCache = true).useCache)
        routes.value = routes.value.transition(wifi, true)
        assertEquals(ServiceStatus.UNKNOWN, services.state(services.rest("/api/profiles", "POST")).status)
        val scoped = services.rest("/api/sessions/private-id/messages", profile = "private-profile")
        assertFalse(scoped.toString().contains("private"))
        assertNotEquals(scoped, services.rest("/api/sessions/private-id/messages", profile = "different"))
        assertNotEquals(ServiceScope.of("ab", "c"), ServiceScope.of("a", "bc"))
    }

    @Test
    fun retriesBackOffAndRateLimitsSurviveRouteChanges() {
        services.begin(phone).failure(ServiceIssue.TIMEOUT)
        assertEquals(3_000L, services.state(phone).retryAtMs)
        assertFalse(services.shouldCheck(phone))
        assertTrue(services.shouldCheck(phone, manual = true))
        now = 3_000L
        services.begin(phone).failure(ServiceIssue.TIMEOUT)
        assertEquals(9_000L, services.state(phone).retryAtMs)
        services.begin(phone).failure(ServiceIssue.RATE_LIMITED, 120_000)
        routes.value = wifi.transition(wifi.copy(kind = RouteKind.MOBILE), true)
        assertFalse(services.shouldCheck(phone, manual = true))
        now += 120_000
        assertTrue(services.shouldCheck(phone))
        assertNull(services.state(phone).retryAtMs)
        services.begin(phone).failure(ServiceIssue.SERVER, 90_000)
        routes.value = routes.value.transition(wifi, true)
        assertFalse(services.shouldCheck(phone, manual = true))
        now += 90_000
        assertTrue(services.shouldCheck(phone, manual = true))
    }

    @Test
    fun scrollingHundredsOfIndependentFilesCannotClearTheDirectoryRetryDeadline() {
        services.begin(directory).failure(ServiceIssue.SERVER, 120_000)
        repeat(500) { index ->
            val file = services.rest("/api/fs/stat", profile = "alpha", subject = ServiceScope.of(index.toString(), null))
            services.begin(file).success()
        }
        assertEquals(120_000L, services.state(directory).retryAtMs)
        assertFalse(services.mayRead(directory, manual = true))
        now += 120_000
        assertTrue(services.mayRead(directory))
    }

    @Test
    fun ttlExpiresWhileVisibleWithoutAnyAutomaticRequest() =
        runTest {
            val owner = ServiceAvailability(routes = routes, elapsed = { testScheduler.currentTime })
            val observed = mutableListOf<ServiceStatus>()
            backgroundScope.launch { owner.observe(phone).collect { observed.add(it.status) } }
            runCurrent()
            owner.begin(phone).success()
            runCurrent()
            advanceTimeBy(60_001)
            runCurrent()
            assertEquals(listOf(ServiceStatus.UNKNOWN, ServiceStatus.AVAILABLE, ServiceStatus.UNKNOWN), observed)
        }

    @Test
    fun twoWindowsShareAReadAndOnlyTheLastCancellationStopsIt() =
        runTest {
            val reads = SharedReads<Int>()
            val ready = CompletableDeferred<Int>()
            var starts = 0
            var stopped = 0

            suspend fun fetch(): Int =
                reads.join(backgroundScope, phone, 1L) {
                    starts++
                    try {
                        ready.await()
                    } finally {
                        stopped++
                    }
                }
            val first = async { fetch() }
            val second = async { fetch() }
            runCurrent()
            first.cancelAndJoin()
            assertEquals(1, starts)
            assertEquals(0, stopped)
            ready.complete(42)
            assertEquals(42, second.await())
            assertEquals(1, stopped)
        }

    @Test
    fun distinctChecksShareABoundedParallelismBudget() =
        runTest {
            val reads = SharedReads<Int>()
            val release = CompletableDeferred<Unit>()
            var active = 0
            var maximum = 0
            val jobs =
                List(8) { index ->
                    async {
                        reads.join(backgroundScope, phone.copy(subject = ServiceScope.of(index.toString())), 1L) {
                            active++
                            maximum = maxOf(maximum, active)
                            release.await()
                            active--
                            index
                        }
                    }
                }
            runCurrent()
            assertEquals(2, maximum)
            release.complete(Unit)
            assertEquals((0..7).toList(), jobs.map { it.await() })
            assertEquals(2, maximum)
        }
}
