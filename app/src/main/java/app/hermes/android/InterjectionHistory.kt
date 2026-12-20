package app.hermes.android

internal data class NativeHistoryUpdate(
    val local: List<ChatMsg>,
    val tools: Map<Long, Part.Tool>,
) {
    /** Trust the new server result. Only the display state and verified live failure carry over. */
    fun restoreTool(row: ChatMsg): ChatMsg {
        val known = tools[row.serverId] ?: return row
        val actual = row.parts.singleOrNull() as? Part.Tool ?: return row
        if (!actual.matchesCall(known) || actual.serverMessageId != row.serverId) return row
        val placed =
            actual.copy(
                failed = known.failed || actual.failed,
                status = if (known.failed) known.status else actual.status,
                open = known.open,
                displayRevision = known.displayRevision,
                durationMs = actual.durationMs.takeIf { it > 0L } ?: known.durationMs,
            )
        return if (placed == actual) row else row.copy(parts = listOf(placed))
    }
}

private fun Part.Tool.matchesCall(other: Part.Tool): Boolean = callId.isNotBlank() && callId == other.callId && name == other.name

/**
 * A physical row can cover multiple accepted steers from the same tool batch. Consume only an
 * exact ordered partition of the echoes. Matching one prefix must never retire a later echo.
 */
private fun List<ChatMsg>.coversSteers(
    waiting: List<ChatMsg>,
    admission: String,
    floor: Long,
): Boolean {
    if (size > waiting.size) return false
    var next = 0
    var previous = floor
    for (row in this) {
        val id = row.serverId ?: return false
        if (id <= previous ||
            row.role != "user" ||
            row.interjectionLabel != INTERJECT_LABEL ||
            row.nativeAdmissionId?.let { it != admission } == true ||
            row.partialUserInput
        ) {
            return false
        }
        previous = id
        val expected = row.plainText.trim()
        val batch = SteerBatch()
        var matched = false
        while (next < waiting.size) {
            val echo = waiting[next++]
            if (id <= (echo.interjectionAfterRow ?: 0L) ||
                echo.interjectionLabel != INTERJECT_LABEL ||
                echo.replyTo != row.replyTo ||
                echo.partialUserInput
            ) {
                return false
            }
            val text = echo.plainText.trim()
            if (echo.inputFilesDigest != null) {
                val digest = echo.inputFilesDigest.verifiedSteerDigest() ?: return false
                batch.addImages(digest, text.isNotEmpty())
            } else if (text.isEmpty() ||
                echo.hasHiddenOriginalAttachments ||
                echo.attachmentIds.isNotEmpty() ||
                echo.attachmentNames.isNotEmpty()
            ) {
                return false
            }
            batch.addText(text)
            if (batch.text.length > expected.length) return false
            if (batch.text.length == expected.length && expected.contentEquals(batch.text)) {
                val digest = batch.digest()
                if (digest == row.inputFilesDigest &&
                    (
                        digest != null ||
                            !row.hasHiddenOriginalAttachments &&
                            row.attachmentNames.isEmpty() &&
                            row.attachmentIds.isEmpty()
                    )
                ) {
                    matched = true
                    break
                }
            }
        }
        if (!matched) return false
    }
    return next == waiting.size
}

/**
 * The live reply combines commentary and tools which Hermes persists as separate rows. Only match
 * between the same confirmed question and answer. Only consumed batches have a physical row.
 */
internal fun List<ChatMsg>.matchNativeTurns(rows: List<ChatMsg>): NativeHistoryUpdate {
    if (rows.isEmpty() || isEmpty()) return NativeHistoryUpdate(this, emptyMap())
    val tools = mutableMapOf<Long, Part.Tool>()
    for (item in this) {
        val id = item.serverId ?: continue
        val step = item.parts.singleOrNull() as? Part.Tool ?: continue
        if (id == step.serverMessageId) tools[id] = step
    }
    val echoes = filter { it.localInterjectionOf != null }.groupBy { it.localInterjectionOf }
    val anchors = filter { it.serverId != null && !it.nativeAdmissionId.isNullOrBlank() }.groupBy { it.nativeAdmissionId }
    if (anchors.isEmpty()) return NativeHistoryUpdate(this, tools)
    val positions = rows.indices.associateBy { rows[it].serverId }
    val matched = mutableMapOf<String, ChatMsg>()
    for ((admission, bounds) in anchors) {
        val waiting = echoes[admission].orEmpty()
        if (admission.isNullOrBlank() || waiting.any { it.role != "user" || it.serverId != null || it.interjectionLabel == null }) continue
        val question = bounds.singleOrNull { it.role == "user" } ?: continue
        val reply = bounds.singleOrNull { it.role == "assistant" && it.completedReply && it.nativeFailure == null } ?: continue
        val start = positions[question.serverId] ?: continue
        val end = positions[reply.serverId] ?: continue
        if (end <= start ||
            rows[start].role != "user" ||
            rows[end].role != "assistant" ||
            !rows[end].completedReply ||
            rows[end].plainText.isBlank()
        ) {
            continue
        }
        val middle = rows.subList(start + 1, end)
        if (waiting.isEmpty() && middle.isEmpty()) continue
        val span = rows.subList(start, end + 1)
        val ids = span.mapNotNull { it.serverId }
        if (ids.size != span.size || ids.zipWithNext().any { (a, b) -> a >= b }) continue
        val confirmed = middle.filter { it.role == "user" }
        if (!confirmed.coversSteers(waiting, admission, ids.first())) continue

        val earlier = middle.flatMap { it.parts }.toMutableList()
        val extra =
            reply.parts.filterNot { part ->
                val index =
                    earlier.indexOfFirst { candidate ->
                        when (part) {
                            is Part.Tool -> candidate is Part.Tool && part.matchesCall(candidate)
                            is Part.Reasoning -> candidate is Part.Reasoning && candidate.text == part.text
                            is Part.Interim -> candidate is Part.Interim && candidate.text.trim() == part.text.trim()
                            else -> false
                        }
                    }
                if (index < 0) return@filterNot false
                val old = earlier.removeAt(index)
                if (old is Part.Tool && part is Part.Tool) old.serverMessageId?.let { tools[it] = part }
                true
            }
        if (waiting.isEmpty() && extra.size == reply.parts.size) continue
        matched[admission] = rows[end].copy(parts = rows[end].parts.withRecoveredProcess(extra), nativeAdmissionId = admission)
    }
    if (matched.isEmpty()) return NativeHistoryUpdate(this, tools)
    val remaining =
        mapNotNull { item ->
            val replacement = matched[item.nativeAdmissionId]
            when {
                item.localInterjectionOf in matched -> null
                replacement != null && item.serverId == replacement.serverId -> replacement
                else -> item
            }
        }
    return NativeHistoryUpdate(remaining, tools)
}

/** Retire only an entire ordered group of acknowledged steers in this question's interval. */
internal fun List<ChatMsg>.withoutConsumedSteers(admission: String, question: ChatMsg): List<ChatMsg> {
    val questionId = question.serverId ?: return this
    if (admission.isBlank()) return this
    val start = indexOfFirst { it.serverId == questionId && it.role == "user" }
    if (start < 0) return this
    val tail = subList(start + 1, size)
    val waiting = tail.filter { it.localInterjectionOf == admission }
    if (waiting.isEmpty() || waiting.any { it.role != "user" || it.serverId != null || it.interjectionLabel != INTERJECT_LABEL }) return this
    val floor = maxOf(questionId, waiting.first().interjectionAfterRow ?: 0L)
    val saved = tail.filter { it.role == "user" && (it.serverId ?: 0L) > floor }
    if (!saved.coversSteers(waiting, admission, floor)) return this
    return filterIndexed { i, row -> i <= start || row.localInterjectionOf != admission }
}
