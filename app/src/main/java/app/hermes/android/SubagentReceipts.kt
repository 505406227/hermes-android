package app.hermes.android

import org.json.JSONObject

internal fun JSONObject.consistentChildReply(
    profile: String,
    parent: String,
    child: String,
): Boolean {
    if (!matchesTaskParent(profile, parent) || !actionSignalsAgree()) return false
    val ref = optJSONObject("ref")
    if (ref?.has("ref") == true ||
        listOfNotNull(this, ref).any { it.has("subagent_id") && it.opt("subagent_id") != child }
    ) {
        return false
    }
    return ref == null ||
        listOf("status", "text", "found", "available", "truncated", "output", "output_tail").all {
            !ref.has(it) || has(it) && ref.opt(it) == opt(it)
        }
}

/** ProcessEntry.session_id names the process on v1.0.8. An optional ref belongs to the owning chat. */
internal fun JSONObject.consistentProcessIdentity(
    profile: String,
    parent: String,
    process: String,
): Boolean {
    if (has("session_id") &&
        opt("session_id") !in setOf(parent, process) ||
        has("profile") &&
        opt("profile") != profile ||
        optJSONObject("ref")?.has("ref") == true ||
        has("ref") &&
        optJSONObject("ref")?.matchesActionOwner(profile, parent) != true
    ) {
        return false
    }
    return listOfNotNull(this, optJSONObject("ref")).all {
        (!it.has("process_id") || it.opt("process_id") == process) &&
            (!it.has("parent_session_id") || it.opt("parent_session_id") == parent)
    }
}

internal fun JSONObject.consistentProcessOutcome(status: String): Boolean =
    actionSignalsAgree() &&
        listOfNotNull(this, optJSONObject("ref")).all {
            (!it.has("status") || it.opt("status") == status) &&
                (!it.has("killed") || it.opt("killed") == (status == "killed")) &&
                (!it.has("found") || it.opt("found") == (status != "not_found")) &&
                (!it.has("running") || it.opt("running") == false)
        }

/** The owner gateway returns epoch seconds. Plain Desktop supplies server-local time without an offset. */
internal fun JSONObject.processStart(): String? {
    val epoch =
        if (!isNull("started_epoch")) {
            val value = opt("started_epoch") as? Number ?: return null
            executionStamp(value) ?: return null
        } else {
            null
        }
    if (isNull("started_at")) return epoch
    val local = opt("started_at") as? String ?: return null
    if (local.length !in 1..96 || local != local.trim()) return null
    // Do not interpret an offset-free timestamp in the phone's time zone.
    val stamp =
        executionStamp(local)
            ?: runCatching {
                java.time.LocalDateTime
                    .parse(local)
                    .toString()
            }.getOrNull()
            ?: return null
    return epoch ?: stamp
}

internal fun JSONObject.processEvidenceAgrees(): Boolean {
    if (!rosterEchoesAgree(
            "pid",
            "started_epoch",
            "started_at",
            "command",
            "owner_task_id",
            "execution_generation",
            "status",
            "running",
            "killed",
            "exited_at",
            "completion_reason",
            "exit_code",
        )
    ) {
        return false
    }
    val running = opt("status") in setOf("running", "active", "starting")
    return (isNull("pid") || nativeInteger("pid")?.let { it in 1L..Int.MAX_VALUE.toLong() } == true) &&
        (isNull("execution_generation") || nativeInteger("execution_generation")?.let { it >= 0 } == true) &&
        (isNull("owner_task_id") || opt("owner_task_id") is String) &&
        (!has("running") || opt("running") == running) &&
        (
            !running ||
                isNull("exit_code") &&
                isNull("exited_at") &&
                isNull("completion_reason") &&
                (!has("killed") || opt("killed") == false)
        )
}

/** Optional process echoes cannot substitute a different instance for the selected one. */
internal fun JSONObject.confirmsProcessInstance(expected: BackgroundProcessEntry): Boolean =
    listOfNotNull(this, optJSONObject("ref")).all { row ->
        (!row.has("command") || expected.confirmsCommand(row.opt("command"))) &&
            (!row.has("pid") || expected.pid != null && row.nativeInteger("pid") == expected.pid.toLong()) &&
            (!row.has("started_epoch") || row.processStart() == expected.startedStamp) &&
            (!row.has("started_at") || row.opt("started_at") == expected.startedAt) &&
            (!row.has("owner_task_id") || row.opt("owner_task_id") == expected.ownerTaskId) &&
            (
                !row.has("execution_generation") ||
                    expected.generation != null &&
                    row.nativeInteger("execution_generation") == expected.generation
            )
    }
