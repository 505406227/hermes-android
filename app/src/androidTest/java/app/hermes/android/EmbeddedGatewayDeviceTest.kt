package app.hermes.android

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.hermes.android.gateway.ModelRelay
import app.hermes.android.gateway.PhoneProtocol
import app.hermes.android.gateway.Provider
import app.hermes.android.gateway.RuntimeWorker
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
import org.junit.Assert.assertNull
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

    // Cold PRoot first-call /api/messaging/platforms loads 3,352 plugin-catalog YAMLs (~28s+ under CPU contention).
    private val transport =
        OkHttpClient
            .Builder()
            .proxy(Proxy.NO_PROXY)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .build()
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
                    persist = {},
                )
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
                    persist = {},
                )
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

    @Test
    fun packagedV112GatewayVerifiesWebhookToggleMemoryPendingAndCronBatchPersistence() =
        runBlocking {
            val target = InstrumentationRegistry.getInstrumentation().targetContext
            val isolated = Files.createTempDirectory(target.cacheDir.toPath(), "gateway-persist-").toFile()
            val context =
                object : ContextWrapper(target) {
                    override fun getFilesDir(): File = isolated

                    override fun getNoBackupFilesDir(): File = isolated
                }
            val memoryPrompt = "memory-pending-check"
            val cronPrompt = "今天讨论了晨报、午间和晚间三个话题"
            val persistenceModel =
                transport
                    .newBuilder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        check(request.url.host == "model.invalid")
                        if (request.method == "GET") {
                            val list = """{"object":"list","data":[{"id":"sample","object":"model"}]}"""
                            return@addInterceptor Response
                                .Builder()
                                .request(request)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .body(list.toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                        val rawBody = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                        val reqJson = JSONObject(rawBody)
                        val stream = reqJson.optBoolean("stream")
                        val hasTools = (reqJson.optJSONArray("tools")?.length() ?: 0) > 0
                        val messages = reqJson.optJSONArray("messages") ?: JSONArray()
                        val toolIds =
                            (0 until messages.length())
                                .mapNotNull { messages.optJSONObject(it) }
                                .filter { it.optString("role") == "tool" }
                                .map { it.optString("tool_call_id") }
                        val latestUser =
                            (0 until messages.length())
                                .mapNotNull { messages.optJSONObject(it) }
                                .lastOrNull { it.optString("role") == "user" }
                                ?.opt("content")
                                ?.toString()
                                .orEmpty()

                        fun toolCallObj(
                            id: String,
                            name: String,
                            args: JSONObject,
                        ): JSONObject =
                            JSONObject()
                                .put("id", id)
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", name)
                                        .put("arguments", args.toString()),
                                )

                        val calls: List<JSONObject> =
                            when {
                                !hasTools -> emptyList()
                                latestUser.contains(memoryPrompt) && toolIds.none { it.startsWith("call_mem_") } ->
                                    listOf(
                                        toolCallObj(
                                            "call_mem_user",
                                            "memory",
                                            JSONObject()
                                                .put("target", "user")
                                                .put(
                                                    "operations",
                                                    JSONArray().put(
                                                        JSONObject()
                                                            .put("action", "add")
                                                            .put("content", "称呼：小陈"),
                                                    ),
                                                ),
                                        ),
                                        toolCallObj(
                                            "call_mem_other",
                                            "memory",
                                            JSONObject()
                                                .put("target", "memory")
                                                .put(
                                                    "operations",
                                                    JSONArray().put(
                                                        JSONObject()
                                                            .put("action", "add")
                                                            .put("content", "不该多记的内容"),
                                                    ),
                                                ),
                                        ),
                                    )
                                latestUser.contains(cronPrompt) && toolIds.none { it.startsWith("call_cron_") } ->
                                    listOf(
                                        toolCallObj(
                                            "call_cron_1",
                                            "cronjob_manage",
                                            JSONObject()
                                                .put("action", "create")
                                                .put("name", "每日晨报")
                                                .put("schedule", "0 8 * * *")
                                                .put("prompt", "整理晨报摘要")
                                                .put("deliver", "local"),
                                        ),
                                        toolCallObj(
                                            "call_cron_2",
                                            "cronjob_manage",
                                            JSONObject()
                                                .put("action", "create")
                                                .put("name", "中午提醒")
                                                .put("schedule", "0 12 * * *")
                                                .put("prompt", "提醒午间休息")
                                                .put("deliver", "local"),
                                        ),
                                        toolCallObj(
                                            "call_cron_3",
                                            "cronjob_manage",
                                            JSONObject()
                                                .put("action", "create")
                                                .put("name", "晚间复盘")
                                                .put("schedule", "0 21 * * *")
                                                .put("prompt", "整理晚间复盘")
                                                .put("deliver", "local"),
                                        ),
                                    )
                                else -> emptyList()
                            }
                        val replyText =
                            when {
                                !hasTools -> "PROPOSE"
                                latestUser.contains(memoryPrompt) -> "staged-ok"
                                latestUser.contains(cronPrompt) -> "cron-proposed-ok"
                                else -> "PROPOSE"
                            }
                        val contentType = if (stream) "text/event-stream" else "application/json"
                        val payload =
                            if (stream) {
                                if (calls.isNotEmpty()) {
                                    val deltaCalls =
                                        JSONArray().apply {
                                            calls.forEachIndexed { idx, call ->
                                                put(JSONObject(call.toString()).put("index", idx))
                                            }
                                        }
                                    val chunk1 =
                                        JSONObject()
                                            .put("id", "chatcmpl-tools")
                                            .put("object", "chat.completion.chunk")
                                            .put("created", 1)
                                            .put("model", "sample")
                                            .put(
                                                "choices",
                                                JSONArray().put(
                                                    JSONObject()
                                                        .put("index", 0)
                                                        .put(
                                                            "delta",
                                                            JSONObject()
                                                                .put("role", "assistant")
                                                                .put("tool_calls", deltaCalls),
                                                        ).put("finish_reason", JSONObject.NULL),
                                                ),
                                            )
                                    val chunk2 =
                                        JSONObject()
                                            .put("id", "chatcmpl-tools")
                                            .put("object", "chat.completion.chunk")
                                            .put("created", 1)
                                            .put("model", "sample")
                                            .put(
                                                "choices",
                                                JSONArray().put(
                                                    JSONObject()
                                                        .put("index", 0)
                                                        .put("delta", JSONObject())
                                                        .put("finish_reason", "tool_calls"),
                                                ),
                                            )
                                    listOf(chunk1.toString(), chunk2.toString(), "[DONE]").joinToString("") { "data: $it\n\n" }
                                } else {
                                    val chunk1 =
                                        JSONObject()
                                            .put("id", "chatcmpl-txt")
                                            .put("object", "chat.completion.chunk")
                                            .put("created", 1)
                                            .put("model", "sample")
                                            .put(
                                                "choices",
                                                JSONArray().put(
                                                    JSONObject()
                                                        .put("index", 0)
                                                        .put(
                                                            "delta",
                                                            JSONObject()
                                                                .put("role", "assistant")
                                                                .put("content", replyText),
                                                        ).put("finish_reason", JSONObject.NULL),
                                                ),
                                            )
                                    val chunk2 =
                                        JSONObject()
                                            .put("id", "chatcmpl-txt")
                                            .put("object", "chat.completion.chunk")
                                            .put("created", 1)
                                            .put("model", "sample")
                                            .put(
                                                "choices",
                                                JSONArray().put(
                                                    JSONObject()
                                                        .put("index", 0)
                                                        .put("delta", JSONObject())
                                                        .put("finish_reason", "stop"),
                                                ),
                                            )
                                    listOf(chunk1.toString(), chunk2.toString(), "[DONE]").joinToString("") { "data: $it\n\n" }
                                }
                            } else {
                                val msg =
                                    JSONObject().put("role", "assistant").apply {
                                        if (calls.isNotEmpty()) {
                                            put("tool_calls", JSONArray(calls))
                                        } else {
                                            put("content", replyText)
                                        }
                                    }
                                JSONObject()
                                    .put("id", "chatcmpl-sync")
                                    .put("object", "chat.completion")
                                    .put("created", 1)
                                    .put("model", "sample")
                                    .put(
                                        "choices",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("index", 0)
                                                .put("message", msg)
                                                .put("finish_reason", if (calls.isNotEmpty()) "tool_calls" else "stop"),
                                        ),
                                    ).toString()
                            }
                        Response
                            .Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", contentType)
                            .body(payload.toResponseBody(contentType.toMediaType()))
                            .build()
                    }.build()
            val worker = RuntimeWorker(context) { ModelRelay(it, persistenceModel) }
            try {
                worker.start(
                    listOf(Provider("https://model.invalid/v1".toHttpUrl(), "sample", "", label = "Sample")),
                    phoneTextDigest("isolated-persist"),
                    persist = {},
                )
                withTimeout(300_000L) {
                    while (true) {
                        when (val state = JSONObject(worker.status()).getString("state")) {
                            PhoneProtocol.RUNNING -> break
                            PhoneProtocol.UNPACKING, PhoneProtocol.STARTING -> delay(500)
                            else -> error("Gateway failed at $state")
                        }
                    }
                }
                val startStatus = JSONObject(worker.status())
                val portBefore = startStatus.getInt("port")
                val base = "http://127.0.0.1:$portBefore"
                val ticketHttp =
                    transport
                        .newBuilder()
                        .addInterceptor { chain ->
                            chain.proceed(
                                chain
                                    .request()
                                    .newBuilder()
                                    .header("X-Hermes-Gateway-Ticket", worker.grant(false))
                                    .build(),
                            )
                        }.build()

                fun readOtherEnabledPlatforms(): Set<String> {
                    val req =
                        Request
                            .Builder()
                            .url("$base/api/messaging/platforms")
                            .header("X-Hermes-Gateway-Ticket", worker.grant(false))
                            .build()
                    return transport.newCall(req).execute().use { resp ->
                        assertEquals(200, resp.code)
                        val arr = JSONObject(resp.body.string()).optJSONArray("platforms") ?: JSONArray()
                        (0 until arr.length())
                            .mapNotNull { arr.optJSONObject(it) }
                            .filter { it.optString("id") != "webhook" && it.optBoolean("enabled") }
                            .map { it.optString("id") }
                            .toSet()
                    }
                }

                // (a) Webhook toggle & duplicate-route 409 guard without restarting gateway.
                val othersBefore = readOtherEnabledPlatforms()
                val webhooks =
                    VaultAndConfigClient(
                        origin = base.toHttpUrl(),
                        authenticatedClient = ticketHttp,
                        rpc = GatewayRpcCaller { _, _, _ -> error("unexpected rpc in webhook check") },
                        profile = "default",
                    )
                val onToggle = webhooks.setWebhooksEnabled(true)
                assertTrue(onToggle.ok)
                val midStatus = JSONObject(worker.status())
                assertEquals(PhoneProtocol.RUNNING, midStatus.getString("state"))
                assertEquals(portBefore, midStatus.getInt("port"))

                val route = WebhookRouteConfig(name = "lab-hook", promptTemplate = "ping", deliver = "log")
                webhooks.createWebhookRoute(route)
                val createdRoutes = webhooks.listWebhooks().routes
                assertEquals(1, createdRoutes.count { it.name == "lab-hook" })
                val dupError =
                    runCatching { webhooks.createWebhookRoute(route.copy(promptTemplate = "overwrite")) }.exceptionOrNull()
                assertTrue("Expected ApiException(409) on duplicate webhook create, got $dupError", dupError is ApiException)
                assertEquals(409, (dupError as ApiException).httpCode)
                assertEquals(
                    "ping",
                    webhooks
                        .listWebhooks()
                        .routes
                        .single { it.name == "lab-hook" }
                        .promptTemplate,
                )

                val offToggle = webhooks.setWebhooksEnabled(false)
                assertTrue(offToggle.ok)
                val afterStatus = JSONObject(worker.status())
                assertEquals(PhoneProtocol.RUNNING, afterStatus.getString("state"))
                assertEquals(portBefore, afterStatus.getInt("port"))
                assertEquals(othersBefore, readOtherEnabledPlatforms())
                val runtime = webhooks.getWebhookPlatformStatus()
                assertNull(webhookRuntimeLabel(runtime, null))

                // (b) Memory write_approval per-ID review & real USER.md / MEMORY.md persistence.
                val memClient =
                    MemoryEditorClient(
                        origin = base.toHttpUrl(),
                        client = ticketHttp,
                        identity = { NativeAccountIdentity("synth-local", "embedded") },
                    )
                memClient.updateMemoryConfig("default", writeApproval = true)
                val memSocket = NativeGatewaySocket(60_000L, onUnused = NativeGatewaySocket::close, profile = "default", onDevice = true)
                val memReq =
                    Request
                        .Builder()
                        .url("$base/api/ws")
                        .header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, hermes-gateway-ticket.${worker.grant(true)}")
                        .build()
                val memChannel = transport.newWebSocket(memReq, memSocket)
                try {
                    withTimeout(60_000L) { memSocket.awaitReady() }
                    val memConn = memSocket.acquire(receivePrompts = true)
                    try {
                        val memKey = Api.newIdempotencyKey()
                        val memAttached = attachNative(memConn, null, memKey)
                        val memCheckpoint =
                            NativeCheckpoint(
                                memAttached.snapshot.getString("replay_epoch"),
                                memAttached.snapshot.getLong("last_sequence"),
                            )
                        val memStream = NativeTurnStream(memCheckpoint)
                        val memTurn = LiveTurn().apply { native = memStream }
                        val memCompletion =
                            withTimeout(150_000L) {
                                memStream.read(memConn, memAttached, memTurn, memoryPrompt, memKey, false, memCheckpoint, save = { true })
                            }
                        assertEquals("completed", memCompletion.status)
                        assertEquals("staged-ok", memTurn.streamedText.trim())
                    } finally {
                        memConn.close()
                    }
                } finally {
                    memChannel.cancel()
                    memSocket.close()
                }
                val memStatus = memClient.getMemoryStatus("default")
                assertEquals("Expected 2 staged memory items", 2, memStatus.pendingCount)
                val memQueue = memClient.getPendingMemoryWrites("default")
                assertEquals(2, memQueue.items.size)
                val nicknameItem = memQueue.items.single { it.target == "user" }
                val otherItem = memQueue.items.single { it.target == "memory" }
                val approved = memClient.approvePendingMemory("default", nicknameItem.id)
                assertTrue(approved.ok)
                assertEquals(1, approved.applied)
                assertEquals(1, approved.remaining)
                assertEquals(listOf(otherItem.id), memClient.getPendingMemoryWrites("default").items.map { it.id })
                val userFiles = mutableListOf<String>()
                val memoryFiles = mutableListOf<String>()
                Files.walk(isolated.toPath()).use { paths ->
                    paths.forEach { path ->
                        if (Files.isRegularFile(path) && !Files.isSymbolicLink(path)) {
                            when (path.fileName.toString()) {
                                "USER.md" -> userFiles += path.toFile().readText(Charsets.UTF_8)
                                "MEMORY.md" -> memoryFiles += path.toFile().readText(Charsets.UTF_8)
                            }
                        }
                    }
                }
                assertTrue("USER.md missing approved nickname", userFiles.any { it.contains("称呼：小陈") })
                assertTrue("MEMORY.md unexpectedly wrote unapproved item", memoryFiles.none { it.contains("不该多记的内容") })

                // (c) Cron batch approval selecting raw 1-based indices [1, 3] and checking real /api/cron/jobs + schedule_outcome.
                val enableCronReq =
                    Request
                        .Builder()
                        .url("$base/api/tools/toolsets/cronjob")
                        .header("X-Hermes-Gateway-Ticket", worker.grant(false))
                        .put("""{"enabled":true}""".toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                transport.newCall(enableCronReq).execute().use { resp ->
                    assertEquals("Failed to enable cronjob toolset: ${resp.body.string()}", 200, resp.code)
                }
                val cronSocket = NativeGatewaySocket(60_000L, onUnused = NativeGatewaySocket::close, profile = "default", onDevice = true)
                val cronReq =
                    Request
                        .Builder()
                        .url("$base/api/ws")
                        .header(WS_PROTOCOL_HEADER, "$GATEWAY_PROTOCOL, hermes-gateway-ticket.${worker.grant(true)}")
                        .build()
                val cronChannel = transport.newWebSocket(cronReq, cronSocket)
                try {
                    withTimeout(60_000L) { cronSocket.awaitReady() }
                    val cronConn = cronSocket.acquire(receivePrompts = true)
                    try {
                        val cronKey = Api.newIdempotencyKey()
                        val cronAttached = attachNative(cronConn, null, cronKey)
                        val cronCheckpoint =
                            NativeCheckpoint(
                                cronAttached.snapshot.getString("replay_epoch"),
                                cronAttached.snapshot.getLong("last_sequence"),
                            )
                        val cronStream = NativeTurnStream(cronCheckpoint)
                        val cronTurn = LiveTurn().apply { native = cronStream }
                        val readJob =
                            async {
                                cronStream.read(
                                    cronConn,
                                    cronAttached,
                                    cronTurn,
                                    cronPrompt,
                                    cronKey,
                                    false,
                                    cronCheckpoint,
                                    save = { true },
                                )
                            }
                        val card: Part.Approval =
                            withTimeout(120_000L) {
                                var found: Part.Approval? = null
                                while (found == null) {
                                    found =
                                        cronTurn.parts
                                            .filterIsInstance<Part.Approval>()
                                            .firstOrNull { it.jobs.size == 3 && it.resolved == null }
                                    if (found == null) {
                                        if (readJob.isCompleted) {
                                            val done = readJob.await()
                                            error(
                                                "Turn finished without 3-job approval card: " +
                                                    "status=${done.status}, parts=${cronTurn.parts}",
                                            )
                                        }
                                        delay(100)
                                    }
                                }
                                found
                            }
                        assertEquals(listOf(1, 2, 3), card.jobs.map { it.index })
                        val respondStatus =
                            cronConn.respondNativeApproval(
                                cronAttached.sessionId,
                                cronStream.generation,
                                card,
                                "once",
                                include = listOf(1, 3),
                            )
                        assertEquals(NativePromptStatus.Resolved, respondStatus)
                        val cronCompletion = withTimeout(120_000L) { readJob.await() }
                        assertEquals("completed", cronCompletion.status)
                        assertTrue(
                            "Expected attributed schedule_outcome note naming saved jobs in turn.parts, got ${cronTurn.parts}",
                            cronTurn.parts.any {
                                it is Part.Note && it.text.contains("每日晨报") && it.text.contains("晚间复盘")
                            },
                        )
                    } finally {
                        cronConn.close()
                    }
                } finally {
                    cronChannel.cancel()
                    cronSocket.close()
                }
                val jobsReq =
                    Request
                        .Builder()
                        .url("$base/api/cron/jobs?profile=default")
                        .header("X-Hermes-Gateway-Ticket", worker.grant(false))
                        .build()
                val jobs =
                    transport.newCall(jobsReq).execute().use { resp ->
                        val body = resp.body.string()
                        assertEquals("GET /api/cron/jobs?profile=default failed: $body", 200, resp.code)
                        val arr =
                            if (body.trimStart().startsWith("[")) {
                                JSONArray(body)
                            } else {
                                JSONObject(body).optJSONArray("jobs") ?: JSONArray()
                            }
                        assertEquals("Expected exact 2 cron jobs, got ${arr.length()}: $body", 2, arr.length())
                        (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    }
                val jobIds = jobs.mapNotNull { it.optString("id").takeIf(String::isNotBlank) }
                assertEquals(2, jobIds.size)
                assertEquals(2, jobIds.toSet().size)
                val jobNames = jobs.mapNotNull { it.optString("name").takeIf(String::isNotBlank) }.toSet()
                assertEquals(setOf("每日晨报", "晚间复盘"), jobNames)
            } finally {
                worker.close()
                transport.connectionPool.evictAll()
                transport.dispatcher.executorService.shutdown()
                withTimeout(60_000L) { while (!worker.idle()) delay(200) }
                Files.walk(isolated.toPath()).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
}
