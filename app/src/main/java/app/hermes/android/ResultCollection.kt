package app.hermes.android

import java.time.Instant

internal fun ResultInboxStore.captureTurn(
    session: SessionState,
    turn: LiveTurn,
    completion: NativeCompletion,
) {
    val task = session.resultWatch(turn) ?: return
    val failure =
        completion.error.ifBlank {
            turn.parts
                .filterIsInstance<Part.Error>()
                .lastOrNull()
                ?.text
                .orEmpty()
        }
    task
        .finish(
            completion.status,
            turn.streamedText,
            failure,
            completion.assistantRowId,
            storageIssue = completion.storageIssue,
        )?.let { publish(it) }
}

internal fun ResultInboxStore.observeGroup(
    room: HostedGroupRoom,
    history: HostedGroupHistory,
    previousCursor: Long?,
) {
    val key = "group:${room.key}"
    val before = if (hasClock(key)) clock(key) else previousCursor
    if (before != null && before < history.cursor) {
        for (event in history.events) {
            if (event.seq > before) captureGroupResult(room, event, generation)
        }
    }
    if (!history.hasMore || before != null) advance(key, history.cursor, generation)
}

private fun ResultInboxStore.captureGroupResult(
    room: HostedGroupRoom,
    event: HostedGroupEvent,
    expected: Long,
) {
    if (generation != expected) return
    val label =
        when {
            event.scheduled -> scheduledGroupLabel(event.memberId) ?: return
            event.memberReply -> "成员任务已完成"
            event.notice && event.text == "成员回复失败" -> "成员任务失败"
            else -> return
        }
    val source = ResultSource(ResultKind.Group, room.profile, room.key, event.id, "${room.name} · ${event.author}")
    val body = listOf(event.text, event.files.joinToString("\n") { it.name }).filter(String::isNotBlank).joinToString("\n\n")
    // A scheduled post is a new message, but does not mean a group member finished a turn.
    publish(
        TaskResult(source, System.currentTimeMillis(), label, body, eventId = event.id, scheduledGroupDelivery = event.scheduled),
        expected,
        completedTurn = !event.scheduled,
    )
}

internal fun resultTime(at: Long): String = taskTimestamp(Instant.ofEpochMilli(at).toString())
