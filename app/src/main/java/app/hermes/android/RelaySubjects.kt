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
)

internal class RelayRowPage(
    val answers: List<RelayRow>,
    val oldest: Double,
    val more: Boolean,
    val cursor: String?,
)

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
        if (row.opt("role") != "assistant" ||
            row.opt("display_kind") == "internal_notification" ||
            row.opt("mo_interim") == true ||
            !row.isNull("tool_calls") &&
            row.optJSONArray("tool_calls")?.length() != 0 ||
            row.opt("finish_reason") in setOf("tool_calls", "function_call", "error")
        ) {
            continue
        }
        val id = row.nativeInteger("id")?.takeIf { it > 0 } ?: continue
        val present =
            when (val body = row.opt("content")) {
                is String -> body.isNotBlank()
                is JSONArray ->
                    (0 until body.length()).any { index ->
                        body.optJSONObject(index)?.nativeText("text")?.isNotBlank() == true
                    }
                else -> false
            }
        if (present) {
            require(ids.add(id))
            answers.add(RelayRow(id, at))
        }
    }
    return RelayRowPage(answers, oldest, more, cursor)
}

/** A connector hint has second resolution and no turn id. Never attribute
 * it to an arbitrary latest answer after the conversation advanced. Resolve
 * ties newest first, one distinct physical row per hint across all devices. */
internal fun RelayEvent.nearestAnswers(rows: List<RelayRow>): List<RelayRow> {
    require(!prompt)
    val eligible = rows.filter { it.at >= created - 300 && it.at < created + 1 }
    val second = eligible.maxOfOrNull { it.at.toLong() } ?: return emptyList()
    return eligible
        .filter { it.at.toLong() == second }
        .sortedWith(compareByDescending<RelayRow> { it.at }.thenByDescending { it.id })
        .take(48)
}

internal class RelaySubjects(
    val info: SessionInfo,
    val stamps: List<String>,
    val read: Set<String> = emptySet(),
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
