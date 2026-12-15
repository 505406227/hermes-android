package app.hermes.android

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** 原生网关断线后静默重连的总时长。超过它才向用户显示断开和重试入口。 */
internal const val NATIVE_RECONNECT_WINDOW_MS = 120_000L

/** 一次连接撑过这么久再断，算新一轮中断，退避和时长窗口都重新计。 */
internal const val NATIVE_RECONNECT_STABLE_MS = 15_000L

private const val FIRST_DELAY_MS = 500L
private const val MAX_DELAY_MS = 8_000L

/**
 * 一次中断期内的重连预算：退避 0.5、1、2、4、8 秒，之后保持 8 秒，总计约两分钟。
 * 只在“连上过并稳定了一阵”之后才把计数清零，反复秒断的情况仍会按时放弃。
 */
internal class NativeReconnectBudget(
    private val now: () -> Long,
) {
    private var attempt = 0
    private var attemptStartedAt = now()
    private var outageStartedAt = -1L

    fun beginAttempt() {
        attemptStartedAt = now()
    }

    /** 记一次失败。返回 true 表示预算用完（或错误不可重试），应停止静默重连。 */
    fun failed(retryable: Boolean): Boolean {
        val t = now()
        if (t - attemptStartedAt >= NATIVE_RECONNECT_STABLE_MS) {
            attempt = 0
            outageStartedAt = -1L
        }
        if (outageStartedAt < 0L) outageStartedAt = attemptStartedAt
        return !retryable || t - outageStartedAt >= NATIVE_RECONNECT_WINDOW_MS
    }

    fun nextDelayMs(): Long {
        val delay = (FIRST_DELAY_MS shl attempt.coerceAtMost(5)).coerceAtMost(MAX_DELAY_MS)
        attempt++
        return delay
    }
}

/** 回到前台或网络恢复时叫醒正在退避的重连，不必等完整的退避间隔。 */
internal object NativeReconnectWake {
    private val wakes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    fun fire() {
        wakes.tryEmit(Unit)
    }

    suspend fun pause(millis: Long) {
        withTimeoutOrNull(millis) { wakes.first() }
    }
}
