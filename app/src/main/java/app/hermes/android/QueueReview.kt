package app.hermes.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException

/** A review expires on a turn, access, route or session change. Errors keep the previous display only. */
internal class QueueReview(
    val owner: SessionActionOwner,
    private val sprint: SprintWorkspaceController,
    private val access: TaskAccess,
) {
    private var target: TaskLocation? = null
    private var route = access.routeEpoch
    private val gate = TaskActionGate()
    private val key = owner.session.key
    var snapshot by mutableStateOf<ServerQueue?>(null)
        private set
    var reading by mutableStateOf(false)
        private set
    var checked by mutableStateOf(false)
        private set
    val busy get() = reading || gate.busy
    val current: Boolean
        get() = owner.allowed() && access.routeEpoch == route && access.actionable(target) === owner.session
    val writable: Boolean
        get() = checked && current && snapshot?.verified == true

    fun beginRead(writing: Boolean) {
        reading = true
        checked = false
        if (!writing) {
            target = access.locate(owner.session)
            route = access.routeEpoch
        }
    }

    fun endRead() {
        reading = false
    }

    fun observe(queue: ServerQueue) {
        if (owner.allowed() && queue.sessionId == owner.id) {
            snapshot = queue
            checked = current
            if (checked && queue.isPausedOrHeld) {
                owner.session.pausePendingQueue("服务器队列需要核对。手机队列已暂停。")
            }
        }
    }

    fun invalidate() {
        checked = false
    }

    suspend fun submit(choice: QueueDecision): TaskReceipt =
        gate.run {
            val before = snapshot
            if (!writable ||
                reading ||
                before == null ||
                !choice.accepts(before) ||
                sprint.serverQueueResuming[key] == true
            ) {
                return@run TaskReceipt.Refused("队列或权限已变化。请刷新后核对。")
            }
            val release = choice.row == null
            var submitted = false
            var verified = false
            checked = false
            if (release) sprint.serverQueueResuming[key] = true
            try {
                val result =
                    owner.dispatchDecision(choice, { current }, ::observe) {
                        submitted = true
                        checked = false
                    }
                verified = result is TaskReceipt.Completed && current && checked
                if (!verified) checked = false
                result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                checked = false
                val message = owner.errorMessage(error, submitted)
                if (submitted) TaskReceipt.Unconfirmed(message) else TaskReceipt.Refused(message)
            } finally {
                if (release && owner.retainsAccess()) {
                    sprint.serverQueueResuming.remove(key)
                    if (submitted && !verified) {
                        // An uncertain release must not authorize local sends, even if a read raced the write.
                        sprint.serverQueueHeld[key] = true
                        sprint.serverQueueError[key] = "未确认服务器是否已恢复。请打开队列核对。"
                    } else if (verified) {
                        sprint.serverQueueHeld[key] = false
                        sprint.serverQueueError.remove(key)
                    }
                }
            }
        }
}
