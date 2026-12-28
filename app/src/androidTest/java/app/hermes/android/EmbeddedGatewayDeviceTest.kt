package app.hermes.android

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.gateway.ModelRelay
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import app.hermes.android.gateway.RuntimeWorker
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Pipe
import okio.buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.Proxy
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Exercise the shipped Python, gateway, relay, WebSocket and history. Only the model is synthetic. */
class EmbeddedGatewayDeviceTest {
    private val received = AtomicBoolean()
    private val firstChunkDelivered = CountDownLatch(1)
    private val latchReleased = AtomicBoolean(false)
    private val transport = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
    private val model =
        transport
            .newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "model.invalid")
                val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                val stream = body.isNotEmpty() && JSONObject(body).optBoolean("stream")
                if (body.contains("android-input-check")) received.set(true)
                val coalesce = body.contains("replay-coalesce-check")
                val type = if (stream) "text/event-stream" else "application/json"
                if (coalesce && stream) {
                    val parts = listOf("alpha-", "beta-", "gamma-", "delta-", "epsilon-", "omega")
                    val pipe = Pipe(64 * 1024L)
                    Thread {
                        try {
                            val buffered = pipe.sink.buffer()
                            parts.forEachIndexed { idx, chunk ->
                                val delta =
                                    if (idx == 0) {
                                        """{"role":"assistant","content":"$chunk"}"""
                                    } else {
                                        """{"content":"$chunk"}"""
                                    }
                                val payload =
                                    """{"id":"chatcmpl-coalesce","object":"chat.completion.chunk","created":1,""" +
                                        """"model":"sample","choices":[{"index":0,"delta":$delta,"finish_reason":null}]}"""
                                buffered.writeUtf8("data: $payload\n\n")
                                buffered.flush()
                                if (idx == 0) latchReleased.set(firstChunkDelivered.await(15, TimeUnit.SECONDS))
                            }
                            val stop =
                                """{"id":"chatcmpl-coalesce","object":"chat.completion.chunk","created":1,""" +
                                    """"model":"sample","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
                            buffered.writeUtf8("data: $stop\n\ndata: [DONE]\n\n")
                            buffered.flush()
                            buffered.close()
                        } catch (_: Exception) {
                            runCatching { pipe.sink.close() }
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }
                    val bodyOut =
                        object : ResponseBody() {
                            override fun contentType() = type.toMediaType()

                            override fun contentLength() = -1L

                            override fun source() = pipe.source.buffer()
                        }
                    return@addInterceptor Response
                        .Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", type)
                        .body(bodyOut)
                        .build()
                }
                val chunkContent =
                    """{"id":"chatcmpl-test","object":"chat.completion.chunk","created":1,""" +
                        """"model":"sample","choices":[{"index":0,"delta":{"role":"assistant","content":"android-output-ok"},""" +
                        """"finish_reason":null}]}"""
                val chunkStop =
                    """{"id":"chatcmpl-test","object":"chat.completion.chunk","created":1,""" +
                        """"model":"sample","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"""
                val coalesceJson =
                    """{"id":"chatcmpl-coalesce","object":"chat.completion","created":1,"model":"sample",""" +
                        """"choices":[{"index":0,"message":{"role":"assistant","content":"alpha-beta-gamma-delta-epsilon-omega"},""" +
                        """"finish_reason":"stop"}]}"""
                val okJson =
                    """{"id":"chatcmpl-test","object":"chat.completion","created":1,"model":"sample",""" +
                        """"choices":[{"index":0,"message":{"role":"assistant","content":"android-output-ok"},"finish_reason":"stop"}]}"""
                val response =
                    when {
                        request.method == "GET" -> """{"object":"list","data":[{"id":"sample","object":"model"}]}"""
                        coalesce -> coalesceJson
                        stream -> listOf(chunkContent, chunkStop, "[DONE]").joinToString("") { "data: $it\n\n" }
                        else -> okJson
                    }
                Response
                    .Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", type)
                    .body(response.toResponseBody(type.toMediaType()))
                    .build()
            }.build()

    @Test
    fun packagedGatewayCanSubmitAndReadBackOneTurn() =
        runBlocking {
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            val isolated = Files.createTempDirectory(target.cacheDir.toPath(), "gateway-").toFile()
            val context =
                object : ContextWrapper(target) {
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
                val request =
                    Request
                        .Builder()
                        .url("$base/api/ws")
                        .header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, hermes-gateway-ticket.${worker.grant(true)}")
                        .build()
                val channel = transport.newWebSocket(request, socket)
                try {
                    withTimeout(60_000L) { socket.awaitReady() }
                    val connection = socket.acquire(receivePrompts = true)
                    try {
                        val key = Api.newIdempotencyKey()
                        val attached = attachNative(connection, null, key)
                        assertEquals(NativeChatContract.SessionAuthority, attached.contract)
                        val checkpoint =
                            NativeCheckpoint(
                                attached.snapshot.getString("replay_epoch"),
                                attached.snapshot.getLong("last_sequence"),
                            )
                        val stream = NativeTurnStream(checkpoint)
                        val turn = LiveTurn().apply { native = stream }
                        val completion =
                            withTimeout(150_000L) {
                                stream.read(connection, attached, turn, "android-input-check", key, false, checkpoint, save = { true })
                            }
                        assertEquals("completed", completion.status)
                        assertTrue("relay did not receive the user message", received.get())
                        assertEquals("android-output-ok", turn.streamedText.trim())
                        val history =
                            Request
                                .Builder()
                                .url("$base/api/sessions/${attached.storedSessionId}/messages")
                                .header("X-Hermes-Gateway-Ticket", worker.grant(false))
                                .build()
                        transport.newCall(history).execute().use { response ->
                            assertEquals(200, response.code)
                            val messages = JSONObject(response.body.string()).getJSONArray("messages")
                            val rows = List(messages.length()) { messages.getJSONObject(it) }
                            val userMatches =
                                rows.count {
                                    it.optString("role") == "user" &&
                                        it.optString("content").contains("android-input-check")
                                }
                            val assistantMatches =
                                rows.count {
                                    it.optString("role") == "assistant" &&
                                        it.optString("content").contains("android-output-ok")
                                }
                            assertEquals(1, userMatches)
                            assertEquals(1, assistantMatches)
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

    @Test
    fun packagedV112GatewayCoalescesReplayDeltasAcrossReconnect() =
        runBlocking {
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            val isolated = Files.createTempDirectory(target.cacheDir.toPath(), "gateway-coalesce-").toFile()
            val context =
                object : ContextWrapper(target) {
                    override fun getFilesDir(): File = isolated

                    override fun getNoBackupFilesDir(): File = isolated
                }
            val worker = RuntimeWorker(context) { ModelRelay(it, model) }
            try {
                worker.start(
                    listOf(Provider("https://model.invalid/v1".toHttpUrl(), "sample", "", label = "Sample")),
                    phoneTextDigest("isolated-coalesce"),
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
                val socket1 = NativeGatewaySocket(60_000L, onUnused = NativeGatewaySocket::close, profile = "default", onDevice = true)
                val req1 =
                    Request
                        .Builder()
                        .url("$base/api/ws")
                        .header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, hermes-gateway-ticket.${worker.grant(true)}")
                        .build()
                val channel1 = transport.newWebSocket(req1, socket1)
                val sessionId: String
                val storedSessionId: String
                val epoch: String
                val baselineSeq: Long
                val firstCheckpoint: NativeCheckpoint
                val turn = LiveTurn()
                try {
                    withTimeout(60_000L) { socket1.awaitReady() }
                    val conn1 = socket1.acquire(receivePrompts = true)
                    try {
                        val key = Api.newIdempotencyKey()
                        val attached = attachNative(conn1, null, key)
                        assertEquals(NativeChatContract.SessionAuthority, attached.contract)
                        sessionId = attached.sessionId
                        storedSessionId = attached.storedSessionId
                        epoch = attached.snapshot.getString("replay_epoch")
                        baselineSeq = attached.snapshot.getLong("last_sequence")
                        val initialCheckpoint = NativeCheckpoint(epoch, baselineSeq)
                        val stream1 = NativeTurnStream(initialCheckpoint)
                        turn.native = stream1
                        val reader =
                            launch {
                                runCatching {
                                    stream1.read(
                                        conn1,
                                        attached,
                                        turn,
                                        "replay-coalesce-check",
                                        key,
                                        false,
                                        initialCheckpoint,
                                        save = { true },
                                    )
                                }
                            }
                        withTimeout(60_000L) {
                            while (!turn.streamedText.contains("alpha-") || stream1.admissionId.isBlank()) {
                                delay(50)
                            }
                        }
                        firstCheckpoint =
                            NativeCheckpoint(
                                epoch = stream1.epoch,
                                firstSequence = stream1.sequence,
                                admissionId = stream1.admissionId,
                                maybeAccepted = true,
                            )
                        // Prove WS #1 disconnected mid-turn with ONLY the first chunk delivered.
                        assertFalse("Turn already finished before disconnect", turn.finished)
                        assertEquals("alpha-", turn.streamedText)
                        channel1.cancel()
                        reader.cancel()
                        firstChunkDelivered.countDown()
                    } finally {
                        conn1.close()
                    }
                } finally {
                    channel1.cancel()
                    socket1.close()
                }

                // Connect WS #2 while/after the background turn finishes streaming chunks 2..6.
                val socket2 = NativeGatewaySocket(60_000L, onUnused = NativeGatewaySocket::close, profile = "default", onDevice = true)
                val req2 =
                    Request
                        .Builder()
                        .url("$base/api/ws")
                        .header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, hermes-gateway-ticket.${worker.grant(true)}")
                        .build()
                val channel2 = transport.newWebSocket(req2, socket2)
                try {
                    withTimeout(60_000L) { socket2.awaitReady() }
                    val conn2 = socket2.acquire(receivePrompts = true)
                    try {
                        val reattached = attachNative(conn2, storedSessionId, Api.newIdempotencyKey())
                        assertEquals(NativeChatContract.SessionAuthority, reattached.contract)
                        assertEquals(sessionId, reattached.sessionId)
                        val disconnectSeq = firstCheckpoint.firstSequence
                        var replayReply = JSONObject()
                        withTimeout(60_000L) {
                            while (true) {
                                val reply =
                                    conn2.call(
                                        "session.events.since",
                                        JSONObject()
                                            .put("session_id", sessionId)
                                            .put("replay_epoch", epoch)
                                            .put("last_sequence", disconnectSeq),
                                    )
                                val events = reply.optJSONArray("events") ?: JSONArray()
                                val hasComplete =
                                    (0 until events.length()).any {
                                        events.optJSONObject(it)?.optString("type") == "message.complete"
                                    }
                                if (hasComplete) {
                                    replayReply = reply
                                    break
                                }
                                delay(200)
                            }
                        }
                        assertTrue("Streaming thread timed out before WS #1 disconnect", latchReleased.get())
                        assertFalse(replayReply.optBoolean("truncated"))
                        assertFalse(replayReply.optBoolean("snapshot_required"))
                        assertEquals(epoch, replayReply.getString("replay_epoch"))
                        val events = replayReply.getJSONArray("events")
                        var prevSeq = disconnectSeq
                        var sawCoalescedJump = false
                        for (i in 0 until events.length()) {
                            val row = events.getJSONObject(i)
                            val seq = row.getLong("seq")
                            if (row.optString("type") == "message.delta" && seq > prevSeq + 1L) {
                                sawCoalescedJump = true
                            }
                            prevSeq = seq
                        }
                        assertTrue(
                            "Expected stock v1.1.2 default replay_coalesce_deltas " +
                                "to coalesce deltas past disconnect seq $disconnectSeq",
                            sawCoalescedJump,
                        )

                        val latestSeq = replayReply.getLong("latest_seq")
                        val probe =
                            NativeSubagentFeed(
                                sessionId = sessionId,
                                initialCursor = NativeSubagentCursor(epoch, disconnectSeq),
                                tracked = { setOf(NativeSubagentTarget("worker")) },
                                onEvent = {},
                                onCursor = {},
                                onSnapshot = {},
                            )
                        probe.pollChildren(
                            profile = "default",
                            read = { _, _ -> replayReply },
                            roster = { JSONObject().put("subagents", JSONArray()) },
                        )
                        assertEquals(latestSeq, probe.cursor.sequence)

                        val relayEvent = RelayEvent("0".repeat(64), sessionId, "clarify", 1, 10L, 110L)
                        val replayForLookup = JSONObject(replayReply.toString()).put("epoch", epoch)
                        // Must not throw on real v1.1.2 coalesced replay deltas.
                        replayForLookup.replayedQuestion("default", relayEvent, epoch, disconnectSeq, 100.0)

                        val resumedStream = NativeTurnStream(firstCheckpoint)
                        turn.native = resumedStream
                        val completion =
                            withTimeout(60_000L) {
                                resumedStream.observeAttached(conn2, reattached, turn, save = { true })
                            }
                        assertEquals("completed", completion.status)
                        assertEquals("alpha-beta-gamma-delta-epsilon-omega", turn.streamedText.trim())
                        assertEquals(0, reattached.snapshot.optJSONArray("approvals")?.length() ?: 0)
                    } finally {
                        conn2.close()
                    }
                } finally {
                    channel2.cancel()
                    socket2.close()
                }

                // Verify pending approvals via the read-only scoped lookup route matching production.
                val socket3 = NativeGatewaySocket(60_000L, onUnused = NativeGatewaySocket::close, profile = "default", onDevice = true)
                val req3 =
                    Request
                        .Builder()
                        .url("$base/api/ws")
                        .header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, hermes-gateway-ticket.${worker.grant(true)}")
                        .build()
                val channel3 = transport.newWebSocket(req3, socket3)
                try {
                    withTimeout(60_000L) { socket3.awaitReady() }
                    val lookup =
                        socket3.acquire(
                            receivePrompts = false,
                            workspace = NativeWorkspaceAccess.ApprovalLookup("default", sessionId),
                        )
                    try {
                        val pendingApprovals = lookup.call("approval.pending", JSONObject().put("session_id", sessionId))
                        assertEquals(0, pendingApprovals.optJSONArray("approvals")?.length() ?: 0)
                    } finally {
                        lookup.close()
                    }
                } finally {
                    channel3.cancel()
                    socket3.close()
                }

                val history =
                    Request
                        .Builder()
                        .url("$base/api/sessions/$storedSessionId/messages")
                        .header("X-Hermes-Gateway-Ticket", worker.grant(false))
                        .build()
                transport.newCall(history).execute().use { response ->
                    assertEquals(200, response.code)
                    val messages = JSONObject(response.body.string()).getJSONArray("messages")
                    val rows = List(messages.length()) { messages.getJSONObject(it) }
                    assertEquals(
                        1,
                        rows.count { it.optString("role") == "user" && it.optString("content").contains("replay-coalesce-check") },
                    )
                    assertEquals(
                        1,
                        rows.count {
                            it.optString("role") == "assistant" &&
                                it.optString("content").contains("alpha-beta-gamma-delta-epsilon-omega")
                        },
                    )
                }
            } finally {
                firstChunkDelivered.countDown()
                worker.close()
                transport.connectionPool.evictAll()
                transport.dispatcher.executorService.shutdown()
                withTimeout(60_000L) { while (!worker.idle()) delay(200) }
                Files.walk(isolated.toPath()).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
}
