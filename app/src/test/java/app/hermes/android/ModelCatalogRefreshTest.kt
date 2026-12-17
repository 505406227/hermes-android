package app.hermes.android

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class ModelCatalogRefreshTest {
    @Test
    fun overlappingChangesWaitForTheInitialReadAndCoalesce() =
        runTest {
            val events = MutableSharedFlow<Long>(extraBufferCapacity = 1)
            val busy = mutableStateOf(true)
            val watch = ModelCatalogWatch(events, 1, { busy.value }) { it == 9L }
            var reads = 0
            val job = launch { watch.collect { reads++ } }
            runCurrent()
            repeat(4) {
                events.emit(9)
                runCurrent()
            }
            assertEquals(0, reads)
            busy.value = false
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertEquals(1, reads)
            job.cancelAndJoin()
            events.emit(9)
            runCurrent()
            assertEquals(1, reads)
        }

    @Test
    fun aRetiredConnectionCannotRefreshAfterAnAccountChangeOrPickerDismissal() =
        runTest {
            val events = MutableSharedFlow<Long>(extraBufferCapacity = 1)
            val busy = mutableStateOf(true)
            var current = 3L
            val watch = ModelCatalogWatch(events, 1, { busy.value }) { it == current }
            var reads = 0
            val job = launch { watch.collect { reads++ } }
            runCurrent()
            events.emit(3)
            runCurrent()
            current = 4
            busy.value = false
            Snapshot.sendApplyNotifications()
            runCurrent()
            events.emit(3)
            runCurrent()
            assertEquals(0, reads)
            events.emit(4)
            runCurrent()
            assertEquals(1, reads)
            busy.value = true
            events.emit(4)
            runCurrent()
            job.cancelAndJoin()
            busy.value = false
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertEquals(1, reads)
        }

    @Test
    fun catalogPreservesTheLiveModelButOnlyOffersAuthorizedChoices() {
        val result =
            JSONObject(
                """{"profile":"alpha","provider":"one","model":"prior","providers":[
                {"slug":"one","name":"One","models":["new","new"],"authenticated":true,
                "usage":{"model_shares":[{"model_id":"unused","percent":50}]},"key_env":"SAMPLE_FIELD"},
                {"slug":"two","models":["unconfigured"],"authenticated":false}]}""",
            )
        val catalog = projectDesensitizedModelCatalog(result, "alpha")
        assertEquals("prior", catalog.currentModel)
        assertTrue(catalog.offers("one", "new"))
        assertFalse(catalog.offers("two", "unconfigured"))
        assertFalse(catalog.offers("one", "unused"))
        assertEquals(listOf("new"), catalog.selectableProviders().single().models)
        assertFalse(catalog.toString().contains("SAMPLE_FIELD"))
        assertTrue(runCatching { projectDesensitizedModelCatalog(result, "beta") }.exceptionOrNull() is ApiException)
    }

    @Test(timeout = 20000)
    fun webappTicketAndModelOptionsUseTheActiveProfileAndOnlyGlobalReadySignals() {
        val local = InetAddress.getLoopbackAddress()
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val client =
            OkHttpClient
                .Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .proxy(Proxy.NO_PROXY)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> {
                            check(hostname == "localhost")
                            return listOf(local)
                        }
                    },
                ).build()
        val server = MockWebServer()
        val peer = CatalogPeer()
        val tls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        server.useHttps(tls.sslSocketFactory(), false)
        server.protocols = listOf(Protocol.HTTP_1_1)
        server.start(local, 0)
        val base =
            server
                .url("/")
                .newBuilder()
                .host("localhost")
                .build()
        val root = NativeGateway(base, client, 4000, 4000) { "test-account" }
        val route = root.withProfile("alpha")
        val controls = SessionControlClient(base, client, root, "test-account", GatewayCapabilityCache(), SessionWriteCoordinator())
        try {
            server.enqueue(MockResponse().setBody("""{"ticket":"local_fixture","ttl_seconds":30}"""))
            server.enqueue(MockResponse().setHeader("Sec-WebSocket-Protocol", "hermes-gateway-v1").withWebSocketUpgrade(peer))
            runBlocking {
                withTimeout(12000) {
                    val signals = Channel<Long?>(Channel.UNLIMITED)
                    val picker = launch(start = CoroutineStart.UNDISPATCHED) { route.modelCatalogChanges.collect { signals.send(it) } }
                    val other =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            root.withProfile("beta").modelCatalogChanges.first { it != null }
                        }
                    try {
                        assertEquals(null, signals.receive())
                        val first = controls.fetchModelCatalog("alpha")
                        val generation = route.currentConnectionGeneration
                        assertTrue(generation > 0)
                        assertTrue(first.offers("one", "before"))
                        assertTrue(signals.tryReceive().isFailure)
                        peer.signal(",\"session_id\":\"\"")
                        assertEquals(generation, signals.receive())
                        assertTrue(controls.fetchModelCatalog("alpha").offers("one", "after"))
                        assertFalse(other.isCompleted)
                        repeat(2) {
                            val call = requireNotNull(peer.requests.poll())
                            assertEquals("model.options", call.getString("method"))
                            val params = call.getJSONObject("params")
                            assertEquals(setOf("profile", "include_unconfigured"), params.keys().asSequence().toSet())
                            assertEquals("alpha", params.getString("profile"))
                            assertEquals(false, params.get("include_unconfigured"))
                        }
                        assertTrue(peer.requests.isEmpty())
                        suspend fun draft(reply: String, expected: String?) {
                            peer.reasoning = reply
                            var modelsReady = false
                            val snapshot = controls.fetchModelCatalog("alpha", onFirstTurnModels = {
                                assertTrue(it.offers("one", "before"))
                                assertEquals(null, it.defaultReasoningEffort)
                                modelsReady = true
                            })
                            assertTrue(modelsReady)
                            val params = firstTurnParameters("alpha", FirstTurnCapabilities(true, true), snapshot, null)
                            assertEquals(expected, params.reasoningEffort)
                            assertEquals("before", params.model)
                            assertTrue(params.canSwitchReasoning)
                            assertEquals("model.options", peer.requests.remove().getString("method"))
                            val config = peer.requests.remove()
                            assertEquals("config.get", config.getString("method"))
                            val keys = config.getJSONObject("params")
                            assertEquals(setOf("profile", "key"), keys.keys().asSequence().toSet())
                            assertEquals("alpha", keys.getString("profile"))
                            assertEquals("reasoning", keys.getString("key"))
                            assertTrue(peer.requests.isEmpty())
                        }
                        draft("""{"value":"high","display":"hide"}""", "high")
                        draft("""{"value":"none","display":"show"}""", "none")
                        draft("""{"value":"ultra","profile":"beta"}""", null)
                        draft("""{"value":"unsupported"}""", null)
                        draft("""{"display":"show"}""", null)
                    } finally {
                        other.cancel()
                        picker.cancelAndJoin()
                        assertEquals(0L, route.currentConnectionGeneration)
                    }
                }
                withTimeout(4000) { peer.closed.await() }
            }
            assertEquals(2, server.requestCount)
            val mint = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("POST", mint.method)
            assertEquals("/api/auth/ws-ticket", mint.path)
            assertEquals("/api/ws", requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)).path)
        } finally {
            root.invalidateAuthentication()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            server.shutdown()
        }
    }

    private class CatalogPeer : WebSocketListener() {
        val requests = LinkedBlockingQueue<JSONObject>()
        val closed = CompletableDeferred<Unit>()
        private lateinit var peer: WebSocket
        @Volatile var reasoning = "{}"

        fun signal(extra: String = "") {
            peer.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"model_catalog.changed","payload":{}$extra}}""")
        }

        override fun onOpen(
            webSocket: WebSocket,
            response: Response,
        ) {
            peer = webSocket
            signal()
            peer.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""")
            signal(""","profile":"beta"""")
            signal(""","session_id":"chat"""")
            signal(""","seq":17""")
        }

        override fun onMessage(
            webSocket: WebSocket,
            text: String,
        ) {
            val request = JSONObject(text)
            val model = if (requests.isEmpty()) "before" else "after"
            requests.add(request)
            val result = when (request.getString("method")) {
                "model.options" -> """{"model":"$model","provider":"one","providers":[
                    {"slug":"one","models":["$model"],"capabilities":{"$model":{"reasoning":true}}}]}"""
                "config.get" -> reasoning
                else -> error("Unexpected RPC")
            }
            webSocket.send("""{"jsonrpc":"2.0","id":${request.getLong("id")},"result":$result}""")
        }

        override fun onClosing(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) {
            webSocket.close(code, null)
        }

        override fun onClosed(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) {
            closed.complete(Unit)
        }
    }
}
