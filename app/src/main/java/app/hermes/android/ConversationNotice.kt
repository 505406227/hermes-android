package app.hermes.android

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// Hermes also stores these display-only rows in older sessions without a display_kind.
private const val NOT_PROCESSED =
    "Your request was not processed. Send it again if you still want me to carry it out."
private const val PARTIAL =
    "This turn did not complete. Some actions may already have run; verify their effects before resending."
private const val INTERRUPTED_TASK =
    "An automated delivery was interrupted and was not run again. Some actions may already have run; verify their effects."
private const val CHANGED_KEY = "模型账号已变更，请新建对话"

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
                "launch_credentials_unavailable" -> CHANGED_KEY
                "workspace_unavailable" -> "暂时无法访问工作区，请检查工作区权限"
                "gateway_connection", "host_error", "interpreter_shutdown", "loop_error" -> "服务处理已中断，部分操作可能已完成，请先核对"
                else -> null
            }
        "streaming" -> if (code == "stream_drop") "回复连接已中断，请核对原任务，部分操作可能已完成" else null
        "runtime" -> if (code == "agent_init_failed") "未能启动本次任务，请检查模型和服务设置" else null
        else -> null
    }
}

// Match the gateway's fixed interruption notice only. This never authorizes a resend.
internal fun providerWaitInterrupted(detail: String) =
    detail.trim().startsWith("Operation interrupted: waiting for the provider to recover", ignoreCase = true)

internal const val PROVIDER_WAIT_INTERRUPTED = "等待模型服务恢复时，任务已中断。请先核对记录。"

private const val NOT_PROCESSED_LABEL = "Hermes 未完成这次请求。请先核对记录。"
private const val INTERRUPTED_LABEL = "任务中断，部分操作可能已完成"
private const val TOO_LONG_LABEL = "对话太长了，请压缩上下文"
private const val RATE_LIMIT_LABEL = "模型正忙，请稍后再试"
private const val KEY_LABEL = "请检查模型密钥"
private const val TOO_LARGE_LABEL = "请减少一些附件"
private const val MODEL_LABEL = "请换一个模型"
private const val BUSY_LABEL = "请等上一条回复完成"
private const val FAILURE_LABEL = "这次没能完成回复"

// A persisted preview already contains the public notice. Only exact, app-owned labels
// can skip a second translation. An arbitrary failed payload must still be redacted.
private val previewNotices =
    setOf(
        NOT_PROCESSED_LABEL,
        INTERRUPTED_LABEL,
        CHANGED_KEY,
        PROVIDER_WAIT_INTERRUPTED,
        TOO_LONG_LABEL,
        RATE_LIMIT_LABEL,
        KEY_LABEL,
        TOO_LARGE_LABEL,
        MODEL_LABEL,
        BUSY_LABEL,
        FAILURE_LABEL,
    )

internal fun transcriptNotice(
    body: String,
    displayKind: String? = null,
    fromPreview: Boolean = false,
): String? {
    val value = body.trim()
    return when {
        value == NOT_PROCESSED -> NOT_PROCESSED_LABEL
        value == PARTIAL || value == INTERRUPTED_TASK -> INTERRUPTED_LABEL
        value.startsWith("⚠") && value.substringAfterLast("\n\n").startsWith("Details: launch_credentials_unavailable") -> CHANGED_KEY
        fromPreview && displayKind == "failed_turn" && value in previewNotices -> value
        displayKind == "failed_turn" -> conversationFailure(value)
        else -> null
    }
}

private val HTTP_429_REGEX = Regex("""\b(?:http\s*)?429\b""", RegexOption.IGNORE_CASE)
private val HTTP_401_REGEX = Regex("""\b(?:http\s*)?401\b""", RegexOption.IGNORE_CASE)
private val HTTP_413_REGEX = Regex("""\b(?:http\s*)?413\b""", RegexOption.IGNORE_CASE)
private val HTTP_404_REGEX = Regex("""\b(?:http\s*)?404\b""", RegexOption.IGNORE_CASE)

/** Called only for confirmed failure payloads. Never rewrite an ordinary technical answer. */
internal fun conversationFailure(detail: String): String {
    val value = detail.trim()
    return when {
        "launch_credentials_unavailable" in value -> CHANGED_KEY
        value == CHANGED_KEY -> value
        providerWaitInterrupted(value) -> PROVIDER_WAIT_INTERRUPTED
        value == NOT_PROCESSED -> NOT_PROCESSED_LABEL
        value == PARTIAL || value == INTERRUPTED_TASK -> INTERRUPTED_LABEL
        "context_overflow" in value -> TOO_LONG_LABEL
        "rate_limit" in value || HTTP_429_REGEX.containsMatchIn(value) || "限流" in value -> RATE_LIMIT_LABEL
        HTTP_401_REGEX.containsMatchIn(value) || "invalid_api_key" in value || "密钥" in value -> KEY_LABEL
        HTTP_413_REGEX.containsMatchIn(value) || "内容过大" in value -> TOO_LARGE_LABEL
        "model_not_found" in value || HTTP_404_REGEX.containsMatchIn(value) -> MODEL_LABEL
        "session_busy" in value -> BUSY_LABEL
        else -> FAILURE_LABEL
    }
}
