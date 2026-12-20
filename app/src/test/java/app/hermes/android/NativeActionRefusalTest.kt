package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeActionRefusalTest {
    private fun steer() = JSONObject().put("session_id", "a").put("text", "插话").put("execution_generation", 4)

    private suspend fun rejected(
        reason: String?,
        code: Int = 4001,
        method: String = "session.steer",
        params: JSONObject = steer(),
    ): NativeGatewayRpcException {
        val fixture = AuthoritySocketFixture()
        val socket = fixture.attach()
        fixture.errorFor = { name ->
            if (name == method) {
                JSONObject()
                    .put("code", code)
                    .put("message", "sensitive text")
                    .put("data", JSONObject().put("reason", reason).put("detail", "secret"))
            } else {
                null
            }
        }
        return try {
            val error = runCatching { socket.call(method, params) }.exceptionOrNull()
            assertEquals(1, fixture.methods.count { it == method })
            assertTrue(error is NativeGatewayRpcException)
            error as NativeGatewayRpcException
        } finally {
            socket.close()
        }
    }

    @Test fun onlyKnownWireRefusalsRestoreTheSteer() =
        runBlocking {
            for (reason in listOf(
                "unsupported_control",
                "steer_unavailable",
                "execution_not_ready",
                "invalid_params",
                "method_not_found",
            )) {
                val error = rejected(reason)
                assertEquals(reason, error.reason)
                assertEquals(SteerDelivery.Rejected, error.steerResult())
            }
            assertEquals(SteerDelivery.Rejected, rejected(null, -32601).steerResult())
            val other = rejected("log data should not escape")
            assertEquals("", other.reason)
            assertEquals(SteerDelivery.Unknown, other.steerResult())
            val refused = JSONObject().put("status", "rejected")
            assertEquals(SteerDelivery.Unknown, refused.steerDelivery("a", 4, "插话"))
            assertEquals(
                SteerDelivery.Rejected,
                refused.put("delivered", false).steerDelivery("a", 4, "插话"),
            )
            assertEquals(SteerDelivery.Rejected, refused.put("ok", false).steerDelivery("a", 4, "插话"))
            val queued = JSONObject().put("status", "queued").put("execution_generation", 4)
            assertEquals(SteerDelivery.Accepted, queued.steerDelivery("a", 4, "插话"))
            assertEquals(SteerDelivery.Unknown, queued.put("ok", false).steerDelivery("a", 4, "插话"))
        }

    @Test fun knownReasonsRemainSpecificToEachNativeAction() =
        runBlocking {
            val command =
                rejected(
                    "command_unavailable",
                    method = "session.control",
                    params = JSONObject().put("session_id", "a").put("action", "goal.pause"),
                )
            assertTrue(command.definitelyDeclined(NativeWrite.Goal))
            assertFalse(command.definitelyDeclined(NativeWrite.Replacement))
            val transfer =
                rejected(
                    "steer_unavailable",
                    method = "prompt.steer_queued",
                    params = JSONObject().put("session_id", "a").put("admission_id", "queued"),
                )
            assertTrue(transfer.definitelyDeclined(NativeWrite.QueueSteer))
            assertFalse(transfer.definitelyDeclined(NativeWrite.QueueEdit))
            val submit =
                JSONObject()
                    .put(
                        "session_id",
                        "a",
                    ).put("submission_id", "input")
                    .put("text", "新消息")
            val permission = rejected("permission_denied", 4003, "prompt.submit", submit)
            assertFalse(permission.definitelyDeclined(NativeWrite.Replacement))
            assertTrue(permission.definitelyDeclined(NativeWrite.GoalPrompt))
            assertTrue(
                rejected(
                    "invalid_params",
                    4001,
                    "prompt.submit",
                    submit,
                ).definitelyDeclined(NativeWrite.Replacement),
            )
            assertFalse(rejected("storage_unavailable").definitelyDeclined(NativeWrite.Replacement))
        }

    @Test fun onlyFailedWritesCanReleaseAnAttemptedRecord() =
        runBlocking {
            for (drop in listOf(false, true)) {
                val fixture = AuthoritySocketFixture()
                val socket = fixture.attach()
                if (drop) {
                    fixture.dropReply = "session.steer"
                } else {
                    fixture.failBeforeWrite =
                        "session.steer"
                }
                var attempts = 0
                val failure =
                    runCatching {
                        socket.call("session.steer", steer()) { attempts++ }
                    }.exceptionOrNull() as ApiException
                assertEquals(1, attempts)
                assertEquals(drop, failure.maybeAccepted)
                assertEquals(!drop, failure.definitelyDeclined(NativeWrite.Replacement))
                assertEquals(
                    if (drop) SteerDelivery.Unknown else SteerDelivery.Rejected,
                    failure.steerResult(),
                )
                assertEquals(if (drop) 1 else 0, fixture.methods.count { it == "session.steer" })
            }
        }

    @Test fun unauthorizedSubscriptionNeverRunsTheWriteCheckpoint() =
        runBlocking {
            val fixture = AuthoritySocketFixture()
            val socket = fixture.attach(receivePrompts = false, control = false)
            try {
                var attempts = 0
                assertTrue(
                    runCatching {
                        socket.call("session.steer", steer()) { attempts++ }
                    }.isFailure,
                )
                assertEquals(0, attempts)
                assertFalse("session.steer" in fixture.methods)
            } finally {
                socket.close()
            }
        }
}
