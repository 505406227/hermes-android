package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
    REPORT_EXPORT("report_export"),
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
    val originHash: String? = null,
    val savedVersion: String? = null,
) {
    val edited get() = originHash != null
}

internal enum class FileArea(
    val label: String,
) {
    Workspace("Bot 工作区"),
    Managed("实例文件"),
}

/** A physical history is scoped by the issuer, not by the foreground conversation. */
@Immutable
internal data class ArtifactSession(
    val account: String,
    val server: String,
    val profile: String,
    val sessionId: String,
) {
    val valid: Boolean
        get() =
            account.isNotBlank() &&
                server.isNotBlank() &&
                !server.endsWith('/') &&
                nativeProfileName.matches(profile) &&
                profile !in setOf("all", "current") &&
                validatePhysicalSessionIdForMutation(sessionId) == null &&
                sessionId.sessionProfile() == null &&
                !sessionId.startsWith("group:")

    fun ownedBy(owner: TaskOwner?): Boolean =
        owner != null &&
            owner.account == account &&
            owner.server.trimEnd('/') == server &&
            owner.profile == profile &&
            owner.peerRevision == null
}

internal fun TaskOwner.artifactScope(sessionId: String): ArtifactSession = ArtifactSession(account, server.trimEnd('/'), profile, sessionId)

@Immutable
internal data class TrackedArtifact(
    val scope: ArtifactSession,
    val slug: String,
    val title: String,
    val kind: ArtifactFilterKind,
    val serverLabel: String = "",
    val area: FileArea = FileArea.Workspace,
    val path: String? = null,
    val url: String? = null,
    val mimeType: String = "",
    val versions: List<ArtifactVersion>,
    val dismissedAtVersion: Int? = null,
    val dismissedContentHash: String? = null,
    val indexOwner: String = "",
) {
    val sessionId get() = scope.sessionId
    val profile get() = scope.profile
    val serverOrigin get() = scope.server
    val key get() =
        if (indexOwner.isEmpty()) {
            taskKey(scope.account, serverOrigin, profile, sessionId, slug)
        } else {
            taskKey(scope.account, serverOrigin, profile, sessionId, slug, indexOwner)
        }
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
                profile,
                path?.let { area.label },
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
    val area: FileArea = FileArea.Workspace,
    val sourceRow: Long? = null,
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
    val suffix = phoneTextDigest(rawIdentifier.trim()).take(24)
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
    val ext =
        target
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('.', "")
            .lowercase(Locale.ROOT)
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
    scope: ArtifactSession? = null,
): List<DiscoveredArtifactCandidate> {
    val discovered = LinkedHashMap<String, DiscoveredArtifactCandidate>()

    // 1. Producer tool outputs (highest fidelity: includes bytes_written / digest / resolved_path).
    for (part in toolParts) {
        if (part.failed ||
            part.truncated ||
            part.device != null ||
            part.awaitsDevice ||
            part.status.lowercase(Locale.ROOT) !in setOf("completed", "done", "ok", "success")
        ) {
            continue
        }
        val toolName = part.name.trim().lowercase(Locale.ROOT)
        if (toolName !in producerToolNames) continue
        val json = runCatching { StrictJsonReader(part.result.trim()).read() as? JSONObject }.getOrNull() ?: continue
        val row = part.serverMessageId ?: messageId
        if (json.has("device") ||
            json.has("is_error") &&
            json.opt("is_error") != false ||
            json.has("ref") &&
            json.optJSONObject("ref") == null ||
            listOfNotNull(json, json.optJSONObject("ref")).any { node ->
                node.has("profile") &&
                    node.opt("profile") != scope?.profile ||
                    node.has("session_id") &&
                    node.opt("session_id") != scope?.sessionId ||
                    node.has("message_id") &&
                    node.nativeInteger("message_id") != row ||
                    node.has("success") &&
                    node.opt("success") != true ||
                    node.has("ok") &&
                    node.opt("ok") != true ||
                    node.has("verified") &&
                    node.opt("verified") != true
            } ||
            listOf("written", "accepted").any { key -> json.has(key) && json.opt(key) != true } ||
            json.has("error") &&
            !json.isNull("error") &&
            json.opt("error") !in listOf(false, "") ||
            json.opt("status")?.let { it !in setOf("success", "completed", "ok", "done") } == true
        ) {
            continue
        }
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
                    "tool:$toolName:$targetPath:${bytesWritten ?: -1}:${row ?: 0}:${part.result}",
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
                    sourceRow = row,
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
        if (isApiUrl && !matchesArtifactOwner(target, scope)) continue
        val safeUrl = if (target.startsWith("https://", ignoreCase = true)) isSafeLibraryHttpsUrl(target) else null
        if (!isApiUrl && safeUrl == null && (!isValidWorkspaceRemotePath(target) || "://" in target)) continue
        val extractedPath =
            when {
                isApiUrl -> extractApiPathParam(target)
                safeUrl == null && !target.startsWith("http", ignoreCase = true) -> target
                else -> null
            }
        if (isApiUrl && extractedPath == null) continue
        val area =
            if (isApiUrl &&
                "/api/files/" in target.substringBefore('?') &&
                !target.substringBefore('?').endsWith("/stream")
            ) {
                FileArea.Managed
            } else {
                FileArea.Workspace
            }
        val slug = computeArtifactSlug(if (area == FileArea.Managed) "managed:$extractedPath" else extractedPath ?: target)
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
                url = safeUrl.takeUnless { isApiUrl },
                area = area,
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
        if (isApiUrl && !matchesArtifactOwner(target, scope)) continue
        val safeUrl = if (target.startsWith("https://", ignoreCase = true)) isSafeLibraryHttpsUrl(target) else null
        if (!isApiUrl && safeUrl == null) continue
        val extractedPath = if (isApiUrl) extractApiPathParam(target) else null
        if (isApiUrl && extractedPath == null) continue
        val area =
            if (isApiUrl &&
                "/api/files/" in target.substringBefore('?') &&
                !target.substringBefore('?').endsWith("/stream")
            ) {
                FileArea.Managed
            } else {
                FileArea.Workspace
            }
        val slug = computeArtifactSlug(if (area == FileArea.Managed) "managed:$extractedPath" else extractedPath ?: target)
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
                url = safeUrl.takeUnless { isApiUrl },
                area = area,
                mimeType = inferMimeFromTarget(extractedPath ?: target, kind),
                contentHash = phoneTextDigest("link:${extractedPath ?: target}:${messageId ?: 0}").take(24),
                summary = if (isApiUrl) "工作区文件" else "外部链接",
            )
    }

    return discovered.values.toList()
}

private fun matchesArtifactOwner(
    url: String,
    scope: ArtifactSession?,
): Boolean {
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (uri.rawAuthority != null || uri.scheme != null) {
        val server = scope?.let { runCatching { URI(it.server) }.getOrNull() } ?: return false
        if (uri.scheme != server.scheme || uri.host != server.host || uri.port != server.port) return false
    }
    val path = uri.rawPath
    val route = path.removePrefix("/p/${scope?.profile}")
    if (route !in
        setOf(
            "/api/files/read",
            "/api/files/download",
            "/api/files/stream",
            "/api/fs/read-text",
            "/api/fs/download",
            "/api/fs/read-data-url",
        )
    ) {
        return false
    }
    val seen = mutableSetOf<String>()
    for (pair in uri.rawQuery.orEmpty().split('&')) {
        val key = pair.substringBefore('=')
        val value = runCatching { java.net.URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8") }.getOrNull() ?: return false
        if (!seen.add(key)) return false
        when (key) {
            "path" -> if (!isValidWorkspaceRemotePath(value)) return false
            "profile" -> if (value != scope?.profile) return false
            "session_id" -> if (value != scope?.sessionId) return false
            else -> return false
        }
    }
    return "path" in seen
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
 * Old session-only records could contain another Bot's versions. Keep that input intact, but
 * rebuild from authorized history instead of assigning its contents to the last person who wrote.
 * The cache contains discovery metadata only. A retained result lives in LibraryArtifactIndex.
 */
internal class ArtifactDiscoveryTracker internal constructor(
    private val prefs: SharedPreferences,
    private val accountKey: String,
    private val clock: () -> Long = System::currentTimeMillis,
    private val evidence: DeliveryEvidence? = null,
    private val reviews: DeliveryEvidence? = null,
    private val libraryPrefs: SharedPreferences? = null,
) {
    constructor(context: Context, accountKey: String) : this(
        prefs = context.accountPreferences("artifact_discovery", accountKey),
        accountKey = accountKey,
        evidence = DeliveryEvidence(context, accountKey, "artifact-sessions"),
        reviews = DeliveryEvidence(context, accountKey, "library-owners"),
        libraryPrefs = context.accountPreferences("library_artifacts", accountKey),
    )

    private val storageKey = botPreferencePrefix(accountKey) + "tracked_artifacts_v2"
    private val bySession = LinkedHashMap<ArtifactSession, LinkedHashMap<String, TrackedArtifact>>()

    private data class Receipt(
        val id: String,
        val owner: String,
    )

    private val receipts = mutableMapOf<ArtifactSession, Receipt>()
    private val ownerRevision = libraryPrefs?.let { ArtifactStoreRevision.of(it, botPreferencePrefix(accountKey) + "items_v1") }
    private val owners = mutableMapOf<String, String?>()
    private var readOwners = -1L
    private val changes = ArtifactStoreRevision.of(prefs, storageKey)
    private var loaded = -1L
    val revision get() = changes.observable

    private fun ArtifactSession.evidenceKey() = taskKey(server, profile, sessionId)

    // Same lock order as the confirmation transaction, including the retained() callback.
    private inline fun <T> withLocks(block: () -> T): T =
        synchronized(libraryPrefs ?: prefs) {
            synchronized(prefs) { block() }
        }

    private inline fun <T> withTracker(block: () -> T): T =
        withLocks {
            if (loaded != changes.value) {
                val old = bySession.toMap()
                val grants = receipts.toMap()
                bySession.clear()
                receipts.clear()
                loadLocked()
                // Do not invalidate unrelated, still-open editors when a different
                // profile disappears. Never reuse a reference across a new receipt.
                for ((scope, entries) in bySession) {
                    val previous = old[scope] ?: continue
                    if (receipts[scope] != grants[scope]) continue
                    for ((slug, row) in entries) previous[slug]?.takeIf { it == row }?.let { entries[slug] = it }
                }
                loaded = changes.value
            }
            block()
        }

    private fun currentOwner(profile: String): String? {
        if (ownerRevision != null) {
            if (readOwners != ownerRevision.value) {
                owners.clear()
                readOwners = ownerRevision.value
            }
            if (profile in owners) return owners[profile]
        }
        if (reviews?.matches("review:$profile", "v1") == true) return null
        val raw = libraryPrefs?.getString(botPreferencePrefix(accountKey) + "library_owners_v1", null)
        val tag =
            if (raw == null) {
                ""
            } else {
                runCatching {
                    val tags = JSONObject(raw)
                    if (tags.has(profile)) tags.opt(profile) as? String else ""
                }.getOrNull() ?: return null
            }
        return verifiedArtifactOwner(profile, tag, reviews).also { owners[profile] = it }
    }

    private fun pending(scope: ArtifactSession): Boolean {
        val owner = currentOwner(scope.profile) ?: return true
        return receipts[scope]?.owner != owner
    }

    fun reviewChanged(
        server: String,
        profile: String,
    ) = synchronized(prefs) {
        changes.readers.remove(server.trimEnd('/') to profile)
        changes.invalidate()
    }

    fun capture(scope: ArtifactSession): DeliveryPermission =
        withLocks {
            if (scope.account != accountKey || !scope.valid) return { false }
            val owner = currentOwner(scope.profile) ?: return { false }
            val key = scope.server to scope.profile
            val ticket = changes.readers.getOrPut(key) { Any() }
            return@withLocks { withLocks { changes.readers[key] === ticket && currentOwner(scope.profile) == owner } }
        }

    private data class Discovery(
        val candidates: List<DiscoveredArtifactCandidate>,
        val messageId: Long?,
        val timestampMs: Long,
        val owner: String = "",
    )

    /** Parse outside composition, commit only if this exact activity, grant and history survived. */
    suspend fun observe(
        scope: ArtifactSession,
        serverLabel: String,
        messages: List<ChatMsg>,
        current: DeliveryPermission,
    ): List<TrackedArtifact> {
        if (scope.account != accountKey || !scope.valid || !current()) return emptyList()
        val retained = capture(scope)
        val history = profileSessionKey(scope.profile, scope.sessionId)
        val changes =
            withContext(Dispatchers.Default) {
                messages.mapNotNull { row ->
                    if (row.role != "assistant" || row.nativeFailure != null || !row.completedReply) return@mapNotNull null
                    val owner = row.sourceOwner.orEmpty()
                    if (!row.matchesArtifactSource(history, owner)) return@mapNotNull null
                    val messageId = row.serverId?.takeIf { it > 0 }
                    val tools =
                        row.parts.filterIsInstance<Part.Tool>().filter {
                            (it.serverMessageId ?: 0L) > 0L && it.serverMessageId == messageId
                        }
                    val candidates = discoverArtifactsFromMessage(if (messageId == null) "" else row.plainText, tools, messageId, scope)
                    if (candidates.isEmpty()) null else Discovery(candidates, messageId, row.sentAt.coerceAtLeast(0L), owner)
                }
            }
        if (changes.isEmpty() || !current()) return emptyList()
        return record(scope, serverLabel, changes, fromHistory = true, retained = retained)
    }

    fun recordVerifiedTools(
        scope: ArtifactSession,
        label: String,
        tools: List<Part.Tool>,
        retained: DeliveryPermission = { true },
    ): List<TrackedArtifact> {
        val history = profileSessionKey(scope.profile, scope.sessionId)
        val rows =
            tools.mapNotNull { part ->
                val owner = part.sourceOwner.orEmpty()
                if (!part.matchesArtifactSource(history, owner)) return@mapNotNull null
                val id = part.serverMessageId?.takeIf { it > 0L } ?: return@mapNotNull null
                Discovery(discoverArtifactsFromMessage("", listOf(part), id, scope), id, clock(), owner)
            }
        return record(scope, label, rows, fromHistory = true, retained = retained)
    }

    fun recordMessage(
        scope: ArtifactSession,
        serverLabel: String,
        markdown: String,
        toolParts: List<Part.Tool> = emptyList(),
        messageId: Long? = null,
        timestampMs: Long = clock(),
    ): List<TrackedArtifact> {
        val history = profileSessionKey(scope.profile, scope.sessionId)
        if (toolParts.any { !it.matchesArtifactSource(history, "") }) return emptyList()
        return recordCandidates(
            scope,
            serverLabel,
            discoverArtifactsFromMessage(markdown, toolParts, messageId, scope),
            messageId,
            timestampMs,
        )
    }

    fun recordCandidates(
        scope: ArtifactSession,
        serverLabel: String,
        candidates: List<DiscoveredArtifactCandidate>,
        messageId: Long? = null,
        timestampMs: Long = clock(),
        source: TrackedArtifact? = null,
        retained: DeliveryPermission = { true },
    ): List<TrackedArtifact> {
        if (source == null) {
            if (candidates.any { it.sourceKind == ArtifactSourceKind.REPORT_EXPORT }) return emptyList()
        } else if (source.scope != scope || candidates.any { it.sourceKind != ArtifactSourceKind.REPORT_EXPORT }) {
            return emptyList()
        }
        val row = Discovery(candidates, messageId, timestampMs, source?.indexOwner.orEmpty())
        return record(scope, serverLabel, listOf(row), fromHistory = false) {
            retained() && (source == null || get(scope, source.slug) === source)
        }
    }

    private fun record(
        scope: ArtifactSession,
        serverLabel: String,
        changes: List<Discovery>,
        fromHistory: Boolean,
        retained: DeliveryPermission,
    ): List<TrackedArtifact> =
        withTracker {
            if (scope.account != accountKey || !scope.valid || !retained()) return emptyList()
            val owner = currentOwner(scope.profile) ?: return emptyList()
            val sameReceipt = receipts[scope]?.owner == owner
            val accepted = changes.filter { it.candidates.isNotEmpty() && it.owner == owner }
            if (accepted.isEmpty()) return emptyList()
            if (!sameReceipt) {
                bySession.remove(scope)
                receipts.remove(scope)
            }
            val sessionMap = bySession.getOrPut(scope) { LinkedHashMap() }
            val updated = linkedMapOf<String, TrackedArtifact>()
            for ((candidates, messageId, timestampMs) in accepted) {
                for (candidate in candidates) {
                    if (candidate.slug.isBlank() || candidate.contentHash.isBlank()) continue
                    val sourceRow = candidate.sourceRow ?: messageId
                    val existing = sessionMap[candidate.slug]
                    if (existing != null) {
                        if (existing.latest.contentHash == candidate.contentHash ||
                            existing.area != candidate.area ||
                            existing.path != candidate.path ||
                            existing.url != candidate.url
                        ) {
                            continue
                        }
                        // A later assistant answer often points at the same file. A link
                        // cannot replace a verified tool receipt, export or phone edit.
                        val tool = candidate.sourceKind == ArtifactSourceKind.TOOL_OUTPUT
                        val receipt = existing.latest.sourceKind == ArtifactSourceKind.TOOL_OUTPUT
                        val output = candidate.sourceKind == ArtifactSourceKind.REPORT_EXPORT
                        val published = existing.latest.sourceKind == ArtifactSourceKind.REPORT_EXPORT
                        if (!tool && !output && (receipt || published || existing.latest.edited)) continue
                        val stronger =
                            tool &&
                                !receipt &&
                                !published &&
                                !existing.latest.edited &&
                                existing.versions.none { it.sourceKind == ArtifactSourceKind.TOOL_OUTPUT }
                        if (fromHistory && !stronger) {
                            // A pull of the same or an older page must never revive a dismissed card.
                            val lastRow = existing.versions.asReversed().firstNotNullOfOrNull { it.messageId }
                            if (lastRow != null && sourceRow != null && sourceRow <= lastRow) continue
                            if (existing.latest.messageId == null && timestampMs <= existing.updatedAtMs) continue
                        }
                    }
                    val next = (existing?.latestVersionNumber ?: 0) + 1
                    val version =
                        ArtifactVersion(
                            next,
                            candidate.contentHash,
                            timestampMs,
                            candidate.sizeBytes,
                            sourceRow,
                            candidate.sourceKind,
                            candidate.path,
                            candidate.url,
                            candidate.summary,
                        )
                    val item =
                        TrackedArtifact(
                            scope = scope,
                            slug = candidate.slug,
                            title = candidate.title,
                            kind = candidate.kind,
                            serverLabel = serverLabel,
                            area = candidate.area,
                            path = candidate.path,
                            url = candidate.url,
                            mimeType = candidate.mimeType,
                            versions = (existing?.versions.orEmpty() + version).takeLast(MAX_VERSIONS_PER_ARTIFACT),
                            indexOwner = owner,
                        )
                    sessionMap[candidate.slug] = item
                    updated[candidate.slug] = item
                }
            }
            if (updated.isNotEmpty()) {
                if (!sameReceipt) {
                    // Issue only for material admitted above. Persisting an unrelated edit
                    // must never renew a missing receipt or stamp a stale session.
                    val receipt =
                        Receipt(
                            java.util.UUID
                                .randomUUID()
                                .toString(),
                            owner,
                        )
                    if (evidence?.grant(scope.evidenceKey(), receipt.id) == false) {
                        bySession.remove(scope)
                        return emptyList()
                    }
                    receipts[scope] = receipt
                }
                enforceCapsLocked()
                persistLocked()
            } else if (sessionMap.isEmpty()) {
                bySession.remove(scope)
            }
            updated.values.filter { get(scope, it.slug) === it }
        }

    /** Keep the original message proof for authorization and a digest for the
     * verified phone edit. Never persist editor text, local URIs or a draft. */
    fun recordEdit(
        item: TrackedArtifact,
        digest: String,
        size: Long,
        savedVersion: String?,
    ): TrackedArtifact? =
        withTracker {
            if (pending(item.scope)) return null
            val map = bySession[item.scope] ?: return null
            if (map[item.slug] !== item ||
                item.path == null ||
                item.latest.messageId == null ||
                item.latest.sourceKind == ArtifactSourceKind.REPORT_EXPORT ||
                digest.isBlank() ||
                size < 0 ||
                savedVersion == null
            ) {
                return null
            }
            val version =
                item.latest.copy(
                    versionNumber = item.latestVersionNumber + 1,
                    timestampMs = clock(),
                    sizeBytes = size,
                    contentHash = digest,
                    originHash = item.latest.originHash ?: item.latest.contentHash,
                    savedVersion = savedVersion,
                    summary = "在手机上编辑",
                )
            val next =
                item.copy(
                    versions = (item.versions + version).takeLast(MAX_VERSIONS_PER_ARTIFACT),
                    dismissedAtVersion = null,
                    dismissedContentHash = null,
                )
            map[item.slug] = next
            persistLocked()
            next
        }

    /** A late tap must not dismiss a replacement version. */
    fun setDismissed(
        item: TrackedArtifact,
        hidden: Boolean,
    ): Boolean =
        withTracker {
            if (pending(item.scope)) return false
            val map = bySession[item.scope] ?: return false
            if (map[item.slug] !== item || item.isDismissedForCurrentVersion == hidden) return false
            map[item.slug] =
                item.copy(
                    dismissedAtVersion = item.latestVersionNumber.takeIf { hidden },
                    dismissedContentHash = item.latest.contentHash.takeIf { hidden },
                )
            persistLocked(durable = true)
        }

    fun artifactsForSession(
        scope: ArtifactSession,
        filter: ArtifactFilterKind = ArtifactFilterKind.ALL,
        visibleOnly: Boolean = false,
    ): List<TrackedArtifact> =
        withTracker {
            if (pending(scope)) return emptyList()
            bySession[scope]
                ?.values
                ?.asSequence()
                ?.filter { filter == ArtifactFilterKind.ALL || it.kind == filter }
                ?.filter { !visibleOnly || it.isCardVisible }
                ?.sortedByDescending { it.updatedAtMs }
                ?.toList()
                .orEmpty()
        }

    fun visibleDiscoveryCards(scope: ArtifactSession): List<TrackedArtifact> =
        artifactsForSession(scope, filter = ArtifactFilterKind.ALL, visibleOnly = true)

    fun allTrackedArtifacts(
        allowed: (ArtifactSession) -> Boolean,
        filter: ArtifactFilterKind = ArtifactFilterKind.ALL,
        query: String = "",
    ): List<TrackedArtifact> {
        val needle = query.trim().lowercase(Locale.ROOT)
        return withTracker {
            bySession.entries
                .asSequence()
                .filter { !pending(it.key) && allowed(it.key) }
                .flatMap { it.value.values.asSequence() }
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
        scope: ArtifactSession,
        slug: String,
    ): TrackedArtifact? =
        withTracker {
            if (pending(scope)) null else bySession[scope]?.get(slug)
        }

    fun current(
        item: TrackedArtifact,
        owner: TaskOwner?,
    ): Boolean = item.scope.ownedBy(owner) && get(item.scope, item.slug) === item

    fun removeSessions(
        server: String,
        profile: String,
        sessionIds: Set<String>,
    ) = removeMatching { it.server == server.trimEnd('/') && it.profile == profile && it.sessionId in sessionIds }

    fun retainProfiles(
        server: String,
        profiles: Set<String>,
    ) = withTracker {
        val origin = server.trimEnd('/')
        changes.readers.keys.removeAll { it.first == origin && it.second !in profiles }
        removeMatching { it.server == origin && it.profile !in profiles }
    }

    fun revoke(
        server: String,
        profile: String,
        sessionId: String?,
    ) = withTracker {
        val origin = server.trimEnd('/')
        if (sessionId == null) changes.readers.remove(origin to profile)
        removeMatching { it.server == origin && it.profile == profile && (sessionId == null || it.sessionId == sessionId) }
    }

    /** Stage a fresh read of the raw session list, including the cards hidden by this
     * review. Invalidate file receipts only after both preferences commits succeed. */
    fun stageRemoval(
        server: String,
        profile: String,
        transaction: PreferenceChanges,
    ): Boolean =
        synchronized(prefs) {
            val raw = prefs.getString(storageKey, null) ?: return true
            val sessions = runCatching { JSONArray(raw) }.getOrNull() ?: return false
            val origin = server.trimEnd('/')
            val removed = mutableSetOf<String>()
            val keep = JSONArray()
            for (index in 0 until sessions.length()) {
                val row = sessions.optJSONObject(index) ?: return false
                if (row.optString("origin") == origin && row.optString("profile") == profile) {
                    removed.add(taskKey(origin, profile, row.optString("session_id")))
                } else {
                    keep.put(row)
                }
            }
            if (removed.isNotEmpty()) {
                transaction.stage(prefs, mapOf(storageKey to keep.toString())) {
                    removed.forEach { evidence?.revoke(it) }
                    reviewChanged(origin, profile)
                }
            }
            true
        }

    private fun removeMatching(matches: (ArtifactSession) -> Boolean) {
        withTracker {
            val removed = bySession.keys.filter(matches)
            if (removed.isEmpty() && !changes.retryRevocation) return
            removed.forEach { scope ->
                bySession.remove(scope)
                receipts.remove(scope)
                evidence?.revoke(scope.evidenceKey())
            }
            persistLocked(durable = true)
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
            receipts.keys.filter { it !in keepSessions }.forEach {
                receipts.remove(it)
                evidence?.revoke(it.evidenceKey())
            }
        }
    }

    private fun persistLocked(durable: Boolean = false): Boolean {
        val sessionsArr = JSONArray()
        for ((scope, map) in bySession) {
            val receipt = receipts[scope] ?: continue
            val artifactsArr = JSONArray()
            for (artifact in map.values) {
                val versionsArr = JSONArray()
                for (v in artifact.versions) {
                    versionsArr.put(
                        JSONObject()
                            .put("v", v.versionNumber)
                            .put("hash", v.contentHash)
                            .apply { v.originHash?.let { put("origin_hash", it) } }
                            .apply { v.savedVersion?.let { put("saved_version", it) } }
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
                        .put("area", artifact.area.name)
                        .put("server_label", artifact.serverLabel)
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
                    .put("origin", scope.server)
                    .put("profile", scope.profile)
                    .put("session_id", scope.sessionId)
                    .put("receipt", receipt.id)
                    .apply { if (receipt.owner.isNotEmpty()) put("index_owner", receipt.owner) }
                    .put("artifacts", artifactsArr),
            )
        }
        val json = sessionsArr.toString()
        if (durable || changes.retryRevocation) {
            changes.retryRevocation = !prefs.commitRevocation { putString(storageKey, json) }
        } else {
            prefs.edit().putString(storageKey, json).apply()
        }
        changes.invalidate()
        loaded = changes.value
        return !changes.retryRevocation
    }

    private fun loadLocked() {
        val raw = prefs.getString(storageKey, null) ?: return
        val sessionsArr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        for (sIdx in 0 until sessionsArr.length()) {
            val sObj = sessionsArr.optJSONObject(sIdx) ?: continue
            val sessionId = sObj.optString("session_id").trim()
            val profile = sObj.optString("profile")
            val scope = ArtifactSession(accountKey, sObj.optString("origin"), profile, sessionId)
            val receipt = sObj.optString("receipt")
            if (!scope.valid || receipt.isBlank() || evidence?.matches(scope.evidenceKey(), receipt) == false) continue
            val owner = if (!sObj.has("index_owner")) "" else (sObj.opt("index_owner") as? String ?: continue)
            receipts[scope] = Receipt(receipt, owner)
            val artifactsArr = sObj.optJSONArray("artifacts") ?: continue
            val map = LinkedHashMap<String, TrackedArtifact>()
            for (aIdx in 0 until artifactsArr.length()) {
                val aObj = artifactsArr.optJSONObject(aIdx) ?: continue
                val slug = aObj.optString("slug").trim()
                if (slug.isEmpty()) continue
                val area = FileArea.entries.singleOrNull { it.name == aObj.optString("area") } ?: continue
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
                                    ?: continue
                            add(
                                ArtifactVersion(
                                    versionNumber = num,
                                    contentHash = hash,
                                    originHash = (vObj.opt("origin_hash") as? String)?.takeIf(String::isNotBlank),
                                    savedVersion = (vObj.opt("saved_version") as? String)?.takeIf(String::isNotBlank),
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
                val storedPath = aObj.optString("path").takeIf { it.isNotBlank() }
                val storedUrl = aObj.optString("url").takeIf { it.isNotBlank() }
                if (storedPath == null &&
                    storedUrl == null ||
                    storedPath != null &&
                    storedUrl != null ||
                    storedPath != null &&
                    !isValidWorkspaceRemotePath(storedPath) ||
                    storedUrl != null &&
                    isSafeLibraryHttpsUrl(storedUrl) != storedUrl ||
                    versions.any { it.path != storedPath || it.url != storedUrl } ||
                    versions.zipWithNext().any { (old, new) -> old.versionNumber >= new.versionNumber }
                ) {
                    continue
                }
                val kindWire = aObj.optString("kind")
                val kind =
                    ArtifactFilterKind.entries.firstOrNull { it.wireValue == kindWire }
                        ?: ArtifactFilterKind.FILE
                map[slug] =
                    TrackedArtifact(
                        scope = scope,
                        slug = slug,
                        title = aObj.optString("title", slug),
                        kind = kind,
                        area = area,
                        serverLabel = aObj.optString("server_label", ""),
                        path = storedPath,
                        url = storedUrl,
                        mimeType = aObj.optString("mime", ""),
                        versions = versions,
                        dismissedAtVersion = if (aObj.has("dismissed_v")) aObj.optInt("dismissed_v") else null,
                        dismissedContentHash = aObj.optString("dismissed_hash").takeIf { it.isNotBlank() },
                        indexOwner = owner,
                    )
            }
            if (map.isNotEmpty()) bySession[scope] = map
        }
        enforceCapsLocked()
    }
}
