package app.hermes.android

import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.net.Proxy
import java.util.UUID

internal fun signedInTestApi(
    base: HttpUrl,
    transport: OkHttpClient,
): Api {
    val credentials =
        object : NativeCredentialStore {
            private var value: NativeCredentials? =
                NativeCredentials(
                    accessToken = UUID.randomUUID().toString(),
                    refreshToken = UUID.randomUUID().toString(),
                    expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600,
                    userId = "test-owner",
                )

            override fun read(): NativeCredentials? = value

            override fun write(credentials: NativeCredentials?) {
                value = credentials
            }
        }
    val origin = requireNotNull(base.resolve("/"))
    return Api(origin, transport, HermesNativeAuth(origin, transport, credentials))
}

internal suspend fun withDashboardTestApi(
    listener: EventListener = EventListener.NONE,
    block: suspend (MockWebServer, Api) -> Unit,
) {
    val loopback = InetAddress.getLoopbackAddress()
    val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
    val serverKeys = HandshakeCertificates.Builder().heldCertificate(certificate).build()
    val clientTrust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    val client =
        OkHttpClient
            .Builder()
            .sslSocketFactory(clientTrust.sslSocketFactory(), clientTrust.trustManager)
            .proxy(Proxy.NO_PROXY)
            .eventListener(listener)
            .dns(
                object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                },
            ).build()
    MockWebServer().use { server ->
        server.useHttps(serverKeys.sslSocketFactory(), false)
        server.start(loopback, 0)
        val base =
            server
                .url("/")
                .newBuilder()
                .host("localhost")
                .build()
        val api = signedInTestApi(base, client)
        try {
            block(server, api)
        } finally {
            api.deactivate()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
