package app.hermes.android

import org.json.JSONObject

/** Read the server boundary only before the first submit; a resume may already contain this turn. */
internal fun NativeCheckpoint.beforeSubmit(snapshot: JSONObject): NativeCheckpoint {
    if (maybeAccepted || admissionId.isNotBlank() || snapshot.optBoolean("messages_omitted")) return this
    val list = snapshot.optJSONArray("messages") ?: return this
    val edge = (0 until list.length()).mapNotNull { list.optJSONObject(it)?.nativeInteger("row_id") }.maxOrNull()
        ?: if (list.length() == 0 && snapshot.nativeInteger("message_count") == 0L) 0L else return this
    return if (edge > (inputAfterRow ?: -1L)) copy(inputAfterRow = edge) else this
}

/** A pending submission belongs to one session and has a different key even for an identical resend. */
internal fun ChatMsg.isLocalCopyOf(input: ChatMsg?): Boolean =
    this === input || (role == "user" && serverId == null && localSubmissionId != null && localSubmissionId == input?.localSubmissionId)

/** Only compare upload identities. Two images or documents can have the same name and caption. */
internal fun inputFilesDigest(files: List<String>, images: List<RetainedImage>): String? {
    if (files.isEmpty() && images.isEmpty()) return null
    return phoneTextDigest(buildString {
        for (ref in files) {
            val path = ref.removePrefix("@file:").trim().trim('`', '"', '\'')
            append("f").append(path.length).append(':').append(path)
        }
        for (image in images) append("i").append(image.sha256).append('/').append(image.upload).append('\n')
    })
}

internal fun NativeCheckpoint.uploadDigest(): String? {
    if (uploads.damaged || uploads.inFlight.isNotEmpty() || uploads.receipts.size != attachments.size) return null
    val files = uploads.receipts.filter { it.imageMime == null }.map { it.reference }
    val images = uploads.receipts.filter { it.imageMime != null }.map {
        RetainedImage(it.imageDigest ?: return null, it.reference.substringAfterLast('/').substringAfterLast('\\'))
    }
    return inputFilesDigest(files, images)
}

internal fun ChatMsg.sameInputKind(other: ChatMsg): Boolean {
    if (role != "user") return true
    if (replyTo != other.replyTo) return false
    if (interjectionLabel != other.interjectionLabel) return false
    if (inputFilesDigest != null || other.inputFilesDigest != null) return inputFilesDigest != null && inputFilesDigest == other.inputFilesDigest
    if (hasHiddenOriginalAttachments || other.hasHiddenOriginalAttachments) return false
    if (attachmentIds.isEmpty() && other.attachmentIds.isEmpty()) return attachmentNames.isEmpty() && other.attachmentNames.isEmpty()
    return attachmentIds.all { it.isNotBlank() } && attachmentIds == other.attachmentIds
}

/** Survives the interval between clearing the send checkpoint and settling the last words. */
internal data class NativeInputEvidence(
    val afterRow: Long?,
    val acceptedDesktop: Boolean,
    val filesDigest: String?,
    val submittedText: Set<String>,
)

private fun NativeCheckpoint.inputEvidence(text: String): NativeInputEvidence {
    val digest = uploadDigest()
    return NativeInputEvidence(inputAfterRow, plainDesktop && maybeAccepted, digest, buildSet {
        add(text.trim())
        if (digest != null) add(submitParams("", text, "", false).getString("text").trim())
    })
}

/** Only an acknowledged, open turn can adopt a row in the absence of a receipt row ID. */
private fun SessionState.runningInputRow(turn: LiveTurn, stream: NativeTurnStream, user: ChatMsg): Long? {
    val evidence = stream.inputEvidence ?: return null
    if (stream.inputQueued || (stream.admissionId.isBlank() && !evidence.acceptedDesktop)) return null
    val index = messages.indexOfLast { it.role == "user" && it.serverId != null && it.interjectionLabel == null }
    if (index < 0) return null
    val question = messages[index]
    val id = question.serverId ?: return null
    if (question.nativeAdmissionId != null && question.nativeAdmissionId != stream.admissionId) return null
    if (evidence.afterRow != null && id <= evidence.afterRow) return null
    val local = if (evidence.filesDigest == null) user else user.copy(inputFilesDigest = evidence.filesDigest)
    if (!local.sameInputKind(question)) return null
    val text = question.plainText.trim()
    if (text != user.plainText.trim() && text !in evidence.submittedText) return null
    if (id == stream.projectedRowId) return id
    // Providers may reuse call IDs in later rounds. Never use a completed answer's tool.
    if (messages.answeredAfter(index)) return null
    val calls = turn.parts.filterIsInstance<Part.Tool>()
    if (calls.isNotEmpty() && messages.matchingToolRows(index, calls).isNotEmpty()) return id
    // A history fetch can beat the event which takes this input out of the queue. Only a
    // unique call above may supersede that observation. The pre-submit boundary never moves.
    val floor = stream.queuedThroughRow ?: evidence.afterRow
    if (floor != null) {
        if (id <= floor || (0 until index).any { i ->
                val earlier = messages[i]
                earlier.role == "user" && (earlier.serverId ?: 0L) > floor && earlier.interjectionLabel == null
            }
        ) return null
        return id
    }
    if (question.sentAt <= 0L || user.sentAt <= 0L) return null
    return id.takeIf { question.sentAt - user.sentAt in -ECHO_TS_SKEW_MS..ECHO_SENT_AT_WINDOW_MS }
}

/** Called for either arrival order: cached/fresh history first, or the admission/replay first. */
internal fun SessionState.reconcileLiveInput(evicted: Set<Long> = emptySet()) {
    if (previewUnavailable) return
    val turn = live ?: return
    val stream = turn.native ?: return
    val user = stream.userMessage ?: return // A turn started on another device has no local echo.
    if (stream.inputQueued && stream.queueConfirmed) {
        // A persisted "queued" can be out of date. Only advance the boundary on a fresh receipt.
        val latest = messages.lastOrNull { it.role == "user" && it.serverId != null }?.serverId
        val previous = stream.queuedThroughRow ?: nativePending?.inputAfterRow ?: 0L
        if (latest != null && latest > previous) stream.queuedThroughRow = latest
    }
    nativePending?.let { stream.inputEvidence = it.inputEvidence(pendingText) }
    stream.rememberHiddenRows(evicted, messages)
    if (stream.hiddenInputRow != null) {
        messages = messages.filterNot { it.isLocalCopyOf(user) }
        return
    }
    val row = stream.confirmedInputRow ?: runningInputRow(turn, stream, user)
    val stored = row?.let { id -> messages.firstOrNull { it.serverId == id && it.role == "user" } }
    stream.projectedRowId = stored?.serverId
    if (stored != null) {
        val retainFiles = stored.inputFilesDigest != null && stored.inputFilesDigest == stream.inputEvidence?.filesDigest
        val replacement = if (retainFiles) {
            stored.copy(attachmentIds = user.attachmentIds, attachmentNames = user.attachmentNames)
        } else stored
        messages = messages.mapNotNull {
            when {
                it.isLocalCopyOf(user) -> null
                it === stored -> replacement
                else -> it
            }
        }.withoutConsumedSteers(stream.admissionId, replacement)
    } else if (nativePending != null && messages.none { it.isLocalCopyOf(user) }) {
        messages = messages + user
    }
}

/**
 * A cached preview or an incomplete page can briefly lack the pending question.
 * Keep it in the conversation as the original user row, including files and references.
 * Project after matching search results, without shifting the history's physical indexes.
 */
internal fun List<SubagentTimelineMessage>.withLiveInput(stream: NativeTurnStream?): List<SubagentTimelineMessage> {
    val user = stream?.userMessage ?: return this
    if (stream.hiddenInputRow != null) return filterNot { stream.ownsInput(it.message) }
    val id = stream.confirmedInputRow ?: stream.projectedRowId
    val local = indexOfFirst { it.message.isLocalCopyOf(user) }
    if (id != null && any { it.message.role == "user" && it.message.serverId == id }) {
        return if (local < 0) this else filterNot { it.message.isLocalCopyOf(user) }
    }
    // Rejected submissions may have already returned to the composer.
    if (local < 0 && stream.completion?.status == "failed" && stream.admissionId.isBlank() && id == null) return this
    val before = indexOfFirst {
        val message = it.message
        (id != null && (message.serverId ?: 0L) > id) ||
            (!stream.inputQueued && stream.admissionId.isNotBlank() && message.localInterjectionOf == stream.admissionId)
    }
    if (local >= 0 && (before < 0 || local < before)) return this
    return toMutableList().apply {
        val echo = if (local >= 0) removeAt(local) else SubagentTimelineMessage(user)
        add(if (before < 0) size else before, echo)
    }
}

/** Settle to the physical row once the receipt arrives. Never infer a server ID from text. */
internal fun List<ChatMsg>.commitInput(stream: NativeTurnStream): List<ChatMsg> {
    val user = stream.userMessage ?: return this
    val row = stream.confirmedInputRow
    if (stream.hiddenInputRow != null && (row == null || row == stream.hiddenInputRow)) return filterNot { it.isLocalCopyOf(user) }
    val admission = stream.admissionId.ifBlank { null }
    if (row != null && any { it.role == "user" && it.serverId == row }) {
        return mapNotNull {
            when {
                it.isLocalCopyOf(user) -> null
                it.role == "user" && it.serverId == row -> it.copy(nativeAdmissionId = admission)
                else -> it
            }
        }
    }
    val committed = user.copy(serverId = row, nativeAdmissionId = admission, localSubmissionId = null)
    if (row == null) {
        if (none(stream::ownsInput) && (admission != null || stream.completion?.status == "completed")) return this + committed
        return map { if (it.isLocalCopyOf(user)) committed else it }
    }
    // The question can be on the next page while its tools already occupy the latest page.
    val at = indexOfFirst { it.isLocalCopyOf(user) || (it.serverId ?: 0L) > row }
    if (at < 0) return this + committed
    return filterNot { it.isLocalCopyOf(user) }.toMutableList().apply { add(at, committed) }
}
