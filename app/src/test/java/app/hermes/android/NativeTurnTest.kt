package app.hermes.android

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeTurnTest {
    private val zhRes = TestXmlResources.resourcesFor(HermesLocale.ZH_CN)
    private val turn = LiveTurn()
    private val stream =
        NativeTurnStream(NativeCheckpoint("epoch-1", 4L, "admission-1")).also {
            it.bind("admission-1", 7L)
            turn.native = it
        }

    private fun apply(
        seq: Long,
        type: String,
        payload: JSONObject = JSONObject(),
        session: String = "session-1",
        epoch: String = "epoch-1",
        admission: String = "admission-1",
        generation: Long? = 7L,
    ): NativeCompletion? =
        stream.apply(
            turn,
            "session-1",
            NativeEvent(type, session, seq, epoch, admission, generation, payload),
        )

    private fun stamped(
        text: String,
        segment: Int,
        offset: Int? = null,
        id: String = "t",
    ) = JSONObject()
        .put("turn_id", id)
        .put("segment", segment)
        .put("text", text)
        .put("offset", offset)

    @Test
    fun storageWarningKeepsTheAnswerButDoesNotDrainTheNextInput() {
        val payload =
            JSONObject()
                .put("status", "completed")
                .put("text", "请保留这段文字")
                .put("unsaved", "locked")
                .put("warning", "private server details")
        val end = requireNotNull(apply(5, "message.complete", payload))
        assertEquals(ReplyStorageIssue.Unsaved, end.storageIssue)
        assertNull(end.assistantRowId)
        assertEquals("请保留这段文字", turn.streamedText)
        assertEquals(
            ReplyStorageIssue.Unsaved.notice,
            turn.parts
                .filterIsInstance<Part.Note>()
                .single()
                .text,
        )
        assertFalse(turn.parts.toString().contains("private server details"))
        val queue = ComposerQueue(entries = listOf(QueuedPrompt("q2", "继续")))
        assertEquals(queue.copy(paused = true), queue.afterCompletion(end, "q1"))
        assertEquals(queue, queue.afterCompletion(NativeCompletion("completed"), "q1"))
    }

    @Test
    fun diskFullWithACommittedReplyMeansOnlySettlementWasLost() {
        val payload =
            JSONObject()
                .put("status", "completed")
                .put("text", "已保存的正文")
                .put("failure_reason", "disk_full")
                .put("persisted_turn", JSONObject().put("final_assistant_row_id", 98))
        val end = requireNotNull(apply(5, "message.complete", payload))
        assertEquals(98L, end.assistantRowId)
        assertEquals(ReplyStorageIssue.Settlement, end.storageIssue)
        assertEquals("", end.error)
        assertEquals(
            ReplyStorageIssue.Settlement.notice,
            turn.parts
                .filterIsInstance<Part.Note>()
                .single()
                .text,
        )
        assertNull(JSONObject().put("warning", "other").replyStorageIssue(null))
        assertNull(JSONObject().put("failure_reason", "timeout").replyStorageIssue(null))
    }

    @Test
    fun receiptAfterAGapCarriesStorageEvidenceWithoutReplayingThePrompt() {
        val receipt =
            JSONObject()
                .put("admission_id", "admission-1")
                .put("status", "terminal")
                .put("outcome", "completed")
                .put("ref", JSONObject().put("session_id", "session-1"))
                .put("result", JSONObject().put("storage_warning", "untrusted path").put("final_response", "原文"))
        val end = stream.completeFromReceipt(turn, "session-1", receipt)
        assertEquals(ReplyStorageIssue.DiskFull, end.storageIssue)
        assertEquals("原文", turn.streamedText)
        assertEquals(
            ReplyStorageIssue.DiskFull.notice,
            turn.parts
                .filterIsInstance<Part.Note>()
                .single()
                .text,
        )
        assertFalse(turn.parts.toString().contains("untrusted"))
    }

    @Test
    fun detachedTurnOnlyChecksItsRecordedAdmissionAndRestoresExplicitQuestions() =
        runTest {
            val frames = mutableListOf<JSONObject>()
            val incoming =
                JSONObject()
                    .put("status", "unknown")
                    .put("execution_generation", 7L)
                    .put("admission_id", "admission-1")
                    .put("ref", JSONObject().put("session_id", "session-1"))
            val terminal =
                JSONObject(incoming.toString())
                    .put("status", "terminal")
                    .put("outcome", "completed")
                    .put("result", JSONObject().put("final_response", "已完成"))
            val link = scriptedAuthorityConnection(incoming, frames = frames, checkReply = terminal)
            val attached = attachNative(link, "session-1", "sub")
            val question =
                JSONObject()
                    .put("execution_generation", 7)
                    .put("prompt_id", "restored-q")
                    .put("kind", "clarify")
                    .put("question", "继续吗？")
                    .put("restored", true)
            val approval =
                JSONObject()
                    .put("execution_generation", 7)
                    .put("prompt_id", "old-p")
                    .put("kind", "approval")
                    .put("command", "inspect")
                    .put("choices", JSONArray(listOf("once", "deny")))
            attached.snapshot
                .put("pending", JSONArray().put(incoming))
                .put("prompts", JSONArray().put(approval).put(question))
                .put("replay_epoch", "after-restart")
                .put("last_sequence", 2L)
            assertNull(attached.heldTurn("another", 7))
            assertNull(attached.heldTurn("admission-1", 6))
            assertNull(attached.copy(sessionId = "other").heldTurn("admission-1", 7))
            assertNull(requireNotNull(attached.heldTurn("admission-1", 7)).checkAfter)
            val window = JSONObject().put("remaining_s", 10).put("check_deadline_at", 12).put("first_detected_at", 2)
            incoming.put("detached_hold", window)
            assertEquals(11_000L, attached.heldTurn("admission-1", 7, now = 1_000)?.checkAfter)
            requireNotNull(attached.heldTurn("admission-1", 7)).recheck(link)
            window.put("remaining_s", 0)
            val saved = NativeCheckpoint("epoch-1", 4L, "admission-1", maybeAccepted = true)
            try {
                val result =
                    stream.read(link, attached, turn, "hello", "sub", true, saved, onLive = {
                        assertEquals("after-restart", stream.epoch)
                        assertEquals(2L, stream.sequence)
                        assertFalse(stream.canControl)
                        assertFalse(turn.parts.any { it is Part.Approval })
                        val prompt = turn.parts.filterIsInstance<Part.Clarify>().single()
                        assertTrue(stream.canAnswer(prompt))
                        assertFalse(stream.canAnswer(prompt.copy(restored = false)))
                        assertTrue(stream.reviewHeldTurn())
                    }, save = { true })
                assertEquals("completed", result.status)
                assertEquals("已完成", turn.streamedText)
                val methods = frames.map { it.getString("method") }.filterNot { it == "session.resume" }
                assertEquals(listOf("prompt.receipt", "prompt.recheck_detached_hold", "prompt.receipt"), methods)
                val params = frames.single { it.getString("method") == "prompt.recheck_detached_hold" }.getJSONObject("params")
                assertEquals("session-1", params.getString("session_id"))
                assertEquals("admission-1", params.getString("admission_id"))
                assertEquals(7L, params.getLong("execution_generation"))
            } finally {
                link.close()
            }
        }

    @Test
    fun restampedReplayDropsOnlyTheCoveredUtf16Prefix() {
        apply(5, "message.delta", stamped("先看🧶", 0, 0))
        val repeated = NativeEvent("message.delta", "session-1", 6, "epoch-1", "admission-1", 7, stamped("先看🧶", 0, 0))
        stream.apply(turn, "session-1", repeated) {}
        assertEquals("先看🧶", turn.streamedText)
        assertEquals(6L, stream.sequence)
        apply(7, "message.delta", stamped("🧶。", 0, 2))
        val seal = stamped("先看🧶。", 0).put("already_streamed", true)
        apply(8, "message.interim", seal)
        apply(9, "message.delta", stamped("好", 1, 0))
        apply(10, "message.start", JSONObject().put("turn_id", "t"))
        apply(11, "message.delta", stamped("先看🧶。", 0, 0))
        apply(12, "message.interim", seal)
        apply(13, "message.delta", stamped("好", 1, 1))
        assertEquals(listOf(Part.Interim("先看🧶。"), Part.Text("好好")), turn.parts)
        assertFalse(stream.replayIncomplete)
        apply(14, "message.complete", JSONObject().put("status", "completed").put("text", "好好"))
        assertEquals("好好", turn.streamedText)
    }

    @Test
    fun identicalCommentaryOfIndependentSegmentsIsRetainedAndLegacyDeltasStillAppend() {
        apply(5, "message.interim", stamped("进度", 0))
        apply(6, "message.interim", stamped("进度", 0))
        apply(7, "message.interim", stamped("进度", 1))
        apply(8, "message.interim", stamped("进度", 0, id = "other"))
        assertEquals(List(3) { Part.Interim("进度") }, turn.parts)
        apply(9, "message.delta", JSONObject().put("text", "哈"))
        apply(10, "message.delta", JSONObject().put("text", "哈"))
        assertEquals("哈哈", turn.streamedText)
    }

    @Test
    fun aMissingPrefixWaitsForTheAuthoritativeReplyAndAnUnrelatedFrameCannotConsumeItsCursor() {
        apply(5, "message.delta", stamped("外部", 0, 0), admission = "elsewhere")
        apply(6, "message.delta", stamped("开头", 0, 0))
        apply(7, "message.delta", stamped("尾", 0, 4))
        assertEquals("开头", turn.streamedText)
        assertTrue(stream.replayIncomplete)
        apply(8, "message.complete", JSONObject().put("status", "completed").put("text", "开头中间尾"))
        assertEquals("开头中间尾", turn.streamedText)
    }

    @Test
    fun loneSurrogateOffsetsAndMalformedFramesCannotGenerateBrokenText() {
        apply(5, "message.delta", stamped("甲🧶", 0, 0))
        apply(6, "message.delta", stamped("🧶乙", 0, 2))
        assertEquals("甲🧶", turn.streamedText)
        assertTrue(stream.replayIncomplete)
        apply(7, "message.complete", JSONObject().put("status", "completed").put("text", "甲🧶乙"))
        assertEquals("甲🧶乙", turn.streamedText)
    }

    @Test
    fun alreadyStreamedCommentaryIsStillVisibleOnceButExcludedFromTheFinalAnswer() {
        fun text(value: String) = JSONObject().put("text", value)
        apply(5, "message.delta", text("先去"))
        apply(6, "message.delta", text("核对。"))
        apply(7, "message.interim", text("先去核对。").put("already_streamed", true))
        assertEquals(listOf(Part.Interim("先去核对。")), turn.parts)
        assertEquals(0, turn.backlog)
        apply(8, "message.delta", text("核对完成。"))
        apply(9, "message.complete", text("核对完成。").put("status", "completed"))
        val reply = ChatMsg("assistant", turn.historyParts())
        assertEquals("核对完成。", turn.streamedText)
        assertEquals("核对完成。", reply.replyBodyForActions())
        assertEquals(1, turn.parts.filterIsInstance<Part.Interim>().size)
    }

    @Test
    fun persistedFinalAnswerExcludesTheCommentaryOfASeparateToolRequestEvenWithoutAnInterimFrame() {
        fun text(value: String) = JSONObject().put("text", value)
        apply(5, "message.delta", text("稍等。"))
        apply(6, "message.delta", JSONObject().put("text", JSONObject.NULL))
        apply(7, "tool.start", JSONObject().put("tool_id", "call7").put("name", "read"))
        apply(8, "tool.complete", JSONObject().put("tool_id", "call7").put("name", "read").put("result", "ok"))
        apply(9, "message.delta", text("最后的答复。"))
        val persisted = JSONObject().put("user_row_id", 1L).put("final_assistant_row_id", 4L)
        apply(10, "message.complete", text("最后的答复。").put("status", "completed").put("persisted_turn", persisted))
        val immediate = ChatMsg("assistant", turn.historyParts(), serverId = 4L)
        assertEquals("最后的答复。", immediate.replyBodyForActions())
        assertEquals(Part.Interim("稍等。"), immediate.parts.first())
        assertEquals(listOf("call7"), immediate.toolCallIds)
    }

    @Test
    fun persistedReplyAndClipboardHaveExactlyTheStoredOuterWhitespaceAfterAQuestion() {
        val answer = "    代码缩进\n    仍要保留  "
        apply(5, "tool.start", JSONObject().put("tool_id", "call7").put("name", "clarify"))
        apply(6, "tool.complete", JSONObject().put("tool_id", "call7").put("name", "clarify").put("result", "ok"))
        apply(7, "message.delta", stamped("\n\n$answer\n", 0, 0))
        turn.advance(turn.backlog)
        assertEquals(0, turn.backlog)
        val persisted = JSONObject().put("user_row_id", 1L).put("final_assistant_row_id", 4L)
        val complete = JSONObject().put("text", answer).put("status", "complete").put("persisted_turn", persisted)
        apply(8, "message.complete", complete)
        apply(8, "message.complete", complete)
        val row = ChatMsg("assistant", turn.historyParts())
        assertEquals(answer, row.replyBodyForActions())
        assertEquals(answer, turn.streamedText)
        assertEquals(1, row.parts.filterIsInstance<Part.Text>().size)
        assertEquals("A saved reply must not start typing again", 0, turn.backlog)
        assertEquals(answer.length, turn.displayedChars)
    }

    @Test
    fun finishingWhileReadingKeepsTheVisibleWordsAndTypesOnlyTheRemainder() {
        val read = "已核对 👩🏽‍💻\n第二行"
        val rest = "，这里还没读完。"
        val sent = "\n\n" + read.replace("\n", "\r\n")
        apply(5, "message.delta", stamped(sent + rest, 0, 0))
        turn.advance(sent.length)
        val answer = read + rest + "补回的尾句。"
        apply(6, "message.complete", JSONObject().put("status", "completed").put("text", answer))
        assertEquals(answer, turn.streamedText)
        assertEquals(read, answer.take(turn.displayedChars))
        assertEquals(answer.length - read.length, turn.backlog)
        turn.advance(1)
        assertEquals(read + "，", answer.take(turn.displayedChars))
    }

    @Test
    fun correctedOpeningInTheReceiptDoesNotEraseAFullyVisibleAnswer() {
        val body = "这部分已经读完。".repeat(40)
        apply(5, "message.delta", stamped("**结论**\n$body", 0, 0))
        turn.advance(turn.backlog)
        val answer = "结论\n$body"
        apply(6, "message.complete", JSONObject().put("status", "completed").put("text", answer))
        assertEquals(answer, turn.streamedText)
        assertEquals(0, turn.backlog)
        assertEquals(answer.length, turn.displayedChars)
    }

    @Test
    fun aToolRequestWithTextIsNotAnAnswerAfterRestartOrInAReference() {
        fun row(
            id: Int,
            role: String,
            value: String,
        ) = JSONObject().put("id", id).put("role", role).put("content", value)
        val rows =
            JSONArray()
                .put(row(1, "user", "请核对"))
                .put(row(2, "assistant", "稍等。").put("tool_calls", JSONArray().put(JSONObject().put("id", "call7"))))
                .put(row(3, "tool", "ok").put("tool_call_id", "call7").put("tool_name", "read"))
        val pending = mapHistory(readHistoryRows(rows))
        assertEquals(listOf(Part.Interim("稍等。")), pending[1].parts)
        assertNull(pending[1].replyBodyForActions())
        assertTrue(referenceExcerpts(pending).isEmpty())
        val finished = mapHistory(readHistoryRows(rows.put(row(4, "assistant", "最后的答复。").put("tool_calls", JSONArray()))))
        assertEquals("最后的答复。", finished.last().replyBodyForActions())
        assertEquals("最后的答复。", referenceExcerpts(finished).single().answer)
    }

    @Test
    fun interleavedForegroundFramesKeepEachReasonAndAnswerOnItsOwnSideOfTheCommand() {
        fun text(value: String) = JSONObject().put("text", value)
        apply(5, "reasoning.delta", text("前推理"))
        apply(6, "tool.start", JSONObject().put("tool_id", "C").put("name", "terminal"))
        apply(7, "tool.complete", JSONObject().put("tool_id", "C").put("name", "terminal").put("result", "done"))
        apply(8, "reasoning.delta", text("后推理"))
        apply(9, "message.delta", text("早期正文"))
        apply(10, "message.interim", text("操作说明"))
        apply(11, "message.delta", text("末段正文"))
        apply(12, "message.complete", text("早期正文末段正文补充").put("status", "completed"))
        assertEquals(
            listOf("前推理", "terminal", "后推理", "早期正文", "操作说明", "末段正文补充"),
            turn.parts.map {
                when (it) {
                    is Part.Reasoning -> it.text
                    is Part.Tool -> it.name
                    is Part.Interim -> it.text
                    is Part.Text -> it.text
                    else -> error("unexpected part")
                }
            },
        )
    }

    @Test
    fun reasoningFragmentsStayInOrderDuringReplayAndSurviveCompletion() {
        apply(5, "reasoning.delta", JSONObject().put("text", "计划"))
        apply(6, "reasoning.delta", JSONObject().put("text", " 核对"))
        // 断线后的 replay 与缓冲的 live 帧可能同时交付同一个 seq。
        apply(5, "reasoning.delta", JSONObject().put("text", "计划"))
        apply(6, "reasoning.delta", JSONObject().put("text", " 核对"))
        apply(7, "reasoning.delta", JSONObject().put("text", "别的会话"), session = "session-2")
        apply(7, "reasoning.delta", JSONObject().put("text", "过时代际"), generation = 6)
        apply(8, "agent.step")
        apply(9, "reasoning.delta", JSONObject().put("text", "第二段"))
        apply(10, "message.delta", JSONObject().put("text", "答"))
        apply(11, "reasoning.available", JSONObject().put("text", "回答"))
        val terminal =
            apply(
                12,
                "message.complete",
                JSONObject()
                    .put("status", "complete")
                    .put("text", "答案")
                    .put("reasoning", "终态不能覆盖分段")
                    .put("persisted_turn", JSONObject().put("final_assistant_row_id", 75L)),
            )

        val reasons = turn.parts.filterIsInstance<Part.Reasoning>()
        assertEquals(listOf("计划 核对", "第二段"), reasons.map { it.text })
        assertTrue(reasons.all { it.done })
        assertEquals("答案", turn.streamedText)
        assertEquals(NativeCompletion("completed", assistantRowId = 75L), terminal)
        assertNull(apply(12, "message.complete", JSONObject().put("status", "complete")))
    }

    @Test
    fun toolCompletionUsesTheAuthoritativeFlagBeforeLookingAtTheResultBody() {
        fun complete(
            seq: Long,
            result: Any,
            explicit: Boolean? = null,
        ) {
            val payload = JSONObject().put("tool_id", "read-$seq").put("name", "read_file").put("result", result)
            explicit?.let { payload.put("is_error", it) }
            apply(seq, "tool.complete", payload)
        }
        complete(5, "没有详情", true)
        complete(6, JSONObject().put("error", "document text"), false)
        complete(7, """{"success":false,"error":"declined"}""")
        complete(8, JSONObject().put("is_error", true))
        complete(9, """{"content":"export FAIL","nested":{"error":"test"}}""")
        val done = turn.parts.filterIsInstance<Part.Tool>()
        assertEquals(listOf(true, false, true, true, false), done.map { it.failed })
        assertEquals(listOf("failed", "completed", "failed", "failed", "completed"), done.map { it.status })
    }

    @Test
    fun nativeToolFailedScopesComputerUseFailuresPreservesRefusalAndDeliveryContracts() {
        val pausedJson =
            """{"ok":false,"action":"drag","code":"paused_by_user",""" +
                """"message":"paused_by_user (user_touch): Screen control is paused.",""" +
                """"meta":{"isError":true,"ok":false}}"""
        // 1. Live tool.complete (is_error=false AND omitted) and flat history flag computer_use paused_by_user.
        apply(
            20,
            "tool.complete",
            JSONObject()
                .put("tool_id", "cu-live-false")
                .put("name", "computer_use")
                .put("is_error", false)
                .put("result", pausedJson),
        )
        apply(
            21,
            "tool.complete",
            JSONObject()
                .put("tool_id", "cu-live-omitted")
                .put("name", "computer_use")
                .put("result", pausedJson),
        )
        val cuTools = turn.parts.filterIsInstance<Part.Tool>().associateBy { it.callId }
        assertTrue(cuTools.getValue("cu-live-false").failed)
        assertTrue(cuTools.getValue("cu-live-omitted").failed)
        assertTrue(nativeToolFailed("computer_use", pausedJson))
        assertTrue(nativeToolFailed("computer_use", pausedJson, verdict = false))
        assertTrue(nativeToolFailed("computer_use", """{"ok":false,"code":"not_allowed"}"""))
        assertFalse(nativeToolFailed("computer_use", """{"ok":true,"action":"press_key","message":"ok"}"""))
        assertFalse(nativeToolFailed("computer_use", """{"ok":false}"""))

        // 2. User decline and guardrail refusal are never failures (live or flat history).
        val declinedJson = """{"success":false,"declined":true,"error":"User declined"}"""
        apply(
            22,
            "tool.complete",
            JSONObject().put("tool_id", "cron-declined").put("name", "cronjob").put("result", declinedJson),
        )
        assertFalse(
            turn.parts
                .filterIsInstance<Part.Tool>()
                .single { it.callId == "cron-declined" }
                .failed,
        )
        assertFalse(nativeToolFailed("cronjob", declinedJson))
        assertFalse(nativeToolFailed("computer_use", """{"ok":false,"code":"x","declined":true}""", verdict = false))
        assertFalse(nativeToolFailed("read_file", """{"is_error":true,"guardrail_refusal":true}"""))

        // 3. Nested meta.isError or ok=false on non-computer_use tools must never flag failure or drop delivered files.
        val writeJson = """{"bytes_written":42,"path":"report.md","meta":{"isError":true}}"""
        assertFalse(nativeToolFailed("write_file", writeJson))
        val writePart =
            Part.Tool(
                callId = "w1",
                name = "write_file",
                status = "completed",
                preview = "",
                result = writeJson,
                durationMs = 0L,
                failed = nativeToolFailed("write_file", writeJson),
                serverMessageId = 10L,
            )
        assertFalse(writePart.failed)
        assertTrue(discoverArtifactsFromMessage("", listOf(writePart), messageId = 10L).isNotEmpty())

        val officeId = "0123456789abcdef0123456789abcdef"
        val officeJson = """{"id":"$officeId","meta":{"isError":true}}"""
        assertFalse(nativeToolFailed("phone_office", officeJson))
        val officePart =
            Part.Tool(
                callId = "off-1",
                name = "phone_office",
                status = "completed",
                preview = "",
                result = officeJson,
                durationMs = 0L,
                failed = nativeToolFailed("phone_office", officeJson),
            )
        assertEquals(listOf(officeId), referencedOfficeFiles(listOf(officePart)))

        val nestedErr = """{"ok":false,"message":"page err","meta":{"isError":true}}"""
        assertFalse(nativeToolFailed("browser_cdp", nestedErr))
        assertFalse(nativeToolFailed("custom_tool", """{"isError":true}"""))
    }

    @Test
    fun flatHistoryMapsCompleteComputerUseFailuresAndPreservesTruncationAndMaskingContracts() {
        // Synthetic flat-history fixtures (distinct from compact upstream history that may omit tool payloads).
        val pausedJson =
            """{"ok":false,"action":"press_key","code":"paused_by_user",""" +
                """"message":"paused_by_user (user_touch): Screen control is paused."}"""
        val pausedObj = JSONObject(pausedJson)
        val okJson = """{"ok":true,"action":"press_key","message":"ok"}"""
        val declinedJson = """{"ok":false,"code":"x","declined":true}"""
        val cronDeclinedJson = """{"success":false,"declined":true,"error":"User declined"}"""
        val guardrailJson = """{"is_error":true,"guardrail_refusal":true}"""
        val writeNestedJson = """{"bytes_written":42,"path":"report.md","meta":{"isError":true}}"""
        val officeNestedJson = """{"id":"0123456789abcdef0123456789abcdef","meta":{"isError":true}}"""
        val browserNestedJson = """{"ok":false,"message":"page err","meta":{"isError":true}}"""

        fun toolRow(
            id: Long,
            nameKey: String,
            nameVal: String,
            content: Any,
            isError: Boolean? = null,
            truncated: Boolean = false,
            displayContent: String? = null,
        ): JSONObject =
            JSONObject()
                .put("id", id)
                .put("role", "tool")
                .put("tool_call_id", "call-$id")
                .put(nameKey, nameVal)
                .put("content", content)
                .apply {
                    if (isError != null) put("is_error", isError)
                    if (truncated) put("truncated", true)
                    if (displayContent != null) put("display_content", displayContent)
                }

        fun mappedTool(row: JSONObject): Part.Tool =
            mapHistory(readHistoryRows(JSONArray().put(row)))
                .single()
                .parts
                .filterIsInstance<Part.Tool>()
                .single()

        // 1. Complete computer_use paused_by_user: String & JSONObject, tool_name & name, explicit is_error=false & omitted.
        val pausedCombos =
            listOf(
                toolRow(101, "tool_name", "computer_use", pausedJson, isError = false),
                toolRow(102, "tool_name", "computer_use", pausedJson, isError = null),
                toolRow(103, "name", "computer_use", pausedJson, isError = false),
                toolRow(104, "name", "computer_use", pausedJson, isError = null),
                toolRow(105, "tool_name", "computer_use", pausedObj, isError = false),
                toolRow(106, "tool_name", "computer_use", pausedObj, isError = null),
                toolRow(107, "name", "computer_use", pausedObj, isError = false),
                toolRow(108, "name", "computer_use", pausedObj, isError = null),
            )
        for (row in pausedCombos) {
            val part = mappedTool(row)
            assertTrue("Expected failed=true for row id=${row.getLong("id")}", part.failed)
            assertEquals("paused", part.status)
            assertTrue(toolIsPaused(part))
            assertFalse(toolIsRunning(part))
            assertEquals("已暂停", toolDisplayStateLabel(part, zhRes))
        }

        val notAllowedPart =
            mappedTool(toolRow(109, "tool_name", "computer_use", """{"ok":false,"code":"not_allowed"}""", isError = false))
        assertTrue(notAllowedPart.failed)
        assertEquals("failed", notAllowedPart.status)
        assertEquals("失败", toolDisplayStateLabel(notAllowedPart, zhRes))

        // 2. Normal computer_use success stays completed.
        for (row in listOf(
            toolRow(111, "tool_name", "computer_use", okJson, isError = false),
            toolRow(112, "name", "computer_use", JSONObject(okJson), isError = null),
        )) {
            val part = mappedTool(row)
            assertFalse(part.failed)
            assertEquals("completed", part.status)
            assertEquals("完成", toolDisplayStateLabel(part, zhRes))
        }

        // 3. Cronjob declined -> reopen and guardrail refusals stay non-failed yet display neutral "已拒绝" (never green "完成").
        for (row in listOf(
            toolRow(121, "tool_name", "computer_use", declinedJson, isError = false),
            toolRow(122, "name", "computer_use", JSONObject(declinedJson), isError = null),
            toolRow(123, "tool_name", "cronjob", cronDeclinedJson, isError = false),
            toolRow(124, "tool_name", "read_file", guardrailJson, isError = false),
        )) {
            val part = mappedTool(row)
            assertFalse("Expected declined/refusal not failed for id=${row.getLong("id")}", part.failed)
            assertEquals("declined", part.status)
            assertTrue(toolIsDeclined(part))
            assertFalse(toolIsRunning(part))
            assertEquals("已拒绝", toolDisplayStateLabel(part, zhRes))
            assertTrue(discoverArtifactsFromMessage("", listOf(part), messageId = row.getLong("id")).isEmpty())
            assertNull(ServerDelivery.from(part))
        }

        // Live cronjob declined -> orderedAssistantParts -> NativeRunningTools merge preserve declined neutral display.
        apply(
            23,
            "tool.complete",
            JSONObject()
                .put("tool_id", "cron-declined-live")
                .put("name", "cronjob")
                .put("is_error", false)
                .put("result", cronDeclinedJson),
        )
        val liveDeclined = turn.parts.filterIsInstance<Part.Tool>().single { it.callId == "cron-declined-live" }
        assertFalse(liveDeclined.failed)
        assertEquals("declined", liveDeclined.status)
        assertEquals("已拒绝", toolDisplayStateLabel(liveDeclined, zhRes))

        val orderedParts =
            orderedAssistantParts(
                JSONArray()
                    .put(JSONObject().put("type", "tool_use").put("id", "cu-ord").put("name", "computer_use"))
                    .put(JSONObject().put("type", "tool_result").put("tool_use_id", "cu-ord").put("output", pausedObj)),
            )
        val orderedPaused = orderedParts.filterIsInstance<Part.Tool>().single()
        assertTrue(orderedPaused.failed)
        assertEquals("paused", orderedPaused.status)
        assertEquals("已暂停", toolDisplayStateLabel(orderedPaused, zhRes))

        // 4. Nested meta.isError on non-computer_use tools never marks failure (incl. patch success:true).
        val patchNestedJson = """{"success":true,"diff":"...","meta":{"isError":true}}"""
        for (row in listOf(
            toolRow(131, "tool_name", "write_file", writeNestedJson, isError = false),
            toolRow(132, "name", "write_file", JSONObject(writeNestedJson), isError = null),
            toolRow(133, "tool_name", "phone_office", officeNestedJson, isError = false),
            toolRow(134, "tool_name", "browser_cdp", browserNestedJson, isError = false),
            toolRow(135, "tool_name", "patch", patchNestedJson, isError = false),
        )) {
            val part = mappedTool(row)
            assertFalse("Expected non-computer_use tool not failed for id=${row.getLong("id")}", part.failed)
            assertEquals("completed", part.status)
            assertEquals("完成", toolDisplayStateLabel(part, zhRes))
        }
        assertTrue(mappedTool(toolRow(136, "tool_name", "computer_use", declinedJson, isError = true)).failed)

        // 5. Truncated rows never infer failure, declined, or paused from partial payloads; explicit is_error=true still fails.
        for (truncatedPayload in listOf(pausedJson, cronDeclinedJson)) {
            val tFalse = mappedTool(toolRow(141, "tool_name", "computer_use", truncatedPayload, isError = false, truncated = true))
            val tNull = mappedTool(toolRow(142, "tool_name", "computer_use", truncatedPayload, isError = null, truncated = true))
            assertFalse(tFalse.failed)
            assertEquals("completed", tFalse.status)
            assertFalse(tNull.failed)
            assertEquals("completed", tNull.status)
        }
        assertTrue(mappedTool(toolRow(143, "tool_name", "computer_use", pausedJson, isError = true, truncated = true)).failed)

        // 6. display_content (string, empty string, JSONObject) masking hidden raw content never inspects hidden raw payload.
        val masked =
            mappedTool(
                toolRow(
                    id = 151,
                    nameKey = "tool_name",
                    nameVal = "computer_use",
                    content = pausedJson,
                    isError = false,
                    displayContent = "hidden summary",
                ),
            )
        assertFalse(masked.failed)
        assertEquals("completed", masked.status)
        assertEquals("hidden summary", masked.result)

        val maskedEmpty =
            mappedTool(
                toolRow(
                    id = 152,
                    nameKey = "tool_name",
                    nameVal = "computer_use",
                    content = cronDeclinedJson,
                    isError = false,
                    displayContent = "",
                ),
            )
        assertFalse(maskedEmpty.failed)
        assertEquals("completed", maskedEmpty.status)

        val maskedObjRow =
            JSONObject()
                .put("id", 153L)
                .put("role", "tool")
                .put("tool_call_id", "call-153")
                .put("tool_name", "computer_use")
                .put("content", pausedJson)
                .put("is_error", false)
                .put("display_content", JSONObject().put("summary", "ok"))
        val maskedObjPart = mappedTool(maskedObjRow)
        assertFalse(maskedObjPart.failed)
        assertEquals("completed", maskedObjPart.status)

        // 7. M3: legacy/synthetic SessionMessage with toolStatus=null and toolFailed=false still classifies declined/paused.
        val legacyDeclined =
            mapHistory(
                listOf(
                    SessionMessage(
                        role = "tool",
                        content = cronDeclinedJson,
                        toolName = "cronjob",
                        toolCallId = "legacy-cron",
                        serverId = 161L,
                        toolFailed = false,
                        toolStatus = null,
                    ),
                ),
            ).single().parts.filterIsInstance<Part.Tool>().single()
        assertFalse(legacyDeclined.failed)
        assertEquals("declined", legacyDeclined.status)
        assertEquals("已拒绝", toolDisplayStateLabel(legacyDeclined, zhRes))

        val legacyPaused =
            mapHistory(
                listOf(
                    SessionMessage(
                        role = "tool",
                        content = pausedJson,
                        toolName = "computer_use",
                        toolCallId = "legacy-cu",
                        serverId = 162L,
                        toolFailed = false,
                        toolStatus = null,
                    ),
                ),
            ).single().parts.filterIsInstance<Part.Tool>().single()
        assertTrue(legacyPaused.failed)
        assertEquals("paused", legacyPaused.status)
        assertEquals("已暂停", toolDisplayStateLabel(legacyPaused, zhRes))

        // 8. M4: ServerDelivery.from(SessionMessage) accepts clean image_generate
        // and rejects declined, guardrail_refusal, and non-completed status.
        val cleanImg =
            SessionMessage(
                role = "tool",
                content = """{"success":true,"image":"/images/out.png"}""",
                toolName = "image_generate",
                toolCallId = "img-1",
                serverId = 170L,
                toolFailed = false,
                toolStatus = "completed",
            )
        assertNotNull(ServerDelivery.from(cleanImg))
        assertNull(ServerDelivery.from(cleanImg.copy(toolStatus = "declined")))
        assertNull(ServerDelivery.from(cleanImg.copy(content = """{"success":true,"image":"/images/out.png","declined":true}""")))
        assertNull(ServerDelivery.from(cleanImg.copy(content = """{"success":true,"image":"/images/out.png","guardrail_refusal":true}""")))

        // 9. L1: truncated orderedAssistantParts never infers paused/declined from partial output.
        val truncatedOrdered =
            orderedAssistantParts(
                JSONArray()
                    .put(JSONObject().put("type", "tool_use").put("id", "cu-trunc").put("name", "computer_use"))
                    .put(JSONObject().put("type", "tool_result").put("tool_use_id", "cu-trunc").put("output", pausedObj)),
                truncated = true,
            ).filterIsInstance<Part.Tool>().single()
        assertFalse(truncatedOrdered.failed)
        assertEquals("completed", truncatedOrdered.status)

        // 10. runningTools / settleRunningTools preserves declined status when merging stored + live tool.
        val storedDeclinedPart =
            Part.Tool(
                callId = "cron-merge",
                name = "cronjob",
                status = "declined",
                preview = "",
                result = cronDeclinedJson,
                durationMs = 0L,
                failed = false,
                serverMessageId = 181L,
            )
        val liveCompletedPart =
            storedDeclinedPart.copy(status = "completed", serverMessageId = null, durationMs = 12L)
        val userRow = ChatMsg("user", listOf(Part.Text("schedule")), serverId = 180L, nativeAdmissionId = "admission-1")
        val toolMsg = ChatMsg("assistant", listOf(storedDeclinedPart), serverId = 181L)
        val historyRows = listOf(userRow, toolMsg)
        val matches = historyRows.runningTools(stream, listOf(liveCompletedPart))
        assertEquals(1, matches.size)
        val settled = historyRows.settleRunningTools(matches)
        val mergedTool = settled[1].parts.single() as Part.Tool
        assertEquals(12L, mergedTool.durationMs)
        assertFalse(mergedTool.failed)
        assertEquals("declined", mergedTool.status)
        assertEquals("已拒绝", toolDisplayStateLabel(mergedTool, zhRes))
    }

    @Test
    fun transcriptPreviewRoundTripPreservesJudgedToolOutcomesWithoutLeakingHiddenBody() {
        val pausedJson =
            """{"ok":false,"action":"drag","code":"paused_by_user",""" +
                """"message":"paused_by_user (user_touch): Screen control is paused."}"""
        val cronDeclinedJson = """{"success":false,"declined":true,"error":"User declined"}"""
        val docErrorFalseJson = """{"error":"document text"}"""
        val hiddenSecret = "TOP_SECRET_RAW_PAYLOAD_DO_NOT_CACHE"

        fun flatToolRow(
            id: Long,
            name: String,
            content: String,
            isError: Boolean? = null,
            truncated: Boolean = false,
            displayContent: String? = null,
        ): JSONObject =
            JSONObject()
                .put("id", id)
                .put("role", "tool")
                .put("tool_call_id", "call-$id")
                .put("tool_name", name)
                .put("content", content)
                .apply {
                    if (isError != null) put("is_error", isError)
                    if (truncated) put("truncated", true)
                    if (displayContent != null) put("display_content", displayContent)
                }

        fun roundTripTool(row: JSONObject): Part.Tool {
            val initial = readHistoryRows(JSONArray().put(row))
            val preview = JSONArray().put(initial.single().previewRow())
            val restored = readHistoryRows(preview, fromPreview = true)
            return mapHistory(restored)
                .single()
                .parts
                .filterIsInstance<Part.Tool>()
                .single()
        }

        // 1. Flat read_file "没有详情" with is_error=true stays failed; error text with is_error=false stays completed.
        val failedNoDetail = roundTripTool(flatToolRow(201L, "read_file", "没有详情", isError = true))
        assertTrue(failedNoDetail.failed)
        assertEquals("failed", failedNoDetail.status)
        assertEquals("失败", toolDisplayStateLabel(failedNoDetail, zhRes))

        val okDocWithErrorWord = roundTripTool(flatToolRow(202L, "read_file", docErrorFalseJson, isError = false))
        assertFalse(okDocWithErrorWord.failed)
        assertEquals("completed", okDocWithErrorWord.status)
        assertEquals("完成", toolDisplayStateLabel(okDocWithErrorWord, zhRes))

        // 2. Flat cronjob declined and computer_use paused_by_user survive preview round-trip verbatim.
        val declinedCron = roundTripTool(flatToolRow(203L, "cronjob", cronDeclinedJson, isError = false))
        assertFalse(declinedCron.failed)
        assertEquals("declined", declinedCron.status)
        assertEquals("已拒绝", toolDisplayStateLabel(declinedCron, zhRes))
        assertTrue(discoverArtifactsFromMessage("", listOf(declinedCron), messageId = 203L).isEmpty())
        assertNull(ServerDelivery.from(declinedCron))

        val pausedCu = roundTripTool(flatToolRow(204L, "computer_use", pausedJson, isError = false))
        assertTrue(pausedCu.failed)
        assertEquals("paused", pausedCu.status)
        assertEquals("已暂停", toolDisplayStateLabel(pausedCu, zhRes))

        // 3. Truncated rows preserve judged is_error flag across preview round-trip.
        val truncFailed = roundTripTool(flatToolRow(205L, "read_file", "没有详情", isError = true, truncated = true))
        assertTrue(truncFailed.failed)
        assertEquals("failed", truncFailed.status)

        val truncOk = roundTripTool(flatToolRow(206L, "computer_use", pausedJson, isError = false, truncated = true))
        assertFalse(truncOk.failed)
        assertEquals("completed", truncOk.status)

        // 4. display_content-masked rows keep judged outcome while never caching raw hidden body text.
        val maskedFailRow = flatToolRow(207L, "read_file", hiddenSecret, isError = true, displayContent = "masked summary")
        val maskedFailPreview = readHistoryRows(JSONArray().put(maskedFailRow)).single().previewRow()
        assertFalse(maskedFailPreview.toString().contains(hiddenSecret))
        val maskedFailRestored = mapHistory(readHistoryRows(JSONArray().put(maskedFailPreview), fromPreview = true)).single()
        val maskedFailTool = maskedFailRestored.parts.single() as Part.Tool
        assertTrue(maskedFailTool.failed)
        assertEquals("failed", maskedFailTool.status)

        val maskedOkRow = flatToolRow(208L, "read_file", hiddenSecret, isError = false, displayContent = "masked ok")
        val maskedOkPreview = readHistoryRows(JSONArray().put(maskedOkRow)).single().previewRow()
        assertFalse(maskedOkPreview.toString().contains(hiddenSecret))
        val maskedOkRestored = mapHistory(readHistoryRows(JSONArray().put(maskedOkPreview), fromPreview = true)).single()
        val maskedOkTool = maskedOkRestored.parts.single() as Part.Tool
        assertFalse(maskedOkTool.failed)
        assertEquals("completed", maskedOkTool.status)

        // 5. Ordered assistant blocks preserve paused/declined/failed/completed without flattening paused -> failed.
        val orderedRow =
            JSONObject()
                .put("id", 210L)
                .put("role", "assistant")
                .put(
                    "content",
                    JSONArray()
                        .put(JSONObject().put("type", "tool_use").put("id", "o-paused").put("name", "computer_use"))
                        .put(
                            JSONObject()
                                .put("type", "tool_result")
                                .put("tool_use_id", "o-paused")
                                .put("output", JSONObject(pausedJson))
                                .put("is_error", false),
                        ).put(JSONObject().put("type", "tool_use").put("id", "o-declined").put("name", "cronjob"))
                        .put(
                            JSONObject()
                                .put("type", "tool_result")
                                .put("tool_use_id", "o-declined")
                                .put("output", JSONObject(cronDeclinedJson))
                                .put("is_error", false),
                        ).put(JSONObject().put("type", "tool_use").put("id", "o-failed").put("name", "read_file"))
                        .put(
                            JSONObject()
                                .put("type", "tool_result")
                                .put("tool_use_id", "o-failed")
                                .put("output", "没有详情")
                                .put("is_error", true),
                        ).put(JSONObject().put("type", "tool_use").put("id", "o-ok").put("name", "read_file"))
                        .put(
                            JSONObject()
                                .put("type", "tool_result")
                                .put("tool_use_id", "o-ok")
                                .put("output", JSONObject(docErrorFalseJson))
                                .put("is_error", false),
                        ),
                )
        val orderedInitial = readHistoryRows(JSONArray().put(orderedRow))
        val orderedPreview = JSONArray().put(orderedInitial.single().previewRow())
        val orderedRestored =
            mapHistory(readHistoryRows(orderedPreview, fromPreview = true))
                .single()
                .parts
                .filterIsInstance<Part.Tool>()
                .associateBy { it.callId }
        assertEquals(listOf("o-paused", "o-declined", "o-failed", "o-ok"), orderedRestored.keys.toList())
        assertTrue(orderedRestored.getValue("o-paused").failed)
        assertEquals("paused", orderedRestored.getValue("o-paused").status)
        assertEquals("已暂停", toolDisplayStateLabel(orderedRestored.getValue("o-paused"), zhRes))
        assertFalse(orderedRestored.getValue("o-declined").failed)
        assertEquals("declined", orderedRestored.getValue("o-declined").status)
        assertEquals("已拒绝", toolDisplayStateLabel(orderedRestored.getValue("o-declined"), zhRes))
        assertTrue(orderedRestored.getValue("o-failed").failed)
        assertEquals("failed", orderedRestored.getValue("o-failed").status)
        assertFalse(orderedRestored.getValue("o-ok").failed)
        assertEquals("completed", orderedRestored.getValue("o-ok").status)

        // 6. Untrusted remote wire (fromPreview=false) cannot spoof mo_tool_status="completed".
        val spoofFlat = flatToolRow(220L, "computer_use", pausedJson, isError = false).put("mo_tool_status", "completed")
        val spoofFlatTool =
            mapHistory(readHistoryRows(JSONArray().put(spoofFlat), fromPreview = false))
                .single()
                .parts
                .single() as Part.Tool
        assertTrue(spoofFlatTool.failed)
        assertEquals("paused", spoofFlatTool.status)

        val spoofOrdered =
            JSONObject()
                .put("id", 221L)
                .put("role", "assistant")
                .put(
                    "content",
                    JSONArray()
                        .put(JSONObject().put("type", "tool_use").put("id", "s-paused").put("name", "computer_use"))
                        .put(
                            JSONObject()
                                .put("type", "tool_result")
                                .put("tool_use_id", "s-paused")
                                .put("output", JSONObject(pausedJson))
                                .put("is_error", false)
                                .put("mo_tool_status", "completed"),
                        ),
                )
        val spoofOrderedTool =
            mapHistory(readHistoryRows(JSONArray().put(spoofOrdered), fromPreview = false))
                .single()
                .parts
                .filterIsInstance<Part.Tool>()
                .single()
        assertTrue(spoofOrderedTool.failed)
        assertEquals("paused", spoofOrderedTool.status)

        // 7. Legacy preview cache without mo_tool_status remains compatible.
        val legacyPreview = flatToolRow(230L, "read_file", "没有详情", isError = true)
        val legacyTool =
            mapHistory(readHistoryRows(JSONArray().put(legacyPreview), fromPreview = true))
                .single()
                .parts
                .single() as Part.Tool
        assertTrue(legacyTool.failed)
        assertEquals("failed", legacyTool.status)
        val legacyDeclined = flatToolRow(231L, "cronjob", cronDeclinedJson, isError = null)
        val legacyDeclinedTool =
            mapHistory(readHistoryRows(JSONArray().put(legacyDeclined), fromPreview = true))
                .single()
                .parts
                .single() as Part.Tool
        assertFalse(legacyDeclinedTool.failed)
        assertEquals("declined", legacyDeclinedTool.status)

        // 8. L5: Empty-result declined/paused ordered Part.Tool blocks and display_content="" round-trip cleanly.
        val emptyMsg =
            SessionMessage(
                role = "assistant",
                content = "",
                serverId = 240L,
                orderedParts =
                    listOf(
                        Part.Tool("e-dec", "cronjob", "declined", "", "", 0L, failed = false),
                        Part.Tool("e-pau", "computer_use", "paused", "", "", 0L, failed = true),
                    ),
            )
        val emptyRestored =
            mapHistory(readHistoryRows(JSONArray().put(emptyMsg.previewRow()), fromPreview = true))
                .single()
                .parts
                .filterIsInstance<Part.Tool>()
                .associateBy { it.callId }
        assertEquals("declined", emptyRestored.getValue("e-dec").status)
        assertFalse(emptyRestored.getValue("e-dec").failed)
        assertEquals("paused", emptyRestored.getValue("e-pau").status)
        assertTrue(emptyRestored.getValue("e-pau").failed)

        val blankMaskedFail = flatToolRow(241L, "read_file", hiddenSecret, isError = true, displayContent = "")
        val blankMaskedPreview = readHistoryRows(JSONArray().put(blankMaskedFail)).single().previewRow()
        assertFalse(blankMaskedPreview.toString().contains(hiddenSecret))
        val blankMaskedTool =
            mapHistory(readHistoryRows(JSONArray().put(blankMaskedPreview), fromPreview = true))
                .single()
                .parts
                .single() as Part.Tool
        assertTrue(blankMaskedTool.failed)
        assertEquals("failed", blankMaskedTool.status)
    }

    @Test
    fun sameNameToolsCompletingOutOfOrderKeepTheirOwnIdsWhenAStartIsMissing() {
        fun tool(id: String) = JSONObject().put("tool_id", id).put("name", "terminal")

        apply(5, "tool.start", tool("first"))
        // 重播缺口丢了 second 的开始帧，先收到它的完成帧。
        apply(7, "tool.complete", tool("second").put("result", "第二个结果"))
        val inProgress = turn.parts.filterIsInstance<Part.Tool>().associateBy { it.callId }
        assertEquals("started", inProgress.getValue("first").status)
        assertEquals("第二个结果", inProgress.getValue("second").result)

        apply(8, "tool.complete", tool("first").put("result", "第一个结果"))
        val finished = turn.parts.filterIsInstance<Part.Tool>()
        assertEquals(listOf("first", "second"), finished.map { it.callId })
        assertEquals(listOf("第一个结果", "第二个结果"), finished.map { it.result })
        assertTrue(finished.all { it.status == "completed" })
    }

    @Test
    fun subagentBelongsToItsParentAdmissionAndUpdatesOneCard() {
        val child = JSONObject().put("subagent_id", "child-1").put("goal", "核对历史")
        apply(5, "subagent.start", child, admission = "another-turn")
        assertTrue(turn.parts.isEmpty())
        apply(6, "subagent.spawn_requested", child)
        apply(7, "subagent.start", child)
        apply(8, "subagent.thinking", JSONObject().put("subagent_id", "child-1").put("text", "核对中"))
        apply(9, "subagent.tool", JSONObject().put("subagent_id", "child-1").put("tool_name", "read"))
        apply(9, "subagent.tool", JSONObject().put("subagent_id", "child-1").put("tool_name", "read"))
        apply(
            10,
            "subagent.complete",
            JSONObject()
                .put("subagent_id", "child-1")
                .put("status", "completed")
                .put("summary", "已核对两条记录")
                .put("tool_count", 1),
        )

        val card = turn.parts.single() as Part.Subagent
        assertEquals("核对历史", card.goal)
        assertEquals("核对中", card.reasoning)
        assertEquals("read", card.currentTool)
        assertEquals("completed", card.status)
        assertEquals("已核对两条记录", card.summary)
        assertEquals(1, card.toolCount)
        assertFalse(turn.finished)
        assertEquals("", turn.streamedText)
    }

    @Test
    fun aRestoredQuestionCannotKeepAnApprovalWithTheSameIdAlive() {
        val approval =
            JSONObject()
                .put("prompt_id", "same")
                .put("execution_generation", 7L)
                .put("command", "inspect")
                .put("choices", JSONArray(listOf("once", "deny")))
        apply(5, "approval.request", approval)
        assertTrue(turn.waitingApproval)
        val question =
            JSONObject()
                .put("prompt_id", "same")
                .put("execution_generation", 7L)
                .put("kind", "clarify")
                .put("restored", true)
                .put("question", "继续吗？")
        val snapshot =
            JSONObject()
                .put("replay_epoch", "epoch-1")
                .put("last_sequence", 7L)
                .put("prompts", JSONArray().put(question))
                .put("execution_generation", 7L)
        stream.restorePrompts(turn, NativeAttachment("session-1", "session-1", snapshot))
        assertFalse(turn.waitingApproval)
        assertEquals(
            "invalid",
            turn.parts
                .filterIsInstance<Part.Approval>()
                .single()
                .resolved,
        )
        assertTrue(
            turn.parts
                .filterIsInstance<Part.Clarify>()
                .single()
                .restored,
        )
        apply(6, "approval.request", approval.put("prompt_id", "lost"))
        apply(7, "clarify.settled", question)
        assertNull(
            turn.parts
                .filterIsInstance<Part.Clarify>()
                .single()
                .resolved,
        )
        assertFalse(turn.waitingApproval)
        apply(8, "approval.request", approval.put("restored", true))
        assertFalse(turn.waitingApproval)
        apply(9, "approval.request", approval.put("restored", false))
        assertTrue(turn.waitingApproval)
        apply(10, "clarify.settled", question)
        assertEquals(
            "resolved",
            turn.parts
                .filterIsInstance<Part.Clarify>()
                .single()
                .resolved,
        )
    }

    @Test
    fun anOlderGatewayWithoutPromptSnapshotsKeepsLiveEventsButChangingGenerationClosesOldConsent() {
        val snapshot =
            JSONObject()
                .put("replay_epoch", "epoch-1")
                .put("last_sequence", 8L)
                .put("execution_generation", 7L)
        val link = NativeAttachment("session-1", "session-1", snapshot)
        stream.restorePrompts(turn, link)
        val approval =
            JSONObject()
                .put("prompt_id", "fresh")
                .put("execution_generation", 7L)
                .put("command", "inspect")
                .put("choices", JSONArray(listOf("once", "deny")))
        apply(6, "approval.request", approval)
        assertTrue(turn.waitingApproval)
        snapshot.put("execution_generation", 8L)
        stream.restorePrompts(turn, link)
        assertFalse(turn.waitingApproval)
        assertEquals(
            "invalid",
            turn.parts
                .filterIsInstance<Part.Approval>()
                .single()
                .resolved,
        )
        apply(7, "approval.request", approval.put("prompt_id", "stale"))
        assertFalse(turn.waitingApproval)
    }

    @Test
    fun approvalsUseExactPayloadGenerationWithoutEnvelopeStamp() {
        val prompt =
            JSONObject()
                .put("prompt_id", "approval-17")
                .put("command", "echo 已同意")
                .put("choices", JSONArray(listOf("once", "deny")))
        apply(5, "approval.request", prompt.put("execution_generation", 6L), admission = "", generation = null)
        assertTrue(turn.parts.isEmpty())
        apply(6, "approval.request", prompt.put("execution_generation", 7L), admission = "", generation = null)
        assertTrue(turn.waitingApproval)
        apply(7, "approval.settled", prompt, admission = "", generation = null)
        assertFalse(turn.waitingApproval)
        assertEquals("已处理", (turn.parts.single() as Part.Approval).resolved)
        assertFalse(turn.finished)
    }

    @Test
    fun checkpointPreservesBothPossibleAcceptanceAndReplayBaseline() {
        val checkpoint = NativeCheckpoint("epoch-1", 14, "admission-1", maybeAccepted = true)
        val row = SavedSession("session-1", createKey = "submit-1", pendingText = "原消息", nativePending = checkpoint)
        assertEquals(row, decodeSavedSession(encodeSavedSession(row)))
    }

    @Test
    fun unknownSubmissionNeedsOneUserRetryAndDoesNotResubmitAgainAfterAckTimeout() =
        runTest {
            var checkpoint = NativeCheckpoint("epoch-1", 4L, maybeAccepted = true)
            val unknown = NativeTurnStream(checkpoint)
            val attachment = NativeAttachment("session-1", "session-1", JSONObject())
            val requests = mutableListOf<JSONObject>()
            val retry = NativeSubmissionRetry()

            suspend fun reconnect(permission: NativeSubmissionRetry? = null): Throwable? {
                val socket = unacknowledgedPromptConnection(requests)
                return try {
                    runCatching {
                        unknown.read(socket, attachment, turn, "同一条消息", "submission-1", true, checkpoint, permission) {
                            checkpoint = it
                            true
                        }
                    }.exceptionOrNull()
                } finally {
                    socket.close()
                }
            }

            assertTrue(reconnect() is NativeSubmissionUnconfirmed)
            assertTrue(requests.isEmpty())
            assertTrue((reconnect(retry) as ApiException).maybeAccepted)
            assertTrue(reconnect(retry) is NativeSubmissionUnconfirmed)

            assertEquals(listOf("config.set", "prompt.submit"), requests.map { it.getString("method") })
            val submitted = requests.last().getJSONObject("params")
            assertFalse(submitted.has("device"))
            assertEquals("session-1", submitted.getString("session_id"))
            assertEquals("submission-1", submitted.getString("submission_id"))
            assertEquals("同一条消息", submitted.getString("text"))
            assertFalse(submitted.has("clarify_batch"))
        }

    @Test
    fun visibleInputReusesOnlyItsOwnEchoOrConfirmedServerRow() {
        val input = ChatMsg("user", listOf(Part.Text("重复的文本")))
        stream.userMessage = input
        val older = input.copy(serverId = 12L)
        val previous = listOf(SubagentTimelineMessage(older, 0))
        val waiting = previous.withLiveInput(stream)
        assertEquals(listOf(older, input), waiting.map { it.message })
        assertSame(waiting, waiting.withLiveInput(stream))
        stream.completion = NativeCompletion("completed", userRowId = 13L)
        val history = previous + SubagentTimelineMessage(input.copy(serverId = 13L), 1)
        assertSame(history, history.withLiveInput(stream))
    }

    @Test
    fun recoveredReceiptResumesAtTheLastDisplayedWord() {
        val opening = "已完成第一项。"
        val missing = "\n\n第二项也完成了。"
        apply(5, "message.delta", stamped("\n\n$opening", 0, 0))
        turn.advance(turn.backlog)
        stream.markGap(turn)
        val receipt =
            JSONObject()
                .put("admission_id", "admission-1")
                .put("ref", JSONObject().put("session_id", "session-1"))
                .put("status", "terminal")
                .put("outcome", "completed")
                .put("result", JSONObject().put("final_response", opening + missing))
        stream.completeFromReceipt(turn, "session-1", receipt)
        assertEquals(opening, turn.streamedText.take(turn.displayedChars))
        assertEquals(missing.length, turn.backlog)
        turn.advance(3)
        stream.completeFromReceipt(turn, "session-1", receipt)
        assertEquals(missing.length - 3, turn.backlog)
        assertEquals(opening + missing, turn.streamedText)
    }

    @Test
    fun terminalReceiptSuppliesMissingAnswerAfterReplayGap() {
        apply(5, "reasoning.delta", JSONObject().put("text", "已收到的思考"))
        apply(6, "message.delta", JSONObject().put("text", "部分"))
        stream.markGap(turn)
        val receipt =
            JSONObject()
                .put("admission_id", "admission-1")
                .put("ref", JSONObject().put("session_id", "session-1"))
                .put("status", "terminal")
                .put("outcome", "completed")
                .put("result", JSONObject().put("final_response", "原生网关保存的最终答复"))
        val completion = stream.completeFromReceipt(turn, "session-1", receipt)

        assertEquals("completed", completion.status)
        assertTrue(stream.replayIncomplete)
        assertEquals("原生网关保存的最终答复", turn.streamedText)
        assertEquals(
            "已收到的思考",
            turn.parts
                .filterIsInstance<Part.Reasoning>()
                .single()
                .text,
        )
    }

    @Test
    fun providerWaitWithoutEventBodyKeepsAnEarlierSegment() {
        val detail = "Operation interrupted: waiting for the provider to recover (private)"
        val payload =
            JSONObject()
                .put("status", "interrupted")
                .put("text", " ")
                .put("error", "private diagnostic")
                .put("failure_reason", detail)
        val cases = listOf(Triple("", "", PROVIDER_WAIT_INTERRUPTED), Triple("received", "", "received"), Triple("", "reply", "reply"))
        for ((earlier, content, expected) in cases) {
            payload.put("content", content)
            val stream = NativeTurnStream(NativeCheckpoint("epoch-1", 4L, "admission-1"))
            val turn = LiveTurn().apply { appendText(earlier) }
            val event = NativeEvent("message.complete", "session-1", 5L, "epoch-1", "admission-1", 7L, payload)
            val end = requireNotNull(stream.apply(turn, "session-1", event))
            assertEquals(detail, end.providerInterruption)
            assertEquals(PROVIDER_WAIT_INTERRUPTED, end.error)
            assertEquals(expected, turn.streamedText)
        }
    }

    @Test
    fun cancellationOfQueuedAdmissionCompletesWithoutExecutionGeneration() {
        val queued = NativeTurnStream(NativeCheckpoint("epoch-1", 4L, "admission-1"))
        val payload = JSONObject().put("outcome", "cancelled")
        val event = NativeEvent("message.complete", "session-1", 5L, "epoch-1", "admission-1", null, payload)
        assertEquals(NativeCompletion("cancelled"), queued.apply(LiveTurn(), "session-1", event))
        assertNull(queued.generation)
    }

    @Test
    fun configSetShowReasoningIsBlockedByAllowSubmitBeforeAnyOutboundRpcFrame() =
        runTest {
            val owner = NativeUploadOwner("acct-test", "default")
            val file = ComposerAttachment("att-pre-config", "note.txt", "text/plain", 3)

            // 1. Blocked before config.set for both plain text and attachment sends -> 0 RPC frames (no config.set/file.attach/prompt.submit)
            for (attachments in listOf(emptyList(), listOf(file))) {
                var checkpoint = NativeCheckpoint("epoch-1", 4L, attachments = attachments)
                val requests = mutableListOf<JSONObject>()
                val retry = NativeSubmissionRetry()
                var attachmentReadCalled = false
                var acceptedFired = false
                val stream = NativeTurnStream(checkpoint)
                val socket = unacknowledgedPromptConnection(requests, accountIdentity = owner.accountKey)
                try {
                    val err =
                        runCatching {
                            stream.read(
                                connection = socket,
                                attached = NativeAttachment("session-1", "session-1", JSONObject()),
                                turn = LiveTurn(),
                                text = "撤权前不能发 config.set",
                                submissionId = "sub-pre-config",
                                recovery = false,
                                checkpoint = checkpoint,
                                retry = retry,
                                readAttachment = {
                                    attachmentReadCalled = true
                                    byteArrayOf(1, 2, 3)
                                },
                                allowSubmit = { false },
                                uploadOwner = owner,
                                onSubmitAccepted = { acceptedFired = true },
                                save = {
                                    checkpoint = it
                                    true
                                },
                            )
                        }.exceptionOrNull()
                    assertTrue("Expected 403 ApiException, got $err", err is ApiException && err.httpCode == 403)
                    assertFalse("Blocked send must report maybeAccepted=false", (err as ApiException).maybeAccepted)
                    assertTrue("Must send 0 RPC frames (including config.set) when allowSubmit=false, got $requests", requests.isEmpty())
                    assertFalse("Must not read attachments when blocked before config.set", attachmentReadCalled)
                    assertFalse("Must not fire onSubmitAccepted", acceptedFired)
                    assertFalse("Checkpoint must not be marked maybeAccepted", checkpoint.maybeAccepted)
                    assertTrue("Retry budget must not be consumed when blocked before config.set", retry.available)
                } finally {
                    socket.close()
                }
            }

            // 2. Allowed for config.set, then revoked immediately after config.set -> still blocks before upload & prompt.submit
            var checkpointAfter = NativeCheckpoint("epoch-1", 4L, attachments = listOf(file))
            val requestsAfter = mutableListOf<JSONObject>()
            var allowed = true
            var readAfterCalled = false
            val streamAfter = NativeTurnStream(checkpointAfter)
            val socketAfter =
                unacknowledgedPromptConnection(
                    requestsAfter,
                    accountIdentity = owner.accountKey,
                    onConfigSet = { allowed = false },
                )
            try {
                val err =
                    runCatching {
                        streamAfter.read(
                            connection = socketAfter,
                            attached = NativeAttachment("session-1", "session-1", JSONObject()),
                            turn = LiveTurn(),
                            text = "config.set 后撤权",
                            submissionId = "sub-post-config",
                            recovery = false,
                            checkpoint = checkpointAfter,
                            readAttachment = {
                                readAfterCalled = true
                                byteArrayOf(1, 2, 3)
                            },
                            allowSubmit = { allowed },
                            uploadOwner = owner,
                            save = {
                                checkpointAfter = it
                                true
                            },
                        )
                    }.exceptionOrNull()
                assertTrue("Expected 403 ApiException after config.set revocation, got $err", err is ApiException && err.httpCode == 403)
                assertEquals(listOf("config.set"), requestsAfter.map { it.getString("method") })
                assertFalse("Must not read attachments after post-config revocation", readAfterCalled)
                assertFalse("Checkpoint must not be marked maybeAccepted", checkpointAfter.maybeAccepted)
            } finally {
                socketAfter.close()
            }
        }

    @Test fun plainTextSubmissionNeedsAnUnambiguousReceiptBeforeRecordingOrSharingInput() =
        runTest {
            fun streaming() = JSONObject().put("status", "streaming")
            val malformed =
                listOf(
                    streaming().put("ok", "true"),
                    streaming().put("success", false),
                    streaming().put("accepted", false),
                    streaming().put("session_id", "another"),
                    streaming().put("profile", "peer"),
                    streaming().put("ref", JSONObject().put("profile_id", "peer").put("session_id", "a")),
                    streaming().put("ref", JSONObject().put("ok", false)),
                    streaming().put("ref", JSONObject().put("status", "rejected")),
                    streaming().put("ref", JSONObject().put("ref", JSONObject().put("profile", "peer"))),
                )
            for (reply in malformed) {
                val wire = AuthoritySocketFixture { _, _ -> reply }
                val socket = wire.attach(sessionAuthority = false)
                try {
                    val attached = NativeAttachment("a", "stored", JSONObject(), NativeChatContract.PlainDesktop)
                    assertTrue(attached.acceptsPromptEnvelope(streaming(), socket.profile))
                    var accepted = false
                    var checkpoint = NativeCheckpoint()
                    val stream = NativeTurnStream(checkpoint)
                    val failure =
                        runCatching {
                            stream.read(
                                socket,
                                attached,
                                LiveTurn(),
                                "synthetic",
                                "request",
                                false,
                                checkpoint,
                                onSubmitAccepted = { accepted = true },
                                save = {
                                    checkpoint = it
                                    true
                                },
                            )
                        }.exceptionOrNull()
                    assertTrue(failure is DesktopDeliveryUnknown)
                    assertFalse(accepted)
                    assertTrue(checkpoint.maybeAccepted)
                    assertTrue(checkpoint.plainDesktop)
                    assertEquals(1, wire.methods.count { it == "prompt.submit" })
                } finally {
                    socket.close()
                }
            }
        }

    @Test fun anAcceptedFailureRemainsAnAdmissionButAnUnrelatedTerminalReceiptCannotSettleIt() =
        runTest {
            val info = JSONObject().put("profile_id", "/fixture/bot").put("profile_name", "default")
            val attached = NativeAttachment("session-1", "session-1", JSONObject().put("info", info))

            fun terminal(owner: String = "/fixture/bot") =
                JSONObject()
                    .put("admission_id", "adm")
                    .put("status", "terminal")
                    .put("outcome", "failed")
                    .put("result", JSONObject().put("error", "synthetic error").put("success", false))
                    .put("ref", JSONObject().put("session_id", "session-1").put("profile_id", owner))
            assertTrue(attached.acceptsPromptEnvelope(terminal(), "default", "sub"))
            assertFalse(attached.acceptsPromptEnvelope(terminal("/fixture/another"), "default", "sub"))
            val socket = scriptedAuthorityConnection(submitReply = terminal(), receiptReply = terminal("/fixture/another"))
            try {
                var accepted = 0
                var checkpoint = NativeCheckpoint("epoch-1", 4L)
                val stream = NativeTurnStream(checkpoint)
                val failure =
                    runCatching {
                        stream.read(
                            socket,
                            attached,
                            LiveTurn(),
                            "question",
                            "sub",
                            false,
                            checkpoint,
                            onSubmitAccepted = { accepted++ },
                            save = {
                                checkpoint = it
                                true
                            },
                        )
                    }.exceptionOrNull()
                assertEquals(1, accepted)
                assertTrue(failure is NativeTurnUnconfirmed)
                assertEquals("adm", checkpoint.admissionId)
            } finally {
                socket.close()
            }
        }

    @Test
    fun authoritySubmitReceiptRequiresPositiveStatusMatchingSessionRefSubmissionIdAndNonBlankAdmissionId() =
        runTest {
            fun validRef(sessionId: String = "session-1") = JSONObject().put("session_id", sessionId)

            val rejectedReceipts =
                listOf(
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "started")
                        .put("success", false)
                        .put("ref", validRef()),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "started")
                        .put("profile", "peer")
                        .put("ref", validRef()),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "started")
                        .put("session_id", "other")
                        .put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "started").put("ref", validRef().put("ok", false)),
                    JSONObject().put("admission_id", "adm-1").put("status", "started").put("ref", validRef().put("profile_id", "peer")),
                    JSONObject().put("admission_id", "adm-1").put("status", "started").put("ref", validRef().put("admission_id", "other")),
                    // Missing or invalid status
                    JSONObject().put("admission_id", "adm-1").put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "").put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "unknown").put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "failed").put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "rejected").put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "error").put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "cancelled").put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "canceled").put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "denied").put("ref", validRef()),
                    // Out-of-contract statuses removed in Round 5 (canonical.py#L28-L42)
                    JSONObject().put("admission_id", "adm-1").put("status", "streaming").put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "completed").put("ref", validRef()),
                    JSONObject().put("admission_id", "adm-1").put("status", "succeeded").put("ref", validRef()),
                    // Missing or mismatched ref.session_id
                    JSONObject().put("admission_id", "adm-1").put("status", "admitted"),
                    JSONObject().put("admission_id", "adm-1").put("status", "admitted").put("ref", JSONObject()),
                    JSONObject().put("admission_id", "adm-1").put("status", "admitted").put("ref", validRef("")),
                    JSONObject().put("admission_id", "adm-1").put("status", "admitted").put("ref", validRef("   ")),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "admitted")
                        .put("ref", JSONObject().put("session_id", JSONObject.NULL)),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "admitted")
                        .put("ref", JSONObject().put("session_id", 123)),
                    JSONObject().put("admission_id", "adm-1").put("status", "admitted").put("ref", validRef("other-session")),
                    // Blank / missing admission_id, ok=false, error, or mismatched submission/input_id
                    JSONObject().put("admission_id", "").put("status", "admitted").put("ref", validRef()),
                    JSONObject().put("status", "admitted").put("ref", validRef()),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "admitted")
                        .put("ok", false)
                        .put("ref", validRef()),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "admitted")
                        .put("error", "rejected")
                        .put("ref", validRef()),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "admitted")
                        .put("input_id", "other-sub")
                        .put("ref", validRef()),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "admitted")
                        .put("submission_id", "other-sub")
                        .put("ref", validRef()),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "admitted")
                        .put("ref", validRef().put("input_id", "other-sub")),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "admitted")
                        .put("ref", validRef().put("submission_id", "other-sub")),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "admitted")
                        .put("replay_epoch", "another")
                        .put("ref", validRef()),
                    JSONObject()
                        .put("admission_id", "adm-1")
                        .put("status", "admitted")
                        .put("ref", validRef().put("replay_epoch", "another")),
                )

            for (badReceipt in rejectedReceipts) {
                var acceptedFired = false
                var lastSaved: NativeCheckpoint? = null
                val stream = NativeTurnStream(NativeCheckpoint("epoch-1", 4L))
                val socket = scriptedAuthorityConnection(submitReply = badReceipt)
                try {
                    val err =
                        runCatching {
                            stream.read(
                                connection = socket,
                                attached = NativeAttachment("session-1", "session-1", JSONObject()),
                                turn = LiveTurn(),
                                text = "测试消息",
                                submissionId = "sub-expected",
                                recovery = false,
                                checkpoint = NativeCheckpoint("epoch-1", 4L),
                                onSubmitAccepted = { acceptedFired = true },
                                save = {
                                    lastSaved = it
                                    true
                                },
                            )
                        }.exceptionOrNull()
                    assertTrue("Expected NativeTurnUnconfirmed for receipt=$badReceipt, got $err", err is NativeTurnUnconfirmed)
                    assertFalse("onSubmitAccepted must NOT fire for receipt=$badReceipt", acceptedFired)
                    assertEquals("admissionId must remain blank for receipt=$badReceipt", "", stream.admissionId)
                    assertTrue("A rejected echo does not disprove dispatch", lastSaved?.maybeAccepted == true)
                    val savedAdmission = lastSaved?.admissionId.orEmpty()
                    assertEquals(
                        "saved checkpoint must not record admissionId for receipt=$badReceipt",
                        "",
                        savedAdmission,
                    )
                } finally {
                    socket.close()
                }
            }

            // Canonical non-terminal whitelist statuses (case-insensitive) with matching ref.session_id succeed
            for (positiveStatus in listOf(
                "admitted",
                "queued",
                "running",
                "started",
                "ACCEPTED",
            )) {
                var acceptedFired = false
                val stream = NativeTurnStream(NativeCheckpoint("epoch-1", 4L))
                val goodReceipt =
                    JSONObject()
                        .put("admission_id", "adm-ok-$positiveStatus")
                        .put("status", positiveStatus)
                        .put("input_id", "sub-expected")
                        .put("submission_id", "sub-expected")
                        .put("execution_generation", 7L)
                        .put(
                            "ref",
                            JSONObject()
                                .put("session_id", "session-1")
                                .put("input_id", "sub-expected")
                                .put("submission_id", "sub-expected"),
                        )
                val completeEvent =
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("method", "event")
                        .put(
                            "params",
                            JSONObject()
                                .put("type", "message.complete")
                                .put("session_id", "session-1")
                                .put("seq", 5L)
                                .put("replay_epoch", "epoch-1")
                                .put("admission_id", "adm-ok-$positiveStatus")
                                .put("execution_generation", 7L)
                                .put("payload", JSONObject().put("status", "complete").put("text", "ok")),
                        )
                val socket = scriptedAuthorityConnection(submitReply = goodReceipt, eventAfterSubmit = completeEvent)
                try {
                    val result =
                        stream.read(
                            connection = socket,
                            attached = NativeAttachment("session-1", "session-1", JSONObject()),
                            turn = LiveTurn(),
                            text = "测试消息",
                            submissionId = "sub-expected",
                            recovery = false,
                            checkpoint = NativeCheckpoint("epoch-1", 4L),
                            onSubmitAccepted = { acceptedFired = true },
                            save = { true },
                        )
                    assertTrue("onSubmitAccepted must fire for status=$positiveStatus", acceptedFired)
                    assertEquals("adm-ok-$positiveStatus", stream.admissionId)
                    assertEquals("completed", result.status)
                } finally {
                    socket.close()
                }
            }

            // Canonical "terminal" status also succeeds with matching ref.session_id
            var terminalAccepted = false
            val terminalStream = NativeTurnStream(NativeCheckpoint("epoch-1", 4L))
            val terminalReceipt =
                JSONObject()
                    .put("admission_id", "adm-ok-terminal")
                    .put("status", "terminal")
                    .put("outcome", "completed")
                    .put("execution_generation", 7L)
                    .put("ref", JSONObject().put("session_id", "session-1"))
                    .put("result", JSONObject().put("final_response", "即时终态答复"))
            val terminalSocket = scriptedAuthorityConnection(submitReply = terminalReceipt, receiptReply = terminalReceipt)
            try {
                val result =
                    terminalStream.read(
                        connection = terminalSocket,
                        attached = NativeAttachment("session-1", "session-1", JSONObject()),
                        turn = LiveTurn(),
                        text = "测试消息",
                        submissionId = "sub-expected",
                        recovery = false,
                        checkpoint = NativeCheckpoint("epoch-1", 4L),
                        onSubmitAccepted = { terminalAccepted = true },
                        save = { true },
                    )
                assertTrue("onSubmitAccepted must fire for status=terminal", terminalAccepted)
                assertEquals("adm-ok-terminal", terminalStream.admissionId)
                assertEquals("completed", result.status)
            } finally {
                terminalSocket.close()
            }
        }

    private fun offerApproval(id: String): Part.Approval {
        turn.addApproval(ApprovalInfo(id, "computer_use: tap", "点击", listOf("once", "deny", "session", "always")))
        return turn.parts.filterIsInstance<Part.Approval>().single { it.requestId == id }
    }

    @Test
    fun stopBlocksNewAndQueuedApprovalsUntilAnExplicitRetry() =
        runTest {
            val sent = mutableListOf<JSONObject>()
            val link = scriptedAuthorityConnection(JSONObject(), approvals = sent)
            val session = SessionState("local").apply { live = turn }
            stream.connection = link
            try {
                val prompt = offerApproval("tap")
                stream.stopping = true
                answerNativeApproval(this, session, turn, prompt, "session") { true }
                assertNull(session.approvalBusy)
                stream.stopping = false
                testScheduler.runCurrent()
                assertTrue(sent.isEmpty())

                answerNativeApproval(this, session, turn, prompt, "once") { true }
                stream.stopping = true
                testScheduler.runCurrent()
                assertTrue(sent.isEmpty())
                assertNull(session.approvalBusy)
                assertNull((turn.parts.single() as Part.Approval).resolved)

                stream.stopping = false
                answerNativeApproval(this, session, turn, prompt, "deny") { true }
                testScheduler.runCurrent()
                assertEquals("deny", sent.single().getString("choice"))
            } finally {
                link.close()
            }
        }

    @Test
    fun missingSessionExpiresApprovalWithoutRetryingOrClaimingConsent() =
        runTest {
            val sent = mutableListOf<JSONObject>()
            val link = scriptedAuthorityConnection(JSONObject(), approvals = sent, approvalFailure = "not_found")
            val session = SessionState("local").apply { live = turn }
            stream.connection = link
            try {
                val prompt = offerApproval("tap")
                turn.waitingApproval = true
                answerNativeApproval(this, session, turn, prompt, "once") { true }
                testScheduler.runCurrent()
                assertEquals("invalid", (turn.parts.single() as Part.Approval).resolved)
                assertFalse(turn.waitingApproval)
                assertNull(turn.promptFeedback[prompt.requestId])
                assertNull(session.approvalBusy)
                answerNativeApproval(this, session, turn, prompt, "once") { true }
                testScheduler.runCurrent()
                assertEquals(1, sent.size)
            } finally {
                link.close()
            }
        }

    @Test
    fun privateApprovalSendsOnlyTheExplicitChoiceForTheOriginalRequest() =
        runTest {
            val sent = mutableListOf<JSONObject>()
            val link = scriptedAuthorityConnection(JSONObject(), approvals = sent)
            val session = SessionState("local").apply { live = turn }
            stream.connection = link
            try {
                for ((index, choice) in listOf("session", "once", "deny").withIndex()) {
                    val prompt = offerApproval("tap-$index")
                    answerNativeApproval(this, session, turn, prompt, "always") { true }
                    testScheduler.runCurrent()
                    assertEquals(index, sent.size)

                    repeat(2) { answerNativeApproval(this, session, turn, prompt, choice) { true } }
                    testScheduler.runCurrent()
                    assertEquals(index + 1, sent.size)
                    val params = sent.last()
                    assertEquals("session-1", params.getString("session_id"))
                    assertEquals(7L, params.getLong("execution_generation"))
                    assertEquals(prompt.requestId, params.getString("prompt_id"))
                    assertEquals(choice, params.getString("choice"))
                    assertEquals(choice, (turn.parts.last() as Part.Approval).resolved)
                    assertNull(session.approvalBusy)

                    answerNativeApproval(this, session, turn, prompt, choice) { true }
                    testScheduler.runCurrent()
                    assertEquals(index + 1, sent.size)
                }
            } finally {
                link.close()
            }
        }

    @Test
    fun reconnectBeforeDispatchDropsTheOldConfirmationAndAllowsAFreshChoice() =
        runTest {
            val sent = mutableListOf<JSONObject>()
            val original = scriptedAuthorityConnection(JSONObject(), approvals = sent)
            val replacement = scriptedAuthorityConnection(JSONObject(), approvals = sent)
            val session = SessionState("local").apply { live = turn }
            stream.connection = original
            try {
                val prompt = offerApproval("tap")
                answerNativeApproval(this, session, turn, prompt, "session") { true }
                stream.connection = replacement
                testScheduler.runCurrent()
                assertTrue(sent.isEmpty())
                assertNull(session.approvalBusy)
                assertNull((turn.parts.single() as Part.Approval).resolved)

                answerNativeApproval(this, session, turn, prompt, "once") { true }
                testScheduler.runCurrent()
                assertEquals("once", sent.single().getString("choice"))
            } finally {
                original.close()
                replacement.close()
            }
        }

    @Test
    fun pendingDecisionsDoNotSurviveGrantLossOrAReusedRequestId() =
        runTest {
            val sent = mutableListOf<JSONObject>()
            val link = scriptedAuthorityConnection(JSONObject(), approvals = sent)
            val session = SessionState("local").apply { live = turn }
            stream.connection = link
            try {
                var grant = 4
                val prompt = offerApproval("tap")
                answerNativeApproval(this, session, turn, prompt, "once") { grant == 4 }
                grant = 5 // regrant of a profile with the same name
                testScheduler.runCurrent()
                assertTrue(sent.isEmpty())
                assertNull(session.approvalBusy)

                answerNativeApproval(this, session, turn, prompt, "once") { grant == 5 }
                session.holdForAccessLoss()
                session.live = turn
                testScheduler.runCurrent()
                assertTrue(sent.isEmpty())

                session.sessionId = "other-session"
                answerNativeApproval(this, session, turn, prompt, "once") { true }
                testScheduler.runCurrent()
                assertTrue(sent.isEmpty())
                session.sessionId = "session-1"
                val foreign = prompt.copy()
                answerNativeApproval(this, session, turn, foreign, "session") { true }
                testScheduler.runCurrent()
                assertTrue(sent.isEmpty())
                answerNativeApproval(this, session, turn, prompt, "deny") { true }
                testScheduler.runCurrent()
                assertEquals("deny", sent.single().getString("choice"))
                assertNull(session.approvalBusy)
            } finally {
                link.close()
            }
        }

    @Test
    fun sendReceiptStallsKeepOutage() = recoveryDelays("prompt.receipt", directory = false)

    @Test
    fun sendReplayStallsKeepOutage() = recoveryDelays("session.events.since", directory = false)

    @Test
    fun directoryReceiptStallsKeepOutage() = recoveryDelays("prompt.receipt", directory = true)

    @Test
    fun directoryReplayStallsKeepOutage() = recoveryDelays("session.events.since", directory = true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun recoveryDelays(
        stall: String,
        directory: Boolean,
    ) = runTest {
        val budget = NativeReconnectBudget { testScheduler.currentTime }
        val receipt =
            JSONObject()
                .put("status", "running")
                .put("admission_id", "adm")
                .put("ref", JSONObject().put("session_id", "session-1"))
        val frames = mutableListOf<JSONObject>()
        var saved = NativeCheckpoint("epoch-1", 0L, if (directory) "adm" else "", maybeAccepted = directory)
        val live = LiveTurn()
        val reader = NativeTurnStream(saved)
        live.native = reader
        val delays = mutableListOf<Long>()

        suspend fun open(blocked: String?) =
            scriptedAuthorityConnection(receipt, timeoutMs = 45_000L, resume = false, frames = frames, stall = blocked)

        // A fresh send can arrive with an already attached first connection.
        val first = if (directory) null else open(null)
        val offered = first?.let { attachNative(it, "session-1", "sub") }

        suspend fun attempt(
            blocked: String?,
            quiet: Long = 0L,
            reuse: Boolean = false,
        ) {
            budget.beginAttempt()
            val link = if (reuse) checkNotNull(first) else open(blocked)
            val attached = if (reuse) checkNotNull(offered) else attachNative(link, "session-1", "sub")
            val start = testScheduler.currentTime
            var liveCount = 0
            val onLive = {
                liveCount++
                budget.connected()
            }
            val drop =
                if (blocked == null) {
                    launch {
                        while (reader.connection !== link) yield()
                        delay(quiet)
                        link.inbox.close()
                    }
                } else {
                    null
                }
            try {
                val save: (NativeCheckpoint) -> Boolean = {
                    saved = it
                    true
                }
                if (directory) {
                    reader.observeAttached(link, attached, live, onLive = onLive, save = save)
                } else {
                    reader.read(link, attached, live, "hello", "sub", !reuse, saved, onLive = onLive, save = save)
                }
                error("unexpected completion")
            } catch (error: Exception) {
                assertTrue(error.toString(), retryableNativeFailure(error))
                if (blocked != null) {
                    assertTrue(error is ApiException)
                    assertEquals(blocked, frames.last().getString("method"))
                }
                assertEquals(if (blocked == null) 1 else 0, liveCount)
                assertEquals(if (blocked == null) quiet else 45_000L, testScheduler.currentTime - start)
                assertFalse(budget.failed(retryableNativeFailure(error)))
            } finally {
                drop?.cancel()
                reader.connection = null
                link.close()
            }
            assertEquals("adm", saved.admissionId)
            assertTrue(saved.maybeAccepted)
            assertEquals("epoch-1", saved.epoch)
            assertEquals(0L, saved.firstSequence)
            val wait = budget.nextDelayMs()
            delays.add(wait)
            NativeReconnectWake.pause(wait)
        }
        if (!directory) attempt(null, reuse = true)
        val checkpoint = saved
        repeat(3) {
            attempt(stall)
            assertEquals(checkpoint, saved)
        }
        attempt(null, 14_999L)
        attempt(null, 15_000L)
        assertEquals(if (directory) 0 else 1, frames.count { it.getString("method") == "prompt.submit" })
        val prefix = if (directory) listOf(500L, 1_000L) else listOf(500L, 1_000L, 2_000L)
        assertEquals(prefix + listOf(30_000L, 30_000L, 500L), delays)
    }

    @Test fun sendReceiptTimeoutAfterCooldown() = silenceCheck(false, 5_000L)

    @Test fun observeReceiptTimeoutAfterCooldown() = silenceCheck(true, 5_000L)

    @Test fun sendReplayTimeoutAfterCooldown() = silenceCheck(false, 5_000L, replay = true)

    @Test fun observeReplayTimeoutAfterCooldown() = silenceCheck(true, 5_000L, replay = true)

    @Test fun receiptJustBeforeStable() = silenceCheck(false, 14_999L)

    @Test fun receiptAlreadyStable() = silenceCheck(true, 15_000L)

    @Test fun replayJustBeforeStable() = silenceCheck(true, 14_999L, replay = true)

    @Test fun replayAlreadyStable() = silenceCheck(false, 15_000L, replay = true)

    @Test fun successfulSlowCheckCounts() = silenceCheck(false, 5_000L, success = true)

    @Test fun successfulShortCheckDoesNotReset() = silenceCheck(true, 4_999L, success = true)

    @Test fun cancelPendingCheck() = silenceCheck(false, 5_000L, cancel = true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun silenceCheck(
        directory: Boolean,
        quiet: Long,
        replay: Boolean = false,
        success: Boolean = false,
        cancel: Boolean = false,
    ) = runTest {
        val budget = NativeReconnectBudget { testScheduler.currentTime }
        val frames = mutableListOf<JSONObject>()
        val running =
            JSONObject()
                .put("status", "running")
                .put("admission_id", "adm")
                .put("ref", JSONObject().put("session_id", "session-1"))
        var saved = NativeCheckpoint("epoch-1", 0L, if (directory) "adm" else "", maybeAccepted = directory)
        val reader = NativeTurnStream(saved)
        val live = LiveTurn().also { it.native = reader }
        val save: (NativeCheckpoint) -> Boolean = {
            saved = it
            true
        }

        suspend fun attempt(
            checkSilence: Boolean,
            first: Boolean = false,
        ): Long {
            budget.beginAttempt()
            val link =
                scriptedAuthorityConnection(
                    running,
                    timeoutMs = 45_000L,
                    resume = false,
                    frames = frames,
                    checkReply = if (replay) JSONObject(running.toString()).put("status", "terminal") else running,
                    stallCheck =
                        if (success) {
                            null
                        } else if (replay) {
                            "session.events.since"
                        } else {
                            "prompt.receipt"
                        },
                    delayCheck =
                        if (success) {
                            { reply ->
                                launch {
                                    delay(10_000L)
                                    reply()
                                }
                            }
                        } else {
                            null
                        },
                )
            val attached = attachNative(link, "session-1", "sub")
            val start = testScheduler.currentTime
            val owner = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!
            val trigger =
                launch {
                    while (reader.connection !== link) yield()
                    if (checkSilence) {
                        delay(quiet)
                        reader.checkAfterSilence(live, live.startedAt + testScheduler.currentTime)
                        if (cancel) {
                            delay(1L)
                            owner.cancel()
                        }
                        if (!success) return@launch
                        delay(10_000L)
                    }
                    link.inbox.close()
                }
            try {
                if (directory) {
                    reader.observeAttached(link, attached, live, onLive = budget::connected, save = save)
                } else {
                    reader.read(link, attached, live, "hello", "sub", !first, saved, onLive = budget::connected, save = save)
                }
                error("unexpected completion")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                assertTrue(e.toString(), retryableNativeFailure(e))
                if (checkSilence) {
                    assertEquals(quiet + if (success) 10_000L else 45_000L, testScheduler.currentTime - start)
                    if (!success) {
                        assertTrue(e is ApiException)
                        assertEquals(if (replay) "session.events.since" else "prompt.receipt", frames.last().getString("method"))
                    }
                }
                assertFalse(budget.failed(true))
            } finally {
                trigger.cancel()
                reader.connection = null
                link.close()
            }
            return budget.nextDelayMs()
        }
        assertEquals(500L, attempt(false, first = true))
        val checkpoint = saved
        assertEquals("adm", checkpoint.admissionId)
        assertTrue(checkpoint.maybeAccepted)
        delay(120_000L)
        assertEquals(30_000L, attempt(false))
        NativeReconnectWake.pause(30_000L)
        if (cancel) {
            var propagated = false
            val pending =
                launch {
                    try {
                        attempt(true)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        propagated = true
                        throw e
                    }
                }
            pending.join()
            assertTrue(propagated)
        } else {
            val wait = attempt(true)
            val stable = quiet >= 15_000L || (success && quiet == 5_000L)
            assertEquals(if (stable) 500L else 30_000L, wait)
            launch {
                delay(100L)
                NativeReconnectWake.fire()
            }
            val before = testScheduler.currentTime
            NativeReconnectWake.pause(wait)
            assertEquals(100L, testScheduler.currentTime - before)
            assertEquals(if (stable) 1_000L else 30_000L, attempt(false))
        }
        assertEquals(checkpoint, saved)
        assertEquals(
            1,
            frames.count { it.getString("method") == "prompt.receipt" && it.getJSONObject("params").optBoolean("include_result") },
        )
        assertEquals(if (directory) 0 else 1, frames.count { it.getString("method") == "prompt.submit" })
    }

    @Test
    fun replayGapNotifiesHistoryOnceAfterAdoptingTheSnapshotWithoutASubmission() =
        runTest {
            for (flags in listOf(emptyList(), listOf("truncated"), listOf("snapshot_required"), listOf("truncated", "snapshot_required"))) {
                val receipt =
                    JSONObject()
                        .put("status", "running")
                        .put("admission_id", "adm")
                        .put("ref", JSONObject().put("session_id", "session-1"))
                val reply = JSONObject().put("events", JSONArray()).put("replay_epoch", "epoch-1")
                flags.forEach { reply.put(it, true) }
                val frames = mutableListOf<JSONObject>()
                val link = scriptedAuthorityConnection(receipt, frames = frames, resume = false, replayReply = reply)
                val checkpoints = mutableListOf<Long>()
                val reader = NativeTurnStream(NativeCheckpoint("epoch-1", 2L, "adm", maybeAccepted = true))
                val live = LiveTurn().also { it.native = reader }
                try {
                    val attached = attachNative(link, "session-1", "sub")
                    attached.snapshot.put("last_sequence", 11L)
                    frames.clear()
                    val stop = IllegalStateException("Reached live event loop")
                    try {
                        reader.observeAttached(
                            link,
                            attached,
                            live,
                            onLive = { throw stop },
                            onReplayTruncated = {
                                assertTrue(reader.replayIncomplete)
                                checkpoints += reader.sequence
                            },
                            save = { true },
                        )
                        error("Unexpected terminal receipt")
                    } catch (caught: IllegalStateException) {
                        assertSame(stop, caught)
                    }
                    assertEquals(flags.toString(), if (flags.isEmpty()) emptyList() else listOf(11L), checkpoints)
                    assertEquals(flags.isNotEmpty(), reader.replayIncomplete)
                    assertEquals(listOf("prompt.receipt", "session.events.since"), frames.map { it.getString("method") })
                    assertEquals(2L, frames.last().getJSONObject("params").getLong("last_sequence"))
                } finally {
                    reader.connection = null
                    link.close()
                }
            }
        }

    private suspend fun scriptedAuthorityConnection(
        submitReply: JSONObject,
        eventAfterSubmit: JSONObject? = null,
        receiptReply: JSONObject = submitReply,
        approvals: MutableList<JSONObject>? = null,
        approvalFailure: String? = null,
        timeoutMs: Long = 101L,
        resume: Boolean = true,
        frames: MutableList<JSONObject>? = null,
        stall: String? = null,
        checkReply: JSONObject = receiptReply,
        stallCheck: String? = null,
        replayReply: JSONObject? = null,
        checkFailure: Int? = null,
        invalidCheck: Boolean = false,
        onEvents: (((JSONObject) -> Unit) -> Unit)? = null,
        delayCheck: ((() -> Unit) -> Unit)? = null,
    ): NativeGatewayConnection {
        var checking = false
        val transport = NativeGatewaySocket(timeoutMs, onUnused = NativeGatewaySocket::close, profile = "default")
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
                    if (method != "session.detach") frames?.add(request)
                    val check = method == "prompt.receipt" && request.getJSONObject("params").optBoolean("include_result")
                    if (check) checking = true
                    if (method == stall || (checking && method == stallCheck)) return true
                    val result =
                        when (method) {
                            "session.resume" -> nativeGatewayTestSnapshot("session-1", "epoch-1")
                            "session.detach" -> JSONObject().put("detached", true)
                            "config.set" -> JSONObject()
                            "approval.respond" -> {
                                val params = request.getJSONObject("params")
                                checkNotNull(approvals).add(params)
                                JSONObject().put("prompt_id", params.getString("prompt_id")).put("status", "resolved")
                            }
                            "prompt.submit" -> submitReply
                            "prompt.receipt" -> if (check) checkReply else receiptReply
                            "session.events.since" ->
                                replayReply ?: JSONObject().put("events", JSONArray()).put("replay_epoch", "epoch-1")
                            else -> JSONObject()
                        }
                    val ack =
                        JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("id", request.get("id"))
                            .put("result", result)
                    if (method == "approval.respond" && approvalFailure != null) {
                        ack.remove("result")
                        ack.put("error", JSONObject().put("code", 4004).put("data", JSONObject().put("reason", approvalFailure)))
                    }
                    if (check && invalidCheck) ack.remove("result")
                    if (check && checkFailure != null) {
                        ack.remove("result")
                        ack.put("error", JSONObject().put("code", checkFailure))
                    }
                    if (check && delayCheck != null) {
                        delayCheck { transport.onMessage(this, ack.toString()) }
                        return true
                    }
                    transport.onMessage(this, ack.toString())
                    if (method == "prompt.submit" && eventAfterSubmit != null) {
                        transport.onMessage(this, eventAfterSubmit.toString())
                    }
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
        val ready =
            JSONObject()
                .put("type", "gateway.ready")
                .put("payload", JSONObject().put("session_authority", true))

        fun event(params: JSONObject) {
            transport.onMessage(
                socket,
                JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("method", "event")
                    .put("params", params)
                    .toString(),
            )
        }
        event(ready)
        onEvents?.invoke(::event)
        return transport.acquire(receivePrompts = true).also {
            if (resume) it.call("session.resume", JSONObject().put("session_id", "session-1"))
        }
    }

    private suspend fun unacknowledgedPromptConnection(
        requests: MutableList<JSONObject>,
        accountIdentity: String? = null,
        onConfigSet: () -> Unit = {},
    ): NativeGatewayConnection {
        val transport =
            NativeGatewaySocket(
                100L,
                onUnused = NativeGatewaySocket::close,
                profile = "default",
                accountIdentity = accountIdentity,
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
                    if (method != "session.resume" && method != "session.detach") requests.add(request)
                    val result =
                        when (method) {
                            "session.resume" -> nativeGatewayTestSnapshot("session-1", "epoch-1")
                            "session.detach" -> JSONObject().put("detached", true)
                            "config.set" -> {
                                onConfigSet()
                                JSONObject()
                            }
                            else -> null
                        }
                    if (result != null) {
                        val ack =
                            JSONObject()
                                .put("jsonrpc", "2.0")
                                .put("id", request.get("id"))
                                .put("result", result)
                        transport.onMessage(this, ack.toString())
                    }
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
        val ready =
            JSONObject()
                .put("type", "gateway.ready")
                .put("payload", JSONObject().put("session_authority", true))
        transport.onMessage(
            socket,
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("method", "event")
                .put("params", ready)
                .toString(),
        )
        return transport.acquire(receivePrompts = true).also {
            it.call("session.resume", JSONObject().put("session_id", "session-1"))
        }
    }

    @Test
    fun definitePreAdmissionWhitelistKeepsUncertainRpcFailuresPending() {
        val definite =
            listOf(
                NativeGatewayRpcException(-32602, "invalid_params"),
                NativeGatewayRpcException(4003, "permission_denied"),
                NativeGatewayRpcException(4003, "profile_mismatch"),
                NativeGatewayRpcException(4009, "session_busy"),
                NativeGatewayRpcException(4001, "queue_full"),
                NativeGatewayRpcException(-32601, "method_not_found"),
                NativeGatewayRpcException(4001, "unsupported_control"),
                NativeGatewayRpcException(401, ""),
                NativeGatewayRpcException(403, ""),
                NativeGatewayRpcException(429, ""),
            )
        definite.forEach { assertTrue("${it.code}:${it.reason}", it.isDefinitePreAdmissionRejection()) }

        val uncertain =
            listOf(
                NativeGatewayRpcException(408, ""),
                NativeGatewayRpcException(500, ""),
                NativeGatewayRpcException(502, ""),
                NativeGatewayRpcException(503, ""),
                NativeGatewayRpcException(504, ""),
                NativeGatewayRpcException(5001, ""),
                NativeGatewayRpcException(-32603, ""),
                NativeGatewayRpcException(4001, "timeout"),
                NativeGatewayRpcException(4001, "internal_error"),
                NativeGatewayRpcException(4001, "storage_unavailable"),
                NativeGatewayRpcException(4001, "service_unavailable"),
                NativeGatewayRpcException(4001, "runtime_draining"),
                NativeGatewayRpcException(4001, "unknown_execution"),
                NativeGatewayRpcException(4001, "admission_conflict"),
                NativeGatewayRpcException(4001, "admission_started"),
                NativeGatewayRpcException(4001, ""),
                NativeGatewayRpcException(500, "invalid_params"),
            )
        uncertain.forEach { assertFalse("${it.code}:${it.reason}", it.isDefinitePreAdmissionRejection()) }
    }

    @Test
    fun submitPromptKeepsUncertainCheckpointOnServerErrorAndClearsOnDefiniteRefusal() =
        runTest {
            suspend fun runCase(
                code: Int,
                reason: String,
            ): NativeCheckpoint {
                val transport = NativeGatewaySocket(100L, onUnused = NativeGatewaySocket::close, profile = "default")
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
                            val req = JSONObject(text)
                            val method = req.getString("method")
                            val reply =
                                JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", req.get("id"))
                            when (method) {
                                "session.resume" -> reply.put("result", nativeGatewayTestSnapshot("session-1", "epoch-1"))
                                "session.detach" -> reply.put("result", JSONObject().put("detached", true))
                                "config.set" -> reply.put("result", JSONObject())
                                "prompt.submit" ->
                                    reply.put(
                                        "error",
                                        JSONObject().put("code", code).put("data", JSONObject().put("reason", reason)),
                                    )
                                else -> reply.put("result", JSONObject())
                            }
                            transport.onMessage(this, reply.toString())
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
                val ready =
                    JSONObject()
                        .put("type", "gateway.ready")
                        .put("payload", JSONObject().put("session_authority", true))
                transport.onMessage(
                    socket,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("method", "event")
                        .put("params", ready)
                        .toString(),
                )
                val link = transport.acquire(receivePrompts = true)
                var latest = NativeCheckpoint("epoch-1", 0L)
                try {
                    val attached = attachNative(link, "session-1", "sub-1")
                    runCatching {
                        NativeTurnStream(latest).read(
                            link,
                            attached,
                            LiveTurn(),
                            "hello",
                            "sub-1",
                            false,
                            latest,
                            save = {
                                latest = it
                                true
                            },
                        )
                    }
                    return latest
                } finally {
                    link.close()
                }
            }

            assertTrue(runCase(-32603, "internal_error").maybeAccepted)
            assertTrue(runCase(5001, "storage_unavailable").maybeAccepted)
            assertFalse(runCase(4003, "permission_denied").maybeAccepted)
            assertFalse(runCase(4009, "session_busy").maybeAccepted)
        }

    @Test
    fun verifyReferencesPropagatesBackoffAndDeferredExceptions() =
        runTest {
            val link = scriptedAuthorityConnection(JSONObject())
            try {
                val attached = attachNative(link, "session-1", "sub-ref")
                val target = ReferenceTarget("default", "proj", attached.storedSessionId)
                val refs = ReferenceSelection(target, listOf(SessionReference("other-session", "Prior")))
                val checkpoint = NativeCheckpoint("epoch-1", 0L, references = refs)
                val backoff = AuthRefreshBackoffApiException(AuthRefreshBackoffException(429, 5_000L))
                val deferred = ServiceReadDeferred(ServiceIssue.RATE_LIMITED, 5_000L)

                val caughtBackoff =
                    runCatching {
                        NativeTurnStream(checkpoint).read(
                            link,
                            attached,
                            LiveTurn(),
                            "hello",
                            "sub-ref",
                            false,
                            checkpoint,
                            checkReferences = { throw backoff },
                            save = { true },
                        )
                    }.exceptionOrNull()
                assertSame(backoff, caughtBackoff)

                val caughtDeferred =
                    runCatching {
                        NativeTurnStream(checkpoint).read(
                            link,
                            attached,
                            LiveTurn(),
                            "hello",
                            "sub-ref",
                            false,
                            checkpoint,
                            checkReferences = { throw deferred },
                            save = { true },
                        )
                    }.exceptionOrNull()
                assertSame(deferred, caughtDeferred)
            } finally {
                link.close()
            }
        }

    private fun approvalFrame(): JSONObject =
        JSONObject()
            .put("type", "approval.request")
            .put("session_id", "session-1")
            .put("replay_epoch", "epoch-1")
            .put("seq", 5L)
            .put(
                "payload",
                JSONObject()
                    .put("execution_generation", 7L)
                    .put("prompt_id", "tap")
                    .put("command", "computer_use: tap")
                    .put("choices", JSONArray(listOf("once", "deny"))),
            )

    private fun completionFrame(seq: Long): JSONObject =
        approvalFrame()
            .put("seq", seq)
            .put("type", "message.complete")
            .put("admission_id", "admission-1")
            .put("execution_generation", 7L)
            .put("payload", JSONObject().put("status", "completed").put("text", "live"))

    private fun runningReceipt(): JSONObject =
        JSONObject()
            .put("status", "running")
            .put("admission_id", "admission-1")
            .put("execution_generation", 7L)
            .put("ref", JSONObject().put("session_id", "session-1"))

    private suspend fun delayedReceiptLink(
        release: CompletableDeferred<() -> Unit>,
        frames: MutableList<JSONObject>,
        terminal: Boolean = false,
        checkFailure: Int? = null,
        invalidCheck: Boolean = false,
        onEvents: (((JSONObject) -> Unit) -> Unit)? = null,
    ): NativeGatewayConnection {
        val reply = runningReceipt()
        if (terminal) {
            reply
                .put("status", "terminal")
                .put("outcome", "completed")
                .put("result", JSONObject().put("final_response", "receipt"))
        }
        return scriptedAuthorityConnection(
            runningReceipt(),
            timeoutMs = 45_000L,
            resume = false,
            frames = frames,
            checkReply = reply,
            checkFailure = checkFailure,
            invalidCheck = invalidCheck,
            onEvents = onEvents,
            delayCheck = { release.complete(it) },
        )
    }

    private suspend fun observeStatus(
        link: NativeGatewayConnection,
        receipts: MutableList<String>,
        manual: Boolean = true,
        attached: NativeAttachment? = null,
    ): NativeCompletion =
        stream.observeAttached(
            link,
            attached ?: attachNative(link, "session-1", "sub"),
            turn,
            onLive = { if (manual) stream.reviewStatus() },
            onReceipt = { receipts += it.clean("status") },
            save = { true },
        )

    private fun List<JSONObject>.statusReadCount() =
        count { it.getString("method") == "prompt.receipt" && it.getJSONObject("params").optBoolean("include_result") }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun delayedSilentReceiptDoesNotHideApprovalOrOverwriteMoreRecentProgress() =
        runTest {
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames)
            val receipts = mutableListOf<String>()
            stream.silentClockMs = { testScheduler.currentTime }
            val reader = launch { observeStatus(link, receipts, manual = false) }
            try {
                val reply = release.await()
                assertEquals(45_000L, testScheduler.currentTime)
                link.inbox.send(approvalFrame().put("session_id", "another"))
                testScheduler.runCurrent()
                assertFalse(turn.waitingApproval)
                link.inbox.send(approvalFrame())
                testScheduler.runCurrent()
                assertTrue(turn.waitingApproval)
                val approval = turn.parts.filterIsInstance<Part.Approval>().single()
                assertEquals("tap", approval.requestId)
                assertEquals(5L, stream.sequence)
                testScheduler.advanceTimeBy(44_999L)
                stream.reviewStatus()
                assertEquals("正在核对记录…", stream.receiptHint)
                stream.checkAfterSilence(turn, turn.startedAt + 180_000L)
                reply()
                testScheduler.runCurrent()
                assertEquals(1, frames.statusReadCount())
                assertEquals(listOf("running"), receipts)
                assertNull(stream.receiptHint)
                assertTrue(turn.waitingApproval)
                // Restart the existing silence schedule at the event, not at the late response.
                testScheduler.advanceTimeBy(1L)
                testScheduler.runCurrent()
                assertEquals(2, frames.statusReadCount())
                assertFalse(frames.any { it.getString("method") in setOf("prompt.submit", "approval.respond") })
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun liveCompletionCancelsLookupAndItsLateTerminalReceiptCannotReplaceTheAnswer() =
        runTest {
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames, terminal = true)
            val receipts = mutableListOf<String>()
            val reader = launch { assertEquals("completed", observeStatus(link, receipts).status) }
            try {
                val reply = release.await()
                link.inbox.send(completionFrame(5L))
                testScheduler.runCurrent()
                assertTrue(reader.isCompleted)
                assertEquals("live", turn.streamedText)
                reply()
                testScheduler.runCurrent()
                assertEquals(listOf("running"), receipts)
                assertEquals("live", turn.streamedText)
                assertEquals(1, frames.statusReadCount())
                assertEquals(0L, testScheduler.currentTime)
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun readyTerminalReceiptSettlesOnceEvenWithFramesAlreadyQueued() =
        runTest {
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames, terminal = true)
            val receipts = mutableListOf<String>()
            val reader = launch { observeStatus(link, receipts) }
            try {
                val reply = release.await()
                link.inbox.send(approvalFrame())
                testScheduler.runCurrent()
                assertTrue(turn.waitingApproval)
                repeat(128) { link.inbox.send(approvalFrame().put("seq", 6L + it)) }
                reply()
                repeat(127) { link.inbox.send(approvalFrame().put("seq", 134L + it)) }
                testScheduler.runCurrent()
                assertTrue(reader.isCompleted)
                assertEquals(133L, stream.sequence)
                assertEquals(listOf("running", "terminal"), receipts)
                assertEquals("receipt", turn.streamedText)
                assertEquals(1, frames.statusReadCount())
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @Test
    fun detachedReaderRejectsALateTerminalReceiptBeforePublishingIt() =
        runTest {
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames, terminal = true)
            val receipts = mutableListOf<String>()
            val reader =
                launch {
                    try {
                        observeStatus(link, receipts)
                        error("Old connection settled a new turn")
                    } catch (_: NativeTurnUnconfirmed) {
                        // The old lookup owns neither the replacement nor its progress.
                    }
                }
            try {
                val reply = release.await()
                turn.native = NativeTurnStream(NativeCheckpoint("epoch-2", 0L, "other"))
                reply()
                reader.join()
                assertEquals(listOf("running"), receipts)
                assertEquals("", turn.streamedText)
                assertEquals(1, frames.statusReadCount())
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun receivingApprovalDoesNotRestartTheReceiptTimeout() =
        runTest {
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames)
            val reader =
                launch {
                    try {
                        observeStatus(link, mutableListOf())
                        error("Unexpected completion")
                    } catch (error: ApiException) {
                        assertTrue(error.retryable)
                    }
                }
            try {
                release.await()
                testScheduler.advanceTimeBy(10_000L)
                link.inbox.send(approvalFrame())
                testScheduler.runCurrent()
                assertTrue(turn.waitingApproval)
                reader.join()
                assertEquals(45_000L, testScheduler.currentTime)
                assertEquals(1, frames.statusReadCount())
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun directoryChecksRespectFreshApprovalButForeignPromptsDoNotDelayTheNextCheck() =
        runTest {
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames)
            stream.silentClockMs = { testScheduler.currentTime }
            val reader = launch { observeStatus(link, mutableListOf()) }
            try {
                val reply = release.await()
                testScheduler.advanceTimeBy(40_000L)
                link.inbox.send(approvalFrame())
                testScheduler.runCurrent()
                assertTrue(turn.waitingApproval)
                assertTrue(turn.lastEventAt >= turn.startedAt)
                testScheduler.advanceTimeBy(4_000L)
                reply()
                testScheduler.runCurrent()
                testScheduler.advanceTimeBy(2_000L)
                stream.checkAfterSilence(turn, turn.startedAt + 46_000L)
                testScheduler.runCurrent()
                assertEquals(1, frames.statusReadCount())
                testScheduler.advanceTimeBy(38_999L)
                link.inbox.send(approvalFrame().put("seq", 6L).put("admission_id", "another"))
                link.inbox.send(approvalFrame().put("seq", 7L).put("execution_generation", 8L))
                testScheduler.runCurrent()
                assertEquals(1, frames.statusReadCount())
                testScheduler.advanceTimeBy(1L)
                testScheduler.runCurrent()
                assertEquals(2, frames.statusReadCount())
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @Test fun aQueuedCompletionSurvivesATransientReceiptFailure() = queuedCompletionOnFailure(5001)

    @Test fun aCompletionQueuedBeforePermissionFailureStillSettles() = queuedCompletionOnFailure(4003)

    private enum class ReceiptOrder { Queued, FailureFirst, CompletionFirst, AfterApproval, DuringApproval, Full, Outcome }

    @Test fun terminalOutcomeStillSettlesWhenStatusIsNotTerminal() = queuedCompletionOnFailure(5001, ReceiptOrder.Outcome)

    @Test fun aReceiptDoesNotTakeAnEventSlotFromAFullInbox() = queuedCompletionOnFailure(5001, ReceiptOrder.Full)

    @Test fun permissionFailureAfterApprovalPrecedesTheNextFrame() = queuedCompletionOnFailure(4003, ReceiptOrder.AfterApproval)

    @Test fun permissionFailureWhileApprovalIsQueuedPrecedesTheNextFrame() = queuedCompletionOnFailure(4003, ReceiptOrder.DuringApproval)

    @Test fun temporaryFailureAfterApprovalStillAcceptsTheCompletion() = queuedCompletionOnFailure(5001, ReceiptOrder.AfterApproval)

    @Test fun permissionFailureBeforeCompletionInOneDispatchTurnWins() = queuedCompletionOnFailure(4003, ReceiptOrder.FailureFirst)

    @Test fun anAlreadyDeliveredCompletionDoesNotDependOnALaterCheck() = queuedCompletionOnFailure(4003, ReceiptOrder.CompletionFirst)

    @Test fun aTransientFailureBeforeCompletionInOneDispatchTurnDoesNotHideIt() = queuedCompletionOnFailure(5001, ReceiptOrder.FailureFirst)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun queuedCompletionOnFailure(
        code: Int,
        order: ReceiptOrder = ReceiptOrder.Queued,
    ) = runTest {
        val release = CompletableDeferred<() -> Unit>()
        val frames = mutableListOf<JSONObject>()
        lateinit var event: (JSONObject) -> Unit
        val link = delayedReceiptLink(release, frames, checkFailure = code, onEvents = { event = it })
        val receipts = mutableListOf<String>()
        var failure: Int? = null
        val reader =
            launch {
                try {
                    assertEquals("completed", observeStatus(link, receipts).status)
                } catch (error: NativeGatewayRpcException) {
                    failure = error.code
                }
            }
        try {
            val fail = release.await()
            // Do not advance the scheduler between arrivals. Both continuations are runnable.
            when (order) {
                ReceiptOrder.Queued -> {
                    event(approvalFrame())
                    event(completionFrame(6L))
                    fail()
                }
                ReceiptOrder.Full -> {
                    event(approvalFrame())
                    repeat(511) { event(approvalFrame().put("seq", 6L + it)) }
                    fail()
                    event(completionFrame(517L))
                }
                ReceiptOrder.AfterApproval -> {
                    event(approvalFrame())
                    launch {
                        fail()
                        event(completionFrame(6L))
                    }
                }
                ReceiptOrder.DuringApproval -> {
                    event(approvalFrame())
                    fail()
                    event(completionFrame(6L))
                }
                ReceiptOrder.Outcome -> {
                    fail()
                    val terminal = completionFrame(5L)
                    terminal.getJSONObject("payload").put("status", "running").put("outcome", "completed")
                    event(terminal)
                }
                ReceiptOrder.FailureFirst -> {
                    fail()
                    event(completionFrame(5L))
                }
                ReceiptOrder.CompletionFirst -> {
                    event(completionFrame(5L))
                    fail()
                }
            }
            testScheduler.runCurrent()
            assertTrue(reader.isCompleted)
            val denied = code == 4003 && order !in setOf(ReceiptOrder.CompletionFirst, ReceiptOrder.Queued)
            assertEquals(if (denied) code else null, failure)
            assertEquals(if (denied) "" else "live", turn.streamedText)
            assertEquals(listOf("running"), receipts)
            assertEquals(1, frames.statusReadCount())
            assertEquals(0L, testScheduler.currentTime)
        } finally {
            reader.cancel()
            reader.join()
            link.close()
        }
    }

    @Test fun theSilentTimeoutAndAnIdleDirectoryTickShareOneLookup() = simultaneousSilenceChecks(directoryFirst = false)

    @Test fun anIdleDirectoryTickAndTheSilentTimeoutShareOneLookup() = simultaneousSilenceChecks(directoryFirst = true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun simultaneousSilenceChecks(directoryFirst: Boolean) =
        runTest {
            val frames = mutableListOf<JSONObject>()
            val link = scriptedAuthorityConnection(runningReceipt(), resume = false, frames = frames)
            val attached = attachNative(link, "session-1", "sub")
            stream.silentClockMs = { testScheduler.currentTime }

            fun tick() =
                launch {
                    delay(45_000L)
                    stream.checkAfterSilence(turn, turn.startedAt + 45_000L)
                }

            if (directoryFirst) tick()
            val reader = launch { stream.observeAttached(link, attached, turn, save = { true }) }
            if (!directoryFirst) tick()
            try {
                testScheduler.advanceTimeBy(45_001L)
                assertEquals(1, frames.statusReadCount())
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun directoryHintCannotReplaceAnExplicitStopReviewAtTheTimeout() =
        runTest {
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames)
            val attached = attachNative(link, "session-1", "sub")
            val receipts = mutableListOf<String>()
            stream.silentClockMs = { testScheduler.currentTime }
            val reader =
                launch {
                    stream.observeAttached(link, attached, turn, onReceipt = { receipts += it.clean("status") }, save = { true })
                }
            launch {
                delay(45_000L)
                stream.checkStopReceipt()
                stream.checkAfterSilence(turn, turn.startedAt + 45_000L)
            }
            try {
                val reply = release.await()
                link.inbox.send(approvalFrame())
                testScheduler.runCurrent()
                reply()
                testScheduler.runCurrent()
                assertTrue(turn.waitingApproval)
                assertEquals(1, frames.statusReadCount())
                assertEquals(listOf("running", "running"), receipts)
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun duplicateQuestionAndUnrelatedSettlementDoNotPostponeTheSilenceCheck() =
        runTest {
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames)
            stream.silentClockMs = { testScheduler.currentTime }
            val attached = attachNative(link, "session-1", "sub")
            val reader = launch { observeStatus(link, mutableListOf(), manual = false, attached = attached) }
            try {
                fun question(seq: Long) =
                    approvalFrame()
                        .put("type", "clarify.request")
                        .put("seq", seq)
                        .put("payload", JSONObject().put("execution_generation", 7L).put("prompt_id", "q").put("question", "Where?"))

                testScheduler.advanceTimeBy(10_000L)
                link.inbox.send(question(5L))
                testScheduler.runCurrent()
                val original = turn.parts.filterIsInstance<Part.Clarify>().single()
                assertEquals("q", original.requestId)
                testScheduler.advanceTimeBy(42_000L)
                link.inbox.send(question(6L))
                link.inbox.send(
                    question(7L)
                        .put("type", "clarify.settled")
                        .put("payload", JSONObject().put("execution_generation", 7L).put("prompt_id", "other")),
                )
                testScheduler.advanceTimeBy(3_000L)
                assertEquals(7L, stream.sequence)
                assertEquals(original, turn.parts.filterIsInstance<Part.Clarify>().single())
                assertEquals(0, frames.statusReadCount())
                testScheduler.runCurrent()
                assertEquals(1, frames.statusReadCount())
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @Test fun aReplayGapDuringALookupCountsTheTimeConnectedBeforeTheGap() = replayGapDuringCheck(failureFirst = false)

    @Test fun replayGapAfterARejectedCheckPreservesTheFailedCheckBudget() = replayGapDuringCheck(failureFirst = true)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun replayGapDuringCheck(failureFirst: Boolean) =
        runTest {
            val budget = NativeReconnectBudget { testScheduler.currentTime }
            budget.beginAttempt()
            assertFalse(budget.failed(true))
            assertEquals(500L, budget.nextDelayMs())
            budget.beginAttempt()
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames, checkFailure = if (failureFirst) 5001 else null)
            var rejected: Int? = null
            val reader =
                launch {
                    try {
                        stream.observeAttached(
                            link,
                            attachNative(link, "session-1", "sub"),
                            turn,
                            onLive = {
                                budget.connected()
                                stream.reviewStatus()
                            },
                            save = { true },
                        )
                        error("Expected a replay gap")
                    } catch (_: NativeReconnectNeeded) {
                        assertFalse(budget.failed(true))
                    } catch (failure: NativeGatewayRpcException) {
                        rejected = failure.code
                        assertFalse(budget.failed(true))
                    }
                }
            try {
                val reply = release.await()
                testScheduler.advanceTimeBy(NATIVE_RECONNECT_STABLE_MS)
                if (failureFirst) reply()
                link.inbox.send(approvalFrame().put("type", "session.replay_gap"))
                link.inbox.send(completionFrame(6L))
                testScheduler.runCurrent()
                assertTrue(reader.isCompleted)
                if (!failureFirst) reply()
                assertEquals(if (failureFirst) 1_000L else 500L, budget.nextDelayMs())
                assertEquals(if (failureFirst) 5001 else null, rejected)
                assertEquals("", turn.streamedText)
                assertEquals(1, frames.statusReadCount())
                assertEquals(4L, stream.sequence)
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @Test
    fun revokedAccountCannotPublishEvenAPreviouslyQueuedCompletion() =
        runTest {
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames, terminal = true)
            val revoked = nativeAuthenticationChanged()
            val reader =
                launch {
                    try {
                        observeStatus(link, mutableListOf())
                        error("Unexpected delivery after logout")
                    } catch (failure: ApiException) {
                        assertSame(revoked, failure)
                    }
                }
            try {
                val reply = release.await()
                link.inbox.send(completionFrame(5L))
                reply()
                link.terminate(revoked, discardBuffered = true)
                reader.join()
                assertEquals("", turn.streamedText)
                assertEquals(1, frames.statusReadCount())
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @Test fun failedCheckCannotPublishNewPromptsOrAdvanceTheCursor() = afterBadReply(malformed = false)

    @Test fun invalidWireReplyCannotAuthorizeALaterCompletion() = afterBadReply(malformed = true)

    @Test fun missingCompletionStatusKeepsTheReplayCursor() = afterBadReply(malformed = false, payload = JSONObject())

    @Test
    fun nonterminalCompletionStatusKeepsTheReplayCursor() =
        afterBadReply(malformed = false, payload = JSONObject().put("status", "running"))

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun afterBadReply(
        malformed: Boolean,
        payload: JSONObject? = null,
    ) = runTest {
        val release = CompletableDeferred<() -> Unit>()
        val frames = mutableListOf<JSONObject>()
        val link = delayedReceiptLink(release, frames, checkFailure = if (malformed) null else 5001, invalidCheck = malformed)
        val reader =
            launch {
                try {
                    observeStatus(link, mutableListOf())
                    error("Unexpected completion")
                } catch (failure: NativeGatewayRpcException) {
                    assertFalse(malformed)
                    assertEquals(5001, failure.code)
                } catch (failure: ApiException) {
                    assertTrue(malformed && failure.retryable)
                }
            }
        try {
            val reply = release.await()
            reply()
            link.inbox.send(completionFrame(5L).put("type", "message.delta"))
            link.inbox.send(approvalFrame().put("seq", 6L))
            link.inbox.send(completionFrame(7L).put("execution_generation", 8L))
            link.inbox.send(completionFrame(8L).put("admission_id", "another"))
            if (malformed) link.inbox.send(completionFrame(9L))
            if (payload != null) link.inbox.send(completionFrame(9L).put("payload", payload))
            reader.join()
            if (payload != null) {
                val nextFrames = mutableListOf<JSONObject>()
                val next = scriptedAuthorityConnection(runningReceipt(), resume = false, frames = nextFrames)
                val nextAttached = attachNative(next, "session-1", "sub")
                val recovery = launch { observeStatus(next, mutableListOf(), manual = false, attached = nextAttached) }
                try {
                    testScheduler.runCurrent()
                    val replay = nextFrames.single { it.getString("method") == "session.events.since" }
                    assertEquals(4L, replay.getJSONObject("params").getLong("last_sequence"))
                } finally {
                    recovery.cancel()
                    recovery.join()
                    next.close()
                }
            }
            assertEquals(4L, stream.sequence)
            assertNull(stream.receiptHint)
            assertTrue(turn.parts.isEmpty())
            assertFalse(turn.waitingApproval)
            assertEquals("", turn.streamedText)
            assertEquals(1, frames.statusReadCount())
        } finally {
            reader.cancel()
            reader.join()
            link.close()
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun localPromptExpiryIsNotServerProgress() =
        runTest {
            val release = CompletableDeferred<() -> Unit>()
            val frames = mutableListOf<JSONObject>()
            val link = delayedReceiptLink(release, frames)
            stream.silentClockMs = { testScheduler.currentTime }
            val attached = attachNative(link, "session-1", "sub")
            val reader = launch { observeStatus(link, mutableListOf(), manual = false, attached = attached) }
            try {
                testScheduler.advanceTimeBy(44_000L)
                val pending =
                    JSONObject()
                        .put("prompt_id", "old")
                        .put("question", "Where?")
                        .put("deadline_at", 0L)
                turn.showClarification(requireNotNull(nativeSingleClarification(pending)))
                link.inbox.send(approvalFrame().put("type", "clarify.settled"))
                testScheduler.advanceTimeBy(1_000L)
                val expired = turn.parts.filterIsInstance<Part.Clarify>().single()
                assertEquals("expired", expired.resolved)
                assertEquals(5L, stream.sequence)
                assertEquals(0, frames.statusReadCount())
                testScheduler.runCurrent()
                assertEquals(1, frames.statusReadCount())
            } finally {
                reader.cancel()
                reader.join()
                link.close()
            }
        }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun silentRunningTurnReconcilesReadOnlyAfter300SecondsWithoutResending() =
        runTest {
            val running =
                JSONObject()
                    .put("status", "running")
                    .put("admission_id", "adm-silent")
                    .put("execution_generation", 7L)
                    .put("ref", JSONObject().put("session_id", "session-1"))
            val frames = mutableListOf<JSONObject>()
            val pollTimes = mutableListOf<Long>()
            val link =
                scriptedAuthorityConnection(
                    submitReply = running,
                    receiptReply = running,
                    checkReply = running,
                    timeoutMs = 30_000L,
                    resume = false,
                    frames = frames,
                    delayCheck = { reply ->
                        pollTimes += testScheduler.currentTime
                        reply()
                    },
                )
            val live = LiveTurn()
            var saved = NativeCheckpoint("epoch-1", 0L)
            val reader = NativeTurnStream(saved).also { it.silentClockMs = { testScheduler.currentTime } }
            live.native = reader
            try {
                val attached = attachNative(link, "session-1", "sub-silent")
                val receiptReady = CompletableDeferred<Unit>()
                val readerJob =
                    launch {
                        reader.read(
                            link,
                            attached,
                            live,
                            "长期运行任务",
                            "sub-silent",
                            false,
                            saved,
                            onReceipt = { receiptReady.complete(Unit) },
                        ) {
                            saved = it
                            true
                        }
                    }
                // submitPrompt hops through Dispatchers.IO; wait until the receipt enters the select loop.
                var waited = 0
                while (!receiptReady.isCompleted && waited < 500) {
                    testScheduler.runCurrent()
                    if (!receiptReady.isCompleted) Thread.sleep(10L)
                    waited++
                }
                assertTrue("prompt.submit receipt did not arrive in time", receiptReady.isCompleted)
                testScheduler.runCurrent()
                testScheduler.advanceTimeBy(314_999L)
                testScheduler.runCurrent()
                assertFalse(readerJob.isCompleted)
                assertEquals(listOf(45_000L, 105_000L, 195_000L), pollTimes)
                assertEquals("仍在执行，暂未收到新输出。", reader.receiptHint)
                assertEquals(1, frames.count { it.getString("method") == "prompt.submit" })

                testScheduler.advanceTimeBy(1L)
                testScheduler.runCurrent()
                assertFalse(readerJob.isCompleted)
                assertEquals(listOf(45_000L, 105_000L, 195_000L, 315_000L), pollTimes)
                assertEquals(1, frames.count { it.getString("method") == "prompt.submit" })
                readerJob.cancel()
                readerJob.join()
            } finally {
                link.close()
            }
        }
}

private fun nativeGatewayTestSnapshot(
    sessionId: String,
    epoch: String,
) = JSONObject()
    .put("session_id", sessionId)
    .put("replay_epoch", epoch)
    .put("last_sequence", 0L)
    .put("subscription_id", "subscription-$sessionId")
