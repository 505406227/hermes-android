package app.hermes.android.gateway

import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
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
            it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
                it.fragment == null && it.host.contains('.') && ':' !in it.host &&
                !it.host.endsWith(".local") && !it.host.endsWith(".localhost") &&
                !it.host.all { ch -> ch.isDigit() || ch == '.' }
        }
    }

    fun routable(ip: InetAddress): Boolean {
        if (ip.isLoopbackAddress || ip.isAnyLocalAddress || ip.isLinkLocalAddress ||
            ip.isSiteLocalAddress || ip.isMulticastAddress) return false
        val bytes = ip.address.map { it.toInt() and 255 }
        val a = bytes[0]
        val b = bytes[1]
        if (bytes.size == 16) {
            // Global unicast, excluding transition and documentation prefixes.
            return a in 32..63 && !(a == 32 && (b == 2 || b == 1 && (bytes[2] == 0 || bytes[2] == 13 && bytes[3] == 184)))
        }
        return a in 1..223 && !(a == 100 && b in 64..127) && !(a == 198 && b in 18..19) &&
            !(a == 192 && b == 0) && !(a == 198 && b == 51 && bytes[2] == 100) &&
            !(a == 203 && b == 0 && bytes[2] == 113)
    }

    private fun synthetic(ip: InetAddress): Boolean {
        val bytes = ip.address
        return bytes.size == 4 && (bytes[0].toInt() and 255) == 198 && bytes[1].toInt() in 18..19
    }

    // Some mobile VPNs synthesize all DNS answers, including .invalid, in 198.18/15.
    // Only use that range when the system resolver demonstrates this behavior. The
    // original public hostname remains mandatory for TLS verification.
    internal fun addresses(answers: List<InetAddress>, probe: () -> List<InetAddress>): List<InetAddress> {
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

    private val feeds = OkHttpClient.Builder().dns(this).proxy(Proxy.NO_PROXY)
        .cookieJar(CookieJar.NO_COOKIES).followRedirects(false).followSslRedirects(false)
        .callTimeout(18, TimeUnit.SECONDS).build()

    fun feed(raw: String): ByteArray {
        var target = requireNotNull(url(raw))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(18)
        repeat(4) { hop ->
            val req = Request.Builder().url(target)
                .header("Accept", "application/rss+xml, application/atom+xml, application/feed+json, application/xml, text/xml")
                .header("User-Agent", "Hermes-Android/1.0 (feed reader)")
                .build()
            val call = feeds.newCall(req)
            call.timeout().deadlineNanoTime(deadline)
            call.execute().use { res ->
                if (res.isRedirect && hop < 3) {
                    val next = target.resolve(requireNotNull(res.header("Location")))
                    target = requireNotNull(next?.toString()?.let(::url))
                } else {
                    require(res.isSuccessful && !res.body.source().request(2_097_153))
                    return res.body.bytes()
                }
            }
        }
        error("feed")
    }
}
