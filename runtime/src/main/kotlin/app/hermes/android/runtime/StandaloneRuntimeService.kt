package app.hermes.android.runtime

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import app.hermes.android.runtime.contract.CallerAuthDecision
import app.hermes.android.runtime.contract.RevocationStateSnapshot
import app.hermes.android.runtime.contract.RuntimeGatewayStartResponse
import app.hermes.android.runtime.contract.RuntimeGatewayStatsResponse
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeOperation
import app.hermes.android.runtime.contract.RuntimePingResponse
import app.hermes.android.runtime.contract.RuntimeRevokeResponse
import app.hermes.android.runtime.contract.RuntimeStartConfig
import app.hermes.android.runtime.contract.RuntimeStopResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import app.hermes.android.runtime.contract.SigningCertPin
import app.hermes.android.runtime.contract.StandaloneRuntimeGrantAuthorizer
import app.hermes.android.runtime.contract.StandaloneRuntimePolicy
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import java.io.IOException
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.RejectedExecutionException

/**
 * Dual-UID standalone runtime service.
 *
 * Intentionally carries zero duplicated PRoot, chat, or tool business logic. It proves:
 * - distinct-UID Binder separation (no `android:sharedUserId`),
 * - signature permission + pinned SHA-256 signing certificate verification,
 * - canonical scoped grant enforcement with durable revocation and generation bumps across
 *   `onDestroy()`, rebind, and process restart (bounded by [MAX_REVOKED_GRANT_IDS] via atomic
 *   generation compaction),
 * - targeted `TX_REVOKE_GRANT` dropping only matching tickets/connections while leaving the
 *   active gateway backend alive for unrelated valid grants,
 * - explicit `TX_STOP` that latches `stopped` on the current session, actively cancels in-flight
 *   turns and closes all gateway sockets, clears all issued leases, and bumps + durably persists
 *   `minActiveGeneration` so no pre-stop grant can survive rebind/restart.
 *
 * `TX_START_GATEWAY` delegates to [RuntimeGatewayBackends.create], which binds the real PRoot +
 * Hermes `v1.1.2` engine behind [LoopbackTicketGatekeeper] in `release` and default `debug`
 * builds (failing closed with `missing_start_config` when `startConfigJson` is omitted).
 */
class StandaloneRuntimeService : Service() {
    private val random = SecureRandom()
    private val state = RuntimeSessionState()

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int = START_NOT_STICKY

    override fun onBind(intent: Intent): IBinder =
        object : Binder() {
            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int,
            ): Boolean {
                if (code !in StandaloneRuntimeProtocol.TX_PING..StandaloneRuntimeProtocol.TX_GATEWAY_STATS) {
                    return super.onTransact(code, data, reply, flags)
                }
                if ((flags and IBinder.FLAG_ONEWAY) != 0 || reply == null) {
                    throw SecurityException("One-way transactions are not allowed")
                }
                if (data.dataSize() > StandaloneRuntimeProtocol.MAX_PARCEL_BYTES) {
                    throw SecurityException("Transaction parcel exceeds maximum allowed size")
                }

                // Authenticate caller and size bounds before touching parcel strings or parsing grant JSON.
                val callingUid = Binder.getCallingUid()
                val serviceUid = Process.myUid()
                if (callingUid <= 0 || serviceUid <= 0 || callingUid == serviceUid) {
                    throw SecurityException("Same-UID or invalid caller rejected")
                }
                val pinnedDigests = resolvePinnedHostCertDigests()
                val callerDigests = verifyCallingPackagesAndCerts(callingUid, pinnedDigests)

                data.enforceInterface(StandaloneRuntimeProtocol.DESCRIPTOR)

                val grantJson = readBoundedString(data, StandaloneRuntimeProtocol.MAX_GRANT_JSON_LENGTH, "grantJson")
                val expectedUserId = readBoundedString(data, StandaloneRuntimeProtocol.MAX_ID_LENGTH, "expectedUserId")
                val expectedDeviceId =
                    readBoundedString(data, StandaloneRuntimeProtocol.MAX_ID_LENGTH, "expectedDeviceId")
                val expectedBotScope =
                    readBoundedString(data, StandaloneRuntimeProtocol.MAX_ID_LENGTH, "expectedBotScope")
                var targetGrantId = ""
                var bumpGeneration = false
                var socketTicket = false
                var startConfigJson: String? = null
                if (code == StandaloneRuntimeProtocol.TX_REVOKE_GRANT) {
                    targetGrantId = readBoundedString(data, StandaloneRuntimeProtocol.MAX_ID_LENGTH, "targetGrantId")
                    bumpGeneration =
                        when (data.readInt()) {
                            0 -> false
                            1 -> true
                            else -> throw SecurityException("Invalid bumpGeneration flag")
                        }
                } else if (code == StandaloneRuntimeProtocol.TX_ISSUE_TICKET && data.dataAvail() > 0) {
                    socketTicket =
                        when (data.readInt()) {
                            0 -> false
                            1 -> true
                            else -> throw SecurityException("Invalid socket ticket flag")
                        }
                } else if (code == StandaloneRuntimeProtocol.TX_START_GATEWAY && data.dataAvail() > 0) {
                    startConfigJson =
                        readBoundedString(
                            data,
                            StandaloneRuntimeProtocol.MAX_START_CONFIG_JSON_LENGTH,
                            "startConfigJson",
                        )
                }
                if (data.dataAvail() != 0) {
                    throw SecurityException("Unexpected trailing parcel data")
                }

                val grant =
                    try {
                        RuntimeIpcGrant.fromJsonString(grantJson)
                    } catch (failure: RuntimeException) {
                        throw SecurityException("Invalid standalone runtime grant payload", failure)
                    }
                val startConfig =
                    startConfigJson?.let { raw ->
                        try {
                            RuntimeStartConfig.fromJsonString(raw)
                        } catch (failure: RuntimeException) {
                            throw SecurityException("Invalid standalone runtime start config payload", failure)
                        }
                    }

                val op =
                    when (code) {
                        StandaloneRuntimeProtocol.TX_PING -> RuntimeOperation.PING
                        StandaloneRuntimeProtocol.TX_ISSUE_TICKET -> RuntimeOperation.ISSUE_TICKET
                        StandaloneRuntimeProtocol.TX_REVOKE_GRANT -> RuntimeOperation.REVOKE_GRANT
                        StandaloneRuntimeProtocol.TX_STOP -> RuntimeOperation.STOP
                        StandaloneRuntimeProtocol.TX_START_GATEWAY -> RuntimeOperation.START_GATEWAY
                        StandaloneRuntimeProtocol.TX_GATEWAY_STATS -> RuntimeOperation.GATEWAY_STATS
                        else -> throw SecurityException("Unsupported transaction code")
                    }
                val requestScope = SessionScope(expectedUserId, expectedDeviceId, expectedBotScope)
                val nowEpochMs = System.currentTimeMillis()
                val responseJson =
                    executeAuthorized(
                        code = code,
                        serviceUid = serviceUid,
                        callingUid = callingUid,
                        callerDigests = callerDigests,
                        pinnedDigests = pinnedDigests,
                        grant = grant,
                        op = op,
                        requestScope = requestScope,
                        targetGrantId = targetGrantId,
                        bumpGeneration = bumpGeneration,
                        socketTicket = socketTicket,
                        startConfig = startConfig,
                        nowEpochMs = nowEpochMs,
                    )

                reply.writeNoException()
                reply.writeString(responseJson)
                return true
            }
        }

    override fun onUnbind(intent: Intent?): Boolean {
        val hostToStop =
            synchronized(runtimeLock) {
                state.issuedTickets.clear()
                state.gatewayHost.also { state.gatewayHost = null }
            }
        hostToStop?.stopAndAwait()?.let { finalStats ->
            synchronized(runtimeLock) {
                state.lastGatewayStats = finalStats
            }
        }
        return false
    }

    override fun onDestroy() {
        val hostToStop =
            synchronized(runtimeLock) {
                state.stopped = true
                state.issuedTickets.clear()
                state.gatewayHost.also { state.gatewayHost = null }
            }
        hostToStop?.stopAndAwait()?.let { finalStats ->
            synchronized(runtimeLock) {
                state.lastGatewayStats = finalStats
            }
        }
        super.onDestroy()
    }

    private fun executeAuthorized(
        code: Int,
        serviceUid: Int,
        callingUid: Int,
        callerDigests: Set<String>,
        pinnedDigests: Set<String>,
        grant: RuntimeIpcGrant,
        op: RuntimeOperation,
        requestScope: SessionScope,
        targetGrantId: String,
        bumpGeneration: Boolean,
        socketTicket: Boolean,
        startConfig: RuntimeStartConfig?,
        nowEpochMs: Long,
    ): String {
        var hostToRevoke: RuntimeGatewayBackend? = null
        var revokeMinGeneration = 0L
        var revokeEnforceGeneration = false
        var hostToStop: RuntimeGatewayBackend? = null
        var pendingStopResponse: RuntimeStopResponse? = null
        var hostForStats: RuntimeGatewayBackend? = null
        var statsStopped = false
        var statsMinGeneration = 0L
        var fallbackStats = EMPTY_GATEWAY_STATS
        var hostToStart: RuntimeGatewayBackend? = null
        var hostToDispose: RuntimeGatewayBackend? = null
        var pendingUpstreamHost: RuntimeGatewayBackend? = null

        val immediateResponse =
            try {
                synchronized(runtimeLock) {
                    val prefs =
                        try {
                            ensureRevocationStoreLoadedLocked(applicationContext)
                        } catch (failure: SecurityException) {
                            if (code == StandaloneRuntimeProtocol.TX_STOP) {
                                state.stopped = true
                                state.issuedTickets.clear()
                                hostToStop = state.gatewayHost.also { state.gatewayHost = null }
                            }
                            throw failure
                        }

                    val decision =
                        StandaloneRuntimePolicy.authorizeCaller(
                            serviceUid = serviceUid,
                            callingUid = callingUid,
                            hasSignaturePermission = true,
                            callerCertDigests = callerDigests,
                            pinnedCertDigests = pinnedDigests,
                            grant = grant,
                            op = op,
                            expectedUserId = requestScope.userId,
                            expectedDeviceId = requestScope.deviceId,
                            expectedBotScope = requestScope.botScope,
                            nowEpochMs = nowEpochMs,
                            activeMinGeneration = sharedAuthorizer.minActiveGeneration(),
                            revokedGrantIds = sharedAuthorizer.revokedSnapshot(),
                        )
                    if (decision is CallerAuthDecision.Denied) {
                        throw SecurityException("Standalone runtime denied: ${decision.reason}")
                    }

                    // Anchor the session scope to the first authorized request for this service instance.
                    val currentScope = state.boundScope
                    if (currentScope != null && currentScope != requestScope) {
                        throw SecurityException("Standalone runtime denied: session_scope_mismatch")
                    }
                    if (currentScope == null) {
                        state.boundScope = requestScope
                    }
                    if (grant.revocationGeneration > state.maxAuthorizedGrantGeneration) {
                        state.maxAuthorizedGrantGeneration = grant.revocationGeneration
                    }

                    when (code) {
                        StandaloneRuntimeProtocol.TX_PING -> {
                            if (storeDirty) {
                                throw SecurityException("Standalone runtime denied: revocation_store_unavailable")
                            }
                            pruneExpiredTicketsLocked(nowEpochMs)
                            RuntimePingResponse(
                                serviceUid = serviceUid,
                                callingUid = callingUid,
                                stopped = state.stopped,
                                minGeneration = sharedAuthorizer.minActiveGeneration(),
                                activeTicketCount = state.issuedTickets.size,
                            ).toJsonString()
                        }
                        StandaloneRuntimeProtocol.TX_ISSUE_TICKET -> {
                            if (storeDirty) {
                                throw SecurityException("Standalone runtime denied: revocation_store_unavailable")
                            }
                            if (state.stopped) {
                                throw SecurityException("Standalone runtime denied: stopped")
                            }
                            pruneExpiredTicketsLocked(nowEpochMs)
                            if (state.issuedTickets.size >= MAX_ACTIVE_TICKETS) {
                                throw SecurityException("Standalone runtime denied: ticket_limit_reached")
                            }
                            val activeHost = state.gatewayHost
                            if (activeHost != null && activeHost.requiresUpstreamTicketMinting) {
                                pendingUpstreamHost = activeHost
                                null
                            } else {
                                val ticketId = nextHexToken(TICKET_BYTES)
                                state.issuedTickets[ticketId] =
                                    IssuedTicket(
                                        ticketId = ticketId,
                                        grantId = grant.grantId,
                                        generation = grant.revocationGeneration,
                                        expiresAtEpochMs = grant.expiresAtEpochMs,
                                        socket = socketTicket,
                                    )
                                RuntimeTicketResponse(
                                    ticketId = ticketId,
                                    grantId = grant.grantId,
                                    generation = grant.revocationGeneration,
                                    expiresAtEpochMs = grant.expiresAtEpochMs,
                                    serviceUid = serviceUid,
                                    callingUid = callingUid,
                                    socket = socketTicket,
                                ).toJsonString()
                            }
                        }
                        StandaloneRuntimeProtocol.TX_REVOKE_GRANT -> {
                            if (targetGrantId.isEmpty() && !bumpGeneration) {
                                throw SecurityException("Standalone runtime denied: empty_revoke_request")
                            }
                            if (
                                targetGrantId.isNotEmpty() &&
                                !StandaloneRuntimeProtocol.isValidIdentifier(targetGrantId)
                            ) {
                                throw SecurityException("Standalone runtime denied: invalid_target_grant_id")
                            }
                            val outcome =
                                try {
                                    sharedAuthorizer.applyRevocation(
                                        targetGrantId = targetGrantId.ifEmpty { null },
                                        bumpGeneration = bumpGeneration,
                                    )
                                } catch (failure: IllegalStateException) {
                                    throw SecurityException("Standalone runtime denied: generation_exhausted", failure)
                                }
                            var dropped = 0
                            if (targetGrantId.isNotEmpty()) {
                                dropped += removeTicketsLocked { it.grantId == targetGrantId }
                            }
                            if (bumpGeneration || outcome.compacted) {
                                dropped += removeTicketsLocked { it.generation < outcome.minActiveGeneration }
                            }
                            // Strictly keep the gateway host running; close revoked connections even if persist fails.
                            hostToRevoke = state.gatewayHost
                            revokeMinGeneration = outcome.minActiveGeneration
                            revokeEnforceGeneration = bumpGeneration || outcome.compacted
                            // Never drop in-memory revocations or roll back minActiveGeneration on persist failure.
                            if (outcome.newlyRevoked || bumpGeneration || outcome.compacted || storeDirty) {
                                persistRevocationSnapshotLocked(prefs, sharedAuthorizer.snapshot())
                            }
                            RuntimeRevokeResponse(
                                revokedGrantId = targetGrantId,
                                minGeneration = outcome.minActiveGeneration,
                                droppedTickets = dropped,
                            ).toJsonString()
                        }
                        StandaloneRuntimeProtocol.TX_STOP -> {
                            state.stopped = true
                            val dropped = state.issuedTickets.size
                            state.issuedTickets.clear()
                            hostToStop = state.gatewayHost.also { state.gatewayHost = null }
                            // Advance and persist minActiveGeneration past every accepted pre-stop grant.
                            val minGeneration =
                                try {
                                    sharedAuthorizer.advanceMinGenerationAbove(state.maxAuthorizedGrantGeneration)
                                } catch (failure: IllegalStateException) {
                                    throw SecurityException("Standalone runtime denied: generation_exhausted", failure)
                                }
                            // Never roll back stopped/minActiveGeneration on persistence failure.
                            persistRevocationSnapshotLocked(prefs, sharedAuthorizer.snapshot())
                            pendingStopResponse =
                                RuntimeStopResponse(
                                    stopped = true,
                                    droppedTickets = dropped,
                                    minGeneration = minGeneration,
                                    serviceUid = serviceUid,
                                    callingUid = callingUid,
                                )
                            null
                        }
                        StandaloneRuntimeProtocol.TX_START_GATEWAY -> {
                            if (storeDirty) {
                                throw SecurityException("Standalone runtime denied: revocation_store_unavailable")
                            }
                            if (state.stopped) {
                                throw SecurityException("Standalone runtime denied: stopped")
                            }
                            val existing = state.gatewayHost
                            if (existing != null && existing.isRunning()) {
                                hostToStart = existing
                            } else {
                                val home =
                                    state.gatewayHome.ifEmpty {
                                        resolvePersistentHomeLocked(prefs, callerDigests, requestScope)
                                            .also { state.gatewayHome = it }
                                    }
                                val created =
                                    RuntimeGatewayBackends.create(
                                        context = applicationContext,
                                        home = home,
                                        startConfig = startConfig,
                                        ticketValidator = ::validateLiveTicket,
                                        ticketConsumer = ::consumeLiveTicket,
                                        authActiveCheck = ::isAuthStillActive,
                                    ) ?: throw SecurityException(
                                        "Standalone runtime denied: gateway_engine_unconfigured",
                                    )
                                hostToDispose = existing
                                state.gatewayHost = created
                                hostToStart = created
                            }
                            null
                        }
                        StandaloneRuntimeProtocol.TX_GATEWAY_STATS -> {
                            if (storeDirty) {
                                throw SecurityException("Standalone runtime denied: revocation_store_unavailable")
                            }
                            hostForStats = state.gatewayHost
                            fallbackStats = state.lastGatewayStats
                            statsStopped = state.stopped
                            statsMinGeneration = sharedAuthorizer.minActiveGeneration()
                            null
                        }
                        else -> throw SecurityException("Standalone runtime denied: unsupported_operation")
                    }
                }
            } catch (failure: RuntimeException) {
                hostToRevoke?.revokeConnections(targetGrantId, revokeMinGeneration, revokeEnforceGeneration)
                hostToStop?.stopAndAwait()?.let { finalStats ->
                    synchronized(runtimeLock) {
                        state.lastGatewayStats = finalStats
                    }
                }
                throw failure
            }

        if (code == StandaloneRuntimeProtocol.TX_ISSUE_TICKET && pendingUpstreamHost != null) {
            val host = requireNotNull(pendingUpstreamHost)
            val upstreamTicket =
                try {
                    host.mintUpstreamTicket(socketTicket)
                } catch (failure: Exception) {
                    throw IllegalStateException("Failed to mint upstream runtime ticket", failure)
                }
            return synchronized(runtimeLock) {
                if (storeDirty) {
                    throw SecurityException("Standalone runtime denied: revocation_store_unavailable")
                }
                if (state.stopped) {
                    throw SecurityException("Standalone runtime denied: stopped")
                }
                if (state.gatewayHost !== host) {
                    throw IllegalStateException("Standalone runtime gateway changed")
                }
                if (grant.grantId in sharedAuthorizer.revokedSnapshot()) {
                    throw SecurityException("Standalone runtime denied: grant_revoked")
                }
                if (grant.revocationGeneration < sharedAuthorizer.minActiveGeneration()) {
                    throw SecurityException("Standalone runtime denied: generation_revoked")
                }
                val commitNowEpochMs = System.currentTimeMillis()
                if (grant.expiresAtEpochMs <= commitNowEpochMs) {
                    throw SecurityException("Standalone runtime denied: grant_expired")
                }
                pruneExpiredTicketsLocked(commitNowEpochMs)
                if (state.issuedTickets.size >= MAX_ACTIVE_TICKETS) {
                    throw SecurityException("Standalone runtime denied: ticket_limit_reached")
                }
                val clientTicket = nextHexToken(TICKET_BYTES)
                state.issuedTickets[clientTicket] =
                    IssuedTicket(
                        ticketId = clientTicket,
                        grantId = grant.grantId,
                        generation = grant.revocationGeneration,
                        expiresAtEpochMs = grant.expiresAtEpochMs,
                        socket = socketTicket,
                        upstreamTicket = upstreamTicket,
                    )
                RuntimeTicketResponse(
                    ticketId = clientTicket,
                    grantId = grant.grantId,
                    generation = grant.revocationGeneration,
                    expiresAtEpochMs = grant.expiresAtEpochMs,
                    serviceUid = serviceUid,
                    callingUid = callingUid,
                    socket = socketTicket,
                ).toJsonString()
            }
        }
        if (code == StandaloneRuntimeProtocol.TX_STOP) {
            hostToStop?.stopAndAwait()?.let { finalStats ->
                synchronized(runtimeLock) {
                    state.lastGatewayStats = finalStats
                }
            }
            return requireNotNull(pendingStopResponse).toJsonString()
        }
        if (code == StandaloneRuntimeProtocol.TX_REVOKE_GRANT) {
            hostToRevoke?.revokeConnections(targetGrantId, revokeMinGeneration, revokeEnforceGeneration)
            return requireNotNull(immediateResponse)
        }
        if (code == StandaloneRuntimeProtocol.TX_START_GATEWAY) {
            val host = requireNotNull(hostToStart)
            if (hostToDispose != null) {
                hostToDispose.stopAndAwait()
                val preStartInvalidation =
                    synchronized(runtimeLock) {
                        when {
                            state.stopped -> InvalidationReason.STOPPED
                            state.gatewayHost !== host -> InvalidationReason.SUPERSEDED
                            else -> InvalidationReason.NONE
                        }
                    }
                if (preStartInvalidation != InvalidationReason.NONE) {
                    disposeGatewayHost(host, clearIfCurrent = false)
                    if (preStartInvalidation == InvalidationReason.STOPPED) {
                        throw SecurityException("Standalone runtime denied: stopped")
                    }
                    throw IllegalStateException("Standalone runtime gateway start superseded")
                }
            }
            val boundPort =
                try {
                    host.start()
                } catch (failure: IOException) {
                    disposeGatewayHost(host, clearIfCurrent = true)
                    throw IllegalStateException("Failed to start loopback standalone gateway", failure)
                } catch (failure: IllegalStateException) {
                    val stopped = disposeGatewayHost(host, clearIfCurrent = true)
                    if (stopped) {
                        throw SecurityException("Standalone runtime denied: stopped", failure)
                    }
                    throw IllegalStateException("Standalone runtime gateway start superseded", failure)
                } catch (failure: RejectedExecutionException) {
                    val stopped = disposeGatewayHost(host, clearIfCurrent = true)
                    if (stopped) {
                        throw SecurityException("Standalone runtime denied: stopped", failure)
                    }
                    throw IllegalStateException("Standalone runtime gateway start superseded", failure)
                }
            val invalidatedState =
                synchronized(runtimeLock) {
                    if (state.stopped) {
                        InvalidationReason.STOPPED
                    } else if (state.gatewayHost !== host) {
                        InvalidationReason.SUPERSEDED
                    } else {
                        InvalidationReason.NONE
                    }
                }
            if (invalidatedState != InvalidationReason.NONE) {
                disposeGatewayHost(host, clearIfCurrent = false)
                if (invalidatedState == InvalidationReason.STOPPED) {
                    throw SecurityException("Standalone runtime denied: stopped")
                }
                throw IllegalStateException("Standalone runtime gateway start superseded")
            }
            val currentStats = host.stats()
            return RuntimeGatewayStartResponse(
                port = boundPort,
                home = host.home,
                serviceUid = serviceUid,
                gatewayRunning = currentStats.gatewayRunning,
                activeTurnCount = currentStats.activeTurnCount,
            ).toJsonString()
        }
        if (code == StandaloneRuntimeProtocol.TX_GATEWAY_STATS) {
            val live = hostForStats?.stats() ?: fallbackStats
            return RuntimeGatewayStatsResponse(
                gatewayRunning = live.gatewayRunning,
                activeTurnCount = live.activeTurnCount,
                cancelledTurnCount = live.cancelledTurnCount,
                completedTurnCount = live.completedTurnCount,
                revokedTicketRejects = live.revokedTicketRejects,
                stopped = statsStopped,
                minGeneration = statsMinGeneration,
            ).toJsonString()
        }
        return requireNotNull(immediateResponse)
    }

    private fun disposeGatewayHost(
        host: RuntimeGatewayBackend,
        clearIfCurrent: Boolean,
    ): Boolean {
        val wasStopped =
            synchronized(runtimeLock) {
                if (clearIfCurrent && state.gatewayHost === host) {
                    state.gatewayHost = null
                }
                state.stopped
            }
        val finalStats = host.stopAndAwait()
        synchronized(runtimeLock) {
            if (state.gatewayHost == null) {
                state.lastGatewayStats = finalStats
            }
        }
        return wasStopped
    }

    private fun validateLiveTicket(
        token: String,
        requireSocket: Boolean,
    ): AuthenticatedTicket? {
        if (token.isEmpty()) return null
        val nowEpochMs = System.currentTimeMillis()
        return synchronized(runtimeLock) {
            if (state.stopped || storeDirty) return@synchronized null
            pruneExpiredTicketsLocked(nowEpochMs)
            val ticket = state.issuedTickets[token] ?: return@synchronized null
            if (ticket.socket != requireSocket) return@synchronized null
            if (ticket.grantId in sharedAuthorizer.revokedSnapshot()) return@synchronized null
            if (ticket.generation < sharedAuthorizer.minActiveGeneration()) return@synchronized null
            AuthenticatedTicket(ticket.grantId, ticket.generation)
        }
    }

    private fun consumeLiveTicket(
        token: String,
        requireSocket: Boolean,
    ): ConsumedTicket? {
        if (token.isEmpty()) return null
        val nowEpochMs = System.currentTimeMillis()
        return synchronized(runtimeLock) {
            if (state.stopped || storeDirty) return@synchronized null
            pruneExpiredTicketsLocked(nowEpochMs)
            val ticket = state.issuedTickets[token] ?: return@synchronized null
            if (ticket.socket != requireSocket) return@synchronized null
            if (ticket.grantId in sharedAuthorizer.revokedSnapshot()) return@synchronized null
            if (ticket.generation < sharedAuthorizer.minActiveGeneration()) return@synchronized null
            val upstream = ticket.upstreamTicket ?: return@synchronized null
            state.issuedTickets.remove(token)
            ConsumedTicket(
                auth = AuthenticatedTicket(ticket.grantId, ticket.generation),
                upstreamTicket = upstream,
            )
        }
    }

    private fun isAuthStillActive(auth: AuthenticatedTicket): Boolean =
        synchronized(runtimeLock) {
            !state.stopped &&
                !storeDirty &&
                auth.grantId !in sharedAuthorizer.revokedSnapshot() &&
                auth.generation >= sharedAuthorizer.minActiveGeneration()
        }

    private fun resolvePinnedHostCertDigests(): Set<String> {
        val configured = BuildConfig.PINNED_HOST_CERT_SHA256
        if (configured.isNotBlank()) {
            // Invalid non-blank pin configuration fails closed instead of falling back to debug self-pin.
            return SigningCertPin.parsePinnedDigests(configured)
        }
        return if (BuildConfig.DEBUG) {
            currentSignerDigestsForPackage(packageName)
        } else {
            emptySet()
        }
    }

    private fun verifyCallingPackagesAndCerts(
        callingUid: Int,
        pinnedDigests: Set<String>,
    ): Set<String> {
        if (pinnedDigests.isEmpty()) {
            throw SecurityException("Standalone runtime host certificate pins are not configured")
        }
        if (checkCallingPermission(StandaloneRuntimeProtocol.BIND_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Caller lacks BIND_STANDALONE_RUNTIME permission")
        }
        val callingPackages =
            packageManager.getPackagesForUid(callingUid)?.takeIf { it.isNotEmpty() }
                ?: throw SecurityException("Unable to resolve calling packages")

        val collectedDigests = linkedSetOf<String>()
        for (pkg in callingPackages) {
            val permissionState = packageManager.checkPermission(StandaloneRuntimeProtocol.BIND_PERMISSION, pkg)
            if (permissionState != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("Calling package lacks BIND_STANDALONE_RUNTIME permission")
            }
            val pkgDigests = currentSignerDigestsForPackage(pkg)
            if (pkgDigests.isEmpty()) {
                throw SecurityException("Calling package signing certificate unavailable")
            }
            val allSignersPinned =
                pkgDigests.all { digest -> SigningCertPin.matchesAnyPinnedCert(setOf(digest), pinnedDigests) }
            if (!allSignersPinned) {
                throw SecurityException("Calling package signing certificate does not match pinned digest")
            }
            collectedDigests.addAll(pkgDigests)
        }
        return collectedDigests
    }

    private fun currentSignerDigestsForPackage(pkg: String): Set<String> {
        val info =
            try {
                packageManager.getPackageInfo(
                    pkg,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
                )
            } catch (_: PackageManager.NameNotFoundException) {
                return emptySet()
            }
        val signingInfo = info.signingInfo ?: return emptySet()
        // Check current APK signers only; never accept rotated-out historical certificates.
        val signers = signingInfo.apkContentsSigners ?: return emptySet()
        if (signers.isEmpty()) return emptySet()
        val digests = linkedSetOf<String>()
        for (signature in signers) {
            val bytes = signature.toByteArray()
            if (bytes.isEmpty()) return emptySet()
            digests.add(SigningCertPin.sha256Hex(bytes))
        }
        return digests
    }

    private fun pruneExpiredTicketsLocked(nowEpochMs: Long) {
        removeTicketsLocked { it.expiresAtEpochMs <= nowEpochMs }
    }

    private fun removeTicketsLocked(predicate: (IssuedTicket) -> Boolean): Int {
        var removed = 0
        val iterator = state.issuedTickets.entries.iterator()
        while (iterator.hasNext()) {
            if (predicate(iterator.next().value)) {
                iterator.remove()
                removed += 1
            }
        }
        return removed
    }

    private fun resolvePersistentHomeLocked(
        prefs: SharedPreferences,
        callerDigests: Set<String>,
        scope: SessionScope,
    ): String {
        if (homeSaltCorrupted || homeSaltDirty) {
            throw SecurityException(
                if (homeSaltCorrupted) {
                    "Standalone runtime denied: home_identity_store_corrupted"
                } else {
                    "Standalone runtime denied: home_identity_persist_failed"
                },
            )
        }
        val existingSalt =
            try {
                prefs.getString(KEY_HOME_SALT, null)
            } catch (failure: RuntimeException) {
                homeSaltCorrupted = true
                throw SecurityException("Standalone runtime denied: home_identity_store_corrupted", failure)
            }
        val salt =
            if (existingSalt != null) {
                if (!HOME_SALT_PATTERN.matches(existingSalt)) {
                    homeSaltCorrupted = true
                    throw SecurityException("Standalone runtime denied: home_identity_store_corrupted")
                }
                existingSalt
            } else {
                val generated = nextHexToken(HOME_SALT_BYTES)
                val committed =
                    try {
                        prefs.edit().putString(KEY_HOME_SALT, generated).commit()
                    } catch (failure: RuntimeException) {
                        homeSaltDirty = true
                        throw SecurityException("Standalone runtime denied: home_identity_persist_failed", failure)
                    }
                if (!committed) {
                    homeSaltDirty = true
                    throw SecurityException("Standalone runtime denied: home_identity_persist_failed")
                }
                homeSaltDirty = false
                generated
            }
        val sortedDigests = callerDigests.sorted().joinToString(",")
        val canonical =
            buildString {
                append("v1:")
                append(salt)
                append(':')
                append(sortedDigests.length).append(':').append(sortedDigests)
                append(':')
                append(scope.userId.length).append(':').append(scope.userId)
                append(':')
                append(scope.deviceId.length).append(':').append(scope.deviceId)
                append(':')
                append(scope.botScope.length).append(':').append(scope.botScope)
            }
        return SigningCertPin.sha256Hex(canonical.toByteArray(Charsets.UTF_8)).lowercase(Locale.ROOT).substring(0, 32)
    }

    private fun nextHexToken(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return bytes.joinToString("") { byte -> "%02x".format(Locale.ROOT, byte) }
    }

    private fun readBoundedString(
        data: Parcel,
        maxLength: Int,
        fieldName: String,
    ): String {
        val value = data.readString() ?: throw SecurityException("Missing parcel field: $fieldName")
        if (value.length > maxLength) {
            throw SecurityException("Parcel field exceeds max length: $fieldName")
        }
        return value
    }

    private data class SessionScope(
        val userId: String,
        val deviceId: String,
        val botScope: String,
    )

    private data class IssuedTicket(
        val ticketId: String,
        val grantId: String,
        val generation: Long,
        val expiresAtEpochMs: Long,
        val socket: Boolean,
        val upstreamTicket: String? = null,
    )

    private enum class InvalidationReason {
        NONE,
        STOPPED,
        SUPERSEDED,
    }

    private class RuntimeSessionState {
        val issuedTickets = linkedMapOf<String, IssuedTicket>()
        var boundScope: SessionScope? = null
        var stopped: Boolean = false
        var maxAuthorizedGrantGeneration: Long = 0L
        var gatewayHome: String = ""
        var gatewayHost: RuntimeGatewayBackend? = null
        var lastGatewayStats: GatewayRuntimeStats = EMPTY_GATEWAY_STATS
    }

    private companion object {
        const val MAX_ACTIVE_TICKETS = 256
        const val MAX_REVOKED_GRANT_IDS = StandaloneRuntimeGrantAuthorizer.DEFAULT_MAX_REVOKED_GRANT_IDS
        const val TICKET_BYTES = 32
        const val HOME_SALT_BYTES = 32
        const val REVOCATION_PREFS_NAME = "standalone_runtime_revocation"
        const val KEY_REVOCATION_STATE = "revocation_state_v1"
        const val KEY_HOME_SALT = "home_salt_v1"
        val HOME_SALT_PATTERN = Regex("[a-f0-9]{64}")
        val EMPTY_GATEWAY_STATS =
            GatewayRuntimeStats(
                gatewayRunning = false,
                activeTurnCount = 0,
                cancelledTurnCount = 0,
                completedTurnCount = 0,
                revokedTicketRejects = 0,
            )

        // Single process-wide lock coordinates durable revocation state and per-session state.
        val runtimeLock = Any()
        val sharedAuthorizer = StandaloneRuntimeGrantAuthorizer(maxRevokedGrantIds = MAX_REVOKED_GRANT_IDS)
        var storeLoaded = false
        var storeCorrupted = false
        var storeDirty = false
        var homeSaltCorrupted = false
        var homeSaltDirty = false

        fun ensureRevocationStoreLoadedLocked(context: Context): SharedPreferences {
            if (storeCorrupted) {
                throw SecurityException("Standalone runtime denied: revocation_store_corrupted")
            }
            val prefs =
                try {
                    context.applicationContext.getSharedPreferences(REVOCATION_PREFS_NAME, Context.MODE_PRIVATE)
                } catch (failure: RuntimeException) {
                    throw SecurityException("Standalone runtime denied: revocation_store_unavailable", failure)
                }
            if (storeLoaded) {
                return prefs
            }
            val snapshot =
                try {
                    if (!prefs.contains(KEY_REVOCATION_STATE)) {
                        RevocationStateSnapshot(minActiveGeneration = 0L, revokedGrantIds = emptySet())
                    } else {
                        val raw =
                            prefs.getString(KEY_REVOCATION_STATE, null)
                                ?: error("Missing revocation state string")
                        RevocationStateSnapshot.decode(raw, MAX_REVOKED_GRANT_IDS)
                    }
                } catch (failure: RuntimeException) {
                    storeCorrupted = true
                    throw SecurityException("Standalone runtime denied: revocation_store_corrupted", failure)
                }
            sharedAuthorizer.restore(snapshot)
            storeLoaded = true
            return prefs
        }

        fun persistRevocationSnapshotLocked(
            prefs: SharedPreferences,
            snapshot: RevocationStateSnapshot,
        ) {
            val encoded =
                try {
                    snapshot.encode(MAX_REVOKED_GRANT_IDS)
                } catch (failure: RuntimeException) {
                    storeDirty = true
                    throw SecurityException("Standalone runtime denied: revocation_persist_failed", failure)
                }
            val committed =
                try {
                    prefs.edit().putString(KEY_REVOCATION_STATE, encoded).commit()
                } catch (failure: RuntimeException) {
                    storeDirty = true
                    throw SecurityException("Standalone runtime denied: revocation_persist_failed", failure)
                }
            if (!committed) {
                storeDirty = true
                throw SecurityException("Standalone runtime denied: revocation_persist_failed")
            }
            storeDirty = false
        }
    }
}
