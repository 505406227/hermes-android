package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServerDiscoveryReadsTest {
    private val server = DashboardServer("https://one.invalid/".toHttpUrl())
    private val other = DashboardServer("https://two.invalid/".toHttpUrl())
    private val password = DashboardAuthProviderOption("password", "Password", true)
    private val machine = CloudMachineItem("vm", "测试", "active", false, null, false)
    private var now = 100L
    private var auth = 1
    private var generation = 10L

    private fun CoroutineScope.fixture(
        health: suspend (DashboardServer) -> ServerHealthSnapshot = { throw AssertionError("unexpected health request") },
        cloud: suspend (Boolean, () -> Unit) -> CloudMachinesSnapshot = { _, _ -> throw AssertionError("unexpected cloud request") },
    ) = ServerDiscoveryReads(this, server.originKey, { auth == it }, { generation }, health, cloud, { now })

    @Test fun aReopenedOriginRechecksItsVersionAndRejectsTheOlderReply() =
        runTest {
            var calls = 0
            val release = CompletableDeferred<Unit>()
            val cache =
                fixture(health = {
                    val version =
                        when (++calls) {
                            1 -> {
                                withContext(NonCancellable) { release.await() }
                                "1.0.8"
                            }
                            2 -> "1.0.0"
                            else -> "1.0.8"
                        }
                    ServerHealthSnapshot(it.originKey, ServerHealthState.HEALTHY, version = version)
                })
            cache.health(listOf(server), auth, false)
            runCurrent()
            cache.reconnect(server, auth)
            assertEquals(ServerHealthState.CHECKING, cache.health.getValue(server.originKey).state)
            runCurrent()
            release.complete(Unit)
            runCurrent()
            val old = HermesFeatures.parse(cache.health.getValue(server.originKey).version)
            assertFalse(old.mediaInput || old.structuredReply || old.goalEdit)
            cache.reconnect(server, auth)
            runCurrent()
            val upgraded = HermesFeatures.parse(cache.health.getValue(server.originKey).version)
            assertTrue(upgraded.mediaInput && upgraded.structuredReply && upgraded.goalEdit)
            assertEquals(3, calls)
        }

    @Test fun healthReadsCoalescePerOriginAndLeaveUsableResultsVisibleOnFailure() =
        runTest {
            val reads = mutableListOf<String>()
            val first = CompletableDeferred<Unit>()
            var status = 200
            val cache =
                fixture(health = {
                    reads += it.originKey
                    if (it == server) first.await()
                    if (status != 200) throw ApiException("server", status)
                    ServerHealthSnapshot(it.originKey, ServerHealthState.HEALTHY, latencyMs = 7)
                })
            cache.health(listOf(server, other, server), auth, false)
            cache.health(listOf(server), auth, true)
            runCurrent()
            assertEquals(listOf(server.originKey, other.originKey), reads)
            assertEquals(ServerHealthState.HEALTHY, cache.health[other.originKey]?.state)
            first.complete(Unit)
            runCurrent()
            val stable = requireNotNull(cache.health[server.originKey])
            now += 59_999
            cache.health(listOf(server), auth, false)
            runCurrent()
            assertEquals(2, reads.size)
            now++
            status = 503
            cache.health(listOf(server), auth, false)
            assertSame(stable, cache.health[server.originKey])
            assertTrue(cache.healthChecks.getValue(server.originKey).checking)
            runCurrent()
            assertEquals(ServiceIssue.SERVER, cache.healthChecks.getValue(server.originKey).issue)
            assertFalse(cache.healthChecks.getValue(server.originKey).checking)
            assertEquals(3, reads.size)
            assertSame(stable, cache.health[server.originKey])
            status = 404
            cache.health(listOf(server), auth, true)
            runCurrent()
            assertNull(cache.health[server.originKey])
            assertNotNull(cache.health[other.originKey])
        }

    @Test fun loginMethodsStayVisibleThroughTransientErrorsAndDisappearOnDenial() =
        runTest {
            val cache = fixture()
            var reads = 0
            var status = 200

            fun check(force: Boolean = false) =
                cache.login(other, auth, force, { true }) {
                    reads++
                    if (status != 200) throw NativeSignInException("private response", status)
                    listOf(password)
                }
            check()
            check(true)
            runCurrent()
            check()
            runCurrent()
            assertEquals(1, reads)
            status = 500
            check(true)
            assertEquals(listOf(password), cache.providers[other.originKey])
            assertTrue(cache.loginChecks.getValue(other.originKey).checking)
            runCurrent()
            assertEquals(ServiceIssue.SERVER, cache.loginChecks.getValue(other.originKey).issue)
            assertFalse(cache.loginChecks.getValue(other.originKey).checking)
            assertEquals(listOf(password), cache.providers[other.originKey])
            assertTrue(cache.loginErrors.isEmpty())
            status = 403
            check(true)
            runCurrent()
            assertEquals(emptyList<DashboardAuthProviderOption>(), cache.providers[other.originKey])
            assertFalse(requireNotNull(cache.loginErrors[other.originKey]).contains("private"))
            assertEquals(ServiceIssue.PERMISSION, cache.loginChecks.getValue(other.originKey).issue)
            cache.forget(other.originKey)
            assertNull(cache.loginChecks[other.originKey])
            assertNull(cache.providers[other.originKey])
            assertTrue(cache.loginErrors.isEmpty())
        }

    @Test fun removingThenReaddingAnOriginRejectsTheOldReplyEvenIfItIgnoresCancellation() =
        runTest {
            val cache = fixture()
            val release = CompletableDeferred<Unit>()
            cache.login(other, auth, false, { true }) {
                withContext(NonCancellable) { release.await() }
                listOf(password)
            }
            runCurrent()
            cache.forget(other.originKey)
            val newer = listOf(password.copy(name = "next"))
            cache.login(other, auth, false, { true }) { newer }
            runCurrent()
            release.complete(Unit)
            runCurrent()
            assertEquals(newer, cache.providers[other.originKey])
            cache.clear()
            assertTrue(cache.providers.isEmpty())
        }

    @Test fun cloudCoalescesReadsAndOnlyAnExplicitRefreshRequestsAPost() =
        runTest {
            val methods = mutableListOf<Boolean>()
            val blocked = CompletableDeferred<Unit>()
            val rejected = mutableListOf<Int>()
            var status = 200
            val cache =
                fixture(cloud = { post, guard ->
                    guard()
                    methods += post
                    blocked.await()
                    if (status != 200) throw ApiException("ignored", status)
                    CloudMachinesSnapshot(supported = true, machines = listOf(machine))
                })
            assertFalse(cache.cloudChecked)

            fun read(
                post: Boolean = false,
                force: Boolean = false,
            ) = cache.cloud(post, auth, force) { rejected += it }
            read()
            read(force = true)
            runCurrent()
            assertEquals(listOf(false), methods)
            blocked.complete(Unit)
            runCurrent()
            assertTrue(cache.cloudChecked)
            read()
            runCurrent()
            assertEquals(listOf(false), methods)
            status = 503
            read(post = true)
            read(post = true)
            assertEquals(listOf(machine), cache.cloud.machines)
            runCurrent()
            assertEquals(listOf(false, true), methods)
            assertFalse(cache.cloud.loading)
            assertEquals(listOf(machine), cache.cloud.machines)
            for (code in listOf(403, 404, 401)) {
                status = code
                read(force = true)
                runCurrent()
                assertTrue(cache.cloud.machines.isEmpty())
                status = 200
                read(force = true)
                runCurrent()
                assertEquals(listOf(machine), cache.cloud.machines)
            }
            assertEquals(listOf(auth), rejected)
            cache.clear()
            assertFalse(cache.cloudChecked)
            assertTrue(cache.cloud.machines.isEmpty())
        }

    @Test fun credentialsOrAuthorizationChangingInFlightInvalidateCloudAndLoginResults() =
        runTest {
            val old = CompletableDeferred<Unit>()
            val cache =
                fixture(cloud = { _, _ ->
                    old.await()
                    CloudMachinesSnapshot(supported = true, machines = listOf(machine))
                })
            cache.login(other, auth, false, { true }) { listOf(password) }
            cache.cloud(false, auth, false) { throw AssertionError("retired account") }
            runCurrent()
            assertTrue(cache.cloud.loading)
            generation++
            old.complete(Unit)
            runCurrent()
            assertTrue(cache.cloud.machines.isEmpty())
            assertFalse(cache.cloud.loading)
            assertTrue(cache.providers.isEmpty())
            var active = true
            val response = CompletableDeferred<Unit>()
            cache.login(other, auth, false, { active }) {
                response.await()
                listOf(password)
            }
            runCurrent()
            active = false
            response.complete(Unit)
            runCurrent()
            assertTrue(cache.providers.isEmpty())
            val previous = auth++
            cache.login(other, previous, true, { true }) { throw AssertionError("stale authorization") }
            runCurrent()
            assertTrue(cache.providers.isEmpty())
        }

    @Test
    fun cooldownAndOfflineCannotOverwriteTheLastAuthorizedResult() =
        runTest {
            val route = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true, metered = false)
            val routes = kotlinx.coroutines.flow.MutableStateFlow(route)
            val services = ServiceAvailability(routes = routes, elapsed = { now })
            var calls = 0
            val target = ServiceTarget.health(server)
            val cache =
                ServerDiscoveryReads(
                    this,
                    server.originKey,
                    { it == auth },
                    { generation },
                    {
                        val read = services.begin(target)
                        when (++calls) {
                            1 -> read.success()
                            2 -> {
                                read.failure(ServiceIssue.RATE_LIMITED, 9_000L)
                                throw ApiException("limited", 429)
                            }
                            else -> {
                                read.failure(ServiceIssue.TIMEOUT)
                                throw java.net.SocketTimeoutException()
                            }
                        }
                        ServerHealthSnapshot(server.originKey, ServerHealthState.HEALTHY)
                    },
                    { _, _ -> error("No cloud read") },
                    { now },
                    { services },
                )

            fun check() = cache.health(listOf(server), auth, true)
            check()
            runCurrent()
            val cached = cache.health.getValue(server.originKey)
            check()
            runCurrent()
            val restricted = cache.healthChecks.getValue(server.originKey)
            assertEquals(ServiceIssue.RATE_LIMITED, restricted.issue)
            assertTrue(requireNotNull(restricted.retryAtMs) >= now + 9_000L)
            check()
            runCurrent()
            assertEquals(2, calls)
            assertSame(cached, cache.health[server.originKey])
            now = requireNotNull(restricted.retryAtMs) + 1
            routes.value = route.transition(NetworkEnvironment(RouteKind.NONE), true)
            check()
            runCurrent()
            assertEquals(2, calls)
            assertEquals(ServiceIssue.OFFLINE, cache.healthChecks.getValue(server.originKey).issue)
            routes.value = routes.value.transition(route, true)
            check()
            runCurrent()
            assertEquals(3, calls)
            assertEquals(ServiceIssue.TIMEOUT, cache.healthChecks.getValue(server.originKey).issue)
            assertSame(cached, cache.health[server.originKey])
            cache.forget(server.originKey)
            assertNull(cache.healthChecks[server.originKey])
            assertNull(cache.health[server.originKey])
        }
}
