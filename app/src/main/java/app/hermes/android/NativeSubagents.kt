package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

internal data class NativeSubagentCursor(
    val epoch: String = "",
    val sequence: Long = 0L,
)

internal data class NativeSubagentTarget(
    val subagentId: String,
    val delegationId: String = "",
    val taskIndex: Int? = null,
    val childSessionId: String? = null,
) {
    val trackable: Boolean
        get() = subagentId.isNotBlank() || (delegationId.isNotBlank() && taskIndex != null)

    fun matches(other: NativeSubagentTarget): Boolean {
        if (!childSessionId.isNullOrBlank() && !other.childSessionId.isNullOrBlank() && childSessionId != other.childSessionId) {
            return false
        }
        if (subagentId.isNotBlank() && other.subagentId.isNotBlank()) {
            return subagentId == other.subagentId &&
                (delegationId.isBlank() || other.delegationId.isBlank() || delegationId == other.delegationId) &&
                (taskIndex == null || other.taskIndex == null || taskIndex == other.taskIndex)
        }
        return delegationId.isNotBlank() && delegationId == other.delegationId && taskIndex != null && taskIndex == other.taskIndex
    }
}

internal data class NativeSubagentSnapshot(
    val sessionId: String,
    val subagents: List<JSONObject>,
    val outcomes: List<JSONObject> = emptyList(),
    val delegations: List<JSONObject> = emptyList(),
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
    NativeSubagentTarget(
        clean("subagent_id"),
        clean("delegation_id"),
        optInt("task_index", -1).takeIf { it >= 0 },
        clean("child_session_id").takeIf(String::isNotBlank),
    )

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

/** Upstream `tui_gateway/event_replay_deltas.py` coalesces only these three delta types in replay. */
internal fun isReplayCoalescableDelta(
    type: String,
    payload: JSONObject?,
): Boolean =
    when (type) {
        "message.delta", "reasoning.delta" -> payload?.opt("text") is String
        "agent.terminal.output" -> payload?.opt("chunk") is String
        else -> false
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

    fun accept(event: NativeEvent): Boolean = accept(event, allowCoalescedDelta = false)

    private fun accept(
        event: NativeEvent,
        allowCoalescedDelta: Boolean,
    ): Boolean {
        if (event.sessionId != sessionId) return false
        if (event.type == "session.replay_gap" || (event.seq >= 0L && event.epoch != cursor.epoch)) {
            throw NativeReconnectNeeded()
        }
        if (event.seq <= cursor.sequence) return false
        // Live canonical streams stay contiguous; replay may coalesce consecutive text/tool deltas
        // into one frame stamped with the run's final seq (v1.1.2 `replay_coalesce_deltas`).
        val coalescable = allowCoalescedDelta && isReplayCoalescableDelta(event.type, event.payload)
        if (!coalescable && event.seq != cursor.sequence + 1L) throw NativeReconnectNeeded()
        cursor = NativeSubagentCursor(event.epoch, event.seq)
        if (!event.isNativeSubagentEvent() || !matches(event.payload)) return false
        // Deliver first so a persisted watermark can never skip a child update after a cold start.
        onEvent(event)
        onCursor(cursor)
        return true
    }

    fun replay(events: JSONArray?): Boolean = replay(events, expectedEpoch = cursor.epoch, expectedLatest = null, expectedProfile = null)

    internal fun replay(
        events: JSONArray?,
        expectedEpoch: String,
        expectedLatest: Long?,
        expectedProfile: String? = null,
    ): Boolean {
        val raw = events.objects()
        if (expectedLatest != null && events != null && raw.size != events.length()) throw NativeTurnUnconfirmed()
        val parsed = raw.map(NativeEvent::read)
        // Validate the entire window in wire order before mutating cursor or delivering any frame.
        var prevSeq = cursor.sequence
        var sawNewFrame = false
        for (index in parsed.indices) {
            val obj = raw[index]
            val event = parsed[index]
            if (expectedLatest != null &&
                (event.sessionId != sessionId || (expectedProfile != null && !obj.matchesActionOwner(expectedProfile, sessionId)))
            ) {
                throw NativeTurnUnconfirmed()
            }
            if (event.sessionId != sessionId) continue
            if (event.type == "session.replay_gap" || (event.seq >= 0L && event.epoch != expectedEpoch)) {
                throw NativeReconnectNeeded()
            }
            if (event.seq < 0L) throw NativeReconnectNeeded()
            if (event.seq <= prevSeq) {
                if (expectedLatest != null && (sawNewFrame || event.seq != prevSeq)) {
                    throw NativeReconnectNeeded()
                }
                if (sawNewFrame) throw NativeReconnectNeeded()
                continue
            }
            sawNewFrame = true
            if (expectedLatest != null && event.seq > expectedLatest) throw NativeReconnectNeeded()
            val coalescable = isReplayCoalescableDelta(event.type, event.payload)
            if (!coalescable && event.seq != prevSeq + 1L) throw NativeReconnectNeeded()
            prevSeq = event.seq
        }
        if (expectedLatest != null && prevSeq != expectedLatest) throw NativeReconnectNeeded()
        return parsed.fold(false) { matched, event -> accept(event, allowCoalescedDelta = true) || matched }
    }

    fun snapshot(result: JSONObject): Boolean {
        val matched = result.optJSONArray("subagents").objects().filter(::matches)
        val outcomes = result.optJSONArray("outcomes").objects().filter(::matchesDelegationTask)
        val delegations = result.optJSONArray("delegations").objects().filter(::matchesDelegationTask)
        onSnapshot(NativeSubagentSnapshot(sessionId, matched, outcomes, delegations))
        return matched.isNotEmpty() || outcomes.isNotEmpty() || delegations.isNotEmpty()
    }

    private fun matches(payload: JSONObject): Boolean = tracked().any { it.matches(payload.nativeSubagentTarget()) }

    private fun matchesDelegationTask(payload: JSONObject): Boolean {
        val delegationId = payload.clean("delegation_id")
        val taskIndex = payload.optInt("task_index", -1)
        if (delegationId.isBlank() || taskIndex < 0) return false
        return tracked().any { it.delegationId == delegationId && it.taskIndex == taskIndex }
    }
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
    mayRead: (String) -> Boolean = { true },
) {
    require(sessionId.isNotBlank())
    val profile = requireNotNull(routeProfile)
    val feed = NativeSubagentFeed(sessionId, cursor, tracked, onEvent, onCursor, onSnapshot)

    fun guard() {
        if (expectedAuthentication != authenticationGeneration || !feed.hasTargets()) throw NativeTurnUnconfirmed()
        if (!mayRead("session.events.since") || !mayRead("subagent.list")) throw NativeReconnectNeeded()
    }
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
                if (mayRead("session.events.since") && mayRead("subagent.list")) {
                    withReadOnlySessionProbe(profile, sessionId, expectedAuthentication, ::guard) { read ->
                        var quiet = 0
                        while (feed.hasTargets() && mayRead("session.events.since") && mayRead("subagent.list")) {
                            val matched =
                                feed.pollChildren(profile, read) {
                                    guard()
                                    callParityTool(profile, "subagent.list", JSONObject().put("session_id", sessionId), ::guard)
                                }
                            if (!feed.hasTargets()) return@withReadOnlySessionProbe
                            quiet = if (matched) 0 else quiet + 1
                            if (quiet >= QUIET_ROSTER_LIMIT) break
                            report(if (matched) NativeSubagentWatchStatus.Following else NativeSubagentWatchStatus.AwaitingConfirmation)
                            delay(ROSTER_REFRESH_MILLIS)
                        }
                    }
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

/**
 * Poll only the replay of the original execution. A missing or replaced epoch has no safe
 * position in the new event history. Reconcile against the current roster without adopting
 * unrelated events, then advance from its high-water mark. No session.resume is needed.
 */
internal suspend fun NativeSubagentFeed.pollChildren(
    profile: String,
    read: suspend (String, JSONObject) -> JSONObject,
    roster: suspend () -> JSONObject,
): Boolean {
    if (!hasTargets()) return false
    val from = cursor
    val exact = from.sequence >= 0 && from.epoch.matches(Regex("[a-f0-9]{32}"))
    val params = JSONObject().put("session_id", sessionId).put("last_sequence", if (exact) from.sequence else 0L)
    if (exact) params.put("replay_epoch", from.epoch)
    val reply = read("session.events.since", params)
    if (!hasTargets()) return false
    val epoch = reply.requireReplayIdentity(profile, sessionId)
    val next = requireNotNull(reply.nativeInteger("latest_seq"))
    if (next < 0 || reply.has("last_sequence") && reply.nativeInteger("last_sequence") != next) throw NativeTurnUnconfirmed()
    val replayed =
        if (!exact || from.epoch != epoch || reply.optBoolean("snapshot_required") || reply.optBoolean("truncated")) {
            align(NativeSubagentCursor(epoch, next))
            false
        } else {
            if (next < from.sequence) throw NativeTurnUnconfirmed()
            val entries = reply.optJSONArray("events") ?: throw NativeTurnUnconfirmed()
            if (reply.has("count") && reply.nativeInteger("count") != entries.length().toLong()) {
                throw NativeTurnUnconfirmed()
            }
            val delivered = replay(entries, expectedEpoch = epoch, expectedLatest = next, expectedProfile = profile)
            if (hasTargets() && cursor.sequence != next) throw NativeReconnectNeeded()
            delivered
        }
    if (!hasTargets()) return replayed
    val rows = roster()
    if (!hasTargets()) return false
    rows.ownedChildren(profile, sessionId)
    return snapshot(rows) || replayed
}

internal fun JSONObject.requireReplayIdentity(
    profile: String,
    sessionId: String,
): String {
    val epoch = nativeText("replay_epoch")
    if (!matchesActionOwner(profile, sessionId) ||
        !actionSignalsAgree() ||
        !epoch.matches(Regex("[a-f0-9]{32}")) ||
        has("epoch") &&
        opt("epoch") != epoch
    ) {
        throw NativeTurnUnconfirmed()
    }
    return epoch
}
