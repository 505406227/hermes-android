package app.hermes.android

import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/** A recorded admission is never submitted again, even if its worker disappeared. */
internal data class NativeHeldTurn(
    val sessionId: String,
    val admissionId: String,
    val generation: Long,
    val checkAfter: Long?,
) {
    val notice: String get() = if (checkAfter == null) {
        "Hermes 已接收消息，执行结果仍待核对。原消息不会重发。"
    } else {
        "Hermes 暂时无法确认任务是否仍在执行，已保留原消息。"
    }

    suspend fun recheck(connection: NativeGatewayConnection): String {
        if (checkAfter == null || System.currentTimeMillis() < checkAfter) return notice
        if (connection.contract != NativeChatContract.SessionAuthority || connection.subscription?.sessionId != sessionId) {
            return notice
        }
        return try {
            val params = JSONObject().put("session_id", sessionId).put("admission_id", admissionId)
                .put("execution_generation", generation)
            when (connection.call("prompt.recheck_detached_hold", params).nativeText("status")) {
                "alive" -> "任务仍在执行，正在核对进度。"
                "dead" -> "任务已停止，正在核对结果。"
                else -> notice
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: NativeGatewayRpcException) {
            when (error.reason) {
                "permission_denied" -> "当前账号无权核对这项任务。原消息不会重发。"
                else -> notice
            }
        }
    }
}

internal fun NativeAttachment.heldTurn(admission: String, generation: Long?, now: Long = System.currentTimeMillis()): NativeHeldTurn? {
    if (contract != NativeChatContract.SessionAuthority || generation == null || generation < 0 || admission.isBlank()) return null
    val pending = snapshot.optJSONArray("pending") ?: return null
    val row = (0 until pending.length()).mapNotNull(pending::optJSONObject).singleOrNull {
        it.opt("admission_id") == admission && it.opt("status") == "unknown" &&
            it.nativeInteger("execution_generation") == generation && it.optJSONObject("ref")?.opt("session_id") == sessionId
    } ?: return null
    val window = row.optJSONObject("detached_hold")
    val remaining = (window?.opt("remaining_s") as? Number)?.toDouble()
    val checkAfter = window?.takeIf {
        remaining != null && remaining.isFinite() && remaining >= 0 &&
            it.opt("check_deadline_at") is Number && it.opt("first_detected_at") is Number
    }?.promptDeadline(now)
    return NativeHeldTurn(sessionId, admission, generation, checkAfter)
}
