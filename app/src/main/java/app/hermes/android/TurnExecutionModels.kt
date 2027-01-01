package app.hermes.android

import kotlinx.coroutines.Job
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure turn-execution ownership and single-settlement models (Slice-1 extraction from `MainActivity.kt`).
 *
 * Holds zero Compose or Activity references so races between preflight suspension,
 * background observation, explicit stop, and terminal commit can be verified in plain JVM tests.
 */
internal data class ExecutionToken(
    val sessionKey: String,
    val sequence: Long,
)

internal enum class ExecutionKind {
    PREFLIGHT,
    TURN,
    DIRECTORY_OBSERVE,
    DETACHED_REVIEW,
    OBSERVED_REVIEW,
}

internal data class TurnExecutionHandle(
    val token: ExecutionToken,
    val kind: ExecutionKind,
    val turn: LiveTurn? = null,
    @Volatile var job: Job? = null,
    @Volatile var invalidated: Boolean = false,
)

internal data class ExecutionLease(
    val handle: TurnExecutionHandle,
    val coordinator: TurnExecutionCoordinator,
) {
    val token: ExecutionToken get() = handle.token

    fun isCurrent(): Boolean = coordinator.isCurrent(handle)

    fun release() {
        coordinator.release(handle)
    }
}

internal data class CancelOutcome(
    val handle: TurnExecutionHandle?,
    val cancelledJob: Job?,
) {
    val cancelled: Boolean get() = handle != null || cancelledJob != null
}

/**
 * Coordinates per-session execution ownership with monotonic tokens and single-settlement latches.
 *
 * All reads/writes of the `SessionState.runJob` mirror happen inside `lock` while external calls
 * (`invokeOnCompletion`, `onCompleted`, `Job.cancel`) execute strictly outside `lock`.
 */
internal class TurnExecutionCoordinator {
    private val nextSequence = AtomicLong(1L)
    private val lock = Any()
    private val activeBySession = HashMap<String, TurnExecutionHandle>()
    private val settledTurns = WeakHashMap<LiveTurn, Boolean>()
    private val committedTurns = WeakHashMap<LiveTurn, Boolean>()

    fun current(sessionKey: String): TurnExecutionHandle? = synchronized(lock) { activeBySession[sessionKey] }

    fun isCurrent(handle: TurnExecutionHandle): Boolean =
        synchronized(lock) {
            !handle.invalidated && activeBySession[handle.token.sessionKey] === handle
        }

    private fun isBusyLocked(session: SessionState): Boolean {
        val existing = activeBySession[session.key]
        if (existing != null && !existing.invalidated) {
            val existingJob = existing.job
            if (existing.kind == ExecutionKind.PREFLIGHT || existingJob == null || !existingJob.isCompleted) {
                return true
            }
        }
        return session.runJob?.isCompleted == false
    }

    /** Returns `true` when an uncompleted job (including unstarted `LAZY` jobs) or preflight lease owns [session]. */
    fun hasActiveOwner(session: SessionState): Boolean = synchronized(lock) { isBusyLocked(session) }

    /**
     * Synchronously acquires a preflight lease before suspending (closes the `startNative` vs `connectNative` race).
     * Returns `null` if an active, non-invalidated slot already owns [sessionKey].
     */
    fun tryAcquirePreflight(session: SessionState): ExecutionLease? =
        synchronized(lock) {
            if (isBusyLocked(session)) return@synchronized null
            val handle =
                TurnExecutionHandle(
                    token = ExecutionToken(session.key, nextSequence.getAndIncrement()),
                    kind = ExecutionKind.PREFLIGHT,
                )
            activeBySession[session.key] = handle
            ExecutionLease(handle, this)
        }

    /**
     * Promotes a preflight lease (or claims an idle session) to own a concrete coroutine [job].
     * Updates the `session.runJob` mirror under `lock`; registers `invokeOnCompletion` outside `lock`.
     */
    fun attachJob(
        session: SessionState,
        kind: ExecutionKind,
        job: Job,
        turn: LiveTurn? = null,
        lease: ExecutionLease? = null,
        onCompleted: ((cause: Throwable?, wasCurrent: Boolean) -> Unit)? = null,
    ): TurnExecutionHandle? {
        val handle =
            synchronized(lock) {
                if (lease != null) {
                    if (lease.handle.invalidated || activeBySession[session.key] !== lease.handle) {
                        return@synchronized null
                    }
                    val promoted =
                        TurnExecutionHandle(
                            token = lease.handle.token,
                            kind = kind,
                            turn = turn,
                            job = job,
                        )
                    activeBySession[session.key] = promoted
                    session.runJob = job
                    promoted
                } else {
                    if (isBusyLocked(session)) return@synchronized null
                    val created =
                        TurnExecutionHandle(
                            token = ExecutionToken(session.key, nextSequence.getAndIncrement()),
                            kind = kind,
                            turn = turn,
                            job = job,
                        )
                    activeBySession[session.key] = created
                    session.runJob = job
                    created
                }
            } ?: return null
        job.invokeOnCompletion { cause ->
            val wasCurrent = release(handle, session)
            onCompleted?.invoke(cause, wasCurrent)
        }
        return handle
    }

    /**
     * Synchronously invalidates the current owner and cancels its job strictly when ownership matches.
     * When [expectedTurn] is non-null, a missing or mismatched active owner is left completely untouched.
     */
    fun invalidateAndCancel(
        session: SessionState,
        expectedTurn: LiveTurn? = null,
    ): CancelOutcome {
        var removed: TurnExecutionHandle? = null
        var jobToCancel: Job? = null
        synchronized(lock) {
            val cur = activeBySession[session.key]
            if (cur != null) {
                if (expectedTurn != null && cur.turn !== expectedTurn) {
                    return@synchronized
                }
                cur.invalidated = true
                activeBySession.remove(session.key)
                removed = cur
                jobToCancel = cur.job ?: session.runJob
                if (cur.job == null || session.runJob === cur.job) {
                    session.runJob = null
                }
            } else {
                if (expectedTurn != null) {
                    // Never cancel an untracked legacy job without verifying turn ownership.
                    return@synchronized
                }
                jobToCancel = session.runJob
                session.runJob = null
            }
        }
        jobToCancel?.cancel()
        return CancelOutcome(handle = removed, cancelledJob = jobToCancel)
    }

    /**
     * Releases [handle] if it is still the active non-invalidated owner.
     * Mirrors `session.runJob = null` under `lock` only when this call owned the active slot.
     */
    fun release(
        handle: TurnExecutionHandle,
        session: SessionState? = null,
    ): Boolean =
        synchronized(lock) {
            if (!handle.invalidated && activeBySession[handle.token.sessionKey] === handle) {
                handle.invalidated = true
                activeBySession.remove(handle.token.sessionKey)
                if (session != null && handle.job != null && session.runJob === handle.job) {
                    session.runJob = null
                }
                true
            } else {
                false
            }
        }

    /** Single-settlement identity latch for `finishNative`. */
    fun claimFinish(turn: LiveTurn): Boolean =
        synchronized(lock) {
            if (settledTurns.put(turn, true) == true) false else true
        }

    /** Releases an unfinished settlement claim if `finishNative` exits via exception/cancellation. */
    fun releaseFinishClaim(turn: LiveTurn) {
        synchronized(lock) {
            settledTurns.remove(turn)
        }
    }

    /** Single-commit identity latch for `commitTurn`. */
    fun claimCommit(turn: LiveTurn): Boolean =
        synchronized(lock) {
            if (committedTurns.put(turn, true) == true) false else true
        }

    fun isFinished(turn: LiveTurn): Boolean = synchronized(lock) { settledTurns[turn] == true }

    fun isCommitted(turn: LiveTurn): Boolean = synchronized(lock) { committedTurns[turn] == true }
}
