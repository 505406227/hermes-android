package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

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

    @Test
    fun toolsChecksLiveServerListAndEndpointFingerprintWithoutEchoingRawUrl() =
        runBlocking<Unit> {
            val expectedUrl = "https://mcp.example.com/v1?tenant=alpha"
            val changedUrl = "https://mcp.example.com/v2?tenant=secret-token"
            val target = PhoneServer("docs", "mcp.example.com", enabled = true, phoneServerEndpointFingerprint(expectedUrl.toHttpUrl()))

            val listBody = AtomicReference(serverListJson(enabled = false))
            val hostUpdates = CopyOnWriteArrayList<Pair<String, String?>>()
            val refreshCalls = AtomicInteger(0)
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.method == "GET") {
                            jsonResponse(req, 200, listBody.get())
                        } else {
                            refreshCalls.incrementAndGet()
                            jsonResponse(req, 200, """{"ok":true,"tools":[{"name":"search"},{"name":"bad\nname"}]}""")
                        }
                    }.build()
            val mcp = PhoneMcp(client, { identity }, { name, host, _ -> hostUpdates += name to host }, {})

            // 1) Disabled server on live GET stops before ToolHosts write or POST /test?refresh=true.
            val disabledErr = runCatching { mcp.tools(target) }.exceptionOrNull() as? PhoneMcpTargetChangedException
            assertTrue(disabledErr != null)
            assertFalse(disabledErr!!.maybeAccepted)
            assertFalse(disabledErr.retryable)
            assertFalse(disabledErr.message.orEmpty().contains("mcp.example.com"))
            assertTrue(hostUpdates.isEmpty())
            assertEquals(0, refreshCalls.get())

            // 2) Same-name entry with changed path/query stops without writing ToolHosts or echoing raw URL.
            listBody.set(
                JSONObject()
                    .put(
                        "servers",
                        JSONArray().put(
                            JSONObject()
                                .put("name", "docs")
                                .put("source", "config")
                                .put("transport", "http")
                                .put("url", changedUrl)
                                .put("enabled", true),
                        ),
                    ).toString(),
            )
            val changedErr = runCatching { mcp.tools(target) }.exceptionOrNull() as? PhoneMcpTargetChangedException
            assertTrue(changedErr != null)
            assertFalse(changedErr!!.message.orEmpty().contains("secret-token"))
            assertFalse(changedErr.message.orEmpty().contains("/v2"))
            assertTrue(hostUpdates.isEmpty())
            assertEquals(0, refreshCalls.get())

            // 3) Blank endpointFingerprint fails closed with zero ToolHosts or network writes.
            val blankTarget = PhoneServer("docs", "mcp.example.com", enabled = true, endpointFingerprint = "")
            val blankErr = runCatching { mcp.tools(blankTarget) }.exceptionOrNull() as? PhoneMcpTargetChangedException
            assertTrue(blankErr != null)
            assertTrue(hostUpdates.isEmpty())
            assertEquals(0, refreshCalls.get())

            // 4) Matching enabled entry updates ToolHosts and returns sanitized tool names.
            listBody.set(serverListJson(enabled = true))
            val tools = mcp.tools(target)
            assertEquals(listOf("search"), tools)
            assertEquals(listOf("docs" to "mcp.example.com"), hostUpdates)
            assertEquals(1, refreshCalls.get())
        }

    @Test
    fun droppedReceiptAndCancelConvergeOnCompleteListWithoutPartialDeleteOrReplay() =
        runBlocking<Unit> {
            val serverUrl = "https://mcp.example.com/v1?tenant=alpha".toHttpUrl()
            val disabledTarget = PhoneServer("docs", "mcp.example.com", enabled = false, phoneServerEndpointFingerprint(serverUrl))
            val enabledTarget = disabledTarget.copy(enabled = true)

            // 1) Dropped 503 on toggle(true) leaves host mapped until a complete authorized list confirms disabled.
            val listMode = AtomicReference("initial-disabled")
            val putCount = AtomicInteger(0)
            val deleteCount = AtomicInteger(0)
            val deleteEntered = CountDownLatch(1)
            val releaseDelete = CountDownLatch(1)
            val hostUpdates = CopyOnWriteArrayList<Pair<String, String?>>()
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.method) {
                            "GET" ->
                                when (listMode.get()) {
                                    "initial-disabled" -> jsonResponse(req, 200, serverListJson(enabled = false))
                                    "initial-enabled" -> jsonResponse(req, 200, serverListJson(enabled = true))
                                    "denied" -> jsonResponse(req, 403, """{"error":"forbidden"}""")
                                    "truncated" -> jsonResponse(req, 200, """{"servers":[],"truncated":true}""")
                                    "partial" -> jsonResponse(req, 200, """{"servers":[],"partial":true}""")
                                    "has-more" -> jsonResponse(req, 200, """{"servers":[],"has_more":true}""")
                                    "next-cursor" -> jsonResponse(req, 200, """{"servers":[],"next_cursor":"page-2"}""")
                                    "total-frac" -> jsonResponse(req, 200, """{"servers":[],"total":0.5}""")
                                    "total-float-zero" -> jsonResponse(req, 200, """{"servers":[],"total":0.0}""")
                                    "total-str" -> jsonResponse(req, 200, """{"servers":[],"total":"0"}""")
                                    "nameless" ->
                                        jsonResponse(
                                            req,
                                            200,
                                            """{"servers":[{"source":"config","transport":"http","url":"https://other.example.com/v1"}]}""",
                                        )
                                    "blank-name" ->
                                        jsonResponse(
                                            req,
                                            200,
                                            """{"servers":[{"name":"  ","source":"config","transport":"http"}]}""",
                                        )
                                    "dup-raw" ->
                                        jsonResponse(
                                            req,
                                            200,
                                            """{"servers":[""" +
                                                """{"name":"other","source":"config","transport":"http",""" +
                                                """"url":"https://other.example.com/v1","enabled":true},""" +
                                                """{"name":"other","source":"config","transport":"http","url":"redacted"}]}""",
                                        )
                                    "redacted" ->
                                        jsonResponse(
                                            req,
                                            200,
                                            """{"servers":[{"name":"docs","source":"config","transport":"http","url":"redacted"}]}""",
                                        )
                                    "empty-complete" -> jsonResponse(req, 200, """{"servers":[]}""")
                                    else -> jsonResponse(req, 200, serverListJson(enabled = false))
                                }
                            "PUT" -> {
                                putCount.incrementAndGet()
                                jsonResponse(req, 503, """{"error":"busy"}""")
                            }
                            "DELETE" -> {
                                deleteCount.incrementAndGet()
                                deleteEntered.countDown()
                                releaseDelete.await(5, TimeUnit.SECONDS)
                                throw IOException("cancelled after send")
                            }
                            else -> jsonResponse(req, 404, "{}")
                        }
                    }.build()
            val mcp = PhoneMcp(client, { identity }, { name, host, _ -> hostUpdates += name to host }, {})

            assertTrue(runCatching { mcp.toggle(disabledTarget, enabled = true) }.exceptionOrNull() is ApiException)
            assertEquals(1, putCount.get())
            assertEquals(listOf("docs" to "mcp.example.com"), hostUpdates)

            // Denied, incomplete, malformed, duplicate-raw, and redacted lists must NOT delete ToolHosts.
            val failClosedModes =
                listOf(
                    "denied",
                    "truncated",
                    "partial",
                    "has-more",
                    "next-cursor",
                    "total-frac",
                    "total-float-zero",
                    "total-str",
                    "nameless",
                    "blank-name",
                    "dup-raw",
                    "redacted",
                )
            for (mode in failClosedModes) {
                listMode.set(mode)
                runCatching { mcp.list() }
                assertEquals("Unexpected ToolHosts update for mode=$mode", listOf("docs" to "mcp.example.com"), hostUpdates)
            }

            // Complete authorized list showing disabled converges ToolHosts to null without repeating PUT.
            listMode.set("initial-disabled")
            val converged = mcp.list()
            assertEquals(listOf(disabledTarget), converged)
            assertEquals(listOf("docs" to "mcp.example.com", "docs" to null), hostUpdates)
            assertEquals(1, putCount.get())

            // 2) Real post-send DELETE cancellation converges on next complete absent list, never on incomplete lists.
            hostUpdates.clear()
            listMode.set("initial-enabled")
            val deleteJob = launch(Dispatchers.IO) { mcp.remove(enabledTarget) }
            assertTrue(deleteEntered.await(5, TimeUnit.SECONDS))
            deleteJob.cancel(CancellationException("cancelled after send"))
            deleteJob.join()
            releaseDelete.countDown()
            assertTrue(deleteJob.isCancelled)
            assertEquals(1, deleteCount.get())
            assertTrue(hostUpdates.isEmpty())

            for (mode in listOf("truncated", "has-more", "next-cursor", "total-frac", "nameless", "dup-raw", "redacted")) {
                listMode.set(mode)
                mcp.list()
                assertTrue("Unexpected delete for mode=$mode", hostUpdates.isEmpty())
            }

            listMode.set("empty-complete")
            assertEquals(emptyList<PhoneServer>(), mcp.list())
            assertEquals(listOf("docs" to null), hostUpdates)
            assertEquals(1, deleteCount.get())
        }

    @Test
    fun addPostSendFailureReconcilesOnCompleteListAndHappyPathClearsPending() =
        runBlocking<Unit> {
            val serverUrl = "https://mcp.example.com/v1"
            val targetFp = phoneServerEndpointFingerprint(serverUrl.toHttpUrl())
            val disabledJson =
                JSONObject()
                    .put(
                        "servers",
                        JSONArray().put(
                            JSONObject()
                                .put("name", "docs")
                                .put("source", "config")
                                .put("transport", "http")
                                .put("url", serverUrl)
                                .put("enabled", false),
                        ),
                    ).toString()
            val listMode = AtomicReference("empty")
            val postMode = AtomicReference("fail-503")
            val postCount = AtomicInteger(0)
            val hostUpdates = CopyOnWriteArrayList<Pair<String, String?>>()
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        when (req.method) {
                            "GET" ->
                                when (listMode.get()) {
                                    "empty" -> jsonResponse(req, 200, """{"servers":[]}""")
                                    "disabled" -> jsonResponse(req, 200, disabledJson)
                                    else -> jsonResponse(req, 200, """{"servers":[],"has_more":true}""")
                                }
                            "POST" -> {
                                postCount.incrementAndGet()
                                if (postMode.get() == "fail-503") {
                                    listMode.set("has-more")
                                    jsonResponse(req, 503, """{"error":"busy"}""")
                                } else {
                                    jsonResponse(req, 200, """{"name":"docs"}""")
                                }
                            }
                            else -> jsonResponse(req, 404, "{}")
                        }
                    }.build()
            val mcp = PhoneMcp(client, { identity }, { name, host, _ -> hostUpdates += name to host }, {})

            // Post-send 503 with incomplete follow-up GET keeps ToolHosts and records pendingReconcile.
            val err = runCatching { mcp.add("docs", serverUrl, "") }.exceptionOrNull() as? ApiException
            assertEquals(503, err?.httpCode)
            assertEquals(1, postCount.get())
            assertEquals(listOf("docs" to "mcp.example.com"), hostUpdates)

            // Incomplete list does not clear ToolHosts.
            mcp.list()
            assertEquals(listOf("docs" to "mcp.example.com"), hostUpdates)

            // Next complete authorized list showing disabled converges ToolHosts to null without repeating POST.
            listMode.set("disabled")
            assertEquals(listOf(PhoneServer("docs", "mcp.example.com", false, targetFp)), mcp.list())
            assertEquals(listOf("docs" to "mcp.example.com", "docs" to null), hostUpdates)
            assertEquals(1, postCount.get())

            // Re-arm pendingReconcile via post-send 503, then verify a happy-path POST clears it.
            hostUpdates.clear()
            listMode.set("empty")
            assertTrue(runCatching { mcp.add("docs", serverUrl, "") }.exceptionOrNull() is ApiException)
            hostUpdates.clear()
            listMode.set("empty")
            postMode.set("ok")
            mcp.add("docs", serverUrl, "")
            assertEquals(listOf("docs" to "mcp.example.com"), hostUpdates)
            hostUpdates.clear()
            mcp.list()
            assertTrue(hostUpdates.isEmpty())
        }

    @Test
    fun phoneMcpDirectoryInvalidatesCacheWithoutClearingRowsOnTargetChanged() =
        runBlocking<Unit> {
            val server =
                PhoneServer(
                    "docs",
                    "mcp.example.com",
                    enabled = true,
                    phoneServerEndpointFingerprint("https://mcp.example.com/v1".toHttpUrl()),
                )
            var now = 1_000L
            var reads = 0
            val directory =
                PhoneMcpDirectory({ true }, { now }) {
                    reads++
                    listOf(server)
                }
            directory.refresh()
            assertEquals(1, reads)
            now = 2_000L
            val err =
                runCatching {
                    directory.serverTools(server) {
                        throw PhoneMcpTargetChangedException("目标 MCP 服务已变化")
                    }
                }.exceptionOrNull()
            assertTrue(err is PhoneMcpTargetChangedException)
            assertEquals(listOf(server), directory.rows)
            assertFalse(directory.failed)

            // checkedAt was invalidated so refresh() immediately reads again before 30s TTL.
            directory.refresh()
            assertEquals(2, reads)
            assertNull(err?.message?.takeIf { it.contains("https://") })
        }
}
