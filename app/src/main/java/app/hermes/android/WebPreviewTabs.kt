package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.buffer
import okio.sink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal sealed interface WebPreviewTarget {
    val label: String
    val sourceKey: String
    val persistable: Boolean

    data class RemoteUrl(
        val url: String,
        override val label: String = "",
    ) : WebPreviewTarget {
        override val sourceKey: String get() = "url:$url"
        override val persistable: Boolean get() = true
    }

    data class LocalProject(
        val rootDirPath: String,
        val entryRelativePath: String = "index.html",
        override val label: String = "",
    ) : WebPreviewTarget {
        override val sourceKey: String get() = "project:$rootDirPath/$entryRelativePath"
        override val persistable: Boolean get() = true
    }

    data class InlineDocument(
        val documentId: String,
        val format: WebFormat,
        val source: String,
        val scripts: Boolean = true,
        override val label: String = format.label,
    ) : WebPreviewTarget {
        override val sourceKey: String get() = "doc:$documentId"
        override val persistable: Boolean get() = false
    }
}

internal data class WebPreviewTabState(
    val tabId: String,
    val provenance: WebPreviewProvenance,
    val target: WebPreviewTarget,
    val currentUrl: String = "",
    val title: String = target.label,
    val pinned: Boolean = false,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val progress: Int = 0,
    val loading: Boolean = false,
    val failed: Boolean = false,
    val scrollX: Int = 0,
    val scrollY: Int = 0,
    val reloadGeneration: Int = 0,
    val pendingScrollRestore: Pair<Int, Int>? = null,
    val lastUpdatedAtMs: Long = 0L,
) {
    val commentScope: WebCommentScopeKey
        get() = provenance.scopeForTab(tabId)
}

internal enum class SitePermissionKind(
    val label: String,
) {
    GEOLOCATION("位置信息"),
    NOTIFICATIONS("通知"),
    PERSISTENT_STORAGE("持久存储"),
    AUTOPLAY_AUDIBLE("有声自动播放"),
    AUTOPLAY_INAUDIBLE("静音自动播放"),
    CAMERA("摄像头"),
    MICROPHONE("麦克风"),
    MEDIA_KEY_SYSTEM("受保护媒体"),
    STORAGE_ACCESS("跨站存储访问"),
    LOCAL_NETWORK("本地网络访问"),
}

internal enum class SitePermissionDecision {
    PROMPT,
    ALLOW_ONCE,
    ALLOW_SITE,
    DENY_SITE,
}

internal data class SitePermissionRequest(
    val requestId: String,
    val origin: String,
    val accountKey: String,
    val kind: SitePermissionKind,
    val isPrivateTab: Boolean = false,
)

/**
 * Per-site permission policy strictly isolated by `(accountKey, origin, kind)`.
 * Sensitive permissions always default to [SitePermissionDecision.PROMPT] — never auto-granted.
 * Revoking a permission immediately deletes it and never auto-replays prior requests.
 */
internal class SitePermissionPolicy {
    private data class Key(
        val accountKey: String,
        val origin: String,
        val kind: SitePermissionKind,
    )

    private val grants = mutableStateMapOf<Key, SitePermissionDecision>()

    fun normalizeOrigin(rawUrl: String): String? {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return null
        val scheme = parsed.scheme.lowercase()
        if (scheme != "http" && scheme != "https") return null
        val host = parsed.host.lowercase().trimEnd('.')
        if (host.isEmpty()) return null
        val defaultPort = if (scheme == "https") 443 else 80
        return if (parsed.port == defaultPort) "$scheme://$host" else "$scheme://$host:${parsed.port}"
    }

    fun decisionFor(
        accountKey: String,
        rawUrl: String,
        kind: SitePermissionKind,
        isPrivateTab: Boolean = false,
    ): SitePermissionDecision {
        if (isPrivateTab) return SitePermissionDecision.PROMPT
        val origin = normalizeOrigin(rawUrl) ?: return SitePermissionDecision.DENY_SITE
        return grants[Key(accountKey.trim(), origin, kind)] ?: SitePermissionDecision.PROMPT
    }

    fun recordDecision(
        accountKey: String,
        rawUrl: String,
        kind: SitePermissionKind,
        decision: SitePermissionDecision,
        isPrivateTab: Boolean = false,
    ) {
        if (isPrivateTab || decision == SitePermissionDecision.ALLOW_ONCE) return
        val origin = normalizeOrigin(rawUrl) ?: return
        val key = Key(accountKey.trim(), origin, kind)
        if (decision == SitePermissionDecision.PROMPT) {
            grants.remove(key)
        } else {
            grants[key] = decision
        }
    }

    fun revokeSitePermission(
        accountKey: String,
        rawUrl: String,
        kind: SitePermissionKind,
    ) {
        val origin = normalizeOrigin(rawUrl) ?: return
        grants.remove(Key(accountKey.trim(), origin, kind))
    }

    fun revokeAllForSite(
        accountKey: String,
        rawUrl: String,
    ) {
        val origin = normalizeOrigin(rawUrl) ?: return
        val acct = accountKey.trim()
        val matching = grants.keys.filter { it.accountKey == acct && it.origin == origin }
        for (key in matching) grants.remove(key)
    }

    fun revokeAllForAccount(accountKey: String) {
        val acct = accountKey.trim()
        val matching = grants.keys.filter { it.accountKey == acct }
        for (key in matching) grants.remove(key)
    }

    fun listForSite(
        accountKey: String,
        rawUrl: String,
    ): Map<SitePermissionKind, SitePermissionDecision> {
        val origin = normalizeOrigin(rawUrl) ?: return emptyMap()
        val acct = accountKey.trim()
        return grants.entries
            .filter { it.key.accountKey == acct && it.key.origin == origin }
            .associate { it.key.kind to it.value }
    }

    fun listOriginsForAccount(accountKey: String): List<String> {
        val acct = accountKey.trim()
        return grants.keys
            .filter { it.accountKey == acct }
            .map { it.origin }
            .distinct()
            .sorted()
    }
}

/**
 * Multi-tab Web Preview state manager aligned with Hermes Desktop `store/preview.ts`:
 * - Distinguishes temporary **Hide** (preserves open tabs, active selection, scroll position, and comments)
 *   from true **Close** (removes tab, disposes resources, and clears its per-tab annotations).
 * - Isolates tabs strictly per `(serverId, accountKey, botProfile, sessionId)` with optional same-profile pinned tabs.
 * - Remembers the last active tab per session when switching sessions.
 * - Supports scroll-preserving reload when the Agent updates a page or local multi-file project.
 */
internal class WebPreviewTabManager(
    val commentStore: WebCommentSessionStore = WebCommentSessionStore(),
    val sitePermissions: SitePermissionPolicy = SitePermissionPolicy(),
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val tabs = mutableStateListOf<WebPreviewTabState>()
    private val activeTabBySession = LinkedHashMap<String, String>()

    var panelVisible by mutableStateOf(false)
        private set

    var activeTabId by mutableStateOf<String?>(null)
        private set

    var currentProvenance by mutableStateOf<WebPreviewProvenance?>(null)
        private set

    fun allTabs(): List<WebPreviewTabState> = tabs.toList()

    fun tabById(tabId: String?): WebPreviewTabState? = if (tabId == null) null else tabs.firstOrNull { it.tabId == tabId }

    fun visibleTabsFor(provenance: WebPreviewProvenance): List<WebPreviewTabState> =
        tabs.filter { tab ->
            tab.provenance.profileScopeKey == provenance.profileScopeKey &&
                (tab.pinned || tab.provenance.sessionScopeKey == provenance.sessionScopeKey)
        }

    fun activeTabFor(provenance: WebPreviewProvenance): WebPreviewTabState? {
        val visible = visibleTabsFor(provenance)
        if (visible.isEmpty()) return null
        val selected = visible.firstOrNull { it.tabId == activeTabId }
        if (selected != null) return selected
        val rememberedId = activeTabBySession[provenance.sessionScopeKey]
        return visible.firstOrNull { it.tabId == rememberedId } ?: visible.first()
    }

    fun switchSession(provenance: WebPreviewProvenance): WebPreviewTabState? {
        currentProvenance = provenance
        val visible = visibleTabsFor(provenance)
        val remembered = activeTabBySession[provenance.sessionScopeKey]
        val next = visible.firstOrNull { it.tabId == remembered } ?: visible.firstOrNull()
        activeTabId = next?.tabId
        return next
    }

    fun openTab(
        target: WebPreviewTarget,
        provenance: WebPreviewProvenance,
        pinned: Boolean = false,
        show: Boolean = true,
        reuseExisting: Boolean = true,
    ): WebPreviewTabState {
        currentProvenance = provenance
        if (reuseExisting) {
            val existing =
                visibleTabsFor(provenance).firstOrNull {
                    it.provenance.sessionScopeKey == provenance.sessionScopeKey && it.target.sourceKey == target.sourceKey
                }
            if (existing != null) {
                selectTab(existing.tabId, provenance)
                if (show) panelVisible = true
                return existing
            }
        }
        val initialUrl =
            when (target) {
                is WebPreviewTarget.RemoteUrl -> target.url
                is WebPreviewTarget.LocalProject -> ""
                is WebPreviewTarget.InlineDocument -> ""
            }
        val label =
            target.label.ifBlank {
                when (target) {
                    is WebPreviewTarget.RemoteUrl -> target.url.toHttpUrlOrNull()?.host ?: target.url
                    is WebPreviewTarget.LocalProject -> File(target.entryRelativePath).name
                    is WebPreviewTarget.InlineDocument -> target.format.label
                }
            }
        val tab =
            WebPreviewTabState(
                tabId = "tab-${UUID.randomUUID()}",
                provenance = provenance,
                target = target,
                currentUrl = initialUrl,
                title = label,
                pinned = pinned,
                lastUpdatedAtMs = clock(),
            )
        tabs.add(tab)
        activeTabId = tab.tabId
        activeTabBySession[provenance.sessionScopeKey] = tab.tabId
        if (show) panelVisible = true
        return tab
    }

    fun selectTab(
        tabId: String,
        provenance: WebPreviewProvenance? = currentProvenance,
    ): WebPreviewTabState? {
        val tab = tabById(tabId) ?: return null
        if (provenance != null &&
            (
                tab.provenance.profileScopeKey != provenance.profileScopeKey ||
                    (!tab.pinned && tab.provenance.sessionScopeKey != provenance.sessionScopeKey)
            )
        ) {
            return null
        }
        activeTabId = tab.tabId
        val key = provenance?.sessionScopeKey ?: tab.provenance.sessionScopeKey
        activeTabBySession[key] = tab.tabId
        return tab
    }

    fun setTabPinned(
        tabId: String,
        pinned: Boolean,
    ): WebPreviewTabState? = updateTab(tabId) { it.copy(pinned = pinned, lastUpdatedAtMs = clock()) }

    /**
     * Temporary hide: closes the preview panel visually while keeping EVERY tab,
     * active selection, navigation state, scroll offset, and comment pin alive.
     */
    fun hidePanel() {
        panelVisible = false
    }

    /**
     * Restores the hidden preview panel to the exact tab and state it held before hiding.
     */
    fun showPanel(provenance: WebPreviewProvenance? = currentProvenance): WebPreviewTabState? {
        val targetProv = provenance ?: currentProvenance
        if (targetProv != null) {
            currentProvenance = targetProv
            val resolved = activeTabFor(targetProv)
            activeTabId = resolved?.tabId
            if (resolved != null) {
                panelVisible = true
            }
            return resolved
        }
        if (tabs.isNotEmpty()) {
            if (activeTabId == null || tabById(activeTabId) == null) {
                activeTabId = tabs.first().tabId
            }
            panelVisible = true
        }
        return tabById(activeTabId)
    }

    /**
     * True close: permanently removes [tabId], clears its per-tab comment annotations,
     * and selects the neighboring visible tab (or hides the panel if none remain).
     */
    fun closeTab(tabId: String): Boolean {
        val index = tabs.indexOfFirst { it.tabId == tabId }
        if (index < 0) return false
        val removed = tabs.removeAt(index)
        commentStore.clearScope(removed.commentScope)
        activeTabBySession.entries.removeAll { it.value == tabId }
        val scope = currentProvenance ?: removed.provenance
        val remaining = visibleTabsFor(scope)
        if (activeTabId == tabId) {
            val next = remaining.getOrNull(index.coerceAtMost(remaining.lastIndex))
            activeTabId = next?.tabId
            if (next != null) {
                activeTabBySession[scope.sessionScopeKey] = next.tabId
            } else {
                panelVisible = false
            }
        }
        return true
    }

    /**
     * True close of all non-pinned tabs belonging to [provenance]'s session.
     */
    fun closeSessionTabs(provenance: WebPreviewProvenance): Int {
        val owned =
            tabs.filter { !it.pinned && it.provenance.sessionScopeKey == provenance.sessionScopeKey }
        for (tab in owned) {
            tabs.remove(tab)
            commentStore.clearScope(tab.commentScope)
        }
        activeTabBySession.remove(provenance.sessionScopeKey)
        if (currentProvenance?.sessionScopeKey == provenance.sessionScopeKey) {
            val remaining = visibleTabsFor(provenance)
            activeTabId = remaining.firstOrNull()?.tabId
            if (activeTabId == null) panelVisible = false
        }
        return owned.size
    }

    fun updateNavigation(
        tabId: String,
        currentUrl: String? = null,
        title: String? = null,
        canGoBack: Boolean? = null,
        canGoForward: Boolean? = null,
        progress: Int? = null,
        loading: Boolean? = null,
        failed: Boolean? = null,
    ): WebPreviewTabState? =
        updateTab(tabId) { tab ->
            tab.copy(
                currentUrl = currentUrl ?: tab.currentUrl,
                title = title?.takeIf { it.isNotBlank() } ?: tab.title,
                canGoBack = canGoBack ?: tab.canGoBack,
                canGoForward = canGoForward ?: tab.canGoForward,
                progress = progress ?: tab.progress,
                loading = loading ?: tab.loading,
                failed = failed ?: tab.failed,
                lastUpdatedAtMs = clock(),
            )
        }

    fun updateScrollPosition(
        tabId: String,
        scrollX: Int,
        scrollY: Int,
    ): WebPreviewTabState? =
        updateTab(tabId) { tab ->
            tab.copy(scrollX = scrollX.coerceAtLeast(0), scrollY = scrollY.coerceAtLeast(0))
        }

    /**
     * Reloads a tab cleanly after an Agent update while preserving its scroll position.
     * For inline HTML documents, optionally updates the document source in place.
     */
    fun reloadTabPreservingScroll(
        tabId: String,
        updatedInlineSource: String? = null,
    ): WebPreviewTabState? =
        updateTab(tabId) { tab ->
            val nextTarget =
                if (updatedInlineSource != null && tab.target is WebPreviewTarget.InlineDocument) {
                    tab.target.copy(source = updatedInlineSource)
                } else {
                    tab.target
                }
            tab.copy(
                target = nextTarget,
                pendingScrollRestore = tab.scrollX to tab.scrollY,
                reloadGeneration = tab.reloadGeneration + 1,
                failed = false,
                loading = true,
                lastUpdatedAtMs = clock(),
            )
        }

    /**
     * Triggers scroll-preserving reload on all open tabs matching a modified file path or URL
     * within the given [provenance]'s originating session, including when pinned.
     */
    fun notifyAgentUpdatedArtifact(
        provenance: WebPreviewProvenance,
        updatedPathOrUrl: String,
    ): List<WebPreviewTabState> {
        val needle = updatedPathOrUrl.trim().replace('\\', '/')
        if (needle.isEmpty()) return emptyList()
        val matched =
            tabs.filter { tab ->
                if (tab.provenance.sessionScopeKey != provenance.sessionScopeKey) return@filter false
                when (val t = tab.target) {
                    is WebPreviewTarget.RemoteUrl ->
                        t.url == needle || tab.currentUrl == needle
                    is WebPreviewTarget.LocalProject -> {
                        val normRoot = t.rootDirPath.replace('\\', '/').trimEnd('/')
                        needle == normRoot || needle.startsWith("$normRoot/")
                    }
                    is WebPreviewTarget.InlineDocument ->
                        t.documentId == needle || tab.provenance.sourcePath?.replace('\\', '/') == needle
                }
            }
        return matched.mapNotNull { reloadTabPreservingScroll(it.tabId) }
    }

    fun consumePendingScrollRestore(tabId: String): Pair<Int, Int>? {
        val tab = tabById(tabId) ?: return null
        val pending = tab.pendingScrollRestore ?: return null
        updateTab(tabId) { it.copy(pendingScrollRestore = null) }
        return pending
    }

    fun toJson(): JSONObject {
        val array = JSONArray()
        for (tab in tabs) {
            if (!tab.target.persistable) continue
            val obj =
                JSONObject()
                    .put("tabId", tab.tabId)
                    .put("serverId", tab.provenance.serverId)
                    .put("accountKey", tab.provenance.accountKey)
                    .put("botProfile", tab.provenance.botProfile)
                    .put("sessionId", tab.provenance.sessionId)
                    .put("sourceLabel", tab.provenance.sourceLabel)
                    .put("sourcePath", tab.provenance.sourcePath ?: JSONObject.NULL)
                    .put("currentUrl", WebCommentRedactor.redactUrl(tab.currentUrl))
                    .put("title", tab.title)
                    .put("pinned", tab.pinned)
                    .put("scrollX", tab.scrollX)
                    .put("scrollY", tab.scrollY)
                    .put("lastUpdatedAtMs", tab.lastUpdatedAtMs)
            when (val t = tab.target) {
                is WebPreviewTarget.RemoteUrl -> {
                    obj.put("kind", "url")
                    obj.put("url", WebCommentRedactor.redactUrl(t.url))
                    obj.put("label", t.label)
                }
                is WebPreviewTarget.LocalProject -> {
                    obj.put("kind", "project")
                    obj.put("rootDirPath", t.rootDirPath)
                    obj.put("entryRelativePath", t.entryRelativePath)
                    obj.put("label", t.label)
                }
                is WebPreviewTarget.InlineDocument -> Unit
            }
            array.put(obj)
        }
        return JSONObject()
            .put("version", 1)
            .put("tabs", array)
    }

    fun restoreFromJson(json: JSONObject): Int {
        val arr = json.optJSONArray("tabs") ?: return 0
        var restored = 0
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            val tabId = row.optString("tabId").trim()
            if (tabId.isEmpty() || tabById(tabId) != null) continue
            val provenance =
                WebPreviewProvenance(
                    serverId = row.optString("serverId"),
                    accountKey = row.optString("accountKey"),
                    botProfile = row.optString("botProfile"),
                    sessionId = row.optString("sessionId"),
                    sourceLabel = row.optString("sourceLabel"),
                    sourcePath = row.optString("sourcePath").takeIf { it.isNotBlank() && !row.isNull("sourcePath") },
                )
            val target: WebPreviewTarget =
                when (row.optString("kind")) {
                    "url" -> {
                        val safe = browserUrl(row.optString("url")) ?: continue
                        WebPreviewTarget.RemoteUrl(url = safe, label = row.optString("label"))
                    }
                    "project" -> {
                        val root = row.optString("rootDirPath").trim()
                        val entry = row.optString("entryRelativePath", "index.html").trim()
                        if (root.isEmpty()) continue
                        WebPreviewTarget.LocalProject(
                            rootDirPath = root,
                            entryRelativePath = entry.ifEmpty { "index.html" },
                            label = row.optString("label"),
                        )
                    }
                    else -> continue
                }
            tabs.add(
                WebPreviewTabState(
                    tabId = tabId,
                    provenance = provenance,
                    target = target,
                    currentUrl = row.optString("currentUrl"),
                    title = row.optString("title", target.label),
                    pinned = row.optBoolean("pinned", false),
                    scrollX = row.optInt("scrollX", 0).coerceAtLeast(0),
                    scrollY = row.optInt("scrollY", 0).coerceAtLeast(0),
                    lastUpdatedAtMs = row.optLong("lastUpdatedAtMs", 0L),
                ),
            )
            restored++
        }
        return restored
    }

    private fun updateTab(
        tabId: String,
        transform: (WebPreviewTabState) -> WebPreviewTabState,
    ): WebPreviewTabState? {
        val idx = tabs.indexOfFirst { it.tabId == tabId }
        if (idx < 0) return null
        val updated = transform(tabs[idx])
        tabs[idx] = updated
        return updated
    }
}

internal data class LocalProjectAsset(
    val file: File,
    val mimeType: String,
    val isHtml: Boolean,
)

private val htmlPathDirectionOverride = Regex("[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]")
private val htmlPathSchemePrefix = Regex("^[a-zA-Z][a-zA-Z0-9+.-]+:")
private val doubleEncodedTraversal = Regex("(?i)%25(?:2e|2f|5c)")
private val literalEncodedTraversal = Regex("(?i)(?:%2e){2}|%2f|%5c")

internal fun shouldUsePrivateMode(target: WebPreviewTarget): Boolean =
    target is WebPreviewTarget.InlineDocument && !target.scripts

/**
 * Pure security and resource-boundary resolver for local multi-file HTML projects.
 * Permits only safe web asset types inside the canonical project root; blocks traversal,
 * symlinks (both escaping and intra-root), dotfiles (`.env`, `.git`), credential/key files,
 * and oversized files.
 */
internal object LocalProjectSecurity {
    const val MAX_TEXT_ASSET_BYTES: Long = 8L * 1024L * 1024L
    const val MAX_BINARY_ASSET_BYTES: Long = 16L * 1024L * 1024L

    private val allowedMimeByExt: Map<String, String> =
        mapOf(
            "html" to "text/html; charset=utf-8",
            "htm" to "text/html; charset=utf-8",
            "css" to "text/css; charset=utf-8",
            "js" to "application/javascript; charset=utf-8",
            "mjs" to "application/javascript; charset=utf-8",
            "json" to "application/json; charset=utf-8",
            "map" to "application/json; charset=utf-8",
            "txt" to "text/plain; charset=utf-8",
            "svg" to "image/svg+xml",
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "webp" to "image/webp",
            "gif" to "image/gif",
            "avif" to "image/avif",
            "ico" to "image/x-icon",
            "woff" to "font/woff",
            "woff2" to "font/woff2",
            "ttf" to "font/ttf",
            "otf" to "font/otf",
            "wasm" to "application/wasm",
            "mp3" to "audio/mpeg",
            "ogg" to "audio/ogg",
            "wav" to "audio/wav",
            "mp4" to "video/mp4",
            "webm" to "video/webm",
        )

    private val blockedFileNamePatterns: List<Regex> =
        listOf(
            Regex("""(?i)^\.env(?:\..+)?$"""),
            Regex("""(?i)^(?:secrets?|credentials?|keystore|id_rsa|id_ed25519)(?:\..+)?$"""),
            Regex("""(?i)\.(?:pem|key|p12|pfx|jks|keystore|kdbx|sqlite|db|env)$"""),
        )

    internal fun isBlockedFileName(fileName: String): Boolean = blockedFileNamePatterns.any { it.matches(fileName) }

    /** Resolves a percent-encoded HTTP request relative path inside [rootDir]. */
    fun resolveAsset(
        rootDir: File,
        rawRequestRelativePath: String,
    ): LocalProjectAsset? {
        if (!rootDir.isDirectory) return null
        val withoutQuery = rawRequestRelativePath.substringBefore('?').substringBefore('#')
        if (doubleEncodedTraversal.containsMatchIn(withoutQuery)) return null
        val decoded =
            try {
                // Preserve literal '+' characters inside URL path segments instead of turning them into spaces.
                URLDecoder.decode(withoutQuery.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            } catch (_: Exception) {
                return null
            }
        if (hasUnsafePathChars(decoded, allowLeadingSlash = true) || doubleEncodedTraversal.containsMatchIn(decoded)) {
            return null
        }
        return resolveValidatedAsset(rootDir, decoded)
    }

    /** Resolves a literal on-disk relative path inside [rootDir] without URL-decoding filenames. */
    internal fun resolveDiskAsset(
        rootDir: File,
        relativeDiskPath: String,
    ): LocalProjectAsset? {
        if (!rootDir.isDirectory || relativeDiskPath.startsWith("/")) return null
        if (hasUnsafePathChars(relativeDiskPath, allowLeadingSlash = false) ||
            doubleEncodedTraversal.containsMatchIn(relativeDiskPath) ||
            literalEncodedTraversal.containsMatchIn(relativeDiskPath)
        ) {
            return null
        }
        return resolveValidatedAsset(rootDir, relativeDiskPath)
    }

    private fun hasUnsafePathChars(
        value: String,
        allowLeadingSlash: Boolean,
    ): Boolean {
        if (!allowLeadingSlash && value.startsWith("/")) return true
        if ('?' in value || '#' in value || "://" in value || htmlPathSchemePrefix.containsMatchIn(value)) return true
        if (htmlPathDirectionOverride.containsMatchIn(value)) return true
        return value.any { it.isISOControl() || it == '\\' || it == '\u0000' }
    }

    private fun validateRelativeSegments(segments: List<String>): String? {
        if (segments.isEmpty()) return null
        for (seg in segments) {
            if (seg.isEmpty() || seg == "." || seg == ".." || seg.startsWith(".")) return null
        }
        val fileName = segments.last()
        if (isBlockedFileName(fileName)) return null
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext.takeIf { it in allowedMimeByExt }
    }

    private fun resolveValidatedAsset(
        rootDir: File,
        normalizedInput: String,
    ): LocalProjectAsset? {
        val trimmed = normalizedInput.trimStart('/')
        val effective = trimmed.ifEmpty { "index.html" }
        val segments = effective.split('/')
        if (validateRelativeSegments(segments) == null) return null

        val canonicalRoot =
            try {
                rootDir.canonicalFile
            } catch (_: IOException) {
                return null
            }
        var cursor = canonicalRoot
        for (seg in segments) {
            cursor = File(cursor, seg)
            val symlink =
                try {
                    Files.isSymbolicLink(cursor.toPath())
                } catch (_: Exception) {
                    return null
                }
            if (symlink) return null
        }

        val candidate =
            try {
                File(canonicalRoot, effective).canonicalFile
            } catch (_: IOException) {
                return null
            }
        val rootPath = canonicalRoot.path
        val candPath = candidate.path
        val insideRoot = candPath.startsWith(rootPath + File.separator) || candPath == rootPath
        if (!insideRoot || !candidate.isFile || !candidate.canRead()) return null

        val canonicalRelative =
            try {
                candidate.toRelativeString(canonicalRoot).replace('\\', '/')
            } catch (_: IllegalArgumentException) {
                return null
            }
        val canonicalExt = validateRelativeSegments(canonicalRelative.split('/')) ?: return null
        val mime = allowedMimeByExt[canonicalExt] ?: return null

        val isText =
            mime.startsWith("text/") ||
                mime.startsWith("application/javascript") ||
                mime.startsWith("application/json") ||
                mime == "image/svg+xml"
        val maxBytes = if (isText) MAX_TEXT_ASSET_BYTES else MAX_BINARY_ASSET_BYTES
        if (candidate.length() > maxBytes) return null

        return LocalProjectAsset(
            file = candidate,
            mimeType = mime,
            isHtml = canonicalExt == "html" || canonicalExt == "htm",
        )
    }
}

internal data class WorkspaceHtmlEntry(
    val rootDir: File,
    val entryRelativePath: String,
    val label: String,
)

/**
 * Returns true when [path] is a valid, non-dotfile, non-blocked workspace path pointing to an `.html` or `.htm` document.
 * Rejects control characters, bidi overrides, URL schemes, query/fragment suffixes, traversal (`..` / double-encoded),
 * dotfiles/dot-directories, and blocked credential/key names.
 */
internal fun isHtmlPreviewPath(path: String): Boolean {
    if (!isValidWorkspaceRemotePath(path)) return false
    if ("://" in path || '?' in path || '#' in path || htmlPathSchemePrefix.containsMatchIn(path)) return false
    if (doubleEncodedTraversal.containsMatchIn(path) || htmlPathDirectionOverride.containsMatchIn(path)) return false
    if (path.any { it.isISOControl() || it == '\u0000' }) return false
    val normalized = path.replace('\\', '/')
    val rawSegments = normalized.split('/')
    val segments = if (normalized.startsWith("/")) rawSegments.drop(1) else rawSegments
    if (segments.isEmpty()) return false
    for (seg in segments) {
        if (seg.isEmpty() || seg == "." || seg == ".." || seg.startsWith(".")) return false
    }
    val fileName = segments.last()
    if (LocalProjectSecurity.isBlockedFileName(fileName)) return false
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return ext == "html" || ext == "htm"
}

/**
 * Validates a literal on-disk relative HTML entry path intended for [LocalProjectOrigin].
 * Does not URL-decode disk filenames (so literal `%`, `+`, and `%20` names stay exact), while blocking
 * absolute paths, backslashes, URL schemes, query/fragment suffixes, control/bidi characters, traversal
 * (raw, `%2e%2e`/`%2f`/`%5c`, or double-encoded `%252e`/`%252f`/`%255c`), dotfiles, blocked names, and non-HTML files.
 */
internal fun isSafeHtmlEntryRelativePath(relativePath: String): Boolean {
    if (relativePath.isBlank() || relativePath.trim() != relativePath) return false
    if (relativePath.startsWith("/") || "://" in relativePath || '?' in relativePath || '#' in relativePath) return false
    if (htmlPathSchemePrefix.containsMatchIn(relativePath) || htmlPathDirectionOverride.containsMatchIn(relativePath)) return false
    if (doubleEncodedTraversal.containsMatchIn(relativePath) || literalEncodedTraversal.containsMatchIn(relativePath)) return false
    if (relativePath.any { it.isISOControl() || it == '\\' || it == '\u0000' }) return false
    val segments = relativePath.split('/')
    if (segments.isEmpty()) return false
    for (seg in segments) {
        if (seg.isEmpty() || seg == "." || seg == ".." || seg.startsWith(".")) return false
    }
    val fileName = segments.last()
    if (LocalProjectSecurity.isBlockedFileName(fileName)) return false
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return ext == "html" || ext == "htm"
}

/**
 * Resolves a local workspace HTML file or project directory into a canonical [WorkspaceHtmlEntry]
 * vetted by [LocalProjectSecurity.resolveDiskAsset].
 * - For a file, requires a valid HTML file inside its parent directory (blocking symlinks/dotfiles/oversize).
 * - For a directory, checks [preferredEntryRelativePath] (when non-empty) strictly without fallback,
 *   or otherwise looks for `index.html` then `index.htm`.
 */
internal fun resolveWorkspaceHtmlEntry(
    path: String,
    preferredEntryRelativePath: String? = null,
): WorkspaceHtmlEntry? {
    if (path.isBlank() || path.any { it.isISOControl() || it == '\u0000' } || htmlPathDirectionOverride.containsMatchIn(path)) {
        return null
    }
    val target = File(path)
    if (target.isFile) {
        if (!isSafeHtmlEntryRelativePath(target.name)) return null
        val parent = target.parentFile ?: return null
        val asset = LocalProjectSecurity.resolveDiskAsset(parent, target.name) ?: return null
        if (!asset.isHtml) return null
        val canonicalParent =
            try {
                parent.canonicalFile
            } catch (_: IOException) {
                return null
            }
        return WorkspaceHtmlEntry(
            rootDir = canonicalParent,
            entryRelativePath = target.name,
            label = target.name,
        )
    }
    if (!target.isDirectory) return null
    val candidates =
        if (!preferredEntryRelativePath.isNullOrEmpty()) {
            if (!isSafeHtmlEntryRelativePath(preferredEntryRelativePath)) return null
            listOf(preferredEntryRelativePath)
        } else {
            listOf("index.html", "index.htm")
        }
    val canonicalRoot =
        try {
            target.canonicalFile
        } catch (_: IOException) {
            return null
        }
    for (entry in candidates) {
        val asset = LocalProjectSecurity.resolveDiskAsset(canonicalRoot, entry) ?: continue
        if (!asset.isHtml) continue
        return WorkspaceHtmlEntry(
            rootDir = canonicalRoot,
            entryRelativePath = entry,
            label = canonicalRoot.name.ifBlank { entry },
        )
    }
    return null
}

internal data class LocalProjectMount(
    val mountId: String,
    val token: String,
    val rootDir: File,
    val entryRelativePath: String,
    val baseUrl: String,
    val entryUrl: String,
) {
    fun ownsUrl(url: String): Boolean = url.startsWith(baseUrl)
}

/**
 * Safe loopback HTTP server for local multi-file web projects (HTML + CSS + JS + images + fonts).
 * - Loopback `127.0.0.1` ONLY, exact `Host` header check, random per-mount capability token path.
 * - Enforces [LocalProjectSecurity] containment, MIME allowlist, secret/dotfile blocking, and CSP.
 */
internal class LocalProjectOrigin {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val mountsByToken = ConcurrentHashMap<String, LocalProjectMount>()
    private val running = AtomicBoolean(false)
    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null
    private val workerCounter = AtomicInteger(0)

    val port: Int
        get() = synchronized(lock) { serverSocket?.localPort ?: 0 }

    fun mount(
        rootDir: File,
        entryRelativePath: String = "index.html",
    ): LocalProjectMount {
        require(rootDir.isDirectory) { "Local preview root is not a directory: ${rootDir.path}" }
        val cleanEntry = entryRelativePath.trim().trimStart('/').ifEmpty { "index.html" }
        require(isSafeHtmlEntryRelativePath(cleanEntry)) {
            "Entry path is invalid or not an HTML document: $cleanEntry"
        }
        require(LocalProjectSecurity.resolveDiskAsset(rootDir, cleanEntry) != null) {
            "Entry file is missing or blocked by security policy: $cleanEntry"
        }
        val canonicalRoot = rootDir.canonicalFile
        return synchronized(lock) {
            val activePort = ensureStartedLocked()
            val mountId = "mount-${UUID.randomUUID()}"
            val token = UUID.randomUUID().toString().replace("-", "")
            val baseUrl = "http://127.0.0.1:$activePort/$token/"
            val encodedEntry =
                cleanEntry
                    .split('/')
                    .joinToString("/") { segment ->
                        URLEncoder.encode(segment, StandardCharsets.UTF_8.name()).replace("+", "%20")
                    }
            val entryUrl = "$baseUrl$encodedEntry"
            val mount =
                LocalProjectMount(
                    mountId = mountId,
                    token = token,
                    rootDir = canonicalRoot,
                    entryRelativePath = cleanEntry,
                    baseUrl = baseUrl,
                    entryUrl = entryUrl,
                )
            mountsByToken[token] = mount
            mount
        }
    }

    fun unmount(mountId: String) {
        synchronized(lock) {
            mountsByToken.entries.removeAll { it.value.mountId == mountId }
            if (mountsByToken.isEmpty()) {
                stopLocked()
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        running.set(false)
        mountsByToken.clear()
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        workerPool?.shutdownNow()
        workerPool = null
        serverSocket = null
        acceptThread = null
    }

    private fun ensureStartedLocked(): Int {
        serverSocket?.takeIf { !it.isClosed }?.let { return it.localPort }
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.soTimeout = 500
        socket.bind(InetSocketAddress(loopback, 0), 16)
        serverSocket = socket
        val pool =
            Executors.newFixedThreadPool(4) { runnable ->
                Thread(runnable, "hermes-local-preview-worker-${workerCounter.incrementAndGet()}").apply {
                    isDaemon = true
                }
            }
        workerPool = pool
        running.set(true)
        acceptThread =
            thread(start = true, isDaemon = true, name = "hermes-local-preview-${socket.localPort}") {
                acceptLoop(socket, pool)
            }
        return socket.localPort
    }

    private fun acceptLoop(
        server: ServerSocket,
        pool: ExecutorService,
    ) {
        while (running.get() && !server.isClosed) {
            val client =
                try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    continue
                }
            try {
                pool.execute {
                    try {
                        client.use(::serveSocket)
                    } catch (_: IOException) {
                    }
                }
            } catch (_: Exception) {
                try {
                    client.close()
                } catch (_: IOException) {
                }
            }
        }
    }

    internal fun serveSocket(socket: Socket): Boolean {
        if (!socket.inetAddress.isLoopbackAddress) return false
        socket.soTimeout = 2000
        val source = socket.source().buffer()
        val requestLine =
            try {
                source.readUtf8LineStrict(1024)
            } catch (_: IOException) {
                return false
            }
        val parts = requestLine.split(' ')
        if (parts.size != 3) {
            writeError(socket, 400, "Bad Request")
            return false
        }
        val method = parts[0]
        val rawPath = parts[1]
        val httpVersion = parts[2]
        if ((method != "GET" && method != "HEAD") || !httpVersion.startsWith("HTTP/1.")) {
            writeError(socket, 405, "Method Not Allowed")
            return false
        }
        var validHost = false
        var remaining = 16384L
        while (true) {
            val line =
                try {
                    source.readUtf8LineStrict(remaining)
                } catch (_: IOException) {
                    return false
                }
            if (line.isEmpty()) break
            remaining -= line.length + 2
            if (remaining < 2) {
                writeError(socket, 431, "Request Header Fields Too Large")
                return false
            }
            val headerName = line.substringBefore(':').lowercase()
            val headerVal = line.substringAfter(':', "").trim()
            when (headerName) {
                "host" -> {
                    if (validHost || headerVal != "127.0.0.1:${socket.localPort}") {
                        writeError(socket, 403, "Forbidden")
                        return false
                    }
                    validHost = true
                }
                "transfer-encoding", "content-length" -> {
                    writeError(socket, 400, "Bad Request")
                    return false
                }
            }
        }
        if (!validHost) {
            writeError(socket, 400, "Missing Host")
            return false
        }

        val pathNoQuery = rawPath.substringBefore('?').substringBefore('#')
        if (!pathNoQuery.startsWith("/")) {
            writeError(socket, 400, "Bad Request")
            return false
        }
        val trimmed = pathNoQuery.removePrefix("/")
        val slash = trimmed.indexOf('/')
        if (slash <= 0) {
            writeError(socket, 404, "Not Found")
            return false
        }
        val token = trimmed.substring(0, slash)
        val relPath = trimmed.substring(slash + 1)
        val mount = mountsByToken[token]
        if (mount == null) {
            writeError(socket, 404, "Not Found")
            return false
        }
        val asset = LocalProjectSecurity.resolveAsset(mount.rootDir, relPath)
        if (asset == null) {
            writeError(socket, 403, "Forbidden")
            return false
        }
        val bytes =
            try {
                asset.file.readBytes()
            } catch (_: IOException) {
                writeError(socket, 404, "Not Found")
                return false
            }
        val sink = socket.sink().buffer()
        sink.timeout().timeout(8, TimeUnit.SECONDS)
        sink.writeUtf8("HTTP/1.1 200 OK\r\n")
        sink.writeUtf8("Content-Type: ${asset.mimeType}\r\n")
        sink.writeUtf8("Content-Length: ${bytes.size}\r\n")
        sink.writeUtf8("Connection: close\r\n")
        sink.writeUtf8("Cache-Control: no-store\r\n")
        sink.writeUtf8("Referrer-Policy: no-referrer\r\n")
        sink.writeUtf8("X-Content-Type-Options: nosniff\r\n")
        if (asset.isHtml) {
            sink.writeUtf8(
                "Content-Security-Policy: default-src 'self' data: blob:; " +
                    "script-src 'self' 'unsafe-inline' blob:; style-src 'self' 'unsafe-inline'; " +
                    "img-src 'self' data: blob:; font-src 'self' data:; media-src 'self' data: blob:; " +
                    "connect-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'\r\n",
            )
            sink.writeUtf8("Permissions-Policy: camera=(), microphone=(), geolocation=(), clipboard-read=()\r\n")
        }
        sink.writeUtf8("\r\n")
        if (method == "GET") {
            sink.write(bytes)
        }
        sink.flush()
        return true
    }

    private fun writeError(
        socket: Socket,
        code: Int,
        reason: String,
    ) {
        try {
            val body = "$code $reason".toByteArray(StandardCharsets.UTF_8)
            val sink = socket.sink().buffer()
            sink.timeout().timeout(3, TimeUnit.SECONDS)
            sink.writeUtf8("HTTP/1.1 $code $reason\r\n")
            sink.writeUtf8("Content-Type: text/plain; charset=utf-8\r\n")
            sink.writeUtf8("Content-Length: ${body.size}\r\n")
            sink.writeUtf8("Connection: close\r\n")
            sink.writeUtf8("Cache-Control: no-store\r\n\r\n")
            sink.write(body)
            sink.flush()
        } catch (_: IOException) {
        }
    }
}
