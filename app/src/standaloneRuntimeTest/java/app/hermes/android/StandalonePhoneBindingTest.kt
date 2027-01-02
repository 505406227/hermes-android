package app.hermes.android

import app.hermes.android.runtime.contract.RuntimeGatewayStartResponse
import app.hermes.android.runtime.contract.RuntimeGatewayStatsResponse
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeOperation
import app.hermes.android.runtime.contract.RuntimeStopResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class StandalonePhoneBindingTest {
    private val now = 1_700_000_000_000L
    private val home = "0123456789abcdef0123456789abcdef"

    private fun testGrant(
        id: String = "grant-binding",
        generation: Long = 1L,
    ): RuntimeIpcGrant =
        RuntimeIpcGrant.create(
            grantId = id,
            userId = "user-1",
            deviceId = "device-1",
            botScope = "bot-1",
            allowedOps =
                listOf(
                    RuntimeOperation.GATEWAY_STATS,
                    RuntimeOperation.ISSUE_TICKET,
                    RuntimeOperation.PING,
                    RuntimeOperation.START_GATEWAY,
                    RuntimeOperation.STOP,
                ),
            expiresAtEpochMs = now + 60_000L,
            revocationGeneration = generation,
        )

    private class FakeRuntimeBridge(
        private val home: String,
    ) : StandaloneRuntimeBridge {
        var currentState: RuntimeConnectionState = RuntimeConnectionState.CONNECTED
        val lastSocketFlag = AtomicReference<Boolean?>(null)
        val issuedCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        var rejectNextWithSecurity = false
        override var onLost: (() -> Unit)? = null

        override fun state(): RuntimeConnectionState = currentState

        override fun issueTicket(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            socket: Boolean,
        ): RuntimeTicketResponse {
            if (rejectNextWithSecurity) {
                throw SecurityException("grant_revoked")
            }
            if (currentState != RuntimeConnectionState.CONNECTED) {
                throw IllegalStateException("stopped")
            }
            lastSocketFlag.set(socket)
            val seq = issuedCount.incrementAndGet()
            val token = (if (socket) "b" else "a").repeat(63) + (seq % 10)
            return RuntimeTicketResponse(
                ticketId = token,
                grantId = grant.grantId,
                generation = grant.revocationGeneration,
                expiresAtEpochMs = grant.expiresAtEpochMs,
                serviceUid = 10_201,
                callingUid = 10_200,
                socket = socket,
            )
        }

        override fun startGateway(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
        ): RuntimeGatewayStartResponse = RuntimeGatewayStartResponse(12345, home, 10_201, true, 0)

        override fun gatewayStats(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
        ): RuntimeGatewayStatsResponse = RuntimeGatewayStatsResponse(true, 0, 0, 0, 0, false, 1L)

        override fun stop(
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
        ): RuntimeStopResponse {
            stopCount.incrementAndGet()
            currentState = RuntimeConnectionState.STOPPED
            onLost?.invoke()
            return RuntimeStopResponse(true, 0, 2L, 10_201, 10_200)
        }

        override fun close() {
            closeCount.incrementAndGet()
            if (currentState != RuntimeConnectionState.STOPPED) {
                currentState = RuntimeConnectionState.DISCONNECTED
            }
        }

        fun simulateLoss() {
            currentState = RuntimeConnectionState.STOPPED
            onLost?.invoke()
        }
    }

    @Test
    fun worksInsidePhoneAccessMapsHttpAndSocketTicketsAndPropagatesLoss() =
        runBlocking {
            val receivedHeader = AtomicReference<String?>(null)
            ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
                val thread =
                    Thread {
                        server.accept().use { client ->
                            val reader =
                                BufferedReader(
                                    InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII),
                                )
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.lowercase().startsWith("x-hermes-gateway-ticket:")) {
                                    receivedHeader.set(line.substringAfter(':').trim())
                                }
                            }
                            val body = """{"profiles":[{"name":"default"}]}"""
                            val response =
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Type: application/json\r\n" +
                                    "Content-Length: ${body.length}\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    body
                            client.getOutputStream().write(response.toByteArray(StandardCharsets.UTF_8))
                            client.getOutputStream().flush()
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }

                val bridge = FakeRuntimeBridge(home)
                val binding =
                    StandalonePhoneBinding(
                        bridge = bridge,
                        grantProvider = { testGrant() },
                        expectedUserId = "user-1",
                        expectedDeviceId = "device-1",
                        expectedBotScope = "bot-1",
                    )
                val lostCalled = AtomicBoolean(false)
                binding.onLost = { lostCalled.set(true) }

                val access = PhoneAccess(home, server.localPort, binding)
                assertTrue(access.binding.alive)
                assertNotNull(access.identity)

                val httpReq = Request.Builder().url(requireNotNull(phoneOrigin.resolve("/api/profiles"))).build()
                access.client.newCall(httpReq).execute().use { resp ->
                    assertEquals(200, resp.code)
                }
                thread.join(3_000L)
                assertEquals(false, bridge.lastSocketFlag.get())
                assertEquals("a".repeat(63) + "1", receivedHeader.get())

                val wsReq = access.socket(requireNotNull(phoneOrigin.resolve("/api/ws")))
                assertEquals(true, bridge.lastSocketFlag.get())
                val protocolHeader = wsReq.header(WS_PROTOCOL_HEADER).orEmpty()
                assertTrue(protocolHeader.contains("hermes-gateway-ticket." + "b".repeat(63) + "2"))

                val relay = binding.sampleRelay("gen-1", "subject-1", null)
                assertEquals("gen-1", relay.getString("generation"))
                assertEquals(0, relay.getJSONArray("events").length())

                bridge.simulateLoss()
                assertTrue(lostCalled.get())
                assertFalse(binding.alive)

                try {
                    binding.grant(false)
                    fail("Expected GatewayIssue after runtime loss")
                } catch (expected: GatewayIssue) {
                    assertEquals("closed", expected.reason)
                }
                access.release()
                assertEquals(1, bridge.closeCount.get())
            }
        }

    @Test
    fun cancelStartupStopsPropagatesSecurityExceptionAndCloseRefusesFurtherCalls() =
        runBlocking {
            val bridge = FakeRuntimeBridge(home)
            val binding =
                StandalonePhoneBinding(
                    bridge = bridge,
                    grantProvider = { testGrant() },
                    expectedUserId = "user-1",
                    expectedDeviceId = "device-1",
                    expectedBotScope = "bot-1",
                )
            val lostCount = AtomicInteger(0)
            binding.onLost = { lostCount.incrementAndGet() }

            bridge.rejectNextWithSecurity = true
            try {
                binding.grant(false)
                fail("Expected SecurityException to propagate verbatim")
            } catch (expected: SecurityException) {
                assertEquals("grant_revoked", expected.message)
            }
            bridge.rejectNextWithSecurity = false

            binding.cancelStartup()
            assertEquals(1, bridge.stopCount.get())
            assertEquals(1, lostCount.get())
            assertFalse(binding.alive)

            try {
                binding.grant(false)
                fail("Expected GatewayIssue after cancelStartup/stop")
            } catch (expected: GatewayIssue) {
                assertEquals("closed", expected.reason)
            }
            try {
                binding.sampleRelay("gen", "subj", null)
                fail("Expected GatewayIssue from sampleRelay after stop")
            } catch (expected: GatewayIssue) {
                assertEquals("closed", expected.reason)
            }
            try {
                binding.cancelStartup()
                fail("Expected GatewayIssue on second cancelStartup after stop")
            } catch (expected: GatewayIssue) {
                assertEquals("closed", expected.reason)
            }

            binding.close()
            binding.close()
            assertEquals(1, bridge.closeCount.get())
            assertEquals("https://on-device.hermes.invalid/".toHttpUrl(), phoneOrigin)
        }
}
