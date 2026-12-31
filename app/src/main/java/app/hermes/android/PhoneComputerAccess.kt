package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** In-memory registration. Selection is per login and Bot, independent of any folder or bubble. */
internal class PhoneComputerAccess(
    private val owner: String,
    private val profile: String,
    val deviceId: String,
    private val access: PhoneProfileAccess,
    private val onTurnEnded: (String?, PhoneCallScope?, Long) -> Unit = { _, _, _ -> },
    private val onBridgeReplaced: (Long, Long) -> Unit = { _, _ -> },
    private val handle: suspend (PhoneCallScope, PhoneComputerCall, () -> Boolean, Long) -> JSONObject,
) {
    private val operations = Mutex()

    // A run_steps call retains its original period across separate driver calls and waits.
    // A pause closes that period once. Only new batches can use the replacement after Resume.
    private class BatchPeriod {
        val reason = AtomicReference<GuidePauseReason?>()
        val paused = CompletableDeferred<Unit>()
    }

    private class PausedInQueue : CancellationException()

    @Volatile private var batchPeriod = BatchPeriod()

    fun onTouchYieldStateChanged(state: TouchYieldState) {
        val period = batchPeriod
        if (state.paused) {
            if (period.reason.compareAndSet(null, state.pauseReason ?: GuidePauseReason.Manual)) period.paused.complete(Unit)
        } else if (period.reason.get() != null) {
            batchPeriod = BatchPeriod()
        }
    }

    private suspend fun withPhone(
        period: BatchPeriod?,
        handleCall: suspend () -> JSONObject,
    ): JSONObject =
        coroutineScope {
            // Cancel just the wait. Once handling starts the guide can report partial input.
            val waiting = coroutineContext.job
            // Disposing a callback cannot recall one already running. Only the winner can
            // either cancel this queued job or enter the handler and keep its receipt.
            val queued = AtomicBoolean(true)
            val stopWaiting =
                period?.paused?.invokeOnCompletion {
                    if (queued.compareAndSet(true, false)) waiting.cancel(PausedInQueue())
                }
            try {
                operations.withLock {
                    withContext(Dispatchers.Main.immediate) {
                        if (!queued.compareAndSet(true, false)) throw PausedInQueue()
                        stopWaiting?.dispose()
                        handleCall()
                    }
                }
            } finally {
                stopWaiting?.dispose()
            }
        }

    fun register() {
        check(current?.access?.current != true)
        current = this
    }

    fun close() {
        if (current === this) current = null
    }

    fun notifyTurnEnded(
        sessionId: String?,
        completedScope: PhoneCallScope? = null,
        bridgeId: Long = 0L,
    ) {
        if (current === this && access.current) {
            onTurnEnded(sessionId, completedScope, bridgeId)
        }
    }

    fun notifyBridgeReplaced(
        oldBridgeId: Long,
        newBridgeId: Long,
    ) {
        if (current === this && access.current) {
            onBridgeReplaced(oldBridgeId, newBridgeId)
        }
    }

    fun execution(
        scope: PhoneCallScope,
        detail: String,
        valid: () -> Boolean,
        bridgeId: Long = 0L,
    ): PhoneExecution? = (executionResult(scope, detail, valid, bridgeId) as? PhoneComputerParseResult.Ready)?.execution

    fun executionResult(
        scope: PhoneCallScope,
        detail: String,
        valid: () -> Boolean,
        bridgeId: Long = 0L,
    ): PhoneComputerParseResult {
        if (current !== this || !access.current) {
            return PhoneComputerParseResult.Rejected(PHONE_OUTCOME_EXPLICIT_DENIED_CODE, PHONE_OUTCOME_EXPLICIT_DENIED_REASON)
        }

        val period = batchPeriod
        var accepted = 0

        fun live() = current === this && access.current && valid()
        return parsePhoneComputerExecution(detail, ::live) { call ->
            try {
                withPhone(period.takeIf { call.inBatch }) {
                    val handling = currentCoroutineContext().job

                    fun allowed() = handling.isActive && live() && call.deadline?.remainingMs() != 0L
                    if (!live()) throw SecurityException()
                    if (call.deadline?.remainingMs() == 0L) return@withPhone call.deadline.failure()
                    if (!call.inBatch) return@withPhone handle(scope, call, ::allowed, bridgeId)
                    period.reason.get()?.let { return@withPhone stoppedBatch(it, accepted) }
                    val result = handle(scope, call, { allowed() && period.reason.get() == null }, bridgeId)
                    val input = !call.isPreRead && !call.after
                    val acknowledged = input && result.opt("ok") == true && !result.optBoolean("isError")
                    if (acknowledged) accepted++
                    val interrupted = period.reason.get() ?: return@withPhone result
                    val delivered = call.deadline?.inputSubmitted == true || result.opt("code") == "timeout_outcome_unknown"
                    val unconfirmed = input && !acknowledged && delivered
                    stoppedBatch(interrupted, accepted, result.takeIf { unconfirmed })
                }
            } catch (_: PausedInQueue) {
                currentCoroutineContext().ensureActive()
                if (!live()) throw SecurityException()
                stoppedBatch(checkNotNull(period.reason.get()), accepted)
            }
        }
    }

    private fun stoppedBatch(
        reason: GuidePauseReason,
        accepted: Int,
        interruptedInput: JSONObject? = null,
    ): JSONObject {
        val uncertain = if (interruptedInput != null) " The interrupted input may also have reached Android." else ""
        val count = if (accepted == 1) "1 action" else "$accepted actions"
        val message =
            "Phone control was paused and this batch ended. Only the user can resume it on the phone; " +
                "tools cannot resume it. Android acknowledged $count.$uncertain"
        return computerFailure("paused_by_user", message, "paused_by_user (${reason.wireName})").apply {
            put("reason", reason.wireName)
            put("batch_stopped", true)
            put("batch_actions_accepted", accepted)
            if (interruptedInput != null) {
                put("effect", "unverifiable")
                put("verified", false)
                if (interruptedInput.opt("code") == "timeout_outcome_unknown") put("input_code", "timeout_outcome_unknown")
                interruptedInput.nativeInteger("steps_executed")?.let { put("steps_executed", it) }
            }
        }
    }

    companion object {
        @Volatile private var current: PhoneComputerAccess? = null

        fun lookup(
            owner: String,
            profile: String,
        ) = current?.takeIf {
            it.owner == owner && it.profile == profile && it.access.current
        }
    }
}
