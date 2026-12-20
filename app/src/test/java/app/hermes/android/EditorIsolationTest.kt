package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EditorIsolationTest {
    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetMain() = Dispatchers.resetMain()

    private val old = ComposerAttachment("old", "old.jpg", "image/jpeg", 101)
    private val active = old.copy(id = "active", name = "other.jpg")
    private val choice = FirstTurnModel("one", "openai", "saved")
    private val selected = FirstTurnModel("one", "openai", "current")
    private val prefs = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
    private val store = ComposerDraftStore(prefs)

    private fun editor(
        profile: String = "one",
        drafts: ComposerDraftStore = store,
    ) = SessionState("local").apply {
        botProfile = profile
        bindDraft(drafts, newComposerSlot(profile))
    }

    @Test fun threeSeparateEditorsAndTheirModelChoicesSurviveARejectedFirstMessage() {
        val fresh = NewChatDraft(ComposerQueue(firstTurn = selected), "同一句", listOf(active))
        val pending = NewChatDraft(ComposerQueue(firstTurn = choice), "第二句", emptyList())
        val merged =
            fresh.recover(
                pending,
                "submit",
                QueuedPrompt("submit", "同一句", listOf(old)),
                false,
            )
        assertEquals("同一句", merged.text)
        assertEquals(listOf(active), merged.files)
        assertEquals(selected, merged.queue.firstTurn)
        val restored = ComposerQueue.decode(merged.queue.encode())
        assertEquals(merged.queue, restored)
        assertEquals(listOf("同一句", "第二句"), restored.entries.map { it.text })
        assertEquals(listOf(old), restored.entries.first().attachments)
        assertEquals(choice, restored.entries.first().firstTurn)
        assertNull(restored.entries.last().firstTurn)
        assertTrue(restored.entries.all { it.draftOnly })
        assertTrue(restored.paused && restored.awaitingReview)
        val session = editor()
        session.saveComposer(restored, merged.text, merged.files)
        session.returnPrompt("submit")
        assertEquals(listOf(active), session.draftAttachments)
        assertEquals(2, session.queue.entries.size)
        session.saveComposer(session.queue, "", emptyList())
        session.returnPrompt("submit")
        assertEquals(listOf(old), session.draftAttachments)
        assertEquals(choice, session.queue.firstTurn)
        assertEquals(
            "第二句",
            session.queue.entries
                .single()
                .text,
        )
    }

    @Test fun anUnqueuedFirstMessageCannotBecomeAnOrdinaryQueueItemAfterRecovery() {
        val occupied = NewChatDraft(ComposerQueue(), "新的正文", listOf(active))
        val empty = NewChatDraft(ComposerQueue(), "", emptyList())
        val first = QueuedPrompt("first", "同一句")
        val result = occupied.recover(empty, "first", first, false)
        assertTrue(
            result.queue.entries
                .single()
                .draftOnly,
        )
        assertEquals(0, result.queue.clearableCount)
        assertEquals("新的正文", result.text)
        assertEquals(listOf(active), result.files)
        val separate = empty.recover(empty, "first", first.copy(separateDraft = true), false)
        assertTrue(
            separate.queue.entries
                .single()
                .draftOnly,
        )
        assertEquals("", separate.text)
        val queued = occupied.recover(empty, "first", first, true)
        assertFalse(
            queued.queue.entries
                .single()
                .draftOnly,
        )
        assertTrue(queued.queue.paused)
    }

    @Test fun sendingOneNewChatKeepsOtherFirstMessagesInTheSameBotsNewEditor() {
        for (initialEditor in listOf(false, true)) {
            val memory = ChatReadingPositionStoreTest.InMemoryReadingPrefs()
            val drafts = ComposerDraftStore(memory)
            val state = ChatState(drafts)
            if (initialEditor) state.composer.input = "开始"
            val activeChat = state.newChatFor("one")
            val retained =
                QueuedPrompt(
                    "waiting",
                    "同一句",
                    listOf(old),
                    draftOnly = true,
                    firstTurn = choice,
                )
            val held = ComposerQueue(entries = listOf(retained), paused = true)
            activeChat.saveComposer(held.copy(firstTurn = selected), "同一句", listOf(active))
            activeChat.feedback.report(SessionIssue.Sending, "旧稿待核对", retained.id)
            assertTrue(activeChat.onlySavedFirstDrafts)
            assertTrue(activeChat.mobileDraftEligible())
            assertEquals(PhotoDropDelivery.Send, activeChat.photoDropDelivery())
            assertNull(activeChat.queueDispatch(true, NativeSessionActivity.Idle))

            // The current input has just been committed into its own submission checkpoint.
            activeChat.saveComposer(held, "", emptyList())
            activeChat.lastCreateKey = "started"
            state.followSubmission(activeChat)
            assertTrue(activeChat.queue.entries.isEmpty())
            assertNull(activeChat.queueFeedback)
            assertEquals(held, state.composer.queue)
            assertEquals(retained.id, state.composer.queueFeedback?.operation)
            activeChat.sessionId = "server"
            state.useSessionDraft(activeChat)
            assertTrue(activeChat.queue.entries.isEmpty())
            assertTrue(
                state
                    .newChatFor("two")
                    .queue.entries
                    .isEmpty(),
            )

            val restored = ChatState(ComposerDraftStore(memory)).newChatFor("one")
            assertTrue(restored.onlySavedFirstDrafts)
            assertEquals(held, restored.queue)
            restored.returnPrompt(retained.id)
            assertEquals(choice, restored.queue.firstTurn)
            assertEquals(listOf(old), restored.draftAttachments)
            assertEquals("同一句", restored.input)
            assertTrue(restored.queue.entries.isEmpty())
        }
    }

    @Test fun uncertainEntriesAndActualFollowUpsStillRequireQueueReview() {
        val saved = QueuedPrompt("first", "first", draftOnly = true)
        val chat = editor()
        for (items in listOf(
            listOf(saved.copy(uncertain = true)),
            listOf(saved, QueuedPrompt("queued", "follow up")),
        )) {
            chat.saveComposer(ComposerQueue(entries = items, paused = true))
            assertFalse(chat.onlySavedFirstDrafts)
            assertFalse(chat.mobileDraftEligible())
            assertEquals(PhotoDropDelivery.Queue, chat.photoDropDelivery())
            assertEquals(items.firstOrNull { !it.draftOnly }, chat.reviewedQueueHead())
        }
        chat.saveComposer(ComposerQueue(entries = listOf(saved), paused = true))
        chat.sessionId = "existing"
        assertFalse(chat.onlySavedFirstDrafts)
        assertNull(chat.reviewedQueueHead())
    }

    @Test fun resumingAnExplicitFollowUpCannotPromoteOrDispatchAStoredFirstMessage() {
        val state = ChatState(store)
        val chat = state.newChatFor("one")
        val draft = QueuedPrompt("local", "草稿", draftOnly = true, firstTurn = choice)
        val reply = QueuedPrompt("wanted", "继续")
        val following = QueuedPrompt("following", "之后")

        fun queue(first: QueuedPrompt) = ComposerQueue(listOf(first, reply, following), paused = true)
        chat.saveComposer(queue(draft.copy(uncertain = true)))
        assertNull(chat.reviewedQueueHead())
        chat.saveComposer(queue(draft))
        assertEquals(reply, chat.reviewedQueueHead())
        chat.saveComposer(chat.queue.remove(reply.id))
        chat.lastCreateKey = reply.id
        state.followSubmission(chat)
        assertEquals(listOf(following), chat.queue.entries)
        assertEquals(listOf(draft), state.composer.queue.entries)
        assertNull(state.composer.reviewedQueueHead())
    }

    @Test fun twoDistinctInFlightSteersSurviveTheSameEditorPromotion() {
        val first = SteeringPrompt(QueuedPrompt("first", "同一句"), 0)
        val other = SteeringPrompt(QueuedPrompt("second", "同一句"), 0)
        val result = ComposerQueue(steering = first).merge(ComposerQueue(steering = other))
        assertEquals(first, result.steering)
        assertTrue(result.entries.single().uncertain)
        assertEquals("second", result.entries.single().id)
        val cold = ComposerQueue.decode(result.encode()).settleSteer(SteerDelivery.Unknown, "")
        assertEquals(listOf("first", "second"), cold.queue.entries.map { it.id })
        assertTrue(cold.queue.entries.all { it.uncertain })
        assertTrue(cold.queue.paused)
        assertEquals("", cold.draft)
    }

    @Test fun promotionNeverAppendsUnrelatedTextFilesOrRewritesEvenWhenTheTextMatches() {
        val first = "pending:submit"
        val second = localSessionSlot("one", "chat", false)
        val reply = DraftReply("one", "chat", MessageReply("assistant", "原文", 1, "row"))
        store.save(first, ComposerQueue(), "同一句", listOf(old))
        store.save(second, ComposerQueue(), "同一句", listOf(active))
        store.writeRewrite(first, "重写一", true, reply)
        store.writeRewrite(second, "重写二", true)
        assertTrue(store.move(first, second))
        assertTrue(store.move(first, second))
        val current = store.readQueue(second)
        assertEquals("同一句", store.read(second))
        assertEquals(listOf(active), store.readAttachments(second))
        assertEquals("重写二", store.readRewrite(second))
        assertEquals(listOf("重写一", "同一句"), current.entries.map { it.text })
        assertEquals(reply, current.entries.first().reply)
        assertEquals(listOf(old), current.entries.last().attachments)
        assertTrue(current.awaitingReview && current.paused)
        assertNull(store.readRewrite(first))
        assertTrue(store.read(first).isEmpty())
    }

    @Test fun aLegacyEditRequiresAnExplicitDestinationAndClearsExactlyOneSlotAfterCommit() {
        val first =
            PendingDraft("同一句", "", 2, "legacy", attachments = listOf(old), botProfile = "one")
        val pending =
            PendingDraft("同一句", "request", 1, "request", native = true, botProfile = "one")
        prefs
            .edit()
            .putString(
                KEY_DRAFT,
                encodeDraftTable(listOf(first, pending)).toString(),
            ).commit()
        val one = editor()
        val other = editor("two")
        assertNull(other.legacyDraftOffer())
        one.saveComposer(ComposerQueue(), "原稿", listOf(active))
        val offer = requireNotNull(one.legacyDraftOffer())
        assertFalse(other.recoverLegacyDraft(offer))
        one.holdForAccessLoss()
        assertFalse(one.recoverLegacyDraft(offer))
        val restored = editor()
        assertTrue(restored.recoverLegacyDraft(requireNotNull(restored.legacyDraftOffer())))
        assertNull(restored.legacyDraftOffer())
        assertEquals(listOf(pending), readDraftTableWithout(prefs, ""))
        val cold = editor()
        assertEquals("原稿", cold.input)
        assertEquals(listOf(active), cold.draftAttachments)
        val item = cold.queue.entries.single()
        assertTrue(item.draftOnly)
        assertEquals(listOf(old), item.attachments)
        assertNotEquals("request", item.id)
        assertFalse(
            draftAlreadySaved(
                first,
                listOf(SavedSession("sid", botProfile = "one", pendingText = first.text)),
            ),
        )
        assertFalse(
            draftAlreadyShown(
                first,
                listOf(
                    SessionState("sid").apply {
                        botProfile = "one"
                        pendingText = first.text
                    },
                ),
            ),
        )
    }

    @Test fun aFailedWriteLeavesTheOlderAccountDraftRecoverableAndDoesNotExposeItToAnotherOwner() {
        var success = true
        val memory = ChatReadingPositionStoreTest.InMemoryReadingPrefs { success }
        val drafts = ComposerDraftStore(memory)
        memory
            .edit()
            .putString(
                KEY_DRAFT,
                encodeDraft(PendingDraft("旧版文字", "")).toString(),
            ).commit()
        val one = editor(drafts = drafts)
        val offer = requireNotNull(one.legacyDraftOffer())
        val elsewhere =
            editor(drafts = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()))
        assertFalse(elsewhere.recoverLegacyDraft(offer))
        success = false
        assertFalse(one.recoverLegacyDraft(offer))
        success = true
        assertEquals(offer, one.legacyDraftOffer())
        assertTrue(drafts.readQueue(one.composerSlot).entries.isEmpty())
        assertTrue(one.recoverLegacyDraft(offer))
        assertFalse(one.recoverLegacyDraft(offer))
        assertEquals(
            "旧版文字",
            one.queue.entries
                .single()
                .text,
        )
    }

    @Test fun crossBotAndCrossAccountTransfersFailWithoutChangingEitherEditor() {
        val source = editor().apply { input = "保留" }
        val other = editor("two").apply { input = "其他 Bot" }
        assertFalse(store.move(source.composerSlot, other.composerSlot))
        assertFalse(source.transferQueuedComposerTo(other))
        val remote =
            editor(drafts = ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()))
        assertFalse(source.transferQueuedComposerTo(remote))
        assertEquals("保留", editor().input)
        assertEquals("其他 Bot", editor("two").input)
        assertTrue(remote.input.isEmpty())
    }
}
