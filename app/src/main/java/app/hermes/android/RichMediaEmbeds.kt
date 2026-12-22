package app.hermes.android

import android.media.MediaPlayer
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

private const val RICH_EMBED_MAX_META_BYTES = 256L * 1024L
private const val TRANSCRIPT_PLAYBACK_MEMORY_LIMIT = 24

internal enum class RichEmbedPrivacyMode {
    ASK,
    ALWAYS,
    OFF,
}

internal enum class RichEmbedProvider(
    val id: String,
    val displayName: String,
) {
    YOUTUBE("youtube", "YouTube"),
    VIMEO("vimeo", "Vimeo"),
    X_TWITTER("twitter", "X"),
    SPOTIFY("spotify", "Spotify"),
    MAPS("maps", "地图"),
    GENERIC_WEB("web", "网页"),
}

@Immutable
internal data class RichUrlEmbedDescriptor(
    val provider: RichEmbedProvider,
    val canonicalUrl: String,
    val host: String,
    val resourceId: String = "",
    val subKind: String = "",
    val oEmbedEndpoint: String? = null,
)

@Immutable
internal data class RichEmbedMetadata(
    val provider: RichEmbedProvider,
    val canonicalUrl: String,
    val title: String,
    val description: String = "",
    val authorName: String = "",
    val siteName: String = provider.displayName,
    val thumbnailUrl: String? = null,
    val durationLabel: String? = null,
)

internal sealed interface RichEmbedFetchResult {
    data class Loaded(
        val metadata: RichEmbedMetadata,
    ) : RichEmbedFetchResult

    data class ConsentRequired(
        val descriptor: RichUrlEmbedDescriptor,
    ) : RichEmbedFetchResult

    data class Blocked(
        val reason: String,
    ) : RichEmbedFetchResult

    data class Failed(
        val message: String,
    ) : RichEmbedFetchResult
}

/**
 * Privacy-first embed consent store aligned with Hermes Desktop (`embed-consent.ts`):
 * - Defaults to [RichEmbedPrivacyMode.ASK] so zero third-party network requests occur until user consent.
 * - Standing per-provider grants are strictly isolated by `accountKey` and immediately revocable.
 */
internal class RichEmbedConsentStore(
    initialMode: RichEmbedPrivacyMode = RichEmbedPrivacyMode.ASK,
) {
    private val modeByAccount = mutableStateMapOf<String, RichEmbedPrivacyMode>()
    private val allowedByAccount = mutableStateMapOf<String, Set<RichEmbedProvider>>()
    private val defaultMode = initialMode

    fun modeFor(accountKey: String): RichEmbedPrivacyMode = modeByAccount[accountKey.trim()] ?: defaultMode

    fun setMode(
        accountKey: String,
        mode: RichEmbedPrivacyMode,
    ) {
        modeByAccount[accountKey.trim()] = mode
    }

    fun allowProvider(
        accountKey: String,
        provider: RichEmbedProvider,
    ) {
        val acct = accountKey.trim()
        val existing = allowedByAccount[acct].orEmpty()
        allowedByAccount[acct] = existing + provider
    }

    fun revokeProvider(
        accountKey: String,
        provider: RichEmbedProvider,
    ) {
        val acct = accountKey.trim()
        val updated = allowedByAccount[acct].orEmpty() - provider
        if (updated.isEmpty()) allowedByAccount.remove(acct) else allowedByAccount[acct] = updated
    }

    fun clearAllowed(accountKey: String) {
        allowedByAccount.remove(accountKey.trim())
    }

    fun allowedProviders(accountKey: String): Set<RichEmbedProvider> = allowedByAccount[accountKey.trim()].orEmpty()

    fun isFetchPermitted(
        accountKey: String,
        provider: RichEmbedProvider,
        explicitOneShotConsent: Boolean = false,
    ): Boolean =
        when (modeFor(accountKey)) {
            RichEmbedPrivacyMode.OFF -> false
            RichEmbedPrivacyMode.ALWAYS -> true
            RichEmbedPrivacyMode.ASK -> explicitOneShotConsent || provider in allowedProviders(accountKey)
        }
}

/**
 * Pure URL classifier & SSRF/privacy boundary validator for rich URL embeds.
 * Never performs network I/O during classification.
 */
internal object RichEmbedUrlClassifier {
    private val youtubeIdRegex = Regex("""^[A-Za-z0-9_-]{11}$""")
    private val numericIdRegex = Regex("""^\d{1,24}$""")
    private val spotifyIdRegex = Regex("""^[A-Za-z0-9]{10,40}$""")
    private val spotifyKinds = setOf("track", "album", "playlist", "episode", "show")
    private val inlineUrlRegex = Regex("""https://[^\s<>"'`)\]}，。！？；：]+""")

    fun isSafePublicHttpsUrl(
        rawUrl: String,
        allowLoopbackForTest: Boolean = false,
    ): HttpUrl? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > 4096 || trimmed.any { it.isISOControl() || it == '\\' || it.isWhitespace() }) {
            return null
        }
        val parsed = trimmed.toHttpUrlOrNull() ?: return null
        if (!parsed.isHttps && !(allowLoopbackForTest && parsed.isLoopbackHost())) return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (!allowLoopbackForTest && isPrivateOrLocalHost(parsed.host)) return null
        return parsed
    }

    fun classify(
        rawUrl: String,
        allowGeneric: Boolean = true,
        allowLoopbackForTest: Boolean = false,
    ): RichUrlEmbedDescriptor? {
        val parsed = isSafePublicHttpsUrl(rawUrl, allowLoopbackForTest = allowLoopbackForTest) ?: return null
        val host = parsed.host.lowercase().trimEnd('.')
        val segments = parsed.pathSegments.filter { it.isNotEmpty() }
        val cleanUrl = parsed.toString()

        // YouTube
        if (host == "youtu.be" || host == "youtube.com" || host == "www.youtube.com" || host == "m.youtube.com" || host == "music.youtube.com") {
            val videoId =
                when {
                    host == "youtu.be" -> segments.firstOrNull()
                    segments.firstOrNull() == "watch" -> parsed.queryParameter("v")
                    segments.firstOrNull() in setOf("shorts", "embed", "live") -> segments.getOrNull(1)
                    else -> null
                }?.takeIf { youtubeIdRegex.matches(it) }
            if (videoId != null) {
                val canonical = "https://www.youtube.com/watch?v=$videoId"
                return RichUrlEmbedDescriptor(
                    provider = RichEmbedProvider.YOUTUBE,
                    canonicalUrl = canonical,
                    host = "youtube.com",
                    resourceId = videoId,
                    subKind = if (segments.firstOrNull() == "shorts") "short" else "video",
                    oEmbedEndpoint = "https://www.youtube.com/oembed?format=json&url=${encodeParam(canonical)}",
                )
            }
        }

        // Vimeo
        if (host == "vimeo.com" || host == "www.vimeo.com" || host == "player.vimeo.com") {
            val videoId =
                when {
                    host == "player.vimeo.com" && segments.firstOrNull() == "video" -> segments.getOrNull(1)
                    else -> segments.firstOrNull()
                }?.takeIf { numericIdRegex.matches(it) }
            if (videoId != null) {
                val canonical = "https://vimeo.com/$videoId"
                return RichUrlEmbedDescriptor(
                    provider = RichEmbedProvider.VIMEO,
                    canonicalUrl = canonical,
                    host = "vimeo.com",
                    resourceId = videoId,
                    subKind = "video",
                    oEmbedEndpoint = "https://vimeo.com/api/oembed.json?url=${encodeParam(canonical)}",
                )
            }
        }

        // X / Twitter
        if (host == "x.com" || host == "www.x.com" || host == "twitter.com" || host == "www.twitter.com" || host == "mobile.twitter.com") {
            if (segments.size >= 3 && segments[1].equals("status", ignoreCase = true) && numericIdRegex.matches(segments[2])) {
                val handle = segments[0]
                val statusId = segments[2]
                val canonical = "https://x.com/$handle/status/$statusId"
                return RichUrlEmbedDescriptor(
                    provider = RichEmbedProvider.X_TWITTER,
                    canonicalUrl = canonical,
                    host = "x.com",
                    resourceId = statusId,
                    subKind = "@$handle",
                    oEmbedEndpoint = "https://publish.twitter.com/oembed?omit_script=true&url=${encodeParam(canonical)}",
                )
            }
        }

        // Spotify
        if (host == "open.spotify.com") {
            val offset = if (segments.firstOrNull()?.startsWith("intl-") == true) 1 else 0
            val kind = segments.getOrNull(offset)?.lowercase()
            val itemId = segments.getOrNull(offset + 1)
            if (kind in spotifyKinds && itemId != null && spotifyIdRegex.matches(itemId)) {
                val canonical = "https://open.spotify.com/$kind/$itemId"
                return RichUrlEmbedDescriptor(
                    provider = RichEmbedProvider.SPOTIFY,
                    canonicalUrl = canonical,
                    host = "open.spotify.com",
                    resourceId = itemId,
                    subKind = kind!!,
                    oEmbedEndpoint = "https://open.spotify.com/oembed?url=${encodeParam(canonical)}",
                )
            }
        }

        // Maps (Google Maps, Apple Maps, OpenStreetMap)
        val isGoogleMaps =
            host == "maps.google.com" ||
                host == "maps.app.goo.gl" ||
                ((host == "google.com" || host == "www.google.com") && segments.firstOrNull() == "maps")
        val isAppleMaps = host == "maps.apple.com"
        val isOsm = host == "openstreetmap.org" || host == "www.openstreetmap.org"
        if (isGoogleMaps || isAppleMaps || isOsm) {
            val queryLabel =
                parsed.queryParameter("q")
                    ?: parsed.queryParameter("query")
                    ?: segments.dropWhile { it == "maps" || it == "place" }.firstOrNull().orEmpty()
            return RichUrlEmbedDescriptor(
                provider = RichEmbedProvider.MAPS,
                canonicalUrl = cleanUrl,
                host = host,
                resourceId = queryLabel.take(80),
                subKind =
                    when {
                        isAppleMaps -> "Apple Maps"
                        isOsm -> "OpenStreetMap"
                        else -> "Google Maps"
                    },
            )
        }

        if (!allowGeneric) return null
        return RichUrlEmbedDescriptor(
            provider = RichEmbedProvider.GENERIC_WEB,
            canonicalUrl = cleanUrl,
            host = host,
        )
    }

    fun extractFromMarkdown(
        markdown: String,
        maxItems: Int = 4,
        knownProvidersOnly: Boolean = true,
    ): List<RichUrlEmbedDescriptor> {
        if (markdown.isBlank() || "https://" !in markdown) return emptyList()
        val seen = LinkedHashSet<String>()
        val result = ArrayList<RichUrlEmbedDescriptor>()
        for (match in inlineUrlRegex.findAll(markdown)) {
            if (result.size >= maxItems.coerceIn(1, 8)) break
            val candidate = match.value.trimEnd('.', ',', ';', ')', ']')
            val desc = classify(candidate, allowGeneric = !knownProvidersOnly) ?: continue
            if (seen.add(desc.canonicalUrl)) {
                result += desc
            }
        }
        return result
    }

    private fun HttpUrl.isLoopbackHost(): Boolean {
        val h = host.lowercase().trimEnd('.')
        return h == "127.0.0.1" || h == "localhost" || h == "::1"
    }

    private val ipv6UlaRegex = Regex("""^f[cd][0-9a-f]{2}:""")
    private val ipv6LinkLocalRegex = Regex("""^fe[89ab][0-9a-f]:""")
    private val ipv4MappedV6Regex = Regex("""^::ffff:(\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3})$""")
    private val ipv4MappedV6HexRegex = Regex("""^::ffff:([0-9a-f]{1,4}):([0-9a-f]{1,4})$""")

    private fun isPrivateOrLocalIpv4(ipv4: String): Boolean {
        val parts = ipv4.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return a == 0 ||
            a == 10 ||
            a == 127 ||
            (a == 100 && b in 64..127) ||
            (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            a >= 224
    }

    internal fun isPrivateOrReservedIpAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val bytes = addr.address
        if (bytes.size == 4) {
            val a = bytes[0].toInt() and 0xFF
            val b = bytes[1].toInt() and 0xFF
            return a == 0 ||
                a == 10 ||
                a == 127 ||
                (a == 100 && b in 64..127) ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                a >= 224
        }
        if (bytes.size == 16) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            // IPv6 ULA fc00::/7 or link-local fe80::/10
            if ((b0 and 0xFE) == 0xFC || (b0 == 0xFE && (b1 and 0xC0) == 0x80)) {
                return true
            }
            // IPv4-mapped IPv6 ::ffff:0:0/96
            val isV4Mapped =
                (0..9).all { bytes[it].toInt() == 0 } &&
                    (bytes[10].toInt() and 0xFF) == 0xFF &&
                    (bytes[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                val a = bytes[12].toInt() and 0xFF
                val b = bytes[13].toInt() and 0xFF
                return a == 0 ||
                    a == 10 ||
                    a == 127 ||
                    (a == 100 && b in 64..127) ||
                    (a == 169 && b == 254) ||
                    (a == 172 && b in 16..31) ||
                    (a == 192 && b == 168) ||
                    a >= 224
            }
        }
        return false
    }

    private fun isPrivateOrLocalHost(rawHost: String): Boolean {
        val host = rawHost.lowercase().trim('[', ']').trimEnd('.')
        if (host.isEmpty() ||
            host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".local") ||
            host.endsWith(".internal") ||
            host == "on-device.hermes.invalid" ||
            host.matches(Regex("""(?i)(?:0x[\da-f]+|\d+)(?:\.(?:0x[\da-f]+|\d+)){0,2}"""))
        ) {
            return true
        }
        if (isPrivateOrLocalIpv4(host)) return true
        // IPv6 literal checks ONLY when ':' is present (never false-blocks public domains like fda.gov / fdroid.org / fc2.com!)
        if (':' in host) {
            if (host == "::1" ||
                host == "::" ||
                ipv6UlaRegex.containsMatchIn(host) ||
                ipv6LinkLocalRegex.containsMatchIn(host) ||
                host.startsWith("ff")
            ) {
                return true
            }
            ipv4MappedV6Regex.matchEntire(host)?.let { m ->
                if (isPrivateOrLocalIpv4(m.groupValues[1])) return true
            }
            ipv4MappedV6HexRegex.matchEntire(host)?.let { m ->
                val hi = m.groupValues[1].toIntOrNull(16) ?: return true
                val lo = m.groupValues[2].toIntOrNull(16) ?: return true
                val ipv4 = "${(hi shr 8) and 0xFF}.${hi and 0xFF}.${(lo shr 8) and 0xFF}.${lo and 0xFF}"
                if (isPrivateOrLocalIpv4(ipv4)) return true
            }
        }
        return false
    }

    private fun encodeParam(value: String): String =
        java.net.URLEncoder.encode(value, Charsets.UTF_8.name())
}

/**
 * Safe oEmbed & OpenGraph metadata parser and privacy-gated HTTP client.
 * - Never executes scripts or loads third-party iframes/trackers.
 * - Refuses all fetches unless [RichEmbedConsentStore.isFetchPermitted] authorizes them.
 * - Disables SSL downgrade redirects and caps response bodies at 256 KiB.
 */
internal class RichEmbedMetadataClient(
    private val consentStore: RichEmbedConsentStore,
    baseClient: OkHttpClient = defaultHttpClient,
    private val allowLoopbackForTest: Boolean = false,
    dnsDelegate: Dns = Dns.SYSTEM,
) {
    private val safeDns =
        Dns { hostname ->
            val resolved = dnsDelegate.lookup(hostname)
            if (!allowLoopbackForTest) {
                if (resolved.isEmpty() || resolved.any(RichEmbedUrlClassifier::isPrivateOrReservedIpAddress)) {
                    throw UnknownHostException("Blocked non-public DNS resolution for $hostname")
                }
            }
            resolved
        }

    private val http =
        baseClient
            .newBuilder()
            .dns(safeDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()

    private val cacheLock = Any()
    private val cache = LinkedHashMap<String, RichEmbedMetadata>()

    suspend fun fetchMetadata(
        accountKey: String,
        descriptor: RichUrlEmbedDescriptor,
        explicitOneShotConsent: Boolean = false,
        overrideEndpointUrl: String? = null,
    ): RichEmbedFetchResult {
        if (!consentStore.isFetchPermitted(accountKey, descriptor.provider, explicitOneShotConsent)) {
            return if (consentStore.modeFor(accountKey) == RichEmbedPrivacyMode.OFF) {
                RichEmbedFetchResult.Blocked("外链预览已关闭")
            } else {
                RichEmbedFetchResult.ConsentRequired(descriptor)
            }
        }
        val cacheKey = "${accountKey.trim()}|${descriptor.canonicalUrl}"
        synchronized(cacheLock) {
            cache[cacheKey]?.let { return RichEmbedFetchResult.Loaded(it) }
        }
        val targetUrl = overrideEndpointUrl ?: descriptor.oEmbedEndpoint ?: descriptor.canonicalUrl
        val safeUrl =
            RichEmbedUrlClassifier.isSafePublicHttpsUrl(targetUrl, allowLoopbackForTest = allowLoopbackForTest)
                ?: return RichEmbedFetchResult.Blocked("预览地址不符合安全边界")

        return withContext(Dispatchers.IO) {
            try {
                val request =
                    Request
                        .Builder()
                        .url(safeUrl)
                        .header("Accept", "application/json, text/html;q=0.9")
                        .header("User-Agent", "HermesAndroid/1.0")
                        .header("Cache-Control", "no-store")
                        .get()
                        .build()
                http.newCall(request).execute().use { response ->
                    if (response.isRedirect) {
                        return@withContext RichEmbedFetchResult.Blocked("已拦截跨站重定向以保护隐私")
                    }
                    if (!response.isSuccessful) {
                        return@withContext RichEmbedFetchResult.Failed("无法获取预览信息 (HTTP ${response.code})")
                    }
                    val source = response.body.source()
                    source.request(RICH_EMBED_MAX_META_BYTES + 1)
                    val rawBytes = source.buffer.readByteArray(minOf(source.buffer.size, RICH_EMBED_MAX_META_BYTES))
                    val body = rawBytes.toString(Charsets.UTF_8)
                    val contentType = response.header("Content-Type").orEmpty().lowercase()
                    val parsed =
                        if ("json" in contentType || body.trimStart().startsWith("{")) {
                            parseOEmbedJson(body, descriptor, allowLoopbackForTest)
                        } else {
                            parseOpenGraphHtml(body, descriptor, allowLoopbackForTest)
                        }
                    if (parsed == null) {
                        RichEmbedFetchResult.Failed("未发现可用预览摘要")
                    } else {
                        synchronized(cacheLock) {
                            if (cache.size >= 64) {
                                cache.keys.firstOrNull()?.let(cache::remove)
                            }
                            cache[cacheKey] = parsed
                        }
                        RichEmbedFetchResult.Loaded(parsed)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                RichEmbedFetchResult.Failed("网络连接暂不可用")
            }
        }
    }

    fun clearAccountCache(accountKey: String) {
        val prefix = "${accountKey.trim()}|"
        synchronized(cacheLock) {
            cache.keys.removeAll { it.startsWith(prefix) }
        }
    }

    companion object {
        private val defaultHttpClient: OkHttpClient by lazy { OkHttpClient() }
        private val metaTagRegex = Regex("""(?is)<meta\b([^>]+)>""")
        private val attrRegex = Regex("""([a-zA-Z_:][a-zA-Z0-9_.:-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
        private val titleTagRegex = Regex("""(?is)<title\b[^>]*>(.*?)</title>""")

        fun parseOEmbedJson(
            rawJson: String,
            descriptor: RichUrlEmbedDescriptor,
            allowLoopbackForTest: Boolean = false,
        ): RichEmbedMetadata? {
            val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            val title = decodeHtmlEntities(json.optString("title")).trim().take(180)
            val author = decodeHtmlEntities(json.optString("author_name")).trim().take(80)
            val siteName = decodeHtmlEntities(json.optString("provider_name")).trim().ifEmpty { descriptor.provider.displayName }.take(60)
            val rawThumb = json.optString("thumbnail_url").trim()
            val safeThumb =
                rawThumb
                    .takeIf { it.isNotEmpty() && RichEmbedUrlClassifier.isSafePublicHttpsUrl(it, allowLoopbackForTest) != null }
            val htmlFallbackDesc =
                if (title.isEmpty() && descriptor.provider == RichEmbedProvider.X_TWITTER) {
                    decodeHtmlEntities(json.optString("html").replace(Regex("<[^>]+>"), " "))
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(220)
                } else {
                    ""
                }
            val effectiveTitle = title.ifEmpty { htmlFallbackDesc.ifEmpty { "${descriptor.provider.displayName} · ${descriptor.host}" } }
            return RichEmbedMetadata(
                provider = descriptor.provider,
                canonicalUrl = descriptor.canonicalUrl,
                title = effectiveTitle,
                description = htmlFallbackDesc.takeIf { title.isNotEmpty() }.orEmpty(),
                authorName = author,
                siteName = siteName,
                thumbnailUrl = safeThumb,
            )
        }

        fun parseOpenGraphHtml(
            rawHtml: String,
            descriptor: RichUrlEmbedDescriptor,
            allowLoopbackForTest: Boolean = false,
        ): RichEmbedMetadata? {
            val props = LinkedHashMap<String, String>()
            for (tag in metaTagRegex.findAll(rawHtml)) {
                val attrs = LinkedHashMap<String, String>()
                for (a in attrRegex.findAll(tag.groupValues[1])) {
                    val k = a.groupValues[1].lowercase()
                    val v = a.groupValues[2].ifEmpty { a.groupValues[3] }
                    attrs[k] = v
                }
                val key = (attrs["property"] ?: attrs["name"]).orEmpty().lowercase()
                val content = attrs["content"].orEmpty().trim()
                if (key.isNotEmpty() && content.isNotEmpty() && key !in props) {
                    props[key] = decodeHtmlEntities(content)
                }
            }
            val htmlTitle =
                titleTagRegex
                    .find(rawHtml)
                    ?.groupValues
                    ?.get(1)
                    ?.let(::decodeHtmlEntities)
                    ?.replace(Regex("\\s+"), " ")
                    ?.trim()
                    .orEmpty()
            val title = (props["og:title"] ?: props["twitter:title"] ?: htmlTitle).trim().take(180)
            if (title.isEmpty()) return null
            val desc = (props["og:description"] ?: props["twitter:description"] ?: props["description"]).orEmpty().trim().take(280)
            val site = (props["og:site_name"] ?: descriptor.host).trim().take(60)
            val rawImage = (props["og:image"] ?: props["twitter:image"]).orEmpty().trim()
            val safeImage =
                rawImage
                    .takeIf { it.isNotEmpty() && RichEmbedUrlClassifier.isSafePublicHttpsUrl(it, allowLoopbackForTest) != null }
            return RichEmbedMetadata(
                provider = descriptor.provider,
                canonicalUrl = descriptor.canonicalUrl,
                title = title,
                description = desc,
                siteName = site,
                thumbnailUrl = safeImage,
            )
        }

        private fun decodeHtmlEntities(input: String): String =
            input
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ")
    }
}

// ---------------------------------------------------------------------------
// In-Transcript Audio & Video Playback Cards (No Auto-Play, Remember Position)
// ---------------------------------------------------------------------------

internal enum class TranscriptMediaKind {
    AUDIO,
    VIDEO,
}

@Immutable
internal data class TranscriptMediaItem(
    val id: String,
    val kind: TranscriptMediaKind,
    val title: String,
    val sourceUri: String,
    val mimeType: String,
    val durationMs: Long = 0L,
    val isRemote: Boolean = false,
    val autoPlay: Boolean = false,
)

@Immutable
internal data class RememberedMediaPlayback(
    val positionMs: Long,
    val speed: Float = 1.0f,
    val paused: Boolean = true,
)

/**
 * Bounded 24-entry process-memory playback state cache mirroring Desktop `transcript-video.tsx`.
 * Strictly scoped per `(accountKey, mediaId)` so remounts during streaming preserve position
 * and never leak playback history across accounts.
 */
internal class TranscriptPlaybackMemory(
    private val maxEntries: Int = TRANSCRIPT_PLAYBACK_MEMORY_LIMIT,
) {
    private val lock = Any()
    private val entries = LinkedHashMap<String, RememberedMediaPlayback>()
    private val speedByAccount = LinkedHashMap<String, Float>()

    fun preferredSpeed(accountKey: String): Float =
        synchronized(lock) { speedByAccount[accountKey.trim()] ?: 1.0f }

    fun setPreferredSpeed(
        accountKey: String,
        speed: Float,
    ): Float {
        val clamped = speed.coerceIn(0.5f, 2.5f)
        synchronized(lock) {
            speedByAccount[accountKey.trim()] = clamped
        }
        return clamped
    }

    fun rememberPosition(
        accountKey: String,
        mediaId: String,
        positionMs: Long,
        paused: Boolean = true,
        speed: Float = preferredSpeed(accountKey),
    ) {
        if (mediaId.isBlank() || positionMs < 0L) return
        val key = "${accountKey.trim()}|$mediaId"
        synchronized(lock) {
            entries.remove(key)
            entries[key] = RememberedMediaPlayback(positionMs, speed.coerceIn(0.5f, 2.5f), paused)
            while (entries.size > maxEntries) {
                val oldest = entries.keys.firstOrNull() ?: break
                entries.remove(oldest)
            }
        }
    }

    fun recall(
        accountKey: String,
        mediaId: String,
    ): RememberedMediaPlayback? =
        synchronized(lock) {
            entries["${accountKey.trim()}|$mediaId"]
        }

    fun clearAccount(accountKey: String) {
        val prefix = "${accountKey.trim()}|"
        synchronized(lock) {
            entries.keys.removeAll { it.startsWith(prefix) }
            speedByAccount.remove(accountKey.trim())
        }
    }
}

internal fun formatMediaClock(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return "%d:%02d".format(mins, secs)
}

internal val TRANSCRIPT_PLAYBACK_SPEEDS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

/**
 * In-transcript audio playback card. Never auto-plays; remembers position & speed across remounts.
 */
@Composable
internal fun TranscriptAudioCard(
    p: Palette,
    item: TranscriptMediaItem,
    accountKey: String,
    playbackMemory: TranscriptPlaybackMemory = remember { TranscriptPlaybackMemory() },
    consentStore: RichEmbedConsentStore? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val mediaKey = Triple(accountKey, item.id, item.sourceUri)
    val recalled = remember(mediaKey) { playbackMemory.recall(accountKey, item.id) }
    val privacyMode = consentStore?.modeFor(accountKey) ?: RichEmbedPrivacyMode.ASK
    val remoteBlockedByOff = item.isRemote && privacyMode == RichEmbedPrivacyMode.OFF
    val remoteUrlSafe =
        remember(item.isRemote, item.sourceUri) {
            !item.isRemote || RichEmbedUrlClassifier.isSafePublicHttpsUrl(item.sourceUri) != null
        }
    var consented by remember(mediaKey, privacyMode) {
        mutableStateOf(
            !item.isRemote ||
                consentStore?.isFetchPermitted(accountKey, RichEmbedProvider.GENERIC_WEB) == true,
        )
    }
    var prepared by remember(mediaKey) { mutableStateOf(false) }
    var preparing by remember(mediaKey) { mutableStateOf(false) }
    var playing by remember(mediaKey) { mutableStateOf(false) }
    var positionMs by remember(mediaKey) { mutableLongStateOf(recalled?.positionMs ?: 0L) }
    var durationMs by remember(mediaKey) { mutableLongStateOf(item.durationMs.coerceAtLeast(0L)) }
    var speed by remember(mediaKey) { mutableFloatStateOf(recalled?.speed ?: playbackMemory.preferredSpeed(accountKey)) }
    var errorMsg by remember(mediaKey) { mutableStateOf<String?>(null) }
    var player by remember(mediaKey) { mutableStateOf<MediaPlayer?>(null) }

    DisposableEffect(mediaKey) {
        onDispose {
            playbackMemory.rememberPosition(accountKey, item.id, positionMs, paused = true, speed = speed)
            runCatching { player?.release() }
            player = null
            prepared = false
            preparing = false
            playing = false
        }
    }

    LaunchedEffect(mediaKey, playing, player) {
        while (playing) {
            val mp = player
            if (mp != null && prepared && runCatching { mp.isPlaying }.getOrDefault(false)) {
                positionMs = runCatching { mp.currentPosition.toLong() }.getOrDefault(positionMs)
                playbackMemory.rememberPosition(accountKey, item.id, positionMs, paused = false, speed = speed)
            }
            delay(250L)
        }
    }

    fun togglePlay() {
        if (remoteBlockedByOff) {
            errorMsg = "外链媒体预览已关闭"
            return
        }
        if (!remoteUrlSafe) {
            errorMsg = "音频地址不符合安全边界"
            return
        }
        errorMsg = null
        val existing = player
        if (existing != null) {
            if (preparing || !prepared) return
            if (playing) {
                runCatching { existing.pause() }
                playing = false
                playbackMemory.rememberPosition(accountKey, item.id, positionMs, paused = true, speed = speed)
            } else {
                runCatching {
                    existing.playbackParams = existing.playbackParams.setSpeed(speed)
                    existing.start()
                    playing = true
                }.onFailure { errorMsg = "音频播放失败" }
            }
            return
        }
        preparing = true
        runCatching {
            val mp =
                MediaPlayer().apply {
                    setDataSource(context, Uri.parse(item.sourceUri))
                    setOnPreparedListener { ready ->
                        preparing = false
                        prepared = true
                        durationMs = ready.duration.toLong().coerceAtLeast(durationMs)
                        if (positionMs > 0L && positionMs < durationMs) {
                            ready.seekTo(positionMs.toInt())
                        }
                        runCatching { ready.playbackParams = ready.playbackParams.setSpeed(speed) }
                        ready.start()
                        playing = true
                    }
                    setOnCompletionListener {
                        playing = false
                        positionMs = 0L
                        playbackMemory.rememberPosition(accountKey, item.id, 0L, paused = true, speed = speed)
                    }
                    setOnErrorListener { _, _, _ ->
                        preparing = false
                        prepared = false
                        playing = false
                        errorMsg = "无法加载该音频"
                        true
                    }
                    prepareAsync()
                }
            player = mp
        }.onFailure {
            preparing = false
            prepared = false
            errorMsg = "无法打开音频源"
        }
    }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(p.surface)
                .border(1.dp, p.line, RoundedCornerShape(16.dp))
                .padding(12.dp)
                .testTag("transcript-audio-card"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(if (remoteBlockedByOff || !remoteUrlSafe) p.chip else p.accent)
                        .clickable(enabled = !remoteBlockedByOff && remoteUrlSafe) {
                            if (!consented) {
                                consented = true
                            }
                            togglePlay()
                        },
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    name = if (playing) AppIconName.Stop else AppIconName.Play,
                    size = 18.dp,
                    tint = if (remoteBlockedByOff || !remoteUrlSafe) p.ink2 else p.accentInk,
                    contentDescription = if (playing) "暂停音频" else "播放音频",
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = item.title.ifBlank { "语音 / 音频" },
                    color = p.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text =
                        errorMsg
                            ?: when {
                                remoteBlockedByOff -> "外链媒体预览已关闭"
                                !remoteUrlSafe -> "音频地址不符合安全边界"
                                preparing -> "正在加载音频…"
                                !consented -> "远端音频 · 点击播放后才加载"
                                else -> "${formatMediaClock(positionMs)} / ${formatMediaClock(durationMs)}"
                            },
                    color = if (errorMsg != null || !remoteUrlSafe) p.danger else p.ink2,
                    fontSize = 11.sp,
                )
            }
            Box(
                modifier =
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(p.chip)
                        .clickable {
                            val idx = TRANSCRIPT_PLAYBACK_SPEEDS.indexOfFirst { kotlin.math.abs(it - speed) < 0.05f }
                            val next = TRANSCRIPT_PLAYBACK_SPEEDS[(idx + 1) % TRANSCRIPT_PLAYBACK_SPEEDS.size]
                            speed = playbackMemory.setPreferredSpeed(accountKey, next)
                            player?.let { mp ->
                                runCatching {
                                    if (prepared && playing) mp.playbackParams = mp.playbackParams.setSpeed(speed)
                                }
                            }
                        }.padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text("${speed}x", color = p.ink, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (durationMs > 0L) {
            Slider(
                value = positionMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                onValueChange = { target ->
                    positionMs = target.toLong()
                    if (prepared) {
                        player?.let { runCatching { it.seekTo(positionMs.toInt()) } }
                    }
                },
                valueRange = 0f..durationMs.toFloat().coerceAtLeast(1f),
                colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent, inactiveTrackColor = p.line),
                modifier = Modifier.fillMaxWidth().height(24.dp),
            )
        }
    }
}

/**
 * In-transcript video playback card. Never auto-plays or preloads remote media until user taps play.
 */
@Composable
internal fun TranscriptVideoCard(
    p: Palette,
    item: TranscriptMediaItem,
    accountKey: String,
    playbackMemory: TranscriptPlaybackMemory = remember { TranscriptPlaybackMemory() },
    consentStore: RichEmbedConsentStore? = null,
    modifier: Modifier = Modifier,
) {
    val mediaKey = Triple(accountKey, item.id, item.sourceUri)
    val recalled = remember(mediaKey) { playbackMemory.recall(accountKey, item.id) }
    val privacyMode = consentStore?.modeFor(accountKey) ?: RichEmbedPrivacyMode.ASK
    val remoteBlockedByOff = item.isRemote && privacyMode == RichEmbedPrivacyMode.OFF
    val remoteUrlSafe =
        remember(item.isRemote, item.sourceUri) {
            !item.isRemote || RichEmbedUrlClassifier.isSafePublicHttpsUrl(item.sourceUri) != null
        }
    var activated by remember(mediaKey, privacyMode) { mutableStateOf(false) }
    var lastPosMs by remember(mediaKey) { mutableLongStateOf(recalled?.positionMs ?: 0L) }

    DisposableEffect(mediaKey) {
        onDispose {
            if (lastPosMs > 0L) {
                playbackMemory.rememberPosition(accountKey, item.id, lastPosMs, paused = true)
            }
        }
    }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(p.surface)
                .border(1.dp, p.line, RoundedCornerShape(16.dp))
                .testTag("transcript-video-card"),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .background(p.chip),
            contentAlignment = Alignment.Center,
        ) {
            if (!activated || remoteBlockedByOff || !remoteUrlSafe) {
                val canActivate = !remoteBlockedByOff && remoteUrlSafe
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .clickable(enabled = canActivate) { activated = true }
                            .padding(16.dp),
                ) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Box(
                            modifier = Modifier.size(52.dp).clip(CircleShape).background(if (canActivate) p.accent else p.line),
                            contentAlignment = Alignment.Center,
                        ) {
                            AppIcon(
                                AppIconName.Play,
                                size = 24.dp,
                                tint = if (canActivate) p.accentInk else p.ink2,
                                contentDescription = "播放视频",
                            )
                        }
                    }
                    Text(
                        text = item.title.ifBlank { "视频片段" },
                        color = p.ink,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text =
                            when {
                                remoteBlockedByOff -> "外链媒体预览已关闭"
                                !remoteUrlSafe -> "视频地址不符合安全边界"
                                lastPosMs > 0L -> "继续从 ${formatMediaClock(lastPosMs)} 播放"
                                else -> "点按加载并播放（默认不自动播放）"
                            },
                        color = if (!remoteUrlSafe) p.danger else p.ink2,
                        fontSize = 11.sp,
                    )
                }
            } else {
                key(mediaKey) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                val controller = MediaController(ctx)
                                controller.setAnchorView(this)
                                setMediaController(controller)
                                setVideoURI(Uri.parse(item.sourceUri))
                                setOnPreparedListener { mp ->
                                    if (lastPosMs > 0L) mp.seekTo(lastPosMs.toInt())
                                    start()
                                }
                            }
                        },
                        onRelease = { view ->
                            lastPosMs = runCatching { view.currentPosition.toLong() }.getOrDefault(lastPosMs)
                            playbackMemory.rememberPosition(accountKey, item.id, lastPosMs, paused = true)
                            runCatching { view.stopPlayback() }
                        },
                    )
                }
            }
        }
    }
}

/**
 * Privacy-gated rich URL preview card (YouTube / Vimeo / X / Spotify / Maps / OpenGraph).
 * Renders a zero-network facade until user consents ("本次加载" or "始终允许"), or a plain link in `OFF` mode.
 */
@Composable
internal fun RichUrlEmbedCard(
    p: Palette,
    descriptor: RichUrlEmbedDescriptor,
    accountKey: String,
    consentStore: RichEmbedConsentStore,
    metadataClient: RichEmbedMetadataClient,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val mode = consentStore.modeFor(accountKey)
    if (mode == RichEmbedPrivacyMode.OFF) {
        Text(
            text = descriptor.canonicalUrl,
            color = p.accent,
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier.clickable { onOpenUrl(descriptor.canonicalUrl) }.padding(vertical = 4.dp),
        )
        return
    }

    var oneShotAllowed by remember(accountKey, descriptor.canonicalUrl) { mutableStateOf(false) }
    var loading by remember(accountKey, descriptor.canonicalUrl) { mutableStateOf(false) }
    var result by remember(accountKey, descriptor.canonicalUrl) { mutableStateOf<RichEmbedFetchResult?>(null) }
    val permitted = consentStore.isFetchPermitted(accountKey, descriptor.provider, oneShotAllowed)

    LaunchedEffect(accountKey, permitted, descriptor.canonicalUrl) {
        if (!permitted) {
            loading = false
            result = null
            return@LaunchedEffect
        }
        if (result !is RichEmbedFetchResult.Loaded) {
            loading = true
            try {
                result = metadataClient.fetchMetadata(accountKey, descriptor, explicitOneShotConsent = oneShotAllowed)
            } finally {
                loading = false
            }
        }
    }

    Column(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(p.surface)
                .border(1.dp, p.line, RoundedCornerShape(16.dp))
                .padding(12.dp)
                .testTag("rich-embed-card-${descriptor.provider.id}"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppIcon(AppIconName.Browser, size = 16.dp, tint = p.accent)
            Text(
                text = descriptor.provider.displayName,
                color = p.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (descriptor.subKind.isNotBlank()) {
                Text(descriptor.subKind, color = p.ink2, fontSize = 11.sp)
            }
            Text(
                text = descriptor.host,
                color = p.ink2,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        if (loading) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(2.dp),
                color = p.accent,
                trackColor = p.line,
            )
        }

        val activeResult = if (permitted) result else null
        when (activeResult) {
            is RichEmbedFetchResult.Loaded -> {
                Text(
                    text = activeResult.metadata.title,
                    color = p.ink,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (activeResult.metadata.authorName.isNotBlank()) {
                    Text(activeResult.metadata.authorName, color = p.ink2, fontSize = 12.sp, maxLines = 1)
                }
                if (activeResult.metadata.description.isNotBlank()) {
                    Text(
                        text = activeResult.metadata.description,
                        color = p.ink2,
                        fontSize = 12.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    EmbedActionPill("打开链接", p, primary = true) { onOpenUrl(descriptor.canonicalUrl) }
                }
            }
            else -> {
                Text(
                    text = descriptor.canonicalUrl,
                    color = p.ink,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (activeResult is RichEmbedFetchResult.Failed) {
                    Text(activeResult.message, color = p.danger, fontSize = 11.sp)
                } else if (!permitted) {
                    Text("默认不主动拉取第三方元数据以保护隐私", color = p.ink2, fontSize = 11.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!permitted) {
                        EmbedActionPill("本次加载", p, primary = true) {
                            oneShotAllowed = true
                        }
                        EmbedActionPill("始终允许 ${descriptor.provider.displayName}", p, primary = false) {
                            consentStore.allowProvider(accountKey, descriptor.provider)
                        }
                    }
                    EmbedActionPill("打开", p, primary = false) { onOpenUrl(descriptor.canonicalUrl) }
                }
            }
        }
    }
}

@Composable
private fun EmbedActionPill(
    label: String,
    p: Palette,
    primary: Boolean,
    onClick: () -> Unit,
) {
    Box(
        modifier =
            Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(if (primary) p.accentSoft else p.chip)
                .border(1.dp, if (primary) p.accent else p.line, RoundedCornerShape(14.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            color = if (primary) p.accent else p.ink,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}
