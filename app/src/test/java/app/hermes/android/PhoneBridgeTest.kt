package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PhoneBridgeTest {
    private class Client(parent: CoroutineScope, val profiles: Boolean = true) {
        var only = true
        var enabled = true
        var allow = true
        var now = 0L
        var run = NativeAdmission("A", 1)
        var wait: CompletableDeferred<Unit>? = null
        val began = CompletableDeferred<Unit>()
        val outputs = Channel<JSONObject>(32)
        val actions = AtomicInteger()
        val receipts = AtomicInteger()
        val closed = CompletableDeferred<Unit>()
        val link = PhoneBridge(
            "id-phone", "rose", PhoneProtocol(true, profiles, profiles), parent,
            onlyProfile = { only }, current = { enabled },
            scope = { if (it == "c") PhoneCallScope(it, "epoch", run) else null },
            canWrite = false, approve = { allow },
            onPhone = { _, _, _ -> { completed -> if (completed) receipts.incrementAndGet() } }, clock = { now },
            create = { _, valid ->
                object : PhoneExecution {
                    override suspend fun execute(command: String, cwd: String?, input: String?, seconds: Int): JSONObject {
                        check(valid())
                        actions.incrementAndGet()
                        began.complete(Unit)
                        wait?.await()
                        return deviceOutput("ok", 0, false)
                    }
                    override suspend fun dispose() { closed.complete(Unit) }
                }
            },
            send = { outputs.trySend(it) },
        )

        private var serial = 0
        fun request(name: String, params: JSONObject = JSONObject(), id: String = "srq-${++serial}") {
            val base = JSONObject().put("device_id", "id-phone").put("session_id", "c")
            if (profiles) base.put("profile", "rose")
            params.keys().forEach { base.put(it, params.get(it)) }
            link.receive(JSONObject().put("jsonrpc", "2.0").put("id", id).put("method", "device.$name").put("params", base))
        }
        fun auth(call: String = "a") =
            JSONObject().put("tool", "read_file").put("tool_call_id", call).put("summary", "read")
        suspend fun grant(): String {
            request("authorize", auth())
            return result().getString("grant")
        }

        fun command(grant: String, id: String = "step") =
            JSONObject().put("exec_id", id).put("command", "pwd").put("grant", grant)
        suspend fun response() = withTimeout(4000) { outputs.receive() }
        suspend fun result() = response().getJSONObject("result")
        suspend fun error() = response().getJSONObject("error").getInt("code")
    }

    private fun verify(profiles: Boolean = true, run: suspend Client.() -> Unit) = runBlocking {
        val client = Client(this, profiles)
        try { client.run() } finally { client.link.close() }
    }

    @Test fun approvalCoversSetupAndTheCallButNeverAReplayOrOtherBot() = verify {
        val token = grant()
        assertEquals(0, receipts.get())
        request("exec", command(token).put("profile", "lily"))
        assertEquals(4403, error())
        request("exec", command(token).put("session_id", "d"))
        assertEquals(4403, error())
        request("exec", command(token).put("device_id", "other"))
        assertEquals(4404, error())
        request("exec", command(token), "srq-test")
        assertEquals(0, result().getInt("exit_code"))
        request("exec", command(token, "extra"), "srq-test")
        assertEquals(4403, error())
        request("exec", command(token))
        assertEquals(4403, error())
        request("exec", command(token, "read"))
        assertEquals("ok", result().getString("output"))
        request("release", JSONObject().put("grant", token))
        assertTrue(result().getBoolean("released"))
        request("exec", command(token, "after"))
        assertEquals(4403, error())
        withTimeout(2000) { closed.await() }
        assertEquals(2, actions.get())
    }

    @Test fun expiredGrantDisconnectChangedAccountAndTurnAreDenied() = verify {
        val token = grant()
        enabled = false
        request("exec", command(token))
        assertEquals(4403, error())
        enabled = true
        run = NativeAdmission("B", 2)
        request("exec", command(token))
        assertEquals(4403, error())
        val token2 = grant()
        now = 180001L
        request("exec", command(token2))
        assertEquals(4403, error())
        link.detach("c")
        request("exec", command(token2))
        assertEquals(4403, error())
        assertEquals(0, actions.get())
    }

    @Test fun refusedAndReadOnlyOperationsDoNotCreateGrants() = verify {
        request("authorize", auth().put("tool", "write_file"))
        assertTrue(result().getBoolean("denied"))
        request("authorize", auth().put("tool", "computer_use"))
        assertTrue(result().getBoolean("denied"))
        allow = false
        request("authorize", auth())
        assertTrue(result().getBoolean("denied"))
        request("exec", command("unissued"))
        assertEquals(4403, error())
        assertEquals(0, receipts.get())
    }

    @Test fun oldUnscopedRequestsWorkOnlyForOneVerifiedProfile() = verify(false) {
        only = false
        request("authorize", auth())
        assertEquals(4403, error())
        only = true
        val token = grant()
        request("exec", command(token))
        assertEquals(0, result().getInt("exit_code"))
        only = false
        request("exec", command(token, "extra"))
        assertEquals(4403, error())
    }

    @Test fun cancellationKillsTheWholeCall() = verify {
        val token = grant()
        wait = CompletableDeferred()
        request("exec", command(token))
        withTimeout(2000) { began.await() }
        request("cancel", JSONObject().put("exec_id", "step"))
        val responses = listOf(response(), response())
        assertTrue(responses.any { it.optJSONObject("result")?.optBoolean("cancelled") == true })
        assertTrue(responses.any { it.optJSONObject("error")?.optInt("code") == 4403 })
        withTimeout(2000) { closed.await() }
        request("exec", command(token, "after"))
        assertEquals(4403, error())
        assertEquals(1, actions.get())
    }
}
