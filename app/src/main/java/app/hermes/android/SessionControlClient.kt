package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit

private const val MAX_CONTROL_HTTP_BYTES = 1024L * 1024L
private const val MAX_WORKTREE_GOAL_CHARS = 300
private const val BTW_GENERIC_FAILURE = "暂时无法回答，稍后再试"
private const val BACKGROUND_GENERIC_FAILURE = "后台任务执行失败，请稍后重试"

internal val RESERVED_SESSION_ROUTE_SEGMENTS =
    setOf(
        "empty",
        "search",
        "stats",
        "prune",
        "bulk-delete",
        "import",
        "backfill",
        ".",
        "..",
    )

private val allowedPatchBodyKeys =
    setOf(
        "profile",
        "request_id",
        "expected_revision",
        "expected_generation",
        "title",
        "archived",
        "pinned",
        "unread",
        "project_membership",
    )

private val safeRepoShortNamePattern = Regex("[A-Za-z0-9._-]{1,80}")
private val safeBranchNamePattern = Regex("[A-Za-z0-9._/@+-]{1,120}")
private val mediaDirectivePattern =
    Regex(
        """(?i)(?<![\p{L}\p{N}_])MEDIA:[ \t]*(?:"(?:\\.|[^"\\\r\n])*"|'(?:\\.|[^'\\\r\n])*'|(?:\\(?!["'])|[^\s'"`<>\\，。！？；：（）【】、])+)""",
    )
private val unixHostPathPattern = Regex("""(?<![\p{L}\p{N}_])(?<!:/)(?:/[^\s/'"`<>\\，。！？；：（）【】、]+){2,}""")
private val singleSegmentUnixRootPattern =
    Regex(
        """(?<![\p{L}\p{N}_])(?<!:/)/(?:root|home|Users|etc|var|srv|opt|tmp|proc|sys|dev|mnt|media|Volumes|private|Library|Applications|workspace|bin|sbin|usr|[^\x00-\x7F\s/'"`<>\\，。！？；：（）【】、]+)(?=$|[\s'"`<>),;:，。！？；：（）【】、])""",
    )
private val windowsHostPathPattern = Regex("""(?<![\p{L}\p{N}_])[A-Za-z]:[\\/][^\s'"`<>，。！？；：（）【】、]+""")
private val homeRelativePathPattern = Regex("""(?<![\p{L}\p{N}_])~[\\/][^\s'"`<>，。！？；：（）【】、]+""")
private val uncPathPattern = Regex("""\\\\[^\s'"`<>，。！？；：（）【】、]+""")
private val fileUriPattern = Regex("""file://[^\s'"`<>，。！？；：（）【】、]+""", RegexOption.IGNORE_CASE)
private val urlCredentialPattern = Regex("""[A-Za-z][A-Za-z0-9+.-]*://[^\s/@:]+:[^\s/@]+@[^\s'"`<>]+""")
private val bearerTokenPattern = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]{8,}""")
private const val REDACTED_CREDENTIAL = "[凭据已隐藏]"
private const val AUTH_OR_COOKIE_HEADER_KEY = """(?:proxy[_-]?authorization|authorization|set[_-]cookie|cookie)"""
private val authOrCookieHeaderKeyPattern = Regex("""(?i)\b$AUTH_OR_COOKIE_HEADER_KEY\b""")
private val fullAuthOrCookieHeaderKeyPattern = Regex("""(?i)^$AUTH_OR_COOKIE_HEADER_KEY$""")

private data class QuoteOpener(
    val openStart: Int,
    val quote: Char,
    val depth: Int,
)

private data class QuoteSpan(
    val quote: Char,
    val depth: Int,
    val openStart: Int,
    val contentStart: Int,
    val closeStart: Int,
    val closeEnd: Int,
    val closed: Boolean,
)

private fun quoteDepthFromBackslashes(backslashes: Int): Int = if (backslashes < 0) -1 else Integer.numberOfTrailingZeros(backslashes + 1)

private fun openDelimiterBackslashes(depth: Int): Int = if (depth in 0..10) (1 shl depth) - 1 else -1

private fun countPrecedingBackslashes(
    text: String,
    index: Int,
    minStart: Int,
): Int {
    var count = 0
    var cursor = index - 1
    while (cursor >= minStart && text[cursor] == '\\') {
        count++
        cursor--
    }
    return count
}

private fun isAsciiWordChar(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_'

private fun skipHorizontalWhitespace(
    text: String,
    start: Int,
    end: Int,
): Int {
    var i = start
    while (i < end && (text[i] == ' ' || text[i] == '\t')) i++
    return i
}

private fun isValidQuoteClosingBoundary(
    text: String,
    closeEnd: Int,
    boundEnd: Int,
): Boolean {
    if (closeEnd >= boundEnd) return true
    val next = text[closeEnd]
    return !next.isLetterOrDigit() && next != '_'
}

private fun tryParseQuoteOpener(
    line: String,
    index: Int,
    start: Int,
    end: Int,
    enclosingQuote: Char?,
    enclosingDepth: Int,
): QuoteOpener? {
    val ch = line[index]
    val openStart: Int
    val quote: Char
    val depth: Int
    when (ch) {
        '\\' -> {
            if (index > start && line[index - 1] == '\\') return null
            var bs = 0
            while (index + bs < end && line[index + bs] == '\\') bs++
            val quotePos = index + bs
            if (quotePos >= end) return null
            val q = line[quotePos]
            if (q != '"' && q != '\'') return null
            val d = quoteDepthFromBackslashes(bs)
            if (d <= 0 || bs != openDelimiterBackslashes(d)) return null
            openStart = index
            quote = q
            depth = d
        }
        '"', '\'' -> {
            val bs = countPrecedingBackslashes(line, index, start)
            if (bs % 2 != 0) return null
            openStart = index
            quote = ch
            depth = 0
        }
        else -> return null
    }
    if (quote == '\'' && openStart > start && line[openStart - 1].isLetterOrDigit()) {
        return null
    }
    if (enclosingQuote != null && quote == enclosingQuote && depth <= enclosingDepth) {
        return null
    }
    return QuoteOpener(openStart = openStart, quote = quote, depth = depth)
}

private fun scanQuotedSpan(
    text: String,
    openStart: Int,
    quote: Char,
    depth: Int,
    boundEnd: Int,
): QuoteSpan {
    val openBs = openDelimiterBackslashes(depth)
    val contentStart = openStart + openBs + 1
    var i = contentStart
    while (i < boundEnd) {
        val ch = text[i]
        if (ch == '\r' || ch == '\n') {
            return QuoteSpan(quote, depth, openStart, contentStart, i, i, closed = false)
        }
        if (ch == quote) {
            val bs = countPrecedingBackslashes(text, i, contentStart)
            val d = quoteDepthFromBackslashes(bs)
            if (d == depth) {
                val closeStart = i - openBs
                val closeEnd = i + 1
                if (!isValidQuoteClosingBoundary(text, closeEnd, boundEnd)) {
                    return QuoteSpan(quote, depth, openStart, contentStart, boundEnd, boundEnd, closed = false)
                }
                return QuoteSpan(quote, depth, openStart, contentStart, closeStart, closeEnd, closed = true)
            } else if (d < depth) {
                val outerBs = openDelimiterBackslashes(d)
                val outerCloseStart = (i - outerBs).coerceAtLeast(contentStart)
                return QuoteSpan(quote, depth, openStart, contentStart, outerCloseStart, outerCloseStart, closed = false)
            }
        }
        i++
    }
    return QuoteSpan(quote, depth, openStart, contentStart, boundEnd, boundEnd, closed = false)
}

private fun isAuthOrCookieKey(
    line: String,
    contentStart: Int,
    closeStart: Int,
): Boolean {
    val trimmed = line.substring(contentStart, closeStart).trim()
    return trimmed.isNotEmpty() && fullAuthOrCookieHeaderKeyPattern.matches(trimmed)
}

private fun scanQuotedHeaderValueEnd(
    line: String,
    valStart: Int,
    end: Int,
    keyQuote: Char,
    keyDepth: Int,
): Int {
    if (valStart >= end) return end
    var bs = 0
    while (valStart + bs < end && line[valStart + bs] == '\\') bs++
    val quotePos = valStart + bs
    if (quotePos < end && (line[quotePos] == '"' || line[quotePos] == '\'')) {
        val quote = line[quotePos]
        val vd = quoteDepthFromBackslashes(bs)
        val validQuoteChoice = quote == keyQuote || keyDepth == 0
        if (validQuoteChoice && vd == keyDepth && bs == openDelimiterBackslashes(vd)) {
            val valSpan = scanQuotedSpan(line, valStart, quote, vd, end)
            return valSpan.closeEnd
        }
    }
    return end
}

private fun matchUnquotedHeaderKeyAt(
    line: String,
    index: Int,
    end: Int,
): Int? {
    if (index > 0 && isAsciiWordChar(line[index - 1])) return null
    val match = authOrCookieHeaderKeyPattern.matchAt(line, index) ?: return null
    val keyEnd = match.range.last + 1
    if (keyEnd > end) return null
    if (keyEnd < line.length && isAsciiWordChar(line[keyEnd])) return null
    val sepPos = skipHorizontalWhitespace(line, keyEnd, end)
    if (sepPos >= end || (line[sepPos] != ':' && line[sepPos] != '=')) return null
    return sepPos + 1
}

private fun redactAuthOrCookieLine(
    line: String,
    start: Int,
    end: Int,
    enclosingQuote: Char? = null,
    enclosingDepth: Int = -1,
    nestingDepth: Int = 0,
): String {
    if (start >= end) return ""
    val firstMatch = authOrCookieHeaderKeyPattern.find(line, start)
    if (firstMatch == null || firstMatch.range.last >= end) {
        return line.substring(start, end)
    }
    val out = StringBuilder(end - start)
    var i = start
    while (i < end) {
        val opener =
            if (nestingDepth < 8) {
                tryParseQuoteOpener(line, i, start, end, enclosingQuote, enclosingDepth)
            } else {
                null
            }
        if (opener != null) {
            val span = scanQuotedSpan(line, opener.openStart, opener.quote, opener.depth, end)
            if (span.closed && isAuthOrCookieKey(line, span.contentStart, span.closeStart)) {
                val sepPos = skipHorizontalWhitespace(line, span.closeEnd, end)
                if (sepPos < end && (line[sepPos] == ':' || line[sepPos] == '=')) {
                    val valStart = skipHorizontalWhitespace(line, sepPos + 1, end)
                    val valEnd = scanQuotedHeaderValueEnd(line, valStart, end, span.quote, span.depth)
                    out.append(REDACTED_CREDENTIAL)
                    i = valEnd
                    continue
                }
            }
            out.append(line, span.openStart, span.contentStart)
            out.append(
                redactAuthOrCookieLine(
                    line = line,
                    start = span.contentStart,
                    end = span.closeStart,
                    enclosingQuote = span.quote,
                    enclosingDepth = span.depth,
                    nestingDepth = nestingDepth + 1,
                ),
            )
            if (span.closed) {
                out.append(line, span.closeStart, span.closeEnd)
            }
            i = span.closeEnd
            continue
        }
        if (matchUnquotedHeaderKeyAt(line, i, end) != null) {
            out.append(REDACTED_CREDENTIAL)
            return out.toString()
        }
        out.append(line[i])
        i++
    }
    return out.toString()
}

private fun redactAuthOrCookieHeaders(text: String): String {
    if (!authOrCookieHeaderKeyPattern.containsMatchIn(text)) return text
    val out = StringBuilder(text.length)
    var lineStart = 0
    val len = text.length
    while (lineStart < len) {
        var lineEnd = lineStart
        while (lineEnd < len && text[lineEnd] != '\r' && text[lineEnd] != '\n') lineEnd++
        out.append(redactAuthOrCookieLine(text, lineStart, lineEnd))
        while (lineEnd < len && (text[lineEnd] == '\r' || text[lineEnd] == '\n')) {
            out.append(text[lineEnd])
            lineEnd++
        }
        lineStart = lineEnd
    }
    return out.toString()
}

private fun containsAuthOrCookieHeader(text: String): Boolean {
    if (!authOrCookieHeaderKeyPattern.containsMatchIn(text)) return false
    return redactAuthOrCookieHeaders(text) != text
}

private val credentialKvPattern =
    Regex(
        """(?i)(?:\\?['"]\s*)?\b(?:api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|session[_-]?token|secret(?:[_-]?key)?|password|passwd|pwd|token|private[_-]?key|client[_-]?secret|x[_-]api[_-]key)\b(?:\s*\\?['"])?\s*[:=]\s*(?:"(?:\\.|[^"\\\r\n])*(?:"|(?=\r|\n|$))|'(?:\\.|[^'\\\r\n])*(?:'|(?=\r|\n|$))|\\"(?:[^"\\\r\n]|\\(?!"))*\\"|\\'(?:[^'\\\r\n]|\\(?!'))*\\'|(?:(?:Bearer|Basic|Token|ApiKey)\s+)?(?:"(?:\\.|[^"\\\r\n])*(?:"|(?=\r|\n|$))|'(?:\\.|[^'\\\r\n])*(?:'|(?=\r|\n|$))|[^\s'",;}\]]+))""",
    )
private val knownSecretTokenPattern =
    Regex(
        """\b(?:sk|pk|rk|ak|ghp|gho|ghu|ghs|ghr|github_pat|glpat|xox[baprs]|""" +
            """AIza|AKIA|ASIA|hf|npm|pypi|dop_v1|sbp|eyJ)[-_A-Za-z0-9.=]{8,}""",
    )
private val hostPathAssignmentPattern =
    Regex(
        """(?i)(?:\\?['"]\s*)?(?<![\p{L}\p{N}_])(?:workspace_path|stored_path|file_path|host_path|worktree_path|repo_path|project_path|export_path|archive_path|cwd|workdir|home)(?![\p{L}\p{N}_])(?:\s*\\?['"])?[ \t]*[:=][ \t]*(?:"(?:\\.|[^"\\\r\n])*"|'(?:\\.|[^'\\\r\n])*'|\\"(?:[^"\\\r\n]|\\(?!"))*\\"|\\'(?:[^'\\\r\n]|\\(?!'))*\\'|(?:\\(?!["'])|[^\s'"`<>\\,;}\]，。！？；：（）【】、])+)""",
    )

internal fun validatePhysicalSessionIdForMutation(sessionId: String): String? {
    if (sessionId.isBlank() || sessionId != sessionId.trim() || sessionId.length > 256) {
        return "无效的会话标识"
    }
    if (sessionId.lowercase() in RESERVED_SESSION_ROUTE_SEGMENTS) {
        return "不允许操作保留的会话路径段"
    }
    if (sessionId.contains("..")) return "无效的会话路径"
    if (sessionId.any { it == '/' || it == '\\' || it == '?' || it == '#' || it == '%' || it.isWhitespace() || it.isISOControl() }) {
        return "会话标识包含非法路径字符"
    }
    return null
}

internal fun sanitizeFreeTextHostPaths(raw: String): String {
    if (raw.isBlank()) return ""
    var cleaned = raw.trim()
    cleaned = urlCredentialPattern.replace(cleaned, REDACTED_CREDENTIAL)
    cleaned = redactAuthOrCookieHeaders(cleaned)
    cleaned = credentialKvPattern.replace(cleaned, REDACTED_CREDENTIAL)
    cleaned = bearerTokenPattern.replace(cleaned, REDACTED_CREDENTIAL)
    cleaned = knownSecretTokenPattern.replace(cleaned, REDACTED_CREDENTIAL)
    cleaned = mediaDirectivePattern.replace(cleaned, "[路径已隐藏]")
    cleaned = hostPathAssignmentPattern.replace(cleaned, "[路径已隐藏]")
    cleaned = fileUriPattern.replace(cleaned, "[路径已隐藏]")
    cleaned = windowsHostPathPattern.replace(cleaned, "[路径已隐藏]")
    cleaned = uncPathPattern.replace(cleaned, "[路径已隐藏]")
    cleaned = homeRelativePathPattern.replace(cleaned, "[路径已隐藏]")
    cleaned = unixHostPathPattern.replace(cleaned, "[路径已隐藏]")
    cleaned = singleSegmentUnixRootPattern.replace(cleaned, "[路径已隐藏]")
    return cleaned
}

internal fun sanitizeBtwResponse(
    rawText: String?,
    rawError: String?,
): Pair<String?, String?> {
    if (!rawError.isNullOrBlank()) {
        return null to BTW_GENERIC_FAILURE
    }
    val text = rawText?.trim().orEmpty()
    if (text.isEmpty()) return "" to null
    val isHardError =
        text.startsWith("Error:", ignoreCase = true) ||
            text.startsWith("Traceback", ignoreCase = true) ||
            text.startsWith("Exception:", ignoreCase = true) ||
            hostPathAssignmentPattern.containsMatchIn(text) ||
            urlCredentialPattern.containsMatchIn(text) ||
            containsAuthOrCookieHeader(text) ||
            credentialKvPattern.containsMatchIn(text) ||
            bearerTokenPattern.containsMatchIn(text) ||
            knownSecretTokenPattern.containsMatchIn(text)
    if (isHardError) {
        return null to BTW_GENERIC_FAILURE
    }
    return sanitizeFreeTextHostPaths(text.withoutSideUploadTokens()) to null
}

internal fun sanitizeBtwPayload(rawPayload: JSONObject): JSONObject {
    val taskId = (rawPayload.opt("task_id") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val rawQuestion = (rawPayload.opt("question") as? String)?.trim()
    val rawText = (rawPayload.opt("text") as? String) ?: (rawPayload.opt("answer") as? String)
    val rawError = rawPayload.opt("error") as? String
    val (safeText, safeError) = sanitizeBtwResponse(rawText, rawError)
    return JSONObject().apply {
        if (taskId != null) put("task_id", taskId)
        if (!rawQuestion.isNullOrEmpty()) put("question", sanitizeFreeTextHostPaths(rawQuestion))
        if (safeText != null) put("text", safeText)
        if (safeError != null) put("error", safeError)
    }
}

internal fun sanitizeBackgroundPayload(rawPayload: JSONObject): JSONObject {
    val taskId = (rawPayload.opt("task_id") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    val rawPrompt = (rawPayload.opt("prompt") as? String)?.trim()
    val rawText =
        (rawPayload.opt("text") as? String)
            ?: (rawPayload.opt("result") as? String)
            ?: (rawPayload.opt("output") as? String)
    val rawError = rawPayload.opt("error") as? String
    val (safeText, rawSafeError) = sanitizeBtwResponse(rawText, rawError)
    val safeError = if (rawSafeError != null) BACKGROUND_GENERIC_FAILURE else null
    return JSONObject().apply {
        if (taskId != null) put("task_id", taskId)
        if (!rawPrompt.isNullOrEmpty()) put("prompt", sanitizeFreeTextHostPaths(rawPrompt))
        if (safeText != null) put("text", safeText)
        if (safeError != null) put("error", safeError)
    }
}

internal fun projectForeignSessionList(
    json: JSONObject,
    offset: Int = 0,
    limit: Int = 50,
): ForeignSessionListPage {
    // Deliberately drop top-level `host` and per-row `cwd`/`host`/`path` to prevent host path leakage.
    val rows = json.optJSONArray("sessions") ?: json.optJSONArray("items") ?: throw ApiException("未收到外部会话列表。", 502)
    val next =
        if (json.has("next_offset") && !json.isNull("next_offset")) {
            json.nativeInteger("next_offset")?.takeIf { it > offset && it <= Int.MAX_VALUE && it - offset <= limit }?.toInt()
                ?: throw ApiException("外部会话页码无效。请刷新。", 502)
        } else {
            null
        }
    if (rows.length() > limit) throw ApiException("外部会话返回过多。请刷新。", 502)
    val items =
        buildList {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val id = (row.opt("id") as? String)?.trim()?.takeIf(::isSafeOpaqueForeignSessionId) ?: continue
                val source = (row.opt("source") as? String)?.trim()?.lowercase().orEmpty()
                if (source !in FOREIGN_SESSION_SOURCES) continue
                val label =
                    sanitizeFreeTextHostPaths((row.opt("label") as? String).orEmpty())
                        .ifBlank { if (source == "claude") "Claude Code" else "Codex" }
                        .take(80)
                val title =
                    sanitizeFreeTextHostPaths((row.opt("title") as? String).orEmpty())
                        .ifBlank { "外部会话" }
                        .take(200)
                val mtime =
                    when (val rawMtime = row.opt("mtime")) {
                        is Long -> rawMtime.coerceAtLeast(0L)
                        is Int -> rawMtime.toLong().coerceAtLeast(0L)
                        is Double -> if (rawMtime.isFinite() && rawMtime >= 0.0) rawMtime.toLong() else 0L
                        else -> 0L
                    }
                val turnCount = row.nativeInteger("turn_count")?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: 0
                val excerpt = sanitizeFreeTextHostPaths((row.opt("excerpt") as? String).orEmpty()).take(400)
                val alreadyImported = row.opt("already_imported") == true
                add(
                    ForeignSessionItem(
                        id = id,
                        source = source,
                        label = label,
                        title = title,
                        mtimeEpochSec = mtime,
                        modifiedAt = (row.opt("mtime") as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0 } ?: 0.0,
                        turnCount = turnCount,
                        excerpt = excerpt,
                        alreadyImported = alreadyImported,
                    ),
                )
            }
        }
    if (items.distinctBy { it.id }.size != items.size) throw ApiException("外部会话编号重复。请刷新。", 502)
    val unreadable = json.nativeInteger("unreadable")?.coerceIn(0L, limit.toLong())?.toInt() ?: 0
    return ForeignSessionListPage(items, next, unreadable + rows.length() - items.size)
}

internal fun projectForeignSessionPreview(
    json: JSONObject,
    expectedId: String,
): ForeignSessionPreviewData {
    // Deliberately drop `cwd`, `host`, `path`, `file_path`.
    val returnedId = (json.opt("id") as? String)?.trim().orEmpty().ifBlank { expectedId }
    if (returnedId != expectedId) {
        throw ApiException("外部会话预览编号不匹配", 502)
    }
    val rawMessages = json.optJSONArray("messages") ?: throw ApiException("未收到外部会话预览。", 502)
    if (rawMessages.length() > 40) throw ApiException("外部会话预览过长。", 502)
    var shortened = false
    val messages =
        buildList {
            for (index in 0 until rawMessages.length()) {
                val row = rawMessages.optJSONObject(index) ?: continue
                val role =
                    (row.opt("role") as? String)
                        ?.trim()
                        ?.lowercase()
                        .orEmpty()

                if (role !in setOf("user", "assistant")) continue
                val rawContent = (row.opt("content") as? String) ?: (row.opt("text") as? String) ?: ""
                if (rawContent.length > 8000) shortened = true
                val safeContent = sanitizeFreeTextHostPaths(rawContent).take(8000)
                if (safeContent.isNotEmpty()) add(role to safeContent)
            }
        }
    val total = json.nativeInteger("total")?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: messages.size
    if (total < rawMessages.length() || messages.isEmpty()) throw ApiException("没有可核对的预览消息。", 502)
    val truncated = json.opt("truncated") == true || shortened || messages.size < total
    val existing =
        if (json.isNull("already_imported")) {
            null
        } else {
            (json.opt("already_imported") as? String)?.takeIf { validatePhysicalSessionIdForMutation(it) == null }
                ?: throw ApiException("无法核对已有会话。", 502)
        }
    val alreadyImported = existing != null
    return ForeignSessionPreviewData(
        id = expectedId,
        total = total,
        truncated = truncated,
        alreadyImported = alreadyImported,
        messages = messages,
        existingSessionId = existing,
    )
}

internal fun projectDesensitizedModelCatalog(
    json: JSONObject,
    expectedProfile: String? = null,
): ModelCatalogSnapshot {
    if (expectedProfile != null && json.has("profile") && json.opt("profile") != expectedProfile) {
        throw ApiException("模型目录与所选 Bot 不一致", 502)
    }
    val rawProviders = json.optJSONArray("providers") ?: throw ApiException("模型目录格式无效", 502)
    val reported =
        (json.opt("provider") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (json.opt("current_provider") as? String)?.trim().orEmpty()
    val aliases = mutableListOf<String>()
    val providers =
        buildList {
            for (index in 0 until rawProviders.length()) {
                val row = rawProviders.optJSONObject(index) ?: continue
                val slug = (row.opt("slug") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val name = (row.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: slug
                val isCurrent = row.opt("is_current") == true
                val names = row.optJSONArray("aliases")
                if (reported.isNotEmpty() &&
                    names != null &&
                    (0 until names.length()).any { reported.equals(names.opt(it) as? String, ignoreCase = true) }
                ) {
                    aliases += slug
                }
                val authenticated = if (row.has("authenticated")) row.opt("authenticated") == true else true
                val rawModels = row.optJSONArray("models")
                val models =
                    buildList {
                        if (rawModels != null) {
                            for (mIndex in 0 until rawModels.length()) {
                                val entry = rawModels.opt(mIndex)
                                val id =
                                    when (entry) {
                                        is String -> entry.trim()
                                        is JSONObject ->
                                            (entry.opt("id") as? String)?.trim()
                                                ?: (entry.opt("name") as? String)?.trim()
                                                ?: (entry.opt("model") as? String)?.trim()
                                                ?: ""
                                        else -> ""
                                    }
                                if (id.isNotEmpty()) add(id)
                            }
                        }
                    }.distinct()
                val rowAliases =
                    buildList {
                        if (names != null) {
                            for (aIndex in 0 until names.length()) {
                                (names.opt(aIndex) as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
                            }
                        }
                    }.distinct()
                // Project model-specific effort choices only for the corresponding listed IDs.
                // api_url, key_env, auth_type, source, headers, credentials and all unknown fields are dropped.
                add(
                    DesensitizedModelProvider(
                        slug = slug,
                        name = name,
                        models = models,
                        isCurrent = isCurrent,
                        authenticated = authenticated,
                        efforts = row.declaredEfforts(models),
                        quota = if (authenticated) row.providerQuota() else null,
                        aliases = rowAliases,
                        reasoningDisabledModels = row.declaredReasoningDisabled(models),
                    ),
                )
            }
        }
    val currentProvider =
        // Native "custom" names a route whose actual slug is on the unique is_current row.
        // Never infer it from a model name, or work around a disabled exact match.
        providers.firstOrNull { it.slug.equals(reported, true) }?.slug
            ?: when (reported.lowercase()) {
                "", "auto", "custom" -> providers.singleOrNull { it.isCurrent }?.slug
                else -> aliases.singleOrNull()
            }
            ?: reported
    val currentModel =
        (json.opt("model") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: (json.opt("current_model") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""
    return ModelCatalogSnapshot(
        providers = providers,
        currentProvider = currentProvider,
        currentModel = currentModel,
    )
}

internal fun projectContextBreakdownAndStats(
    breakdown: JSONObject?,
    stats: JSONObject? = null,
): SessionContextSummary {
    val measured = breakdown?.nativeInteger("context_used")?.takeIf { it >= 0L }
    val used = measured ?: 0L
    val max = breakdown?.nativeInteger("context_max")?.takeIf { it >= 0L } ?: 0L
    val percent =
        breakdown?.opt("context_percent")?.let { raw ->
            when (raw) {
                is Int -> raw.coerceIn(0, 100)
                is Long -> raw.coerceIn(0L, 100L).toInt()
                is Double -> if (raw.isFinite()) raw.toInt().coerceIn(0, 100) else null
                else -> null
            }
        } ?: if (max > 0L) ((used.toDouble() / max) * 100).toInt().coerceIn(0, 100) else 0
    val model = (breakdown?.opt("model") as? String)?.trim().orEmpty()
    // Deliberately skip breakdown.opt("context_files") to prevent host filesystem path disclosure.
    val rawCategories = breakdown?.optJSONArray("categories")
    val categories =
        buildList {
            if (rawCategories != null) {
                for (index in 0 until rawCategories.length()) {
                    val row = rawCategories.optJSONObject(index) ?: continue
                    val key =
                        (row.opt("id") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                            ?: (row.opt("key") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                            ?: (row.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                            ?: continue
                    val label =
                        (row.opt("label") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                            ?: (row.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                            ?: key
                    val tokens = row.nativeInteger("tokens")?.takeIf { it >= 0L } ?: continue
                    add(ContextCategorySlice(key = key, label = label, tokens = tokens))
                }
            }
        }
    val promptCache = breakdown?.optJSONObject("prompt_cache") ?: stats?.optJSONObject("prompt_cache")
    val cacheRead =
        promptCache?.nativeInteger("cache_read_tokens")?.takeIf { it >= 0L }
            ?: stats?.nativeInteger("cache_read_tokens")?.takeIf { it >= 0L }
    val cacheWrite =
        promptCache?.nativeInteger("cache_write_tokens")?.takeIf { it >= 0L }
            ?: stats?.nativeInteger("cache_write_tokens")?.takeIf { it >= 0L }
    val tokensPerSecond =
        (stats?.opt("tokens_per_s") as? Number)
            ?.toDouble()
            ?.takeIf { it.isFinite() && it >= 0.0 }
    // Deliberately drop stats.rate_limit and stats.active_subagents (global cross-session count).
    val warmUntil =
        (promptCache?.opt("warm_until") ?: stats?.opt("prompt_cache_warm_until"))?.let { raw ->
            when (raw) {
                is Long -> raw.takeIf { it > 0L }
                is Int -> raw.toLong().takeIf { it > 0L }
                is Double -> raw.takeIf { it.isFinite() && it > 0.0 }?.toLong()
                else -> null
            }
        }
    return SessionContextSummary(
        usedTokens = used,
        maxTokens = max,
        percent = percent,
        model = model,
        categories = categories,
        cacheReadTokens = cacheRead,
        cacheWriteTokens = cacheWrite,
        tokensPerSecond = tokensPerSecond,
        promptCacheWarmUntilEpochSec = warmUntil,
        usageKnown = measured != null,
        estimated = breakdown?.opt("context_estimated") == true,
    )
}

internal fun projectSafeWorktrees(json: JSONObject): List<SafeWorktreeItem> {
    val rows = json.optJSONArray("worktrees") ?: json.optJSONArray("items") ?: return emptyList()
    return buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val rawBranch = (row.opt("branch") as? String)?.trim().orEmpty()
            val branch =
                rawBranch.takeIf {
                    it.isNotEmpty() &&
                        !it.startsWith("/") &&
                        !it.startsWith("\\") &&
                        !it.contains("..") &&
                        ':' !in it &&
                        safeBranchNamePattern.matches(it)
                } ?: continue
            // Redline: drop BOTH raw `path` and raw `repo` (upstream `repo` is the host checkout directory).
            // Only keep a repoShortName if the server explicitly sends a non-path short identifier without slashes/colons.
            val rawRepo = (row.opt("repo") as? String)?.trim().orEmpty()
            val repoShortName =
                rawRepo.takeIf {
                    it.isNotEmpty() &&
                        '/' !in it &&
                        '\\' !in it &&
                        ':' !in it &&
                        ".." !in it &&
                        safeRepoShortNamePattern.matches(it)
                }
            val subagentId = (row.opt("subagent_id") as? String)?.trim()?.takeIf { it.isNotEmpty() && '/' !in it && '\\' !in it }
            // Redline (P0-06): free-text worktree `goal` cannot be safely projected against arbitrary host paths,
            // non-ASCII directories, single-segment paths, or embedded credentials — always omit it.
            add(
                SafeWorktreeItem(
                    branch = branch,
                    repoShortName = repoShortName,
                    subagentId = subagentId,
                    goal = null,
                ),
            )
        }
    }
}

internal fun projectSubagentRoster(
    json: JSONObject,
    visibleSessionIds: Set<String>?,
    expectedProfile: String? = null,
): List<SubagentRosterItem> {
    if (expectedProfile != null &&
        (!json.actionSignalsAgree() || json.has("profile") && json.opt("profile") != expectedProfile)
    ) {
        throw NativeTurnUnconfirmed()
    }
    val seen = LinkedHashSet<Pair<String, String>>()
    return buildList {
        fun appendTask(
            row: JSONObject,
            inheritedSessionId: String?,
        ) {
            val subagentId = (row.opt("subagent_id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val explicitSessionId = (row.opt("session_id") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            if (inheritedSessionId != null && explicitSessionId != null && explicitSessionId != inheritedSessionId) return
            val sessionId = explicitSessionId ?: inheritedSessionId ?: return
            if (visibleSessionIds != null && sessionId !in visibleSessionIds) return
            if (expectedProfile != null &&
                (
                    !row.consistentChildSelection(expectedProfile, sessionId, subagentId) ||
                        subagentId.any(Char::isISOControl)
                )
            ) {
                throw NativeTurnUnconfirmed()
            }
            if (!seen.add(sessionId to subagentId)) {
                if (expectedProfile != null) throw NativeTurnUnconfirmed()
                return
            }
            val goal = sanitizeFreeTextHostPaths((row.opt("goal") as? String).orEmpty()).take(MAX_WORKTREE_GOAL_CHARS)
            val rawStatus = (row.opt("status") as? String)?.trim()?.lowercase()
            if (rawStatus == null || rawStatus !in validUpstreamSubagentStatuses) {
                if (expectedProfile != null) throw NativeTurnUnconfirmed()
                return
            }
            val status = rawStatus
            val model = (row.opt("model") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val elapsedMs = row.nativeInteger("elapsed_ms")?.takeIf { it >= 0L }
            val branch =
                (row.opt("worktree_branch") as? String)?.trim()?.takeIf {
                    it.isNotEmpty() && !it.startsWith("/") && !it.startsWith("\\") && ".." !in it && ':' !in it
                }
            add(
                SubagentRosterItem(
                    subagentId = subagentId,
                    sessionId = sessionId,
                    goal = goal,
                    status = status,
                    model = model,
                    elapsedMs = elapsedMs,
                    worktreeBranch = branch,
                    startedAtEpochMs = normalizeEpochMillis(row.opt("started_at")),
                    execution = row.subagentExecution(),
                    acceptingSteer = row.opt("accepting_steer") as? Boolean,
                ),
            )
        }

        // Primary v1.0.0 contract (tui_gateway/methods_subagents.py): sessions[].tasks[] inheriting session_id.
        val sessions = json.optJSONArray("sessions")
        if (sessions != null) {
            for (sIndex in 0 until sessions.length()) {
                val sessionRow = sessions.optJSONObject(sIndex) ?: continue
                val parentSessionId = (sessionRow.opt("session_id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                if (visibleSessionIds != null && parentSessionId !in visibleSessionIds) continue
                if (expectedProfile != null && !sessionRow.matchesActionOwner(expectedProfile, parentSessionId)) {
                    throw NativeTurnUnconfirmed()
                }
                val tasks = sessionRow.optJSONArray("tasks") ?: continue
                for (tIndex in 0 until tasks.length()) {
                    val taskRow = tasks.optJSONObject(tIndex) ?: continue
                    appendTask(taskRow, parentSessionId)
                }
            }
        }

        // Compatibility fallback: top-level tasks[].
        val rootTasks = json.optJSONArray("tasks")
        if (rootTasks != null) {
            for (index in 0 until rootTasks.length()) {
                val row = rootTasks.optJSONObject(index) ?: continue
                appendTask(row, inheritedSessionId = null)
            }
        }
    }
}

internal fun projectTeammateDeliveries(
    json: JSONObject,
    boundProfile: String,
    authorizedProfiles: Set<String>,
): List<TeammateDeliveryWait> {
    // Primary v1.0.0 contract (tui_gateway/contracts/groups_bot_relay.py): sender is on the response root.
    val rootSender = (json.opt("sender") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    if (json.has("sender") && rootSender != boundProfile) return emptyList()
    val rows = json.optJSONArray("deliveries") ?: json.optJSONArray("items") ?: return emptyList()
    return buildList {
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val rowSender = (row.opt("sender") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            if (row.has("sender") && rowSender != boundProfile) continue
            val effectiveSender = rowSender ?: rootSender
            if (effectiveSender != boundProfile) continue
            val deliveryId = (row.opt("delivery_id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val target = (row.opt("target") as? String)?.trim()?.takeIf(nativeProfileName::matches) ?: continue
            val targetHandle = (row.opt("target_handle") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: target
            val state = (row.opt("state") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "waiting"
            val waitingOn = (row.opt("waiting_on") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val since =
                when (val raw = row.opt("since")) {
                    is Long -> raw.takeIf { it > 0L }
                    is Int -> raw.toLong().takeIf { it > 0L }
                    is Double -> raw.takeIf { it.isFinite() && it > 0.0 }?.toLong()
                    else -> null
                }
            // Deliberately drop row.opt("preview") and row.opt("error").
            add(
                TeammateDeliveryWait(
                    deliveryId = deliveryId,
                    targetProfile = target,
                    targetHandle = targetHandle,
                    state = state,
                    waitingOn = waitingOn,
                    sinceEpochSec = since,
                    canNavigateToTarget = target in authorizedProfiles,
                ),
            )
        }
    }
}

/** Only ids within the pre-write review may be used to evict local state. */
internal data class SessionDeleteResult(
    val deletedIds: Set<String>,
    val unreviewedIds: Set<String> = emptySet(),
) {
    override fun toString() = "SessionDeleteResult"
}

/** Only an unambiguous, non-negative count from the selected Bot can authorize or confirm cleanup. */
internal fun JSONObject.emptySessionReceipt(
    profile: String,
    deleting: Boolean,
): Int? {
    if (has("profile") && opt("profile") != profile) return null
    if (has("ok") && opt("ok") != true || has("success") && opt("success") != true) return null
    if (has("error") && !isNull("error")) return null
    val fields = if (deleting) listOf("deleted", "deleted_count") else listOf("count", "empty_count")
    val count =
        fields
            .filter(::has)
            .map { nativeInteger(it) ?: return null }
            .distinct()
            .singleOrNull() ?: return null
    if (count !in 0L..Int.MAX_VALUE.toLong()) return null
    if (deleting && has("deleted_ids")) {
        val ids = optJSONArray("deleted_ids") ?: return null
        if (ids.length().toLong() != count) return null
        val seen = mutableSetOf<String>()
        for (i in 0 until ids.length()) {
            val id = ids.opt(i) as? String ?: return null
            if (id.isBlank() || !seen.add(id)) return null
        }
    }
    return count.toInt()
}

internal data class ForeignSessionListPage(
    val items: List<ForeignSessionItem>,
    val nextOffset: Int?,
    val unreadable: Int,
)

internal fun projectForeignImport(reply: JSONObject): SessionMutationOutcome<ForeignSessionImportResult> {
    val sessionId = reply.opt("session_id") as? String
    val existing = reply.opt("already_imported") as? Boolean
    if (sessionId == null ||
        validatePhysicalSessionIdForMutation(sessionId) != null ||
        existing == null ||
        reply.opt("ok") == false ||
        reply.opt("imported") == false &&
        !existing
    ) {
        return SessionMutationOutcome.UnknownOutcome("导入结果未确认。请重新预览，检查是否已导入。")
    }
    return SessionMutationOutcome.Applied(
        ForeignSessionImportResult(
            sessionId,
            imported = !existing,
            alreadyImported = existing,
            title = sanitizeFreeTextHostPaths((reply.opt("title") as? String).orEmpty()).take(200),
        ),
    )
}

internal data class ForeignSessionImportResult(
    val sessionId: String,
    val imported: Boolean,
    val alreadyImported: Boolean,
    val title: String,
)

/**
 * Correlates `prompt.background` ACKs with `background.complete` notifications:
 * - Handles out-of-order early arrivals and deduplicates repeated notifications.
 * - Drops cross-account / cross-profile / cross-session / stale-connection events.
 * - Reuses BTW host-path / cwd / credential / error scrubbing.
 */
internal class BackgroundTaskCorrelator {
    private val lock = Any()
    private val earlyArrivals = LinkedHashMap<BtwCorrelationKey, SideTaskResult>()
    private val waiters = HashMap<BtwCorrelationKey, CompletableDeferred<SideTaskResult>>()
    private val completed = LinkedHashSet<BtwCorrelationKey>()

    fun onNotification(
        authGeneration: Long,
        signal: BackgroundCompleteSignal,
    ): BackgroundTaskItem? {
        val taskId = (signal.payload.opt("task_id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val key =
            BtwCorrelationKey(
                authGeneration = authGeneration,
                profile = signal.profile,
                sessionId = signal.sessionId,
                connectionGeneration = signal.connectionGeneration,
                taskId = taskId,
            )
        val sanitizedPayload = sanitizeBackgroundPayload(signal.payload)
        val safeText = (sanitizedPayload.opt("text") as? String)
        val safeError = (sanitizedPayload.opt("error") as? String)
        val sanitized = SideTaskResult(safeText, safeError, signal.epoch, signal.sequence)
        val waiter =
            synchronized(lock) {
                if (!completed.add(key)) return null
                if (completed.size > 128) {
                    val iter = completed.iterator()
                    if (iter.hasNext()) {
                        iter.next()
                        iter.remove()
                    }
                }
                val pending = waiters.remove(key)
                if (pending == null) {
                    if (earlyArrivals.size >= 64) {
                        val firstKey = earlyArrivals.keys.firstOrNull()
                        if (firstKey != null) earlyArrivals.remove(firstKey)
                    }
                    earlyArrivals[key] = sanitized
                }
                pending
            }
        waiter?.complete(sanitized)
        val prompt = (sanitizedPayload.opt("prompt") as? String)?.trim().orEmpty()
        return BackgroundTaskItem(
            taskId = taskId,
            prompt = prompt,
            text = sanitized.text,
            error = sanitized.error,
            pending = false,
        )
    }

    suspend fun awaitResult(
        key: BtwCorrelationKey,
        prompt: String,
        timeoutMillis: Long = 60_000L,
        onResult: (SideTaskResult) -> Unit = {},
    ): BackgroundTaskItem {
        val existing: SideTaskResult?
        val deferred: CompletableDeferred<SideTaskResult>?
        synchronized(lock) {
            existing = earlyArrivals.remove(key)
            deferred =
                if (existing == null) {
                    CompletableDeferred<SideTaskResult>().also { waiters[key] = it }
                } else {
                    null
                }
        }
        val outcome =
            if (existing != null) {
                existing
            } else {
                try {
                    withTimeoutOrNull(timeoutMillis) { checkNotNull(deferred).await() }
                } finally {
                    synchronized(lock) { waiters.remove(key) }
                }
            }
        return if (outcome == null) {
            // Timeout never auto-resubmits.
            BackgroundTaskItem(
                taskId = key.taskId,
                prompt = prompt,
                text = null,
                error = "已受理，等待超时。请在任务记录中核对，未自动重发",
                pending = false,
            )
        } else {
            onResult(outcome)
            BackgroundTaskItem(
                taskId = key.taskId,
                prompt = prompt,
                text = outcome.text,
                error = outcome.error,
                pending = false,
            )
        }
    }

    fun clear() {
        val pending =
            synchronized(lock) {
                earlyArrivals.clear()
                completed.clear()
                waiters.values.toList().also { waiters.clear() }
            }
        pending.forEach { it.cancel() }
    }
}

private class PreMutationSnapshotRejectedException(
    message: String,
) : Exception(message)

internal data class SessionMutationSnapshot(
    val key: SessionWriteKey,
    val membership: ProjectMembership?,
    val exists: Boolean,
    val runtimeRevision: Long,
    val runtimeGeneration: Long,
) {
    val sessionId: String get() = key.physicalSessionId

    override fun toString(): String = "SessionMutationSnapshot(exists=$exists)"
}

internal data class SessionPatchResult(
    val sessionId: String,
    val revision: Long?,
    val title: String?,
    val archived: Boolean?,
    val pinned: Boolean?,
    val unread: Boolean? = null,
    val generation: Long? = null,
)

internal sealed interface ExpandedMessageResult {
    data class Loaded(
        val message: SessionMessage,
    ) : ExpandedMessageResult

    data object Hidden : ExpandedMessageResult

    data object NotFound : ExpandedMessageResult

    data object Unsupported : ExpandedMessageResult

    data class Denied(
        val reason: String,
    ) : ExpandedMessageResult

    data class Failure(
        val message: String,
        val retryable: Boolean,
    ) : ExpandedMessageResult
}

internal data class BtwCorrelationKey(
    val authGeneration: Long,
    val profile: String,
    val sessionId: String,
    val connectionGeneration: Long,
    val taskId: String,
)

/**
 * Correlates `prompt.btw` ACKs with `btw.complete` notifications:
 * - Handles `btw.complete` arriving before ACK.
 * - Deduplicates duplicate notifications.
 * - Drops cross-account / cross-profile / cross-session / stale-connection notifications.
 * - Scrubs error / host-path leaks before exposing `BtwExchange`.
 */
internal class BtwCorrelator {
    private val lock = Any()
    private val earlyArrivals = LinkedHashMap<BtwCorrelationKey, SideTaskResult>()
    private val waiters = HashMap<BtwCorrelationKey, CompletableDeferred<SideTaskResult>>()
    private val completed = LinkedHashSet<BtwCorrelationKey>()

    fun onNotification(
        authGeneration: Long,
        signal: BtwCompleteSignal,
    ): BtwExchange? {
        val taskId = (signal.payload.opt("task_id") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val key =
            BtwCorrelationKey(
                authGeneration = authGeneration,
                profile = signal.profile,
                sessionId = signal.sessionId,
                connectionGeneration = signal.connectionGeneration,
                taskId = taskId,
            )
        val rawText = (signal.payload.opt("text") as? String) ?: (signal.payload.opt("answer") as? String)
        val rawError = signal.payload.opt("error") as? String
        val (text, error) = sanitizeBtwResponse(rawText, rawError)
        val sanitized = SideTaskResult(text, error, signal.epoch, signal.sequence)
        val waiter =
            synchronized(lock) {
                if (!completed.add(key)) return null
                if (completed.size > 128) {
                    val iter = completed.iterator()
                    if (iter.hasNext()) {
                        iter.next()
                        iter.remove()
                    }
                }
                val pending = waiters.remove(key)
                if (pending == null) {
                    if (earlyArrivals.size >= 64) {
                        val firstKey = earlyArrivals.keys.firstOrNull()
                        if (firstKey != null) earlyArrivals.remove(firstKey)
                    }
                    earlyArrivals[key] = sanitized
                }
                pending
            }
        waiter?.complete(sanitized)
        val question = (signal.payload.opt("question") as? String)?.trim().orEmpty().withoutSideUploadTokens()
        return BtwExchange(
            taskId = taskId,
            question = question,
            answer = sanitized.text,
            error = sanitized.error,
            pending = false,
        )
    }

    suspend fun awaitResult(
        key: BtwCorrelationKey,
        question: String,
        timeoutMillis: Long = 30_000L,
        onResult: (SideTaskResult) -> Unit = {},
    ): BtwExchange {
        val existing: SideTaskResult?
        val deferred: CompletableDeferred<SideTaskResult>?
        synchronized(lock) {
            existing = earlyArrivals.remove(key)
            deferred =
                if (existing == null) {
                    CompletableDeferred<SideTaskResult>().also { waiters[key] = it }
                } else {
                    null
                }
        }
        val outcome =
            if (existing != null) {
                existing
            } else {
                try {
                    withTimeoutOrNull(timeoutMillis) { checkNotNull(deferred).await() }
                } finally {
                    synchronized(lock) { waiters.remove(key) }
                }
            }
        return if (outcome == null) {
            // Timeout never auto-resubmits.
            BtwExchange(
                taskId = key.taskId,
                question = question,
                answer = null,
                error = "已受理，等待超时。请在任务记录中核对，未自动重发",
                pending = false,
            )
        } else {
            onResult(outcome)
            BtwExchange(
                taskId = key.taskId,
                question = question,
                answer = outcome.text,
                error = outcome.error,
                pending = false,
            )
        }
    }

    fun clear() {
        val pending =
            synchronized(lock) {
                earlyArrivals.clear()
                completed.clear()
                waiters.values.toList().also { waiters.clear() }
            }
        pending.forEach { it.cancel() }
    }
}

private class ControlReadDisconnected : ApiException("网络或服务器暂不可用，请稍后重试", retryable = true)

internal class SessionControlClient(
    private val origin: HttpUrl,
    client: OkHttpClient,
    private val gateway: NativeGateway,
    private val accountKey: String,
    private val capabilityCache: GatewayCapabilityCache,
    private val writeCoordinator: SessionWriteCoordinator,
    private val currentProfile: () -> String? = { gateway.currentProfile },
) {
    private val sessionsEndpoint = requireNotNull(origin.resolve("/api/sessions"))
    private val modelOptionsEndpoint = requireNotNull(origin.resolve("/api/model/options"))
    private val emptyCleanupInFlight = mutableSetOf<String>()
    private val foreignAllowlistLock = Any()
    private val listedForeignSessionIds = HashMap<Pair<Long, String>, MutableSet<String>>()
    private val http =
        client
            .newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()

    private fun checkProfile(profile: String) {
        if (!nativeProfileName.matches(profile)) {
            throw ApiException("无效的 Bot 名称", 400)
        }
        if (profile == "current" && currentProfile() != profile) {
            throw ApiException("Dashboard 将 current 解释为当前 Bot，无法单独定位同名 Bot", 400)
        }
    }

    private fun capabilityKey(
        profile: String,
        connectionGeneration: Long,
        methodOrEndpoint: String,
        configKey: String? = null,
        sessionId: String? = null,
        currentModel: String? = null,
    ) = GatewayCapabilityKey(
        dashboardOrigin = origin.toString(),
        accountKey = accountKey,
        authGeneration = gateway.authenticationGeneration,
        canonicalProfile = profile,
        connectionGeneration = connectionGeneration,
        methodOrEndpoint = methodOrEndpoint,
        configKey = configKey,
        sessionId = sessionId,
        currentModel = currentModel,
    )

    // ------------------------------------------------------------------------
    // Dashboard HTTP Endpoints (strictly projected, no-store, 1 MiB cap)
    // ------------------------------------------------------------------------

    suspend fun fetchMutationSnapshot(
        profile: String,
        physicalSessionId: String,
        beforeSend: () -> Unit = {},
    ): SessionMutationSnapshot {
        checkProfile(profile)
        validatePhysicalSessionIdForMutation(physicalSessionId)?.let { throw ApiException(it, 400) }
        val url =
            sessionsEndpoint
                .newBuilder()
                .addPathSegment(physicalSessionId)
                .addPathSegment("mutation-snapshot")
                .addQueryParameter("profile", profile)
                .build()
        // An idle pooled connection may have closed before this GET received any response.
        // Never repeat a mutation, an HTTP denial, or a malformed response.
        val json =
            try {
                executeStrictHttpJson(url, method = "GET", beforeSend = beforeSend, guardRead = true)
            } catch (_: ControlReadDisconnected) {
                currentCoroutineContext().ensureActive()
                checkProfile(profile)
                executeStrictHttpJson(url, method = "GET", beforeSend = beforeSend, guardRead = true)
            }
        beforeSend()
        if (json.has("profile") && json.opt("profile") != profile) {
            throw ApiException("会话快照与所选 Bot 不一致", 502)
        }
        val exists = json.opt("exists") as? Boolean ?: throw ApiException("会话快照缺少存在标记", 502)
        val rawSessionId = json.opt("session_id")
        if (exists) {
            if (rawSessionId !is String || rawSessionId.trim() != physicalSessionId) {
                throw ApiException("会话快照 ID 与目标不一致", 502)
            }
        } else if (json.has("session_id") && !json.isNull("session_id")) {
            if (rawSessionId !is String || rawSessionId.trim() != physicalSessionId) {
                throw ApiException("会话快照 ID 与目标不一致", 502)
            }
        }
        val revision =
            json.nativeInteger("runtime_revision")?.takeIf { it >= 0L }
                ?: if (!exists) 0L else throw ApiException("会话快照版本号无效", 502)
        val generation =
            json.nativeInteger("runtime_generation")?.takeIf { it >= 0L }
                ?: if (!exists) 0L else throw ApiException("会话快照代次无效", 502)
        // Preserve the distinction between a missing project field and an explicit unassigned session.
        return SessionMutationSnapshot(
            key = SessionWriteKey(accountKey, profile, physicalSessionId),
            membership = ProjectMembership.stored(json),
            exists = exists,
            runtimeRevision = revision,
            runtimeGeneration = generation,
        )
    }

    fun validatePatchBody(
        profile: String,
        body: JSONObject,
    ): JSONObject {
        checkProfile(profile)
        for (key in body.keys()) {
            if (key !in allowedPatchBodyKeys) {
                throw ApiException("不允许通过手机修改会话字段：$key", 400)
            }
        }
        if (body.opt("profile") != profile) throw ApiException("会话修改缺少匹配的 Bot 身份", 400)
        val requestId = (body.opt("request_id") as? String)?.trim()
        if (requestId.isNullOrEmpty()) throw ApiException("会话修改缺少请求标识", 400)
        if (body.nativeInteger("expected_revision")?.let { it >= 0L } != true) throw ApiException("会话修改版本号无效", 400)
        if (body.nativeInteger("expected_generation")?.let { it >= 0L } != true) throw ApiException("会话修改代次无效", 400)
        var changedCount = 0
        if (body.has("title")) {
            val title = (body.opt("title") as? String)?.trim() ?: throw ApiException("会话标题格式无效", 400)
            if (title.isEmpty() || title.codePointCount(0, title.length) > 200) {
                throw ApiException("会话标题须为 1 至 200 字", 400)
            }
            changedCount++
        }
        if (body.has("archived")) {
            if (body.opt("archived") !is Boolean) throw ApiException("归档状态必须是布尔值", 400)
            changedCount++
        }
        if (body.has("pinned")) {
            if (body.opt("pinned") !is Boolean) throw ApiException("置顶状态必须是布尔值", 400)
            changedCount++
        }
        if (body.has("unread")) {
            if (body.opt("unread") !is Boolean) throw ApiException("未读状态必须是布尔值", 400)
            changedCount++
        }
        if (body.has("project_membership")) {
            if (changedCount != 0 || ProjectMembership.parse(body.optJSONObject("project_membership")) == null) {
                throw ApiException("会话归类必须单独提交并带有效的目标", 400)
            }
            changedCount++
        }
        if (changedCount == 0) throw ApiException("至少提供一项要修改的会话属性", 400)
        return JSONObject(body.toString())
    }

    /** Read the actual flag and write fence. A directory page may have omitted unread or gone stale. */
    suspend fun reviewSession(
        target: BatchTarget,
        guard: () -> Unit,
    ): BatchSnapshot {
        val (profile, id) = target
        if (profile == "all" || target.owner.account != accountKey) throw ApiException("会话身份已变化", 403)
        val snapshot = fetchMutationSnapshot(profile, id, guard)
        if (!snapshot.exists) throw ApiException("会话已不存在。请刷新列表。", 404)
        val url =
            sessionsEndpoint
                .newBuilder()
                .addPathSegment(id)
                .addQueryParameter("profile", profile)
                .build()
        val detail = executeStrictHttpJson(url, method = "GET", beforeSend = guard, guardRead = true)
        guard()
        val source = detail.nativeText("source")
        if (detail.opt("id") != id ||
            detail.opt("profile") != profile ||
            detail.has("session_id") &&
            detail.opt("session_id") != id ||
            detail.has("ok") &&
            detail.opt("ok") != true ||
            detail.has("success") &&
            detail.opt("success") != true ||
            detail.has("error") &&
            !detail.isNull("error") ||
            detail.nativeInteger("runtime_revision") != snapshot.runtimeRevision ||
            detail.nativeInteger("runtime_generation") != snapshot.runtimeGeneration ||
            source.isBlank() ||
            target.source != null &&
            source != target.source ||
            detail.directoryFlag("hidden") ||
            detail.directoryFlag("is_internal_child")
        ) {
            throw ApiException("会话已变化。请重新核对。", 409)
        }
        val segments = mutableSetOf<String>()
        if (detail.has("_lineage_ids")) {
            val ids = detail.optJSONArray("_lineage_ids") ?: throw ApiException("会话范围不明确", 502)
            for (index in 0 until ids.length()) {
                val segment = ids.opt(index) as? String ?: throw ApiException("会话范围不明确", 502)
                if (validatePhysicalSessionIdForMutation(segment) != null || !segments.add(segment)) {
                    throw ApiException("会话范围不明确", 502)
                }
            }
            // A lineage without the reviewed representative is not evidence of common ownership.
            if (segments.isNotEmpty() && id !in segments) throw ApiException("会话范围不明确", 502)
        }
        segments.add(id)
        if (!detail.isNull("_lineage_root_id") && (detail.opt("_lineage_root_id") as? String) !in segments) {
            throw ApiException("会话范围不明确", 502)
        }
        return BatchSnapshot(
            target,
            snapshot.runtimeRevision,
            snapshot.runtimeGeneration,
            detail.sessionFlag("pinned") ?: throw ApiException("无法确认置顶状态", 502),
            detail.sessionFlag("archived") ?: throw ApiException("无法确认归档状态", 502),
            detail.sessionFlag("unread"),
            segments,
            detail.nativeText("title").takeIf(String::isNotBlank) ?: target.title,
        )
    }

    suspend fun updateReviewedFlag(
        reviewed: BatchSnapshot,
        action: SessionBatchAction,
        guard: () -> Unit,
    ): SessionMutationOutcome<SessionPatchResult> {
        val (profile, id) = reviewed.target
        val field = action.field ?: return SessionMutationOutcome.Rejected("请选择标记")
        if (profile == "all" ||
            reviewed.target.owner.account != accountKey ||
            reviewed.flag(action) == null
        ) {
            return SessionMutationOutcome.Rejected("会话状态不明确。请重新核对。")
        }
        val payload =
            JSONObject()
                .put("profile", profile)
                .put("request_id", Api.newIdempotencyKey())
                .put("expected_revision", reviewed.revision)
                .put("expected_generation", reviewed.generation)
                .put(field, action.value)
        return writeCoordinator.runSerializedMutation(
            key = SessionWriteKey(accountKey, profile, id),
            allowIdempotentSatisfaction = false,
            execute = { patchSessionRaw(profile, id, payload, guard, reviewedFlag = true) },
            refreshOnce = { null },
        )
    }

    suspend fun patchSessionRaw(
        profile: String,
        physicalSessionId: String,
        body: JSONObject,
        beforeSend: () -> Unit = {},
        reviewedFlag: Boolean = false,
    ): SessionPatchResult {
        checkProfile(profile)
        validatePhysicalSessionIdForMutation(physicalSessionId)?.let { throw ApiException(it, 400) }
        val validated = validatePatchBody(profile, body)
        val url =
            sessionsEndpoint
                .newBuilder()
                .addPathSegment(physicalSessionId)
                .build()
        val reply = executeStrictHttpJson(url, method = "PATCH", body = validated, beforeSend = beforeSend)
        if (reply.has("ok") &&
            reply.opt("ok") != true ||
            reply.has("success") &&
            reply.opt("success") != true ||
            reply.has("request_id") &&
            reply.opt("request_id") != validated.opt("request_id")
        ) {
            throw ApiException("会话修改回执未确认成功，请刷新核对", 502, maybeAccepted = true)
        }
        if (reply.has("error") && !reply.isNull("error")) {
            val rawError = reply.opt("error")
            val hasError =
                when (rawError) {
                    is Boolean -> rawError
                    is String -> rawError.isNotBlank()
                    else -> true
                }
            if (hasError) {
                throw ApiException("会话修改回执包含错误，请刷新核对", 502, maybeAccepted = true)
            }
        }
        var hasPositiveStatus = false
        if (reply.has("status") && !reply.isNull("status")) {
            val status = (reply.opt("status") as? String)?.trim()?.lowercase()
            if (status !in setOf("ok", "updated", "applied", "success", "replayed")) {
                throw ApiException("会话修改回执状态异常，请刷新核对", 502, maybeAccepted = true)
            }
            hasPositiveStatus = true
        }
        if (reply.has("profile") && reply.opt("profile") != profile) {
            throw ApiException("回执属于其他 Bot，请刷新核对", 502, maybeAccepted = true)
        }
        val rawId = if (reply.has("id") && !reply.isNull("id")) reply.opt("id") else null
        val rawSessionId = if (reply.has("session_id") && !reply.isNull("session_id")) reply.opt("session_id") else null
        val idMatches = rawId is String && rawId.trim() == physicalSessionId
        val sessionIdMatches = rawSessionId is String && rawSessionId.trim() == physicalSessionId
        if ((rawId != null && !idMatches) ||
            (rawSessionId != null && !sessionIdMatches) ||
            (!idMatches && !sessionIdMatches)
        ) {
            throw ApiException("回执会话与目标不一致，请刷新核对", 502, maybeAccepted = true)
        }
        var requestedFieldCount = 0
        var echoedFieldCount = 0
        if (validated.has("title")) {
            requestedFieldCount++
            if (reply.has("title")) {
                val requestedTitle = (validated.opt("title") as? String)?.trim()
                val returnedTitle = (reply.opt("title") as? String)?.trim()
                if (returnedTitle == null || returnedTitle != requestedTitle) {
                    throw ApiException("回执标题与请求不一致，请刷新核对", 502, maybeAccepted = true)
                }
                echoedFieldCount++
            }
        }
        if (validated.has("archived")) {
            requestedFieldCount++
            if (reply.has("archived")) {
                val requestedArchived = validated.opt("archived") as? Boolean
                val returnedArchived = reply.opt("archived") as? Boolean
                if (returnedArchived == null || returnedArchived != requestedArchived) {
                    throw ApiException("回执归档状态与请求不一致，请刷新核对", 502, maybeAccepted = true)
                }
                echoedFieldCount++
            }
        }
        if (validated.has("pinned")) {
            requestedFieldCount++
            if (reply.has("pinned")) {
                val requestedPinned = validated.opt("pinned") as? Boolean
                val returnedPinned = reply.opt("pinned") as? Boolean
                if (returnedPinned == null || returnedPinned != requestedPinned) {
                    throw ApiException("回执置顶状态与请求不一致，请刷新核对", 502, maybeAccepted = true)
                }
                echoedFieldCount++
            }
        }
        if (validated.has("unread")) {
            requestedFieldCount++
            if (reply.opt("unread") != validated.opt("unread")) {
                throw ApiException("回执未读状态不一致。请刷新核对。", 502, maybeAccepted = true)
            }
            echoedFieldCount++
        }
        if (reviewedFlag) {
            val revision = reply.nativeInteger("revision")
            val generation = reply.nativeInteger("execution_generation")
            if (requestedFieldCount != 1 ||
                echoedFieldCount != 1 ||
                reply.opt("session_id") != physicalSessionId ||
                reply.opt("operation") != "sidebar" ||
                revision == null ||
                revision <= validated.getLong("expected_revision") ||
                generation != validated.nativeInteger("expected_generation") ||
                reply.has("runtime_generation") &&
                reply.nativeInteger("runtime_generation") != generation ||
                reply.has("runtime_revision") &&
                reply.nativeInteger("runtime_revision") != revision
            ) {
                throw ApiException("修改结果未确认。请重新核对。", 502, maybeAccepted = true)
            }
        }
        val membership = ProjectMembership.parse(validated.optJSONObject("project_membership"))
        if (membership != null) {
            val expected = validated.nativeInteger("expected_revision") ?: throw ApiException("缺少会话版本", 400)
            val revision = reply.nativeInteger("revision")
            if (reply.opt("operation") != "sidebar" ||
                reply.opt("session_id") != physicalSessionId ||
                revision == null ||
                revision <= expected ||
                (reply.has("runtime_revision") && reply.nativeInteger("runtime_revision") != revision) ||
                ProjectMembership.parse(reply.optJSONObject("project_membership")) != membership ||
                ProjectMembership.stored(reply) != membership
            ) {
                throw ApiException("归类结果与会话不一致，请刷新项目核对", 502, maybeAccepted = true)
            }
            requestedFieldCount++
            echoedFieldCount++
        }
        val hasExplicitSuccess =
            reply.opt("ok") == true ||
                hasPositiveStatus ||
                (requestedFieldCount > 0 && echoedFieldCount == requestedFieldCount)
        if (!hasExplicitSuccess) {
            throw ApiException("会话修改回执缺少确认信息，请刷新核对", 502, maybeAccepted = true)
        }
        return SessionPatchResult(
            sessionId = physicalSessionId,
            revision = reply.nativeInteger("runtime_revision") ?: reply.nativeInteger("revision"),
            title = (reply.opt("title") as? String)?.takeIf { it.isNotBlank() },
            archived = reply.opt("archived") as? Boolean,
            pinned = reply.opt("pinned") as? Boolean,
            unread = reply.opt("unread") as? Boolean,
            generation = reply.nativeInteger("execution_generation"),
        )
    }

    suspend fun changeProjectMembership(
        confirmed: SessionMutationSnapshot,
        choice: ProjectMembership,
        beforeSend: () -> Unit,
    ): SessionMutationOutcome<ProjectMembership> {
        val key = confirmed.key
        if (accountKey != key.accountKey || !confirmed.exists || confirmed.membership == null) {
            return SessionMutationOutcome.Rejected("会话的项目归属尚未核实")
        }
        if (confirmed.membership == choice) return SessionMutationOutcome.Rejected("会话已经是这种归类")
        val payload =
            JSONObject()
                .put("profile", key.profile)
                .put("request_id", Api.newIdempotencyKey())
                .put("expected_revision", confirmed.runtimeRevision)
                .put("expected_generation", confirmed.runtimeGeneration)
                .put("project_membership", choice.wire())
        // Keep the revision the person reviewed. Replacing it here would silently overwrite a concurrent move.
        return writeCoordinator.runSerializedMutation(
            key = key,
            allowIdempotentSatisfaction = true,
            execute = {
                patchSessionRaw(key.profile, key.physicalSessionId, payload, beforeSend)
                choice
            },
            refreshOnce = {
                fetchMutationSnapshot(key.profile, key.physicalSessionId, beforeSend).takeIf { it.exists }?.membership
            },
            isAlreadySatisfied = { it == choice },
        )
    }

    suspend fun patchSession(
        profile: String,
        physicalSessionId: String,
        title: String? = null,
        archived: Boolean? = null,
        pinned: Boolean? = null,
        requestId: String = Api.newIdempotencyKey(),
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<SessionPatchResult> {
        checkProfile(profile)
        validatePhysicalSessionIdForMutation(physicalSessionId)?.let {
            return SessionMutationOutcome.Rejected(it)
        }
        val cleanTitle = title?.trim()
        if (cleanTitle != null && (cleanTitle.isEmpty() || cleanTitle.codePointCount(0, cleanTitle.length) > 200)) {
            return SessionMutationOutcome.Rejected("会话标题须为 1 至 200 字")
        }
        if (cleanTitle == null && archived == null && pinned == null) {
            return SessionMutationOutcome.Rejected("至少提供一项要修改的会话属性")
        }
        val key = SessionWriteKey(accountKey, profile, physicalSessionId)
        return writeCoordinator.runSerializedMutation(
            key = key,
            allowIdempotentSatisfaction = true,
            missingReason = "暂时找不到目标会话，请刷新后核对",
            execute = {
                val snapshot = fetchPreMutationSnapshotLocked(profile, physicalSessionId, beforeSend = beforeSend)
                if (!snapshot.exists) {
                    throw PreMutationSnapshotRejectedException("会话已不存在，无法修改")
                }
                val payload =
                    JSONObject()
                        .put("profile", profile)
                        .put("request_id", requestId)
                        .put("expected_revision", snapshot.runtimeRevision)
                        .put("expected_generation", snapshot.runtimeGeneration)
                        .apply {
                            if (cleanTitle != null) put("title", cleanTitle)
                            if (archived != null) put("archived", archived)
                            if (pinned != null) put("pinned", pinned)
                        }
                patchSessionRaw(profile, physicalSessionId, payload, beforeSend = beforeSend)
            },
            refreshOnce = {
                val info = fetchSessionMetadata(profile, physicalSessionId, beforeSend = beforeSend) ?: return@runSerializedMutation null
                SessionPatchResult(
                    sessionId = physicalSessionId,
                    revision = null,
                    title = info.title,
                    archived = info.archived,
                    pinned = info.pinned,
                )
            },
            isAlreadySatisfied = { latest ->
                (cleanTitle == null || latest.title == cleanTitle) &&
                    (archived == null || latest.archived == archived) &&
                    (pinned == null || latest.pinned == pinned)
            },
        )
    }

    suspend fun deleteSession(
        profile: String,
        physicalSessionId: String,
        knownPinned: Boolean = false,
        pinnedDeleteConfirmed: Boolean = false,
        requestId: String = Api.newIdempotencyKey(),
        expectedRevision: Long? = null,
        expectedGeneration: Long? = null,
        keepPinned: Boolean = false,
        reviewed: BatchSnapshot? = null,
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<SessionDeleteResult> {
        // Hard pre-call intercept BEFORE constructing any HTTP Call (outbound count == 0).
        checkProfile(profile)
        validatePhysicalSessionIdForMutation(physicalSessionId)?.let {
            return SessionMutationOutcome.Rejected(it)
        }
        if (reviewed != null &&
            (
                !reviewed.target.accepts() ||
                    reviewed.target.owner.account != accountKey ||
                    reviewed.target.profile != profile ||
                    reviewed.target.id != physicalSessionId ||
                    reviewed.revision != expectedRevision ||
                    reviewed.generation != expectedGeneration ||
                    reviewed.pinned != knownPinned ||
                    physicalSessionId !in reviewed.segments ||
                    reviewed.segments.any { validatePhysicalSessionIdForMutation(it) != null }
            )
        ) {
            return SessionMutationOutcome.Rejected("删除范围已变化。请重新核对。")
        }
        // Freeze before suspension. A launch without a review has authority over the exact id only.
        val reviewedIds = reviewed?.deletionScope() ?: setOf(physicalSessionId)
        if (knownPinned && (!pinnedDeleteConfirmed || keepPinned)) {
            return SessionMutationOutcome.Rejected("此会话已置顶，请二次确认后再删除")
        }
        if ((expectedRevision != null && expectedRevision < 0L) ||
            (expectedGeneration != null && expectedGeneration < 0L)
        ) {
            return SessionMutationOutcome.Rejected("无效的会话版本参数")
        }
        val key = SessionWriteKey(accountKey, profile, physicalSessionId)
        return writeCoordinator.runSerializedMutation(
            key = key,
            allowIdempotentSatisfaction = false,
            execute = {
                val rev: Long
                val gen: Long
                if (expectedRevision != null && expectedGeneration != null) {
                    rev = expectedRevision
                    gen = expectedGeneration
                } else {
                    val snapshot = fetchPreMutationSnapshotLocked(profile, physicalSessionId, beforeSend = beforeSend)
                    if (!snapshot.exists) {
                        throw PreMutationSnapshotRejectedException("会话已不存在，无需重复删除")
                    }
                    rev = snapshot.runtimeRevision
                    gen = snapshot.runtimeGeneration
                }
                val url =
                    sessionsEndpoint
                        .newBuilder()
                        .addPathSegment(physicalSessionId)
                        .addQueryParameter("profile", profile)
                        .addQueryParameter("request_id", requestId)
                        .addQueryParameter("expected_revision", rev.toString())
                        .addQueryParameter("expected_generation", gen.toString())
                        .apply { if (keepPinned) addQueryParameter("keep_pinned", "true") }
                        .build()
                val outcome = executeStrictDelete(url, profile, physicalSessionId, reviewedIds, beforeSend = beforeSend)
                if (outcome != null) {
                    outcome
                } else {
                    // Verify exact target absence only when delete returns ambiguous 404.
                    val check = fetchMutationSnapshot(profile, physicalSessionId, beforeSend = beforeSend)
                    if (!check.exists) {
                        SessionDeleteResult(setOf(physicalSessionId))
                    } else {
                        throw ApiException("删除结果未能确认，请刷新核对", maybeAccepted = true)
                    }
                }
            },
            refreshOnce = {
                val snapshot =
                    try {
                        fetchMutationSnapshot(profile, physicalSessionId, beforeSend = beforeSend)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: ApiException) {
                        if (error.httpCode == 401 || error.httpCode == 403) throw error
                        null
                    } catch (_: Exception) {
                        null
                    }
                snapshot?.let { SessionDeleteResult(if (!it.exists) setOf(physicalSessionId) else emptySet()) }
            },
        )
    }

    private suspend fun fetchPreMutationSnapshotLocked(
        profile: String,
        physicalSessionId: String,
        beforeSend: () -> Unit = {},
    ): SessionMutationSnapshot =
        try {
            fetchMutationSnapshot(profile, physicalSessionId, beforeSend = beforeSend)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            when {
                error.httpCode == 401 || error.httpCode == 403 -> throw error
                error.httpCode in setOf(404, 405, 501) ->
                    throw ApiException(error.message.orEmpty(), httpCode = error.httpCode, retryable = false, maybeAccepted = false)
                else -> throw PreMutationSnapshotRejectedException(error.message.orEmpty())
            }
        }

    suspend fun searchSessions(
        profile: String,
        query: String,
        limit: Int = 30,
        includeExternalSources: Boolean = false,
        authorizedProfiles: Set<String> = setOf(profile),
        guard: () -> Unit = {},
    ): List<RemoteSessionSearchHit> {
        checkProfile(profile)
        if (profile !in authorizedProfiles) throw ApiException("当前账号无权搜索该 Bot 会话", 403)
        val trimmed = query.trim()
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length) > 200) {
            throw ApiException("请输入 1 至 200 字的搜索关键词", 400)
        }
        val boundedLimit = limit.coerceIn(1, 50)
        val authGen = gateway.authenticationGeneration
        val builder =
            sessionsEndpoint
                .newBuilder()
                .addPathSegment("search")
                .addQueryParameter("q", trimmed)
                .addQueryParameter("limit", boundedLimit.toString())
                .addQueryParameter("profile", profile)
        if (!includeExternalSources) {
            builder.addQueryParameter("sources", directDirectorySources.joinToString(","))
        }
        val json = executeStrictHttpJson(builder.build(), method = "GET", beforeSend = guard, guardRead = true)
        guard()
        if (gateway.authenticationGeneration != authGen) throw CancellationException("登录状态已变化")
        if (json.has("profile") && json.opt("profile") != profile) {
            throw ApiException("搜索结果与所选 Bot 不一致", 502)
        }
        val rows = json.optJSONArray("results") ?: throw ApiException("搜索结果格式无效", 502)
        return buildList {
            for (index in 0 until minOf(rows.length(), boundedLimit)) {
                val row = rows.optJSONObject(index) ?: continue
                val rowProfile = (row.opt("profile") as? String)?.trim() ?: continue
                if (rowProfile != profile || rowProfile !in authorizedProfiles) continue
                val source = (row.opt("source") as? String)?.trim().orEmpty()
                if (source.isEmpty() || !includeExternalSources && !isVerifiedDirectSource(source)) continue
                val sessionId =
                    (row.opt("session_id") as? String)?.trim()
                        ?: (row.opt("id") as? String)?.trim()
                        ?: continue
                if (validatePhysicalSessionIdForMutation(sessionId) != null || row.has("id") && row.opt("id") != sessionId) continue
                val lineage =
                    (row.opt("lineage_root") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                        ?: (row.opt("_lineage_root_id") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                        ?: sessionId
                if (validatePhysicalSessionIdForMutation(lineage) != null) continue
                val title = (row.opt("title") as? String)?.trim().orEmpty()
                val snippet = (row.opt("snippet") as? String)?.trim().orEmpty().take(1600)
                val archived = row.optBoolean("archived") || row.optInt("archived", 0) == 1
                val lastActiveAt =
                    (row.opt("last_active") as? Number)
                        ?.toDouble()
                        ?.takeIf { it.isFinite() && it > 0.0 && it < Long.MAX_VALUE / 1000.0 }
                        ?.let { (it * 1000.0).toLong() }
                        ?: 0L
                add(
                    RemoteSessionSearchHit(
                        sessionId = sessionId,
                        lineageRootId = lineage,
                        profile = rowProfile,
                        title = title,
                        snippet = snippet,
                        source = source,
                        archived = archived,
                        lastActiveAt = lastActiveAt,
                    ),
                )
            }
        }
    }

    suspend fun expandMessage(
        profile: String,
        sessionId: String,
        messageId: Long,
        inlineImages: Boolean = false,
        beforeSend: () -> Unit = {},
    ): ExpandedMessageResult {
        checkProfile(profile)
        validatePhysicalSessionIdForMutation(sessionId)?.let {
            return ExpandedMessageResult.Failure(it, retryable = false)
        }
        if (messageId <= 0L) return ExpandedMessageResult.Failure("无效的消息编号", retryable = false)
        val endpointKey = capabilityKey(profile, 0L, "GET /api/sessions/{id}/messages/{id}")
        val probed =
            capabilityCache.probeHttpOnce(endpointKey, resourceScoped = true) {
                val url =
                    sessionsEndpoint
                        .newBuilder()
                        .addPathSegment(sessionId)
                        .addPathSegment("messages")
                        .addPathSegment(messageId.toString())
                        .addQueryParameter("profile", profile)
                        .addQueryParameter("inline_images", inlineImages.toString())
                        .build()
                executeStrictHttpJson(url, method = "GET", beforeSend = beforeSend, guardRead = true)
            }
        return when (probed) {
            CachedProbeResult.Unsupported -> ExpandedMessageResult.Unsupported
            is CachedProbeResult.ResourceUnavailable -> ExpandedMessageResult.NotFound
            is CachedProbeResult.Denied -> ExpandedMessageResult.Denied(probed.reason)
            is CachedProbeResult.TransientFailure -> {
                val message =
                    probed.error.message
                        .orEmpty()
                        .ifBlank { "加载完整输出失败" }
                ExpandedMessageResult.Failure(message, retryable = true)
            }
            is CachedProbeResult.Available -> {
                val json = probed.value
                // Triple identity verification: profile + session_id + message.id.
                if (json.nativeText("profile") != profile || json.nativeText("session_id") != sessionId) {
                    return ExpandedMessageResult.Failure("消息详情与当前会话或 Bot 不符", retryable = false)
                }
                val messageObj = json.optJSONObject("message") ?: return ExpandedMessageResult.Failure("消息详情格式无效", retryable = false)
                val returnedId = messageObj.nativeInteger("id") ?: messageObj.nativeInteger("message_id")
                if (returnedId != messageId) {
                    return ExpandedMessageResult.Failure("返回的消息编号与请求不符", retryable = false)
                }
                val parsed =
                    readHistoryRows(JSONArray().put(messageObj)).singleOrNull()
                        ?: return ExpandedMessageResult.Failure("无法解析消息内容", retryable = false)
                if (parsed.role == "hidden") {
                    ExpandedMessageResult.Hidden
                } else {
                    ExpandedMessageResult.Loaded(parsed)
                }
            }
        }
    }

    suspend fun fetchModelCatalogHttp(
        profile: String,
        beforeSend: () -> Unit = {},
    ): ModelCatalogSnapshot {
        checkProfile(profile)
        val url =
            modelOptionsEndpoint
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("include_unconfigured", "false")
                .build()
        val json = executeStrictHttpJson(url, method = "GET", beforeSend = beforeSend)
        beforeSend()
        return projectDesensitizedModelCatalog(json, expectedProfile = profile)
    }

    /**
     * Dedicated read-only `GET /api/sessions/empty/count?profile=P`.
     * Single-session `deleteSession` remains strictly blocked against the reserved `"empty"` segment.
     */
    suspend fun emptySessionCount(
        profile: String,
        beforeSend: () -> Unit = {},
    ): CachedProbeResult<Int> {
        if (profile == "all" || profile == "current") {
            return CachedProbeResult.Denied("请选择具体的 Bot")
        }
        try {
            checkProfile(profile)
        } catch (error: ApiException) {
            return CachedProbeResult.Denied(error.message.orEmpty().ifBlank { "无效的 Bot 名称" })
        }
        val endpointKey = capabilityKey(profile, 0L, "GET /api/sessions/empty/count")
        return capabilityCache.probeHttpOnce(endpointKey, resourceScoped = false) {
            val url =
                sessionsEndpoint
                    .newBuilder()
                    .addPathSegment("empty")
                    .addPathSegment("count")
                    .addQueryParameter("profile", profile)
                    .build()
            val reply = executeStrictHttpJson(url, method = "GET", beforeSend = beforeSend, guardRead = true)
            reply.emptySessionReceipt(profile, deleting = false)
                ?: throw ApiException("未能核实空会话数量", 502)
        }
    }

    /**
     * The server removes all currently eligible sessions, with no compare-and-delete endpoint.
     * Check the reviewed count again before a single write. Never infer success from a missing receipt.
     */
    suspend fun deleteEmptySessions(
        profile: String,
        knownCount: Int,
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<Int> {
        if (profile == "all" || profile == "current" || !nativeProfileName.matches(profile)) {
            return SessionMutationOutcome.Rejected("请选择具体的 Bot")
        }
        if (knownCount <= 0) return SessionMutationOutcome.Rejected("没有可清理的空会话")
        if (!synchronized(emptyCleanupInFlight) { emptyCleanupInFlight.add(profile) }) {
            return SessionMutationOutcome.Rejected("空会话正在清理")
        }
        try {
            val current = emptySessionCount(profile, beforeSend)
            if (current == CachedProbeResult.Unsupported) return SessionMutationOutcome.Unavailable
            if (current !is CachedProbeResult.Available || current.value != knownCount) {
                return SessionMutationOutcome.Rejected("请重新统计空会话")
            }
            currentCoroutineContext().ensureActive()
            val url =
                sessionsEndpoint
                    .newBuilder()
                    .addPathSegment("empty")
                    .addQueryParameter("profile", profile)
                    .build()
            return try {
                val receipt = executeStrictHttpJson(url, method = "DELETE", beforeSend = beforeSend)
                val deleted = receipt.emptySessionReceipt(profile, deleting = true)
                if (deleted != knownCount) {
                    SessionMutationOutcome.UnknownOutcome("请重新统计空会话")
                } else {
                    SessionMutationOutcome.Applied(knownCount)
                }
            } catch (error: ApiException) {
                when {
                    error.httpCode == 401 || error.httpCode == 403 -> throw error
                    error.httpCode in setOf(404, 405, 501) && !error.maybeAccepted -> SessionMutationOutcome.Unavailable
                    error.maybeAccepted || error.httpCode in setOf(502, 503) ->
                        SessionMutationOutcome.UnknownOutcome("请重新统计空会话")
                    else -> SessionMutationOutcome.Rejected("未能清理空会话")
                }
            }
        } finally {
            synchronized(emptyCleanupInFlight) { emptyCleanupInFlight.remove(profile) }
        }
    }

    // ------------------------------------------------------------------------
    // WS Session Controls (Authority gated + Capability cached + Desensitized)
    // ------------------------------------------------------------------------

    /**
     * A fresh draft reads the catalog and its Bot's default on the same profile lease.
     * Publish the models first so an optional config read cannot hold up the picker.
     * Session-bound reads and plain catalog consumers never borrow a draft default.
     */
    suspend fun fetchModelCatalog(
        profile: String,
        connection: NativeGatewayConnection? = null,
        sessionId: String? = null,
        connectionGeneration: Long = gateway.withProfile(profile).currentConnectionGeneration,
        services: ServiceAvailability? = null,
        current: () -> Boolean = { true },
        onFirstTurnModels: ((ModelCatalogSnapshot) -> Unit)? = null,
    ): ModelCatalogSnapshot {
        checkProfile(profile)
        val startAuth = gateway.authenticationGeneration
        val route = services?.socket(profile)
        val network = services?.let { it.epochFor(it.socket(profile)) }

        fun checkAuth() {
            if (gateway.authenticationGeneration != startAuth || !current()) throw CancellationException("登录状态已变化")
            if (services != null && route != null && services.epochFor(route) != network) {
                throw ServiceReadDeferred(ServiceIssue.INTERRUPTED, null)
            }
        }

        suspend fun http(): ModelCatalogSnapshot {
            checkAuth()
            services?.requireRead(services.rest("/api/model/options", profile = profile))
            return fetchModelCatalogHttp(profile, ::checkAuth)
        }

        suspend fun read(
            handle: NativeGatewayConnection,
            generation: Long,
            sid: String?,
        ): CachedProbeResult<JSONObject> {
            val key = capabilityKey(profile, generation, "model.options")
            return capabilityCache.probeWsOnce(key, handle.contract) {
                val params = JSONObject().put("include_unconfigured", false)
                if (!sid.isNullOrBlank()) params.put("session_id", sid)
                checkAuth()
                services?.requireRead(services.rpc("model.options", profile, sid))
                handle.call("model.options", params, ::checkAuth)
            }
        }

        suspend fun resolve(result: CachedProbeResult<JSONObject>): ModelCatalogSnapshot {
            checkAuth()
            return when (result) {
                is CachedProbeResult.Available -> projectDesensitizedModelCatalog(result.value, expectedProfile = profile)
                is CachedProbeResult.Denied -> throw ApiException("当前账号无权读取该 Bot 的模型目录", 403)
                CachedProbeResult.Unsupported, is CachedProbeResult.ResourceUnavailable -> http()
                is CachedProbeResult.TransientFailure -> {
                    // A throttle, access refusal or network transition is not permission
                    // to circumvent the server's limits via a second transport.
                    val failure = result.error
                    if (failure is ServiceReadDeferred &&
                        failure.issue != ServiceIssue.UNSUPPORTED ||
                        failure is ApiException &&
                        failure.httpCode in setOf(401, 403, 429, 503)
                    ) {
                        throw failure
                    }
                    http()
                }
            }
        }

        checkAuth()
        if (connection != null) return resolve(read(connection, connectionGeneration, sessionId))
        if (services != null) services.gatewayReads(profile).forEach { services.requireRead(it) }
        var opened = false
        return try {
            gateway.withProfileWorkspace(profile, expectedAuthentication = startAuth) { handle, generation ->
                opened = true
                val catalog = resolve(read(handle, generation, null))
                if (onFirstTurnModels == null ||
                    handle.contract != NativeChatContract.SessionAuthority ||
                    catalog.effortsFor(catalog.currentProvider, catalog.currentModel, defaultWhenSilent = true).isEmpty()
                ) {
                    return@withProfileWorkspace catalog
                }
                onFirstTurnModels(catalog)
                if (services?.mayRead(services.rpc("config.get", profile)) == false) return@withProfileWorkspace catalog
                val result = withTimeoutOrNull(5_000L) { readReasoningEffort(handle, profile, null, generation, ::checkAuth) }
                checkAuth()
                val effort = (result as? CachedProbeResult.Available)?.value
                catalog.copy(defaultReasoningEffort = effort)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (opened || error is ServiceReadDeferred || error is ApiException && error.httpCode in setOf(401, 403, 429, 503)) {
                throw error
            }
            resolve(GatewayCapabilityCache.classifyWsException("model.options", error))
        }
    }

    suspend fun readReasoningEffort(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String?,
        connectionGeneration: Long,
        beforeSend: () -> Unit = {},
    ): CachedProbeResult<String?> {
        beforeSend()
        // A server can support session-bound reads but reject profile defaults. Cache those separately.
        val key = capabilityKey(profile, connectionGeneration, "config.get", configKey = "reasoning", sessionId = sessionId)
        return capabilityCache.probeWsOnce(key, connection.contract) {
            val params = JSONObject().put("key", "reasoning")
            if (sessionId != null) params.put("session_id", sessionId)
            val reply = connection.call("config.get", params, beforeSend)
            beforeSend()
            // Only read `value`; never overwrite local `show_reasoning` using `display`.
            reply.checkControlOwner(profile, sessionId)
            (reply.opt("value") as? String)?.trim()?.takeIf { it in sessionReasoningEfforts }
        }
    }

    suspend fun readServiceTier(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        currentModel: String,
        connectionGeneration: Long,
        beforeSend: () -> Unit = {},
    ): CachedProbeResult<CachedServiceTierState> {
        val key =
            capabilityKey(
                profile = profile,
                connectionGeneration = connectionGeneration,
                methodOrEndpoint = "config.get",
                configKey = "service_tier",
                sessionId = sessionId,
                currentModel = currentModel,
            )
        beforeSend()
        capabilityCache.cachedServiceTier(key)?.let { return CachedProbeResult.Available(it) }
        val result =
            capabilityCache.probeWsOnce(key, connection.contract) {
                val reply =
                    connection.call(
                        "config.get",
                        JSONObject().put("session_id", sessionId).put("key", "service_tier"),
                        beforeSend = beforeSend,
                    )
                beforeSend()
                reply.checkControlOwner(profile, sessionId)
                val value = (reply.opt("value") as? String)?.trim()?.takeIf { it.isNotEmpty() }
                val rawOptions = reply.optJSONArray("options")
                val options =
                    buildList {
                        if (rawOptions != null) {
                            for (index in 0 until rawOptions.length()) {
                                val item = (rawOptions.opt(index) as? String)?.trim()
                                if (item != null && item in allowedServiceTiers) add(item)
                            }
                        }
                    }.distinct()
                CachedServiceTierState(value = value, options = options)
            }
        if (result is CachedProbeResult.Available) {
            beforeSend()
            capabilityCache.recordServiceTier(key, result.value)
        }
        return result
    }

    suspend fun setServiceTier(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        currentModel: String,
        targetTier: String,
        verifiedOptions: List<String>,
        connectionGeneration: Long,
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<CachedServiceTierState> {
        if (connection.contract != NativeChatContract.SessionAuthority) return SessionMutationOutcome.Unavailable
        if (targetTier !in allowedServiceTiers || targetTier !in verifiedOptions) {
            return SessionMutationOutcome.Rejected("当前模型不支持所选服务档位")
        }
        val key = SessionWriteKey(accountKey, profile, sessionId)
        return writeCoordinator.runSerializedMutation(
            key = key,
            allowIdempotentSatisfaction = true,
            execute = {
                connection.call(
                    "config.set",
                    JSONObject()
                        .put("session_id", sessionId)
                        .put("key", "service_tier")
                        .put("value", targetTier),
                    beforeSend = beforeSend,
                )
                // Always read back via config.get(service_tier) because set("fast") may echo "priority".
                capabilityCache.invalidateSessionModel(origin.toString(), accountKey, gateway.authenticationGeneration, profile, sessionId)
                beforeSend()
                when (
                    val readback =
                        readServiceTier(
                            connection = connection,
                            profile = profile,
                            sessionId = sessionId,
                            currentModel = currentModel,
                            connectionGeneration = connectionGeneration,
                            beforeSend = beforeSend,
                        )
                ) {
                    is CachedProbeResult.Available -> readback.value
                    CachedProbeResult.Unsupported -> throw NativeGatewayRpcException(-32601, "method_not_found")
                    is CachedProbeResult.Denied -> throw NativeGatewayRpcException(4003, readback.reason)
                    is CachedProbeResult.ResourceUnavailable -> throw ApiException(readback.reason)
                    is CachedProbeResult.TransientFailure -> throw readback.error
                }
            },
            refreshOnce = {
                capabilityCache.invalidateSessionModel(origin.toString(), accountKey, gateway.authenticationGeneration, profile, sessionId)
                beforeSend()
                (
                    readServiceTier(
                        connection = connection,
                        profile = profile,
                        sessionId = sessionId,
                        currentModel = currentModel,
                        connectionGeneration = connectionGeneration,
                        beforeSend = beforeSend,
                    ) as? CachedProbeResult.Available
                )?.value
            },
            isAlreadySatisfied = { latest -> latest.value == targetTier },
        )
    }

    suspend fun mutateReasoningEffort(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        expectedRevision: Long? = null,
        expectedGeneration: Long? = null,
        effort: String?,
        refreshOnce: suspend () -> Unit = {},
        beforeMutation: suspend () -> Unit = {},
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<Boolean> {
        if (connection.contract != NativeChatContract.SessionAuthority) return SessionMutationOutcome.Unavailable
        if (effort != null && effort !in sessionReasoningEfforts) {
            return SessionMutationOutcome.Rejected("无效的推理档位")
        }
        if ((expectedRevision != null && expectedRevision < 0L) ||
            (expectedGeneration != null && expectedGeneration < 0L)
        ) {
            return SessionMutationOutcome.Rejected("无效的会话版本参数")
        }
        val key = SessionWriteKey(accountKey, profile, sessionId)
        return writeCoordinator.runSerializedMutation(
            key = key,
            allowIdempotentSatisfaction = false,
            execute = {
                val rev: Long
                val gen: Long
                if (expectedRevision != null && expectedGeneration != null) {
                    rev = expectedRevision
                    gen = expectedGeneration
                } else {
                    val snapshot = fetchPreMutationSnapshotLocked(profile, sessionId, beforeSend = beforeSend)
                    if (!snapshot.exists) {
                        throw PreMutationSnapshotRejectedException("当前会话在服务端尚不可修改")
                    }
                    rev = snapshot.runtimeRevision
                    gen = snapshot.runtimeGeneration
                }
                beforeMutation()
                val reply =
                    connection.call(
                        "session.mutate",
                        JSONObject()
                            .put("session_id", sessionId)
                            .put("request_id", Api.newIdempotencyKey())
                            .put("expected_revision", rev)
                            .put("expected_generation", gen)
                            .put("operation", "reasoning")
                            .put("payload", JSONObject().put("effort", effort ?: JSONObject.NULL)),
                        beforeSend = beforeSend,
                    )
                reply.sessionMutationReceipt(profile, sessionId, "reasoning", effort)
                reply.opt("status") == "deferred"
            },
            refreshOnce = {
                refreshOnce()
                null
            },
        )
    }

    suspend fun mutateCompress(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        expectedRevision: Long? = null,
        expectedGeneration: Long? = null,
        focus: String? = null,
        refreshOnce: suspend () -> Unit = {},
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<Long?> {
        if (connection.contract != NativeChatContract.SessionAuthority) return SessionMutationOutcome.Unavailable
        val cleanFocus = focus?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanFocus != null && cleanFocus.codePointCount(0, cleanFocus.length) > 500) {
            return SessionMutationOutcome.Rejected("压缩重点最多 500 字")
        }
        if ((expectedRevision != null && expectedRevision < 0L) ||
            (expectedGeneration != null && expectedGeneration < 0L)
        ) {
            return SessionMutationOutcome.Rejected("无效的会话版本参数")
        }
        val key = SessionWriteKey(accountKey, profile, sessionId)
        val payload = JSONObject().apply { if (cleanFocus != null) put("focus", cleanFocus) }
        return writeCoordinator.runSerializedMutation(
            key = key,
            allowIdempotentSatisfaction = false,
            execute = {
                val rev: Long
                val gen: Long
                if (expectedRevision != null && expectedGeneration != null) {
                    rev = expectedRevision
                    gen = expectedGeneration
                } else {
                    val snapshot = fetchPreMutationSnapshotLocked(profile, sessionId, beforeSend = beforeSend)
                    if (!snapshot.exists) {
                        throw PreMutationSnapshotRejectedException("会话尚无历史可压缩")
                    }
                    rev = snapshot.runtimeRevision
                    gen = snapshot.runtimeGeneration
                }
                val reply =
                    connection.call(
                        "session.mutate",
                        JSONObject()
                            .put("session_id", sessionId)
                            .put("request_id", Api.newIdempotencyKey())
                            .put("expected_revision", rev)
                            .put("expected_generation", gen)
                            .put("operation", "compress")
                            .put("payload", payload),
                        beforeSend = beforeSend,
                    )
                reply.sessionMutationReceipt(profile, sessionId, "compress")
            },
            refreshOnce = {
                refreshOnce()
                null
            },
        )
    }

    suspend fun readContextSummary(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        connectionGeneration: Long,
    ): CachedProbeResult<SessionContextSummary> {
        val breakdownKey = capabilityKey(profile, connectionGeneration, "session.context_breakdown")
        val breakdown =
            capabilityCache.probeWsOnce(breakdownKey, connection.contract) {
                connection.call("session.context_breakdown", JSONObject().put("session_id", sessionId))
            }
        val breakdownJson =
            when (breakdown) {
                is CachedProbeResult.Available -> breakdown.value
                CachedProbeResult.Unsupported -> return CachedProbeResult.Unsupported
                is CachedProbeResult.Denied -> return breakdown
                is CachedProbeResult.ResourceUnavailable -> return breakdown
                is CachedProbeResult.TransientFailure -> return breakdown
            }
        val statsKey = capabilityKey(profile, connectionGeneration, "session.stats")
        val statsResult =
            capabilityCache.probeWsOnce(statsKey, connection.contract) {
                connection.call("session.stats", JSONObject().put("session_id", sessionId))
            }
        val statsJson = (statsResult as? CachedProbeResult.Available)?.value
        return CachedProbeResult.Available(projectContextBreakdownAndStats(breakdownJson, statsJson))
    }

    suspend fun submitBtw(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        connectionGeneration: Long,
        text: String,
        correlator: BtwCorrelator,
        timeoutMillis: Long = 30_000L,
        transfer: SideAttachmentDelivery? = null,
        beforeSend: () -> Unit = {},
    ): BtwExchange {
        if (connection.contract != NativeChatContract.SessionAuthority) {
            throw NativeGatewayRpcException(-32601, "method_not_found")
        }
        val trimmed = text.trim()
        require(trimmed.isNotEmpty() && trimmed.codePointCount(0, trimmed.length) <= 4000) { "临时提问限 1 至 4000 字" }
        val authGen = gateway.authenticationGeneration
        val epoch = connection.subscription?.replayEpoch
        val ack =
            transfer?.submit(connection, SideDestination.Question, sessionId, trimmed, beforeSend) ?: connection.call(
                "prompt.btw",
                JSONObject().put("session_id", sessionId).put("text", trimmed),
                beforeSend = beforeSend,
            )
        val taskId =
            ack.sideTaskId(SideDestination.Question)?.takeIf { ack.matchesCommandSource(profile, sessionId, epoch) }
                ?: throw ApiException("暂时无法确认提问是否送达", maybeAccepted = true)
        val key = BtwCorrelationKey(authGen, profile, sessionId, connectionGeneration, taskId)
        return correlator.awaitResult(key, trimmed, timeoutMillis) { transfer?.completed(taskId, it) }
    }

    suspend fun submitBackgroundPrompt(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        connectionGeneration: Long,
        text: String,
        correlator: BackgroundTaskCorrelator,
        timeoutMillis: Long = 60_000L,
        transfer: SideAttachmentDelivery? = null,
        beforeSend: () -> Unit = {},
    ): BackgroundTaskItem {
        if (connection.contract != NativeChatContract.SessionAuthority) {
            throw NativeGatewayRpcException(-32601, "method_not_found")
        }
        val trimmed = text.trim()
        require(trimmed.isNotEmpty() && trimmed.codePointCount(0, trimmed.length) <= 4000) { "后台任务须为 1 至 4000 字" }
        val authGen = gateway.authenticationGeneration
        val epoch = connection.subscription?.replayEpoch
        val ack =
            transfer?.submit(connection, SideDestination.Background, sessionId, trimmed, beforeSend) ?: connection.call(
                "prompt.background",
                JSONObject().put("session_id", sessionId).put("text", trimmed),
                beforeSend = beforeSend,
            )
        val taskId =
            ack.sideTaskId(SideDestination.Background)?.takeIf { ack.matchesCommandSource(profile, sessionId, epoch) }
                ?: throw ApiException("暂时无法确认后台任务", maybeAccepted = true)
        val key = BtwCorrelationKey(authGen, profile, sessionId, connectionGeneration, taskId)
        return correlator.awaitResult(key, trimmed, timeoutMillis) { transfer?.completed(taskId, it) }
    }

    suspend fun dispatchSafeWorkflowCommand(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        name: String,
        arg: String? = null,
        connectionGeneration: Long = gateway.withProfile(profile).currentConnectionGeneration,
        beforeSend: () -> Unit = {},
    ): SafeWorkflowDispatchResult {
        if (connection.contract != NativeChatContract.SessionAuthority) {
            return SafeWorkflowDispatchResult.Unavailable
        }
        val cleanName = name.trim().removePrefix("/").lowercase()
        if (cleanName !in SAFE_WORKFLOW_COMMAND_NAMES || cleanName in FORBIDDEN_WORKFLOW_COMMAND_NAMES) {
            return SafeWorkflowDispatchResult.Unavailable
        }
        val cleanArg = arg?.trim().orEmpty()
        if (cleanArg.codePointCount(0, cleanArg.length) > 2000) {
            return SafeWorkflowDispatchResult.Rejected("指令参数不能超过 2000 字")
        }
        val capKey = capabilityKey(profile, connectionGeneration, "command.dispatch")
        if (capabilityCache.support(capKey) == CapabilitySupport.UNSUPPORTED) {
            return SafeWorkflowDispatchResult.Unavailable
        }
        val params =
            JSONObject()
                .put("session_id", sessionId)
                .put("name", cleanName)
                .apply { if (cleanArg.isNotEmpty()) put("arg", cleanArg) }
        return try {
            val epoch = connection.subscription?.replayEpoch
            val reply = connection.call("command.dispatch", params, beforeSend = beforeSend)
            val result = reply.workflowReceipt(profile, sessionId, cleanName, epoch)
            if (result != SafeWorkflowDispatchResult.Unconfirmed) capabilityCache.markSupported(capKey)
            result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NativeGatewayRpcException) {
            when {
                error.code == -32601 || error.reason in setOf("method_not_found", "unknown_method") -> {
                    capabilityCache.markUnsupported(capKey)
                    SafeWorkflowDispatchResult.Unavailable
                }
                error.code == 4003 || error.reason in setOf("permission_denied", "profile_mismatch", "profile_not_found") -> throw error
                error.code == -32602 || error.reason in setOf("invalid_params", "unsupported_control", "command_unavailable") ->
                    SafeWorkflowDispatchResult.Rejected("服务未接受这条指令，原稿已保留")
                else -> throw error
            }
        }
    }

    suspend fun requestSessionHandoff(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        platform: String,
        configuredPlatforms: Set<String>,
        isSessionIdle: Boolean,
        connectionGeneration: Long = gateway.withProfile(profile).currentConnectionGeneration,
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<SessionHandoffStatus> {
        if (connection.contract != NativeChatContract.SessionAuthority) return SessionMutationOutcome.Unavailable
        if (!isSessionIdle) return SessionMutationOutcome.Rejected("请等待当前回复完成后再转交会话")
        val cleanPlatform = platform.trim()
        if (cleanPlatform.isEmpty() || cleanPlatform !in configuredPlatforms) {
            return SessionMutationOutcome.Rejected("所选投递平台未在当前 Bot 配置，无法转交")
        }
        val capKey = capabilityKey(profile, connectionGeneration, "handoff.request")
        if (capabilityCache.support(capKey) == CapabilitySupport.UNSUPPORTED) {
            return SessionMutationOutcome.Unavailable
        }
        return try {
            val reply =
                connection.call(
                    "handoff.request",
                    JSONObject().put("session_id", sessionId).put("platform", cleanPlatform),
                    beforeSend = beforeSend,
                )
            capabilityCache.markSupported(capKey)
            reply.handoffReceipt(profile, sessionId, cleanPlatform)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NativeGatewayRpcException) {
            when {
                error.code == -32601 || error.reason in setOf("method_not_found", "unknown_method") -> {
                    capabilityCache.markUnsupported(capKey)
                    SessionMutationOutcome.Unavailable
                }
                error.code == 4003 || error.reason in setOf("permission_denied", "profile_mismatch", "profile_not_found") -> throw error
                error.reason == "session_busy" -> SessionMutationOutcome.Rejected("当前会话正在运行，暂不可转交")
                else -> SessionMutationOutcome.Rejected("无法转交到所选平台，请确认已配置主频道")
            }
        } catch (error: ApiException) {
            if (error.httpCode == 401 || error.httpCode == 403) throw error
            SessionMutationOutcome.UnknownOutcome(error.message.orEmpty().ifBlank { "会话转交结果未确认，请刷新核对" })
        }
    }

    suspend fun readSessionHandoffState(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        connectionGeneration: Long = gateway.withProfile(profile).currentConnectionGeneration,
    ): CachedProbeResult<SessionHandoffStatus?> {
        if (connection.contract != NativeChatContract.SessionAuthority) return CachedProbeResult.Unsupported
        val capKey = capabilityKey(profile, connectionGeneration, "handoff.state")
        return capabilityCache.probeWsOnce(capKey, connection.contract) {
            val reply = connection.call("handoff.state", JSONObject().put("session_id", sessionId))
            val state = (reply.opt("state") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@probeWsOnce null
            val platform = (reply.opt("platform") as? String)?.trim().orEmpty()
            val homeName = (reply.opt("home_name") as? String)?.let(::sanitizeFreeTextHostPaths)?.takeIf { it.isNotEmpty() }
            val safeError = (reply.opt("error") as? String)?.let(::sanitizeFreeTextHostPaths)?.takeIf { it.isNotEmpty() }
            SessionHandoffStatus(platform = platform, state = state, homeName = homeName, error = safeError)
        }
    }

    suspend fun failSessionHandoff(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        error: String? = null,
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<Boolean> {
        if (connection.contract != NativeChatContract.SessionAuthority) return SessionMutationOutcome.Unavailable
        val cleanError = error?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanError != null && cleanError.codePointCount(0, cleanError.length) > 500) {
            return SessionMutationOutcome.Rejected("错误信息不能超过 500 字")
        }
        val params =
            JSONObject().put("session_id", sessionId).apply {
                if (cleanError != null) put("error", cleanError)
            }
        return try {
            val reply = connection.call("handoff.fail", params, beforeSend = beforeSend)
            SessionMutationOutcome.Applied(reply.opt("ok") != false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rpc: NativeGatewayRpcException) {
            when {
                rpc.code == -32601 -> SessionMutationOutcome.Unavailable
                rpc.code == 4003 -> throw rpc
                else -> SessionMutationOutcome.Rejected("无法终止当前会话转交")
            }
        } catch (apiError: ApiException) {
            if (apiError.httpCode == 401 || apiError.httpCode == 403) throw apiError
            SessionMutationOutcome.UnknownOutcome(apiError.message.orEmpty().ifBlank { "操作结果未确认" })
        }
    }

    suspend fun redirectRunningSession(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        executionGeneration: Long,
        text: String,
        connectionGeneration: Long = gateway.withProfile(profile).currentConnectionGeneration,
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<Unit> {
        if (connection.contract != NativeChatContract.SessionAuthority) return SessionMutationOutcome.Unavailable
        if (executionGeneration < 0L) return SessionMutationOutcome.Rejected("无效的执行代次")
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length) > 4000) {
            return SessionMutationOutcome.Rejected("重定向指令须为 1 至 4000 字")
        }
        val capKey = capabilityKey(profile, connectionGeneration, "session.redirect")
        if (capabilityCache.support(capKey) == CapabilitySupport.UNSUPPORTED) {
            return SessionMutationOutcome.Unavailable
        }
        return try {
            connection.call(
                "session.redirect",
                JSONObject()
                    .put("session_id", sessionId)
                    .put("execution_generation", executionGeneration)
                    .put("text", trimmed),
                beforeSend = beforeSend,
            )
            capabilityCache.markSupported(capKey)
            SessionMutationOutcome.Applied(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NativeGatewayRpcException) {
            when {
                error.code == -32601 || error.reason in setOf("method_not_found", "unknown_method") -> {
                    capabilityCache.markUnsupported(capKey)
                    SessionMutationOutcome.Unavailable
                }
                error.code == 4003 || error.reason in setOf("permission_denied", "profile_mismatch", "profile_not_found") -> throw error
                error.reason == "stale_generation" -> SessionMutationOutcome.Conflict("当前回复轮次已变化，请刷新后再试", refreshed = false)
                else -> SessionMutationOutcome.Rejected("当前无法重定向本次回复")
            }
        } catch (error: ApiException) {
            if (error.httpCode == 401 || error.httpCode == 403) throw error
            SessionMutationOutcome.UnknownOutcome(error.message.orEmpty().ifBlank { "重定向结果未确认，请刷新核对" })
        }
    }

    suspend fun reactToMessage(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        rowId: Long,
        emoji: String?,
        connectionGeneration: Long = gateway.withProfile(profile).currentConnectionGeneration,
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<List<MessageReactionItem>> {
        if (connection.contract != NativeChatContract.SessionAuthority) return SessionMutationOutcome.Unavailable
        if (rowId <= 0L) return SessionMutationOutcome.Rejected("无法对尚未落盘的消息添加回应")
        val cleanEmoji = emoji?.trim()
        if (cleanEmoji != null && !isValidMessageReactionEmoji(cleanEmoji)) {
            return SessionMutationOutcome.Rejected("无效的表情回应")
        }
        val capKey = capabilityKey(profile, connectionGeneration, "message.react")
        if (capabilityCache.support(capKey) == CapabilitySupport.UNSUPPORTED) {
            return SessionMutationOutcome.Unavailable
        }
        val params =
            JSONObject()
                .put("session_id", sessionId)
                .put("row_id", rowId)
                .put("emoji", cleanEmoji ?: JSONObject.NULL)
                .put("author", "user")
        return try {
            val reply = connection.call("message.react", params, beforeSend = beforeSend)
            capabilityCache.markSupported(capKey)
            val items =
                reply.reactionsForMessage(profile, sessionId, rowId)
                    ?: return SessionMutationOutcome.UnknownOutcome("无法确认回应，请刷新对话。")
            SessionMutationOutcome.Applied(items)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NativeGatewayRpcException) {
            when {
                error.code == -32601 || error.reason in setOf("method_not_found", "unknown_method") -> {
                    capabilityCache.markUnsupported(capKey)
                    SessionMutationOutcome.Unavailable
                }
                error.code == 4003 || error.reason in setOf("permission_denied", "profile_mismatch", "profile_not_found") -> throw error
                else -> SessionMutationOutcome.Rejected("表情回应未能保存")
            }
        } catch (error: ApiException) {
            if (error.httpCode == 401 || error.httpCode == 403) throw error
            SessionMutationOutcome.UnknownOutcome(error.message.orEmpty().ifBlank { "回应状态未确认，请刷新核对" })
        }
    }

    /**
     * External session import (`session.foreign.list` / `preview` / `import`):
     * - Strips `cwd`, `host`, and all host paths at parse time.
     * - `preview` and `import` ONLY accept opaque IDs returned by a prior `listForeignSessions` call for the same `(authGen, profile)`.
     */
    suspend fun listForeignSessions(
        profile: String,
        source: String? = null,
        offset: Int = 0,
        limit: Int = 20,
        connection: NativeGatewayConnection? = null,
        guard: () -> Unit = {},
    ): CachedProbeResult<ForeignSessionListPage> {
        guard()
        checkProfile(profile)
        val cleanSource = source?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (cleanSource != null && cleanSource !in FOREIGN_SESSION_SOURCES) {
            return CachedProbeResult.Denied("不支持的外部会话来源")
        }
        if (offset < 0 || limit !in 1..50) {
            return CachedProbeResult.Denied("外部会话分页参数无效")
        }
        val authGen = gateway.authenticationGeneration
        val params =
            JSONObject()
                .put("offset", offset)
                .put("limit", limit)
                .apply { if (cleanSource != null) put("source", cleanSource) }
        val result =
            if (connection != null) {
                if (connection.contract != NativeChatContract.SessionAuthority) return CachedProbeResult.Unsupported
                val capKey = capabilityKey(profile, gateway.withProfile(profile).currentConnectionGeneration, "session.foreign.list")
                capabilityCache.probeWsOnce(capKey, connection.contract) {
                    projectForeignSessionList(connection.call("session.foreign.list", params, beforeSend = guard), offset, limit)
                }
            } else {
                try {
                    gateway.withProfileWorkspace(profile, expectedAuthentication = authGen) { handle, connGen ->
                        if (handle.contract != NativeChatContract.SessionAuthority) {
                            return@withProfileWorkspace CachedProbeResult.Unsupported
                        }
                        val capKey = capabilityKey(profile, connGen, "session.foreign.list")
                        capabilityCache.probeWsOnce(capKey, handle.contract) {
                            projectForeignSessionList(handle.call("session.foreign.list", params, beforeSend = guard), offset, limit)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    GatewayCapabilityCache.classifyWsException("session.foreign.list", error)
                }
            }
        guard()
        if (gateway.authenticationGeneration != authGen) throw CancellationException("账号已切换")
        if (result is CachedProbeResult.Available) {
            if (cleanSource != null && result.value.items.any { it.source != cleanSource }) {
                return CachedProbeResult.Denied("外部会话来源已变化。请刷新。")
            }
            synchronized(foreignAllowlistLock) {
                val allowed = listedForeignSessionIds.getOrPut(authGen to profile) { LinkedHashSet() }
                allowed.clear()
                result.value.items.forEach { allowed.add(it.id) }
            }
        }
        return result
    }

    private fun isListedForeignSession(
        authGen: Long,
        profile: String,
        foreignId: String,
    ): Boolean =
        synchronized(foreignAllowlistLock) {
            listedForeignSessionIds[authGen to profile]?.contains(foreignId) == true
        }

    fun clearForeignSessionAllowlist() {
        synchronized(foreignAllowlistLock) { listedForeignSessionIds.clear() }
    }

    suspend fun previewForeignSession(
        profile: String,
        foreignId: String,
        connection: NativeGatewayConnection? = null,
        guard: () -> Unit = {},
    ): CachedProbeResult<ForeignSessionPreviewData> {
        guard()
        checkProfile(profile)
        val cleanId = foreignId.trim()
        val authGen = gateway.authenticationGeneration
        if (!isSafeOpaqueForeignSessionId(cleanId) || !isListedForeignSession(authGen, profile, cleanId)) {
            return CachedProbeResult.Denied("仅可预览本次列表返回的外部会话")
        }
        val params = JSONObject().put("id", cleanId)

        fun verify() {
            guard()
            if (gateway.authenticationGeneration != authGen || !isListedForeignSession(authGen, profile, cleanId)) {
                throw CancellationException("外部会话列表已变化")
            }
        }
        val preview =
            if (connection != null) {
                if (connection.contract != NativeChatContract.SessionAuthority) return CachedProbeResult.Unsupported
                val capKey = capabilityKey(profile, gateway.withProfile(profile).currentConnectionGeneration, "session.foreign.preview")
                capabilityCache.probeWsOnce(capKey, connection.contract) {
                    projectForeignSessionPreview(connection.call("session.foreign.preview", params, beforeSend = ::verify), cleanId)
                }
            } else {
                try {
                    gateway.withProfileWorkspace(profile, expectedAuthentication = authGen) { handle, connGen ->
                        if (handle.contract !=
                            NativeChatContract.SessionAuthority
                        ) {
                            return@withProfileWorkspace CachedProbeResult.Unsupported
                        }
                        val capKey = capabilityKey(profile, connGen, "session.foreign.preview")
                        capabilityCache.probeWsOnce(capKey, handle.contract) {
                            projectForeignSessionPreview(handle.call("session.foreign.preview", params, beforeSend = ::verify), cleanId)
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    GatewayCapabilityCache.classifyWsException("session.foreign.preview", error)
                }
            }
        verify()
        return preview
    }

    suspend fun importForeignSession(
        profile: String,
        foreignId: String,
        connection: NativeGatewayConnection? = null,
        beforeSend: () -> Unit = {},
    ): SessionMutationOutcome<ForeignSessionImportResult> {
        checkProfile(profile)
        val cleanId = foreignId.trim()
        val authGen = gateway.authenticationGeneration
        if (!isSafeOpaqueForeignSessionId(cleanId) || !isListedForeignSession(authGen, profile, cleanId)) {
            return SessionMutationOutcome.Rejected("仅可导入本次列表返回的外部会话")
        }

        fun verify() {
            beforeSend()
            if (gateway.authenticationGeneration != authGen || !isListedForeignSession(authGen, profile, cleanId)) {
                throw CancellationException("外部会话列表已变化")
            }
        }
        verify()
        val params = JSONObject().put("id", cleanId)
        return try {
            val reply =
                if (connection != null) {
                    if (connection.contract != NativeChatContract.SessionAuthority) return SessionMutationOutcome.Unavailable
                    connection.call("session.foreign.import", params, beforeSend = ::verify)
                } else {
                    gateway.withProfileWorkspace(profile, expectedAuthentication = authGen) { handle, _ ->
                        if (handle.contract != NativeChatContract.SessionAuthority) {
                            throw NativeGatewayRpcException(-32601, "method_not_found")
                        }
                        handle.call("session.foreign.import", params, beforeSend = ::verify)
                    }
                }
            verify()
            projectForeignImport(reply)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NativeGatewayRpcException) {
            when {
                error.code == -32601 || error.reason in setOf("method_not_found", "unknown_method") -> SessionMutationOutcome.Unavailable
                error.code == 4003 || error.reason in setOf("permission_denied", "profile_mismatch", "profile_not_found") -> throw error
                else -> SessionMutationOutcome.Rejected("外部会话导入失败")
            }
        } catch (error: ApiException) {
            if (error.httpCode == 401 || error.httpCode == 403) throw error
            SessionMutationOutcome.UnknownOutcome(error.message.orEmpty().ifBlank { "外部会话导入结果未确认，请刷新核对" })
        }
    }

    suspend fun readWorktrees(
        connection: NativeGatewayConnection,
        profile: String,
        sessionId: String,
        connectionGeneration: Long,
    ): CachedProbeResult<List<SafeWorktreeItem>> {
        val key = capabilityKey(profile, connectionGeneration, "session.worktrees")
        return capabilityCache.probeWsOnce(key, connection.contract) {
            val reply = connection.call("session.worktrees", JSONObject().put("session_id", sessionId))
            projectSafeWorktrees(reply)
        }
    }

    suspend fun readSubagentRoster(
        profile: String,
        visibleSessionIds: Set<String>?,
    ): CachedProbeResult<List<SubagentRosterItem>> {
        checkProfile(profile)
        return try {
            gateway.withProfileWorkspace(profile) { handle, connGen ->
                val key = capabilityKey(profile, connGen, "subagent.roster")
                capabilityCache.probeWsOnce(key, handle.contract) {
                    val reply = handle.call("subagent.roster", JSONObject())
                    projectSubagentRoster(reply, visibleSessionIds, profile)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            GatewayCapabilityCache.classifyWsException("subagent.roster", error)
        }
    }

    suspend fun readTeammateDeliveries(
        profile: String,
        authorizedProfiles: Set<String>,
    ): CachedProbeResult<List<TeammateDeliveryWait>> {
        checkProfile(profile)
        return try {
            gateway.withProfileWorkspace(profile) { handle, connGen ->
                val key = capabilityKey(profile, connGen, "bot_delivery.list")
                capabilityCache.probeWsOnce(key, handle.contract) {
                    val reply = handle.call("bot_delivery.list", JSONObject())
                    projectTeammateDeliveries(reply, profile, authorizedProfiles)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            GatewayCapabilityCache.classifyWsException("bot_delivery.list", error)
        }
    }

    private suspend fun fetchSessionMetadata(
        profile: String,
        physicalSessionId: String,
        beforeSend: () -> Unit = {},
    ): SessionInfo? {
        val url =
            sessionsEndpoint
                .newBuilder()
                .addPathSegment(physicalSessionId)
                .addQueryParameter("profile", profile)
                .build()
        return try {
            val row = executeStrictHttpJson(url, method = "GET", beforeSend = beforeSend)
            if (row.nativeText("id") != physicalSessionId || (row.has("profile") && row.nativeText("profile") != profile)) {
                null
            } else {
                SessionInfo(
                    id = physicalSessionId,
                    title = row.clean("title").withoutUploadTitle(),
                    messageCount = row.optInt("message_count"),
                    lastActive = row.optDouble("last_active", 0.0),
                    endReason = row.nativeText("end_reason").ifBlank { null },
                    pinned = row.optBoolean("pinned") || row.optInt("pinned", 0) == 1,
                    archived = row.optBoolean("archived") || row.optInt("archived", 0) == 1,
                    source = row.nativeText("source"),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiException) {
            if (error.httpCode == 401 || error.httpCode == 403) throw error
            null
        } catch (_: Exception) {
            null
        }
    }

    internal suspend fun readProjectPath(
        target: ProjectPath,
        checkAccess: () -> Unit,
    ): ProjectContent {
        val profile = target.project.profile
        checkProfile(profile)
        val endpoint = if (target.directory) "/api/fs/list" else "/api/fs/read-text"
        val url =
            requireNotNull(origin.resolve(endpoint))
                .newBuilder()
                .addQueryParameter("profile", profile)
                .addQueryParameter("path", target.path)
                .build()
        val json = executeStrictHttpJson(url, "GET", beforeSend = checkAccess, guardRead = true)
        checkAccess()
        return if (target.directory) ProjectContent.Listing(target.list(json)) else target.preview(json)
    }

    private suspend fun executeStrictHttpJson(
        url: HttpUrl,
        method: String,
        body: JSONObject? = null,
        beforeSend: () -> Unit = {},
        guardRead: Boolean = false,
    ): JSONObject {
        val write = method != "GET"
        val requestBody =
            if (write) {
                OneShotRequestBody(body?.toString().orEmpty().encodeToByteArray(), "application/json".toMediaType())
            } else {
                null
            }
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .method(method, requestBody)
                .apply { if (write || guardRead) tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend)) }
                .build()
        beforeSend()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (e is NativeWriteGuardAbortedException) {
                            continuation.resumeWith(Result.failure(e.originalCause))
                            return
                        }
                        continuation.resumeWith(
                            Result.failure(
                                if (write) {
                                    ApiException("请求结果未确认，请刷新核对", retryable = true, maybeAccepted = true)
                                } else {
                                    ControlReadDisconnected()
                                },
                            ),
                        )
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    if (!it.isSuccessful) {
                                        throw ApiException(
                                            httpMessage(it.code),
                                            httpCode = it.code,
                                            retryable = it.code == 429 || (it.code in 500..599 && it.code != 501),
                                            maybeAccepted = write && (it.code == 408 || (it.code in 500..599 && it.code != 501)),
                                        )
                                    }
                                    readBoundedStrictJsonObject(it)
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    -> throw ApiException("服务器返回的数据格式无效", 502, retryable = true, maybeAccepted = write)
                                    is IOException ->
                                        throw ApiException("读取服务器响应失败", 503, retryable = true, maybeAccepted = write)
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }

    private suspend fun executeStrictDelete(
        url: HttpUrl,
        profile: String,
        physicalSessionId: String,
        reviewedIds: Set<String>,
        beforeSend: () -> Unit = {},
    ): SessionDeleteResult? {
        val request =
            Request
                .Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-store")
                .delete(OneShotRequestBody(byteArrayOf(), "application/json".toMediaType()))
                .tag(NativeWriteGuard::class.java, NativeWriteGuard(beforeSend))
                .build()
        beforeSend()
        return suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        if (e is NativeWriteGuardAbortedException) {
                            continuation.resumeWith(Result.failure(e.originalCause))
                            return
                        }
                        continuation.resumeWith(
                            Result.failure(ApiException("删除结果未确认，请刷新核对", retryable = true, maybeAccepted = true)),
                        )
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        val result =
                            runCatching {
                                response.use {
                                    when {
                                        it.code == 204 -> SessionDeleteResult(setOf(physicalSessionId))
                                        it.code == 404 -> null // Caller verifies exact target absence via mutation-snapshot.
                                        !it.isSuccessful ->
                                            throw ApiException(
                                                httpMessage(it.code),
                                                httpCode = it.code,
                                                retryable = it.code == 429 || (it.code in 500..599 && it.code != 501),
                                                maybeAccepted = it.code == 408 || (it.code in 500..599 && it.code != 501),
                                            )
                                        else -> {
                                            val json = readBoundedStrictJsonObject(it)
                                            if (json.has("profile") && json.opt("profile") != profile) {
                                                throw ApiException("删除回执属于其他 Bot，请刷新核对", 502, maybeAccepted = true)
                                            }
                                            if (json.has("session_id") &&
                                                json.opt("session_id") != physicalSessionId
                                            ) {
                                                throw ApiException("删除回执会话不匹配，请刷新核对", 502, maybeAccepted = true)
                                            }
                                            val confirmed = json.opt("ok") == true || json.opt("deleted") == true
                                            if (json.has("deleted") &&
                                                json.opt("deleted") != true ||
                                                json.has("ok") &&
                                                json.opt("ok") != true ||
                                                json.has("success") &&
                                                json.opt("success") != true ||
                                                json.has("id") &&
                                                json.opt("id") != physicalSessionId ||
                                                json.has("request_id") &&
                                                json.opt("request_id") != url.queryParameter("request_id") ||
                                                json.has("operation") &&
                                                json.opt("operation") != "delete" ||
                                                json.has("error") &&
                                                !json.isNull("error") ||
                                                json.has("status") &&
                                                json.opt("status") !in setOf<Any>("ok", "success", "deleted", "replayed")
                                            ) {
                                                throw ApiException("删除回执不一致。请刷新核对。", 502, maybeAccepted = true)
                                            }
                                            if (json.opt("already_absent") == true && confirmed) return@use null
                                            if (json.has("operation") &&
                                                (
                                                    json.opt("session_id") != physicalSessionId ||
                                                        !json.has("deleted_ids") ||
                                                        json.nativeInteger("execution_generation") !=
                                                        url.queryParameter("expected_generation")?.toLongOrNull() ||
                                                        (json.nativeInteger("revision") ?: -1) <=
                                                        (url.queryParameter("expected_revision")?.toLongOrNull() ?: -1)
                                                )
                                            ) {
                                                throw ApiException("删除结果未确认。请刷新核对。", 502, maybeAccepted = true)
                                            }
                                            if (!confirmed) throw ApiException("删除回执未确认成功，请刷新核对", 502, maybeAccepted = true)
                                            val deletedIds =
                                                if (json.has("deleted_ids")) {
                                                    val rawDeleted =
                                                        json.optJSONArray("deleted_ids")
                                                            ?: throw ApiException("删除回执列表格式无效，请刷新核对", 502, maybeAccepted = true)
                                                    buildSet {
                                                        for (index in 0 until rawDeleted.length()) {
                                                            val entry = rawDeleted.opt(index) as? String
                                                            if (entry == null || validatePhysicalSessionIdForMutation(entry) != null) {
                                                                throw ApiException("删除回执包含无效会话标识，请刷新核对", 502, maybeAccepted = true)
                                                            }
                                                            add(entry)
                                                        }
                                                    }.also { ids ->
                                                        if (physicalSessionId !in ids) {
                                                            throw ApiException("删除回执未包含目标会话，请刷新核对", 502, maybeAccepted = true)
                                                        }
                                                    }
                                                } else {
                                                    setOf(physicalSessionId)
                                                }
                                            SessionDeleteResult(
                                                deletedIds.intersect(reviewedIds),
                                                unreviewedIds = deletedIds - reviewedIds,
                                            )
                                        }
                                    }
                                }
                            }.recoverCatching { error ->
                                when (error) {
                                    is ApiException -> throw error
                                    is JSONException,
                                    is IllegalArgumentException,
                                    is CharacterCodingException,
                                    is IOException,
                                    -> throw ApiException("删除回执格式异常，请刷新核对", 502, maybeAccepted = true)
                                    else -> throw error
                                }
                            }
                        continuation.resumeWith(result)
                    }
                },
            )
        }
    }

    private fun readBoundedStrictJsonObject(response: Response): JSONObject {
        val source = response.body.source()
        if (response.body.contentLength() > MAX_CONTROL_HTTP_BYTES || source.request(MAX_CONTROL_HTTP_BYTES + 1)) {
            throw ApiException("服务器返回数据超过 1 MiB 上限", 503, retryable = true)
        }
        val text =
            Charsets.UTF_8
                .newDecoder()
                .decode(ByteBuffer.wrap(source.readByteArray()))
                .toString()
        return StrictJsonReader(text).read() as? JSONObject
            ?: throw ApiException("服务器返回的数据格式无效", 502, retryable = true)
    }
}

/** v1.0.8 returns the whole author list even for a clear. A missing list is not evidence of a clear. */
internal fun JSONObject.reactionsForMessage(
    profile: String,
    sessionId: String,
    rowId: Long,
): List<MessageReactionItem>? {
    if (rowId <= 0 ||
        !actionSignalsAgree() ||
        !matchesActionOwner(profile, sessionId) ||
        nativeInteger("row_id") != rowId ||
        optJSONObject("ref")?.let {
            it.has("row_id") && it.nativeInteger("row_id") != rowId
        } == true
    ) {
        return null
    }
    val raw = optJSONArray("reactions") ?: return null
    val items = parseMessageReactions(raw)
    if (items.size != raw.length() || items.distinctBy { it.author }.size != items.size) return null
    return items
}
