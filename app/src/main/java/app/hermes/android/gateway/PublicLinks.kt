package app.hermes.android.gateway

import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** External read-only requests use their own transport. Never forward a model key, or cookies. Validate each redirect before following it. */
internal object PublicLinks : Dns {
    fun url(input: String): HttpUrl? {
        val raw = input.trim()
        if (raw.length > 4096 || raw.any { it.isISOControl() || it.isWhitespace() || it == '\\' }) return null
        val address = raw.toHttpUrlOrNull() ?: return null
        return address.takeIf {
            it.isHttps &&
                it.port == 443 &&
                it.username.isEmpty() &&
                it.password.isEmpty() &&
                it.fragment == null &&
                it.host.contains('.') &&
                ':' !in it.host &&
                !it.host.endsWith(".local") &&
                !it.host.endsWith(".localhost") &&
                !it.host.all { ch -> ch.isDigit() || ch == '.' }
        }
    }

    fun routable(ip: InetAddress): Boolean {
        if (ip.isLoopbackAddress ||
            ip.isAnyLocalAddress ||
            ip.isLinkLocalAddress ||
            ip.isSiteLocalAddress ||
            ip.isMulticastAddress
        ) {
            return false
        }
        val bytes = ip.address.map { it.toInt() and 255 }
        val a = bytes[0]
        val b = bytes[1]
        if (bytes.size == 16) {
            // Global unicast, excluding transition and documentation prefixes.
            return a in 32..63 && !(a == 32 && (b == 2 || b == 1 && (bytes[2] == 0 || bytes[2] == 13 && bytes[3] == 184)))
        }
        return a in 1..223 &&
            !(a == 100 && b in 64..127) &&
            !(a == 198 && b in 18..19) &&
            !(a == 192 && b == 0) &&
            !(a == 198 && b == 51 && bytes[2] == 100) &&
            !(a == 203 && b == 0 && bytes[2] == 113)
    }

    private fun synthetic(ip: InetAddress): Boolean {
        val bytes = ip.address
        return bytes.size == 4 && (bytes[0].toInt() and 255) == 198 && bytes[1].toInt() in 18..19
    }

    // Some mobile VPNs synthesize all DNS answers, including .invalid, in 198.18/15.
    // Only use that range when the system resolver demonstrates this behavior. The
    // original public hostname remains mandatory for TLS verification.
    internal fun addresses(
        answers: List<InetAddress>,
        probe: () -> List<InetAddress>,
    ): List<InetAddress> {
        val direct = answers.filter(::routable)
        if (direct.isNotEmpty()) return direct
        if (answers.isNotEmpty() && answers.all(::synthetic)) {
            val sentinel = probe()
            if (sentinel.isNotEmpty() && sentinel.all(::synthetic)) return answers
        }
        throw UnknownHostException()
    }

    override fun lookup(hostname: String): List<InetAddress> =
        addresses(Dns.SYSTEM.lookup(hostname)) { Dns.SYSTEM.lookup("hermes-android.invalid") }

    private val reader =
        OkHttpClient
            .Builder()
            .dns(this)
            .proxy(Proxy.NO_PROXY)
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(18, TimeUnit.SECONDS)
            .build()

    // The local reader only forwards a status, a normalized type and bounded data.
    // Never pass an upstream error document or its headers to the assistant.
    data class Reading(
        val status: Int,
        val type: String = "application/octet-stream",
        val bytes: ByteArray = byteArrayOf(),
    )

    private fun publicAddress(raw: String): HttpUrl? {
        val address = url(raw.substringBefore('#')) ?: return null
        return address.takeUnless {
            it.queryParameterNames.any { key ->
                key.lowercase().replace('-', '_') in
                    setOf(
                        "token",
                        "key",
                        "api_key",
                        "apikey",
                        "access_token",
                        "refresh_token",
                        "password",
                        "signature",
                        "x_amz_signature",
                        "x_goog_signature",
                        "authorization",
                    )
            }
        }
    }

    fun read(
        raw: String,
        client: OkHttpClient = reader,
        onCall: ((Call) -> Unit)? = null,
        onCallDone: ((Call) -> Unit)? = null,
        isCancelled: () -> Boolean = { false },
    ): Reading {
        if (isCancelled()) return Reading(499)
        var target = publicAddress(raw) ?: return Reading(400)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
        try {
            repeat(4) { hop ->
                if (isCancelled()) return Reading(499)
                val req =
                    Request
                        .Builder()
                        .url(target)
                        .header(
                            "Accept",
                            "application/rss+xml, application/atom+xml, application/feed+json, " +
                                "application/xml, text/xml, text/html, application/xhtml+xml, text/plain",
                        ).header("User-Agent", "Hermes-Android/1.0 (feed reader)")
                        .build()
                val call = client.newCall(req)
                call.timeout().deadlineNanoTime(deadline)
                onCall?.invoke(call)
                try {
                    if (isCancelled()) {
                        call.cancel()
                        return Reading(499)
                    }
                    call.execute().use { res ->
                        if (isCancelled()) return Reading(499)
                        if (res.isRedirect) {
                            if (hop == 3) return Reading(508)
                            val location = res.header("Location") ?: return Reading(422)
                            val next = target.resolve(location) ?: return Reading(422)
                            if (isCancelled()) return Reading(499)
                            target = publicAddress(next.toString()) ?: return Reading(400)
                        } else {
                            if (!res.isSuccessful) {
                                return Reading(
                                    when (res.code) {
                                        404, 410 -> 404
                                        401, 403, 407, 451 -> 403
                                        429 -> 429
                                        else -> 503
                                    },
                                )
                            }
                            if (res.body.contentLength() > 2_097_152 || res.body.source().request(2_097_153)) return Reading(413)
                            val mime = res.body.contentType()
                            val type =
                                when (mime?.subtype) {
                                    "html", "xhtml+xml" -> "text/html"
                                    "plain" -> "text/plain"
                                    else -> "application/octet-stream"
                                }
                            val charset = mime?.charset()?.name()?.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) }
                            val bytes = res.body.bytes()
                            if (isCancelled()) return Reading(499)
                            return Reading(200, if (charset == null) type else "$type; charset=$charset", bytes)
                        }
                    }
                } finally {
                    onCallDone?.invoke(call)
                }
            }
        } catch (_: InterruptedIOException) {
            return Reading(if (isCancelled()) 499 else 504)
        } catch (_: IOException) {
            return Reading(if (isCancelled()) 499 else 502)
        }
        return Reading(508)
    }
}
