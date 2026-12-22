package app.hermes.android

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

internal const val MAX_LIBRARY_INDEXED_SESSIONS: Int = 30
internal const val MAX_LIBRARY_ARTIFACTS: Int = 300
private const val MAX_LIBRARY_PAYLOAD_CHARS: Int = 64_000
private const val MAX_MERMAID_ARTIFACT_CHARS: Int = 40_000

internal val plainHttpsUrlRegex = Regex("""(?i)https?://[^\s<>"'`)\]}，。！？；：]+""")
private val forbiddenArtifactUrlTokens = listOf("media:", "file:", "javascript:", "data:", "content:")
private val repeatedSlashRegex = Regex("""/+""")
private val svgExternalHrefPattern =
    Regex("""(?i)\b(?:xlink:)?href\s*=\s*(?:"(?!#)[^"]*"|'(?!#)[^']*')""")
private val svgExternalCssUrlPattern =
    Regex("""(?i)\burl\(\s*(?:"(?!#)[^"]*"|'(?!#)[^']*'|(?![#"'])[^)]*)\)""")
private val svgCssImportPattern =
    Regex("""(?i)@import\b[^;}\r\n]*;?""")
private val svgForbiddenBlockPattern =
    Regex(
        """(?is)<(?:script|foreignObject)\b[^>]*>.*?</(?:script|foreignObject)>|<(?:script|foreignObject)\b[^>]*/?>|<!(?:DOCTYPE|ENTITY)\b[^>]*>""",
    )
private val workspaceApiFilePathRegex =
    Regex("""(?i)^(?:/p/[^/]+)?/api/(?:files|fs)(?:/|$)""")

private val temporaryAccessParameter =
    Regex(
        """(?i)(?:^|[?&#;])(?:[a-z0-9._-]*[-_.])?(?:token|signature|sig|credential|key|apikey|authorization|auth|password|secret|session|jwt|policy|code)=""",
    )

/**
 * Validates that a link is a clean `https://` URL (including authenticated Hermes
 * `/api/files/{op}` and `/api/fs/{op}` workspace artifact routes) with no userinfo,
 * no path traversal, no control characters, no secret query tokens, and no dangerous schemes.
 */
internal fun isSafeLibraryHttpsUrl(rawUrl: String): String? {
    val trimmed = rawUrl.trim().trimEnd('.', ',', ';', ')', ']')
    if (trimmed.isEmpty() || trimmed.length > 2048) return null
    if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
    val lower = trimmed.lowercase()
    if (!lower.startsWith("https://")) return null
    if (forbiddenArtifactUrlTokens.any { it in lower }) return null
    if ('\\' in trimmed) return null
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true)) return null
    val host = uri.host?.takeIf { it.isNotBlank() } ?: return null
    if (uri.rawUserInfo != null) return null
    if (listOfNotNull(uri.query, uri.fragment).any(temporaryAccessParameter::containsMatchIn)) return null

    fun hasForbiddenPath(path: String): Boolean {
        if (".." in path || '\\' in path || path.any { it.isISOControl() }) return true
        val collapsed = repeatedSlashRegex.replace(path, "/")
        return forbiddenArtifactUrlTokens.any { it in collapsed }
    }

    val rawPath = uri.rawPath.orEmpty().lowercase()
    val decodedPath = uri.path.orEmpty().lowercase()
    if (hasForbiddenPath(rawPath) || hasForbiddenPath(decodedPath)) return null
    if (host.startsWith(".") || host.endsWith(".")) return null
    return trimmed
}

/**
 * Returns true if [rawUrl] refers to a valid Hermes workspace file endpoint
 * (`/api/files/{op}` or `/api/fs/{op}`, optionally profile-prefixed `/p/{profile}/api/...`)
 * without path traversal or embedded credentials.
 */
internal fun isWorkspaceApiFileUrl(rawUrl: String): Boolean {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty() || trimmed.length > 2048 || '\\' in trimmed || ".." in trimmed) return false
    if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return false
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
    if (uri.rawUserInfo != null) return false
    if (listOfNotNull(uri.query, uri.fragment).any(temporaryAccessParameter::containsMatchIn)) return false
    val scheme = uri.scheme?.lowercase()
    if (scheme != null && scheme != "https" && scheme != "http") return false
    val rawPath = repeatedSlashRegex.replace(uri.rawPath.orEmpty(), "/")
    val decodedPath = repeatedSlashRegex.replace(uri.path.orEmpty(), "/")
    if (".." in rawPath || ".." in decodedPath || '\\' in decodedPath) return false
    return workspaceApiFilePathRegex.containsMatchIn(rawPath) &&
        workspaceApiFilePathRegex.containsMatchIn(decodedPath)
}

internal fun sanitizeLibraryTextPayload(raw: String): String {
    if (raw.isBlank()) return ""
    val publicText = plainHttpsUrlRegex.replace(raw) { isSafeLibraryHttpsUrl(it.value) ?: "[链接已隐藏]" }
    return sanitizeFreeTextHostPaths(publicText).take(MAX_LIBRARY_PAYLOAD_CHARS)
}

// A namespace is an identifier. Sanitizing it as an external link makes AndroidSVG ignore the drawing.
private val librarySvgRoot = Regex("""<svg\b[^>]*>""", RegexOption.IGNORE_CASE)
private val hiddenNamespace = Regex("""(\sxmlns(?::xlink)?\s*=\s*)(["'])\[链接已隐藏]\2""")

internal fun sanitizeLibrarySvgPayload(raw: String): String {
    var cleaned = raw.trim()
    if (cleaned.isEmpty()) return ""
    cleaned = svgForbiddenBlockPattern.replace(cleaned, "")
    cleaned = svgExternalHrefPattern.replace(cleaned, "")
    cleaned = svgExternalCssUrlPattern.replace(cleaned, "none")
    cleaned = svgCssImportPattern.replace(cleaned, "")
    cleaned = sanitizeLibraryTextPayload(cleaned)
    return librarySvgRoot.replace(cleaned) { root ->
        hiddenNamespace.replace(root.value) { match ->
            val uri = if (":xlink" in match.groupValues[1]) "http://www.w3.org/1999/xlink" else "http://www.w3.org/2000/svg"
            match.groupValues[1] + "\"" + uri + "\""
        }
    }.take(MAX_LIBRARY_PAYLOAD_CHARS)
}

internal fun assistantTableToCsv(table: AssistantTable): String {
    fun escapeCell(raw: String): String {
        val clean = sanitizeLibraryTextPayload(raw)
        return if (clean.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + clean.replace("\"", "\"\"") + "\""
        } else {
            clean
        }
    }

    fun formatRow(cells: List<List<AssistantRun>>): String =
        cells.joinToString(",") { runs ->
            escapeCell(runs.joinToString("") { it.text }.trim())
        }

    return buildString {
        append(formatRow(table.header))
        for (row in table.rows) {
            append('\n')
            append(formatRow(row))
        }
    }
}

internal fun hasPrivateLibraryUrl(text: String): Boolean =
    plainHttpsUrlRegex.findAll(text).any {
        it.value !in setOf("http://www.w3.org/2000/svg", "http://www.w3.org/1999/xlink") &&
            isSafeLibraryHttpsUrl(it.value) == null
    }

internal fun safeAttachmentBasename(name: String): String? {
    val clean = name.trim()
    if (clean.isEmpty() || clean in setOf(".", "..")) return null
    if (clean.any { it == '/' || it == '\\' || it == ':' || it.isISOControl() }) return null
    if (".." in clean) return null
    return clean.take(160)
}

private fun artifactHashId(
    sessionId: String,
    kind: LibraryArtifactKind,
    discriminator: String,
): String {
    val digest = MessageDigest.getInstance("SHA-256").digest("$sessionId\u0000${kind.name}\u0000$discriminator".encodeToByteArray())
    return digest.take(12).joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
}

// v1 hashes included only the session and content. Add the verified source before using one as a map key.
private fun SafeLibraryArtifact.withSource(messageId: Long? = null): SafeLibraryArtifact {
    val owner = "$profile\u0000$sessionId\u0000${messageId ?: ""}"
    return copy(id = artifactHashId(owner, kind, id), messageId = messageId)
}

internal fun formatArtifactSize(bytes: Long): String =
    when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GiB", bytes / (1024.0 * 1024 * 1024))
    }

private fun inferMermaidTitle(code: String): String {
    val firstLine =
        code
            .lineSequence()
            .map(String::trim)
            .firstOrNull { it.isNotEmpty() && !it.startsWith("%%") }
            .orEmpty()
            .lowercase()
    return when {
        firstLine.startsWith("flowchart") || firstLine.startsWith("graph") -> "Mermaid 流程图"
        firstLine.startsWith("sequencediagram") -> "Mermaid 时序图"
        firstLine.startsWith("statediagram") -> "Mermaid 状态图"
        else -> "Mermaid 图表"
    }
}

/**
 * Pure client-side safe artifact extraction from a single message body:
 * - Indexes SVG fences, Mermaid fences, Markdown tables (with CSV payload) and verified HTTPS links.
 * - NEVER indexes host filesystem paths (`/etc/passwd`, `C:\Users\...`, `\\host\share`),
 *   `MEDIA:`, `file://`, `/api/files*`, or `/api/fs*`.
 */
internal fun extractSafeLibraryArtifacts(
    profile: String,
    sessionId: String,
    sessionTitle: String,
    markdown: String,
    timestampMs: Long,
    messageId: Long? = null,
): List<SafeLibraryArtifact> {
    if (markdown.isBlank() || sessionId.isBlank() || !nativeProfileName.matches(profile)) return emptyList()
    val safeTitle = sanitizeLibraryTextPayload(sessionTitle).ifBlank { "会话" }.take(120)
    val results = ArrayList<SafeLibraryArtifact>()
    val seenIds = HashSet<String>()

    fun addUnique(item: SafeLibraryArtifact) {
        if (seenIds.add(item.id)) results.add(item.withSource(messageId))
    }

    val document = assistantMarkdownParser.parse(markdown)

    // 1. Fenced code blocks: SVG and Mermaid ONLY (never arbitrary host path code).
    val fences = assistantCodeFences(markdown, document)
    for ((index, fence) in fences.withIndex()) {
        if (!fence.closed) continue
        val lang = fence.language.trim().lowercase()
        val code = fence.visibleCode(markdown, markdown.length).trim()
        if (code.isEmpty()) continue
        when (lang) {
            "svg" -> {
                if (code.length <= SVG_MAX_CHARS && "<svg" in code.lowercase()) {
                    val safePayload = sanitizeLibrarySvgPayload(code)
                    if ("<svg" in safePayload.lowercase()) {
                        addUnique(
                            SafeLibraryArtifact(
                                id = artifactHashId(sessionId, LibraryArtifactKind.DIAGRAM, "svg:$index:$safePayload"),
                                kind = LibraryArtifactKind.DIAGRAM,
                                title = "SVG 图表",
                                subtitle = "SVG",
                                payloadText = safePayload,
                                previewOnly = code.length > MAX_LIBRARY_PAYLOAD_CHARS,
                                safeHttpsUrl = null,
                                sessionId = sessionId,
                                profile = profile,
                                sessionTitle = safeTitle,
                                timestampMs = timestampMs,
                            ),
                        )
                    }
                }
            }
            "mermaid" -> {
                if (code.length <= MAX_MERMAID_ARTIFACT_CHARS) {
                    val safePayload = sanitizeLibraryTextPayload(code)
                    if (safePayload.isNotEmpty()) {
                        addUnique(
                            SafeLibraryArtifact(
                                id = artifactHashId(sessionId, LibraryArtifactKind.DIAGRAM, "mermaid:$index:$safePayload"),
                                kind = LibraryArtifactKind.DIAGRAM,
                                title = inferMermaidTitle(safePayload),
                                subtitle = "Mermaid",
                                payloadText = safePayload,
                                safeHttpsUrl = null,
                                sessionId = sessionId,
                                profile = profile,
                                sessionTitle = safeTitle,
                                timestampMs = timestampMs,
                            ),
                        )
                    }
                }
            }
        }
    }

    // 2. Markdown tables (with RFC-4180 CSV payload) & verified https:// links from prose blocks.
    val richBlocks = assistantRichBlocks(markdown, document)
    var tableIndex = 0
    for (block in richBlocks) {
        val table = block.table
        if (table != null) {
            val csv = assistantTableToCsv(table)
            val headerSummary =
                table.header
                    .take(3)
                    .mapNotNull { cell ->
                        sanitizeLibraryTextPayload(cell.joinToString("") { it.text }).takeIf { it.isNotEmpty() }
                    }.joinToString(" · ")
                    .ifBlank { "数据表格" }
                    .take(80)
            addUnique(
                SafeLibraryArtifact(
                    id = artifactHashId(sessionId, LibraryArtifactKind.TABLE, "table:${tableIndex++}:$csv"),
                    kind = LibraryArtifactKind.TABLE,
                    title = headerSummary,
                    subtitle = "${table.columns} 列 · ${table.rows.size} 行",
                    payloadText = csv.take(MAX_LIBRARY_PAYLOAD_CHARS),
                    previewOnly = csv.length > MAX_LIBRARY_PAYLOAD_CHARS,
                    safeHttpsUrl = null,
                    sessionId = sessionId,
                    profile = profile,
                    sessionTitle = safeTitle,
                    timestampMs = timestampMs,
                ),
            )
            continue
        }
        // Extract verified https:// links from Markdown Link nodes and plain https:// URLs in prose runs.
        for (run in block.runs) {
            if (run.style.code) continue
            run.style.url?.let { rawUrl ->
                isSafeLibraryHttpsUrl(rawUrl)?.let { safeUrl ->
                    val host = runCatching { URI(safeUrl).host.orEmpty() }.getOrDefault("")
                    val linkTitle = sanitizeLibraryTextPayload(run.text).ifBlank { host }.take(100)
                    addUnique(
                        SafeLibraryArtifact(
                            id = artifactHashId(sessionId, LibraryArtifactKind.LINK, safeUrl),
                            kind = LibraryArtifactKind.LINK,
                            title = linkTitle,
                            subtitle = host,
                            payloadText = "",
                            safeHttpsUrl = safeUrl,
                            sessionId = sessionId,
                            profile = profile,
                            sessionTitle = safeTitle,
                            timestampMs = timestampMs,
                        ),
                    )
                }
            }
            if (run.style.url == null && "https://" in run.text) {
                for (match in plainHttpsUrlRegex.findAll(run.text)) {
                    isSafeLibraryHttpsUrl(match.value)?.let { safeUrl ->
                        val host = runCatching { URI(safeUrl).host.orEmpty() }.getOrDefault("")
                        addUnique(
                            SafeLibraryArtifact(
                                id = artifactHashId(sessionId, LibraryArtifactKind.LINK, safeUrl),
                                kind = LibraryArtifactKind.LINK,
                                title = host.ifBlank { "网页链接" },
                                subtitle = safeUrl.take(120),
                                payloadText = "",
                                safeHttpsUrl = safeUrl,
                                sessionId = sessionId,
                                profile = profile,
                                sessionTitle = safeTitle,
                                timestampMs = timestampMs,
                            ),
                        )
                    }
                }
            }
        }
    }

    return results
}

internal fun keptPrivatePicture(
    profile: String,
    sessionId: String,
    sessionTitle: String,
    row: Long,
    sentAt: Long,
    name: String,
    picture: LibrarySentPhoto,
): SafeLibraryArtifact? {
    if (!picture.valid || !validPrivateSource(profile, sessionId, row)) return null
    val title = safeAttachmentBasename(name) ?: return null
    return SafeLibraryArtifact(
        id = "picture:${picture.index}:${picture.digest}",
        kind = LibraryArtifactKind.ATTACHMENT,
        title = title,
        subtitle = "我发送的图片 · ${formatArtifactSize(picture.size)}",
        sessionId = sessionId,
        profile = profile,
        sessionTitle = sanitizeLibraryTextPayload(sessionTitle).ifBlank { "会话" }.take(120),
        timestampMs = sentAt,
        messageId = row,
        picture = picture,
        kept = true,
        manual = true,
    ).withSource(row)
}

private fun validPrivateSource(
    profile: String,
    session: String,
    row: Long?,
): Boolean =
    nativeProfileName.matches(profile) &&
        profile !in setOf("all", "current") &&
        session.isNotBlank() &&
        !session.startsWith("group:") &&
        session.sessionProfile() == null &&
        row != null &&
        row > 0

internal fun keptPrivateText(
    profile: String,
    sessionId: String,
    sessionTitle: String,
    message: ChatMsg,
    visible: String,
): SafeLibraryArtifact? {
    val row = message.serverId ?: return null
    if (!validPrivateSource(profile, sessionId, row) ||
        message.role !in setOf("assistant", "user") ||
        !message.completedReply ||
        message.nativeFailure != null ||
        message.plainText.isBlank() ||
        archivedDelegationText(message.plainText) != null
    ) {
        return null
    }
    return keptText(profile, sessionId, sessionTitle, row, visible, message.sentAt)
}

private fun keptText(
    profile: String,
    sessionId: String,
    sessionTitle: String,
    row: Long?,
    visible: String,
    sentAt: Long,
): SafeLibraryArtifact? {
    val text = visible.trim()
    if (text.isBlank()) return null
    val url = safeLibraryHttpsUrl(text)
    val safe = sanitizeLibraryTextPayload(text)
    if (safe.isBlank() || safe == "[链接已隐藏]" || safe == "[路径已隐藏]" || containsForbiddenHostPath(safe)) return null
    val title = url?.let { URI(it).host } ?: safe.lineSequence().first().take(80)
    return SafeLibraryArtifact(
        id = url?.let { artifactHashId(sessionId, LibraryArtifactKind.LINK, it) } ?: "text:" + phoneTextDigest(safe),
        kind = if (url == null) LibraryArtifactKind.TEXT else LibraryArtifactKind.LINK,
        title = title,
        subtitle = if (url == null) "消息正文" else url.take(120),
        payloadText = if (url == null) safe else "",
        safeHttpsUrl = url,
        sessionId = sessionId,
        profile = profile,
        sessionTitle = sanitizeLibraryTextPayload(sessionTitle).ifBlank { "会话" }.take(120),
        timestampMs = sentAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
        messageId = row,
        previewOnly = text.length > MAX_LIBRARY_PAYLOAD_CHARS,
        kept = true,
        manual = true,
    ).withSource(row)
}

private fun SafeLibraryArtifact.inGroup(origin: LibraryGroupSource) =
    copy(id = artifactHashId(sessionId, kind, "${origin.eventId}\u0000$id"), group = origin)

private fun LibraryGroupSource.marker(file: HostedGroupFile): String = "group:${eventId.length}:$eventId:${file.id}"

private fun groupAttachment(
    room: HostedGroupRoom,
    event: HostedGroupEvent,
    origin: LibraryGroupSource,
    file: HostedGroupFile,
    safeTitle: String,
    timestampMs: Long,
): SafeLibraryArtifact? {
    val source = origin.copy(file = file)
    if (!source.matches(event)) return null
    val marker = source.marker(file)
    return SafeLibraryArtifact(
        id = artifactHashId(room.key, LibraryArtifactKind.ATTACHMENT, marker),
        kind = LibraryArtifactKind.ATTACHMENT,
        title = safeAttachmentBasename(file.name) ?: return null,
        subtitle = "群附件 · ${formatArtifactSize(file.size)}",
        payloadText = marker,
        group = source,
        sessionId = room.key,
        profile = room.profile,
        sessionTitle = safeTitle,
        timestampMs = timestampMs,
    ).withSource()
}

private fun SafeLibraryArtifact.isManualEntry(): Boolean {
    if (!manual || !kept) return false
    if (group == null) {
        if (!validPrivateSource(profile, sessionId, messageId)) return false
    } else {
        if (!group.valid || picture != null || messageId != null || !sessionId.startsWith("group:${profile.length}:$profile:")) return false
        if (group.file != null) {
            val marker = group.marker(group.file)
            val key = artifactHashId(sessionId, LibraryArtifactKind.ATTACHMENT, marker)
            return group.fromUser &&
                kind == LibraryArtifactKind.ATTACHMENT &&
                safeHttpsUrl == null &&
                payloadText == marker &&
                id == copy(id = key).withSource().id
        }
        if (kind !in setOf(LibraryArtifactKind.TEXT, LibraryArtifactKind.LINK)) return false
    }
    val key =
        when {
            picture != null && picture.valid && kind == LibraryArtifactKind.ATTACHMENT && payloadText.isEmpty() && safeHttpsUrl == null ->
                "picture:${picture.index}:${picture.digest}"
            picture == null && kind == LibraryArtifactKind.TEXT && safeHttpsUrl == null && payloadText.isNotBlank() ->
                "text:" + phoneTextDigest(payloadText)
            picture == null && kind == LibraryArtifactKind.LINK && safeHttpsUrl != null && payloadText.isEmpty() ->
                artifactHashId(sessionId, LibraryArtifactKind.LINK, safeHttpsUrl)
            else -> return false
        }
    val entry = copy(id = key).withSource(messageId)
    return id == (if (group == null) entry else entry.inGroup(group)).id
}

/**
 * Account-isolated incremental artifact library keeping up to ~30 recent sessions.
 * Supports diagrams, tables, verified links, deliveries, and workspace `/api/files` / `/api/fs`
 * artifacts while redacting raw secrets and dangerous URI schemes.
 */
internal class LibraryArtifactIndex internal constructor(
    private val prefs: SharedPreferences,
    private val accountKey: String,
) {
    constructor(context: Context, accountKey: String) : this(
        prefs = context.accountPreferences("library_artifacts", accountKey),
        accountKey = accountKey,
    )

    private val lock = Any()
    private val storageKey = botPreferencePrefix(accountKey) + "items_v1"
    private val sourceVersion = 2
    private val items = LinkedHashMap<String, SafeLibraryArtifact>()
    private val dismissalKey = botPreferencePrefix(accountKey) + "dismissed_v1"
    private val dismissed = hashSetOf<String>()
    private val latestPrefix = botPreferencePrefix(accountKey) + "delivery_latest_v1:"
    private val pendingReceipts = mutableMapOf<String, Long>()

    /** Manual additions can restore a dismissed source. Ordinary replay still respects dismissals. */
    fun keepFromMessage(item: SafeLibraryArtifact): Boolean =
        synchronized(lock) {
            val valid = sanitizeLibraryArtifactForDisplay(item) ?: return false
            if (!valid.isManualEntry()) return false
            val previous = items[item.id]
            val record =
                when {
                    previous == null -> valid
                    previous.isManualEntry() -> valid.copy(timestampMs = previous.timestampMs)
                    previous.kind == LibraryArtifactKind.LINK &&
                        previous.safeHttpsUrl == valid.safeHttpsUrl &&
                        previous.profile == valid.profile &&
                        previous.sessionId == valid.sessionId &&
                        previous.messageId == valid.messageId &&
                        previous.group == valid.group -> previous.copy(kept = true)
                    else -> return false
                }
            dismissed.remove(item.id)
            items[item.id] = record
            trimAndPersistLocked()
            true
        }

    fun setKept(
        item: SafeLibraryArtifact,
        kept: Boolean,
    ): Boolean =
        synchronized(lock) {
            val current = items[item.id] ?: return false
            if (current.profile != item.profile || current.sessionId != item.sessionId) return false
            if (!kept && current.manual) {
                items.remove(item.id)
            } else {
                items[item.id] = current.copy(kept = kept)
            }
            trimAndPersistLocked()
            true
        }

    fun dismiss(item: SafeLibraryArtifact): Boolean =
        synchronized(lock) {
            val current = items[item.id] ?: return false
            if (current.profile != item.profile || current.sessionId != item.sessionId) return false
            dismissed += item.id
            items.remove(item.id)
            persistLocked()
            true
        }

    fun restoreDismissed(item: SafeLibraryArtifact): Boolean =
        synchronized(lock) {
            if (!dismissed.remove(item.id)) return false
            items[item.id] = item
            trimAndPersistLocked()
            true
        }

    // A hidden receipt is still evidence that the server path was reused. The key is
    // a digest scoped to this profile, physical session and path, never the path itself.
    private fun savedReceipt(pathKey: String): Long = runCatching { prefs.getLong(latestPrefix + pathKey, 0L) }.getOrDefault(Long.MAX_VALUE)

    private fun latestKnown(pathKey: String): Long = maxOf(savedReceipt(pathKey), pendingReceipts[pathKey] ?: 0L)

    private fun rememberReceipt(
        pathKey: String,
        row: Long,
    ): Boolean {
        if (row <= latestKnown(pathKey)) return false
        pendingReceipts[pathKey] = row
        return true
    }

    private fun recordLocked(delivery: SafeLibraryArtifact): Boolean {
        if (delivery.manual || delivery.picture != null || delivery.kind == LibraryArtifactKind.TEXT) return false
        val previous = items[delivery.id]
        if (previous?.group != null && previous.group != delivery.group) return false
        if (delivery.payloadText.startsWith("delivery:") && delivery.kind == LibraryArtifactKind.ATTACHMENT) {
            val ref = delivery.deliveryReference() ?: return false
            val row = requireNotNull(delivery.messageId)
            // A partial refresh without the originating tool call must
            // never erase the stronger evidence stored for the same row.
            if (previous?.writeDigest != null &&
                previous.writeDigest != delivery.writeDigest &&
                (previous.payloadText != delivery.payloadText || !delivery.writeDigest.upgradesWriteDigest(previous.writeDigest))
            ) {
                return false
            }
            if (row < latestKnown(ref.pathKey)) return false
            val advanced = rememberReceipt(ref.pathKey, row)
            if (delivery.id in dismissed || ref.pathKey in dismissed) return advanced
            val latest = latestReceipt(delivery, ref.pathKey)
            if (latest != null && latest.id != delivery.id) {
                if (latest.messageId == row) {
                    // A legacy path-only id can be upgraded in place. Keep
                    // its timestamp, star, dismissals and historical byte pin.
                    if (latest.payloadText != delivery.payloadText || !delivery.writeDigest.upgradesWriteDigest(latest.writeDigest)) {
                        return false
                    }
                    items[latest.id] = latest.copy(writeDigest = delivery.writeDigest)
                    return true
                }
                if (requireNotNull(latest.messageId) > row) return false
                // Preserve the old pinned receipt. A new write at the same path must not inherit its star.
                if (!latest.kept) items.remove(latest.id)
            }
        } else if (delivery.id in dismissed) {
            return false
        }
        val updated =
            if (previous != null) delivery.copy(timestampMs = previous.timestampMs, kept = previous.kept) else delivery
        if (previous == updated) return false
        items[updated.id] = updated
        return true
    }

    private fun latestReceipt(
        item: SafeLibraryArtifact,
        pathKey: String,
    ): SafeLibraryArtifact? =
        items.values
            .asSequence()
            .filter { it.profile == item.profile && it.sessionId == item.sessionId && it.title == item.title }
            .filter { it.deliveryReference()?.pathKey == pathKey }
            .maxByOrNull { it.messageId ?: 0L }

    fun currentReceipt(item: SafeLibraryArtifact): Boolean =
        synchronized(lock) {
            val ref = item.deliveryReference() ?: return false
            val recorded = (items[item.id] ?: latestReceipt(item, ref.pathKey)?.takeIf { it.messageId == item.messageId })?.writeDigest
            latestKnown(ref.pathKey) <= requireNotNull(item.messageId) && (recorded == null || item.writeDigest == recorded)
        }

    init {
        loadFromPrefs()
    }

    fun all(): List<SafeLibraryArtifact> =
        synchronized(lock) {
            items.values.sortedByDescending { it.timestampMs }
        }

    fun query(
        kind: LibraryArtifactKind? = null,
        profile: String? = null,
        keyword: String = "",
    ): List<SafeLibraryArtifact> {
        val needle = keyword.trim().lowercase()
        return synchronized(lock) {
            items.values
                .asSequence()
                .filter { kind == null || it.kind == kind }
                .filter { profile == null || it.profile == profile }
                .filter { item ->
                    needle.isEmpty() ||
                        needle in item.title.lowercase() ||
                        needle in item.subtitle.lowercase() ||
                        needle in item.sessionTitle.lowercase() ||
                        (item.kind == LibraryArtifactKind.TEXT && needle in item.payloadText.lowercase()) ||
                        (item.safeHttpsUrl != null && needle in item.safeHttpsUrl.lowercase())
                }.sortedByDescending { it.timestampMs }
                .toList()
        }
    }

    fun indexSessionMessages(
        profile: String,
        sessionId: String,
        sessionTitle: String,
        messages: List<SessionMessage>,
        timestampMs: Long = System.currentTimeMillis(),
        deliveryTimes: Map<Long, Long> = emptyMap(),
    ): List<SafeLibraryArtifact> {
        val extracted = sessionDeliveries(profile, sessionId, sessionTitle, messages, timestampMs, deliveryTimes)
        recordDeliveries(extracted)
        return synchronized(lock) { extracted.mapNotNull { items[it.id] } }
    }

    fun sessionDeliveries(
        profile: String,
        sessionId: String,
        sessionTitle: String,
        messages: List<SessionMessage>,
        timestampMs: Long = System.currentTimeMillis(),
        deliveryTimes: Map<Long, Long> = emptyMap(),
    ): List<SafeLibraryArtifact> {
        if (!nativeProfileName.matches(profile) || sessionId.isBlank()) return emptyList()
        val extracted = ArrayList<SafeLibraryArtifact>()
        for (message in messages) {
            if (message.role != "assistant" ||
                message.isInternalNotification ||
                message.truncated ||
                message.delegationNotice != null
            ) {
                continue
            }
            val body = message.content
            for (part in message.orderedParts) {
                if (part !is Part.Tool || part.serverMessageId != message.serverId) continue
                val file = ServerDelivery.from(part) ?: continue
                file.artifact(profile, sessionId, sessionTitle, deliveryTimes[file.row] ?: timestampMs)?.let(extracted::add)
            }
            if (body.isNotBlank()) {
                extracted.addAll(
                    extractSafeLibraryArtifacts(
                        profile = profile,
                        sessionId = sessionId,
                        sessionTitle = sessionTitle,
                        markdown = body,
                        timestampMs = message.serverId?.let(deliveryTimes::get) ?: timestampMs,
                        messageId = message.serverId,
                    ),
                )
            }
        }
        return extracted
    }

    fun indexLocalAttachments(
        profile: String,
        sessionId: String,
        sessionTitle: String,
        attachments: List<ComposerAttachment>,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        if (!nativeProfileName.matches(profile) || sessionId.isBlank() || attachments.isEmpty()) return
        val safeTitle = sanitizeLibraryTextPayload(sessionTitle).ifBlank { "会话" }.take(120)
        synchronized(lock) {
            for (attachment in attachments) {
                val safeName = safeAttachmentBasename(attachment.name) ?: continue
                if (attachment.id.isBlank() || '/' in attachment.id || '\\' in attachment.id) continue
                val id = artifactHashId(sessionId, LibraryArtifactKind.ATTACHMENT, "local:${attachment.id}")
                val item =
                    SafeLibraryArtifact(
                        id = id,
                        kind = LibraryArtifactKind.ATTACHMENT,
                        title = safeName,
                        subtitle = "${attachment.mime.take(64)} · ${formatArtifactSize(attachment.size.coerceAtLeast(0L))}",
                        payloadText = "local:${attachment.id}",
                        safeHttpsUrl = null,
                        sessionId = sessionId,
                        profile = profile,
                        sessionTitle = safeTitle,
                        timestampMs = timestampMs,
                    ).withSource()
                recordLocked(item)
            }
            trimAndPersistLocked()
        }
    }

    /**
     * Indexes a workspace file artifact fetched via `/api/files/{op}` or `/api/fs/{op}`
     * with opaque hash-scoped identity and provenance metadata.
     */
    fun indexWorkspaceFileArtifact(
        profile: String,
        sessionId: String,
        sessionTitle: String,
        path: String,
        fileName: String,
        mimeType: String = "application/octet-stream",
        sizeBytes: Long = 0L,
        serverLabel: String = "",
        timestampMs: Long = System.currentTimeMillis(),
    ): SafeLibraryArtifact? {
        if (!nativeProfileName.matches(profile) || sessionId.isBlank() || path.isBlank()) return null
        val safeName = safeAttachmentBasename(fileName) ?: return null
        val digest = phoneTextDigest("$profile\u0000$sessionId\u0000$path").take(24)
        val payload = "workspace:$digest"
        val id = artifactHashId(sessionId, LibraryArtifactKind.ATTACHMENT, payload)
        val safeTitle = sanitizeLibraryTextPayload(sessionTitle).ifBlank { "会话" }.take(120)
        val originLabel = serverLabel.trim().take(48)
        val subtitleParts =
            buildList {
                if (originLabel.isNotEmpty()) add(originLabel)
                add(mimeType.trim().ifEmpty { "文件" }.take(48))
                if (sizeBytes > 0L) add(formatArtifactSize(sizeBytes))
            }
        val item =
            SafeLibraryArtifact(
                id = id,
                kind = LibraryArtifactKind.ATTACHMENT,
                title = safeName,
                subtitle = subtitleParts.joinToString(" · "),
                payloadText = payload,
                safeHttpsUrl = null,
                sessionId = sessionId,
                profile = profile,
                sessionTitle = safeTitle,
                timestampMs = timestampMs,
            ).withSource()
        return synchronized(lock) {
            if (recordLocked(item)) trimAndPersistLocked()
            items[item.id]
        }
    }

    fun indexHostedGroupAttachments(
        room: HostedGroupRoom,
        event: HostedGroupEvent,
        authorizedProfiles: Set<String>,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        recordDeliveries(groupDeliveries(room, listOf(event), authorizedProfiles, timestampMs))
    }

    fun keepGroupMessage(
        room: HostedGroupRoom,
        event: HostedGroupEvent,
        file: HostedGroupFile?,
        authorizedProfiles: Set<String>,
        timestampMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!room.created || room.profile !in authorizedProfiles) return false
        val origin =
            if (event.mine) {
                LibraryGroupSource(event.id, event.seq, event.memberId, fromUser = true)
            } else {
                room.deliverySource(event, authorizedProfiles) ?: return false
            }
        if (!origin.matches(event)) return false
        val title = sanitizeLibraryTextPayload(room.name).ifBlank { "托管群" }.take(120)
        if (file == null) {
            val visible = event.workgroupReply()?.readableText ?: event.text
            val text = keptText(room.profile, room.key, title, null, visible, timestampMs) ?: return false
            return keepFromMessage(text.inGroup(origin))
        }
        val item = groupAttachment(room, event, origin, file, title, timestampMs) ?: return false
        if (origin.fromUser) return keepFromMessage(item.copy(manual = true, kept = true))
        // A normal bot delivery remains in the library after the bookmark is removed.
        synchronized(lock) {
            val valid = sanitizeLibraryArtifactForDisplay(item) ?: return false
            val previous = items[item.id]
            if (previous != null && previous.group != valid.group) return false
            dismissed.remove(item.id)
            items[item.id] = valid.copy(kept = true, timestampMs = previous?.timestampMs ?: timestampMs)
            trimAndPersistLocked()
            return true
        }
    }

    fun groupDeliveries(
        room: HostedGroupRoom,
        events: List<HostedGroupEvent>,
        authorizedProfiles: Set<String>,
        timestampMs: Long = System.currentTimeMillis(),
    ): List<SafeLibraryArtifact> {
        val safeTitle = sanitizeLibraryTextPayload(room.name).ifBlank { "托管群" }.take(120)
        val deliveries = mutableListOf<SafeLibraryArtifact>()
        for (event in events.sortedByDescending { it.seq }) {
            val origin = room.deliverySource(event, authorizedProfiles) ?: continue
            for (file in event.files) {
                groupAttachment(room, event, origin, file, safeTitle, timestampMs)?.let(deliveries::add)
            }
            if (event.text.isBlank()) continue
            val parts = extractSafeLibraryArtifacts(room.profile, room.key, safeTitle, event.text, timestampMs)
            for (part in parts) deliveries += part.inGroup(origin)
        }
        return deliveries
    }

    // Partial history pages must never remove other pages or promote a result during replay.
    fun recordDeliveries(deliveries: List<SafeLibraryArtifact>): Boolean =
        synchronized(lock) {
            var changed = false
            for (item in deliveries) if (recordLocked(item)) changed = true
            if (changed) trimAndPersistLocked()
            changed
        }

    fun removeSession(
        profile: String,
        sessionId: String,
    ) {
        removeSessions(profile, setOf(sessionId))
    }

    fun removeSessions(
        profile: String,
        sessionIds: Set<String>,
    ) {
        if (sessionIds.isEmpty()) return
        synchronized(lock) {
            val removed = items.entries.removeAll { (_, item) -> item.profile == profile && item.sessionId in sessionIds }
            if (removed) persistLocked()
        }
    }

    fun retainProfiles(authorizedProfiles: Set<String>) {
        synchronized(lock) {
            val removed = items.entries.removeAll { (_, item) -> item.profile !in authorizedProfiles }
            if (removed) persistLocked()
        }
    }

    fun clear() {
        synchronized(lock) {
            items.entries.removeAll { !it.value.kept }
            persistLocked()
        }
    }

    private fun trimAndPersistLocked() {
        // Keep at most MAX_LIBRARY_INDEXED_SESSIONS most recent distinct (profile, sessionId) pairs.
        val sessionNewestTs = HashMap<Pair<String, String>, Long>()
        for (item in items.values) {
            if (item.kept) continue
            val key = item.profile to item.sessionId
            val current = sessionNewestTs[key] ?: Long.MIN_VALUE
            if (item.timestampMs > current) sessionNewestTs[key] = item.timestampMs
        }
        if (sessionNewestTs.size > MAX_LIBRARY_INDEXED_SESSIONS) {
            val keptSessions =
                sessionNewestTs.entries
                    .sortedByDescending { it.value }
                    .take(MAX_LIBRARY_INDEXED_SESSIONS)
                    .mapTo(HashSet()) { it.key }
            items.entries.removeAll { (_, item) -> !item.kept && (item.profile to item.sessionId) !in keptSessions }
        }
        if (items.size > MAX_LIBRARY_ARTIFACTS) {
            val keptIds =
                items.values
                    .filterNot { it.kept }
                    .sortedByDescending { it.timestampMs }
                    .take(MAX_LIBRARY_ARTIFACTS)
                    .mapTo(HashSet()) { it.id }
            items.entries.removeAll { (id, item) -> !item.kept && id !in keptIds }
        }
        persistLocked()
    }

    private fun persistLocked() {
        val arr = JSONArray()
        for (item in items.values.sortedByDescending { it.timestampMs }) {
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("version", sourceVersion)
                    .apply { item.messageId?.let { put("message_id", it) } }
                    .put("kind", item.kind.name)
                    .put("kept", item.kept)
                    .put("preview_only", item.previewOnly)
                    .apply { item.group?.let { put("group_source", it.encode()) } }
                    .apply {
                        if (item.manual) put("manual", true)
                        item.picture?.let { put("sent_photo", it.encode()) }
                    }.put("title", item.title)
                    .put("subtitle", item.subtitle)
                    .put("payload_text", item.payloadText)
                    .apply { item.writeDigest?.let { put("write_digest", it) } }
                    .apply { item.safeHttpsUrl?.let { put("safe_https_url", it) } }
                    .put("session_id", item.sessionId)
                    .put("profile", item.profile)
                    .put("session_title", item.sessionTitle)
                    .put("timestamp_ms", item.timestampMs),
            )
        }
        val edit =
            prefs
                .edit()
                .putString(storageKey, arr.toString())
                .putString(dismissalKey, JSONArray(dismissed.toList()).toString())
        synchronized(prefs) {
            for ((pathKey, row) in pendingReceipts) {
                if (row > savedReceipt(pathKey)) edit.putLong(latestPrefix + pathKey, row)
            }
            edit.apply()
            pendingReceipts.clear()
        }
    }

    private fun loadFromPrefs() {
        val hidden = runCatching { JSONArray(prefs.getString(dismissalKey, "[]") ?: "[]") }.getOrDefault(JSONArray())
        for (index in 0 until hidden.length()) {
            val id = hidden.opt(index) as? String ?: continue
            if (id.isNotBlank()) dismissed.add(id)
        }
        val raw = prefs.getString(storageKey, null) ?: return
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        for (index in 0 until arr.length()) {
            val row = arr.optJSONObject(index) ?: continue
            val id = (row.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val kind = runCatching { LibraryArtifactKind.valueOf(row.getString("kind")) }.getOrNull() ?: continue
            val profile = (row.opt("profile") as? String)?.trim()?.takeIf(nativeProfileName::matches) ?: continue
            val sessionId = (row.opt("session_id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val rawUrl = (row.opt("safe_https_url") as? String)?.takeIf { it.isNotBlank() }
            val safeUrl = if (rawUrl != null) isSafeLibraryHttpsUrl(rawUrl) ?: continue else null
            if (kind == LibraryArtifactKind.LINK && safeUrl == null) continue
            val rawPayload = (row.opt("payload_text") as? String).orEmpty()
            val source =
                if (row.has("group_source")) {
                    if (!sessionId.startsWith("group:${profile.length}:$profile:")) continue
                    LibraryGroupSource.decode(row.optJSONObject("group_source") ?: continue) ?: continue
                } else {
                    null
                }
            val picture =
                if (row.has("sent_photo")) {
                    LibrarySentPhoto.decode(row.optJSONObject("sent_photo") ?: continue) ?: continue
                } else {
                    null
                }
            val safePayload =
                when (kind) {
                    LibraryArtifactKind.DIAGRAM ->
                        if ("<svg" in rawPayload.lowercase()) {
                            sanitizeLibrarySvgPayload(rawPayload).takeIf { "<svg" in it.lowercase() } ?: continue
                        } else {
                            sanitizeLibraryTextPayload(rawPayload)
                        }
                    LibraryArtifactKind.ATTACHMENT -> {
                        val trimmedPayload = rawPayload.trim()
                        val validAttachmentRef =
                            (
                                trimmedPayload.startsWith("local:") ||
                                    trimmedPayload.startsWith("group:") ||
                                    trimmedPayload.startsWith("delivery:") ||
                                    trimmedPayload.startsWith("workspace:")
                            ) &&
                                '/' !in trimmedPayload &&
                                '\\' !in trimmedPayload &&
                                ".." !in trimmedPayload &&
                                !trimmedPayload.contains("MEDIA:", ignoreCase = true) &&
                                !trimmedPayload.contains("file://", ignoreCase = true)
                        if (picture != null) {
                            if (trimmedPayload.isNotEmpty()) continue
                            ""
                        } else {
                            if (!validAttachmentRef) continue
                            trimmedPayload.take(MAX_LIBRARY_PAYLOAD_CHARS)
                        }
                    }
                    LibraryArtifactKind.LINK -> ""
                    LibraryArtifactKind.TEXT,
                    LibraryArtifactKind.TABLE,
                    LibraryArtifactKind.CALENDAR_OR_PROPOSAL,
                    -> sanitizeLibraryTextPayload(rawPayload)
                }
            val item =
                SafeLibraryArtifact(
                    id = id,
                    kind = kind,
                    title = sanitizeLibraryTextPayload((row.opt("title") as? String).orEmpty()).take(160),
                    subtitle = sanitizeLibraryTextPayload((row.opt("subtitle") as? String).orEmpty()).take(160),
                    payloadText = safePayload,
                    writeDigest = (row.opt("write_digest") as? String)?.takeIf { safePayload.startsWith("delivery:file:") },
                    safeHttpsUrl = safeUrl,
                    sessionId = sessionId,
                    profile = profile,
                    sessionTitle = sanitizeLibraryTextPayload((row.opt("session_title") as? String).orEmpty()).take(120),
                    timestampMs = row.optLong("timestamp_ms", 0L).coerceAtLeast(0L),
                    messageId = (row.opt("message_id") as? Number)?.toLong(),
                    group = source,
                    kept = row.optBoolean("kept"),
                    manual = row.optBoolean("manual"),
                    picture = picture,
                    previewOnly = row.optBoolean("preview_only", rawPayload.length >= MAX_LIBRARY_PAYLOAD_CHARS),
                )
            if ((item.manual || item.picture != null || item.kind == LibraryArtifactKind.TEXT) && !item.isManualEntry()) continue
            val scoped = if (row.optInt("version", 1) == 1) item.withSource() else item
            if (kind == LibraryArtifactKind.ATTACHMENT && safePayload.startsWith("delivery:")) {
                val ref = scoped.deliveryReference() ?: continue
                rememberReceipt(ref.pathKey, requireNotNull(scoped.messageId))
            }
            if (scoped.id !in dismissed) items[scoped.id] = scoped
        }
    }
}
