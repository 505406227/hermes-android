package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupMessageDeliveryTest {
    private val draft = HostedGroupIntent.prepare("room", "hello", emptyList())
    private val ready =
        draft.copy(
            payload = JSONObject().put("text", draft.text).put("thread_id", draft.threadId).toString(),
        )

    private suspend fun send(
        gateway: AuthoritySocketFixture,
        attempt: GroupSendAttempt,
        before: () -> Unit = {},
    ): Throwable? {
        val chat = gateway.attach()
        val groups = gateway.socket.acquire(false, workspace = NativeWorkspaceAccess.Groups)
        return try {
            runCatching {
                attempt.send(ready) { method, params ->
                    assertEquals("groups.send", method)
                    groups.sendGroupMessage(params, before, attempt::written)
                }
            }.exceptionOrNull()
        } finally {
            groups.close()
            chat.close()
        }
    }

    @Test fun capabilityReadAndWriteGuardFailuresDoNotSubmitTheMessage() =
        runBlocking {
            val attempt = GroupSendAttempt()
            val problem =
                runCatching {
                    groupCapabilities { method, _ ->
                        assertEquals("groups.capabilities", method)
                        throw ApiException("sensitive", maybeAccepted = true)
                    }
                }.exceptionOrNull() as ApiException
            val notice = attempt.notice(problem, emptyList())
            assertTrue(notice.contains("未发送"))
            assertFalse(notice.contains("sensitive"))
            val fixture = AuthoritySocketFixture()
            assertTrue(send(fixture, attempt) { error("权限变化") } is IllegalStateException)
            assertFalse("groups.send" in fixture.methods)
            assertEquals(GroupMessageDelivery.NotSent, attempt.delivery)
        }

    @Test fun refusedFrameAndDroppedReceiptHaveDifferentDurableOutcomes() =
        runBlocking {
            val unsent = GroupSendAttempt()
            val before = AuthoritySocketFixture().apply { failBeforeWrite = "groups.send" }
            assertTrue(send(before, unsent) is ApiException)
            assertEquals(GroupMessageDelivery.NotSent, unsent.delivery)
            assertEquals(0, before.methods.count { it == "groups.send" })
            val unknown = GroupSendAttempt()
            val after = AuthoritySocketFixture().apply { dropReply = "groups.send" }
            val problem = send(after, unknown) as ApiException
            assertEquals(1, after.methods.count { it == "groups.send" })
            assertEquals(GroupMessageDelivery.Unconfirmed, unknown.delivery)
            assertTrue(unknown.notice(problem, emptyList()).contains("待确认"))
            assertEquals(unknown.delivery, HostedGroupIntent.read(JSONObject(ready.saved())).delivery)
            assertEquals(unsent.delivery, HostedGroupIntent.read(JSONObject(draft.saved())).delivery)
        }

    @Test fun onlyAnExplicitSameProfileRefusalCanUndoThisAttempt() =
        runBlocking {
            fun fixture(
                value: Any,
                profile: String = "default",
            ) = AuthoritySocketFixture().apply {
                errorFor = { method ->
                    if (method == "groups.send") {
                        val data = JSONObject().put("admitted", value).put("profile", profile)
                        JSONObject().put("code", 4123).put("message", "sensitive").put("data", data)
                    } else {
                        null
                    }
                }
            }
            val rejected = GroupSendAttempt()
            val cause = send(fixture(false), rejected) as NativeGatewayRpcException
            assertTrue(rejected.notice(cause, emptyList()).contains("未受理"))
            assertEquals(GroupMessageDelivery.NotSent, rejected.delivery)
            for (wire in listOf(fixture("false"), fixture(true), fixture(false, "other"))) {
                val attempt = GroupSendAttempt()
                assertTrue(send(wire, attempt) is NativeGatewayRpcException)
                assertEquals(GroupMessageDelivery.Unconfirmed, attempt.delivery)
            }
            val retry = GroupSendAttempt(ready)
            assertTrue(send(fixture(false), retry) is NativeGatewayRpcException)
            assertEquals(GroupMessageDelivery.Unconfirmed, retry.delivery)
        }

    @Test fun matchingReceiptSurvivesLocalCleanupFailureButMalformedSuccessDoesNot() =
        runBlocking {
            val accepted = GroupSendAttempt()
            val wire =
                AuthoritySocketFixture { _, _ ->
                    val event =
                        JSONObject()
                            .put("room_id", ready.roomId)
                            .put("event_id", groupServerEventId(ready.id))
                    JSONObject().put("accepted", true).put("client_event_id", ready.id).put("event", event)
                }
            assertEquals(null, send(wire, accepted))
            assertEquals(GroupMessageDelivery.Accepted, accepted.delivery)
            assertTrue(accepted.notice(IllegalStateException(), emptyList()).contains("已送达"))
            val unknown = GroupSendAttempt()
            assertTrue(send(AuthoritySocketFixture(), unknown) is IllegalArgumentException)
            assertEquals(GroupMessageDelivery.Unconfirmed, unknown.delivery)
        }
}
