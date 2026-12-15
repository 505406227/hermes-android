package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import org.json.JSONArray
import org.json.JSONObject
import kotlin.time.TimeSource

internal data class NativeSubagentCursor(
    val epoch: String = "",
    val sequence: Long = 0L,
)

internal data class NativeSubagentTarget(
    val subagentId: String,
    val delegationId: String = "",
    val taskIndex: Int? = null,
) {
    val trackable: Boolean
        get() = subagentId.isNotBlank() || (delegationId.isNotBlank() && taskIndex != null)

    fun matches(other: NativeSubagentTarget): Boolean {
        if (subagentId.isNotBlank() && other.subagentId.isNotBlank()) return subagentId == other.subagentId
        return delegationId.isNotBlank() && delegationId == other.delegationId && taskIndex != null && taskIndex == other.taskIndex
    }
}

internal data class NativeSubagentSnapshot(
    val sessionId: String,
    val subagents: List<JSONObject>,
)

internal data class NativeSubagentDispatch(
    val target: NativeSubagentTarget,
    val goal: String,
)

internal enum class NativeSubagentWatchStatus { Connecting, Following, AwaitingConfirmation, Unauthorized, Unavailable }

private val subagentEventTypes =
    setOf("subagent.spawn_requested", "subagent.start", "subagent.thinking", "subagent.tool", "subagent.progress", "subagent.complete")

internal fun NativeEvent.isNativeSubagentEvent(): Boolean = type in subagentEventTypes

internal fun JSONObject.nativeSubagentTarget(): NativeSubagentTarget =
    NativeSubagentTarget(clean("subagent_id"), clean("delegation_id"), optInt("task_index", -1).takeIf { it >= 0 })

/** A confirmed background dispatch may reach the viewer before the child registers or emits a start. */
internal fun NativeEvent.nativeSubagentDispatch(): List<NativeSubagentDispatch> {
    if (type != "tool.complete" || payload.clean("name") != "delegate_task") return emptyList()
    val result = payload.optJSONObject("result") ?: parseDispatchJson(payload.nativeToolResult()) ?: return emptyList()
    return parseDispatch(result)
}

private fun parseDispatchJson(value: String): JSONObject? = runCatching { JSONObject(value) }.getOrNull()

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

private fun JSONArray?.indicesInDispatch(): List<Int> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optInt(it, -1).takeIf { index -> index >= 0 } }

private fun parseDispatch(result: JSONObject): List<NativeSubagentDispatch> {
    if (result.clean("status") != "dispatched" || result.clean("mode") != "background") return emptyList()
    val ids = result.optJSONArray("subagent_ids")
    val goals = result.optJSONArray("goals")
    val units = result.optJSONArray("units").objects()
    val byIndex =
        units
            .flatMap { unit ->
                unit.optJSONArray("task_indexes").indicesInDispatch().map { it to unit.clean("delegation_id") }
            }.groupBy({ it.first }, { it.second })
    val inline =
        result
            .optJSONArray("inline_results")
            .objects()
            .map { it.optInt("task_index", -1) }
            .toSet()
    val indexes = (0 until maxOf(ids?.length() ?: 0, goals?.length() ?: 0)) + byIndex.keys
    return indexes.distinct().sorted().mapNotNull { index ->
        if (index in inline || (units.isNotEmpty() && index !in byIndex)) return@mapNotNull null
        val delegation =
            if (units.isEmpty() && inline.isEmpty()) {
                result.clean("delegation_id")
            } else {
                byIndex[index]?.distinct()?.singleOrNull().orEmpty()
            }
        val target = NativeSubagentTarget((ids?.opt(index) as? String).orEmpty(), delegation, index)
        target.takeIf { it.trackable }?.let { NativeSubagentDispatch(it, (goals?.opt(index) as? String).orEmpty()) }
    }
}

/** Receipt history can include earlier turns after compression. Restrict recovery to this turn's tool results. */
internal fun JSONObject.nativeRecoveredSubagentDispatch(): List<NativeSubagentDispatch> {
    val messages = optJSONArray("messages") ?: return emptyList()
    val first =
        if (optBoolean("_messages_are_turn_suffix")) {
            0
        } else {
            val anchor = optInt("current_turn_user_idx", -1)
            if (anchor < 0 || messages.optJSONObject(anchor)?.clean("role") != "user") return emptyList()
            anchor + 1
        }
    val toolCalls = mutableSetOf<String>()
    return (first until messages.length())
        .mapNotNull { messages.optJSONObject(it) }
        .flatMap { message ->
            when (message.clean("role")) {
                "assistant" -> {
                    message
                        .optJSONArray("tool_calls")
                        .objects()
                        .filter { it.optJSONObject("function")?.clean("name") == "delegate_task" }
                        .mapTo(toolCalls) { it.clean("id") }
                    toolCalls.remove("")
                    emptyList()
                }
                "tool" ->
                    if (message.clean("name") == "delegate_task" || message.clean("tool_call_id") in toolCalls) {
                        parseDispatchJson(message.nativeText("content"))?.let(::parseDispatch).orEmpty()
                    } else {
                        emptyList()
                    }
                else -> emptyList()
            }
        }.distinctBy { it.target }
}

/** The session sequence covers all activity, while delivery is limited to already owned children. */
internal class NativeSubagentFeed(
    val sessionId: String,
    initialCursor: NativeSubagentCursor,
    private val tracked: () -> Set<NativeSubagentTarget>,
    private val onEvent: (NativeEvent) -> Unit,
    private val onCursor: (NativeSubagentCursor) -> Unit,
    private val onSnapshot: (NativeSubagentSnapshot) -> Unit,
) {
    var cursor = initialCursor
        private set

    fun hasTargets(): Boolean = tracked().any { it.trackable }

    fun align(next: NativeSubagentCursor) {
        cursor = next
    }

    fun accept(event: NativeEvent): Boolean {
        if (event.sessionId != sessionId) return false
        if (event.type == "session.replay_gap" || (event.seq >= 0L && event.epoch != cursor.epoch)) {
            throw NativeReconnectNeeded()
        }
        if (event.seq <= cursor.sequence) return false
        // Canonical session sequences are contiguous on a single subscription. Keep the old
        // cursor on a jump so the next socket can replay the missing frame, including a completion.
        if (event.seq != cursor.sequence + 1L) throw NativeReconnectNeeded()
        cursor = NativeSubagentCursor(event.epoch, event.seq)
        if (!event.isNativeSubagentEvent() || !matches(event.payload)) return false
        // Deliver first so a persisted watermark can never skip a child update after a cold start.
        onEvent(event)
        onCursor(cursor)
        return true
    }

    fun replay(events: JSONArray?): Boolean =
        events
            .objects()
            .map(NativeEvent::read)
            .sortedBy { it.seq }
            .fold(false) { matched, event -> accept(event) || matched }

    fun snapshot(result: JSONObject): Boolean {
        val matched = result.optJSONArray("subagents").objects().filter(::matches)
        onSnapshot(NativeSubagentSnapshot(sessionId, matched))
        return matched.isNotEmpty()
    }

    private fun matches(payload: JSONObject): Boolean = tracked().any { it.matches(payload.nativeSubagentTarget()) }
}

private const val ROSTER_REFRESH_MILLIS = 5_000L
private const val UNCONFIRMED_REFRESH_MILLIS = 20_000L
private const val QUIET_ROSTER_LIMIT = 2

/** One read-only observer per logical session and only while the caller has unresolved child identities. */
internal suspend fun NativeGateway.followSubagents(
    sessionId: String,
    cursor: NativeSubagentCursor,
    tracked: () -> Set<NativeSubagentTarget>,
    onEvent: (NativeEvent) -> Unit,
    onCursor: (NativeSubagentCursor) -> Unit,
    onStatus: (NativeSubagentWatchStatus) -> Unit = {},
    onSnapshot: (NativeSubagentSnapshot) -> Unit = {},
    expectedAuthentication: Long = authenticationGeneration,
) {
    require(sessionId.isNotBlank())
    val feed = NativeSubagentFeed(sessionId, cursor, tracked, onEvent, onCursor, onSnapshot)
    var lastStatus: NativeSubagentWatchStatus? = null
    var retryDelay = 1_000L

    fun report(status: NativeSubagentWatchStatus) {
        if (status == lastStatus) return
        lastStatus = status
        if (status == NativeSubagentWatchStatus.Following) retryDelay = 1_000L
        onStatus(status)
    }

    while (feed.hasTargets()) {
        report(NativeSubagentWatchStatus.Connecting)
        val nextDelay =
            try {
                val connection = open(expectedAuthentication, receivePrompts = false)
                try {
                    val attached = attachNative(connection, sessionId, "")
                    check(attached.sessionId == sessionId)
                    connection.followRoster(attached, feed, ::report)
                } finally {
                    connection.close()
                }
                UNCONFIRMED_REFRESH_MILLIS
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (error is ApiException && error.httpCode == 401) {
                    report(NativeSubagentWatchStatus.Unauthorized)
                    return
                }
                if (!retryableNativeFailure(error)) {
                    report(NativeSubagentWatchStatus.Unavailable)
                    return
                }
                retryDelay.also { retryDelay = (it * 2).coerceAtMost(UNCONFIRMED_REFRESH_MILLIS) }
            }
        if (feed.hasTargets()) {
            report(NativeSubagentWatchStatus.AwaitingConfirmation)
            delay(nextDelay)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun NativeGatewayConnection.followRoster(
    attached: NativeAttachment,
    feed: NativeSubagentFeed,
    report: (NativeSubagentWatchStatus) -> Unit,
) {
    fun sessionParams() = JSONObject().put("session_id", attached.sessionId)

    suspend fun readRoster(): Boolean = feed.snapshot(call("subagent.list", sessionParams()))

    val watermark = NativeSubagentCursor(attached.snapshot.clean("replay_epoch"), attached.snapshot.optLong("last_sequence"))
    val replayFrom = feed.cursor.takeIf { it.epoch == watermark.epoch } ?: NativeSubagentCursor(watermark.epoch)
    val replay =
        call(
            "session.events.since",
            sessionParams().put("last_sequence", replayFrom.sequence).put("replay_epoch", replayFrom.epoch),
        )
    if (replay.clean("replay_epoch") != watermark.epoch) throw NativeReconnectNeeded()
    val replayedChild =
        if (replay.optBoolean("snapshot_required") || replay.optBoolean("truncated")) {
            // The attach registered the socket and captured its watermark atomically. Later live frames remain buffered.
            feed.align(watermark)
            false
        } else {
            feed.align(replayFrom)
            feed.replay(replay.optJSONArray("events"))
        }
    if (!feed.hasTargets()) return

    var matched = readRoster() || replayedChild
    report(if (matched) NativeSubagentWatchStatus.Following else NativeSubagentWatchStatus.AwaitingConfirmation)
    var quietReads = if (matched) 0 else 1
    var polledAt = TimeSource.Monotonic.markNow()
    while (feed.hasTargets()) {
        val remaining = ROSTER_REFRESH_MILLIS - polledAt.elapsedNow().inWholeMilliseconds
        val next =
            if (remaining <= 0L) {
                null
            } else {
                select<ChannelResult<JSONObject>?> {
                    events.onReceiveCatching { it }
                    onTimeout(remaining) { null }
                }
            }
        if (next == null) {
            matched = readRoster() || matched
            quietReads = if (matched) 0 else quietReads + 1
            polledAt = TimeSource.Monotonic.markNow()
            if (quietReads >= QUIET_ROSTER_LIMIT) return
            report(if (matched) NativeSubagentWatchStatus.Following else NativeSubagentWatchStatus.AwaitingConfirmation)
            matched = false
        } else {
            val frame = next.getOrNull() ?: throw NativeReconnectNeeded()
            if (feed.accept(NativeEvent.read(frame))) {
                matched = true
                report(NativeSubagentWatchStatus.Following)
            }
        }
    }
}
