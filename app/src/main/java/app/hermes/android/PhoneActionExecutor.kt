package app.hermes.android

import kotlinx.coroutines.delay

internal interface PhoneScreenPort {
    fun binding(): PhoneTaskBinding?

    fun read(): PhoneFrame?

    /** Check the live tree AGAIN and use the exact matched node, with no suspension between the two. */
    fun apply(
        expected: PhoneFrame,
        element: PhoneElement,
        step: PhoneStep,
        text: String?,
    ): PhoneSubmission
}

internal sealed interface PhoneSubmission {
    data object Stale : PhoneSubmission

    data object Unconfirmed : PhoneSubmission

    data object Moved : PhoneSubmission

    data object Opened : PhoneSubmission

    data object Focused : PhoneSubmission

    class Inserted(
        val expectedDigest: String,
    ) : PhoneSubmission
}

internal enum class PhoneOutcome { Stale, Verified, Unknown }

/** Per-task executor. Nothing in this class listens to the network or accepts intents. */
internal class PhoneActionExecutor(
    private val task: PhoneTaskState,
    private val screen: PhoneScreenPort,
    private val waitForUpdate: suspend () -> Unit = { delay(100) },
) {
    private class Observation(
        val frame: PhoneFrame,
        val snapshot: PhoneScreenSnapshot,
        val generation: Long,
    )

    class Proposal internal constructor(
        internal val ticket: PhoneTaskState.Ticket,
        internal val frame: PhoneFrame,
        internal val element: PhoneElement,
        val text: String?,
    ) {
        val step: PhoneStep get() = ticket.step
        val label: String get() = element.label
    }

    private var last: Observation? = null
    private var pending: Proposal? = null

    fun observe(): PhoneScreenSnapshot? {
        last = null
        val ticket = task.request(PhoneStep.Observe) ?: return null
        if (!task.start(ticket, binding() ?: return null)) return null
        val frame = screen.read()
        if (binding() == null || !task.complete(ticket) || frame == null) return null
        val snapshot = frame.snapshot()
        if (task.phase == PhoneTaskPhase.Active) last = Observation(frame, snapshot, task.generation)
        return snapshot
    }

    /** A model answer is usable only against the exact, still visible page it was asked about. */
    fun current(snapshot: PhoneScreenSnapshot): PhoneFrame? {
        val seen = last ?: return null
        if (snapshot !== seen.snapshot || seen.generation != task.generation ||
            task.phase != PhoneTaskPhase.Active || binding() == null
        ) return null
        return seen.frame.takeIf { screen.read() == it }
    }

    fun propose(
        snapshot: PhoneScreenSnapshot,
        ref: String,
        step: PhoneStep,
        text: String? = null,
    ): Proposal? {
        val observation = last ?: return null
        last = null
        if (snapshot !== observation.snapshot || observation.generation != task.generation) return null
        val index = snapshot.nodes.indexOfFirst { it.ref == ref }
        val node = snapshot.nodes.getOrNull(index) ?: return null
        val element = observation.frame.elements.getOrNull(index) ?: return null
        if (step == PhoneStep.Observe || step !in node.steps || step !in element.steps) return null
        if (step == PhoneStep.Insert) {
            if (text.isNullOrBlank() || text.length > 256 || text.any(Char::isISOControl)) return null
            if (!element.focused || element.editor == null) return null
        } else if (text != null) {
            return null
        }
        val ticket = task.request(step) ?: return null
        return Proposal(ticket, observation.frame, element, text).also { pending = it }
    }

    fun deny(proposal: Proposal) {
        if (pending !== proposal) return
        pending = null
        task.deny(proposal.ticket)
    }

    suspend fun confirm(proposal: Proposal): PhoneOutcome {
        val ticket = proposal.ticket
        if (pending !== proposal || !task.approve(ticket)) return PhoneOutcome.Stale
        pending = null
        if (binding() == null || screen.read() != proposal.frame || binding() == null) {
            task.withdraw(ticket)
            return PhoneOutcome.Stale
        }
        if (!task.start(ticket, binding() ?: return PhoneOutcome.Stale)) return PhoneOutcome.Stale
        try {
            val result = screen.apply(proposal.frame, proposal.element, proposal.step, proposal.text)
            if (result == PhoneSubmission.Stale) {
                task.complete(ticket)
                return PhoneOutcome.Stale
            }
            if (result == PhoneSubmission.Unconfirmed) return PhoneOutcome.Unknown
            var lastPosition: PhoneFrame? = null
            repeat(20) { attempt ->
                if (!task.checking(ticket)) return PhoneOutcome.Unknown
                if (attempt != 0) waitForUpdate()
                if (!task.checking(ticket) || binding() == null) return PhoneOutcome.Unknown
                // Android may temporarily have no active root while an app redraws.
                // Wait only for a readback. Never dispatch the action a second time.
                val current = screen.read()
                if (!task.checking(ticket) || binding() == null) return PhoneOutcome.Unknown
                if (current == null) {
                    lastPosition = null
                    return@repeat
                }
                val stable = (result != PhoneSubmission.Moved && result != PhoneSubmission.Opened) || current == lastPosition
                if (stable && verified(proposal, result, current) && task.complete(ticket)) return PhoneOutcome.Verified
                lastPosition = current
            }
            return PhoneOutcome.Unknown
        } finally {
            // A submitted operation with no matching readback must never be retried on a timeout or cancellation.
            if (task.checking(ticket)) stop()
        }
    }

    fun pause() {
        last = null
        pending = null
        task.pause()
    }

    fun resume(): Boolean = binding()?.let(task::resume) == true

    fun stop() {
        last = null
        pending = null
        task.stop()
    }

    private fun binding(): PhoneTaskBinding? {
        val current = screen.binding()
        if (task.bound(current)) return current
        stop()
        return null
    }

    private fun verified(
        proposal: Proposal,
        result: PhoneSubmission,
        current: PhoneFrame,
    ): Boolean {
        val before = proposal.frame
        if (current.truncated ||
            (result != PhoneSubmission.Opened && before.window != current.window) ||
            before.display != current.display ||
            before.rotation != current.rotation
        ) {
            return false
        }
        val element = proposal.element
        val match = current.elements.singleOrNull { it.path == element.path && it.role == element.role && it.label == element.label }
        return when (result) {
            PhoneSubmission.Stale, PhoneSubmission.Unconfirmed -> false
            PhoneSubmission.Opened ->
                proposal.step == PhoneStep.Open && current.elements.isNotEmpty() &&
                    (before.window != current.window ||
                        before.elements.map { it.role to it.label } != current.elements.map { it.role to it.label })
            PhoneSubmission.Focused -> proposal.step == PhoneStep.Focus && match?.focused == true
            PhoneSubmission.Moved ->
                (proposal.step == PhoneStep.Forward || proposal.step == PhoneStep.Backward) &&
                    current.elements.map { it.label } != before.elements.map { it.label }
            is PhoneSubmission.Inserted ->
                proposal.step == PhoneStep.Insert && match?.focused == true && match.editor?.digest == result.expectedDigest
        }
    }
}
