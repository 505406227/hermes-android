package app.hermes.android

import org.json.JSONObject

/**
 * Hermes can restamp the event sequence on replay. The reply position remains stable.
 * Keep a cursor per native turn within this admission. Only the current segment can grow.
 * Unstamped gateways continue to use the event sequence alone.
 */
internal class NativeReplySegments {
    private class Cursor(
        var segment: Long,
        var next: Long = 0L,
        var sealed: Boolean = false,
    )

    private val turns = mutableMapOf<String, Cursor>()

    private fun cursor(
        id: String,
        segment: Long,
    ): Cursor? {
        val seen = turns[id]
        if (seen == null || segment > seen.segment) return Cursor(segment).also { turns[id] = it }
        return seen.takeIf { segment == it.segment && !it.sealed }
    }

    /** A suppressed duplicate must not update the text or its typing state. */
    fun delta(
        payload: JSONObject,
        onGap: () -> Unit,
    ): String? {
        val text = payload.nativeText("text")
        val id = payload.nativeText("turn_id").takeIf(String::isNotBlank) ?: return text
        val segment = payload.nativeInteger("segment")?.takeIf { it >= 0 } ?: return text
        val offset = payload.nativeInteger("offset")?.takeIf { it >= 0 } ?: return text
        val cursor = cursor(id, segment) ?: return null
        val covered = cursor.next - offset
        if (covered >= text.length) return null
        if (covered < 0 ||
            offset > Long.MAX_VALUE - text.length ||
            (covered > 0 && text[covered.toInt()].isLowSurrogate() && text[covered.toInt() - 1].isHighSurrogate())
        ) {
            // Never join disjoint fragments or split an emoji. The final reply/receipt can supply the missing text.
            onGap()
            return null
        }
        cursor.next = offset + text.length
        return text.substring(covered.toInt())
    }

    fun seal(payload: JSONObject): Boolean {
        val id = payload.nativeText("turn_id").takeIf(String::isNotBlank) ?: return true
        val segment = payload.nativeInteger("segment")?.takeIf { it >= 0 } ?: return true
        val cursor = cursor(id, segment) ?: return false
        cursor.sealed = true
        return true
    }
}
