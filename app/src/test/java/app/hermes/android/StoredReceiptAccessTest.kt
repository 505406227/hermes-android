package app.hermes.android

import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class StoredReceiptAccessTest {
    private val lease = NativeWorkspaceAccess.StoredReceipt("alpha", "session-a", "job-a")

    private fun params() = JSONObject().put("session_id", "session-a").put("admission_id", "job-a").put("include_result", true)

    @Test
    fun constrainedToOneResultAndNoImplicitSubscription() {
        assertTrue(lease.allows("prompt.receipt", params()))
        for (method in listOf(
            "session.resume",
            "session.create",
            "session.events.since",
            "prompt.submit",
            "inbox.read",
            "approval.respond",
        )) {
            assertFalse(lease.allows(method, params()))
        }
        assertFalse(lease.allows("prompt.receipt", params().put("session_id", "session-b")))
        assertFalse(lease.allows("prompt.receipt", params().put("admission_id", "job-b")))
        assertFalse(lease.allows("prompt.receipt", params().put("profile", "beta")))
        assertFalse(lease.allows("prompt.receipt", params().put("include_result", 1)))
        assertFalse(NativeWorkspaceAccess.StoredReceipt("all", "session-a", "job-a").allows("prompt.receipt", params()))
        assertFalse(NativeWorkspaceAccess.RequestLookup("alpha", "session-a").allows("prompt.receipt", params()))
    }

    @Test(timeout = 15_000L)
    fun actualSocketRequestsOnlyReceiptAfterNegotiation() =
        runBlocking {
            withDashboardTestApi { server, api ->
                val calls = CopyOnWriteArrayList<JSONObject>()
                val peer =
                    object : WebSocketListener() {
                        override fun onOpen(
                            webSocket: WebSocket,
                            response: Response,
                        ) {
                            webSocket.send(
                                """{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{"session_authority":true}}}""",
                            )
                        }

                        override fun onMessage(
                            webSocket: WebSocket,
                            text: String,
                        ) {
                            val request = JSONObject(text)
                            calls.add(request)
                            val result = JSONObject().put("admission_id", "job-a")
                            webSocket.send(
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", request.get("id"))
                                    .put("result", result)
                                    .toString(),
                            )
                        }

                        override fun onClosing(
                            webSocket: WebSocket,
                            code: Int,
                            reason: String,
                        ) {
                            webSocket.close(code, null)
                        }
                    }
                server.enqueue(MockResponse().setBody("""{"ticket":"fixture","ttl_seconds":30}"""))
                server.enqueue(MockResponse().setHeader(WS_PROTOCOL_HEADER, GATEWAY_PROTOCOL).withWebSocketUpgrade(peer))
                val gateway = api.nativeGateway
                val generation = gateway.authenticationGeneration
                val receipt = gateway.readStoredReceipt("alpha", "session-a", "job-a", generation) {}
                assertEquals("job-a", receipt.getString("admission_id"))
                val actual = calls.filterNot { it.optString("method") in setOf("client.hello", "client.capabilities") }
                assertEquals(listOf("prompt.receipt"), actual.map { it.getString("method") })
                val args = actual.single().getJSONObject("params")
                assertEquals("session-a", args.getString("session_id"))
                assertEquals("job-a", args.getString("admission_id"))
                assertTrue(args.getBoolean("include_result"))
                assertTrue(
                    runCatching {
                        gateway.readStoredReceipt("alpha", "session-a", "job-b", generation) { throw NativeTurnUnconfirmed() }
                    }.isFailure,
                )
                assertEquals(1, calls.count { it.optString("method") == "prompt.receipt" })
            }
        }
}
