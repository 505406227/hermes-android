package app.hermes.android

import org.json.JSONObject

/** The request may already have reached its intended owner. Never reopen it as an unsent draft. */
internal class NativeReceiptScopeMismatch : ApiException("回执属于其他 Bot，操作结果待核对", maybeAccepted = true)

/** Optional fields may be absent on v1.0.8. A negative or inconsistent echo invalidates a positive result. */
internal fun JSONObject.actionSignalsAgree(): Boolean =
    (!has("ref") || optJSONObject("ref")?.has("ref") == false) &&
        listOfNotNull(this, optJSONObject("ref")).all { row ->
            !row.hasReceiptError() &&
                !row.has("scope_stop_failed") &&
                listOf("success", "accepted", "delivered").all { !row.has(it) || row.opt(it) == true }
        }

/** Check optional owner echoes without requiring fields that the pinned gateways do not send. */
internal fun JSONObject.matchesActionOwner(
    profile: String,
    sessionId: String,
): Boolean {
    if (has("ref") && optJSONObject("ref") == null) return false
    return listOfNotNull(this, optJSONObject("ref")).all {
        !it.hasReceiptError() &&
            (!it.has("success") || it.opt("success") == true) &&
            (!it.has("session_id") || it.opt("session_id") == sessionId) &&
            (!it.has("profile") || it.opt("profile") == profile)
    }
}

/** Compare explicit replay cursors before projecting away the source envelope. */
internal fun JSONObject.matchesReplayEpoch(expected: String?): Boolean {
    var witness = expected?.takeIf(String::isNotBlank)
    for (row in listOfNotNull(this, optJSONObject("ref"))) {
        if (!row.has("replay_epoch")) continue
        val value = (row.opt("replay_epoch") as? String)?.takeIf(String::isNotBlank) ?: return false
        if (witness != null && value != witness) return false
        witness = value
    }
    return true
}

internal fun JSONObject.matchesCommandSource(
    profile: String,
    sessionId: String,
    epoch: String? = null,
): Boolean = matchesActionOwner(profile, sessionId) && matchesReplayEpoch(epoch) && matchesReceiptProfileAliases(profile)

/** Only compare opaque profile ids within this envelope. A home path is not a Bot name. */
internal fun JSONObject.matchesReceiptProfileAliases(profile: String): Boolean =
    listOfNotNull(this, optJSONObject("ref")).matchesReceiptProfileAliases(profile)

internal fun List<JSONObject>.matchesReceiptProfileAliases(profile: String): Boolean {
    var witness: String? = null
    for (row in this) {
        if (listOf("profile_name", "bot_profile").any { row.has(it) && row.opt(it) != profile }) return false
        if (row.has("profile_id")) {
            val id = (row.opt("profile_id") as? String)?.takeIf(String::isNotBlank) ?: return false
            if (nativeProfileName.matches(id) && id != profile || witness != null && witness != id) return false
            witness = id
        }
    }
    return true
}

/** A write may have taken effect even when the returned object contradicts itself. */
private fun JSONObject.unambiguousAction(): Boolean {
    if (!actionSignalsAgree()) return false
    val ref = optJSONObject("ref")
    if (listOfNotNull(this, ref).any { it.has("error") || it.has("status") || it.has("outcome") }) return false
    return ref == null ||
        listOf(
            "task_id",
            "type",
            "attachments_used",
            "output",
            "text",
            "message",
            "goal_resume",
            "display",
            "notice",
        ).all { key -> !ref.has(key) || has(key) && ref.opt(key) == opt(key) }
}

internal fun JSONObject.isCommandOutput(): Boolean =
    unambiguousAction() &&
        opt("type") == "exec" &&
        opt("output") is String &&
        !has("message") &&
        !has("text") &&
        !has("goal_resume") &&
        !has("task_id") &&
        (!has("attachments_used") || opt("attachments_used") is Boolean)

internal fun SideDestination.validTaskId(value: String): Boolean = !slash && value.matches(Regex(prefix.drop(1) + "_[a-f0-9]{6}"))

internal fun JSONObject.sideTaskId(destination: SideDestination): String? {
    if (!unambiguousAction() ||
        has("type") ||
        has("output") ||
        has("attachments_used") ||
        has("message") ||
        has("text") ||
        has("goal_resume")
    ) {
        return null
    }
    return (opt("task_id") as? String)?.takeIf(destination::validTaskId)
}

internal fun JSONObject.workflowReceipt(
    profile: String,
    sessionId: String,
    command: String,
    epoch: String? = null,
): SafeWorkflowDispatchResult {
    val unknown = SafeWorkflowDispatchResult.Unconfirmed
    if (!matchesCommandSource(profile, sessionId, epoch) || !unambiguousAction()) return unknown
    if (isCommandOutput() && opt("attachments_used") != true) {
        // Both 1.0.0 and 1.0.8 return an explicit string, including "" for a silent exec.
        return SafeWorkflowDispatchResult.OutputNotice(
            sanitizeFreeTextHostPaths(getString("output")),
        )
    }
    if (opt("type") != "send" ||
        has("output") ||
        has("text") ||
        has("task_id") ||
        has("attachments_used") ||
        has("display") &&
        opt("display") !is String ||
        has("notice") &&
        opt("notice") !is String
    ) {
        return unknown
    }
    val message = (opt("message") as? String)?.takeIf { it.isNotBlank() } ?: return unknown
    val token = opt("goal_resume") as? String
    if (has("goal_resume") && (command != "goal" || token.isNullOrBlank())) return unknown
    val display = (opt("display") as? String)?.trim().orEmpty().ifBlank { message }
    return SafeWorkflowDispatchResult.SendTurn(message, sanitizeFreeTextHostPaths(display), token)
}

/** v1.0.8 acknowledges a pending transfer, never a completed delivery. */
internal fun JSONObject.handoffReceipt(
    profile: String,
    sessionId: String,
    platform: String,
): SessionMutationOutcome<SessionHandoffStatus> {
    if (!actionSignalsAgree() ||
        !matchesActionOwner(profile, sessionId) ||
        opt("queued") != true ||
        opt("session_key") != sessionId ||
        opt("platform") != platform.lowercase() ||
        listOfNotNull(this, optJSONObject("ref")).any { row ->
            row.has("queued") &&
                row.opt("queued") != true ||
                row.has("session_key") &&
                row.opt("session_key") != sessionId ||
                row.has("platform") &&
                row.opt("platform") != platform.lowercase() ||
                row.has("state") &&
                row.opt("state") != "pending" ||
                row.has("status") ||
                row.has("outcome")
        }
    ) {
        return SessionMutationOutcome.UnknownOutcome("请先到接收平台核对转交结果。")
    }
    val home = (opt("home_name") as? String)?.let(::sanitizeFreeTextHostPaths)?.takeIf { it.isNotBlank() }
    return SessionMutationOutcome.Applied(SessionHandoffStatus(platform, "pending", home))
}
