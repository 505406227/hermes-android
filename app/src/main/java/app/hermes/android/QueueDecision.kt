package app.hermes.android

import org.json.JSONObject

/**
 * One reviewed operation on one attached session. A resume is never evidence of local queue consent.
 * An unknown admission represents the whole claim, which may have several rows or a saved result.
 */
internal data class QueueDecision(
    val queue: ServerQueue,
    val row: ServerQueueRow? = null,
) {
    val resolving: Boolean get() = row?.isLostUnknown == true
    private val resume = if (row == null) QueueResumeRequest(queue.sessionId, queue.epoch) else null
    private val cancel = if (row != null && !resolving) QueueCancelRequest(queue.sessionId, queue.epoch, row.id) else null
    private val resolve =
        if (row != null && resolving) {
            row.identity?.generation?.let { QueueResolveUnknownRequest(queue.sessionId, queue.epoch, row.id, it) }
        } else {
            null
        }

    val method: String get() = resume?.method ?: cancel?.method ?: requireNotNull(resolve).method

    fun accepts(fresh: ServerQueue): Boolean =
        fresh == queue &&
            when {
                resume != null -> fresh.acceptsResume(resume)
                cancel != null -> fresh.acceptsCancel(cancel) && row == fresh.rows.singleOrNull { it.id == cancel.admissionId }
                resolve != null -> fresh.acceptsResolveUnknown(resolve) && row == fresh.rows.singleOrNull { it.id == resolve.admissionId }
                else -> false
            }

    fun params(): JSONObject {
        check(accepts(queue))
        return resume?.params() ?: cancel?.params() ?: requireNotNull(resolve).params()
    }

    fun receipt(
        reply: JSONObject,
        fresh: ServerQueue?,
    ): TaskReceipt {
        val unknown = TaskReceipt.Unconfirmed("操作结果未确认。请刷新队列，核对原消息。")
        val acknowledged = resume?.acknowledged(reply) ?: cancel?.acknowledged(reply) ?: resolve?.acknowledged(reply)
        if (!accepts(queue) ||
            acknowledged != true ||
            fresh == null ||
            !queue.sameAuthority(fresh)
        ) {
            return unknown
        }
        val ref = reply.optJSONObject("ref") ?: return unknown
        val profile = ref.nativeText("profile_id").takeIf(String::isNotBlank)?.let(::phoneTextDigest) ?: return unknown
        if (ref.opt("session_id") != queue.sessionId ||
            queue.rows.any { it.identity?.profile != profile } ||
            queue.hidden.values.any { it?.profile != profile } ||
            fresh.rows.any { it.identity?.profile != profile } ||
            fresh.hidden.values.any { it?.profile != profile }
        ) {
            return unknown
        }
        if (row == null) {
            // v1.0.8 returns a SessionHandle. Only a second, independent subscription can prove release.
            if (reply.nativeInteger("authority_epoch") != queue.authorityEpoch ||
                reply.nativeInteger("execution_generation")?.let { it >= requireNotNull(queue.generation) } != true ||
                !fresh.supportsHold ||
                fresh.isPausedOrHeld
            ) {
                return unknown
            }
            return TaskReceipt.Completed("服务器队列已恢复。")
        }
        val source = row.identity ?: return unknown
        val actual = QueueIdentity.read(reply) ?: return unknown
        if (reply.opt("admission_id") != row.id ||
            actual.sequence != source.sequence ||
            actual.authorityEpoch !in setOf(source.authorityEpoch, queue.authorityEpoch) ||
            source.generation != null &&
            source.generation != actual.generation ||
            !reply.matchesExpectedSubmissionId("input_id", row.inputId)
        ) {
            return unknown
        }
        if (!resolving && reply.opt("status") == "started" && actual.generation != null) {
            return TaskReceipt.Acknowledged("服务器已收到请求。本轮是否已停止，请查看会话。")
        }
        if (reply.opt("status") != "terminal" || fresh.rows.any { it.id == row.id } || row.id in fresh.hidden) return unknown
        return when (reply.opt("outcome")) {
            "cancelled" -> if (!resolving) TaskReceipt.Completed("已撤回排队消息。") else unknown
            "interrupted" -> if (actual.generation != null) TaskReceipt.Completed("本轮已中断。已执行的操作不会撤销。") else unknown
            "completed" -> TaskReceipt.Completed("本轮已完成。请查看结果。")
            else -> unknown
        }
    }
}
