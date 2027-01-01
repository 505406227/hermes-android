package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupApprovalAndForkHostTest {
    private fun fork(
        label: String,
        current: () -> Boolean = { true },
        start: () -> Unit = {},
    ): QuestionFork =
        QuestionFork(
            message = ChatMsg(role = "user", parts = listOf(Part.Text(label))),
            draft = null,
            current = current,
            start = start,
        )

    private fun seatApproval(
        profile: String = "bot-a",
        memberId: String = "member-a",
        allowed: () -> Boolean,
    ): GroupSeatApproval =
        GroupSeatApproval(
            member = HostedGroupMember(profile = profile, id = memberId),
            owner =
                TaskOwner(
                    server = "https://example.invalid",
                    account = "acct-1",
                    login = 1,
                    authentication = 1L,
                    profile = profile,
                    grant = 1L,
                    profileEpoch = 1L to 1L,
                ),
            allowed = allowed,
        )

    @Test
    fun staleQuestionForkDismissDoesNotCloseNewerReview() {
        val state = QuestionForkState()
        val first = fork("first")
        val second = fork("second")

        state.open(first)
        state.open(second)
        state.dismiss(first)

        assertSame(second, state.pending)

        state.dismiss(second)
        assertNull(state.pending)
    }

    @Test
    fun staleQuestionForkConfirmDoesNotStartOrCloseNewerReview() {
        val state = QuestionForkState()
        var firstChecked = false
        var firstStarted = 0
        val first =
            fork(
                label = "first",
                current = {
                    firstChecked = true
                    true
                },
                start = { firstStarted++ },
            )
        val second = fork("second")

        state.open(first)
        state.open(second)

        assertFalse(state.confirm(first))
        assertFalse(firstChecked)
        assertEquals(0, firstStarted)
        assertSame(second, state.pending)
    }

    @Test
    fun validQuestionForkConfirmStartsOnceClearsPendingAndIgnoresDoubleConfirm() {
        val state = QuestionForkState()
        var starts = 0
        var checks = 0
        val review =
            fork(
                label = "second",
                current = {
                    checks++
                    true
                },
                start = {
                    assertNull(state.pending)
                    starts++
                },
            )

        state.open(review)

        assertTrue(state.confirm(review))
        assertEquals(1, checks)
        assertEquals(1, starts)
        assertNull(state.pending)

        assertFalse(state.confirm(review))
        assertEquals(1, checks)
        assertEquals(1, starts)
        assertNull(state.pending)
    }

    @Test
    fun invalidQuestionForkConfirmClearsPendingWithoutStarting() {
        val state = QuestionForkState()
        var starts = 0
        val review = fork(label = "stale", current = { false }, start = { starts++ })

        state.open(review)

        assertFalse(state.confirm(review))
        assertEquals(0, starts)
        assertNull(state.pending)
    }

    @Test
    fun reentrantOpenDuringQuestionForkStartIsPreserved() {
        val state = QuestionForkState()
        val third = fork("third")
        var secondStarts = 0
        val second =
            fork(
                label = "second",
                current = { true },
                start = {
                    secondStarts++
                    assertNull(state.pending)
                    state.open(third)
                },
            )

        state.open(second)

        assertTrue(state.confirm(second))
        assertEquals(1, secondStarts)
        assertSame(third, state.pending)
    }

    @Test
    fun groupMemberApprovalDismissIgnoresStaleAndClearIfInvalidatedEmitsExactHint() {
        var allowed = true
        val approval = seatApproval(allowed = { allowed })
        val other = seatApproval(profile = "bot-b", memberId = "member-b", allowed = { true })
        val state = GroupMemberApprovalState(approval)
        val hints = mutableListOf<String>()

        assertEquals("member-a", state.memberId)
        assertTrue(state.isActive())

        state.dismiss(other)
        assertSame(approval, state.current)

        state.clearIfInvalidated { hints += it }
        assertSame(approval, state.current)
        assertTrue(hints.isEmpty())

        allowed = false
        assertFalse(state.isActive())

        state.clearIfInvalidated { hint ->
            assertNull(state.current)
            hints += hint
        }
        assertNull(state.current)
        assertNull(state.memberId)
        assertEquals(listOf("成员身份已变化，请重新选择"), hints)

        state.clearIfInvalidated { hints += it }
        assertEquals(listOf("成员身份已变化，请重新选择"), hints)

        val next = seatApproval(profile = "bot-c", memberId = "member-c", allowed = { true })
        val nextState = GroupMemberApprovalState(next)
        nextState.dismiss(next)
        assertNull(nextState.current)

        val clearedByNull = GroupMemberApprovalState(next)
        clearedByNull.dismiss()
        assertNull(clearedByNull.current)
    }
}
