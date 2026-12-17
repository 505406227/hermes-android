package app.hermes.android.gateway

import app.hermes.android.GUIDE_INSTRUCTIONS
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class GuideCallsTest {
    private val saved = Provider(
        PhoneProtocol.OLLAMA.toHttpUrl(), "same-model", "selected-key",
        route = RelayRoute(32101, "a".repeat(64)),
    )
    private val other = saved.copy(id = "b".repeat(32), key = "other-key", route = RelayRoute(32102, "b".repeat(64)))
    private val prompt = """{"mode":"chat","question":"read","current_page":["tool_calls","url"]}"""
    private val good = """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"done","reasoning":"private"}}]}"""

    private class Owner(@Volatile var valid: Boolean = true) : GuidePermission {
        val complete = CountDownLatch(1)
        var result: String? = null
        override fun allowed() = valid
        override fun answer(text: String?) {
            result = text
            complete.countDown()
        }
        fun await(): String? {
            assertTrue(complete.await(5, TimeUnit.SECONDS))
            return result
        }
    }

    private fun selection(calls: GuideCalls) = JSONObject()
        .put("lease", calls.lease)
        .put("relay", saved.route!!.port)
        .put("provider", "custom:phone-" + saved.id)
        .put("profile", "default")

    private fun input(calls: GuideCalls) = selection(calls)
        .put("model", "selected:42")
        .put("effort", "high")
        .put("prompt", prompt)
        .put("id", UUID.randomUUID().toString().replace("-", ""))

    @Test fun duplicateNamesResolveOnlyByAnExactLocalPortAndTheSameSessionLease() {
        fun row(name: String, port: Int) = JSONObject()
            .put("is_user_defined", true)
            .put("source", "user-config")
            .put("authenticated", true)
            .put("slug", name)
            .put("api_url", "http://127.0.0.1:$port/v1")
        val first = "custom:ollama-cloud"
        val second = "custom:ollama-cloud-2"
        val rows = JSONArray().put(row(second, 32101)).put(row(first, 32102))
        val raw = JSONObject().put("providers", rows)
        val expected = mapOf(first to 32102, second to 32101)
        assertEquals(expected, guidePorts("default", raw))
        assertTrue(guidePorts("other", raw).isEmpty())
        GuideCalls(listOf(other, saved), { true }).use { calls ->
            val picked = selection(calls).put("provider", second)
            assertTrue(calls.supports(picked))
            assertFalse(calls.supports(picked.put("relay", 32102)))
            assertTrue(calls.supports(picked.put("provider", first)))
            GuideCalls(listOf(other, saved), { true }).use { replacement ->
                assertFalse(replacement.supports(picked))
            }
        }
        rows.put(row(first.uppercase(), 32103))
        assertEquals(mapOf(second to 32101), guidePorts("default", raw))
        rows.put(row("custom:spoof", 32101))
        assertTrue(guidePorts("default", raw).isEmpty())
    }

    @Test fun rejectRemoteOrMalformedInventoryEvenIfTheNameAndPortMatch() {
        val row = JSONObject()
            .put("is_user_defined", true).put("source", "user-config").put("slug", "custom:ollama-cloud")
        val raw = JSONObject().put("providers", JSONArray().put(row))
        for (host in listOf("localhost", "127.0.0.1.example.org", "[::1]", "127.0.0.1@elsewhere.invalid")) {
            row.put("api_url", "http://$host:32102/v1")
            assertTrue(guidePorts("default", raw).isEmpty())
        }
        row.put("api_url", "http://127.0.0.1:32102/v1").put("authenticated", false)
        assertTrue(guidePorts("default", raw).isEmpty())
        row.put("authenticated", true)
        raw.put("profile", "other")
        assertTrue(guidePorts("default", raw).isEmpty())
    }

    @Test fun onlyAPrimaryProfileWithAnExactLiveVaultRouteCanSend() {
        var running = true
        GuideCalls(listOf(other, saved), { running }).use { calls ->
            assertTrue(calls.supports(selection(calls)))
            assertFalse(calls.supports(selection(calls).put("profile", "another")))
            assertFalse(calls.supports(selection(calls).put("lease", "another-run")))
            assertFalse(calls.supports(selection(calls).put("provider", "custom")))
            assertFalse(calls.supports(selection(calls).put("provider", "custom:ollama-cloud")))
            assertFalse(calls.supports(selection(calls).put("provider", "custom:phone-" + "c".repeat(32))))
            assertFalse(calls.start(input(calls).put("url", "https://example.org"), Owner()))
            assertFalse(calls.start(input(calls).put("tools", true), Owner()))
            assertFalse(calls.start(input(calls).put("effort", "unlisted"), Owner()))
            assertFalse(calls.start(input(calls).put("model", "https://example.org"), Owner()))
            assertFalse(calls.start(input(calls).put("prompt", "a".repeat(4001)), Owner()))
            running = false
            assertFalse(calls.supports(selection(calls)))
            assertFalse(calls.start(input(calls), Owner()))
        }
        val oauth = Provider(AccountProvider.Codex.url, "same-model", "", id = saved.id, account = AccountProvider.Codex)
        for (providers in listOf(listOf(oauth), listOf(saved.copy(route = null)), listOf(saved, saved))) {
            GuideCalls(providers, { true }).use { assertFalse(it.supports(selection(it))) }
        }
    }

    @Test fun sendsOnlyTheFixedInstructionAndOneQuestionWithTheActualEffort() {
        val input = JSONObject().put("model", "chosen").put("effort", "high").put("prompt", prompt)
        fun payload(endpoint: String) = checkNotNull(guidePayload(saved.copy(url = endpoint.toHttpUrl()), input))
        val ollama = payload(PhoneProtocol.OLLAMA)
        assertEquals(setOf("model", "messages", "stream", "reasoning_effort"), ollama.keys().asSequence().toSet())
        assertEquals("high", ollama.getString("reasoning_effort"))
        assertEquals("chosen", ollama.getString("model"))
        assertFalse(ollama.getBoolean("stream"))
        val messages = ollama.getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals(GUIDE_INSTRUCTIONS, messages.getJSONObject(0).getString("content"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals(prompt, messages.getJSONObject(1).getString("content"))
        assertFalse(payload("https://api.openai.com/v1").getBoolean("store"))
        assertEquals("high", payload("https://openrouter.ai/api/v1").getJSONObject("reasoning").getString("effort"))
        val enabled = payload("https://api.deepseek.com/v1")
        assertEquals("enabled", enabled.getJSONObject("thinking").getString("type"))
        assertEquals("high", enabled.getString("reasoning_effort"))
        input.put("effort", "none")
        assertEquals("none", payload(PhoneProtocol.OLLAMA).getString("reasoning_effort"))
        val disabled = payload("https://api.deepseek.com/v1")
        assertEquals("disabled", disabled.getJSONObject("thinking").getString("type"))
        assertFalse(disabled.has("reasoning_effort"))
        input.put("effort", "")
        for (endpoint in listOf(PhoneProtocol.OLLAMA, "https://api.deepseek.com/v1", "https://openrouter.ai/api/v1")) {
            assertEquals(setOf("model", "messages", "stream"), payload(endpoint).keys().asSequence().toSet())
        }
    }

    @Test fun toolCallsRefusalsAndPartialRepliesNeverReachTheBubble() {
        assertEquals("done", guideResponse(good))
        assertNull(guideResponse(good.replace("stop", "length")))
        assertNull(guideResponse(good.replace("assistant", "tool")))
        assertNull(guideResponse(good.replace("reasoning", "refusal")))
        assertNull(guideResponse(good.replace("reasoning", "tool_calls")))
        assertNull(guideResponse(good.replace("reasoning", "function_call")))
        assertNull(guideResponse(good.replace("content", "reasoning_content")))
        assertNull(guideResponse(good.replace("done", "a".repeat(6001))))
    }

    private fun withTls(block: (MockWebServer, GuideCalls) -> Unit) {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(cert).build()
        val transport = OkHttpClient.Builder().sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        MockWebServer().use { host ->
            host.useHttps(serverTls.sslSocketFactory(), false)
            host.start()
            val bound = listOf(other, saved).map { it.copy(url = host.url("/custom/v1")) }
            GuideCalls(bound, { true }, transport).use { calls -> block(host, calls) }
        }
    }

    @Test fun onlyTheSelectedCredentialReachesTheSavedEndpointAndRefusalsAreNeverRetried() = withTls { host, calls ->
        host.enqueue(MockResponse().setBody(good))
        val owner = Owner()
        assertTrue(calls.start(input(calls).put("provider", "custom:ollama-cloud-2"), owner))
        assertEquals("done", owner.await())
        val sent = checkNotNull(host.takeRequest(3, TimeUnit.SECONDS))
        assertEquals("/custom/v1/chat/completions", sent.path)
        assertEquals("Bearer selected-key", sent.getHeader("Authorization"))
        val wire = JSONObject(sent.body.readUtf8())
        assertEquals("selected:42", wire.getString("model"))
        assertEquals("high", wire.getString("reasoning_effort"))
        assertFalse(wire.toString().contains(calls.lease))
        assertFalse(wire.toString().contains(saved.id))
        host.enqueue(MockResponse().setResponseCode(307).setHeader("Location", host.url("/elsewhere")))
        host.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        host.enqueue(MockResponse().setResponseCode(403).setBody("private diagnostic"))
        repeat(3) {
            val refused = Owner()
            assertTrue(calls.start(input(calls), refused))
            assertNull(refused.await())
        }
        assertEquals(4, host.requestCount)
    }

    @Test fun revokedConsentPreventsSubmissionAndCancellingAPendingRequestDoesNotBlockAnother() = withTls { host, calls ->
        val revoked = Owner(false)
        assertTrue(calls.start(input(calls), revoked))
        assertNull(revoked.await())
        assertEquals(0, host.requestCount)
        host.enqueue(MockResponse().setBody(good).setBodyDelay(2, TimeUnit.SECONDS))
        val first = input(calls)
        val cancelled = Owner()
        assertTrue(calls.start(first, cancelled))
        assertNotNull(host.takeRequest(4, TimeUnit.SECONDS))
        assertFalse(calls.start(first, Owner()))
        calls.cancel(first.getString("id"))
        host.enqueue(MockResponse().setBody(good))
        val second = Owner()
        assertTrue(calls.start(input(calls), second))
        assertEquals("done", second.await())
        assertEquals(1L, cancelled.complete.count)
        assertEquals(2, host.requestCount)
        calls.close()
        assertFalse(calls.supports(selection(calls)))
    }

    @Test fun aLateAnswerIsDiscardedWhenConsentEndsDuringTheRequest() = withTls { host, calls ->
        host.enqueue(MockResponse().setBody(good).setBodyDelay(500, TimeUnit.MILLISECONDS))
        val owner = Owner()
        assertTrue(calls.start(input(calls), owner))
        assertNotNull(host.takeRequest(4, TimeUnit.SECONDS))
        owner.valid = false
        assertNull(owner.await())
        assertEquals(1, host.requestCount)
    }
}
