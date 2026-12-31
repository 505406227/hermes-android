package app.hermes.android

import java.time.Instant

internal fun ResultInboxStore.captureTurn(
    session: SessionState,
    turn: LiveTurn,
    completion: NativeCompletion,
) {
    // Pending or observed checkpoints may already name another turn. Only the sealed
    // stream can attest to an interrupted live admission.
    if (completion.status.equals("interrupted", ignoreCase = true) && turn.native?.admissionId.isNullOrBlank()) return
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
            userRow = completion.userRowId,
        )?.let { publish(it, completedTurn = !it.interrupted) }
}

/** Passive receipt checks do not create live turns or replay a prompt. */
internal fun SessionState.observedInterruption(
    observed: NativeCheckpoint,
    completion: NativeCompletion,
    reply: String = "",
): TaskResult? {
    if (completion.status != "interrupted" || previewUnavailable || placeholderSid || stale) return null
    return nativeResultSource(observed.admissionId, observed.inputSentAt)?.finish(
        completion.status,
        text = reply,
        error = completion.error,
        row = completion.assistantRowId,
        storageIssue = completion.storageIssue,
        userRow = completion.userRowId,
    )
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

internal fun HostedGroupEvent.resultBody(): String =
    listOf(text, files.joinToString("\n") { it.name }).filter(String::isNotBlank).joinToString("\n\n")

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
    // A scheduled post is a new message, but does not mean a group member finished a turn.
    publish(
        TaskResult(
            source,
            System.currentTimeMillis(),
            label,
            event.resultBody(),
            eventId = event.id,
            failed = event.kind == "turn.failed",
            scheduledGroupDelivery = event.scheduled,
            groupSequence = event.seq,
        ),
        expected,
        completedTurn = !event.scheduled,
    )
}

internal fun resultTime(at: Long): String = taskDeviceTime(Instant.ofEpochMilli(at).toString())
