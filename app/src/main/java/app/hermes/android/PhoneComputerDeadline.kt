package app.hermes.android

import org.json.JSONObject
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** One device.exec, including dispatch and both queues. The tool grant has its own lifetime. */
internal class PhoneComputerDeadline(
    val seconds: Int,
    private val now: () -> Long = { System.nanoTime() / 1_000_000L },
    private val receivedAt: Long = now(),
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<PhoneComputerDeadline>

    @Volatile var inputSubmitted = false
        private set

    fun remainingMs(): Long {
        val elapsed = now() - receivedAt
        return if (elapsed < 0L) 0L else (seconds * 1_000L - elapsed).coerceAtLeast(0L)
    }

    /** Last check at the Android call site, after any validation or focus lookup. No suspension follows. */
    fun beginInput(): Boolean {
        if (remainingMs() == 0L) return false
        inputSubmitted = true
        return true
    }

    fun failure(): JSONObject =
        if (inputSubmitted) {
            computerFailure(
                "timeout_outcome_unknown",
                "Input was submitted to Android. The command timed out before the outcome was confirmed.",
            ).put("input_submitted", true)
                .put("effect", "unverifiable")
                .put("verified", false)
        } else {
            computerFailure("timeout_before_input", "This command timed out before sending input. Earlier commands may have run.")
                .put("input_submitted", false)
        }
}
