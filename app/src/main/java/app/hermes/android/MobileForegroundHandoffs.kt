package app.hermes.android

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A hint for an already authorized surface. Neither field grants permission to run an action. */
internal data class ForegroundHandoffSummary(
    val count: Int,
    val nextExpiryWallMs: Long,
)

/** A claim only lives in this process. Never persist arguments, lease, or an executable queue. */
internal class HandoffClaimEntry(
    val subject: MobileGrantSubject,
    val request: MobileClaimedRequest,
    val claimedSessionEpoch: Long,
    val source: ConnectorBackgroundBinding?,
    val clock: () -> Long,
) {
    val ticket = ForegroundHandoffTicket()
    private val operation = connectorOperationMapping(request.operation)
    private val capability = operation?.first
    private val subjectGeneration = source?.store?.subjectGenerationFor(subject)
    private val generation = capability?.let { source?.store?.capabilityGenerationFor(subject, it) }
    private val originalGrants =
        source
            ?.store
            ?.activeGrantsFor(subject, clock())
            ?.filter {
                it.capability == capability &&
                    it.isPermittingAt(clock()) &&
                    operation != null &&
                    operation.second in it.effectiveSupportedOperations()
            }.orEmpty()
    val deadline =
        minOf(
            request.effectiveDeadlineWallMs(),
            originalGrants.maxOfOrNull { it.expiresAtWallMs ?: Long.MAX_VALUE } ?: Long.MAX_VALUE,
        )
    var expire: Job? = null
    var grants: AutoCloseable? = null
    var fences: AutoCloseable? = null

    fun stillPermitted(now: Long): Boolean {
        val binding = source ?: return true
        val cap = capability ?: return false
        return binding.subject.matches(subject) &&
            binding.deviceId == subject.deviceId &&
            binding.current &&
            binding.sessionEpochProvider() == claimedSessionEpoch &&
            binding.coordinator.claimGrantCurrent(subject, request.id, request.lease, now) &&
            subjectGeneration == binding.store.subjectGenerationFor(subject) &&
            generation == binding.store.capabilityGenerationFor(subject, cap) &&
            hasForegroundPermittingGrant(binding.store, subject, cap, now, request.operation) &&
            originalGrants.any { binding.store.isGrantStillActive(subject, it.grantId, now) }
    }

    fun current(
        now: Long,
        coordinator: MobileExecutionCoordinator? = source?.coordinator,
    ): Boolean =
        !request.isExpiredAt(now) &&
            now < deadline &&
            (
                coordinator == null ||
                    (
                        coordinator.holdsClaimedLease(subject, request.id, request.lease) &&
                            !coordinator.isRequestRevoked(subject, request.id, now)
                    )
            ) &&
            stillPermitted(now)

    /** Recheck after suspension for the previous-receipt lookup, before acquiring an execution slot. */
    fun readyForReservation(now: Long): Boolean {
        if (current(now)) return true
        fenceIfRevoked(now)
        return false
    }

    fun fenceIfRevoked(now: Long) {
        val binding = source ?: return
        // A lease rotation must never tombstone its replacement. Revocation must survive a re-grant.
        if (!request.isExpiredAt(now) &&
            binding.coordinator.holdsClaimedLease(subject, request.id, request.lease) &&
            !binding.coordinator.isRequestRevoked(subject, request.id, now) &&
            !stillPermitted(now)
        ) {
            binding.coordinator.recordRevokedFence(subject, listOf(request.id), now)
        }
    }

    fun close() {
        expire?.cancel()
        grants?.close()
        fences?.close()
    }
}

/** Serializes remove, replace and take so a concurrent clear cannot leave a detached, live queue. */
internal class ForegroundHandoffs(
    private val capacity: Int,
    private val expiryScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private val entries = mutableMapOf<MobileGrantSubject, MutableList<HandoffClaimEntry>>()
    private val changed = MutableStateFlow(0L)
    val revision = changed.asStateFlow()

    private fun key(subject: MobileGrantSubject) = subject.copy(serverOrigin = subject.normalizedOrigin)

    private fun refresh(entry: HandoffClaimEntry): Boolean {
        if (entry.source == null) return true
        val now = entry.clock()
        if (entry.current(now)) return true
        synchronized(entries) {
            val key = key(entry.subject)
            val queue = entries[key] ?: return false
            if (!queue.remove(entry)) return false
            if (queue.isEmpty()) entries.remove(key)
            entry.close()
        }
        changed.update { it + 1 }
        entry.fenceIfRevoked(now)
        return false
    }

    private fun watch(entry: HandoffClaimEntry) {
        val source = entry.source ?: return
        entry.grants = source.store.addListener { if (it == null || it.matches(entry.subject)) refresh(entry) }
        entry.fences = source.coordinator.observeRequestFence(entry.subject, entry.request.id) { refresh(entry) }
        entry.expire =
            expiryScope.launch {
                while (true) {
                    val remaining = entry.deadline - entry.clock()
                    if (remaining <= 0L) break
                    delay(remaining)
                }
                refresh(entry)
            }
    }

    fun add(
        entry: HandoffClaimEntry,
        currentSessionEpochProvider: (() -> Long)?,
        onAdded: () -> Unit,
    ): MobileClaimedRequest? {
        val subject = entry.subject
        val request = entry.request
        if (request.deviceId != subject.deviceId ||
            request.profile != subject.botProfile ||
            request.status != "running" ||
            request.lease.isBlank() ||
            request.id.isBlank()
        ) {
            return request
        }
        val evicted =
            synchronized(entries) {
                // An older background batch may have paused between its lease check and this handoff.
                // It must not replace or revoke the latest lease already queued for the same request.
                if (entry.source?.coordinator?.holdsClaimedLease(subject, request.id, request.lease) == false) return null
                if (currentSessionEpochProvider != null && currentSessionEpochProvider() != entry.claimedSessionEpoch) return request
                val queue = entries.getOrPut(key(subject)) { mutableListOf() }
                val previous = queue.find { it.request.id == request.id }
                if (previous?.request?.lease == request.lease) return null
                if (previous != null) {
                    queue.remove(previous)
                    previous.close()
                }
                val oldest = if (queue.size >= capacity) queue.removeAt(0).also { it.close() } else null
                queue.add(entry)
                watch(entry)
                oldest?.request
            }
        // Register first, then recheck. A pause, replacement or grant change may race insertion.
        if (refresh(entry)) {
            changed.update { it + 1 }
            onAdded()
        }
        return evicted
    }

    fun contains(subject: MobileGrantSubject): Boolean = synchronized(entries) { entries.containsKey(key(subject)) }

    fun summary(
        subject: MobileGrantSubject,
        expectedSessionEpoch: Long,
        coordinator: MobileExecutionCoordinator,
        now: Long,
    ): ForegroundHandoffSummary? {
        val snapshot = synchronized(entries) { entries[key(subject)]?.toList() } ?: return null
        val valid = snapshot.filter { it.claimedSessionEpoch == expectedSessionEpoch && it.current(now, coordinator) }
        return valid.minOfOrNull { it.deadline }?.let { ForegroundHandoffSummary(valid.size, it) }
    }

    fun ticket(
        subject: MobileGrantSubject,
        expectedSessionEpoch: Long,
        coordinator: MobileExecutionCoordinator,
        now: Long,
    ): ForegroundHandoffTicket? {
        val snapshot = synchronized(entries) { entries[key(subject)]?.toList() } ?: return null
        return snapshot.firstOrNull { it.claimedSessionEpoch == expectedSessionEpoch && it.current(now, coordinator) }?.ticket
    }

    fun take(
        subject: MobileGrantSubject?,
        limit: Int = Int.MAX_VALUE,
        required: ForegroundHandoffTicket? = null,
        beforePublish: () -> Unit = {},
    ): List<HandoffClaimEntry> {
        require(limit > 0)
        val removed =
            synchronized(entries) {
                val taken =
                    if (subject == null) {
                        entries.values.flatten().also { entries.clear() }
                    } else {
                        val key = key(subject)
                        val queue = entries[key] ?: return emptyList()
                        val head =
                            if (required == null) {
                                queue.take(limit).also { queue.subList(0, it.size).clear() }
                            } else {
                                // A replacement arriving while registration was suspended needs a fresh decision.
                                val index = queue.indexOfFirst { it.ticket === required }
                                if (index < 0) return emptyList()
                                listOf(queue.removeAt(index))
                            }
                        if (queue.isEmpty()) entries.remove(key)
                        head
                    }
                taken.forEach { it.close() }
                taken
            }
        if (removed.isNotEmpty()) {
            beforePublish()
            changed.update { it + 1 }
        }
        return removed
    }
}
