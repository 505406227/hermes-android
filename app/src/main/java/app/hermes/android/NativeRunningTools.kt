package app.hermes.android

/** Only merge a unique stored call and a unique replay of that call within the current turn. */
internal fun List<ChatMsg>.runningTools(
    stream: NativeTurnStream?,
    live: List<Part.Tool>,
): Map<String, Part.Tool> {
    if (stream == null || stream.inputQueued || live.isEmpty() || isEmpty()) return emptyMap()
    val start = indexOfLast { it.role == "user" && it.interjectionLabel == null }
    if (start < 0 || this[start].serverId == null) return emptyMap()
    if (stream.userMessage != null) {
        if (!stream.ownsInput(this[start])) return emptyMap()
    } else if (stream.admissionId.isBlank() || this[start].nativeAdmissionId?.let { it != stream.admissionId } == true) {
        return emptyMap()
    }
    val confirmed = stream.confirmedInputRow ?: stream.projectedRowId
    if (confirmed != null && this[start].serverId != confirmed) return emptyMap()
    if (confirmed == null && answeredAfter(start)) return emptyMap()
    return matchingToolRows(start, live)
}

internal fun List<ChatMsg>.answeredAfter(start: Int): Boolean =
    subList(start + 1, size).any { it.role == "assistant" && it.serverId != null && it.completedReply && it.plainText.isNotBlank() }

internal fun List<ChatMsg>.matchingToolRows(
    start: Int,
    live: List<Part.Tool>,
): Map<String, Part.Tool> {
    val calls = live.groupBy { it.callId }
    val seen = mutableSetOf<String>()
    val matches = mutableMapOf<String, Part.Tool>()
    for (i in start + 1 until size) {
        val row = this[i]
        val stored = row.parts.singleOrNull() as? Part.Tool ?: continue
        val id = stored.callId
        if (row.serverId == null || row.serverId <= (this[start].serverId ?: 0L) || row.serverId != stored.serverMessageId) continue
        if (id.isBlank() || id == "msg:${row.serverId}") continue
        val current = calls[id]?.singleOrNull() ?: continue
        if (!seen.add(id)) {
            matches.remove(id)
        } else if (current.name == stored.name && current.name.isNotBlank()) {
            matches[id] = stored.withRunningTool(current)
        }
    }
    return matches
}

private fun Part.Tool.withRunningTool(current: Part.Tool): Part.Tool {
    val preferLive = (result.isBlank() || truncated) && current.result.length > result.length
    val failed = toolIsFailed(this) || toolIsFailed(current)
    val mergedStatus =
        when {
            status.equals("paused", ignoreCase = true) || current.status.equals("paused", ignoreCase = true) -> "paused"
            failed -> "failed"
            status.equals("declined", ignoreCase = true) || current.status.equals("declined", ignoreCase = true) -> "declined"
            else -> status
        }
    return copy(
        result = if (preferLive) current.result else result,
        preview = current.preview.ifBlank { preview },
        device = current.device ?: device,
        deviceTurn = current.deviceTurn ?: deviceTurn,
        durationMs = durationMs.takeIf { it > 0L } ?: current.durationMs,
        status = mergedStatus,
        failed = failed,
        open = current.open,
        displayRevision = current.displayRevision,
    )
}

/** The stored copy keeps its physical position and full-output handle, even across a steer. */
internal fun ChatMsg.withRunningTools(matches: Map<String, Part.Tool>): ChatMsg {
    val stored = parts.singleOrNull() as? Part.Tool ?: return this
    val resolved = matches[stored.callId] ?: return this
    return if (resolved.serverMessageId == serverId) {
        copy(parts = listOf(resolved))
    } else {
        this
    }
}

internal fun List<ChatMsg>.settleRunningTools(matches: Map<String, Part.Tool>): List<ChatMsg> =
    if (matches.isEmpty()) {
        this
    } else {
        map { it.withRunningTools(matches) }
    }

internal fun List<SubagentTimelineMessage>.showRunningTools(matches: Map<String, Part.Tool>): List<SubagentTimelineMessage> =
    if (matches.isEmpty()) {
        this
    } else {
        map { row ->
            val merged = if (row.historyIndex == null) row.message else row.message.withRunningTools(matches)
            if (merged === row.message) row else row.copy(message = merged)
        }
    }

/** Only project the UI. Approval, text reveal and disclosure callbacks still use LiveTurn.parts indexes. */
internal class LivePartProjection(
    source: List<Part>,
    stored: Map<String, Part.Tool>,
) {
    private val kept =
        if (stored.isEmpty()) {
            null
        } else {
            source.indices.filterNot { index ->
                val tool = source[index] as? Part.Tool
                tool != null && stored[tool.callId]?.name == tool.name
            }
        }
    val parts = kept?.map { source[it] } ?: source

    fun sourceIndex(index: Int): Int = kept?.get(index) ?: index
}
