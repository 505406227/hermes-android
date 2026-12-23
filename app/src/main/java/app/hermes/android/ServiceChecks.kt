package app.hermes.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.OkHttpClient
import org.json.JSONObject

/** Anonymous checks are separate from account-scoped requests joined by an existing reader. */
internal class ServiceChecks(
    private val owner: ServiceAvailability,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val health = SharedReads<ServerHealthSnapshot>()
    private val play = SharedReads<Unit>()
    private val directory = SharedReads<JSONObject>()
    private val previews = SharedReads<RichEmbedFetchResult>()

    fun close() = scope.cancel()

    fun forget(target: ServiceTarget) {
        health.cancel(target)
        play.cancel(target)
        directory.cancel(target)
        previews.cancel(target)
    }

    /** A preview only exists after this account has explicitly allowed its provider. */
    suspend fun preview(
        target: ServiceTarget,
        manual: Boolean,
        read: suspend () -> RichEmbedFetchResult,
    ): RichEmbedFetchResult {
        val epoch = owner.epochFor(target)
        return previews.join(scope, target, epoch) {
            if (epoch != owner.epochFor(target)) throw ServiceReadDeferred(ServiceIssue.INTERRUPTED, null)
            owner.requireRead(target, manual)
            read()
        }
    }

    /** Join only readers of one GatewayFamily, never an unrelated account's authorization checks. */
    suspend fun foregroundDirectory(
        flights: SharedReads<NativeProfileDirectory>,
        read: suspend () -> NativeProfileDirectory,
    ): NativeProfileDirectory {
        val target = owner.rest("/api/profiles")
        val epoch = owner.epochFor(target)
        return flights.join(scope, target, epoch) {
            if (epoch != owner.epochFor(target)) throw ServiceReadDeferred(ServiceIssue.INTERRUPTED, null)
            read()
        }
    }

    /** Read-only directory responses have no shared mutation. Every window applies its own grants. */
    suspend fun shareDirectory(
        target: ServiceTarget,
        read: suspend () -> JSONObject,
    ): JSONObject {
        require(target.service == ServiceId.HERMES_REST_PROFILES && target.action == ServiceAction.GET)
        val epoch = owner.epochFor(target)
        return directory.join(scope, target, epoch) {
            if (epoch != owner.epochFor(target)) throw ServiceReadDeferred(ServiceIssue.INTERRUPTED, null)
            owner.requireRead(target)
            val value = read()
            if (epoch != owner.epochFor(target)) throw ServiceReadDeferred(ServiceIssue.INTERRUPTED, null)
            value
        }
    }

    suspend fun status(
        server: DashboardServer,
        transport: OkHttpClient,
    ): ServerHealthSnapshot {
        val target = ServiceTarget.health(server)
        val epoch = owner.epochFor(target)
        return health.join(scope, target, epoch) {
            if (epoch != owner.epochFor(target) || !owner.shouldCheck(target, manual = true)) throw CancellationException()
            val sample = probeServerHealth(server, transport, owner.begin(target))
            if (epoch != owner.epochFor(target)) throw CancellationException()
            sample
        }
    }

    suspend fun officialPlay(manual: Boolean) {
        val target = OfficialHermesPlay.target
        val epoch = owner.routeEpoch
        play.join(scope, target, epoch) {
            if (epoch == owner.routeEpoch && owner.shouldCheck(target, manual) && OfficialHermesPlay.allowed(owner.network, manual)) {
                OfficialHermesPlay.head(owner.begin(target))
            }
        }
    }
}

/** Sharing ends with the last consumer, route change, explicit removal or authorization loss. */
internal class SharedReads<T>(
    // Multi-step transactions consume a permit for each real request, not while waiting on another reader.
    private val limitsRequests: Boolean = true,
) {
    private class Flight<T>(
        val epoch: Long,
        val result: Deferred<T>,
        var readers: Int = 0,
    )

    private val flights = mutableMapOf<ServiceTarget, Flight<T>>()

    fun cancel(target: ServiceTarget) {
        synchronized(flights) { flights.remove(target) }?.result?.cancel()
    }

    suspend fun join(
        scope: CoroutineScope,
        target: ServiceTarget,
        epoch: Long,
        read: suspend () -> T,
    ): T {
        currentCoroutineContext().ensureActive()
        val flight =
            synchronized(flights) {
                val current = flights[target]
                val selected =
                    if (current != null && current.epoch == epoch && !current.result.isCompleted) {
                        current
                    } else {
                        current?.result?.cancel()
                        val task =
                            scope.async(start = CoroutineStart.LAZY) {
                                if (limitsRequests) permits.withPermit { read() } else read()
                            }
                        Flight(epoch, task).also { flights[target] = it }
                    }
                selected.readers++
                selected
            }
        return try {
            flight.result.await()
        } finally {
            synchronized(flights) {
                if (--flight.readers == 0 && flights[target] === flight) {
                    flights.remove(target)
                    flight.result.cancel()
                }
            }
        }
    }

    private companion object {
        val permits = Semaphore(2)
    }
}
