package app.hermes.android

import app.hermes.android.gateway.LocalCalendarBridgeProtocol
import app.hermes.android.gateway.LocalCalendarResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
class NativeGatewayDeviceCancelTest {
    private class FakeWebSocket : WebSocket {
        val sent = mutableListOf<JSONObject>()
        var closed = false

        override fun request(): Request = Request.Builder().url("https://hermes.invalid/api/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean {
            sent.add(JSONObject(text))
            return true
        }

        override fun send(bytes: ByteString): Boolean = true

        override fun close(
            code: Int,
            reason: String?,
        ): Boolean {
            closed = true
            return true
        }

        override fun cancel() {
            closed = true
        }
    }

    private class BridgeFixture(
        parent: CoroutineScope,
        dispatcher: TestDispatcher,
        val profile: String = "rose",
        val deviceId: String = "id-phone",
    ) {
        val approvalAsked = CompletableDeferred<Unit>()
        val approvalDecision = CompletableDeferred<Boolean>()
        val execStarted = CompletableDeferred<Unit>()
        val execWait = CompletableDeferred<Unit>()
        val pluginStarted = CompletableDeferred<Unit>()
        val pluginWait = CompletableDeferred<Unit>()
        val outputs = Channel<JSONObject>(32)
        val execEntered = AtomicBoolean(false)
        val roster = PhoneProfileGrants().apply { retain(listOf(profile)) }
        val access = roster.capture(profile)
        val bridge =
            PhoneBridge(
                device = deviceId,
                profile = profile,
                protocol = PhoneProtocol(true, true, true, allowlist = true),
                parent = parent,
                phoneLock =
                    object : PhoneLock {
                        override fun unlocked() = true

                        override fun observe(onLock: () -> Unit): AutoCloseable = AutoCloseable {}
                    },
                profileAccess = access,
                current = { true },
                scope = { sid -> if (sid == "s1") PhoneCallScope(sid, "ep-1", NativeAdmission("A", 1)) else null },
                canWrite = false,
                approve = { _, _ ->
                    approvalAsked.complete(Unit)
                    approvalDecision.await()
                },
                onPhone = { _, _, _ -> {} },
                clock = { 0L },
                create = { _, _, valid ->
                    object : PhoneExecution {
                        override suspend fun execute(
                            command: String,
                            cwd: String?,
                            input: String?,
                            seconds: Int,
                        ): JSONObject {
                            check(valid())
                            execEntered.set(true)
                            execStarted.complete(Unit)
                            execWait.await()
                            return deviceOutput("ok", 0, false)
                        }

                        override suspend fun dispose() = Unit
                    }
                },
                send = { outputs.trySend(it) },
                dispatcher = dispatcher,
                calendarEnabled = true,
                calendarHandler = { _, _, _ ->
                    pluginStarted.complete(Unit)
                    pluginWait.await()
                    LocalCalendarResponse(200, JSONObject().put("ok", true))
                },
                calendarSubject = {
                    MobileGrantSubject("https://hermes.invalid", "acct-1", deviceId, profile)
                },
            )

        fun sendDeviceAuthorize(
            id: String,
            sessionId: String = "s1",
            callId: String = "call-$id",
        ) {
            bridge.receive(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put("method", "device.authorize")
                    .put(
                        "params",
                        JSONObject()
                            .put("device_id", deviceId)
                            .put("session_id", sessionId)
                            .put("profile", profile)
                            .put("tool", "read_file")
                            .put("tool_call_id", callId)
                            .put("summary", "read"),
                    ),
            )
        }

        fun sendDeviceExec(
            id: String,
            grant: String,
            execId: String = "exec-$id",
            sessionId: String = "s1",
        ) {
            bridge.receive(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put("method", "device.exec")
                    .put(
                        "params",
                        JSONObject()
                            .put("device_id", deviceId)
                            .put("session_id", sessionId)
                            .put("profile", profile)
                            .put("grant", grant)
                            .put("exec_id", execId)
                            .put("command", "pwd"),
                    ),
            )
        }

        fun sendPluginRequest(
            id: String,
            sessionId: String = "s1",
        ) {
            bridge.receivePluginRequest(
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", id)
                    .put("method", "plugin.request")
                    .put(
                        "params",
                        JSONObject()
                            .put("session_id", sessionId)
                            .put("plugin", LocalCalendarBridgeProtocol.PLUGIN_ID)
                            .put("name", LocalCalendarBridgeProtocol.CLIENT_REQUEST_NAME)
                            .put(
                                "payload",
                                JSONObject()
                                    .put("device_id", deviceId)
                                    .put("call_id", "cal-$id")
                                    .put("idempotency_key", "idem-$id")
                                    .put("channel", "calendar")
                                    .put("request", JSONObject()),
                            ),
                    ),
            )
        }

        fun drainFrames(): List<JSONObject> =
            buildList {
                while (true) {
                    val next = outputs.tryReceive().getOrNull() ?: break
                    add(next)
                }
            }
    }

    private fun openReadySocket(profile: String = "rose"): Pair<NativeGatewaySocket, FakeWebSocket> {
        val ws = FakeWebSocket()
        val socket =
            NativeGatewaySocket(
                rpcTimeoutMillis = 5_000L,
                profile = profile,
                accountIdentity = "acct-1",
                connectionGeneration = 11L,
            )
        val handshake =
            Response
                .Builder()
                .request(ws.request())
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .header(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL)
                .build()
        socket.onOpen(ws, handshake)
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put(
                    "params",
                    JSONObject()
                        .put("type", "gateway.ready")
                        .put("payload", JSONObject().put("session_authority", true)),
                ).toString(),
        )
        return socket to ws
    }

    private fun installBridge(
        socket: NativeGatewaySocket,
        bridge: PhoneBridge,
    ) {
        val field = NativeGatewaySocket::class.java.getDeclaredField("bridge").apply { isAccessible = true }
        field.set(socket, bridge)
    }

    @Suppress("UNCHECKED_CAST")
    private fun registerPendingPlugin(
        socket: NativeGatewaySocket,
        requestId: String,
        bridge: PhoneBridge,
    ) {
        val field =
            NativeGatewaySocket::class.java
                .getDeclaredField("pendingPhonePluginRequests")
                .apply { isAccessible = true }
        val map = field.get(socket) as MutableMap<String, PhoneBridge>
        map[requestId] = bridge
    }

    private fun sendCancel(
        socket: NativeGatewaySocket,
        ws: FakeWebSocket,
        requestId: String,
        sessionId: String,
        method: String?,
    ) {
        val payload = JSONObject().put("id", requestId)
        if (method != null) payload.put("method", method)
        socket.onMessage(
            ws,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put(
                    "params",
                    JSONObject()
                        .put("type", "request.cancel")
                        .put("session_id", sessionId)
                        .put("payload", payload),
                ).toString(),
        )
    }

    @Test
    fun requestCancelWithNullMethodWithdrawsBothPluginAndDeviceRequests() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val deviceFixture = BridgeFixture(backgroundScope, dispatcher)
            val pluginFixture = BridgeFixture(backgroundScope, dispatcher)
            val (socket, ws) = openReadySocket()
            try {
                installBridge(socket, deviceFixture.bridge)
                deviceFixture.sendDeviceAuthorize("srq-both")
                pluginFixture.sendPluginRequest("srq-both")
                runCurrent()
                assertTrue(deviceFixture.approvalAsked.isCompleted)
                assertTrue(pluginFixture.pluginStarted.isCompleted)
                registerPendingPlugin(socket, "srq-both", pluginFixture.bridge)

                sendCancel(socket, ws, "srq-both", "s1", method = null)
                runCurrent()

                assertNull(pluginFixture.bridge.pendingPlugin("srq-both"))
                val deviceError = deviceFixture.drainFrames().single { it.optString("id") == "srq-both" }
                assertEquals(4403, deviceError.getJSONObject("error").getInt("code"))
                val pluginError = pluginFixture.drainFrames().single { it.optString("id") == "srq-both" }
                assertEquals(4403, pluginError.getJSONObject("error").getInt("code"))
            } finally {
                socket.close()
                deviceFixture.bridge.close()
                pluginFixture.bridge.close()
            }
        }

    @Test
    fun requestCancelWithNullMethodAlsoRevokesIssuedDeviceGrant() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val deviceFixture = BridgeFixture(backgroundScope, dispatcher)
            val pluginFixture = BridgeFixture(backgroundScope, dispatcher)
            val (socket, ws) = openReadySocket()
            try {
                installBridge(socket, deviceFixture.bridge)
                deviceFixture.approvalDecision.complete(true)
                deviceFixture.sendDeviceAuthorize("srq-grant")
                pluginFixture.sendPluginRequest("srq-grant")
                runCurrent()
                val grant =
                    deviceFixture
                        .drainFrames()
                        .single { it.optString("id") == "srq-grant" }
                        .getJSONObject("result")
                        .getString("grant")
                assertTrue(pluginFixture.pluginStarted.isCompleted)
                registerPendingPlugin(socket, "srq-grant", pluginFixture.bridge)

                sendCancel(socket, ws, "srq-grant", "s1", method = null)
                runCurrent()

                assertNull(pluginFixture.bridge.pendingPlugin("srq-grant"))
                deviceFixture.sendDeviceExec("srq-exec-after-cancel", grant)
                runCurrent()
                val execError = deviceFixture.drainFrames().single { it.optString("id") == "srq-exec-after-cancel" }
                assertEquals(4403, execError.getJSONObject("error").getInt("code"))
                assertFalse(deviceFixture.execEntered.get())
            } finally {
                socket.close()
                deviceFixture.bridge.close()
                pluginFixture.bridge.close()
            }
        }

    @Test
    fun requestCancelWithDeviceAuthorizeMethodWithdrawsOnlyDevice() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val deviceFixture = BridgeFixture(backgroundScope, dispatcher)
            val pluginFixture = BridgeFixture(backgroundScope, dispatcher)
            val (socket, ws) = openReadySocket()
            try {
                installBridge(socket, deviceFixture.bridge)
                deviceFixture.sendDeviceAuthorize("srq-dev-auth")
                pluginFixture.sendPluginRequest("srq-dev-auth")
                runCurrent()
                registerPendingPlugin(socket, "srq-dev-auth", pluginFixture.bridge)

                sendCancel(socket, ws, "srq-dev-auth", "s1", method = "device.authorize")
                runCurrent()

                val deviceError = deviceFixture.drainFrames().single { it.optString("id") == "srq-dev-auth" }
                assertEquals(4403, deviceError.getJSONObject("error").getInt("code"))
                assertNotNull(pluginFixture.bridge.pendingPlugin("srq-dev-auth"))

                pluginFixture.pluginWait.complete(Unit)
                runCurrent()
                val pluginReply = pluginFixture.drainFrames().single { it.optString("id") == "srq-dev-auth" }
                assertTrue(pluginReply.getJSONObject("result").getBoolean("ok"))
            } finally {
                socket.close()
                deviceFixture.bridge.close()
                pluginFixture.bridge.close()
            }
        }

    @Test
    fun requestCancelWithDeviceExecMethodWithdrawsOnlyDeviceExec() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val deviceFixture = BridgeFixture(backgroundScope, dispatcher)
            val pluginFixture = BridgeFixture(backgroundScope, dispatcher)
            val (socket, ws) = openReadySocket()
            try {
                installBridge(socket, deviceFixture.bridge)
                deviceFixture.approvalDecision.complete(true)
                deviceFixture.sendDeviceAuthorize("srq-auth-setup")
                runCurrent()
                val grant =
                    deviceFixture
                        .drainFrames()
                        .single { it.optString("id") == "srq-auth-setup" }
                        .getJSONObject("result")
                        .getString("grant")

                deviceFixture.sendDeviceExec("srq-dev-exec", grant)
                pluginFixture.sendPluginRequest("srq-dev-exec")
                runCurrent()
                assertTrue(deviceFixture.execStarted.isCompleted)
                assertTrue(pluginFixture.pluginStarted.isCompleted)
                registerPendingPlugin(socket, "srq-dev-exec", pluginFixture.bridge)

                sendCancel(socket, ws, "srq-dev-exec", "s1", method = "device.exec")
                runCurrent()

                val execError = deviceFixture.drainFrames().single { it.optString("id") == "srq-dev-exec" }
                assertEquals(4403, execError.getJSONObject("error").getInt("code"))
                assertEquals(
                    PHONE_OUTCOME_UNKNOWN_CODE,
                    execError.getJSONObject("error").getJSONObject("data").getString("code"),
                )
                assertNotNull(pluginFixture.bridge.pendingPlugin("srq-dev-exec"))

                pluginFixture.pluginWait.complete(Unit)
                runCurrent()
                val pluginReply = pluginFixture.drainFrames().single { it.optString("id") == "srq-dev-exec" }
                assertTrue(pluginReply.getJSONObject("result").getBoolean("ok"))
            } finally {
                socket.close()
                deviceFixture.bridge.close()
                pluginFixture.bridge.close()
            }
        }

    @Test
    fun requestCancelWithPluginMethodWithdrawsOnlyPlugin() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val deviceFixture = BridgeFixture(backgroundScope, dispatcher)
            val pluginFixture = BridgeFixture(backgroundScope, dispatcher)
            val (socket, ws) = openReadySocket()
            try {
                installBridge(socket, deviceFixture.bridge)
                deviceFixture.sendDeviceAuthorize("srq-plugin-only")
                pluginFixture.sendPluginRequest("srq-plugin-only")
                runCurrent()
                registerPendingPlugin(socket, "srq-plugin-only", pluginFixture.bridge)

                sendCancel(socket, ws, "srq-plugin-only", "s1", method = "plugin.request")
                runCurrent()

                assertNull(pluginFixture.bridge.pendingPlugin("srq-plugin-only"))
                val pluginError = pluginFixture.drainFrames().single { it.optString("id") == "srq-plugin-only" }
                assertEquals(4403, pluginError.getJSONObject("error").getInt("code"))
                assertTrue(deviceFixture.drainFrames().isEmpty())

                deviceFixture.approvalDecision.complete(true)
                runCurrent()
                val deviceReply = deviceFixture.drainFrames().single { it.optString("id") == "srq-plugin-only" }
                assertTrue(deviceReply.getJSONObject("result").has("grant"))
            } finally {
                socket.close()
                deviceFixture.bridge.close()
                pluginFixture.bridge.close()
            }
        }

    @Test
    fun requestCancelWithWrongSessionIsolatesBothDeviceAndPlugin() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val deviceFixture = BridgeFixture(backgroundScope, dispatcher)
            val pluginFixture = BridgeFixture(backgroundScope, dispatcher)
            val (socket, ws) = openReadySocket()
            try {
                installBridge(socket, deviceFixture.bridge)
                deviceFixture.sendDeviceAuthorize("srq-sess")
                pluginFixture.sendPluginRequest("srq-sess")
                runCurrent()
                registerPendingPlugin(socket, "srq-sess", pluginFixture.bridge)

                sendCancel(socket, ws, "srq-sess", "s2", method = null)
                sendCancel(socket, ws, "srq-sess", "s2", method = "device.authorize")
                sendCancel(socket, ws, "srq-sess", "s2", method = "plugin.request")
                runCurrent()

                assertNotNull(pluginFixture.bridge.pendingPlugin("srq-sess"))
                assertTrue(deviceFixture.drainFrames().isEmpty())
                assertTrue(pluginFixture.drainFrames().isEmpty())

                deviceFixture.approvalDecision.complete(true)
                pluginFixture.pluginWait.complete(Unit)
                runCurrent()
                val deviceReply = deviceFixture.drainFrames().single { it.optString("id") == "srq-sess" }
                assertTrue(deviceReply.getJSONObject("result").has("grant"))
                val pluginReply = pluginFixture.drainFrames().single { it.optString("id") == "srq-sess" }
                assertTrue(pluginReply.getJSONObject("result").getBoolean("ok"))
            } finally {
                socket.close()
                deviceFixture.bridge.close()
                pluginFixture.bridge.close()
            }
        }

    @Test
    fun requestCancelWithDeviceAuthorizeMethodRevokesIssuedDeviceGrant() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val deviceFixture = BridgeFixture(backgroundScope, dispatcher)
            val pluginFixture = BridgeFixture(backgroundScope, dispatcher)
            val (socket, ws) = openReadySocket()
            try {
                installBridge(socket, deviceFixture.bridge)
                deviceFixture.approvalDecision.complete(true)
                deviceFixture.sendDeviceAuthorize("srq-auth-revoke")
                pluginFixture.sendPluginRequest("srq-auth-revoke")
                runCurrent()
                val grant =
                    deviceFixture
                        .drainFrames()
                        .single { it.optString("id") == "srq-auth-revoke" }
                        .getJSONObject("result")
                        .getString("grant")
                assertTrue(pluginFixture.pluginStarted.isCompleted)
                registerPendingPlugin(socket, "srq-auth-revoke", pluginFixture.bridge)

                sendCancel(socket, ws, "srq-auth-revoke", "s1", method = "device.authorize")
                runCurrent()

                assertNotNull(pluginFixture.bridge.pendingPlugin("srq-auth-revoke"))
                deviceFixture.sendDeviceExec("srq-exec-after-auth-cancel", grant)
                runCurrent()
                val execError = deviceFixture.drainFrames().single { it.optString("id") == "srq-exec-after-auth-cancel" }
                assertEquals(4403, execError.getJSONObject("error").getInt("code"))
                assertFalse(deviceFixture.execEntered.get())

                pluginFixture.pluginWait.complete(Unit)
                runCurrent()
                val pluginReply = pluginFixture.drainFrames().single { it.optString("id") == "srq-auth-revoke" }
                assertTrue(pluginReply.getJSONObject("result").getBoolean("ok"))
            } finally {
                socket.close()
                deviceFixture.bridge.close()
                pluginFixture.bridge.close()
            }
        }

    @Test
    fun requestCancelWithStaleDeviceExecDoesNotCancelPendingAuthorizeOrRevokeItsGrant() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val firstFixture = BridgeFixture(backgroundScope, dispatcher)
            val secondFixture = BridgeFixture(backgroundScope, dispatcher)
            val (socket, ws) = openReadySocket()
            try {
                installBridge(socket, firstFixture.bridge)
                firstFixture.sendDeviceAuthorize("srq-reused-pending")
                runCurrent()
                assertTrue(firstFixture.approvalAsked.isCompleted)

                sendCancel(socket, ws, "srq-reused-pending", "s1", method = "device.exec")
                runCurrent()
                assertTrue(firstFixture.drainFrames().isEmpty())

                firstFixture.approvalDecision.complete(true)
                runCurrent()
                val firstGrant =
                    firstFixture
                        .drainFrames()
                        .single { it.optString("id") == "srq-reused-pending" }
                        .getJSONObject("result")
                        .getString("grant")

                // Simulate a bridge replacement reusing the same srq-* ID across device.exec -> device.authorize.
                firstFixture.sendDeviceExec("srq-reused-grant", firstGrant)
                runCurrent()
                assertTrue(firstFixture.execStarted.isCompleted)
                installBridge(socket, secondFixture.bridge)
                firstFixture.bridge.close()

                secondFixture.approvalDecision.complete(true)
                secondFixture.sendDeviceAuthorize("srq-reused-grant")
                runCurrent()
                val secondGrant =
                    secondFixture
                        .drainFrames()
                        .single { it.optString("id") == "srq-reused-grant" }
                        .getJSONObject("result")
                        .getString("grant")

                sendCancel(socket, ws, "srq-reused-grant", "s1", method = "device.exec")
                sendCancel(socket, ws, "srq-reused-grant", "s1", method = "device.cancel")
                sendCancel(socket, ws, "srq-reused-grant", "s1", method = "device.release")
                runCurrent()

                secondFixture.execWait.complete(Unit)
                secondFixture.sendDeviceExec("srq-exec-second-grant", secondGrant)
                runCurrent()
                assertTrue(secondFixture.execEntered.get())
                val execReply = secondFixture.drainFrames().single { it.optString("id") == "srq-exec-second-grant" }
                assertEquals("ok", execReply.getJSONObject("result").getString("output"))
                assertEquals(0, execReply.getJSONObject("result").getInt("exit_code"))
            } finally {
                socket.close()
                firstFixture.bridge.close()
                secondFixture.bridge.close()
            }
        }

    @Test
    fun requestCancelWithStaleDeviceAuthorizeDoesNotCancelPendingDeviceExec() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val deviceFixture = BridgeFixture(backgroundScope, dispatcher)
            val (socket, ws) = openReadySocket()
            try {
                installBridge(socket, deviceFixture.bridge)
                deviceFixture.approvalDecision.complete(true)
                deviceFixture.sendDeviceAuthorize("srq-auth-setup")
                runCurrent()
                val grant =
                    deviceFixture
                        .drainFrames()
                        .single { it.optString("id") == "srq-auth-setup" }
                        .getJSONObject("result")
                        .getString("grant")

                deviceFixture.sendDeviceExec("srq-reused-exec", grant)
                runCurrent()
                assertTrue(deviceFixture.execStarted.isCompleted)

                sendCancel(socket, ws, "srq-reused-exec", "s1", method = "device.authorize")
                runCurrent()
                assertTrue(deviceFixture.drainFrames().isEmpty())

                deviceFixture.execWait.complete(Unit)
                runCurrent()
                val execReply = deviceFixture.drainFrames().single { it.optString("id") == "srq-reused-exec" }
                assertEquals("ok", execReply.getJSONObject("result").getString("output"))
                assertEquals(0, execReply.getJSONObject("result").getInt("exit_code"))
            } finally {
                socket.close()
                deviceFixture.bridge.close()
            }
        }
}
