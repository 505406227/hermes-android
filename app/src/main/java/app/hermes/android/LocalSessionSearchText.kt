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

internal fun sessionSearchSnippet(
    text: String,
    term: String,
    clippedStart: Boolean = false,
    clippedEnd: Boolean = false,
): String {
    val display = text.replace(querySpaces, " ").trim()
    val match = foldSessionSearchText(display).indexOf(term).coerceAtLeast(0)
    val total = display.codePointCount(0, display.length)
    var low = 0
    var high = total
    // NFKC and case folding can expand one original character into several search characters.
    while (low < high) {
        val middle = (low + high + 1) ushr 1
        val end = display.offsetByCodePoints(0, middle)
        if (foldSessionSearchText(display.substring(0, end)).length <= match) low = middle else high = middle - 1
    }
    val start = (low - 26).coerceIn(0, (total - 96).coerceAtLeast(0))
    val end = minOf(total, start + 96)
    return buildString {
        if (clippedStart || start > 0) append('…')
        append(display.substring(display.offsetByCodePoints(0, start), display.offsetByCodePoints(0, end)).trim())
        if (clippedEnd || end < total) append('…')
    }
}
