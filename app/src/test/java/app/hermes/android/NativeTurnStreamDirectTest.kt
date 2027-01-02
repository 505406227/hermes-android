package app.hermes.android

import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeTurnStreamDirectTest {
    private fun event(
        seq: Long,
        type: String,
        payload: JSONObject = JSONObject(),
        sessionId: String = "session-1",
        epoch: String = "epoch-1",
        admissionId: String = "admission-1",
        generation: Long? = 7L,
    ): NativeEvent = NativeEvent(type, sessionId, seq, epoch, admissionId, generation, payload)

    private fun eventJson(
        seq: Long,
        type: String,
        payload: JSONObject = JSONObject(),
        sessionId: String = "session-1",
        epoch: String = "epoch-1",
        admissionId: String = "admission-1",
        generation: Long? = 7L,
    ): JSONObject =
        JSONObject()
            .put("type", type)
            .put("session_id", sessionId)
            .put("seq", seq)
            .put("replay_epoch", epoch)
            .put("admission_id", admissionId)
            .put("payload", payload)
            .apply {
                if (generation != null) put("execution_generation", generation)
            }

    private fun approvalPayload(
        promptId: String,
        generation: Long = 7L,
    ): JSONObject =
        JSONObject()
            .put("prompt_id", promptId)
            .put("command", "echo safe")
            .put("choices", JSONArray().put("once").put("deny"))
            .put("execution_generation", generation)

    private fun clarifyPayload(
        promptId: String,
        generation: Long = 7L,
    ): JSONObject =
        JSONObject()
            .put("prompt_id", promptId)
            .put("question", "Proceed?")
            .put("choices", JSONArray().put("Yes").put("No"))
            .put("execution_generation", generation)

    private fun snapshot(
        lastSequence: Long = 6L,
        prompts: JSONArray = JSONArray(),
    ): JSONObject =
        JSONObject()
            .put("session_id", "session-1")
            .put("replay_epoch", "epoch-1")
            .put("last_sequence", lastSequence)
            .put("subscription_id", "subscription-session-1")
            .put("execution_generation", 7L)
            .put("prompts", prompts)

    private suspend fun scriptedConnection(
        snapshotReply: JSONObject,
        receiptReply: JSONObject,
        terminalReceiptReply: JSONObject = receiptReply,
        replayReply: JSONObject,
    ): NativeGatewayConnection {
        val transport =
            NativeGatewaySocket(
                rpcTimeoutMillis = 1_000L,
                onUnused = NativeGatewaySocket::close,
                profile = "default",
            )
        val handshake = Request.Builder().url("http://localhost/").build()
        val socket =
            object : WebSocket {
                override fun request(): Request = handshake

                override fun queueSize(): Long = 0L

                override fun send(bytes: ByteString): Boolean = false

                override fun close(
                    code: Int,
                    reason: String?,
                ): Boolean = true

                override fun cancel() = Unit

                override fun send(text: String): Boolean {
                    val request = JSONObject(text)
                    val method = request.getString("method")
                    val includeResult =
                        method == "prompt.receipt" &&
                            request.getJSONObject("params").optBoolean("include_result")
                    val result =
                        when (method) {
                            "session.resume" -> snapshotReply
                            "session.detach" -> JSONObject().put("detached", true)
                            "prompt.receipt" -> if (includeResult) terminalReceiptReply else receiptReply
                            "session.events.since" -> replayReply
                            else -> JSONObject()
                        }
                    val ack =
                        JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("id", request.get("id"))
                            .put("result", result)
                    transport.onMessage(this, ack.toString())
                    return true
                }
            }
        val response =
            Response
                .Builder()
                .request(handshake)
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .header("Sec-WebSocket-Protocol", "hermes-gateway-v1")
                .build()
        transport.onOpen(socket, response)
        transport.onMessage(
            socket,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put(
                    "params",
                    JSONObject()
                        .put("type", "gateway.ready")
                        .put("payload", JSONObject().put("session_authority", true)),
                ).toString(),
        )
        return transport.acquire(receivePrompts = true)
    }

    @Test
    fun applyDeduplicatesAndIgnoresStaleOrForeignEvents() {
        val turn = LiveTurn()
        val stream =
            NativeTurnStream(NativeCheckpoint("epoch-1", 10L, "admission-1")).also {
                it.bind("admission-1", 7L)
                turn.native = it
            }

        // Duplicate and out-of-order sequences never mutate state or move sequence backward.
        assertNull(stream.apply(turn, "session-1", event(10L, "message.delta", JSONObject().put("text", "dup"))))
        assertNull(stream.apply(turn, "session-1", event(9L, "message.delta", JSONObject().put("text", "old"))))
        assertEquals(10L, stream.sequence)
        assertTrue(turn.parts.isEmpty())

        // Wrong sessionId or replay_epoch are ignored without advancing sequence.
        assertNull(
            stream.apply(
                turn,
                "session-1",
                event(11L, "message.delta", JSONObject().put("text", "wrong-session"), sessionId = "session-2"),
            ),
        )
        assertNull(
            stream.apply(
                turn,
                "session-1",
                event(12L, "message.delta", JSONObject().put("text", "wrong-epoch"), epoch = "epoch-2"),
            ),
        )
        assertEquals(10L, stream.sequence)
        assertTrue(turn.parts.isEmpty())

        // Foreign admission or generation advances sequence past the unrelated row without rendering.
        assertNull(
            stream.apply(
                turn,
                "session-1",
                event(11L, "message.delta", JSONObject().put("text", "other-adm"), admissionId = "admission-2"),
            ),
        )
        assertNull(
            stream.apply(
                turn,
                "session-1",
                event(12L, "message.delta", JSONObject().put("text", "other-gen"), generation = 8L),
            ),
        )
        assertEquals(12L, stream.sequence)
        assertTrue(turn.parts.isEmpty())

        // Valid higher-sequence delta applies cleanly.
        assertNull(stream.apply(turn, "session-1", event(13L, "message.delta", JSONObject().put("text", "hello"))))
        assertEquals(13L, stream.sequence)
        assertEquals("hello", turn.streamedText)
    }

    @Test
    fun applyEnforcesReplayFreshnessAndHandlesTerminalAndMalformedEvents() {
        val turn = LiveTurn()
        val stream =
            NativeTurnStream(NativeCheckpoint("epoch-1", 4L, "admission-1")).also {
                it.bind("admission-1", 7L)
                turn.native = it
            }

        // Without promptSnapshot, direct apply uses fromReplay=true so prompts render without live arrival marks.
        assertNull(stream.apply(turn, "session-1", event(5L, "approval.request", approvalPayload("ap-old"))))
        assertNull(stream.apply(turn, "session-1", event(6L, "clarify.request", clarifyPayload("cl-old"))))
        assertTrue(turn.parts.any { it is Part.Approval && it.requestId == "ap-old" })
        assertTrue(turn.parts.any { it is Part.Clarify && it.requestId == "cl-old" })
        assertTrue(turn.livePromptArrivals.isEmpty())

        // After restorePrompts sets promptSnapshot cursor=6 for epoch-1, seq>6 marks live arrival (seq<=6 is dropped).
        stream.restorePrompts(
            turn,
            NativeAttachment(
                "session-1",
                "session-1",
                snapshot(lastSequence = 6L),
                NativeChatContract.SessionAuthority,
            ),
        )
        assertNull(stream.apply(turn, "session-1", event(7L, "approval.request", approvalPayload("ap-fresh"))))
        assertNull(stream.apply(turn, "session-1", event(8L, "clarify.request", clarifyPayload("cl-fresh"))))
        assertTrue(turn.livePromptArrivals.containsKey("approval:ap-fresh"))
        assertTrue(turn.livePromptArrivals.containsKey("clarify:cl-fresh"))

        assertNull(
            stream.apply(
                turn,
                "session-1",
                event(
                    9L,
                    "approval.settled",
                    JSONObject().put("prompt_id", "ap-fresh").put("execution_generation", 7L),
                ),
            ),
        )
        assertNull(
            stream.apply(
                turn,
                "session-1",
                event(
                    10L,
                    "clarify.settled",
                    JSONObject().put("prompt_id", "cl-fresh").put("execution_generation", 7L),
                ),
            ),
        )
        assertNotNull(
            turn.parts
                .filterIsInstance<Part.Approval>()
                .single { it.requestId == "ap-fresh" }
                .resolved,
        )
        assertNotNull(
            turn.parts
                .filterIsInstance<Part.Clarify>()
                .single { it.requestId == "cl-fresh" }
                .resolved,
        )

        // Blank and malformed events are safely ignored.
        assertNull(stream.apply(turn, "session-1", NativeEvent.read(JSONObject())))
        assertNull(stream.apply(turn, "session-1", event(11L, "", JSONObject())))
        assertNull(stream.apply(turn, "session-1", event(12L, "unknown.event", JSONObject())))
        assertNull(stream.apply(turn, "session-1", event(13L, "message.delta", JSONObject())))
        assertNull(
            stream.apply(turn, "session-1", event(14L, "message.complete", JSONObject().put("outcome", "bogus"))),
        )

        // Terminal states return exact normalized completion status and persisted row IDs.
        val done =
            requireNotNull(
                stream.apply(
                    turn,
                    "session-1",
                    event(
                        15L,
                        "message.complete",
                        JSONObject()
                            .put("outcome", "completed")
                            .put("text", "final answer")
                            .put(
                                "persisted_turn",
                                JSONObject()
                                    .put("user_row_id", 101L)
                                    .put("final_assistant_row_id", 102L)
                                    .put("row_ids", JSONArray().put(101L).put(102L)),
                            ),
                    ),
                ),
            )
        assertEquals("completed", done.status)
        assertEquals(101L, done.userRowId)
        assertEquals(102L, done.assistantRowId)
        assertEquals(listOf(101L, 102L), done.persistedRowIds)

        // Unbound stream accepts cancelled completion with null generation.
        val unboundTurn = LiveTurn()
        val unbound = NativeTurnStream(NativeCheckpoint("epoch-1", 0L, "admission-cancel"))
        val cancelled =
            unbound.apply(
                unboundTurn,
                "session-1",
                event(
                    1L,
                    "message.complete",
                    JSONObject().put("outcome", "cancelled"),
                    admissionId = "admission-cancel",
                    generation = null,
                ),
            )
        assertEquals("cancelled", cancelled?.status)
    }

    @Test
    fun replaySkipsDuplicatesAndGuardsPromptFreshness() =
        runTest {
            val replayEvents =
                JSONArray()
                    .put(eventJson(2L, "message.delta", JSONObject().put("text", "dup")))
                    .put(eventJson(5L, "approval.request", approvalPayload("ap-before-cursor")))
                    .put(eventJson(7L, "clarify.request", clarifyPayload("cl-after-cursor")))
                    .put(eventJson(8L, "message.delta", JSONObject().put("text", "replayed")))
                    .put(
                        eventJson(
                            9L,
                            "message.complete",
                            JSONObject().put("outcome", "completed").put("text", "replayed"),
                        ),
                    )
            val receipt =
                JSONObject()
                    .put("status", "running")
                    .put("admission_id", "admission-1")
                    .put("replay_epoch", "epoch-1")
                    .put("execution_generation", 7L)
                    .put("ref", JSONObject().put("session_id", "session-1"))
            val link =
                scriptedConnection(
                    snapshotReply = snapshot(lastSequence = 6L),
                    receiptReply = receipt,
                    replayReply = JSONObject().put("events", replayEvents).put("replay_epoch", "epoch-1"),
                )
            val attached = attachNative(link, "session-1", "sub-1")
            val turn = LiveTurn()
            val stream = NativeTurnStream(NativeCheckpoint("epoch-1", 2L, "admission-1")).also { turn.native = it }
            var truncatedCalled = false

            val completion =
                stream.observeAttached(
                    connection = link,
                    attached = attached,
                    turn = turn,
                    onReplayTruncated = { truncatedCalled = true },
                    save = { true },
                )

            assertFalse(truncatedCalled)
            assertFalse(stream.replayIncomplete)
            assertEquals("completed", completion.status)
            assertEquals("replayed", turn.streamedText)
            assertEquals(9L, stream.sequence)
            assertFalse(turn.parts.any { it is Part.Approval && it.requestId == "ap-before-cursor" })
            assertTrue(turn.parts.any { it is Part.Clarify && it.requestId == "cl-after-cursor" })
            assertFalse(turn.livePromptArrivals.containsKey("approval:ap-before-cursor"))
            assertTrue(turn.livePromptArrivals.containsKey("clarify:cl-after-cursor"))
        }

    @Test
    fun malformedReplayEntryTriggersFailClosedTruncationGapAndCompletesFromReceipt() =
        runTest {
            val replayEvents =
                JSONArray()
                    .put("malformed-non-object")
                    .put(eventJson(7L, "message.delta", JSONObject().put("text", "should-not-apply")))
            val terminalReceipt =
                JSONObject()
                    .put("status", "terminal")
                    .put("outcome", "completed")
                    .put("admission_id", "admission-1")
                    .put("replay_epoch", "epoch-1")
                    .put("execution_generation", 7L)
                    .put("ref", JSONObject().put("session_id", "session-1"))
                    .put("result", JSONObject().put("final_response", "from-malformed-gap-receipt"))
            val link =
                scriptedConnection(
                    snapshotReply = snapshot(lastSequence = 6L),
                    receiptReply = terminalReceipt,
                    terminalReceiptReply = terminalReceipt,
                    replayReply = JSONObject().put("events", replayEvents).put("replay_epoch", "epoch-1"),
                )
            val attached = attachNative(link, "session-1", "sub-malformed")
            val turn = LiveTurn()
            val stream = NativeTurnStream(NativeCheckpoint("epoch-1", 2L, "admission-1")).also { turn.native = it }
            var truncatedCalled = false

            val completion =
                stream.observeAttached(
                    connection = link,
                    attached = attached,
                    turn = turn,
                    onReplayTruncated = { truncatedCalled = true },
                    save = { true },
                )

            assertTrue(truncatedCalled)
            assertTrue(stream.replayIncomplete)
            assertEquals("epoch-1", stream.epoch)
            assertEquals(6L, stream.sequence)
            assertEquals("completed", completion.status)
            assertEquals("from-malformed-gap-receipt", turn.streamedText)
        }

    @Test
    fun truncatedReplayMarksGapResetsWatermarkAndCompletesFromTerminalReceipt() =
        runTest {
            val runningOrTerminal =
                JSONObject()
                    .put("status", "terminal")
                    .put("outcome", "completed")
                    .put("admission_id", "admission-1")
                    .put("replay_epoch", "epoch-2")
                    .put("execution_generation", 7L)
                    .put("ref", JSONObject().put("session_id", "session-1"))
                    .put("result", JSONObject().put("final_response", "from-receipt"))
            val snap =
                JSONObject()
                    .put("session_id", "session-1")
                    .put("replay_epoch", "epoch-2")
                    .put("last_sequence", 42L)
                    .put("subscription_id", "subscription-session-1")
                    .put("execution_generation", 7L)
            val link =
                scriptedConnection(
                    snapshotReply = snap,
                    receiptReply = runningOrTerminal,
                    terminalReceiptReply = runningOrTerminal,
                    replayReply = JSONObject().put("truncated", true).put("snapshot_required", true),
                )
            val attached = attachNative(link, "session-1", "sub-2")
            val turn = LiveTurn()
            val stream = NativeTurnStream(NativeCheckpoint("epoch-1", 3L, "admission-1")).also { turn.native = it }
            var truncatedCalled = false

            val completion =
                stream.observeAttached(
                    connection = link,
                    attached = attached,
                    turn = turn,
                    onReplayTruncated = { truncatedCalled = true },
                    save = { true },
                )

            assertTrue(truncatedCalled)
            assertTrue(stream.replayIncomplete)
            assertEquals("epoch-2", stream.epoch)
            assertEquals(42L, stream.sequence)
            assertEquals("completed", completion.status)
            assertEquals("from-receipt", turn.streamedText)
        }
}
