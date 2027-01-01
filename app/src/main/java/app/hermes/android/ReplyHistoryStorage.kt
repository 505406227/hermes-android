package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** Receipt reads have no send, abandon, stop or queue side effects. A different row cannot settle this one. */
internal fun TaskResult.verifiedStorageReceipt(receipt: JSONObject): TaskResult? {
    if (storageIssue == null ||
        source.kind != ResultKind.Native ||
        source.task.isBlank()
    ) {
        return null
    }
    val profile = source.profile?.takeIf(String::isNotBlank) ?: return null
    if (!NativeAttachment(source.owner, source.owner, JSONObject()).acceptsPromptEnvelope(receipt, profile)) return null
    val stream = NativeTurnStream(NativeCheckpoint(admissionId = source.task))
    val turn = LiveTurn()
    val result =
        runCatching { stream.completeFromReceipt(turn, source.owner, receipt) }.getOrNull()
            ?: return null
    if (interrupted != (result.status == "interrupted")) return null
    if (interruptedUserRow != null && result.userRowId != null && interruptedUserRow != result.userRowId) return null
    val row = result.assistantRowId ?: return null
    if (rowId != null && rowId != row) return null
    val savedBody = turn.streamedText
    if (hasReplyBody &&
        (interrupted || savedBody.isNotBlank()) &&
        body.trim() != savedBody.trim()
    ) {
        return null
    }
    return source.finish(
        result.status,
        if (!hasReplyBody && savedBody.isNotBlank()) savedBody else body,
        "",
        row,
        occurred,
        result.storageIssue,
        interruptedUserRow,
    )
}

internal suspend fun ResultInboxStore.checkReplyStorage(
    item: TaskResult,
    session: SessionState,
    controller: SprintWorkspaceController,
    auth: Int,
    active: () -> Boolean,
): Boolean {
    val profile = item.source.profile ?: return false
    val sid = item.source.owner
    val access = session.accessRevision
    val transcript = session.historySessionId
    val history = session.historyEpoch
    val expected = generation
    val epoch = controller.captureProfileEpoch(profile)
    val sessionEpoch = controller.captureSessionEpoch(session.key)

    fun allowed() =
        active() &&
            generation == expected &&
            item.storageIssue != null &&
            session.botProfile == profile &&
            item.source.kind == ResultKind.Native &&
            session.sessionId == sid &&
            session.historySessionId == transcript &&
            session.historyEpoch == history &&
            (item.source.storedId == transcript || item.source.storedId == sid) &&
            !session.previewUnavailable &&
            session.accessRevision == access &&
            !controller.isPhysicalSessionDenied(profile, sid) &&
            !controller.isPhysicalSessionDenied(profile, item.source.storedId) &&
            controller.isSessionAllowed(auth, profile, epoch, session.key, sessionEpoch)
    if (!allowed()) return false
    return try {
        val receipt = controller.readStoredReceipt(profile, sid, item.source.task, ::allowed)
        val checked = item.verifiedStorageReceipt(receipt) ?: return false
        if (!allowed() || !applyStorageReceipt(item, checked, expected)) return false
        var matchedRow = false
        val matchedLocalIds = mutableSetOf<String>()
        session.messages =
            session.messages.map { message ->
                if (message.role != "assistant" ||
                    message.nativeAdmissionId != item.source.task ||
                    message.serverId != null &&
                    message.serverId != checked.rowId ||
                    message.plainText.trim() != checked.body.trim()
                ) {
                    message
                } else {
                    matchedRow = true
                    message.localSubmissionId?.takeIf(String::isNotBlank)?.let(matchedLocalIds::add)
                    message.copy(
                        serverId = checked.rowId,
                        parts =
                            message.parts.filterNot {
                                it is Part.Note &&
                                    it.text == item.storageIssue?.notice
                            },
                    )
                }
            }
        val confirmedRowId = checked.rowId
        if (matchedRow && confirmedRowId != null && item.source.task.isNotBlank()) {
            val upgradedQueue = session.queue.upgradeChoiceOriginServerId(item.source.task, confirmedRowId, matchedLocalIds)
            if (upgradedQueue != session.queue) {
                session.saveComposer(upgradedQueue)
            }
        }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}

/** A saved answer row clears an unsaved warning only for the matching admission and full body.
 * Settlement is separate and needs a terminal receipt, not simply the presence of a row. */
internal fun List<ChatMsg>.reconcileReplyStorage(fetched: List<ChatMsg>): List<ChatMsg> {
    if (fetched.isEmpty() || none { row -> row.parts.any { it.isUnsavedReplyNote() } }) return this
    val saved =
        fetched
            .filter {
                it.role == "assistant" &&
                    it.completedReply &&
                    it.serverId != null &&
                    !it.nativeAdmissionId.isNullOrEmpty()
            }.groupBy { it.nativeAdmissionId }
    return map { row ->
        val matching =
            saved[row.nativeAdmissionId]?.singleOrNull {
                row.role == "assistant" &&
                    row.plainText.isNotBlank() &&
                    it.plainText.trim() == row.plainText.trim() &&
                    (row.serverId == null || it.serverId == row.serverId)
            }
        if (matching == null || row.parts.none { it.isUnsavedReplyNote() }) {
            row
        } else {
            row.copy(
                serverId = matching.serverId,
                parts =
                    row.parts.filterNot {
                        it.isUnsavedReplyNote()
                    },
            )
        }
    }
}

private fun Part.isUnsavedReplyNote() =
    this is Part.Note &&
        (text == ReplyStorageIssue.Unsaved.notice || text == ReplyStorageIssue.DiskFull.notice)
