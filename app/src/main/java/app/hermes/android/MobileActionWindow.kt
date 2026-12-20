package app.hermes.android

import java.util.concurrent.atomic.AtomicBoolean

/** Hermes 1.0.8 can cache a negative check for 30 seconds. Expiry is not a discovery receipt. */
internal const val MOBILE_TOOL_CHECK_WAIT = 30_000L

internal fun mobileFirstSendHold(
    newChat: Boolean,
    registeredAt: Long?,
    now: Long,
): String? {
    if (!newChat) return null
    if (registeredAt == null) return "正在登记手机，草稿已保留。"
    val left = registeredAt + MOBILE_TOOL_CHECK_WAIT - now
    if (left <= 0) return null
    return "等待服务更新工具列表。请在 ${(left + 999) / 1_000} 秒后手动发送，草稿已保留。"
}

internal fun mobileDiscoveryNotice(
    newChat: Boolean,
    registeredAt: Long?,
    now: Long,
): String {
    if (registeredAt == null) return "正在登记手机，尚未确认工具可用。"
    val hold = mobileFirstSendHold(newChat, registeredAt, now)
    return when {
        hold != null -> "手机正在接收申请。$hold"
        newChat -> "手机正在接收申请。可手动发送，能否使用工具取决于本次私聊。"
        else -> "手机正在接收申请。原私聊可能仍看不到工具。"
    }
}

/** A single, non-renewable foreground approval. Its time includes navigation and registration. */
internal class MobileActionWindow(
    private val grant: PhoneProfileAccess,
    private val accepted: Long,
    private val present: () -> Boolean,
) {
    val expires = accepted + 5 * 60_000L
    private val closed = AtomicBoolean()

    fun remaining(now: Long): Long {
        if (closed.get()) return 0L
        if (!grant.current || now !in accepted until expires || !present()) close()
        return if (closed.get()) 0L else expires - now
    }

    fun close() {
        closed.set(true)
    }
}
