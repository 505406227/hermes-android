package app.hermes.android

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.gateway.ModelRelay
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import app.hermes.android.gateway.RuntimeWorker
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/** Exercise the shipped Python, gateway, relay, WebSocket and history. Only the model is synthetic. */
class EmbeddedGatewayDeviceTest {
    private val received = AtomicBoolean()
    private val transport = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
    private val model = transport.newBuilder().addInterceptor { chain ->
        val request = chain.request()
        check(request.url.host == "model.invalid")
        val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
        val stream = body.isNotEmpty() && JSONObject(body).optBoolean("stream")
        if (body.contains("android-input-check")) received.set(true)
        val type = if (stream) "text/event-stream" else "application/json"
        val response = when {
            request.method == "GET" -> """{"object":"list","data":[{"id":"sample","object":"model"}]}"""
            stream -> listOf(
                """{"id":"chatcmpl-test","object":"chat.completion.chunk","created":1,"model":"sample","choices":[{"index":0,"delta":{"role":"assistant","content":"android-output-ok"},"finish_reason":null}]}""",
                """{"id":"chatcmpl-test","object":"chat.completion.chunk","created":1,"model":"sample","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
                "[DONE]",
            ).joinToString("") { "data: $it\n\n" }
            else -> """{"id":"chatcmpl-test","object":"chat.completion","created":1,"model":"sample","choices":[{"index":0,"message":{"role":"assistant","content":"android-output-ok"},"finish_reason":"stop"}]}"""
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .header("Content-Type", type).body(response.toResponseBody(type.toMediaType())).build()
    }.build()

    @Test
    fun packagedGatewayCanSubmitAndReadBackOneTurn() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = Files.createTempDirectory(target.cacheDir.toPath(), "gateway-").toFile()
        val context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = isolated
            override fun getNoBackupFilesDir(): File = isolated
        }
        val worker = RuntimeWorker(context) { ModelRelay(it, model) }
        try {
            worker.start(
                listOf(Provider("https://model.invalid/v1".toHttpUrl(), "sample", "", label = "Sample")),
                phoneTextDigest("isolated"),
            ) {}
            withTimeout(300_000L) {
                while (true) {
                    when (val state = JSONObject(worker.status()).getString("state")) {
                        PhoneProtocol.RUNNING -> break
                        PhoneProtocol.UNPACKING, PhoneProtocol.STARTING -> delay(500)
                        else -> error("Gateway failed at $state")
                    }
                }
            }
            val base = "http://127.0.0.1:${JSONObject(worker.status()).getInt("port")}"
            val socket = NativeGatewaySocket(60_000L, onUnused = NativeGatewaySocket::close, profile = "default", onDevice = true)
            val request = Request.Builder().url("$base/api/ws")
                .header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, hermes-gateway-ticket.${worker.grant(true)}").build()
            val channel = transport.newWebSocket(request, socket)
            try {
                withTimeout(60_000L) { socket.awaitReady() }
                val connection = socket.acquire(receivePrompts = true)
                try {
                    val key = Api.newIdempotencyKey()
                    val attached = attachNative(connection, null, key)
                    assertEquals(NativeChatContract.SessionAuthority, attached.contract)
                    val checkpoint = NativeCheckpoint(attached.snapshot.getString("replay_epoch"), attached.snapshot.getLong("last_sequence"))
                    val stream = NativeTurnStream(checkpoint)
                    val turn = LiveTurn().apply { native = stream }
                    val completion = withTimeout(150_000L) {
                        stream.read(connection, attached, turn, "android-input-check", key, false, checkpoint, save = { true })
                    }
                    assertEquals("completed", completion.status)
                    assertTrue("relay did not receive the user message", received.get())
                    assertEquals("android-output-ok", turn.streamedText.trim())
                    val history = Request.Builder().url("$base/api/sessions/${attached.storedSessionId}/messages")
                        .header("X-Hermes-Gateway-Ticket", worker.grant(false)).build()
                    transport.newCall(history).execute().use { response ->
                        assertEquals(200, response.code)
                        val messages = JSONObject(response.body.string()).getJSONArray("messages")
                        val rows = List(messages.length()) { messages.getJSONObject(it) }
                        assertEquals(1, rows.count { it.optString("role") == "user" && it.optString("content").contains("android-input-check") })
                        assertEquals(1, rows.count { it.optString("role") == "assistant" && it.optString("content").contains("android-output-ok") })
                    }
                } finally {
                    connection.close()
                }
            } finally {
                channel.cancel()
                socket.close()
            }
        } finally {
            worker.close()
            transport.connectionPool.evictAll()
            transport.dispatcher.executorService.shutdown()
            withTimeout(60_000L) { while (!worker.idle()) delay(200) }
            // Files.walk does not follow the guest symlinks.
            Files.walk(isolated.toPath()).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }
}
