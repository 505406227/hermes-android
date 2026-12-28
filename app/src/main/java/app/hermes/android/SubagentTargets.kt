package app.hermes.android

import androidx.compose.runtime.Immutable
import org.json.JSONObject

/** Keep the precision supplied by Hermes. Child ids can be reused even within one parent session. */
@Immutable
internal data class SubagentExecution(
    val startedAt: String,
    val delegation: String?,
    val parent: String?,
    val transcript: String?,
    val generation: Long?,
)

private fun JSONObject.childId(name: String): String? {
    if (!has(name) || isNull(name)) return null
    val raw = opt(name) as? String ?: throw NativeTurnUnconfirmed()
    if (raw.isEmpty()) return null
    if (raw != raw.trim() || raw.any(Char::isISOControl)) throw NativeTurnUnconfirmed()
    return raw
}

/** Compare the original timestamp, including fractional milliseconds, across both snapshots. */
internal fun executionStamp(stamp: Any?): String? {
    if (stamp !is Number && stamp !is String) return null
    val raw = stamp.toString().trim()
    if (raw.length > 96 || (normalizeEpochMillis(stamp) ?: 0L) <= 0L) return null
    return raw.toBigDecimalOrNull()?.stripTrailingZeros()?.toString() ?: raw
}

/** A ref may repeat a roster column. It cannot silently override or add control evidence. */
internal fun JSONObject.rosterEchoesAgree(vararg fields: String): Boolean {
    if (!actionSignalsAgree()) return false
    val ref = optJSONObject("ref") ?: return true
    return !ref.has("ref") &&
        fields.all { field ->
            !ref.has(field) ||
                has(field) &&
                (
                    ref.opt(field) == opt(field) ||
                        (field == "started_at" || field == "started_epoch") &&
                        executionStamp(opt(field))?.let { it == executionStamp(ref.opt(field)) } == true
                )
        }
}

internal fun JSONObject.completeRoster(): Boolean =
    actionSignalsAgree() &&
        optJSONObject("ref")?.has("ref") != true &&
        listOfNotNull(this, optJSONObject("ref")).all { row ->
            (!row.has("truncated") || row.opt("truncated") == false) &&
                (!row.has("has_more") || row.opt("has_more") == false)
        }

/** parent_id is a worker in the delegation tree. Only parent_session_id names the owning chat. */
internal fun JSONObject.matchesTaskParent(
    profile: String,
    parent: String,
): Boolean =
    matchesActionOwner(profile, parent) &&
        listOfNotNull(this, optJSONObject("ref")).all {
            !it.has("parent_session_id") || it.opt("parent_session_id") == parent
        }

internal fun JSONObject.consistentChildSelection(
    profile: String,
    parent: String,
    child: String,
): Boolean =
    matchesTaskParent(profile, parent) &&
        opt("subagent_id") == child &&
        (isNull("accepting_steer") || opt("accepting_steer") is Boolean) &&
        rosterEchoesAgree(
            "subagent_id",
            "started_at",
            "execution_generation",
            "delegation_id",
            "parent_id",
            "child_session_id",
            "status",
            "accepting_steer",
            "goal",
            "model",
        )

internal fun JSONObject.subagentExecution(): SubagentExecution? {
    val stamp = executionStamp(opt("started_at")) ?: return null
    val generation = nativeInteger("execution_generation")
    if (!isNull("execution_generation") && (generation == null || generation < 0)) return null
    return try {
        SubagentExecution(
            stamp,
            childId("delegation_id"),
            childId("parent_id"),
            childId("child_session_id"),
            generation,
        )
    } catch (_: NativeTurnUnconfirmed) {
        null
    }
}

/** v1.0.8 subagent.list is scoped to a parent session, including its nested workers. */
internal val validUpstreamSubagentStatuses: Set<String> =
    setOf("queued", "running", "completed", "failed", "error", "timeout", "interrupted")

private fun JSONObject.readSnapshotSubagentStatus(): String {
    if (!has("status") || isNull("status")) return ""
    val raw = (opt("status") as? String)?.trim()?.lowercase() ?: throw NativeTurnUnconfirmed()
    if (raw !in validUpstreamSubagentStatuses) throw NativeTurnUnconfirmed()
    return raw
}

internal fun JSONObject.ownedChildren(
    profile: String,
    parent: String,
): List<SubagentRosterItem> {
    if (!matchesTaskParent(profile, parent) || !completeRoster()) {
        throw NativeTurnUnconfirmed()
    }
    val entries = optJSONArray("subagents") ?: throw NativeTurnUnconfirmed()
    val seen = mutableSetOf<String>()
    return buildList {
        for (index in 0 until entries.length()) {
            val raw = entries.optJSONObject(index) ?: throw NativeTurnUnconfirmed()
            val id = raw.childId("subagent_id") ?: throw NativeTurnUnconfirmed()
            if (id.length > 128 || !seen.add(id) || !raw.consistentChildSelection(profile, parent, id)) {
                throw NativeTurnUnconfirmed()
            }
            add(
                SubagentRosterItem(
                    subagentId = id,
                    sessionId = parent,
                    ownerProfile = profile,
                    goal = sanitizeFreeTextHostPaths((raw.opt("goal") as? String).orEmpty()).take(512),
                    status = raw.readSnapshotSubagentStatus(),
                    model = (raw.opt("model") as? String)?.takeIf(String::isNotBlank),
                    startedAtEpochMs = normalizeEpochMillis(raw.opt("started_at")),
                    execution = raw.subagentExecution(),
                    acceptingSteer = if (raw.has("accepting_steer")) raw.opt("accepting_steer") == true else null,
                ),
            )
        }
    }
}

internal val SubagentRosterItem.controlEligible: Boolean
    get() =
        !ownerProfile.isNullOrBlank() &&
            execution != null &&
            startedAtEpochMs != null &&
            subStateOf(status) in setOf(SubState.RUNNING, SubState.QUEUED)

/** The profile summary can contain a shortened goal and omits child transcript and delegation fields. */
internal fun SubagentRosterItem.matchesSummary(summary: SubagentRosterItem): Boolean {
    val actual = execution ?: return false
    val shown = summary.execution ?: return false
    return sessionId == summary.sessionId &&
        subagentId == summary.subagentId &&
        controlEligible &&
        subStateOf(summary.status) in setOf(SubState.RUNNING, SubState.QUEUED) &&
        (summary.ownerProfile == null || ownerProfile == summary.ownerProfile) &&
        startedAtEpochMs == summary.startedAtEpochMs &&
        actual.startedAt == shown.startedAt &&
        (summary.model == null || summary.model == model) &&
        (shown.delegation == null || shown.delegation == actual.delegation) &&
        (shown.parent == null || shown.parent == actual.parent) &&
        (shown.transcript == null || shown.transcript == actual.transcript) &&
        (shown.generation == null || shown.generation == actual.generation)
}

internal fun SubagentRosterItem.sameInstance(other: SubagentRosterItem): Boolean =
    execution != null &&
        ownerProfile == other.ownerProfile &&
        sessionId == other.sessionId &&
        subagentId == other.subagentId &&
        execution == other.execution &&
        goal == other.goal &&
        model == other.model

internal fun SubagentRosterItem.sameChild(other: SubagentRosterItem): Boolean =
    controlEligible && other.controlEligible && sameInstance(other)

internal fun SprintWorkspaceController.retainChild(
    profile: String,
    child: SubagentRosterItem,
): () -> Boolean {
    val keys = setOfNotNull(child.sessionId, child.subagentId, child.execution?.transcript)
    val retained = captureSessionRecheck(profile, keys)
    return {
        retained() && child.ownerProfile == profile && keys.none { isPhysicalSessionDenied(profile, it) }
    }
}

internal fun JSONObject.consistentExecution(expected: SubagentRosterItem): Boolean {
    val stamp = expected.execution ?: return false
    val profile = expected.ownerProfile ?: return false
    if (!matchesTaskParent(profile, expected.sessionId)) return false
    return listOfNotNull(this, optJSONObject("ref")).all { row ->
        (!row.has("started_at") || row.subagentExecution()?.startedAt == stamp.startedAt) &&
            (
                !row.has(
                    "execution_generation",
                ) ||
                    stamp.generation != null &&
                    row.nativeInteger("execution_generation") == stamp.generation
            ) &&
            (!row.has("delegation_id") || row.childId("delegation_id") == stamp.delegation) &&
            (!row.has("parent_id") || row.childId("parent_id") == stamp.parent) &&
            (!row.has("child_session_id") || row.childId("child_session_id") == stamp.transcript)
    }
}
