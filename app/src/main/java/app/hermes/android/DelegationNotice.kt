package app.hermes.android

import org.json.JSONObject

internal const val DELEGATION_NOTICE_ROLE = "system"
private const val DELEGATION_KIND = "async_delegation_complete"
private const val INTERNAL_KIND = "internal_notification"
private val delegationHeader =
    Regex(
        """\[ASYNC DELEGATION (?:BATCH COMPLETE|COMPLETE|TASK FAILED) (?:—|--) (deleg_[0-9a-f]+)(?:, task \d+/\d+)?]""",
        RegexOption.IGNORE_CASE,
    )
private val batchSize =
    Regex("""^A background fan-out unit you dispatched earlier — (?:group '.*' \()?(\d+) subagent\(s\)""")
private val archivedBatchHeader =
    Regex("""\[ASYNC DELEGATION BATCH COMPLETE (?:—|--) (deleg_[0-9a-f]{8,32})]""", RegexOption.IGNORE_CASE)
private val archivedBatchIntro =
    Regex(
        """^A background fan-out unit you dispatched earlier (?:—|--) (?:([1-9]\d*) subagent\(s\)|group '.+' \(([1-9]\d*) subagent\(s\)\)) (?:—|--) has finished; its consolidated results are below\.(?: |$)""",
    )
private val archivedTaskHeader =
    Regex("""--- [✓✗⚠] TASK ([1-9]\d*)/([1-9]\d*)(?:: (.+))? {2}\(status=([\w?-]+)(?:, .+)?\) ---""")

// REST often omits display_metadata. Use only structured task headers for display,
// never a line of free-form output or a task label as the identity of a child session.
internal data class ReportCaption(val title: String?, val failed: Boolean)

internal fun Part.DelegationNotice.caption(): ReportCaption {
    var failed = (failedCount ?: 0) > 0 || rawText.startsWith("[ASYNC DELEGATION TASK FAILED", ignoreCase = true)
    var label: String? = null
    if (rawText.hasDelegationBatchHeader()) {
        val headers = rawText.lineSequence().filter { it.startsWith("--- ") && it.endsWith(") ---") }
            .mapNotNull { archivedTaskHeader.matchEntire(it) }
        for (match in headers) {
            if (taskCount == 1 && label == null) label = match.groups[3]?.value?.trim()?.takeIf(String::isNotEmpty)
            if (failedCount == null && (match.value.startsWith("--- ✗") || subStateOf(match.groupValues[4]) == SubState.FAILED)) failed = true
        }
        if (failedCount == null && rawText.contains("\nThe batch did not complete successfully: ")) failed = true
    }
    return ReportCaption(label, failed)
}

internal fun String.hasDelegationBatchHeader(): Boolean = startsWith("[ASYNC DELEGATION BATCH COMPLETE ", ignoreCase = true)

/** A presentation-only fold for a verbatim archived report. Never treat its format as proof of who sent it. */
internal fun archivedDelegationText(text: String): Part.DelegationNotice? {
    if (!text.hasDelegationBatchHeader()) return null
    val lines = text.lineSequence().iterator()
    val id = archivedBatchHeader.matchEntire(lines.next())?.groupValues?.get(1) ?: return null
    if (!lines.hasNext()) return null
    val intro = archivedBatchIntro.find(lines.next()) ?: return null
    val count = (intro.groups[1] ?: intro.groups[2])?.value?.toIntOrNull() ?: return null
    var afterError = false
    var afterTask = false
    val errorPrefix = "The batch did not complete successfully: "
    for (line in lines) {
        if ((afterError && line.startsWith(errorPrefix) && line.substring(errorPrefix.length).isNotBlank()) ||
            (afterTask && line.isNotBlank() && !line.startsWith("--- "))
        ) {
            return Part.DelegationNotice(text, id, taskCount = count)
        }
        if (line.isBlank() && afterTask) continue
        afterError = line == "--- ERROR ---"
        val task = if (line.startsWith("--- ") && line.endsWith(") ---")) archivedTaskHeader.matchEntire(line) else null
        val index = task?.groupValues?.get(1)?.toIntOrNull()
        val total = task?.groupValues?.get(2)?.toIntOrNull()
        afterTask = index != null && total != null && index <= total && count <= total
    }
    return null
}

private fun JSONObject.noticeMetadata(): JSONObject? =
    when (val raw = opt("display_metadata")) {
        is JSONObject -> raw
        is String -> runCatching { JSONObject(raw) }.getOrNull()
        else -> null
    }

internal fun JSONObject.historyDelegationNotice(
    role: String,
    kind: String?,
    content: String,
): Part.DelegationNotice? {
    if (role != "user" && role != "system") return null
    return delegationCard(kind, content, producerStart = false)
}

/** Only a gateway automation admission can supply an actual display card on message.start. */
internal fun JSONObject.startDelegationNotice(): Part.DelegationNotice? =
    delegationCard(nativeText("display_kind"), nativeText("text"), producerStart = nativeText("display_text").isNotBlank())

internal fun SessionMessage.mayHaveDelegationReceipt(): Boolean =
    delegationNotice == null &&
        serverId != null &&
        role == "user" &&
        (displayKind == null || displayKind == INTERNAL_KIND) &&
        content.startsWith("[ASYNC DELEGATION ", ignoreCase = true)

/** Caller verified the complete original text against a previous server-sourced receipt for this exact row. */
internal fun SessionMessage.withVerifiedDelegationReceipt(): SessionMessage =
    copy(delegationNotice = JSONObject().delegationCard(DELEGATION_KIND, content, producerStart = false))

/** Native history used for message-fork boundaries has text/row_id instead of REST's content/id. */
internal fun JSONObject.isDelegationNoticeRow(): Boolean {
    val kind = displayKind(this)
    if (kind != DELEGATION_KIND && kind != INTERNAL_KIND) return false
    return historyDelegationNotice(nativeText("role"), kind, messageContent(this)) != null
}

private fun JSONObject.delegationCard(
    kind: String?,
    content: String,
    producerStart: Boolean,
): Part.DelegationNotice? {
    if (kind != DELEGATION_KIND && kind != INTERNAL_KIND) return null
    val metadata = noticeMetadata()
    val lines = content.lineSequence().iterator()
    val headerId = if (lines.hasNext()) delegationHeader.matchEntire(lines.next())?.groupValues?.get(1) else null
    val metadataId = metadata?.nativeText("delegation_id")?.takeIf(String::isNotBlank)
    if (kind == INTERNAL_KIND) {
        // Older user-authored records can also carry this generic kind. A pasted gateway body,
        // even with its footer, cannot identify its author without separate producer evidence.
        if (headerId == null || (metadataId != null && !metadataId.equals(headerId, ignoreCase = true))) return null
        val producer =
            producerStart ||
                metadataId.equals(headerId, ignoreCase = true) ||
                metadata?.nativeText("completion_admission")?.isNotBlank() == true ||
                metadata?.nativeText("notification_origin") == "process_registry_synthetic"
        if (!producer) return null
    }
    val display = nativeText("display_text").ifBlank { metadata?.nativeText("display_text").orEmpty() }.takeIf(String::isNotBlank)
    if (content.isBlank() && display == null) return null
    // REST intentionally omits display_metadata. The preamble counts this unit, unlike TASK i/n
    // whose denominator is all siblings, including separate batches.
    val count =
        metadata?.optInt("task_count", -1)?.takeIf { it > 0 }
            ?: if (headerId != null && lines.hasNext()) {
                batchSize
                    .find(lines.next())
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull()
            } else {
                null
            }
    return Part.DelegationNotice(
        rawText = content,
        delegationId = metadataId ?: headerId,
        taskCount = count,
        failedCount = metadata?.optInt("failed_count", -1)?.takeIf { it >= 0 },
        displayText = display,
    )
}

private fun Part.DelegationNotice.message(
    rowId: Long?,
    sentAt: Long,
    admissionId: String? = null,
): ChatMsg =
    ChatMsg(
        DELEGATION_NOTICE_ROLE,
        listOf(this),
        serverId = rowId,
        sentAt = sentAt,
        nativeAdmissionId = admissionId,
        completedReply = false,
    )

internal fun SessionMessage.delegationNoticeMessage(): ChatMsg? = delegationNotice?.message(serverId, parseSentAt(timestamp))

internal fun NativeTurnStream.delegationNoticeMessage(sentAt: Long): ChatMsg? =
    delegationNotice?.message(completion?.userRowId, sentAt, admissionId)

internal fun ChatMsg.delegationNoticePart(): Part.DelegationNotice? {
    if (role != DELEGATION_NOTICE_ROLE) return null
    return parts.singleOrNull() as? Part.DelegationNotice
}

internal fun ChatMsg.sameDelegationNotice(other: ChatMsg): Boolean {
    val a = delegationNoticePart() ?: return false
    val b = other.delegationNoticePart() ?: return false
    if (serverId != null && other.serverId != null) return serverId == other.serverId
    if (!nativeAdmissionId.isNullOrBlank() && !other.nativeAdmissionId.isNullOrBlank()) return nativeAdmissionId == other.nativeAdmissionId
    // One delegation may have both an early per-task failure and a final consolidated delivery.
    // Require the complete first header (including the task index) when matching across protocols.
    if (a.delegationId == null || !a.delegationId.equals(b.delegationId, ignoreCase = true)) return false
    val header = a.rawText.lineSequence().first()
    if (delegationHeader.matches(header) && header == b.rawText.lineSequence().first()) return true
    return a.rawText.isNotBlank() && a.rawText == b.rawText
}

/** mapHistory trims human bubbles. A typed live receipt upgrades only that same physical row and content. */
internal fun ChatMsg.isSparseProjectionOf(known: ChatMsg): Boolean {
    if (role != "user" || serverId == null || serverId != known.serverId) return false
    val notice = known.delegationNoticePart() ?: return false
    val text = plainText
    return text == notice.rawText || text == notice.rawText.trim()
}

internal fun List<ChatMsg>.withDelegationNotice(row: ChatMsg?): List<ChatMsg> =
    placeNotice(row, message = { it }, replace = { _, confirmed -> confirmed })

internal fun List<ChatMsg>.withoutPersistedDelegationEchoes(fetched: List<ChatMsg>): List<ChatMsg> {
    val notices = fetched.filter { it.delegationNoticePart() != null }
    if (notices.isEmpty()) return this
    return filterNot { local -> local.serverId == null && notices.any(local::sameDelegationNotice) }
}

internal fun List<SubagentTimelineMessage>.withLiveDelegationNotice(row: ChatMsg?): List<SubagentTimelineMessage> =
    placeNotice(row, message = { it.message }, replace = { old, confirmed ->
        old?.copy(message = confirmed)
            ?: SubagentTimelineMessage(confirmed)
    })

private inline fun <T : Any> List<T>.placeNotice(
    row: ChatMsg?,
    message: (T) -> ChatMsg,
    replace: (T?, ChatMsg) -> T,
): List<T> {
    if (row?.delegationNoticePart() == null) return this
    val matches = indices.filter { message(this[it]).let { old -> old.sameDelegationNotice(row) || old.isSparseProjectionOf(row) } }
    if (matches.isEmpty()) return this + replace(null, row)
    // A sparse fetched row and an unbound live copy can both exist before the final user_row_id arrives.
    // Prefer the fetched position (and its reading anchor), then clear any proven local duplicate.
    val destination = matches.firstOrNull { message(this[it]).serverId != null } ?: matches.first()
    val old = message(this[destination])
    val keep = old.delegationNoticePart() != null && (old.serverId != null || row.serverId == null)
    if (keep && matches.size == 1) return this
    return mapIndexedNotNull { index, entry ->
        when {
            index == destination -> if (keep) entry else replace(entry, row)
            index in matches -> null
            else -> entry
        }
    }
}
