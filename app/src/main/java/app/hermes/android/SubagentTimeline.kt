package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject

private val terminalSubagentStatuses = setOf("completed", "failed", "error", "timeout", "interrupted", "cancelled")

internal fun Part.Subagent.isTerminalSubagent(): Boolean = status in terminalSubagentStatuses

internal fun Part.Subagent.nativeTrackingTarget(): NativeSubagentTarget =
    NativeSubagentTarget(sourceSubagentId, delegationId, if (delegationId.isNotBlank()) taskIndex else null, childSessionId)

internal fun Part.Subagent.matchesNativeSubagent(payload: JSONObject): Boolean =
    nativeTrackingTarget().matches(payload.nativeSubagentTarget())

internal fun updateSubagentPart(
    type: String,
    payload: JSONObject,
    old: Part.Subagent?,
): Part.Subagent? {
    if (old?.isTerminalSubagent() == true) return old
    val info = readSubagent(payload)
    val delegation = info.delegationId.takeIf { payload.optInt("task_index", -1) >= 0 }.orEmpty()
    val id =
        old?.subagentId ?: info.subagentId.ifBlank {
            delegation.takeIf { it.isNotBlank() }?.let { "$it:${info.taskIndex}" }.orEmpty()
        }
    if (id.isBlank()) return null
    val status =
        when (type) {
            "subagent.spawn_requested" -> old?.status ?: "queued"
            "subagent.complete" -> info.status.takeIf { it in terminalSubagentStatuses } ?: old?.status ?: return null
            else -> "running"
        }
    val tail = payload.optJSONArray("output_tail")
    val output =
        (0 until (tail?.length() ?: 0))
            .mapNotNull { tail?.optJSONObject(it) }
            .joinToString("\n") { it.clean("tool") + " " + it.nativeText("preview") }
    return info.copy(subagentId = id).toPart().copy(
        childSessionId = info.childSessionId ?: old?.childSessionId,
        goal = info.goal.ifBlank { old?.goal.orEmpty() },
        model = info.model ?: old?.model,
        status = status,
        preview =
            if (type == "subagent.thinking") {
                old?.preview.orEmpty()
            } else {
                payload.nativeText("text").ifBlank { old?.preview.orEmpty() }
            },
        summary = info.summary.ifBlank { old?.summary.orEmpty() },
        currentTool =
            if (type == "subagent.tool" || type == "subagent.progress") {
                payload.clean("tool_name").ifBlank { old?.currentTool.orEmpty() }
            } else {
                old?.currentTool.orEmpty()
            },
        toolCount = maxOf(info.toolCount, old?.toolCount ?: 0),
        filesRead = info.filesRead.ifEmpty { old?.filesRead.orEmpty() },
        filesWritten = info.filesWritten.ifEmpty { old?.filesWritten.orEmpty() },
        taskCount = info.taskCount.takeIf { it > 0 } ?: old?.taskCount ?: 0,
        durationSeconds = info.durationSeconds.takeIf { it > 0 } ?: old?.durationSeconds ?: 0.0,
        inputTokens = info.inputTokens.takeIf { it > 0 } ?: old?.inputTokens ?: 0,
        outputTokens = info.outputTokens.takeIf { it > 0 } ?: old?.outputTokens ?: 0,
        reasoningTokens = info.reasoningTokens.takeIf { it > 0 } ?: old?.reasoningTokens ?: 0,
        apiCalls = info.apiCalls.takeIf { it > 0 } ?: old?.apiCalls ?: 0,
        costUsd = info.costUsd.takeIf { it > 0 && it.isFinite() } ?: old?.costUsd ?: 0.0,
        outputTail = output.ifBlank { info.outputTail.ifBlank { old?.outputTail.orEmpty() } },
        reasoning = old?.reasoning.orEmpty() + if (type == "subagent.thinking") payload.nativeText("text") else "",
        sourceSubagentId = info.subagentId.ifBlank { old?.sourceSubagentId.orEmpty() },
        delegationId = delegation.ifBlank { old?.delegationId.orEmpty() },
        taskIndex = payload.optInt("task_index", old?.taskIndex ?: 0),
        parentSubagentId = info.parentId.ifBlank { old?.parentSubagentId.orEmpty() },
    )
}

internal data class RetainedSubagentTurn(
    val admissionId: String,
    val executionGeneration: Long?,
    val startedAt: Long,
    val cursor: NativeSubagentCursor,
    val cards: List<Part.Subagent>,
    val parentFinished: Boolean = false,
    val assistantRowId: Long? = null,
    val userRowId: Long? = null,
) {
    fun hasActiveCards(): Boolean = cards.any { !it.isTerminalSubagent() }
}

internal data class SavedSubagents(
    val cursor: NativeSubagentCursor?,
    val turns: List<RetainedSubagentTurn>,
)

private fun NativeSubagentCursor.toJson(): JSONObject = JSONObject().put("epoch", epoch).put("seq", sequence)

private fun JSONObject.readSubagentCursor(): NativeSubagentCursor? {
    val epoch = clean("epoch")
    val sequence = optLong("seq", -1L)
    return if (epoch.isBlank() || sequence < 0L) null else NativeSubagentCursor(epoch, sequence)
}

internal fun SavedSubagents.encode(): JSONObject {
    val records = JSONArray()
    for (turn in turns) {
        val cards = JSONArray()
        turn.cards.forEach { cards.put(it.toSavedJson()) }
        records.put(
            JSONObject()
                .put("admission", turn.admissionId)
                .put("generation", turn.executionGeneration)
                .put("startedAt", turn.startedAt)
                .put("cursor", turn.cursor.toJson())
                .put("parentFinished", turn.parentFinished)
                .put("assistantRow", turn.assistantRowId)
                .put("userRow", turn.userRowId)
                .put("cards", cards),
        )
    }
    return JSONObject().put("cursor", cursor?.toJson()).put("turns", records)
}

internal fun decodeSavedSubagents(value: JSONObject): SavedSubagents? {
    val turns = value.optJSONArray("turns") ?: return null
    val records =
        (0 until turns.length())
            .mapNotNull { turns.optJSONObject(it)?.readSavedSubagentTurn() }
            .distinctBy(RetainedSubagentTurn::admissionId)
    if (records.isEmpty()) return null
    return SavedSubagents(value.optJSONObject("cursor")?.readSubagentCursor(), records)
}

private fun JSONObject.readSavedSubagentTurn(): RetainedSubagentTurn? {
    val id = clean("admission").takeIf { it.isNotBlank() } ?: return null
    val cursor = optJSONObject("cursor")?.readSubagentCursor() ?: return null
    val rows = optJSONArray("cards") ?: return null
    val cards = (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.readSavedSubagent() }
    if (cards.isEmpty()) return null
    return RetainedSubagentTurn(
        id,
        optLong("generation", -1L).takeIf { it >= 0L },
        optLong("startedAt"),
        cursor,
        cards,
        optBoolean("parentFinished"),
        optLong("assistantRow").takeIf { it > 0L },
        optLong("userRow").takeIf { it > 0L },
    )
}

/** Persist the stable identity and card summary. Full process text stays in memory. */
private fun Part.Subagent.toSavedJson(): JSONObject =
    JSONObject()
        .put("id", subagentId)
        .put("sourceId", sourceSubagentId)
        .put("delegation", delegationId)
        .put("parentId", parentSubagentId)
        .put("childSession", childSessionId)
        .put("goal", goal)
        .put("index", taskIndex)
        .put("count", taskCount)
        .put("model", model)
        .put("status", status)
        .put("summary", summary)
        .put("currentTool", currentTool)
        .put("toolCount", toolCount)
        .put("duration", durationSeconds.takeIf { it.isFinite() })

private fun JSONObject.readSavedSubagent(): Part.Subagent? {
    val id = clean("id").takeIf { it.isNotBlank() } ?: return null
    val sourceId = clean("sourceId")
    val delegation = clean("delegation")
    if (sourceId.isBlank() && delegation.isBlank()) return null
    val savedStatus = clean("status").takeIf { it.isNotBlank() } ?: return null
    return SubagentInfo(
        subagentId = id,
        childSessionId = clean("childSession").ifBlank { null },
        goal = nativeText("goal"),
        taskIndex = optInt("index"),
        taskCount = optInt("count"),
        model = clean("model").ifBlank { null },
        status = savedStatus,
        preview = "",
        toolCount = optInt("toolCount"),
        summary = nativeText("summary"),
        durationSeconds = optDouble("duration", 0.0),
    ).toPart().copy(
        sourceSubagentId = sourceId,
        delegationId = delegation,
        parentSubagentId = clean("parentId"),
        currentTool = clean("currentTool"),
    )
}

internal fun Part.Subagent.hasTrackingIdentity(): Boolean = nativeTrackingTarget().trackable

internal fun needsSubagentSave(
    before: List<Part.Subagent>,
    after: List<Part.Subagent>,
): Boolean {
    fun durableState(cards: List<Part.Subagent>) =
        cards.map {
            Triple(it.sourceSubagentId.ifBlank { it.subagentId }, it.status, it.summary)
        }
    return durableState(before) != durableState(after)
}

internal fun rewindSubagentCursor(
    current: NativeSubagentCursor?,
    next: NativeSubagentCursor,
): NativeSubagentCursor =
    when {
        current == null -> next
        current.epoch != next.epoch -> current // The observer detects the gap and recovers in the new epoch.
        current.sequence <= next.sequence -> current
        else -> next
    }

internal fun Part.Subagent.sameChild(other: Part.Subagent): Boolean = nativeTrackingTarget().matches(other.nativeTrackingTarget())

internal fun mergeSubagentCards(
    older: List<Part.Subagent>,
    observed: List<Part.Subagent>,
): List<Part.Subagent> {
    val merged = older.toMutableList()
    for (card in observed) {
        val index = merged.indexOfFirst { it.sameChild(card) }
        if (index < 0) {
            merged.add(card)
        } else if (!merged[index].isTerminalSubagent() || card.isTerminalSubagent()) {
            merged[index] = card.copy(subagentId = merged[index].subagentId)
        }
    }
    return merged
}

internal fun List<RetainedSubagentTurn>.updateChildEvent(event: NativeEvent): List<RetainedSubagentTurn> {
    if (event.epoch.isBlank() || event.seq < 0L) return this
    val origins =
        indices.filter { index ->
            val turn = this[index]
            turn.parentFinished &&
                (event.admissionId.isBlank() || event.admissionId == turn.admissionId) &&
                (event.generation == null || event.generation == turn.executionGeneration) &&
                turn.cards.any { it.matchesNativeSubagent(event.payload) }
        }
    val index = origins.singleOrNull() ?: return this
    val turn = this[index]
    if (event.epoch == turn.cursor.epoch && event.seq <= turn.cursor.sequence) return this
    val position = turn.cards.indexOfFirst { it.matchesNativeSubagent(event.payload) }
    val card = turn.cards[position]
    val updated = updateSubagentPart(event.type, event.payload, card) ?: return this
    val cards = turn.cards.toMutableList().apply { set(position, updated) }
    return toMutableList().apply {
        set(index, turn.copy(cards = cards, cursor = NativeSubagentCursor(event.epoch, event.seq)))
    }
}

internal fun List<RetainedSubagentTurn>.watchTargets(): Set<NativeSubagentTarget> =
    filter { it.parentFinished }
        .flatMap { it.cards }
        .filter { it.hasTrackingIdentity() && !it.isTerminalSubagent() }
        .map(Part.Subagent::nativeTrackingTarget)
        .toSet()

internal fun LiveTurn.seedDispatchedSubagents(
    dispatches: List<NativeSubagentDispatch>,
    completedReply: Boolean = false,
) {
    val observedCount = parts.size
    for (dispatch in dispatches) {
        val target = dispatch.target
        val payload =
            JSONObject()
                .put("subagent_id", target.subagentId)
                .put("delegation_id", target.delegationId)
                .put("task_index", target.taskIndex)
                .put("goal", dispatch.goal)
        updateNativeSubagent("subagent.spawn_requested", payload)
    }
    if (!completedReply || parts.size == observedCount) return
    val observed = parts.take(observedCount)
    if (ChatMsg("assistant", observed).replyBodyForActions() != null) {
        // 回执补发的卡片属于最终答复之前的过程；流中实际观察到的片段保留原位。
        val recovered = parts.drop(observedCount).filterIsInstance<Part.Subagent>()
        parts = overlaySubagentParts(observed, recovered, beforeFinalBody = true)
    }
}

internal fun overlaySubagentParts(
    parts: List<Part>,
    cards: List<Part.Subagent>,
    beforeFinalBody: Boolean = false,
): List<Part> {
    val remaining = cards.toMutableList()
    val base =
        parts.map { part ->
            val index = if (part is Part.Subagent) remaining.indexOfFirst { it.sameChild(part) } else -1
            if (part is Part.Subagent && index >= 0) {
                remaining.removeAt(index).copy(subagentId = part.subagentId)
            } else {
                part
            }
        }
    if (remaining.isEmpty() || !beforeFinalBody) return base + remaining
    var body = base.indexOfLast { it is Part.Text && it.text.isNotBlank() }
    if (body < 0) return base + remaining
    while (body > 0 && base[body - 1] is Part.Text) body--
    return base.take(body) + remaining + base.drop(body)
}

internal data class SubagentTimelineMessage(
    val message: ChatMsg,
    val historyIndex: Int? = null,
    val admissionId: String? = null,
)

internal fun SubagentTimelineMessage.sourcePart(
    history: List<ChatMsg>,
    partIndex: Int,
): Pair<Int, Int>? {
    val index = historyIndex ?: return null
    val part = message.parts.getOrNull(partIndex) ?: return null

    fun sameRow(raw: ChatMsg): Boolean =
        raw === message ||
            (
                raw.role == message.role &&
                    if (raw.serverId != null && message.serverId != null) {
                        raw.serverId == message.serverId
                    } else {
                        !raw.nativeAdmissionId.isNullOrBlank() && raw.nativeAdmissionId == message.nativeAdmissionId
                    }
            )

    val row = if (history.getOrNull(index)?.let(::sameRow) == true) index else history.indexOfFirst(::sameRow)
    if (row < 0) return null
    val raw = history[row]
    if (raw === message) return row to partIndex
    val source =
        if (part is Part.Subagent) {
            raw.parts.withIndex().singleOrNull { (_, other) -> other === part || (other is Part.Subagent && other.sameChild(part)) }
        } else {
            // 投影只插入或替换子任务。普通 Part 按其在非子任务片段中的原始序号定位，重复内容也能区分。
            val ordinal = message.parts.take(partIndex).count { it !is Part.Subagent }
            raw.parts
                .withIndex()
                .filter { it.value !is Part.Subagent }
                .getOrNull(ordinal)
                ?.takeIf { it.value == part }
        }
    return source?.let { row to it.index }
}

private fun SubagentTimelineMessage.isBackgroundUpdate(): Boolean {
    if (message.delegationNoticePart() != null) return true
    return message.role == "assistant" && message.parts.isNotEmpty() && message.parts.all { it is Part.Subagent }
}

internal fun List<SubagentTimelineMessage>.followingConversation(): List<ChatMsg?> {
    val result = MutableList<ChatMsg?>(size) { null }
    var next: ChatMsg? = null
    for (index in indices.reversed()) {
        result[index] = next
        val row = this[index]
        if (row.message.role != DELEGATION_NOTICE_ROLE && !row.isBackgroundUpdate()) next = row.message
    }
    return result
}

internal sealed interface ReopenedTranscriptEnd {
    data object Latest : ReopenedTranscriptEnd

    data object EarlierPage : ReopenedTranscriptEnd

    data class Reply(
        val rowId: Long,
    ) : ReopenedTranscriptEnd
}

internal fun Part.isBackgroundFailure(): Boolean =
    when (this) {
        is Part.Subagent -> isTerminalSubagent() && status != "completed"
        is Part.DelegationNotice -> (failedCount ?: 0) > 0 || rawText.startsWith("[ASYNC DELEGATION TASK FAILED ", ignoreCase = true)
        else -> false
    }

/** Only verified background updates may follow the reply we show on opening. */
internal fun List<SubagentTimelineMessage>.reopenedEnd(): ReopenedTranscriptEnd {
    var background = false
    for (index in indices.reversed()) {
        val row = this[index]
        if (row.isBackgroundUpdate()) {
            if (row.message.parts.any(Part::isBackgroundFailure)) return ReopenedTranscriptEnd.Latest
            background = true
        } else {
            val id = row.message.serverId
            return if (background && row.historyIndex != null && id != null && row.message.replyBodyForActions() != null) {
                ReopenedTranscriptEnd.Reply(id)
            } else {
                ReopenedTranscriptEnd.Latest
            }
        }
    }
    return if (background) ReopenedTranscriptEnd.EarlierPage else ReopenedTranscriptEnd.Latest
}

internal fun subagentTimelineMessages(
    history: List<ChatMsg>,
    turns: List<RetainedSubagentTurn>,
    liveAdmissionId: String?,
    showUnanchored: Boolean = true,
): List<SubagentTimelineMessage> {
    val original = history.mapIndexed { index, message -> SubagentTimelineMessage(message, index) }.toMutableList()
    val orphaned = mutableListOf<SubagentTimelineMessage>()
    val afterUser = mutableMapOf<Int, MutableList<SubagentTimelineMessage>>()
    for (turn in turns) {
        if (!turn.parentFinished || turn.admissionId == liveAdmissionId) continue
        // Retain last server-confirmed card status while replay + subagent.list reconcile automatically;
        // never fabricate "unconfirmed" or assume completion on absence.
        val cards = turn.cards
        val assistant =
            history.indexOfFirst { message ->
                message.role == "assistant" &&
                    (
                        message.nativeAdmissionId?.let { it == turn.admissionId }
                            ?: (turn.assistantRowId != null && message.serverId == turn.assistantRowId)
                    )
            }
        if (assistant >= 0) {
            val row = original[assistant]
            original[assistant] =
                row.copy(
                    message =
                        row.message.copy(
                            parts =
                                overlaySubagentParts(
                                    row.message.parts,
                                    cards,
                                    beforeFinalBody =
                                        row.message.replyBodyForActions() != null,
                                ),
                        ),
                    admissionId = turn.admissionId,
                )
        } else {
            val user =
                history.indexOfFirst {
                    it.role == "user" && turn.userRowId != null && it.serverId == turn.userRowId
                }
            if (user < 0 && !showUnanchored) continue
            val message = ChatMsg("assistant", cards, sentAt = turn.startedAt)
            val entry = SubagentTimelineMessage(message, admissionId = turn.admissionId)
            if (user >= 0) afterUser.getOrPut(user) { mutableListOf() }.add(entry) else orphaned.add(entry)
        }
    }
    return orphaned + original.flatMap { row -> listOf(row) + row.historyIndex?.let { afterUser[it] }.orEmpty() }
}

internal fun List<RetainedSubagentTurn>.updateChildRoster(
    rows: List<JSONObject>,
    outcomes: List<JSONObject> = emptyList(),
    delegations: List<JSONObject> = emptyList(),
): List<RetainedSubagentTurn> =
    map { turn ->
        if (!turn.parentFinished) {
            turn
        } else {
            val cards =
                turn.cards.map { card ->
                    if (card.isTerminalSubagent()) return@map card
                    val row = rows.singleOrNull { card.matchesNativeSubagent(it) }
                    if (row != null) {
                        val status = row.clean("status")
                        return@map when (status) {
                            "queued" -> updateSubagentPart("subagent.spawn_requested", row, card) ?: card
                            "running" -> updateSubagentPart("subagent.start", row, card) ?: card
                            in terminalSubagentStatuses -> updateSubagentPart("subagent.complete", row, card) ?: card
                            else -> card
                        }
                    }
                    if (card.delegationId.isBlank()) return@map card
                    val durable =
                        (outcomes + delegations).singleOrNull { entry ->
                            entry.clean("delegation_id") == card.delegationId &&
                                entry.optInt("task_index", -1) == card.taskIndex &&
                                entry.clean("status") in terminalSubagentStatuses
                        }
                    if (durable != null) {
                        val durableStatus = durable.clean("status")
                        val durableSummary = card.summary.ifBlank { durable.nativeText("error") }
                        card.copy(status = durableStatus, summary = durableSummary)
                    } else {
                        card
                    }
                }
            turn.copy(cards = cards)
        }
    }
