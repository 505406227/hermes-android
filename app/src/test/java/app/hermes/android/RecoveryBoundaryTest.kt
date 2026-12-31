package app.hermes.android

import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecoveryBoundaryTest {
    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetMain() = Dispatchers.resetMain()

    private val context = OfflineComposerFixture()
    private val prefs = context.getSharedPreferences("test-chat", 0)
    private val store = ComposerDraftStore(prefs)
    private val image = ComposerAttachment("photo", "image.png", "image/png", 80)

    private fun waiting(id: String) = ComposerQueue(listOf(QueuedPrompt(id, "同一句")))

    private fun JSONObject.reopened() = JSONObject(toString())

    @Test fun literalNullSurvivesBothDraftFormatsAndUnconfirmedSessionReopen() {
        for (files in listOf(emptyList(), listOf(image))) {
            val pending = PendingDraft("null", "first", 1L, "first", native = true, attachments = files, botProfile = "alpha")
            val other = PendingDraft("other", "second", 2L, "second", native = true, botProfile = "beta")
            val slots = decodeDraftTable(encodeDraftTable(listOf(pending, other)).reopened())
            assertEquals(listOf(pending, other), slots.sortedBy { it.updatedAt })
            val legacy = pending.copy(slot = "")
            assertEquals(legacy, decodeDraftTable(encodeDraft(legacy).reopened()).single())

            val saved =
                SavedSession(
                    sid = "chat",
                    botProfile = "alpha",
                    createKey = pending.createKey,
                    pendingText = pending.text,
                    nativePending = NativeCheckpoint(maybeAccepted = true, attachments = files),
                )
            val reopened = requireNotNull(decodeSavedSession(encodeSavedSession(saved).reopened()))
            assertEquals(saved, reopened)
            assertTrue(reopened.nativePending?.hasSubmissionRisk == true)
        }
    }

    @Test fun absentJsonNullAndEmptyBodiesDoNotCreateTextOrDropAttachments() {
        for (empty in listOf(null, JSONObject.NULL, "")) {
            val session = JSONObject().put("sid", "chat").put("pt", empty)
            assertNull(requireNotNull(decodeSavedSession(session.reopened())).pendingText)
            assertNull(decodeDraft(JSONObject().put("text", empty).reopened()))
            val withFile = PendingDraft("", native = true, attachments = listOf(image))
            val encoded = encodeDraft(withFile).put("text", empty)
            assertEquals(withFile, decodeDraft(encoded.reopened()))
            assertEquals("", messageContent(JSONObject().put("output", empty).reopened()))
        }
    }

    @Test fun historyContentPreservesLiteralNullAndLegacyValueTypes() {
        fun body(content: Any) = messageContent(JSONObject().put("content", content).reopened())

        assertEquals("null", body("null"))
        assertEquals("null", messageContent(JSONObject().put("output", "null").reopened()))
        assertEquals("null", messageContent(JSONObject().put("text", "null").put("output", "fallback").reopened()))
        for (field in listOf("text", "content")) {
            val block = JSONObject().put(field, "null")
            assertEquals("null", body(block))
            assertEquals("null", body(JSONArray().put(block)))
            block.put(field, JSONObject.NULL)
            assertEquals("", body(block))
            assertEquals("", body(JSONArray().put(block)))
        }
        assertEquals("null", body(JSONObject().put("text", "null").put("content", "fallback")))
        assertEquals("fallback", body(JSONObject().put("text", JSONObject.NULL).put("content", "fallback")))
        assertEquals("42\nnull\nfalse", body(JSONArray("""[{"text":42},{"content":"null"},{"text":false}]""")))
        assertEquals("7", body(7))
        assertEquals("false", messageContent(JSONObject().put("output", false).reopened()))
        assertEquals("""{"other":42}""", body(JSONObject().put("other", 42)))
    }

    @Test fun revokedDraftsAreHiddenUntilTheSameBotAndPhysicalSessionAreAuthorized() {
        val s =
            SessionState("local").apply {
                botProfile = "a"
                sessionId = "same"
            }
        val rec =
            PendingRewindResend(
                "test",
                "a",
                "same",
                7,
                "request",
                "submit",
                0,
                1,
                "rewrite",
                listOf(image.id),
                RewindResendPhase.REWIND_CONFIRMED,
                localFiles =
                    listOf(
                        image.copy(sourceUri = "content://original"),
                    ),
            )
        val backing = SharedPreferencesRewindRecoveryStore(context)
        assertTrue(backing.save(rec))
        val c = context.controller()
        c.retainProfiles(setOf("a", "b"))
        c.saveRoutineReplyDraft("a", "same", "reply")
        c.saveRoutineReplyDraft("b", "same", "separate")
        val initial = requireNotNull(c.pendingRecoveryFor(s))
        assertEquals(listOf(image), initial.localFiles)
        assertNull(context.controller("other").pendingRecoveryFor(s))
        c.retainProfiles(setOf("b"))
        assertNull(c.pendingRecoveryFor(s))
        c.dismissPendingRecovery(s)
        c.saveRoutineReplyDraft("a", "same", "")
        assertEquals("", c.loadRoutineReplyDraft("a", "same"))
        assertEquals("separate", c.loadRoutineReplyDraft("b", "same"))
        c.retainProfiles(setOf("a", "b"))
        assertEquals(initial, c.pendingRecoveryFor(s))
        assertEquals("reply", c.loadRoutineReplyDraft("a", "same"))
        val sid = profileSessionKey("a", "same")
        c.evictParentSession(sid, listOf("local"))
        c.retainProfiles(emptySet())
        c.clearAll()
        val cold = context.controller()
        cold.retainProfiles(setOf("a", "b"))
        assertNull(cold.pendingRecoveryFor(s))
        assertEquals("", cold.loadRoutineReplyDraft("a", "same"))
        assertEquals("separate", cold.loadRoutineReplyDraft("b", "same"))
        cold.confirmPhysicalSessionAvailable(sid)
        assertEquals(initial, cold.pendingRecoveryFor(s))
        assertEquals("reply", cold.loadRoutineReplyDraft("a", "same"))
        cold.forgetDeletedSessions("a", setOf("same"))
        assertNull(backing.get(rec.key))
        assertEquals("", cold.loadRoutineReplyDraft("a", "same"))
    }

    @Test fun forbiddenProgressCheckKeepsTheExactUncertainSubmissionAndCannotFallBackToResend() =
        runBlocking {
            val backing = InMemoryRewindRecoveryStore()
            val coordinator = SessionWriteCoordinator(backing)
            for (phase in listOf(
                RewindResendPhase.REWIND_UNCONFIRMED,
                RewindResendPhase.SUBMIT_UNCONFIRMED,
            )) {
                val rec =
                    PendingRewindResend(
                        "test",
                        "a",
                        "same",
                        5,
                        "request",
                        "submit",
                        1,
                        2,
                        "pending",
                        emptyList(),
                        phase,
                    )
                backing.save(rec)
                val failure =
                    runCatching {
                        coordinator.inspectPendingRewindProgress(
                            rec.key,
                            verifyRewindApplied = { throw ApiException("forbidden", 403) },
                            verifySubmittedTurn = { throw ApiException("forbidden", 403) },
                        )
                    }.exceptionOrNull()
                assertEquals(403, (failure as ApiException).httpCode)
                assertEquals(rec, backing.get(rec.key))
                assertNull(resolvePendingRewindPrimaryAction(rec.toUiRecovery(), { fail() }))
                var checks = 0
                resolvePendingRewindPrimaryAction(rec.toUiRecovery(), {
                    fail()
                }, { checks++ })!!.invoke()
                assertEquals(1, checks)
            }
        }

    @Test fun oneBotRevokedWhileAnotherAndOfflineDirectoryKeepTheirOriginalQueueState() {
        val state = ChatState(store)
        val a = state.trackSession("same", "alpha")
        val b = state.trackSession("same", "beta")
        val c = state.trackSession("same", "gamma")
        a.saveComposer(waiting("a"), "draft", listOf(image))
        b.saveComposer(waiting("b"))
        c.saveComposer(waiting("c").pauseWaiting())
        val dormant = localSessionSlot("alpha", "dormant", false)
        store.save(dormant, waiting("other"), "")
        clearRevokedProfileHistory(state.sessions.values) {
            canDisplayBotProfile(it, null, false, false)
        }
        assertFalse(a.queue.paused)
        state.holdUnauthorizedQueues(setOf("beta", "gamma"))
        clearRevokedProfileHistory(state.sessions.values) { it != "alpha" }
        clearRevokedProfileHistory(state.sessions.values) { true }
        assertFalse(a.previewUnavailable)
        assertNull(a.queueDispatch(true, NativeSessionActivity.Idle))
        assertEquals("b", b.queueDispatch(true, NativeSessionActivity.Idle)?.head?.id)
        assertTrue(c.queue.paused)
        val fresh = ChatState(ComposerDraftStore(prefs))
        val restored = fresh.trackSession("same", "alpha")
        assertTrue(restored.queue.paused)
        assertEquals("draft", restored.input)
        assertEquals(listOf(image), restored.draftAttachments)
        assertTrue(store.readQueue(dormant).paused)
        assertFalse(fresh.trackSession("same", "beta").queue.paused)
        assertTrue(
            ChatState(ComposerDraftStore(context.getSharedPreferences("second-account", 0)))
                .trackSession("same", "alpha")
                .queue.entries
                .isEmpty(),
        )
    }

    @Test fun unavailableHistoryDropsAccessButRetainsIdentityAndFilesForReceiptOnlyChecks() {
        for (uncertain in listOf(false, true)) {
            val state = ChatState(store)
            val session = state.trackSession("chat", "alpha")
            session.lastCreateKey = "unique"
            session.pendingText = "draft"
            session.nativePending =
                NativeCheckpoint(attachments = listOf(image), maybeAccepted = uncertain)
            session.live = LiveTurn()
            session.messages = listOf(ChatMsg("user", listOf(Part.Text("private"))))
            session.saveComposer(waiting("other"))
            session.clearUnavailableHistory()
            session.clearUnavailableHistory()
            assertTrue(session.previewUnavailable)
            assertNull(session.live)
            assertTrue(session.messages.isEmpty())
            assertTrue(session.queue.paused)
            val snapshot = readSavedSessionIndex(prefs)
            val editor = prefs.edit()
            writeSavedSessionIndex(
                editor,
                sessionRowsForPersist(state.order, state.sessions),
                snapshot,
            )
            assertTrue(editor.commit())
            val disk = readSavedSessionIndex(prefs).entries.single()
            assertEquals("unique", disk.createKey)
            assertEquals("draft", disk.pendingText)
            assertEquals(listOf(image), disk.nativePending?.attachments)
            assertEquals(uncertain, disk.nativePending?.hasSubmissionRisk)
        }
    }

    private class StorageFault(
        val original: SharedPreferences = SectionGhFakeSharedPreferences(),
    ) : SharedPreferences by original {
        var writable = true
        var publishInMemory = false
        var attempts = 0

        override fun edit(): SharedPreferences.Editor {
            val nested = original.edit()
            return object : SharedPreferences.Editor by nested {
                override fun commit(): Boolean {
                    attempts++
                    if (!writable) {
                        if (publishInMemory) nested.commit()
                        return false
                    }
                    return nested.commit()
                }
            }
        }
    }

    @Test fun aRefusedTurnStaysEditableUntilBothIndexAndDraftHaveADurableReceipt() {
        for (publish in listOf(false, true)) {
            for (parallel in listOf(false, true)) {
                val fault = StorageFault()
                val disk = ComposerDraftStore(fault)
                val state = ChatState(disk)
                val editor = state.trackSession("a", "default")
                state.useSessionDraft(editor)
                val prior = ChatMsg("assistant", listOf(Part.Text("要引用的段落")), serverId = 7L)
                val reply = DraftReply("default", "a", requireNotNull(prior.selectedReply("要引用的段落")))
                val refused = NativeCheckpoint(attachments = listOf(image), reply = reply)
                val newFile = image.copy(id = "next")
                if (parallel) assertTrue(editor.saveComposer(ComposerQueue(), "后写的", listOf(newFile)))
                val recovered =
                    recoverUnsubmittedNativeTurn(
                        refused,
                        "one",
                        "  第一条  ",
                        editor.queue,
                        editor.input,
                        editor.draftAttachments,
                    )
                val returns = state.returnedDrafts
                returns.stage(editor, "one", NewChatDraft(recovered.queue, recovered.draft, recovered.files), recovered.notice)
                val before = fault.attempts
                fault.publishInMemory = publish
                fault.writable = false
                assertFalse(returns.commit(fault, disk) { it.putString("index", "cleared") })
                assertEquals(before + 2, fault.attempts)
                assertTrue(returns.waiting && editor.awaitingDraftCommit)
                assertEquals(SessionIssue.DraftStore, editor.queueFeedback?.issue)
                assertTrue(editor.queueNotice.orEmpty().contains("尚未保存"))
                assertFalse(editor.queueNotice.orEmpty().contains("已放回"))
                if (parallel) {
                    assertEquals("后写的", editor.input)
                    assertEquals(listOf(newFile), editor.draftAttachments)
                    assertTrue(editor.queue.paused)
                    val item = editor.queue.entries.single()
                    assertEquals("  第一条  ", item.text)
                    assertEquals(listOf(image), item.attachments)
                    assertEquals(reply, item.reply)
                } else {
                    assertEquals("  第一条  ", editor.input)
                    assertEquals(listOf(image), editor.draftAttachments)
                    assertEquals(reply, editor.queue.draftReply)
                }
                val failedRevision = fault.getString("delivery-revision", null)
                if (publish) assertNotNull(failedRevision)
                if (parallel) editor.input += "编辑"
                assertTrue(editor.awaitingDraftCommit)
                fault.writable = true
                assertTrue(returns.commit(fault, disk) { it.putString("index", "cleared") })
                assertFalse(returns.waiting || editor.awaitingDraftCommit)
                assertNull(editor.queueFeedback)
                assertEquals("cleared", fault.getString("index", null))
                assertTrue(!fault.getString("delivery-revision", null).isNullOrEmpty())
                assertTrue(failedRevision != fault.getString("delivery-revision", null))
                val fresh = ComposerDraftStore(fault)
                assertEquals(editor.input, fresh.read(editor.composerSlot))
                assertEquals(editor.queue, fresh.readQueue(editor.composerSlot))
                assertEquals(editor.draftAttachments, fresh.readAttachments(editor.composerSlot))
                state.dispose()
            }
        }
    }

    @Test fun anOffscreenRejectedFirstMessageSurvivesFailedWritesAndSwitchingBots() {
        val fault = StorageFault()
        val disk = ComposerDraftStore(fault)
        val state = ChatState(disk)
        val drafts =
            listOf(
                PendingDraft("原问题", "one", 5L, "one", true, listOf(image), "alpha"),
                PendingDraft("其他", "two", 4L, "two", true, emptyList(), "beta"),
            )
        fault.original
            .edit()
            .putString(KEY_DRAFT, encodeDraftTable(drafts).toString())
            .commit()
        val pending = state.restoreSubmission("one", "alpha")
        state.newChatFor("alpha").input = "后来单独写的"
        val other = state.newChatFor("beta")
        fault.writable = false
        assertFalse(
            state.returnUnsubmittedNewSession(
                pending,
                "one",
                pending.queue,
                "建聊期间的输入",
                emptyList(),
                "已放回",
                fault,
                unsentTurn = QueuedPrompt("one", "原问题", listOf(image)),
            ),
        )
        assertTrue(state.current === other)
        val editor = state.newChatFor("alpha")
        assertEquals("后来单独写的", editor.input)
        assertEquals(
            setOf("原问题", "建聊期间的输入"),
            editor.queue.entries
                .map { it.text }
                .toSet(),
        )
        assertTrue(editor.queue.paused && editor.queue.entries.all { it.draftOnly })
        assertEquals(SessionIssue.DraftStore, editor.queueFeedback?.issue)
        assertFalse(state.returnedDrafts.commit(fault, disk) {})
        assertEquals(drafts, readDraftTableWithout(fault, ""))
        state.newChatFor("beta")
        assertTrue(editor === state.newChatFor("alpha"))
        fault.writable = true
        assertTrue(state.returnedDrafts.commit(fault, disk) {})
        assertEquals(listOf(drafts.last()), readDraftTableWithout(fault, ""))
        val reopened = ChatState(ComposerDraftStore(fault)).newChatFor("alpha")
        assertEquals(editor.input, reopened.input)
        assertEquals(editor.queue, reopened.queue)
        assertEquals(
            listOf(image),
            reopened.queue.entries
                .single { it.text == "原问题" }
                .attachments,
        )
        state.dispose()
    }

    @Test fun sixOldFirstMessagesSurviveAndOnlyTheTransferredEntryIsRemoved() {
        val drafts =
            List(6) { i ->
                PendingDraft(
                    "同一句",
                    "key$i",
                    1L + i,
                    "key$i",
                    true,
                    listOf(image.copy(id = "file$i")),
                    "alpha",
                )
            }
        prefs.edit().putString(KEY_DRAFT, encodeDraftTable(drafts).toString()).commit()
        val now = 5L * 24 * 60 * 60 * 1000
        assertEquals(drafts.reversed(), readDraftTableWithout(prefs, "", now))
        val state = ChatState(store)
        val current = state.newChatFor("alpha")
        current.input = "another draft"
        val s = state.restoreSubmission("key5", "alpha")
        val newest = drafts.last()
        assertTrue(
            state.returnUnsubmittedNewSession(
                s,
                newest.createKey,
                s.queue,
                s.input,
                s.draftAttachments,
                "核对",
                prefs,
                now,
                QueuedPrompt(newest.createKey, newest.text, newest.attachments),
            ),
        )
        assertEquals(drafts.dropLast(1).reversed(), readDraftTableWithout(prefs, "", now))
        val cold = ChatState(ComposerDraftStore(prefs)).newChatFor("alpha")
        assertEquals("another draft", cold.input)
        assertTrue(cold.draftAttachments.isEmpty())
        assertTrue(cold.queue.paused)
        assertEquals(
            newest.attachments,
            cold.queue.entries
                .single()
                .attachments,
        )
        assertEquals(6, retainedComposerAttachmentIds(prefs.all).count { it.startsWith("file") })
    }

    @Test fun bubbleRefusalAndUnconfirmedInterjectionCannotAppendToTheMainComposer() {
        val checkpoint = NativeCheckpoint.decode(NativeCheckpoint(separateDraft = true).encode())
        val recovered =
            recoverUnsubmittedNativeTurn(
                checkpoint,
                "bubble",
                "follow-up",
                ComposerQueue(),
                "main",
                listOf(image),
            )
        assertEquals("main", recovered.draft)
        assertEquals(listOf(image), recovered.files)
        assertTrue(recovered.queue.paused)
        assertEquals(
            "follow-up",
            recovered.queue.entries
                .single()
                .text,
        )
        val staged =
            ComposerQueue(
                steering = SteeringPrompt(QueuedPrompt("bubble", "follow-up", fromBubble = true), 0),
            )
        for (status in listOf(SteerDelivery.Unknown, SteerDelivery.Rejected)) {
            val result = ComposerQueue.decode(staged.encode()).settleSteer(status, "main")
            assertEquals("main", result.draft)
            assertTrue(result.queue.paused)
            assertEquals(
                "bubble",
                result.queue.entries
                    .single()
                    .id,
            )
            assertEquals(status == SteerDelivery.Unknown, result.queue.awaitingReview)
        }
    }

    @Test fun unknownSteerNeedsAnExplicitReviewBeforeResumeEvenAfterProcessDeath() {
        for (index in listOf(null, 0)) {
            val prompt = QueuedPrompt("steer", "after the deadline")
            val transfer = SteeringPrompt(prompt, index)
            val saved = ComposerQueue(steering = transfer)
            assertTrue(store.save("new", saved, ""))
            val state = ChatState(store).apply { logged = true }
            val restored = state.composer
            assertEquals("", restored.input)
            assertTrue(restored.queue.awaitingReview)
            assertTrue(restored.messages.isEmpty())
            val cold = ChatState(ComposerDraftStore(prefs)).apply { logged = true }
            val session = cold.composer
            val resumed = mutableListOf<QueuedPrompt>()
            val actions = composerQueueActions(cold, session, { resumed += it })
            actions.resume(prompt.id)
            actions.toComposer(prompt.id)
            actions.edit(prompt.id, "changed")
            assertTrue(resumed.isEmpty())
            assertEquals("", session.input)
            assertEquals(prompt.copy(uncertain = true), session.queue.entries.single())
            actions.reviewed(prompt.id)
            assertTrue(session.queue.paused)
            assertTrue(resumed.isEmpty())
            actions.resume(prompt.id)
            assertEquals(listOf(prompt), resumed)
        }
    }

    @Test fun recoveredBubblesCannotSendInBackgroundOrBorrowAnotherDraft() {
        val pending = NativeCheckpoint(separateDraft = true)
        val refused =
            recoverUnsubmittedNativeTurn(
                pending,
                "bubble",
                "追问",
                ComposerQueue(),
                "草稿",
                listOf(image),
            )
        val staged =
            ComposerQueue(
                steering = SteeringPrompt(QueuedPrompt("bubble", "追问", fromBubble = true), 0),
            )
        val unknown =
            ComposerQueue
                .decode(
                    staged.encode(),
                ).settleSteer(SteerDelivery.Unknown, "")
                .queue
                .reviewed("bubble")
        for (queue in listOf(refused.queue, unknown)) {
            assertTrue(store.save("new", queue, "", listOf(image)))
            val chat = ChatState(ComposerDraftStore(prefs)).composer
            assertFalse(
                chat.queue.entries
                    .single()
                    .fromBubble,
            )
            assertTrue(
                chat.queue.entries
                    .single()
                    .separateDraft,
            )
            chat.returnPrompt("bubble")
            assertEquals("", chat.input)
            assertEquals(listOf(image), chat.draftAttachments)
            assertEquals(1, chat.queue.entries.size)
            chat.saveComposer(chat.queue, "", emptyList())
            chat.returnPrompt("bubble")
            assertEquals("追问", chat.input)
            assertTrue(chat.queue.entries.isEmpty())
        }
    }

    @Test fun rejectingASteerAfterSelectingNewFilesNeverAttachesTheOldTextToThoseFiles() {
        val item = QueuedPrompt("text", "old message")
        val queue = ComposerQueue(steering = SteeringPrompt(item, null))
        val result = queue.settleSteer(SteerDelivery.Rejected, "", hasDraftFiles = true)
        assertEquals("", result.draft)
        assertTrue(result.queue.paused)
        assertEquals(item.copy(separateDraft = true), result.queue.entries.single())
    }

    @Test fun clearingTheOrdinaryQueueCannotDeleteARecoveredDraftOrAnUnknownReceipt() {
        val ordinary = QueuedPrompt("waiting", "排队")
        val saved = ordinary.copy(id = "draft", draftOnly = true, attachments = listOf(image))
        val unconfirmed = ordinary.copy(id = "hold", uncertain = true)
        val queue = ComposerQueue(listOf(saved, ordinary, unconfirmed), paused = true)
        assertTrue(store.save("new", queue, "输入"))
        val chat = ChatState(store).composer
        assertEquals(1, chat.queue.clearableCount)
        assertTrue(chat.clearPausedQueue(chat.queue))
        assertEquals("输入", chat.input)
        assertEquals(listOf(saved, unconfirmed), chat.queue.entries)
        assertTrue(chat.queue.paused)
        assertFalse(chat.clearPausedQueue(chat.queue))
        assertEquals(chat.queue, ChatState(ComposerDraftStore(prefs)).composer.queue)
    }

    @Test fun theOpenBubbleFollowsItsOwnNewChatThroughPendingAndConfirmedIds() {
        val state = ChatState(store)
        val original = state.newChatFor("iris")
        val bubble = BubbleDraft().apply { bind(requireNotNull(state.bubbleDraftFor(original))) }
        bubble.text = "第一份"
        original.lastCreateKey = "first"
        state.followSubmission(original)
        val next = state.newChatFor("iris")
        val fresh = requireNotNull(state.bubbleDraftFor(next))
        assertNull(fresh.read())
        assertTrue(fresh.update("另一份", sync = true))
        bubble.text = "等待会话"
        assertNull(bubble.failure)
        assertEquals("等待会话", state.bubbleDraftFor(original)?.read()?.text)
        original.sessionId = "confirmed"
        state.useSessionDraft(original)
        bubble.text = "只回原会话"
        assertNull(bubble.failure)
        val cold = ComposerDraftStore(prefs)
        assertEquals("只回原会话", cold.bubble("iris", "confirmed").read()?.text)
        assertEquals("另一份", cold.bubble("iris", null).read()?.text)
        assertNull(cold.bubble("lily", "confirmed").read())
        original.detachDraft()
        bubble.text = "过期窗口"
        assertNotNull(bubble.failure)
        assertEquals("另一份", cold.bubble("iris", null).read()?.text)
    }

    @Test fun aRejectedNewConversationPreservesBothBubbleEditsAndKeepsUnknownDeliveryDistinct() {
        val state = ChatState(store)
        val first = state.newChatFor("iris")
        first.lastCreateKey = "first"
        state.followSubmission(first)
        val pending = requireNotNull(state.bubbleDraftFor(first))
        assertTrue(pending.update("核对后处理", sending = true, sync = true))
        val next = state.newChatFor("iris")
        next.input = "普通输入"
        assertTrue(requireNotNull(state.bubbleDraftFor(next)).update("新气泡", sync = true))
        assertTrue(
            state.returnUnsubmittedNewSession(
                first,
                "first",
                first.queue,
                "",
                emptyList(),
                "",
                prefs,
            ),
        )
        val cold = ChatState(ComposerDraftStore(prefs))
        val chat = cold.newChatFor("iris")
        assertEquals("新气泡", cold.bubbleDraftFor(chat)?.read()?.text)
        assertEquals("普通输入", chat.input)
        val held = chat.queue.entries.single()
        assertTrue(held.uncertain && held.draftOnly && held.separateDraft)
        assertFalse(held.fromBubble)
        assertEquals("核对后处理", held.text)
        assertFalse(pending.update("", sync = true))
        chat.returnPrompt(held.id)
        assertEquals("普通输入", chat.input)
        assertTrue(chat.queue.awaitingReview)
    }
}
