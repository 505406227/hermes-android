package app.hermes.android

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimePingResponse
import app.hermes.android.runtime.contract.RuntimeRevokeResponse
import app.hermes.android.runtime.contract.RuntimeStopResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

    fun unbind()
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

    fun state(): RuntimeConnectionState = synchronized(lock) { state }

    fun activeLeaseCount(): Int = synchronized(lock) { activeLeases.size }

    fun beginConnect(): Long =
        synchronized(lock) {
            check(state != RuntimeConnectionState.CONNECTED && state != RuntimeConnectionState.CONNECTING) {
                "Standalone runtime client already connecting or connected"
            }
            sessionToken += 1L
            state = RuntimeConnectionState.CONNECTING
            activeLeases.clear()
            sessionToken
        }

    fun onBindRejected(token: Long): RuntimeRpcChannel? =
        synchronized(lock) {
            if (sessionToken != token) return null
            val channel = activeChannel
            activeChannel = null
            activeLeases.clear()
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
        val channel =
            synchronized(lock) {
                if (sessionToken != token) return false
                val existing = activeChannel
                activeChannel = null
                activeLeases.clear()
                state = RuntimeConnectionState.STOPPED
                existing
            }
        channel?.unbind()
        return true
    }

    fun ping(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimePingResponse {
        val channel = requireConnectedChannel()
        val raw =
            invokeChannel(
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
    ): RuntimeTicketResponse {
        val (token, channel) = requireConnectedTokenAndChannel()
        val raw =
            invokeChannel(
                channel = channel,
                code = StandaloneRuntimeProtocol.TX_ISSUE_TICKET,
                grant = grant,
                expectedUserId = expectedUserId,
                expectedDeviceId = expectedDeviceId,
                expectedBotScope = expectedBotScope,
            )
        val ticket = RuntimeTicketResponse.fromJsonString(raw)
        synchronized(lock) {
            if (sessionToken == token && state == RuntimeConnectionState.CONNECTED) {
                activeLeases[ticket.ticketId] = ticket
            }
        }
        return ticket
    }

    fun revokeGrant(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        targetGrantId: String,
        bumpGeneration: Boolean = false,
    ): RuntimeRevokeResponse {
        val channel = requireConnectedChannel()
        val raw =
            invokeChannel(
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
            dropLeasesLocked { lease ->
                (targetGrantId.isNotEmpty() && lease.grantId == targetGrantId) ||
                    lease.generation < response.minGeneration
            }
        }
        return response
    }

    fun stop(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimeStopResponse {
        val (token, channel) = requireConnectedTokenAndChannel()
        val raw =
            try {
                channel.transact(
                    code = StandaloneRuntimeProtocol.TX_STOP,
                    grant = grant,
                    expectedUserId = expectedUserId,
                    expectedDeviceId = expectedDeviceId,
                    expectedBotScope = expectedBotScope,
                )
            } catch (security: SecurityException) {
                // Unauthorized stop must propagate verbatim without claiming remote shutdown succeeded.
                throw security
            } catch (failure: RuntimeException) {
                stopAndUnbindIfCurrent(token)
                throw failure
            } catch (remote: RemoteException) {
                stopAndUnbindIfCurrent(token)
                throw remote
            }
        val response = RuntimeStopResponse.fromJsonString(raw)
        stopAndUnbindIfCurrent(token)
        return response
    }

    fun close() {
        val channel =
            synchronized(lock) {
                sessionToken += 1L
                val existing = activeChannel
                activeChannel = null
                activeLeases.clear()
                if (state != RuntimeConnectionState.STOPPED) {
                    state = RuntimeConnectionState.DISCONNECTED
                }
                existing
            }
        channel?.unbind()
    }

    private fun invokeChannel(
        channel: RuntimeRpcChannel,
        code: Int,
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
        targetGrantId: String? = null,
        bumpGeneration: Boolean = false,
    ): String {
        val token = synchronized(lock) { sessionToken }
        return try {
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
        }
    }

    private fun requireConnectedChannel(): RuntimeRpcChannel = requireConnectedTokenAndChannel().second

    private fun requireConnectedTokenAndChannel(): Pair<Long, RuntimeRpcChannel> =
        synchronized(lock) {
            if (state == RuntimeConnectionState.STOPPED) {
                throw IllegalStateException("Standalone runtime is stopped; explicit reconnect required")
            }
            val channel =
                activeChannel
                    ?: throw IllegalStateException("Standalone runtime is not connected")
            if (state != RuntimeConnectionState.CONNECTED) {
                throw IllegalStateException("Standalone runtime is not connected")
            }
            sessionToken to channel
        }

    private fun stopAndUnbindIfCurrent(token: Long) {
        val channel =
            synchronized(lock) {
                if (sessionToken != token) return
                val existing = activeChannel
                activeChannel = null
                activeLeases.clear()
                state = RuntimeConnectionState.STOPPED
                existing
            }
        channel?.unbind()
    }

    private fun dropLeasesLocked(predicate: (RuntimeTicketResponse) -> Boolean) {
        val iterator = activeLeases.entries.iterator()
        while (iterator.hasNext()) {
            if (predicate(iterator.next().value)) {
                iterator.remove()
            }
        }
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
) : Closeable {
    private val appContext = context.applicationContext
    private val controller = StandaloneRuntimeSessionController()
    private val connectionLock = Any()
    private var currentConnection: BindingHandle? = null
    private var connectLatch: CountDownLatch = CountDownLatch(0)

    fun state(): RuntimeConnectionState = controller.state()

    fun activeLeaseCount(): Int = controller.activeLeaseCount()

    fun connect(): Boolean {
        val token = controller.beginConnect()
        val latch = CountDownLatch(1)
        lateinit var handle: BindingHandle
        val connection =
            object : ServiceConnection {
                override fun onServiceConnected(
                    name: ComponentName?,
                    service: IBinder?,
                ) {
                    if (service == null) {
                        handle.unbindOnce()
                        controller.onConnectionLost(token)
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
                    handle.unbindOnce()
                    controller.onConnectionLost(token)
                    latch.countDown()
                }

                override fun onBindingDied(name: ComponentName?) {
                    handle.unbindOnce()
                    controller.onConnectionLost(token)
                    latch.countDown()
                }

                override fun onNullBinding(name: ComponentName?) {
                    handle.unbindOnce()
                    controller.onConnectionLost(token)
                    latch.countDown()
                }
            }
        handle = BindingHandle(appContext, connection)
        synchronized(connectionLock) {
            currentConnection = handle
            connectLatch = latch
        }

        val intent =
            Intent().apply {
                component = ComponentName(runtimePackage, StandaloneRuntimeProtocol.SERVICE_CLASS)
            }
        val bound =
            try {
                appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            } catch (security: SecurityException) {
                handle.unbindOnce()
                controller.onBindRejected(token)
                latch.countDown()
                throw security
            }
        if (!bound) {
            handle.unbindOnce()
            controller.onBindRejected(token)
            latch.countDown()
            return false
        }
        return true
    }

    fun awaitConnected(timeoutMs: Long): Boolean {
        val latch = synchronized(connectionLock) { connectLatch }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            return false
        }
        return controller.state() == RuntimeConnectionState.CONNECTED
    }

    fun ping(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimePingResponse = controller.ping(grant, expectedUserId, expectedDeviceId, expectedBotScope)

    fun issueTicket(
        grant: RuntimeIpcGrant,
        expectedUserId: String,
        expectedDeviceId: String,
        expectedBotScope: String,
    ): RuntimeTicketResponse = controller.issueTicket(grant, expectedUserId, expectedDeviceId, expectedBotScope)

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

    fun stop(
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
                existing
            }
        controller.close()
        handle?.unbindOnce()
    }

    private class BindingHandle(
        private val context: Context,
        private val connection: ServiceConnection,
    ) {
        private val bound = AtomicBoolean(true)

        fun unbindOnce() {
            if (!bound.compareAndSet(true, false)) return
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

        override fun unbind() {
            unbindAction()
        }
    }
}
