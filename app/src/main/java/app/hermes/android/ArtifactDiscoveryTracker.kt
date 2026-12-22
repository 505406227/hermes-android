package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

internal const val MAX_ARTIFACTS_PER_SESSION: Int = 24
internal const val MAX_VERSIONS_PER_ARTIFACT: Int = 20
internal const val MAX_TRACKED_ARTIFACT_SESSIONS: Int = 40

internal enum class ArtifactFilterKind(
    val wireValue: String,
    val label: String,
) {
    ALL("all", "全部"),
    IMAGE("image", "图片"),
    FILE("file", "文件"),
    LINK("link", "链接"),
}

internal enum class ArtifactSourceKind(
    val wireValue: String,
) {
    TOOL_OUTPUT("tool_output"),
    MEDIA_DIRECTIVE("media_directive"),
    MARKDOWN_IMAGE("markdown_image"),
    MARKDOWN_LINK("markdown_link"),
    API_FILE_URL("api_file_url"),
}

@Immutable
internal data class ArtifactVersion(
    val versionNumber: Int,
    val contentHash: String,
    val timestampMs: Long,
    val sizeBytes: Long? = null,
    val messageId: Long? = null,
    val sourceKind: ArtifactSourceKind,
    val path: String? = null,
    val url: String? = null,
    val summary: String = "",
)

@Immutable
internal data class TrackedArtifact(
    val sessionId: String,
    val slug: String,
    val title: String,
    val kind: ArtifactFilterKind,
    val serverOrigin: String,
    val serverLabel: String = "",
    val profile: String,
    val path: String? = null,
    val url: String? = null,
    val mimeType: String = "",
    val versions: List<ArtifactVersion>,
    val dismissedAtVersion: Int? = null,
    val dismissedContentHash: String? = null,
) {
    val latest: ArtifactVersion get() = versions.last()
    val latestVersionNumber: Int get() = latest.versionNumber
    val updatedAtMs: Long get() = latest.timestampMs

    /**
     * Dismiss-until-rewritten contract:
     * Once dismissed, stays hidden across app restarts until a newer version or changed
     * content hash is written to the same `(sessionId, slug)`.
     */
    val isDismissedForCurrentVersion: Boolean
        get() =
            dismissedAtVersion != null &&
                dismissedAtVersion >= latestVersionNumber &&
                (dismissedContentHash == null || dismissedContentHash == latest.contentHash)

    val isCardVisible: Boolean get() = !isDismissedForCurrentVersion

    val provenanceSummary: String
        get() =
            listOfNotNull(
                serverLabel.ifBlank { serverOrigin.removeSuffix("/") }.takeIf { it.isNotBlank() },
                profile.takeIf { it.isNotBlank() },
                path?.takeIf { it.isNotBlank() } ?: url?.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
}

@Immutable
internal data class DiscoveredArtifactCandidate(
    val slug: String,
    val title: String,
    val kind: ArtifactFilterKind,
    val sourceKind: ArtifactSourceKind,
    val path: String? = null,
    val url: String? = null,
    val mimeType: String = "",
    val sizeBytes: Long? = null,
    val contentHash: String,
    val summary: String = "",
)

private val markdownImageRegex = Regex("""!\[([^\]]*)]\(([^)\s]+)(?:\s+"[^"]*")?\)""")
private val markdownLinkRegex = Regex("""(?<!!)\[([^\]]+)]\(([^)\s]+)(?:\s+"[^"]*")?\)""")
private val mediaTagRegex = Regex("""(?m)^\s*MEDIA:\s*(\S+)\s*$""", RegexOption.IGNORE_CASE)
private val nonSlugRegex = Regex("""[^a-z0-9._-]+""")
private val imageExtensions = setOf("png", "jpg", "jpeg", "gif", "webp", "svg", "bmp", "avif")
private val producerToolNames =
    setOf(
        "write_file",
        "create_file",
        "patch",
        "edit_file",
        "image_generate",
        "generate_image",
        "export_report",
        "save_file",
    )

internal fun computeArtifactSlug(rawIdentifier: String): String {
    val cleaned =
        rawIdentifier
            .trim()
            .lowercase(Locale.ROOT)
            .replace('\\', '/')
            .substringBefore('?')
            .substringBefore('#')
    val leaf = cleaned.substringAfterLast('/').ifBlank { cleaned }
    val normalized = nonSlugRegex.replace(leaf, "-").trim('-')
    val base = normalized.ifBlank { "artifact" }.take(48)
    val suffix = phoneTextDigest(cleaned).take(8)
    return "$base-$suffix"
}

private fun classifyArtifactKind(
    pathOrUrl: String,
    sourceKind: ArtifactSourceKind,
    mimeType: String = "",
): ArtifactFilterKind {
    if (sourceKind == ArtifactSourceKind.MARKDOWN_IMAGE) return ArtifactFilterKind.IMAGE
    if (mimeType.startsWith("image/", ignoreCase = true)) return ArtifactFilterKind.IMAGE
    val clean = pathOrUrl.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
    val ext = clean.substringAfterLast('.', "")
    if (ext in imageExtensions) return ArtifactFilterKind.IMAGE
    if (sourceKind == ArtifactSourceKind.API_FILE_URL || isWorkspaceApiFileUrl(pathOrUrl)) {
        return ArtifactFilterKind.FILE
    }
    if (clean.startsWith("https://") || clean.startsWith("http://")) {
        return ArtifactFilterKind.LINK
    }
    return ArtifactFilterKind.FILE
}

private fun inferMimeFromTarget(
    target: String,
    kind: ArtifactFilterKind,
): String {
    val ext = target.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase(Locale.ROOT)
    return when (ext) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "svg" -> "image/svg+xml"
        "pdf" -> "application/pdf"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "md", "markdown" -> "text/markdown"
        "csv" -> "text/csv"
        "json" -> "application/json"
        "html", "htm" -> "text/html"
        "txt" -> "text/plain"
        else ->
            when (kind) {
                ArtifactFilterKind.IMAGE -> "image/*"
                ArtifactFilterKind.LINK -> "text/uri-list"
                else -> "application/octet-stream"
            }
    }
}

private fun isDangerousArtifactTarget(target: String): Boolean {
    val lower = target.trim().lowercase(Locale.ROOT)
    return lower.isEmpty() ||
        lower.startsWith("javascript:") ||
        lower.startsWith("vbscript:") ||
        lower.startsWith("data:") ||
        lower.startsWith("content:") ||
        lower.startsWith("file:") ||
        lower.any { it.isISOControl() }
}

/**
 * Extracts artifact candidates from assistant markdown (links, images, `/api/files*`, `/api/fs*`,
 * `MEDIA:` tags) and producer tool outputs (`write_file`, `patch`, `image_generate`, `export_report`).
 */
internal fun discoverArtifactsFromMessage(
    markdown: String,
    toolParts: List<Part.Tool> = emptyList(),
    messageId: Long? = null,
): List<DiscoveredArtifactCandidate> {
    val discovered = LinkedHashMap<String, DiscoveredArtifactCandidate>()

    // 1. Producer tool outputs (highest fidelity: includes bytes_written / digest / resolved_path).
    for (part in toolParts) {
        if (part.failed || part.status.lowercase(Locale.ROOT) !in setOf("completed", "done", "ok", "success")) continue
        val toolName = part.name.trim().lowercase(Locale.ROOT)
        if (toolName !in producerToolNames) continue
        val json = runCatching { StrictJsonReader(part.result.trim()).read() as? JSONObject }.getOrNull() ?: continue
        if (json.opt("success") == false || json.opt("verified") == false) continue
        val paths = linkedSetOf<String>()
        listOf("resolved_path", "output_path", "path", "image", "file").forEach { key ->
            (json.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() && isValidWorkspaceRemotePath(it) }?.let(paths::add)
        }
        val modifiedArr = json.optJSONArray("files_modified")
        if (modifiedArr != null) {
            for (i in 0 until modifiedArr.length()) {
                val p = (modifiedArr.opt(i) as? String)?.trim()
                if (!p.isNullOrEmpty() && isValidWorkspaceRemotePath(p)) paths.add(p)
            }
        }
        val bytesWritten =
            (json.opt("bytes_written") as? Number)?.toLong()
                ?: (json.opt("size") as? Number)?.toLong()
        val explicitDigest =
            (json.opt("digest") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: (json.opt("sha256") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: (json.opt("content_hash") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        for (targetPath in paths) {
            if (isDangerousArtifactTarget(targetPath)) continue
            val slug = computeArtifactSlug(targetPath)
            val basename = workspaceFileBasename(targetPath).ifBlank { "file" }
            val kind = classifyArtifactKind(targetPath, ArtifactSourceKind.TOOL_OUTPUT)
            val hash =
                explicitDigest ?: phoneTextDigest(
                    "tool:$toolName:$targetPath:${bytesWritten ?: -1}:${messageId ?: 0}:${part.result}",
                ).take(24)
            discovered[slug] =
                DiscoveredArtifactCandidate(
                    slug = slug,
                    title = basename,
                    kind = kind,
                    sourceKind = ArtifactSourceKind.TOOL_OUTPUT,
                    path = targetPath,
                    mimeType = inferMimeFromTarget(targetPath, kind),
                    sizeBytes = bytesWritten?.takeIf { it >= 0L },
                    contentHash = hash,
                    summary = "由 $toolName 写入",
                )
        }
    }

    // 2. MEDIA: directives
    for (match in mediaTagRegex.findAll(markdown)) {
        val rawPath = match.groupValues[1].trim().trimEnd(')', ']', '.', ',')
        if (isDangerousArtifactTarget(rawPath) || !isValidWorkspaceRemotePath(rawPath)) continue
        val slug = computeArtifactSlug(rawPath)
        if (slug in discovered) continue
        val basename = workspaceFileBasename(rawPath).ifBlank { "media" }
        val kind = classifyArtifactKind(rawPath, ArtifactSourceKind.MEDIA_DIRECTIVE)
        discovered[slug] =
            DiscoveredArtifactCandidate(
                slug = slug,
                title = basename,
                kind = kind,
                sourceKind = ArtifactSourceKind.MEDIA_DIRECTIVE,
                path = rawPath,
                mimeType = inferMimeFromTarget(rawPath, kind),
                contentHash = phoneTextDigest("media:$rawPath:${messageId ?: 0}").take(24),
                summary = "媒体输出",
            )
    }

    // 3. Markdown images ![alt](target)
    for (match in markdownImageRegex.findAll(markdown)) {
        val alt = match.groupValues[1].trim()
        val target = match.groupValues[2].trim()
        if (isDangerousArtifactTarget(target)) continue
        val isApiUrl = isWorkspaceApiFileUrl(target)
        val safeUrl = if (target.startsWith("https://", ignoreCase = true)) isSafeLibraryHttpsUrl(target) else null
        if (!isApiUrl && safeUrl == null && !isValidWorkspaceRemotePath(target)) continue
        val extractedPath =
            when {
                isApiUrl -> extractApiPathParam(target)
                safeUrl == null && !target.startsWith("http", ignoreCase = true) -> target
                else -> null
            }
        val slug = computeArtifactSlug(extractedPath ?: target)
        if (slug in discovered) continue
        val titleSource = extractedPath ?: target.substringBefore('?')
        val title = alt.ifBlank { workspaceFileBasename(titleSource).ifBlank { "图片" } }.take(120)
        discovered[slug] =
            DiscoveredArtifactCandidate(
                slug = slug,
                title = title,
                kind = ArtifactFilterKind.IMAGE,
                sourceKind = if (isApiUrl) ArtifactSourceKind.API_FILE_URL else ArtifactSourceKind.MARKDOWN_IMAGE,
                path = extractedPath,
                url = safeUrl ?: target.takeIf { isApiUrl },
                mimeType = inferMimeFromTarget(titleSource, ArtifactFilterKind.IMAGE),
                contentHash = phoneTextDigest("img:${extractedPath ?: target}:${messageId ?: 0}").take(24),
                summary = "Markdown 图片",
            )
    }

    // 4. Markdown links [label](target) including `/api/files/*`, `/api/fs/*`, and verified HTTPS links
    for (match in markdownLinkRegex.findAll(markdown)) {
        val label = match.groupValues[1].trim()
        val target = match.groupValues[2].trim()
        if (isDangerousArtifactTarget(target)) continue
        val isApiUrl = isWorkspaceApiFileUrl(target)
        val safeUrl = if (target.startsWith("https://", ignoreCase = true)) isSafeLibraryHttpsUrl(target) else null
        if (!isApiUrl && safeUrl == null) continue
        val extractedPath = if (isApiUrl) extractApiPathParam(target) else null
        val slug = computeArtifactSlug(extractedPath ?: target)
        if (slug in discovered) continue
        val sourceKind = if (isApiUrl) ArtifactSourceKind.API_FILE_URL else ArtifactSourceKind.MARKDOWN_LINK
        val kind = classifyArtifactKind(extractedPath ?: target, sourceKind)
        val fallbackTitle =
            extractedPath?.let(::workspaceFileBasename)?.takeIf { it.isNotBlank() }
                ?: runCatching { URI(target).host }.getOrNull().orEmpty().ifBlank { "链接" }
        discovered[slug] =
            DiscoveredArtifactCandidate(
                slug = slug,
                title = label.ifBlank { fallbackTitle }.take(120),
                kind = kind,
                sourceKind = sourceKind,
                path = extractedPath,
                url = safeUrl ?: target.takeIf { isApiUrl },
                mimeType = inferMimeFromTarget(extractedPath ?: target, kind),
                contentHash = phoneTextDigest("link:${extractedPath ?: target}:${messageId ?: 0}").take(24),
                summary = if (isApiUrl) "工作区文件" else "外部链接",
            )
    }

    return discovered.values.toList()
}

private fun extractApiPathParam(rawUrl: String): String? {
    val query = rawUrl.substringAfter('?', "").substringBefore('#')
    if (query.isEmpty()) return null
    for (pair in query.split('&')) {
        val key = pair.substringBefore('=')
        if (key == "path") {
            val rawVal = pair.substringAfter('=', "")
            val decoded = runCatching { java.net.URLDecoder.decode(rawVal, "UTF-8") }.getOrNull() ?: return null
            if (isValidWorkspaceRemotePath(decoded)) return decoded
        }
    }
    return null
}

/**
 * Account-isolated in-chat Artifact discovery & versioned history tracker:
 * - Keyed by `(sessionId, slug)`
 * - Caps: 24 artifacts/session, 20 versions/artifact, 40 sessions
 * - Persistent dismiss-until-rewritten memory across restarts
 */
internal class ArtifactDiscoveryTracker internal constructor(
    private val prefs: SharedPreferences,
    private val accountKey: String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context, accountKey: String) : this(
        prefs = context.accountPreferences("artifact_discovery", accountKey),
        accountKey = accountKey,
    )

    private val lock = Any()
    private val storageKey = botPreferencePrefix(accountKey) + "tracked_artifacts_v1"
    private val bySession = LinkedHashMap<String, LinkedHashMap<String, TrackedArtifact>>()

    init {
        loadLocked()
    }

    fun recordMessage(
        serverOrigin: String,
        serverLabel: String,
        profile: String,
        sessionId: String,
        markdown: String,
        toolParts: List<Part.Tool> = emptyList(),
        messageId: Long? = null,
        timestampMs: Long = clock(),
    ): List<TrackedArtifact> {
        if (sessionId.isBlank() || !nativeProfileName.matches(profile)) return emptyList()
        val candidates = discoverArtifactsFromMessage(markdown, toolParts, messageId)
        if (candidates.isEmpty()) return emptyList()
        return recordCandidates(
            serverOrigin = serverOrigin,
            serverLabel = serverLabel,
            profile = profile,
            sessionId = sessionId,
            candidates = candidates,
            messageId = messageId,
            timestampMs = timestampMs,
        )
    }

    fun recordCandidates(
        serverOrigin: String,
        serverLabel: String,
        profile: String,
        sessionId: String,
        candidates: List<DiscoveredArtifactCandidate>,
        messageId: Long? = null,
        timestampMs: Long = clock(),
    ): List<TrackedArtifact> =
        synchronized(lock) {
            if (sessionId.isBlank() || candidates.isEmpty()) return emptyList()
            val sessionMap = bySession.getOrPut(sessionId) { LinkedHashMap() }
            val updated = mutableListOf<TrackedArtifact>()
            for (candidate in candidates) {
                val existing = sessionMap[candidate.slug]
                val nextArtifact =
                    if (existing == null) {
                        val v1 =
                            ArtifactVersion(
                                versionNumber = 1,
                                contentHash = candidate.contentHash,
                                timestampMs = timestampMs,
                                sizeBytes = candidate.sizeBytes,
                                messageId = messageId,
                                sourceKind = candidate.sourceKind,
                                path = candidate.path,
                                url = candidate.url,
                                summary = candidate.summary,
                            )
                        TrackedArtifact(
                            sessionId = sessionId,
                            slug = candidate.slug,
                            title = candidate.title,
                            kind = candidate.kind,
                            serverOrigin = serverOrigin,
                            serverLabel = serverLabel,
                            profile = profile,
                            path = candidate.path,
                            url = candidate.url,
                            mimeType = candidate.mimeType,
                            versions = listOf(v1),
                        )
                    } else if (existing.latest.contentHash == candidate.contentHash) {
                        // Identical content rewrite: do not inflate version history or revive dismissed card.
                        existing
                    } else {
                        val nextNum = existing.latestVersionNumber + 1
                        val nextVersion =
                            ArtifactVersion(
                                versionNumber = nextNum,
                                contentHash = candidate.contentHash,
                                timestampMs = timestampMs,
                                sizeBytes = candidate.sizeBytes ?: existing.latest.sizeBytes,
                                messageId = messageId,
                                sourceKind = candidate.sourceKind,
                                path = candidate.path ?: existing.path,
                                url = candidate.url ?: existing.url,
                                summary = candidate.summary.ifBlank { "第 $nextNum 版更新" },
                            )
                        val trimmedVersions = (existing.versions + nextVersion).takeLast(MAX_VERSIONS_PER_ARTIFACT)
                        // Rewriting automatically clears the previous dismissal so the discovery card resurfaces.
                        existing.copy(
                            title = candidate.title.ifBlank { existing.title },
                            kind = candidate.kind,
                            serverOrigin = serverOrigin,
                            serverLabel = serverLabel,
                            profile = profile,
                            path = candidate.path ?: existing.path,
                            url = candidate.url ?: existing.url,
                            mimeType = candidate.mimeType.ifBlank { existing.mimeType },
                            versions = trimmedVersions,
                            dismissedAtVersion = null,
                            dismissedContentHash = null,
                        )
                    }
                sessionMap[candidate.slug] = nextArtifact
                updated.add(nextArtifact)
            }
            enforceCapsLocked()
            persistLocked()
            updated
        }

    fun dismiss(
        sessionId: String,
        slug: String,
    ): Boolean =
        synchronized(lock) {
            val sessionMap = bySession[sessionId] ?: return false
            val existing = sessionMap[slug] ?: return false
            sessionMap[slug] =
                existing.copy(
                    dismissedAtVersion = existing.latestVersionNumber,
                    dismissedContentHash = existing.latest.contentHash,
                )
            persistLocked()
            true
        }

    fun restoreDismissed(
        sessionId: String,
        slug: String,
    ): Boolean =
        synchronized(lock) {
            val sessionMap = bySession[sessionId] ?: return false
            val existing = sessionMap[slug] ?: return false
            if (existing.dismissedAtVersion == null) return false
            sessionMap[slug] = existing.copy(dismissedAtVersion = null, dismissedContentHash = null)
            persistLocked()
            true
        }

    fun artifactsForSession(
        sessionId: String,
        filter: ArtifactFilterKind = ArtifactFilterKind.ALL,
        visibleOnly: Boolean = false,
    ): List<TrackedArtifact> =
        synchronized(lock) {
            bySession[sessionId]
                ?.values
                ?.asSequence()
                ?.filter { filter == ArtifactFilterKind.ALL || it.kind == filter }
                ?.filter { !visibleOnly || it.isCardVisible }
                ?.sortedByDescending { it.updatedAtMs }
                ?.toList()
                .orEmpty()
        }

    fun visibleDiscoveryCards(sessionId: String): List<TrackedArtifact> =
        artifactsForSession(sessionId, filter = ArtifactFilterKind.ALL, visibleOnly = true)

    fun allTrackedArtifacts(
        filter: ArtifactFilterKind = ArtifactFilterKind.ALL,
        query: String = "",
    ): List<TrackedArtifact> {
        val needle = query.trim().lowercase(Locale.ROOT)
        return synchronized(lock) {
            bySession.values
                .asSequence()
                .flatMap { it.values.asSequence() }
                .filter { filter == ArtifactFilterKind.ALL || it.kind == filter }
                .filter { item ->
                    needle.isEmpty() ||
                        item.title.lowercase(Locale.ROOT).contains(needle) ||
                        item.slug.lowercase(Locale.ROOT).contains(needle) ||
                        item.path?.lowercase(Locale.ROOT)?.contains(needle) == true ||
                        item.profile.lowercase(Locale.ROOT).contains(needle)
                }.sortedByDescending { it.updatedAtMs }
                .toList()
        }
    }

    fun get(
        sessionId: String,
        slug: String,
    ): TrackedArtifact? = synchronized(lock) { bySession[sessionId]?.get(slug) }

    fun removeSession(sessionId: String) {
        synchronized(lock) {
            if (bySession.remove(sessionId) != null) persistLocked()
        }
    }

    fun clearAll() {
        synchronized(lock) {
            bySession.clear()
            persistLocked()
        }
    }

    private fun enforceCapsLocked() {
        // 1. Cap artifacts per session at 24 (evict oldest updated first).
        for ((_, map) in bySession) {
            if (map.size > MAX_ARTIFACTS_PER_SESSION) {
                val keepSlugs =
                    map.values
                        .sortedByDescending { it.updatedAtMs }
                        .take(MAX_ARTIFACTS_PER_SESSION)
                        .mapTo(HashSet()) { it.slug }
                map.entries.removeAll { it.key !in keepSlugs }
            }
        }
        // 2. Cap distinct sessions at 40 (evict oldest session first).
        if (bySession.size > MAX_TRACKED_ARTIFACT_SESSIONS) {
            val keepSessions =
                bySession.entries
                    .sortedByDescending { (_, map) -> map.values.maxOfOrNull { it.updatedAtMs } ?: 0L }
                    .take(MAX_TRACKED_ARTIFACT_SESSIONS)
                    .mapTo(HashSet()) { it.key }
            bySession.entries.removeAll { it.key !in keepSessions }
        }
    }

    private fun persistLocked() {
        val sessionsArr = JSONArray()
        for ((sessionId, map) in bySession) {
            val artifactsArr = JSONArray()
            for (artifact in map.values) {
                val versionsArr = JSONArray()
                for (v in artifact.versions) {
                    versionsArr.put(
                        JSONObject()
                            .put("v", v.versionNumber)
                            .put("hash", v.contentHash)
                            .put("ts", v.timestampMs)
                            .apply { v.sizeBytes?.let { put("size", it) } }
                            .apply { v.messageId?.let { put("msg_id", it) } }
                            .put("src", v.sourceKind.wireValue)
                            .apply { v.path?.let { put("path", it) } }
                            .apply { v.url?.let { put("url", it) } }
                            .put("summary", v.summary),
                    )
                }
                artifactsArr.put(
                    JSONObject()
                        .put("slug", artifact.slug)
                        .put("title", artifact.title)
                        .put("kind", artifact.kind.wireValue)
                        .put("origin", artifact.serverOrigin)
                        .put("server_label", artifact.serverLabel)
                        .put("profile", artifact.profile)
                        .apply { artifact.path?.let { put("path", it) } }
                        .apply { artifact.url?.let { put("url", it) } }
                        .put("mime", artifact.mimeType)
                        .put("versions", versionsArr)
                        .apply { artifact.dismissedAtVersion?.let { put("dismissed_v", it) } }
                        .apply { artifact.dismissedContentHash?.let { put("dismissed_hash", it) } },
                )
            }
            sessionsArr.put(
                JSONObject()
                    .put("session_id", sessionId)
                    .put("artifacts", artifactsArr),
            )
        }
        prefs.edit().putString(storageKey, sessionsArr.toString()).apply()
    }

    private fun loadLocked() {
        val raw = prefs.getString(storageKey, null) ?: return
        val sessionsArr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        for (sIdx in 0 until sessionsArr.length()) {
            val sObj = sessionsArr.optJSONObject(sIdx) ?: continue
            val sessionId = sObj.optString("session_id").trim()
            if (sessionId.isEmpty()) continue
            val artifactsArr = sObj.optJSONArray("artifacts") ?: continue
            val map = LinkedHashMap<String, TrackedArtifact>()
            for (aIdx in 0 until artifactsArr.length()) {
                val aObj = artifactsArr.optJSONObject(aIdx) ?: continue
                val slug = aObj.optString("slug").trim()
                val profile = aObj.optString("profile").trim()
                if (slug.isEmpty() || profile.isEmpty()) continue
                val vArr = aObj.optJSONArray("versions") ?: continue
                val versions =
                    buildList {
                        for (vIdx in 0 until vArr.length()) {
                            val vObj = vArr.optJSONObject(vIdx) ?: continue
                            val num = vObj.optInt("v", 0)
                            val hash = vObj.optString("hash").trim()
                            if (num <= 0 || hash.isEmpty()) continue
                            val srcWire = vObj.optString("src")
                            val src =
                                ArtifactSourceKind.entries.firstOrNull { it.wireValue == srcWire }
                                    ?: ArtifactSourceKind.TOOL_OUTPUT
                            add(
                                ArtifactVersion(
                                    versionNumber = num,
                                    contentHash = hash,
                                    timestampMs = vObj.optLong("ts", 0L),
                                    sizeBytes = if (vObj.has("size")) vObj.optLong("size") else null,
                                    messageId = if (vObj.has("msg_id")) vObj.optLong("msg_id") else null,
                                    sourceKind = src,
                                    path = vObj.optString("path").takeIf { it.isNotBlank() },
                                    url = vObj.optString("url").takeIf { it.isNotBlank() },
                                    summary = vObj.optString("summary", ""),
                                ),
                            )
                        }
                    }.takeLast(MAX_VERSIONS_PER_ARTIFACT)
                if (versions.isEmpty()) continue
                val kindWire = aObj.optString("kind")
                val kind =
                    ArtifactFilterKind.entries.firstOrNull { it.wireValue == kindWire }
                        ?: ArtifactFilterKind.FILE
                map[slug] =
                    TrackedArtifact(
                        sessionId = sessionId,
                        slug = slug,
                        title = aObj.optString("title", slug),
                        kind = kind,
                        serverOrigin = aObj.optString("origin", ""),
                        serverLabel = aObj.optString("server_label", ""),
                        profile = profile,
                        path = aObj.optString("path").takeIf { it.isNotBlank() },
                        url = aObj.optString("url").takeIf { it.isNotBlank() },
                        mimeType = aObj.optString("mime", ""),
                        versions = versions,
                        dismissedAtVersion = if (aObj.has("dismissed_v")) aObj.optInt("dismissed_v") else null,
                        dismissedContentHash = aObj.optString("dismissed_hash").takeIf { it.isNotBlank() },
                    )
            }
            if (map.isNotEmpty()) bySession[sessionId] = map
        }
        enforceCapsLocked()
    }
}
