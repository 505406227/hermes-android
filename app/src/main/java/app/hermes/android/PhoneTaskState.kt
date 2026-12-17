package app.hermes.android

internal data class PhoneTaskBinding(
    val account: String,
    val profile: String?,
    val component: String,
    val user: Int,
) {
    override fun toString() = "PhoneTaskBinding(redacted)"
}

internal enum class PhoneStep { Observe, Forward, Backward, Open, Focus, Insert }

internal enum class PhoneTaskPhase {
    AwaitTarget,
    AwaitConsent,
    Active,
    WaitingForUser,
    Paused,
    Finished,
    Stopped,
    Expired,
    Unknown,
}

/** Main-thread only. A ticket is consumed by identity, never by a label or an externally supplied id. */
internal class PhoneTaskState(
    private val binding: PhoneTaskBinding,
    allowed: Set<PhoneStep>,
    private val clock: () -> Long,
    private val limit: Int = 12,
    val companionSession: Boolean = false,
) {
    companion object {
        const val DURATION_MS = 180_000L
    }

    class Ticket internal constructor(
        val step: PhoneStep,
    )

    private val actions = allowed.toSet()
    private val opened = if (companionSession) 0L else clock()
    private var mode = PhoneTaskPhase.AwaitTarget
    private var pending: Ticket? = null
    private var dispatched = false

    init {
        require(limit in 1..12 && actions.isNotEmpty())
        require(binding.account.isNotBlank() && binding.component.isNotBlank() && binding.user >= 0)
    }

    var generation = 0L
        private set

    var stepsUsed = 0
        private set

    val remainingSteps: Int get() = limit - stepsUsed
    val remainingTime: Long
        get() = if (companionSession) Long.MAX_VALUE else (DURATION_MS - (clock() - opened)).coerceIn(0, DURATION_MS)

    val phase: PhoneTaskPhase
        get() {
            if (!companionSession && !terminal && clock() - opened !in 0L until DURATION_MS) end(PhoneTaskPhase.Expired)
            return mode
        }

    private val terminal
        get() =
            when (mode) {
                PhoneTaskPhase.Finished, PhoneTaskPhase.Stopped, PhoneTaskPhase.Expired, PhoneTaskPhase.Unknown -> true
                else -> false
            }

    fun arrive(current: PhoneTaskBinding): Boolean =
        if (phase == PhoneTaskPhase.AwaitTarget && bound(current)) {
            mode = PhoneTaskPhase.AwaitConsent
            true
        } else {
            false
        }

    fun consent(): Boolean {
        if (phase != PhoneTaskPhase.AwaitConsent) return false
        mode = PhoneTaskPhase.Active
        return true
    }

    fun request(step: PhoneStep): Ticket? {
        if (phase != PhoneTaskPhase.Active || pending != null || step !in actions) return null
        if (step != PhoneStep.Observe) {
            if (remainingSteps == 0) return null
            mode = PhoneTaskPhase.WaitingForUser
        }
        return Ticket(step).also { pending = it }
    }

    fun approve(ticket: Ticket): Boolean {
        if (phase != PhoneTaskPhase.WaitingForUser || pending !== ticket) return false
        mode = PhoneTaskPhase.Active
        return true
    }

    fun deny(ticket: Ticket): Boolean {
        if (phase != PhoneTaskPhase.WaitingForUser || pending !== ticket) return false
        stop()
        return true
    }

    fun start(
        ticket: Ticket,
        current: PhoneTaskBinding,
    ): Boolean {
        if (phase != PhoneTaskPhase.Active || pending !== ticket || dispatched || !bound(current)) return false
        dispatched = true
        if (!companionSession || ticket.step != PhoneStep.Observe) stepsUsed++
        return true
    }

    fun withdraw(ticket: Ticket) {
        if (pending === ticket && !dispatched && phase == PhoneTaskPhase.Active) invalidate()
    }

    fun checking(ticket: Ticket): Boolean = phase == PhoneTaskPhase.Active && pending === ticket && dispatched

    fun complete(ticket: Ticket): Boolean {
        if (!checking(ticket)) return false
        invalidate()
        if (!companionSession && stepsUsed == limit) mode = PhoneTaskPhase.Finished
        return true
    }

    /** Revoke observations and unsubmitted proposals without interrupting a readback. */
    fun invalidatePage() {
        if (phase != PhoneTaskPhase.Active && phase != PhoneTaskPhase.WaitingForUser) return
        if (hasUnconfirmedEffect()) return
        invalidate()
        mode = if (!companionSession && remainingSteps == 0) PhoneTaskPhase.Finished else PhoneTaskPhase.Active
    }

    /** Only a new explicit instruction renews the action budget. Pausing and changing pages never do. */
    fun beginCompanionTask(): Boolean {
        if (!companionSession || hasUnconfirmedEffect()) return false
        when (phase) {
            PhoneTaskPhase.Active, PhoneTaskPhase.WaitingForUser -> invalidatePage()
            PhoneTaskPhase.Paused -> invalidate()
            else -> return false
        }
        stepsUsed = 0
        return true
    }

    fun pause(): Boolean {
        if (phase != PhoneTaskPhase.Active && phase != PhoneTaskPhase.WaitingForUser) return false
        if (hasUnconfirmedEffect()) {
            end(PhoneTaskPhase.Unknown)
        } else {
            invalidate()
            mode = PhoneTaskPhase.Paused
        }
        return true
    }

    fun resume(current: PhoneTaskBinding): Boolean {
        if (phase != PhoneTaskPhase.Paused || !bound(current)) return false
        mode = if (companionSession || stepsUsed < limit) PhoneTaskPhase.Active else PhoneTaskPhase.Finished
        return mode == PhoneTaskPhase.Active
    }

    fun stop() = end(PhoneTaskPhase.Stopped)

    fun bound(current: PhoneTaskBinding?): Boolean {
        if (binding == current) return true
        stop()
        return false
    }

    private fun hasUnconfirmedEffect() = dispatched && pending?.step != PhoneStep.Observe

    private fun end(reason: PhoneTaskPhase) {
        if (terminal) return
        mode = if (hasUnconfirmedEffect()) PhoneTaskPhase.Unknown else reason
        invalidate()
    }

    private fun invalidate() {
        generation++
        pending = null
        dispatched = false
    }
}
