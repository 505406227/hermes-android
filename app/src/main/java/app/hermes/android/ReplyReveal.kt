package app.hermes.android

import kotlin.math.max

/** A receipt can contain one word or several pages. Its arrival never changes the reading clock. */
internal class ReplyPace {
    private var previousNanos = 0L
    private var credit = 0.0

    fun step(frameNanos: Long, pending: Int): Int {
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
        ) break
        end += Character.charCount(point)
    }
    return end
}

/** One page is one visual event. Keep the surrounding prose on its normal reading clock. */
internal class DocumentReveal {
    private var text: String? = null
    private var documents: List<MessageDocument> = emptyList()

    fun end(body: String, limit: Int): Int {
        val end = body.revealEnd(limit)
        if (end == body.length || end == 0) return end
        if (body !== text) {
            documents = messageDocuments(body)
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
