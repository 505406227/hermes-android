package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

/** Called from the main thread. The gate belongs to a reviewed target and survives recomposition. */
internal class TaskActionGate {
    var busy by mutableStateOf(false)
        private set

    suspend fun run(action: suspend () -> TaskReceipt): TaskReceipt {
        if (busy) return TaskReceipt.Refused("正在处理。请等待结果。")
        busy = true
        return try {
            action()
        } finally {
            busy = false
        }
    }
}

internal typealias QueueSend = suspend (String, JSONObject, () -> Unit) -> JSONObject
internal typealias QueueAttachment = suspend (Boolean, suspend (ServerQueue, QueueSend) -> Unit) -> Unit

/** Every write is preceded by a fresh read. Reconnecting never invokes a write or repeats it. */
internal suspend fun QueueDecision.execute(
    current: () -> Boolean,
    attach: QueueAttachment,
    onSnapshot: (ServerQueue) -> Unit,
    onSubmitted: () -> Unit,
): TaskReceipt {
    val changed = TaskReceipt.Refused("队列或权限已变化。请重新核对。")
    val unknown = TaskReceipt.Unconfirmed("操作结果未确认。请刷新队列，核对原消息。")
    if (!current()) return changed
    var response: JSONObject? = null
    var submitted = false
    attach(true) { fresh, send ->
        if (current()) onSnapshot(fresh)
        if (!submitted && current() && accepts(fresh)) {
            response =
                send(method, params()) {
                    if (submitted || !current()) throw NativeTurnUnconfirmed()
                    submitted = true
                    onSubmitted()
                }
        }
    }
    if (!submitted) return changed
    val reply = response ?: return unknown
    if (!current()) return unknown
    var observed: ServerQueue? = null
    attach(false) { fresh, _ ->
        if (current() && queue.sameAuthority(fresh)) {
            observed = fresh
            onSnapshot(fresh)
        }
    }
    return if (current()) receipt(reply, observed) else unknown
}

internal suspend fun SessionActionOwner.dispatchDecision(
    decision: QueueDecision,
    current: () -> Boolean,
    onSnapshot: (ServerQueue) -> Unit,
    onSubmitted: () -> Unit,
): TaskReceipt =
    decision.execute(
        current = { allowed() && current() && decision.queue.sessionId == id },
        attach = { write, use ->
            attached(write) { connection, attachment ->
                val fresh = attachment.serverQueue() ?: return@attached
                use(fresh) { method, params, check ->
                    connection.call(method, params) {
                        verify()
                        if (connection.subscription != NativeGatewaySubscription(id, decision.queue.epoch)) {
                            throw ApiException("会话已变化。请重新打开。", 403)
                        }
                        check()
                    }
                }
            }
        },
        onSnapshot = onSnapshot,
        onSubmitted = onSubmitted,
    )
