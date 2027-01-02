package app.hermes.android

import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.runtime.contract.RuntimeGatewayStartResponse
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeStartConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Opt-in [PhoneGatewayBinding] backed by the dual-UID [StandaloneRuntimeBridge].
 *
 * Bridges `:app`'s unmodified `PhoneAccess` + `Api` + `NativeGateway` protocol to the standalone
 * `:runtime` APK without duplicating chat, turn, or tool logic. Slice 2 does not host a push/relay
 * server inside `:runtime`, so [sampleRelay] returns an empty snapshot while connected and fails
 * closed with [GatewayIssue] once closed or stopped.
 */
internal class StandalonePhoneBinding(
    private val bridge: StandaloneRuntimeBridge,
    private val grantProvider: (socket: Boolean) -> RuntimeIpcGrant,
    private val expectedUserId: String,
    private val expectedDeviceId: String,
    private val expectedBotScope: String,
    private val stopGrantProvider: () -> RuntimeIpcGrant = { grantProvider(false) },
    private val startConfig: RuntimeStartConfig? = null,
) : PhoneGatewayBinding {
    @Volatile private var closed = false

    @Volatile override var onLost: (() -> Unit)? = null

    init {
        bridge.onLost = {
            if (!closed) {
                onLost?.invoke()
            }
        }
    }

    override val alive: Boolean
        get() = !closed && bridge.state() == RuntimeConnectionState.CONNECTED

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
        // Slice 2 hosts no relay monitor inside `:runtime`; fail closed above and report empty events.
        return JSONObject()
            .put("generation", generation)
            .put("subject", subject)
            .put("events", JSONArray())
    }

    override suspend fun cancelStartup() {
        withContext(Dispatchers.IO) {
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
        }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        onLost = null
        bridge.onLost = null
        bridge.close()
    }
}
