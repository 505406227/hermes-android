package app.hermes.android

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal const val DIFF_DEFAULT_MAX_LINES = 400
internal const val DIFF_FULLSCREEN_MAX_LINES = 2_000
private const val DIFF_LCS_CELL_BUDGET = 250_000
private const val DIFF_CONTEXT_LINES = 3
private const val CANCELLATION_CHECK_MASK = 0xFF

internal enum class DiffLineKind {
    Context,
    Added,
    Removed,
    Hunk,
    FileHeader,
    Omitted,
}

@Immutable
internal data class DiffLine(
    val kind: DiffLineKind,
    val symbol: String,
    val text: String,
)

@Immutable
internal data class UnifiedDiffPreview(
    val displayPaths: List<String>,
    val fileCount: Int,
    val isNewFile: Boolean,
    val lines: List<DiffLine>,
    val addedCount: Int,
    val removedCount: Int,
    val truncated: Boolean,
    val totalLines: Int,
    val safeToApprove: Boolean,
    val unsafeReason: String? = null,
)

internal sealed interface DiffGitHeaderParseResult {
    data class Safe(
        val oldPath: String,
        val newPath: String,
    ) : DiffGitHeaderParseResult

    data object HiddenUnsafePath : DiffGitHeaderParseResult

    data object Malformed : DiffGitHeaderParseResult
}

internal data class GitQuotedToken(
    val value: String,
    val nextIndex: Int,
)

/**
 * Decodes a single Git C-style quoted string starting at [startIndex] (`"` ... `"`),
 * supporting `\\`, `\"`, C escapes, and 3-digit UTF-8 octal escapes (`\ooo`).
 * Returns `null` for malformed quotes, invalid UTF-8, or ISO control characters.
 */
internal fun parseGitQuotedToken(
    input: String,
    startIndex: Int = 0,
): GitQuotedToken? {
    if (startIndex !in input.indices || input[startIndex] != '"') return null
    val bytes = ByteArrayOutputStream()
    var i = startIndex + 1
    var closed = false
    while (i < input.length) {
        val ch = input[i]
        when {
            ch == '"' -> {
                closed = true
                i++
                break
            }
            ch == '\\' -> {
                if (i + 1 >= input.length) return null
                val next = input[i + 1]
                when (next) {
                    '\\' -> {
                        bytes.write('\\'.code)
                        i += 2
                    }
                    '"' -> {
                        bytes.write('"'.code)
                        i += 2
                    }
                    'a', 'b', 'f', 'n', 'r', 't', 'v' -> {
                        // Control characters inside patch paths cannot represent safe displayable paths.
                        return null
                    }
                    in '0'..'7' -> {
                        if (i + 3 >= input.length) return null
                        val d1 = input[i + 1]
                        val d2 = input[i + 2]
                        val d3 = input[i + 3]
                        if (d1 !in '0'..'7' || d2 !in '0'..'7' || d3 !in '0'..'7') return null
                        val value = ((d1 - '0') shl 6) or ((d2 - '0') shl 3) or (d3 - '0')
                        if (value !in 0..255) return null
                        bytes.write(value)
                        i += 4
                    }
                    else -> return null
                }
            }
            ch.isISOControl() -> return null
            else -> {
                if (ch.code < 0x80) {
                    bytes.write(ch.code)
                    i++
                } else if (Character.isHighSurrogate(ch)) {
                    if (i + 1 >= input.length || !Character.isLowSurrogate(input[i + 1])) return null
                    val codePoint = Character.toCodePoint(ch, input[i + 1])
                    if (Character.isISOControl(codePoint)) return null
                    bytes.write(String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8))
                    i += 2
                } else if (Character.isLowSurrogate(ch)) {
                    return null
                } else {
                    bytes.write(ch.toString().toByteArray(Charsets.UTF_8))
                    i++
                }
            }
        }
    }
    if (!closed) return null
    val decoded =
        try {
            Charsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray()))
                .toString()
        } catch (_: CharacterCodingException) {
            return null
        }
    if (decoded.isBlank() || decoded.any(Char::isISOControl)) return null
    return GitQuotedToken(decoded, i)
}

/**
 * Unquotes a single Git path token if enclosed in double quotes; otherwise validates it has no quotes or control chars.
 */
internal fun unquoteSingleGitPath(raw: String): String? {
    val trimmed = raw.trimEnd('\r').trim()
    if (trimmed.isEmpty()) return null
    return if (trimmed.startsWith('"')) {
        val parsed = parseGitQuotedToken(trimmed, 0) ?: return null
        if (parsed.nextIndex != trimmed.length) return null
        parsed.value
    } else {
        if ('"' in trimmed || trimmed.any(Char::isISOControl)) return null
        trimmed
    }
}

/**
 * Formats a path token for `diff --git` / `---` / `+++` headers using Git quoting when spaces/quotes/backslashes appear.
 */
internal fun formatGitHeaderPath(
    prefix: String,
    safePath: String,
): String {
    val combined = prefix + safePath
    val needsQuotes = combined.any { it == ' ' || it == '"' || it == '\\' || it.code > 0x7E }
    if (!needsQuotes) return combined
    val sb = StringBuilder(combined.length + 4)
    sb.append('"')
    for (ch in combined) {
        when (ch) {
            '\\' -> sb.append("\\\\")
            '"' -> sb.append("\\\"")
            else -> sb.append(ch)
        }
    }
    sb.append('"')
    return sb.toString()
}

/**
 * Parses the two path tokens after `diff --git ` following Git quoting and `a/`..`b/` conventions.
 * Returns `null` on malformed quoting, unbalanced quotes, control characters, or ambiguous unquoted spaces.
 */
internal fun parseDiffGitRawPaths(rest: String): Pair<String, String>? {
    val body = rest.trimEnd('\r').trim()
    if (body.isEmpty() || body.any(Char::isISOControl)) return null

    if (body.startsWith('"')) {
        val first = parseGitQuotedToken(body, 0) ?: return null
        var pos = first.nextIndex
        if (pos >= body.length || body[pos] != ' ') return null
        while (pos < body.length && body[pos] == ' ') pos++
        if (pos >= body.length) return null
        val tail = body.substring(pos)
        val second =
            if (tail.startsWith('"')) {
                val parsed = parseGitQuotedToken(tail, 0) ?: return null
                if (parsed.nextIndex != tail.length) return null
                parsed.value
            } else {
                if ('"' in tail) return null
                if (' ' in tail && !tail.startsWith("b/")) return null
                tail
            }
        return first.value to second
    }

    if (body.endsWith('"')) {
        var match: Pair<String, String>? = null
        var idx = body.indexOf(" \"")
        while (idx >= 0) {
            val left = body.substring(0, idx).trimEnd(' ')
            val parsedRight = parseGitQuotedToken(body, idx + 1)
            if (parsedRight != null && parsedRight.nextIndex == body.length && left.isNotEmpty() && '"' !in left) {
                if (' ' !in left || left.startsWith("a/")) {
                    if (match != null) return null // ambiguous
                    match = left to parsedRight.value
                }
            }
            idx = body.indexOf(" \"", idx + 1)
        }
        return match
    }

    if ('"' in body) return null

    val spaceTokens = body.split(Regex(" +"))
    if (spaceTokens.size == 2) {
        return spaceTokens[0] to spaceTokens[1]
    }

    // Unquoted paths containing ASCII spaces (Git's default for ASCII spaces without quotes):
    // 1) Symmetric `a/<path> b/<path>`
    if (body.startsWith("a/") && body.length % 2 == 1) {
        val mid = body.length / 2
        if (body[mid] == ' ') {
            val left = body.substring(0, mid)
            val right = body.substring(mid + 1)
            if (right.startsWith("b/") && left.removePrefix("a/") == right.removePrefix("b/")) {
                return left to right
            }
        }
    }
    // 2) Unique ` b/` separator when renamed with spaces (`a/old name b/new name`)
    if (body.startsWith("a/")) {
        var splitIndex = -1
        var searchFrom = 2
        while (true) {
            val found = body.indexOf(" b/", searchFrom)
            if (found < 0) break
            if (splitIndex >= 0) return null // ambiguous multiple ` b/` markers
            splitIndex = found
            searchFrom = found + 3
        }
        if (splitIndex > 2) {
            return body.substring(0, splitIndex) to body.substring(splitIndex + 1)
        }
    }

    return null
}

internal enum class PatchGitPrefix(
    val literal: String?,
) {
    None(null),
    Old("a/"),
    New("b/"),
}

/**
 * Extracts a verified safe project-relative path from a decoded patch header path token.
 * Only strips at most one matching Git decorative prefix (`a/` for [PatchGitPrefix.Old],
 * `b/` for [PatchGitPrefix.New]); extended headers (`rename`/`copy`/V4A) use [PatchGitPrefix.None]
 * so genuine top-level `a/` or `b/` repository directories are never stripped.
 * Rejects host absolute paths (unless anchored at a known project root marker with no traversal),
 * path traversal (`..`/`.`), Windows drive prefixes without project markers, UNC paths, and control chars.
 * Returns `null` when a safe relative path cannot be established (caller must hide the header).
 */
internal fun extractSafeRelativePatchPath(
    decodedToken: String,
    expectedPrefix: PatchGitPrefix = PatchGitPrefix.None,
): String? {
    val trimmed = decodedToken.trim()
    if (trimmed.isEmpty() || trimmed == "/dev/null" || trimmed.any(Char::isISOControl)) return null
    val normalized = trimmed.replace('\\', '/')
    val prefix = expectedPrefix.literal
    if (prefix != null && normalized == prefix) return null
    val withoutGitPrefix =
        if (prefix != null && normalized.startsWith(prefix) && normalized.length > prefix.length) {
            normalized.substring(prefix.length)
        } else {
            normalized
        }
    if (withoutGitPrefix.isEmpty()) return null
    val hasWindowsDrive = withoutGitPrefix.length >= 2 && withoutGitPrefix[0].isLetter() && withoutGitPrefix[1] == ':'
    val isUnc = withoutGitPrefix.startsWith("//")
    val isUnixAbsolute = withoutGitPrefix.startsWith("/")
    val isHomeShortcut = withoutGitPrefix == "~" || withoutGitPrefix.startsWith("~/")
    val stripped =
        when {
            hasWindowsDrive -> withoutGitPrefix.substring(2).trimStart('/')
            isUnc -> withoutGitPrefix.trimStart('/').substringAfter('/', "").substringAfter('/', "")
            isUnixAbsolute -> withoutGitPrefix.trimStart('/')
            isHomeShortcut -> withoutGitPrefix.removePrefix("~").trimStart('/')
            else -> withoutGitPrefix
        }
    val segments = stripped.split('/').filter { it.isNotEmpty() }
    if (segments.isEmpty()) return null
    if (segments.any { it == "." || it == ".." || ':' in it }) return null
    val startsWithHostRoot = segments.size >= 2 && segments.first().lowercase() in HOST_ABSOLUTE_FIRST_SEGMENTS
    val isHostAbsolute = hasWindowsDrive || isUnc || isUnixAbsolute || isHomeShortcut || startsWithHostRoot
    if (!isHostAbsolute) {
        return segments.joinToString("/")
    }
    // Host-absolute paths may only project if anchored at a known project root marker (never exposing host prefixes).
    val markerIndex = segments.indexOfFirst { it in KNOWN_PROJECT_ROOT_MARKERS }
    if (markerIndex >= 0) {
        val candidate = segments.drop(markerIndex)
        if (candidate.size >= 2) {
            return candidate.joinToString("/")
        }
    }
    return null
}

/**
 * Parses and validates a `diff --git ...` header line according to Git quoting rules.
 * Never leaks host absolute paths; hides headers when a safe relative path cannot be proven.
 */
internal fun parseDiffGitHeader(line: String): DiffGitHeaderParseResult {
    val rest = line.removePrefix("diff --git ")
    val pair = parseDiffGitRawPaths(rest) ?: return DiffGitHeaderParseResult.Malformed
    val (rawA, rawB) = pair
    val safeA = if (rawA == "/dev/null") "/dev/null" else extractSafeRelativePatchPath(rawA, PatchGitPrefix.Old)
    val safeB = if (rawB == "/dev/null") "/dev/null" else extractSafeRelativePatchPath(rawB, PatchGitPrefix.New)
    if (safeA == null || safeB == null || (safeA == "/dev/null" && safeB == "/dev/null")) {
        return DiffGitHeaderParseResult.HiddenUnsafePath
    }
    return DiffGitHeaderParseResult.Safe(oldPath = safeA, newPath = safeB)
}

/**
 * Strips host absolute prefixes (Unix `/root/...`, `/home/<user>/...`, `/Users/...`, Windows `C:\...`, UNC `\\...`)
 * so approval UI never leaks host machine directories. Returns `null` when no identifiable safe target remains.
 */
internal fun sanitizeApprovalPath(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val trimmed =
        raw
            .trimEnd('\r')
            .trim()
            .substringBefore('\t')
            .trim()
    if (trimmed.isEmpty() || trimmed == "/dev/null") return null
    val unquoted =
        if (trimmed.startsWith('"')) {
            unquoteSingleGitPath(trimmed) ?: return null
        } else {
            trimmed.trim('\'')
        }
    if (unquoted.isBlank() || unquoted == "/dev/null" || unquoted.any(Char::isISOControl)) return null
    val cleaned = unquoted.replace('\\', '/')
    val withoutGitPrefix =
        when {
            cleaned.startsWith("a/") && cleaned.length > 2 -> cleaned.substring(2)
            cleaned.startsWith("b/") && cleaned.length > 2 -> cleaned.substring(2)
            else -> cleaned
        }
    val hasWindowsDrive = withoutGitPrefix.length >= 2 && withoutGitPrefix[0].isLetter() && withoutGitPrefix[1] == ':'
    val isUnc = withoutGitPrefix.startsWith("//")
    val isUnixAbsolute = withoutGitPrefix.startsWith("/")
    val isHomeShortcut = withoutGitPrefix == "~" || withoutGitPrefix.startsWith("~/")
    val stripped =
        when {
            hasWindowsDrive -> withoutGitPrefix.substring(2).trimStart('/')
            isUnc -> withoutGitPrefix.trimStart('/').substringAfter('/', "").substringAfter('/', "")
            isUnixAbsolute -> withoutGitPrefix.trimStart('/')
            isHomeShortcut -> withoutGitPrefix.removePrefix("~").trimStart('/')
            else -> withoutGitPrefix
        }
    val rawSegments = stripped.split('/').filter { it.isNotBlank() }
    if (rawSegments.isEmpty()) return null
    if (rawSegments.any { it == ".." || it == "." || ':' in it }) {
        val safeOnly = rawSegments.filter { it != "." && it != ".." && ':' !in it }
        val base = safeOnly.lastOrNull() ?: return null
        return "…/$base"
    }
    val startsWithHostRoot = rawSegments.size >= 2 && rawSegments.first().lowercase() in HOST_ABSOLUTE_FIRST_SEGMENTS
    if (!hasWindowsDrive && !isUnc && !isUnixAbsolute && !isHomeShortcut && !startsWithHostRoot) {
        return rawSegments.joinToString("/")
    }
    val markerIndex = rawSegments.indexOfFirst { it in KNOWN_PROJECT_ROOT_MARKERS }
    if (markerIndex >= 0 && rawSegments.size - markerIndex >= 2) {
        return rawSegments.drop(markerIndex).joinToString("/")
    }
    val base = rawSegments.last()
    return if (rawSegments.size > 1) "…/$base" else base
}

internal fun sanitizePatchHeaderLine(line: String): String {
    val trimmed = line.trimEnd('\r')
    return when {
        trimmed.startsWith("diff --git ") ->
            when (val parsed = parseDiffGitHeader(trimmed)) {
                is DiffGitHeaderParseResult.Safe -> {
                    val target = if (parsed.newPath != "/dev/null") parsed.newPath else parsed.oldPath
                    "diff $target"
                }
                DiffGitHeaderParseResult.HiddenUnsafePath,
                DiffGitHeaderParseResult.Malformed,
                -> ""
            }
        trimmed.startsWith("--- ") -> {
            val target = trimmed.removePrefix("--- ").substringBefore('\t').trim()
            if (target == "/dev/null") {
                "--- /dev/null"
            } else {
                val decoded = unquoteSingleGitPath(target)
                val safe = decoded?.let { extractSafeRelativePatchPath(it, PatchGitPrefix.Old) }
                if (safe != null) "--- $safe" else ""
            }
        }
        trimmed.startsWith("+++ ") -> {
            val target = trimmed.removePrefix("+++ ").substringBefore('\t').trim()
            if (target == "/dev/null") {
                "+++ /dev/null"
            } else {
                val decoded = unquoteSingleGitPath(target)
                val safe = decoded?.let { extractSafeRelativePatchPath(it, PatchGitPrefix.New) }
                if (safe != null) "+++ $safe" else ""
            }
        }
        trimmed.startsWith("*** Update File:") ->
            sanitizeV4aHeaderLine("*** Update File:", trimmed.removePrefix("*** Update File:"))
        trimmed.startsWith("*** Add File:") ->
            sanitizeV4aHeaderLine("*** Add File:", trimmed.removePrefix("*** Add File:"))
        trimmed.startsWith("*** Delete File:") ->
            sanitizeV4aHeaderLine("*** Delete File:", trimmed.removePrefix("*** Delete File:"))
        trimmed.startsWith("*** Move to:") ->
            sanitizeV4aHeaderLine("*** Move to:", trimmed.removePrefix("*** Move to:"))
        trimmed.startsWith("@@") -> sanitizePatchHunkHeaderLine(trimmed)
        else -> trimmed
    }
}

private fun sanitizeV4aHeaderLine(
    prefix: String,
    rawTarget: String,
): String {
    val decoded = unquoteSingleGitPath(rawTarget.trim()) ?: return ""
    val safe = extractSafeRelativePatchPath(decoded, PatchGitPrefix.None) ?: return ""
    return "$prefix $safe"
}

internal fun buildUnifiedDiffPreview(
    edit: ApprovalEditPreview,
    maxDisplayLines: Int = DIFF_DEFAULT_MAX_LINES,
): UnifiedDiffPreview = buildUnifiedDiffPreviewInternal(edit, maxDisplayLines, checkCancellation = {})

internal suspend fun buildUnifiedDiffPreviewAsync(
    edit: ApprovalEditPreview,
    maxDisplayLines: Int = DIFF_FULLSCREEN_MAX_LINES,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
): UnifiedDiffPreview =
    withContext(dispatcher) {
        val job = currentCoroutineContext()[Job]
        buildUnifiedDiffPreviewInternal(
            edit = edit,
            maxDisplayLines = maxDisplayLines,
            checkCancellation = { job?.ensureActive() },
        )
    }

private fun buildUnifiedDiffPreviewInternal(
    edit: ApprovalEditPreview,
    maxDisplayLines: Int,
    checkCancellation: () -> Unit,
): UnifiedDiffPreview {
    checkCancellation()
    val safeLimit = maxDisplayLines.coerceAtLeast(1)
    val sanitizedPaths =
        (edit.paths.ifEmpty { listOf(edit.path) })
            .mapNotNull(::sanitizeApprovalPath)
            .distinct()

    if (edit.isPatch) {
        return parsePatchPreview(edit.newText, safeLimit, checkCancellation)
    }

    if (sanitizedPaths.isEmpty()) {
        return UnifiedDiffPreview(
            displayPaths = emptyList(),
            fileCount = 0,
            isNewFile = edit.oldText == null,
            lines = emptyList(),
            addedCount = 0,
            removedCount = 0,
            truncated = false,
            totalLines = 0,
            safeToApprove = false,
            unsafeReason = "无法辨清目标文件路径，仅允许拒绝",
        )
    }

    val newLines = splitNormalizedLines(edit.newText)
    checkCancellation()
    if (edit.oldText == null) {
        val total = if (newLines.isEmpty()) 1 else newLines.size
        val displayLines =
            if (newLines.isEmpty()) {
                listOf(DiffLine(DiffLineKind.Context, " ", "（空文件）"))
            } else {
                val limit = minOf(newLines.size, safeLimit)
                ArrayList<DiffLine>(limit).apply {
                    for (i in 0 until limit) {
                        if ((i and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
                        add(DiffLine(DiffLineKind.Added, "+", newLines[i]))
                    }
                }
            }
        val truncated = total > safeLimit
        return UnifiedDiffPreview(
            displayPaths = sanitizedPaths,
            fileCount = sanitizedPaths.size,
            isNewFile = true,
            lines = displayLines,
            addedCount = newLines.size,
            removedCount = 0,
            truncated = truncated,
            totalLines = total,
            safeToApprove = true,
        )
    }

    val oldLines = splitNormalizedLines(edit.oldText)
    val rawDiff = computeBoundedLineDiff(oldLines, newLines, checkCancellation)
    val collapsed = collapseUnchangedContext(rawDiff, DIFF_CONTEXT_LINES, checkCancellation)
    val added = rawDiff.count { it.kind == DiffLineKind.Added }
    val removed = rawDiff.count { it.kind == DiffLineKind.Removed }
    val truncated = collapsed.size > safeLimit
    return UnifiedDiffPreview(
        displayPaths = sanitizedPaths,
        fileCount = sanitizedPaths.size,
        isNewFile = false,
        lines = if (truncated) collapsed.take(safeLimit) else collapsed,
        addedCount = added,
        removedCount = removed,
        truncated = truncated,
        totalLines = collapsed.size,
        safeToApprove = true,
    )
}

internal const val INVALID_PATCH_HUNK_HEADER = "@@-invalid"

private val UNIFIED_HUNK_HEADER_REGEX = Regex("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@(?:\\s.*)?$")

internal data class ParsedUnifiedHunkHeader(
    val oldStart: Int,
    val oldCount: Int,
    val newStart: Int,
    val newCount: Int,
    val sanitizedHeader: String,
)

internal fun parseStrictUnifiedHunkHeader(line: String): ParsedUnifiedHunkHeader? {
    val match = UNIFIED_HUNK_HEADER_REGEX.matchEntire(line) ?: return null
    val oldStart = match.groupValues[1].toIntOrNull() ?: return null
    val oldCountRaw = match.groupValues[2]
    val oldCount =
        if (oldCountRaw.isEmpty()) {
            1
        } else {
            oldCountRaw.toIntOrNull() ?: return null
        }
    val newStart = match.groupValues[3].toIntOrNull() ?: return null
    val newCountRaw = match.groupValues[4]
    val newCount =
        if (newCountRaw.isEmpty()) {
            1
        } else {
            newCountRaw.toIntOrNull() ?: return null
        }
    if (oldStart < 0 || oldCount < 0 || newStart < 0 || newCount < 0) return null
    if (oldCount > 0 && oldStart == 0) return null
    if (newCount > 0 && newStart == 0) return null
    if (oldCount == 0 && newCount == 0) return null
    if (oldCount > 0 && oldStart.toLong() + oldCount.toLong() - 1L > Int.MAX_VALUE.toLong()) return null
    if (newCount > 0 && newStart.toLong() + newCount.toLong() - 1L > Int.MAX_VALUE.toLong()) return null
    val oldSpec = if (oldCountRaw.isEmpty()) "$oldStart" else "$oldStart,$oldCount"
    val newSpec = if (newCountRaw.isEmpty()) "$newStart" else "$newStart,$newCount"
    return ParsedUnifiedHunkHeader(
        oldStart = oldStart,
        oldCount = oldCount,
        newStart = newStart,
        newCount = newCount,
        sanitizedHeader = "@@ -$oldSpec +$newSpec @@",
    )
}

private val V4A_RANGE_PREFIX_REGEX = Regex("^[+-]\\d+")
private val V4A_NUMERIC_RANGE_REGEX = Regex("-\\d+(?:,\\d+)?.*\\+\\d+(?:,\\d+)?")

internal fun isValidV4aContextAnchor(line: String): Boolean {
    if (line == "@@") return true
    if (!line.startsWith("@@ ")) return false
    val trimmed = line.removePrefix("@@ ").trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.startsWith("-") || trimmed.startsWith("+")) return false
    if (V4A_RANGE_PREFIX_REGEX.containsMatchIn(trimmed)) return false
    if (V4A_NUMERIC_RANGE_REGEX.containsMatchIn(trimmed)) return false
    if (trimmed == "[invalid]") return false
    if (trimmed.endsWith("@@") || " @@" in trimmed) return false
    return true
}

internal fun sanitizePatchHunkHeaderLine(
    line: String,
    allowV4aAnchor: Boolean = false,
): String {
    parseStrictUnifiedHunkHeader(line)?.let { return it.sanitizedHeader }
    if (allowV4aAnchor && isValidV4aContextAnchor(line)) {
        return "@@"
    }
    return INVALID_PATCH_HUNK_HEADER
}

private data class UnifiedHunkState(
    val expectedOld: Int,
    val expectedNew: Int,
    val sanitizedHeader: String,
    var actualOld: Int = 0,
    var actualNew: Int = 0,
    var sawBodyLine: Boolean = false,
) {
    val isComplete: Boolean
        get() = actualOld == expectedOld && actualNew == expectedNew

    val expectsMoreOld: Boolean
        get() = actualOld < expectedOld

    val expectsMoreNew: Boolean
        get() = actualNew < expectedNew
}

private fun parseUnifiedHunkHeader(line: String): UnifiedHunkState? {
    val parsed = parseStrictUnifiedHunkHeader(line) ?: return null
    return UnifiedHunkState(
        expectedOld = parsed.oldCount,
        expectedNew = parsed.newCount,
        sanitizedHeader = parsed.sanitizedHeader,
    )
}

private fun unsafePatchPreview(
    paths: Collection<String>,
    reason: String,
): UnifiedDiffPreview =
    UnifiedDiffPreview(
        displayPaths = paths.toList(),
        fileCount = paths.size,
        isNewFile = false,
        lines = emptyList(),
        addedCount = 0,
        removedCount = 0,
        truncated = false,
        totalLines = 0,
        safeToApprove = false,
        unsafeReason = reason,
    )

internal sealed interface UnifiedOldHeaderState {
    data object DevNull : UnifiedOldHeaderState

    data class SafePath(
        val normalizedPath: String,
    ) : UnifiedOldHeaderState

    data object Unsafe : UnifiedOldHeaderState
}

internal class PatchFileSectionState {
    private enum class V4aSectionKind {
        Update,
        Add,
        Delete,
    }

    private var gitOldPath: String? = null
    private var gitNewPath: String? = null
    private var renameFromPath: String? = null
    private var renameToPath: String? = null
    private var copyFromPath: String? = null
    private var copyToPath: String? = null
    private var v4aSectionKind: V4aSectionKind? = null
    private var v4aFilePath: String? = null
    private var v4aMoveToPath: String? = null
    private var sawNewFileMode: Boolean = false
    private var sawDeletedFileMode: Boolean = false
    private var hasUnifiedPair: Boolean = false
    private var sawHunk: Boolean = false
    var hasVerifiedTargetInSection: Boolean = false
        private set

    fun reset() {
        gitOldPath = null
        gitNewPath = null
        renameFromPath = null
        renameToPath = null
        copyFromPath = null
        copyToPath = null
        v4aSectionKind = null
        v4aFilePath = null
        v4aMoveToPath = null
        sawNewFileMode = false
        sawDeletedFileMode = false
        hasUnifiedPair = false
        sawHunk = false
        hasVerifiedTargetInSection = false
    }

    fun startDiffGit(
        oldPath: String,
        newPath: String,
    ): Boolean {
        reset()
        if (oldPath == "/dev/null" && newPath == "/dev/null") return false
        gitOldPath = oldPath
        gitNewPath = newPath
        hasVerifiedTargetInSection = true
        return true
    }

    fun startV4aUpdateFile(path: String) {
        reset()
        v4aSectionKind = V4aSectionKind.Update
        v4aFilePath = path
        hasVerifiedTargetInSection = true
    }

    fun startV4aAddFile(path: String) {
        reset()
        v4aSectionKind = V4aSectionKind.Add
        v4aFilePath = path
        hasVerifiedTargetInSection = true
    }

    fun startV4aDeleteFile(path: String) {
        reset()
        v4aSectionKind = V4aSectionKind.Delete
        v4aFilePath = path
        hasVerifiedTargetInSection = true
    }

    fun onV4aMoveTo(path: String): Boolean {
        if (v4aSectionKind != V4aSectionKind.Update || v4aFilePath == null) return false
        if (hasUnifiedPair || sawHunk) return false
        if (v4aMoveToPath != null) return false
        v4aMoveToPath = path
        hasVerifiedTargetInSection = true
        return true
    }

    fun onNewFileMode(): Boolean {
        if (hasUnifiedPair || sawHunk || sawDeletedFileMode) return false
        val gOld = gitOldPath
        val gNew = gitNewPath
        if (gOld != null && gNew != null && (gNew == "/dev/null" || (gOld != "/dev/null" && gOld != gNew))) {
            return false
        }
        sawNewFileMode = true
        return true
    }

    fun onDeletedFileMode(): Boolean {
        if (hasUnifiedPair || sawHunk || sawNewFileMode) return false
        val gOld = gitOldPath
        val gNew = gitNewPath
        if (gOld != null && gNew != null && (gOld == "/dev/null" || (gNew != "/dev/null" && gNew != gOld))) {
            return false
        }
        sawDeletedFileMode = true
        return true
    }

    fun onRenameFrom(path: String): Boolean {
        if (sawHunk) reset()
        if (hasUnifiedPair) return false
        if (renameFromPath != null && renameFromPath != path) return false
        val expectedOld = gitOldPath
        if (expectedOld != null && (expectedOld == "/dev/null" || expectedOld != path)) return false
        renameFromPath = path
        hasVerifiedTargetInSection = true
        return true
    }

    fun onRenameTo(path: String): Boolean {
        if (sawHunk) reset()
        if (hasUnifiedPair) return false
        if (renameToPath != null && renameToPath != path) return false
        val expectedNew = gitNewPath
        if (expectedNew != null && (expectedNew == "/dev/null" || expectedNew != path)) return false
        renameToPath = path
        hasVerifiedTargetInSection = true
        return true
    }

    fun onCopyFrom(path: String): Boolean {
        if (sawHunk) reset()
        if (hasUnifiedPair) return false
        if (copyFromPath != null && copyFromPath != path) return false
        val expectedOld = gitOldPath
        if (expectedOld != null && (expectedOld == "/dev/null" || expectedOld != path)) return false
        copyFromPath = path
        hasVerifiedTargetInSection = true
        return true
    }

    fun onCopyTo(path: String): Boolean {
        if (sawHunk) reset()
        if (hasUnifiedPair) return false
        if (copyToPath != null && copyToPath != path) return false
        val expectedNew = gitNewPath
        if (expectedNew != null && (expectedNew == "/dev/null" || expectedNew != path)) return false
        copyToPath = path
        hasVerifiedTargetInSection = true
        return true
    }

    fun prepareForUnifiedMinus(): Boolean {
        if (v4aSectionKind != null) {
            return false
        }
        if (sawHunk) {
            reset()
            return true
        }
        if (hasUnifiedPair) {
            return false
        }
        return true
    }

    fun recordUnifiedPair(
        oldPath: String,
        newPath: String,
    ): Boolean {
        if (oldPath == "/dev/null" && newPath == "/dev/null") return false
        if (hasUnifiedPair) return false
        if (sawNewFileMode && (oldPath != "/dev/null" || newPath == "/dev/null")) return false
        if (sawDeletedFileMode && (newPath != "/dev/null" || oldPath == "/dev/null")) return false

        val gOld = gitOldPath
        val gNew = gitNewPath
        if (gOld != null && gNew != null) {
            val matchesGit =
                when {
                    oldPath == "/dev/null" ->
                        newPath != "/dev/null" &&
                            gNew != "/dev/null" &&
                            newPath == gNew &&
                            (gOld == "/dev/null" || gOld == gNew)
                    newPath == "/dev/null" ->
                        oldPath != "/dev/null" &&
                            gOld != "/dev/null" &&
                            oldPath == gOld &&
                            (gNew == "/dev/null" || gNew == gOld)
                    else ->
                        oldPath == gOld && newPath == gNew
                }
            if (!matchesGit) return false
        }

        val rFrom = renameFromPath
        if (rFrom != null && (oldPath == "/dev/null" || oldPath != rFrom)) return false
        val rTo = renameToPath
        if (rTo != null && (newPath == "/dev/null" || newPath != rTo)) return false
        val cFrom = copyFromPath
        if (cFrom != null && (oldPath == "/dev/null" || oldPath != cFrom)) return false
        val cTo = copyToPath
        if (cTo != null && (newPath == "/dev/null" || newPath != cTo)) return false

        hasUnifiedPair = true
        hasVerifiedTargetInSection = true
        return true
    }

    fun onHunk() {
        sawHunk = true
    }
}

private fun parsePatchPreview(
    patchText: String,
    maxDisplayLines: Int,
    checkCancellation: () -> Unit,
): UnifiedDiffPreview {
    val rawLines = splitNormalizedLines(patchText)
    val verifiedPatchPaths = linkedSetOf<String>()
    val section = PatchFileSectionState()
    val out = ArrayList<DiffLine>(minOf(rawLines.size, maxDisplayLines))
    var totalLines = 0
    var added = 0
    var removed = 0
    var hasValidStructure = false
    var verifiedHunkCount = 0
    var v4aEnvelopeOpen = false
    var v4aMode = false
    var v4aInFileHunk = false
    var pendingOldHeader: UnifiedOldHeaderState? = null
    var activeHunk: UnifiedHunkState? = null

    fun appendBounded(line: DiffLine) {
        totalLines++
        if (out.size < maxDisplayLines) {
            out += line
        }
    }

    fun closeActiveHunk(): String? {
        val current = activeHunk ?: return null
        if (!current.isComplete) {
            return "补丁区块行数与声明范围不符，仅允许拒绝"
        }
        verifiedHunkCount++
        activeHunk = null
        return null
    }

    for ((idx, line) in rawLines.withIndex()) {
        if ((idx and CANCELLATION_CHECK_MASK) == 0) checkCancellation()

        // Inside an incomplete unified hunk, lines starting with `-` / `+` / ` ` / `\ No newline` belong to the hunk body
        // (even if the file line itself starts with `-- ` or `++ `).
        val hunk = activeHunk
        if (hunk != null) {
            when {
                line.startsWith("\\ No newline") -> {
                    if (!hunk.sawBodyLine) {
                        return unsafePatchPreview(verifiedPatchPaths, "补丁区块格式异常，仅允许拒绝")
                    }
                    appendBounded(DiffLine(DiffLineKind.Context, " ", line))
                    continue
                }
                !hunk.isComplete && line.startsWith("+") -> {
                    hunk.actualNew++
                    hunk.sawBodyLine = true
                    if (hunk.actualNew > hunk.expectedNew) {
                        return unsafePatchPreview(verifiedPatchPaths, "补丁区块新增行数超出声明范围，仅允许拒绝")
                    }
                    added++
                    appendBounded(DiffLine(DiffLineKind.Added, "+", line.substring(1)))
                    continue
                }
                !hunk.isComplete && line.startsWith("-") -> {
                    hunk.actualOld++
                    hunk.sawBodyLine = true
                    if (hunk.actualOld > hunk.expectedOld) {
                        return unsafePatchPreview(verifiedPatchPaths, "补丁区块删除行数超出声明范围，仅允许拒绝")
                    }
                    removed++
                    appendBounded(DiffLine(DiffLineKind.Removed, "-", line.substring(1)))
                    continue
                }
                !hunk.isComplete && line.startsWith(" ") -> {
                    hunk.actualOld++
                    hunk.actualNew++
                    hunk.sawBodyLine = true
                    if (hunk.actualOld > hunk.expectedOld || hunk.actualNew > hunk.expectedNew) {
                        return unsafePatchPreview(verifiedPatchPaths, "补丁区块上下文行数超出声明范围，仅允许拒绝")
                    }
                    appendBounded(DiffLine(DiffLineKind.Context, " ", line.substring(1)))
                    continue
                }
                !hunk.isComplete && line.isEmpty() -> {
                    // Some patch emitters trim trailing space on empty context lines.
                    if (hunk.expectsMoreOld && hunk.expectsMoreNew) {
                        hunk.actualOld++
                        hunk.actualNew++
                        hunk.sawBodyLine = true
                        appendBounded(DiffLine(DiffLineKind.Context, " ", ""))
                        continue
                    }
                    return unsafePatchPreview(verifiedPatchPaths, "补丁区块行数与声明范围不符，仅允许拒绝")
                }
                hunk.isComplete &&
                    (line.startsWith("+") || line.startsWith("-") || line.startsWith(" ")) &&
                    !(line.startsWith("--- ") || line.startsWith("+++ ")) -> {
                    // Extra body line after declared hunk counts were already satisfied.
                    return unsafePatchPreview(verifiedPatchPaths, "补丁区块行数超出声明范围，仅允许拒绝")
                }
                else -> {
                    closeActiveHunk()?.let { reason -> return unsafePatchPreview(verifiedPatchPaths, reason) }
                }
            }
        }

        val isPlusHeader = line.startsWith("+++ ") && !line.startsWith("++++")
        if (pendingOldHeader != null && !isPlusHeader) {
            return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头缺少配对，仅允许拒绝")
        }

        when {
            line.startsWith("diff --git ") -> {
                v4aInFileHunk = false
                when (val parsed = parseDiffGitHeader(line)) {
                    is DiffGitHeaderParseResult.Safe -> {
                        if (!section.startDiffGit(parsed.oldPath, parsed.newPath)) {
                            return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头无效，仅允许拒绝")
                        }
                        if (parsed.oldPath != "/dev/null") verifiedPatchPaths += parsed.oldPath
                        if (parsed.newPath != "/dev/null") verifiedPatchPaths += parsed.newPath
                        val target = if (parsed.newPath != "/dev/null") parsed.newPath else parsed.oldPath
                        appendBounded(DiffLine(DiffLineKind.FileHeader, "~", "diff $target"))
                        hasValidStructure = true
                    }
                    DiffGitHeaderParseResult.HiddenUnsafePath -> {
                        return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头无效或不安全，仅允许拒绝")
                    }
                    DiffGitHeaderParseResult.Malformed -> {
                        return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头格式异常，仅允许拒绝")
                    }
                }
            }
            line == "*** Begin Patch" -> {
                v4aMode = true
                v4aEnvelopeOpen = true
                v4aInFileHunk = false
                section.reset()
                hasValidStructure = true
            }
            line == "*** End Patch" -> {
                if (!v4aEnvelopeOpen) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁边界标记异常，仅允许拒绝")
                }
                v4aEnvelopeOpen = false
                v4aInFileHunk = false
                section.reset()
                hasValidStructure = true
            }
            line.startsWith("*** Update File:") ||
                line.startsWith("*** Add File:") ||
                line.startsWith("*** Delete File:") ||
                line.startsWith("*** Move to:") -> {
                if (!v4aEnvelopeOpen) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁格式缺少有效起止边界，仅允许拒绝")
                }
                val target = line.substringAfter(':', "").trim()
                val decoded = unquoteSingleGitPath(target) ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头格式异常，仅允许拒绝")
                val safe =
                    extractSafeRelativePatchPath(decoded, PatchGitPrefix.None)
                        ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头无效或不安全，仅允许拒绝")
                when {
                    line.startsWith("*** Update File:") -> section.startV4aUpdateFile(safe)
                    line.startsWith("*** Add File:") -> section.startV4aAddFile(safe)
                    line.startsWith("*** Delete File:") -> section.startV4aDeleteFile(safe)
                    else -> {
                        if (!section.onV4aMoveTo(safe)) {
                            return unsafePatchPreview(verifiedPatchPaths, "补丁文件移动目标冲突或缺少更新文件头，仅允许拒绝")
                        }
                    }
                }
                verifiedPatchPaths += safe
                appendBounded(DiffLine(DiffLineKind.FileHeader, "~", "${line.substringBefore(':')}: $safe"))
                hasValidStructure = true
                v4aInFileHunk = true
            }
            line.startsWith("--- ") && !line.startsWith("----") -> {
                v4aInFileHunk = false
                if (!section.prepareForUnifiedMinus()) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头不一致，仅允许拒绝")
                }
                val target = line.removePrefix("--- ").substringBefore('\t').trim()
                if (target == "/dev/null") {
                    pendingOldHeader = UnifiedOldHeaderState.DevNull
                    appendBounded(DiffLine(DiffLineKind.FileHeader, "~", "--- /dev/null"))
                } else {
                    val decoded = unquoteSingleGitPath(target) ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头格式异常，仅允许拒绝")
                    val safe =
                        extractSafeRelativePatchPath(decoded, PatchGitPrefix.Old)
                            ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头无效或不安全，仅允许拒绝")
                    pendingOldHeader = UnifiedOldHeaderState.SafePath(safe)
                    appendBounded(DiffLine(DiffLineKind.FileHeader, "~", "--- $safe"))
                }
                hasValidStructure = true
            }
            isPlusHeader -> {
                v4aInFileHunk = false
                val oldHeader = pendingOldHeader
                pendingOldHeader = null
                val target = line.removePrefix("+++ ").substringBefore('\t').trim()
                if (target == "/dev/null") {
                    if (oldHeader !is UnifiedOldHeaderState.SafePath) {
                        return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头无效（旧新路径不能同为空或缺少配对），仅允许拒绝")
                    }
                    if (!section.recordUnifiedPair(oldHeader.normalizedPath, "/dev/null")) {
                        return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头不一致，仅允许拒绝")
                    }
                    verifiedPatchPaths += oldHeader.normalizedPath
                    appendBounded(DiffLine(DiffLineKind.FileHeader, "~", "+++ /dev/null"))
                } else {
                    val oldPath =
                        when (oldHeader) {
                            UnifiedOldHeaderState.DevNull -> "/dev/null"
                            is UnifiedOldHeaderState.SafePath -> oldHeader.normalizedPath
                            UnifiedOldHeaderState.Unsafe, null ->
                                return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头缺少配对，仅允许拒绝")
                        }
                    val decoded = unquoteSingleGitPath(target) ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头格式异常，仅允许拒绝")
                    val safe =
                        extractSafeRelativePatchPath(decoded, PatchGitPrefix.New)
                            ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头无效或不安全，仅允许拒绝")
                    if (!section.recordUnifiedPair(oldPath, safe)) {
                        return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头不一致，仅允许拒绝")
                    }
                    if (oldPath != "/dev/null") verifiedPatchPaths += oldPath
                    verifiedPatchPaths += safe
                    appendBounded(DiffLine(DiffLineKind.FileHeader, "~", "+++ $safe"))
                }
                hasValidStructure = true
            }
            line.startsWith("@@") -> {
                if (!section.hasVerifiedTargetInSection || verifiedPatchPaths.isEmpty()) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁正文缺少有效目标文件头，仅允许拒绝")
                }
                if (line == INVALID_PATCH_HUNK_HEADER) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁区块头格式异常，仅允许拒绝")
                }
                val parsedHunk = parseUnifiedHunkHeader(line)
                if (parsedHunk != null) {
                    activeHunk = parsedHunk
                    v4aInFileHunk = false
                    section.onHunk()
                    appendBounded(DiffLine(DiffLineKind.Hunk, "~", parsedHunk.sanitizedHeader))
                    hasValidStructure = true
                } else if (v4aEnvelopeOpen && v4aInFileHunk && isValidV4aContextAnchor(line)) {
                    // Valid V4A context anchor inside `*** Begin Patch` ... `*** End Patch`; strip free-text suffix.
                    section.onHunk()
                    appendBounded(DiffLine(DiffLineKind.Hunk, "~", "@@"))
                    hasValidStructure = true
                } else {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁区块头格式异常，仅允许拒绝")
                }
            }
            v4aInFileHunk && line.startsWith("+") -> {
                section.onHunk()
                added++
                appendBounded(DiffLine(DiffLineKind.Added, "+", line.substring(1)))
            }
            v4aInFileHunk && line.startsWith("-") -> {
                section.onHunk()
                removed++
                appendBounded(DiffLine(DiffLineKind.Removed, "-", line.substring(1)))
            }
            v4aInFileHunk && line.startsWith(" ") -> {
                section.onHunk()
                appendBounded(DiffLine(DiffLineKind.Context, " ", line.substring(1)))
            }
            v4aInFileHunk && line.isEmpty() -> {
                appendBounded(DiffLine(DiffLineKind.Context, " ", ""))
            }
            line.startsWith("rename from ") -> {
                val rawTarget = line.removePrefix("rename from ").trim()
                val decoded = unquoteSingleGitPath(rawTarget) ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头格式异常，仅允许拒绝")
                val safe =
                    extractSafeRelativePatchPath(decoded, PatchGitPrefix.None)
                        ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头无效或不安全，仅允许拒绝")
                if (!section.onRenameFrom(safe)) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头不一致，仅允许拒绝")
                }
                verifiedPatchPaths += safe
                hasValidStructure = true
            }
            line.startsWith("rename to ") -> {
                val rawTarget = line.removePrefix("rename to ").trim()
                val decoded = unquoteSingleGitPath(rawTarget) ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头格式异常，仅允许拒绝")
                val safe =
                    extractSafeRelativePatchPath(decoded, PatchGitPrefix.None)
                        ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头无效或不安全，仅允许拒绝")
                if (!section.onRenameTo(safe)) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头不一致，仅允许拒绝")
                }
                verifiedPatchPaths += safe
                hasValidStructure = true
            }
            line.startsWith("copy from ") -> {
                val rawTarget = line.removePrefix("copy from ").trim()
                val decoded = unquoteSingleGitPath(rawTarget) ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头格式异常，仅允许拒绝")
                val safe =
                    extractSafeRelativePatchPath(decoded, PatchGitPrefix.None)
                        ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头无效或不安全，仅允许拒绝")
                if (!section.onCopyFrom(safe)) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头不一致，仅允许拒绝")
                }
                verifiedPatchPaths += safe
                hasValidStructure = true
            }
            line.startsWith("copy to ") -> {
                val rawTarget = line.removePrefix("copy to ").trim()
                val decoded = unquoteSingleGitPath(rawTarget) ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头格式异常，仅允许拒绝")
                val safe =
                    extractSafeRelativePatchPath(decoded, PatchGitPrefix.None)
                        ?: return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头无效或不安全，仅允许拒绝")
                if (!section.onCopyTo(safe)) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头不一致，仅允许拒绝")
                }
                verifiedPatchPaths += safe
                hasValidStructure = true
            }
            line.startsWith("new file mode ") -> {
                if (!section.onNewFileMode()) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头不一致，仅允许拒绝")
                }
                hasValidStructure = true
            }
            line.startsWith("deleted file mode ") -> {
                if (!section.onDeletedFileMode()) {
                    return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头不一致，仅允许拒绝")
                }
                hasValidStructure = true
            }
            line.startsWith("index ") ||
                line.startsWith("old mode ") ||
                line.startsWith("new mode ") ||
                line.startsWith("similarity index ") ||
                line.startsWith("dissimilarity index ") -> {
                hasValidStructure = true
            }
            line.isBlank() -> Unit
            else -> {
                return unsafePatchPreview(verifiedPatchPaths, "补丁格式无法辨清修改范围，仅允许拒绝")
            }
        }
    }

    closeActiveHunk()?.let { reason -> return unsafePatchPreview(verifiedPatchPaths, reason) }
    if (pendingOldHeader != null) {
        return unsafePatchPreview(verifiedPatchPaths, "补丁文件路径头缺少配对，仅允许拒绝")
    }
    if (v4aEnvelopeOpen) {
        return unsafePatchPreview(verifiedPatchPaths, "补丁未正常闭合，仅允许拒绝")
    }

    val hasVerifiedRange = verifiedHunkCount > 0 || v4aMode
    val safe =
        hasValidStructure &&
            hasVerifiedRange &&
            verifiedPatchPaths.isNotEmpty() &&
            (added > 0 || removed > 0)
    val truncated = totalLines > out.size
    return UnifiedDiffPreview(
        displayPaths = verifiedPatchPaths.toList(),
        fileCount = verifiedPatchPaths.size,
        isNewFile = false,
        lines = out,
        addedCount = added,
        removedCount = removed,
        truncated = truncated,
        totalLines = totalLines,
        safeToApprove = safe,
        unsafeReason = if (safe) null else "补丁缺少可辨认的修改范围或目标文件，仅允许拒绝",
    )
}

internal fun splitNormalizedLines(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
    val lines = normalized.split('\n')
    return if (lines.size > 1 && lines.last().isEmpty()) lines.dropLast(1) else lines
}

private fun computeBoundedLineDiff(
    oldLines: List<String>,
    newLines: List<String>,
    checkCancellation: () -> Unit,
): List<DiffLine> {
    var prefix = 0
    val minSize = minOf(oldLines.size, newLines.size)
    while (prefix < minSize && oldLines[prefix] == newLines[prefix]) {
        if ((prefix and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
        prefix++
    }

    var suffix = 0
    while (suffix < (minSize - prefix) &&
        oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]
    ) {
        if ((suffix and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
        suffix++
    }

    val out = ArrayList<DiffLine>(oldLines.size + newLines.size)
    for (i in 0 until prefix) {
        if ((i and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
        out += DiffLine(DiffLineKind.Context, " ", oldLines[i])
    }

    val oldMid = oldLines.subList(prefix, oldLines.size - suffix)
    val newMid = newLines.subList(prefix, newLines.size - suffix)

    if (oldMid.isEmpty()) {
        newMid.forEachIndexed { idx, line ->
            if ((idx and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
            out += DiffLine(DiffLineKind.Added, "+", line)
        }
    } else if (newMid.isEmpty()) {
        oldMid.forEachIndexed { idx, line ->
            if ((idx and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
            out += DiffLine(DiffLineKind.Removed, "-", line)
        }
    } else if (oldMid.size.toLong() * newMid.size.toLong() <= DIFF_LCS_CELL_BUDGET) {
        out += computeExactLcsDiff(oldMid, newMid, checkCancellation)
    } else {
        out += computeFallbackLinearDiff(oldMid, newMid, checkCancellation)
    }

    for (i in (oldLines.size - suffix) until oldLines.size) {
        if ((i and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
        out += DiffLine(DiffLineKind.Context, " ", oldLines[i])
    }
    return out
}

private fun computeExactLcsDiff(
    oldMid: List<String>,
    newMid: List<String>,
    checkCancellation: () -> Unit,
): List<DiffLine> {
    val m = oldMid.size
    val n = newMid.size
    val dp = IntArray((m + 1) * (n + 1))
    val stride = n + 1
    for (i in m - 1 downTo 0) {
        if ((i and 0x1F) == 0) checkCancellation()
        val row = i * stride
        val nextRow = (i + 1) * stride
        for (j in n - 1 downTo 0) {
            dp[row + j] =
                if (oldMid[i] == newMid[j]) {
                    dp[nextRow + j + 1] + 1
                } else {
                    maxOf(dp[nextRow + j], dp[row + j + 1])
                }
        }
    }
    val result = ArrayList<DiffLine>(m + n)
    var i = 0
    var j = 0
    while (i < m && j < n) {
        when {
            oldMid[i] == newMid[j] -> {
                result += DiffLine(DiffLineKind.Context, " ", oldMid[i])
                i++
                j++
            }
            dp[(i + 1) * stride + j] >= dp[i * stride + j + 1] -> {
                result += DiffLine(DiffLineKind.Removed, "-", oldMid[i])
                i++
            }
            else -> {
                result += DiffLine(DiffLineKind.Added, "+", newMid[j])
                j++
            }
        }
    }
    while (i < m) {
        result += DiffLine(DiffLineKind.Removed, "-", oldMid[i++])
    }
    while (j < n) {
        result += DiffLine(DiffLineKind.Added, "+", newMid[j++])
    }
    return result
}

private fun computeFallbackLinearDiff(
    oldMid: List<String>,
    newMid: List<String>,
    checkCancellation: () -> Unit,
): List<DiffLine> {
    val result = ArrayList<DiffLine>(oldMid.size + newMid.size)
    oldMid.forEachIndexed { idx, line ->
        if ((idx and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
        result += DiffLine(DiffLineKind.Removed, "-", line)
    }
    newMid.forEachIndexed { idx, line ->
        if ((idx and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
        result += DiffLine(DiffLineKind.Added, "+", line)
    }
    return result
}

private fun collapseUnchangedContext(
    lines: List<DiffLine>,
    contextRadius: Int,
    checkCancellation: () -> Unit,
): List<DiffLine> {
    if (lines.isEmpty()) return emptyList()
    val changed = BooleanArray(lines.size) { lines[it].kind != DiffLineKind.Context }
    if (changed.none { it }) {
        return if (lines.size <= contextRadius * 2 + 1) {
            lines
        } else {
            lines.take(contextRadius) +
                DiffLine(DiffLineKind.Omitted, " ", "⋯ 省略 ${lines.size - contextRadius} 行未修改内容")
        }
    }
    val keep = BooleanArray(lines.size)
    for (i in lines.indices) {
        if ((i and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
        if (changed[i]) {
            val lo = (i - contextRadius).coerceAtLeast(0)
            val hi = (i + contextRadius).coerceAtMost(lines.lastIndex)
            for (k in lo..hi) keep[k] = true
        }
    }
    val out = mutableListOf<DiffLine>()
    var i = 0
    while (i < lines.size) {
        if ((i and CANCELLATION_CHECK_MASK) == 0) checkCancellation()
        if (keep[i]) {
            out += lines[i]
            i++
        } else {
            var hidden = 0
            while (i < lines.size && !keep[i]) {
                hidden++
                i++
            }
            out += DiffLine(DiffLineKind.Omitted, " ", "⋯ 省略 $hidden 行未修改内容")
        }
    }
    return out
}

internal val HOST_ABSOLUTE_FIRST_SEGMENTS =
    setOf(
        "root",
        "home",
        "users",
        "var",
        "tmp",
        "etc",
        "opt",
        "srv",
        "mnt",
        "private",
        "proc",
        "sys",
        "volumes",
    )

internal val KNOWN_PROJECT_ROOT_MARKERS =
    setOf(
        "app",
        "src",
        "lib",
        "pkg",
        "cmd",
        "tests",
        "test",
        "docs",
        "scripts",
        "config",
        "hermes_cli",
        "agent",
        "plugins",
        "website",
        "gradle",
    )
