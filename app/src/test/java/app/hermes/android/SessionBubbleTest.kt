package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SessionBubbleTest {
    private fun conversation(key: String) = SessionState(key).apply {
        botProfile = "iris"
        sessionId = "server-$key"
        storedSessionId = "stored-$key"
        messages = listOf(ChatMsg("assistant", listOf(Part.Text("上一条回答"))))
    }

    @Test fun pinsTheConversationAndNotWhicheverChatIsNowOnScreen() {
        val a = conversation("a")
        val b = conversation("b")
        val target = BubbleTarget(a)
        assertTrue(target.matches(a))
        assertFalse(target.matches(b))
        assertFalse(target.matches(conversation("a")))
        a.storedSessionId = "different"
        assertFalse(target.matches(a))
    }

    @Test fun noRequestJustByOpeningOrReceivingAReply() = runBlocking {
        val a = conversation("a")
        var calls = 0
        val target = BubbleTarget(a)
        val draft = BubbleDraft()
        assertEquals("上一条回答", a.bubbleAnswer())
        assertFalse(draft.send { calls++; true })
        a.live = LiveTurn().apply { parts = listOf(Part.Reasoning(1, "private", 1L, false)) }
        assertNull(a.bubbleAnswer())
        a.live!!.parts += Part.Text("新的回答")
        assertEquals("新的回答", a.bubbleAnswer())
        assertEquals(0, calls)
        draft.text = "  继续  "
        assertFalse(draft.send { false })
        assertEquals("  继续  ", draft.text)
        assertTrue(draft.send {
            calls++
            assertEquals("继续", it)
            assertFalse(draft.send { calls++; true })
            target.matches(a)
        })
        assertEquals(1, calls)
        assertEquals("", draft.text)
    }

    @Test fun hiddenAccountOrChangedBotCannotReceiveOldText() {
        val s = conversation("a")
        val target = BubbleTarget(s)
        s.botProfile = "other"
        assertFalse(target.matches(s))
        s.botProfile = "iris"
        s.directoryViewOnly = true
        assertFalse(target.matches(s))
        s.directoryViewOnly = false
        s.hostedRoomKey = "group"
        assertFalse(target.matches(s))
    }

    @Test fun busySessionQueuesOnlyTheNewTextAndKeepsItsOriginalDraft() = runBlocking {
        val s = conversation("a")
        s.input = "写了一半"
        s.live = LiveTurn()
        var sends = 0
        val accepted = deliverBubbleText(s, "再看看", RunningInput.Queue, { _, _ -> fail() }) { sends++; true }
        assertTrue(accepted)
        assertEquals(0, sends)
        assertEquals("写了一半", s.input)
        val queued = s.queue.entries.single()
        assertEquals("再看看", queued.text)
        assertTrue(queued.fromBubble)
        assertTrue(queued.attachments.isEmpty())
        assertNull(queued.references)
        assertTrue(s.enqueuePrompt("普通排队"))
        assertFalse(s.queue.entries.last().fromBubble)
    }

    @Test fun idleSessionUsesTheOriginalSendPathAndKeepsDraftAndNeverReplays() = runBlocking {
        val s = conversation("a")
        s.input = "还没写完"
        val sent = mutableListOf<String>()
        assertTrue(deliverBubbleText(s, "这次发送", RunningInput.Queue, { _, _ -> fail() }) { sent.add(it) })
        assertEquals(listOf("这次发送"), sent)
        assertEquals("还没写完", s.input)
        s.directoryViewOnly = true
        assertFalse(deliverBubbleText(s, "不可发送", RunningInput.Queue, { _, _ -> fail() }) { sent.add(it) })
        assertEquals(1, sent.size)
    }

    @Test fun pendingApprovalNeverReplacesTheAnswerOrSubmitsAnything() {
        val session = conversation("a")
        val turn = LiveTurn().apply { parts = listOf(Part.Text("正在查看规格")) }
        session.live = turn
        val request = ApprovalInfo("tap", "computer_use: tap", "点击", listOf("once", "deny", "session"))
        turn.addApproval(request)
        turn.addApproval(request)
        assertEquals("正在查看规格", session.bubbleAnswer())
        assertNull(turn.parts.filterIsInstance<Part.Approval>().single().resolved)
        assertTrue(session.queue.entries.isEmpty())
    }

    @Test fun backgroundDeliveryEndsWithTheLastBubbleReplyAndDoesNotSurviveRestart() {
        val session = conversation("a")
        session.input = "未发送的草稿"
        assertTrue(session.enqueuePrompt("追问", consumeDraft = false, fromBubble = true))
        assertTrue(session.enqueuePrompt("稍后", consumeDraft = false))
        val queue = session.queue
        val head = queue.entries.first()
        assertTrue(head.fromBubble)
        assertFalse(queue.remove(head.id).entries.any { it.fromBubble })
        val restored = ComposerQueue.decode(queue.encode())
        assertFalse(restored.entries.any { it.fromBubble })
        assertEquals(queue.entries.map { it.id }, restored.entries.map { it.id })
        assertEquals(listOf("追问", "稍后"), restored.entries.map { it.text })
        assertEquals("未发送的草稿", session.input)
    }
}
