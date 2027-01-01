package app.hermes.android

import android.content.res.Resources
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal enum class RpcGateMode {
    /** Recovery, receipt checks, safe stops, approvals/refusals, and teardown. Never blocked by backoff or offline state. */
    EXEMPT,

    /** Idempotent / read-only business RPCs. Defers pre-send with ServiceReadDeferred. */
    READ,

    /** State-changing business RPCs. Defers pre-send with RpcActionDeferred (maybeAccepted = false, retryable = false). */
    WRITE,
}

internal data class RpcGateOptions(
    val manual: Boolean = true,
    val expectedEpoch: Long? = null,
    val includeSocket: Boolean = true,
)

internal data class RpcGateDecision(
    val mode: RpcGateMode,
    val target: ServiceTarget,
    val allowed: Boolean,
    val revoked: Boolean = false,
    val epochChanged: Boolean = false,
    val issue: ServiceIssue? = null,
    val retryAtMs: Long? = null,
    val blockingTarget: ServiceTarget? = null,
)

/**
 * Pre-send deferral for a mutating RPC that never left the device (0 wire bytes sent).
 * Always reports maybeAccepted = false and retryable = false so drafts stay intact,
 * retry budgets are not consumed, and write coordinators do not report UnknownOutcome.
 */
internal class RpcActionDeferred(
    val issue: ServiceIssue,
    val retryAtMs: Long? = null,
    val epochChanged: Boolean = false,
    val target: ServiceTarget? = null,
) : ApiException(
        message = rpcActionDeferredMessage(issue, epochChanged),
        httpCode = rpcActionDeferredHttpCode(issue),
        retryable = false,
        maybeAccepted = false,
    ) {
    fun localizedMessage(
        resources: Resources,
        now: Long = System.nanoTime() / 1_000_000L,
    ): String =
        when {
            epochChanged -> "网络已变化，未发送。请重新核对后再试。"
            else ->
                serverRetryHint(resources, retryAtMs, now)?.let { "暂缓执行。$it。" }
                    ?: connectionProblem(resources, issue)
        }
}

private fun rpcActionDeferredHttpCode(issue: ServiceIssue): Int =
    when (issue) {
        ServiceIssue.AUTHENTICATION -> 401
        ServiceIssue.PERMISSION -> 403
        ServiceIssue.RATE_LIMITED -> 429
        ServiceIssue.UNSUPPORTED -> 501
        else -> 412
    }

private fun rpcActionDeferredMessage(
    issue: ServiceIssue,
    epochChanged: Boolean,
): String =
    when {
        epochChanged -> "网络已变化，未发送。请重新核对后再试。"
        else -> issue.name
    }

private val attachmentUploadRpcMethods =
    setOf(
        "image.attach_bytes",
        "media.attach_bytes",
        "pdf.attach",
        "file.attach",
        "groups.attachment.upload",
    )

private val stopControlActions =
    setOf("goal.pause", "goal.stop", "goal.cancel", "pause", "stop", "cancel")

private val exemptRpcMethods =
    setOf(
        // Protocol handshake, keepalive, presence & teardown
        "ping",
        "client.hello",
        "client.capabilities",
        "client.activity",
        "runtime.describe",
        "session.detach",
        // Recovery & replay
        "session.resume",
        "session.events.since",
        "session.info",
        "session.active_list",
        // Receipt confirmation & settlement
        "prompt.receipt",
        "prompt.recheck_detached_hold",
        "prompt.resolve_unknown",
        // Safe stop, cancel, lock & revocation
        "session.interrupt",
        "prompt.cancel",
        "subagent.interrupt",
        "process.kill",
        "groups.stop",
        "groups.disband",
        "groups.discard",
        "groups.peer.revoke",
        "handoff.fail",
        "display.stop",
        "display.lease.release",
        "vault.lock",
        // Live interactive approval / clarify / refusal replies
        "approval.respond",
        "approval.pending",
        "approval.received",
        "clarify.respond",
        "clarify.lock",
        "groups.approve",
        "connection.respond",
    )

private val readRpcMethods =
    setOf(
        "session.context_breakdown",
        "session.stats",
        "session.worktrees",
        "session.foreign.list",
        "session.foreign.preview",
        "session.list",
        "session.control.read",
        "config.get",
        "model.options",
        "handoff.state",
        "subagent.roster",
        "subagent.list",
        "subagent.tail",
        "process.list",
        "bot_delivery.list",
        "prompt.history.list",
        "inbox.list",
        "profiles.list",
        "profiles.describe",
        "profiles.get_asset",
        "projects.list",
        "projects.for_cwd",
        "projects.tree",
        "projects.project_sessions",
        "groups.capabilities",
        "groups.list",
        "groups.log",
        "groups.state",
        "groups.attachment.download",
        "usage.bars",
        "billing.state",
        "billing.charge_status",
        "subscription.state",
        "subscription.preview",
        "free_tier.status",
        "connectors.catalog",
        "connectors.list",
        "connectors.operation.status",
        "connectors.accounts",
        "connectors.tools",
        "connectors.policy.get",
        "display.status",
        "display.thumbnail",
        "vault.list",
        "vault.sources",
        "rollback.list",
        "rollback.diff",
        "onboarding.state",
    )

private fun JSONObject.nonBlankField(key: String): String? = (opt(key) as? String)?.takeIf(String::isNotBlank)

private fun JSONObject.isStopControlAction(): Boolean = (opt("action") as? String)?.trim()?.lowercase() in stopControlActions

internal fun rpcGateMode(
    method: String,
    params: JSONObject = JSONObject(),
): RpcGateMode =
    when {
        method in exemptRpcMethods -> RpcGateMode.EXEMPT
        method == "session.control" && params.isStopControlAction() -> RpcGateMode.EXEMPT
        method == "cron.manage" && params.opt("action") == "list" -> RpcGateMode.READ
        method in readRpcMethods -> RpcGateMode.READ
        else -> RpcGateMode.WRITE
    }

/**
 * Canonical opaque ServiceTarget for any gateway RPC.
 * Never places user prose, command arguments, or credentials into state keys.
 */
internal fun ServiceAvailability.rpcTarget(
    method: String,
    profile: String,
    params: JSONObject = JSONObject(),
): ServiceTarget {
    if (method.startsWith("groups.")) return groupTarget(method, profile, params)
    val session = params.nonBlankField("session_id")
    val attachmentName =
        if (method in attachmentUploadRpcMethods) {
            params.nonBlankField("filename") ?: params.nonBlankField("name")
        } else {
            null
        }
    val subOperation =
        when (method) {
            "config.get", "config.set" -> params.nonBlankField("key")
            "session.mutate" -> params.nonBlankField("operation")
            "command.dispatch" -> params.nonBlankField("name")
            "session.control" -> params.nonBlankField("action")
            "cron.manage" -> params.nonBlankField("action")
            "slash.exec" ->
                params.nonBlankField("command")?.let { SideDestination.parse(it)?.prefix?.removePrefix("/") }
            else -> null
        }
    val subjectId =
        when (method) {
            "session.foreign.preview", "session.foreign.import" ->
                params.nonBlankField("id")?.takeIf(::isSafeOpaqueForeignSessionId)
            "subagent.tail", "subagent.interrupt", "subagent.steer" ->
                params.nonBlankField("subagent_id")?.takeIf { it.length <= 128 && it.none(Char::isISOControl) }
            "process.kill" ->
                params.nonBlankField("process_id")?.takeIf { it.length <= 128 && it.none(Char::isISOControl) }
            "projects.project_sessions" ->
                params.nonBlankField("project_id")?.takeIf(ProjectMembership::validId)
            else -> null
        }
    return rpc(
        method = method,
        profile = profile,
        session = session,
        attachmentName = attachmentName,
        subOperation = subOperation,
        subjectId = subjectId,
    )
}

internal fun ServiceAvailability.rpcEpoch(
    method: String,
    profile: String,
    params: JSONObject = JSONObject(),
): Long = epochFor(rpcTarget(method, profile, params))

internal fun ServiceAvailability.evaluateRpc(
    method: String,
    profile: String,
    params: JSONObject = JSONObject(),
    manual: Boolean = true,
    expectedEpoch: Long? = null,
    includeSocket: Boolean = true,
    includeGatewayTicket: Boolean = false,
    enforceRevocationOnExempt: Boolean = true,
): RpcGateDecision {
    val target = rpcTarget(method, profile, params)
    val mode = rpcGateMode(method, params)
    if (mode == RpcGateMode.EXEMPT) {
        if (enforceRevocationOnExempt) {
            val revoked = revocationIssue(target)
            if (revoked != null) {
                return RpcGateDecision(
                    mode = mode,
                    target = target,
                    allowed = false,
                    revoked = true,
                    issue = revoked,
                    blockingTarget = target,
                )
            }
        }
        return RpcGateDecision(mode = mode, target = target, allowed = true)
    }
    val targets =
        buildList(3) {
            if (includeGatewayTicket) {
                addAll(gatewayReads(profile))
            } else if (includeSocket) {
                add(socket(profile))
            }
            add(target)
        }
    val admission = evaluateTargets(targets, manual = manual, expectedEpoch = expectedEpoch)
    return RpcGateDecision(
        mode = mode,
        target = target,
        allowed = admission.allowed,
        revoked = admission.revoked,
        epochChanged = admission.epochChanged,
        issue = admission.issue,
        retryAtMs = admission.retryAtMs,
        blockingTarget = admission.blockingTarget,
    )
}

internal fun ServiceAvailability.mayAttemptRpc(
    method: String,
    profile: String,
    params: JSONObject = JSONObject(),
    manual: Boolean = false,
    expectedEpoch: Long? = null,
    includeSocket: Boolean = true,
    includeGatewayTicket: Boolean = false,
): Boolean =
    evaluateRpc(
        method = method,
        profile = profile,
        params = params,
        manual = manual,
        expectedEpoch = expectedEpoch,
        includeSocket = includeSocket,
        includeGatewayTicket = includeGatewayTicket,
    ).allowed

internal fun ServiceAvailability.requireRpc(
    method: String,
    profile: String,
    params: JSONObject = JSONObject(),
    manual: Boolean = true,
    expectedEpoch: Long? = null,
    includeSocket: Boolean = true,
    includeGatewayTicket: Boolean = false,
    enforceRevocationOnExempt: Boolean = true,
): ServiceTarget {
    val decision =
        evaluateRpc(
            method = method,
            profile = profile,
            params = params,
            manual = manual,
            expectedEpoch = expectedEpoch,
            includeSocket = includeSocket,
            includeGatewayTicket = includeGatewayTicket,
            enforceRevocationOnExempt = enforceRevocationOnExempt,
        )
    if (decision.allowed) return decision.target
    if (decision.revoked) {
        throw CancellationException(if (decision.mode == RpcGateMode.READ) "读取范围已变化" else "操作范围已变化")
    }
    val issue = decision.issue ?: ServiceIssue.CONNECTION
    if (decision.mode == RpcGateMode.READ) {
        throw ServiceReadDeferred(issue, decision.retryAtMs)
    }
    throw RpcActionDeferred(
        issue = issue,
        retryAtMs = decision.retryAtMs,
        epochChanged = decision.epochChanged,
        target = decision.blockingTarget ?: decision.target,
    )
}
