package app.hermes.android.gateway

import app.hermes.android.ProviderCatalog
import app.hermes.android.ServiceIssue
import app.hermes.android.localServiceTemplates
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** All endpoints use a one-test certificate. No configured service or real credential is used. */
class ActivationProtocolTest {
    @Test
    fun endpointRejectsIncompleteAuthorityPortsWhilePreservingValidHostsPortsAndPathColons() {
        for (invalid in listOf(
            "https:",
            "https:/",
            "https://",
            "https:///",
            "https:///v1",
            "https:/model.invalid",
            "https:/model.invalid:",
            "https:model.invalid:",
            "https:model.invalid:/v1",
            "https://model.invalid:",
            "https://model.invalid:/",
            "https://model.invalid:/v1",
            "https://model.invalid:/v1/chat/completions",
            "http://model.invalid:",
            "https://[2001:db8::1]:",
            "https://[2001:db8::1]:/v1",
            "https://[::1]:",
            "https://:",
            "http://model.invalid",
            "https://key@model.invalid",
            "https://localhost:8443",
            "https://127.0.0.1:8443",
            "https://[::1]",
            "https://0.0.0.0:8443",
        )) {
            assertNull(invalid, PhoneProtocol.endpoint(invalid))
        }
        for ((input, expected) in listOf(
            "https://model.invalid" to "https://model.invalid/v1",
            "HTTPS://model.invalid/v1" to "https://model.invalid/v1",
            "https://model.invalid/v1/chat/completions" to "https://model.invalid/v1",
            "https://model.invalid:443/v1/" to "https://model.invalid/v1",
            "https://model.invalid:8443" to "https://model.invalid:8443/v1",
            "https://[2001:db8::1]" to "https://[2001:db8::1]/v1",
            "https://[2001:db8::1]:8443/v1" to "https://[2001:db8::1]:8443/v1",
            "https://model.invalid/org:team/v1" to "https://model.invalid/org:team/v1",
            "https://model.invalid/v1/models:" to "https://model.invalid/v1/models:",
            "https://model.invalid:8443/v1/models:" to "https://model.invalid:8443/v1/models:",
        )) {
            assertEquals(input, expected, PhoneProtocol.endpoint(input)?.toString())
        }
    }

    @Test
    fun cancellingACatalogCannotAffectAnotherAndAlsoCoversEarlyCancellation() {
        val first = CatalogRead()
        val other = CatalogRead()
        var stops = 0
        first.attach { stops++ }
        other.attach { error("Wrong catalog cancelled") }
        first.cancel()
        first.cancel()
        assertEquals(1, stops)
        val early = CatalogRead()
        early.cancel()
        val rejected = runCatching { early.attach { stops++ } }.exceptionOrNull()
        assertTrue(rejected is java.io.InterruptedIOException)
        assertEquals(2, stops)
    }

    @Test
    fun miniMaxDiscoveryAndConversationUseTheSameDestinationWithTheirOwnAuthContracts() {
        val defaults =
            mapOf(
                "minimax" to "https://api.minimax.io/anthropic",
                "minimax-cn" to "https://api.minimax.cn/anthropic",
            )
        val regions = requireNotNull(ProviderCatalog.byId("minimax")).regions
        for ((id, base) in defaults) {
            val region = regions.single { it.id == id }
            val template = localServiceTemplates.single { it.baseUrl == base }
            assertEquals(base, region.baseUrl)
            assertEquals(Provider.API_MODE_ANTHROPIC_MESSAGES, region.apiMode)
            assertEquals(region.apiMode, template.apiMode)
        }
        for (base in defaults.values + "https://api.minimaxi.com/anthropic") {
            val provider =
                Provider(
                    requireNotNull(PhoneProtocol.endpoint(base)),
                    "synthetic",
                    "example",
                    apiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
                )
            val saved = Provider.decode(provider.encode())
            assertEquals(base, saved.url.toString())
            val catalog = ProviderModels.request(saved)
            val turn = ProviderModels.inference(saved, "{}".toByteArray())
            assertEquals("GET", catalog.method)
            assertEquals("$base/v1/models", catalog.url.toString())
            assertEquals("example", catalog.header("X-Api-Key"))
            assertNull(catalog.header("Authorization"))
            assertEquals("POST", turn.method)
            assertEquals("$base/v1/messages", turn.url.toString())
            assertEquals("Bearer example", turn.header("Authorization"))
            assertNull(turn.header("X-Api-Key"))
        }
    }

    @Test
    fun nativeAndExplicitCompatibleMessagesNeverBorrowAnotherServicesAuthentication() {
        val compatible =
            Provider(
                requireNotNull(PhoneProtocol.endpoint("https://proxy.invalid/org/anthropic/v1")),
                "synthetic",
                "example",
                apiMode = Provider.API_MODE_ANTHROPIC_MESSAGES,
            )
        val native = compatible.copy(url = requireNotNull(PhoneProtocol.endpoint("https://api.anthropic.com/v1")))
        for (entry in listOf(compatible, native)) {
            val catalog = ProviderModels.request(entry)
            val turn = ProviderModels.inference(entry, "{}".toByteArray())
            assertEquals("/" + entry.url.pathSegments.joinToString("/") + "/models", catalog.url.encodedPath)
            assertEquals(entry.url.toString() + "/messages", turn.url.toString())
            assertEquals(if (entry == native) "1000" else null, catalog.url.queryParameter("limit"))
            for (request in listOf(catalog, turn)) {
                assertEquals(entry.url.host, request.url.host)
                if (entry == native) {
                    assertEquals("Bearer example", request.header("Authorization"))
                    assertNull(request.header("X-Api-Key"))
                    assertEquals("2026-10-21", request.header("anthropic-version"))
                } else {
                    assertNull(request.header("Authorization"))
                    assertEquals("example", request.header("X-Api-Key"))
                    assertEquals("2023-06-01", request.header("anthropic-version"))
                }
            }
        }
    }

    @Test
    fun chatCompletionsCatalogAndFirstTurn() =
        exercise(
            Provider.API_MODE_CHAT_COMPLETIONS,
            "/private/v1",
            "chat/completions",
            """{"model":"synthetic","messages":[{"role":"user","content":"Hello"}],"stream":true}""",
        )

    @Test
    fun responsesCatalogAndFirstTurn() =
        exercise(
            Provider.API_MODE_CODEX_RESPONSES,
            "/private/v1",
            "responses",
            """{"model":"synthetic","input":"Hello","stream":true}""",
        )

    @Test
    fun messagesCatalogAndFirstTurn() =
        exercise(
            Provider.API_MODE_ANTHROPIC_MESSAGES,
            "/private",
            "messages",
            """{"model":"synthetic","messages":[{"role":"user","content":"Hello"}],"max_tokens":8,"stream":true}""",
        )

    private fun exercise(
        mode: String,
        root: String,
        path: String,
        payload: String,
    ) {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val client =
            OkHttpClient
                .Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
        val messages = mode == Provider.API_MODE_ANTHROPIC_MESSAGES
        MockWebServer().use { host ->
            host.useHttps(tls.sslSocketFactory(), false)
            host.start()
            val provider = Provider(host.url(root), "synthetic", "test-model-key", apiMode = mode)

            fun verify(
                method: String,
                destination: String,
            ): RecordedRequest {
                val sent = checkNotNull(host.takeRequest(2, TimeUnit.SECONDS))
                assertEquals(method, sent.method)
                assertEquals("/private/v1/$destination", sent.path)
                assertEquals(if (messages) "test-model-key" else null, sent.getHeader("x-api-key"))
                assertEquals(if (messages) null else "Bearer test-model-key", sent.getHeader("Authorization"))
                assertEquals(if (messages) "2023-06-01" else null, sent.getHeader("anthropic-version"))
                assertNull(sent.getHeader("X-Private-Only"))
                assertNull(sent.getHeader("Cookie"))
                return sent
            }
            val catalog = """{"data":[{"id":"synthetic"}]}"""
            host.enqueue(MockResponse().setBody(catalog))
            assertEquals(listOf("synthetic"), ProviderModels.list(provider, client))
            verify("GET", "models")
            MockWebServer().use { other ->
                other.useHttps(tls.sslSocketFactory(), false)
                other.start()
                other.enqueue(MockResponse().setBody(catalog))
                val redirect = MockResponse().setResponseCode(307).addHeader("Location", other.url("/wrong"))
                host.enqueue(redirect)
                val refused = runCatching { ProviderModels.list(provider, client) }.exceptionOrNull()
                assertEquals(ServiceIssue.INVALID_RESPONSE, (refused as CatalogFailure).issue)
                verify("GET", "models")
                assertEquals(0, other.requestCount)
                ModelRelay(provider, client).use { relay ->
                    fun call(
                        route: String,
                        grant: String = relay.grant,
                    ): Request {
                        val request =
                            Request
                                .Builder()
                                .url("http://127.0.0.1:${relay.port}/v1/$route")
                                .header("X-Private-Only", "private-test-value")
                                .header("Cookie", "device=user")
                        if (messages) request.header("x-api-key", grant) else request.header("Authorization", "Bearer $grant")
                        if (route != "models") request.post(payload.toRequestBody("application/json".toMediaType()))
                        return request.build()
                    }
                    client.newCall(call(path, "invalid")).execute().use { assertEquals(401, it.code) }
                    val wrong = if (messages) "responses" else "messages"
                    client.newCall(call(wrong)).execute().use { assertEquals(404, it.code) }
                    assertEquals(2, host.requestCount)
                    host.enqueue(MockResponse().setBody(catalog))
                    client.newCall(call("models")).execute().use { assertEquals(catalog, it.body.string()) }
                    verify("GET", "models")
                    val stream = "data: {\"result\":\"synthetic\"}\n\ndata: [DONE]\n\n"
                    host.enqueue(MockResponse().addHeader("Content-Type", "text/event-stream").setBody(stream))
                    val request = call(if (messages) "$path?beta=true" else path)
                    client.newCall(request).execute().use {
                        assertEquals(200, it.code)
                        assertEquals(stream, it.body.string())
                    }
                    val sent = verify("POST", path)
                    assertFalse(sent.headers.toString().contains(relay.grant))
                    assertEquals(payload, sent.body.readUtf8())
                    host.enqueue(redirect)
                    client.newCall(request).execute().use { assertEquals(502, it.code) }
                    verify("POST", path)
                    assertEquals(0, other.requestCount)
                    for (status in listOf(401, 429, 503)) {
                        host.enqueue(MockResponse().setResponseCode(status).setBody(provider.key))
                        client.newCall(request).execute().use {
                            assertEquals(status, it.code)
                            assertFalse(it.body.string().contains(provider.key))
                        }
                        verify("POST", path)
                    }
                }
            }
            for ((code, issue) in mapOf(
                401 to ServiceIssue.AUTHENTICATION,
                403 to ServiceIssue.PERMISSION,
                429 to ServiceIssue.RATE_LIMITED,
                503 to ServiceIssue.SERVER,
            )) {
                host.enqueue(MockResponse().setResponseCode(code).setHeader("Retry-After", "8").setBody(provider.key))
                val error = runCatching { ProviderModels.list(provider, client) }.exceptionOrNull()
                assertTrue(error is CatalogFailure)
                assertEquals(issue, (error as CatalogFailure).issue)
                assertEquals(if (code == 429 || code == 503) 8_000L else null, error.retryAfterMs)
                assertFalse(error.toString().contains(provider.key))
                verify("GET", "models")
            }
        }
    }
}
