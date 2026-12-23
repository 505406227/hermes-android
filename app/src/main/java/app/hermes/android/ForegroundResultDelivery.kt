package app.hermes.android

import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

internal enum class ResultDeliveryChoice { CHECK, RESUBMIT, CANCEL }

/**
 * Held by a single foreground task. No body, token, session handle or device action is stored
 * here or put in saved UI state. A choice cannot authorize a different claim.
 */
internal class ForegroundResultDelivery(
    private val remainingMillis: () -> Long,
    private val current: () -> Boolean,
    private val verifyAccess: suspend () -> Unit = {},
    private val choose: suspend () -> ResultDeliveryChoice,
) {
    private val asked = AtomicBoolean()

    fun valid(): Boolean = remainingMillis() > 0 && current()

    suspend fun confirmStillAuthorized(): Boolean {
        if (!valid()) return false
        return withTimeoutOrNull(remainingMillis()) {
            verifyAccess()
            valid()
        } == true
    }

    suspend fun offer(): ResultDeliveryChoice {
        if (!valid() || !asked.compareAndSet(false, true)) return ResultDeliveryChoice.CANCEL
        val choice = withTimeoutOrNull(remainingMillis()) { choose() } ?: return ResultDeliveryChoice.CANCEL
        return if (valid()) choice else ResultDeliveryChoice.CANCEL
    }
}
