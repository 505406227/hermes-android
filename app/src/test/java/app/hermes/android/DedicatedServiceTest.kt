package app.hermes.android

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DedicatedServiceTest {
    private val wifi = NetworkEnvironment(RouteKind.WIFI, internet = true, validated = true)
    private val routes = MutableStateFlow(wifi)
    private val owner = ServiceAvailability(routes = routes)

    @Test
    fun approvalsAndCacheDoNotCrossAccountRevocationOrAReplacementLogin() =
        runBlocking {
            MockWebServer().use { server ->
                val consent = RichEmbedConsentStore()
                val client = RichEmbedMetadataClient(consent, allowLoopbackForTest = true, services = owner)
                val descriptor =
                    RichUrlEmbedDescriptor(
                        RichEmbedProvider.YOUTUBE,
                        "https://www.youtube.com/watch?v=abc123def45",
                        "youtube.com",
                        oEmbedEndpoint = server.url("/fixture").toString(),
                    )
                server.enqueue(MockResponse().setBody("""{"title":"cached"}"""))
                assertTrue(client.fetchMetadata("one", descriptor) is RichEmbedFetchResult.ConsentRequired)
                assertEquals(0, server.requestCount)
                consent.allowProvider("one", descriptor.provider)
                assertTrue(client.fetchMetadata("one", descriptor) is RichEmbedFetchResult.Loaded)
                routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), true)
                val offline = client.fetchMetadata("one", descriptor) as RichEmbedFetchResult.Loaded
                assertEquals("cached", offline.metadata.title)
                assertTrue(client.fetchMetadata("two", descriptor, explicitOneShotConsent = true) is RichEmbedFetchResult.Failed)
                consent.revokeProvider("one", descriptor.provider)
                assertTrue(client.fetchMetadata("one", descriptor) is RichEmbedFetchResult.ConsentRequired)
                consent.allowProvider("one", descriptor.provider)
                assertTrue(client.fetchMetadata("one", descriptor) is RichEmbedFetchResult.Failed)
                assertEquals(1, server.requestCount)
                routes.value = routes.value.transition(wifi, true)
                server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
                assertTrue(client.fetchMetadata("one", descriptor) is RichEmbedFetchResult.Failed)
                assertTrue(client.fetchMetadata("one", descriptor, manual = true) is RichEmbedFetchResult.Failed)
                assertEquals(2, server.requestCount)
                owner.retire()
                assertTrue(runCatching { client.fetchMetadata("one", descriptor) }.isFailure)
            }
        }

    @Test
    fun aSitePermissionCannotShareLinkDetailsAcrossBotsOrReissuedGrants() =
        runBlocking {
            MockWebServer().use { server ->
                val consent = RichEmbedConsentStore()
                val client = RichEmbedMetadataClient(consent, allowLoopbackForTest = true, services = owner)
                val link =
                    RichUrlEmbedDescriptor(
                        RichEmbedProvider.VIMEO,
                        "https://vimeo.com/123",
                        "vimeo.com",
                        oEmbedEndpoint = server.url("/fixture").toString(),
                    )
                val first = PhoneProfileAccess()
                val second = PhoneProfileAccess()
                consent.allowPreview("account", link)
                server.enqueue(MockResponse().setBody("""{"title":"first"}"""))
                assertTrue(client.fetchMetadata("account", link, grant = first) is RichEmbedFetchResult.Loaded)
                routes.value = wifi.transition(NetworkEnvironment(RouteKind.NONE), true)
                assertTrue(client.fetchMetadata("account", link, grant = second) is RichEmbedFetchResult.Failed)
                first.revoke()
                assertTrue(client.fetchMetadata("account", link, grant = first) is RichEmbedFetchResult.Blocked)
                client.clearGrantCache(first)
                assertTrue(client.fetchMetadata("account", link, grant = PhoneProfileAccess()) is RichEmbedFetchResult.Failed)
                assertEquals(1, server.requestCount)
                routes.value = routes.value.transition(wifi, true)
                server.enqueue(MockResponse().setBody("""{"title":"second"}"""))
                val now = client.fetchMetadata("account", link, grant = second) as RichEmbedFetchResult.Loaded
                assertEquals("second", now.metadata.title)
                assertEquals(2, server.requestCount)
                owner.retire()
            }
        }

    @Test
    fun throttledMarketplaceSearchDoesNotDisableLocalImportOrOtherServices() =
        runBlocking {
            MockWebServer().use { server ->
                val marketplace =
                    VsCodeMarketplaceClient(
                        galleryEndpoint = server.url("/query"),
                        allowLoopbackHttp = true,
                        services = owner,
                    )
                val target = ServiceTarget.phone(ServiceId.VISUALSTUDIO_GALLERY, ServiceAction.DISCOVER)
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "120"))
                assertTrue(runCatching { marketplace.searchThemes("first") }.isFailure)
                assertTrue(runCatching { marketplace.searchThemes("second") }.exceptionOrNull() is ServiceReadDeferred)
                assertEquals(ServiceIssue.SERVER, owner.state(target).issue)
                assertEquals(ServiceStatus.UNKNOWN, owner.state(target.copy(service = ServiceId.VISUALSTUDIO_VSIX)).status)
                assertEquals(ServiceStatus.AVAILABLE, owner.decision(emptyList()).status)
                assertEquals(1, server.requestCount)
            }
        }

    @Test
    fun aRealSocketUpgradeTracksOnlyItsOwnChannelAndRevokeBlocksWrites() {
        val http = OkHttpClient()
        val profile = ServiceScope.of("alpha")
        val target = ServiceTarget(ServiceId.HERMES_WS_DISPLAY, ServiceAction.STREAM, owner.instancePath, profile = profile)
        val connected = CountDownLatch(1)
        val done = CountDownLatch(1)
        val callback = AtomicReference<WebSocket?>()
        val listener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    callback.set(webSocket)
                    connected.countDown()
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    done.countDown()
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    done.countDown()
                }
            }
        MockWebServer().use { server ->
            val peer =
                object : WebSocketListener() {
                    override fun onClosing(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        webSocket.close(1000, null)
                    }
                }
            server.enqueue(MockResponse().withWebSocketUpgrade(peer))
            val request = Request.Builder().url(server.url("/observe")).build()
            val socket = http.openObservedSocket(owner, target, request, listener)
            try {
                assertTrue(connected.await(4, TimeUnit.SECONDS))
                assertSame(socket, callback.get())
                assertEquals(ServiceStatus.AVAILABLE, owner.state(target).status)
                assertEquals(ServiceStatus.UNKNOWN, owner.state(target.copy(action = ServiceAction.WRITE)).status)
                owner.restrictProfiles(setOf("beta"))
                assertFalse(socket.send("revoked"))
                assertEquals(ServiceStatus.UNKNOWN, owner.state(target).status)
                assertEquals(1, server.requestCount)
            } finally {
                socket.close(1000, null)
                done.await(2, TimeUnit.SECONDS)
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun aRejectedVoiceHandshakeCannotAuthorizeTheGatewayOrAnotherVoiceEngine() {
        val http = OkHttpClient()
        val target = ServiceTarget.phone(liveVoiceService(LiveVoiceChatMode.GEMINI_LIVE), ServiceAction.STREAM)
        val done = CountDownLatch(1)
        val listener =
            object : WebSocketListener() {
                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    done.countDown()
                }
            }
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "120"))
            val request = Request.Builder().url(server.url("/voice")).build()
            http.openObservedSocket(owner, target, request, listener)
            try {
                assertTrue(done.await(4, TimeUnit.SECONDS))
                assertEquals(ServiceIssue.RATE_LIMITED, owner.state(target).issue)
                assertFalse(owner.mayRead(target, manual = true))
                assertEquals(ServiceStatus.UNKNOWN, owner.state(target.copy(service = ServiceId.VOICE_DIRECT_GPT)).status)
                assertEquals(ServiceStatus.UNKNOWN, owner.state(owner.socket("alpha", VoiceStreamPath.Input)).status)
                assertEquals(1, server.requestCount)
            } finally {
                http.dispatcher.executorService.shutdown()
                http.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun unresolvedParallelReceiptsRemainVerifiableAcrossRestartAndCannotRepeatAnAction() {
        val prefs = SectionGhFakeSharedPreferences()
        val log = MobileReceiptLog(prefs, "alpha")
        val binding = MobileBinding("fixture", "x".repeat(43))
        val first = MobileTask("one", "a".repeat(32), "alarms.create", JSONObject().put("name", "private label"))
        val second = MobileTask("two", "b".repeat(32), "calendar.events", JSONObject())
        val replacement = MobileTask("one", "c".repeat(32), first.operation, first.arguments)
        val result = JSONObject().put("status", "succeeded").put("data", "local data")
        val reservation = requireNotNull(log.reserve(binding, first))
        try {
            assertNull(MobileReceiptLog(prefs, "alpha").reserve(binding, replacement))
            val one = log.prepare(binding, first, result, parallel = true)
            val two = log.prepare(binding, second, result, parallel = true)
            val reopened = MobileReceiptLog(prefs, "alpha")
            assertEquals(listOf(one, two), reopened.outstanding(binding))
            reopened.settle(binding, two)
            assertEquals(one, log.pending(binding))
            assertFalse(prefs.all.toString().contains("private label"))
            assertFalse(prefs.all.toString().contains("local data"))
        } finally {
            log.release(reservation)
        }
        assertNull(log.reserve(binding, replacement))
        log.settle(binding, requireNotNull(log.pending(binding)))
        assertFalse(log.hasPending)
        assertNull(log.reserve(binding, replacement))
        assertNull(log.reserve(binding, second))
    }
}
