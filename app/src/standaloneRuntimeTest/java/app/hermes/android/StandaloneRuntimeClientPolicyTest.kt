package app.hermes.android

import app.hermes.android.runtime.contract.RuntimeIpcGrant
import app.hermes.android.runtime.contract.RuntimeOperation
import app.hermes.android.runtime.contract.RuntimeRevokeResponse
import app.hermes.android.runtime.contract.RuntimeStopResponse
import app.hermes.android.runtime.contract.RuntimeTicketResponse
import app.hermes.android.runtime.contract.StandaloneRuntimeProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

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
}
