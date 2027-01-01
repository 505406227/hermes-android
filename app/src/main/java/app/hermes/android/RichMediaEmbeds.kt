package app.hermes.android

import android.content.res.Resources
import android.media.MediaPlayer
import android.net.Uri
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
) {
    // A map entry can resolve to different publishers. Consent for one site cannot cover another.
    val site: String?
        get() =
            if (provider == RichEmbedProvider.MAPS || provider == RichEmbedProvider.GENERIC_WEB) {
                canonicalUrl.toHttpUrlOrNull()?.let { if (it.port == 443) it.host else "${it.host}:${it.port}" }
            } else {
                null
            }
    val consentLabel: String get() = site ?: provider.displayName

    override fun toString() = "RichUrlEmbedDescriptor($provider)"
}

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
    private val changes = mutableStateMapOf<String, Long>()
    private val providerChanges = mutableStateMapOf<Pair<String, RichEmbedProvider>, Long>()
    private val siteChanges = mutableStateMapOf<Pair<String, String>, Long>()
    private val sites = mutableStateMapOf<Pair<String, String>, Boolean>()

    internal fun revision(
        accountKey: String,
        descriptor: RichUrlEmbedDescriptor,
    ): Long {
        val account = accountKey.trim()
        return revision(account) + (providerChanges[account to descriptor.provider] ?: 0L) +
            (descriptor.site?.let { siteChanges[account to it] } ?: 0L)
    }

    fun allowPreview(
        accountKey: String,
        descriptor: RichUrlEmbedDescriptor,
    ) {
        val site = descriptor.site
        if (site == null) allowProvider(accountKey, descriptor.provider) else sites[accountKey.trim() to site] = true
    }

    fun revokePreview(
        accountKey: String,
        descriptor: RichUrlEmbedDescriptor,
    ) {
        val site = descriptor.site
        if (site == null) return revokeProvider(accountKey, descriptor.provider)
        val key = accountKey.trim() to site
        sites.remove(key)
        siteChanges[key] = (siteChanges[key] ?: 0L) + 1
    }

    fun canPreview(
        accountKey: String,
        descriptor: RichUrlEmbedDescriptor,
        once: Boolean = false,
    ): Boolean =
        isFetchPermitted(accountKey, descriptor.provider, once) ||
            (modeFor(accountKey) == RichEmbedPrivacyMode.ASK && descriptor.site?.let { sites[accountKey.trim() to it] } == true)

    internal fun revision(accountKey: String): Long = changes[accountKey.trim()] ?: 0L

    private fun invalidate(accountKey: String) {
        changes[accountKey.trim()] = revision(accountKey) + 1L
    }

    fun modeFor(accountKey: String): RichEmbedPrivacyMode = modeByAccount[accountKey.trim()] ?: defaultMode

    fun setMode(
        accountKey: String,
        mode: RichEmbedPrivacyMode,
    ) {
        if (modeFor(accountKey) != mode) invalidate(accountKey)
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
        val key = acct to provider
        providerChanges[key] = (providerChanges[key] ?: 0L) + 1
        val updated = allowedByAccount[acct].orEmpty() - provider
        if (updated.isEmpty()) allowedByAccount.remove(acct) else allowedByAccount[acct] = updated
    }

    fun clearAllowed(accountKey: String) {
        invalidate(accountKey)
        allowedByAccount.remove(accountKey.trim())
        sites.keys.filter { it.first == accountKey.trim() }.forEach { sites.remove(it) }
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
        if (host == "youtu.be" ||
            host == "youtube.com" ||
            host == "www.youtube.com" ||
            host == "m.youtube.com" ||
            host == "music.youtube.com"
        ) {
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

    private fun encodeParam(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8.name())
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
    private val services: ServiceAvailability = ServiceAvailability(),
    private val resources: (() -> Resources)? = null,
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
            .cookieJar(okhttp3.CookieJar.NO_COOKIES)
            .authenticator(okhttp3.Authenticator.NONE)
            .proxyAuthenticator(okhttp3.Authenticator.NONE)
            .proxy(java.net.Proxy.NO_PROXY)
            .retryOnConnectionFailure(false)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()

    /** Called by the playback button only. The platform decoder receives a byte source with no URL. */
    fun playback(
        item: TranscriptMediaItem,
        accountKey: String,
        revision: Long,
        profile: String,
        grant: PhoneProfileAccess,
    ): TranscriptStream {
        require(item.isRemote)
        val url = requireNotNull(RichEmbedUrlClassifier.isSafePublicHttpsUrl(item.sourceUri, allowLoopbackForTest))

        fun authorized() =
            grant.current &&
                consentStore.revision(accountKey) == revision &&
                consentStore.modeFor(accountKey) != RichEmbedPrivacyMode.OFF
        check(authorized())
        val target =
            ServiceTarget
                .phone(
                    ServiceId.MEDIA_REMOTE,
                    ServiceAction.STREAM,
                    ServiceScope.of(mediaReference(item.sourceUri)),
                ).copy(profile = ServiceScope.of(profile))
        services.requireRead(target, manual = true)
        val client =
            http
                .newBuilder()
                .callTimeout(0, TimeUnit.SECONDS)
                .build()
                .observing(services, target)
        return TranscriptStream(url, client, services, target, ::authorized)
    }

    // An account-level site permission survives changing chats. The fetched content belongs to
    // the uninterrupted Bot grant that supplied the link, even if a new Bot has the same name.
    private data class Key(
        val account: String,
        val provider: RichEmbedProvider,
        val site: String?,
        val opaque: String,
        val revision: Long,
        val grant: PhoneProfileAccess?,
    )

    private class Preview(
        val target: ServiceTarget,
        var metadata: RichEmbedMetadata? = null,
        var activeReaders: Int = 0,
    )

    private val cacheLock = Any()
    private val cache = LinkedHashMap<Key, Preview>()

    private fun pruneIdleEntriesLocked(): List<ServiceTarget> {
        if (cache.size <= MAX_PREVIEW_CACHE_ENTRIES) return emptyList()
        val removed = mutableListOf<ServiceTarget>()
        val delayedIdle = mutableListOf<Key>()
        val iterator = cache.entries.iterator()
        while (cache.size > MAX_PREVIEW_CACHE_ENTRIES && iterator.hasNext()) {
            val item = iterator.next()
            if (item.value.activeReaders == 0) {
                if (services.isServerDelayed(item.value.target)) {
                    delayedIdle.add(item.key)
                } else {
                    removed.add(item.value.target)
                    iterator.remove()
                }
            }
        }
        for (key in delayedIdle) {
            if (cache.size <= MAX_PREVIEW_CACHE_ENTRIES) break
            cache.remove(key)?.let { removed.add(it.target) }
        }
        return removed
    }

    private fun previewTarget(descriptor: RichUrlEmbedDescriptor): ServiceTarget {
        val service =
            when (descriptor.provider) {
                RichEmbedProvider.YOUTUBE -> ServiceId.MEDIA_OEMBED_YOUTUBE
                RichEmbedProvider.VIMEO -> ServiceId.MEDIA_OEMBED_VIMEO
                RichEmbedProvider.X_TWITTER -> ServiceId.MEDIA_OEMBED_TWITTER
                RichEmbedProvider.SPOTIFY -> ServiceId.MEDIA_OEMBED_SPOTIFY
                RichEmbedProvider.GENERIC_WEB -> ServiceId.MEDIA_OEMBED_GENERIC
                RichEmbedProvider.MAPS ->
                    when (descriptor.host) {
                        "maps.apple.com" -> ServiceId.MEDIA_MAPS_APPLE
                        "openstreetmap.org", "www.openstreetmap.org" -> ServiceId.MEDIA_MAPS_OSM
                        else -> ServiceId.MEDIA_MAPS_GOOGLE
                    }
            }
        // No canonical URL, map query or account identifier enters the availability registry.
        return ServiceTarget.phone(
            service,
            ServiceAction.GET,
            ServiceScope.of(
                java.util.UUID
                    .randomUUID()
                    .toString(),
            ),
        )
    }

    suspend fun fetchMetadata(
        accountKey: String,
        descriptor: RichUrlEmbedDescriptor,
        explicitOneShotConsent: Boolean = false,
        overrideEndpointUrl: String? = null,
        manual: Boolean = explicitOneShotConsent,
        grant: PhoneProfileAccess? = null,
    ): RichEmbedFetchResult {
        if (grant?.current == false) return RichEmbedFetchResult.Blocked("此 Bot 的访问权限已变化。")
        if (!consentStore.canPreview(accountKey, descriptor, explicitOneShotConsent)) {
            return if (consentStore.modeFor(accountKey) == RichEmbedPrivacyMode.OFF) {
                RichEmbedFetchResult.Blocked("外链预览已关闭")
            } else {
                RichEmbedFetchResult.ConsentRequired(descriptor)
            }
        }
        val cacheKey =
            Key(
                accountKey.trim(),
                descriptor.provider,
                descriptor.site,
                mediaReference(descriptor.canonicalUrl),
                consentStore.revision(accountKey, descriptor),
                grant,
            )
        val targetUrl = overrideEndpointUrl ?: descriptor.oEmbedEndpoint ?: descriptor.canonicalUrl
        val safeUrl =
            RichEmbedUrlClassifier.isSafePublicHttpsUrl(targetUrl, allowLoopbackForTest = allowLoopbackForTest)
                ?: return RichEmbedFetchResult.Blocked("预览地址不符合安全边界")

        val (entry, evictedOnInsert) =
            synchronized(cacheLock) {
                val resolved = cache.getOrPut(cacheKey) { Preview(previewTarget(descriptor)) }
                resolved.activeReaders++
                resolved to pruneIdleEntriesLocked()
            }
        evictedOnInsert.forEach { services.forget(it) }

        fun allowed(): Boolean =
            grant?.current != false &&
                consentStore.revision(accountKey, descriptor) == cacheKey.revision &&
                consentStore.canPreview(accountKey, descriptor, explicitOneShotConsent) &&
                synchronized(cacheLock) { cache[cacheKey] === entry }

        return try {
            val cached = synchronized(cacheLock) { entry.metadata }
            val decision = services.decision(listOf(entry.target), hasCache = cached != null)
            if (cached != null && allowed() && (decision.useCache || decision.status == ServiceStatus.AVAILABLE)) {
                return RichEmbedFetchResult.Loaded(cached)
            }
            val epoch = services.epochFor(entry.target)
            services.checks.preview(entry.target, manual) {
                if (!allowed()) return@preview RichEmbedFetchResult.Blocked("预览授权已更改。")
                val request =
                    Request
                        .Builder()
                        .url(safeUrl)
                        .header("Accept", "application/json, text/html;q=0.9")
                        .header("User-Agent", "HermesAndroid/1.0")
                        .header("Cache-Control", "no-store")
                        .get()
                        .build()
                http.observing(services, entry.target).newCall(request).consumeRead { response ->
                    if (response.isRedirect) {
                        return@consumeRead RichEmbedFetchResult.Blocked("网站要求跳转。可自行打开链接。")
                    }
                    if (!response.isSuccessful) {
                        val issue = httpIssue(response.code)
                        val message = resources?.invoke()?.let { connectionProblem(it, issue) } ?: issue.name
                        return@consumeRead RichEmbedFetchResult.Failed(message)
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
                    when {
                        !allowed() -> RichEmbedFetchResult.Blocked("预览授权已更改。")
                        epoch != services.epochFor(entry.target) -> RichEmbedFetchResult.Failed("网络已变化。请重试。")
                        parsed == null -> RichEmbedFetchResult.Failed("没有预览。可自行打开链接。")
                        else -> {
                            synchronized(cacheLock) { entry.metadata = parsed }
                            RichEmbedFetchResult.Loaded(parsed)
                        }
                    }
                }
            }
        } catch (deferred: ServiceReadDeferred) {
            RichEmbedFetchResult.Failed(
                resources?.invoke()?.let { deferred.localizedMessage(it) } ?: deferred.message.orEmpty(),
            )
        } catch (error: IOException) {
            val issue = transportIssue(error)
            val message =
                resources?.invoke()?.let { connectionProblem(it, issue) }
                    ?: issue?.name
                    ?: ServiceIssue.CONNECTION.name
            RichEmbedFetchResult.Failed(message)
        } finally {
            val evictedOnRelease =
                synchronized(cacheLock) {
                    entry.activeReaders = (entry.activeReaders - 1).coerceAtLeast(0)
                    pruneIdleEntriesLocked()
                }
            evictedOnRelease.forEach { services.forget(it) }
        }
    }

    fun clearGrantCache(grant: PhoneProfileAccess) {
        val removed =
            synchronized(cacheLock) {
                val expired = cache.filterKeys { it.grant === grant }
                cache.keys.removeAll(expired.keys)
                expired.values
            }
        removed.forEach { services.forget(it.target) }
    }

    fun clearAccountCache(
        accountKey: String,
        descriptor: RichUrlEmbedDescriptor? = null,
    ) {
        val removed =
            synchronized(cacheLock) {
                val entries =
                    cache.filterKeys {
                        it.account == accountKey.trim() &&
                            (descriptor == null || (it.provider == descriptor.provider && it.site == descriptor.site))
                    }
                cache.keys.removeAll(entries.keys)
                entries.values
            }
        removed.forEach { services.forget(it.target) }
    }

    companion object {
        private const val MAX_PREVIEW_CACHE_ENTRIES = 64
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
) {
    override fun toString() = "TranscriptMediaItem($kind)"
}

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

    fun preferredSpeed(accountKey: String): Float = synchronized(lock) { speedByAccount[accountKey.trim()] ?: 1.0f }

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

internal fun nextTranscriptSpeed(speed: Float): Float {
    val index = TRANSCRIPT_PLAYBACK_SPEEDS.indexOfFirst { kotlin.math.abs(it - speed) < 0.05f }
    return TRANSCRIPT_PLAYBACK_SPEEDS[(index + 1) % TRANSCRIPT_PLAYBACK_SPEEDS.size]
}

internal sealed interface TranscriptSpeedResult {
    data class Pending(
        val selected: Float,
    ) : TranscriptSpeedResult

    data class Applied(
        val speed: Float,
    ) : TranscriptSpeedResult

    data class Unsupported(
        val measured: Float?,
    ) : TranscriptSpeedResult
}

/** Android may start a prepared/paused player when given a positive speed. Never set it before Play. */
internal fun confirmTranscriptSpeed(
    requested: Float,
    playing: Boolean,
    set: (Float) -> Unit,
    read: () -> Float,
): TranscriptSpeedResult {
    require(requested.isFinite() && requested in 0.5f..2.5f)
    if (!playing) return TranscriptSpeedResult.Pending(requested)

    fun measure() =
        try {
            read().takeIf { it.isFinite() && it > 0f }
        } catch (_: RuntimeException) {
            null
        }
    val actual = measure()
    if (actual != null && kotlin.math.abs(actual - requested) <= 0.001f) return TranscriptSpeedResult.Applied(actual)
    try {
        set(requested)
    } catch (_: RuntimeException) {
        return TranscriptSpeedResult.Unsupported(measure())
    }
    val after = measure()
    return if (after != null && kotlin.math.abs(after - requested) <= 0.001f) {
        TranscriptSpeedResult.Applied(after)
    } else {
        TranscriptSpeedResult.Unsupported(after)
    }
}

/** A decoder receives bytes, never an external URL. No media request starts on composition. */
@Composable
internal fun TranscriptMediaCard(
    p: Palette,
    item: TranscriptMediaItem,
    accountKey: String,
    playbackMemory: TranscriptPlaybackMemory,
    consentStore: RichEmbedConsentStore,
    metadataClient: RichEmbedMetadataClient,
    profile: String,
    grant: PhoneProfileAccess,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val revision = consentStore.revision(accountKey)
    val mediaKey = Triple(accountKey, item.id, revision)
    val video = item.kind == TranscriptMediaKind.VIDEO
    val recalled = remember(mediaKey) { playbackMemory.recall(accountKey, item.id) }
    val blocked = item.isRemote && consentStore.modeFor(accountKey) == RichEmbedPrivacyMode.OFF
    val route = rememberDeviceNetwork()
    var preparing by remember(mediaKey) { mutableStateOf(false) }
    var playing by remember(mediaKey) { mutableStateOf(false) }
    var positionMs by remember(mediaKey) { mutableLongStateOf(recalled?.positionMs ?: 0L) }
    var durationMs by remember(mediaKey) { mutableLongStateOf(item.durationMs.coerceAtLeast(0L)) }
    var speed by remember(mediaKey) { mutableFloatStateOf(recalled?.speed ?: playbackMemory.preferredSpeed(accountKey)) }
    var speedCursor by remember(mediaKey) { mutableFloatStateOf(speed) }
    var speedChoice by remember(mediaKey) { mutableStateOf<Float?>(null) }
    var speedNotice by remember(mediaKey) { mutableStateOf<String?>(null) }
    var speedKnown by remember(mediaKey) { mutableStateOf(true) }
    var scrubbing by remember(mediaKey) { mutableStateOf(false) }
    var error by remember(mediaKey) { mutableStateOf<String?>(null) }
    var player by remember(mediaKey) { mutableStateOf<MediaPlayer?>(null) }
    var stream by remember(mediaKey) { mutableStateOf<TranscriptStream?>(null) }
    var aspect by remember(mediaKey) { mutableFloatStateOf(16f / 9f) }
    var playbackSurface by remember(mediaKey) { mutableStateOf<SurfaceHolder?>(null) }

    fun stop() {
        val old = player
        player = null
        val source = stream
        stream = null
        source?.close()
        runCatching { old?.release() }
        preparing = false
        playing = false
        playbackMemory.rememberPosition(accountKey, item.id, positionMs, paused = true, speed = speed)
    }

    fun current(): Boolean =
        grant.current &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
            revision == consentStore.revision(accountKey) &&
            !blocked

    DisposableEffect(mediaKey, grant, lifecycle) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) stop()
            }
        lifecycle.addObserver(observer)
        val revoke = grant.onRevoked { scope.launch { stop() } }
        onDispose {
            revoke.dispose()
            lifecycle.removeObserver(observer)
            stop()
        }
    }

    LaunchedEffect(route.epoch) {
        if (item.isRemote && stream?.routeChanged() == true) {
            stop()
            error = "网络已变化。点按继续播放。"
        }
    }

    LaunchedEffect(mediaKey, playing, player) {
        while (playing) {
            val mp = player ?: break
            if (!scrubbing) positionMs = runCatching { mp.currentPosition.toLong() }.getOrDefault(positionMs)
            playbackMemory.rememberPosition(accountKey, item.id, positionMs, paused = false, speed = speed)
            delay(250L)
        }
    }

    fun failed() {
        val issue = stream?.issue
        stop()
        error =
            when (issue) {
                ServiceIssue.INVALID_RESPONSE -> "无法读取此媒体。请检查格式或链接。"
                null -> "无法播放。请检查媒体格式或重试。"
                else -> connectionProblem(resources, issue)
            }
    }

    fun applySpeed(
        requested: Float,
        rememberChoice: Boolean,
    ) {
        if (!current()) return
        val mp = player
        val result =
            confirmTranscriptSpeed(
                requested,
                playing && mp != null && runCatching { mp.isPlaying }.getOrDefault(false),
                set = { value -> if (mp != null && player === mp && current()) mp.playbackParams = mp.playbackParams.setSpeed(value) },
                read = { requireNotNull(mp).playbackParams.speed },
            )
        if (!current() || mp !== player) return
        speedChoice = null
        speedNotice = null
        when (result) {
            is TranscriptSpeedResult.Applied -> {
                speedKnown = true
                speed = result.speed
                if (rememberChoice) playbackMemory.setPreferredSpeed(accountKey, speed)
            }
            is TranscriptSpeedResult.Unsupported -> {
                speedKnown = result.measured != null
                result.measured?.let { speed = it }
                speedNotice = if (speedKnown) "不支持 $requested 倍速。当前为 $speed 倍速。" else "无法确认播放速度。"
            }
            is TranscriptSpeedResult.Pending -> {
                speedChoice = result.selected
                speedNotice = "下次播放时尝试 $requested 倍速。"
            }
        }
    }

    fun start(mp: MediaPlayer) {
        if (player !== mp || !current()) return
        runCatching {
            mp.start()
            playing = true
            applySpeed(speedChoice ?: speed, rememberChoice = speedChoice != null)
        }.onFailure { failed() }
    }

    fun toggle() {
        if (!current()) return
        error = null
        if (preparing) {
            stop()
            return
        }
        val old = player
        if (old != null) {
            if (!playing) {
                start(old)
            } else {
                runCatching { old.pause() }
                    .onSuccess {
                        playing = false
                        playbackMemory.rememberPosition(accountKey, item.id, positionMs, paused = true, speed = speed)
                    }.onFailure { failed() }
            }
            return
        }
        preparing = true
        scope.launch {
            var owned: MediaPlayer? = null
            try {
                if (!current()) {
                    stop()
                    return@launch
                }
                val mp = MediaPlayer()
                player = mp
                owned = mp
                if (item.isRemote) {
                    val source = metadataClient.playback(item, accountKey, revision, profile, grant)
                    stream = source
                    withContext(Dispatchers.IO) { source.prepare() }
                    if (player !== mp) return@launch
                    if (!current() || source.routeChanged()) {
                        stop()
                        return@launch
                    }
                    mp.setDataSource(TranscriptDataSource(source))
                } else {
                    val uri = Uri.parse(item.sourceUri)
                    require(uri.scheme in setOf("content", "file", "android.resource"))
                    mp.setDataSource(context, uri)
                }
                if (video) {
                    mp.setDisplay(playbackSurface)
                    mp.setOnVideoSizeChangedListener { source, width, height ->
                        if (player === source && width > 0 && height > 0) aspect = width.toFloat() / height
                    }
                }
                mp.setOnPreparedListener { ready ->
                    if (ready !== player) return@setOnPreparedListener
                    if (!current()) {
                        stop()
                        return@setOnPreparedListener
                    }
                    preparing = false
                    durationMs = ready.duration.toLong().coerceAtLeast(durationMs)
                    if (positionMs in 1 until durationMs) {
                        try {
                            ready.seekTo(positionMs, MediaPlayer.SEEK_CLOSEST_SYNC)
                        } catch (_: RuntimeException) {
                            positionMs = 0L
                            error = "无法恢复进度。已从头播放。"
                        }
                    }
                    start(ready)
                }
                mp.setOnCompletionListener { done ->
                    if (player === done) {
                        positionMs = 0L
                        stop()
                    }
                }
                mp.setOnErrorListener { source, _, _ ->
                    if (player === source) failed()
                    true
                }
                mp.prepareAsync()
            } catch (cancelled: CancellationException) {
                if (player === owned) stop()
                throw cancelled
            } catch (deferred: ServiceReadDeferred) {
                if (player === owned) {
                    stop()
                    error = deferred.localizedMessage(resources)
                }
            } catch (_: Exception) {
                if (player === owned) failed()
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
                .testTag(if (video) "transcript-video-card" else "transcript-audio-card"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (video && player != null) {
            AndroidView(
                modifier = Modifier.fillMaxWidth().aspectRatio(aspect).background(p.chip),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        this.holder.addCallback(
                            object : SurfaceHolder.Callback {
                                override fun surfaceCreated(value: SurfaceHolder) {
                                    playbackSurface = value
                                    runCatching { player?.setDisplay(value) }
                                }

                                override fun surfaceChanged(
                                    value: SurfaceHolder,
                                    format: Int,
                                    width: Int,
                                    height: Int,
                                ) = Unit

                                override fun surfaceDestroyed(value: SurfaceHolder) {
                                    if (playbackSurface === value) {
                                        playbackSurface = null
                                        runCatching { player?.setDisplay(null) }
                                    }
                                }
                            },
                        )
                    }
                },
            )
        }
        val label = if (video) "视频" else "音频"
        val action =
            when {
                preparing -> "取消加载"
                playing -> "暂停$label"
                else -> "播放$label"
            }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier =
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(if (blocked) p.chip else p.accent)
                        .clickable(enabled = !blocked, onClickLabel = action) { toggle() },
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    name = if (playing || preparing) AppIconName.Stop else AppIconName.Play,
                    size = 18.dp,
                    tint = if (blocked) p.ink2 else p.accentInk,
                    contentDescription = action,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(item.title.ifBlank { label }, color = p.ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text(
                    text =
                        when {
                            blocked -> "外链媒体预览已关闭"
                            error != null -> error.orEmpty()
                            preparing -> "正在加载$label…"
                            player == null && item.isRemote -> "点按播放后从该网站加载$label"
                            else -> formatMediaClock(positionMs) + " / " + formatMediaClock(durationMs)
                        },
                    color = if (error != null) p.danger else p.ink2,
                    fontSize = 12.sp,
                )
            }
            val shownSpeed =
                when {
                    speedChoice != null -> "$speedChoice×"
                    speedKnown -> "$speed×"
                    else -> "倍速"
                }
            TextButton(
                enabled = !blocked,
                modifier = Modifier.semantics { contentDescription = "切换播放速度，$shownSpeed" },
                onClick = {
                    speedCursor = nextTranscriptSpeed(speedCursor)
                    applySpeed(speedCursor, rememberChoice = true)
                },
            ) { Text(shownSpeed, color = p.ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
        }
        speedNotice?.let { notice ->
            Text(
                notice,
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = p.ink2,
                fontSize = 13.sp,
            )
        }
        if (durationMs > 0L) {
            Slider(
                value = positionMs.toFloat().coerceIn(0f, durationMs.toFloat()),
                onValueChange = {
                    scrubbing = true
                    positionMs = it.toLong()
                },
                onValueChangeFinished = {
                    scrubbing = false
                    if (current() && !preparing) {
                        player?.let { mp ->
                            try {
                                mp.seekTo(positionMs, MediaPlayer.SEEK_CLOSEST_SYNC)
                            } catch (_: RuntimeException) {
                                positionMs = runCatching { mp.currentPosition.toLong() }.getOrDefault(0L)
                                error = "无法跳转。请重新选择播放位置。"
                            }
                        }
                    }
                },
                valueRange = 0f..durationMs.toFloat(),
                colors = SliderDefaults.colors(thumbColor = p.accent, activeTrackColor = p.accent, inactiveTrackColor = p.line),
                modifier = Modifier.fillMaxWidth(),
            )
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
    grant: PhoneProfileAccess,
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

    val reference = mediaReference(descriptor.canonicalUrl)
    val revision = consentStore.revision(accountKey, descriptor)
    var oneShotAllowed by remember(metadataClient, accountKey, reference, revision) { mutableStateOf(false) }
    var loading by remember(metadataClient, accountKey, reference, revision) { mutableStateOf(false) }
    var retry by remember(metadataClient, accountKey, reference, revision) { mutableStateOf(0) }
    var result by remember(metadataClient, accountKey, reference, revision) { mutableStateOf<RichEmbedFetchResult?>(null) }
    val permitted = consentStore.canPreview(accountKey, descriptor, oneShotAllowed)

    LaunchedEffect(metadataClient, accountKey, permitted, reference, revision, retry) {
        if (!permitted) {
            loading = false
            result = null
            return@LaunchedEffect
        }
        if (result !is RichEmbedFetchResult.Loaded) {
            loading = true
            try {
                result =
                    metadataClient.fetchMetadata(
                        accountKey,
                        descriptor,
                        explicitOneShotConsent = oneShotAllowed,
                        manual = oneShotAllowed || retry > 0,
                        grant = grant,
                    )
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
                } else if (activeResult is RichEmbedFetchResult.Blocked) {
                    Text(activeResult.reason, color = p.ink2, fontSize = 12.sp)
                } else if (!permitted) {
                    Text("允许后会向网站发送链接以获取预览。", color = p.ink2, fontSize = 12.sp)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (!permitted) {
                        EmbedActionPill("本次加载", p, primary = true) {
                            oneShotAllowed = true
                        }
                        EmbedActionPill("本次登录允许 ${descriptor.consentLabel}", p, primary = false) {
                            consentStore.allowPreview(accountKey, descriptor)
                        }
                    }
                    if (!loading && activeResult is RichEmbedFetchResult.Failed) {
                        EmbedActionPill("重试", p, primary = true) { retry++ }
                    }
                    EmbedActionPill("打开", p, primary = false) { onOpenUrl(descriptor.canonicalUrl) }
                }
            }
        }
        if (mode == RichEmbedPrivacyMode.ASK && consentStore.canPreview(accountKey, descriptor)) {
            EmbedActionPill("停止预览 ${descriptor.consentLabel}", p, primary = false) {
                consentStore.revokePreview(accountKey, descriptor)
                metadataClient.clearAccountCache(accountKey, descriptor)
            }
        } else if (oneShotAllowed) {
            EmbedActionPill("关闭本次预览", p, primary = false) {
                oneShotAllowed = false
                retry = 0
                result = null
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
                .heightIn(min = 48.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (primary) p.accent else p.ink,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 3,
        )
    }
}
