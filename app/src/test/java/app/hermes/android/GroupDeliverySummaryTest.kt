package app.hermes.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupDeliverySummaryTest {
    private val room = HostedGroupRoom("rose", "room", "Project", listOf(HostedGroupMember("rose")), true, 10L)

    private fun summary(
        delivery: GroupMessageDelivery,
        history: HostedGroupHistory = HostedGroupHistory(),
    ) = groupMessageSummary(room, history, emptyList(), pendingDelivery = delivery)

    @Test
    fun aFrameWrittenWithoutAnAcknowledgementIsNeitherASendFailureNorAnUnsentDraft() {
        val attempt = GroupSendAttempt()
        val before = summary(attempt.delivery)
        attempt.written()
        val after = summary(attempt.delivery)
        assertEquals(GroupMessageDelivery.Unconfirmed, attempt.delivery)
        assertNotEquals(MessageStatus.Failed, after.status)
        assertNotEquals(MessageStatus.Waiting, after.status)
        assertNotEquals(before.status, after.status)
        assertFalse(after.preview.contains("未发"))
        assertTrue(after.preview.contains("确认") || after.preview.contains("核对") || after.preview.contains("送达情况"))
        assertEquals(0, after.unread)
    }

    @Test
    fun reopeningDistinguishesAnUnsentDraftFromAFrameAwaitingItsReceipt() {
        val draft = HostedGroupIntent.prepare(room.id, "local draft", emptyList())
        val payload = JSONObject().put("thread_id", draft.threadId).put("text", draft.text)
        val staged = draft.copy(payload = payload.toString())
        val restored = HostedGroupIntent.read(JSONObject(draft.saved()))
        val uncertain = HostedGroupIntent.read(JSONObject(staged.saved()))
        assertEquals(GroupMessageDelivery.NotSent, restored.delivery)
        assertEquals(GroupMessageDelivery.Unconfirmed, uncertain.delivery)
        val local = summary(restored.delivery)
        assertNotEquals(MessageStatus.Failed, local.status)
        assertTrue(local.preview.contains("未发"))
        assertNotEquals(local.status, summary(uncertain.delivery).status)
        assertEquals(restored.id, uncertain.id)
        assertEquals("local draft", restored.text)
    }

    @Test
    fun approvalWinsEvenWhenAGroupFrameOrItsReplyIsMissingAndReadingOnlyClearsTheCount() {
        val approval = HostedGroupAction("approval", "rose", "task", 2, "request", null)
        val history = HostedGroupHistory(actions = listOf(approval, approval), working = true)
        for (delivery in GroupMessageDelivery.entries) {
            val pending = summary(delivery, history)
            assertEquals(MessageStatus.Waiting, pending.status)
            assertEquals(1, pending.unread)
            val seen = groupMessageSummary(room, history, emptyList(), delivery) { true }
            assertEquals(MessageStatus.Waiting, seen.status)
            assertEquals(0, seen.unread)
        }
    }

    @Test
    fun acknowledgedDeliveryLeavesTheSummaryFreeToShowOngoingWorkOrIdle() {
        val attempt =
            GroupSendAttempt().apply {
                written()
                confirmed()
            }
        assertEquals(MessageStatus.Idle, summary(attempt.delivery).status)
        val active = summary(attempt.delivery, HostedGroupHistory(working = true))
        assertEquals(MessageStatus.Working, active.status)
        assertEquals(0, active.unread)
    }

    @Test
    fun aConfirmedFailureFromGroupDiscoverySurvivesItsMemberSpecificLabelAndAnEmptyBody() {
        val event =
            JSONObject()
                .put("room_id", room.id)
                .put("seq", 1L)
                .put("event_id", "a")
                .put("created_at", 2.5)
                .put("kind", "turn.failed")
                .put("actor", JSONObject().put("kind", "gateway"))
                .put("payload", JSONObject().put("member_id", "rose"))
        val receipt =
            JSONObject()
                .put("events", JSONArray().put(event))
                .put("cursor", 1L)
                .put("latest_seq", 1L)
                .put("has_more", false)
                .relayGroupPage(room, after = 0L, since = 0L)
                .results
                .single()
        assertTrue(receipt.failed)
        assertTrue(receipt.body.isEmpty())
        val history = HostedGroupHistory()
        val notices = listOf(receipt)
        val active = groupMessageSummary(room, history, notices)
        assertEquals(1, active.unread)
        assertEquals(MessageStatus.Failed, active.status)
        assertTrue(active.preview.isNotBlank())
        assertEquals(MessageStatus.Waiting, groupMessageSummary(room.copy(needsAction = true), history, notices).status)
        assertEquals(MessageStatus.Idle, groupMessageSummary(room.copy(updatedAt = 3000L), history, notices).status)
        assertEquals(MessageStatus.Idle, groupMessageSummary(room.copy(id = "other"), history, notices).status)
    }
}
