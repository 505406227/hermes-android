package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingStopTest {
    private val checkpoint = NativeCheckpoint("epoch", 0, "turn", maybeAccepted = true)
    private val native = NativeTurnStream(checkpoint).apply { bind("turn", 4) }
    private val turn = LiveTurn().also { it.native = native }
    private val s =
        SessionState("local").apply {
            botProfile = "default"
            sessionId = "a"
            lastCreateKey = "submission"
            nativePending = checkpoint
            live = turn
            input = "新草稿"
            saveComposer(ComposerQueue(entries = listOf(QueuedPrompt("q", "稍后"))))
        }

    private fun record() = requireNotNull(StopRecord.capture(s, turn))

    private fun receipt() =
        JSONObject()
            .put("ref", JSONObject().put("session_id", "a"))
            .put("admission_id", "turn")
            .put("execution_generation", 4)
            .put("status", "started")

    @Test fun offlineStopPausesOnlyOriginalQueueAndKeepsIndependentDraft() {
        assertNull(native.connection)
        assertTrue(s.canRequestStop(turn))
        assertFalse(s.holdWaitingForStop(LiveTurn()))
        assertFalse(s.queue.paused)
        assertTrue(s.holdWaitingForStop(turn))
        assertTrue(s.queue.paused)
        assertEquals(
            "稍后",
            s.queue.entries
                .single()
                .text,
        )
        assertEquals("新草稿", s.input)
        assertFalse(s.stillBeforeSubmission(turn))
        val before = LiveTurn().also { it.native = NativeTurnStream(NativeCheckpoint()) }
        s.live = before
        s.nativePending = NativeCheckpoint()
        assertTrue(s.stillBeforeSubmission(before))
        s.nativePending = NativeCheckpoint(maybeAccepted = true)
        assertFalse(s.stillBeforeSubmission(before))
    }

    @Test fun aPendingStopOrSteerDoesNotOfferAnIneffectiveResumeAction() {
        assertNull(s.resumableQueueHead())
        assertTrue(s.holdWaitingForStop(turn))
        assertEquals("q", s.resumableQueueHead()?.id)
        s.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, record().key())
        assertNull(s.resumableQueueHead())
        s.feedback.resolve(SessionIssue.Stop)
        native.stopping = true
        assertNull(s.resumableQueueHead())
        native.stopping = false
        val paused = s.queue
        val steer = SteeringPrompt(QueuedPrompt("side", "插话"), null)
        assertTrue(s.saveComposer(paused.copy(steering = steer)))
        assertNull(s.resumableQueueHead())
        assertTrue(s.saveComposer(paused))
        assertEquals("q", s.resumableQueueHead()?.id)
        assertEquals("新草稿", s.input)
    }

    @Test fun coldReviewTracksTheSameExecutionWithoutPersistingAnInterruptOrBody() {
        val stop = record()
        val issue = SessionNotice(STOP_UNKNOWN, SessionIssue.Stop, stop.key())
        val encoded = listOf(issue).encodeNotices()
        assertFalse(encoded.contains("新草稿"))
        assertFalse(encoded.contains("session.interrupt"))
        val restored =
            requireNotNull(StopRecord.read(decodeSessionNotices(encoded).single().operation))
        assertEquals(stop, restored)
        assertTrue(restored.matchesReceipt(receipt()))
        assertFalse(restored.matchesReceipt(receipt().put("admission_id", "later")))
        assertFalse(restored.matchesReceipt(receipt().put("execution_generation", 5)))
        assertFalse(restored.matchesReceipt(receipt().put("replay_epoch", "new")))
        assertFalse(restored.matchesReceipt(receipt().put("submission_id", "other")))
        assertFalse(restored.matchesReceipt(receipt().put("session_id", "other")))
        assertFalse(restored.matchesReceipt(receipt().put("profile", "other")))
        assertFalse(
            restored.matchesReceipt(receipt().put("ref", JSONObject().put("session_id", "other"))),
        )
        s.botProfile = "other"
        assertFalse(restored.belongsTo(s, turn))
    }

    @Test fun reconnectOnlyChecksTheReceiptAndRevocationRetiresThePrompt() =
        runBlocking {
            val wire = AuthoritySocketFixture()
            assertTrue(s.holdWaitingForStop(turn))
            s.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, record().key())
            val connection = wire.attach()
            assertFalse(s.canRequestStop(turn))
            try {
                native.connection = connection
                s.reviewStop(turn, connection, receipt().put("execution_generation", 8))
                assertEquals(PendingStopAction.Check, s.stopAction(turn))
                s.reviewStop(turn, connection, receipt())
                assertEquals(PendingStopAction.Retry, s.stopAction(turn))
                assertEquals(listOf("session.resume"), wire.methods)
                assertFalse(s.canRequestStop(turn))
                assertTrue(s.queue.paused)
                assertEquals("新草稿", s.input)
                assertEquals(
                    "q",
                    s.queue.entries
                        .single()
                        .id,
                )
                s.holdForAccessLoss()
                assertNull(s.feedback.pendingStop())
                assertNull(s.stopAction(turn))
                assertEquals(listOf("session.resume"), wire.methods)
            } finally {
                connection.close()
            }
        }

    @Test fun onlyAnAccessibleLiveTurnWithoutAnOutstandingStopCanBePaused() {
        assertTrue(s.canRequestStop(turn))
        assertFalse(s.canRequestStop(LiveTurn().also { it.native = native }))
        native.stopping = true
        assertFalse(s.canRequestStop(turn))
        native.stopping = false
        s.writePolicy = SessionWritePolicy.ReadOnly(ReadOnlyReason.ExternalChannel)
        assertFalse(s.canRequestStop(turn))
        s.writePolicy = SessionWritePolicy.Writable
        s.previewUnavailable = true
        assertFalse(s.canRequestStop(turn))
        s.previewUnavailable = false
        assertTrue(s.canRequestStop(turn))
        s.holdForAccessLoss()
        assertFalse(s.canRequestStop(turn))
        assertTrue(s.queue.paused)
        assertEquals("新草稿", s.input)
    }

    @Test fun readingAnotherIssueCannotDropAnInFlightOrDisconnectedStop() =
        runBlocking {
            val wire = AuthoritySocketFixture()
            val original = record().key()
            assertTrue(s.holdWaitingForStop(turn))
            s.feedback.report(SessionIssue.Attachments, "另有图片需要检查")
            s.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, original)
            val guard = requireNotNull(s.feedback.pendingStop())
            native.stopping = true
            s.dismissQueueNotice(guard)
            assertEquals(SessionIssue.Attachments, s.queueFeedback?.issue)
            assertSame(guard, s.feedback.pendingStop())
            s.dismissQueueNotice(requireNotNull(s.queueFeedback))
            s.dismissQueueNotice(guard)
            assertSame(guard, s.queueFeedback)
            assertFalse(s.canRequestStop(turn))
            native.stopping = false
            val connection = wire.attach()
            try {
                native.connection = connection
                assertEquals(PendingStopAction.Check, s.stopAction(turn))
                s.reviewStop(turn, connection, receipt())
                assertEquals(PendingStopAction.Retry, s.stopAction(turn))
                s.dismissQueueNotice(guard)
                s.dismissQueueNotice(requireNotNull(s.queueFeedback))
                assertFalse(s.canRequestStop(turn))
                assertEquals(STOP_RETRY, s.queueNotice)
                assertEquals(listOf("session.resume"), wire.methods)
                s.endStop(turn)
                assertNull(s.feedback.pendingStop())
                assertTrue(s.queue.paused)
                assertNull(s.stopAction(turn))
            } finally {
                connection.close()
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun voiceDraftTargetDisclosurePreservesLiveUploadAndSendDraftCombinations() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        var chat: ChatState? = null
        var unreadyChat: ChatState? = null
        try {
            val activeChat =
                ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs())).apply { queueRestoreReady = true }
            chat = activeChat
            val target = SessionState("v-1").also { it.botProfile = "default" }
            val liveAuto =
                VoiceDraftTarget(activeChat, target, "default", VoiceOptions(streamInput = true, sendFinal = true), {}, { 1L }) { true }
            val uploadDraft =
                VoiceDraftTarget(activeChat, target, "default", VoiceOptions(streamInput = false, sendFinal = false), {}, { 1L }) { true }
            val liveDraft =
                VoiceDraftTarget(activeChat, target, "default", VoiceOptions(streamInput = true, sendFinal = false), {}, { 1L }) { true }
            val uploadAuto =
                VoiceDraftTarget(activeChat, target, "default", VoiceOptions(streamInput = false, sendFinal = true), {}, { 1L }) { true }
            assertEquals(listOf(R.string.dictation_live, R.string.dictation_auto_send), liveAuto.permissionMessageResIds())
            assertEquals(listOf(R.string.dictation_upload, R.string.dictation_draft), uploadDraft.permissionMessageResIds())
            assertEquals(listOf(R.string.dictation_live, R.string.dictation_draft), liveDraft.permissionMessageResIds())
            assertEquals(listOf(R.string.dictation_upload, R.string.dictation_auto_send), uploadAuto.permissionMessageResIds())
            assertEquals(
                listOf(R.string.dictation_live, R.string.dictation_draft),
                liveAuto.apply { keepAsDraft() }.permissionMessageResIds(),
            )
            // Non-empty draft or unready queue must downgrade auto-send disclosure to draft.
            val dirtyTarget =
                SessionState("v-2").also {
                    it.botProfile = "default"
                    it.input = "existing draft"
                }
            val dirtyAuto =
                VoiceDraftTarget(
                    activeChat,
                    dirtyTarget,
                    "default",
                    VoiceOptions(streamInput = true, sendFinal = true),
                    {},
                    { 1L },
                ) { true }
            assertEquals(listOf(R.string.dictation_live, R.string.dictation_draft), dirtyAuto.permissionMessageResIds())
            val pendingChat = ChatState(ComposerDraftStore(ChatReadingPositionStoreTest.InMemoryReadingPrefs()))
            unreadyChat = pendingChat
            val unreadyAuto =
                VoiceDraftTarget(pendingChat, target, "default", VoiceOptions(streamInput = false, sendFinal = true), {}, { 1L }) { true }
            assertEquals(listOf(R.string.dictation_upload, R.string.dictation_draft), unreadyAuto.permissionMessageResIds())

            // Real DictationAttempt behavioral checks (#1734): NOT_REQUESTED + IDs -> Explain, cancel never requests/records.
            var explained = 0
            var requested = 0
            var recorded = 0
            var cancelled = 0
            val withRes =
                DictationAttempt(
                    disclosureResIds = liveDraft.permissionMessageResIds(),
                    current = { true },
                    cancel = { cancelled++ },
                    record = { recorded++ },
                )
            assertEquals(
                DictationPermissionStep.Explain,
                dispatchDictationTap(
                    RuntimePermissionState.NOT_REQUESTED,
                    withRes,
                    onExplain = { explained++ },
                    onRequest = { requested++ },
                    onSettings = {},
                ),
            )
            assertEquals(1, explained)
            assertEquals(0, requested)
            assertEquals(0, recorded)
            withRes.cancel()
            assertEquals(1, cancelled)
            assertEquals(0, requested)
            assertEquals(0, recorded)

            // Empty disclosureResIds preserves local system dictation direct Request on NOT_REQUESTED.
            val withoutRes = DictationAttempt(current = { true }, record = { recorded++ })
            assertEquals(
                DictationPermissionStep.Request,
                dispatchDictationTap(
                    RuntimePermissionState.NOT_REQUESTED,
                    withoutRes,
                    onExplain = { explained++ },
                    onRequest = { requested++ },
                    onSettings = {},
                ),
            )
            assertEquals(1, explained)
            assertEquals(1, requested)
            assertEquals(0, recorded)

            assertEquals(
                DictationPermissionStep.Record,
                dispatchDictationTap(
                    RuntimePermissionState.GRANTED,
                    withRes,
                    onExplain = { explained++ },
                    onRequest = { requested++ },
                    onSettings = {},
                ),
            )
            assertEquals(1, recorded)

            // Structural SessionNotice.stopDispatched survives encode/decode without matching STOP_SENT text (#1735).
            val roundTripped =
                decodeSessionNotices(
                    listOf(SessionNotice("localized stop ack", SessionIssue.Stop, "op-1", stopDispatched = true)).encodeNotices(),
                ).single()
            assertTrue(roundTripped.stopDispatched)
            assertEquals("localized stop ack", roundTripped.text)
            assertFalse(
                decodeSessionNotices(listOf(SessionNotice(STOP_SENT, SessionIssue.Stop, "op-2")).encodeNotices()).single().stopDispatched,
            )

            // Structural MessageSummary.waitingKind distinguishes Approval vs Question independent of preview text (#1735).
            val dirEntry = DirectorySession("a", setOf("a"), "Row", 0L, false)
            val sidebarRow = SessionSidebarItem("a", "Row", null, false, 1L, {}, dirEntry, setOf("a"))
            val approvalSummary =
                privateMessageSummary(sidebarRow, null, emptyList(), listOf(MessageRequest("k1", "approval:1", 2L)))
            val questionSummary =
                privateMessageSummary(sidebarRow, null, emptyList(), listOf(MessageRequest("k2", "clarify:1", 2L)))
            val generalRow = sidebarRow.copy(hasPendingApproval = true)
            val generalSummary = privateMessageSummary(generalRow, null, emptyList(), emptyList())
            assertEquals(MessageWaitingKind.Approval, approvalSummary.waitingKind)
            assertEquals(MessageWaitingKind.Question, questionSummary.waitingKind)
            assertEquals(MessageWaitingKind.General, generalSummary.waitingKind)
        } finally {
            chat?.dispose()
            unreadyChat?.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test fun explicitClickRevalidatesOwnerAtSendAndDoesNotAffectTheNextTask() =
        runBlocking {
            val wire = AuthoritySocketFixture { _, _ -> receipt().put("hold_stored", false) }
            val connection = wire.attach()
            try {
                native.connection = connection
                val stop = record()
                val explicit = requireNotNull(stop.verifiedExecution(s, turn, connection))
                assertTrue(
                    connection.interruptTurn("a", 4, holdQueue = true) {
                        check(stop.verifiedExecution(s, turn, connection) == explicit)
                    },
                )
                assertTrue(
                    wire.frames
                        .last()
                        .getJSONObject("params")
                        .getBoolean("hold_queue"),
                )
                s.lastCreateKey = "new"
                assertNull(stop.verifiedExecution(s, turn, connection))
                val failed =
                    runCatching {
                        connection.interruptTurn("a", 4) {
                            check(
                                stop.verifiedExecution(s, turn, connection) == explicit,
                            )
                        }
                    }
                assertTrue(failed.isFailure)
                assertEquals(1, wire.methods.count { it == "session.interrupt" })
            } finally {
                connection.close()
            }
        }

    @Test fun desktopNeedsAnExplicitPositiveResponseAndCannotFollowAnotherOwner() {
        fun JSONObject.accepted() = acknowledgesInterrupt(NativeChatContract.PlainDesktop, "default", "a", null)

        fun confirmed() = JSONObject().put("status", "interrupted")
        assertTrue(confirmed().accepted())
        assertFalse(JSONObject().accepted())
        assertFalse(JSONObject().put("status", "not_interrupted").accepted())
        assertFalse(confirmed().put("interrupted", false).accepted())
        assertFalse(confirmed().put("ok", false).accepted())
        assertFalse(confirmed().put("profile", "other").accepted())
        assertFalse(confirmed().put("profile_name", "other").accepted())
        assertTrue(confirmed().put("profile_id", "/fixture/other").accepted())
        val authority = receipt()
        val ref = authority.getJSONObject("ref")
        ref.put("bot_profile", "other")
        assertFalse(authority.acknowledgesInterrupt(NativeChatContract.SessionAuthority, "default", "a", 4))
        ref.put("bot_profile", "default").put("profile_id", "/fixture/other")
        assertTrue(authority.acknowledgesInterrupt(NativeChatContract.SessionAuthority, "default", "a", 4))
        assertFalse(confirmed().put("session_id", "other").accepted())
        assertFalse(
            receipt()
                .put("ref", JSONObject().put("session_id", "a").put("profile", "other"))
                .acknowledgesInterrupt(NativeChatContract.SessionAuthority, "default", "a", 4),
        )
    }

    @Test fun anotherGenerationIsNeverAStopAcknowledgement() =
        runBlocking {
            val wire = AuthoritySocketFixture { _, _ -> receipt().put("execution_generation", 8) }
            val connection = wire.attach()
            try {
                val failed = runCatching { connection.interruptTurn("a", 4) }
                assertTrue(failed.exceptionOrNull() is NativeTurnUnconfirmed)
            } finally {
                connection.close()
            }
        }

    @Test fun newTurnRetiresOldRequestAndAdditionalQueueEntriesStayPaused() {
        s.saveComposer(ComposerQueue())
        s.feedback.report(SessionIssue.Stop, STOP_UNKNOWN, record().key())
        assertTrue(s.enqueuePrompt("延后", consumeDraft = false))
        assertTrue(s.queue.paused)
        val replacement =
            LiveTurn().also {
                it.native =
                    NativeTurnStream(checkpoint.copy(admissionId = "other"))
            }
        s.live = replacement
        s.invalidateStaleStop(replacement)
        assertNull(s.feedback.pendingStop())
        assertEquals(SessionIssue.StopOutcome, s.feedback.current?.issue)
        assertTrue(s.queue.paused)
    }
}
