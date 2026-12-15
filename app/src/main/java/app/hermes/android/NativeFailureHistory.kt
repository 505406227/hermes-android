package app.hermes.android

/** A partial turn receipt can locate a failed reply without claiming any row as its final assistant message. */
data class NativeFailureHistory(
    val afterRowId: Long?,
    val generation: Long?,
    val superseded: Boolean = false,
    val beforeRowId: Long? = null,
    val persistedRowIds: List<Long> = emptyList(),
)

internal fun LiveTurn.failureHistory(): NativeFailureHistory? {
    val stream = native ?: return null
    val result = stream.completion ?: return null
    if (stream.admissionId.isBlank() || result.status != "failed") return null
    return NativeFailureHistory(
        result.persistedRowIds.maxOrNull() ?: result.assistantRowId ?: result.userRowId,
        stream.generation,
        persistedRowIds = result.persistedRowIds,
    )
}

internal fun List<Part>.explainsFailure(detail: String): Boolean {
    val error = detail.trim()
    if (error.isEmpty()) return false
    return filterIsInstance<Part.Text>().any { part ->
        if (part.text.trim() == error) return@any true
        part.text.split("\n\n").any { paragraph ->
            val body = paragraph.trim()
            body == error ||
                (body.endsWith(error) && body.dropLast(error.length).trimEnd().lastOrNull() in listOf(':', '：'))
        }
    }
}

private fun ChatMsg.retireNativeFailure(beforeRowId: Long? = null): ChatMsg {
    val old = nativeFailure ?: return this
    val boundary = listOfNotNull(old.beforeRowId, beforeRowId).minOrNull()
    if (old.superseded && boundary == old.beforeRowId) return this
    val history = old.copy(superseded = true, beforeRowId = boundary)
    val retained =
        parts.mapNotNull { part ->
            when {
                part is Part.Note && part.replayGap -> null
                part is Part.Error && !part.retryable -> if (parts.explainsFailure(part.text)) null else Part.Note(part.text)
                else -> part
            }
        }
    return copy(parts = retained, nativeFailure = history)
}

internal fun List<ChatMsg>.advanceNativeFailures(
    admission: String,
    generation: Long?,
    beforeRowId: Long? = null,
): List<ChatMsg> {
    if (admission.isBlank() || none { it.nativeFailure != null }) return this
    return map { message ->
        val old = message.nativeFailure
        when {
            old == null || message.nativeAdmissionId == admission -> message
            generation != null && old.generation != null && generation < old.generation -> message
            beforeRowId != null && old.afterRowId != null && beforeRowId <= old.afterRowId -> message
            else -> message.retireNativeFailure(beforeRowId)
        }
    }
}

internal fun ChatMsg.authoritativeReplyOver(failed: ChatMsg): ChatMsg? {
    if (failed.nativeFailure == null || serverId == null || serverId != failed.serverId || role != "assistant") return null
    if (plainText.isBlank() ||
        failed.plainText == plainText ||
        failed.parts.filterIsInstance<Part.Text>().any { it.text == plainText }
    ) {
        return null
    }
    return copy(parts = parts.withRecoveredProcess(failed.parts), nativeAdmissionId = failed.nativeAdmissionId)
}

internal fun List<Part>.withRecoveredProcess(recorded: List<Part>): List<Part> {
    val result = toMutableList()
    var cursor = 0
    for (part in recorded) {
        if (part !is Part.Tool && part !is Part.Subagent && part !is Part.Reasoning && part !is Part.Interim) continue
        val match =
            result.indexOfFirst { other ->
                part == other ||
                    when {
                        part is Part.Tool && other is Part.Tool -> part.callId.isNotBlank() && part.callId == other.callId
                        part is Part.Subagent && other is Part.Subagent ->
                            part.subagentId.isNotBlank() &&
                                part.subagentId == other.subagentId
                        part is Part.Reasoning && other is Part.Reasoning -> part.text == other.text
                        else -> false
                    }
            }
        if (match >= 0) cursor = match + 1 else result.add(cursor++, part)
    }
    return result
}

internal fun List<ChatMsg>.commitAssistant(message: ChatMsg): List<ChatMsg> {
    val physical = indexOfFirst { it.role == "assistant" && message.serverId != null && message.serverId == it.serverId }
    val claims =
        indices.filter { index ->
            val old = this[index]
            old.nativeFailure != null && !message.nativeAdmissionId.isNullOrBlank() && old.nativeAdmissionId == message.nativeAdmissionId
        }
    if (physical < 0 && claims.isEmpty()) return (this + message).positionNativeFailures(this)
    val at = if (physical >= 0) physical else claims.first()
    val old = this[at]
    val retired = claims.mapNotNull { this[it].nativeFailure }.firstOrNull { it.superseded }
    val next =
        when {
            message.nativeFailure == null && claims.isNotEmpty() -> {
                val retained = (listOfNotNull(physical.takeIf { it >= 0 }) + claims).distinct().flatMap { this[it].parts }
                message.copy(parts = message.parts.withRecoveredProcess(retained))
            }
            message.nativeFailure != null && old.nativeFailure == null -> old.authoritativeReplyOver(message) ?: message
            message.nativeFailure != null && retired != null -> message.retireNativeFailure(retired.beforeRowId)
            else -> message
        }
    return mapIndexedNotNull { index, existing ->
        when {
            index == at -> next
            index in claims -> null
            else -> existing
        }
    }.positionNativeFailures(this)
}

/** Keep an unpersisted failure by its own committed rows when newer pages arrive. */
internal fun List<ChatMsg>.positionNativeFailures(previous: List<ChatMsg>): List<ChatMsg> {
    if (none { it.nativeFailure != null }) return this
    val placed = toMutableList()
    for (message in asReversed()) {
        val failure = message.nativeFailure ?: continue
        val floor = failure.afterRowId ?: message.serverId
        val nextQuestion = floor?.let { id -> firstOrNull { it.role == "user" && (it.serverId ?: 0L) > id }?.serverId }
        val display = if (nextQuestion != null) message.retireNativeFailure(nextQuestion) else message
        val at = placed.indexOfFirst { it === message }
        if (at < 0) continue // An earlier match already reconciled this physical row.
        placed[at] = display
        if (message.serverId != null) continue
        val ids = failure.persistedRowIds.ifEmpty { listOfNotNull(failure.afterRowId) }
        val matchingRow =
            placed.singleOrNull { row ->
                row.role == "assistant" &&
                    row.serverId in ids &&
                    (row.nativeAdmissionId == null || row.nativeAdmissionId == message.nativeAdmissionId) &&
                    row.plainText.isNotBlank() &&
                    row.plainText == message.plainText
            }
        if (matchingRow != null) {
            val remote = placed.indexOfFirst { it === matchingRow }
            placed[remote] =
                matchingRow.copy(
                    parts = display.parts.withRecoveredProcess(matchingRow.parts),
                    nativeAdmissionId = display.nativeAdmissionId,
                    completedReply = false,
                    nativeFailure = display.nativeFailure,
                )
            placed.removeAt(at)
            continue
        }
        val oldIndex = previous.indexOfFirst { it.role == "assistant" && it.nativeAdmissionId == message.nativeAdmissionId }
        val left = floor ?: previous.take(oldIndex.coerceAtLeast(0)).lastOrNull { it.serverId != null }?.serverId
        val right =
            display.nativeFailure?.beforeRowId
                ?: if (oldIndex >= 0) previous.drop(oldIndex + 1).firstNotNullOfOrNull { it.serverId } else null
        if (left == null && right == null) continue
        val echo = placed.firstOrNull { it.role == "user" && it.serverId == null && it.nativeAdmissionId == message.nativeAdmissionId }
        placed.removeAt(at)
        if (echo != null) placed.remove(echo)
        val before = right?.let { id -> placed.indexOfFirst { it.serverId?.let { row -> row >= id } == true } } ?: -1
        val after = left?.let { id -> placed.indexOfLast { it.serverId?.let { row -> row <= id } == true } } ?: -1
        val index =
            when {
                after >= 0 -> after + 1
                before >= 0 -> before
                left != null && placed.any { (it.serverId ?: 0L) > left } -> 0
                else -> at.coerceAtMost(placed.size)
            }
        placed.addAll(index, listOfNotNull(echo, display))
    }
    return placed
}
