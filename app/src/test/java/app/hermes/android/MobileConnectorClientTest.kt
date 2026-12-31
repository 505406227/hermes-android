package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class MobileConnectorClientTest {
    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private val setup = """{"protocol_version":2,"plugin_version":"2.0.3","state":"ready","profiles":["lab"]}"""
    private val row = """{"profile":"lab","device_id":"phone","id":"r1","operation":"calendar.events","status":"running",
        "created_at":1767225600.5,"expires_at":1767225900.5,"result":null,"lease":"11111111111111111111111111111111","arguments":{"calendar_ids":["work"],
        "start":"2026-01-01T00:00:00Z","end":"2026-01-01T01:00:00Z"}}"""

    @Test
    fun checkingCompatibilityNeverRegistersOrFollowsARedirectAndRejectsAnAmbiguousProfile() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                MockWebServer().use { other ->
                    other.start(java.net.InetAddress.getLoopbackAddress(), 0)
                    other.enqueue(json(setup))
                    server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/wrong")))
                    assertTrue(runCatching { client.setup() }.isFailure)
                    assertEquals(0, other.requestCount)
                }
                val cases =
                    listOf(
                        json(setup.replace("2.0.3", "3.0.0")),
                        json(setup.replace("ready", "pending")),
                        json(setup.replace("[\"lab\"]", "[\"lab\",null]")),
                        json(setup.replace("[\"lab\"]", "[\"lab\",\"lab\"]")),
                        json(JSONObject(setup).apply { remove("profiles") }.toString()),
                        MockResponse().setHeader("Content-Type", "text/html").setBody("<p>Login</p>"),
                        MockResponse().setResponseCode(404),
                        MockResponse().setResponseCode(403),
                    )
                for ((index, response) in cases.withIndex()) {
                    server.enqueue(response)
                    assertTrue("Unexpected acceptance for response $index", runCatching { client.setup() }.isFailure)
                }
                server.enqueue(json(setup.replace("2.0.3", "2.0.2")))
                assertEquals("2.0.2", client.setup())
                assertEquals(cases.size + 2, server.requestCount)
                repeat(server.requestCount) {
                    val request = server.takeRequest()
                    assertEquals("GET", request.method)
                    assertEquals("/api/plugins/hermes-mobile-app-connector/setup", request.path)
                    assertNull(request.getHeader(DEVICE_HEADER))
                }
            }
        }

    @Test
    fun refreshingTheSameAddressSeparatesPermissionsReadOnlyAndUnsupportedVersions() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val cases =
                    listOf(
                        MockResponse().setResponseCode(503) to SharingAvailability.Offline,
                        MockResponse().setResponseCode(403) to SharingAvailability.Denied,
                        json(setup.replace("lab", "other")) to SharingAvailability.Unlisted,
                        json(setup.replace("ready", "pending")) to SharingAvailability.Starting,
                        json(setup.replace("2.0.3", "2.0.2")) to SharingAvailability.ReadOnly,
                        json(setup.replace("2.0.3", "2.0.4")) to SharingAvailability.Ready,
                        json(setup.replace("2.0.3", "2.1.0")) to SharingAvailability.UnverifiedVersion,
                        json(setup.replace("\"lab\"", "\"lab\",\"lab\"")) to SharingAvailability.InvalidScope,
                        json(setup.replace("version\":2", "version\":1")) to SharingAvailability.Incompatible,
                        MockResponse().setResponseCode(404) to SharingAvailability.NotSupported,
                        json(setup) to SharingAvailability.Ready,
                    )
                for ((response, expected) in cases) {
                    server.enqueue(response)
                    val actual = probeMobileSharing(client::setup)
                    assertEquals(expected, actual)
                    assertEquals(expected == SharingAvailability.ReadOnly || expected == SharingAvailability.Ready, actual.readable)
                    assertEquals("GET", server.takeRequest().method)
                }
                assertEquals(cases.size, server.requestCount)
            }
        }

    @Test
    fun setupWaitSurvivesReopeningAndManualChecksOnlyForThisAccountEndpoint() =
        runBlocking {
            for ((code, expected) in listOf(429 to SharingAvailability.RateLimited, 503 to SharingAvailability.ServerBusy)) {
                withDashboardTestApi { server, api ->
                    val response = MockResponse().setResponseCode(code)
                    if (code == 429) {
                        response.setHeader("Retry-After", "120")
                    } else {
                        response.setHeader("Date", "Wed, 21 Oct 2015 07:28:00 GMT")
                        response.setHeader("Retry-After", "Wed, 21 Oct 2015 07:30:00 GMT")
                    }
                    server.enqueue(response)
                    server.enqueue(json(setup))
                    val first = api.mobileConnector("lab")
                    assertEquals(expected, probeMobileSharingV2(first::setupV2))
                    val request = requireNotNull(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals("GET", request.method)
                    assertEquals("/api/plugins/hermes-mobile-app-connector/setup", request.path)
                    val services = api.services
                    val target = services.mobileSetupTarget()
                    val until = requireNotNull(services.state(target).retryAtMs)
                    assertTrue(services.isServerDelayed(target))
                    assertTrue(requireNotNull(services.remainingRetryAfterMs(target)) in 100_000L..120_000L)
                    assertTrue(!expected.readable)
                    assertTrue(!expected.problem.isNullOrBlank())
                    assertTrue(!services.mayRead(target, manual = true))
                    assertEquals(expected, probeMobileSharingV2(api.mobileConnector("lab")::setupV2))
                    assertEquals(expected, probeMobileSharingV2(api.mobileConnector("other")::setupV2))
                    assertEquals(expected, probeMobileSharing(first::setup))
                    assertEquals(until, services.state(target).retryAtMs)
                    assertEquals(1, server.requestCount)
                    withDashboardTestApi { otherServer, otherApi ->
                        otherServer.enqueue(json(setup))
                        assertEquals(SharingAvailability.Ready, probeMobileSharingV2(otherApi.mobileConnector("lab")::setupV2))
                        assertEquals(1, otherServer.requestCount)
                    }
                    services.forget(target)
                    assertEquals(SharingAvailability.Ready, probeMobileSharingV2(first::setupV2))
                    assertEquals(2, server.requestCount)
                }
            }
        }

    @Test
    fun setupDelayExpiresWithoutBlockingIndependentReceiptReads() {
        var now = 100L
        val services = ServiceAvailability(local = true, elapsed = { now })
        val setupTarget = services.mobileSetupTarget()
        val receipt = services.rest("/api/plugins/hermes-mobile-app-connector/requests/r1", profile = "lab")
        try {
            services.begin(setupTarget).failure(ServiceIssue.SERVER, 120_000L)
            now += 119_999L
            assertTrue(runCatching { services.requireMobileSetupRead() }.exceptionOrNull() is ServiceReadDeferred)
            services.requireRead(receipt)
            now++
            services.requireMobileSetupRead()
            services.begin(receipt).failure(ServiceIssue.RATE_LIMITED, 60_000L)
            services.requireMobileSetupRead()
        } finally {
            services.retire()
        }
    }

    @Test
    fun manualInspectionHonorsOnlyTheMatchingReceiptWait() =
        runBlocking {
            for (code in listOf(429, 503)) {
                withDashboardTestApi { server, api ->
                    val binding = MobileBinding("phone", "t".repeat(43))
                    val receipt = MobileReceipt("r1", "request", "answer")
                    val services = api.services
                    val base = "/api/plugins/hermes-mobile-app-connector/requests/"
                    services.begin(services.mobileSetupTarget()).failure(ServiceIssue.SERVER, 120_000L)
                    server.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "120"))
                    server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
                    val client = api.mobileConnector("lab")
                    val retry = MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED
                    assertEquals(retry, client.inspectReceipt(binding, receipt))
                    assertEquals(retry, api.mobileConnector("lab").inspectReceipt(binding, receipt))
                    assertEquals(1, server.requestCount)
                    assertEquals(
                        MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE,
                        client.inspectReceipt(binding, receipt.copy(id = "r2")),
                    )
                    assertEquals(2, server.requestCount)
                    for (id in listOf("r1", "r2")) {
                        val request = requireNotNull(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS))
                        assertEquals("GET", request.method)
                        assertEquals("$base$id?profile=lab", request.path)
                        assertNull(request.getHeader(DEVICE_HEADER))
                    }
                    assertTrue(services.isServerDelayed(services.rest("${base}r1", profile = "lab")))
                    assertTrue(services.isServerDelayed(services.mobileSetupTarget()))
                }
            }
        }

    @Test
    fun proxyErrorsAndMismatchedNotFoundRepliesKeepTheReceiptPending() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("phone", "t".repeat(43))
                val receipt = MobileReceipt("r1", "request", "answer")
                for (error in listOf(
                    MockResponse(),
                    MockResponse().setBody("   "),
                    MockResponse().setBody("<html>Not Found</html>"),
                    MockResponse().setHeader("Content-Type", "text/html").setBody("{}"),
                    json("[]"),
                    json("""{"id":"other"}"""),
                    json("""{"device_id":"other"}"""),
                    json("""{"profile":"other"}"""),
                )) {
                    server.enqueue(error.setResponseCode(404))
                    assertEquals(MobileReceiptVerificationStatus.TRANSIENT_OR_BLOCKED, client.inspectReceipt(binding, receipt))
                }
                server.enqueue(json("{}").setResponseCode(404))
                assertEquals(MobileReceiptVerificationStatus.CONFIRMED_UNVERIFIABLE, client.inspectReceipt(binding, receipt))
            }
        }

    @Test
    fun expiredProbeCannotOverwriteTheNextForegroundCheck() =
        runBlocking {
            var state: SharingAvailability? = null
            val stale = CompletableDeferred<String>()
            val probe =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    state = probeMobileSharing { withContext(NonCancellable) { stale.await() } }
                }
            probe.cancel()
            state = probeMobileSharing { throw ApiException("sensitive detail", 403) }
            stale.complete("2.0.4")
            probe.join()
            assertEquals(SharingAvailability.Denied, state)
            assertTrue("sensitive" !in state.problem.orEmpty())
        }

    @Test
    fun writesHaveTheirOwnVersionGateAndNoReadOrLocationScope() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("phone", "t".repeat(43))
                listOf("2.0.2" to false, "2.0.3" to true, "2.0.4" to true).forEach { (version, supported) ->
                    server.enqueue(json(setup.replace("2.0.3", version)))
                    assertEquals(supported, supportsMobileActions(client.setup()))
                    assertEquals("GET", server.takeRequest().method)
                }
                assertTrue(!supportsMobileActions("2.1.0"))
                assertTrue(runCatching { client.register(binding, "a", true, MobileActionGrant.Calendar) }.isFailure)
                assertTrue(runCatching { client.register(binding, "a", write = MobileActionGrant.Reminders) }.isFailure)
                assertEquals(3, server.requestCount)
                for ((grant, wire) in listOf(
                    MobileActionGrant.Calendar to "calendar.write",
                    MobileActionGrant.Reminders to "alarms.manage",
                )) {
                    server.enqueue(json("""{"status":"registered"}"""))
                    val calendar = grant == MobileActionGrant.Calendar
                    client.register(binding, "opaque".takeIf { calendar }, write = grant)
                    val put = server.takeRequest()
                    assertEquals("PUT", put.method)
                    assertTrue(put.path!!.endsWith("/devices/phone?profile=lab"))
                    val payload = JSONObject(put.body.readUtf8())
                    assertEquals("""["$wire"]""", payload.getJSONArray("grants").toString())
                    val calendars = payload.getJSONObject("scope").getJSONArray("calendars")
                    assertEquals(if (calendar) 1 else 0, calendars.length())
                    if (calendar) {
                        assertTrue(calendars.getJSONObject(0).getBoolean("writable"))
                        assertEquals("opaque", calendars.getJSONObject(0).getString("id"))
                        assertEquals("指定日历", calendars.getJSONObject(0).getString("title"))
                    }
                }
            }
        }

    @Test
    fun afterConsentOnlyTheUnmodifiedRunningRequestForThisBotAndDeviceCanProceed() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("phone", "t".repeat(43))
                val request = JSONObject(row).put("operation", "timers.start").put("arguments", JSONObject().put("duration_seconds", 60))
                server.enqueue(json("""{"requests":[$request]}"""))
                val task = client.claim(binding).single()
                server.takeRequest()
                request.remove("lease")
                server.enqueue(json(request.toString()))
                client.verifyActive(binding, task)
                assertTrue(server.takeRequest().path!!.endsWith("/requests/r1?profile=lab"))
                for (invalid in listOf(null, JSONObject.NULL, "{}", 0)) {
                    val changed = JSONObject(request.toString())
                    if (invalid == null) changed.remove("arguments") else changed.put("arguments", invalid)
                    server.enqueue(json(changed.toString()))
                    assertTrue(runCatching { client.verifyActive(binding, task) }.isFailure)
                    assertEquals("GET", server.takeRequest().method)
                }
                for ((key, value) in mapOf(
                    "status" to "cancelled",
                    "profile" to "other",
                    "device_id" to "other",
                    "id" to "r2",
                    "operation" to "alarms.cancel",
                    "expires_at" to 1767225901.5,
                    "result" to JSONObject(),
                    "arguments" to JSONObject().put("duration_seconds", 120),
                )) {
                    server.enqueue(json(JSONObject(request.toString()).put(key, value).toString()))
                    assertTrue(key, runCatching { client.verifyActive(binding, task) }.isFailure)
                    val get = server.takeRequest()
                    assertEquals("GET", get.method)
                    assertNull(get.getHeader(DEVICE_HEADER))
                }
            }
        }

    @Test
    fun calendarRoundTrip() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("phone", "x".repeat(43))
                server.enqueue(json(setup))
                assertEquals("2.0.3", client.setup())
                val probe = server.takeRequest()
                assertEquals("/api/plugins/hermes-mobile-app-connector/setup", probe.path)
                assertNull(probe.getHeader(DEVICE_HEADER))
                server.enqueue(json("""{"status":"registered"}"""))
                client.register(binding, "work")
                val put = server.takeRequest()
                assertEquals("PUT", put.method)
                assertTrue(put.path!!.endsWith("/devices/phone?profile=lab"))
                assertNull(put.getHeader(DEVICE_HEADER))
                assertEquals("calendar.read", JSONObject(put.body.readUtf8()).getJSONArray("grants").getString(0))
                server.enqueue(json("""{"requests":[$row]}"""))
                val task = client.claim(binding).single()
                assertEquals(binding.token, server.takeRequest().getHeader(DEVICE_HEADER))
                val range = requireNotNull(task.range("work"))
                assertNull(task.range("other"))
                val first = CalendarInterval(range.start - 2, range.start + 1000)
                val second = CalendarInterval(range.start + 500, range.end + 1000)
                val result = range.answer(listOf(first, second))
                val busy = result.getJSONObject("data").getJSONArray("busy")
                assertEquals(1, busy.length())
                assertEquals(Instant.ofEpochMilli(range.end).toString(), busy.getJSONObject(0).getString("end"))
                val response = JSONObject(row).put("status", "succeeded").put("result", result)
                response.remove("lease")
                server.enqueue(json(response.toString()))
                client.complete(binding, task, result)
                val post = server.takeRequest()
                assertTrue(post.path!!.endsWith("/results/r1?profile=lab"))
                assertEquals(binding.token, post.getHeader(DEVICE_HEADER))
                server.enqueue(json("""{"status":"registered"}"""))
                client.register(binding, null)
                assertEquals(0, JSONObject(server.takeRequest().body.readUtf8()).getJSONArray("grants").length())
            }
        }

    @Test
    fun aNewClaimAfterAnIdleGapUsesAFreshConnection() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("phone", "x".repeat(43))

                suspend fun claim(): Int {
                    server.enqueue(json("""{"requests":[]}"""))
                    assertTrue(client.claim(binding).isEmpty())
                    val request = server.takeRequest()
                    assertEquals("POST", request.method)
                    assertTrue(request.path!!.endsWith("/devices/phone/pending?profile=lab"))
                    return request.sequenceNumber
                }
                assertEquals(0, claim())
                assertEquals(1, claim())
                // A real server may have silently closed this socket while consent was pending.
                delay(5500)
                assertEquals(0, claim())
                assertEquals(3, server.requestCount)
            }
        }

    @Test
    fun backgroundWakeCannotBypassAClaimThrottleOrAffectAnotherProfile() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("phone", "x".repeat(43))
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "120"))
                server.enqueue(json("""{"requests":[]}"""))
                assertTrue(runCatching { client.claimV2(binding) }.exceptionOrNull() is MobileConnectorBusyException)
                assertTrue(runCatching { client.claimV2(binding) }.exceptionOrNull() is MobileConnectorBusyException)
                assertEquals(1, server.requestCount)
                assertTrue(api.mobileConnector("other").claimV2(binding).isEmpty())
                assertEquals(2, server.requestCount)
            }
        }

    @Test
    fun losingTheResponseDoesNotAutomaticallyClaimASecondTime() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("phone", "x".repeat(43))
                server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
                server.enqueue(json("""{"requests":[]}"""))
                assertTrue(runCatching { client.claim(binding) }.exceptionOrNull() is java.io.IOException)
                assertEquals("POST", server.takeRequest().method)
                assertEquals(1, server.requestCount)
            }
        }

    @Test
    fun lostReceiptUsesReadOnlyLookup() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("phone", "x".repeat(43))
                server.enqueue(json("""{"requests":[$row]}"""))
                val task = client.claim(binding).single()
                server.takeRequest()
                val result = mobileResult("unavailable").put("error", "拒绝")
                val acknowledged = JSONObject(row).put("status", "unavailable").put("result", result)
                server.enqueue(json("{}").setBodyDelay(10, java.util.concurrent.TimeUnit.SECONDS))
                server.enqueue(json(acknowledged.toString()))
                client.complete(binding, task, result)
                assertEquals("POST", server.takeRequest().method)
                val lookup = server.takeRequest()
                assertEquals("GET", lookup.method)
                assertTrue(lookup.path!!.endsWith("/requests/r1?profile=lab"))
                assertNull(lookup.getHeader(DEVICE_HEADER))
                assertEquals(3, server.requestCount)
            }
        }

    @Test
    fun redirectsAndInvalidatedSessionsCannotSendCredentials() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val binding = MobileBinding("phone", "x".repeat(43))
                val client = api.mobileConnector("lab")
                server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/wrong")))
                server.enqueue(json("""{"requests":[]}"""))
                assertTrue(runCatching { client.claim(binding) }.isFailure)
                assertEquals(1, server.requestCount)
                val revoked = api.mobileConnector("lab") { error("closed") }
                assertTrue(runCatching { revoked.register(binding, "work") }.isFailure)
                assertEquals(1, server.requestCount)
            }
        }

    @Test
    fun invalidScopesAndTimeWindowsAreRejected() {
        val args = JSONObject(row).getJSONObject("arguments")
        val task = MobileTask("r1", "1".repeat(32), "calendar.events", args)
        args.put("calendar_ids", org.json.JSONArray())
        assertNull(task.range("work"))
        args.remove("calendar_ids")
        assertTrue(task.range("work") != null)
        args.put("end", "2026-03-01T00:00:00Z")
        assertNull(task.range("work"))
        args.put("end", "2026-01-01T00:00:00Z")
        assertNull(task.range("work"))
        args.put("end", "2026-01-01T01:00:00")
        assertNull(task.range("work"))
        assertNull(MobileTask("r2", "2".repeat(32), "calendar.create", JSONObject(row).getJSONObject("arguments")).range("work"))
    }

    @Test
    fun aWholeClaimSharesItsLeaseAndHasATrustworthyServerLifetime() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("phone", "x".repeat(43))

                suspend fun claim(body: String): List<MobileTask> {
                    server.enqueue(json("""{"requests":[$body]}"""))
                    return client.claim(binding)
                }
                assertTrue(claim("").isEmpty())
                val rows = (1..5).map { row.replace("r1", "rq$it") }
                val batch = claim(rows.take(4).joinToString())
                assertEquals(4, batch.size)
                for (bad in listOf(
                    rows.joinToString(),
                    row.replace("1767225900.5", "1767225000"),
                    row.replace("1767225900.5", "null"),
                    row.replace("1767225600.5", "false"),
                    row.replace("11111111111111111111111111111111", "x".repeat(31) + " "),
                    row.replace("\"result\":null", "\"result\":{}"),
                )) {
                    assertTrue(runCatching { claim(bad) }.isFailure)
                }
            }
        }

    @Test
    fun aBusyServerResultIsCheckedWithOneGetAndNeverAnotherPost() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val binding = MobileBinding("phone", "x".repeat(43))
                server.enqueue(json("""{"requests":[$row]}"""))
                val task = client.claim(binding).single()
                server.takeRequest()
                val answer = mobileResult("unavailable")
                server.enqueue(MockResponse().setResponseCode(503))
                server.enqueue(json(JSONObject(row).put("status", "unavailable").put("result", answer).toString()))
                client.complete(binding, task, answer)
                assertEquals("POST", server.takeRequest().method)
                assertEquals("GET", server.takeRequest().method)
                assertEquals(3, server.requestCount)
            }
        }

    @Test
    fun rejectsMalformedOrForeignRequests() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnector("lab")
                val duplicate = setup.replace("{", """{"state":"ready",""")
                for (body in listOf(setup.replace(":2,", ":3,"), setup.replace("lab", "other"), duplicate)) {
                    server.enqueue(json(body))
                    assertTrue(runCatching { client.setup() }.isFailure)
                }
                for (body in listOf(row.replace("lab", "other"), row.replace("phone", "other"), row.replace("r1", ".."), "$row,$row")) {
                    server.enqueue(json("""{"requests":[$body]}"""))
                    assertTrue(runCatching { client.claim(MobileBinding("phone", "x".repeat(43))) }.isFailure)
                }
            }
        }
}
