package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayCoalescingCompatTest {
    private val epoch = "a".repeat(32)
    private val sessionId = "s1"
    private val profile = "work"
    private val target = NativeSubagentTarget(subagentId = "sub-1")
    private val relayEvent = RelayEvent("0".repeat(64), sessionId, "clarify", 1, 10, 110)

    private fun subagentFeed(
        initialSeq: Long = 10L,
        delivered: MutableList<NativeEvent> = mutableListOf(),
    ): NativeSubagentFeed =
        NativeSubagentFeed(
            sessionId = sessionId,
            initialCursor = NativeSubagentCursor(epoch, initialSeq),
            tracked = { setOf(target) },
            onEvent = { delivered += it },
            onCursor = {},
            onSnapshot = {},
        )

    private fun frame(
        seq: Long,
        type: String,
        payload: JSONObject = JSONObject(),
        frameEpoch: String = epoch,
    ): JSONObject =
        JSONObject()
            .put("type", type)
            .put("session_id", sessionId)
            .put("profile", profile)
            .put("authority_epoch", 7)
            .put("admission_id", "job")
            .put("execution_generation", 3)
            .put("replay_epoch", frameEpoch)
            .put("seq", seq)
            .put("payload", payload)

    private fun deltaFrame(
        seq: Long,
        text: Any = "chunk",
        type: String = "message.delta",
    ): JSONObject = frame(seq, type, JSONObject().put("text", text))

    private fun terminalFrame(
        seq: Long,
        chunk: Any = "out\n",
    ): JSONObject = frame(seq, "agent.terminal.output", JSONObject().put("chunk", chunk))

    private fun completeSubagentFrame(seq: Long): JSONObject = frame(seq, "subagent.complete", JSONObject().put("subagent_id", "sub-1"))

    private fun clarifyFrame(
        seq: Long,
        deadlineAt: Double = 110.0,
    ): JSONObject =
        frame(
            seq,
            "clarify.request",
            JSONObject()
                .put("kind", "clarify")
                .put("prompt_id", "p1")
                .put("execution_generation", 3)
                .put("deadline_at", deadlineAt),
        )

    private fun replayEnvelope(
        latestSeq: Long,
        events: JSONArray,
        truncated: Boolean = false,
        snapshotRequired: Boolean = false,
        replyEpoch: String = epoch,
    ): JSONObject =
        JSONObject()
            .put("open_requests", JSONArray())
            .put("latest_seq", latestSeq)
            .put("epoch", replyEpoch)
            .put("replay_epoch", replyEpoch)
            .put("truncated", truncated)
            .put("snapshot_required", snapshotRequired)
            .put("count", events.length())
            .put("events", events)

    @Test
    fun subagentPollAcceptsV112CoalescedDeltaReplayAndDeliversCompletion() =
        runBlocking {
            val delivered = mutableListOf<NativeEvent>()
            val feed = subagentFeed(initialSeq = 10L, delivered = delivered)
            val events =
                JSONArray()
                    .put(deltaFrame(seq = 12L, text = "ab"))
                    .put(completeSubagentFrame(seq = 13L))
            val matched =
                feed.pollChildren(
                    profile = profile,
                    read = { _, _ -> replayEnvelope(13L, events) },
                    roster = { JSONObject().put("subagents", JSONArray()) },
                )
            assertTrue(matched)
            assertEquals(13L, feed.cursor.sequence)
            assertEquals(listOf("subagent.complete"), delivered.map { it.type })
        }

    @Test
    fun subagentPollAcceptsContiguousV111ReplayAndReasoningOrTerminalCoalescing() =
        runBlocking {
            val delivered = mutableListOf<NativeEvent>()
            val feed = subagentFeed(initialSeq = 10L, delivered = delivered)
            val contiguous =
                JSONArray()
                    .put(deltaFrame(seq = 11L, text = "a"))
                    .put(deltaFrame(seq = 12L, text = "b"))
                    .put(completeSubagentFrame(seq = 13L))
            assertTrue(
                feed.pollChildren(
                    profile = profile,
                    read = { _, _ -> replayEnvelope(13L, contiguous) },
                    roster = { JSONObject().put("subagents", JSONArray()) },
                ),
            )
            assertEquals(13L, feed.cursor.sequence)

            val feed2 = subagentFeed(initialSeq = 10L)
            val mixed =
                JSONArray()
                    .put(deltaFrame(seq = 14L, text = "think", type = "reasoning.delta"))
                    .put(terminalFrame(seq = 18L, chunk = "ls"))
                    .put(completeSubagentFrame(seq = 19L))
            assertTrue(
                feed2.pollChildren(
                    profile = profile,
                    read = { _, _ -> replayEnvelope(19L, mixed) },
                    roster = { JSONObject().put("subagents", JSONArray()) },
                ),
            )
            assertEquals(19L, feed2.cursor.sequence)
        }

    @Test
    fun subagentReplayRejectsRealGapsNonCoalescableTypesMalformedDeltasAndLiveJumps() {
        // Real gap on non-delta record.
        val gapRecord = runCatching { subagentFeed(10L).replay(JSONArray().put(completeSubagentFrame(13L))) }
        assertTrue(gapRecord.exceptionOrNull() is NativeReconnectNeeded)

        // thinking.delta is explicitly non-coalescable upstream.
        val thinkingGap =
            runCatching {
                subagentFeed(10L).replay(JSONArray().put(deltaFrame(12L, text = "spin", type = "thinking.delta")))
            }
        assertTrue(thinkingGap.exceptionOrNull() is NativeReconnectNeeded)

        // Malformed message.delta with non-string text must not skip sequences.
        val badDelta = runCatching { subagentFeed(10L).replay(JSONArray().put(deltaFrame(12L, text = 123))) }
        assertTrue(badDelta.exceptionOrNull() is NativeReconnectNeeded)

        // Malformed terminal delta missing chunk string must not skip sequences.
        val badTerminal = runCatching { subagentFeed(10L).replay(JSONArray().put(terminalFrame(12L, chunk = 42))) }
        assertTrue(badTerminal.exceptionOrNull() is NativeReconnectNeeded)

        // Live accept() stays strictly contiguous even for message.delta.
        val liveJump = runCatching { subagentFeed(10L).accept(NativeEvent.read(deltaFrame(12L, text = "ab"))) }
        assertTrue(liveJump.exceptionOrNull() is NativeReconnectNeeded)
    }

    @Test
    fun subagentPollFailsClosedOnTrailingGapAndRealignsOnTruncatedOrCrossEpoch() =
        runBlocking {
            val trailingGap =
                runCatching {
                    subagentFeed(10L).pollChildren(
                        profile = profile,
                        read = { _, _ -> replayEnvelope(15L, JSONArray().put(completeSubagentFrame(11L))) },
                        roster = { JSONObject().put("subagents", JSONArray()) },
                    )
                }
            assertTrue(trailingGap.exceptionOrNull() is NativeReconnectNeeded)

            // #891: out-of-bounds terminal event after latest_seq=12 must deliver nothing and leave cursor at 10.
            val overBoundDelivered = mutableListOf<NativeEvent>()
            val overBoundFeed = subagentFeed(10L, delivered = overBoundDelivered)
            val overBound =
                runCatching {
                    overBoundFeed.pollChildren(
                        profile = profile,
                        read = { _, _ ->
                            replayEnvelope(
                                12L,
                                JSONArray()
                                    .put(deltaFrame(seq = 12L, text = "ok"))
                                    .put(completeSubagentFrame(seq = 13L)),
                            )
                        },
                        roster = { JSONObject().put("subagents", JSONArray()) },
                    )
                }
            assertTrue(overBound.exceptionOrNull() is NativeReconnectNeeded)
            assertTrue(overBoundDelivered.isEmpty())
            assertEquals(10L, overBoundFeed.cursor.sequence)

            // #891: mismatched count or out-of-order window must fail closed with zero delivery.
            val badCountDelivered = mutableListOf<NativeEvent>()
            val badCountFeed = subagentFeed(10L, delivered = badCountDelivered)
            val badCount =
                runCatching {
                    badCountFeed.pollChildren(
                        profile = profile,
                        read = { _, _ ->
                            replayEnvelope(12L, JSONArray().put(deltaFrame(seq = 12L, text = "ok"))).put("count", 2)
                        },
                        roster = { JSONObject().put("subagents", JSONArray()) },
                    )
                }
            assertTrue(badCount.exceptionOrNull() is NativeTurnUnconfirmed)
            assertTrue(badCountDelivered.isEmpty())
            assertEquals(10L, badCountFeed.cursor.sequence)

            val foreignDelivered = mutableListOf<NativeEvent>()
            val foreignFeed = subagentFeed(10L, delivered = foreignDelivered)
            val foreignEvent = completeSubagentFrame(seq = 12L).put("session_id", "other-session")
            val foreign =
                runCatching {
                    foreignFeed.pollChildren(
                        profile = profile,
                        read = { _, _ ->
                            replayEnvelope(12L, JSONArray().put(deltaFrame(seq = 11L, text = "ok")).put(foreignEvent))
                        },
                        roster = { JSONObject().put("subagents", JSONArray()) },
                    )
                }
            assertTrue(foreign.exceptionOrNull() is NativeTurnUnconfirmed)
            assertTrue(foreignDelivered.isEmpty())
            assertEquals(10L, foreignFeed.cursor.sequence)

            val truncatedFeed = subagentFeed(10L)
            assertFalse(
                truncatedFeed.pollChildren(
                    profile = profile,
                    read = { _, _ -> replayEnvelope(20L, JSONArray(), truncated = true) },
                    roster = { JSONObject().put("subagents", JSONArray()) },
                ),
            )
            assertEquals(20L, truncatedFeed.cursor.sequence)

            val otherEpoch = "b".repeat(32)
            val epochFeed = subagentFeed(10L)
            assertFalse(
                epochFeed.pollChildren(
                    profile = profile,
                    read = { _, _ -> replayEnvelope(5L, JSONArray(), replyEpoch = otherEpoch) },
                    roster = { JSONObject().put("subagents", JSONArray()) },
                ),
            )
            assertEquals(NativeSubagentCursor(otherEpoch, 5L), epochFeed.cursor)
        }

    @Test
    fun relayReplayedQuestionAcceptsV112CoalescedAndV111ContiguousAndRejectsBadShapes() {
        // v1.1.2 coalesced replay.
        val coalesced = JSONArray().put(deltaFrame(seq = 1500L, text = "reply")).put(clarifyFrame(seq = 1501L))
        assertEquals(
            "clarify:p1",
            replayEnvelope(1501L, coalesced).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )

        // v1.1.1 contiguous replay.
        val contiguous = JSONArray().put(deltaFrame(seq = 11L, text = "hi")).put(clarifyFrame(seq = 12L))
        assertEquals(
            "clarify:p1",
            replayEnvelope(12L, contiguous).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )

        // Real gap before clarify.request.
        assertNull(
            replayEnvelope(13L, JSONArray().put(clarifyFrame(seq = 13L)))
                .replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )

        // Trailing gap (prevSeq != latest).
        assertNull(
            replayEnvelope(1505L, coalesced).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )

        // Expired deadline.
        val expired = JSONArray().put(deltaFrame(seq = 1500L, text = "reply")).put(clarifyFrame(seq = 1501L, deadlineAt = 99.0))
        assertNull(
            replayEnvelope(1501L, expired).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )

        // Cross-epoch.
        assertNull(
            replayEnvelope(1501L, coalesced, replyEpoch = "b".repeat(32))
                .replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )

        // Truncated.
        assertNull(
            replayEnvelope(1501L, coalesced, truncated = true).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )

        // Malformed delta payload (non-string, null, missing).
        val malformed = JSONArray().put(deltaFrame(seq = 1500L, text = JSONObject())).put(clarifyFrame(seq = 1501L))
        assertNull(
            replayEnvelope(1501L, malformed).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )
        val nullText = JSONArray().put(deltaFrame(seq = 1500L, text = JSONObject.NULL)).put(clarifyFrame(seq = 1501L))
        assertNull(
            replayEnvelope(1501L, nullText).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )
        val missingText = JSONArray().put(frame(seq = 1500L, type = "reasoning.delta")).put(clarifyFrame(seq = 1501L))
        assertNull(
            replayEnvelope(1501L, missingText).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )

        // Gap after a coalesced delta, thinking.delta gap, duplicate, out-of-order, and rowSeq > latest.
        val gapAfterDelta = JSONArray().put(deltaFrame(seq = 1500L, text = "ok")).put(clarifyFrame(seq = 1502L))
        assertNull(
            replayEnvelope(1502L, gapAfterDelta).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )
        val thinkingJump = JSONArray().put(deltaFrame(seq = 1500L, text = "spin", type = "thinking.delta")).put(clarifyFrame(seq = 1501L))
        assertNull(
            replayEnvelope(1501L, thinkingJump).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )
        val duplicateSeq = JSONArray().put(deltaFrame(seq = 12L, text = "a")).put(deltaFrame(seq = 12L, text = "b")).put(clarifyFrame(13L))
        assertNull(
            replayEnvelope(13L, duplicateSeq).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )
        val outOfOrder = JSONArray().put(deltaFrame(seq = 15L, text = "a")).put(deltaFrame(seq = 14L, text = "b")).put(clarifyFrame(16L))
        assertNull(
            replayEnvelope(16L, outOfOrder).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )
        val pastLatest = JSONArray().put(deltaFrame(seq = 1500L, text = "ok")).put(clarifyFrame(seq = 1502L))
        assertNull(
            replayEnvelope(1501L, pastLatest).replayedQuestion(profile, relayEvent, epoch, from = 10L, now = 100.0),
        )
    }
}
