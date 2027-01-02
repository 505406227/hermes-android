package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import app.hermes.android.runtime.contract.RuntimeGatewayStartResponse
import app.hermes.android.runtime.contract.RuntimeGatewayStatsResponse
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimePingResponse
import app.hermes.android.runtime.contract.RuntimeRevokeResponse
import app.hermes.android.runtime.contract.RuntimeStartConfig
import app.hermes.android.runtime.contract.RuntimeStopResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import app.hermes.android.runtime.contract.SigningCertPin
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Connection state of the opt-in standalone runtime client. */
enum class RuntimeConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    STOPPED,
}

/** Pure-JVM transport abstraction allowing deterministic policy tests without Android Binder. */
interface RuntimeRpcChannel {
    fun transact(
        code: Int,
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        targetGrantId: String? = null,
        bumpGeneration: Boolean = false,
    ): String

    fun transactTicket(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        socket: Boolean,
    ): String =
        transact(
            code = StandaloneRuntimeProtocol.TX_ISSUE_TICKET,
            grant = grant,
            expectedUserId = expectedUserId,
            expectedDeviceId = expectedDeviceId,
            expectedBotScope = expectedBotScope,
        )

    fun transactStartGateway(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        startConfig: RuntimeStartConfig?,
    ): String =
        transact(
            code = StandaloneRuntimeProtocol.TX_START_GATEWAY,
            grant = grant,
            expectedUserId = expectedUserId,
            expectedDeviceId = expectedDeviceId,
            expectedBotScope = expectedBotScope,
        )

    fun unbind()
}

/** Minimal runtime bridge contract consumed by [StandalonePhoneBinding] for JVM & device tests. */
internal interface StandaloneRuntimeBridge : Closeable {
    var onLost: (() -> Unit)?

    fun state(): RuntimeConnectionState

    fun issueTicket(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        socket: Boolean = false,
    ): RuntimeTicketResponse

    fun startGateway(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimeGatewayStartResponse

    fun startGateway(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        startConfig: RuntimeStartConfig?,
    ): RuntimeGatewayStartResponse = startGateway(grant, expectedUserId, expectedDeviceId, expectedBotScope)

    fun gatewayStats(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimeGatewayStatsResponse

    fun stop(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimeStopResponse

    override fun close()
}

/** Extended client handle exposing bind, connect wait, and generation probing for host and tests. */
internal interface StandaloneRuntimeClientHandle : StandaloneRuntimeBridge {
    fun connect(): Boolean

    fun awaitConnected(timeoutMs: Long): Boolean

    fun probeLiveMinGeneration(
        grantFactory: (grantId: String, generation: Long) -> RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        initialMinGeneration: Long = 0L,
    ): Long
}

internal const val STANDALONE_MAX_LIVE_GEN_PROBE = 1_073_741_824L

internal fun probeMinGenerationStepping(
    initialMinGeneration: Long = 0L,
    maxProbeGeneration: Long = STANDALONE_MAX_LIVE_GEN_PROBE,
    grantFactory: (grantId: String, generation: Long) -> RuntimeIpcGrant,
    pingCall: (RuntimeIpcGrant) -> RuntimePingResponse,
): Long {
    val safeMax = maxProbeGeneration.coerceAtLeast(0L)
    var probeGen = initialMinGeneration.coerceAtLeast(0L)
    val prefix = UUID.randomUUID().toString().replace("-", "").take(16)
    var attempt = 0
    while (probeGen <= safeMax) {
        val probe = grantFactory("gen-probe-$prefix-$attempt", probeGen)
        try {
            return pingCall(probe).minGeneration
        } catch (denied: SecurityException) {
            if (denied.message?.contains("generation_revoked") != true) throw denied
            if (probeGen >= safeMax) throw denied
            probeGen =
                when {
                    probeGen == 0L -> 1L
                    probeGen > safeMax / 2L -> safeMax
                    else -> probeGen * 2L
                }
            attempt += 1
        }
    }
    throw IllegalStateException("Unable to probe live minGeneration up to $safeMax")
}

internal fun resolvePinnedRuntimeCertDigests(
    context: Context,
    pinnedRuntimeCertDigests: String,
): Set<String> {
    if (pinnedRuntimeCertDigests.isNotBlank()) {
        // Invalid non-blank pin configuration fails closed instead of falling back to debug self-pin.
        return SigningCertPin.parsePinnedDigests(pinnedRuntimeCertDigests)
    }
    return if (BuildConfig.DEBUG) {
        currentSignerDigestsForPackage(context, context.packageName)
    } else {
        emptySet()
    }
}

internal fun currentSignerDigestsForPackage(
    context: Context,
    pkg: String,
): Set<String> {
    val info =
        try {
            context.packageManager.getPackageInfo(
                pkg,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()),
            )
        } catch (_: PackageManager.NameNotFoundException) {
            return emptySet()
        } catch (_: SecurityException) {
            return emptySet()
        } catch (_: RuntimeException) {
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

/**
 * Fail-closed session controller for the standalone runtime client.
 *
 * After `stop()`, revocation of a grant, or binder loss, active leases are cleared and the client
 * never auto-reconnects or auto-resumes. `SecurityException` is always propagated unchanged.
 */
class StandaloneRuntimeSessionController {
    private val lock = Any()
    private var state: RuntimeConnectionState = RuntimeConnectionState.DISCONNECTED
    private var sessionToken: Long = 0L
    private var activeChannel: RuntimeRpcChannel? = null
    private val activeLeases = linkedMapOf<String, RuntimeTicketResponse>()
    private val revokedGrantIds = linkedSetOf<String>()
    private var minObservedGeneration: Long = 0L
    private var revokeEpoch: Long = 0L

    @Volatile var onLost: (() -> Unit)? = null

    fun state(): RuntimeConnectionState = synchronized(lock) { state }

    fun activeLeaseCount(): Int = synchronized(lock) { activeLeases.size }

    fun isSessionCurrent(token: Long): Boolean =
        synchronized(lock) {
            sessionToken == token &&
                (state == RuntimeConnectionState.CONNECTING || state == RuntimeConnectionState.CONNECTED)
        }

    fun beginConnect(): Long =
        synchronized(lock) {
            check(state != RuntimeConnectionState.CONNECTED && state != RuntimeConnectionState.CONNECTING) {
                "Standalone runtime client already connecting or connected"
            }
            sessionToken += 1L
            state = RuntimeConnectionState.CONNECTING
            activeLeases.clear()
            revokedGrantIds.clear()
            minObservedGeneration = 0L
            revokeEpoch = 0L
            sessionToken
        }

    fun onBindRejected(token: Long): RuntimeRpcChannel? =
        synchronized(lock) {
            if (sessionToken != token || state == RuntimeConnectionState.STOPPED) return null
            val channel = activeChannel
            activeChannel = null
            activeLeases.clear()
            revokedGrantIds.clear()
            state = RuntimeConnectionState.DISCONNECTED
            channel
        }

    /** Returns true if accepted; if stale or stopped, immediately unbinds [channel] outside lock. */
    fun onConnected(
        token: Long,
        channel: RuntimeRpcChannel,
    ): Boolean {
        val reject =
            synchronized(lock) {
                if (sessionToken != token || state != RuntimeConnectionState.CONNECTING) {
                    true
                } else {
                    activeChannel = channel
                    state = RuntimeConnectionState.CONNECTED
                    false
                }
            }
        if (reject) {
            channel.unbind()
            return false
        }
        return true
    }

    /** Transitions immediately to STOPPED, drops leases, and synchronously unbinds outside lock. */
    fun onConnectionLost(token: Long): Boolean {
        val (channel, shouldNotify) =
            synchronized(lock) {
                if (sessionToken != token) return false
                val notify = state != RuntimeConnectionState.STOPPED
                val existing = activeChannel
                activeChannel = null
                activeLeases.clear()
                revokedGrantIds.clear()
                state = RuntimeConnectionState.STOPPED
                existing to notify
            }
        channel?.unbind()
        if (shouldNotify) {
            onLost?.invoke()
        }
        return true
    }

    fun ping(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimePingResponse {
        val (token, channel) = requireConnectedTokenAndChannel()
        val raw =
            invokeChannel(
                token = token,
                channel = channel,
                code = StandaloneRuntimeProtocol.TX_PING,
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
            )
        return RuntimePingResponse.fromJsonString(raw)
    }

    fun issueTicket(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        socket: Boolean = false,
    ): RuntimeTicketResponse {
        val (token, channel, startRevokeEpoch) =
            synchronized(lock) {
                val connected = requireConnectedTokenAndChannelLocked()
                Triple(connected.first, connected.second, revokeEpoch)
            }
        val raw =
            invokeTicketChannel(
                token = token,
                channel = channel,
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                socket = socket,
            )
        val ticket = parseOrStop(token) { RuntimeTicketResponse.fromJsonString(raw) }
        synchronized(lock) {
            if (
                sessionToken == token &&
                state == RuntimeConnectionState.CONNECTED &&
                revokeEpoch == startRevokeEpoch &&
                ticket.grantId !in revokedGrantIds &&
                ticket.generation >= minObservedGeneration
            ) {
                activeLeases[ticket.ticketId] = ticket
            }
        }
        return ticket
    }

    fun startGateway(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        startConfig: RuntimeStartConfig? = null,
    ): RuntimeGatewayStartResponse {
        val (token, channel) = requireConnectedTokenAndChannel()
        val raw =
            invokeStartGatewayChannel(
                token = token,
                channel = channel,
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                startConfig = startConfig,
            )
        return parseOrStop(token) { RuntimeGatewayStartResponse.fromJsonString(raw) }
    }

    fun gatewayStats(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimeGatewayStatsResponse {
        val (token, channel) = requireConnectedTokenAndChannel()
        val raw =
            invokeChannel(
                token = token,
                channel = channel,
                code = StandaloneRuntimeProtocol.TX_GATEWAY_STATS,
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
            )
        return parseOrStop(token) { RuntimeGatewayStatsResponse.fromJsonString(raw) }
    }

    fun revokeGrant(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        targetGrantId: String,
        bumpGeneration: Boolean = false,
    ): RuntimeRevokeResponse {
        val (token, channel) = requireConnectedTokenAndChannel()
        val raw =
            invokeChannel(
                token = token,
                channel = channel,
                code = StandaloneRuntimeProtocol.TX_REVOKE_GRANT,
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                targetGrantId = targetGrantId,
                bumpGeneration = bumpGeneration,
            )
        val response = RuntimeRevokeResponse.fromJsonString(raw)
        synchronized(lock) {
            if (sessionToken == token) {
                revokeEpoch += 1L
                if (response.minGeneration > minObservedGeneration) {
                    minObservedGeneration = response.minGeneration
                }
                if (
                    targetGrantId.isNotEmpty() &&
                    (revokedGrantIds.size < MAX_TRACKED_REVOKED_GRANT_IDS || targetGrantId in revokedGrantIds)
                ) {
                    revokedGrantIds.add(targetGrantId)
                }
                dropLeasesLocked { lease ->
                    (targetGrantId.isNotEmpty() && lease.grantId == targetGrantId) ||
                        lease.generation < minObservedGeneration
                }
            }
        }
        return response
    }

    /**
     * Requests remote runtime shutdown and transitions locally to [RuntimeConnectionState.STOPPED].
     *
     * When the runtime rejects the request with [SecurityException], the exception propagates
     * verbatim and the session intentionally stays [RuntimeConnectionState.CONNECTED] so callers
     * do not confuse an unauthorized stop attempt with a completed remote shutdown. Any other
     * transport failure or malformed reply fails closed by clearing leases, transitioning to
     * STOPPED, and unbinding synchronously.
     */
    fun stop(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimeStopResponse {
        val (token, channel) = requireConnectedTokenAndChannel()
        return try {
            val raw =
                channel.transact(
                    code = StandaloneRuntimeProtocol.TX_STOP,
                    grant = grant,
                    expectedUserId = expectedUserId,
                    expectedDeviceId = expectedDeviceId,
                    expectedBotScope = expectedBotScope,
                )
            val response = RuntimeStopResponse.fromJsonString(raw)
            stopAndUnbindIfCurrent(token)
            response
        } catch (security: SecurityException) {
            // Unauthorized stop must propagate verbatim while preserving CONNECTED state.
            throw security
        } catch (failure: Exception) {
            // Covers RemoteException, RuntimeException, and JSONException (corrupt reply).
            stopAndUnbindIfCurrent(token)
            throw failure
        }
    }

    fun close() {
        val channel =
            synchronized(lock) {
                sessionToken += 1L
                val existing = activeChannel
                activeChannel = null
                activeLeases.clear()
                revokedGrantIds.clear()
                minObservedGeneration = 0L
                revokeEpoch = 0L
                if (state != RuntimeConnectionState.STOPPED) {
                    state = RuntimeConnectionState.DISCONNECTED
                }
                existing
            }
        channel?.unbind()
    }

    private fun invokeTicketChannel(
        token: Long,
        channel: RuntimeRpcChannel,
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        socket: Boolean,
    ): String =
        try {
            channel.transactTicket(
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                socket = socket,
            )
        } catch (security: SecurityException) {
            throw security
        } catch (remote: RemoteException) {
            stopAndUnbindIfCurrent(token)
            throw remote
        } catch (illegalState: IllegalStateException) {
            stopAndUnbindIfCurrent(token)
            throw illegalState
        }

    private fun invokeStartGatewayChannel(
        token: Long,
        channel: RuntimeRpcChannel,
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        startConfig: RuntimeStartConfig?,
    ): String =
        try {
            channel.transactStartGateway(
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                startConfig = startConfig,
            )
        } catch (security: SecurityException) {
            throw security
        } catch (remote: RemoteException) {
            stopAndUnbindIfCurrent(token)
            throw remote
        } catch (illegalState: IllegalStateException) {
            stopAndUnbindIfCurrent(token)
            throw illegalState
        }

    private fun invokeChannel(
        token: Long,
        channel: RuntimeRpcChannel,
        code: Int,
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        targetGrantId: String? = null,
        bumpGeneration: Boolean = false,
    ): String =
        try {
            channel.transact(
                code = code,
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                targetGrantId = targetGrantId,
                bumpGeneration = bumpGeneration,
            )
        } catch (security: SecurityException) {
            throw security
        } catch (remote: RemoteException) {
            stopAndUnbindIfCurrent(token)
            throw remote
        } catch (illegalState: IllegalStateException) {
            stopAndUnbindIfCurrent(token)
            throw illegalState
        }

    private fun requireConnectedTokenAndChannel(): Pair<Long, RuntimeRpcChannel> =
        synchronized(lock) { requireConnectedTokenAndChannelLocked() }

    private fun requireConnectedTokenAndChannelLocked(): Pair<Long, RuntimeRpcChannel> {
        if (state == RuntimeConnectionState.STOPPED) {
            throw IllegalStateException("Standalone runtime is stopped; explicit reconnect required")
        }
        val channel =
            activeChannel
                ?: throw IllegalStateException("Standalone runtime is not connected")
        if (state != RuntimeConnectionState.CONNECTED) {
            throw IllegalStateException("Standalone runtime is not connected")
        }
        return sessionToken to channel
    }

    private inline fun <T> parseOrStop(
        token: Long,
        parse: () -> T,
    ): T =
        try {
            parse()
        } catch (security: SecurityException) {
            throw security
        } catch (failure: Exception) {
            stopAndUnbindIfCurrent(token)
            throw failure
        }

    private fun stopAndUnbindIfCurrent(token: Long) {
        val (channel, shouldNotify) =
            synchronized(lock) {
                if (sessionToken != token) return
                val notify = state != RuntimeConnectionState.STOPPED
                val existing = activeChannel
                activeChannel = null
                activeLeases.clear()
                revokedGrantIds.clear()
                state = RuntimeConnectionState.STOPPED
                existing to notify
            }
        channel?.unbind()
        if (shouldNotify) {
            onLost?.invoke()
        }
    }

    private fun dropLeasesLocked(predicate: (RuntimeTicketResponse) -> Boolean) {
        val iterator = activeLeases.entries.iterator()
        while (iterator.hasNext()) {
            if (predicate(iterator.next().value)) {
                iterator.remove()
            }
        }
    }

    private companion object {
        const val MAX_TRACKED_REVOKED_GRANT_IDS = 1024
    }
}

/**
 * Android Binder client adapter for the opt-in standalone runtime APK.
 *
 * On `onServiceDisconnected`, `onBindingDied`, and `onNullBinding`, this client synchronously calls
 * `context.unbindService(this)` and transitions to [RuntimeConnectionState.STOPPED] so Android does
 * not auto-respawn the runtime service and the client never auto-resumes.
 */
class StandaloneRuntimeClient(
    context: Context,
    private val runtimePackage: String =
        if (BuildConfig.DEBUG) {
            StandaloneRuntimeProtocol.DEBUG_RUNTIME_PACKAGE
        } else {
            StandaloneRuntimeProtocol.RUNTIME_PACKAGE
        },
    private val pinnedRuntimeCertDigests: String = "",
) : StandaloneRuntimeClientHandle {
    private val appContext = context.applicationContext
    private val controller = StandaloneRuntimeSessionController()
    private val connectionLock = Any()
    private var currentConnection: BindingHandle? = null
    private var verifiedRuntimeUid: Int? = null
    private var connectLatch: CountDownLatch = CountDownLatch(0)

    override var onLost: (() -> Unit)?
        get() = controller.onLost
        set(value) {
            controller.onLost = value
        }

    override fun state(): RuntimeConnectionState = controller.state()

    fun activeLeaseCount(): Int = controller.activeLeaseCount()

    override fun connect(): Boolean {
        val token = controller.beginConnect()
        val component = ComponentName(runtimePackage, StandaloneRuntimeProtocol.SERVICE_CLASS)
        val latch = CountDownLatch(1)
        synchronized(connectionLock) {
            connectLatch = latch
        }
        val serviceUid =
            try {
                verifyTargetRuntimeService(component)
            } catch (failure: RuntimeException) {
                controller.onBindRejected(token)
                latch.countDown()
                throw failure
            }
        lateinit var handle: BindingHandle
        val connection =
            object : ServiceConnection {
                override fun onServiceConnected(
                    name: ComponentName?,
                    service: IBinder?,
                ) {
                    handle.onPlatformCallback()
                    if (service == null) {
                        controller.onConnectionLost(token)
                        handle.unbindOnce()
                        latch.countDown()
                        return
                    }
                    val channel = BinderRuntimeRpcChannel(service, handle::unbindOnce)
                    val accepted = controller.onConnected(token, channel)
                    if (!accepted) {
                        handle.unbindOnce()
                    }
                    latch.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    // Unbind synchronously so Android does not auto-respawn the killed runtime process.
                    handle.onPlatformCallback()
                    controller.onConnectionLost(token)
                    handle.unbindOnce()
                    latch.countDown()
                }

                override fun onBindingDied(name: ComponentName?) {
                    handle.onPlatformCallback()
                    controller.onConnectionLost(token)
                    handle.unbindOnce()
                    latch.countDown()
                }

                override fun onNullBinding(name: ComponentName?) {
                    handle.onPlatformCallback()
                    controller.onConnectionLost(token)
                    handle.unbindOnce()
                    latch.countDown()
                }
            }
        handle = BindingHandle(appContext, connection)
        val cancelledBeforeBind =
            synchronized(connectionLock) {
                if (!controller.isSessionCurrent(token)) {
                    true
                } else {
                    currentConnection = handle
                    verifiedRuntimeUid = serviceUid
                    false
                }
            }
        if (cancelledBeforeBind) {
            controller.onBindRejected(token)
            latch.countDown()
            return false
        }

        val intent = Intent().apply { this.component = component }
        val bound =
            try {
                appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            } catch (failure: RuntimeException) {
                handle.onBindAttemptFinished(bound = false) { false }
                clearCurrentConnectionIfSame(handle)
                controller.onBindRejected(token)
                latch.countDown()
                throw failure
            }
        val kept = handle.onBindAttemptFinished(bound = bound) { controller.isSessionCurrent(token) }
        if (!kept) {
            clearCurrentConnectionIfSame(handle)
            controller.onBindRejected(token)
            latch.countDown()
            return false
        }
        return true
    }

    override fun awaitConnected(timeoutMs: Long): Boolean {
        val latch = synchronized(connectionLock) { connectLatch }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            return false
        }
        return controller.state() == RuntimeConnectionState.CONNECTED
    }

    override fun probeLiveMinGeneration(
        grantFactory: (grantId: String, generation: Long) -> RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        initialMinGeneration: Long,
    ): Long =
        probeMinGenerationStepping(
            initialMinGeneration = initialMinGeneration,
            grantFactory = grantFactory,
            pingCall = { probe -> ping(probe, expectedUserId, expectedDeviceId, expectedBotScope) },
        )

    fun ping(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimePingResponse {
        val expectedUid = synchronized(connectionLock) { verifiedRuntimeUid }
        val response = controller.ping(grant, expectedUserId, expectedDeviceId, expectedBotScope)
        verifyServiceUid(response.serviceUid, expectedUid)
        return response
    }

    override fun issueTicket(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        socket: Boolean,
    ): RuntimeTicketResponse {
        val expectedUid = synchronized(connectionLock) { verifiedRuntimeUid }
        val response =
            controller.issueTicket(
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                socket = socket,
            )
        verifyServiceUid(response.serviceUid, expectedUid)
        return response
    }

    override fun startGateway(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimeGatewayStartResponse =
        startGateway(
            grant = grant,
            expectedUserId = expectedUserId,
            expectedDeviceId = expectedDeviceId,
            expectedBotScope = expectedBotScope,
            startConfig = null,
        )

    override fun startGateway(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        startConfig: RuntimeStartConfig?,
    ): RuntimeGatewayStartResponse {
        val expectedUid = synchronized(connectionLock) { verifiedRuntimeUid }
        val response =
            controller.startGateway(
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                startConfig = startConfig,
            )
        verifyServiceUid(response.serviceUid, expectedUid)
        return response
    }

    override fun gatewayStats(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimeGatewayStatsResponse = controller.gatewayStats(grant, expectedUserId, expectedDeviceId, expectedBotScope)

    fun revokeGrant(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        targetGrantId: String,
        bumpGeneration: Boolean = false,
    ): RuntimeRevokeResponse =
        controller.revokeGrant(
            grant = grant,
            expectedUserId = expectedUserId,
            expectedDeviceId = expectedDeviceId,
            expectedBotScope = expectedBotScope,
            targetGrantId = targetGrantId,
            bumpGeneration = bumpGeneration,
        )

    override fun stop(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimeStopResponse {
        val handle = synchronized(connectionLock) { currentConnection }
        return try {
            controller.stop(grant, expectedUserId, expectedDeviceId, expectedBotScope)
        } finally {
            if (controller.state() == RuntimeConnectionState.STOPPED) {
                handle?.unbindOnce()
            }
        }
    }

    override fun close() {
        val handle =
            synchronized(connectionLock) {
                val existing = currentConnection
                currentConnection = null
                verifiedRuntimeUid = null
                existing
            }
        controller.close()
        handle?.unbindOnce()
    }

    private fun verifyServiceUid(
        serviceUid: Int,
        expectedUid: Int?,
    ) {
        if (
            serviceUid <= 0 ||
            serviceUid == Process.myUid() ||
            (expectedUid != null && serviceUid != expectedUid)
        ) {
            throw SecurityException("Standalone runtime returned unexpected or same-UID serviceUid")
        }
    }

    private fun clearCurrentConnectionIfSame(handle: BindingHandle) {
        synchronized(connectionLock) {
            if (currentConnection === handle) {
                currentConnection = null
                verifiedRuntimeUid = null
            }
        }
    }

    private fun verifyTargetRuntimeService(component: ComponentName): Int {
        val pinnedDigests = resolvePinnedRuntimeCertDigests(appContext, pinnedRuntimeCertDigests)
        if (pinnedDigests.isEmpty()) {
            throw SecurityException("Standalone runtime certificate pins are not configured")
        }
        val serviceInfo =
            try {
                appContext.packageManager.getServiceInfo(
                    component,
                    PackageManager.ComponentInfoFlags.of(0L),
                )
            } catch (failure: PackageManager.NameNotFoundException) {
                throw SecurityException("Standalone runtime service not found: $runtimePackage", failure)
            }
        val appInfo =
            serviceInfo.applicationInfo
                ?: throw SecurityException("Standalone runtime applicationInfo unavailable")
        if (appInfo.uid <= 0 || appInfo.uid == Process.myUid()) {
            throw SecurityException("Standalone runtime service must run under a distinct UID")
        }
        val runtimeDigests = currentSignerDigestsForPackage(appContext, runtimePackage)
        if (runtimeDigests.isEmpty()) {
            throw SecurityException("Standalone runtime signing certificate unavailable")
        }
        val allSignersPinned =
            runtimeDigests.all { digest -> SigningCertPin.matchesAnyPinnedCert(setOf(digest), pinnedDigests) }
        if (!allSignersPinned) {
            throw SecurityException("Standalone runtime signing certificate does not match pinned digest")
        }
        return appInfo.uid
    }

    private enum class BindingState {
        PENDING,
        BOUND,
        UNBOUND,
    }

    private class BindingHandle(
        private val context: Context,
        private val connection: ServiceConnection,
    ) {
        private val lock = Any()
        private var bindingState: BindingState = BindingState.PENDING
        private var cancelled: Boolean = false

        /**
         * Completes a `bindService()` attempt without leaking if `close()` raced while PENDING.
         * Returns true only when the binding stays active.
         */
        fun onBindAttemptFinished(
            bound: Boolean,
            isCurrentSession: () -> Boolean,
        ): Boolean {
            val shouldUnbind =
                synchronized(lock) {
                    if (!bound) {
                        if (bindingState == BindingState.PENDING) {
                            bindingState = BindingState.UNBOUND
                        }
                        return false
                    }
                    when (bindingState) {
                        BindingState.PENDING -> {
                            if (cancelled || !isCurrentSession()) {
                                bindingState = BindingState.UNBOUND
                                true
                            } else {
                                bindingState = BindingState.BOUND
                                false
                            }
                        }
                        BindingState.BOUND -> {
                            if (cancelled || !isCurrentSession()) {
                                bindingState = BindingState.UNBOUND
                                true
                            } else {
                                return true
                            }
                        }
                        BindingState.UNBOUND -> return false
                    }
                }
            if (shouldUnbind) {
                safeUnbind()
                return false
            }
            return true
        }

        /** Records that Android delivered a ServiceConnection callback for a live bind. */
        fun onPlatformCallback() {
            synchronized(lock) {
                if (bindingState == BindingState.PENDING && !cancelled) {
                    bindingState = BindingState.BOUND
                }
            }
        }

        fun unbindOnce() {
            val shouldUnbind =
                synchronized(lock) {
                    when (bindingState) {
                        BindingState.PENDING -> {
                            cancelled = true
                            false
                        }
                        BindingState.BOUND -> {
                            bindingState = BindingState.UNBOUND
                            true
                        }
                        BindingState.UNBOUND -> false
                    }
                }
            if (shouldUnbind) {
                safeUnbind()
            }
        }

        private fun safeUnbind() {
            try {
                context.unbindService(connection)
            } catch (_: IllegalArgumentException) {
                // Already unregistered by the platform.
            }
        }
    }

    private class BinderRuntimeRpcChannel(
        private val binder: IBinder,
        private val unbindAction: () -> Unit,
    ) : RuntimeRpcChannel {
        override fun transact(
            code: Int,
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            targetGrantId: String?,
            bumpGeneration: Boolean,
        ): String {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(StandaloneRuntimeProtocol.DESCRIPTOR)
                data.writeString(grant.toJsonString())
                data.writeString(expectedUserId)
                data.writeString(expectedDeviceId)
                data.writeString(expectedBotScope)
                if (code == StandaloneRuntimeProtocol.TX_REVOKE_GRANT) {
                    data.writeString(targetGrantId.orEmpty())
                    data.writeInt(if (bumpGeneration) 1 else 0)
                }
                val handled = binder.transact(code, data, reply, 0)
                check(handled) { "Standalone runtime rejected transaction code $code" }
                // Propagates SecurityException thrown by StandaloneRuntimeService directly.
                reply.readException()
                reply.readString() ?: throw IllegalStateException("Standalone runtime returned empty reply")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        override fun transactTicket(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            socket: Boolean,
        ): String {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(StandaloneRuntimeProtocol.DESCRIPTOR)
                data.writeString(grant.toJsonString())
                data.writeString(expectedUserId)
                data.writeString(expectedDeviceId)
                data.writeString(expectedBotScope)
                data.writeInt(if (socket) 1 else 0)
                val handled = binder.transact(StandaloneRuntimeProtocol.TX_ISSUE_TICKET, data, reply, 0)
                check(handled) {
                    "Standalone runtime rejected transaction code ${StandaloneRuntimeProtocol.TX_ISSUE_TICKET}"
                }
                reply.readException()
                reply.readString() ?: throw IllegalStateException("Standalone runtime returned empty reply")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        override fun transactStartGateway(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            startConfig: RuntimeStartConfig?,
        ): String {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(StandaloneRuntimeProtocol.DESCRIPTOR)
                data.writeString(grant.toJsonString())
                data.writeString(expectedUserId)
                data.writeString(expectedDeviceId)
                data.writeString(expectedBotScope)
                if (startConfig != null) {
                    data.writeString(startConfig.toJsonString())
                }
                val handled = binder.transact(StandaloneRuntimeProtocol.TX_START_GATEWAY, data, reply, 0)
                check(handled) {
                    "Standalone runtime rejected transaction code ${StandaloneRuntimeProtocol.TX_START_GATEWAY}"
                }
                reply.readException()
                reply.readString() ?: throw IllegalStateException("Standalone runtime returned empty reply")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        override fun unbind() {
            unbindAction()
        }
    }
}
