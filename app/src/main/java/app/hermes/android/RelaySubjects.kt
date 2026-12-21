package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal sealed interface RelayBinding {
    class Bound(
        val stamp: String,
    ) : RelayBinding

    data object Retired : RelayBinding

    data object Deferred : RelayBinding
}

/** The relay never sees the account, Bot, row id, request id, body or key. */
internal fun relayStamp(
    scope: String,
    session: String,
    subject: String,
): String {
    require(relayDigest.matches(scope) && relaySession.matches(session))
    require(subject.isNotBlank())
    return phoneTextDigest(JSONArray(listOf("notice-v2", scope, session, subject)).toString())
}

internal fun JSONObject.verifiedApprovalIds(
    profile: String,
    session: String,
): List<String> {
    require(matchesActionOwner(profile, session))
    val approvals = getJSONArray("approvals")
    require(approvals.length() <= 48)
    val ids = linkedSetOf<String>()
    for (index in 0 until approvals.length()) {
        val row = approvals.getJSONObject(index)
        val id = row.nativeText("request_id")
        require(row.matchesActionOwner(profile, session))
        require(id.isNotBlank() && id.length <= 512 && id == id.trim() && ids.add(id))
    }
    return ids.toList().asReversed()
}

internal data class RelayRow(
    val id: Long,
    val at: Double,
    private val textMatch: String? = null,
    private val previewMatch: String? = null,
) {
    /** Ephemeral comparison only. Never send or save a plaintext digest. */
    fun sameAnswer(other: RelayRow): Boolean =
        textMatch != null && textMatch == other.textMatch || previewMatch != null && previewMatch == other.previewMatch

    override fun toString() = "RelayRow(redacted)"

    companion object {
        // A limited equivalence check for two *already authenticated* rows
        // sharing one connector label. Never use this as a row identifier.
        private val fence = Regex("""^\s*(?:```|~~~)""")
        private val heading = Regex("""^\s{0,3}#{1,6}\s+""")
        private val quote = Regex("""^\s{0,3}>\s?""")
        private val bullet = Regex("""^(\s*)[-*+]\s+""")
        private val image = Regex("""!\[([^\]]*)]\([^)]*\)""")
        private val link = Regex("""\[([^\]]+)]\([^)]*\)""")
        private val code = Regex("""`([^`]+)`""")
        private val strong = Regex("""(\*\*|__)(?=\S)(.+?)(?<=\S)\1""")
        private val strike = Regex("""~~(?=\S)(.+?)(?<=\S)~~""")
        private val emphasis =
            Regex("""(?<![\w*])\*(?=\S)([^*]+?)(?<=\S)\*(?![\w*])|(?<![\w_])_(?=\S)([^_]+?)(?<=\S)_(?![\w_])""")

        private fun horizontalRule(line: String): Boolean {
            val first = line.firstOrNull { !it.isWhitespace() } ?: return false
            return first in "-*_" && line.all { it == first || it.isWhitespace() } && line.count { it == first } >= 3
        }

        // The connector projects ordinary reply Markdown to lock-screen
        // prose before shortening the preview. Operate on a bounded prefix
        // and only strip a closing silence marker on an actual final line.
        private fun preview(body: String): String {
            val bounded = prefix(body, 1500)
            val lines = bounded.lines()
            val prose = mutableListOf<String>()
            for ((index, raw) in lines.withIndex()) {
                if (index > 0 && index == lines.lastIndex && bounded.length == body.length && silentRelayReply(raw)) break
                if (fence.containsMatchIn(raw) || horizontalRule(raw)) continue
                var line = quote.replace(heading.replace(raw, ""), "")
                line = bullet.replace(line) { it.groupValues[1] + "• " }
                line = image.replace(line) { it.groupValues[1] }
                line = link.replace(line) { it.groupValues[1] }
                line = code.replace(line) { it.groupValues[1] }
                line = strong.replace(line) { it.groupValues[2] }
                line = strike.replace(line) { it.groupValues[1] }
                line = emphasis.replace(line) { it.groupValues[1] + it.groupValues[2] }
                if (line.isNotBlank() || !prose.lastOrNull().isNullOrEmpty()) prose.add(line.trimEnd())
            }
            return prefix(prose.joinToString("\n").trim(), 600)
        }

        private fun prefix(
            text: String,
            limit: Int,
        ): String {
            if (text.length <= limit) return text
            val count = text.codePointCount(0, minOf(text.length, limit * 2))
            return text.substring(0, text.offsetByCodePoints(0, minOf(count, limit)))
        }

        fun fromText(
            id: Long,
            at: Double,
            text: String,
        ): RelayRow {
            val body = text.trim()
            val projected = preview(body).takeIf { it.isNotBlank() }?.let(::phoneTextDigest)
            return RelayRow(id, at, phoneTextDigest(body), projected)
        }
    }
}

internal class RelayRowPage(
    val answers: List<RelayRow>,
    val oldest: Double,
    val more: Boolean,
    val cursor: String?,
    val physicalIds: Set<Long>,
)

// Hermes 1.0.8 persists intentional silence. Mirror the whole-response rule
// in gateway/response_filters.py, including padded brackets and Unicode Cf.
private val silenceMarkers = setOf("[SILENT]", "SILENT", "NO_REPLY", "NO REPLY", "[静默]", "静默", "[沉默]", "沉默", "[审核]", "审核")
private val formatting = Regex("\\p{Cf}")
private val whitespace = Regex("[\\s\\p{Z}\\u0085\\u001c-\\u001f]+")

internal fun silentRelayReply(text: String): Boolean {
    val core = text.trim()
    if (core.isEmpty() || core.length > 128 || core.codePointCount(0, core.length) > 64) return false

    fun matches(value: String): Boolean {
        val joined = whitespace.replace(formatting.replace(value, ""), " ").trim().uppercase()
        return joined.replace("[ ", "[").replace(" ]", "]") in silenceMarkers
    }
    if (matches(core)) return true
    val unwrapped = core.trim { it != '[' && it != ']' && it.category.name.endsWith("_PUNCTUATION") }
    return unwrapped != core && matches(unwrapped)
}

internal const val RELAY_HISTORY_SECONDS = 300L

internal fun JSONObject.verifiedRelayRows(
    profile: String,
    session: String,
    limit: Int,
    offset: Int,
): RelayRowPage {
    val page = getJSONObject("pagination")
    val rows = getJSONArray("messages")
    require(opt("profile") == profile && opt("session_id") == session && matchesActionOwner(profile, session))
    require(page.opt("order") == "latest" && page.pageInt("limit") == limit && page.pageInt("offset") == offset)
    require(rows.length() <= limit && (!page.has("returned") || page.pageInt("returned") == rows.length()))
    val more = if (page.has("has_more")) page.get("has_more") as Boolean else rows.length() == limit
    val cursor =
        if (more && !page.isNull("next_cursor")) {
            page.nativeText("next_cursor").also { require(it.isNotBlank() && it.length <= 8192) }
        } else {
            null
        }
    val answers = mutableListOf<RelayRow>()
    var oldest = Double.MAX_VALUE
    val ids = mutableSetOf<Long>()
    // A Dashboard DISPLAY page may prepend physical compression ancestors.
    // Only the requested segment may produce subjects or affect its cutoff.
    // Older homogeneous pages did not always echo a per-row session.
    val explicit = (0 until rows.length()).any { rows.optJSONObject(it)?.has("session_id") == true }
    for (i in 0 until rows.length()) {
        val row = rows.optJSONObject(i) ?: continue
        if (explicit && row.opt("session_id") != session || !row.matchesActionOwner(profile, session)) continue
        val at = (row.opt("timestamp") as? Number)?.toDouble() ?: row.nativeText("timestamp").toDoubleOrNull()
        if (at == null || !at.isFinite() || at <= 0) continue
        oldest = minOf(oldest, at)
        // The Dashboard's message_count counts physical rows in this
        // segment, including users and tools but excluding ancestors.
        val id = row.nativeInteger("id")?.takeIf { it > 0 } ?: continue
        require(ids.add(id))
        val kind = displayKind(row)
        if (row.opt("role") != "assistant" ||
            kind in setOf("hidden", "internal_notification", "failed_turn", "content_refused") ||
            row.optJSONObject("display_metadata")?.opt("model_only") == true ||
            row.opt("mo_interim") == true ||
            !row.isNull("tool_calls") &&
            row.optJSONArray("tool_calls")?.length() != 0 ||
            row.opt("finish_reason") in setOf("tool_calls", "function_call", "error")
        ) {
            continue
        }
        val body = row.opt("display_content")?.takeUnless { it == JSONObject.NULL } ?: row.opt("content")
        val text =
            if (body is String) {
                body
            } else if (body is JSONArray) {
                (0 until body.length()).mapNotNull { body.optJSONObject(it)?.nativeText("text") }.joinToString("\n")
            } else {
                ""
            }
        if (text.isNotBlank() && !silentRelayReply(text) && transcriptNotice(text, kind) == null) {
            val comparable =
                !row.has("content_refused") &&
                    row.opt("truncated") != true &&
                    row.opt("content_truncated") != true &&
                    row.optJSONObject("display_metadata")?.opt("truncated") != true
            answers.add(if (comparable) RelayRow.fromText(id, at, text) else RelayRow(id, at))
        }
    }
    return RelayRowPage(answers, oldest, more, cursor, ids)
}

/** A delayed connector queue can flush several turns in a single second.
 * Keep their actual ordering and never include future rows. */
internal fun RelayEvent.answerHistory(rows: List<RelayRow>): List<RelayRow> {
    require(!prompt)
    return rows
        .filter { it.at >= created - RELAY_HISTORY_SECONDS && it.at < created + 1 }
        .sortedWith(compareByDescending<RelayRow> { it.at }.thenByDescending { it.id })
        .take(48)
}

internal class RelaySubjects(
    val info: SessionInfo,
    val stamps: List<String>,
    val read: Set<String> = emptySet(),
    val answers: Map<String, RelayRow> = emptyMap(),
)

/** Prefer the authenticated viewer's current shared questions over replay. */
internal object RelayQuestions {
    private class Viewer(
        val account: DashboardAccount,
        val lookup: (String, String) -> List<String>?,
    )

    private var viewer: Viewer? = null

    fun attach(
        account: DashboardAccount,
        lookup: (String, String) -> List<String>?,
    ): () -> Unit {
        val current = Viewer(account, lookup)
        viewer = current
        return { if (viewer === current) viewer = null }
    }

    suspend fun open(
        account: DashboardAccount,
        profile: String,
        session: String,
    ): List<String>? =
        withContext(Dispatchers.Main.immediate) {
            viewer?.takeIf { it.account === account }?.lookup?.invoke(profile, session)
        }
}
