package app.hermes.android

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull

/** Scoped to one login. All requests and callbacks run on the UI dispatcher. */
internal class DirectoryPolling(
    private val now: () -> Long,
    private val load: suspend (DirectoryRead) -> Boolean,
    private val showManualRefresh: (Boolean) -> Unit,
) {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var started = false
    private var drawerOpen = false
    private var changeEventsAvailable = false
    private var inFlight: DirectoryRead? = null
    private val changes = DirectoryChanges()
    private var manual = false
    private var forceWhenStale = false
    private var changedAt: Long? = null
    private var finishedAt: Long? = null
    private var failures = 0
    private var freshHint = false

    fun drawer(open: Boolean) {
        if (open == drawerOpen) return
        drawerOpen = open
        if (open && failures == 0) forceWhenStale = true
        wake.trySend(Unit)
    }

    fun pull() {
        if (!started || manual) return
        manual = true
        if (inFlight?.all != true) {
            changes.reconcile(null)
            if (inFlight != null) scheduleChange()
        }
        showManualRefresh(true)
        if (inFlight == null) wake.trySend(Unit)
    }

    fun changed(profile: String? = null) {
        if (!started) return
        changes.reconcile(profile)
        scheduleChange()
    }

    fun hinted(hint: DirectoryHint) {
        if (started && changes.offer(hint, inFlight)) {
            freshHint = true
            scheduleChange()
        }
    }

    private fun scheduleChange() {
        if (changedAt != null) return
        changedAt = now()
        wake.trySend(Unit)
    }

    fun setChangeEventsAvailable(available: Boolean) {
        if (changeEventsAvailable == available) return
        changeEventsAvailable = available
        wake.trySend(Unit)
    }

    suspend fun whileVisible() {
        changes.reset()
        if (finishedAt != null) changedAt = now()
        started = true
        forceWhenStale = true
        try {
            while (currentCoroutineContext().isActive) {
                val time = now()
                val wait = nextDelay(time)
                if (wait > 0) {
                    withTimeoutOrNull(wait) { wake.receive() }
                    continue
                }
                forceWhenStale = false
                changedAt = null
                freshHint = false
                val request = changes.take()
                inFlight = request
                val success = load(request)
                finishedAt = now()
                failures = if (success) 0 else (failures + 1).coerceAtMost(6)
                inFlight = null
                if (!success) changes.reconcile(null)
                if (manual && request.all) {
                    manual = false
                    showManualRefresh(false)
                }
            }
        } finally {
            started = false
            inFlight = null
            changedAt = null
            if (manual) showManualRefresh(false)
            manual = false
        }
    }

    private fun nextDelay(time: Long): Long {
        val last = finishedAt ?: return 0
        if (manual) return 0
        val age = (time - last).coerceAtLeast(0)
        if (forceWhenStale && age >= FRESH_MS) return 0
        forceWhenStale = false
        val fallbackInterval = if (drawerOpen) OPEN_MS else CLOSED_MS
        if (failures > 0 && !freshHint) return (fallbackInterval * (1L shl failures)).coerceAtMost(MAX_RETRY_MS) - age
        val interval =
            when {
                !changeEventsAvailable -> fallbackInterval
                drawerOpen -> OPEN_CHANGES_MS
                else -> CLOSED_CHANGES_MS
            }
        val hint = changedAt ?: return interval - age
        return minOf(interval - age, maxOf(hint + COALESCE_MS - time, FRESH_MS - age))
    }

    private companion object {
        const val OPEN_MS = 15_000L
        const val CLOSED_MS = 60_000L
        const val OPEN_CHANGES_MS = 60_000L
        const val CLOSED_CHANGES_MS = 180_000L
        const val FRESH_MS = 5_000L
        const val COALESCE_MS = 750L
        const val MAX_RETRY_MS = 300_000L
    }
}
