package app.hermes.android

import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootSessionHistoryEffectsTest {
    private fun session(
        key: String = "s-1",
        profile: String = "alpha",
    ): SessionState = SessionState(key).apply { botProfile = profile }

    @Test
    fun computeSessionHistoryVisibilityEnforcesProfileDenialAndForkBoundaryOrder() {
        val target = session()
        var deniedCalls = 0
        var forkCalls = 0

        val hiddenProfile =
            computeSessionHistoryVisibility(
                session = target,
                canDisplayProfile = { false },
                isSessionDenied = {
                    deniedCalls++
                    false
                },
                crossesForkBoundary = {
                    forkCalls++
                    true
                },
            )
        assertEquals(
            SessionHistoryVisibility(
                showSessionHistory = false,
                mixedForkHistory = false,
                showVerifiedHistory = false,
            ),
            hiddenProfile,
        )
        assertEquals(0, deniedCalls)
        assertEquals(0, forkCalls)

        val denied =
            computeSessionHistoryVisibility(
                session = target,
                canDisplayProfile = { true },
                isSessionDenied = {
                    deniedCalls++
                    true
                },
                crossesForkBoundary = {
                    forkCalls++
                    true
                },
            )
        assertEquals(
            SessionHistoryVisibility(
                showSessionHistory = false,
                mixedForkHistory = false,
                showVerifiedHistory = false,
            ),
            denied,
        )
        assertEquals(1, deniedCalls)
        assertEquals(0, forkCalls)

        val mixedFork =
            computeSessionHistoryVisibility(
                session = target,
                canDisplayProfile = { true },
                isSessionDenied = { false },
                crossesForkBoundary = { true },
            )
        assertEquals(
            SessionHistoryVisibility(
                showSessionHistory = true,
                mixedForkHistory = true,
                showVerifiedHistory = false,
            ),
            mixedFork,
        )

        val verified =
            computeSessionHistoryVisibility(
                session = target,
                canDisplayProfile = { true },
                isSessionDenied = { false },
                crossesForkBoundary = { false },
            )
        assertEquals(
            SessionHistoryVisibility(
                showSessionHistory = true,
                mixedForkHistory = false,
                showVerifiedHistory = true,
            ),
            verified,
        )
    }

    @Test
    fun shouldResumeCurrentSessionBlocksOnActiveRunJobLiveTurnOrPreparingPrompt() {
        val target =
            session().apply {
                nativePending = NativeCheckpoint(maybeAccepted = true)
            }

        assertTrue(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = false,
            ),
        )
        assertFalse(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = false,
                isLogged = true,
                hasDeferredDraft = true,
            ),
        )
        assertFalse(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = false,
                hasDeferredDraft = true,
            ),
        )

        // Active runJob blocks resume even when no TurnExecutionCoordinator owner is registered.
        val activeJob = Job()
        target.runJob = activeJob
        assertFalse(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = true,
            ),
        )
        activeJob.cancel()
        assertTrue(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = false,
            ),
        )

        target.preparingPhonePrompt = true
        assertFalse(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = true,
            ),
        )
        target.preparingPhonePrompt = false

        target.live = LiveTurn()
        assertFalse(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = true,
            ),
        )
    }

    @Test
    fun shouldResumeCurrentSessionMatchesPendingObservedDeferredAndCreatedSessionRules() {
        val target = session()

        assertFalse(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = false,
            ),
        )
        assertTrue(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = true,
            ),
        )

        target.observedNative = NativeCheckpoint(maybeAccepted = true)
        assertTrue(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = false,
            ),
        )
        target.observedNative = null

        target.lastCreateKey = "create-1"
        target.sessionId = "sid-1"
        target.placeholderSid = true
        assertFalse(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = false,
            ),
        )
        target.placeholderSid = false
        assertTrue(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = false,
            ),
        )
        target.sessionId = ""
        assertFalse(
            shouldResumeCurrentSession(
                session = target,
                canResumeCurrent = true,
                isLogged = true,
                hasDeferredDraft = false,
            ),
        )
    }
}
