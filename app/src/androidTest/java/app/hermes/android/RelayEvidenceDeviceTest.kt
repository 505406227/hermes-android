package app.hermes.android

import app.hermes.android.gateway.ModelRelay
import app.hermes.android.gateway.Provider
import app.hermes.android.gateway.RelayEvidence
import app.hermes.android.gateway.relayRequestModel
import app.hermes.android.gateway.relaySubject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Real loopback + Android's JsonReader. Synthetic upstream intercepted before DNS. */
class RelayEvidenceDeviceTest {
    @Test
    fun onlyTheUnambiguousTopLevelSelectorCanReceiveEvidence() {
        fun read(raw: String) = relayRequestModel(raw.toByteArray())
        assertNull(read("""{"messages":[{"model":"nested"}]}"""))
        assertNull(read("""{"model":"left","model":"right"}"""))
        assertNull(read("""{"model":"a"}{}"""))
        assertNull(read("""{"model":123}"""))
        assertNull(read("""{"model":"selected","image":"${"a".repeat(513 * 1024)}"}"""))
        assertEquals("a/b:high", read("""{"messages":[{"model":"ignored"}],"model":"a/b:high"}"""))
    }

    @Test
    fun directoryStreamAndRateLimitAreSeparatedAndOriginalBytesReachTheirDestinations() {
        val bodies = CopyOnWriteArrayList<String>()
        val post = """{"messages":[{"role":"user","content":"模型"}],"model":"selected","stream":true}"""
        val reply = """data: {"choices":[{"delta":{"content":"好"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"
        val upstream =
            OkHttpClient
                .Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val body = Buffer()
                    request.body?.writeTo(body)
                    bodies.add(body.readUtf8())
                    val response =
                        Response
                            .Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .message("Synthetic")
                    when (bodies.size) {
                        1 -> response.code(200).body("""{"data":[]}""".toResponseBody())
                        2 -> response.code(200).header("Content-Type", "text/event-stream").body(reply.toResponseBody())
                        else -> response.code(429).header("Retry-After", "90").body("limited".toResponseBody())
                    }
                    response.build()
                }.build()
        val provider = Provider("https://provider.invalid/v1".toHttpUrl(), "default", "synthetic")
        val ledger = RelayEvidence(provider.id) { 1234L }
        val local = OkHttpClient.Builder().callTimeout(6, TimeUnit.SECONDS).build()
        ModelRelay(provider, upstream).use { relay ->
            relay.evidence = ledger

            fun call(data: String? = null): Response {
                val path = if (data == null) "models" else "chat/completions"
                val request =
                    Request
                        .Builder()
                        .url("http://127.0.0.1:${relay.port}/v1/$path")
                        .header("Authorization", "Bearer ${relay.grant}")
                if (data != null) request.post(data.toRequestBody("application/json".toMediaType()))
                return local.newCall(request.build()).execute()
            }

            fun sample(
                name: String,
                cursor: Long,
            ) = ledger.sample(checkNotNull(relaySubject(ledger.generation, "phone-${provider.id}", name)), cursor)
            call().use { assertEquals(200, it.code) }
            assertEquals(0L, sample("default", 0).getLong("cursor"))
            call(post).use { assertEquals(reply, it.body.string()) }
            assertEquals("success", sample("selected", 0).getString("outcome"))
            assertFalse(sample("default", 0).has("outcome"))
            val limited = post.replace("selected", "default")
            call(limited).use { assertEquals(429, it.code) }
            assertEquals("RATE_LIMITED", sample("default", 1).getString("outcome"))
            assertEquals(90_000L, sample("default", 1).getLong("retryAfter"))
            assertFalse(sample("selected", 1).has("outcome"))
            assertEquals(listOf("", post, limited), bodies.toList())
        }
    }
}
