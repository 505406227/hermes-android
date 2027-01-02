package app.hermes.android

import java.util.UUID

internal enum class MessageStatus { Idle, Working, Waiting, Syncing, Unsent, Failed }

internal enum class MessageWaitingKind { Approval, Question, General }

internal data class MessageSummary(
    val preview: String,
    val time: Long,
    val unread: Int,
    val status: MessageStatus,
    val unreadItems: UnreadSnapshot = UnreadSnapshot(),
    val waitingKind: MessageWaitingKind? = null,
)

internal data class MessageRequest(
    val key: String,
    val section: String,
    val time: Long,
    val profile: String? = null,
    val session: String? = null,
) {
    override fun toString(): String = "MessageRequest(redacted)"
}

private fun noticeKey(vararg fields: String): String {
    val identity = fields.joinToString("") { "${it.length}:$it" }
    return UUID.nameUUIDFromBytes(identity.toByteArray()).toString()
}

/** Only an identified request can produce a number. Plain desktop has no admission receipt. */
internal fun SessionState.messageRequests(): List<MessageRequest> {
    val turn = live?.takeUnless { it.finished } ?: return emptyList()
    if (hostedRoomKey != null || placeholderSid || blocksPromptResponses(turn)) return emptyList()
    val profile = botProfile ?: return emptyList()
    val owner = sessionId?.takeIf(String::isNotBlank) ?: return emptyList()
    val source = resultWatch(turn)
    return turn.promptParts.filter { it.pendingQuestionOrApproval() }.mapNotNull { part ->
        val section = part.promptSection()?.takeIf { it.substringAfter(':').isNotBlank() } ?: return@mapNotNull null
        val key =
            if (source != null) {
                noticeKey("private", profile, owner, source.task, section)
            } else {
                noticeKey("live", profile, owner, turn.createKey.ifBlank { turn.startedAt.toString() }, section)
            }
        MessageRequest(key, section, turn.startedAt, profile, owner)
    }
}

internal fun HostedGroupAction.messageRequest(room: HostedGroupRoom): MessageRequest? {
    if (kind != "approval" || requestId.isBlank() || taskId.isBlank() || memberId.isBlank()) return null
    val section = "approval:$requestId"
    return MessageRequest(noticeKey("group", room.key, memberId, taskId, generation.toString(), section), section, room.updatedAt)
}

internal fun SessionSidebarItem.inPrivateFeed(): Boolean =
    !cloudArchived &&
        directoryEntry?.archived != true &&
        !key.startsWith("group:") &&
        !isExternalChannelItem() &&
        (sessionIds.isNotEmpty() || lastActiveAt > 0 || hasLocalDraft)

private val rowWhitespace = Regex("\\s+")

private fun String.singleLine(): String = trim().take(512).replace(rowWhitespace, " ")

private fun ChatMsg.summaryText(): String =
    plainText.singleLine().ifBlank {
        if (attachmentNames.isNotEmpty() || attachmentIds.isNotEmpty() || hasHiddenOriginalAttachments) "[附件]" else ""
    }

/** A result can arrive from a running turn and again from the subscription cursor. */
private fun List<TaskResult>.deliveries(key: (TaskResult) -> String): List<TaskResult> =
    groupBy(key).mapNotNull { (id, copies) ->
        if (id.isBlank()) return@mapNotNull null
        val newest = copies.maxBy { it.occurred }
        if (newest.unread && copies.any { !it.unread }) newest.copy(unread = false) else newest
    }

private fun composeSummary(
    status: SessionDisplayStatus,
    preview: String,
    time: Long,
    matching: List<TaskResult>,
    deliveries: List<TaskResult>,
    requests: List<MessageRequest>,
    read: (String) -> Boolean,
): MessageSummary {
    val distinct = requests.distinctBy { it.key }
    val approval = distinct.any { it.section.startsWith("approval:") }
    val recent = deliveries.maxByOrNull { it.occurred }
    val storage = recent?.takeIf { it.storageIssue != null && (it.unread || it.occurred >= time) }
    val confirmedFailure =
        recent != null && (recent.failed || recent.label == "任务失败") && recent.occurred >= time
    val failed =
        storage?.storageIssue?.let { it != ReplyStorageIssue.Settlement }
            ?: confirmedFailure
    val state =
        when {
            distinct.isNotEmpty() || status == SessionDisplayStatus.NeedsConfirmation -> MessageStatus.Waiting
            status == SessionDisplayStatus.Thinking -> MessageStatus.Working
            status == SessionDisplayStatus.Unsent -> MessageStatus.Unsent
            status == SessionDisplayStatus.Unconfirmed || status == SessionDisplayStatus.Syncing -> MessageStatus.Syncing
            status == SessionDisplayStatus.Failed || failed -> MessageStatus.Failed
            else -> MessageStatus.Idle
        }
    val summary =
        when {
            approval -> "等待审批"
            distinct.isNotEmpty() -> "等待回答"
            storage != null -> storage.displayLabel
            status == SessionDisplayStatus.NeedsConfirmation -> "待确认"
            status == SessionDisplayStatus.Thinking -> "思考中"
            status == SessionDisplayStatus.Unsent -> "未发出"
            status == SessionDisplayStatus.Unconfirmed -> "送达待核对"
            recent?.interrupted == true && recent.occurred >= time -> recent.displayLabel
            status == SessionDisplayStatus.Failed || failed ->
                if (confirmedFailure) recent?.label?.takeIf(String::isNotBlank) ?: "失败" else "失败"
            else -> preview
        }
    val notices = distinct.filterNot { read(it.key) }.mapTo(linkedSetOf()) { it.key }
    val count = deliveries.count { it.unread } + notices.size
    val waitingKind =
        when {
            approval -> MessageWaitingKind.Approval
            distinct.isNotEmpty() -> MessageWaitingKind.Question
            state == MessageStatus.Waiting -> MessageWaitingKind.General
            else -> null
        }
    return MessageSummary(
        summary,
        maxOf(time, recent?.occurred ?: 0, distinct.maxOfOrNull { it.time } ?: 0),
        count,
        state,
        UnreadSnapshot(matching.filter { it.unread }.mapTo(linkedSetOf()) { it.key }, notices, count = count),
        waitingKind = waitingKind,
    )
}

internal fun List<ChatMsg>.lastVisibleMessage(): ChatMsg? =
    lastOrNull { msg ->
        (msg.role == "user" || msg.role == "assistant" && msg.completedReply) && msg.summaryText().isNotEmpty()
    }

internal fun privateMessageSummary(
    row: SessionSidebarItem,
    session: SessionState?,
    events: List<TaskResult>,
    requests: List<MessageRequest>,
    cached: ChatMsg? = null,
    index: SessionIdentityIndex = SessionIdentityIndex.from(SessionDirectory(stored = listOfNotNull(row.directoryEntry))),
    read: (String) -> Boolean = { false },
): MessageSummary {
    val mixed = session != null && index.crossesForkBoundary(session)
    val matching =
        events
            .filter { result ->
                !mixed &&
                    result.source.kind == ResultKind.Native &&
                    result.source.profile == row.resolvedProfileName() &&
                    result.source.belongsToRead(row.sessionIds, index)
            }
    val deliveries = matching.deliveries { it.source.task }
    val local = session?.takeIf { !mixed && !it.previewUnavailable && it.botProfile == row.resolvedProfileName() }
    val last =
        listOfNotNull(local?.messages?.lastVisibleMessage(), cached.takeUnless { mixed || session?.previewUnavailable == true })
            .maxByOrNull { it.sentAt }
    val recent = deliveries.maxByOrNull { it.occurred }
    val preview =
        when {
            recent != null && recent.occurred >= (last?.sentAt ?: 0) -> recent.body.singleLine().ifBlank { recent.label }
            last != null -> last.summaryText()
            row.hasLocalDraft -> "草稿"
            else -> ""
        }
    val status =
        if (row.hasPendingApproval) {
            SessionDisplayStatus.NeedsConfirmation
        } else {
            row.displayStatus
        }
    return composeSummary(
        status,
        preview,
        maxOf(row.lastActiveAt, last?.sentAt ?: 0),
        matching,
        deliveries,
        if (mixed) emptyList() else requests,
        read,
    )
}

internal fun groupMessageSummary(
    room: HostedGroupRoom,
    history: HostedGroupHistory,
    events: List<TaskResult>,
    pendingDelivery: GroupMessageDelivery? = null,
    read: (String) -> Boolean = { false },
): MessageSummary {
    val matching =
        events
            .filter {
                it.source.kind == ResultKind.Group && it.source.profile == room.profile && it.source.owner == room.key
            }
    val deliveries = matching.deliveries { it.eventId }
    val latest = history.events.lastOrNull { !it.notice && (it.text.isNotBlank() || it.files.isNotEmpty()) }
    val preview =
        if (latest == null) {
            deliveries
                .maxByOrNull { it.occurred }
                ?.body
                ?.singleLine()
                .orEmpty()
        } else {
            val speaker = if (latest.mine) "我" else latest.author.ifBlank { latest.memberId }
            "$speaker：${latest.text.singleLine().ifEmpty { "[附件]" }}"
        }
    val status =
        when {
            room.needsAction || history.actions.isNotEmpty() -> SessionDisplayStatus.NeedsConfirmation
            pendingDelivery == GroupMessageDelivery.NotSent -> SessionDisplayStatus.Unsent
            pendingDelivery == GroupMessageDelivery.Unconfirmed -> SessionDisplayStatus.Unconfirmed
            history.working -> SessionDisplayStatus.Thinking
            else -> SessionDisplayStatus.Idle
        }
    val requests = history.actions.mapNotNull { it.messageRequest(room) }
    return composeSummary(status, preview, room.updatedAt, matching, deliveries, requests, read)
}
