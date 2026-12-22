package app.hermes.android

import org.commonmark.node.Node
import kotlin.math.max

/** A receipt can contain one word or several pages. Its arrival never changes the reading clock. */
internal class ReplyPace {
    private var previousNanos = 0L
    private var credit = 0.0

    fun step(
        frameNanos: Long,
        pending: Int,
    ): Int {
        if (pending <= 0) {
            previousNanos = 0L
            credit = 0.0
            return 0
        }
        val delta = if (previousNanos == 0L) 0L else (frameNanos - previousNanos).coerceIn(0, 64_000_000)
        if (previousNanos == 0L) credit = 1.0
        previousNanos = frameNanos
        // About 36 characters/sec for short replies. Ease towards that speed as a burst clears.
        credit += delta / 1_000_000_000.0 * max(36.0, pending * 1.35)
        val count = credit.toInt().coerceAtMost(pending)
        credit -= count
        return count
    }
}

/** Offsets in Hermes are UTF-16. Do not reveal half an emoji or detach a combining mark. */
internal fun String.revealEnd(limit: Int): Int {
    var end = limit.coerceIn(0, length)
    if (end == 0 || end == length) return end
    if (this[end].isLowSurrogate() && this[end - 1].isHighSurrogate()) end++
    while (end < length) {
        val point = codePointAt(end)
        val joined = point == 0x200D || this[end - 1] == '\u200D'
        if (!joined && point !in 0x1F3FB..0x1F3FF && point !in 0xFE00..0xFE0F &&
            Character.getType(point) != Character.NON_SPACING_MARK.toInt() &&
            Character.getType(point) != Character.COMBINING_SPACING_MARK.toInt()
        ) {
            break
        }
        end += Character.charCount(point)
    }
    return end
}

/**
 * Carry the reading position from a streamed body to its saved version. A tool separator
 * or different line endings can move every offset even when all the words are identical.
 * If visible words were corrected, apply the correction in place, never replay them.
 */
internal fun String.reconciledReplyEnd(
    previous: String,
    visible: Int,
): Int {
    val read = visible.coerceIn(0, previous.length)
    if (read == 0 || isEmpty()) return 0
    if (this == previous) return read
    if (regionMatches(0, previous, 0, read)) return revealEnd(read)

    var end = 0
    for (i in 0 until read) {
        val c = previous[i]
        if (c.isWhitespace()) continue
        while (end < length && this[end].isWhitespace()) end++
        if (end == length || this[end] != c) {
            // A changed heading can still leave an exact unread suffix.
            val unread = previous.length - read
            val start = length - unread
            return if (unread > 0 && start > 0 && regionMatches(start, previous, read, unread)) revealEnd(start) else length
        }
        end++
    }
    if (end > 0 && previous[read - 1].isWhitespace()) {
        while (end < length && this[end].isWhitespace()) end++
    }
    return revealEnd(end)
}

private const val DOCUMENT_SCAN_CACHE_CAPACITY = 8
private const val DOCUMENT_SCAN_CACHE_MAX_CHARS = 65_536

private val recentDocumentScans =
    object : LinkedHashMap<String, List<MessageDocument>>(DOCUMENT_SCAN_CACHE_CAPACITY + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MessageDocument>>?): Boolean =
            size > DOCUMENT_SCAN_CACHE_CAPACITY
    }

/**
 * Zero-allocation prefilter matching [messageDocuments]: when there is no `<` anywhere in [source],
 * only an explicit HTML/SVG code fence language can produce a [MessageDocument]. Non-HTML code
 * fences (e.g. `kotlin`, `python`, `json`, `bash`) skip CommonMark parsing completely during reveal.
 */
internal fun mayContainMessageDocument(source: String): Boolean {
    if ('<' in source) return true
    val n = source.length
    var i = 0
    while (i < n) {
        val lineEnd = source.indexOf('\n', i).let { if (it < 0) n else it }
        var p = i
        // Skip optional leading spaces/blockquote markers so indented or quoted fences are still detected.
        while (p < lineEnd && (source[p] == ' ' || source[p] == '>' || source[p] == '\t')) p++
        if (p + 2 < lineEnd) {
            val marker = source[p]
            if ((marker == '`' || marker == '~') && source[p + 1] == marker && source[p + 2] == marker) {
                while (p < lineEnd && source[p] == marker) p++
                while (p < lineEnd && (source[p] == ' ' || source[p] == '\t')) p++
                val infoStart = p
                while (p < lineEnd && !source[p].isWhitespace() && source[p] != ';') p++
                if (isExplicitDocumentFenceLanguage(source, infoStart, p)) return true
            }
        }
        i = lineEnd + 1
    }
    return false
}

private fun isExplicitDocumentFenceLanguage(
    source: String,
    start: Int,
    end: Int,
): Boolean {
    val len = end - start
    return when (len) {
        3 ->
            source.regionMatches(start, "htm", 0, 3, ignoreCase = true) ||
                source.regionMatches(start, "svg", 0, 3, ignoreCase = true)
        4 -> source.regionMatches(start, "html", 0, 4, ignoreCase = true)
        5 ->
            source.regionMatches(start, "html5", 0, 5, ignoreCase = true) ||
                source.regionMatches(start, "xhtml", 0, 5, ignoreCase = true)
        9 -> source.regionMatches(start, "text/html", 0, 9, ignoreCase = true)
        13 -> source.regionMatches(start, "image/svg+xml", 0, 13, ignoreCase = true)
        21 -> source.regionMatches(start, "application/xhtml+xml", 0, 21, ignoreCase = true)
        else -> false
    }
}

/**
 * Shares recent [messageDocuments] results between [DocumentReveal] (during `withFrameNanos`)
 * and [parseMessageParts] (during composition) so HTML/SVG replies never run a duplicate full
 * CommonMark parse on the same frame.
 */
internal fun cachedMessageDocuments(
    source: String,
    parsed: Node? = null,
): List<MessageDocument> {
    if (!mayContainMessageDocument(source)) return emptyList()
    if (source.length <= DOCUMENT_SCAN_CACHE_MAX_CHARS) {
        synchronized(recentDocumentScans) {
            recentDocumentScans[source]?.let { return it }
        }
    }
    val docs = messageDocuments(source, parsed)
    if (source.length <= DOCUMENT_SCAN_CACHE_MAX_CHARS) {
        synchronized(recentDocumentScans) {
            recentDocumentScans[source] = docs
        }
    }
    return docs
}

/** One page is one visual event. Keep the surrounding prose on its normal reading clock. */
internal class DocumentReveal {
    private var text: String? = null
    private var documents: List<MessageDocument> = emptyList()

    fun end(
        body: String,
        limit: Int,
    ): Int {
        val end = body.revealEnd(limit)
        if (end == body.length || end == 0) return end
        if (body !== text && body != text) {
            documents = cachedMessageDocuments(body)
            text = body
        }
        return documents.firstOrNull { end > it.start && end < it.end }?.end ?: end
    }
}

/** Play the new tail in sequence. A later user action or notice always takes precedence. */
internal fun List<HostedGroupEvent>.nextGroupReply(through: Long?): Int? {
    if (through == null) return null
    var next: Int? = null
    for (index in indices.reversed()) {
        val row = this[index]
        if (row.seq <= through || row.mine || row.notice || row.scheduled) break
        if (row.memberReply && !row.excerptOnly && row.text.isNotBlank()) next = index
    }
    return next
}
