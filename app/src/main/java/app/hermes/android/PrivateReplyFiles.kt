package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import org.json.JSONObject

internal class PrivateFileSource(
    val account: DashboardAccount,
    val actions: LibraryActions,
    val profile: String,
    val sessions: Set<String>,
)

internal class PrivateReplyFiles(val source: PrivateFileSource, val office: List<String>)

private val officeId = Regex("[a-f0-9]{32}")

/** A fence supplies only an opaque lookup hint. The local catalog must prove
 * the owner, bot and physical session before a row can be shown or opened. */
internal fun referencedOfficeFiles(parts: List<Part>): List<String> = buildSet {
    for (part in parts) {
        when {
            part is Part.Tool && part.name == "phone_office" && !part.failed &&
                !part.truncated && part.status == "completed" && part.result.length <= 8192 -> {
                val result = runCatching { JSONObject(part.result) }.getOrNull() ?: continue
                if (result.has("error") || result.opt("success") == false) continue
                (result.opt("id") as? String)?.takeIf(officeId::matches)?.let(::add)
            }
            part is Part.Text && "hermes-file" in part.text -> {
                for (fence in assistantCodeFences(part.text)) {
                    if (!fence.closed || fence.language != "hermes-file") continue
                    val id = fence.visibleCode(part.text, part.text.length).trim()
                    if (officeId.matches(id)) add(id)
                }
            }
        }
    }
}.toList()

/** A flat history can split a result and the final reply into different rows.
 * Deduplicate across that response and put the cards outside folded details. */
internal fun officeReplyRows(history: List<ChatMsg>, live: List<Part>? = null): Map<Int, List<String>> = buildMap {
    val pending = linkedSetOf<String>()
    var first = -1
    var answer = -1
    fun finish() {
        if (pending.isNotEmpty()) put(if (answer >= 0) answer else first, pending.toList())
        first = -1
        answer = -1
        pending.clear()
    }
    fun collect(index: Int, parts: List<Part>) {
        if (first < 0 && parts.any { it !is Part.Subagent }) first = index
        pending += referencedOfficeFiles(parts)
        if (parts.any { it is Part.Text && it.text.isNotBlank() }) answer = index
    }
    for ((index, message) in history.withIndex()) {
        if (message.role == "user") {
            if (message.interjectionLabel != INTERJECT_LABEL) finish()
        } else if (message.role == "assistant" && message.completedReply && message.nativeFailure == null) {
            collect(index, message.parts)
        }
    }
    if (live != null) collect(history.size, live)
    finish()
}

@Composable
internal fun rememberPrivateReplyFiles(
    account: DashboardAccount?,
    actions: LibraryActions?,
    session: SessionState,
    history: List<SubagentTimelineMessage>,
    finished: List<Part>?,
): Map<Int, PrivateReplyFiles> {
    if (account == null || actions == null || session.directoryLegacy || session.showingPreview ||
        session.previewUnavailable || session.hostedRoomKey != null
    ) return emptyMap()
    val profile = session.botProfile ?: return emptyMap()
    val sessions = setOfNotNull(session.historySessionId, session.sessionId).filterTo(linkedSetOf()) { it.isNotBlank() }
    if (sessions.isEmpty() || sessions.any { !actions.privateAllowed(profile, it) }) return emptyMap()
    val source = PrivateFileSource(account, actions, profile, sessions)
    val local = if (account.api.phone == null) emptyMap() else remember(history, finished) {
        officeReplyRows(history.map { it.message }, finished)
    }
    return local.mapValues { (_, ids) -> PrivateReplyFiles(source, ids) }
}

@Composable
internal fun PrivateReplyDocuments(files: PrivateReplyFiles?) {
    if (files == null) return
    for (id in files.office) key(files.source.account, id) { OfficeAttachment(files.source, id) }
}
