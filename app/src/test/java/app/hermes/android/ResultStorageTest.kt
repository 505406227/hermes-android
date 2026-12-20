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
