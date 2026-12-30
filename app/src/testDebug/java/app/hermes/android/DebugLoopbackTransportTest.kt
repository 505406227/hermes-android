package app.hermes.android

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSession

class DebugLoopbackTransportTest {
    private val dummySession: SSLSession =
        Proxy.newProxyInstance(
            SSLSession::class.java.classLoader,
            arrayOf(SSLSession::class.java),
        ) { _, _, _ -> null } as SSLSession

    @Test
    fun validateLoopbackOriginAcceptsOnlyStrictUnprivilegedHttpsLoopbackRoot() {
        val valid =
            listOf(
                "https://127.0.0.1:1024/",
                "https://127.0.0.1:18443/",
                "https://127.0.0.1:65535/",
            )
        for (url in valid) {
            assertTrue(url, DebugLoopbackTransport.validateLoopbackOrigin(url.toHttpUrl()))
        }

        val rejected =
            listOf(
                "http://127.0.0.1:18443/",
                "https://localhost:18443/",
                "https://127.0.0.2:18443/",
                "https://example.com/",
                "https://example.com:18443/",
                "https://127.0.0.1:443/",
                "https://127.0.0.1:1023/",
                "https://127.0.0.1:18443/api/status",
                "https://127.0.0.1:18443/?a=1",
                "https://127.0.0.1:18443/#frag",
                "https://user:pass@127.0.0.1:18443/",
            )
        for (url in rejected) {
            assertFalse(url, DebugLoopbackTransport.validateLoopbackOrigin(url.toHttpUrl()))
        }
    }

    @Test
    fun validateLoopbackPortMarkerMatchesExactUnprivilegedPort() {
        assertTrue(DebugLoopbackTransport.validateLoopbackPortMarker("18443", 18443))
        assertTrue(DebugLoopbackTransport.validateLoopbackPortMarker("18443\n", 18443))
        assertFalse(DebugLoopbackTransport.validateLoopbackPortMarker("18444", 18443))
        assertFalse(DebugLoopbackTransport.validateLoopbackPortMarker("443", 443))
        assertFalse(DebugLoopbackTransport.validateLoopbackPortMarker("018443", 18443))
        assertFalse(DebugLoopbackTransport.validateLoopbackPortMarker("", 18443))
        assertFalse(DebugLoopbackTransport.validateLoopbackPortMarker("abc", 18443))
    }

    @Test
    fun isLoopbackEmulatorMatchesExactHardwareSet() {
        assertTrue(DebugLoopbackTransport.isLoopbackEmulator("goldfish"))
        assertTrue(DebugLoopbackTransport.isLoopbackEmulator("ranchu"))
        assertFalse(DebugLoopbackTransport.isLoopbackEmulator("qcom"))
        assertFalse(DebugLoopbackTransport.isLoopbackEmulator(""))
    }

    @Test
    fun loopbackHostnameVerifierAcceptsOnlyLiteralLoopbackIp() {
        assertTrue(DebugLoopbackTransport.loopbackHostnameVerifier.verify("127.0.0.1", dummySession))
        val rejected = listOf("localhost", "192.168.1.1", "127.0.0.2", "127.0.0.1.", "", "example.com")
        for (host in rejected) {
            assertFalse(host, DebugLoopbackTransport.loopbackHostnameVerifier.verify(host, dummySession))
        }
    }

    @Test
    fun validateLoopbackCertificateEnforcesValidityLifetimeAndIpSan() {
        val nowMs = System.currentTimeMillis()
        val valid =
            HeldCertificate
                .Builder()
                .addSubjectAlternativeName("127.0.0.1")
                .validityInterval(nowMs - 60_000L, nowMs + 23L * 60L * 60L * 1000L)
                .build()
        assertNotNull(DebugLoopbackTransport.validateLoopbackCertificate(valid.certificatePem().encodeToByteArray(), nowMs))

        val exactOneDay =
            HeldCertificate
                .Builder()
                .addSubjectAlternativeName("127.0.0.1")
                .duration(24, TimeUnit.HOURS)
                .build()
        assertNotNull(DebugLoopbackTransport.validateLoopbackCertificate(exactOneDay.certificatePem().encodeToByteArray()))

        val expired =
            HeldCertificate
                .Builder()
                .addSubjectAlternativeName("127.0.0.1")
                .validityInterval(nowMs - 10L * 60L * 60L * 1000L, nowMs - 1_000L)
                .build()
        assertNull(DebugLoopbackTransport.validateLoopbackCertificate(expired.certificatePem().encodeToByteArray(), nowMs))

        val notYetValid =
            HeldCertificate
                .Builder()
                .addSubjectAlternativeName("127.0.0.1")
                .validityInterval(nowMs + 60_000L, nowMs + 2L * 60L * 60L * 1000L)
                .build()
        assertNull(DebugLoopbackTransport.validateLoopbackCertificate(notYetValid.certificatePem().encodeToByteArray(), nowMs))

        val tooLong =
            HeldCertificate
                .Builder()
                .addSubjectAlternativeName("127.0.0.1")
                .validityInterval(nowMs - 60_000L, nowMs + 24L * 60L * 60L * 1000L)
                .build()
        assertNull(DebugLoopbackTransport.validateLoopbackCertificate(tooLong.certificatePem().encodeToByteArray(), nowMs))

        val wrongIpSan =
            HeldCertificate
                .Builder()
                .addSubjectAlternativeName("192.168.1.5")
                .validityInterval(nowMs - 60_000L, nowMs + 60L * 60L * 1000L)
                .build()
        assertNull(DebugLoopbackTransport.validateLoopbackCertificate(wrongIpSan.certificatePem().encodeToByteArray(), nowMs))

        val dnsOnlySan =
            HeldCertificate
                .Builder()
                .addSubjectAlternativeName("localhost")
                .validityInterval(nowMs - 60_000L, nowMs + 60L * 60L * 1000L)
                .build()
        assertNull(DebugLoopbackTransport.validateLoopbackCertificate(dnsOnlySan.certificatePem().encodeToByteArray(), nowMs))

        val noSan =
            HeldCertificate
                .Builder()
                .validityInterval(nowMs - 60_000L, nowMs + 60L * 60L * 1000L)
                .build()
        assertNull(DebugLoopbackTransport.validateLoopbackCertificate(noSan.certificatePem().encodeToByteArray(), nowMs))

        assertNull(DebugLoopbackTransport.validateLoopbackCertificate("not a certificate".encodeToByteArray(), nowMs))
        val bundle = (valid.certificatePem() + "\n" + exactOneDay.certificatePem()).encodeToByteArray()
        assertNull(DebugLoopbackTransport.validateLoopbackCertificate(bundle, nowMs))
        assertNull(DebugLoopbackTransport.validateLoopbackCertificate(ByteArray(8193) { 'A'.code.toByte() }, nowMs))
    }

    @Test
    fun applyLoopbackTlsPinsStrictlyToSingleEphemeralCertificate() {
        val nowMs = System.currentTimeMillis()
        val pinnedCert =
            HeldCertificate
                .Builder()
                .addSubjectAlternativeName("127.0.0.1")
                .validityInterval(nowMs - 60_000L, nowMs + 60L * 60L * 1000L)
                .build()
        val rogueCert =
            HeldCertificate
                .Builder()
                .addSubjectAlternativeName("127.0.0.1")
                .validityInterval(nowMs - 60_000L, nowMs + 60L * 60L * 1000L)
                .build()
        val parsed =
            requireNotNull(
                DebugLoopbackTransport.validateLoopbackCertificate(pinnedCert.certificatePem().encodeToByteArray(), nowMs),
            )
        val client = DebugLoopbackTransport.applyLoopbackTls(OkHttpClient(), parsed)
        val loopback = InetAddress.getByName("127.0.0.1")

        MockWebServer().use { server ->
            val keys = HandshakeCertificates.Builder().heldCertificate(pinnedCert).build()
            server.useHttps(keys.sslSocketFactory(), false)
            server.enqueue(MockResponse().setResponseCode(200).setBody("ok"))
            server.start(loopback, 0)
            val request = Request.Builder().url("https://127.0.0.1:${server.port}/api/status").build()
            client.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("ok", response.body.string())
            }
        }

        MockWebServer().use { rogueServer ->
            val rogueKeys = HandshakeCertificates.Builder().heldCertificate(rogueCert).build()
            rogueServer.useHttps(rogueKeys.sslSocketFactory(), false)
            rogueServer.enqueue(MockResponse().setResponseCode(200).setBody("nope"))
            rogueServer.start(loopback, 0)
            val request = Request.Builder().url("https://127.0.0.1:${rogueServer.port}/api/status").build()
            var rejected = false
            try {
                client.newCall(request).execute().use {}
            } catch (_: SSLHandshakeException) {
                rejected = true
            }
            assertTrue("Expected rogue self-signed cert to fail TLS handshake", rejected)
        }
    }
}
