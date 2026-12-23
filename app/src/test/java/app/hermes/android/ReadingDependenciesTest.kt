package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadingDependenciesTest {
    @Test
    fun streamingPreservesPromptAndToolInputsButSameLengthUpdatesAndExpiryAreVisible() {
        val approval = Part.Approval("gate", "检查文件", "", listOf("once", "deny"))
        val question = Part.Clarify("question", emptyList(), batch = false)
        val tool = Part.Tool("call", "read_file", "running", "", "", 0L, false, truncated = true)
        val turn = LiveTurn().apply { parts = listOf(approval, tool, question, Part.Text("甲")) }
        val chat =
            SessionState("reading").apply {
                botProfile = "default"
                sessionId = "private"
                live = turn
            }
        val prompts = turn.promptParts
        val tools = turn.toolParts
        val notices = chat.messageRequests()
        assertEquals(listOf("approval:gate", "clarify:question"), notices.map { it.section })
        assertTrue(turn.hasOpenApproval)
        assertTrue(turn.hasOpenClarification)
        assertEquals("待输入", chat.directoryStatus())
        val old = buildToolFullOutputMap(emptyList(), turn, emptyMap())
        assertTrue(old.getValue(tool.outputKey).truncated)
        repeat(20) { turn.appendText("继续。") }
        assertSame(prompts, turn.promptParts)
        assertSame(tools, turn.toolParts)
        assertEquals(notices, chat.messageRequests())

        val corrected = tool.copy(status = "completed", result = "读回内容", truncated = false)
        turn.parts = listOf(approval.copy(expiresAt = 1L), corrected, question, Part.Text("乙"))
        assertEquals(listOf(corrected), turn.toolParts)
        assertTrue(buildToolFullOutputMap(emptyList(), turn, emptyMap()).isEmpty())
        assertEquals(listOf("clarify:question"), chat.messageRequests().map { it.section })
        turn.expirePrompts()
        assertFalse(turn.hasOpenApproval)
        assertTrue(turn.hasOpenClarification)
        turn.resolveClarification("question", "answered")
        assertFalse(turn.hasOpenClarification)
        assertTrue(chat.messageRequests().isEmpty())
        assertEquals(RUNNING_LABEL, chat.directoryStatus())
        assertEquals(2, turn.promptParts.size)
        assertTrue(turn.promptParts.none { it.pendingQuestionOrApproval() })

        val full = ToolFullOutputUiState(fullText = "完整内容")
        val saved = tool.copy(serverMessageId = 9L)
        val stored = listOf(ChatMsg("assistant", listOf(saved), serverId = 9L))
        val shown = buildToolFullOutputMap(stored, turn, mapOf(saved.outputKey to full))
        assertSame(full, shown[saved.outputKey])
        assertNull(shown[tool.outputKey]?.fullText)
        turn.parts = listOf(Part.Text("继续"))
        assertTrue(turn.promptParts.isEmpty())
        assertTrue(turn.toolParts.isEmpty())
        assertTrue(buildToolFullOutputMap(stored, turn, emptyMap()).getValue(saved.outputKey).truncated)
        assertNull(buildToolFullOutputMap(emptyList(), turn, emptyMap())[saved.outputKey])
    }

    @Test
    fun expandedOutputNeedsTheSameVisibleRowCallAndHistoryOwner() {
        val output = Part.Tool("reused", "read_file", "completed", "", "开头", 0L, false, serverMessageId = 9L, truncated = true)
        val other = output.copy(serverMessageId = 10L)
        val one = ChatMsg("assistant", listOf(output), serverId = 9L)
        val two = ChatMsg("assistant", listOf(other), serverId = 10L)
        val rows = listOf(one, two)
        val session =
            SessionState("same").apply {
                botProfile = "blue"
                sessionId = "topic"
                messages = rows
            }
        val full = ToolFullOutputUiState(fullText = "开头，完整内容")
        val page = ToolOutputPage(TimelineLocation(session.key, null).boundTo(session), mapOf(output.outputKey to full))
        assertEquals(9L, findToolServerMessageId(rows, output))
        assertNull(findToolServerMessageId(rows, output.copy(name = "write_file")))
        assertNull(findToolServerMessageId(rows + one, output))
        assertNull(findToolServerMessageId(rows, output.copy(serverMessageId = null)))
        val seen = buildToolFullOutputMap(rows, null, page.visible(session))
        assertSame(full, seen[output.outputKey])
        assertNull(seen[other.outputKey]?.fullText)
        assertNull(buildToolFullOutputMap(rows + one, null, page.visible(session))[output.outputKey]?.fullText)
        assertFalse(buildToolFullOutputMap(listOf(two), null, page.visible(session)).containsKey(output.outputKey))
        assertTrue(page.visible(SessionState("same")).isEmpty())
        session.botProfile = "red"
        assertTrue(page.visible(session).isEmpty())
        session.botProfile = "blue"
        session.holdForAccessLoss()
        assertTrue(page.visible(session).isEmpty())
    }

    @Test
    fun reactionReceiptRequiresTheSameOwnerRowAndWellFormedAuthorList() {
        fun record(author: String) = JSONObject().put("author", author).put("emoji", "👍")

        fun reply() = JSONObject().put("row_id", 7).put("reactions", JSONArray().put(record("agent")).put(record("user")))

        fun JSONObject.applied() = reactionsForMessage("one", "topic", 7L)
        assertEquals(listOf("agent", "user"), reply().applied()?.map { it.author })
        assertNull(reply().put("success", false).applied())
        assertNull(reply().put("profile", "two").applied())
        assertNull(reply().put("session_id", "other").applied())
        assertNull(reply().put("ref", JSONObject().put("row_id", 8)).applied())
        assertNull(reply().put("reactions", JSONArray().put(JSONObject())).applied())
        assertNull(reply().put("reactions", JSONArray().put(record("user")).put(record("user"))).applied())
        assertNull(reply().apply { remove("row_id") }.applied())
        assertNull(reply().apply { remove("reactions") }.applied())
        assertTrue(reply().put("reactions", JSONArray()).applied()?.isEmpty() == true)
    }

    @Test
    fun historyAndReactionChoicePreserveAnAgentsOwnMark() {
        val agent = MessageReaction("👍", "agent")
        val both = listOf(agent, MessageReaction("👍", "user"))
        val messages =
            mapHistory(
                listOf(
                    SessionMessage("user", "问题", serverId = 1L, reactions = listOf(agent)),
                    SessionMessage("assistant", "答案", serverId = 2L, reactions = both),
                ),
            )
        assertEquals(listOf(agent), messages.first().reactions)
        val current = messages.last().reactions.map { it.toReactionItem() }
        val group = aggregateMessageReactions(current).single()
        assertTrue(group.reactedByUser)
        assertEquals(2, group.count)
        val remove = checkNotNull(toggleOptimisticUserReaction(current, "👍"))
        assertNull(remove.wireEmoji)
        assertEquals(listOf(agent.toReactionItem()), remove.updatedItems)
        val change = checkNotNull(toggleOptimisticUserReaction(current, "🎉"))
        assertEquals("🎉", change.wireEmoji)
        assertEquals(listOf("👍", "🎉"), change.updatedItems.map { it.emoji })
        assertTrue(MESSAGE_REACTION_EMOJIS.all(::isValidMessageReactionEmoji))
    }

    @Test
    fun expandedMessageMustBeTheCompleteCorrespondingToolOutput() {
        val key = ToolOutputKey(97L, "op", "terminal")
        val record = SessionMessage("tool", "ok", serverId = 97L, toolCallId = "op", toolName = "terminal")
        assertTrue(record.matchesToolResult(key))
        assertFalse(record.copy(serverId = 96L).matchesToolResult(key))
        assertFalse(record.copy(role = "assistant").matchesToolResult(key))
        assertFalse(record.copy(toolCallId = "different").matchesToolResult(key))
        assertFalse(record.copy(toolName = "write_file").matchesToolResult(key))
        assertFalse(record.copy(truncated = true).matchesToolResult(key))
        assertFalse(record.copy(displayKind = "internal_notification").matchesToolResult(key))
        assertTrue(record.copy(toolCallId = null).matchesToolResult(key.copy(call = "msg:97")))
    }

    @Test
    fun draftPresenceFollowsTextAttachmentsQueueAndSessionOwnership() {
        val first = SessionState("first")
        val second = SessionState("second")
        val empty = ComposerQueue()
        val file = ComposerAttachment("fixture", "memo.txt", "text/plain", 3)
        assertFalse(first.hasComposerDraft)
        first.input = "首"
        assertTrue(first.hasComposerDraft)
        first.input = "首字和续字"
        assertTrue(first.hasComposerDraft)
        assertTrue(first.saveComposer(empty, "", listOf(file)))
        assertTrue(first.hasComposerDraft)
        val queued = empty.copy(entries = listOf(QueuedPrompt("waiting", "稍后再问")))
        assertTrue(first.saveComposer(queued, "", emptyList()))
        assertTrue(first.hasComposerDraft)
        assertFalse(second.hasComposerDraft)
        second.input = "/btw 保留"
        assertTrue(first.saveComposer(empty))
        assertFalse(first.hasComposerDraft)
        assertTrue(second.hasComposerDraft)
        assertEquals("/btw 保留", second.input)
    }
}
