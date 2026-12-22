package app.hermes.android

import androidx.compose.runtime.Immutable
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListBlock
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser
import java.net.URI

private const val INLINE_CHECKPOINT_MIN_LENGTH = 192

internal val assistantInlineSpanParser: Parser =
    Parser
        .builder()
        .extensions(assistantMarkdownExtensions)
        .includeSourceSpans(IncludeSourceSpans.BLOCKS_AND_INLINES)
        .build()

@Immutable
internal data class AssistantInlineStyle(
    val strong: Boolean = false,
    val emphasis: Boolean = false,
    val code: Boolean = false,
    val url: String? = null,
    val strikethrough: Boolean = false,
)

@Immutable
internal data class AssistantRun(
    val text: String,
    val style: AssistantInlineStyle = AssistantInlineStyle(),
)

/**
 * Zero-network Markdown image metadata. The client never issues HTTP/DNS requests for third-party
 * image URLs; only valid public `https://` URLs expose a manual "open in browser" action.
 */
@Immutable
internal data class AssistantMarkdownImage(
    val alt: String,
    val rawUrl: String,
    val safeHttpsUrl: String?,
    val displayDomain: String?,
    val blocked: Boolean,
    val inlineFormat: WebFormat? = null,
)

/** GFM 表格。[rowEnds] 是表头和每个数据行在原文里的结束位置，流式显示时只露出已到齐的行。 */
@Immutable
internal data class AssistantTable(
    val header: List<List<AssistantRun>>,
    val rows: List<List<List<AssistantRun>>>,
    val rightAligned: List<Boolean>,
    val rowEnds: List<Int>,
) {
    val columns: Int get() = header.size

    fun visibleRows(visible: Int): Int = rowEnds.drop(1).count { it <= visible }

    fun shift(offset: Int): AssistantTable =
        if (offset == 0) {
            this
        } else {
            copy(rowEnds = rowEnds.map { it + offset })
        }
}

@Immutable
internal data class AssistantRichBlock(
    val lineStart: Int,
    val start: Int,
    val end: Int,
    val runs: List<AssistantRun>,
    val plainSource: Boolean,
    val heading: Int = 0,
    val quoted: Boolean = false,
    val listDepth: Int = 0,
    val marker: String? = null,
    val divider: Boolean = false,
    val table: AssistantTable? = null,
    val taskChecked: Boolean? = null,
    val images: List<AssistantMarkdownImage> = emptyList(),
    val standaloneImageOnly: Boolean = false,
    val mathBlock: LatexBlockExpression? = null,
    val externalRefs: List<ExternalPreviewRef> = emptyList(),
    val hasLinks: Boolean = runs.any { it.style.url != null || "://" in it.text },
) {
    fun visibleRuns(
        source: String,
        visible: Int,
    ): List<AssistantRun> =
        when {
            visible >= end -> runs
            visible <= start -> emptyList()
            plainSource -> listOf(AssistantRun(source.substring(start, visible)))
            // Only parse the currently revealed part of this paragraph. This also handles still-open
            // delimiters, entity references and link labels whose destinations have not arrived.
            else -> visibleProseRuns(source.substring(lineStart, visible))
        }

    fun shift(offset: Int): AssistantRichBlock =
        if (offset == 0) {
            this
        } else {
            copy(
                lineStart = lineStart + offset,
                start = start + offset,
                end = end + offset,
                table = table?.shift(offset),
            )
        }
}

/** The full block already owns its previews and images. A partial paragraph only needs its inline runs. */
internal fun visibleProseRuns(fragment: String): List<AssistantRun> {
    if (fragment.isBlank()) return emptyList()
    val tree = assistantMarkdownParser.parse(fragment)
    val only = tree.firstChild
    if ((only is Paragraph || only is Heading) && only.next == null && only.sourceSpans.isNotEmpty()) {
        return inlineRuns(only)
    }
    return assistantRichBlocks(fragment, tree).flatMap { it.runs }
}

/**
 * Incrementally maintains inline runs for a single growing paragraph/block fragment during
 * frame-by-frame reveal (`visible` advancing every 16ms) without reparsing the entire prefix:
 * 1. Plain safe-character appends extend the trailing plain run in O(delta) with zero CommonMark parse.
 * 2. Long paragraphs (>= 192 chars) seal verified closed inline prefixes so syntax characters near
 *    the tail only reparse the short unsealed suffix rather than the full paragraph.
 * Any edit, rewind, reference definition, or structural ambiguity falls back to the exact full parse.
 */
internal class IncrementalProseRuns {
    private var lastFragment: String = ""
    private var lastRuns: List<AssistantRun> = emptyList()
    private var canFastAppend: Boolean = false
    private var sealedEnd: Int = 0
    private var sealedRuns: List<AssistantRun> = emptyList()

    internal var fastAppendHits: Int = 0
        private set
    internal var sealedTailParses: Int = 0
        private set
    internal var fullParses: Int = 0
        private set
    internal var totalParsedChars: Long = 0L
        private set

    fun runsFor(fragment: String): List<AssistantRun> {
        if (fragment == lastFragment) return lastRuns
        if (fragment.isBlank()) {
            reset(fragment, emptyList())
            return emptyList()
        }
        val old = lastFragment
        if (old.isNotEmpty() && fragment.length > old.length && fragment.startsWith(old)) {
            val deltaStart = old.length
            if (canFastAppend &&
                lastRuns.isNotEmpty() &&
                lastRuns.last().style == PlainInlineStyle &&
                isSafeTailChar(old[old.lastIndex]) &&
                isSafePlainInlineDelta(fragment, deltaStart, fragment.length)
            ) {
                val updated = appendPlainRun(lastRuns, fragment.substring(deltaStart))
                lastFragment = fragment
                lastRuns = updated
                fastAppendHits++
                return updated
            }
            if (sealedEnd > 0 && sealedEnd < fragment.length && canParseWithSealedPrefix(fragment, sealedEnd)) {
                val tail = fragment.substring(sealedEnd)
                val tailTree = parseTailForCheckpoints(tail)
                val only = tailTree.firstChild
                if ((only is Paragraph || only is Heading) && only.next == null && only.sourceSpans.isNotEmpty()) {
                    val tailRuns = inlineRuns(only)
                    val merged = mergeRuns(sealedRuns, tailRuns)
                    sealedTailParses++
                    totalParsedChars += tail.length
                    lastFragment = fragment
                    lastRuns = merged
                    canFastAppend = only is Paragraph && merged.lastOrNull()?.style == PlainInlineStyle && isSafeTailChar(fragment.last())
                    if (only is Paragraph) {
                        advanceInlineSeal(fragment, only, sealedEnd)
                    } else {
                        sealedEnd = 0
                        sealedRuns = emptyList()
                    }
                    return merged
                }
            }
        }
        return parseFull(fragment)
    }

    private fun parseFull(fragment: String): List<AssistantRun> {
        fullParses++
        totalParsedChars += fragment.length
        val useInlineSpans = fragment.length >= INLINE_CHECKPOINT_MIN_LENGTH && isEligibleForInlineSeal(fragment)
        val tree = (if (useInlineSpans) assistantInlineSpanParser else assistantMarkdownParser).parse(fragment)
        val only = tree.firstChild
        val runs =
            if ((only is Paragraph || only is Heading) && only.next == null && only.sourceSpans.isNotEmpty()) {
                inlineRuns(only)
            } else {
                assistantRichBlocks(fragment, tree).flatMap { it.runs }
            }
        lastFragment = fragment
        lastRuns = runs
        canFastAppend =
            (only is Paragraph || only is Heading) &&
                only.next == null &&
                only.sourceSpans.isNotEmpty() &&
                runs.lastOrNull()?.style == PlainInlineStyle &&
                isSafeTailChar(fragment.last())
        sealedEnd = 0
        sealedRuns = emptyList()
        if (useInlineSpans && only is Paragraph && only.next == null && only.sourceSpans.isNotEmpty()) {
            advanceInlineSeal(fragment, only, baseOffset = 0)
        }
        return runs
    }

    private fun parseTailForCheckpoints(tail: String): Node =
        if (tail.length >= INLINE_CHECKPOINT_MIN_LENGTH && isEligibleForInlineSeal(tail)) {
            assistantInlineSpanParser.parse(tail)
        } else {
            assistantMarkdownParser.parse(tail)
        }

    private fun advanceInlineSeal(
        fragment: String,
        paragraph: Paragraph,
        baseOffset: Int,
    ) {
        val boundary = findInlineSealBoundary(fragment, paragraph, baseOffset) ?: return
        if (boundary.offset <= sealedEnd) return
        sealedRuns = if (baseOffset == 0) boundary.runs else mergeRuns(sealedRuns, boundary.runs)
        sealedEnd = boundary.offset
    }

    private fun reset(
        fragment: String,
        runs: List<AssistantRun>,
    ) {
        lastFragment = fragment
        lastRuns = runs
        canFastAppend = false
        sealedEnd = 0
        sealedRuns = emptyList()
    }
}

internal class InlineSealBoundary(
    val offset: Int,
    val runs: List<AssistantRun>,
)

internal fun isEligibleForInlineSeal(text: String): Boolean =
    '\r' !in text && "]:" !in text && '|' !in text && '<' !in text && "```" !in text && "~~~" !in text

internal fun canParseWithSealedPrefix(
    fragment: String,
    sealedEnd: Int,
): Boolean {
    if (sealedEnd < 2 || sealedEnd >= fragment.length) return false
    if (!isSafeStartOfTail(fragment[sealedEnd])) return false
    // Reject if the newly appended tail contains a reference link def, carriage return, table pipe, or bare HTML/fence.
    for (i in sealedEnd until fragment.length) {
        val c = fragment[i]
        if (c == '\r' || c == '|' || c == '<') return false
        if (c == ']' && i + 1 < fragment.length && fragment[i + 1] == ':') return false
        if (c == '`' && i + 2 < fragment.length && fragment[i + 1] == '`' && fragment[i + 2] == '`') return false
        if (c == '~' && i + 2 < fragment.length && fragment[i + 1] == '~' && fragment[i + 2] == '~') return false
    }
    return true
}

/**
 * Walks top-level inline children of a single [Paragraph] parsed with [IncludeSourceSpans.BLOCKS_AND_INLINES]
 * to find the furthest safe offset where all earlier delimiters are closed, no earlier plain `Text`
 * contains an unmatched syntax trigger, and the character immediately after the split cannot start
 * a new block construct or attach to a preceding delimiter.
 */
internal fun findInlineSealBoundary(
    fullText: String,
    paragraph: Paragraph,
    baseOffset: Int,
): InlineSealBoundary? {
    val accumulated = mutableListOf<AssistantRun>()
    var bestOffset = -1
    var bestRunCount = 0
    var bestTailPrefixRun: AssistantRun? = null
    var child = paragraph.firstChild
    while (child != null) {
        val spans = child.sourceSpans
        if (spans.isEmpty()) break
        val childStart = baseOffset + spans.first().inputIndex
        val childEnd = baseOffset + spans.last().let { it.inputIndex + it.length }
        if (childStart < baseOffset || childEnd > fullText.length) break

        if (child is Text) {
            val literal = child.literal
            // Only inspect inside a Text node if its literal matches raw source (no entity/escape/line-trim distortion).
            val rawLength = childEnd - childStart
            val rawExact = rawLength == literal.length && fullText.regionMatches(childStart, literal, 0, rawLength)
            if (rawExact) {
                var safePrefixLen = 0
                while (safePrefixLen < literal.length && !isPotentialInlineDelimiter(literal[safePrefixLen])) {
                    safePrefixLen++
                }
                // Look for the furthest safe split point strictly inside the delimiter-free prefix of this Text node.
                for (localIdx in safePrefixLen - 1 downTo 1) {
                    val splitOffset = childStart + localIdx
                    if (splitOffset < fullText.length &&
                        isInlineSealSeparator(fullText[splitOffset - 1]) &&
                        isSafeStartOfTail(fullText[splitOffset])
                    ) {
                        // Do not seal the final 32 chars so active streaming punctuation stays together.
                        if (fullText.length - splitOffset >= 32) {
                            bestOffset = splitOffset
                            bestRunCount = accumulated.size
                            bestTailPrefixRun = AssistantRun(literal.substring(0, localIdx), PlainInlineStyle)
                            break
                        }
                    }
                }
                if (safePrefixLen < literal.length) {
                    // Encountered an unmatched literal delimiter (e.g. stray `*`, `_`, `[`, `$`) — stop sealing here.
                    break
                }
            } else {
                // Entity/escape/collapsed literal: cannot split inside, and stop if it contains any trigger.
                if (literal.any(::isPotentialInlineDelimiter)) break
            }
            appendCoalescedRun(accumulated, literal, PlainInlineStyle)
        } else if (child is SoftLineBreak || child is HardLineBreak) {
            appendCoalescedRun(accumulated, "\n", PlainInlineStyle)
            if (childEnd < fullText.length &&
                fullText.length - childEnd >= 32 &&
                isInlineSealSeparator(fullText[childEnd - 1]) &&
                isSafeStartOfTail(fullText[childEnd])
            ) {
                bestOffset = childEnd
                bestRunCount = accumulated.size
                bestTailPrefixRun = null
            }
        } else if (
            child is StrongEmphasis ||
            child is Emphasis ||
            child is Code ||
            child is Link ||
            child is Strikethrough
        ) {
            // Links with images or complex nested HTML should not be sealed across when external refs/images matter;
            // we only collect inline runs here.
            val runs = inlineRunsForNode(child)
            for (run in runs) {
                appendCoalescedRun(accumulated, run.text, run.style)
            }
        } else {
            // Image, HtmlInline, TaskListItemMarker, or custom node: stop sealing conservatively.
            break
        }
        child = child.next
    }
    if (bestOffset <= baseOffset) return null
    val sealed =
        buildList(bestRunCount + if (bestTailPrefixRun != null) 1 else 0) {
            for (i in 0 until bestRunCount) add(accumulated[i])
            if (bestTailPrefixRun != null) {
                appendCoalescedRun(this, bestTailPrefixRun.text, bestTailPrefixRun.style)
            }
        }
    return InlineSealBoundary(bestOffset, sealed)
}

private fun isPotentialInlineDelimiter(c: Char): Boolean =
    when (c) {
        '*', '_', '`', '[', ']', '(', ')', '!', '~', '<', '>', '&', '\\', '$', '|', '#' -> true
        else -> false
    }

private fun isInlineSealSeparator(c: Char): Boolean =
    c == ' ' || c == '\n' || c == '。' || c == '，' || c == '；' || c == '！' || c == '？' || c == '、'

private fun isSafeStartOfTail(c: Char): Boolean =
    (c in 'A'..'Z') || (c in 'a'..'z') || (c.code >= 0x80 && !c.isWhitespace() && c != '\uFFFD' && !c.isLowSurrogate())

internal fun isSafeTailChar(c: Char): Boolean =
    (c in 'A'..'Z') ||
        (c in 'a'..'z') ||
        (c in '0'..'9') ||
        c == ',' ||
        c == '?' ||
        (c.code >= 0x80 && !c.isWhitespace() && c != '\uFFFD' && !c.isHighSurrogate())

/**
 * True when appending `source[start until end]` onto a safe tail character cannot change
 * CommonMark block structure, inline delimiters, HTML entities, links, or trailing whitespace trimming.
 */
internal fun isSafePlainInlineDelta(
    source: String,
    start: Int,
    end: Int,
): Boolean {
    if (start >= end) return false
    if (!isSafeTailChar(source[end - 1])) return false
    for (i in start until end) {
        val c = source[i]
        if (c == ' ') continue
        if (!isSafeTailChar(c)) return false
    }
    return true
}

internal fun appendPlainRun(
    runs: List<AssistantRun>,
    delta: String,
): List<AssistantRun> {
    if (delta.isEmpty()) return runs
    val out = ArrayList<AssistantRun>(runs.size + 1)
    if (runs.isNotEmpty() && runs.last().style == PlainInlineStyle) {
        for (i in 0 until runs.lastIndex) out.add(runs[i])
        out.add(AssistantRun(runs.last().text + delta, PlainInlineStyle))
    } else {
        out.addAll(runs)
        out.add(AssistantRun(delta, PlainInlineStyle))
    }
    return out
}

internal fun mergeRuns(
    prefix: List<AssistantRun>,
    suffix: List<AssistantRun>,
): List<AssistantRun> {
    if (prefix.isEmpty()) return suffix
    if (suffix.isEmpty()) return prefix
    val out = ArrayList<AssistantRun>(prefix.size + suffix.size)
    out.addAll(prefix)
    val first = suffix.first()
    if (out.last().style == first.style) {
        out[out.lastIndex] = AssistantRun(out.last().text + first.text, first.style)
        for (i in 1 until suffix.size) out.add(suffix[i])
    } else {
        out.addAll(suffix)
    }
    return out
}

private val PlainInlineStyle = AssistantInlineStyle()

/**
 * Zero-CommonMark fast path for pure plain-text messages (one or more paragraphs separated by
 * blank lines with no Markdown syntax triggers, no leading/trailing ASCII spaces on any line,
 * no ordered-list openers, and no URLs). Returns `null` on any potential Markdown construct so
 * the full CommonMark parser handles it identically.
 */
internal fun tryParsePlainProseBlocks(source: String): List<AssistantRichBlock>? {
    val n = source.length
    if (n == 0) return emptyList()
    // Fast single-pass verification + paragraph range extraction.
    val blocks = mutableListOf<AssistantRichBlock>()
    var i = 0
    while (i < n && source[i] == '\n') i++
    if (i == n) return emptyList()

    while (i < n) {
        val paraStart = i
        var lineStart = i
        var paraEnd = i
        while (i < n) {
            val c = source[i]
            if (c == '\n') {
                if (i > lineStart && source[i - 1] == ' ') return null
                paraEnd = i
                i++
                if (i < n && source[i] == '\n') {
                    // Blank line closes paragraph.
                    while (i < n && source[i] == '\n') i++
                    break
                }
                lineStart = i
                continue
            }
            if (!isPlainProseChar(c)) return null
            if (i == lineStart) {
                if (c == ' ') return null
                if (c in '0'..'9' && looksLikeOrderedListStart(source, i, n)) return null
            }
            if (c == ':' && i + 2 < n && source[i + 1] == '/' && source[i + 2] == '/') return null
            i++
            paraEnd = i
        }
        if (paraEnd > paraStart) {
            if (source[paraEnd - 1] == ' ') return null
            val text = if (paraStart == 0 && paraEnd == n) source else source.substring(paraStart, paraEnd)
            blocks +=
                AssistantRichBlock(
                    lineStart = paraStart,
                    start = paraStart,
                    end = paraEnd,
                    runs = listOf(AssistantRun(text, PlainInlineStyle)),
                    plainSource = true,
                    hasLinks = false,
                )
        }
    }
    return blocks
}

private fun isPlainProseChar(c: Char): Boolean {
    if (c < ' ') return false
    return when (c) {
        '*', '_', '`', '[', ']', '<', '>', '#', '~', '\\', '&', '$', '|', '!', '=', '-', '+' -> false
        else -> true
    }
}

private fun looksLikeOrderedListStart(
    source: String,
    start: Int,
    length: Int,
): Boolean {
    var j = start
    var digits = 0
    while (j < length && source[j] in '0'..'9' && digits < 9) {
        j++
        digits++
    }
    if (digits == 0 || j >= length) return false
    val delim = source[j]
    if (delim != '.' && delim != ')') return false
    return j + 1 == length || source[j + 1] == ' ' || source[j + 1] == '\n' || source[j + 1] == '\t'
}

internal fun safeAssistantUrl(value: String): String? {
    if (value.isBlank() || value.any { it.isWhitespace() || it.isISOControl() }) return null
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    return value.takeIf {
        (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
            !uri.host.isNullOrEmpty() &&
            uri.rawUserInfo == null
    }
}

/**
 * Classifies a Markdown image target strictly without performing any network or DNS operations.
 * Only well-formed `https://` URLs with no userinfo and non-host-file paths are eligible for
 * user-initiated external browser opening; `http://`, `file://`, `content://`, `javascript:`,
 * arbitrary data URLs and `/api/files*` / `/api/fs*` paths are blocked. Base64 raster images render offline.
 */
internal fun classifyAssistantImage(
    alt: String,
    rawUrl: String,
): AssistantMarkdownImage {
    val trimmedAlt = alt.trim()
    val trimmedUrl = rawUrl.trim()
    inlineImageFormat(trimmedUrl)?.let {
        return AssistantMarkdownImage(trimmedAlt, trimmedUrl, null, null, blocked = false, inlineFormat = it)
    }
    if (trimmedUrl.isEmpty() || trimmedUrl.any { it.isWhitespace() || it.isISOControl() }) {
        return AssistantMarkdownImage(trimmedAlt, trimmedUrl, safeHttpsUrl = null, displayDomain = null, blocked = true)
    }
    val lower = trimmedUrl.lowercase()
    if (lower.startsWith("/api/files") ||
        lower.startsWith("/api/fs") ||
        lower.startsWith("api/files") ||
        lower.startsWith("api/fs") ||
        lower.startsWith("file:") ||
        lower.startsWith("data:") ||
        lower.startsWith("content:") ||
        lower.startsWith("javascript:") ||
        lower.startsWith("http:") ||
        trimmedUrl.startsWith("/") ||
        trimmedUrl.startsWith(".")
    ) {
        return AssistantMarkdownImage(trimmedAlt, trimmedUrl, safeHttpsUrl = null, displayDomain = null, blocked = true)
    }
    val uri = runCatching { URI(trimmedUrl) }.getOrNull()
    val host = uri?.host?.takeIf { it.isNotBlank() }
    val pathLower = uri?.rawPath.orEmpty().lowercase()
    val blockedPath =
        pathLower.startsWith("/api/files") ||
            pathLower.startsWith("/api/fs") ||
            "/api/files/" in pathLower ||
            "/api/fs/" in pathLower
    val isSafeHttps =
        uri != null &&
            uri.scheme.equals("https", ignoreCase = true) &&
            host != null &&
            uri.rawUserInfo == null &&
            !blockedPath
    return if (isSafeHttps) {
        AssistantMarkdownImage(
            alt = trimmedAlt,
            rawUrl = trimmedUrl,
            safeHttpsUrl = trimmedUrl,
            displayDomain = host.lowercase(),
            blocked = false,
        )
    } else {
        AssistantMarkdownImage(
            alt = trimmedAlt,
            rawUrl = trimmedUrl,
            safeHttpsUrl = null,
            displayDomain = null,
            blocked = true,
        )
    }
}

private fun startsWithLatexBlockDelimiter(
    source: String,
    start: Int,
    end: Int,
): Boolean {
    var i = start
    while (i < end && source[i].isWhitespace()) i++
    if (i + 1 >= end) return false
    val first = source[i]
    val second = source[i + 1]
    return (first == '$' && second == '$') || (first == '\\' && second == '[')
}

private fun mayContainExternalPreviewUrl(runs: List<AssistantRun>): Boolean {
    for (run in runs) {
        if (run.style.code) continue
        if (run.style.url != null || run.text.contains("https://", ignoreCase = true)) return true
    }
    return false
}

internal fun assistantRichBlocks(
    source: String,
    document: Node = assistantMarkdownParser.parse(source),
): List<AssistantRichBlock> {
    if (source.isBlank()) return emptyList()
    val blocks = mutableListOf<AssistantRichBlock>()

    fun leaf(
        node: Node,
        quoted: Boolean,
        listDepth: Int,
    ) {
        val first = node.sourceSpans.firstOrNull() ?: return
        val last = node.sourceSpans.last()
        val start = first.inputIndex
        val end = last.inputIndex + last.length
        val extractedImages = mutableListOf<AssistantMarkdownImage>()
        val runs =
            when (node) {
                is HtmlBlock -> listOf(AssistantRun(node.literal.trimEnd('\r', '\n')))
                is IndentedCodeBlock -> listOf(AssistantRun(node.literal.trimEnd('\r', '\n'), AssistantInlineStyle(code = true)))
                else -> inlineRuns(node, extractedImages)
            }
        val standaloneImageOnly = extractedImages.isNotEmpty() && isStandaloneImageNode(node)
        val mathBlock =
            if (node is Paragraph &&
                extractedImages.isEmpty() &&
                !quoted &&
                listDepth == 0 &&
                startsWithLatexBlockDelimiter(source, start, end)
            ) {
                parseStandaloneLatexBlock(source.substring(start, end))
            } else {
                null
            }
        val externalRefs =
            if (node is IndentedCodeBlock || node is HtmlBlock || !mayContainExternalPreviewUrl(runs)) {
                emptyList()
            } else {
                extractExternalPreviewRefs(runs)
            }
        var hasSpecialSyntax = extractedImages.isNotEmpty() || mathBlock != null || externalRefs.isNotEmpty()
        var hasLinks = false
        for (run in runs) {
            if (!hasLinks && (run.style.url != null || "://" in run.text)) hasLinks = true
            if (!hasSpecialSyntax &&
                (run.style.strikethrough || '$' in run.text || "\\(" in run.text || "~~" in run.text)
            ) {
                hasSpecialSyntax = true
            }
        }
        val simple =
            !hasSpecialSyntax &&
                runs.singleOrNull()?.let { run ->
                    run.style == PlainInlineStyle &&
                        run.text.length == end - start &&
                        source.regionMatches(start, run.text, 0, run.text.length)
                } == true
        blocks +=
            AssistantRichBlock(
                lineStart = start - first.columnIndex,
                start = start,
                end = end,
                runs = runs,
                plainSource = simple,
                heading = (node as? Heading)?.level ?: 0,
                quoted = quoted,
                listDepth = listDepth,
                divider = node is ThematicBreak,
                images = extractedImages,
                standaloneImageOnly = standaloneImageOnly,
                mathBlock = mathBlock,
                externalRefs = externalRefs,
                hasLinks = hasLinks,
            )
    }

    fun table(
        node: TableBlock,
        quoted: Boolean,
        listDepth: Int,
    ) {
        val first = node.sourceSpans.firstOrNull() ?: return
        val last = node.sourceSpans.last()
        val rows = mutableListOf<List<List<AssistantRun>>>()
        val ends = mutableListOf<Int>()
        val aligns = mutableListOf<Boolean>()
        var header: List<List<AssistantRun>> = emptyList()
        var section = node.firstChild
        while (section != null) {
            var row = section.firstChild
            while (row is TableRow) {
                val cells = mutableListOf<List<AssistantRun>>()
                var cell = row.firstChild
                while (cell is TableCell) {
                    cells += inlineRuns(cell)
                    if (header.isEmpty()) aligns += cell.alignment == TableCell.Alignment.RIGHT
                    cell = cell.next
                }
                val span = row.sourceSpans.lastOrNull()
                ends += if (span != null) span.inputIndex + span.length else last.inputIndex + last.length
                if (header.isEmpty()) header = cells else rows += cells
                row = row.next
            }
            section = section.next
        }
        if (header.isEmpty()) return
        blocks +=
            AssistantRichBlock(
                lineStart = first.inputIndex - first.columnIndex,
                start = first.inputIndex,
                end = last.inputIndex + last.length,
                runs = emptyList(),
                plainSource = false,
                quoted = quoted,
                listDepth = listDepth,
                table = AssistantTable(header, rows, aligns, ends),
                hasLinks = false,
            )
    }

    fun collect(
        parent: Node,
        quoted: Boolean,
        listDepth: Int,
        depth: Int,
    ) {
        var child = parent.firstChild
        while (child != null) {
            val node = child
            when {
                depth >= 48 -> leaf(node, quoted, listDepth)
                node is BlockQuote -> collect(node, true, listDepth, depth + 1)
                node is TableBlock -> table(node, quoted, listDepth)
                node is ListBlock -> {
                    var ordinal = (node as? OrderedList)?.markerStartNumber ?: 1
                    var item = node.firstChild
                    while (item != null) {
                        val before = blocks.size
                        val astTaskChecked = if (node is BulletList) readTaskListExtensionMarker(item) else null
                        collect(item, quoted, listDepth + 1, depth + 1)
                        if (before < blocks.size) {
                            val marker = if (node is BulletList) "•" else "${ordinal++}."
                            val firstBlock = blocks[before]
                            blocks[before] =
                                if (astTaskChecked != null) {
                                    firstBlock.copy(marker = marker, taskChecked = astTaskChecked, plainSource = false)
                                } else if (node is BulletList) {
                                    applyFallbackTaskCheckbox(firstBlock, marker)
                                } else {
                                    firstBlock.copy(marker = marker)
                                }
                        }
                        item = item.next
                    }
                }
                node is Paragraph || node is Heading || node is ThematicBreak || node is HtmlBlock || node is IndentedCodeBlock ->
                    leaf(node, quoted, listDepth)
            }
            child = node.next
        }
    }
    collect(document, false, 0, 0)
    return blocks
}

private fun isStandaloneImageNode(node: Node): Boolean {
    if (node !is Paragraph) return false
    var hasImage = false
    var child = node.firstChild
    while (child != null) {
        when (child) {
            is Image -> hasImage = true
            is SoftLineBreak, is HardLineBreak -> Unit
            is Text -> if (child.literal.isNotBlank()) return false
            else -> return false
        }
        child = child.next
    }
    return hasImage
}

private fun readTaskListExtensionMarker(listItem: Node): Boolean? {
    val first = listItem.firstChild ?: return null
    val markerNode =
        when {
            first is TaskListItemMarker -> first
            first is Paragraph && first.firstChild is TaskListItemMarker -> first.firstChild as TaskListItemMarker
            else -> null
        } ?: return null
    return markerNode.isChecked
}

private fun applyFallbackTaskCheckbox(
    block: AssistantRichBlock,
    marker: String,
): AssistantRichBlock {
    val firstRun = block.runs.firstOrNull() ?: return block.copy(marker = marker)
    if (firstRun.style.code || firstRun.style.url != null) return block.copy(marker = marker)
    val text = firstRun.text
    val checked =
        when {
            text.startsWith("[ ] ") -> false
            text.startsWith("[x] ") || text.startsWith("[X] ") -> true
            else -> return block.copy(marker = marker)
        }
    val remainder = text.substring(4)
    val updatedRuns =
        if (remainder.isEmpty()) {
            block.runs.drop(1)
        } else {
            listOf(firstRun.copy(text = remainder)) + block.runs.drop(1)
        }
    return block.copy(
        marker = marker,
        runs = updatedRuns,
        taskChecked = checked,
        plainSource = false,
    )
}

private fun extractNodePlainText(root: Node): String =
    buildString {
        val stack = ArrayDeque<Node>()
        root.firstChild?.let(stack::addLast)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            current.next?.let(stack::addLast)
            when (current) {
                is Text -> append(current.literal)
                is Code -> append(current.literal)
                is SoftLineBreak, is HardLineBreak -> append(' ')
                else -> current.firstChild?.let(stack::addLast)
            }
        }
    }

private fun appendCoalescedRun(
    out: MutableList<AssistantRun>,
    text: String,
    style: AssistantInlineStyle,
) {
    if (text.isEmpty()) return
    val prev = out.lastOrNull()
    if (prev != null && prev.style == style) {
        out[out.lastIndex] = AssistantRun(prev.text + text, style)
    } else {
        out.add(AssistantRun(text, style))
    }
}

private fun inlineRunsForNode(node: Node): List<AssistantRun> {
    val style =
        when (node) {
            is StrongEmphasis -> PlainInlineStyle.copy(strong = true)
            is Emphasis -> PlainInlineStyle.copy(emphasis = true)
            is Code -> PlainInlineStyle.copy(code = true)
            is Link -> PlainInlineStyle.copy(url = safeAssistantUrl(node.destination))
            is Strikethrough -> PlainInlineStyle.copy(strikethrough = true)
            else -> PlainInlineStyle
        }
    val literal =
        when (node) {
            is Text -> node.literal
            is Code -> node.literal
            is HtmlInline -> node.literal
            is HardLineBreak, is SoftLineBreak -> "\n"
            else -> null
        }
    if (literal != null) return listOf(AssistantRun(literal, style))
    val out = mutableListOf<AssistantRun>()
    val pending = ArrayDeque<Pair<Node, AssistantInlineStyle>>()
    node.firstChild?.let { pending.addLast(it to style) }
    collectInlineRuns(pending, out, images = null)
    return out
}

internal fun inlineRuns(
    root: Node,
    images: MutableList<AssistantMarkdownImage>? = null,
): List<AssistantRun> {
    val out = mutableListOf<AssistantRun>()
    val pending = ArrayDeque<Pair<Node, AssistantInlineStyle>>()
    root.firstChild?.let { pending.addLast(it to PlainInlineStyle) }
    collectInlineRuns(pending, out, images)
    return out
}

private fun collectInlineRuns(
    pending: ArrayDeque<Pair<Node, AssistantInlineStyle>>,
    out: MutableList<AssistantRun>,
    images: MutableList<AssistantMarkdownImage>?,
) {
    while (pending.isNotEmpty()) {
        val (node, inherited) = pending.removeLast()
        node.next?.let { pending.addLast(it to inherited) }
        if (node is TaskListItemMarker) {
            continue
        }
        if (node is Image && images != null) {
            images += classifyAssistantImage(extractNodePlainText(node), node.destination.orEmpty())
        }
        val style =
            when (node) {
                is StrongEmphasis -> inherited.copy(strong = true)
                is Emphasis -> inherited.copy(emphasis = true)
                is Code -> inherited.copy(code = true)
                is Link -> inherited.copy(url = safeAssistantUrl(node.destination))
                is Strikethrough -> inherited.copy(strikethrough = true)
                else -> inherited
            }
        val literal =
            when (node) {
                is Text -> node.literal
                is Code -> node.literal
                is HtmlInline -> node.literal
                is HardLineBreak, is SoftLineBreak -> "\n"
                else -> null
            }
        if (literal == null) {
            node.firstChild?.let { pending.addLast(it to style) }
        } else if (node is Text && !style.code && !style.strikethrough && "~~" in literal) {
            for (split in splitFallbackStrikethrough(literal, style)) {
                appendCoalescedRun(out, split.text, split.style)
            }
        } else {
            appendCoalescedRun(out, literal, style)
        }
    }
}

/**
 * Lightweight GFM strikethrough (`~~text~~`) fallback when the optional CommonMark strikethrough
 * extension is not yet registered. Never interprets inside inline code spans.
 */
private fun splitFallbackStrikethrough(
    text: String,
    baseStyle: AssistantInlineStyle,
): List<AssistantRun> {
    val out = mutableListOf<AssistantRun>()
    var i = 0
    val n = text.length
    val plain = StringBuilder()

    fun flushPlain() {
        if (plain.isNotEmpty()) {
            out += AssistantRun(plain.toString(), baseStyle)
            plain.setLength(0)
        }
    }

    while (i < n) {
        if (i + 1 < n && text[i] == '~' && text[i + 1] == '~') {
            val close = text.indexOf("~~", i + 2)
            if (close > i + 2) {
                val inner = text.substring(i + 2, close)
                if (inner.isNotBlank() && !inner.first().isWhitespace() && !inner.last().isWhitespace()) {
                    flushPlain()
                    out += AssistantRun(inner, baseStyle.copy(strikethrough = true))
                    i = close + 2
                    continue
                }
            }
        }
        plain.append(text[i])
        i++
    }
    flushPlain()
    return out
}
