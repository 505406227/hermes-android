package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentProgressNotificationTest {
    private val origin = "https://hermes.example.com"
    private val account = "account-test-1"
    private val bot = "default"
    private val otherBot = "coder"
    private val sessionA = "sess-a"
    private val sessionB = "sess-b"

    private fun localRun(
        profileKey: String = bot,
        sessionKey: String = sessionA,
        stage: AgentLiveStage = AgentLiveStage.WRITING,
        toolCalls: Int = 0,
        attentionNeeded: Boolean = false,
        attentionLabel: String? = null,
        stoppable: Boolean = true,
        runKey: String? = "run-1",
        serverOrigin: String = origin,
        accountId: String = account,
    ) = LocalAgentRunProgress(
        serverOrigin = serverOrigin,
        accountId = accountId,
        profileKey = profileKey,
        agentDisplayName = "Hermes",
        sessionKey = sessionKey,
        stage = stage,
        toolCalls = toolCalls,
        attentionNeeded = attentionNeeded,
        attentionLabel = attentionLabel,
        stoppable = stoppable,
        runKey = runKey,
    )

    @Test
    fun jumpRouteParsingAndValidationEnforceAccountOriginBotSessionAndHistoryFlags() {
        val route =
            parseAgentProgressJumpRoute(
                action = ACTION_OPEN_AGENT_PROGRESS,
                launchedFromHistory = false,
                serverOrigin = "https://hermes.example.com/  ",
                accountId = " $account ",
                profileKey = " $bot ",
                sessionKey = " $sessionA ",
                runKey = " run-1 ",
            )
        assertNotNull(route)
        assertEquals(origin, route!!.serverOrigin)
        assertEquals(account, route.accountId)
        assertEquals(bot, route.profileKey)
        assertEquals(sessionA, route.sessionKey)
        assertEquals("run-1", route.runKey)

        // History relaunch, wrong action, or blank required fields must be rejected.
        assertNull(
            parseAgentProgressJumpRoute(
                action = ACTION_OPEN_AGENT_PROGRESS,
                launchedFromHistory = true,
                serverOrigin = origin,
                accountId = account,
                profileKey = bot,
                sessionKey = sessionA,
                runKey = "run-1",
            ),
        )
        assertNull(
            parseAgentProgressJumpRoute(
                action = "app.hermes.android.OTHER_ACTION",
                launchedFromHistory = false,
                serverOrigin = origin,
                accountId = account,
                profileKey = bot,
                sessionKey = sessionA,
                runKey = "run-1",
            ),
        )
        assertNull(
            parseAgentProgressJumpRoute(
                action = ACTION_OPEN_AGENT_PROGRESS,
                launchedFromHistory = false,
                serverOrigin = origin,
                accountId = "",
                profileKey = bot,
                sessionKey = sessionA,
                runKey = "run-1",
            ),
        )
        assertNull(
            parseAgentProgressJumpRoute(
                action = ACTION_OPEN_AGENT_PROGRESS,
                launchedFromHistory = false,
                serverOrigin = "   ",
                accountId = account,
                profileKey = bot,
                sessionKey = sessionA,
                runKey = "run-1",
            ),
        )
        assertNull(
            buildAgentProgressJumpRoute(
                AgentProgressJumpTarget(
                    serverOrigin = origin,
                    accountId = account,
                    profileKey = bot,
                    sessionKey = "",
                ),
            ),
        )

        // Matching authenticated account, normalized origin, authorized Bot, and valid session succeeds.
        val valid =
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = account,
                activeServerOrigin = "$origin/",
                authorizedProfiles = setOf(bot),
                isSessionValid = { p, s, r -> p == bot && s == sessionA && r == "run-1" },
                isExpiredOrDismissed = false,
            )
        assertEquals(AgentProgressJumpValidation.Valid(route, sessionA), valid)

        // Switched account, mismatched server, unauthorized Bot, dismissed route, or stale session fail.
        assertEquals(
            AgentProgressJumpValidation.Rejected("account_or_server_mismatch"),
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = "account-other",
                activeServerOrigin = origin,
                authorizedProfiles = setOf(bot),
                isSessionValid = { _, _, _ -> true },
            ),
        )
        assertEquals(
            AgentProgressJumpValidation.Rejected("account_or_server_mismatch"),
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = account,
                activeServerOrigin = "https://other.example.com",
                authorizedProfiles = setOf(bot),
                isSessionValid = { _, _, _ -> true },
            ),
        )
        assertEquals(
            AgentProgressJumpValidation.Rejected("unauthorized_bot"),
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = account,
                activeServerOrigin = origin,
                authorizedProfiles = setOf(otherBot),
                isSessionValid = { _, _, _ -> true },
            ),
        )
        assertEquals(
            AgentProgressJumpValidation.Rejected("unauthorized_bot"),
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = account,
                activeServerOrigin = origin,
                authorizedProfiles = null,
                isSessionValid = { _, _, _ -> true },
            ),
        )
        assertEquals(
            AgentProgressJumpValidation.Rejected("expired_or_dismissed"),
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = account,
                activeServerOrigin = origin,
                authorizedProfiles = setOf(bot),
                isSessionValid = { _, _, _ -> true },
                isExpiredOrDismissed = true,
            ),
        )
        assertEquals(
            AgentProgressJumpValidation.Rejected("invalid_or_stale_session"),
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = account,
                activeServerOrigin = origin,
                authorizedProfiles = setOf(bot),
                isSessionValid = { _, _, _ -> false },
            ),
        )
        assertEquals(
            AgentProgressJumpValidation.Rejected("no_active_account"),
            validateAgentProgressJumpRoute(
                route = route,
                activeAccountId = null,
                activeServerOrigin = origin,
                authorizedProfiles = setOf(bot),
                isSessionValid = { _, _, _ -> true },
            ),
        )
    }

    @Test
    fun localRunKeyValidationAndRouteTrackerRejectFinishedSupersededAndDismissedRoutes() {
        assertTrue(isAgentProgressLocalRunValid("run-1", sessionA, liveRunKey = null, liveFinished = false))
        assertTrue(isAgentProgressLocalRunValid("run-1", sessionA, liveRunKey = "run-1", liveFinished = false))
        assertTrue(isAgentProgressLocalRunValid(sessionA, sessionA, liveRunKey = "run-2", liveFinished = false))
        assertFalse(isAgentProgressLocalRunValid("run-1", sessionA, liveRunKey = "run-1", liveFinished = true))
        assertFalse(isAgentProgressLocalRunValid("run-1", sessionA, liveRunKey = "run-2", liveFinished = false))

        val routeA = AgentProgressJumpRoute(origin, account, bot, sessionA, "run-1")
        val routeB = AgentProgressJumpRoute(origin, account, bot, sessionB, "run-2")
        val tracker = AgentProgressRouteTracker(maxDismissed = 2)

        tracker.onPublished(routeA)
        assertEquals(routeA, tracker.currentActiveRoute())
        assertFalse(tracker.isDismissedOrSuperseded(routeA))

        // Republishing stage update for the same route must not mark it superseded.
        tracker.onPublished(routeA)
        assertFalse(tracker.isDismissedOrSuperseded(routeA))

        // Switching to a different active route supersedes the previous route.
        tracker.onPublished(routeB)
        assertTrue(tracker.isDismissedOrSuperseded(routeA))
        assertFalse(tracker.isDismissedOrSuperseded(routeB))

        // Explicit dismiss marks the current route dismissed so late taps fail.
        tracker.onDismissed()
        assertNull(tracker.currentActiveRoute())
        assertTrue(tracker.isDismissedOrSuperseded(routeB))

        // Bounded eviction drops the oldest dismissed entry.
        val routeC = AgentProgressJumpRoute(origin, account, bot, "sess-c", "run-3")
        tracker.onPublished(routeC)
        tracker.onDismissed()
        assertFalse(tracker.isDismissedOrSuperseded(routeA))
        assertTrue(tracker.isDismissedOrSuperseded(routeB))
        assertTrue(tracker.isDismissedOrSuperseded(routeC))
    }

    @Test
    fun dynamicStageTransitionsProgressFromWritingToToolToWaitingAndDismiss() {
        val projector = AgentProgressProjector(nowEpochSecProvider = { 1_766_380_000L })

        val writingStage =
            deriveLocalAgentLiveStage(toolCalls = 0, hasOpenApproval = false, hasOpenClarification = false)
        assertEquals(AgentLiveStage.WRITING, writingStage)
        val writingSpec =
            projector.project(
                localRuns = listOf(localRun(stage = writingStage, toolCalls = 0, runKey = "run-42")),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            )
        assertNotNull(writingSpec)
        assertEquals(AgentLiveStage.WRITING, writingSpec!!.leadStage)
        assertEquals(0, writingSpec.totalToolCalls)
        assertEquals(0, writingSpec.attentionCount)
        assertTrue(writingSpec.indeterminate)
        assertEquals("run-42", writingSpec.jumpTarget.runKey)

        val toolStage = deriveLocalAgentLiveStage(toolCalls = 2, hasOpenApproval = false, hasOpenClarification = false)
        assertEquals(AgentLiveStage.TOOL, toolStage)
        val toolSpec =
            projector.project(
                localRuns = listOf(localRun(stage = toolStage, toolCalls = 2, runKey = "run-42")),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            )
        assertNotNull(toolSpec)
        assertEquals(AgentLiveStage.TOOL, toolSpec!!.leadStage)
        assertEquals(2, toolSpec.totalToolCalls)
        assertEquals(0, toolSpec.attentionCount)
        assertTrue(toolSpec.text.contains("2"))

        val waitingApproval =
            deriveLocalAgentLiveStage(toolCalls = 2, hasOpenApproval = true, hasOpenClarification = false)
        assertEquals(AgentLiveStage.WAITING, waitingApproval)
        val waitingClarify =
            deriveLocalAgentLiveStage(toolCalls = 0, hasOpenApproval = false, hasOpenClarification = true)
        assertEquals(AgentLiveStage.WAITING, waitingClarify)
        val waitingSpec =
            projector.project(
                localRuns =
                    listOf(
                        localRun(
                            stage = waitingApproval,
                            toolCalls = 2,
                            attentionNeeded = true,
                            attentionLabel = "待确认",
                            runKey = "run-42",
                        ),
                    ),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            )
        assertNotNull(waitingSpec)
        assertEquals(AgentLiveStage.WAITING, waitingSpec!!.leadStage)
        assertEquals(1, waitingSpec.attentionCount)
        assertFalse(waitingSpec.indeterminate)
        assertEquals("1 待确认", waitingSpec.shortCriticalText)

        // Completion dismisses the notification (null projection).
        assertNull(
            projector.project(
                localRuns = listOf(localRun(stage = AgentLiveStage.IDLE, toolCalls = 2, stoppable = false)),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            ),
        )
        assertNull(
            projector.project(
                localRuns = emptyList(),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            ),
        )
    }

    @Test
    fun botRevocationAndSessionSwitchUpdateOrDismissImmediately() {
        val projector = AgentProgressProjector(nowEpochSecProvider = { 1_766_380_000L })

        // Active run on bot A visible while authorized.
        val active =
            projector.project(
                localRuns = listOf(localRun(profileKey = bot, sessionKey = sessionA, runKey = "run-a")),
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            )
        assertNotNull(active)
        assertEquals(sessionA, active!!.jumpTarget.sessionKey)
        assertEquals(bot, active.jumpTarget.profileKey)

        // Revoking bot A immediately dismisses its progress notification even if bot B remains authorized.
        assertNull(
            projector.project(
                localRuns = listOf(localRun(profileKey = bot, sessionKey = sessionA, runKey = "run-a")),
                allowedProfiles = setOf(otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            ),
        )

        // Single-Bot directory denial (sprint.isDirectoryDenied) filters the Bot out and dismisses immediately.
        val deniedDirectoryBots = setOf(bot)
        val allowedAfterSingleBotDenial =
            filterAuthorizedProgressProfiles(
                profiles = listOf(bot, otherBot),
                isDirectoryDenied = { prof -> prof in deniedDirectoryBots },
            )
        assertEquals(setOf(otherBot), allowedAfterSingleBotDenial)
        assertNull(
            projector.project(
                localRuns = listOf(localRun(profileKey = bot, sessionKey = sessionA, runKey = "run-a")),
                allowedProfiles = allowedAfterSingleBotDenial,
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            ),
        )
        assertNotNull(
            projector.project(
                localRuns = listOf(localRun(profileKey = otherBot, sessionKey = sessionB, runKey = "run-b")),
                allowedProfiles = allowedAfterSingleBotDenial,
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            ),
        )

        // Switching to an idle session dismisses; switching to another running session updates jumpTarget.
        assertNull(
            projector.project(
                localRuns = emptyList(),
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            ),
        )
        val switched =
            projector.project(
                localRuns =
                    listOf(
                        localRun(
                            profileKey = otherBot,
                            sessionKey = sessionB,
                            stage = AgentLiveStage.TOOL,
                            toolCalls = 1,
                            runKey = "run-b",
                        ),
                    ),
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            )
        assertNotNull(switched)
        assertEquals(otherBot, switched!!.jumpTarget.profileKey)
        assertEquals(sessionB, switched.jumpTarget.sessionKey)
        assertEquals("run-b", switched.jumpTarget.runKey)
    }

    @Test
    fun multiRunStopSafetySuppressesCanStopWheneverMoreThanOneRunIsActive() {
        val nowSec = 1_766_380_000L
        val projector = AgentProgressProjector(nowEpochSecProvider = { nowSec })

        // Unique single stoppable local run allows canStop = true.
        val singleStoppable =
            projector.project(
                localRuns = listOf(localRun(stoppable = true)),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
                reportedTotalActiveRunCount = 1,
            )
        assertNotNull(singleStoppable)
        assertTrue(singleStoppable!!.canStop)

        // Single non-stoppable run stays false.
        val singleNonStoppable =
            projector.project(
                localRuns = listOf(localRun(stoppable = false)),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
                reportedTotalActiveRunCount = 1,
            )
        assertNotNull(singleNonStoppable)
        assertFalse(singleNonStoppable!!.canStop)

        // Overlapping total active run count > 1 (e.g. Command Center sees another task) suppresses canStop.
        val singleLocalMultipleExternal =
            projector.project(
                localRuns = listOf(localRun(stoppable = true)),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
                reportedTotalActiveRunCount = 2,
            )
        assertNotNull(singleLocalMultipleExternal)
        assertFalse(singleLocalMultipleExternal!!.canStop)

        // Multiple local runs suppress canStop even if reportedTotalActiveRunCount is 0.
        val multipleLocal =
            projector.project(
                localRuns =
                    listOf(
                        localRun(sessionKey = sessionA, stoppable = true, runKey = "run-a"),
                        localRun(sessionKey = sessionB, stoppable = true, runKey = "run-b"),
                    ),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
                reportedTotalActiveRunCount = 0,
            )
        assertNotNull(multipleLocal)
        assertEquals(2, multipleLocal!!.activeCount)
        assertFalse(multipleLocal.canStop)

        // One local run plus one unexpired relay run also suppresses canStop.
        projector.ingestRelayEnvelope(
            RelayLiveActivityEnvelope(
                version = 1,
                serverNowEpochSec = nowSec,
                activities =
                    listOf(
                        RelayLiveActivitySnapshot(
                            version = 1,
                            source = "remote-host",
                            profileKey = bot,
                            seq = 1L,
                            updatedEpochSec = nowSec,
                            expiresEpochSec = nowSec + 120L,
                            ttlSeconds = 120,
                            agents =
                                listOf(
                                    RelayLiveActivityAgent(
                                        sessionKey = sessionB,
                                        profileKey = bot,
                                        startedAtEpochSec = nowSec,
                                        toolCalls = 1,
                                        status = AgentLiveStage.TOOL,
                                        attentionNeeded = false,
                                    ),
                                ),
                        ),
                    ),
            ),
            serverOrigin = origin,
            accountId = account,
            nowEpochSec = nowSec,
        )
        val localPlusRelay =
            projector.project(
                localRuns = listOf(localRun(sessionKey = sessionA, stoppable = true, runKey = "run-a")),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
                reportedTotalActiveRunCount = 1,
            )
        assertNotNull(localPlusRelay)
        assertEquals(2, localPlusRelay!!.activeCount)
        assertFalse(localPlusRelay.canStop)
    }
}
