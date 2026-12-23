package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageReplyTest {
    private val source =
        ChatMsg("assistant", listOf(Part.Text("前文\n\n具体数字")), serverId = 8, messageUid = "stable-8")
    private val reply = DraftReply("default", "chat-a", source.selectedReply("具体数字")!!)

    @Test fun proposalRequiresOneCompleteOriginalInTheSameGrantAndConversation() {
        fun conversation() =
            SessionState("a").apply {
                botProfile = "default"
                sessionId = "chat-a"
                messages = listOf(source)
            }
        val original = conversation()
        val selection = ReplySelection().apply { touched = source }
        assertTrue(selection.propose(original, "具体数字"))
        val proposal = requireNotNull(selection.proposal)
        assertTrue(proposal.validFor(original))
        assertFalse(proposal.validFor(conversation()))
        original.messages = listOf(source, source)
        assertFalse(proposal.validFor(original))
        assertFalse(selection.propose(original, "具体数字"))
        original.messages = listOf(source.copy(parts = listOf(Part.Text("替换后仍含具体数字"))))
        assertFalse(proposal.validFor(original))
        assertFalse(selection.propose(original, "具体数字"))
        original.messages = listOf(source)
        original.historyEpoch++
        assertFalse(proposal.validFor(original))
        assertTrue(selection.propose(original, "具体数字"))
        val refreshed = requireNotNull(selection.proposal)
        original.holdForAccessLoss()
        assertFalse(refreshed.validFor(original))
    }

    @Test fun uidOnlyPaginationUsesTheExactLiveRowAndNeverAnIdenticalCachedExcerpt() {
        val uidOnly = reply.message.copy(rowId = null)
        val duplicateText = source.copy(serverId = 23, messageUid = "different")
        val session =
            SessionState("a").apply {
                botProfile = "default"
                sessionId = "chat-a"
                messages = listOf(duplicateText)
                cachedPreview = listOf(source)
            }
        val location = requireNotNull(uidOnly.location(session))
        assertNull(location.rowId)
        assertFalse(location.hasCandidate(session))
        assertNull(location.resolvedRow(session))
        session.messages = listOf(source, duplicateText)
        assertTrue(location.hasCandidate(session))
        assertEquals(8L, location.resolvedRow(session))
        session.messages = listOf(source.copy(role = "user"), duplicateText)
        assertNull(location.resolvedRow(session))
        session.messages = listOf(source.copy(parts = listOf(Part.Text("已压缩"))), duplicateText)
        assertNull(location.resolvedRow(session))
        session.messages = listOf(source, source.copy(serverId = 22), duplicateText)
        assertNull(location.resolvedRow(session))
        assertNull(uidOnly.location(session))
        assertNull(reply.message.location(session))
        session.messages = listOf(source)
        val pinned = requireNotNull(uidOnly.location(session))
        session.messages = listOf(source.copy(serverId = 37))
        assertNull(pinned.resolvedRow(session))
        session.messages = listOf(source)
        session.holdForAccessLoss()
        assertFalse(location.belongsTo(session))
    }

    @Test fun aPagedOutQuoteNeedsTheSameLoadedRowAndCannotUseACachedSearchHit() {
        val session =
            SessionState("a").apply {
                botProfile = "default"
                sessionId = "chat-a"
                messages = listOf(source.copy(serverId = 9L))
            }
        val location = requireNotNull(reply.message.location(session))
        assertTrue(location.belongsTo(session))
        assertFalse(location.canReveal(session))
        session.cachedPreview = listOf(source)
        assertFalse(location.canReveal(session))
        session.messages = listOf(source.copy(messageUid = null))
        assertFalse(location.canReveal(session))
        session.messages = listOf(source.copy(messageUid = "replacement"))
        assertFalse(location.canReveal(session))
        session.messages = listOf(source.copy(parts = listOf(Part.Text("已压缩"))))
        assertFalse(location.canReveal(session))
        session.messages = listOf(source.copy(role = "user"))
        assertFalse(location.canReveal(session))
        session.messages = listOf(source, source)
        assertFalse(location.canReveal(session))
        session.messages = listOf(source)
        assertTrue(location.canReveal(session))
    }

    @Test fun aJumpCannotFollowAChangedSessionProfileOrRevokedHistory() {
        val session =
            SessionState("a").apply {
                botProfile = "default"
                sessionId = "chat-a"
                storedSessionId = "physical"
                messages = listOf(source)
            }
        val request = requireNotNull(reply.message.location(session))
        assertTrue(request.canReveal(session))
        session.storedSessionId = "different"
        assertFalse(request.canReveal(session))
        session.storedSessionId = "physical"
        session.botProfile = "other"
        assertFalse(request.canReveal(session))
        session.botProfile = "default"
        session.sessionId = "chat-b"
        assertFalse(request.canReveal(session))
        session.sessionId = "chat-a"
        session.previewUnavailable = true
        assertFalse(request.canReveal(session))
        session.previewUnavailable = false
        session.historyEpoch++
        assertFalse(request.canReveal(session))
        assertTrue(requireNotNull(reply.message.location(session)).canReveal(session))
    }

    @Test fun shareDoesNotIncludeUnselectedSourceAndAChangedSourceCannotReceiveTheJump() {
        val row = ChatMsg("user", listOf(Part.Text("追问")), serverId = 9, replyTo = reply.message)
        assertEquals("追问", row.shareBody())
        assertNull(source.copy(messageUid = null).selectedReply("具体数字")!!.messageId)
        val session = SessionState("a").apply { messages = listOf(source, row) }
        assertEquals(8L, reply.message.resolveRow(session))
        session.messages = listOf(source.copy(messageUid = "another"), row)
        assertNull(reply.message.resolveRow(session))
        session.messages = listOf(source.copy(parts = listOf(Part.Text("已压缩"))), row)
        assertNull(reply.message.resolveRow(session))
    }

    @Test fun quoteAloneRequiresConfirmationAndAnOldServerNeverSilentlyDropsIt() {
        val session =
            SessionState("a").apply {
                botProfile = "default"
                sessionId = "chat-a"
                saveComposer(ComposerQueue(draftReply = reply))
            }
        val restore = DraftReplacement(session, "旧重写")
        assertTrue(restore.needsConfirmation)
        assertFalse(session.convertReplyToText(reply.copy(sessionId = "other")))
        assertEquals(reply, session.queue.draftReply)
        assertTrue(session.convertReplyToText(reply))
        assertNull(session.queue.draftReply)
        assertEquals(quotedPassage("具体数字"), session.input)
        assertFalse(session.replaceDraft(restore))
        session.saveComposer(ComposerQueue(draftReply = reply), "")
        assertTrue(session.replaceDraft(DraftReplacement(session, "旧重写")))
        assertNull(session.queue.draftReply)
        assertEquals("旧重写", session.input)
    }

    @Test fun isolatedBubbleFailureKeepsAQuotedDraftIntact() {
        val current = ComposerQueue(draftReply = reply)
        val held =
            recoverUnsubmittedNativeTurn(
                NativeCheckpoint(separateDraft = true),
                "bubble",
                "追问",
                current,
                "草稿",
                emptyList(),
            )
        assertEquals(reply, held.queue.draftReply)
        assertEquals("草稿", held.draft)
        assertFalse(
            held.queue.entries
                .single()
                .hasSources,
        )
        assertTrue(held.queue.paused)
    }

    @Test
    fun selectedExcerptUsesRealSourceAndUnicodeLimit() {
        assertNull(source.copy(serverId = null).selectedReply("具体数字"))
        assertNull(source.selectedReply("别的消息"))
        val long = "🌍".repeat(2002)
        val clipped = source.copy(parts = listOf(Part.Text(long))).selectedReply(long)!!
        assertEquals("🌍".repeat(2000), clipped.excerpt)
        assertEquals(8L, clipped.rowId)
        assertEquals("stable-8", clipped.messageId)
        assertFalse(reply.matches("other", "chat-a"))
        assertFalse(reply.matches("default", "chat-b"))
    }

    @Test
    fun draftAndQueueSurviveRestartWithoutCrossingIntoOtherDraft() {
        val queue = ComposerQueue(draftReply = reply)
        assertEquals(queue, ComposerQueue.decode(queue.encode()))
        val checkpoint = NativeCheckpoint(reply = reply, phonePrompt = "mobile")
        assertEquals(checkpoint, NativeCheckpoint.decode(checkpoint.encode()))
        val recovered =
            recoverUnsubmittedNativeTurn(
                checkpoint,
                "one",
                "原文",
                ComposerQueue(),
                "新草稿",
                emptyList(),
            )
        assertEquals("新草稿", recovered.draft)
        assertTrue(recovered.queue.paused)
        assertEquals(
            reply,
            ComposerQueue
                .decode(recovered.queue.encode())
                .entries
                .single()
                .reply,
        )
        assertNull(recovered.queue.draftReply)
        val empty =
            recoverUnsubmittedNativeTurn(checkpoint, "one", "原文", ComposerQueue(), "", emptyList())
        assertEquals(reply, empty.queue.draftReply)
        val broken = ComposerQueue.decode(JSONObject(queue.encode()).put("reply", false).toString())
        assertTrue(broken.hasSources)
        assertFalse(broken.draftReply!!.matches("default", "chat-a"))
        assertFalse(broken.clearSources().hasSources)
        assertEquals(RunningInput.Queue, RunningInput.Interject.delivery(true, false, queue))
    }

    @Test
    fun bodyContextAndQuoteTravelSeparatelyAndReturnThroughHistoryAndOfflinePreview() {
        val sent =
            NativeCheckpoint(
                reply = reply,
                phonePrompt = "mobile",
            ).submitParams("chat-a", "追问", "one", true)
        assertEquals("追问", sent.getString("text"))
        assertEquals("mobile\n\n追问", sent.getString("api_text"))
        assertEquals(reply.message, sent.getJSONObject("reply_to").replyQuote())
        assertTrue(chatCallAllowed(NativeChatContract.SessionAuthority, "prompt.submit", sent))
        assertFalse(chatCallAllowed(NativeChatContract.PlainDesktop, "prompt.submit", sent))
        val metadata = JSONObject().put("reply_to", reply.message.wire())
        val stored =
            JSONObject()
                .put(
                    "role",
                    "user",
                ).put("content", "追问")
                .put("id", 12)
                .put("display_metadata", metadata)
        val history = readHistoryRows(JSONArray().put(stored)).single()
        val offline = readHistoryRows(JSONArray().put(history.previewRow()), fromPreview = true)
        val message = mapHistory(offline).single()
        assertEquals(reply.message, message.replyTo)
        assertEquals("追问", message.plainText)
        assertFalse(
            chatCallAllowed(
                NativeChatContract.SessionAuthority,
                "prompt.submit",
                sent.put("reply_to", metadata),
            ),
        )
        assertFalse(
            chatCallAllowed(
                NativeChatContract.SessionAuthority,
                "prompt.submit",
                sent.put("reply_to", reply.message.wire().put("row_id", -1)),
            ),
        )
        assertNull(stored.put("display_metadata", "bad").historyReply())
    }

    @Test
    fun featureGatesRequireKnownStableServiceVersion() {
        assertFalse(HermesFeatures.parse(null).structuredReply)
        assertFalse(HermesFeatures.parse("1.0.8-beta").structuredReply)
        assertFalse(HermesFeatures.parse("1.0.0").mediaInput)
        assertTrue(HermesFeatures.parse("1.0.7").mediaInput)
        assertFalse(HermesFeatures.parse("1.0.7").structuredReply)
        assertTrue(HermesFeatures.parse("v1.0.8").structuredReply)
        assertTrue(HermesFeatures.parse("1.0.10").structuredReply)
    }
}
