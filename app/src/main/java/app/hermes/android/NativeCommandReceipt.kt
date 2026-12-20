package app.hermes.android

import org.json.JSONObject

/** Check optional owner echoes without requiring fields that the pinned gateways do not send. */
internal fun JSONObject.matchesActionOwner(
    profile: String,
    sessionId: String,
): Boolean {
    if (has("ref") && optJSONObject("ref") == null) return false
    return listOfNotNull(this, optJSONObject("ref")).all {
        !it.hasReceiptError() &&
            (!it.has("session_id") || it.opt("session_id") == sessionId) &&
            (!it.has("profile") || it.opt("profile") == profile)
    }
}

/** A write may have taken effect even when the returned object contradicts itself. */
private fun JSONObject.unambiguousAction(): Boolean =
    !has("error") &&
        !hasReceiptError() &&
        !has("status") &&
        !has("outcome") &&
        listOf("success", "accepted", "delivered").all { !has(it) || opt(it) == true }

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
): SafeWorkflowDispatchResult {
    val unknown = SafeWorkflowDispatchResult.Unconfirmed
    if (!matchesActionOwner(profile, sessionId) || !unambiguousAction()) return unknown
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
