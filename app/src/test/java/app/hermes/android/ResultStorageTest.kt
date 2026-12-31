package app.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ResultStorageTest {
    private val source = ResultSource(ResultKind.Native, "bot", "sid", "admission", "chat")
    private val saved = JSONObject().put("final_assistant_row_id", 31)

    private fun receipt() =
        JSONObject()
            .put("admission_id", source.task)
            .put("ref", JSONObject().put("session_id", source.owner))
            .put("status", "terminal")
            .put("outcome", "completed")
            .put("result", JSONObject().put("final_response", "answer").put("persisted_turn", saved))

    @Test fun interruptedAdmissionSurvivesReopenAndDoesNotBecomeACompletionNotification() {
        val owner = ResultReminderOwner("storage", "https://example.invalid/", "one")
        val stream = NativeTurnStream(NativeCheckpoint(admissionId = source.task))
        val turn = LiveTurn()
        val wire = receipt().put("outcome", "interrupted")
        wire.getJSONObject("result").getJSONObject("persisted_turn").put("user_row_id", 30L)
        val completion = stream.completeFromReceipt(turn, source.owner, wire)
        val item =
            requireNotNull(
                source.finish(
                    completion.status,
                    turn.streamedText,
                    "private diagnostic",
                    completion.assistantRowId,
                    at = 20L,
                    userRow = completion.userRowId,
                ),
            )
        val cold = TaskResult.decode(item.json())
        assertEquals(item, cold)
        assertTrue(cold.interrupted)
        assertFalse(cold.failed)
        assertEquals("任务已中断", cold.displayLabel)
        assertEquals("answer", cold.body)
        assertEquals(31L, cold.discussionRow)
        assertEquals(30L, cold.interruptedUserRow)
        assertEquals("", requireNotNull(source.finish("interrupted", "private diagnostic", "private diagnostic")).body)
        assertNull(cold.noticeFor(owner))
        assertFalse(cold.hasLocalRelaySource)
        val inputOnly = requireNotNull(source.finish("interrupted", "", "", at = 10L, userRow = 30L))
        assertNull(inputOnly.rowId)
        assertEquals(30L, TaskResult.decode(inputOnly.json()).discussionRow)
        val seen = inputOnly.copy(unread = false)
        val merged = seen.mergeReceipt(cold)
        assertEquals(10L, merged.occurred)
        assertFalse(merged.unread)
        assertEquals(31L, merged.discussionRow)
        assertEquals("answer", merged.body)
        assertEquals(merged, merged.mergeReceipt(cold))
        assertSame(merged, merged.mergeReceipt(cold.copy(source = source.copy(storedId = "other"))))
        assertSame(merged, merged.mergeReceipt(cold.copy(interruptedUserRow = 7L)))
        assertSame(merged, merged.mergeReceipt(requireNotNull(source.finish("completed", "done", ""))))
        assertNull(source.finish("cancelled", "stopped", ""))
        assertNull(source.finish("unknown", "interrupted", ""))
        assertNull(source.copy(task = "").finish("interrupted", "", ""))
        assertNull(source.copy(kind = ResultKind.Group).finish("interrupted", "", ""))
        assertTrue(requireNotNull(source.finish("completed", "", "")).noticeFor(owner) != null)
    }

    @Test fun interruptedStorageRecoveryRejectsEchoedErrorsFractionalRowsAndInconsistentBodies() {
        val stream = NativeTurnStream(NativeCheckpoint(admissionId = source.task))
        val wire = receipt().put("outcome", "interrupted")
        val result = wire.getJSONObject("result")
        result.put("error", "private diagnostic")
        result.put("final_response", "  private diagnostic ")
        result.put("failure_reason", "disk_full")
        val rows = result.getJSONObject("persisted_turn")
        rows.remove("final_assistant_row_id")
        rows.put("user_row_id", 41.75)
        val partial = LiveTurn().apply { appendText("received") }
        val end = stream.completeFromReceipt(partial, source.owner, wire)
        assertEquals("received", partial.streamedText)
        assertEquals(ReplyStorageIssue.DiskFull, end.storageIssue)
        assertNull(end.userRowId)
        val empty = LiveTurn()
        stream.completeFromReceipt(empty, source.owner, wire)
        assertTrue(empty.streamedText.isEmpty())
        val blank = requireNotNull(source.finish(end.status, "", "", storageIssue = end.storageIssue))
        val warned = blank.copy(body = partial.streamedText)
        rows.put("final_assistant_row_id", 42L)
        result.remove("failure_reason")
        assertEquals("", requireNotNull(blank.verifiedStorageReceipt(wire)).body)
        result.put("final_response", "different")
        val saved = requireNotNull(blank.verifiedStorageReceipt(wire))
        assertSame(warned, warned.mergeReceipt(saved))
        assertNull(warned.verifiedStorageReceipt(wire))
        val recovered = blank.mergeReceipt(saved)
        assertEquals("different", recovered.body)
        assertEquals(recovered, ResultReadingTarget(blank, 1L).display(recovered))
        assertNull(ResultReadingTarget(warned, 1L).display(recovered))
    }

    @Test fun interruptedPartialTextNeedsMatchingSavedTextEvenWhenTheGatewayReturnsARow() {
        val wire = receipt().put("outcome", "interrupted")
        val result = wire.getJSONObject("result")
        result.put("error", "private error")
        result.put("failure_reason", "private reason")
        val stream = NativeTurnStream(NativeCheckpoint(admissionId = source.task))
        for (echo in listOf("  private error ", " private reason  ", "")) {
            result.put("final_response", echo)
            val live = LiveTurn().apply { appendText("received") }
            stream.completeFromReceipt(live, source.owner, wire)
            assertEquals("received", live.streamedText)
            val replay = LiveTurn()
            val end = stream.completeFromReceipt(replay, source.owner, wire)
            assertTrue(replay.streamedText.isBlank())
            val duplicate = requireNotNull(source.finish(end.status, replay.streamedText, end.error, end.assistantRowId))
            for (issue in listOf(ReplyStorageIssue.Unsaved, ReplyStorageIssue.DiskFull)) {
                val held = requireNotNull(source.finish(end.status, live.streamedText, "", storageIssue = issue))
                assertNull(held.verifiedStorageReceipt(wire))
                assertSame(held, held.mergeReceipt(duplicate))
                assertEquals(held, TaskResult.decode(held.json()))
            }
        }
        result.put("final_response", " received ")
        val held = requireNotNull(source.finish("interrupted", "received", "", storageIssue = ReplyStorageIssue.Unsaved))
        val saved = held.mergeReceipt(requireNotNull(held.verifiedStorageReceipt(wire)))
        assertEquals("received", saved.body)
        assertEquals(31L, saved.discussionRow)
        assertNull(saved.storageIssue)
    }

    @Test fun aSecondDiagnosticCannotReplacePartialTextEvenWhenStorageFails() {
        val wire = receipt().put("outcome", "interrupted")
        val result = wire.getJSONObject("result")
        result.remove("persisted_turn")
        result.put("error", "private error")
        result.put("failure_reason", "disk_full")
        result.put("final_response", " disk_full ")
        val stream = NativeTurnStream(NativeCheckpoint(admissionId = source.task))
        val live = LiveTurn().apply { appendText("received") }
        val completion = stream.completeFromReceipt(live, source.owner, wire)
        assertEquals(ReplyStorageIssue.DiskFull, completion.storageIssue)
        assertEquals("received", live.streamedText)
        val passive = LiveTurn()
        stream.completeFromReceipt(passive, source.owner, wire)
        assertTrue(passive.streamedText.isBlank())
    }

    @Test fun providerInterruptionKeepsItsPublicNoticeAndEarlierPartialText() {
        val wire = receipt().put("outcome", "interrupted")
        val result = wire.getJSONObject("result")
        val raw = "Operation interrupted: waiting for the provider to recover (private)"
        result.put("error", raw)
        val stream = NativeTurnStream(NativeCheckpoint(admissionId = source.task))
        for (message in listOf(raw, PROVIDER_WAIT_INTERRUPTED)) {
            result.put("final_response", message)
            val turn = LiveTurn()
            val end = stream.completeFromReceipt(turn, source.owner, wire)
            assertEquals(PROVIDER_WAIT_INTERRUPTED, end.error)
            assertEquals(PROVIDER_WAIT_INTERRUPTED, requireNotNull(source.finish(end.status, turn.streamedText, end.error)).body)
            val partial = LiveTurn().apply { appendText("received") }
            stream.completeFromReceipt(partial, source.owner, wire)
            assertEquals("received", partial.streamedText)
        }
    }

    @Test fun providerWaitSurvivesMissingBodyAndAnUnrelatedDiagnostic() {
        val detail = "Operation interrupted: waiting for the provider to recover (private)"
        val stream = NativeTurnStream(NativeCheckpoint(admissionId = source.task))
        val wire = receipt().put("outcome", "interrupted")
        val result = wire.getJSONObject("result")
        val fixed = "Your request was not processed. Send it again if you still want me to carry it out."
        for ((error, reason) in listOf("private diagnosis" to detail, detail to "private reason", PROVIDER_WAIT_INTERRUPTED to detail)) {
            result.put("error", error).put("failure_reason", reason)
            for (text in listOf("", "   ", error, reason, fixed)) {
                result.put("final_response", text)
                val live = LiveTurn()
                val end = stream.completeFromReceipt(live, source.owner, wire)
                assertEquals(detail, end.providerInterruption)
                assertEquals(PROVIDER_WAIT_INTERRUPTED, end.error)
                assertEquals(PROVIDER_WAIT_INTERRUPTED, live.streamedText)
                val partial = LiveTurn().apply { appendText("received") }
                stream.completeFromReceipt(partial, source.owner, wire)
                assertEquals("received", partial.streamedText)
            }
        }
        for (error in listOf(detail, PROVIDER_WAIT_INTERRUPTED)) {
            val item = requireNotNull(source.finish("interrupted", "  ", error))
            assertEquals(PROVIDER_WAIT_INTERRUPTED, TaskResult.decode(item.json()).body)
            assertFalse("private" in item.json())
            assertEquals("received", requireNotNull(source.finish("interrupted", "received", error)).body)
        }
        result.put("final_response", "received")
        val partial = LiveTurn()
        stream.completeFromReceipt(partial, source.owner, wire)
        assertEquals("received", partial.streamedText)
        result.put("response_reused", true).put("final_response", "")
        val spaces = LiveTurn().apply { appendText(" ") }
        stream.completeFromReceipt(spaces, source.owner, wire)
        assertEquals(PROVIDER_WAIT_INTERRUPTED, spaces.streamedText)
        wire.put("error", detail)
        assertTrue(runCatching { stream.completeFromReceipt(LiveTurn(), source.owner, wire) }.exceptionOrNull() is NativeTurnUnconfirmed)
    }

    @Test fun providerWaitPlaceholderCanBeFilledOnlyWithTheSameInterruptedReceipt() {
        val wire = receipt().put("outcome", "interrupted")
        val result = wire.getJSONObject("result")
        val detail = "Operation interrupted: waiting for the provider to recover (private)"
        result.put("error", detail).put("failure_reason", "disk_full").remove("final_response")
        result.remove("persisted_turn")
        val turn = LiveTurn()
        val end = NativeTurnStream(NativeCheckpoint(admissionId = source.task)).completeFromReceipt(turn, source.owner, wire)
        assertEquals(ReplyStorageIssue.DiskFull, end.storageIssue)
        val item = requireNotNull(source.finish(end.status, turn.streamedText, end.error, storageIssue = end.storageIssue))
        assertEquals(PROVIDER_WAIT_INTERRUPTED, item.body)
        assertFalse("复制" in item.copy(storageIssue = ReplyStorageIssue.Unsaved).displayLabel)
        val later = receipt().put("outcome", "interrupted")
        assertNull(item.verifiedStorageReceipt(JSONObject(later.toString()).put("admission_id", "different")))
        val saved = requireNotNull(item.verifiedStorageReceipt(later))
        val merged = item.mergeReceipt(saved)
        assertEquals("answer", merged.body)
        assertNull(merged.storageIssue)
        assertEquals(merged, ResultReadingTarget(item, 2L).display(merged))
        assertSame(merged, merged.mergeReceipt(item))
        assertNull(item.copy(body = "quoted $PROVIDER_WAIT_INTERRUPTED").verifiedStorageReceipt(later))
        assertNull(item.copy(body = "任务中断，部分操作可能已完成").verifiedStorageReceipt(later))
        val completed = requireNotNull(source.finish("completed", PROVIDER_WAIT_INTERRUPTED, "", storageIssue = ReplyStorageIssue.Unsaved))
        assertTrue("复制" in completed.displayLabel)
        assertNull(completed.verifiedStorageReceipt(receipt()))
    }

    @Test fun restoredInterruptionNeverNavigatesToACoercedRow() {
        val held = requireNotNull(source.finish("interrupted", "received", "", userRow = 30L))
        val json = JSONObject(held.json())
        for (invalid in listOf(31.75, "31", false, 0L, -1L)) {
            json.put("row", invalid)
            val restored = TaskResult.decode(json.toString())
            assertFalse(restored.failed)
            assertTrue(restored.interrupted)
            assertEquals(30L, restored.discussionRow)
            json.put("interruptedUserRow", invalid)
            assertNull(TaskResult.decode(json.toString()).discussionRow)
            json.put("interruptedUserRow", 30L)
        }
    }

    @Test fun interruptedMetadataIsStrictlyTypedAndExclusiveToInterruptedNativeTurns() {
        val held = requireNotNull(source.finish("interrupted", "received", "", userRow = 30L))
        val json = JSONObject(held.json()).put("failed", true)
        assertFalse(TaskResult.decode(json.toString()).failed)
        json.put("interrupted", "true").put("failed", "true")
        val untyped = TaskResult.decode(json.toString())
        assertFalse(untyped.interrupted)
        assertFalse(untyped.failed)
        assertNull(untyped.interruptedUserRow)
        val nonNative = JSONObject(held.copy(source = source.copy(kind = ResultKind.Group)).json())
        val restored = TaskResult.decode(nonNative.toString())
        assertFalse(restored.interrupted)
        assertNull(restored.interruptedUserRow)
    }

    @Test fun interruptionDoesNotEraseAStorageWarningOrChangeOlderResultFormats() {
        val warned = requireNotNull(source.finish("interrupted", "answer", "", storageIssue = ReplyStorageIssue.Unsaved))
        assertTrue(warned.displayLabel.contains("任务已中断"))
        assertTrue(warned.displayLabel.contains("未保存"))
        assertNull(warned.verifiedStorageReceipt(receipt()))
        val foreign = receipt().put("outcome", "interrupted").put("bot_profile", "other")
        assertNull(warned.verifiedStorageReceipt(foreign))
        val mismatched = receipt().put("outcome", "interrupted")
        mismatched.getJSONObject("ref").put("admission_id", "different")
        assertNull(warned.verifiedStorageReceipt(mismatched))
        val proof = receipt().put("outcome", "interrupted")
        proof.getJSONObject("result").getJSONObject("persisted_turn").put("user_row_id", 30L)
        assertNull(warned.copy(interruptedUserRow = 25L).verifiedStorageReceipt(proof))
        val saved = requireNotNull(warned.verifiedStorageReceipt(proof))
        val checked = warned.mergeReceipt(saved)
        assertTrue(checked.interrupted)
        assertNull(checked.storageIssue)
        assertEquals("任务已中断", checked.displayLabel)
        assertEquals(checked, ResultReadingTarget(warned, 3L).display(checked))
        for (outcome in listOf("completed", "failed")) {
            val earlier = requireNotNull(source.finish(outcome, "interrupted", ""))
            val raw = JSONObject(earlier.json())
            raw.remove("interrupted")
            raw.remove("interruptedUserRow")
            val restored = TaskResult.decode(raw.toString())
            assertEquals(earlier, restored)
            assertFalse(restored.interrupted)
            assertEquals(outcome == "failed", restored.failed)
        }
    }

    @Test fun interruptedTaskCanBeFoundByTurnAndOpenedInTheOriginalConversation() {
        val server = "https://example.invalid"
        val item = requireNotNull(source.finish("interrupted", "partial", "", at = 10L))
        val second = requireNotNull(source.copy(task = "other").finish("completed", "done", "", at = 20L))
        val feed = buildActivityFeed(emptyList(), emptyList(), listOf(item, second, item))
        assertEquals(listOf(item), feed.needsReview)
        assertEquals(listOf(second), feed.recentCompleted)
        val run = requireNotNull(item.nativeTaskRun(0))
        val slice =
            CommandCenterServerSlice(
                server,
                "Server",
                setOf("bot"),
                runs = listOf(run, run, requireNotNull(second.nativeTaskRun(0))),
            )
        val snapshot = CommandCenterAggregator.aggregate(listOf(slice))
        val held = CommandCenterAggregator.filterItems(snapshot, CommandCenterFilter.FAILURES).single()
        assertEquals(CommandCenterCategory.INTERRUPTED, held.category)
        assertEquals(CommandCenterStage.INTERRUPTED, held.stage)
        assertEquals(1, snapshot.counts.interruptedRuns)
        assertEquals(0, snapshot.counts.failedRuns)
        assertEquals(1, snapshot.counts.totalIssues)
        assertEquals(source.task, held.source.runId)
        assertEquals(item, held.source.result)
        assertEquals(
            second,
            CommandCenterAggregator
                .filterItems(snapshot, CommandCenterFilter.COMPLETED)
                .single()
                .source.result,
        )
        assertFalse(held.isActive)
        assertFalse(held.canStop)
        assertTrue(held.canContinue && held.canMarkRead && held.canJumpToSource)
        assertEquals(
            CommandCenterActionRoute.OpenPrimarySession("bot", "sid"),
            resolveCommandCenterActionTarget(CommandCenterAction.ContinueTask(held), server, "other"),
        )
        val row =
            SessionSidebarItem(
                "key",
                "title",
                null,
                false,
                1L,
                {},
                sessionIds = setOf(profileSessionKey("bot", "sid")),
                profileName = "bot",
            )
        val summary = privateMessageSummary(row, null, listOf(item), emptyList())
        assertEquals("任务已中断", summary.preview)
        assertEquals(MessageStatus.Idle, summary.status)
        assertEquals("done", privateMessageSummary(row, null, listOf(item, second), emptyList()).preview)
    }

    @Test fun everyStorageWarningSurvivesColdOpenAndNeverBecomesPartOfTheCopiedAnswer() {
        for (issue in ReplyStorageIssue.entries) {
            val row = 31L.takeIf { issue == ReplyStorageIssue.Settlement }
            val item =
                requireNotNull(
                    source.finish("completed", "answer", "sensitive error", row, 10, issue),
                )
            val cold = TaskResult.decode(item.copy(unread = false).json())
            assertEquals(issue, cold.storageIssue)
            assertTrue(cold.displayLabel.contains(if (row == null) "未保存" else "已保存"))
            assertEquals("answer", cold.body)
            assertEquals(
                cold,
                cold.mergeReceipt(requireNotNull(source.finish("completed", "", ""))),
            )
            val reconciled =
                cold.mergeReceipt(
                    requireNotNull(cold.verifiedStorageReceipt(receipt())),
                )
            assertNull(reconciled.storageIssue)
            assertEquals(31L, reconciled.rowId)
            assertFalse(reconciled.unread)
            assertEquals(10L, reconciled.occurred)
            assertEquals("answer", reconciled.body)
        }
    }

    @Test fun wrongTaskOrAmbiguousHistoryDoesNotEraseUnconfirmedState() {
        val item =
            requireNotNull(
                source.finish("completed", "answer", "", storageIssue = ReplyStorageIssue.Unsaved),
            )
        val sid = profileSessionKey("bot", "sid")
        val row =
            ChatMsg("assistant", listOf(Part.Text("answer")), 31, nativeAdmissionId = source.task)
        assertNull(item.verifiedStorageReceipt(receipt().put("admission_id", "other")))
        assertNull(item.verifiedStorageReceipt(receipt().put("status", "running")))
        assertNull(
            item.verifiedStorageReceipt(
                receipt().put("ref", JSONObject().put("session_id", "other")),
            ),
        )
        assertNull(
            item.verifiedStorageReceipt(
                receipt().apply {
                    getJSONObject("result").remove("persisted_turn")
                },
            ),
        )
        assertSame(item, item.reconcileSavedReply(profileSessionKey("other", "sid"), listOf(row)))
        assertSame(
            item,
            item.reconcileSavedReply(sid, listOf(row.copy(nativeAdmissionId = "other"))),
        )
        assertSame(item, item.reconcileSavedReply(sid, listOf(row, row.copy(serverId = 32))))
        assertNull(item.reconcileSavedReply(sid, listOf(row)).storageIssue)
        val local =
            row.copy(
                serverId = null,
                parts =
                    row.parts + Part.Note(ReplyStorageIssue.Unsaved.notice),
            )
        val updated = mergeHistoryPages(listOf(row), listOf(local)).messages
        assertEquals("answer", updated.single().plainText)
        assertTrue(updated.single().parts.none { it is Part.Note })
        val settlement = item.copy(rowId = 31L, storageIssue = ReplyStorageIssue.Settlement)
        assertSame(settlement, settlement.reconcileSavedReply(sid, listOf(row)))
    }

    @Test fun nativeFailureSurfacesAreTypedAndAdvisoryOnBothEventsAndReceipts() {
        val detail =
            JSONObject()
                .put(
                    "layer",
                    "billing",
                ).put("code", "usage_window")
                .put("retryable", true)
                .put("resets_at", 3600)
                .put("billing_url", "untrusted")
                .put("provider", "private")
        val payload =
            JSONObject()
                .put(
                    "status",
                    "failed",
                ).put("error", "404")
                .put("error_surface", detail)
        val notice = requireNotNull(payload.failureSurfaceNotice(1000L, ZoneOffset.UTC))
        assertTrue(notice.contains("01:00"))
        assertFalse(notice.contains("private") || notice.contains("untrusted"))
        val turn = LiveTurn()
        val stream =
            NativeTurnStream(NativeCheckpoint("epoch", 4L, source.task)).also {
                it.bind(source.task, 7L)
            }
        val end =
            stream.apply(
                turn,
                source.owner,
                NativeEvent("message.complete", source.owner, 5L, "epoch", source.task, 7, payload),
            )
        assertTrue(requireNotNull(end).error.contains("用量"))
        val result = receipt().put("outcome", "failed").put("result", payload)
        assertTrue(
            stream.completeFromReceipt(LiveTurn(), source.owner, result).error.contains("用量"),
        )
        detail.put("retryable", "true")
        assertNull(payload.failureSurfaceNotice())
        assertEquals("请换一个模型", stream.completeFromReceipt(LiveTurn(), source.owner, result).error)
        detail.put("retryable", false).put("layer", "disk").put("code", "disk_full")
        assertEquals(ReplyStorageIssue.DiskFull, payload.replyStorageIssue(null))
        assertEquals(ReplyStorageIssue.Settlement, payload.replyStorageIssue(31))
    }
}
