package app.hermes.android.gateway

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AccountSignInTest {
    private val child = TestChild()
    private val io = Executors.newSingleThreadExecutor()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val flow = AccountSignIn(io, timer) { child }
    private val id = "a".repeat(32)
    private val request = JSONObject().put("provider", "openai-codex").put("id", id)
    private var saved: String? = null

    private class TestChild : Process() {
        val writer = PipedOutputStream()
        private val input = PipedInputStream(writer)
        private val commands = ByteArrayOutputStream()

        fun send(json: String) {
            writer.write((json + "\n").toByteArray())
            writer.flush()
        }

        override fun getInputStream() = input
        override fun getOutputStream() = commands
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun destroy() = writer.close()
    }

    @After fun close() {
        child.destroy()
        flow.close()
        io.shutdownNow()
        timer.shutdownNow()
    }

    private fun start() {
        flow.start(request) { _, model -> saved = model; "b".repeat(32) }
        child.send("""{"status":"code","code":"ABCD-1234","link":"https://auth.openai.com/codex/device","device_code":"never-forward"}""")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (JSONObject(flow.poll(id)).getString("status") == "starting" && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
        val challenge = JSONObject(flow.poll(id))
        assertEquals("code", challenge.getString("status"))
        assertFalse(challenge.has("device_code"))
        assertFalse(flow.poll("c".repeat(32)).contains("ABCD"))
        assertTrue(flow.busy())
    }

    @Test fun approvalKeepsTheModelCatalogButOnlyReturnsAnOpaqueServiceId() {
        start()
        child.send("""{"status":"approved","model":"service-b","models":["service-a","service-b"],"access_token":"never-forward"}""")
        io.submit {}.get(3, TimeUnit.SECONDS)
        val reply = JSONObject(flow.poll(id))
        assertEquals("approved", reply.getString("status"))
        assertEquals("b".repeat(32), reply.getString("id"))
        assertEquals(2, reply.length())
        assertEquals("service-b", saved)
        assertFalse(flow.busy())
        flow.finish(id)
        assertEquals(listOf("service-a", "service-b"), flow.models(AccountProvider.Codex))
    }

    @Test fun cancelWinsOverALateCompletion() {
        start()
        flow.finish(id)
        child.send("""{"status":"approved","model":"service-b","models":["service-b"]}""")
        io.submit {}.get(3, TimeUnit.SECONDS)
        assertEquals(null, saved)
        assertEquals("cancelled", JSONObject(flow.poll(id)).getString("status"))
        assertFalse(flow.busy())
    }

    @Test fun anUntrustedLinkNeverReachesTheBrowser() {
        flow.start(request) { _, _ -> error("unexpected approval") }
        child.send("""{"status":"code","code":"ABCD-1234","link":"https://example.org/codex/device"}""")
        io.submit {}.get(3, TimeUnit.SECONDS)
        assertEquals("error", JSONObject(flow.poll(id)).getString("status"))
        assertFalse(flow.poll(id).contains("example.org"))
    }
}
