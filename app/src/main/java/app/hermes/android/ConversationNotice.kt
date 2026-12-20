package app.hermes.android

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Hermes also stores these display-only rows in older sessions without a display_kind.
private const val NotProcessed = "Your request was not processed. Send it again if you still want me to carry it out."
private const val Partial = "This turn did not complete. Some actions may already have run; verify their effects before resending."
private const val InterruptedTask = "An automated delivery was interrupted and was not run again. Some actions may already have run; verify their effects."
private const val ChangedKey = "模型账号已变更，请新建对话"

/** Only a typed gateway field on a failed event/receipt supplies this advisory. It never controls retry. */
internal fun JSONObject.failureSurfaceNotice(
    now: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
): String? {
    val surface = optJSONObject("error_surface") ?: return null
    val layer = surface.opt("layer") as? String ?: return null
    val code = surface.opt("code") as? String ?: return null
    val retryable = surface.opt("retryable") as? Boolean ?: return null

    fun limit(reason: String): String {
        val seconds = (surface.opt("resets_at") as? Number)?.toDouble()
        val reset = seconds?.takeIf { it.isFinite() && it > now / 1_000.0 && it < now / 1_000.0 + 366 * 86_400 }
        if (reset != null) {
            val local = Instant.ofEpochSecond(kotlin.math.ceil(reset).toLong()).atZone(zone)
            return "$reason，预计 ${local.format(DateTimeFormatter.ofPattern("M月d日 HH:mm"))} 恢复（本地时间）"
        }
        return if (retryable) "$reason，请稍后核对" else "$reason，请检查模型服务额度"
    }
    return when (layer) {
        "auth" ->
            when (code) {
                "auth", "auth_permanent", "invalid_api_key" -> "模型服务认证失败，请检查登录状态或密钥"
                else -> null
            }
        "billing" ->
            when (code) {
                "usage_window" -> limit("这段时间的模型用量已达上限")
                "free_plan_limit" -> limit("免费方案用量已达上限")
                "billing", "billing_unverified" -> "模型服务未确认可用额度，请检查账户"
                else -> null
            }
        "provider", "endpoint" ->
            when (code) {
                "rate_limit", "free_tier_rate_limited" -> limit("模型请求已达到频率限制")
                "free_tier_at_capacity", "free_tier_outage", "overloaded", "server_error" -> "模型服务暂时不可用，请稍后核对"
                "context_overflow" -> "对话太长了，请压缩上下文"
                "model_not_found", "invalid_provider" -> "找不到当前模型或供应商，请检查模型选择"
                "content_policy_blocked", "provider_policy_blocked", "data_policy_denied", "guardrail_blocked", "region_blocked" ->
                    "模型服务拒绝了本次请求，请核对服务限制"
                "reasoning_configuration" -> "当前思考设置不可用，请核对模型和档位"
                "timeout", "local_runtime_unavailable" -> "无法连接模型服务，请核对原任务进度"
                "ssl_cert_verification" -> "无法确认模型服务身份，请检查服务端证书"
                "empty_response", "invalid_response" -> "模型未返回可用回答，请先核对原任务"
                "truncated" -> "回答未完整生成，请核对已完成的部分"
                else -> null
            }
        "gateway" ->
            when (code) {
                "session_busy" -> "请等上一条回复完成"
                "launch_credentials_unavailable" -> ChangedKey
                "workspace_unavailable" -> "暂时无法访问工作区，请检查工作区权限"
                "gateway_connection", "host_error", "interpreter_shutdown", "loop_error" -> "服务处理已中断，部分操作可能已完成，请先核对"
                else -> null
            }
        "streaming" -> if (code == "stream_drop") "回复连接已中断，请核对原任务，部分操作可能已完成" else null
        "runtime" -> if (code == "agent_init_failed") "未能启动本次任务，请检查模型和服务设置" else null
        else -> null
    }
}

internal fun transcriptNotice(body: String, displayKind: String? = null): String? {
    val value = body.trim()
    return when {
        value == NotProcessed -> "这条消息没有发出"
        value == Partial || value == InterruptedTask -> "任务中断，部分操作可能已完成"
        value.startsWith("⚠") && value.substringAfterLast("\n\n").startsWith("Details: launch_credentials_unavailable") -> ChangedKey
        displayKind == "failed_turn" -> conversationFailure(value)
        else -> null
    }
}

/** Called only for confirmed failure payloads. Never rewrite an ordinary technical answer. */
internal fun conversationFailure(detail: String): String {
    val value = detail.trim()
    return when {
        "launch_credentials_unavailable" in value -> ChangedKey
        value == ChangedKey -> value
        value == NotProcessed -> "这条消息没有发出"
        value == Partial || value == InterruptedTask -> "任务中断，部分操作可能已完成"
        "context_overflow" in value -> "对话太长了，请压缩上下文"
        "rate_limit" in value || "429" in value || "限流" in value -> "模型正忙，请稍后再试"
        "401" in value || "invalid_api_key" in value || "密钥" in value -> "请检查模型密钥"
        "413" in value || "内容过大" in value -> "请减少一些附件"
        "model_not_found" in value || "404" in value -> "请换一个模型"
        "session_busy" in value -> "请等上一条回复完成"
        else -> "这次没能完成回复"
    }
}
