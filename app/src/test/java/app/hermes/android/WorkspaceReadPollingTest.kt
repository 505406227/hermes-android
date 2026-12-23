package app.hermes.android

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceReadPollingTest {
    private val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
    private val routes = MutableStateFlow(wifi)

    @Test
    fun switchingNetworksAndReenteringTheForegroundCannotShortenEitherServerWait() =
        runTest {
            for (issue in listOf(ServiceIssue.RATE_LIMITED, ServiceIssue.SERVER)) {
                routes.value = wifi
                val services = ServiceAvailability(routes = routes, elapsed = { testScheduler.currentTime })
                val roster = services.rest("/api/profiles")
                val active = services.rest("/api/profiles/active")
                var calls = 0

                fun foreground() =
                    launch {
                        pollWorkspaceReads(0, 60_000, { error("wrong logout") }, services, { listOf(roster, active) }) {
                            calls++
                            if (calls == 1) {
                                services.begin(active).failure(issue, 120_000)
                                throw ApiException("slow down", if (issue == ServiceIssue.RATE_LIMITED) 429 else 503)
                            }
                            services.begin(active).success()
                        }
                    }

                val first = foreground()
                runCurrent()
                assertEquals(1, calls)
                advanceTimeBy(10_000)
                assertEquals(1, calls)
                first.cancelAndJoin()
                routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), true)
                val second = foreground()
                runCurrent()
                assertEquals(1, calls)
                assertFalse(services.mayRead(roster))
                routes.value = routes.value.transition(wifi.copy(kind = RouteKind.MOBILE), true)
                runCurrent()
                assertTrue(services.mayRead(roster))
                assertFalse(services.mayRead(active, manual = true))
                services.restrictProfiles(setOf("alpha", "beta"))
                services.restrictProfiles(setOf("alpha"))
                assertFalse(services.mayRead(active, manual = true))
                advanceTimeBy(109_999)
                runCurrent()
                assertEquals(1, calls)
                advanceTimeBy(1)
                runCurrent()
                assertEquals(2, calls)
                assertTrue(services.mayRead(active))
                assertFalse(services.shouldCheck(active))
                second.cancelAndJoin()
                services.retire()
            }
        }

    @Test
    fun aBlockedApplicationCanReadLoopbackButCannotInferRemoteProviderFailure() =
        runTest {
            routes.value = wifi.copy(blocked = true)
            val remote = ServiceAvailability(routes = routes)
            val tunnel = ServiceAvailability(loopback = true, routes = routes)
            val engine = ServiceAvailability(local = true, routes = routes)
            val directory = remote.rest("/api/profiles")
            val provider = tunnel.downstream(ServiceId.MODEL_CHAT, ServiceAction.SEND, ServiceScope.of("model"))
            assertEquals(ServiceIssue.APP_RESTRICTED, remote.state(directory).issue)
            assertEquals(ServiceIssue.APP_RESTRICTED, remote.state(OfficialHermesPlay.target).issue)
            assertEquals(ServicePath.REMOTE_HERMES, provider.path)
            assertEquals(ServiceStatus.UNKNOWN, tunnel.state(provider).status)
            assertNull(tunnel.state(tunnel.rest("/api/profiles")).issue)
            assertFalse(remote.mayRead(directory, manual = true))
            assertFalse(OfficialHermesPlay.allowed(routes.value, manual = true))
            val calls = mutableListOf<ServiceAvailability>()
            val jobs =
                listOf(remote, tunnel, engine).map { owner ->
                    launch {
                        pollWorkspaceReads(0, 60_000, {}, owner, { listOf(owner.rest("/api/profiles")) }) {
                            calls += owner
                        }
                    }
                }
            runCurrent()
            assertEquals(listOf(tunnel, engine), calls)
            routes.value = routes.value.transition(NetworkEnvironment(RouteKind.NONE), true)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(4, calls.size)
            assertEquals(ServiceIssue.OFFLINE, remote.state(directory).issue)
            routes.value = routes.value.transition(wifi.copy(validated = false, internet = false), true)
            runCurrent()
            assertEquals(5, calls.size)
            assertEquals(remote, calls.last())
            assertEquals(0L, tunnel.epochFor(tunnel.rest("/api/profiles")))
            assertFalse(routes.value.mayHaveInternet)
            jobs.forEach { it.cancelAndJoin() }
            listOf(remote, tunnel, engine).forEach { it.retire() }
        }

    @Test
    fun revokingOneBotStopsItsWaitingReaderWithoutStartingARequestOrLoggingOut() =
        runTest {
            val owner = ServiceAvailability(routes = routes, elapsed = { testScheduler.currentTime })
            owner.restrictProfiles(setOf("alpha", "beta"))
            val jobs = owner.rest("/api/cron/jobs", profile = "alpha")
            owner.begin(jobs).failure(ServiceIssue.RATE_LIMITED, 120_000)
            var reads = 0
            val poll =
                launch {
                    pollWorkspaceReads(0, 60_000, { error("wrong logout") }, owner, { listOf(jobs) }) { reads++ }
                }
            runCurrent()
            owner.restrictProfiles(setOf("beta"))
            runCurrent()
            assertTrue(poll.isCancelled)
            assertEquals(0, reads)
            assertTrue(owner.mayRead(owner.rest("/api/cron/jobs", profile = "beta")))
            owner.retire()
        }

    @Test
    fun actualDirectoryRequestsHonorBothDelayHeadersAcrossManualAndForegroundReads() =
        runBlocking {
            for (code in listOf(429, 503)) {
                withDashboardTestApi { server, api ->
                    server.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "120"))
                    server.enqueue(MockResponse().setResponseCode(500))
                    assertTrue(runCatching { api.nativeGateway.foregroundDirectory() }.isFailure)
                    val target = api.services.rest("/api/profiles")
                    assertEquals(httpIssue(code), api.services.state(target).issue)
                    assertTrue(api.services.state(target).retryAtMs!! - System.nanoTime() / 1_000_000 > 110_000)
                    assertTrue(runCatching { api.nativeGateway.profileDirectory() }.exceptionOrNull() is ServiceReadDeferred)
                    assertTrue(runCatching { api.nativeGateway.foregroundDirectory() }.exceptionOrNull() is ServiceReadDeferred)
                    assertEquals("/api/profiles", server.takeRequest().path)
                    assertEquals(1, server.requestCount)
                }
            }
        }

    @Test
    fun concurrentWindowsShareOneAuthenticatedRosterAndOneActiveProfileRequest() =
        runBlocking {
            withDashboardTestApi { server, api ->
                server.enqueue(
                    MockResponse()
                        .setBody("""{"profiles":[{"name":"alpha"}]}""")
                        .setBodyDelay(200, TimeUnit.MILLISECONDS),
                )
                server.enqueue(MockResponse().setBody("""{"current":"alpha","active":"alpha"}"""))
                server.enqueue(MockResponse().setResponseCode(500))
                val first = async(start = CoroutineStart.UNDISPATCHED) { api.nativeGateway.foregroundDirectory() }
                val second = async(start = CoroutineStart.UNDISPATCHED) { api.nativeGateway.foregroundDirectory() }
                assertEquals(listOf("alpha"), first.await().profiles)
                assertEquals("alpha", second.await().defaultProfile)
                assertEquals(2, server.requestCount)
                assertEquals("/api/profiles", server.takeRequest().path)
                assertEquals("/api/profiles/active", server.takeRequest().path)
                assertEquals(ServiceStatus.UNKNOWN, api.services.state(api.services.rest("/api/profiles", "POST")).status)
            }
        }
}
