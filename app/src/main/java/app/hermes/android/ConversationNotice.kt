package app.hermes.android

// Hermes also stores these display-only rows in older sessions without a display_kind.
private const val NotProcessed = "Your request was not processed. Send it again if you still want me to carry it out."
private const val Partial = "This turn did not complete. Some actions may already have run; verify their effects before resending."
private const val InterruptedTask = "An automated delivery was interrupted and was not run again. Some actions may already have run; verify their effects."
private const val ChangedKey = "模型账号已变更，请新建对话"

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
