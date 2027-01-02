package app.hermes.android

import android.os.RemoteException
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.runtime.contract.RuntimeGatewayStartResponse
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeStartConfig
import app.hermes.android.runtime.contract.RuntimeStopResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Opt-in [PhoneGatewayBinding] backed by the dual-UID [StandaloneRuntimeBridge].
 *
 * Bridges `:app`'s unmodified `PhoneAccess` + `Api` + `NativeGateway` protocol to the standalone
 * `:runtime` APK without duplicating chat, turn, or tool logic. `:runtime` does not host a
 * push/relay server, so [sampleRelay] returns an empty snapshot while connected and fails closed
 * with [GatewayIssue] once closed or stopped.
 */
internal class StandalonePhoneBinding(
    private val bridge: StandaloneRuntimeBridge,
    private val grantProvider: (socket: Boolean) -> RuntimeIpcGrant,
    private val expectedUserId: String,
    private val expectedDeviceId: String,
    private val expectedBotScope: String,
    private val stopGrantProvider: () -> RuntimeIpcGrant = { grantProvider(false) },
    private val startConfig: RuntimeStartConfig? = null,
    private val onCloseCleanup: () -> Unit = {},
) : PhoneGatewayBinding {
    private val cleanupRan = AtomicBoolean(false)

    @Volatile private var closed = false

    @Volatile override var onLost: (() -> Unit)? = null

    override val isStandaloneRuntime: Boolean = true

    init {
        bridge.onLost = {
            if (!closed) {
                runOnCloseCleanupOnce()
                onLost?.invoke()
            }
        }
    }

    override val alive: Boolean
        get() = !closed && bridge.state() == RuntimeConnectionState.CONNECTED

    internal fun runOnCloseCleanupOnce() {
        if (cleanupRan.compareAndSet(false, true)) {
            onCloseCleanup()
        }
    }

    /** Marks this binding closed before an asynchronous host-managed `TX_STOP` finishes unbinding. */
    internal fun markClosingForStop() {
        synchronized(this) {
            closed = true
            onLost = null
        }
        bridge.onLost = null
    }

    /** Sends `TX_STOP` for this binding even after [markClosingForStop], while the bridge is connected. */
    internal fun stopBridgeBlocking(): RuntimeStopResponse? {
        if (bridge.state() != RuntimeConnectionState.CONNECTED) {
            return null
        }
        return try {
            bridge.stop(
                grant = stopGrantProvider(),
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
            )
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalStateException) {
            null
        } catch (_: RemoteException) {
            null
        } catch (_: JSONException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    fun startGateway(grant: RuntimeIpcGrant): RuntimeGatewayStartResponse {
        if (!alive) {
            throw GatewayIssue("closed")
        }
        return try {
            bridge.startGateway(
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
                startConfig = startConfig,
            )
        } catch (security: SecurityException) {
            throw security
        } catch (_: IllegalStateException) {
            throw GatewayIssue("closed")
        }
    }

    override fun grant(socket: Boolean): String {
        if (!alive) {
            throw GatewayIssue("closed")
        }
        val response =
            try {
                bridge.issueTicket(
                    grant = grantProvider(socket),
                    expectedUserId = expectedUserId,
                    expectedDeviceId = expectedDeviceId,
                    expectedBotScope = expectedBotScope,
                    socket = socket,
                )
            } catch (security: SecurityException) {
                throw security
            } catch (_: IllegalStateException) {
                throw GatewayIssue("closed")
            }
        if (!PhoneProtocol.ticket.matches(response.ticketId)) {
            throw IOException("invalid grant")
        }
        return response.ticketId
    }

    override fun sampleRelay(
        generation: String,
        subject: String,
        after: Long?,
    ): JSONObject {
        if (!alive) {
            throw GatewayIssue("closed")
        }
        // `:runtime` hosts no relay monitor; fail closed above and report empty events.
        return JSONObject()
            .put("generation", generation)
            .put("subject", subject)
            .put("events", JSONArray())
    }

    override suspend fun cancelStartup() {
        withContext(Dispatchers.IO) {
            try {
                if (!alive) {
                    throw GatewayIssue("closed")
                }
                try {
                    bridge.stop(
                        grant = stopGrantProvider(),
                        expectedUserId = expectedUserId,
                        expectedDeviceId = expectedDeviceId,
                        expectedBotScope = expectedBotScope,
                    )
                } catch (security: SecurityException) {
                    throw security
                } catch (_: IllegalStateException) {
                    throw GatewayIssue("closed")
                }
            } finally {
                runOnCloseCleanupOnce()
            }
        }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        onLost = null
        bridge.onLost = null
        try {
            runOnCloseCleanupOnce()
        } finally {
            bridge.close()
        }
    }
}
