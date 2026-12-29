package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class PhoneMcpTest {
    private val identity = NativeAccountIdentity("owner", "device")

    private fun serverListJson(enabled: Boolean): String =
        JSONObject()
            .put(
                "servers",
                JSONArray().put(
                    JSONObject()
                        .put("name", "docs")
                        .put("source", "config")
                        .put("transport", "http")
                        .put("url", "https://mcp.example.com/v1?tenant=alpha")
                        .put("enabled", enabled),
                ),
            ).toString()

    private fun jsonResponse(
        request: Request,
        code: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): Response =
        Response
            .Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("")
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    @Test
    fun endpointFingerprintIncludesEncodedQuery() {
        val base = "https://mcp.example.com/v1".toHttpUrl()
        val tenantA = "https://mcp.example.com/v1?tenant=a".toHttpUrl()
        val tenantB = "https://mcp.example.com/v1?tenant=b".toHttpUrl()
        assertNotEquals(phoneServerEndpointFingerprint(base), phoneServerEndpointFingerprint(tenantA))
        assertNotEquals(phoneServerEndpointFingerprint(tenantA), phoneServerEndpointFingerprint(tenantB))
        assertEquals(phoneServerEndpointFingerprint(tenantA), phoneServerEndpointFingerprint(tenantA))
    }

    @Test
    fun togglePreservesToolHostsOnPostSendFailureOrCancelAndRollsBackOnPreSendAbort() =
        runBlocking {
            val serverUrl = "https://mcp.example.com/v1?tenant=alpha".toHttpUrl()
            val target = PhoneServer("docs", "mcp.example.com", enabled = false, phoneServerEndpointFingerprint(serverUrl))

            // 1) Uncertain 503 after PUT started must NOT roll back ToolHosts.
            val hostUpdates503 = CopyOnWriteArrayList<Pair<String, String?>>()
            val client503 =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "GET") {
                            jsonResponse(req, 200, serverListJson(enabled = false))
                        } else {
                            verifyNativeWriteGuard(req)
                            jsonResponse(
                                req,
                                503,
                                """{"error":"busy"}""",
                                mapOf(
                                    "Date" to "Wed, 21 Oct 2015 07:28:00 GMT",
                                    "Retry-After" to "Wed, 21 Oct 2015 07:28:30 GMT",
                                ),
                            )
                        }
                    }.build()
            val mcp503 = PhoneMcp(client503, { identity }, { name, host, _ -> hostUpdates503 += name to host }, {})
            val err503 = runCatching { mcp503.toggle(target, enabled = true) }.exceptionOrNull() as ApiException
            assertEquals(503, err503.httpCode)
            assertTrue(err503.maybeAccepted)
            assertFalse(err503.retryable)
            assertEquals("30", err503.retryAfterHeader)
            assertEquals(listOf("docs" to "mcp.example.com"), hostUpdates503)

            // 2) Transport IOException after PUT started must NOT roll back ToolHosts.
            val hostUpdatesIo = CopyOnWriteArrayList<Pair<String, String?>>()
            val clientIo =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "GET") {
                            jsonResponse(req, 200, serverListJson(enabled = false))
                        } else {
                            throw IOException("socket reset")
                        }
                    }.build()
            val mcpIo = PhoneMcp(clientIo, { identity }, { name, host, _ -> hostUpdatesIo += name to host }, {})
            assertTrue(runCatching { mcpIo.toggle(target, enabled = true) }.exceptionOrNull() is IOException)
            assertEquals(listOf("docs" to "mcp.example.com"), hostUpdatesIo)

            // 3) Wire-guard cancellation before PUT leaves the device MUST roll back ToolHosts.
            val hostUpdatesAbort = CopyOnWriteArrayList<Pair<String, String?>>()
            var allowed = true
            val clientAbort =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "GET") {
                            jsonResponse(req, 200, serverListJson(enabled = false))
                        } else {
                            allowed = false
                            verifyNativeWriteGuard(req)
                            jsonResponse(req, 200, """{"ok":true}""")
                        }
                    }.build()
            val mcpAbort =
                PhoneMcp(
                    clientAbort,
                    { identity },
                    { name, host, _ -> hostUpdatesAbort += name to host },
                    {},
                    permitted = { allowed },
                )
            val errAbort = runCatching { mcpAbort.toggle(target, enabled = true) }.exceptionOrNull() as ApiException
            assertEquals(403, errAbort.httpCode)
            assertEquals(listOf("docs" to "mcp.example.com", "docs" to null), hostUpdatesAbort)

            // 4) CancellationException inside wire guard rolls back ToolHosts.
            val hostUpdatesGuardCancel = CopyOnWriteArrayList<Pair<String, String?>>()
            var cancelInGuard = false
            val clientGuardCancel =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "GET") {
                            jsonResponse(req, 200, serverListJson(enabled = false))
                        } else {
                            cancelInGuard = true
                            verifyNativeWriteGuard(req)
                            jsonResponse(req, 200, """{"ok":true}""")
                        }
                    }.build()
            val mcpGuardCancel =
                PhoneMcp(
                    clientGuardCancel,
                    { identity },
                    { name, host, _ -> hostUpdatesGuardCancel += name to host },
                    {},
                    permitted = { if (cancelInGuard) throw CancellationException("cancelled in guard") else true },
                )
            val errGuardCancel = runCatching { mcpGuardCancel.toggle(target, enabled = true) }.exceptionOrNull()
            assertTrue(errGuardCancel is CancellationException)
            assertEquals(listOf("docs" to "mcp.example.com", "docs" to null), hostUpdatesGuardCancel)

            // 5) CancellationException after PUT already reached the transport must NOT roll back ToolHosts.
            val hostUpdatesPostCancel = CopyOnWriteArrayList<Pair<String, String?>>()
            val clientPostCancel =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "GET") {
                            jsonResponse(req, 200, serverListJson(enabled = false))
                        } else {
                            throw NativeWriteGuardAbortedException(CancellationException("cancelled after send"))
                        }
                    }.build()
            val mcpPostCancel =
                PhoneMcp(
                    clientPostCancel,
                    { identity },
                    { name, host, _ -> hostUpdatesPostCancel += name to host },
                    {},
                )
            val errPostCancel = runCatching { mcpPostCancel.toggle(target, enabled = true) }.exceptionOrNull()
            assertTrue(errPostCancel is CancellationException)
            assertEquals(listOf("docs" to "mcp.example.com"), hostUpdatesPostCancel)
        }

    @Test
    fun requestMapsNon2xxAndOversized2xxToStructuredApiExceptions() =
        runBlocking {
            val serverUrl = "https://mcp.example.com/v1?tenant=alpha".toHttpUrl()
            val target = PhoneServer("docs", "mcp.example.com", enabled = false, phoneServerEndpointFingerprint(serverUrl))

            // 429 on write sets retryAfterHeader (Date-adjusted), retryable=true, maybeAccepted=false, and rolls back.
            val hostUpdates429 = CopyOnWriteArrayList<Pair<String, String?>>()
            val client429 =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "GET") {
                            jsonResponse(req, 200, serverListJson(enabled = false))
                        } else {
                            jsonResponse(
                                req,
                                429,
                                """{"error":"slow down"}""",
                                mapOf(
                                    "Date" to "Wed, 21 Oct 2015 07:28:00 GMT",
                                    "Retry-After" to "Wed, 21 Oct 2015 07:28:15 GMT",
                                ),
                            )
                        }
                    }.build()
            val mcp429 = PhoneMcp(client429, { identity }, { name, host, _ -> hostUpdates429 += name to host }, {})
            val err429 = runCatching { mcp429.toggle(target, enabled = true) }.exceptionOrNull() as ApiException
            assertEquals(429, err429.httpCode)
            assertFalse(err429.maybeAccepted)
            assertTrue(err429.retryable)
            assertEquals("15", err429.retryAfterHeader)
            assertEquals(listOf("docs" to "mcp.example.com", "docs" to null), hostUpdates429)

            // Oversized 200 on write sets maybeAccepted=true and retryable=false (no raw IllegalStateException).
            val hostUpdatesLarge = CopyOnWriteArrayList<Pair<String, String?>>()
            val oversized = """{"data":"${"a".repeat(4_194_400)}"}"""
            val clientLarge =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "GET") {
                            jsonResponse(req, 200, serverListJson(enabled = false))
                        } else {
                            jsonResponse(req, 200, oversized)
                        }
                    }.build()
            val mcpLarge = PhoneMcp(clientLarge, { identity }, { name, host, _ -> hostUpdatesLarge += name to host }, {})
            val errLarge = runCatching { mcpLarge.toggle(target, enabled = true) }.exceptionOrNull() as ApiException
            assertEquals(503, errLarge.httpCode)
            assertTrue(errLarge.maybeAccepted)
            assertFalse(errLarge.retryable)
            assertEquals(listOf("docs" to "mcp.example.com"), hostUpdatesLarge)

            // Invalid UTF-8 200 on write fails strictly with 502, maybeAccepted=true, retryable=false.
            val hostUpdatesUtf8 = CopyOnWriteArrayList<Pair<String, String?>>()
            val clientUtf8 =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "GET") {
                            jsonResponse(req, 200, serverListJson(enabled = false))
                        } else {
                            Response
                                .Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("")
                                .body(byteArrayOf(0xC3.toByte(), 0x28.toByte()).toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                    }.build()
            val mcpUtf8 = PhoneMcp(clientUtf8, { identity }, { name, host, _ -> hostUpdatesUtf8 += name to host }, {})
            val errUtf8 = runCatching { mcpUtf8.toggle(target, enabled = true) }.exceptionOrNull() as ApiException
            assertEquals(502, errUtf8.httpCode)
            assertTrue(errUtf8.maybeAccepted)
            assertFalse(errUtf8.retryable)
            assertEquals(listOf("docs" to "mcp.example.com"), hostUpdatesUtf8)
        }
}
