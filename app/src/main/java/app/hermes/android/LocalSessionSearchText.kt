package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

private val querySpaces = Regex("[\\s\\p{Z}]+")

internal fun sessionSearchDigest(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
    return java.util.Base64
        .getEncoder()
        .encodeToString(digest)
}

internal fun foldSessionSearchText(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

internal fun sessionSearchTerms(query: String): List<String> =
    foldSessionSearchText(query).split(querySpaces).filter(String::isNotEmpty).distinct()

/** Inspect typed provider blocks before the general-purpose timeline rendering can flatten them into strings. */
internal fun sessionSearchWireText(message: JSONObject): String? {
    if (!message.isPublicSearchMessage()) return ""
    return publicSearchBlock(message.opt("content")?.takeUnless { it === JSONObject.NULL } ?: message.opt("output"))
}

private fun JSONObject.isPublicSearchMessage(): Boolean {
    val role = (opt("role") as? String)?.takeIf(String::isNotBlank)
    val channel = opt("channel") as? String
    val recipient = (opt("recipient") as? String)?.takeIf(String::isNotBlank)
    return (role == null || role == "user" || role == "assistant") &&
        channel != "analysis" &&
        channel != "commentary" &&
        (recipient == null || recipient == "all" || recipient == "assistant" || recipient == "user")
}

private fun publicSearchBlock(value: Any?): String? =
    when (value) {
        is JSONArray ->
            (0 until value.length())
                .mapNotNull {
                    value.optJSONObject(it)?.let(::publicSearchBlock)?.takeIf(String::isNotBlank)
                }.joinToString("\n\n")
        is JSONObject ->
            if (value.isPublicSearchMessage()) {
                when (value.opt("type") as? String) {
                    null, "text", "input_text", "output_text" -> (value.opt("text") as? String ?: value.opt("content") as? String).orEmpty()
                    "message" -> (value.opt("content") as? String ?: publicSearchBlock(value.opt("content"))).orEmpty()
                    else -> ""
                }
            } else {
                ""
            }
        else -> null
    }

internal data class SessionSearchBody(
    val role: String,
    val text: String,
    val row: Long?,
    val sentAt: Long,
    val admission: String? = null,
) {
    fun key(): String {
        row?.let { return "server:$it" }
        val identity = admission?.takeIf(String::isNotBlank) ?: "$sentAt:$text"
        return "local:$role:" + sessionSearchDigest(identity)
    }
}

internal fun SessionMessage.sessionSearchBody(): SessionSearchBody? {
    if (delegationNotice != null || (role != "user" && role != "assistant")) return null
    val body =
        structuredSearchText
            ?: if (orderedParts.isEmpty()) content else orderedParts.filterIsInstance<Part.Text>().joinToString("\n\n") { it.text }
    return if (body.isBlank()) null else SessionSearchBody(role, body, serverId, parseSentAt(timestamp))
}

internal fun ChatMsg.sessionSearchBody(): SessionSearchBody? {
    if (role != "user" && role != "assistant") return null
    val body = structuredSearchText ?: plainText
    return if (body.isBlank()) null else SessionSearchBody(role, body, serverId, sentAt, nativeAdmissionId)
}

internal fun findFoldedTermRanges(
    text: String,
    terms: List<String>,
): List<IntRange> {
    if (text.isEmpty() || terms.isEmpty()) return emptyList()
    val foldedTerms = terms.map(::foldSessionSearchText).filter(String::isNotEmpty).distinct()
    if (foldedTerms.isEmpty()) return emptyList()
    val folded = StringBuilder(text.length)
    val origStarts = ArrayList<Int>(text.length)
    val origEnds = ArrayList<Int>(text.length)
    var index = 0
    while (index < text.length) {
        val clusterStart = index
        index = text.offsetByCodePoints(index, 1)
        while (index < text.length) {
            val type = Character.getType(text.codePointAt(index))
            if (type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt()
            ) {
                index = text.offsetByCodePoints(index, 1)
            } else {
                break
            }
        }
        val foldedCluster = foldSessionSearchText(text.substring(clusterStart, index))
        for (i in foldedCluster.indices) {
            folded.append(foldedCluster[i])
            origStarts.add(clusterStart)
            origEnds.add(index)
        }
    }
    val haystack = folded.toString()
    val ranges = mutableListOf<IntRange>()
    if (haystack == foldSessionSearchText(text)) {
        for (term in foldedTerms) {
            var start = 0
            while (start < haystack.length) {
                val found = haystack.indexOf(term, start)
                if (found < 0) break
                val endIndex = (found + term.length - 1).coerceIn(found, origEnds.lastIndex)
                val origStart = origStarts[found].coerceIn(0, text.length)
                val origEnd = origEnds[endIndex].coerceIn(origStart, text.length)
                if (origEnd > origStart) ranges += origStart until origEnd
                start = found + term.length
            }
        }
    } else {
        for (term in foldedTerms) {
            var start = 0
            while (start < text.length) {
                val found = text.indexOf(term, start, ignoreCase = true)
                if (found < 0) break
                val origEnd = (found + term.length).coerceAtMost(text.length)
                if (origEnd > found) ranges += found until origEnd
                start = origEnd
            }
        }
    }
    ranges.sortBy { it.first }
    return ranges
}

internal fun sessionSearchSnippet(
    text: String,
    term: String,
    clippedStart: Boolean = false,
    clippedEnd: Boolean = false,
): String {
    val display = text.replace(querySpaces, " ").trim()
    val total = display.codePointCount(0, display.length)
    if (total == 0) return ""
    val foldedTerm = foldSessionSearchText(term)
    val match = if (foldedTerm.isEmpty()) 0 else foldSessionSearchText(display).indexOf(foldedTerm).coerceAtLeast(0)
    var low = 0
    var high = total
    // NFKC and case folding can expand one original character into several search characters.
    while (low < high) {
        val middle = (low + high + 1) ushr 1
        val end = display.offsetByCodePoints(0, middle)
        if (foldSessionSearchText(display.substring(0, end)).length <= match) low = middle else high = middle - 1
    }
    var matchEndCp = low
    if (foldedTerm.isNotEmpty()) {
        val matchEndFolded = match + foldedTerm.length
        var eLow = low
        var eHigh = total
        while (eLow < eHigh) {
            val middle = (eLow + eHigh) ushr 1
            val end = display.offsetByCodePoints(0, middle)
            if (foldSessionSearchText(display.substring(0, end)).length >= matchEndFolded) eHigh = middle else eLow = middle + 1
        }
        matchEndCp = eLow.coerceAtLeast(low)
    }
    val matchLenCp = (matchEndCp - low).coerceAtLeast(0)
    val window = if (matchLenCp > 64) (matchLenCp + 32).coerceAtMost(240) else 96
    val start = (low - 26).coerceIn(0, (total - window).coerceAtLeast(0))
    val end = minOf(total, maxOf(start + window, if (matchLenCp > 64) minOf(total, low + matchLenCp) else start + window))
    return buildString {
        if (clippedStart || start > 0) append('…')
        append(display.substring(display.offsetByCodePoints(0, start), display.offsetByCodePoints(0, end)).trim())
        if (clippedEnd || end < total) append('…')
    }
}
