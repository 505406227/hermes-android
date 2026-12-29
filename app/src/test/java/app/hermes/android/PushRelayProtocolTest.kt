package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class PushRelayProtocolTest {
    private val install = "a".repeat(64)
    private val invitation = "A".repeat(43)
    private val secret = "B".repeat(43)
    private val eventId = "2".repeat(64)
    private val attempt = "3".repeat(32)
    private val scope = relayScope("synthetic", "rose", install)
    private val session = "20260401_123456_abcdefgh"
    private val stamp = relayStamp(scope, session, "approval:synthetic-request")

    private fun response(value: Any) =
        MockResponse()
            .addHeader("Content-Type", "application/json")
            .setBody(value.toString())

    private fun envelope(
        entry: RelayRegistration,
        op: String,
    ) = JSONObject()
        .put("v", 1)
        .put("op", op)
        .put("device", entry.device)
        .put("install", entry.target.install)
        .put("scope", entry.scope)
        .put("revision", entry.revision)
        .put("now", 1000)

    private fun event() =
        JSONObject()
            .put("event", eventId)
            .put("seq", 1)
            .put("session", session)
            .put("kind", "approval")
            .put("state", "ready")
            .put("at", 960)
            .put("expires", 1200)

    private fun page(entry: RelayRegistration) =
        envelope(entry, "sync")
            .put("events", JSONArray().put(event()))
            .put("after", 0)
            .put("expires", 3600)

    private suspend fun withRelay(block: suspend (MockWebServer, RelayRegistration, OkHttpClient) -> Unit) {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val loopback = InetAddress.getLoopbackAddress()
        val serverKeys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val trusted = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val client =
            PushRelay.isolatedClient(
                OkHttpClient
                    .Builder()
                    .sslSocketFactory(trusted.sslSocketFactory(), trusted.trustManager)
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                        },
                    ).build(),
            )
        MockWebServer().use { server ->
            server.useHttps(serverKeys.sslSocketFactory(), false)
            server.start(loopback, 0)
            val target =
                RelayTarget(
                    install,
                    server
                        .url("/push/")
                        .newBuilder()
                        .host("localhost")
                        .build(),
                )
            val registration = RelayRegistration(relayNonce(), "rose", scope, target, RelayFlags(true, true))
            try {
                block(server, registration, client)
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test
    fun onlyThePublicConnectorStatusIsReadOnTheSignedInDashboard() =
        runBlocking {
            withDashboardTestApi { dashboard, api ->
                for (version in listOf("2.0.3", "2.0.4")) {
                    dashboard.enqueue(
                        response(
                            JSONObject()
                                .put("state", "ready")
                                .put("plugin_version", version)
                                .put("protocol_version", 2)
                                .put("profiles", JSONArray().put("rose")),
                        ),
                    )
                    dashboard.enqueue(
                        response(
                            JSONObject()
                                .put("paired", true)
                                .put("notifications_ready", true)
                                .put("source", "environment")
                                .put("install_id", install)
                                .put("relay_url", "https://relay.invalid/notify-base"),
                        ),
                    )
                    val result = api.mobileConnector("rose").pushTarget()
                    assertEquals("https://relay.invalid/notify-base".toHttpUrl(), result.url)
                    for (suffix in listOf("setup", "pair?profile=rose")) {
                        val request = dashboard.takeRequest()
                        assertEquals("GET", request.method)
                        assertEquals("/api/plugins/hermes-mobile-app-connector/$suffix", request.path)
                        assertTrue(request.getHeader("Authorization") != null)
                        assertEquals(0L, request.bodySize)
                    }
                }
                assertEquals(4, dashboard.requestCount)
            }
        }

    @Test
    fun relaySetupDistinguishesAnUnverifiedConnectorFromAccessAndNetworkFailures() =
        runBlocking {
            withDashboardTestApi { server, api ->
                server.enqueue(
                    response(
                        JSONObject()
                            .put("state", "ready")
                            .put("plugin_version", "2.0.2")
                            .put("protocol_version", 2)
                            .put("profiles", JSONArray().put("rose")),
                    ),
                )
                val error = runCatching { api.mobileConnector("rose").pushTarget() }.exceptionOrNull() as MobileSetupProblem
                assertEquals(SharingAvailability.UnverifiedVersion, error.availability)
                assertTrue(relayProbeFailure(error).contains("2.0.3"))
                assertTrue(relayProbeFailure(ApiException("private", 403)).contains("权限"))
                assertTrue(relayProbeFailure(java.io.IOException("private")).contains("网络"))
                assertEquals(1, server.requestCount)
            }
        }

    @Test
    fun httpsDeviceWireCarriesOnlyOnePurposeSpecificBearerAndEchoesExactReceipts() =
        runBlocking {
            withRelay { server, pending, http ->
                val entry = pending.copy(stage = RelayStage.Active)
                val withdrawn = entry.copy(stage = RelayStage.Retiring, revision = 2)
                server.enqueue(response(envelope(pending, "enroll").put("status", "registered")))
                server.enqueue(response(page(entry)))
                server.enqueue(response(envelope(entry, "bind").put("status", "bound").put("event", eventId).put("stamp", stamp)))
                server.enqueue(response(envelope(entry, "claim").put("attempt", attempt).put("event", eventId).put("granted", true)))
                server.enqueue(response(envelope(entry, "posted").put("attempt", attempt).put("event", eventId).put("status", "posted")))
                server.enqueue(response(envelope(entry, "read").put("event", eventId).put("status", "read")))
                server.enqueue(response(envelope(withdrawn, "retire").put("status", "retired")))
                PushRelay(pending, secret, {}, http).enroll(invitation)
                val relay = PushRelay(entry, secret, {}, http)
                val item =
                    relay
                        .sync()
                        .events.keys
                        .single()
                assertEquals(stamp, (relay.bind(item, listOf(stamp)) as RelayBinding.Bound).stamp)
                assertTrue(relay.claim(item, attempt, stamp))
                relay.posted(item, attempt)
                relay.read(item)
                PushRelay(withdrawn, secret, {}, http).retire()
                for (method in listOf("enroll", "sync", "bind", "claim", "posted", "read", "retire")) {
                    val request = checkNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                    assertEquals("POST", request.method)
                    assertEquals("/push/v1/$method", request.path)
                    val auth = if (method == "enroll") invitation else secret
                    assertEquals("Bearer $auth", request.getHeader("Authorization"))
                    assertNull(request.getHeader("Cookie"))
                    assertNull(request.getHeader(DEVICE_HEADER))
                    val body = request.body.readUtf8()
                    for (sensitive in listOf("synthetic", "rose", invitation, secret, session, "prompt", "preview")) {
                        assertFalse(body.contains(sensitive))
                    }
                    val json = JSONObject(body)
                    if (method == "enroll") assertEquals(phoneTextDigest(secret), json.getString("proof"))
                    if (method == "claim") assertEquals(stamp, json.getString("stamp"))
                    if (method == "bind") assertEquals(stamp, json.getJSONArray("candidates").getString(0))
                    if (method == "sync") assertTrue(json.has("fid") && json.isNull("fid"))
                }
            }
        }

    @Test
    fun historyAssociationsAreScopedOptInAndNeverPersistedInTheWireEvent() =
        runBlocking {
            withRelay { server, pending, http ->
                val entry = pending.copy(stage = RelayStage.Active)
                val relay = PushRelay(entry, secret, {}, http)
                val row = event().put("kind", "reply").put("alias", install).put("binding", JSONObject.NULL)
                val body = page(entry).put("events", JSONArray().put(row))
                server.enqueue(response(body))
                val result = relay.sync()
                assertTrue(JSONObject(server.takeRequest().body.readUtf8()).getBoolean("associations"))
                val association = result.associations.getValue(result.events.keys.single())
                assertEquals(install, association.alias)
                assertNull(association.binding)
                val event = result.events.keys.single()
                server.enqueue(response(JSONObject().put("error", "result_changed")).setResponseCode(409))
                val stale = runCatching { relay.bind(event, listOf(stamp), event.sequence + 1) }.exceptionOrNull()
                assertEquals("result_changed", (stale as RelayProblem).reason)
                assertEquals(event.sequence + 1, JSONObject(server.takeRequest().body.readUtf8()).getLong("through"))
                assertEquals(2, server.requestCount)
                for (invalid in listOf("raw", 12, JSONObject.NULL)) {
                    row.put("alias", invalid)
                    server.enqueue(response(body))
                    assertTrue(runCatching { relay.sync() }.isFailure)
                }
                row.put("alias", install).put("binding", "plaintext")
                server.enqueue(response(body))
                assertTrue(runCatching { relay.sync() }.isFailure)
            }
        }

    @Test
    fun oldLedgersRetryOnlyTheReadAfterExplicitUnsupportedFieldRejection() =
        runBlocking {
            withRelay { server, pending, http ->
                val entry = pending.copy(stage = RelayStage.Active)
                val relay = PushRelay(entry, secret, {}, http)
                server.enqueue(response(JSONObject().put("error", "invalid")).setResponseCode(400))
                server.enqueue(response(page(entry)))
                assertTrue(relay.sync().associations.isEmpty())
                assertTrue(JSONObject(server.takeRequest().body.readUtf8()).has("associations"))
                assertFalse(JSONObject(server.takeRequest().body.readUtf8()).has("associations"))
                server.enqueue(response(JSONObject().put("error", "revoked")).setResponseCode(403))
                assertTrue(runCatching { relay.sync() }.isFailure)
                assertEquals(3, server.requestCount)
            }
        }

    @Test
    fun aChangedRevisionReachesTheRelayBeforeReceiptsAndAnUnknownAttemptIsNotReplayed() =
        runBlocking {
            withRelay { server, pending, http ->
                val memory = ChatReadingPositionStoreTest.InMemoryReadingPrefs { true }
                val store = PushRelayStore(memory, cancel = {})
                assertTrue(store.reserve(pending))
                val old = store.activate(pending)
                val event = RelayEvent.read(event())
                val stale = store.merge(old, RelayPage(1000, 0, mapOf(event to RelayDisposition.Ready)), 1000).single()
                requireNotNull(store.publish(old, requireNotNull(store.beginClaim(old, stale))) { true })
                val fresh = store.update(old, RelayFlags(false, true))
                server.enqueue(response(page(fresh)))
                server.enqueue(response(JSONObject().put("error", "mismatch")).setResponseCode(409))
                val relay = PushRelay(fresh, secret, {}, http)
                PushRelayCoordinator.syncFirst(store, relay, fresh)
                assertEquals("/push/v1/sync", server.takeRequest().path)
                val posted = server.takeRequest()
                assertEquals("/push/v1/posted", posted.path)
                assertEquals(fresh.revision, JSONObject(posted.body.readUtf8()).getLong("revision"))
                assertTrue(store.items(fresh.device).isEmpty())
            }
        }

    @Test
    fun missingCapabilitiesMalformedPagesAndForeignOrRepeatedEventReceiptsFailClosed() =
        runBlocking {
            withRelay { server, pending, http ->
                val entry = pending.copy(stage = RelayStage.Active)
                val relay = PushRelay(entry, secret, {}, http)
                val cases =
                    listOf(
                        page(entry).put("v", "1"),
                        page(entry).put("device", relayNonce()),
                        page(entry).put("scope", relayScope("synthetic", "lily", install)),
                        page(entry).put("install", "d".repeat(64)),
                        page(entry).put("op", "enroll"),
                        page(entry).put("revision", 2),
                        page(entry).put("error", "denied"),
                        page(entry).put("events", JSONArray().put(event()).put(event().put("seq", 2))),
                        page(entry).put("events", JSONArray().put(event().put("kind", "secret"))),
                        page(entry).put("events", JSONArray().put(event().put("session", "../other"))),
                        page(entry).put("events", JSONArray().put(event().put("expires", 999))),
                        page(entry).put("events", JSONArray().put(event().put("body", "hidden"))),
                        page(entry).put("events", JSONArray().put(event().put("state", "claimed"))),
                    )
                for (value in cases) {
                    server.enqueue(response(value))
                    assertTrue(runCatching { relay.sync() }.isFailure)
                }
                server.enqueue(response(page(entry).toString().replaceFirst("{", "{\"v\":1,")))
                assertTrue(runCatching { relay.sync() }.isFailure)
                val item = RelayEvent.read(event())
                for (receipt in listOf(
                    envelope(entry, "claim").put("attempt", relayNonce()).put("event", eventId).put("granted", true),
                    envelope(entry, "claim").put("attempt", attempt).put("event", install).put("granted", true),
                    envelope(entry, "claim").put("attempt", attempt).put("event", eventId).put("granted", "true"),
                )) {
                    server.enqueue(response(receipt))
                    assertTrue(runCatching { relay.claim(item, attempt, stamp) }.isFailure)
                }
                server.enqueue(response(envelope(entry, "bind").put("status", "bound").put("event", eventId).put("stamp", install)))
                assertTrue(runCatching { relay.bind(item, listOf(stamp)) }.isFailure)
            }
        }

    @Test
    fun dashboardChangesBeforeOrDuringARequestAndRedirectsCannotPublishAnything() =
        runBlocking {
            withRelay { server, pending, http ->
                var checks = 0
                val active = pending.copy(stage = RelayStage.Active)
                val revoked = PushRelay(active, secret, { check(++checks < 3) }, http)
                server.enqueue(response(page(active)))
                assertTrue(runCatching { revoked.sync() }.isFailure)
                assertTrue(runCatching { revoked.sync() }.isFailure)
                assertEquals(1, server.requestCount)
                server.enqueue(MockResponse().setResponseCode(307).addHeader("Location", server.url("/follow")))
                val relay = PushRelay(active, secret, {}, http)
                assertTrue(runCatching { relay.sync() }.isFailure)
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun connectorDeliveriesCanOpenOnlyTheirVerifiedTranscriptWithoutBroadeningPromptSources() {
        val prompt = RelayEvent.read(event())
        val delivery = prompt.copy(kind = "delivery")
        assertTrue(prompt.accepts(SessionInfo(session, source = "gui")))
        for (source in listOf("cron", "push")) {
            val info = SessionInfo(session, source = source)
            assertTrue(delivery.accepts(info))
            assertFalse(prompt.accepts(info))
            assertFalse(delivery.accepts(info.copy(id = "newer-session")))
            assertFalse(delivery.accepts(info.copy(archived = true)))
        }
        assertFalse(delivery.accepts(SessionInfo(session, source = "telegram")))
        assertFalse(prompt.accepts(SessionInfo(session, source = "")))
    }

    @Test
    fun pendingStatusMustBelongToOneExactSession() {
        val row = JSONObject().put("id", "live-session").put("session_key", session).put("status", "waiting")
        val sessions = JSONArray().put(row)
        val snapshot = JSONObject().put("sessions", sessions)
        assertTrue(relayWaiting(snapshot, session))
        assertFalse(relayWaiting(snapshot, "other"))
        row.put("status", "idle")
        assertFalse(relayWaiting(snapshot, session))
        row.put("status", "waiting")
        sessions.put(JSONObject(row.toString()).put("id", "second"))
        assertFalse(relayWaiting(snapshot, session))
    }

    @Test
    fun nonJsonEmptyAndOversized429Or503RecordServerDelayAndReturnRelayProblem() =
        runBlocking {
            withRelay { server, pending, http ->
                val now = AtomicLong(1_000L)
                val services = ServiceAvailability(elapsed = now::get)
                val entry = pending.copy(stage = RelayStage.Active)
                val relay = PushRelay(entry, secret, {}, http, services)
                val dateHeader = "Wed, 21 Oct 2015 07:28:00 GMT"
                val retryDate = "Wed, 21 Oct 2015 07:28:45 GMT"

                // HTML 429 with HTTP-date Retry-After adjusted by Date.
                server.enqueue(
                    MockResponse()
                        .setResponseCode(429)
                        .addHeader("Content-Type", "text/html")
                        .addHeader("Date", dateHeader)
                        .addHeader("Retry-After", retryDate)
                        .setBody("<html>rate limited</html>"),
                )
                val first = runCatching { relay.sync() }.exceptionOrNull() as RelayProblem
                assertEquals(429, first.status)
                assertEquals("rate_limited", first.reason)
                assertEquals(45_000L, first.retryAfterMs)

                // Subsequent non-retire op is blocked locally by the shared serverTarget delay.
                val blocked = runCatching { relay.firebase("app.hermes.android") }.exceptionOrNull() as RelayProblem
                assertEquals(429, blocked.status)
                assertFalse(blocked.dispatched)
                assertEquals(1, server.requestCount)

                // Advance clock past first cooldown; test empty 503.
                now.addAndGet(45_000L)
                server.enqueue(
                    MockResponse()
                        .setResponseCode(503)
                        .addHeader("Retry-After", "30"),
                )
                val second = runCatching { relay.sync() }.exceptionOrNull() as RelayProblem
                assertEquals(503, second.status)
                assertEquals("service_unavailable", second.reason)
                assertEquals(30_000L, second.retryAfterMs)

                // Advance clock; test oversized non-error JSON 429 still records server delay and returns fallback.
                now.addAndGet(30_000L)
                server.enqueue(
                    MockResponse()
                        .setResponseCode(429)
                        .addHeader("Content-Type", "application/json")
                        .addHeader("Retry-After", "20")
                        .setBody("{\"error\":\"" + "x".repeat(1_100_000) + "\"}"),
                )
                val third = runCatching { relay.sync() }.exceptionOrNull() as RelayProblem
                assertEquals(429, third.status)
                assertEquals("rate_limited", third.reason)
                assertEquals(20_000L, third.retryAfterMs)

                // Valid JSON 503 preserves the server's explicit error reason.
                now.addAndGet(20_000L)
                server.enqueue(
                    MockResponse()
                        .setResponseCode(503)
                        .addHeader("Content-Type", "application/json")
                        .addHeader("Retry-After", "10")
                        .setBody("""{"error":"overloaded"}"""),
                )
                val fourth = runCatching { relay.sync() }.exceptionOrNull() as RelayProblem
                assertEquals(503, fourth.status)
                assertEquals("overloaded", fourth.reason)
                assertEquals(10_000L, fourth.retryAfterMs)
            }
        }

    @Test
    fun isolatedClientPreservesCancellationAndOriginalGuardAbortException() =
        runBlocking {
            withRelay { server, pending, http ->
                val active = pending.copy(stage = RelayStage.Active)
                server.enqueue(response(page(active)))
                val cancelReason = CancellationException("caller cancelled")
                val cancelledRelay = PushRelay(active, secret, { throw cancelReason }, http)
                val caughtCancel = runCatching { cancelledRelay.sync() }.exceptionOrNull()
                assertTrue(caughtCancel is CancellationException)
                assertEquals(0, server.requestCount)

                // Direct network-interceptor test: NativeWriteGuardAbortedException is rethrown without double-wrapping.
                val preWrapped = NativeWriteGuardAbortedException(IllegalStateException("revoked"))
                val req =
                    okhttp3.Request
                        .Builder()
                        .url(
                            server
                                .url("/push/v1/sync")
                                .newBuilder()
                                .host("localhost")
                                .build(),
                        ).post(OneShotRequestBody("{}".encodeToByteArray()))
                        .tag(NativeWriteGuard::class.java, NativeWriteGuard { throw preWrapped })
                        .build()
                val caught = runCatching { http.newCall(req).execute() }.exceptionOrNull()
                assertTrue(caught === preWrapped)
                assertEquals(0, server.requestCount)

                // Direct network-interceptor test: CancellationException is wrapped in NativeWriteGuardAbortedException.
                val innerCancel = CancellationException("wire cancel")
                val cancelReq =
                    okhttp3.Request
                        .Builder()
                        .url(
                            server
                                .url("/push/v1/sync")
                                .newBuilder()
                                .host("localhost")
                                .build(),
                        ).post(OneShotRequestBody("{}".encodeToByteArray()))
                        .tag(NativeWriteGuard::class.java, NativeWriteGuard { throw innerCancel })
                        .build()
                val caughtWireCancel = runCatching { http.newCall(cancelReq).execute() }.exceptionOrNull()
                assertTrue(caughtWireCancel is NativeWriteGuardAbortedException)
                assertTrue((caughtWireCancel as NativeWriteGuardAbortedException).originalCause === innerCancel)
                assertEquals(0, server.requestCount)
            }
        }
}
