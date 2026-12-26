package app.hermes.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import org.json.JSONObject

internal class PrivateFileSource(
    val account: DashboardAccount,
    val actions: LibraryActions,
    val profile: String,
    val sessions: Set<String>,
    val current: DeliveryPermission,
)

internal class PrivateReplyFiles(
    val source: PrivateFileSource,
    val documents: ReplyDocuments,
)

internal class ReplyDocuments(
    val office: List<String>,
    val generated: List<SafeLibraryArtifact>,
)

private val officeId = Regex("[a-f0-9]{32}")

/** A fence supplies only an opaque lookup hint. The local catalog must prove
 * the owner, bot and physical session before a row can be shown or opened. */
internal fun referencedOfficeFiles(parts: List<Part>): List<String> =
    buildSet {
        for (part in parts) {
            when {
                part is Part.Tool &&
                    part.name == "phone_office" &&
                    !part.failed &&
                    !part.truncated &&
                    part.status == "completed" &&
                    part.result.length <= 8192 -> {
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
internal fun privateReplyRows(
    history: List<ChatMsg>,
    live: List<Part>?,
    profile: String,
    historyId: String?,
    local: Boolean,
    confirmed: (DeliveryLookup) -> SafeLibraryArtifact? = { null },
    officeOwner: String = "",
    liveRow: ChatMsg? = null,
): Map<Int, ReplyDocuments> =
    buildMap {
        val pending = linkedSetOf<String>()
        val generated = linkedMapOf<String, SafeLibraryArtifact>()
        val historyKey = historyId?.let { profileSessionKey(profile, it) }
        var previousOwner: String? = null
        var first = -1
        var answer = -1

        fun finish() {
            if (pending.isNotEmpty() || generated.isNotEmpty()) {
                val row = if (answer >= 0) answer else first
                put(row, ReplyDocuments(pending.toList(), generated.values.toList()))
            }
            first = -1
            answer = -1
            pending.clear()
            generated.clear()
        }

        fun collect(
            index: Int,
            parts: List<Part>,
            row: ChatMsg? = null,
        ) {
            val owner = row?.sourceOwner.orEmpty()
            if (previousOwner != owner) finish()
            previousOwner = owner
            if (row != null && historyKey != null && !row.matchesArtifactSource(historyKey, owner)) {
                finish()
                return
            }
            if (first < 0 && parts.any { it !is Part.Subagent }) first = index
            if (local && owner == officeOwner) pending += referencedOfficeFiles(parts)
            if (row?.serverId != null && historyId != null) {
                for (part in parts) {
                    if (part !is Part.Tool) continue
                    val file = if (part.serverMessageId == row.serverId) ServerDelivery.from(part) else null
                    val artifact =
                        file?.artifact(profile, historyId, "", row.sentAt)?.copy(indexOwner = owner)
                            ?: part.deliveryLookup(profile, historyId, row)?.let(confirmed)
                            ?: continue
                    if (artifact.profile != profile || artifact.sessionId != historyId || artifact.indexOwner != owner) continue
                    val path = artifact.deliveryReference()?.pathKey ?: continue
                    if ((generated[path]?.messageId ?: 0L) <=
                        (artifact.messageId ?: 0L)
                    ) {
                        generated[path] = artifact
                    }
                }
            }
            if (parts.any { it is Part.Text && it.text.isNotBlank() }) answer = index
        }
        for ((index, message) in history.withIndex()) {
            if (message.role == "user") {
                if (message.interjectionLabel != INTERJECT_LABEL) finish()
            } else if (message.role == "assistant" &&
                message.completedReply &&
                message.nativeFailure == null
            ) {
                collect(index, message.parts, message)
            }
        }
        if (live != null) collect(history.size, live, liveRow)
        finish()
    }

@Composable
internal fun rememberPrivateReplyFiles(
    account: DashboardAccount?,
    actions: LibraryActions?,
    session: SessionState,
    history: List<SubagentTimelineMessage>,
    finished: List<Part>?,
    liveRow: ChatMsg? = null,
): Map<Int, PrivateReplyFiles> {
    if (account == null ||
        actions == null ||
        session.directoryLegacy ||
        session.showingPreview ||
        session.previewUnavailable ||
        session.hostedRoomKey != null
    ) {
        return emptyMap()
    }
    val profile = session.botProfile ?: return emptyMap()
    val owner = actions.sourceOwner(profile) ?: return emptyMap()
    val sessions =
        setOfNotNull(
            session.historySessionId,
            session.sessionId,
        ).filterTo(linkedSetOf()) {
            it.isNotBlank()
        }
    if (sessions.isEmpty() ||
        sessions.any { !actions.privateAllowed(profile, it) }
    ) {
        return emptyMap()
    }
    val historyId = session.historySessionId
    val sid = session.sessionId
    val epoch = session.historyEpoch
    val revision = session.accessRevision
    val current =
        remember(account, actions.accessId, profile, owner, session, sid, historyId, epoch, revision) {
            val grants = sessions.map { actions.capture(profile, it) }
            val check: DeliveryPermission = {
                session.botProfile == profile &&
                    actions.sourceOwner(profile) == owner &&
                    session.historyEpoch == epoch &&
                    session.accessRevision == revision &&
                    session.historySessionId == historyId &&
                    session.sessionId == sid &&
                    !session.directoryLegacy &&
                    !session.showingPreview &&
                    !session.previewUnavailable &&
                    session.hostedRoomKey == null &&
                    grants.all { it?.invoke() == true }
            }
            check
        }
    if (!current()) return emptyMap()
    val source = PrivateFileSource(account, actions, profile, sessions, current)
    val rows =
        remember(account, profile, owner, historyId, history, finished, liveRow, actions.deliveries) {
            derivedStateOf {
                privateReplyRows(
                    history.map { it.message },
                    finished,
                    profile,
                    historyId,
                    account.api.phone != null,
                    actions.confirmed,
                    officeOwner = owner,
                    liveRow = liveRow,
                )
            }
        }.value
    return rows.mapValues { (_, documents) -> PrivateReplyFiles(source, documents) }
}

@Composable
internal fun PrivateReplyDocuments(files: PrivateReplyFiles?) {
    if (files == null) return
    for (id in files.documents.office) {
        key(files.source.account, id) {
            OfficeAttachment(files.source, id)
        }
    }
    for (file in files.documents.generated) {
        key(files.source.account, file.id) {
            GeneratedFileRow(file, files.source)
        }
    }
}
