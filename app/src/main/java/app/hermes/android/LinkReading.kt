package app.hermes.android

import app.hermes.android.gateway.PublicLinks

/** Keep the original transcript intact. An old, ambiguous failure cannot tell us whether the site replied. */
internal const val LinkReaderTool = "phone_feed"
internal const val LinkReaderLabel = "读取链接"

internal fun linkHost(preview: String): String? {
    val raw = nativeToolObject(preview)?.optString("url") ?: preview
    return PublicLinks.url(raw.substringBefore('#'))?.host
}

internal fun readingResult(raw: String, failed: Boolean): String? {
    val data = nativeToolObject(raw)
    if (failed) {
        val message = data?.opt("error") as? String
        return message?.takeIf { it.isNotBlank() && it.length <= 120 && !it.startsWith("Unable to read this public feed") }
            ?: "这次没能读到内容。"
    }
    if (data == null) return null
    val text = data.optString("untrusted_text")
    if (text.isNotBlank()) {
        return listOf(data.optString("title"), text).filter(String::isNotBlank).joinToString("\n\n") +
            if (data.optBoolean("truncated")) "\n…" else ""
    }
    val entries = data.optJSONArray("untrusted_entries") ?: return null
    val lines = (0 until entries.length()).mapNotNull { index ->
        val row = entries.optJSONObject(index) ?: return@mapNotNull null
        row.optString("title").ifBlank { row.optString("link") }.takeIf(String::isNotBlank)
    }
    return lines.joinToString("\n").ifBlank { "订阅里暂时没有文章。" }
}
