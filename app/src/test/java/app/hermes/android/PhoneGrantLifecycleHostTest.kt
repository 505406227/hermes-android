package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneGrantLifecycleHostTest {
    @Test
    fun matchingBotForwardsExactSessionAndTaskIds() {
        val binding =
            resolveScopedGrantSessionBinding(
                currentSessionBotProfile = "bot-a",
                activeGrantBot = "bot-a",
                currentSessionId = "session-123",
                currentTaskId = "task-456",
            )

        assertEquals(
            ScopedGrantSessionBinding(
                sessionId = "session-123",
                taskId = "task-456",
            ),
            binding,
        )
    }

    @Test
    fun hiddenBotAFallingBackToBotBReturnsNullBinding() {
        val binding =
            resolveScopedGrantSessionBinding(
                currentSessionBotProfile = "hidden-bot-a",
                activeGrantBot = "fallback-bot-b",
                currentSessionId = "session-from-a",
                currentTaskId = "task-from-a",
            )

        assertNull(binding.sessionId)
        assertNull(binding.taskId)
    }

    @Test
    fun nullOrBlankSessionBotProfileReturnsNullBinding() {
        val nullProfile =
            resolveScopedGrantSessionBinding(
                currentSessionBotProfile = null,
                activeGrantBot = "default",
                currentSessionId = "session-123",
                currentTaskId = "task-456",
            )
        val emptyProfile =
            resolveScopedGrantSessionBinding(
                currentSessionBotProfile = "",
                activeGrantBot = "",
                currentSessionId = "session-123",
                currentTaskId = "task-456",
            )
        val blankProfile =
            resolveScopedGrantSessionBinding(
                currentSessionBotProfile = "   ",
                activeGrantBot = "   ",
                currentSessionId = "session-123",
                currentTaskId = "task-456",
            )

        assertEquals(ScopedGrantSessionBinding(sessionId = null, taskId = null), nullProfile)
        assertEquals(ScopedGrantSessionBinding(sessionId = null, taskId = null), emptyProfile)
        assertEquals(ScopedGrantSessionBinding(sessionId = null, taskId = null), blankProfile)
    }

    @Test
    fun matchingBotWithNullSessionOrTaskIdPreservesNull() {
        val nullTask =
            resolveScopedGrantSessionBinding(
                currentSessionBotProfile = "bot-a",
                activeGrantBot = "bot-a",
                currentSessionId = "session-123",
                currentTaskId = null,
            )
        val nullSession =
            resolveScopedGrantSessionBinding(
                currentSessionBotProfile = "bot-a",
                activeGrantBot = "bot-a",
                currentSessionId = null,
                currentTaskId = "task-456",
            )
        val bothNull =
            resolveScopedGrantSessionBinding(
                currentSessionBotProfile = "bot-a",
                activeGrantBot = "bot-a",
                currentSessionId = null,
                currentTaskId = null,
            )

        assertEquals(ScopedGrantSessionBinding(sessionId = "session-123", taskId = null), nullTask)
        assertEquals(ScopedGrantSessionBinding(sessionId = null, taskId = "task-456"), nullSession)
        assertEquals(ScopedGrantSessionBinding(sessionId = null, taskId = null), bothNull)
    }
}
