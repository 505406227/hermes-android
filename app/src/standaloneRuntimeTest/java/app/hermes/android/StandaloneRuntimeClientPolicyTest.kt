package app.hermes.android

import android.os.RemoteException
import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeOperation
import app.hermes.android.runtime.contract.RuntimeRevokeResponse
import app.hermes.android.runtime.contract.RuntimeStopResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class StandaloneRuntimeClientPolicyTest {
    private val now = 1_700_000_000_000L

    private fun grant(
        id: String = "grant-1",
        ops: Collection<RuntimeOperation> =
            listOf(
                RuntimeOperation.PING,
                RuntimeOperation.ISSUE_TICKET,
                RuntimeOperation.REVOKE_GRANT,
                RuntimeOperation.STOP,
            ),
        generation: Long = 1L,
    ): RuntimeIpcGrant =
        RuntimeIpcGrant.create(
            grantId = id,
            userId = "user-1",
            deviceId = "device-1",
            botScope = "bot-1",
            allowedOps = ops,
            expiresAtEpochMs = now + 60_000L,
            revocationGeneration = generation,
        )

    private class FakeChannel(
        private val responder: (Int, RuntimeIpcGrant, String?, Boolean) -> String,
    ) : RuntimeRpcChannel {
        var unbindCount = 0
        var callCount = 0

        override fun transact(
            code: Int,
            grant: RuntimeIpcGrant,
            expectedUserId: String,
            expectedDeviceId: String,
            expectedBotScope: String,
            targetGrantId: String?,
            bumpGeneration: Boolean,
        ): String {
            callCount += 1
            return responder(code, grant, targetGrantId, bumpGeneration)
        }

        override fun unbind() {
            unbindCount += 1
        }
    }

    @Test
    fun stopUnbindsDropsLeasesAndNeverAutoResumes() {
        val controller = StandaloneRuntimeSessionController()
        val channel =
            FakeChannel { code, g, _, _ ->
                when (code) {
                    StandaloneRuntimeProtocol.TX_ISSUE_TICKET ->
                        RuntimeTicketResponse(
                            ticketId = "ticket-1",
                            grantId = g.grantId,
                            generation = g.revocationGeneration,
                            expiresAtEpochMs = g.expiresAtEpochMs,
                            serviceUid = 200,
                            callingUid = 100,
                        ).toJsonString()
                    StandaloneRuntimeProtocol.TX_STOP ->
                        RuntimeStopResponse(true, 1, 1L, 200, 100).toJsonString()
                    else -> error("Unexpected code: $code")
                }
            }
        val token = controller.beginConnect()
        assertTrue(controller.onConnected(token, channel))

        val g = grant()
        controller.issueTicket(g, "user-1", "device-1", "bot-1")
        assertEquals(1, controller.activeLeaseCount())

        val stopResult = controller.stop(g, "user-1", "device-1", "bot-1")
        assertTrue(stopResult.stopped)
        assertEquals(RuntimeConnectionState.STOPPED, controller.state())
        assertEquals(0, controller.activeLeaseCount())
        assertEquals(1, channel.unbindCount)

        val callsBefore = channel.callCount
        try {
            controller.issueTicket(g, "user-1", "device-1", "bot-1")
            fail("Expected IllegalStateException after stop")
        } catch (_: IllegalStateException) {
            // Expected fail-closed rejection without auto-resume.
        }
        assertEquals(callsBefore, channel.callCount)
    }

    @Test
    fun revokeDropsMatchingLocalLeasesAndPropagatesSecurityException() {
        val controller = StandaloneRuntimeSessionController()
        var rejectNextWithSecurity = false
        val channel =
            FakeChannel { code, g, targetGrantId, bump ->
                if (rejectNextWithSecurity) throw SecurityException("denied_by_runtime")
                when (code) {
                    StandaloneRuntimeProtocol.TX_ISSUE_TICKET ->
                        RuntimeTicketResponse(
                            ticketId = "t-${g.grantId}",
                            grantId = g.grantId,
                            generation = g.revocationGeneration,
                            expiresAtEpochMs = g.expiresAtEpochMs,
                            serviceUid = 2,
                            callingUid = 1,
                        ).toJsonString()
                    StandaloneRuntimeProtocol.TX_REVOKE_GRANT ->
                        RuntimeRevokeResponse(targetGrantId.orEmpty(), if (bump) 2L else 1L, 1).toJsonString()
                    else -> error("Unexpected code: $code")
                }
            }
        val token = controller.beginConnect()
        assertTrue(controller.onConnected(token, channel))

        val g1 = grant(id = "grant-1", generation = 1L)
        val g2 = grant(id = "grant-2", generation = 2L)
        controller.issueTicket(g1, "user-1", "device-1", "bot-1")
        controller.issueTicket(g2, "user-1", "device-1", "bot-1")
        assertEquals(2, controller.activeLeaseCount())

        controller.revokeGrant(g2, "user-1", "device-1", "bot-1", targetGrantId = "grant-1", bumpGeneration = false)
        assertEquals(1, controller.activeLeaseCount())

        rejectNextWithSecurity = true
        try {
            controller.issueTicket(g1, "user-1", "device-1", "bot-1")
            fail("Expected SecurityException to propagate")
        } catch (expected: SecurityException) {
            assertEquals("denied_by_runtime", expected.message)
        }
    }

    @Test
    fun connectionLossAndStaleConnectionSynchronouslyUnbindWithoutAutoResume() {
        val controller = StandaloneRuntimeSessionController()
        val channel = FakeChannel { _, _, _, _ -> error("Should never be called after loss") }
        val token = controller.beginConnect()
        assertTrue(controller.onConnected(token, channel))
        assertTrue(controller.onConnectionLost(token))
        assertEquals(RuntimeConnectionState.STOPPED, controller.state())
        assertEquals(1, channel.unbindCount)

        val stale = FakeChannel { _, _, _, _ -> error("Stale channel must be unbound immediately") }
        assertFalse(controller.onConnected(token, stale))
        assertEquals(1, stale.unbindCount)

        try {
            controller.ping(grant(), "user-1", "device-1", "bot-1")
            fail("Expected IllegalStateException after connection loss")
        } catch (_: IllegalStateException) {
            // Expected fail-closed behavior.
        }
    }

    @Test
    fun stopWithSecurityExceptionPreservesConnectedStateAndPropagatesVerbatim() {
        val controller = StandaloneRuntimeSessionController()
        val channel =
            FakeChannel { code, g, _, _ ->
                when (code) {
                    StandaloneRuntimeProtocol.TX_ISSUE_TICKET ->
                        RuntimeTicketResponse("t-1", g.grantId, g.revocationGeneration, g.expiresAtEpochMs, 2, 1)
                            .toJsonString()
                    StandaloneRuntimeProtocol.TX_STOP -> throw SecurityException("stop_denied")
                    else -> error("Unexpected code: $code")
                }
            }
        val token = controller.beginConnect()
        assertTrue(controller.onConnected(token, channel))

        val g = grant()
        controller.issueTicket(g, "user-1", "device-1", "bot-1")
        assertEquals(1, controller.activeLeaseCount())

        try {
            controller.stop(g, "user-1", "device-1", "bot-1")
            fail("Expected SecurityException on unauthorized stop")
        } catch (expected: SecurityException) {
            assertEquals("stop_denied", expected.message)
        }
        assertEquals(RuntimeConnectionState.CONNECTED, controller.state())
        assertEquals(1, controller.activeLeaseCount())
        assertEquals(0, channel.unbindCount)
    }

    @Test
    fun stopWithCorruptJsonOrRemoteExceptionStopsClearsLeasesAndUnbinds() {
        for (mode in listOf("corrupt", "remote")) {
            val controller = StandaloneRuntimeSessionController()
            val channel =
                FakeChannel { code, g, _, _ ->
                    when (code) {
                        StandaloneRuntimeProtocol.TX_ISSUE_TICKET ->
                            RuntimeTicketResponse("t-1", g.grantId, g.revocationGeneration, g.expiresAtEpochMs, 2, 1)
                                .toJsonString()
                        StandaloneRuntimeProtocol.TX_STOP ->
                            if (mode == "corrupt") "{not-valid-json" else throw RemoteException("dead")
                        else -> error("Unexpected code: $code")
                    }
                }
            val token = controller.beginConnect()
            assertTrue(controller.onConnected(token, channel))
            val g = grant()
            controller.issueTicket(g, "user-1", "device-1", "bot-1")
            assertEquals(1, controller.activeLeaseCount())

            try {
                controller.stop(g, "user-1", "device-1", "bot-1")
                fail("Expected exception for mode=$mode")
            } catch (_: Exception) {
                // Expected fail-closed shutdown.
            }
            assertEquals(RuntimeConnectionState.STOPPED, controller.state())
            assertEquals(0, controller.activeLeaseCount())
            assertEquals(1, channel.unbindCount)
        }
    }

    @Test
    fun invokeChannelFailureOnRemoteOrIllegalStateStopsClearsLeasesAndUnbinds() {
        for (mode in listOf("remote", "illegal_state")) {
            val controller = StandaloneRuntimeSessionController()
            var failNext = false
            val channel =
                FakeChannel { code, g, _, _ ->
                    if (failNext) {
                        if (mode == "remote") {
                            throw RemoteException("binder_dead")
                        } else {
                            throw IllegalStateException("unhandled_tx")
                        }
                    }
                    when (code) {
                        StandaloneRuntimeProtocol.TX_ISSUE_TICKET ->
                            RuntimeTicketResponse("t-1", g.grantId, g.revocationGeneration, g.expiresAtEpochMs, 2, 1)
                                .toJsonString()
                        else -> error("Unexpected code: $code")
                    }
                }
            val token = controller.beginConnect()
            assertTrue(controller.onConnected(token, channel))
            val g = grant()
            controller.issueTicket(g, "user-1", "device-1", "bot-1")
            assertEquals(1, controller.activeLeaseCount())

            failNext = true
            try {
                controller.ping(g, "user-1", "device-1", "bot-1")
                fail("Expected failure for mode=$mode")
            } catch (_: RemoteException) {
                assertEquals("remote", mode)
            } catch (_: IllegalStateException) {
                assertEquals("illegal_state", mode)
            }
            assertEquals(RuntimeConnectionState.STOPPED, controller.state())
            assertEquals(0, controller.activeLeaseCount())
            assertEquals(1, channel.unbindCount)
        }
    }

    @Test
    fun revokeWithBumpGenerationDropsOlderLeasesAndKeepsNewerOnes() {
        val controller = StandaloneRuntimeSessionController()
        val channel =
            FakeChannel { code, g, targetGrantId, bump ->
                when (code) {
                    StandaloneRuntimeProtocol.TX_ISSUE_TICKET ->
                        RuntimeTicketResponse(
                            ticketId = "t-${g.grantId}",
                            grantId = g.grantId,
                            generation = g.revocationGeneration,
                            expiresAtEpochMs = g.expiresAtEpochMs,
                            serviceUid = 2,
                            callingUid = 1,
                        ).toJsonString()
                    StandaloneRuntimeProtocol.TX_REVOKE_GRANT ->
                        RuntimeRevokeResponse(
                            revokedGrantId = targetGrantId.orEmpty(),
                            minGeneration = if (bump) 2L else 1L,
                            droppedTickets = 1,
                        ).toJsonString()
                    else -> error("Unexpected code: $code")
                }
            }
        val token = controller.beginConnect()
        assertTrue(controller.onConnected(token, channel))

        val gOld = grant(id = "grant-old", generation = 1L)
        val gNew = grant(id = "grant-new", generation = 2L)
        controller.issueTicket(gOld, "user-1", "device-1", "bot-1")
        controller.issueTicket(gNew, "user-1", "device-1", "bot-1")
        assertEquals(2, controller.activeLeaseCount())

        val result =
            controller.revokeGrant(
                grant = gNew,
                expectedUserId = "user-1",
                expectedDeviceId = "device-1",
                expectedBotScope = "bot-1",
                targetGrantId = "",
                bumpGeneration = true,
            )
        assertEquals(2L, result.minGeneration)
        assertEquals(1, controller.activeLeaseCount())
    }

    @Test
    fun inFlightIssueTicketCompletingAfterRevokeCannotReinsertRevokedLease() {
        val controller = StandaloneRuntimeSessionController()
        val issueEntered = CountDownLatch(1)
        val releaseIssue = CountDownLatch(1)
        val channel =
            FakeChannel { code, g, targetGrantId, bump ->
                when (code) {
                    StandaloneRuntimeProtocol.TX_ISSUE_TICKET -> {
                        issueEntered.countDown()
                        assertTrue(releaseIssue.await(5, TimeUnit.SECONDS))
                        RuntimeTicketResponse(
                            ticketId = "t-inflight",
                            grantId = g.grantId,
                            generation = g.revocationGeneration,
                            expiresAtEpochMs = g.expiresAtEpochMs,
                            serviceUid = 2,
                            callingUid = 1,
                        ).toJsonString()
                    }
                    StandaloneRuntimeProtocol.TX_REVOKE_GRANT ->
                        RuntimeRevokeResponse(
                            revokedGrantId = targetGrantId.orEmpty(),
                            minGeneration = if (bump) 2L else 1L,
                            droppedTickets = 0,
                        ).toJsonString()
                    else -> error("Unexpected code: $code")
                }
            }
        val token = controller.beginConnect()
        assertTrue(controller.onConnected(token, channel))

        val g = grant(id = "grant-race", generation = 1L)
        val failureRef = AtomicReference<Throwable?>()
        val issuer =
            Thread {
                try {
                    controller.issueTicket(g, "user-1", "device-1", "bot-1")
                } catch (failure: Throwable) {
                    failureRef.set(failure)
                }
            }
        issuer.start()
        assertTrue(issueEntered.await(5, TimeUnit.SECONDS))

        controller.revokeGrant(
            grant = g,
            expectedUserId = "user-1",
            expectedDeviceId = "device-1",
            expectedBotScope = "bot-1",
            targetGrantId = "grant-race",
            bumpGeneration = false,
        )
        releaseIssue.countDown()
        issuer.join(5_000L)
        assertFalse(issuer.isAlive)
        assertNull(failureRef.get())
        assertEquals(0, controller.activeLeaseCount())
    }

    @Test
    fun onBindRejectedAndCloseResetStateAndRejectStaleConnections() {
        val controller = StandaloneRuntimeSessionController()
        val token1 = controller.beginConnect()
        assertEquals(RuntimeConnectionState.CONNECTING, controller.state())
        assertNull(controller.onBindRejected(token1))
        assertEquals(RuntimeConnectionState.DISCONNECTED, controller.state())

        val token2 = controller.beginConnect()
        val channel2 =
            FakeChannel { code, g, _, _ ->
                when (code) {
                    StandaloneRuntimeProtocol.TX_ISSUE_TICKET ->
                        RuntimeTicketResponse("t-2", g.grantId, g.revocationGeneration, g.expiresAtEpochMs, 2, 1)
                            .toJsonString()
                    else -> error("Unexpected code: $code")
                }
            }
        assertTrue(controller.onConnected(token2, channel2))
        assertNull(controller.onBindRejected(token1))
        assertEquals(RuntimeConnectionState.CONNECTED, controller.state())

        controller.issueTicket(grant(), "user-1", "device-1", "bot-1")
        assertEquals(1, controller.activeLeaseCount())
        controller.close()
        assertEquals(RuntimeConnectionState.DISCONNECTED, controller.state())
        assertEquals(0, controller.activeLeaseCount())
        assertEquals(1, channel2.unbindCount)
        assertFalse(controller.onConnected(token2, channel2))
        assertEquals(2, channel2.unbindCount)

        // onBindRejected preserves STOPPED state after loss.
        val token3 = controller.beginConnect()
        val channel3 = FakeChannel { _, _, _, _ -> error("Should not transact") }
        assertTrue(controller.onConnected(token3, channel3))
        assertTrue(controller.onConnectionLost(token3))
        assertEquals(RuntimeConnectionState.STOPPED, controller.state())
        assertNull(controller.onBindRejected(token3))
        assertEquals(RuntimeConnectionState.STOPPED, controller.state())
        controller.close()
        assertEquals(RuntimeConnectionState.STOPPED, controller.state())
        assertSame(RuntimeConnectionState.STOPPED, controller.state())
    }
}
