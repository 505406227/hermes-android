package app.hermes.android.gateway

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.concurrent.TimeUnit

class ModelRelayTest {
    @Test
    fun grantIsEphemeralAndTheProviderOnlySeesTheSelectedCredential() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val transport = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        val local = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
        MockWebServer().use { host ->
            host.useHttps(serverTls.sslSocketFactory(), false)
            host.start()
            val provider = Provider(host.url("/custom/v1"), "as-test:12", "provider-test-value")
            val old = ModelRelay(provider, transport).use { it.grant }
            ModelRelay(provider, transport).use { gateway ->
                val stream = "data: {\"result\":\"one\"}\n\ndata: [DONE]\n\n"
                val endpoint = "http://127.0.0.1:" + gateway.port

                fun request(
                    path: String,
                    token: String,
                ) = Request
                    .Builder()
                    .url(endpoint + path)
                    .addHeader("Authorization", "Bearer $token")
                    .addHeader("X-Local-Credential", "never-forward")
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                val path = "/v1/chat/completions"
                assertNotEquals(old, gateway.grant)
                local.newCall(request(path, old)).execute().use { assertEquals(401, it.code) }
                local.newCall(request("/api/auth/me", gateway.grant)).execute().use { assertEquals(404, it.code) }
                assertEquals(0, host.requestCount)
                host.enqueue(MockResponse().addHeader("Content-Type", "text/event-stream").setBody(stream))
                local.newCall(request(path, gateway.grant)).execute().use {
                    assertEquals(200, it.code)
                    assertEquals(stream, it.body.string())
                }
                val recorded = checkNotNull(host.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("/custom/v1/chat/completions", recorded.path)
                assertEquals("Bearer provider-test-value", recorded.getHeader("Authorization"))
                assertEquals(null, recorded.getHeader("X-Local-Credential"))
                assertFalse(recorded.headers.toString().contains(gateway.grant))
                host.enqueue(MockResponse().setResponseCode(302).setHeader("Location", host.url("/other")))
                local.newCall(request(path, gateway.grant)).execute().use { assertEquals(502, it.code) }
                assertEquals(2, host.requestCount)
                host.enqueue(MockResponse().setResponseCode(401).setBody("provider-test-value"))
                local.newCall(request(path, gateway.grant)).execute().use {
                    assertEquals(401, it.code)
                    assertFalse(it.body.string().contains("provider-test-value"))
                }
            }
        }
    }
}
