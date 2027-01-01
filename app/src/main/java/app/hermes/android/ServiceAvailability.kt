package app.hermes.android

import android.content.Context
import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest

internal enum class ServiceStatus { AVAILABLE, PARTIAL, UNAVAILABLE, UNKNOWN }

internal enum class ServiceIssue {
    OFFLINE,
    APP_RESTRICTED,
    CAPTIVE_PORTAL,
    DNS,
    CONNECTION,
    TLS,
    TIMEOUT,
    INTERRUPTED,
    AUTHENTICATION,
    PERMISSION,
    RATE_LIMITED,
    SERVER,
    UNSUPPORTED,
    REJECTED,
    INVALID_RESPONSE,
    GATEWAY_STOPPED,
}

internal data class ServiceState(
    val status: ServiceStatus = ServiceStatus.UNKNOWN,
    val issue: ServiceIssue? = null,
    val retryAtMs: Long? = null,
)

internal class ServiceReadDeferred(
    val issue: ServiceIssue,
    val retryAtMs: Long?,
) : ApiException(
        issue.name,
        retryable = true,
    ) {
    fun localizedMessage(
        resources: Resources,
        now: Long = System.nanoTime() / 1_000_000L,
    ): String {
        val problem = connectionProblem(resources, issue)
        return serverRetryHint(resources, retryAtMs, now)?.let { "$problem $it" } ?: problem
    }
}

internal data class ServiceDecision(
    val status: ServiceStatus,
    val issue: ServiceIssue?,
    val useCache: Boolean,
)

internal data class ServiceAdmission(
    val allowed: Boolean,
    val revoked: Boolean = false,
    val epochChanged: Boolean = false,
    val issue: ServiceIssue? = null,
    val retryAtMs: Long? = null,
    val blockingTarget: ServiceTarget? = null,
)

/** A single operation can first open a stream and later fail. No exception or content is retained. */
internal class ServiceObservation(
    private val publish: (ServiceStatus, ServiceIssue?, Long?) -> Unit,
    private val clearTransient: () -> Unit = {},
    private val detachIfEmpty: () -> Unit = {},
    internal val wasReplaced: () -> Boolean = { false },
    internal val service: ServiceId? = null,
) {
    fun success() = publish(ServiceStatus.AVAILABLE, null, null)

    fun unknown() = publish(ServiceStatus.UNKNOWN, ServiceIssue.INVALID_RESPONSE, null)

    fun partial(issue: ServiceIssue) = publish(ServiceStatus.PARTIAL, issue, null)

    fun failure(
        issue: ServiceIssue,
        retryAfterMs: Long? = null,
    ) = publish(ServiceStatus.UNAVAILABLE, issue, retryAfterMs)

    /** Explicit business reply proved reachability without a service fault; never records failure or backoff. */
    fun settledWithoutFault() = clearTransient()

    /** Caller cancellation or external close drops an empty slot without mutating prior observations. */
    fun abandon() = detachIfEmpty()
}

/**
 * One process-memory owner per instance and authorization generation. This never authorizes an
 * operation, persists account data, sends a request or retries a command.
 */
internal class ServiceAvailability(
    internal val local: Boolean = false,
    loopback: Boolean = local,
    private val routes: StateFlow<NetworkEnvironment> = DeviceNetwork.state,
    internal val elapsed: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    internal val instancePath = if (loopback) ServicePath.LOOPBACK else ServicePath.GATEWAY
    private val lock = Any()
    private val revision = MutableStateFlow(0L)
    private val entries = LinkedHashMap<ServiceTarget, Slot>()
    private var retired = false
    private var allowedProfiles: Set<ServiceScope>? = null

    private class Slot(
        val previous: Sample?,
    ) {
        var latest: Sample? = previous
    }

    private data class Sample(
        val state: ServiceState,
        val epoch: Long,
        val expires: Long,
        val failures: Int,
        val serverDelay: Boolean,
    )

    internal val checks = ServiceChecks(this)
    internal val network get() = routes.value
    val routeEpoch get() = network.epoch

    /** Observe the same route source as the read gate. Only a device-backed owner needs a system callback. */
    internal fun watchNetwork(context: Context): Flow<NetworkEnvironment> =
        if (routes === DeviceNetwork.state) DeviceNetwork.watch(context) else routes

    fun epochFor(target: ServiceTarget): Long = if (target.path == ServicePath.LOOPBACK) 0L else routeEpoch

    fun retire() {
        synchronized(lock) {
            retired = true
            allowedProfiles = null
            entries.clear()
            revision.value++
        }
        checks.close()
    }

    fun restrictProfiles(profiles: Set<String>) {
        val allowed = profiles.mapTo(mutableSetOf()) { ServiceScope.of(it) }
        synchronized(lock) {
            if (retired || allowedProfiles == allowed) return
            val changed = allowedProfiles != null
            allowedProfiles = allowed
            // An unqualified request may have used the previous default Bot.
            entries.keys.removeAll {
                if (it.profile != null) {
                    it.profile !in allowed
                } else {
                    changed && it.operation != null && it.path == instancePath && it.service != ServiceId.HERMES_REST_PROFILES
                }
            }
            revision.value++
        }
    }

    fun forget(target: ServiceTarget) {
        synchronized(lock) {
            if (entries.remove(target) != null) revision.value++
        }
        checks.forget(target)
    }

    private fun permitted(target: ServiceTarget): Boolean =
        !retired && (target.profile == null || allowedProfiles?.contains(target.profile) != false)

    internal fun isCurrent(target: ServiceTarget): Boolean = synchronized(lock) { permitted(target) }

    /** The latest started operation owns the slot. Revocation, eviction and supersession detach it. */
    fun begin(target: ServiceTarget): ServiceObservation = beginSample(target, null)

    /** The relay captured its result before the UI read it. Do not renew that
     * result for another full TTL, or lose a longer explicit Retry-After. */
    internal fun beginRelayResult(
        target: ServiceTarget,
        remainingMs: () -> Long,
    ): ServiceObservation {
        require(target.service == ServiceId.MODEL_CHAT && target.path == ServicePath.LOCAL_HERMES)
        return beginSample(target, remainingMs)
    }

    private fun beginSample(
        target: ServiceTarget,
        remainingMs: (() -> Long)?,
    ): ServiceObservation {
        val epoch = routeEpoch
        val slot =
            synchronized(lock) {
                if (!permitted(target)) return ServiceObservation(publish = { _, _, _ -> })
                val previous = entries.remove(target)?.latest
                if (entries.size >= MAX_ENTRIES) {
                    // Prefer recycling expired entries; loading a long list must never silently clear a server-specified wait.
                    val now = elapsed()
                    val victim =
                        entries.entries.firstOrNull { (_, entry) ->
                            val sample = entry.latest
                            sample == null || now >= sample.expires
                        } ?: entries.entries.firstOrNull { (_, entry) ->
                            val sample = entry.latest
                            sample == null ||
                                sample.state.retryAtMs?.let { it <= now } != false ||
                                (sample.state.issue != ServiceIssue.RATE_LIMITED && !sample.serverDelay)
                        } ?: return ServiceObservation(publish = { _, _, _ -> })
                    entries.remove(victim.key)
                    revision.value++
                }
                Slot(previous).also { entries[target] = it }
            }
        return ServiceObservation(
            service = target.service,
            publish = { status, issue, retryAfterMs ->
                synchronized(lock) {
                    // A timed Cloud refusal is still a refusal, not a generic server outage.
                    val timedCloudIssue =
                        target.service == ServiceId.HERMES_REST_CLOUD &&
                            (issue == ServiceIssue.REJECTED || issue == ServiceIssue.UNSUPPORTED || issue == ServiceIssue.TIMEOUT)
                    val serverDelay =
                        (issue == ServiceIssue.SERVER || issue == ServiceIssue.RATE_LIMITED || timedCloudIssue) &&
                            retryAfterMs != null &&
                            retryAfterMs > 0L
                    val survivesRouteChange =
                        target.path == ServicePath.LOOPBACK ||
                            serverDelay ||
                            issue in routeIndependentIssues
                    if (entries[target] !== slot || (routeEpoch != epoch && !survivesRouteChange)) {
                        return@synchronized
                    }
                    val ttl = remainingMs?.invoke()?.coerceIn(0L, TTL_MS) ?: TTL_MS
                    if (ttl == 0L) return@synchronized
                    val now = elapsed()
                    val previous = slot.previous?.takeIf { it.epoch == epoch && now < it.expires + MAX_BACKOFF_MS }
                    val failures = if (issue == null) 0 else ((previous?.failures ?: 0) + 1).coerceAtMost(6)
                    val backoff = if (issue == null) 0L else (3_000L shl (failures - 1)).coerceAtMost(MAX_BACKOFF_MS)
                    val retry =
                        when {
                            serverDelay -> maxOf(backoff, requireNotNull(retryAfterMs).coerceAtMost(MAX_RETRY_MS))
                            issue in accessIssues || issue == ServiceIssue.UNSUPPORTED -> TTL_MS
                            else -> backoff
                        }
                    val waitMs =
                        if (remainingMs == null) {
                            retry
                        } else {
                            // Only a delay explicitly reported by the service can outlive
                            // a relay sample. A local exponential wait must not do so.
                            maxOf(retry.coerceAtMost(ttl), retryAfterMs?.coerceIn(0L, MAX_RETRY_MS) ?: 0L)
                        }
                    val expires = now + maxOf(ttl, waitMs)
                    val state = ServiceState(status, issue, (now + waitMs).takeIf { waitMs > 0 })
                    slot.latest = Sample(state, epoch, expires, failures, serverDelay)
                    revision.value++
                }
            },
            clearTransient = {
                synchronized(lock) {
                    if (entries[target] !== slot) return@synchronized
                    val latest = slot.latest
                    when {
                        latest == null -> entries.remove(target)
                        latest.state.issue != null &&
                            latest.state.issue !in routeIndependentIssues &&
                            !latest.serverDelay -> {
                            entries.remove(target)
                            revision.value++
                        }
                    }
                }
            },
            detachIfEmpty = {
                synchronized(lock) {
                    if (entries[target] === slot && slot.latest == null) {
                        entries.remove(target)
                    }
                }
            },
            // A caller may also own local UI data. A detached observation cannot publish it.
            wasReplaced = { synchronized(lock) { entries[target] !== slot } },
        )
    }

    private fun sample(
        target: ServiceTarget,
        now: Long,
    ): Sample? {
        val sample = entries[target]?.latest ?: return null
        if (now >= sample.expires) return null
        if (sample.epoch != routeEpoch && target.path != ServicePath.LOOPBACK && target.path != ServicePath.REMOTE_HERMES) {
            if (sample.state.issue !in routeIndependentIssues && !sample.serverDelay) return null
        }
        return sample
    }

    private fun sharedWsHandshakePeer(target: ServiceTarget): ServiceTarget? {
        if (target.service != ServiceId.HERMES_WS_RPC ||
            target.action != ServiceAction.CONNECT ||
            target.profile == null
        ) {
            return null
        }
        return when (target.operation) {
            null -> target.copy(operation = wsProbeOperationScope)
            wsProbeOperationScope -> target.copy(operation = null)
            else -> null
        }
    }

    private fun activePeerServerDelay(
        target: ServiceTarget,
        now: Long,
    ): Sample? {
        val peer = sharedWsHandshakePeer(target) ?: return null
        if (!permitted(peer)) return null
        val peerSample = sample(peer, now) ?: return null
        return peerSample.takeIf { it.serverDelay && it.state.retryAtMs?.let { at -> at > now } == true }
    }

    fun state(target: ServiceTarget): ServiceState =
        synchronized(lock) {
            if (!permitted(target)) return ServiceState()
            val now = elapsed()
            val sample = sample(target, now)?.state
            val route = routes.value
            val onPhone = target.path != ServicePath.LOOPBACK && target.path != ServicePath.REMOTE_HERMES
            when {
                sample?.issue in accessIssues -> requireNotNull(sample)
                onPhone && route.disconnected -> ServiceState(ServiceStatus.UNAVAILABLE, route.accessIssue)
                sample != null -> sample.copy(retryAtMs = sample.retryAtMs?.takeIf { it > now })
                target.path == ServicePath.PHONE && route.captive -> ServiceState(ServiceStatus.UNKNOWN, ServiceIssue.CAPTIVE_PORTAL)
                else -> ServiceState()
            }
        }

    /** Admission hint for an independently authorized, idempotent read only. Never infer safety from GET. */
    fun shouldCheck(
        target: ServiceTarget,
        manual: Boolean = false,
    ): Boolean =
        synchronized(lock) {
            if (!permitted(target)) return false
            mayRead(target, manual) && (manual || state(target).status != ServiceStatus.AVAILABLE)
        }

    /** Real readers own their freshness window. Success on the wire cannot stand in for their missing data. */
    fun mayRead(
        target: ServiceTarget,
        manual: Boolean = false,
    ): Boolean =
        synchronized(lock) {
            if (!permitted(target)) return false
            val now = elapsed()
            if (activePeerServerDelay(target, now) != null) return false
            if (target.path != ServicePath.LOOPBACK && target.path != ServicePath.REMOTE_HERMES && network.disconnected) return false
            val state = state(target)
            if (state.issue == ServiceIssue.OFFLINE || state.issue == ServiceIssue.APP_RESTRICTED) return false
            if (state.issue == ServiceIssue.CAPTIVE_PORTAL && !manual) return false
            state.retryAtMs == null || (manual && state.issue !in routeIndependentIssues && sample(target, now)?.serverDelay != true)
        }

    private fun maxRetryAt(
        first: Long?,
        second: Long?,
    ): Long? =
        when {
            first == null -> second
            second == null -> first
            else -> maxOf(first, second)
        }

    /** Remaining server/transport backoff wait in milliseconds, or null when not currently delayed. */
    fun remainingRetryAfterMs(target: ServiceTarget): Long? =
        synchronized(lock) {
            if (!permitted(target)) return null
            val now = elapsed()
            val ownRetryAt = state(target).retryAtMs
            val peerRetryAt = activePeerServerDelay(target, now)?.state?.retryAtMs
            val retryAt = maxRetryAt(ownRetryAt, peerRetryAt) ?: return null
            (retryAt - now).takeIf { it > 0L }
        }

    /** True when the current backoff was explicitly requested by a server Retry-After / rate-limit header. */
    fun isServerDelayed(target: ServiceTarget): Boolean =
        synchronized(lock) {
            if (!permitted(target)) return false
            val now = elapsed()
            if (activePeerServerDelay(target, now) != null) return true
            val current = sample(target, now) ?: return false
            current.serverDelay && (current.state.retryAtMs?.let { it > now } == true)
        }

    /** A manual action may bypass transient transport backoff, never a server-specified wait. */
    fun requireRead(
        target: ServiceTarget,
        manual: Boolean = false,
    ) {
        synchronized(lock) {
            if (!permitted(target)) throw CancellationException("读取范围已变化")
            if (mayRead(target, manual)) return
            val now = elapsed()
            val peer = activePeerServerDelay(target, now)
            val own = state(target)
            if (peer != null) {
                val peerAt = peer.state.retryAtMs
                val ownAt = own.retryAtMs
                val retryAt = maxRetryAt(ownAt, peerAt)
                val usePeerIssue = ownAt == null || (peerAt != null && peerAt >= ownAt)
                val issue = if (usePeerIssue) peer.state.issue ?: ServiceIssue.RATE_LIMITED else own.issue ?: ServiceIssue.CONNECTION
                throw ServiceReadDeferred(issue, retryAt)
            }
            throw ServiceReadDeferred(own.issue ?: ServiceIssue.CONNECTION, own.retryAtMs)
        }
    }

    /** Atomic revocation, availability, and route-epoch evaluation across required targets. */
    internal fun evaluateTargets(
        targets: Collection<ServiceTarget>,
        manual: Boolean = false,
        expectedEpoch: Long? = null,
    ): ServiceAdmission =
        synchronized(lock) {
            for (target in targets) {
                if (!permitted(target)) {
                    return ServiceAdmission(
                        allowed = false,
                        revoked = true,
                        issue = if (retired) ServiceIssue.AUTHENTICATION else ServiceIssue.PERMISSION,
                        blockingTarget = target,
                    )
                }
            }
            for (target in targets) {
                if (!mayRead(target, manual)) {
                    val now = elapsed()
                    val peer = activePeerServerDelay(target, now)
                    val current = state(target)
                    if (peer != null) {
                        val peerAt = peer.state.retryAtMs
                        val ownAt = current.retryAtMs
                        val retryAt = maxRetryAt(ownAt, peerAt)
                        val usePeerIssue = ownAt == null || (peerAt != null && peerAt >= ownAt)
                        val issue =
                            if (usePeerIssue) {
                                peer.state.issue ?: ServiceIssue.RATE_LIMITED
                            } else {
                                current.issue ?: ServiceIssue.CONNECTION
                            }
                        return ServiceAdmission(
                            allowed = false,
                            issue = issue,
                            retryAtMs = retryAt,
                            blockingTarget = target,
                        )
                    }
                    return ServiceAdmission(
                        allowed = false,
                        issue = current.issue ?: ServiceIssue.CONNECTION,
                        retryAtMs = current.retryAtMs,
                        blockingTarget = target,
                    )
                }
            }
            if (expectedEpoch != null) {
                for (target in targets) {
                    if (epochFor(target) != expectedEpoch) {
                        return ServiceAdmission(
                            allowed = false,
                            epochChanged = true,
                            issue = ServiceIssue.INTERRUPTED,
                            blockingTarget = target,
                        )
                    }
                }
            }
            ServiceAdmission(allowed = true)
        }

    internal fun revocationIssue(target: ServiceTarget): ServiceIssue? =
        synchronized(lock) {
            if (permitted(target)) {
                null
            } else if (retired) {
                ServiceIssue.AUTHENTICATION
            } else {
                ServiceIssue.PERMISSION
            }
        }

    /** Only call from a lifecycle-bound loop of already authorized, read-only business actions. */
    suspend fun awaitRead(target: ServiceTarget) {
        fun ready(): Boolean =
            synchronized(lock) {
                if (!permitted(target)) throw CancellationException("读取范围已变化")
                mayRead(target)
            }

        if (!ready()) observeTicks(target).first { ready() }
    }

    /** No dependencies means a completely local action. Only pass a cache already authorized for the current user. */
    fun decision(
        required: Collection<ServiceTarget>,
        optional: Collection<ServiceTarget> = emptyList(),
        hasCache: Boolean = false,
    ): ServiceDecision {
        synchronized(lock) {
            if (retired) return ServiceDecision(ServiceStatus.UNAVAILABLE, ServiceIssue.AUTHENTICATION, false)
            if (required.any { !permitted(it) }) return ServiceDecision(ServiceStatus.UNAVAILABLE, ServiceIssue.PERMISSION, false)
        }
        val needs = required.map(::state)
        val failed = needs.firstOrNull { it.status == ServiceStatus.UNAVAILABLE }
        val cache = hasCache && needs.none { it.issue in accessIssues }
        if (failed != null) {
            return ServiceDecision(if (cache) ServiceStatus.PARTIAL else ServiceStatus.UNAVAILABLE, failed.issue, cache)
        }
        val unknown = needs.firstOrNull { it.status == ServiceStatus.UNKNOWN }
        if (unknown != null) {
            return ServiceDecision(if (cache) ServiceStatus.PARTIAL else ServiceStatus.UNKNOWN, unknown.issue, cache)
        }
        val limited =
            needs.firstOrNull { it.status == ServiceStatus.PARTIAL }
                ?: optional
                    .asSequence()
                    .map(
                        ::state,
                    ).firstOrNull { it.status == ServiceStatus.UNAVAILABLE || it.status == ServiceStatus.PARTIAL }
        return if (limited == null) {
            ServiceDecision(ServiceStatus.AVAILABLE, null, false)
        } else {
            ServiceDecision(ServiceStatus.PARTIAL, limited.issue, false)
        }
    }

    /** Only a live observer owns a timer. Expiration emits UNKNOWN without polling or replay. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeTicks(target: ServiceTarget): Flow<ServiceState> =
        combine(revision, routes) { _, _ -> Unit }
            .transformLatest {
                while (true) {
                    val state = state(target)
                    emit(state)
                    val deadline =
                        synchronized(lock) {
                            val now = elapsed()
                            val ownExpires = sample(target, now)?.expires
                            val peerRetryAt = activePeerServerDelay(target, now)?.state?.retryAtMs
                            val base = ownExpires ?: peerRetryAt ?: return@synchronized null
                            minOf(base, state.retryAtMs ?: base, peerRetryAt ?: base)
                        } ?: break
                    delay((deadline - elapsed()).coerceAtLeast(1L))
                }
            }

    fun observe(target: ServiceTarget): Flow<ServiceState> = observeTicks(target).distinctUntilChanged()

    private companion object {
        const val MAX_ENTRIES = 256
        const val TTL_MS = 60_000L
        const val MAX_BACKOFF_MS = 60_000L
        const val MAX_RETRY_MS = 86_400_000L
        val accessIssues = setOf(ServiceIssue.AUTHENTICATION, ServiceIssue.PERMISSION)
        val routeIndependentIssues =
            setOf(
                ServiceIssue.AUTHENTICATION,
                ServiceIssue.PERMISSION,
                ServiceIssue.RATE_LIMITED,
                ServiceIssue.UNSUPPORTED,
            )
    }
}

/** Bind to a page or its parent flow, even before a Hermes instance exists. Never share with authenticated clients. */
@Composable
internal fun rememberPublicServices(): ServiceAvailability {
    val services = remember { ServiceAvailability() }
    DisposableEffect(services) {
        onDispose { services.retire() }
    }
    return services
}

@Composable
internal fun rememberServiceState(
    services: ServiceAvailability,
    target: ServiceTarget,
): ServiceState =
    key(services, target) {
        val flow = remember { services.observe(target) }
        val state by flow.collectAsStateWithLifecycle(initialValue = services.state(target))
        state
    }
