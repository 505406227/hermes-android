package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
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

    @Test fun revokedDraftsAreHiddenUntilTheSameBotAndPhysicalSessionAreAuthorized() {
        val s = SessionState("local").apply { botProfile = "a"; sessionId = "same" }
        val rec = PendingRewindResend(
            "test", "a", "same", 7, "request", "submit", 0, 1, "rewrite", listOf(image.id),
            RewindResendPhase.REWIND_CONFIRMED, localFiles = listOf(image.copy(sourceUri = "content://original")),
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

    @Test fun forbiddenProgressCheckKeepsTheExactUncertainSubmissionAndCannotFallBackToResend() = runBlocking {
        val backing = InMemoryRewindRecoveryStore()
        val coordinator = SessionWriteCoordinator(backing)
        for (phase in listOf(RewindResendPhase.REWIND_UNCONFIRMED, RewindResendPhase.SUBMIT_UNCONFIRMED)) {
            val rec = PendingRewindResend(
                "test", "a", "same", 5, "request", "submit", 1, 2, "pending", emptyList(), phase,
            )
            backing.save(rec)
            val failure = runCatching {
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
            resolvePendingRewindPrimaryAction(rec.toUiRecovery(), { fail() }, { checks++ })!!.invoke()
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
        clearRevokedProfileHistory(state.sessions.values) { canDisplayBotProfile(it, null, false, false) }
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
        assertTrue(ChatState(ComposerDraftStore(context.getSharedPreferences("second-account", 0)))
            .trackSession("same", "alpha").queue.entries.isEmpty())
    }

    @Test fun unavailableHistoryDropsAccessButRetainsIdentityAndFilesForReceiptOnlyChecks() {
        for (uncertain in listOf(false, true)) {
            val state = ChatState(store)
            val session = state.trackSession("chat", "alpha")
            session.lastCreateKey = "unique"
            session.pendingText = "draft"
            session.nativePending = NativeCheckpoint(attachments = listOf(image), maybeAccepted = uncertain)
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
            writeSavedSessionIndex(editor, sessionRowsForPersist(state.order, state.sessions), snapshot)
            assertTrue(editor.commit())
            val disk = readSavedSessionIndex(prefs).entries.single()
            assertEquals("unique", disk.createKey)
            assertEquals("draft", disk.pendingText)
            assertEquals(listOf(image), disk.nativePending?.attachments)
            assertEquals(uncertain, disk.nativePending?.hasSubmissionRisk)
        }
    }

    @Test fun sixOldFirstMessagesSurviveAndOnlyTheTransferredEntryIsRemoved() {
        val drafts = List(6) { i ->
            PendingDraft("同一句", "key$i", 1L + i, "key$i", true, listOf(image.copy(id = "file$i")), "alpha")
        }
        prefs.edit().putString(KEY_DRAFT, encodeDraftTable(drafts).toString()).commit()
        val now = 5L * 24 * 60 * 60 * 1000
        assertEquals(drafts.reversed(), readDraftTableWithout(prefs, "", now))
        val state = ChatState(store)
        val current = state.newChatFor("alpha")
        current.input = "another draft"
        val s = state.restoreSubmission("key5", "alpha")
        val newest = drafts.last()
        assertTrue(state.returnUnsubmittedNewSession(
            s, newest.createKey, s.queue, s.input, s.draftAttachments, "核对", prefs, now,
            QueuedPrompt(newest.createKey, newest.text, newest.attachments),
        ))
        assertEquals(drafts.dropLast(1).reversed(), readDraftTableWithout(prefs, "", now))
        val cold = ChatState(ComposerDraftStore(prefs)).newChatFor("alpha")
        assertEquals("another draft", cold.input)
        assertTrue(cold.draftAttachments.isEmpty())
        assertTrue(cold.queue.paused)
        assertEquals(newest.attachments, cold.queue.entries.single().attachments)
        assertEquals(6, retainedComposerAttachmentIds(prefs.all).count { it.startsWith("file") })
    }

    @Test fun bubbleRefusalAndUnconfirmedInterjectionCannotAppendToTheMainComposer() {
        val checkpoint = NativeCheckpoint.decode(NativeCheckpoint(separateDraft = true).encode())
        val recovered = recoverUnsubmittedNativeTurn(checkpoint, "bubble", "follow-up", ComposerQueue(), "main", listOf(image))
        assertEquals("main", recovered.draft)
        assertEquals(listOf(image), recovered.files)
        assertTrue(recovered.queue.paused)
        assertEquals("follow-up", recovered.queue.entries.single().text)
        val staged = ComposerQueue(steering = SteeringPrompt(QueuedPrompt("bubble", "follow-up", fromBubble = true), 0))
        for (status in listOf(SteerDelivery.Unknown, SteerDelivery.Rejected)) {
            val result = ComposerQueue.decode(staged.encode()).settleSteer(status, "main")
            assertEquals("main", result.draft)
            assertTrue(result.queue.paused)
            assertEquals("bubble", result.queue.entries.single().id)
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
}
