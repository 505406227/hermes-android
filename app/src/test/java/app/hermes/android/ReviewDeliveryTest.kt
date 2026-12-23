package app.hermes.android

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReviewDeliveryTest {
    @Before fun setMain() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun resetMain() = Dispatchers.resetMain()

    private val plan = newIndependentReview(ReviewDraft("材料", "a", "b"), listOf("a", "b"))

    @Test
    fun reviewUsesTwoEmptyPrivateSlotsAndDoesNotChangeTheOriginalDraft() {
        val state = ChatState()
        val source = state.current
        assertTrue(source.appendToDraft("只留在原对话"))
        val (left, right) = plan.lanes.map { state.reserveReview(it.copy(awaitingReceipt = true)) }
        assertNotSame(source, left)
        assertNotSame(left, right)
        assertSame(source, state.current)
        assertEquals("a", left.botProfile)
        assertEquals("b", right.botProfile)
        assertEquals("", left.input)
        assertEquals("", right.input)
        assertTrue(left.draftAttachments.isEmpty() && right.draftAttachments.isEmpty())
        assertTrue(left.messages.isEmpty() && right.messages.isEmpty())
        state.releaseUnusedReview(left)
        assertFalse(state.sessions.containsKey(left.key))
        assertEquals("只留在原对话", source.input)
        assertSame(source, state.current)
    }

    @Test
    fun partialFailureAndColdStartDoNotReplayEitherQuestion() {
        val disk = plan.lanes.associateBy { it.profile }.toMutableMap()

        fun save(
            before: ReviewLane,
            after: ReviewLane,
        ) {
            assertEquals(before, disk[before.profile])
            disk[before.profile] = after
        }
        val a = ReviewDelivery(plan.lanes[0], { true }, { true }, ::save)
        val b = ReviewDelivery(plan.lanes[1], { true }, { true }, ::save)
        assertTrue(a.arm())
        assertTrue(b.arm())
        assertFalse(a.arm())
        a.attach("a", "a-session")
        b.attach("b", "b-session")
        assertTrue(a.acknowledge(Result.success(Unit)))
        assertFalse(b.acknowledge(Result.failure(ApiException("interrupted", maybeAccepted = true))))
        assertTrue(a.lane.submitted)
        assertFalse(b.lane.submitted)
        assertTrue(b.lane.awaitingReceipt)
        val raw = JSONArray().put(plan.copy(lanes = listOf(a.lane, b.lane)).saved()).toString()
        val reopened = readIndependentReviews(raw).single()
        assertEquals(listOf(a.lane, b.lane), reopened.lanes)
        for (lane in reopened.lanes) {
            assertFalse(ReviewDelivery(lane, { true }, { true }, ::save).arm())
        }
    }

    @Test
    fun attachmentsAndAdmissionAreBoundToTheOriginalProfileAndSession() {
        var authorized = true
        var route = true
        val handler = ReviewDelivery(plan.lanes.first(), { authorized && it != "other" }, { route }) { _, _ -> }
        assertTrue(handler.arm())
        assertTrue(runCatching { handler.attach("b", "same") }.isFailure)
        assertTrue(runCatching { handler.attach("a", "other") }.isFailure)
        handler.attach("a", "same")
        assertTrue(runCatching { handler.attach("a", "replacement") }.isFailure)
        route = false
        assertFalse(handler.canSend())
        authorized = false
        assertFalse(handler.acknowledge(Result.success(Unit)))
        assertFalse(handler.lane.submitted)
        assertTrue(handler.lane.awaitingReceipt)
    }

    @Test
    fun noSubmissionCanBeManuallyStartedAgainWhileUnconfirmedSubmissionCannot() {
        val delivery = ReviewDelivery(plan.lanes.first(), { true }, { true }) { _, _ -> }
        assertTrue(delivery.arm())
        delivery.notStarted()
        assertTrue(delivery.arm())
        delivery.attach("a", "session")
        delivery.notStarted()
        assertFalse(delivery.arm())
        assertFalse(runCatching { newIndependentReview(ReviewDraft("text", "a", "a"), listOf("a", "b")) }.isSuccess)
    }

    @Test
    fun collaborationEntrypointsRequireEditablePrivateConversation() {
        var reviewed = false
        var delegated = false

        fun actions(
            editable: Boolean,
            group: Boolean,
        ) = buildConversationActions(
            transcriptAvailable = false,
            editable = editable,
            hasBranches = false,
            canInviteGroup = false,
            canViewGroup = group,
            onTranscriptTool = {},
            onOpenBranches = {},
            onInviteGroup = {},
            onViewGroup = {},
            onReview = { reviewed = true },
            onDelegate = { delegated = true },
        )
        val ids = setOf(ConversationActionId.IndependentReview, ConversationActionId.Delegate)
        assertTrue(actions(false, false).none { it.id in ids })
        assertTrue(actions(true, true).none { it.id in ids })
        val privateActions = actions(true, false)
        assertEquals(ids, privateActions.map { it.id }.toSet())
        assertFalse(reviewed || delegated)
        privateActions.forEach { it.onClick() }
        assertTrue(reviewed && delegated)
    }
}
