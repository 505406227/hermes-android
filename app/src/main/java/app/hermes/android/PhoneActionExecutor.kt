package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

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

// Only for observing a navigation already submitted. No input is repeated during this interval.
internal const val NAVIGATION_READBACK_MS = 4200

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

    /** A window change also revokes a proposal that has not reached the Android action yet. */
    fun invalidatePage() {
        last = null
        pending = null
        task.invalidatePage()
    }

    fun beginCompanionTask(): Boolean {
        if (!task.companionSession || binding() == null || !task.beginCompanionTask()) return false
        last = null
        pending = null
        return true
    }

    fun observe(): PhoneScreenSnapshot? {
        last = null
        val ticket = task.request(PhoneStep.Observe) ?: return null
        if (!task.start(ticket, binding() ?: return null)) return null
        val frame =
            try {
                readFrame()
            } catch (cancelled: CancellationException) {
                task.complete(ticket)
                throw cancelled
            }
        if (binding() == null || !task.complete(ticket) || frame == null) return null
        val snapshot = frame.snapshot()
        if (task.phase == PhoneTaskPhase.Active) last = Observation(frame, snapshot, task.generation)
        return snapshot
    }

    /** A model answer is usable only against the exact, still visible page it was asked about. */
    fun current(snapshot: PhoneScreenSnapshot): PhoneFrame? {
        val seen = last ?: return null
        // An older answer must never consume the evidence belonging to a newer question.
        if (snapshot !== seen.snapshot) return null
        if (seen.generation != task.generation || task.phase != PhoneTaskPhase.Active || binding() == null ||
            readFrame() != seen.frame || binding() == null || last !== seen || seen.generation != task.generation
        ) {
            if (last === seen) last = null
            return null
        }
        return seen.frame
    }

    fun propose(
        snapshot: PhoneScreenSnapshot,
        ref: String,
        step: PhoneStep,
        text: String? = null,
    ): Proposal? {
        val frame = current(snapshot) ?: return null
        last = null
        if (task.companionSession && frame.packageName.isBlank()) return null
        val index = snapshot.nodes.indexOfFirst { it.ref == ref }
        val node = snapshot.nodes.getOrNull(index) ?: return null
        val element = frame.elements.getOrNull(index) ?: return null
        if (step == PhoneStep.Observe || step !in node.steps || step !in element.steps) return null
        if (step == PhoneStep.Insert) {
            if (text.isNullOrBlank() || text.length > 256 || text.any(Char::isISOControl)) return null
            if (!element.focused || element.editor == null) return null
        } else if (text != null) {
            return null
        }
        val ticket = task.request(step) ?: return null
        return Proposal(ticket, frame, element, text).also { pending = it }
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
        try {
            if (binding() == null || readFrame() != proposal.frame) return PhoneOutcome.Stale
            val owner = binding() ?: return PhoneOutcome.Stale
            currentCoroutineContext().ensureActive()
            if (!task.start(ticket, owner)) return PhoneOutcome.Stale
        } finally {
            // Only an unsubmitted ticket can be withdrawn, including cancellation during the last read.
            task.withdraw(ticket)
        }
        try {
            val result = screen.apply(proposal.frame, proposal.element, proposal.step, proposal.text)
            if (result == PhoneSubmission.Stale) {
                task.complete(ticket)
                return PhoneOutcome.Stale
            }
            if (result == PhoneSubmission.Unconfirmed) return PhoneOutcome.Unknown
            var lastPosition: PhoneFrame? = null
            val checks = if (task.companionSession && result == PhoneSubmission.Opened) NAVIGATION_READBACK_MS / 100 else 20
            repeat(checks) { attempt ->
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
                // Once we see another app, a later return to the old app cannot prove this operation.
                if (current.packageName != proposal.frame.packageName) return PhoneOutcome.Unknown
                val stable = (result != PhoneSubmission.Moved && result != PhoneSubmission.Opened) || current == lastPosition
                if (stable && verified(proposal, result, current) && task.complete(ticket)) return PhoneOutcome.Verified
                lastPosition = current
            }
            return PhoneOutcome.Unknown
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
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

    private fun readFrame(): PhoneFrame? =
        try {
            screen.read()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            null
        }

    private fun verified(
        proposal: Proposal,
        result: PhoneSubmission,
        current: PhoneFrame,
    ): Boolean {
        val before = proposal.frame
        if (current.truncated || current.packageName != before.packageName ||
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
