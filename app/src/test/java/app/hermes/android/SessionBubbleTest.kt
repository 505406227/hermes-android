package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SessionBubbleTest {
    @Test fun longPasteAndDictationKeepTheEntireDraftThroughReopenAndFailure() =
        runBlocking {
            val prefs = OfflineComposerFixture().getSharedPreferences("bubble", 0)

            fun draft() = BubbleDraft().apply { bind(BubbleDraftStore(prefs, "iris:one")) }
            val original = "文".repeat(4095)
            val dictated = "📚还有第二段"
            val paste = "第三段".repeat(2000)
            val first = draft()
            first.text = appendBubbleDictation(original, dictated)
            assertEquals(original + dictated, first.text)
            first.text += paste
            assertTrue(first.text.isLongBubbleText())
            val restored = draft()
            assertEquals("", restored.text)
            restored.resolveRecovery(true)
            assertEquals(original + dictated + paste, restored.text)
            assertFalse(restored.send { false })
            assertEquals(original + dictated + paste, draft().recovery?.text)
            assertTrue(restored.send { it == original + dictated + paste })
            assertNull(draft().recovery)
        }

    private fun conversation(key: String) =
        SessionState(key).apply {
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

    @Test fun interruptedDraftRequiresExplicitRecoveryInTheSameAccountProfileAndSession() =
        runBlocking {
            val context = OfflineComposerFixture()
            val store = ComposerDraftStore(context.getSharedPreferences("account-a", 0))
            val other = ComposerDraftStore(context.getSharedPreferences("account-b", 0))
            val a = BubbleDraft().apply { bind(store.bubble("iris", "chat")) }
            a.text = "unsent"
            assertNull(other.bubble("iris", "chat").read())
            assertNull(store.bubble("another", "chat").read())
            assertNull(store.bubble("iris", "different").read())
            val restored = BubbleDraft().apply { bind(store.bubble("iris", "chat")) }
            assertEquals("", restored.text)
            assertEquals("unsent", restored.recovery?.text)
            assertFalse(
                restored.send {
                    fail()
                    false
                },
            )
            restored.resolveRecovery(true)
            assertEquals("unsent", restored.text)
            assertFalse(
                a.send {
                    fail()
                    false
                },
            )
            assertTrue(
                restored.send {
                    assertTrue(store.bubble("iris", "chat").read()?.uncertain == true)
                    true
                },
            )
            assertNull(store.bubble("iris", "chat").read())
        }

    @Test fun interjectUsesOnlyTheBubbleEvenWhenAHasSourcesAndFilesAndBHasOtherText() =
        runBlocking {
            val s = conversation("a")
            val other = conversation("b").apply { input = "other text" }
            val file = ComposerAttachment("id", "note.txt", "text/plain", 30)
            val references = ReferenceSelection(ReferenceTarget("iris", "project", "stored-a"), listOf(SessionReference("source", "note")))
            val quote = DraftReply("iris", "server-a", MessageReply("user", "example", 1L, null))
            assertTrue(s.saveComposer(ComposerQueue(draftReferences = references, draftReply = quote), "ordinary draft", listOf(file)))
            val shell = NativeGatewaySocket(1000, profile = "iris")
            val stream =
                NativeTurnStream(NativeCheckpoint()).apply {
                    connection = NativeGatewayConnection(shell, NativeChatContract.SessionAuthority, true)
                    bind("turn", 7)
                }
            val turn = LiveTurn().apply { native = stream }
            s.live = turn
            assertEquals(ComposerAction.Interject, s.bubbleAction(RunningInput.Interject))
            stream.stopping = true
            assertEquals(ComposerAction.Queue, s.bubbleAction(RunningInput.Interject))
            stream.stopping = false
            var steered = false
            assertTrue(
                deliverBubbleText(s, "follow-up", RunningInput.Interject, { observed, id ->
                    assertSame(turn, observed)
                    assertEquals(
                        s.queue.entries
                            .single()
                            .id,
                        id,
                    )
                    steered = true
                }) {
                    fail()
                    false
                },
            )
            assertTrue(steered)
            assertEquals("ordinary draft", s.input)
            assertEquals(listOf(file), s.draftAttachments)
            assertEquals(references, s.queue.draftReferences)
            assertEquals(quote, s.queue.draftReply)
            assertNull(
                s.queue.entries
                    .single()
                    .reply,
            )
            assertEquals("other text", other.input)
            assertTrue(
                s.queue.entries
                    .single()
                    .attachments
                    .isEmpty(),
            )
            assertNull(
                s.queue.entries
                    .single()
                    .references,
            )
            shell.close()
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
