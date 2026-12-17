package app.hermes.android

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class InputReentryTest {
    private val question = "再检查一次"
    private val checkpoint = NativeCheckpoint("epoch", 4L, "active", maybeAccepted = true, inputAfterRow = 20L, inputSentAt = 120000L)
    private val local = ChatMsg("user", listOf(Part.Text(question)), sentAt = 120000, localSubmissionId = "submission")
    private fun record(id: Long) = SessionMessage("user", question, timestamp = "120.2", serverId = id)
    private fun tool(id: Long) = SessionMessage("tool", "结果", toolName = "read", toolCallId = "call-$id", serverId = id)
    private val page = HistoryPage(listOf(record(21)) + (22L..45L).map { tool(it) }, false)

    private fun List<ChatMsg>.timeline() = mapIndexed { i, row -> SubagentTimelineMessage(row, i) }

    private fun assertNoAddedEcho(messages: List<ChatMsg>, stream: NativeTurnStream) {
        val projected = messages.timeline().withLiveInput(stream)
        assertEquals(messages, projected.map { it.message })
    }

    private fun opened(
        saved: NativeCheckpoint = checkpoint,
        input: ChatMsg? = local,
        history: List<ChatMsg> = emptyList(),
    ) = SessionState("test").apply {
        sessionId = "conversation"
        messages = history
        nativePending = saved.takeIf { input != null }
        pendingText = input?.plainText.orEmpty()
        live = LiveTurn("submission").also { turn ->
            turn.native = NativeTurnStream(saved).also { native ->
                native.userMessage = input
                native.onInputEvidence = { reconcileLiveInput() }
            }
        }
        reconcileLiveInput()
    }

    @Test fun toolsNeverSeparateTwoCopiesOfTheSameSubmission() {
        val session = opened()
        val native = session.live!!.native!!
        assertSame(local, session.messages.single())
        repeat(3) {
            session.applyLatestPage(page)
            assertEquals(listOf(21L), session.messages.filter { it.role == "user" }.map { it.serverId })
            assertEquals(25, session.serverLoaded)
            assertEquals(24, session.messages.flatMap { it.toolCallIds }.size)
            assertNoAddedEcho(session.messages, native)
        }
        native.completion = NativeCompletion("completed", userRowId = 21L, assistantRowId = 46L)
        val committed = session.messages.commitInput(native)
        assertEquals("active", committed.first().nativeAdmissionId)
        assertEquals(25, committed.size)
    }

    @Test fun noRecoveredCopyDuringRevealAfterCompletionWithoutRowNumbers() {
        val session = opened()
        session.applyLatestPage(page)
        val native = session.live!!.native!!
        native.completion = NativeCompletion("completed")
        session.nativePending = null
        session.pendingText = ""
        session.applyLatestPage(page)
        assertNoAddedEcho(session.messages, native)
        assertEquals(21L, native.projectedRowId)
        assertEquals(21L, session.messages.commitInput(native).single { it.role == "user" }.serverId)
    }

    @Test fun historyCanArriveBeforeTheAdmissionOrBeforeReopening() {
        val cached = mapHistory(page.messages)
        val resumed = opened(history = cached)
        assertEquals(cached, resumed.messages)
        val waiting = opened(checkpoint.copy(admissionId = ""))
        waiting.applyLatestPage(page)
        assertSame(local, waiting.messages.last())
        waiting.live!!.native!!.bind("active", 9L)
        waiting.reconcileLiveInput()
        assertEquals(cached, waiting.messages)
        waiting.applyLatestPage(page, replaceExisting = true)
        assertEquals(cached, waiting.messages)
        assertEquals(cached, opened(input = null, history = cached).messages)
    }

    @Test fun aRealRepeatAndASteerBothSurviveRefresh() {
        val session = opened()
        session.applyLatestPage(HistoryPage(listOf(record(20)), false))
        assertEquals(listOf(20L, null), session.messages.map { it.serverId })
        val steer = record(23).copy(displayKind = "steer")
        val saved = HistoryPage(listOf(record(20), record(21), tool(22), steer, tool(24)), false)
        repeat(2) { session.applyLatestPage(saved) }
        assertEquals(listOf(20L, 21L, 22L, 23L, 24L), session.messages.map { it.serverId })
        assertEquals(INTERJECT_LABEL, session.messages[3].interjectionLabel)
        val unsent = local.copy(localSubmissionId = "separate")
        assertFalse(local.isLocalCopyOf(unsent))
        assertTrue(local.isLocalCopyOf(local.copy()))
    }

    @Test fun questionMayArriveOnAnEarlierPage() = runBlocking {
        val session = opened()
        session.applyLatestPage(HistoryPage((22L..71L).map { tool(it) }, true))
        assertSame(local, session.messages.last())
        assertTrue(loadEarlierMessages(session) { _, offset ->
            assertEquals(50, offset)
            HistoryPage(listOf(record(21)), false)
        })
        assertEquals(51, session.messages.size)
        assertEquals(51, session.serverLoaded)
        assertEquals(21L, session.messages.single { it.role == "user" }.serverId)
    }

    @Test fun olderCheckpointCanUseSharedToolIdentityButNotTextAlone() {
        val session = opened(checkpoint.copy(inputAfterRow = null, inputSentAt = 0L), local.copy(sentAt = 0L))
        session.applyLatestPage(page)
        assertEquals(2, session.messages.count { it.role == "user" })
        val turn = session.live!!
        val native = turn.native!!
        fun event(seq: Long, id: String) {
            native.apply(turn, "conversation", NativeEvent("tool.start", "conversation", seq, "epoch", "active", 4L,
                JSONObject().put("name", "read").put("tool_id", id)))
        }
        event(5L, "different")
        assertEquals(2, session.messages.count { it.role == "user" })
        event(6L, "call-22")
        assertEquals(1, session.messages.count { it.role == "user" })
        assertEquals(21L, native.projectedRowId)
    }

    @Test fun snapshotAnchorsOnlyTheInitialSubmitAndSurvivesRestart() {
        val saved = checkpoint.copy(maybeAccepted = false, admissionId = "")
        val snapshot = JSONObject().put("messages", JSONArray().put(JSONObject().put("row_id", 30)))
        val anchored = saved.beforeSubmit(snapshot)
        assertEquals(30L, anchored.inputAfterRow)
        assertEquals(anchored, NativeCheckpoint.decode(anchored.encode()))
        assertSame(checkpoint, checkpoint.beforeSubmit(snapshot))
        assertEquals(20L, saved.copy(maybeAccepted = true).beforeSubmit(snapshot).inputAfterRow)
    }

    @Test fun queuedQuestionDoesNotTakeOverAnotherDevicesRunningTurn() {
        val saved = NativeCheckpoint.decode(checkpoint.copy(inputQueued = true).encode())
        val resumed = opened(saved, history = mapHistory(page.messages))
        val active = resumed.live!!.native!!
        active.bind("active", 4L, queued = false)
        resumed.reconcileLiveInput()
        assertEquals(21L, resumed.messages.single { it.role == "user" }.serverId)
        val session = opened(saved)
        session.live!!.native!!.bind("active", null, queued = true)
        session.applyLatestPage(page)
        assertEquals(2, session.messages.count { it.role == "user" })
        val turn = session.live!!
        val native = turn.native!!
        native.apply(turn, "conversation", NativeEvent("message.start", "conversation", 5, "epoch", "other", 3L, JSONObject()))
        assertTrue(native.inputQueued)
        assertEquals(2, session.messages.count { it.role == "user" })
        native.apply(turn, "conversation", NativeEvent("message.start", "conversation", 6, "epoch", "active", 4L, JSONObject()))
        assertFalse(native.inputQueued)
        assertEquals(2, session.messages.count { it.role == "user" })
        session.applyLatestPage(HistoryPage(page.messages + record(46), false))
        assertEquals(listOf(21L, 46L), session.messages.filter { it.role == "user" }.map { it.serverId })
        assertEquals(46L, native.projectedRowId)
    }

    @Test fun hiddenQuestionDoesNotReappearAsARecoveredInputOrOnCommit() {
        val session = opened()
        session.applyLatestPage(page)
        val native = session.live!!.native!!
        val hidden = HistoryPage(listOf(SessionMessage("hidden", "", serverId = 21), tool(22)), false)
        session.applyLatestPage(hidden)
        session.reconcileLiveInput()
        assertNoAddedEcho(session.messages, native)
        assertTrue(session.messages.none { it.role == "user" })
        native.completion = NativeCompletion("completed", userRowId = 21L, assistantRowId = 46L)
        assertTrue(session.messages.commitInput(native).none { it.role == "user" })
        session.applyLatestPage(page)
        assertEquals(21L, session.messages.single { it.role == "user" }.serverId)
    }

    @Test fun version40CheckpointDecodesWithoutAnyNewFields() {
        val old = JSONObject().put("epoch", "epoch").put("seq", 4).put("admission", "active").put("maybeAccepted", true)
        val saved = NativeCheckpoint.decode(old)
        assertNull(saved.inputAfterRow)
        assertFalse(saved.inputQueued)
        val session = opened(saved)
        session.applyLatestPage(page)
        assertEquals(1, session.messages.count { it.role == "user" })
        val repeated = opened(saved)
        repeated.applyLatestPage(HistoryPage(listOf(record(21), tool(22), SessionMessage("assistant", "完成", serverId = 23)), false))
        assertEquals(2, repeated.messages.count { it.role == "user" })
    }

    @Test fun physicalToolsAndReplaysShareOneExpandedResultAndFullOutputHandle() {
        val session = opened()
        val turn = session.live!!
        val stored = HistoryPage(listOf(record(21), tool(22).copy(truncated = true), tool(23)), false)
        session.applyLatestPage(stored)
        turn.toolStarted("call-22", "read", "目标")
        turn.toolCompleted("call-22", "read", 1.2, true, "工具报告了一个错误")
        turn.toolStarted("call-23", "read", "目标二")
        val calls = turn.parts.filterIsInstance<Part.Tool>()
        val merged = session.messages.runningTools(turn.native, calls)
        assertEquals(2, merged.size)
        assertEquals("工具报告了一个错误", merged.getValue("call-22").result)
        assertEquals(22L, merged.getValue("call-22").serverMessageId)
        assertEquals(1200L, merged.getValue("call-22").durationMs)
        assertTrue(merged.getValue("call-22").failed)
        assertEquals("结果", merged.getValue("call-23").result)
        assertFalse(toolIsRunning(merged.getValue("call-23")))
        assertEquals(merged.values.toList(), session.messages.settleRunningTools(merged).drop(1).map { it.parts.single() })
        val changed = calls.first().copy(name = "write")
        assertTrue(session.messages.runningTools(turn.native, listOf(changed)).isEmpty())
        assertTrue(session.messages.runningTools(turn.native, listOf(calls.first(), calls.first())).isEmpty())
        val later = session.messages + mapHistory(listOf(record(24), tool(25).copy(toolCallId = "call-22")))
        assertTrue(later.runningTools(turn.native, calls).isEmpty())
    }

    @Test fun receiptCanArriveBeforeAnOlderPageHoldingTheQuestion() {
        val session = opened()
        session.applyLatestPage(HistoryPage((22L..71L).map { tool(it) }, true))
        val native = session.live!!.native!!
        native.completion = NativeCompletion("completed", userRowId = 21L, assistantRowId = 72L)
        val committed = session.messages.commitInput(native)
        assertEquals((21L..71L).toList(), committed.map { it.serverId })
    }

    @Test fun sameCaptionWithDifferentImagesIsNotAnEcho() {
        val file = ComposerAttachment("image-local", "photo.png", "image/png", 3)
        val receipt = NativeUploadReceipt(file.id, "/upload_123456.png", file.mime, "a".repeat(64))
        val saved = checkpoint.copy(attachments = listOf(file), uploads = NativeUploadState("conversation", listOf(receipt)))
        val input = local.copy(attachmentNames = listOf(file.name), attachmentIds = listOf(file.id))
        val session = opened(saved, input)
        fun imagePage(hash: String): HistoryPage {
            val path = "/home/test/native-inputs/$hash/upload_123456.png"
            val body = "$question\n\n[Image attached at: $path]\n[screenshot]"
            val rows = readHistoryRows(JSONArray().put(JSONObject().put("role", "user").put("id", 21).put("content", body)))
            return HistoryPage(rows + tool(22), false)
        }
        session.applyLatestPage(imagePage("b".repeat(64)))
        assertEquals(2, session.messages.count { it.role == "user" })
        session.applyLatestPage(imagePage("a".repeat(64)))
        val single = session.messages.single { it.role == "user" }
        assertEquals(21L, single.serverId)
        assertEquals(input.attachmentIds, single.attachmentIds)
    }

    private fun steer(text: String, after: Long? = null, admission: String = "active"): ChatMsg =
        ChatMsg("user", listOf(Part.Text(text), Part.Note(INTERJECT_LABEL)),
            localInterjectionOf = admission, interjectionAfterRow = after)

    private val steeredPage = HistoryPage(
        listOf(record(21), tool(22), record(23).copy(content = "继续", displayKind = "steer"), tool(24)), false,
    )

    @Test fun oneAcknowledgedSteerIsReplacedInPlaceAndAnotherIdenticalSteerIsNotLost() {
        val session = opened()
        session.messages = session.messages + steer("继续")
        repeat(2) { session.applyLatestPage(steeredPage) }
        assertEquals((21L..24L).toList(), session.messages.map { it.serverId })
        assertEquals(INTERJECT_LABEL, session.messages[2].interjectionLabel)
        session.messages = session.messages + steer("继续", after = 24)
        session.reconcileLiveInput()
        assertEquals(2, session.messages.count { it.plainText == "继续" })
        session.applyLatestPage(HistoryPage(steeredPage.messages + record(25).copy(content = "继续", displayKind = "steer"), false))
        assertEquals((21L..25L).toList(), session.messages.map { it.serverId })
    }

    @Test fun partialReorderedAndForeignSteersDoNotConsumeLocalCopies() {
        val session = opened()
        val echoes = listOf(steer("继续"), steer("慢一点"), steer("继续", admission = "other"))
        session.messages = session.messages + echoes
        session.applyLatestPage(steeredPage)
        assertEquals(echoes, session.messages.takeLast(3))
        val other = record(25).copy(content = "慢一点", displayKind = "steer")
        val backwards = listOf(record(21), tool(22), other.copy(serverId = 23), steeredPage.messages[2].copy(serverId = 25))
        session.applyLatestPage(HistoryPage(backwards, false))
        assertEquals(echoes, session.messages.takeLast(3))
        session.applyLatestPage(HistoryPage(steeredPage.messages + other, false))
        assertEquals(listOf(echoes.last()), session.messages.filter { it.localInterjectionOf != null })
    }

    private fun SessionState.replayCall(id: String) {
        val turn = live!!
        val stream = turn.native!!
        stream.apply(turn, "conversation", NativeEvent("message.start", "conversation", 5L, "epoch", "active", 4L, JSONObject()))
        stream.apply(turn, "conversation", NativeEvent("tool.start", "conversation", 6L, "epoch", "active", 4L,
            JSONObject().put("name", "read").put("tool_id", id)))
    }

    @Test fun queuedSnapshotCanBeSupersededByOneCurrentCallButNotAPreSubmitCallOrAmbiguousId() {
        fun queued(saved: NativeCheckpoint, history: HistoryPage): SessionState {
            val session = opened(saved)
            session.live!!.native!!.bind("active", null, queued = true)
            session.applyLatestPage(history)
            session.replayCall("call-22")
            return session
        }
        val current = queued(checkpoint, page)
        assertEquals(21L, current.messages.single { it.role == "user" }.serverId)
        val before = queued(checkpoint.copy(inputAfterRow = 22L), page)
        assertEquals(2, before.messages.count { it.role == "user" })
        val ambiguous = queued(checkpoint, HistoryPage(page.messages + tool(46).copy(toolCallId = "call-22"), false))
        assertEquals(2, ambiguous.messages.count { it.role == "user" })
    }

    @Test fun aRepeatedToolIdInACompletedTurnCannotClaimANewLocalOrObservedTurn() {
        val saved = NativeCheckpoint.decode(JSONObject().put("epoch", "epoch").put("seq", 4).put("admission", "active"))
        val previous = HistoryPage(listOf(record(21), tool(22), SessionMessage("assistant", "完成", serverId = 23)), false)
        val session = opened(saved)
        session.applyLatestPage(previous)
        session.replayCall("call-22")
        assertEquals(2, session.messages.count { it.role == "user" })
        assertNull(session.live!!.native!!.projectedRowId)
        val observed = opened(saved, input = null, history = mapHistory(previous.messages))
        observed.replayCall("call-22")
        val live = observed.live!!
        assertTrue(observed.messages.runningTools(live.native, live.parts.filterIsInstance<Part.Tool>()).isEmpty())
    }

    @Test fun aRowHiddenBeforeBeingIdentifiedStaysHiddenUntilTheServerShowsItAgain() {
        val session = opened()
        val stream = session.live!!.native!!
        session.applyLatestPage(HistoryPage(listOf(SessionMessage("hidden", "", serverId = 21)), false))
        assertSame(local, session.messages.last())
        stream.completion = NativeCompletion("completed", userRowId = 21)
        assertTrue(session.messages.commitInput(stream).none { it.role == "user" })
        session.reconcileLiveInput()
        assertTrue(session.messages.none { it.role == "user" })
        assertNoAddedEcho(session.messages, stream)
        assertTrue(session.messages.commitInput(stream).none { it.role == "user" })
        session.applyLatestPage(page)
        assertEquals(21L, session.messages.single { it.role == "user" }.serverId)
        assertNull(stream.hiddenInputRow)
    }

    @Test fun completionBeforeTheFirstHistoryPageKeepsEnoughEvidenceUntilCommit() {
        val session = opened()
        val stream = session.live!!.native!!
        stream.completion = NativeCompletion("completed")
        session.nativePending = null
        session.pendingText = ""
        session.applyLatestPage(page)
        assertEquals(21L, session.messages.single { it.role == "user" }.serverId)
        assertNoAddedEcho(session.messages, stream)
        assertEquals(21L, session.messages.commitInput(stream).single { it.role == "user" }.serverId)
    }

    @Test fun missingInputIsAUserRowWithAttachmentsBeforeItsOwnTools() {
        val input = local.copy(parts = emptyList(), attachmentNames = listOf("清单.xlsx"), attachmentIds = listOf("doc-1"))
        val stream = opened(input = input).live!!.native!!
        stream.completion = NativeCompletion("completed", userRowId = 21)
        val rows = mapHistory(listOf(tool(22), tool(23)))
        val projected = rows.timeline().withLiveInput(stream)
        assertSame(input, projected.first().message)
        assertNull(projected.first().historyIndex)
        assertEquals(listOf(null, 0, 1), projected.map { it.historyIndex })
        assertSame(projected, projected.withLiveInput(stream))
        assertEquals(listOf(input) + rows, (rows + input).timeline().withLiveInput(stream).map { it.message })
        assertEquals(listOf(21L, 22L, 23L), rows.commitInput(stream).map { it.serverId })
        assertEquals(2, rows.size)
    }

    @Test fun aSearchMatchCanSupplyTheQuestionButNeverRevealAHiddenMessage() {
        val stream = opened().live!!.native!!
        stream.completion = NativeCompletion("completed", userRowId = 21)
        val match = mapHistory(listOf(record(21))).single()
        val rows = listOf(local).timeline().withSearchMatch(match)
        assertSame(match, rows.withLiveInput(stream).single().message)
        stream.rememberHiddenRows(setOf(21L), emptyList())
        assertTrue(rows.withLiveInput(stream).isEmpty())
        assertTrue(emptyList<SubagentTimelineMessage>().withLiveInput(stream).isEmpty())
    }

    @Test fun aDetachedHistoryKeepsAcceptedInputAndSkipsAnUnsentDraft() {
        val stream = opened().live!!.native!!
        stream.completion = NativeCompletion("completed")
        val empty = emptyList<ChatMsg>()
        assertSame(local, empty.timeline().withLiveInput(stream).single().message)
        val committed = empty.commitInput(stream).single()
        assertEquals(question, committed.plainText)
        assertEquals("active", committed.nativeAdmissionId)
        assertNull(committed.localSubmissionId)
        val failed = opened(checkpoint.copy(admissionId = "", maybeAccepted = false)).live!!.native!!
        failed.completion = NativeCompletion("failed")
        assertTrue(empty.timeline().withLiveInput(failed).isEmpty())
        assertTrue(empty.commitInput(failed).isEmpty())
    }

    @Test fun matchingSteerStaysAfterItsQuestionWithoutClaimingAQueuedQuestion() {
        val stream = opened().live!!.native!!
        val steering = listOf(steer("继续"))
        val rows = steering.timeline()
        assertEquals(listOf(local) + steering, rows.withLiveInput(stream).map { it.message })
        val queued = opened(checkpoint.copy(inputQueued = true)).live!!.native!!
        assertEquals(steering + local, rows.withLiveInput(queued).map { it.message })
    }

    @Test fun filteredPagesCountTowardOffsetWithoutInventingAMessage() {
        val session = SessionState("filtered")
        val hidden = HistoryPage(listOf(SessionMessage("hidden", "", serverId = 3)), true)
        for (replace in listOf(false, true)) {
            session.applyLatestPage(hidden, replaceExisting = replace)
            assertTrue(session.messages.isEmpty())
            assertEquals(1, session.serverLoaded)
            assertFalse(session.noMore)
        }
    }

    @Test fun replayingOnlyTheFirstToolKeepsItAboveASteerAndMapsLiveIndexes() {
        val session = opened()
        session.applyLatestPage(steeredPage)
        session.replayCall("call-22")
        val live = session.live!!
        val calls = live.parts.filterIsInstance<Part.Tool>()
        val matched = session.messages.runningTools(live.native, calls)
        assertEquals(setOf("call-22"), matched.keys)
        val timeline = session.messages.mapIndexed { i, row -> SubagentTimelineMessage(row, i) }.showRunningTools(matched)
        assertEquals((21L..24L).toList(), timeline.map { it.message.serverId })
        assertEquals(listOf("call-22", "call-24"), timeline.flatMap { it.message.toolCallIds })
        assertEquals("继续", timeline[2].message.plainText)
        val original = calls + listOf(Part.Approval("id", "cmd", "说明", listOf("确认")),
            Part.Reasoning(1, "思考", 20, true), Part.Text("回答"))
        val projected = LivePartProjection(original, matched)
        assertEquals(original.drop(1), projected.parts)
        projected.parts.forEachIndexed { i, part -> assertSame(part, original[projected.sourceIndex(i)]) }
    }
}
