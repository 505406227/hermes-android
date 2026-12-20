package app.hermes.android

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** 快速恢复窗口。长期离线时降低频率，回前台或恢复网络会立即唤醒。 */
internal const val NATIVE_RECONNECT_WINDOW_MS = 120_000L

/** 一次连接撑过这么久再断，算新一轮中断，退避和时长窗口都重新计。 */
internal const val NATIVE_RECONNECT_STABLE_MS = 15_000L

private const val FIRST_DELAY_MS = 500L
private const val MAX_DELAY_MS = 8_000L

internal class NativeReconnectBudget(
    private val now: () -> Long,
) {
    // The existing onLive callback returns Unit. Capture the attempt's clock only
    // during that synchronous call; never keep thread-local state across suspension.
    companion object {
        private val liveListener = ThreadLocal<((NativeReconnectBudget) -> Unit)?>()

        fun startLive(onLive: () -> Unit): NativeReconnectBudget? {
            var budget: NativeReconnectBudget? = null
            val previous = liveListener.get()
            liveListener.set { budget = it }
            try {
                onLive()
            } finally {
                if (previous == null) liveListener.remove() else liveListener.set(previous)
            }
            return budget
        }
    }

    private var checkStartedAt: Long? = null
    private var attempt = 0
    private var attemptStartedAt = now()
    private var connectedAt: Long? = null
    private var outageStartedAt = -1L

    fun beginAttempt() {
        attemptStartedAt = now()
        connectedAt = null
        checkStartedAt = null
    }

    /** 进入实时接收时开始计时，不计入附着、回执和重放耗时。 */
    fun connected() {
        connectedAt = now()
        liveListener.get()?.invoke(this)
    }

    fun checkingReceipt() {
        checkStartedAt = now()
    }

    fun receiptChecked() {
        checkStartedAt = null
    }

    /** 只在服务端明确拒绝或必须由用户决定是否重发时停止。 */
    fun failed(retryable: Boolean): Boolean {
        val t = now()
        val since = connectedAt
        // Only a failed check cuts stability short. The outage window still uses actual failure time.
        if (since != null && (checkStartedAt ?: t) - since >= NATIVE_RECONNECT_STABLE_MS) {
            attempt = 0
            outageStartedAt = t
        } else if (outageStartedAt < 0L) {
            outageStartedAt = attemptStartedAt
        }
        return !retryable
    }

    fun nextDelayMs(): Long {
        if (outageStartedAt >= 0 && now() - outageStartedAt >= NATIVE_RECONNECT_WINDOW_MS) return 30_000L
        val delay = (FIRST_DELAY_MS shl attempt.coerceAtMost(5)).coerceAtMost(MAX_DELAY_MS)
        attempt = (attempt + 1).coerceAtMost(5)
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
