package app.hermes.android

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
        assertTrue(old.getValue("call").truncated)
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
        val stored = listOf(ChatMsg("assistant", listOf(tool), serverId = 9L))
        assertSame(full, buildToolFullOutputMap(stored, turn, mapOf("call" to full))["call"])
        turn.parts = listOf(Part.Text("继续"))
        assertTrue(turn.promptParts.isEmpty())
        assertTrue(turn.toolParts.isEmpty())
        assertTrue(buildToolFullOutputMap(stored, turn, emptyMap()).getValue("call").truncated)
        assertNull(buildToolFullOutputMap(emptyList(), turn, emptyMap())["call"])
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
