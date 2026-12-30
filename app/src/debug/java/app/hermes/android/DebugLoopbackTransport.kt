package app.hermes.android

import android.content.Context
import android.os.Build
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Debug-only fail-closed loopback HTTPS trust configuration for isolated emulator validation.
 * Never mutates global TLS defaults and falls back to [base] untouched if any gate fails.
 */
internal object DebugLoopbackTransport {
    internal const val DEBUG_PACKAGE_NAME = "app.hermes.android.debug"
    internal const val LOOPBACK_HOST = "127.0.0.1"
    internal const val MIN_LOOPBACK_PORT = 1024
    internal const val LOOPBACK_CERT_FILE = "debug_loopback_ca.pem"
    internal const val LOOPBACK_PORT_FILE = "debug_loopback_port.txt"
    internal const val MAX_LOOPBACK_CERT_BYTES = 8192L
    internal const val MAX_LOOPBACK_PORT_BYTES = 16L
    internal const val MAX_LOOPBACK_CERT_LIFETIME_MS = 24L * 60L * 60L * 1000L

    private const val PEM_HEADER = "-----BEGIN CERTIFICATE-----"
    private const val PEM_FOOTER = "-----END CERTIFICATE-----"
    private const val SAN_IP_ADDRESS = 7
    private val EMULATOR_HARDWARE = setOf("goldfish", "ranchu")
    private val PORT_PATTERN = Regex("[1-9][0-9]{3,4}")

    internal val loopbackHostnameVerifier =
        HostnameVerifier { hostname, _ -> hostname == LOOPBACK_HOST }

    fun configure(
        ctx: Context,
        origin: HttpUrl,
        base: OkHttpClient,
    ): OkHttpClient =
        try {
            // Gate 1: debug build only.
            if (!BuildConfig.DEBUG) return base
            // Gate 2: exact debug package name.
            if (ctx.packageName != DEBUG_PACKAGE_NAME) return base
            // Gate 3: isolated emulator check matching ColdStartSeedHelperTest.
            if (!isLoopbackEmulator(Build.HARDWARE)) return base
            // Gate 4: strict HTTPS loopback origin on unprivileged port with root path only.
            if (!validateLoopbackOrigin(origin)) return base
            // Gate 5: private cache cert & port marker files (regular, non-symlink, bounded).
            val cacheDir = ctx.cacheDir ?: return base
            if (Files.isSymbolicLink(cacheDir.toPath())) return base
            val certFile = File(cacheDir, LOOPBACK_CERT_FILE)
            val portFile = File(cacheDir, LOOPBACK_PORT_FILE)
            val canonicalCache = cacheDir.canonicalFile
            if (!isSafeCacheFile(certFile, canonicalCache, MAX_LOOPBACK_CERT_BYTES)) return base
            if (!isSafeCacheFile(portFile, canonicalCache, MAX_LOOPBACK_PORT_BYTES)) return base
            val portBytes = readBoundedBytes(portFile, MAX_LOOPBACK_PORT_BYTES) ?: return base
            val portText = portBytes.toString(Charsets.UTF_8)
            if (!validateLoopbackPortMarker(portText, origin.port)) return base
            val certBytes = readBoundedBytes(certFile, MAX_LOOPBACK_CERT_BYTES) ?: return base
            // Gate 6: single valid short-lived PEM X.509 cert with IP SAN 127.0.0.1.
            val cert = validateLoopbackCertificate(certBytes) ?: return base
            applyLoopbackTls(base, cert)
        } catch (_: Exception) {
            base
        }

    internal fun isLoopbackEmulator(hardware: String): Boolean = hardware in EMULATOR_HARDWARE

    internal fun validateLoopbackOrigin(origin: HttpUrl): Boolean =
        origin.isHttps &&
            origin.host == LOOPBACK_HOST &&
            origin.port >= MIN_LOOPBACK_PORT &&
            origin.encodedPath == "/" &&
            origin.query == null &&
            origin.fragment == null &&
            origin.username.isEmpty() &&
            origin.password.isEmpty()

    internal fun validateLoopbackPortMarker(
        portText: String,
        expectedPort: Int,
    ): Boolean {
        val trimmed = portText.trim()
        if (expectedPort !in MIN_LOOPBACK_PORT..65535) return false
        return PORT_PATTERN.matches(trimmed) && trimmed == expectedPort.toString()
    }

    internal fun validateLoopbackCertificate(
        pemBytes: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
    ): X509Certificate? {
        if (pemBytes.isEmpty() || pemBytes.size.toLong() > MAX_LOOPBACK_CERT_BYTES) return null
        val pemText = pemBytes.toString(Charsets.UTF_8).trim()
        if (!pemText.startsWith(PEM_HEADER) || !pemText.endsWith(PEM_FOOTER)) return null
        return try {
            val certs =
                CertificateFactory
                    .getInstance("X.509")
                    .generateCertificates(ByteArrayInputStream(pemBytes))
            if (certs.size != 1) return null
            val cert = certs.first() as? X509Certificate ?: return null
            cert.checkValidity(Date(nowMs))
            val lifetimeMs = cert.notAfter.time - cert.notBefore.time
            if (lifetimeMs !in 1L..MAX_LOOPBACK_CERT_LIFETIME_MS) return null
            val sanEntries = cert.subjectAlternativeNames ?: return null
            val hasLoopbackIpSan =
                sanEntries.any { entry ->
                    entry.size >= 2 &&
                        (entry[0] as? Int) == SAN_IP_ADDRESS &&
                        (entry[1] as? String) == LOOPBACK_HOST
                }
            if (!hasLoopbackIpSan) null else cert
        } catch (_: Exception) {
            null
        }
    }

    internal fun applyLoopbackTls(
        base: OkHttpClient,
        cert: X509Certificate,
    ): OkHttpClient {
        val keyStore =
            KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("debug-loopback-ca", cert)
            }
        val trustManagerFactory =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore)
            }
        val trustManagers = trustManagerFactory.trustManagers
        if (trustManagers.size != 1) return base
        val trustManager = trustManagers[0] as? X509TrustManager ?: return base
        val sslContext =
            SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), null)
            }
        return base
            .newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(loopbackHostnameVerifier)
            .build()
    }

    private fun isSafeCacheFile(
        file: File,
        canonicalCacheDir: File,
        maxBytes: Long,
    ): Boolean {
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
        if (file.canonicalFile.parentFile != canonicalCacheDir) return false
        val size = file.length()
        return size in 1L..maxBytes
    }

    private fun readBoundedBytes(
        file: File,
        maxBytes: Long,
    ): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        var total = 0L
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray().takeIf { it.isNotEmpty() }
    }
}
