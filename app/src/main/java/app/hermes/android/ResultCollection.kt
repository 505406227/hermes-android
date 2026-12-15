package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.time.Instant

internal fun ResultInboxStore.captureTurn(
    session: SessionState,
    turn: LiveTurn,
    status: String,
    error: String,
) {
    val task = session.resultWatch(turn) ?: return
    val failure =
        error.ifBlank {
            turn.parts
                .filterIsInstance<Part.Error>()
                .lastOrNull()
                ?.text
                .orEmpty()
        }
    task.finish(status, turn.streamedText, failure, turn.native?.completion?.assistantRowId)?.let { publish(it) }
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

internal fun HostedGroupHistory.reminderSources(
    room: HostedGroupRoom,
    subscriptions: Collection<ResultSource>,
): List<ResultSource> {
    if (!working || !driver || hasMore || room.members.isEmpty()) return emptyList()
    val tasks = activeTasks + actions.filter { it.kind == "approval" }.map { GroupMemberTask(it.memberId, it.taskId) }
    val pending =
        tasks
            .filter { task -> room.members.any { it.id == task.memberId } }
            .map { ResultSource.groupTask(room, it.memberId, it.taskId, cursor) }
    val watching = subscriptions.filter { it.kind == ResultKind.Group && it.profile == room.profile && it.owner == room.key }
    return (pending + watching).distinctBy { it.key }.ifEmpty { listOf(ResultSource.nextGroupResult(room, cursor)) }
}

private fun ResultInboxStore.captureGroupResult(
    room: HostedGroupRoom,
    event: HostedGroupEvent,
    expected: Long,
) {
    if (generation != expected) return
    val watch = ResultSource.groupTask(room, event.memberId, event.taskId, event.seq)
    val label =
        when {
            event.scheduled -> scheduledGroupLabel(event.memberId) ?: return
            event.memberReply -> "成员任务已完成"
            event.notice && event.text == "成员回复失败" -> "成员任务失败"
            else -> {
                if (event.silent || event.notice && event.text in setOf("讨论已停止", "群聊已解散")) {
                    state.value.subscriptions.values
                        .filter {
                            it.kind == ResultKind.Group &&
                                it.owner == room.key &&
                                it.profile == room.profile &&
                                it.cursor < event.seq &&
                                (event.taskId.isEmpty() || it.key == watch.key || it.task == ResultSource.NEXT_GROUP_RESULT)
                        }.forEach { subscribe(it, false) }
                }
                return
            }
        }
    val source = ResultSource(ResultKind.Group, room.profile, room.key, event.id, "${room.name} · ${event.author}")
    val body = listOf(event.text, event.files.joinToString("\n") { it.name }).filter(String::isNotBlank).joinToString("\n\n")
    // A scheduler post is a real unread message, but cannot complete a member's task watch.
    val result = TaskResult(source, System.currentTimeMillis(), label, body, eventId = event.id)
    publish(result, expected, watch.takeUnless { event.scheduled })
}

private suspend fun refreshGroupWatches(
    api: Api,
    results: ResultInboxStore,
    watches: List<ResultSource>,
    generation: Long,
) {
    for (watching in watches.filter { it.kind == ResultKind.Group }.groupBy { it.profile to it.owner }.values) {
        if (results.generation != generation) return
        val first = watching.first()
        val profile = first.profile ?: continue
        val shell = HostedGroupRoom(profile, first.storedId, first.title, emptyList(), true, 0L)
        val since = HostedGroupHistory(cursor = watching.minOf { it.cursor })
        try {
            val (room, timeline) =
                api.nativeGateway.withProfile(profile).withGroupConnection(
                    beforeSend = {
                        check(
                            generation == results.generation && watching.any { it.key in results.state.value.subscriptions },
                        )
                    },
                ) { groupSnapshot(shell, since, it) }
            for (event in timeline.events) {
                val task = groupReplyKey(event.memberId, event.taskId)
                if (watching.any {
                        (it.task == task || it.task == ResultSource.NEXT_GROUP_RESULT || event.notice && event.taskId.isEmpty()) &&
                            event.seq > it.cursor &&
                            it.key in results.state.value.subscriptions
                    }
                ) {
                    results.captureGroupResult(room, event, generation)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (results.generation != generation) return
            if (error is ApiException && error.httpCode == 401) throw error
        }
    }
}

internal fun resultTime(at: Long): String = taskTimestamp(Instant.ofEpochMilli(at).toString())

internal suspend fun refreshSubscribedResults(
    account: DashboardAccount,
    results: ResultInboxStore,
) {
    val api = account.api
    val generation = results.generation
    if (!results.activeFor(account.reminderOwner) || api.reminderOwner(account.storage.key) != account.reminderOwner) return
    val subscribed =
        results.state.value.subscriptions.values
            .filter(ResultSource::canPoll)
    if (subscribed.isEmpty()) return
    val profiles = api.nativeGateway.profileDirectory().profiles
    if (results.generation != generation) return
    val watches = subscribed.filter { it.profile in profiles }
    refreshGroupWatches(api, results, watches, generation)
    for (source in watches.filter { it.kind == ResultKind.Native }) {
        if (results.generation != generation) return
        if (source.key !in results.state.value.subscriptions) continue
        try {
            val gateway = api.nativeGateway.withProfile(requireNotNull(source.profile))
            val connection = gateway.open(receivePrompts = false)
            try {
                if (connection.contract != NativeChatContract.SessionAuthority || results.generation != generation) continue
                val attached = attachNative(connection, source.owner, source.task)
                val params =
                    JSONObject()
                        .put("session_id", attached.sessionId)
                        .put("admission_id", source.task)
                        .put("include_result", true)
                val receipt =
                    connection.call("prompt.receipt", params) {
                        check(generation == results.generation && source.key in results.state.value.subscriptions)
                    }
                if (receipt.text("status") != "terminal") continue
                val turn = LiveTurn()
                val reader = NativeTurnStream(NativeCheckpoint(admissionId = source.task))
                val result = reader.completeFromReceipt(turn, attached.sessionId, receipt)
                if (results.generation != generation || source.key !in results.state.value.subscriptions) continue
                val record = source.finish(result.status, turn.streamedText, result.error, result.assistantRowId)
                if (record == null) results.subscribe(source, false) else results.publish(record, generation)
            } finally {
                connection.close()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (results.generation != generation) return
            if (error is ApiException && error.httpCode == 401) throw error
        }
    }
}
