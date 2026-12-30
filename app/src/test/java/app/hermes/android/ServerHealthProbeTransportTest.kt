package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.Authenticator
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException

class ServerHealthProbeTransportTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun defaultBaseTransportIsNeutralWithoutNoProxyOrInterceptors() {
        val base = Api.defaultBaseTransport
        assertNull(base.proxy)
        assertTrue(base.interceptors.isEmpty())
        assertTrue(base.networkInterceptors.isEmpty())
        assertEquals(CookieJar.NO_COOKIES, base.cookieJar)
    }

    @Test
    fun localNoProxyTransportDoesNotLeakWhenProbeTransportForResolvesNeutralClient() =
        runBlocking {
            val remote = DashboardServer("http://remote.synthetic.ts.net/".toHttpUrl())
            val directDnsLookups = CopyOnWriteArrayList<String>()
            val forbidDirectDns =
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        directDnsLookups.add(hostname)
                        throw UnknownHostException("Direct DNS forbidden: $hostname")
                    }
                }
            val localNoProxyTransport =
                OkHttpClient
                    .Builder()
                    .proxy(Proxy.NO_PROXY)
                    .dns(forbidDirectDns)
                    .build()

            MockWebServer().use { proxyServer ->
                proxyServer.start(InetAddress.getLoopbackAddress(), 0)
                val proxyAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), proxyServer.port)
                val selectedUris = CopyOnWriteArrayList<URI>()
                val neutralProxyTransport =
                    OkHttpClient
                        .Builder()
                        .proxySelector(
                            object : ProxySelector() {
                                override fun select(uri: URI?): List<Proxy> {
                                    if (uri != null) selectedUris.add(uri)
                                    return listOf(Proxy(Proxy.Type.HTTP, proxyAddress))
                                }

                                override fun connectFailed(
                                    uri: URI?,
                                    sa: SocketAddress?,
                                    ioe: IOException?,
                                ) = Unit
                            },
                        ).dns(forbidDirectDns)
                        .build()

                var directFailed = false
                try {
                    probeServerHealth(remote, localNoProxyTransport)
                } catch (_: IOException) {
                    directFailed = true
                }
                assertTrue("Expected Proxy.NO_PROXY fallback to bypass proxy and fail DNS", directFailed)
                assertTrue(directDnsLookups.contains("remote.synthetic.ts.net"))
                assertEquals(0, proxyServer.requestCount)
                directDnsLookups.clear()

                proxyServer.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"ok":true,"version":"via-proxy","gateway_running":true}"""),
                )
                val resolvedOrigins = CopyOnWriteArrayList<HttpUrl>()
                val health =
                    probeServerHealth(
                        server = remote,
                        transport = localNoProxyTransport,
                        probeTransportFor = { targetOrigin ->
                            resolvedOrigins.add(targetOrigin)
                            neutralProxyTransport
                        },
                    )

                assertEquals(ServerHealthState.HEALTHY, health.state)
                assertEquals("via-proxy", health.version)
                assertEquals(listOf(remote.origin), resolvedOrigins)
                assertEquals(1, selectedUris.size)
                assertEquals("remote.synthetic.ts.net", selectedUris.single().host)
                assertTrue("Unexpected direct DNS lookup: $directDnsLookups", directDnsLookups.isEmpty())
                val request = requireNotNull(proxyServer.takeRequest(5, TimeUnit.SECONDS))
                assertTrue(
                    "Expected HTTP proxy request line, got: ${request.requestLine}",
                    request.requestLine.startsWith("GET http://remote.synthetic.ts.net/api/status "),
                )
            }
        }

    @Test
    fun probeTransportForResolvesIndependentlyPerTargetOriginWithoutReusingTls() =
        runBlocking {
            val hostA = "alpha.synthetic.ts.net"
            val hostB = "beta.synthetic.ts.net"
            val certA = HeldCertificate.Builder().addSubjectAlternativeName(hostA).build()
            val certB = HeldCertificate.Builder().addSubjectAlternativeName(hostB).build()
            val keysA = HandshakeCertificates.Builder().heldCertificate(certA).build()
            val keysB = HandshakeCertificates.Builder().heldCertificate(certB).build()
            val trustA = HandshakeCertificates.Builder().addTrustedCertificate(certA.certificate).build()
            val trustB = HandshakeCertificates.Builder().addTrustedCertificate(certB.certificate).build()
            val loopbackDns =
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        check(hostname == hostA || hostname == hostB)
                        return listOf(InetAddress.getLoopbackAddress())
                    }
                }
            val clientA =
                OkHttpClient
                    .Builder()
                    .dns(loopbackDns)
                    .sslSocketFactory(trustA.sslSocketFactory(), trustA.trustManager)
                    .build()
            val clientB =
                OkHttpClient
                    .Builder()
                    .dns(loopbackDns)
                    .sslSocketFactory(trustB.sslSocketFactory(), trustB.trustManager)
                    .build()

            MockWebServer().use { serverA ->
                MockWebServer().use { serverB ->
                    serverA.useHttps(keysA.sslSocketFactory(), false)
                    serverB.useHttps(keysB.sslSocketFactory(), false)
                    serverA.start(InetAddress.getLoopbackAddress(), 0)
                    serverB.start(InetAddress.getLoopbackAddress(), 0)
                    val dashboardA = DashboardServer("https://$hostA:${serverA.port}/".toHttpUrl())
                    val dashboardB = DashboardServer("https://$hostB:${serverB.port}/".toHttpUrl())
                    val requestedOrigins = CopyOnWriteArrayList<HttpUrl>()
                    val clientsByOrigin =
                        mapOf(
                            dashboardA.origin to clientA,
                            dashboardB.origin to clientB,
                        )
                    val resolver: (HttpUrl) -> OkHttpClient = { targetOrigin ->
                        requestedOrigins.add(targetOrigin)
                        requireNotNull(clientsByOrigin[targetOrigin])
                    }

                    serverA.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"ok":true,"version":"server-a","gateway_running":true}"""),
                    )
                    serverB.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"ok":true,"version":"server-b","gateway_running":true}"""),
                    )
                    val healthA =
                        probeServerHealth(
                            server = dashboardA,
                            transport = clientA,
                            probeTransportFor = resolver,
                        )
                    val healthB =
                        probeServerHealth(
                            server = dashboardB,
                            transport = clientA,
                            probeTransportFor = resolver,
                        )

                    assertEquals(ServerHealthState.HEALTHY, healthA.state)
                    assertEquals("server-a", healthA.version)
                    assertEquals(ServerHealthState.HEALTHY, healthB.state)
                    assertEquals("server-b", healthB.version)
                    assertEquals(listOf(dashboardA.origin, dashboardB.origin), requestedOrigins)

                    var reusedTlsRejected = false
                    try {
                        probeServerHealth(
                            server = dashboardB,
                            transport = clientA,
                            probeTransportFor = { clientA },
                        )
                    } catch (_: SSLHandshakeException) {
                        reusedTlsRejected = true
                    }
                    assertTrue("Expected server A TLS client to fail handshake against server B", reusedTlsRejected)

                    serverA.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"ok":true,"version":"legacy-arg","gateway_running":true}"""),
                    )
                    val legacyHealth = probeServerHealth(dashboardA, clientA)
                    assertEquals("legacy-arg", legacyHealth.version)
                }
            }
        }

    @Test
    fun probeServerHealthStripsCredentialsAndInterceptorsWhilePreservingProxyAndProxySelector() =
        runBlocking {
            val remote = DashboardServer("http://clean.synthetic.ts.net/".toHttpUrl())
            val forbidDirectDns =
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        throw UnknownHostException("Direct DNS forbidden: $hostname")
                }
            val cookieLoadCalls = AtomicInteger()
            val cookieSaveCalls = AtomicInteger()
            val authenticatorCalls = AtomicInteger()
            val proxyAuthenticatorCalls = AtomicInteger()
            val eventListenerCalls = AtomicInteger()
            val appInterceptorCalls = AtomicInteger()
            val netInterceptorCalls = AtomicInteger()
            val selectedUris = CopyOnWriteArrayList<URI>()

            val pollutedCookieJar =
                object : CookieJar {
                    override fun saveFromResponse(
                        url: HttpUrl,
                        cookies: List<Cookie>,
                    ) {
                        cookieSaveCalls.incrementAndGet()
                    }

                    override fun loadForRequest(url: HttpUrl): List<Cookie> {
                        cookieLoadCalls.incrementAndGet()
                        return listOf(
                            Cookie
                                .Builder()
                                .name("session")
                                .value("secret")
                                .domain("clean.synthetic.ts.net")
                                .build(),
                        )
                    }
                }
            val recordingAuth =
                Authenticator { _, response ->
                    authenticatorCalls.incrementAndGet()
                    response.request
                        .newBuilder()
                        .header("Authorization", "Bearer leaked-auth")
                        .build()
                }
            val recordingProxyAuth =
                Authenticator { _, response ->
                    proxyAuthenticatorCalls.incrementAndGet()
                    response.request
                        .newBuilder()
                        .header("Proxy-Authorization", "Basic leaked-proxy")
                        .build()
                }
            val recordingEvents =
                object : EventListener() {
                    override fun callStart(call: Call) {
                        eventListenerCalls.incrementAndGet()
                    }
                }

            MockWebServer().use { proxyServer ->
                proxyServer.start(InetAddress.getLoopbackAddress(), 0)
                val proxyAddress = InetSocketAddress(InetAddress.getLoopbackAddress(), proxyServer.port)
                val httpProxy = Proxy(Proxy.Type.HTTP, proxyAddress)
                Cache(tempFolder.newFolder("probe-cache"), 1024L * 1024L).use { cache ->
                    val pollutedSelectorClient =
                        OkHttpClient
                            .Builder()
                            .proxySelector(
                                object : ProxySelector() {
                                    override fun select(uri: URI?): List<Proxy> {
                                        if (uri != null) selectedUris.add(uri)
                                        return listOf(httpProxy)
                                    }

                                    override fun connectFailed(
                                        uri: URI?,
                                        sa: SocketAddress?,
                                        ioe: IOException?,
                                    ) = Unit
                                },
                            ).dns(forbidDirectDns)
                            .cookieJar(pollutedCookieJar)
                            .authenticator(recordingAuth)
                            .proxyAuthenticator(recordingProxyAuth)
                            .eventListener(recordingEvents)
                            .cache(cache)
                            .addInterceptor { chain ->
                                appInterceptorCalls.incrementAndGet()
                                chain.proceed(
                                    chain
                                        .request()
                                        .newBuilder()
                                        .header("Authorization", "Bearer leaked")
                                        .header("Cookie", "leaked=1")
                                        .build(),
                                )
                            }.addNetworkInterceptor { chain ->
                                netInterceptorCalls.incrementAndGet()
                                chain.proceed(
                                    chain
                                        .request()
                                        .newBuilder()
                                        .header("X-Net-Leaked", "1")
                                        .build(),
                                )
                            }.build()

                    val noProxyFallback =
                        OkHttpClient
                            .Builder()
                            .proxy(Proxy.NO_PROXY)
                            .dns(forbidDirectDns)
                            .build()

                    proxyServer.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("Cache-Control", "max-age=3600")
                            .addHeader("Set-Cookie", "session=server-secret; Path=/")
                            .setBody("""{"ok":true,"version":"clean-selector","gateway_running":true}"""),
                    )
                    val okHealth =
                        probeServerHealth(
                            server = remote,
                            transport = noProxyFallback,
                            probeTransportFor = { pollutedSelectorClient },
                        )
                    assertEquals(ServerHealthState.HEALTHY, okHealth.state)
                    assertEquals("clean-selector", okHealth.version)
                    val okReq = requireNotNull(proxyServer.takeRequest(5, TimeUnit.SECONDS))
                    assertTrue(okReq.requestLine.startsWith("GET http://clean.synthetic.ts.net/api/status "))
                    assertNull(okReq.getHeader("Authorization"))
                    assertNull(okReq.getHeader("Cookie"))
                    assertNull(okReq.getHeader("Proxy-Authorization"))
                    assertNull(okReq.getHeader("X-Net-Leaked"))

                    proxyServer.enqueue(
                        MockResponse()
                            .setResponseCode(401)
                            .addHeader("WWW-Authenticate", "Basic realm=\"hermes\""),
                    )
                    val err401 =
                        runCatching {
                            probeServerHealth(remote, noProxyFallback, probeTransportFor = { pollutedSelectorClient })
                        }.exceptionOrNull()
                    assertEquals(401, (err401 as? ApiException)?.httpCode)
                    proxyServer.takeRequest(5, TimeUnit.SECONDS)

                    proxyServer.enqueue(
                        MockResponse()
                            .setResponseCode(407)
                            .addHeader("Proxy-Authenticate", "Basic realm=\"proxy\""),
                    )
                    val err407 =
                        runCatching {
                            probeServerHealth(remote, noProxyFallback, probeTransportFor = { pollutedSelectorClient })
                        }.exceptionOrNull()
                    assertEquals(407, (err407 as? ApiException)?.httpCode)
                    proxyServer.takeRequest(5, TimeUnit.SECONDS)

                    assertTrue(selectedUris.isNotEmpty())
                    assertTrue(selectedUris.all { it.host == "clean.synthetic.ts.net" })
                    assertEquals(0, appInterceptorCalls.get())
                    assertEquals(0, netInterceptorCalls.get())
                    assertEquals(0, cookieLoadCalls.get())
                    assertEquals(0, cookieSaveCalls.get())
                    assertEquals(0, authenticatorCalls.get())
                    assertEquals(0, proxyAuthenticatorCalls.get())
                    assertEquals(0, eventListenerCalls.get())
                    assertEquals(0, cache.requestCount())
                    assertEquals(0, cache.writeSuccessCount())

                    val selectorCallsBeforeExplicit = selectedUris.size
                    val explicitProxyClient =
                        pollutedSelectorClient
                            .newBuilder()
                            .proxy(httpProxy)
                            .build()
                    proxyServer.enqueue(
                        MockResponse()
                            .setResponseCode(200)
                            .setBody("""{"ok":true,"version":"clean-explicit","gateway_running":true}"""),
                    )
                    val explicitHealth =
                        probeServerHealth(
                            server = remote,
                            transport = noProxyFallback,
                            probeTransportFor = { explicitProxyClient },
                        )
                    assertEquals(ServerHealthState.HEALTHY, explicitHealth.state)
                    assertEquals("clean-explicit", explicitHealth.version)
                    val explicitReq = requireNotNull(proxyServer.takeRequest(5, TimeUnit.SECONDS))
                    assertTrue(explicitReq.requestLine.startsWith("GET http://clean.synthetic.ts.net/api/status "))
                    assertNull(explicitReq.getHeader("Authorization"))
                    assertNull(explicitReq.getHeader("Cookie"))
                    assertNull(explicitReq.getHeader("Proxy-Authorization"))
                    assertNull(explicitReq.getHeader("X-Net-Leaked"))
                    assertEquals(selectorCallsBeforeExplicit, selectedUris.size)
                    assertEquals(0, appInterceptorCalls.get())
                    assertEquals(0, netInterceptorCalls.get())
                    assertEquals(0, cookieLoadCalls.get())
                    assertEquals(0, cookieSaveCalls.get())
                    assertEquals(0, authenticatorCalls.get())
                    assertEquals(0, proxyAuthenticatorCalls.get())
                    assertEquals(0, eventListenerCalls.get())
                    assertEquals(0, cache.requestCount())
                }
            }
        }
}
