package app.hermes.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class NativeVoiceAdmissionTest {
    private val profiles = """{"profiles":[{"name":"rose"},{"name":"jade"}]}"""
    private val active = """{"current":"rose","active":"rose"}"""
    private val ticket = """{"ticket":"voice_test","ttl_seconds":30}"""

    @Test(timeout = 20_000L)
    fun nativeUpgradeWaitPrecedesTicketAndOnlyBlocksTheSameBotAndDirection() =
        runBlocking {
            withDashboardTestApi { server, api ->
                server.enqueue(MockResponse().setBody(profiles))
                server.enqueue(MockResponse().setBody(active))
                api.nativeGateway.profileDirectory()
                val rose = api.nativeGateway.withProfile("rose")
                val jade = api.nativeGateway.withProfile("jade")

                suspend fun attempt(
                    gateway: NativeGateway,
                    stream: VoiceStreamPath,
                    purpose: VoiceStreamPurpose = VoiceStreamPurpose.Dictation,
                ): Throwable? =
                    runCatching {
                        gateway.withVoiceSocket(stream, { true }, purpose) { error("Unexpected audio stream") }
                    }.exceptionOrNull()

                for (code in listOf(429, 503, 429)) {
                    server.enqueue(MockResponse().setBody(ticket))
                    server.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "120"))
                }
                assertTrue(attempt(rose, VoiceStreamPath.Input, VoiceStreamPurpose.Conversation) is ApiException)
                val input = api.services.socket("rose", VoiceStreamPath.Input)
                assertTrue(api.services.isServerDelayed(input))
                val wait = api.services.state(input).retryAtMs
                assertTrue(attempt(rose, VoiceStreamPath.Input) is ServiceReadDeferred)
                assertEquals(wait, api.services.state(input).retryAtMs)
                assertEquals(4, server.requestCount)

                assertTrue(attempt(rose, VoiceStreamPath.Output) is ApiException)
                assertTrue(attempt(rose, VoiceStreamPath.Output) is ServiceReadDeferred)
                assertEquals(6, server.requestCount)
                assertTrue(attempt(jade, VoiceStreamPath.Input) is ApiException)
                assertTrue(api.services.mayRead(api.services.socket("rose")))
                assertEquals(8, server.requestCount)
                val requests = List(8) { requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
                assertEquals(3, requests.count { it.path == "/api/auth/ws-ticket" && it.method == "POST" })
                assertEquals("/api/audio/transcribe-stream?profile=rose&purpose=conversation", requests[3].path)
                assertEquals("/api/audio/speak-stream?profile=rose", requests[5].path)
                assertEquals("/api/audio/transcribe-stream?profile=jade", requests[7].path)
            }
        }

    @Test(timeout = 20_000L)
    fun discardsTicketWhenRouteOrServerWaitChangesAndRequiresAFreshInvocation() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val routes = MutableStateFlow(NetworkEnvironment(RouteKind.WIFI, epoch = 1L))
                val now = AtomicLong(1_000L)
                val services = ServiceAvailability(routes = routes, elapsed = now::get)
                val target = services.socket("rose", VoiceStreamPath.Input)
                val root = NativeGateway(api.origin, api.authenticatedHttpClient, services = { services }) { "account" }
                val gateway = root.withProfile("rose")
                val tickets = AtomicInteger()
                server.dispatcher =
                    object : Dispatcher() {
                        override fun dispatch(request: RecordedRequest): MockResponse =
                            when (request.path) {
                                "/api/profiles" -> MockResponse().setBody(profiles)
                                "/api/profiles/active" -> MockResponse().setBody(active)
                                "/api/auth/ws-ticket" -> {
                                    val issued = tickets.incrementAndGet()
                                    when (issued) {
                                        1 -> routes.value = NetworkEnvironment(RouteKind.MOBILE, epoch = 2L)
                                        2 -> services.begin(target).failure(ServiceIssue.SERVER, 120_000L)
                                    }
                                    MockResponse().setBody(ticket.replace("voice_test", "voice_test_$issued"))
                                }
                                else -> MockResponse().setResponseCode(429).setHeader("Retry-After", "60")
                            }
                    }

                suspend fun attempt(): Throwable? =
                    runCatching {
                        gateway.withVoiceSocket(VoiceStreamPath.Input, { true }) { error("Unexpected audio stream") }
                    }.exceptionOrNull()

                try {
                    assertEquals(ServiceIssue.INTERRUPTED, (attempt() as ServiceReadDeferred).issue)
                    assertEquals(3, server.requestCount)
                    assertEquals(ServiceIssue.SERVER, (attempt() as ServiceReadDeferred).issue)
                    assertEquals(4, server.requestCount)
                    routes.value = NetworkEnvironment(RouteKind.WIFI, epoch = 3L)
                    now.addAndGet(119_999L)
                    assertTrue(attempt() is ServiceReadDeferred)
                    assertEquals(4, server.requestCount)
                    now.incrementAndGet()
                    services.begin(target).failure(ServiceIssue.CONNECTION)
                    assertTrue(attempt() is ApiException)
                    assertEquals(3, tickets.get())
                    assertEquals(6, server.requestCount)
                    val requests = List(6) { requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
                    assertEquals("/api/audio/transcribe-stream?profile=rose", requests.last().path)
                    assertEquals("$GATEWAY_PROTOCOL, hermes-gateway-ticket.voice_test_3", requests.last().getHeader(WS_PROTOCOL_HEADER))
                } finally {
                    root.invalidateAuthentication()
                    services.retire()
                }
            }
        }
}
