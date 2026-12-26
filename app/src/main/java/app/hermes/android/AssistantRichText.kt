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
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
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
            else -> revealProse(source.substring(lineStart, visible), isContinuation(source))
        }

    fun isContinuation(source: String): Boolean = lineStart > 0 && source[lineStart - 1] != '\n' && source[lineStart - 1] != '\r'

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

// A closing display and the rest of its line share a Markdown paragraph. Give a partial
// tail the same inline context so a literal "- ", "# " or indentation cannot open a block.
internal fun revealProse(
    fragment: String,
    continuation: Boolean,
    cache: IncrementalProseRuns? = null,
): List<AssistantRun> {
    val input = if (continuation) "x$fragment" else fragment
    val runs = cache?.runsFor(input) ?: visibleProseRuns(input)
    if (!continuation || runs.isEmpty()) return runs
    val head = runs.first()
    return if (head.text.length == 1) runs.drop(1) else listOf(head.copy(text = head.text.drop(1))) + runs.drop(1)
}

/** The full block already owns its previews and images. A partial paragraph only needs its inline runs. */
internal fun visibleProseRuns(fragment: String): List<AssistantRun> {
    if (fragment.isBlank()) return emptyList()
    val masked = maskInlineMathForMarkdown(fragment)
    val tree = masked?.document ?: assistantMarkdownParser.parse(fragment)
    val only = tree.firstChild
    if ((only is Paragraph || only is Heading) && only.next == null && only.sourceSpans.isNotEmpty()) {
        val cursor = masked?.let(::MaskedMathCursor)
        return inlineRuns(only, mathCursor = cursor)
    }
    return assistantRichBlocks(fragment, if (masked == null) tree else null).flatMap { it.runs }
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
                val tailMasked = maskInlineMathForMarkdown(tail)
                val tailTree =
                    if (tailMasked != null) {
                        tailMasked.document
                    } else {
                        parseTailForCheckpoints(tail)
                    }
                val only = tailTree.firstChild
                if ((only is Paragraph || only is Heading) && only.next == null && only.sourceSpans.isNotEmpty()) {
                    val tailRuns = inlineRuns(only, mathCursor = tailMasked?.let(::MaskedMathCursor))
                    val merged = mergeRuns(sealedRuns, tailRuns)
                    sealedTailParses++
                    totalParsedChars += tail.length
                    lastFragment = fragment
                    lastRuns = merged
                    canFastAppend =
                        tailMasked?.hasDisplay != true &&
                        only is Paragraph &&
                        merged.lastOrNull()?.style == PlainInlineStyle &&
                        isSafeTailChar(fragment.last())
                    if (tailMasked == null && only is Paragraph) {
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
        val masked = maskInlineMathForMarkdown(fragment)
        val useInlineSpans =
            masked != null || (fragment.length >= INLINE_CHECKPOINT_MIN_LENGTH && isEligibleForInlineSeal(fragment))
        val tree = masked?.document ?: (if (useInlineSpans) assistantInlineSpanParser else assistantMarkdownParser).parse(fragment)
        val only = tree.firstChild
        val runs =
            if ((only is Paragraph || only is Heading) && only.next == null && only.sourceSpans.isNotEmpty()) {
                inlineRuns(only, mathCursor = masked?.let(::MaskedMathCursor))
            } else {
                assistantRichBlocks(fragment, if (masked == null) tree else null).flatMap { it.runs }
            }
        lastFragment = fragment
        lastRuns = runs
        canFastAppend =
            masked?.hasDisplay != true &&
            (only is Paragraph || only is Heading) &&
            only.next == null &&
            only.sourceSpans.isNotEmpty() &&
            runs.lastOrNull()?.style == PlainInlineStyle &&
            isSafeTailChar(fragment.last())
        sealedEnd = 0
        sealedRuns = emptyList()
        if (masked == null && useInlineSpans && only is Paragraph && only.next == null && only.sourceSpans.isNotEmpty()) {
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
        if (c == '\n' && startsWithLatexBlockDelimiter(fragment, i + 1, fragment.length)) return false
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
    (c in 'A'..'Z') ||
        (c in 'a'..'z') ||
        (c.code >= 0x80 && c !in '\uE000'..'\uF8FF' && !c.isWhitespace() && c != '\uFFFD' && !c.isLowSurrogate())

internal fun isSafeTailChar(c: Char): Boolean =
    (c in 'A'..'Z') ||
        (c in 'a'..'z') ||
        (c in '0'..'9') ||
        c == ',' ||
        c == '?' ||
        (c.code >= 0x80 && c !in '\uE000'..'\uF8FF' && !c.isWhitespace() && c != '\uFFFD' && !c.isHighSurrogate())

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

// CommonMark may decode a numeric reference into the same character as a private marker.
// Select three characters absent from both representations, without changing user text.
private val maskEntity = Regex("&#(?:[xX]([0-9a-fA-F]{1,6})|([0-9]{1,7}));")

private fun mathMaskBase(source: String): Char? {
    val first = 0xE000
    if ("&#" !in source && source.none { it.code in first..first + 2 }) return first.toChar()
    val used = java.util.BitSet()

    fun record(code: Int) {
        if (code in first..0xF8FF || code in 0x3400..0x4DBF) used.set(code)
    }
    for (c in source) record(c.code)
    for (match in maskEntity.findAll(source)) {
        val hex = match.groups[1]?.value
        record(hex?.toInt(16) ?: match.groupValues[2].toInt())
    }
    // Even a document enumerating every private-use glyph can contain math. If needed,
    // use three absent, non-syntax BMP letters instead. Never overwrite actual user text.
    for (range in listOf(first..0xF8FD, 0x3400..0x4DBD)) {
        for (offset in range) {
            if (!used[offset] && !used[offset + 1] && !used[offset + 2]) return offset.toChar()
        }
    }
    return null
}

internal data class MaskedMathSpan(
    val start: Int,
    val end: Int,
    val raw: String,
)

internal class MaskedInlineMath(
    val text: String,
    val spans: List<MaskedMathSpan>,
    val hasDisplay: Boolean,
    val source: String,
    val marker: Char,
) {
    val document by lazy(LazyThreadSafetyMode.NONE) { assistantInlineSpanParser.parse(text) }
}

internal class MaskedMathCursor(
    private val masked: MaskedInlineMath,
) {
    private var index = 0

    fun htmlLiteral(node: HtmlInline): String {
        val spans = node.sourceSpans
        if (spans.size < 2) return node.literal
        val first = spans.first().inputIndex
        val end = spans.last().let { it.inputIndex + it.length }
        // A source span excludes indentation after a soft break. Preserve that indentation
        // without inserting container syntax such as the > of a block quote.
        for (part in 1 until spans.size) {
            val previous = spans[part - 1]
            for (p in previous.inputIndex + previous.length until spans[part].inputIndex) {
                if (!masked.source[p].isWhitespace()) return node.literal
            }
        }
        return masked.source.substring(first, end)
    }

    fun advancePast(offset: Int) {
        while (index < masked.spans.size && masked.spans[index].end <= offset) {
            index++
        }
    }

    fun unmask(
        text: String,
        textOffset: Int = -1,
    ): String {
        if (masked.spans.isEmpty() || masked.marker !in text) return text
        if (textOffset >= 0) advancePast(textOffset)
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] == masked.marker) {
                var end = i + 1
                while (end < text.length && text[end] == masked.marker + 1) end++
                val complete = end < text.length && text[end] == masked.marker + 2
                if (complete || end == i + 1) {
                    // A one-character line inside a display uses a single marker.
                    if (!complete) end = i
                    val mLen = end - i + 1
                    // Input offsets before a marker may shrink when entities are decoded.
                    // Walk the original spans in document order rather than indexing decoded text.
                    while (index < masked.spans.size && masked.spans[index].raw.length != mLen) index++
                    val replacement = masked.spans.getOrNull(index)?.raw
                    if (replacement != null) index++
                    if (replacement != null) {
                        out.append(replacement)
                    } else {
                        out.append(text, i, end + 1)
                    }
                    i = end + 1
                    continue
                }
            }
            out.append(text[i])
            i++
        }
        return out.toString()
    }
}

internal fun unmaskInlineMathRuns(
    runs: List<AssistantRun>,
    masked: MaskedInlineMath,
): List<AssistantRun> {
    val cursor = MaskedMathCursor(masked)
    return runs.map { run ->
        if (!run.style.code && masked.marker in run.text) {
            run.copy(text = cursor.unmask(run.text))
        } else {
            run
        }
    }
}

/**
 * Ask CommonMark which characters belong to literal or structural syntax before we mask any math.
 * The source spans use UTF-16 offsets. A second parse of same-length placeholders can therefore
 * use the original offsets even across entities, non-BMP letters and nested containers.
 */
private class MarkdownMathRegions(
    source: String,
    blocks: Node?,
    inlineTree: Node? = null,
) {
    private val marks = ByteArray(source.length)

    private val containerLimits = mutableMapOf<Int, Int>()
    private var barrier = -1

    // Reuse the original tree if no confirmed pair needs masking.
    val original =
        inlineTree
            ?: if ("$$" in source || "\\[" in source || "\\begin{" in source || source.any { it == '<' || it == '`' || it == ']' }) {
                assistantInlineSpanParser.parse(source)
            } else {
                blocks ?: assistantMarkdownParser.parse(source)
            }

    init {
        val pending = ArrayDeque<Node>()
        // Two TeX opening quotation marks in separate expressions otherwise form one
        // Markdown Code node, hiding both end delimiters and any real code in between.
        val quotes = if (inlineTree == null) neutralizeTexQuotes(source) else source
        pending.addLast(if (quotes === source) original else assistantInlineSpanParser.parse(quotes))
        while (pending.isNotEmpty()) {
            val node = pending.removeLast()
            val spans = node.sourceSpans
            if (spans.isNotEmpty()) {
                val first = spans.first().inputIndex
                val end = spans.last().let { it.inputIndex + it.length }
                when (node) {
                    is Heading, is ThematicBreak, is TableBlock, is BlockQuote, is OrderedList -> marks[first] = BLOCK
                    is BulletList -> if (!signedMathContinuations(node, source)) marks[first] = BLOCK
                    is HtmlInline, is Code -> {
                        // A complete formula may contain <T> or TeX quotes. A delimiter inside
                        // real Markdown syntax can never start or end such a formula.
                        val soft = node is HtmlInline || source.startsWith("``", first)
                        marks.fill(if (soft) CONTAINED else LITERAL, first, end)
                        continue
                    }
                    is FencedCodeBlock, is IndentedCodeBlock, is HtmlBlock,
                    is Image, is LinkReferenceDefinition,
                    -> {
                        marks.fill(LITERAL, first, end)
                        continue
                    }
                    is Link -> {
                        // An autolink, shortcut or collapsed reference reuses its visible label as
                        // the destination or lookup key. Only explicit links have a separate label.
                        val labelEnd =
                            node.lastChild
                                ?.sourceSpans
                                ?.lastOrNull()
                                ?.let { it.inputIndex + it.length }
                        if (source[first] != '[' ||
                            labelEnd == null ||
                            labelEnd + 1 >= end ||
                            source.startsWith("][]", labelEnd)
                        ) {
                            val reference = source[first] == '[' && labelEnd != null
                            marks.fill(if (reference) CONTAINED else LITERAL, first, end)
                            continue
                        }
                        // In TeX f[x](t) is a subexpression, not an actionable URL.
                        val kind = if (safeAssistantUrl(node.destination) == null) CONTAINED else LITERAL
                        marks[first] = kind
                        marks.fill(kind, labelEnd, end)
                    }
                    is Paragraph -> {
                        val parentEnd =
                            node.parent
                                ?.sourceSpans
                                ?.lastOrNull()
                                ?.let { it.inputIndex + it.length }
                        for (span in spans) {
                            // A paragraph inside a quote or list starts *after* its container prefix.
                            if (span.length == 0) continue
                            marks[span.inputIndex] = PARAGRAPH
                            if (parentEnd != null &&
                                startsWithLatexBlockDelimiter(source, span.inputIndex, span.inputIndex + span.length)
                            ) {
                                containerLimits[span.inputIndex] = parentEnd
                            }
                        }
                    }
                }
            }
            var child = node.lastChild
            while (child != null) {
                pending.addLast(child)
                child = child.previous
            }
        }
    }

    fun containerEnd(start: Int): Int = containerLimits[start] ?: marks.size

    fun protectedAt(offset: Int): Boolean = marks[offset] == LITERAL || marks[offset] == CONTAINED

    // Calls are in source order. Never scan an unmatched suffix once per opening token.
    fun canEnclose(
        start: Int,
        close: Int,
        end: Int,
    ): Boolean {
        if (protectedAt(start) || protectedAt(close) || protectedAt(end - 1)) return false
        if (barrier <= start) {
            barrier = start + 1
            while (barrier < marks.size && marks[barrier] != LITERAL && marks[barrier] != BLOCK) barrier++
        }
        return end <= barrier
    }

    fun confirmed(
        start: Int,
        end: Int,
    ) {
        marks.fill(MATH, start, end)
    }

    fun beginDisplay(start: Int) {
        marks[start] = DISPLAY
    }

    fun beginsDisplay(start: Int): Boolean = marks[start] == DISPLAY

    fun reject(span: MaskedMathSpan) {
        marks.fill(LITERAL, span.start, span.end)
    }

    fun containsLiteral(
        start: Int,
        end: Int,
    ): Boolean {
        for (i in start until end) if (protectedAt(i)) return true
        return false
    }

    fun paragraphStart(
        start: Int,
        end: Int,
    ): Int {
        for (i in start until end) if (marks[i] == PARAGRAPH) return i
        return -1
    }

    private companion object {
        const val LITERAL: Byte = 1
        const val PARAGRAPH: Byte = 2
        const val CONTAINED: Byte = 3
        const val MATH: Byte = 4
        const val BLOCK: Byte = 5
        const val DISPLAY: Byte = 6
    }
}

// CommonMark parses "+ y" and "- x^2" as lists before math spans are known. Only allow
// that ambiguity if *every* sibling begins with a signed operand, not prose or an empty row.
private fun signedMathContinuations(
    list: BulletList,
    source: String,
): Boolean {
    var item = list.firstChild ?: return false
    while (true) {
        val line = item.sourceSpans.firstOrNull() ?: return false
        val end = line.inputIndex + line.length
        var marker = line.inputIndex
        while (marker < end && source[marker].isWhitespace()) marker++
        if (marker >= end || source[marker] !in "+-") return false
        if (!isMathOperand(source, marker + 1, end)) return false
        item = item.next ?: return true
    }
}

private val mathFunctions = setOf("sin", "cos", "tan", "log", "exp", "lim", "max", "min", "det", "abs", "mod", "sqrt")

private fun isMathOperand(
    source: String,
    start: Int,
    end: Int,
): Boolean {
    var sawValue = false
    var i = start
    while (i < end) {
        val cp = source.codePointAt(i)
        when {
            Character.isLetter(cp) -> {
                // Count mathematical letters, not UTF-16 units. Short products such as
                // BC and 𝑥𝑦 are common. Prefer preserving list text on ambiguous words.
                val word = i
                var letters = 0
                while (i < end && Character.isLetter(source.codePointAt(i))) {
                    val letter = source.codePointAt(i)
                    if (Character.isIdeographic(letter)) return false
                    i += Character.charCount(letter)
                    letters++
                }
                if (letters > 2 && source.substring(word, i) !in mathFunctions) return false
                if (letters == 2 && word > start && source[word - 1].isDigit() && source.substring(word, i) in ordinalSuffixes) return false
                sawValue = true
                continue
            }
            Character.isDigit(cp) -> sawValue = true
            source[i] == '\\' -> return i + 1 < end && source[i + 1].isLetter() && !source.startsWith("\\begin{", i)
            source[i] == '*' && source.getOrNull(i + 1) == '*' -> return false
            !Character.isWhitespace(
                cp,
            ) &&
                source[i] !in "+-*/^_=(){}[]:,." &&
                Character.getType(cp) != Character.MATH_SYMBOL.toInt() -> return false
        }
        i += Character.charCount(cp)
    }
    return sawValue
}

private val ordinalSuffixes = setOf("st", "nd", "rd", "th")

private val texQuotePair = Regex("(?<!`)``(?=[^`\\r\\n]*'')")

private fun neutralizeTexQuotes(source: String): String {
    if ("``" !in source || "''" !in source) return source
    var output: CharArray? = null
    var scanned = 0
    var braces = 0
    var dollar = false
    var display = false
    var bracket = false
    var paren = false
    var blank = true
    for (match in texQuotePair.findAll(source)) {
        val start = match.range.first
        while (scanned < start) {
            val ch = source[scanned++]
            if (ch == '\n' || ch == '\r') {
                if (ch == '\r' && source.getOrNull(scanned) == '\n') scanned++
                if (blank) {
                    braces = 0
                    display = false
                    bracket = false
                    paren = false
                }
                dollar = false
                blank = true
                continue
            }
            if (ch.isWhitespace()) continue
            blank = false
            when (ch) {
                '{' -> braces++
                '}' -> if (braces > 0) braces--
                '$' ->
                    if (source[scanned] == '$') {
                        display = !display
                        scanned++
                    } else if (dollar || !source[scanned].isWhitespace()) {
                        dollar = !dollar
                    }
                '\\' -> {
                    when (source[scanned]) {
                        '[' -> bracket = true
                        ']' -> bracket = false
                        '(' -> paren = true
                        ')' -> paren = false
                    }
                    if (source[scanned] !in lineBreaksForMath) scanned++
                }
            }
        }
        if (braces == 0 && !dollar && !display && !bracket && !paren) continue
        val chars = output ?: source.toCharArray().also { output = it }
        chars.fill('q', start, start + 2)
    }
    return output?.concatToString() ?: source
}

private fun displayCloser(text: String): String? =
    when {
        text.startsWith("$$") -> "$$"
        text.startsWith("\\[") -> "\\]"
        else -> matchingStandaloneEnvName(text)?.let { "\\end{$it}" }
    }

private fun overlapsInlineMath(
    source: String,
    regions: MarkdownMathRegions,
    close: Int,
    end: Int,
    closer: String,
): Boolean {
    val first = source.lastIndexOfAny(lineBreaksForMath, close - 1) + 1
    var i = first
    val environment = if (closer.startsWith("\\end{")) "\\begin" + closer.removePrefix("\\end") else null
    var bracket = false
    var paren = false
    var dollar = false
    while (i < close) {
        if (regions.protectedAt(i)) {
            i++
            continue
        }
        when (source[i]) {
            '\\' -> {
                if (environment != null && source.startsWith(environment, i)) return true
                when (source[i + 1]) {
                    '[' -> bracket = true
                    ']' -> bracket = false
                    '(' -> paren = true
                    ')' -> paren = false
                }
                i += 2
            }
            '$' -> {
                if (source[i + 1] == '$') {
                    i += 2
                } else {
                    if (dollar || !source[i + 1].isWhitespace()) dollar = !dollar
                    i++
                }
            }
            else -> i++
        }
    }
    if (bracket || paren || dollar) return true
    if (closer != "$$" || end >= source.length) return false
    val spaced = source[end].isWhitespace()
    // An attached closing pair can be followed by a separate inline expression.
    if (spaced && close > first && !source[close - 1].isWhitespace() && !regions.protectedAt(close - 1)) return false
    i = end
    while (i < source.lastIndex && source[i] != '\r' && source[i] != '\n') {
        if (source.startsWith("$$", i) && i > end && !regions.protectedAt(i)) {
            if (!spaced) return true
            if (source.substring(end, i).isBlank()) return false
            // In "$$ then $$y$$" the attached y starts its own pair. In
            // "foo $$ y $$" and "$$ a $$ then", both spaced delimiters belong together.
            var rest = i + 2
            if (rest < source.length && !source[rest].isWhitespace()) {
                while (rest < source.lastIndex && source[rest] !in lineBreaksForMath) {
                    if (source.startsWith("$$", rest) && !regions.protectedAt(rest)) return false
                    rest++
                }
            }
            return true
        }
        i += if (source[i] == '\\' && source[i + 1] !in lineBreaksForMath) 2 else 1
    }
    return false
}

private fun mayHaveMultilineHtmlTag(source: String): Boolean {
    var index = source.indexOf('<')
    if (index < 0 || source.indexOfAny(lineBreaksForMath, index) < 0) return false
    while (index in 0 until source.lastIndex) {
        val next = source[index + 1]
        if (next in "!?/" || next in 'a'..'z' || next in 'A'..'Z') {
            val comment = source.startsWith("<!--", index)
            var quote: Char? = null
            var multiline = false
            index++
            while (index < source.length) {
                val ch = source[index]
                when {
                    ch == '\n' || ch == '\r' -> multiline = true
                    comment -> {
                        if (source.startsWith("-->", index)) {
                            if (multiline) return true
                            break
                        }
                    }
                    quote != null -> if (ch == quote) quote = null
                    ch == '"' || ch == '\'' -> quote = ch
                    ch == '<' -> {
                        index--
                        break
                    }
                    ch == '>' -> {
                        if (multiline) return true
                        break
                    }
                }
                index++
            }
        }
        index = source.indexOf('<', index + 1)
    }
    return false
}

private fun needsMathScan(source: String): Boolean = '$' in source || "\\(" in source || "\\[" in source || "\\begin{" in source

/**
 * Replace only confirmed pairs, keeping UTF-16 offsets and original line endings. An
 * unfinished display has no authority over Markdown blocks below its own paragraph.
 */
internal fun maskInlineMathForMarkdown(source: String): MaskedInlineMath? = maskInlineMathForMarkdown(source, null)

private fun maskInlineMathForMarkdown(
    source: String,
    knownRegions: MarkdownMathRegions?,
): MaskedInlineMath? {
    fun htmlContext(): MaskedInlineMath? =
        if (mayHaveMultilineHtmlTag(source)) {
            // Multiline HTML needs source spans even if no formulas are present.
            MaskedInlineMath(source, emptyList(), false, source, '\uE000')
        } else {
            null
        }

    if (knownRegions == null && !needsMathScan(source)) return htmlContext()
    val marker = mathMaskBase(source) ?: return htmlContext()
    val regions = knownRegions ?: MarkdownMathRegions(source, null)
    val spans = mutableListOf<MaskedMathSpan>()
    val delimiters = LatexDelimiters(source)
    var hasDisplay = false
    var displayEnd = -1
    var containerWidth = 0
    var quoteDepth = 0
    var blank = -1
    val overlapChecks = mutableMapOf<String, Pair<Int, Boolean>>()
    var buffer: CharArray? = null

    fun mask(
        from: Int,
        to: Int,
    ) {
        if (from >= to) return
        spans += MaskedMathSpan(from, to, source.substring(from, to))
        regions.confirmed(from, to)
        val output = buffer ?: source.toCharArray().also { buffer = it }
        output[from] = marker
        if (to - from >= 2) {
            output.fill(marker + 1, from + 1, to - 1)
            output[to - 1] = marker + 2
        }
    }

    fun closedDisplayEnd(
        start: Int,
        newline: Int,
    ): Int {
        var content = start
        while (content < newline && (source[content] == ' ' || source[content] == '\t')) content++
        val text = source.substring(content, newline).trimEnd()
        val closer = displayCloser(text) ?: return -1
        val openerLength = if (closer.startsWith("\\end{")) text.indexOf('}') + 1 else 2
        val close = delimiters.next(content + openerLength, closer)
        if (close < 0) return -1
        val end = close + closer.length
        if (end > regions.containerEnd(start) || !regions.canEnclose(start, close, end)) return -1
        if (close < newline) return if (end == content + text.length) end else -1
        if (blank < start) blank = blankLineForMath.find(source, start)?.range?.first ?: source.length
        if (close >= blank) return -1
        // A later inline pair owns its whole range, even after a list or quote prefix.
        // Many unmatched openers can query the same closing position.
        val previous = overlapChecks[closer]
        val overlaps =
            if (previous?.first == close) {
                previous.second
            } else {
                overlapsInlineMath(source, regions, close, end, closer).also {
                    overlapChecks[closer] = close to it
                }
            }
        if (overlaps) return -1
        return end
    }

    var lineStart = 0
    while (lineStart < source.length) {
        val newline = source.indexOfAny(lineBreaksForMath, lineStart).let { if (it < 0) source.length else it }
        var i = lineStart
        lineStart = if (source.startsWith("\r\n", newline)) newline + 2 else newline + 1
        if (i < displayEnd) {
            val first = i
            var quotes = 0
            // Each quote line can have its own indentation. Count the quote markers
            // first, then skip only the remaining list/indent prefix.
            // CommonMark already resolved list indentation and the up-to-three-space
            // quote prefix. A greater-than operator on a lazy continuation is literal.
            val prefixEnd =
                if (quoteDepth == 0) first else regions.paragraphStart(first, newline).let { if (it < 0) newline else it }
            while (quotes < quoteDepth && i < prefixEnd) {
                while (i < prefixEnd && (source[i] == ' ' || source[i] == '\t')) i++
                if (i >= prefixEnd || source[i] != '>') break
                i++
                quotes++
                if (i < newline && (source[i] == ' ' || source[i] == '\t')) i++
            }
            while (i < newline && i - first < containerWidth && (source[i] == ' ' || source[i] == '\t')) i++
            val end = minOf(displayEnd, newline)
            mask(i, end)
            i = end
        } else {
            val start = regions.paragraphStart(i, newline)
            if (start >= 0) {
                displayEnd = closedDisplayEnd(start, newline)
                if (displayEnd > start) {
                    hasDisplay = true
                    containerWidth = start - i
                    quoteDepth = source.substring(i, start).count { it == '>' }
                    mask(start, minOf(displayEnd, newline))
                    regions.beginDisplay(start)
                    continue
                }
            }
        }

        while (i < newline) {
            if (regions.protectedAt(i)) {
                i++
                continue
            }
            val c = source[i]
            val next = source.getOrNull(i + 1)
            if (c == '\\') {
                val pairs = latexEscapePairs(source, i)
                if (pairs > 0) {
                    val end = i + pairs * 2
                    if (hasLatexPunctuation(source, end) && !regions.protectedAt(end)) mask(i, end)
                    i = end
                    continue
                }
                if (next == '$' && !regions.protectedAt(i + 1)) {
                    mask(i, i + 2)
                    i += 2
                    continue
                }
            }
            val pair =
                when {
                    c == '\\' && next == '(' -> "\\)"
                    c == '\\' && next == '[' -> "\\]"
                    c == '$' && next == '$' -> "$$"
                    else -> null
                }
            if (pair != null) {
                val close = delimiters.onLine(i + 2, pair)
                if (close > i + 2 &&
                    regions.canEnclose(i, close, close + 2) &&
                    source.substring(i + 2, close).isNotBlank()
                ) {
                    mask(i, close + 2)
                    i = close + 2
                } else {
                    i += 2
                }
                continue
            }
            if (c == '$') {
                val close = findClosingInlineDollar(source, i)
                if (close > i + 1 &&
                    close < newline &&
                    regions.canEnclose(i, close, close + 1) &&
                    isLikelyMathNotCurrency(source.substring(i + 1, close))
                ) {
                    mask(i, close + 1)
                    i = close + 1
                    continue
                }
            }
            i++
        }
    }
    val output = buffer ?: return htmlContext()
    val candidate = MaskedInlineMath(output.concatToString(), spans, hasDisplay, source, marker)
    if (']' !in source && '<' !in source && '`' !in source) return candidate
    // Hiding spaces in a malformed URL could turn it into a working Markdown link or
    // reference. Keep new literal regions exactly as written. Reuse the checked parse.
    val rendered = MarkdownMathRegions(candidate.text, null, candidate.document)
    var rejected = false
    for (span in spans) {
        if (rendered.protectedAt(span.start) || rendered.protectedAt(span.end - 1)) {
            span.raw.toCharArray(output, span.start)
            regions.reject(span)
            rejected = true
        }
    }
    if (!rejected) return candidate
    val retained = spans.filterNot { regions.protectedAt(it.start) }
    if (retained.isEmpty()) return htmlContext()
    return MaskedInlineMath(output.concatToString(), retained, retained.any { regions.beginsDisplay(it.start) }, source, marker)
}

private val blankLineForMath = Regex("(?:\\r\\n|\\r(?!\\n)|\\n)[ \\t>]*(?:\\r|\\n)")
private val lineBreaksForMath = charArrayOf('\r', '\n')

private fun startsWithLatexBlockDelimiter(
    source: String,
    start: Int,
    end: Int,
): Boolean {
    var i = start
    while (i < end && (source[i] == ' ' || source[i] == '\t')) i++
    if (i + 1 >= end) return false
    return source.startsWith("$$", i) || source.startsWith("\\[", i) || (i + 7 <= end && source.startsWith("\\begin{", i))
}

private data class ParagraphLineSpan(
    val start: Int,
    val end: Int,
    val lineStart: Int,
    val text: String,
)

private data class DisplayMathSegment(
    val isMath: Boolean,
    val start: Int,
    val end: Int,
    val lineStart: Int,
    val text: String,
)

private fun splitLinesWithDisplayMath(
    lines: List<ParagraphLineSpan>,
    regions: MarkdownMathRegions?,
): List<DisplayMathSegment>? {
    if (lines.isEmpty()) return null
    val segments = mutableListOf<DisplayMathSegment>()
    var proseStartIdx = -1
    var foundMath = false
    var i = 0

    fun flushProse(untilIdx: Int) {
        if (proseStartIdx in 0 until untilIdx) {
            val first = lines[proseStartIdx]
            val last = lines[untilIdx - 1]
            val joined = lines.subList(proseStartIdx, untilIdx).joinToString("\n") { it.text }
            val tail = segments.lastOrNull()
            if (tail != null && !tail.isMath) {
                // Words on the closing line and subsequent soft-wrapped lines share one paragraph.
                segments[segments.lastIndex] = tail.copy(end = last.end, text = tail.text + "\n" + joined)
            } else {
                segments += DisplayMathSegment(isMath = false, first.start, last.end, first.lineStart, joined)
            }
        }
        proseStartIdx = -1
    }

    while (i < lines.size) {
        val line = lines[i]
        val trimmed = line.text.trim()
        val opener = displayCloser(trimmed)
        val firstClose = if (opener == null) -1 else latexCloseOffset(trimmed, 2, opener)
        val validDisplayOpener =
            opener != null &&
                (firstClose < 0 || firstClose == trimmed.length - opener.length) &&
                regions?.containsLiteral(line.start, line.end) != true
        if (validDisplayOpener) {
            val singleLineClosed = firstClose >= 0
            val startIdx = i
            var endIdx = if (singleLineClosed) i else lines.lastIndex
            var trailingStart = -1
            var trailingEnd = -1
            var closeTextEnd = -1
            if (!singleLineClosed) {
                var j = i + 1
                while (j < lines.size) {
                    val candidateText = lines[j].text
                    val closePos = latexCloseOffset(candidateText, 0, opener)
                    val limit = if (closePos < 0) lines[j].end else lines[j].start + closePos + opener.length
                    // A closer belonging to another (possibly inline) pair must not
                    // split that token and expose part of its placeholder.
                    if ((closePos >= 0 && regions != null && !regions.beginsDisplay(line.start)) ||
                        regions?.beginsDisplay(lines[j].start) == true ||
                        regions?.containsLiteral(lines[j].start, limit) == true
                    ) {
                        endIdx = j - 1
                        break
                    }
                    if (closePos >= 0) {
                        val afterClose = closePos + opener.length
                        endIdx = j
                        if (candidateText.substring(afterClose).isNotBlank()) {
                            closeTextEnd = afterClose
                            trailingStart = lines[j].start + afterClose
                            trailingEnd = lines[j].end
                        }
                        break
                    }
                    j++
                }
            }
            flushProse(startIdx)
            val first = lines[startIdx]
            val last = lines[endIdx]
            val joined =
                if (closeTextEnd >= 0) {
                    val mathLines = lines.subList(startIdx, endIdx).map { it.text } + last.text.substring(0, closeTextEnd)
                    mathLines.joinToString("\n")
                } else {
                    lines.subList(startIdx, endIdx + 1).joinToString("\n") { it.text }
                }
            val mathEnd = if (closeTextEnd >= 0) last.start + closeTextEnd else last.end
            segments += DisplayMathSegment(isMath = true, first.start, mathEnd, first.lineStart, joined)
            foundMath = true
            if (trailingStart >= 0 && trailingEnd > trailingStart) {
                segments +=
                    DisplayMathSegment(
                        isMath = false,
                        start = trailingStart,
                        end = trailingEnd,
                        // A partial reveal must not parse the closing delimiter a second time.
                        lineStart = trailingStart,
                        text = last.text.substring(closeTextEnd),
                    )
            }
            i = endIdx + 1
        } else {
            if (proseStartIdx < 0) proseStartIdx = i
            i++
        }
    }
    if (!foundMath) return null
    flushProse(lines.size)
    return segments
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
    document: Node? = null,
): List<AssistantRichBlock> {
    if (source.isBlank()) return emptyList()
    val regions = if (needsMathScan(source)) MarkdownMathRegions(source, document) else null
    val masked = maskInlineMathForMarkdown(source, regions)
    val effectiveDoc =
        when {
            masked != null && masked.spans.isNotEmpty() -> masked.document
            regions != null -> regions.original
            masked != null -> masked.document
            else -> document ?: assistantMarkdownParser.parse(source)
        }
    val mathCursor = masked?.let(::MaskedMathCursor)
    val blocks = mutableListOf<AssistantRichBlock>()

    fun buildLeafBlock(
        lineStart: Int,
        start: Int,
        end: Int,
        runs: List<AssistantRun>,
        extractedImages: List<AssistantMarkdownImage>,
        standaloneImageOnly: Boolean,
        mathBlock: LatexBlockExpression?,
        headingLevel: Int,
        quoted: Boolean,
        listDepth: Int,
        divider: Boolean,
        isCodeOrHtml: Boolean,
    ): AssistantRichBlock {
        val externalRefs =
            if (isCodeOrHtml || !mayContainExternalPreviewUrl(runs)) {
                emptyList()
            } else {
                extractExternalPreviewRefs(runs)
            }
        var hasSpecialSyntax = extractedImages.isNotEmpty() || mathBlock != null || externalRefs.isNotEmpty()
        var hasLinks = false
        for (run in runs) {
            if (!hasLinks && (run.style.url != null || "://" in run.text)) hasLinks = true
            if (!hasSpecialSyntax &&
                (run.style.strikethrough || '$' in run.text || "\\(" in run.text || "\\[" in run.text || "~~" in run.text)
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
        return AssistantRichBlock(
            lineStart = lineStart,
            start = start,
            end = end,
            runs = runs,
            plainSource = simple,
            heading = headingLevel,
            quoted = quoted,
            listDepth = listDepth,
            divider = divider,
            images = extractedImages,
            standaloneImageOnly = standaloneImageOnly,
            mathBlock = mathBlock,
            externalRefs = externalRefs,
            hasLinks = hasLinks,
        )
    }

    fun leaf(
        node: Node,
        quoted: Boolean,
        listDepth: Int,
    ) {
        val first = node.sourceSpans.firstOrNull() ?: return
        val last = node.sourceSpans.last()
        val start = first.inputIndex
        val end = last.inputIndex + last.length
        if (node is Paragraph) {
            val rawLines =
                node.sourceSpans.map { span ->
                    val spanStart = span.inputIndex
                    val spanEnd = spanStart + span.length
                    ParagraphLineSpan(
                        start = spanStart,
                        end = spanEnd,
                        lineStart = spanStart - span.columnIndex,
                        text = source.substring(spanStart, spanEnd).trimEnd('\r'),
                    )
                }
            val split = splitLinesWithDisplayMath(rawLines, regions)
            if (split != null && split.any { it.isMath }) {
                if (split.size == 1) {
                    val onlyMath = split.single()
                    val parsedBlock = parseStandaloneLatexBlock(onlyMath.text)
                    if (parsedBlock != null) {
                        blocks +=
                            buildLeafBlock(
                                lineStart = onlyMath.lineStart,
                                start = onlyMath.start,
                                end = onlyMath.end,
                                runs = emptyList(),
                                extractedImages = emptyList(),
                                standaloneImageOnly = false,
                                mathBlock = parsedBlock,
                                headingLevel = 0,
                                quoted = quoted,
                                listDepth = listDepth,
                                divider = false,
                                isCodeOrHtml = false,
                            )
                        return
                    }
                } else {
                    // Consume paragraph nodes in order. A long answer can alternate between
                    // prose and displays hundreds of times inside a single Markdown paragraph.
                    val pending = ArrayDeque<Pair<Node, AssistantInlineStyle>>()
                    node.firstChild?.let { pending.addLast(it to PlainInlineStyle) }
                    for (segment in split) {
                        if (segment.isMath) {
                            val parsedMath = parseStandaloneLatexBlock(segment.text)
                            blocks +=
                                buildLeafBlock(
                                    lineStart = segment.lineStart,
                                    start = segment.start,
                                    end = segment.end,
                                    runs = emptyList(),
                                    extractedImages = emptyList(),
                                    standaloneImageOnly = false,
                                    mathBlock =
                                        parsedMath ?: LatexBlockExpression(
                                            rawLatex = segment.text,
                                            closed = false,
                                            result = LatexParseResult.Fallback(segment.text, LatexFallbackReason.Unclosed),
                                        ),
                                    headingLevel = 0,
                                    quoted = quoted,
                                    listDepth = listDepth,
                                    divider = false,
                                    isCodeOrHtml = false,
                                )
                        } else if (segment.text.isNotBlank()) {
                            val segImages = mutableListOf<AssistantMarkdownImage>()
                            val segRuns =
                                inlineRunsInRange(
                                    pending,
                                    rangeStart = segment.start,
                                    rangeEnd = segment.end,
                                    images = segImages,
                                    mathCursor = mathCursor,
                                )
                            blocks +=
                                buildLeafBlock(
                                    lineStart = segment.lineStart,
                                    start = segment.start,
                                    end = segment.end,
                                    runs = segRuns,
                                    extractedImages = segImages,
                                    standaloneImageOnly = segImages.isNotEmpty() && segRuns.isEmpty(),
                                    mathBlock = null,
                                    headingLevel = 0,
                                    quoted = quoted,
                                    listDepth = listDepth,
                                    divider = false,
                                    isCodeOrHtml = false,
                                )
                        }
                    }
                    return
                }
            }
        }
        val extractedImages = mutableListOf<AssistantMarkdownImage>()
        val runs =
            when (node) {
                is HtmlBlock -> listOf(AssistantRun(node.literal.trimEnd('\r', '\n')))
                is IndentedCodeBlock -> listOf(AssistantRun(node.literal.trimEnd('\r', '\n'), AssistantInlineStyle(code = true)))
                else -> inlineRuns(node, extractedImages, mathCursor)
            }
        val standaloneImageOnly = extractedImages.isNotEmpty() && isStandaloneImageNode(node)
        val mathBlock =
            if (node is Paragraph &&
                extractedImages.isEmpty() &&
                startsWithLatexBlockDelimiter(source, start, end) &&
                regions?.containsLiteral(start, end) != true
            ) {
                parseStandaloneLatexBlock(source.substring(start, end))
            } else {
                null
            }
        blocks +=
            buildLeafBlock(
                lineStart = start - first.columnIndex,
                start = start,
                end = end,
                runs = runs,
                extractedImages = extractedImages,
                standaloneImageOnly = standaloneImageOnly,
                mathBlock = mathBlock,
                headingLevel = (node as? Heading)?.level ?: 0,
                quoted = quoted,
                listDepth = listDepth,
                divider = node is ThematicBreak,
                isCodeOrHtml = node is IndentedCodeBlock || node is HtmlBlock,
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
                    cells += inlineRuns(cell, mathCursor = mathCursor)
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
    collect(effectiveDoc, false, 0, 0)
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
    mathCursor: MaskedMathCursor? = null,
): List<AssistantRun> {
    val out = mutableListOf<AssistantRun>()
    val pending = ArrayDeque<Pair<Node, AssistantInlineStyle>>()
    root.firstChild?.let { pending.addLast(it to PlainInlineStyle) }
    collectInlineRuns(pending, out, images, mathCursor)
    return out
}

private fun inlineRunsInRange(
    pending: ArrayDeque<Pair<Node, AssistantInlineStyle>>,
    rangeStart: Int,
    rangeEnd: Int,
    images: MutableList<AssistantMarkdownImage>? = null,
    mathCursor: MaskedMathCursor? = null,
): List<AssistantRun> {
    val out = mutableListOf<AssistantRun>()
    collectInlineRuns(pending, out, images, mathCursor, rangeStart, rangeEnd)
    return out
}

private fun collectInlineRuns(
    pending: ArrayDeque<Pair<Node, AssistantInlineStyle>>,
    out: MutableList<AssistantRun>,
    images: MutableList<AssistantMarkdownImage>?,
    mathCursor: MaskedMathCursor? = null,
    rangeStart: Int = -1,
    rangeEnd: Int = Int.MAX_VALUE,
) {
    var deferredBreak: AssistantInlineStyle? = null
    while (pending.isNotEmpty()) {
        val entry = pending.removeLast()
        val (node, inherited) = entry
        if (rangeStart >= 0 && (node.sourceSpans.firstOrNull()?.inputIndex ?: -1) >= rangeEnd) {
            pending.addLast(entry)
            break
        }
        node.next?.let { pending.addLast(it to inherited) }
        if (node is TaskListItemMarker) {
            continue
        }
        // CommonMark gives soft/hard breaks no inline span. Keep only breaks between
        // visible nodes in this segment, never the one separating prose from a display.
        if (rangeStart >= 0 && (node is SoftLineBreak || node is HardLineBreak)) {
            if (out.isNotEmpty()) deferredBreak = inherited
            continue
        }
        val span = node.sourceSpans.firstOrNull()
        val spanStart = span?.inputIndex ?: -1
        // CommonMark coalesces the closing math delimiter and the next plain words into a
        // single Text. Drop only the same-length masked prefix, keeping decoded entities intact.
        val clipped =
            if (node is Text && span != null && spanStart < rangeStart && rangeStart < spanStart + span.length) {
                rangeStart - spanStart
            } else {
                0
            }
        val literalStart = spanStart + clipped
        val inRange = rangeStart < 0 || (literalStart in rangeStart until rangeEnd)
        if (node is Image && images != null && inRange) {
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
        val rawLiteral =
            when (node) {
                is Text -> node.literal
                is Code -> node.literal
                is HtmlInline -> mathCursor?.htmlLiteral(node) ?: node.literal
                is HardLineBreak, is SoftLineBreak -> "\n"
                else -> null
            }
        if (rawLiteral == null) {
            node.firstChild?.let { pending.addLast(it to style) }
            continue
        }
        if (!inRange) continue
        deferredBreak?.let { appendCoalescedRun(out, "\n", it) }
        deferredBreak = null
        val visible = if (clipped == 0) rawLiteral else rawLiteral.drop(clipped)
        if (node is Text && literalStart >= 0) mathCursor?.advancePast(literalStart)
        if (node is Text && !style.code && !style.strikethrough && "~~" in visible) {
            // Apply Markdown decoration before restoring math. Tildes inside a formula are data.
            for (split in splitFallbackStrikethrough(visible, style)) {
                appendCoalescedRun(out, mathCursor?.unmask(split.text) ?: split.text, split.style)
            }
        } else {
            val text = if (node is Text && mathCursor != null) mathCursor.unmask(visible, literalStart) else visible
            appendCoalescedRun(out, text, style)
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
