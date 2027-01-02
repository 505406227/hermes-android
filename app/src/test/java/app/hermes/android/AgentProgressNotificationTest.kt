package app.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        agentDisplayName: String = "Hermes",
        sessionKey: String = sessionA,
        stage: AgentLiveStage = AgentLiveStage.WRITING,
        toolCalls: Int = 0,
        attentionNeeded: Boolean = false,
        attentionLabel: String? = null,
        progressPercent: Int? = null,
        startedAtEpochSec: Long = 0L,
        stoppable: Boolean = true,
        runKey: String? = "run-1",
        serverOrigin: String = origin,
        accountId: String = account,
        attentionKind: AgentAttentionKind =
            if (attentionNeeded) AgentAttentionKind.GENERIC else AgentAttentionKind.NONE,
    ) = LocalAgentRunProgress(
        serverOrigin = serverOrigin,
        accountId = accountId,
        profileKey = profileKey,
        agentDisplayName = agentDisplayName,
        sessionKey = sessionKey,
        stage = stage,
        toolCalls = toolCalls,
        attentionNeeded = attentionNeeded,
        attentionLabel = attentionLabel,
        progressPercent = progressPercent,
        startedAtEpochSec = startedAtEpochSec,
        stoppable = stoppable,
        runKey = runKey,
        attentionKind = attentionKind,
    )

    private fun toolPart(
        callId: String = "call-1",
        status: String = "running",
        durationMs: Long = 0L,
        failed: Boolean = false,
    ) = Part.Tool(
        callId = callId,
        name = "terminal",
        status = status,
        preview = "",
        result = "",
        durationMs = durationMs,
        failed = failed,
    )

    private fun subagentPart(
        id: String = "sub-1",
        status: String = "running",
    ) = Part.Subagent(
        subagentId = id,
        childSessionId = "child-1",
        goal = "Inspect",
        taskIndex = 0,
        taskCount = 1,
        model = null,
        status = status,
        summary = "",
        preview = "",
        durationSeconds = 0.0,
        filesRead = emptyList(),
        filesWritten = emptyList(),
        inputTokens = 0,
        outputTokens = 0,
        costUsd = 0.0,
        outputTail = "",
    )

    private fun candidate(
        profileKey: String = bot,
        agentDisplayName: String = "Hermes",
        sessionKey: String = sessionA,
        runKey: String = "1766380000000",
        startedAtEpochSec: Long = 1_766_380_000L,
        parts: List<Part> = emptyList(),
        hasOpenApproval: Boolean = false,
        hasOpenClarification: Boolean = false,
        hostedRoomKey: String? = null,
        placeholderSid: Boolean = false,
        previewUnavailable: Boolean = false,
        stale: Boolean = false,
        archivedKnown: Boolean = false,
        sessionDenied: Boolean = false,
        liveFinished: Boolean = false,
        ownerAccountId: String = account,
        ownerServerOrigin: String = origin,
        stoppable: Boolean = false,
    ) = LocalSessionProgressCandidate(
        profileKey = profileKey,
        agentDisplayName = agentDisplayName,
        sessionKey = sessionKey,
        runKey = runKey,
        startedAtEpochSec = startedAtEpochSec,
        parts = parts,
        hasOpenApproval = hasOpenApproval,
        hasOpenClarification = hasOpenClarification,
        hostedRoomKey = hostedRoomKey,
        placeholderSid = placeholderSid,
        previewUnavailable = previewUnavailable,
        stale = stale,
        archivedKnown = archivedKnown,
        sessionDenied = sessionDenied,
        liveFinished = liveFinished,
        ownerAccountId = ownerAccountId,
        ownerServerOrigin = ownerServerOrigin,
        stoppable = stoppable,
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

        // Valid matching opaque URI passes; mismatched or blank URI fails.
        assertNotNull(
            parseAgentProgressJumpRoute(
                action = ACTION_OPEN_AGENT_PROGRESS,
                launchedFromHistory = false,
                serverOrigin = origin,
                accountId = account,
                profileKey = bot,
                sessionKey = sessionA,
                runKey = "run-1",
                dataUri = route.toIntentUriString(),
            ),
        )
        assertNull(
            parseAgentProgressJumpRoute(
                action = ACTION_OPEN_AGENT_PROGRESS,
                launchedFromHistory = false,
                serverOrigin = origin,
                accountId = account,
                profileKey = bot,
                sessionKey = sessionA,
                runKey = "run-1",
                dataUri = "hermes-progress://jump/deadbeef",
            ),
        )
        assertNull(
            parseAgentProgressJumpRoute(
                action = ACTION_OPEN_AGENT_PROGRESS,
                launchedFromHistory = false,
                serverOrigin = origin,
                accountId = account,
                profileKey = bot,
                sessionKey = sessionA,
                runKey = "run-1",
                dataUri = "",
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
        assertEquals(
            AgentProgressJumpValidation.Rejected("expired_or_dismissed"),
            validateAgentProgressJumpRoute(
                route = routeA,
                activeAccountId = account,
                activeServerOrigin = origin,
                authorizedProfiles = setOf(bot),
                isSessionValid = { _, _, _ -> true },
                isExpiredOrDismissed = tracker.isDismissedOrSuperseded(routeA),
            ),
        )
        assertEquals(
            AgentProgressJumpValidation.Valid(routeB, sessionB),
            validateAgentProgressJumpRoute(
                route = routeB,
                activeAccountId = account,
                activeServerOrigin = origin,
                authorizedProfiles = setOf(bot),
                isSessionValid = { _, _, _ -> true },
                isExpiredOrDismissed = tracker.isDismissedOrSuperseded(routeB),
            ),
        )

        // Explicit dismiss marks the current route dismissed so late taps fail.
        tracker.onDismissed()
        assertNull(tracker.currentActiveRoute())
        assertTrue(tracker.isDismissedOrSuperseded(routeB))
        assertEquals(
            AgentProgressJumpValidation.Rejected("expired_or_dismissed"),
            validateAgentProgressJumpRoute(
                route = routeB,
                activeAccountId = account,
                activeServerOrigin = origin,
                authorizedProfiles = setOf(bot),
                isSessionValid = { _, _, _ -> true },
                isExpiredOrDismissed = tracker.isDismissedOrSuperseded(routeB),
            ),
        )

        // Bounded eviction drops the oldest dismissed entry.
        val routeC = AgentProgressJumpRoute(origin, account, bot, "sess-c", "run-3")
        tracker.onPublished(routeC)
        tracker.onDismissed()
        assertFalse(tracker.isDismissedOrSuperseded(routeA))
        assertTrue(tracker.isDismissedOrSuperseded(routeB))
        assertTrue(tracker.isDismissedOrSuperseded(routeC))
    }

    @Test
    fun dynamicStageTransitionsUseActiveToolOrSubagentNotCumulativeCount() {
        val projector = AgentProgressProjector(nowEpochSecProvider = { 1_766_380_000L })

        // Empty parts with no prompt -> THINKING.
        assertEquals(
            AgentLiveStage.THINKING,
            deriveLocalAgentLiveStage(
                parts = emptyList(),
                hasOpenApproval = false,
                hasOpenClarification = false,
            ),
        )

        // Streaming text with no active tool -> WRITING.
        val writingStage =
            deriveLocalAgentLiveStage(
                parts = listOf(Part.Text("Streaming reply")),
                hasOpenApproval = false,
                hasOpenClarification = false,
            )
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
        assertEquals(1, writingSpec.runningOnlyCount)
        assertNull(writingSpec.progressPercent)
        assertTrue(writingSpec.indeterminate)
        assertTrue(writingSpec.showProgress)
        assertTrue(writingSpec.segments.isEmpty())
        assertTrue(writingSpec.milestonePoints.isEmpty())
        assertEquals("run-42", writingSpec.jumpTarget.runKey)

        // Running tool overrides streaming text -> TOOL.
        val runningToolParts = listOf(Part.Text("Earlier text"), toolPart(callId = "t1", status = "running", durationMs = 0L))
        val toolStage =
            deriveLocalAgentLiveStage(
                parts = runningToolParts,
                hasOpenApproval = false,
                hasOpenClarification = false,
            )
        assertEquals(AgentLiveStage.TOOL, toolStage)

        // Completed tool with no text (or empty text) transitions back to THINKING while keeping cumulative count.
        val completedToolOnly = listOf(toolPart(callId = "t1", status = "completed", durationMs = 120L))
        assertEquals(
            AgentLiveStage.THINKING,
            deriveLocalAgentLiveStage(
                parts = completedToolOnly,
                hasOpenApproval = false,
                hasOpenClarification = false,
            ),
        )
        assertEquals(
            AgentLiveStage.THINKING,
            deriveLocalAgentLiveStage(
                parts = completedToolOnly + Part.Text(""),
                hasOpenApproval = false,
                hasOpenClarification = false,
            ),
        )

        // Failed tool with no text transitions back to THINKING.
        assertEquals(
            AgentLiveStage.THINKING,
            deriveLocalAgentLiveStage(
                parts = listOf(toolPart(callId = "t-fail", status = "failed", durationMs = 0L, failed = true)),
                hasOpenApproval = false,
                hasOpenClarification = false,
            ),
        )

        // Completed tool followed by streaming text -> WRITING while keeping cumulative toolCalls count.
        val completedThenText =
            listOf(
                toolPart(callId = "t1", status = "done", durationMs = 80L),
                toolPart(callId = "t2", status = "completed", durationMs = 45L),
                Part.Text("Here is what I found"),
            )
        val afterToolsStage =
            deriveLocalAgentLiveStage(
                parts = completedThenText,
                hasOpenApproval = false,
                hasOpenClarification = false,
            )
        assertEquals(AgentLiveStage.WRITING, afterToolsStage)
        val afterToolsSpec =
            projector.project(
                localRuns = listOf(localRun(stage = afterToolsStage, toolCalls = 2, runKey = "run-42")),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
                context = TestXmlResources.multiLocaleContext(),
            )
        assertNotNull(afterToolsSpec)
        assertEquals(AgentLiveStage.WRITING, afterToolsSpec!!.leadStage)
        assertEquals(2, afterToolsSpec.totalToolCalls)
        assertTrue(afterToolsSpec.text.contains("2"))

        // Active subagent statuses (case-insensitive) -> TOOL; completed subagent -> WRITING.
        for (activeStatus in listOf("running", "active", "PENDING")) {
            assertEquals(
                AgentLiveStage.TOOL,
                deriveLocalAgentLiveStage(
                    parts = listOf(subagentPart(status = activeStatus), Part.Text("old")),
                    hasOpenApproval = false,
                    hasOpenClarification = false,
                ),
            )
        }
        assertEquals(
            AgentLiveStage.WRITING,
            deriveLocalAgentLiveStage(
                parts = listOf(subagentPart(status = "completed"), Part.Text("Done")),
                hasOpenApproval = false,
                hasOpenClarification = false,
            ),
        )

        // Approval or clarification always takes precedence -> WAITING.
        val waitingApproval =
            deriveLocalAgentLiveStage(
                parts = runningToolParts,
                hasOpenApproval = true,
                hasOpenClarification = false,
            )
        assertEquals(AgentLiveStage.WAITING, waitingApproval)
        val waitingClarify =
            deriveLocalAgentLiveStage(
                parts = emptyList(),
                hasOpenApproval = false,
                hasOpenClarification = true,
            )
        assertEquals(AgentLiveStage.WAITING, waitingClarify)
        val waitingSpec =
            projector.project(
                localRuns =
                    listOf(
                        localRun(
                            stage = waitingApproval,
                            toolCalls = 2,
                            attentionNeeded = true,
                            runKey = "run-42",
                            attentionKind = AgentAttentionKind.APPROVAL,
                        ),
                    ),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
                context = TestXmlResources.multiLocaleContext(),
            )
        assertNotNull(waitingSpec)
        assertEquals(AgentLiveStage.WAITING, waitingSpec!!.leadStage)
        assertEquals(1, waitingSpec.attentionCount)
        assertEquals(0, waitingSpec.runningOnlyCount)
        assertNull(waitingSpec.progressPercent)
        assertFalse(waitingSpec.indeterminate)
        assertFalse(waitingSpec.showProgress)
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
    fun multiSessionProjectionRetainsBackgroundRunPrioritizesWaitingOrdersDeterministicallyAndBlocksLeaks() {
        val projector = AgentProgressProjector(nowEpochSecProvider = { 1_766_380_000L })

        // Background running session A remains projected while viewing idle session B (no candidate for B).
        val runningA =
            candidate(
                profileKey = bot,
                agentDisplayName = "Main Bot",
                sessionKey = sessionA,
                runKey = "1000",
                startedAtEpochSec = 100L,
                parts = listOf(toolPart(callId = "c1", status = "completed", durationMs = 50L), Part.Text("draft")),
            )
        val finishedB =
            candidate(
                profileKey = bot,
                agentDisplayName = "Main Bot",
                sessionKey = sessionB,
                runKey = "2000",
                startedAtEpochSec = 200L,
                parts = listOf(Part.Text("done")),
                liveFinished = true,
            )
        val hostedRoom = candidate(sessionKey = "room-1", hostedRoomKey = "group-1")
        val placeholder = candidate(sessionKey = "archive-1", placeholderSid = true)
        val unavailable = candidate(sessionKey = "unavail-1", previewUnavailable = true)
        val stale = candidate(sessionKey = "stale-1", stale = true)
        val archived = candidate(sessionKey = "arch-1", archivedKnown = true)
        val deniedSession = candidate(sessionKey = "denied-1", sessionDenied = true)
        val unauthorizedBot = candidate(profileKey = "secret-bot", sessionKey = "sec-1")
        val foreignAccount = candidate(sessionKey = "foreign-acct", ownerAccountId = "account-foreign")
        val foreignServer = candidate(sessionKey = "foreign-srv", ownerServerOrigin = "https://other.example.com")

        val projectedLocal =
            buildLocalAgentRunProgressList(
                candidates =
                    listOf(
                        runningA,
                        finishedB,
                        hostedRoom,
                        placeholder,
                        unavailable,
                        stale,
                        archived,
                        deniedSession,
                        unauthorizedBot,
                        foreignAccount,
                        foreignServer,
                    ),
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = "$origin/",
                activeAccountId = account,
            )
        assertEquals(1, projectedLocal.size)
        assertEquals(sessionA, projectedLocal.single().sessionKey)
        assertEquals(AgentLiveStage.WRITING, projectedLocal.single().stage)
        assertEquals(1, projectedLocal.single().toolCalls)
        assertEquals("Main Bot", projectedLocal.single().agentDisplayName)

        val specA =
            projector.project(
                localRuns = projectedLocal,
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            )
        assertNotNull(specA)
        assertEquals(sessionA, specA!!.jumpTarget.sessionKey)
        assertEquals("1000", specA.jumpTarget.runKey)

        // Session A (TOOL, started earlier) + Session B (WAITING, started later) prioritizes B regardless of order.
        val toolA =
            candidate(
                profileKey = bot,
                sessionKey = sessionA,
                runKey = "1000",
                startedAtEpochSec = 100L,
                parts = listOf(toolPart(callId = "c1", status = "running")),
            )
        val waitingB =
            candidate(
                profileKey = otherBot,
                agentDisplayName = "Coder",
                sessionKey = sessionB,
                runKey = "2000",
                startedAtEpochSec = 200L,
                parts = listOf(toolPart(callId = "c2", status = "done", durationMs = 25L)),
                hasOpenApproval = true,
            )
        val orderedAB =
            buildLocalAgentRunProgressList(
                candidates = listOf(toolA, waitingB),
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
            )
        val orderedBA =
            buildLocalAgentRunProgressList(
                candidates = listOf(waitingB, toolA),
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
            )
        assertEquals(orderedAB, orderedBA)
        assertEquals(sessionB, orderedAB.first().sessionKey)
        assertEquals(AgentLiveStage.WAITING, orderedAB.first().stage)

        val specWaitingLead =
            projector.project(
                localRuns = listOf(orderedAB[1], orderedAB[0]),
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            )
        assertNotNull(specWaitingLead)
        assertEquals(sessionB, specWaitingLead!!.jumpTarget.sessionKey)
        assertEquals(otherBot, specWaitingLead.jumpTarget.profileKey)
        assertEquals(AgentLiveStage.WAITING, specWaitingLead.leadStage)
        assertEquals(1, specWaitingLead.attentionCount)
        assertEquals(2, specWaitingLead.totalToolCalls)

        // Deterministic tie-breaking: earlier startedAt wins; equal startedAt breaks by profile/session/runKey.
        val earlyRun = localRun(profileKey = otherBot, sessionKey = "sess-z", startedAtEpochSec = 50L, runKey = "r-z")
        val sameTimeA = localRun(profileKey = bot, sessionKey = "sess-a", startedAtEpochSec = 90L, runKey = "r-1")
        val sameTimeB = localRun(profileKey = bot, sessionKey = "sess-b", startedAtEpochSec = 90L, runKey = "r-2")
        val unknownTime = localRun(profileKey = bot, sessionKey = "sess-0", startedAtEpochSec = 0L, runKey = "r-0")
        val tieSpec1 =
            projector.project(
                localRuns = listOf(unknownTime, sameTimeB, sameTimeA, earlyRun),
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            )
        val tieSpec2 =
            projector.project(
                localRuns = listOf(earlyRun, sameTimeA, sameTimeB, unknownTime),
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            )
        assertEquals("sess-z", tieSpec1!!.jumpTarget.sessionKey)
        assertEquals(tieSpec1.jumpTarget, tieSpec2!!.jumpTarget)

        val sameTimeSpec =
            projector.project(
                localRuns = listOf(sameTimeB, unknownTime, sameTimeA),
                allowedProfiles = setOf(bot, otherBot),
                activeServerOrigin = origin,
                activeAccountId = account,
                apiLevel = 34,
            )
        assertEquals("sess-a", sameTimeSpec!!.jumpTarget.sessionKey)
    }

    @Test
    fun routeUriAndRequestCodeAreOpaqueDeterministicAndUniquePerRoute() {
        val routeA = AgentProgressJumpRoute(origin, account, bot, sessionA, "run-1")
        val routeANorm = AgentProgressJumpRoute("$origin/", " $account ", " $bot ", " $sessionA ", " run-1 ")
        val routeB = AgentProgressJumpRoute(origin, account, bot, sessionB, "run-1")
        val routeDiffRun = AgentProgressJumpRoute(origin, account, bot, sessionA, "run-2")
        val routeDiffProfile = AgentProgressJumpRoute(origin, account, otherBot, sessionA, "run-1")
        val routeDiffAccount = AgentProgressJumpRoute(origin, "account-2", bot, sessionA, "run-1")
        val routeDiffOrigin = AgentProgressJumpRoute("https://other.example.com", account, bot, sessionA, "run-1")
        val routeNoRun = AgentProgressJumpRoute(origin, account, bot, sessionA, null)
        val routeBlankRun = AgentProgressJumpRoute(origin, account, bot, sessionA, "   ")

        val uriA = routeA.toIntentUriString()
        assertTrue(uriA.startsWith("$AGENT_PROGRESS_JUMP_URI_SCHEME://$AGENT_PROGRESS_JUMP_URI_HOST/"))
        val hashA = uriA.substringAfterLast('/')
        assertTrue(hashA.matches(Regex("[0-9a-f]{64}")))
        // Never leak raw server URLs, hosts, account IDs, bot keys, session IDs, or run keys in Intent.data.
        assertFalse(uriA.contains("example.com"))
        assertFalse(uriA.contains(account))
        assertFalse(uriA.contains(bot))
        assertFalse(uriA.contains(sessionA))
        assertFalse(uriA.contains("run-1"))
        assertFalse(uriA.contains('?'))

        // Normalization yields identical opaque URI and requestCode.
        assertEquals(uriA, routeANorm.toIntentUriString())
        assertEquals(routeA.requestCode(), routeANorm.requestCode())
        assertEquals(routeNoRun.toIntentUriString(), routeBlankRun.toIntentUriString())
        assertEquals(routeNoRun.requestCode(), routeBlankRun.requestCode())

        // Distinct route components yield distinct hashes, URIs, and positive non-zero request codes.
        val distinct = listOf(routeA, routeB, routeDiffRun, routeDiffProfile, routeDiffAccount, routeDiffOrigin, routeNoRun)
        assertEquals(distinct.size, distinct.map { it.routeHash() }.toSet().size)
        assertEquals(distinct.size, distinct.map { it.toIntentUriString() }.toSet().size)
        assertEquals(distinct.size, distinct.map { it.requestCode() }.toSet().size)
        distinct.forEach { route -> assertTrue(route.requestCode() > 0) }
        assertNotEquals(routeA.requestCode(), routeB.requestCode())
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

    @Test
    fun truthfulProgressNeverFabricatesPercentagesOrAveragesAcrossTasks() {
        val projector = AgentProgressProjector(nowEpochSecProvider = { 1_766_380_000L })

        // Running stages without upstream progress stay indeterminate with no fake segments or percentages.
        for (stage in listOf(AgentLiveStage.THINKING, AgentLiveStage.TOOL, AgentLiveStage.WRITING)) {
            val spec =
                requireNotNull(
                    projector.project(
                        localRuns = listOf(localRun(stage = stage, progressPercent = null)),
                        allowedProfiles = setOf(bot),
                        activeServerOrigin = origin,
                        activeAccountId = account,
                        apiLevel = 36,
                    ),
                )
            assertNull(spec.progressPercent)
            assertTrue(spec.indeterminate)
            assertTrue(spec.showProgress)
            assertTrue(spec.segments.isEmpty())
            assertTrue(spec.milestonePoints.isEmpty())
        }

        // WAITING without explicit progress omits the progress bar completely (no fake 65%).
        val waitingNoProgress =
            requireNotNull(
                projector.project(
                    localRuns =
                        listOf(
                            localRun(
                                stage = AgentLiveStage.WAITING,
                                attentionNeeded = false,
                                progressPercent = null,
                            ),
                        ),
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    apiLevel = 36,
                ),
            )
        assertNull(waitingNoProgress.progressPercent)
        assertFalse(waitingNoProgress.indeterminate)
        assertFalse(waitingNoProgress.showProgress)
        assertEquals(1, waitingNoProgress.attentionCount)
        assertEquals(0, waitingNoProgress.runningOnlyCount)
        assertTrue(waitingNoProgress.segments.isEmpty())
        assertTrue(waitingNoProgress.milestonePoints.isEmpty())

        // Lead explicit percentage is preserved as-is and never averaged with a second task.
        val explicitLead =
            requireNotNull(
                projector.project(
                    localRuns =
                        listOf(
                            localRun(
                                sessionKey = sessionA,
                                stage = AgentLiveStage.TOOL,
                                progressPercent = 42,
                                startedAtEpochSec = 100L,
                                runKey = "run-a",
                            ),
                            localRun(
                                sessionKey = sessionB,
                                stage = AgentLiveStage.WRITING,
                                progressPercent = 90,
                                startedAtEpochSec = 200L,
                                runKey = "run-b",
                            ),
                        ),
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    apiLevel = 36,
                ),
            )
        assertEquals(42, explicitLead.progressPercent)
        assertFalse(explicitLead.indeterminate)
        assertTrue(explicitLead.showProgress)
        assertEquals(3, explicitLead.segments.size)
        assertEquals(listOf(30, 70), explicitLead.milestonePoints)

        // Lead WAITING without explicit progress does not borrow another task's explicit 80%.
        val waitingLeadOtherExplicit =
            requireNotNull(
                projector.project(
                    localRuns =
                        listOf(
                            localRun(
                                sessionKey = sessionA,
                                stage = AgentLiveStage.TOOL,
                                progressPercent = 80,
                                startedAtEpochSec = 100L,
                                runKey = "run-a",
                            ),
                            localRun(
                                sessionKey = sessionB,
                                stage = AgentLiveStage.WAITING,
                                attentionNeeded = true,
                                attentionKind = AgentAttentionKind.APPROVAL,
                                progressPercent = null,
                                startedAtEpochSec = 200L,
                                runKey = "run-b",
                            ),
                        ),
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    apiLevel = 36,
                ),
            )
        assertEquals(sessionB, waitingLeadOtherExplicit.jumpTarget.sessionKey)
        assertNull(waitingLeadOtherExplicit.progressPercent)
        assertFalse(waitingLeadOtherExplicit.indeterminate)
        assertFalse(waitingLeadOtherExplicit.showProgress)
        assertTrue(waitingLeadOtherExplicit.segments.isEmpty())
        assertTrue(waitingLeadOtherExplicit.milestonePoints.isEmpty())

        // Lead running without explicit progress stays indeterminate instead of borrowing 80%.
        val runningLeadOtherExplicit =
            requireNotNull(
                projector.project(
                    localRuns =
                        listOf(
                            localRun(
                                sessionKey = sessionA,
                                stage = AgentLiveStage.TOOL,
                                progressPercent = null,
                                startedAtEpochSec = 100L,
                                runKey = "run-a",
                            ),
                            localRun(
                                sessionKey = sessionB,
                                stage = AgentLiveStage.WRITING,
                                progressPercent = 80,
                                startedAtEpochSec = 200L,
                                runKey = "run-b",
                            ),
                        ),
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    apiLevel = 36,
                ),
            )
        assertEquals(sessionA, runningLeadOtherExplicit.jumpTarget.sessionKey)
        assertNull(runningLeadOtherExplicit.progressPercent)
        assertTrue(runningLeadOtherExplicit.indeterminate)
        assertTrue(runningLeadOtherExplicit.showProgress)
        assertTrue(runningLeadOtherExplicit.segments.isEmpty())
        assertTrue(runningLeadOtherExplicit.milestonePoints.isEmpty())

        // Bounds check: explicit percentages clamp to 0..100.
        val clampedHigh =
            requireNotNull(
                projector.project(
                    localRuns = listOf(localRun(stage = AgentLiveStage.TOOL, progressPercent = 120)),
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                ),
            )
        assertEquals(100, clampedHigh.progressPercent)
        val clampedLow =
            requireNotNull(
                projector.project(
                    localRuns = listOf(localRun(stage = AgentLiveStage.TOOL, progressPercent = -5)),
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                ),
            )
        assertEquals(0, clampedLow.progressPercent)
    }

    @Test
    fun singleAndMultiWaitingCopyAvoidsRedundancyAndLocalizesAllNineLocales() {
        val projector = AgentProgressProjector(nowEpochSecProvider = { 1_766_380_000L })
        val localizedContext = TestXmlResources.multiLocaleContext()

        val approvalRuns =
            buildLocalAgentRunProgressList(
                candidates = listOf(candidate(sessionKey = sessionA, hasOpenApproval = true)),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
            )
        assertEquals(AgentAttentionKind.APPROVAL, approvalRuns.single().attentionKind)

        val approvalZh =
            requireNotNull(
                projector.project(
                    localRuns = approvalRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.ZH_CN,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · 需要你确认", approvalZh.title)
        assertEquals("点击回到原会话处理", approvalZh.text)
        assertEquals("1 待确认", approvalZh.shortCriticalText)
        assertNotNull(approvalZh.copyInput)
        assertFalse(approvalZh.title.contains("运行中"))
        assertFalse(approvalZh.text.contains("等待处理"))
        assertFalse(approvalZh.text.contains("待确认"))
        assertFalse(approvalZh.showProgress)
        assertEquals("停止", AgentProgressCopy.stopLabel(localizedContext, HermesLocale.ZH_CN))

        val approvalEn =
            requireNotNull(
                projector.project(
                    localRuns = approvalRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.EN,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · Needs your confirmation", approvalEn.title)
        assertEquals("Tap to review in the original chat", approvalEn.text)
        assertEquals("1 to confirm", approvalEn.shortCriticalText)
        assertFalse(approvalEn.title.contains("running", ignoreCase = true))
        assertEquals("Stop", AgentProgressCopy.stopLabel(localizedContext, HermesLocale.EN))
        assertNotEquals(approvalZh, approvalEn)

        val approvalAr =
            requireNotNull(
                projector.project(
                    localRuns = approvalRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.AR,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · بانتظار تأكيدك", approvalAr.title)
        assertEquals("انقر للمراجعة في المحادثة الأصلية", approvalAr.text)
        assertEquals("1 للتأكيد", approvalAr.shortCriticalText)

        // Single clarification differentiates cleanly from approval.
        val clarifyRuns =
            buildLocalAgentRunProgressList(
                candidates = listOf(candidate(sessionKey = sessionB, hasOpenClarification = true)),
                allowedProfiles = setOf(bot),
                activeServerOrigin = origin,
                activeAccountId = account,
            )
        assertEquals(AgentAttentionKind.CLARIFICATION, clarifyRuns.single().attentionKind)

        val clarifyZh =
            requireNotNull(
                projector.project(
                    localRuns = clarifyRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.ZH_CN,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · 有个问题等你回答", clarifyZh.title)
        assertEquals("点击回到原会话回答", clarifyZh.text)
        assertEquals("1 待回答", clarifyZh.shortCriticalText)

        val clarifyEn =
            requireNotNull(
                projector.project(
                    localRuns = clarifyRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.EN,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · Waiting for your answer", clarifyEn.title)
        assertEquals("Tap to answer in the original chat", clarifyEn.text)
        assertEquals("1 question", clarifyEn.shortCriticalText)

        // Generic waiting (e.g. relay without kind) avoids redundant labels.
        val genericZh =
            requireNotNull(
                projector.project(
                    localRuns =
                        listOf(
                            localRun(
                                stage = AgentLiveStage.WAITING,
                                attentionNeeded = true,
                                attentionLabel = "待确认",
                                attentionKind = AgentAttentionKind.GENERIC,
                            ),
                        ),
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.ZH_CN,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · 需要你处理", genericZh.title)
        assertEquals("点击回到原会话处理", genericZh.text)
        assertEquals("1 待处理", genericZh.shortCriticalText)

        // Custom non-generic attention label is preserved once without duplication.
        val customZh =
            requireNotNull(
                projector.project(
                    localRuns =
                        listOf(
                            localRun(
                                agentDisplayName = "Coder",
                                stage = AgentLiveStage.WAITING,
                                attentionNeeded = true,
                                attentionLabel = "审批写入日历",
                                attentionKind = AgentAttentionKind.GENERIC,
                            ),
                        ),
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.ZH_CN,
                    context = localizedContext,
                ),
            )
        assertEquals("Coder · 审批写入日历", customZh.text)

        // Multiple waiting + 1 truly running-only task keep counts strictly disjoint.
        val multiRuns =
            listOf(
                localRun(
                    agentDisplayName = "Coder",
                    sessionKey = sessionA,
                    stage = AgentLiveStage.WAITING,
                    attentionNeeded = true,
                    attentionKind = AgentAttentionKind.APPROVAL,
                    toolCalls = 2,
                    startedAtEpochSec = 100L,
                    runKey = "r-a",
                ),
                localRun(
                    agentDisplayName = "Writer",
                    sessionKey = sessionB,
                    stage = AgentLiveStage.WAITING,
                    attentionNeeded = true,
                    attentionKind = AgentAttentionKind.CLARIFICATION,
                    startedAtEpochSec = 200L,
                    runKey = "r-b",
                ),
                localRun(
                    agentDisplayName = "Runner",
                    sessionKey = "sess-c",
                    stage = AgentLiveStage.TOOL,
                    attentionNeeded = false,
                    toolCalls = 1,
                    startedAtEpochSec = 300L,
                    runKey = "r-c",
                ),
            )
        val multiZh =
            requireNotNull(
                projector.project(
                    localRuns = multiRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.ZH_CN,
                    context = localizedContext,
                ),
            )
        assertEquals(2, multiZh.attentionCount)
        assertEquals(1, multiZh.runningOnlyCount)
        assertEquals("Hermes · 2 项待处理 · 1 个运行中", multiZh.title)
        assertEquals("Coder 需要确认 · 已调用 3 次工具 · 共 3 个活跃会话", multiZh.text)
        assertEquals("2 待处理", multiZh.shortCriticalText)

        val multiEn =
            requireNotNull(
                projector.project(
                    localRuns = multiRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.EN,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · 2 need attention · 1 running", multiEn.title)
        assertEquals("Coder needs confirmation · 3 tool calls · 3 active chats", multiEn.text)
        assertEquals("2 pending", multiEn.shortCriticalText)

        // Spot-check DE, FR, JA, ES, KO, PT_BR distinct localized copy and plural grammar.
        val multiDe =
            requireNotNull(
                projector.project(
                    localRuns = multiRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.DE,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · 2 erfordern Aktion · 1 läuft", multiDe.title)
        assertEquals("Coder benötigt Bestätigung · 3 Tool-Aufrufe · 3 aktive Chats", multiDe.text)
        assertEquals("2 offen", multiDe.shortCriticalText)

        val multiFr =
            requireNotNull(
                projector.project(
                    localRuns = multiRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.FR,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · 2 requièrent une action · 1 en cours", multiFr.title)
        assertEquals("Coder attend une confirmation · 3 appels d’outils · 3 discussions actives", multiFr.text)
        assertEquals("2 en attente", multiFr.shortCriticalText)

        val multiJa =
            requireNotNull(
                projector.project(
                    localRuns = multiRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.JA,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · 2 件要対応 · 1 件実行中", multiJa.title)
        assertEquals("Coder が確認を求めています · ツールを 3 回呼び出し · アクティブなチャット 3 件", multiJa.text)
        assertEquals("2 件要対応", multiJa.shortCriticalText)

        // Active non-waiting single run with named bot localizes cleanly.
        val activeEn =
            requireNotNull(
                projector.project(
                    localRuns =
                        listOf(
                            localRun(
                                agentDisplayName = "Coder",
                                stage = AgentLiveStage.TOOL,
                                toolCalls = 2,
                            ),
                        ),
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.EN,
                    context = localizedContext,
                ),
            )
        assertEquals("Hermes · Coder · Running tools", activeEn.title)
        assertEquals("2 tool calls", activeEn.text)
        assertEquals("Tools ×2", activeEn.shortCriticalText)
        assertTrue(activeEn.indeterminate)

        // Pure-JVM Arabic plurals cover zero/one/two/few/many/other distinctly.
        assertEquals("استدعاء أداة واحد", AgentProgressCopy.toolCallsLabel(1, HermesLocale.AR, localizedContext))
        assertEquals("استدعاءا أداة", AgentProgressCopy.toolCallsLabel(2, HermesLocale.AR, localizedContext))
        assertEquals("٣ استدعاءات أدوات", AgentProgressCopy.toolCallsLabel(3, HermesLocale.AR, localizedContext))
        assertEquals("١١ استدعاء أداة", AgentProgressCopy.toolCallsLabel(11, HermesLocale.AR, localizedContext))
        assertEquals("١٠٠ استدعاء أداة", AgentProgressCopy.toolCallsLabel(100, HermesLocale.AR, localizedContext))

        // Channel, stage chips, and stale-jump strings localize cleanly across all 9 locales.
        assertEquals("任务实时进度", AgentProgressCopy.channelName(HermesLocale.ZH_CN, localizedContext))
        assertEquals("Live task progress", AgentProgressCopy.channelName(HermesLocale.EN, localizedContext))
        assertEquals("Echtzeit-Fortschritt", AgentProgressCopy.channelName(HermesLocale.DE, localizedContext))
        assertEquals("Suivi en direct", AgentProgressCopy.channelName(HermesLocale.FR, localizedContext))
        assertEquals("タスクのリアルタイム進捗", AgentProgressCopy.channelName(HermesLocale.JA, localizedContext))
        assertEquals("실시간 작업 진행 상황", AgentProgressCopy.channelName(HermesLocale.KO, localizedContext))
        assertEquals("Progreso en directo", AgentProgressCopy.channelName(HermesLocale.ES, localizedContext))
        assertEquals("Progresso em tempo real", AgentProgressCopy.channelName(HermesLocale.PT_BR, localizedContext))
        assertEquals("التقدم المباشر للمهام", AgentProgressCopy.channelName(HermesLocale.AR, localizedContext))

        for (locale in HermesLocale.explicitLocales) {
            val strings =
                listOf(
                    AgentProgressCopy.channelName(locale, localizedContext),
                    AgentProgressCopy.channelDescription(locale, localizedContext),
                    AgentProgressCopy.staleJumpNoAccount(locale, localizedContext),
                    AgentProgressCopy.staleJumpDenied(locale, localizedContext),
                    AgentProgressCopy.staleJumpFinishEdit(locale, localizedContext),
                    AgentProgressCopy.staleJumpOpenFailed(locale, localizedContext),
                    AgentProgressCopy.toolCallsLabel(1, locale, localizedContext),
                    AgentProgressCopy.toolCallsLabel(2, locale, localizedContext),
                    AgentProgressCopy.toolCallsLabel(1_000_000, locale, localizedContext),
                )
            strings.forEach { value ->
                assertTrue("Blank string for $locale", value.isNotBlank())
                if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                    assertFalse("Unexpected Han char in $locale: $value", value.any { it in '一'..'龥' })
                }
            }
            val projected =
                requireNotNull(
                    projector.project(
                        localRuns = multiRuns,
                        allowedProfiles = setOf(bot),
                        activeServerOrigin = origin,
                        activeAccountId = account,
                        locale = locale,
                        context = localizedContext,
                    ),
                )
            assertTrue("shortCriticalText too long for $locale: ${projected.shortCriticalText}", projected.shortCriticalText.length <= 20)
            if (locale != HermesLocale.ZH_CN && locale != HermesLocale.JA) {
                assertFalse("Unexpected Han char in $locale title: ${projected.title}", projected.title.any { it in '一'..'龥' })
                assertFalse("Unexpected Han char in $locale text: ${projected.text}", projected.text.any { it in '一'..'龥' })
            }
        }

        // Pure-JVM calls with context = null do not fabricate English fallback copy; copyInput is retained
        // so AgentProgressNotificationPublisher renders localized XML resources with its explicit Context.
        val deferredCopySpec =
            requireNotNull(
                projector.project(
                    localRuns = approvalRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.FR,
                    context = null,
                ),
            )
        assertEquals("", deferredCopySpec.title)
        assertEquals("", deferredCopySpec.text)
        assertEquals("", deferredCopySpec.shortCriticalText)
        assertNotNull(deferredCopySpec.copyInput)

        // Explicit single-locale Context renders localized French XML strings directly.
        val frContext = TestXmlResources.contextFor(HermesLocale.FR)
        val frSpec =
            requireNotNull(
                projector.project(
                    localRuns = approvalRuns,
                    allowedProfiles = setOf(bot),
                    activeServerOrigin = origin,
                    activeAccountId = account,
                    locale = HermesLocale.FR,
                    context = frContext,
                ),
            )
        assertEquals(TestXmlResources.getString(HermesLocale.FR, R.string.progress_title_confirm), frSpec.title)
        assertEquals(TestXmlResources.getString(HermesLocale.FR, R.string.progress_text_tap_review), frSpec.text)
        assertEquals(
            TestXmlResources.getString(HermesLocale.FR, R.string.progress_short_one_approval),
            frSpec.shortCriticalText,
        )
    }
}
