package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RewindReplyTest {
    private val key = SessionWriteKey("test", "bot", "chat")
    private val origin =
        ChatMsg(
            "assistant",
            listOf(Part.Text("reference text")),
            serverId = 4L,
            messageUid = "row-4",
        )
    private val quote = DraftReply("bot", "chat", requireNotNull(origin.selectedReply("reference")))
    private val user =
        ChatMsg("user", listOf(Part.Text("follow up")), serverId = 8L, replyTo = quote.message)
    private val previous = DraftReply("bot", "chat", MessageReply("user", "other", 2L, null))

    private fun session(store: ComposerDraftStore) =
        SessionState("chat").apply {
            botProfile = "bot"
            sessionId = "chat"
            messages = listOf(origin, user)
            bindDraft(store, "chat")
        }

    private fun receipt() =
        JSONObject()
            .put("profile", "bot")
            .put("session_id", "chat")
            .put("operation", "rewind")
            .put(
                "revision",
                4L,
            ).put("execution_generation", 1L)
            .put("rewound_count", 2L)
            .put("new_head_id", 4L)

    @Test
    fun choiceFromTheOriginalRowCannotBorrowTheOtherDraft() {
        val ctx = OfflineComposerFixture()
        val store = ComposerDraftStore(ctx.getSharedPreferences("drafts", 0))
        val current = session(store)
        assertTrue(current.saveComposer(ComposerQueue(draftReply = previous), "other draft"))
        val request = DraftReplacement(current, user.plainText, original = user)
        assertTrue(request.needsConfirmation)
        assertEquals(previous, request.reply)
        assertEquals(quote, request.incomingReply)
        current.messages = listOf(origin, user.copy(replyTo = null))
        assertFalse(current.replaceDraft(request))
        assertEquals(previous, store.readQueue("chat").draftReply)
        current.messages = listOf(origin, user)
        assertTrue(current.replaceDraft(request))
        assertEquals(quote, store.readQueue("chat").draftReply)
    }

    @Test
    fun aColdEditorKeepsItsOwnQuoteAndOldServicesCannotBeginTheRewind() {
        val context = OfflineComposerFixture()
        val store = ComposerDraftStore(context.getSharedPreferences("drafts", 0))
        val current = session(store)
        current.saveComposer(ComposerQueue(draftReply = previous), "other draft")
        val edit =
            InlineRewrite("edited", user, rewind = true, originalReply = user.rewriteReply(current))
        current.rewrite = edit
        assertTrue(current.saveRewrite(edit, sync = true))
        var notice = ""
        context.controller().editResend(
            current,
            "bot",
            user,
            "edited",
            1,
            onReloadHistory = {
                error("must not rewind")
            },
            onSubmitRewound = { _, _, _, _ -> error("must not submit") },
            onHint = { notice = it },
            onUnauthorized = { error("unexpected") },
            finishEdit = { current.finishRewrite(edit, it) },
        )
        assertEquals(REWIND_REPLY_UNAVAILABLE, notice)
        assertEquals(listOf(origin, user), current.messages)
        assertTrue(edit.failed)
        current.detachDraft()
        val reopened = session(store)
        assertEquals(quote, reopened.rewriteReply)
        assertEquals(previous, reopened.queue.draftReply)
        val approval = DraftReplacement(reopened, "edited", fromEditor = true)
        assertTrue(reopened.replaceDraft(approval))
        assertEquals(quote, store.readQueue("chat").draftReply)
        assertEquals("edited", store.read("chat"))
        assertNull(store.readRewriteReply("chat"))
    }

    @Test
    fun noSourceFromADifferentBotOrRemovedTurnMayReachTheCut() =
        runBlocking {
            for (bad in listOf(
                quote.copy(profile = "other"),
                quote.copy(sessionId = "elsewhere"),
                quote.copy(message = quote.message.copy(rowId = 8L)),
                invalidDraftReply,
            )) {
                val outcome =
                    SessionWriteCoordinator().executeRewindAndResend(
                        key,
                        8L,
                        true,
                        userVisibleDraft = "edited",
                        attachmentIds = emptyList(),
                        attachmentsReady = true,
                        reply = bad,
                        sendRewind = { _, _, _, _ ->
                            error("cut")
                        },
                        sendSubmit = { _, _, _, _ -> error("submit") },
                    )
                assertTrue(outcome is SessionMutationOutcome.Rejected)
            }
        }

    @Test
    fun excerptUidAndPermissionMustStillMatchAfterPaging() =
        runBlocking {
            val source =
                SessionMessage("assistant", "reference text", serverId = 4L, messageUid = "row-4")
            assertTrue(
                quote.verifyBeforeRewind(key, 8L, listOf(origin, user), {
                    true
                }) { error("already present") },
            )
            assertTrue(quote.verifyBeforeRewind(key, 8L, listOf(user), { true }) { source })
            assertFalse(
                quote.verifyBeforeRewind(key, 8L, listOf(user), {
                    true
                }) { source.copy(messageUid = "changed") },
            )
            assertFalse(
                quote.verifyBeforeRewind(key, 8L, listOf(user), {
                    true
                }) { source.copy(content = "missing") },
            )
            var allowed = true
            assertFalse(
                quote.verifyBeforeRewind(key, 8L, listOf(user), { allowed }) {
                    allowed = false
                    source
                },
            )
            val uidOnly = quote.copy(message = quote.message.copy(rowId = null))
            assertTrue(
                uidOnly.verifyBeforeRewind(key, 8L, listOf(origin), {
                    true
                }) { error("already present") },
            )
            assertFalse(
                uidOnly.verifyBeforeRewind(key, 8L, listOf(origin, origin), {
                    true
                }) { error("ambiguous") },
            )
        }

    @Test
    fun recoveryFromDiskSubmitsTheSameQuoteOnlyOnceAndNeverRewindsTwice() =
        runBlocking {
            val context = OfflineComposerFixture()
            val store = SharedPreferencesRewindRecoveryStore(context)
            val first = SessionWriteCoordinator(store)
            val result =
                first.executeRewindAndResend(
                    key,
                    8L,
                    true,
                    userVisibleDraft = "edited",
                    attachmentIds = emptyList(),
                    attachmentsReady = true,
                    reply = quote,
                    sendRewind = { _, _, _, _ ->
                        assertEquals(quote, store.get(key)?.reply)
                        receipt()
                    },
                    checkExternalActivity = { _, _, _ ->
                        true
                    },
                    sendSubmit = { _, _, _, _ -> error("held") },
                )
            assertFalse(result is SessionMutationOutcome.Applied)
            val reopened = SessionWriteCoordinator(SharedPreferencesRewindRecoveryStore(context))
            val pending = requireNotNull(reopened.pendingRecovery(key))
            assertTrue(pending.rewoundConfirmed)
            assertEquals(quote, pending.reply)
            assertNull(reopened.pendingRecovery(key.copy(profile = "other")))
            assertNull(reopened.pendingRecovery(key.copy(accountKey = "other")))
            var sends = 0
            val recovered =
                reopened.recoverPendingRewindResend(
                    key,
                    expected = pending,
                    sendRewind = { _, _, _, _ -> error("already cut") },
                    sendSubmit = { id, text, files, reply ->
                        assertEquals(pending.submitSubmissionId, id)
                        assertEquals("edited", text)
                        assertTrue(files.isEmpty())
                        assertEquals(quote, reply)
                        sends++
                    },
                )
            assertTrue(recovered is SessionMutationOutcome.Applied)
            assertEquals(1, sends)
            assertNull(reopened.pendingRecovery(key))
        }

    @Test
    fun brokenQuoteNeverBecomesOrdinaryTextOrAPrivilegedDraft() {
        val record =
            PendingRewindResend(
                "test",
                "bot",
                "chat",
                8,
                "r",
                "s",
                2,
                0,
                "text",
                emptyList(),
                RewindResendPhase.PREPARED,
                reply = quote,
            )
        val raw = record.encode()
        raw.getJSONObject("reply").put("profile", "other")
        assertEquals(invalidDraftReply, PendingRewindResend.decode(raw)?.reply)
        raw.remove("reply")
        assertEquals(invalidDraftReply, PendingRewindResend.decode(raw)?.reply)
        val damaged = JSONObject().put("display_metadata", JSONObject().put("reply_to", "broken"))
        assertEquals(invalidDraftReply.message, damaged.recoverableHistoryReply())
        assertNull(JSONObject().recoverableHistoryReply())
    }
}
