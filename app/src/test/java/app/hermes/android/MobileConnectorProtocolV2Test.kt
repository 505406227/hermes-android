package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.util.Base64

class MobileConnectorProtocolV2Test {
    private val validToken = "tok_0123456789abcdef0123456789abcdef"
    private val validLease = "lease_0123456789abcdef0123456789"
    private val validInstallId = "a".repeat(64)
    private val validInstallKey = "install_key_0123456789abcdef0123456789"
    private val validPreviewKey = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

    @Test
    fun setupAcceptsAnyPluginVersionWhenProtocolVersionIsTwo() =
        runTest {
            withDashboardTestApi { server, api ->
                val versions = listOf("2.0.4", "2.1.0", "3.4.2-beta.1")
                for (version in versions) {
                    server.enqueue(
                        jsonResponse(
                            JSONObject()
                                .put("protocol_version", 2)
                                .put("plugin_version", version)
                                .put("state", "ready")
                                .put("profiles", JSONArray(listOf("default", "work"))),
                        ),
                    )
                    val info = api.mobileConnectorV2("default").setup()
                    assertEquals(2, info.protocolVersion)
                    assertEquals(version, info.pluginVersion)
                    assertEquals("ready", info.state)
                    assertEquals(listOf("default", "work"), info.profiles)
                }
            }
        }

    @Test
    fun setupRejectsIncompatibleProtocolStartingAndUnlistedProfile() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnectorV2("default")

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("protocol_version", 1)
                            .put("plugin_version", "2.0.4")
                            .put("state", "ready")
                            .put("profiles", JSONArray(listOf("default"))),
                    ),
                )
                assertSetupProblem(SharingAvailability.Incompatible) { client.setup() }

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("protocol_version", 2)
                            .put("plugin_version", "2.0.4")
                            .put("state", "starting")
                            .put("profiles", JSONArray(listOf("default"))),
                    ),
                )
                assertSetupProblem(SharingAvailability.Starting) { client.setup() }

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("protocol_version", 2)
                            .put("plugin_version", "2.0.4")
                            .put("state", "ready")
                            .put("profiles", JSONArray(listOf("other"))),
                    ),
                )
                assertSetupProblem(SharingAvailability.Unlisted) { client.setup() }
            }
        }

    @Test
    fun registerDeviceFullScopeDeduplicationAndUnpair() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnectorV2("default")
                val registration =
                    MobileDeviceRegistration(
                        deviceId = "android_pixel_9",
                        name = "Pixel 9 Pro",
                        token = validToken,
                        grants = MOBILE_CONNECTOR_VALID_GRANTS,
                        scope =
                            MobileDeviceScope(
                                calendarIds = listOf("cal-work", "cal-home"),
                                calendars =
                                    listOf(
                                        MobileDeviceCalendarScope("cal-work", "Work", writable = true),
                                        MobileDeviceCalendarScope("cal-home", "Home", writable = false),
                                    ),
                                healthMetrics = listOf("steps", "sleep", "heart_rate"),
                                healthWriteMetrics = listOf("water", "weight"),
                                contactFields = listOf("phone", "email"),
                            ),
                        features = MOBILE_CONNECTOR_SUPPORTED_FEATURES,
                    )

                server.enqueue(jsonResponse(JSONObject().put("status", "registered")))
                val firstFingerprint = client.registerDeviceIfChanged(registration, lastSyncedFingerprint = null)
                assertEquals(1, server.requestCount)

                val recorded = server.takeRequest()
                assertEquals("PUT", recorded.method)
                assertEquals(
                    "/api/plugins/hermes-mobile-app-connector/devices/android_pixel_9?profile=default",
                    recorded.path,
                )
                val body = JSONObject(recorded.body.readUtf8())
                assertEquals("Pixel 9 Pro", body.getString("name"))
                assertEquals(9, body.getJSONArray("grants").length())
                assertEquals(2, body.getJSONArray("features").length())
                assertEquals(2, body.getJSONObject("scope").getJSONArray("calendar_ids").length())
                assertEquals(3, body.getJSONObject("scope").getJSONArray("health_metrics").length())
                assertEquals(2, body.getJSONObject("scope").getJSONArray("health_write_metrics").length())
                assertEquals(2, body.getJSONObject("scope").getJSONArray("contact_fields").length())

                // Scope-churn guard: identical registration skips network PUT completely.
                val secondFingerprint = client.registerDeviceIfChanged(registration, firstFingerprint)
                assertEquals(firstFingerprint, secondFingerprint)
                assertEquals(1, server.requestCount)

                // Unpair sends empty grants, scope, and features.
                server.enqueue(jsonResponse(JSONObject().put("status", "registered")))
                client.unpairDevice(MobileBinding("android_pixel_9", validToken), "Pixel 9 Pro")
                val unpairReq = server.takeRequest()
                val unpairBody = JSONObject(unpairReq.body.readUtf8())
                assertEquals(0, unpairBody.getJSONArray("grants").length())
                assertEquals(0, unpairBody.getJSONArray("features").length())
                assertEquals(0, unpairBody.getJSONObject("scope").getJSONArray("calendar_ids").length())
            }
        }

    @Test
    fun claimPendingSortsByExpiryAndSeparates403From401() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnectorV2("default")
                val binding = MobileBinding("dev-1", validToken)

                server.enqueue(
                    jsonResponse(
                        JSONObject().put(
                            "requests",
                            JSONArray()
                                .put(claimedRowJson("req_late", "dev-1", 200.0))
                                .put(claimedRowJson("req_early", "dev-1", 120.0)),
                        ),
                    ),
                )
                val claimed = client.claimPending(binding)
                assertEquals(listOf("req_early", "req_late"), claimed.map { it.id })
                val req = server.takeRequest()
                assertEquals(validToken, req.getHeader(DEVICE_HEADER))

                // HTTP 403 with device token -> MobileDeviceTokenRejectedException
                server.enqueue(
                    MockResponse()
                        .setResponseCode(403)
                        .setHeader("Content-Type", "application/json")
                        .setBody(JSONObject().put("detail", "Invalid device token").toString()),
                )
                try {
                    client.claimPending(binding)
                    fail("Expected MobileDeviceTokenRejectedException")
                } catch (error: MobileDeviceTokenRejectedException) {
                    assertEquals(403, error.httpCode)
                }

                // HTTP 401 -> HermesNativeAuth attempts one token refresh; if refresh also fails with 401,
                // MobileConnectorProtocolV2 surfaces MobileDeviceTokenRequiredException (distinct from 403).
                server.enqueue(
                    MockResponse()
                        .setResponseCode(401)
                        .setHeader("Content-Type", "application/json")
                        .setBody(JSONObject().put("detail", "Missing device token").toString()),
                )
                server.enqueue(
                    MockResponse()
                        .setResponseCode(401)
                        .setHeader("Content-Type", "application/json")
                        .setBody(JSONObject().put("detail", "Refresh rejected").toString()),
                )
                try {
                    client.claimPending(binding)
                    fail("Expected MobileDeviceTokenRequiredException")
                } catch (error: MobileDeviceTokenRequiredException) {
                    assertEquals(401, error.httpCode)
                }
            }
        }

    @Test
    fun submitResultEnforces128KbCapAndReconciles503And409WithReadOnlyProof() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnectorV2("default")
                val binding = MobileBinding("dev-1", validToken)
                val claimed =
                    MobileClaimedRequest(
                        id = "req_1",
                        profile = "default",
                        deviceId = "dev-1",
                        operation = "calendar.events",
                        arguments = JSONObject().put("start", "2026-05-01T00:00:00Z"),
                        status = "running",
                        createdAt = 100.0,
                        expiresAt = 135.0,
                        lease = validLease,
                    )

                // Oversized payload fails locally before any HTTP call.
                val oversized =
                    MobileDeviceResultPayload(
                        status = "succeeded",
                        data = JSONObject().put("blob", "x".repeat(MOBILE_CONNECTOR_MAX_RESULT_BYTES)),
                        observedAt = Instant.parse("2026-05-01T00:01:00Z"),
                    )
                try {
                    client.submitResult(binding, claimed, oversized)
                    fail("Expected IllegalArgumentException for >128KB payload")
                } catch (_: IllegalArgumentException) {
                    assertEquals(0, server.requestCount)
                }

                val payload =
                    MobileDeviceResultPayload(
                        status = "succeeded",
                        data = JSONObject().put("count", 2),
                        observedAt = Instant.parse("2026-05-01T00:01:00Z"),
                    )
                val completedRecord = completedRowJson(claimed, payload.toJson())

                // A 503 is ambiguous. Only the matching read-only receipt permits success.
                server.enqueue(MockResponse().setResponseCode(503).setBody("""{"detail":"locked"}"""))
                server.enqueue(jsonResponse(completedRecord))
                val retried = client.submitResult(binding, claimed, payload)
                assertEquals("succeeded", retried.status)
                assertEquals(2, server.requestCount)
                assertEquals("POST", server.takeRequest().method)
                val proof = server.takeRequest()
                assertEquals("GET", proof.method)
                assertTrue(proof.path!!.endsWith("/requests/req_1?profile=default"))
                assertNull(proof.getHeader(DEVICE_HEADER))

                // A changed device, start time or profile cannot confirm this request.
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "120"))
                server.enqueue(jsonResponse(completedRowJson(claimed, payload.toJson()).put("created_at", 105.0)))
                assertTrue(runCatching { client.submitResult(binding, claimed, payload) }.exceptionOrNull() is MobileConnectorBusyException)
                assertEquals("POST", server.takeRequest().method)
                assertEquals("GET", server.takeRequest().method)
                assertTrue(runCatching { client.submitResult(binding, claimed.copy(profile = "other"), payload) }.isFailure)
                assertTrue(runCatching { client.submitResult(binding, claimed.copy(deviceId = "other"), payload) }.isFailure)
                assertEquals(4, server.requestCount)

                // 409 conflict falls back to GET /requests/{id} and accepts matching persisted record.
                server.enqueue(MockResponse().setResponseCode(409).setBody("""{"detail":"already completed"}"""))
                server.enqueue(jsonResponse(completedRecord))
                val reconciled = client.submitResult(binding, claimed, payload)
                assertEquals("req_1", reconciled.id)
                assertEquals("succeeded", reconciled.status)

                // 409 conflict where server record is failed/mismatched rethrows conflict.
                server.enqueue(MockResponse().setResponseCode(409).setBody("""{"detail":"revoked"}"""))
                server.enqueue(
                    jsonResponse(
                        completedRowJson(
                            claimed,
                            JSONObject().put("status", "failed").put("error", "cancelled"),
                        ).put("status", "failed"),
                    ),
                )
                try {
                    client.submitResult(binding, claimed, payload)
                    fail("Expected MobileConnectorConflictException")
                } catch (error: MobileConnectorConflictException) {
                    assertEquals(409, error.httpCode)
                }
            }
        }

    @Test
    fun pushPairRoutesAndSilentSessionsWorkAndValidateUrls() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnectorV2("default")

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("paired", false)
                            .put("install_id", JSONObject.NULL)
                            .put("relay_url", JSONObject.NULL)
                            .put("source", JSONObject.NULL)
                            .put("notifications_ready", false),
                    ),
                )
                val initial = client.getPairStatus()
                assertFalse(initial.paired)
                assertNull(initial.installId)

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("install_key", validInstallKey)
                            .put("install_id", validInstallId)
                            .put("preview_key", validPreviewKey)
                            .put("relay_url", "https://relay.example.com")
                            .put("source", "plugin")
                            .put("notifications_ready", true),
                    ),
                )
                val paired = client.pairPush("https://relay.example.com/", validInstallKey)
                assertEquals(validInstallId, paired.installId)
                assertTrue(paired.notificationsReady)

                // Reject insecure non-loopback relay URL & query strings.
                try {
                    validateConnectorRelayUrl("http://relay.example.com")
                    fail("Expected insecure http rejection")
                } catch (_: IllegalArgumentException) {
                }
                assertEquals("http://localhost:8787", validateConnectorRelayUrl("http://localhost:8787/"))

                server.enqueue(
                    jsonResponse(
                        JSONObject()
                            .put("paired", false)
                            .put("install_id", JSONObject.NULL)
                            .put("relay_url", JSONObject.NULL)
                            .put("source", JSONObject.NULL)
                            .put("notifications_ready", false),
                    ),
                )
                val unpaired = client.unpairPush()
                assertFalse(unpaired.paired)

                server.enqueue(
                    jsonResponse(JSONObject().put("silent", JSONArray(listOf("sess-1", "sess-2")))),
                )
                assertEquals(listOf("sess-1", "sess-2"), client.getSilentSessions())
            }
        }

    @Test
    fun refusesHttpRedirects() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnectorV2("default")
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://evil.invalid"))
                try {
                    client.getSilentSessions()
                    fail("Expected redirect refusal")
                } catch (error: MobileConnectorRequestException) {
                    assertEquals(302, error.httpCode)
                }
            }
        }

    @Test
    fun errorDetailSanitizesHostPathsAndBoundsOversizedErrorBodies() =
        runTest {
            withDashboardTestApi { server, api ->
                val client = api.mobileConnectorV2("default")
                server.enqueue(
                    MockResponse()
                        .setResponseCode(500)
                        .setHeader("Content-Type", "application/json")
                        .setBody(
                            JSONObject()
                                .put("detail", "sqlite error at /home/alice/.hermes/bridge.db")
                                .toString(),
                        ),
                )
                try {
                    client.getSilentSessions()
                    fail("Expected HTTP 500 exception")
                } catch (error: MobileConnectorRequestException) {
                    assertEquals(500, error.httpCode)
                    assertFalse(error.message.orEmpty().contains("/home/alice"))
                    assertTrue(error.message.orEmpty().contains("[路径已隐藏]"))
                }

                // Oversized error body (>4096 bytes) is bounded cleanly without leaking or crashing.
                val hugeJson = """{"detail":"${"x".repeat(8192)} /home/secret/file"}"""
                server.enqueue(
                    MockResponse()
                        .setResponseCode(500)
                        .setHeader("Content-Type", "application/json")
                        .setBody(hugeJson),
                )
                try {
                    client.getSilentSessions()
                    fail("Expected HTTP 500 exception")
                } catch (error: MobileConnectorRequestException) {
                    assertEquals(500, error.httpCode)
                    assertFalse(error.message.orEmpty().contains("/home/secret"))
                }
            }
        }

    private fun jsonResponse(body: JSONObject): MockResponse =
        MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body.toString())

    private fun claimedRowJson(
        id: String,
        deviceId: String,
        expiresAt: Double,
    ): JSONObject =
        JSONObject()
            .put("id", id)
            .put("profile", "default")
            .put("device_id", deviceId)
            .put("operation", "calendar.events")
            .put("arguments", JSONObject().put("start", "2026-05-01T00:00:00Z"))
            .put("status", "running")
            .put("created_at", 100.0)
            .put("expires_at", expiresAt)
            .put("lease", validLease)
            .put("result", JSONObject.NULL)

    private fun completedRowJson(
        request: MobileClaimedRequest,
        resultJson: JSONObject,
    ): JSONObject =
        JSONObject()
            .put("id", request.id)
            .put("profile", request.profile)
            .put("device_id", request.deviceId)
            .put("operation", request.operation)
            .put("arguments", request.arguments)
            .put("status", resultJson.getString("status"))
            .put("created_at", request.createdAt)
            .put("expires_at", request.expiresAt)
            .put("result", resultJson)

    private suspend fun assertSetupProblem(
        expected: SharingAvailability,
        block: suspend () -> Unit,
    ) {
        try {
            block()
            fail("Expected MobileSetupProblem($expected)")
        } catch (error: MobileSetupProblem) {
            assertEquals(expected, error.availability)
        }
    }
}
